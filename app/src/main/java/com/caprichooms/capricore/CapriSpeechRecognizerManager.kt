package com.caprichooms.capricore

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import org.json.JSONObject

class CapriSpeechRecognizerManager(
    private val context: Context,
    private val prefs: CapriPrefsStore,
    private val requestMicPermission: () -> Unit,
    private val emitEvent: (JSONObject) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    @Volatile
    private var isListening = false
    private var pendingAutoSend = true

    fun startListening(autoSend: Boolean = true) {
        pendingAutoSend = autoSend
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestMicPermission()
            emitEvent(JSONObject().apply {
                put("type", "microphone.native")
                put("phase", "error")
                put("message", "Microphone permission requested. Tap Mic again once granted.")
            })
            return
        }

        mainHandler.post {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                emitEvent(JSONObject().apply {
                    put("type", "microphone.native")
                    put("phase", "error")
                    put("message", "Android speech recognition service is unavailable on this device.")
                })
                return@post
            }

            try {
                recognizer?.destroy()
                recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
                    setRecognitionListener(object : RecognitionListener {
                        override fun onReadyForSpeech(params: Bundle?) {
                            isListening = true
                            emitEvent(JSONObject().put("type", "microphone.native").put("phase", "listening"))
                        }
                        override fun onBeginningOfSpeech() {}
                        override fun onRmsChanged(rmsdB: Float) {}
                        override fun onBufferReceived(buffer: ByteArray?) {}
                        override fun onEndOfSpeech() {}
                        override fun onError(error: Int) {
                            isListening = false
                            val msg = when (error) {
                                SpeechRecognizer.ERROR_NO_MATCH -> ""
                                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> ""
                                SpeechRecognizer.ERROR_AUDIO -> "Microphone audio error."
                                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission required."
                                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech recognition network unavailable."
                                else -> "Speech recognition stopped ($error)."
                            }
                            emitEvent(JSONObject().apply {
                                put("type", "microphone.native")
                                put("phase", if (msg.isEmpty()) "stopped" else "error")
                                if (msg.isNotEmpty()) put("message", msg)
                            })
                        }
                        override fun onResults(results: Bundle?) {
                            isListening = false
                            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            val text = matches?.firstOrNull()?.trim().orEmpty()
                            emitEvent(JSONObject().apply {
                                put("type", "microphone.native")
                                put("phase", "transcript")
                                put("text", text)
                                put("autoSend", pendingAutoSend)
                            })
                        }
                        override fun onPartialResults(partialResults: Bundle?) {
                            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            val text = matches?.firstOrNull()?.trim().orEmpty()
                            if (text.isNotEmpty()) {
                                emitEvent(JSONObject().apply {
                                    put("type", "microphone.native")
                                    put("phase", "partial")
                                    put("text", text)
                                })
                            }
                        }
                        override fun onEvent(eventType: Int, params: Bundle?) {}
                    })
                }

                val lang = prefs.getConversationLanguage().ifBlank { "en" }
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                }
                recognizer?.startListening(intent)
            } catch (err: Exception) {
                isListening = false
                emitEvent(JSONObject().apply {
                    put("type", "microphone.native")
                    put("phase", "error")
                    put("message", err.message ?: "Failed to start Android SpeechRecognizer")
                })
            }
        }
    }

    fun stopListening() {
        mainHandler.post {
            isListening = false
            try {
                recognizer?.stopListening()
            } catch (_: Exception) {}
            emitEvent(JSONObject().put("type", "microphone.native").put("phase", "stopped"))
        }
    }

    fun destroy() {
        mainHandler.post {
            isListening = false
            try {
                recognizer?.destroy()
            } catch (_: Exception) {}
            recognizer = null
        }
    }
}
