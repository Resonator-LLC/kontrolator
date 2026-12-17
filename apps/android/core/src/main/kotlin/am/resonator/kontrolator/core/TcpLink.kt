//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  TcpLink.kt
//
//  Dev transport: plain TCP to a bridge speaking CH9329 frames on :8329
//  (docs/ble-protocol.md Addendum A/A.1). No TLS, no auth — the bridge is on the
//  operator's own LAN and the protocol has none; do not let that assumption leak
//  further than this file. Port of the iOS BridgeClient.swift.
//
//  Two rules this class exists to guarantee:
//    · every connection is proved with GET_INFO before the UI says "ready", and
//    · nothing is ever left held down on the target — RESET on every teardown,
//      flushed to the kernel before the socket closes.
//
//  Unlike the other links, public methods here are routed through the scope
//  rather than run synchronously: socket work happens on IO threads and every
//  state transition must serialize on the scope's single thread.

package am.resonator.kontrolator.core

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class TcpLink(
    private val scope: CoroutineScope,
    var policy: RetryPolicy = RetryPolicy(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ControlLink {

    data class Endpoint(val host: String, val port: Int = DEFAULT_PORT) {
        override fun toString() = "$host:$port"

        companion object {
            /** Addendum A.1: 8329 means "CH9329 frames spoken here", on any host. */
            const val DEFAULT_PORT = 8329
        }
    }

    private val stateFlow = MutableStateFlow<LinkState>(LinkState.Idle)
    override val state: StateFlow<LinkState> = stateFlow

    private val statusFlow = MutableStateFlow<BridgeStatus?>(null)
    override val bridgeStatus: StateFlow<BridgeStatus?> = statusFlow

    private val framesSentFlow = MutableStateFlow(0)
    override val framesSent: StateFlow<Int> = framesSentFlow

    private val lastErrorFlow = MutableStateFlow<String?>(null)
    override val lastError: StateFlow<String?> = lastErrorFlow

    var endpoint: Endpoint? = null
        private set

    /** How long the socket connect itself may take before it counts as a failure. */
    var socketConnectTimeoutMillis = 5_000

    private var connection: Connection? = null
    private var attempt = 0
    private var retryJob: Job? = null
    private var probeJob: Job? = null
    /** Set while a teardown is deliberate, so failures do not schedule a retry. */
    private var isStopping = false

    /** One live socket with its writer queue; replaced wholesale on reconnect. */
    private inner class Connection(val endpoint: Endpoint) {
        val outbox = Channel<ByteArray>(Channel.UNLIMITED)
        val parser = CH9329Parser()
        @Volatile var socket: Socket? = null
        @Volatile var closed = false
        var readerJob: Job? = null
        var writerJob: Job? = null

        fun close() {
            closed = true
            outbox.close()
            readerJob?.cancel()
            try {
                socket?.close()
            } catch (_: IOException) {
            }
        }
    }

    // MARK: Lifecycle

    fun connect(endpoint: Endpoint) {
        scope.launch {
            this@TcpLink.endpoint = endpoint
            cancelPendingWork()
            teardownConnection(sendReset = false)
            isStopping = false
            attempt = 0
            openConnection()
        }
    }

    override fun connect() {
        val endpoint = endpoint ?: return
        connect(endpoint)
    }

    override fun disconnect() {
        scope.launch {
            isStopping = true
            cancelPendingWork()
            teardownConnection(sendReset = true)
            stateFlow.value = LinkState.Idle
        }
    }

    override fun send(frames: List<ByteArray>) {
        scope.launch {
            val connection = connection ?: return@launch
            if (!stateFlow.value.isReady) return@launch
            // Concatenating is allowed and cheaper than a send per frame; the
            // contract only forbids splitting a frame across a write.
            var total = 0
            for (frame in frames) total += frame.size
            if (total == 0) return@launch
            val payload = ByteArray(total)
            var offset = 0
            for (frame in frames) {
                frame.copyInto(payload, offset)
                offset += frame.size
            }
            connection.outbox.trySend(payload)
            framesSentFlow.value += frames.size
        }
    }

    override fun releaseAll() {
        scope.launch {
            // Deliberately bypasses `send`'s isReady gate: a link that is tearing
            // down is exactly when a stuck key needs clearing.
            connection?.outbox?.trySend(CH9329.reset())
        }
    }

    // MARK: Connection plumbing — private methods below run on the scope thread
    // unless marked otherwise.

    private fun openConnection() {
        val endpoint = endpoint ?: return
        val connection = Connection(endpoint)
        this.connection = connection
        framesSentFlow.value = 0
        stateFlow.value = LinkState.Connecting

        connection.readerJob = scope.launch(ioDispatcher) {
            runSocket(connection)
        }
        connection.writerJob = scope.launch(ioDispatcher) {
            for (payload in connection.outbox) {
                val socket = connection.socket ?: continue
                try {
                    socket.getOutputStream().let {
                        it.write(payload)
                        it.flush()
                    }
                } catch (error: IOException) {
                    if (!connection.closed) {
                        scope.launch { fail(connection, error.message ?: "Write failed") }
                    }
                    return@launch
                }
            }
        }
    }

    /** Blocking socket loop; runs on the IO dispatcher. */
    private suspend fun runSocket(connection: Connection) {
        val socket = Socket()
        try {
            socket.tcpNoDelay = true // input latency is the whole product; Nagle would batch our tiny frames
            socket.connect(
                InetSocketAddress(connection.endpoint.host, connection.endpoint.port),
                socketConnectTimeoutMillis,
            )
        } catch (error: Exception) {
            scope.launch { fail(connection, describe(error, connection.endpoint)) }
            return
        }
        connection.socket = socket
        if (connection.closed) {
            try {
                socket.close()
            } catch (_: IOException) {
            }
            return
        }

        scope.launch { onSocketReady(connection) }

        val input = try {
            socket.getInputStream()
        } catch (error: IOException) {
            scope.launch { fail(connection, error.message ?: "Socket failed") }
            return
        }
        val buffer = ByteArray(512)
        while (true) {
            val read = try {
                input.read(buffer)
            } catch (error: IOException) {
                if (!connection.closed) {
                    scope.launch { fail(connection, error.message ?: "Connection lost") }
                }
                return
            }
            if (read < 0) {
                if (!connection.closed) {
                    scope.launch { fail(connection, "Bridge closed the connection") }
                }
                return
            }
            if (read > 0) {
                val received = buffer.copyOfRange(0, read)
                scope.launch { onBytes(connection, received) }
            }
        }
    }

    private fun onSocketReady(connection: Connection) {
        if (connection !== this.connection) return
        attempt = 0
        stateFlow.value = LinkState.Probing
        connection.outbox.trySend(CH9329.getInfo())

        probeJob?.cancel()
        probeJob = scope.launch {
            delay(policy.probeTimeoutMillis)
            if (stateFlow.value != LinkState.Probing) return@launch
            fail(
                connection,
                "No GET_INFO reply from ${connection.endpoint} — is the bridge daemon running?",
            )
        }
    }

    private fun onBytes(connection: Connection, bytes: ByteArray) {
        if (connection !== this.connection) return
        for (frame in connection.parser.consume(bytes)) {
            val info = CH9329Parser.info(frame) ?: continue
            probeJob?.cancel()
            probeJob = null
            lastErrorFlow.value = null
            stateFlow.value = LinkState.Ready(info)
        }
    }

    // MARK: Failure and retry

    private fun fail(failed: Connection, reason: String) {
        // Ignore callbacks from a connection we have already replaced.
        if (failed !== connection) return
        if (isStopping) return
        lastErrorFlow.value = reason
        teardownConnection(sendReset = false)

        attempt += 1
        val maxAttempts = policy.maxAttempts
        if (maxAttempts != null && attempt > maxAttempts) {
            stateFlow.value = LinkState.Failed(reason)
            return
        }

        val delayMillis = policy.delayMillis(attempt)
        stateFlow.value = LinkState.Retrying(
            reason = reason,
            attempt = attempt,
            retryAtMillis = System.currentTimeMillis() + delayMillis,
        )

        retryJob?.cancel()
        retryJob = scope.launch {
            delay(delayMillis)
            if (isStopping) return@launch
            openConnection()
        }
    }

    private fun cancelPendingWork() {
        retryJob?.cancel(); retryJob = null
        probeJob?.cancel(); probeJob = null
    }

    private fun teardownConnection(sendReset: Boolean) {
        val connection = connection ?: return
        this.connection = null

        if (!sendReset) {
            connection.close()
            return
        }

        // The writer drains the outbox in order and flush() hands the bytes to the
        // kernel, so queueing RESET and then closing the channel guarantees it goes
        // out before the socket does — otherwise backgrounding the app mid-keypress
        // leaves that key held down on the target with no way to clear it.
        connection.outbox.trySend(CH9329.reset())
        connection.outbox.close()
        scope.launch(ioDispatcher) {
            connection.writerJob?.join()
            connection.closed = true
            connection.readerJob?.cancel()
            try {
                connection.socket?.close()
            } catch (_: IOException) {
            }
        }
        // Belt and braces: never let a wedged write keep the socket alive.
        scope.launch {
            delay(1_000)
            connection.close()
        }
    }

    private fun describe(error: Exception, endpoint: Endpoint): String = when (error) {
        is SocketTimeoutException -> "Connecting to $endpoint timed out"
        else -> error.message ?: "Could not connect to $endpoint"
    }
}
