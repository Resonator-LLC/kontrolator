//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  SpeechListener.kt
//
//  The system speech recogniser as a flow of utterances. One session per
//  sentence; in continuous mode the next session starts as soon as one
//  ends, with a short backoff on the errors that mean "busy" rather than
//  "broken". On-device recognition when the platform offers it (API 31+),
//  the default engine otherwise — and OEM engines differ, which is why
//  every error is mapped, not assumed.

package am.resonator.kontrolator.pilotator

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import am.resonator.kontrolator.core.pilotator.SpokenTurn
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class SpeechListener(private val context: Context) : TaskListener {

    private val main = Handler(Looper.getMainLooper())

    val isAvailable: Boolean get() = SpeechRecognizer.isRecognitionAvailable(context)

    /**
     * Listens until the flow is cancelled. `continuous` restarts after every
     * utterance (hands-free); otherwise one utterance ends the flow.
     *
     * [release] makes it a HOLD-TO-TALK turn: the person decides when the
     * sentence is over, not a pause. A mid-sentence breath does not end it,
     * and when [release] turns true the recogniser is stopped so it delivers
     * what it heard.
     */
    override fun utterances(continuous: Boolean, release: StateFlow<Boolean>?): Flow<SpeechEvent> = callbackFlow {
        val hold = release != null
        if (!isAvailable) {
            trySend(SpeechEvent.Failed("No speech recogniser on this phone."))
            close()
            return@callbackFlow
        }
        val recognizer = if (Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        } else {
            SpeechRecognizer.createSpeechRecognizer(context)
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            // Conversational turn-taking: a sentence ends after a short pause,
            // not the engine's default couple of seconds of silence.
            // Held, the release ends the turn, so the pause may be long.
            val silence = if (hold) HOLD_SILENCE_MILLIS else 800L
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, silence)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, silence)
        }
        var closed = false
        var busyBackoffMillis = 300L
        var lastPartial: String? = null
        var audioRetried = false
        var released = false

        fun start() {
            if (closed) return
            try {
                recognizer.startListening(intent)
            } catch (error: SecurityException) {
                trySend(SpeechEvent.Failed("Microphone permission is missing."))
                close()
            }
        }

        fun restart(afterMillis: Long) {
            if (!continuous || closed) {
                close()
                return
            }
            main.postDelayed({ start() }, afterMillis)
        }

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                busyBackoffMillis = 300
                audioRetried = false
                trySend(SpeechEvent.Listening)
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (!text.isNullOrBlank()) {
                    lastPartial = text
                    trySend(SpeechEvent.Partial(text))
                }
            }

            override fun onResults(results: Bundle?) {
                val raw = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                val text = SpokenTurn.finalUtterance(raw, lastPartial, released)
                when {
                    text != null -> {
                        trySend(SpeechEvent.Utterance(text))
                        if (hold) close() else restart(50)
                    }
                    // Still held: the engine gave up before the person did.
                    // Keep listening rather than end a turn they are still in.
                    hold && !released -> main.postDelayed({ start() }, 50)
                    else -> {
                        trySend(SpeechEvent.Quiet("nothing recognised"))
                        if (hold) close() else restart(50)
                    }
                }
            }

            override fun onError(error: Int) {
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                        if (hold && !released) {
                            main.postDelayed({ start() }, 50)
                        } else if (hold) {
                            val text = SpokenTurn.finalUtterance(null, lastPartial, released = true)
                            trySend(if (text != null) SpeechEvent.Utterance(text) else SpeechEvent.Quiet("silence"))
                            close()
                        } else {
                            trySend(SpeechEvent.Quiet("silence"))
                            restart(50)
                        }
                    }

                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_CLIENT -> {
                        trySend(SpeechEvent.Quiet("recogniser busy"))
                        restart(busyBackoffMillis)
                        busyBackoffMillis = (busyBackoffMillis * 2).coerceAtMost(3_000)
                    }

                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                        trySend(SpeechEvent.Failed("Microphone permission is missing."))
                        close()
                    }

                    SpeechRecognizer.ERROR_AUDIO -> {
                        // Retried once before it is reported. Measured
                        // 2026-09-15 on a Redmi: the on-device engine failed
                        // to initialise with MICROPHONE_UNAVAILABLE while the
                        // previous recogniser session was still letting go of
                        // the mic, and the very next hold worked. A person
                        // should not see an error for a handover.
                        if (!audioRetried) {
                            audioRetried = true
                            main.postDelayed({ start() }, AUDIO_RETRY_MILLIS)
                        } else {
                            trySend(SpeechEvent.Failed("The microphone is unavailable."))
                            close()
                        }
                    }

                    else -> {
                        // Network / server errors on cloud engines are transient.
                        trySend(SpeechEvent.Quiet("recogniser error $error"))
                        restart(1_000)
                    }
                }
            }

            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        main.post { start() }

        if (release != null) launch {
            release.first { it }
            released = true
            main.post { if (!closed) runCatching { recognizer.stopListening() } }
        }

        awaitClose {
            closed = true
            main.post {
                runCatching { recognizer.cancel() }
                runCatching { recognizer.destroy() }
            }
        }
    }

    companion object {
        /** End-of-speech silence while held: long, because the release ends the turn. */
        const val HOLD_SILENCE_MILLIS = 10_000L

        /** How long to let a previous session release the mic before trying again. */
        const val AUDIO_RETRY_MILLIS = 400L
    }
}
