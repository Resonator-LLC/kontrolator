// SPDX-License-Identifier: Apache-2.0
package am.resonator.kontrolator.pilotator

import am.resonator.kontrolator.core.pilotator.Ids
import am.resonator.kontrolator.core.pilotator.PilotatorReply
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

interface TaskBackend {
    val ready: Boolean
    suspend fun prepare(): Result<Unit>
    suspend fun act(requestJson: String, jpeg: ByteArray): Result<PilotatorReply>
}

interface TaskSpeaker {
    suspend fun speak(text: String)
    fun stop()
    object Silent : TaskSpeaker {
        override suspend fun speak(text: String) {}
        override fun stop() {}
    }
}

interface TaskListener {
    fun utterances(continuous: Boolean, release: StateFlow<Boolean>? = null): Flow<SpeechEvent>
    object Disabled : TaskListener {
        override fun utterances(continuous: Boolean, release: StateFlow<Boolean>?) = emptyFlow<SpeechEvent>()
    }
}

sealed class SpeechEvent {
    data object Listening : SpeechEvent()
    data class Partial(val text: String) : SpeechEvent()
    data class Utterance(val text: String) : SpeechEvent()
    /** Recoverable; the listener restarts itself in continuous mode. */
    data class Quiet(val reason: String) : SpeechEvent()
    /** Not recoverable without the operator (permission, no engine). */
    data class Failed(val reason: String) : SpeechEvent()
}

/**
 * One photograph. [id] identifies it end to end — the service echoes it
 * into the plan, so a plan about a picture the phone has already replaced
 * can be recognised rather than executed. [hash] is the perceptual hash
 * used to answer "did anything change?"; it stays in memory for the length
 * of one task and never reaches disk, a log, or the wire.
 */
class Frame(
    val jpeg: ByteArray,
    val width: Int,
    val height: Int,
    val id: String = Ids.newUlid(),
    val hash: LongArray = LongArray(0),
)

fun interface FrameSource {
    suspend fun capture(): Frame
}

object FrameEncoding {
    const val MAX_BYTES = 150_000
    const val LONG_EDGE = 1568

    fun <T> encode(source: T, budget: Int = MAX_BYTES, scale: (T, Int) -> T,
                   compress: (T, Int) -> ByteArray, finish: (T, ByteArray) -> Frame): Frame {
        var bitmap = source
        for (edge in listOf(LONG_EDGE, 1280, 1024, 800, 640)) {
            bitmap = scale(bitmap, edge)
            for (quality in listOf(75, 60, 45)) {
                val bytes = compress(bitmap, quality)
                if (bytes.size <= budget) return finish(bitmap, bytes)
            }
        }
        val last = scale(bitmap, 480)
        return finish(last, compress(last, 40))
    }
}
