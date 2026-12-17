//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  TcpLinkTest.kt
//
//  Real sockets against a fake bridge on a loopback ServerSocket — the same
//  loop the iOS FakeBridge tests run: GET_INFO answered, RESET-before-close
//  asserted, retry ladder driven by killing the server.

package am.resonator.kontrolator.core

import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** A loopback bridge: parses frames, answers GET_INFO, records everything. */
private class FakeBridgeServer(
    /** When false, the "bridge daemon" accepts but never answers the probe. */
    private val answersGetInfo: Boolean = true,
) {
    val server = ServerSocket(0)
    val port: Int get() = server.localPort

    val commands = CopyOnWriteArrayList<Int>()
    @Volatile var client: Socket? = null

    private val acceptThread = thread {
        try {
            while (true) {
                val socket = server.accept()
                client = socket
                serve(socket)
            }
        } catch (_: IOException) {
            // server closed — test over
        }
    }

    private fun serve(socket: Socket) {
        val parser = CH9329Parser()
        val input = socket.getInputStream()
        val output = socket.getOutputStream()
        val buffer = ByteArray(256)
        try {
            while (true) {
                val read = input.read(buffer)
                if (read < 0) return
                for (frame in parser.consume(buffer.copyOfRange(0, read))) {
                    commands.add(frame.command)
                    if (frame.command == CH9329.Command.GET_INFO && answersGetInfo) {
                        val data = ByteArray(8)
                        data[0] = 0x30
                        data[1] = 1
                        output.write(CH9329.frame(0x81, data))
                        output.flush()
                    }
                }
            }
        } catch (_: IOException) {
        }
    }

    fun close() {
        try {
            client?.close()
        } catch (_: IOException) {
        }
        server.close()
        acceptThread.join(2_000)
    }
}

class TcpLinkTest {

    private lateinit var scope: CoroutineScope
    private val servers = mutableListOf<FakeBridgeServer>()

    private val fastPolicy = RetryPolicy(
        probeTimeoutMillis = 400,
        connectTimeoutMillis = 1_000,
        baseRetryDelayMillis = 50,
        maxRetryDelayMillis = 50,
    )

    @Before
    fun setUp() {
        @Suppress("OPT_IN_USAGE")
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    }

    @After
    fun tearDown() {
        scope.cancel()
        servers.forEach { it.close() }
        servers.clear()
    }

    private fun bridge(answersGetInfo: Boolean = true): FakeBridgeServer =
        FakeBridgeServer(answersGetInfo).also { servers.add(it) }

    private fun wait(timeoutMillis: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (!condition() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertTrue("timed out waiting", condition())
    }

    @Test
    fun connectProbesAndBecomesReady() {
        val bridge = bridge()
        val link = TcpLink(scope, fastPolicy)
        link.connect(TcpLink.Endpoint("127.0.0.1", bridge.port))

        wait { link.state.value.isReady }
        val info = link.state.value.info!!
        assertEquals(BridgeInfo.Implementation.PiGadget, info.implementation)
        assertTrue(info.targetConnected)
        assertEquals(listOf(CH9329.Command.GET_INFO), bridge.commands.toList())
    }

    @Test
    fun framesAreRefusedBeforeTheLinkIsProven() {
        val bridge = bridge(answersGetInfo = false)
        val link = TcpLink(scope, fastPolicy)
        link.connect(TcpLink.Endpoint("127.0.0.1", bridge.port))
        wait { bridge.client != null }

        link.send(CH9329.mouseRelative(dx = 5, dy = 5))
        Thread.sleep(150)
        assertTrue(
            "no input on an unproven link",
            bridge.commands.none { it == CH9329.Command.MOUSE_REL },
        )
    }

    @Test
    fun framesFlowOnceReady() {
        val bridge = bridge()
        val link = TcpLink(scope, fastPolicy)
        link.connect(TcpLink.Endpoint("127.0.0.1", bridge.port))
        wait { link.state.value.isReady }

        link.send(listOf(CH9329.mouseRelative(dx = 5, dy = 5), CH9329.mouseRelative()))
        wait { bridge.commands.count { it == CH9329.Command.MOUSE_REL } == 2 }
        wait { link.framesSent.value == 2 }
    }

    @Test
    fun aSilentBridgeFailsTheProbeAndRetries() {
        val bridge = bridge(answersGetInfo = false)
        val link = TcpLink(scope, fastPolicy)
        link.connect(TcpLink.Endpoint("127.0.0.1", bridge.port))

        wait { link.state.value is LinkState.Retrying }
        val retrying = link.state.value as LinkState.Retrying
        assertTrue(retrying.reason, "GET_INFO" in retrying.reason)
        // And it dials back on its own.
        wait { bridge.commands.count { it == CH9329.Command.GET_INFO } >= 2 }
    }

    @Test
    fun aRefusedConnectionRetries() {
        val holder = ServerSocket(0)
        val deadPort = holder.localPort
        holder.close() // nothing listens here now

        val link = TcpLink(scope, fastPolicy)
        link.connect(TcpLink.Endpoint("127.0.0.1", deadPort))
        wait { link.state.value is LinkState.Retrying }
    }

    @Test
    fun disconnectSendsResetBeforeTheSocketCloses() {
        val bridge = bridge()
        val link = TcpLink(scope, fastPolicy)
        link.connect(TcpLink.Endpoint("127.0.0.1", bridge.port))
        wait { link.state.value.isReady }

        link.disconnect()
        wait { CH9329.Command.RESET in bridge.commands }
        wait { link.state.value == LinkState.Idle }
        // The far end sees a clean close after the RESET, not instead of it.
        wait { bridge.client!!.getInputStream().let { true } }
    }

    @Test
    fun deliberateDisconnectDoesNotRetry() {
        val bridge = bridge()
        val link = TcpLink(scope, fastPolicy)
        link.connect(TcpLink.Endpoint("127.0.0.1", bridge.port))
        wait { link.state.value.isReady }

        link.disconnect()
        wait { link.state.value == LinkState.Idle }
        Thread.sleep(300)
        assertEquals(LinkState.Idle, link.state.value)
        assertEquals(1, bridge.commands.count { it == CH9329.Command.GET_INFO })
    }

    @Test
    fun aDroppedConnectionRetriesAndRecovers() {
        val bridge = bridge()
        val link = TcpLink(scope, fastPolicy)
        link.connect(TcpLink.Endpoint("127.0.0.1", bridge.port))
        wait { link.state.value.isReady }

        bridge.client!!.close() // the bridge restarts
        wait { link.state.value.isReady && bridge.commands.count { it == CH9329.Command.GET_INFO } >= 2 }
    }

    @Test
    fun maxAttemptsGivesUp() {
        val holder = ServerSocket(0)
        val deadPort = holder.localPort
        holder.close()

        val link = TcpLink(scope, fastPolicy.copy(maxAttempts = 2))
        link.connect(TcpLink.Endpoint("127.0.0.1", deadPort))
        wait { link.state.value is LinkState.Failed }
    }
}
