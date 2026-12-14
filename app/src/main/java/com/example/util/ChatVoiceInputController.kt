package com.example.util

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Clean lifecycle-safe Turkish voice dictation controller built on Android's native
 * [SpeechRecognizer] (tr-TR) with live partial results and graceful fallback on devices
 * lacking a speech recognition service.
 */
class ChatVoiceInputController(
    private val context: Context,
    private val onFinalTranscript: (String) -> Unit,
    private val onError: (String) -> Unit = {}
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _partialText = MutableStateFlow("")
    val partialText: StateFlow<String> = _partialText.asStateFlow()

    val isAvailable: Boolean
        get() = try {
            SpeechRecognizer.isRecognitionAvailable(context.applicationContext)
        } catch (_: Exception) {
            false
        }

    fun startListening() {
        mainHandler.post {
            if (!isAvailable) {
                onError("Bu cihazda sesle yazma servisi bulunmuyor.")
                return@post
            }
            stopListeningInternal()
            try {
                val sr = SpeechRecognizer.createSpeechRecognizer(context.applicationContext)
                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        _isListening.value = true
                        _partialText.value = ""
                    }

                    override fun onBeginningOfSpeech() {
                        _isListening.value = true
                    }

                    override fun onRmsChanged(rmsdB: Float) = Unit
                    override fun onBufferReceived(buffer: ByteArray?) = Unit

                    override fun onEndOfSpeech() {
                        _isListening.value = false
                    }

                    override fun onError(error: Int) {
                        _isListening.value = false
                        val pendingPartial = _partialText.value.trim()
                        _partialText.value = ""
                        if (pendingPartial.isNotBlank() &&
                            (error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT || error == SpeechRecognizer.ERROR_NO_MATCH)
                        ) {
                            onFinalTranscript(pendingPartial)
                            return
                        }
                        val friendly = when (error) {
                            SpeechRecognizer.ERROR_AUDIO -> "Mikrofon sesi okunamadı."
                            SpeechRecognizer.ERROR_CLIENT -> null
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Sesle yazma için mikrofon izni gerekli."
                            SpeechRecognizer.ERROR_NETWORK,
                            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Ses tanıma için internet bağlantısı gerekiyor."
                            SpeechRecognizer.ERROR_NO_MATCH -> "Ses anlaşılamadı, tekrar deneyebilirsin."
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Ses tanıyıcı şu an meşgul, bir saniye sonra tekrar dene."
                            SpeechRecognizer.ERROR_SERVER -> "Ses tanıma servisi geçici olarak yanıt vermedi."
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Ses algılanmadı."
                            else -> "Sesle yazma başlatılamadı."
                        }
                        if (friendly != null) onError(friendly)
                    }

                    override fun onResults(results: Bundle?) {
                        _isListening.value = false
                        _partialText.value = ""
                        val best = results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull { it.isNotBlank() }
                            ?.trim()
                        if (!best.isNullOrBlank()) {
                            onFinalTranscript(best)
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val partial = partialResults
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull { it.isNotBlank() }
                            ?.trim()
                            .orEmpty()
                        if (partial.isNotBlank()) {
                            _partialText.value = partial
                        }
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) = Unit
                })
                recognizer = sr

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "tr-TR")
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "tr-TR")
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                }
                _isListening.value = true
                sr.startListening(intent)
            } catch (_: Exception) {
                _isListening.value = false
                _partialText.value = ""
                onError("Sesle yazma başlatılamadı.")
            }
        }
    }

    fun stopListening() {
        mainHandler.post {
            stopListeningInternal()
        }
    }

    private fun stopListeningInternal() {
        _isListening.value = false
        _partialText.value = ""
        try {
            recognizer?.stopListening()
        } catch (_: Exception) {}
        try {
            recognizer?.cancel()
        } catch (_: Exception) {}
        try {
            recognizer?.destroy()
        } catch (_: Exception) {}
        recognizer = null
    }

    fun destroy() {
        mainHandler.post {
            stopListeningInternal()
        }
    }
}
