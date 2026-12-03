package com.caprichooms.capricore

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.sin

class CapriVoiceEngine(
    private val context: Context,
    private val prefs: CapriPrefsStore,
    private val emitEvent: (JSONObject) -> Unit,
    private val onMouthSync: (Boolean, Double) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var mediaPlayer: MediaPlayer? = null
    private var pulseJob: Job? = null
    private var tts: TextToSpeech? = null
    @Volatile
    private var ttsReady = false
    private val ttsLock = Any()

    init {
        initSystemTts()
    }

    private fun initSystemTts() {
        try {
            tts = TextToSpeech(context.applicationContext) { status ->
                ttsReady = (status == TextToSpeech.SUCCESS)
                if (ttsReady) {
                    tts?.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                }
            }
        } catch (_: Exception) {
            ttsReady = false
        }
    }

    fun getAvailableAndroidVoices(): JSONObject {
        val arr = JSONArray()
        if (ttsReady) {
            try {
                val voices = tts?.voices ?: emptySet()
                voices.sortedBy { it.name }.forEach { v ->
                    arr.put(JSONObject().apply {
                        put("name", v.name)
                        put("locale", v.locale.toLanguageTag())
                        put("network", v.isNetworkConnectionRequired)
                    })
                }
            } catch (_: Exception) {}
        }
        return JSONObject().put("voices", arr)
    }

    fun speak(rawText: String, turnId: String = UUID.randomUUID().toString()) {
        val voicePrefs = prefs.getVoiceSettings()
        if (!voicePrefs.optBoolean("enabled", true)) return
        val cleanText = sanitizeForSpeech(rawText)
        if (cleanText.isBlank()) return

        val volume = (voicePrefs.optInt("volume", 100).coerceIn(0, 100)) / 100f
        if (volume <= 0.01f) return

        val apiCfg = prefs.getVoiceApiStatus()
        val provider = apiCfg.optString("provider", "android")
        val enabled = apiCfg.optBoolean("enabled", true)
        val key = prefs.getVoiceApiKey()

        scope.launch {
            stop()
            try {
                if (!enabled || provider == "android" || (key.isBlank() && !isLoopback(apiCfg.optString("baseUrl")))) {
                    speakAndroidSystem(cleanText, turnId, volume, apiCfg)
                } else {
                    val audioFile = synthesizeCloudAudio(cleanText, apiCfg, key)
                    playAudioFile(audioFile, turnId, cleanText, volume)
                }
            } catch (err: Exception) {
                emitPlayback(false, 0.0, turnId, "")
                emitEvent(JSONObject().apply {
                    put("type", "voice.warning")
                    put("turnId", turnId)
                    put("message", err.message ?: "Voice playback failed; using offline voice.")
                })
                // Fallback to offline Android System TTS so Capri still speaks
                try {
                    speakAndroidSystem(cleanText, turnId, volume, apiCfg)
                } catch (_: Exception) {}
            }
        }
    }

    fun testVoiceApiBlocking(): JSONObject {
        val apiCfg = prefs.getVoiceApiStatus()
        val provider = apiCfg.optString("provider", "android")
        val key = prefs.getVoiceApiKey()
        val volume = (prefs.getVoiceSettings().optInt("volume", 100).coerceIn(0, 100)) / 100f
        val sample = "Personal link online. All systems nominal."
        val turnId = "test_${System.currentTimeMillis()}"

        stop()
        if (provider == "android") {
            speakAndroidSystem(sample, turnId, volume.coerceAtLeast(0.4f), apiCfg)
            return JSONObject().put("nativePlayed", true).put("provider", "android")
        }
        if (key.isBlank() && !isLoopback(apiCfg.optString("baseUrl"))) {
            throw IllegalStateException("Enter an API key first.")
        }
        val audioFile = synthesizeCloudAudio(sample, apiCfg, key)
        playAudioFile(audioFile, turnId, sample, volume.coerceAtLeast(0.4f))
        return JSONObject().put("nativePlayed", true).put("provider", provider)
    }

    private fun synthesizeCloudAudio(text: String, cfg: JSONObject, apiKey: String): File {
        val provider = cfg.optString("provider", "openai")
        val baseUrl = cfg.optString("baseUrl", "https://api.openai.com/v1")
        val model = cfg.optString("model", "gpt-4o-mini-tts")
        val voice = cfg.optString("voice", "coral")
        val jsonMedia = "application/json; charset=utf-8".toMediaType()

        val request = when (provider) {
            "elevenlabs" -> {
                val safeVoiceId = URLEncoder.encode(voice.ifBlank { "21m00Tcm4TlvDq8ikWAM" }, "UTF-8")
                val url = CapriBrainClient.buildEndpoint(baseUrl, "text-to-speech/$safeVoiceId")
                val body = JSONObject().apply {
                    put("text", text)
                    put("model_id", model.ifBlank { "eleven_multilingual_v2" })
                }
                Request.Builder()
                    .url(url)
                    .post(body.toString().toRequestBody(jsonMedia))
                    .header("xi-api-key", apiKey)
                    .header("Accept", "audio/mpeg")
                    .build()
            }
            "fishaudio" -> {
                val url = CapriBrainClient.buildEndpoint(baseUrl, "tts")
                val body = JSONObject().apply {
                    put("text", text)
                    put("reference_id", voice)
                    put("format", "mp3")
                }
                val builder = Request.Builder()
                    .url(url)
                    .post(body.toString().toRequestBody(jsonMedia))
                    .header("Accept", "audio/mpeg")
                builder.header("model", if (model.isBlank() || model == "gpt-4o-mini-tts") "s2.1-pro-free" else model)
                if (apiKey.isNotBlank()) builder.header("Authorization", "Bearer $apiKey")
                builder.build()
            }
            else -> {
                val url = CapriBrainClient.buildEndpoint(baseUrl, "audio/speech")
                val body = JSONObject().apply {
                    put("model", model.ifBlank { "gpt-4o-mini-tts" })
                    put("voice", voice.ifBlank { "coral" })
                    put("input", text)
                    put("response_format", "mp3")
                }
                val builder = Request.Builder()
                    .url(url)
                    .post(body.toString().toRequestBody(jsonMedia))
                    .header("Accept", "audio/mpeg")
                if (apiKey.isNotBlank()) builder.header("Authorization", "Bearer $apiKey")
                builder.build()
            }
        }

        val outFile = File(context.cacheDir, "capri_tts_audio.mp3")
        httpClient.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                val err = resp.body?.string().orEmpty()
                throw IllegalStateException("TTS HTTP ${resp.code}: ${err.take(180)}")
            }
            val bytes = resp.body?.bytes() ?: throw IllegalStateException("Empty TTS audio response")
            if (bytes.isEmpty()) throw IllegalStateException("Empty TTS audio file")
            outFile.writeBytes(bytes)
        }
        return outFile
    }

    private fun playAudioFile(file: File, turnId: String, text: String, volume: Float) {
        val player = MediaPlayer().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            setDataSource(file.absolutePath)
            setVolume(volume, volume)
            prepare()
        }
        mediaPlayer = player
        startPulseLoop(turnId, text)
        player.setOnCompletionListener {
            emitPlayback(false, 0.0, turnId, "")
            releaseMediaPlayer()
        }
        player.setOnErrorListener { _, _, _ ->
            emitPlayback(false, 0.0, turnId, "")
            releaseMediaPlayer()
            true
        }
        player.start()
    }

    private fun speakAndroidSystem(text: String, turnId: String, volume: Float, cfg: JSONObject) {
        val engine = tts
        if (!ttsReady || engine == null) {
            throw IllegalStateException("Android System TTS is not initialized yet")
        }
        synchronized(ttsLock) {
            val pitch = cfg.optDouble("pitch", 1.0).toFloat().coerceIn(0.5f, 1.8f)
            val speed = cfg.optDouble("speed", 1.0).toFloat().coerceIn(0.5f, 2.0f)
            engine.setPitch(pitch)
            engine.setSpeechRate(speed)

            val selectedVoice = cfg.optString("systemVoice", "")
            if (selectedVoice.isNotBlank()) {
                engine.voices?.firstOrNull { it.name == selectedVoice }?.let { engine.voice = it }
            } else {
                val lang = prefs.getConversationLanguage()
                if (lang.isNotBlank()) {
                    engine.language = Locale.forLanguageTag(lang)
                }
            }

            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    startPulseLoop(turnId, text)
                }
                override fun onDone(utteranceId: String?) {
                    emitPlayback(false, 0.0, turnId, "")
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    emitPlayback(false, 0.0, turnId, "")
                }
                override fun onError(utteranceId: String?, errorCode: Int) {
                    emitPlayback(false, 0.0, turnId, "")
                }
            })

            val params = Bundle().apply {
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume)
            }
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, params, turnId)
        }
    }

    private fun startPulseLoop(turnId: String, text: String) {
        pulseJob?.cancel()
        pulseJob = scope.launch {
            var tick = 0
            while (isActive) {
                val amp = 0.42 + 0.46 * kotlin.math.abs(sin(tick * 0.58) * sin(tick * 0.23 + 0.7))
                emitPlayback(true, amp, turnId, text)
                tick++
                delay(55)
            }
        }
    }

    private fun emitPlayback(speaking: Boolean, level: Double, turnId: String, text: String) {
        if (!speaking) {
            pulseJob?.cancel()
            pulseJob = null
        }
        onMouthSync(speaking, level)
        emitEvent(JSONObject().apply {
            put("type", "voice.native.playback")
            put("speaking", speaking)
            put("level", level)
            put("turnId", turnId)
            put("text", text)
        })
    }

    fun stop() {
        pulseJob?.cancel()
        pulseJob = null
        releaseMediaPlayer()
        try {
            if (ttsReady) tts?.stop()
        } catch (_: Exception) {}
        onMouthSync(false, 0.0)
        emitEvent(JSONObject().apply {
            put("type", "voice.native.playback")
            put("speaking", false)
            put("level", 0.0)
        })
    }

    private fun releaseMediaPlayer() {
        try {
            mediaPlayer?.let {
                if (it.isPlaying) it.stop()
                it.release()
            }
        } catch (_: Exception) {}
        mediaPlayer = null
    }

    fun destroy() {
        stop()
        try {
            tts?.shutdown()
        } catch (_: Exception) {}
        tts = null
    }

    private fun isLoopback(url: String): Boolean {
        return url.startsWith("http://localhost") || url.startsWith("http://127.0.0.1") || url.startsWith("http://[::1]")
    }

    private fun sanitizeForSpeech(text: String): String {
        return text
            .replace(Regex("```[\\s\\S]*?```"), " code block ")
            .replace(Regex("[*_`#~]+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
