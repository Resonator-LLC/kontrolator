//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  Speaker.kt
//
//  Spoken feedback for hands-free mode. `speak` suspends until the
//  utterance has finished, so the caller can keep the recogniser off
//  while the phone is talking — otherwise it hears itself.

package am.resonator.kontrolator.pilotator

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

class Speaker(context: Context) : TaskSpeaker {

    private val ready = CompletableDeferred<Boolean>()
    private val pending = mutableMapOf<String, CompletableDeferred<Unit>>()
    private val counter = AtomicInteger()

    private val tts: TextToSpeech = TextToSpeech(context) { status ->
        ready.complete(status == TextToSpeech.SUCCESS)
    }.also { engine ->
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) = finish(utteranceId)
            @Deprecated("pre-21 callback")
            override fun onError(utteranceId: String?) = finish(utteranceId)
            override fun onError(utteranceId: String?, errorCode: Int) = finish(utteranceId)
            override fun onStop(utteranceId: String?, interrupted: Boolean) = finish(utteranceId)
        })
    }

    private fun finish(id: String?) {
        synchronized(pending) { pending.remove(id) }?.complete(Unit)
    }

    /** Speaks `text` and returns once it has been heard (or could not be). */
    override suspend fun speak(text: String) {
        if (text.isBlank()) return
        if (!ready.await()) return
        val id = "kontrolator-${counter.incrementAndGet()}"
        val done = CompletableDeferred<Unit>()
        synchronized(pending) { pending[id] = done }
        tts.language = Locale.getDefault()
        val queued = tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
        if (queued != TextToSpeech.SUCCESS) {
            synchronized(pending) { pending.remove(id) }
            return
        }
        // 20 s covers any sentence the pilotator is allowed to say; never hang
        // hands-free mode on an engine that forgets to call back.
        withTimeoutOrNull(20_000) { done.await() }
    }

    override fun stop() {
        tts.stop()
        synchronized(pending) { pending.values.forEach { it.complete(Unit) }; pending.clear() }
    }

    fun shutdown() {
        stop()
        tts.shutdown()
    }
}
