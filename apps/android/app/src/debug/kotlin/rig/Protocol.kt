// SPDX-License-Identifier: Apache-2.0
package rig

import am.resonator.kontrolator.core.*
import am.resonator.kontrolator.core.pilotator.*
import am.resonator.kontrolator.core.pilotator.local.*
import am.resonator.kontrolator.pilotator.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import java.util.Base64

internal fun JsonObject.str(name: String) = getValue(name).jsonPrimitive.content
internal fun ByteArray.b64() = Base64.getEncoder().encodeToString(this)

// The rig supplies the provider replies. Android never receives a model key.
class Protocol(val receive: () -> JsonObject, val write: (String) -> Unit) {
    fun emit(kind: String, fields: JsonObjectBuilder.() -> Unit = {}) {
        write(buildJsonObject { put("kind",kind); fields() }.toString())
    }

    private val http = Http { _, headers, body ->
        emit("http") {
            put("body", Json.parseToJsonElement(body))
            put("headers", JsonObject(headers.filterKeys { it.startsWith("anthropic-") }.mapValues { JsonPrimitive(it.value) }))
        }
        val response = receive()
        Http.Response(response.str("code").toInt(), response.getValue("body").toString(),
            response["headers"]?.jsonObject.orEmpty().mapValues { it.value.jsonPrimitive.content })
    }

    private inner class Wire(private val tcp: TcpLink?, private val bluetooth: Boolean,
                             private val forward: ((List<ByteArray>) -> Unit)?) : ControlLink {
        override val state = MutableStateFlow<LinkState>(LinkState.Ready(
            BridgeInfo(if (bluetooth) BridgeInfo.Implementation.PhoneHid else BridgeInfo.Implementation.PiGadget, true)))
        override val bridgeStatus = MutableStateFlow<BridgeStatus?>(null)
        override val framesSent = MutableStateFlow(0)
        override val lastError = MutableStateFlow<String?>(null)
        override fun connect() {}
        override fun disconnect() { tcp?.disconnect() }
        override fun releaseAll() = send(listOf(CH9329.reset()))
        override fun send(frames: List<ByteArray>) {
            frames.forEach { emit("ch9329") { put("bytes", it.b64()) } }
            forward?.invoke(frames)
            if (tcp != null) {
                check(tcp.state.value.isReady) { "TCP link dropped" }
                tcp.send(frames)
            }
            framesSent.value += frames.size
        }
    }

    private inner class Backend(config: JsonObject, parts: String) : TaskBackend {
        private val provider = when (config.str("provider")) {
            "openai" -> OpenAiCompatibleProvider("", "", config.str("model"), http)
            else -> AnthropicProvider("", "", config.str("model"), http)
        }
        private val planner = LocalPlanner(PlannerParts.parse(parts),
            listOf(Scenario("rig", "Rig desktop", false,
                "Desktop computer. Use point with fractions of the active display, excluding the bezel.", 0)))
        override val ready = true
        override suspend fun prepare() = Result.success(Unit)
        override suspend fun act(requestJson: String, jpeg: ByteArray): Result<PilotatorReply> {
            emit("request") { put("request", Json.parseToJsonElement(requestJson)); put("jpeg", jpeg.b64()) }
            val reply = planner.act(requestJson, jpeg, provider)
            emit("plan") {
                put("model", reply.model)
                put("tokensIn", reply.tokensIn)
                put("tokensOut", reply.tokensOut)
                put("charged", reply.charged)
                put("actions", reply.plan?.summary())
                put("done", reply.plan?.done)
                put("dropped", JsonArray(reply.plan?.dropped.orEmpty().map(::JsonPrimitive)))
            }
            return Result.success(reply)
        }
    }

    suspend fun drive(
        config: JsonObject, parts: String, camera: FrameSource,
        host: String, forward: ((List<ByteArray>) -> Unit)? = null,
        hid: ((CoroutineScope) -> ControlLink)? = null,
    ) = coroutineScope {
        val job = Job(coroutineContext[Job])
        val child = CoroutineScope(coroutineContext + job)
        // TcpLink publishes Idle before its writer has flushed RESET and closed the
        // socket. Keep its teardown jobs alive until the blocking reader has exited.
        val tcpJob = if (config.str("transport") == "tcp" && !config.getValue("virtual").jsonPrimitive.boolean)
            Job(coroutineContext[Job]) else null
        val tcp = tcpJob?.let { transport ->
            TcpLink(CoroutineScope(coroutineContext + transport)).also {
                it.connect(TcpLink.Endpoint(host))
                withTimeout(10_000) { it.state.first { state -> state.isReady } }
            }
        }
        val bt = config.str("transport") == "hid"
        val link = if (bt && config.str("tier") != "b") requireNotNull(hid)(child) else Wire(tcp, bt, forward)
        check(link.state.value.isReady)
        val runner = ActionRunner(InputCoordinator(link, child), child) { action ->
            emit("action") {
                put("action", action.toString())
                if (action is Action.Point) { put("x", action.x); put("y", action.y) }
            }
        }
        val backend = Backend(config, parts)
        var request = 0
        val controller = PilotatorController({ backend }, { camera }, runner,
            scope = child, appVersion = config.str("version"), capabilities = { link.capabilities },
            screen = { "rig" }, model = { config.str("model") },
            newReqId = { config.str("prefix") + (++request).toString().padStart(6, '0') })
        val finished = CompletableDeferred<String>()
        child.launch {
            var started = false
            controller.state.collect { state ->
                when (state) {
                    is PilotatorController.State.Error -> finished.complete("error")
                    is PilotatorController.State.Idle -> if (started) finished.complete("idle")
                    is PilotatorController.State.Preview, is PilotatorController.State.NeedsConfirm -> {
                        started = true
                        if (state is PilotatorController.State.Preview && state.plan.actions.isEmpty()) {
                            finished.complete("empty")
                        } else {
                            emit("approval") { put("state", state.javaClass.simpleName) }
                            if (receive().getValue("approve").jsonPrimitive.boolean) controller.runPreview()
                            else finished.complete("declined")
                        }
                    }
                    else -> started = true
                }
            }
        }
        yield()
        try {
            controller.snap(config.str("instruction"))
            val status = finished.await()
            emit("end") { put("status", status) }
        } finally {
            controller.shutdown()
            link.disconnect()
            if (tcp != null) withTimeoutOrNull(2_000) { tcp.state.first { it == LinkState.Idle } }
            tcpJob?.complete()
            tcpJob?.join()
            job.cancelAndJoin()
        }
    }

}
