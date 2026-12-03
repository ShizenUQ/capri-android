    @JavascriptInterface
    fun fetchInferenceModels(requestId: String, payloadJson: String) {
        ioScope.launch {
            try {
                val payload = JSONObject(payloadJson)
                val baseUrl = payload.optString("baseUrl")
                var apiKey = payload.optString("apiKey", "").trim()
                val profileId = payload.optString("profileId", "")
                if (apiKey.isBlank() && profileId.isNotBlank()) {
                    apiKey = prefs.getBrainApiKey(profileId)
                }
                val result = brain.fetchModels(baseUrl, apiKey)
                val arr = JSONArray()
                result.models.forEach { arr.put(it) }
                val res = JSONObject().apply {
                    put("models", arr)
                    put("elapsedMs", result.elapsedMs)
                    put("baseUrl", result.baseUrl)
                }
                resolveAsync(requestId, true, res.toString())
            } catch (t: Throwable) {
                // Always answer the WebView (success or a readable error) - never leave JS waiting.
                resolveAsync(
                    requestId,
                    false,
                    JSONObject().put("error", CapriBrainClient.describeError(t)).toString()
                )
            }
        }
    }

package com.caprichooms.capricore

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.webkit.JavascriptInterface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

class CapriAndroidBridge(
    private val context: Context,
    private val prefs: CapriPrefsStore,
    private val brain: CapriBrainClient,
    private val voice: CapriVoiceEngine,
    private val speech: CapriSpeechRecognizerManager,
    private val resolveAsync: (String, Boolean, String) -> Unit,
    private val emitEvent: (JSONObject) -> Unit,
    private val onMinimize: () -> Unit,
    private val onRequestOverlayPermission: () -> Unit
) {
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @JavascriptInterface
    fun getBootstrapState(): String {
        return prefs.getBootstrapState(CapriOverlayService.isRunning).toString()
    }

    // The WebView bridge resolves methods by NAME + ARGUMENT COUNT, so a call such as
    // getInferenceStatus("{}") throws "Method not found" against a zero-arg method.
    // Every parameterless getter therefore also accepts one (ignored) payload string.
    @JavascriptInterface
    fun getBootstrapState(@Suppress("UNUSED_PARAMETER") payloadJson: String): String = getBootstrapState()

    @JavascriptInterface
    fun getInferenceStatus(@Suppress("UNUSED_PARAMETER") payloadJson: String): String = getInferenceStatus()

    @JavascriptInterface
    fun getVoiceApiStatus(@Suppress("UNUSED_PARAMETER") payloadJson: String): String = getVoiceApiStatus()

    @JavascriptInterface
    fun getAndroidTtsVoices(@Suppress("UNUSED_PARAMETER") payloadJson: String): String = getAndroidTtsVoices()

    @JavascriptInterface
    fun getPersonality(@Suppress("UNUSED_PARAMETER") payloadJson: String): String = getPersonality()

    @JavascriptInterface
    fun getSavedMemory(@Suppress("UNUSED_PARAMETER") payloadJson: String): String = getSavedMemory()

    @JavascriptInterface
    fun getMessages(@Suppress("UNUSED_PARAMETER") payloadJson: String): String = getMessages()

    @JavascriptInterface
    fun getOverlayStatus(@Suppress("UNUSED_PARAMETER") payloadJson: String): String = getOverlayStatus()

    @JavascriptInterface
    fun minimizeApp(@Suppress("UNUSED_PARAMETER") payloadJson: String) = minimizeApp()

    @JavascriptInterface
    fun sendChat(requestId: String, payloadJson: String) {
        ioScope.launch {
            try {
                val payload = JSONObject(payloadJson)
                val id = payload.optString("id").ifBlank { UUID.randomUUID().toString() }
                val text = payload.optString("text", "")
                val thinking = payload.optBoolean("thinking", false)
                val internet = payload.optBoolean("internet", false)
                brain.sendChatTurn(id, text, thinking, internet)
                resolveAsync(requestId, true, JSONObject().put("ok", true).put("id", id).toString())
            } catch (e: Exception) {
                resolveAsync(requestId, false, JSONObject().put("error", e.message ?: "Failed to send").toString())
            }
        }
    }

    @JavascriptInterface
    fun cancelTurn(payloadJson: String): String {
        val turnId = try {
            JSONObject(payloadJson).optString("id", "")
        } catch (_: Exception) { "" }
        brain.cancelTurn(turnId)
        return JSONObject().put("ok", true).toString()
    }

    @JavascriptInterface
    fun getInferenceStatus(): String = try {
        prefs.getInferenceStatus().toString()
    } catch (e: Exception) {
        // Never throw into the WebView: report an unconfigured (setup required) state instead.
        JSONObject().apply {
            put("activeId", "")
            put("profiles", JSONArray())
            put("setupRequired", true)
            put("secureStorage", true)
            put("localModel", "Cloud API")
            put("startup", JSONObject().put("skipLocalModelOnApi", true))
            put("inference", JSONObject().put("remote", true).put("setupRequired", true))
            put("error", e.message ?: "Inference status unavailable")
        }.toString()
    }

    // Encrypted draft of the API-connection form (EncryptedSharedPreferences), so tapping X
    // on Settings, rotating the phone or being killed never loses a typed key.
    @JavascriptInterface
    fun getInferenceDraft(): String = try {
        prefs.getInferenceDraft().toString()
    } catch (_: Exception) {
        "{}"
    }

    @JavascriptInterface
    fun getInferenceDraft(@Suppress("UNUSED_PARAMETER") payloadJson: String): String = getInferenceDraft()

    @JavascriptInterface
    fun saveInferenceDraft(payloadJson: String): String = try {
        prefs.saveInferenceDraft(JSONObject(payloadJson))
        JSONObject().put("ok", true).toString()
    } catch (e: Exception) {
        JSONObject().put("error", e.message ?: "Failed to save draft").toString()
    }

    @JavascriptInterface
    fun clearInferenceDraft(@Suppress("UNUSED_PARAMETER") payloadJson: String): String {
        prefs.clearInferenceDraft()
        return JSONObject().put("ok", true).toString()
    }

    @JavascriptInterface
    fun saveInferenceProfile(requestId: String, payloadJson: String) {
        ioScope.launch {
            try {
                val payload = JSONObject(payloadJson)
                val res = prefs.saveInferenceProfile(payload)
                resolveAsync(requestId, true, res.toString())
            } catch (e: Exception) {
                resolveAsync(requestId, false, JSONObject().put("error", e.message ?: "Failed to save profile").toString())
            }
        }
    }

    @JavascriptInterface
    fun useInferenceProfile(requestId: String, payloadJson: String) {
        ioScope.launch {
            try {
                val id = JSONObject(payloadJson).optString("id")
                val res = prefs.useInferenceProfile(id)
                resolveAsync(requestId, true, res.toString())
            } catch (e: Exception) {
                resolveAsync(requestId, false, JSONObject().put("error", e.message ?: "Failed to switch profile").toString())
            }
        }
    }

    @JavascriptInterface
    fun removeInferenceProfile(requestId: String, payloadJson: String) {
        ioScope.launch {
            try {
                val id = JSONObject(payloadJson).optString("id")
                val res = prefs.removeInferenceProfile(id)
                resolveAsync(requestId, true, res.toString())
            } catch (e: Exception) {
                resolveAsync(requestId, false, JSONObject().put("error", e.message ?: "Failed to remove profile").toString())
            }
        }
    }

    @JavascriptInterface
    fun testInferenceProfile(requestId: String, payloadJson: String) {
        ioScope.launch {
            try {
                val id = JSONObject(payloadJson).optString("id")
                val elapsedMs = brain.testProfile(id)
                resolveAsync(requestId, true, JSONObject().put("elapsedMs", elapsedMs).toString())
            } catch (e: Exception) {
                resolveAsync(requestId, false, JSONObject().put("error", e.message ?: "Connection failed").toString())
            }
        }
    }

    @JavascriptInterface
    fun fetchInferenceModels(requestId: String, payloadJson: String) {
        ioScope.launch {
            try {
                val payload = JSONObject(payloadJson)
                val baseUrl = payload.optString("baseUrl")
                var apiKey = payload.optString("apiKey", "").trim()
                val profileId = payload.optString("profileId", "")
                if (apiKey.isBlank() && profileId.isNotBlank()) {
                    apiKey = prefs.getBrainApiKey(profileId)
                }
                val result = brain.fetchModels(baseUrl, apiKey)
                val arr = JSONArray()
                result.models.forEach { arr.put(it) }
                val res = JSONObject().apply {
                    put("models", arr)
                    put("elapsedMs", result.elapsedMs)
                }
                resolveAsync(requestId, true, res.toString())
            } catch (e: Exception) {
                resolveAsync(requestId, false, JSONObject().put("error", e.message ?: "Could not verify key").toString())
            }
        }
    }

    @JavascriptInterface
    fun getVoiceApiStatus(): String = prefs.getVoiceApiStatus().toString()

    @JavascriptInterface
    fun saveVoiceApi(requestId: String, payloadJson: String) {
        ioScope.launch {
            try {
                val res = prefs.saveVoiceApi(JSONObject(payloadJson))
                resolveAsync(requestId, true, res.toString())
            } catch (e: Exception) {
                resolveAsync(requestId, false, JSONObject().put("error", e.message ?: "Failed to save voice API").toString())
            }
        }
    }

    @JavascriptInterface
    fun testVoiceApi(requestId: String, payloadJson: String) {
        ioScope.launch {
            try {
                val res = voice.testVoiceApiBlocking()
                resolveAsync(requestId, true, res.toString())
            } catch (e: Exception) {
                resolveAsync(requestId, false, JSONObject().put("error", e.message ?: "Voice test failed").toString())
            }
        }
    }

    @JavascriptInterface
    fun removeVoiceApi(requestId: String, payloadJson: String) {
        ioScope.launch {
            try {
                val res = prefs.removeVoiceApi()
                resolveAsync(requestId, true, res.toString())
            } catch (e: Exception) {
                resolveAsync(requestId, false, JSONObject().put("error", e.message ?: "Failed to remove voice API").toString())
            }
        }
    }

    @JavascriptInterface
    fun getAndroidTtsVoices(): String = voice.getAvailableAndroidVoices().toString()

    @JavascriptInterface
    fun setVoiceEnabled(payloadJson: String): String {
        val enabled = JSONObject(payloadJson).optBoolean("enabled", true)
        if (!enabled) voice.stop()
        return prefs.setVoiceEnabled(enabled).toString()
    }

    @JavascriptInterface
    fun setVoiceVolume(payloadJson: String): String {
        val volume = JSONObject(payloadJson).optInt("volume", 100)
        return prefs.setVoiceVolume(volume).toString()
    }

    @JavascriptInterface
    fun stopVoice(payloadJson: String): String {
        voice.stop()
        return JSONObject().put("ok", true).toString()
    }

    @JavascriptInterface
    fun startSpeechRecognition(requestId: String, payloadJson: String) {
        speech.startListening(autoSend = true)
        resolveAsync(requestId, true, JSONObject().put("sessionId", "android-sr").put("ok", true).toString())
    }

    @JavascriptInterface
    fun stopSpeechRecognition(payloadJson: String): String {
        speech.stopListening()
        return JSONObject().put("ok", true).toString()
    }

    @JavascriptInterface
    fun savePreference(payloadJson: String): String {
        val obj = JSONObject(payloadJson)
        val key = obj.optString("key")
        val value = obj.opt("value")
        return prefs.savePreference(key, value).toString()
    }

    @JavascriptInterface
    fun setSkillConfig(payloadJson: String): String {
        prefs.setSkillConfig(JSONObject(payloadJson))
        return JSONObject().put("ok", true).toString()
    }

    @JavascriptInterface
    fun saveCompanionSettings(payloadJson: String): String {
        return prefs.saveCompanionSettings(JSONObject(payloadJson)).toString()
    }

    @JavascriptInterface
    fun getPersonality(): String = prefs.getPersonality().toString()

    @JavascriptInterface
    fun savePersonality(payloadJson: String): String {
        val text = JSONObject(payloadJson).optString("text", "")
        return prefs.savePersonality(text).toString()
    }

    @JavascriptInterface
    fun getSavedMemory(): String = prefs.getSavedMemory().toString()

    @JavascriptInterface
    fun changeSavedMemory(payloadJson: String): String {
        return prefs.changeSavedMemory(JSONObject(payloadJson)).toString()
    }

    @JavascriptInterface
    fun resetContext(payloadJson: String): String {
        prefs.clearMessages()
        emitEvent(JSONObject().put("type", "conversation.cleared"))
        return JSONObject().put("ok", true).toString()
    }

    @JavascriptInterface
    fun resetMemory(payloadJson: String): String {
        prefs.clearSavedMemory()
        return JSONObject().put("ok", true).toString()
    }

    @JavascriptInterface
    fun getMessages(): String = prefs.getMessages().toString()

    @JavascriptInterface
    fun resetSettings(payloadJson: String): String = prefs.resetSettings().toString()

    @JavascriptInterface
    fun timeAction(payloadJson: String): String {
        val req = JSONObject(payloadJson)
        val action = req.optString("action", "list")
        val payload = req.optJSONObject("payload") ?: JSONObject()
        val arr = prefs.getTimeObjects()
        when (action) {
            "create", "start" -> {
                val id = UUID.randomUUID().toString()
                val kind = payload.optString("kind", "timer")
                val durationMs = payload.optLong("durationMs", 60_000L)
                val now = System.currentTimeMillis()
                arr.put(JSONObject().apply {
                    put("id", id)
                    put("kind", kind)
                    put("title", payload.optString("title", ""))
                    put("state", "running")
                    put("startedAt", now)
                    put("elapsedMs", 0L)
                    put("durationMs", durationMs)
                    put("dueAt", if (kind == "stopwatch") 0L else now + durationMs)
                })
                prefs.saveTimeObjects(arr)
            }
            "pause", "resume", "reset", "cancel", "acknowledge" -> {
                val targetId = payload.optString("id", req.optString("id", ""))
                val now = System.currentTimeMillis()
                val next = JSONArray()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (o.optString("id") == targetId) {
                        when (action) {
                            "pause" -> {
                                o.put("elapsedMs", o.optLong("elapsedMs", 0L) + (now - o.optLong("startedAt", now)))
                                o.put("state", "paused")
                                next.put(o)
                            }
                            "resume" -> {
                                o.put("startedAt", now)
                                o.put("state", "running")
                                next.put(o)
                            }
                            "reset" -> {
                                o.put("elapsedMs", 0L)
                                o.put("startedAt", now)
                                next.put(o)
                            }
                            // cancel / acknowledge removes from active list
                        }
                    } else {
                        next.put(o)
                    }
                }
                prefs.saveTimeObjects(next)
                emitEvent(JSONObject().put("type", "time.changed").put("objects", next))
                return next.toString()
            }
        }
        emitEvent(JSONObject().put("type", "time.changed").put("objects", arr))
        return arr.toString()
    }

    @JavascriptInterface
    fun getOverlayStatus(): String {
        val cfg = prefs.getOverlayConfig()
        return JSONObject().apply {
            put("active", CapriOverlayService.isRunning)
            put("hasPermission", Settings.canDrawOverlays(context))
            put("locked", cfg.optBoolean("locked", false))
            put("edgeDock", cfg.optBoolean("edgeDock", true))
        }.toString()
    }

    @JavascriptInterface
    fun setOverlayConfig(payloadJson: String): String {
        val updated = prefs.setOverlayConfig(JSONObject(payloadJson))
        CapriOverlayService.updateConfig(
            context,
            locked = updated.optBoolean("locked", false),
            edgeDock = updated.optBoolean("edgeDock", true)
        )
        return updated.toString()
    }

    @JavascriptInterface
    fun requestOverlayPermission(payloadJson: String): String {
        onRequestOverlayPermission()
        return JSONObject().put("ok", true).toString()
    }

    @JavascriptInterface
    fun toggleFloatingOverlay(requestId: String, payloadJson: String) {
        val req = try { JSONObject(payloadJson) } catch (_: Exception) { JSONObject() }
        val enable = req.optBoolean("enabled", !CapriOverlayService.isRunning)
        try {
            if (enable && !Settings.canDrawOverlays(context)) {
                onRequestOverlayPermission()
                resolveAsync(
                    requestId,
                    true,
                    JSONObject().put("active", false).put("needsPermission", true).toString()
                )
                return
            }
            if (enable) {
                CapriOverlayService.start(context)
            } else {
                CapriOverlayService.stop(context)
            }
            resolveAsync(
                requestId,
                true,
                JSONObject().put("active", enable).put("needsPermission", false).toString()
            )
        } catch (e: Exception) {
            resolveAsync(
                requestId,
                false,
                JSONObject().put("error", e.message ?: "Could not start the floating overlay").toString()
            )
        }
    }

    @JavascriptInterface
    fun setOverlayFrame(frameId: String) {
        CapriOverlayService.updateFrame(frameId)
    }

    @JavascriptInterface
    fun setOverlayMouth(shape: String) {
        CapriOverlayService.updateMouthShape(shape)
    }

    @JavascriptInterface
    fun setOverlaySpeech(text: String) {
        CapriOverlayService.updateSpeechBubble(text)
    }

    @JavascriptInterface
    fun triggerTapReaction(payloadJson: String) {
        try {
            val obj = JSONObject(payloadJson)
            val headpat = obj.optBoolean("headpat", false)
            if (headpat) {
                CapriOverlayService.triggerHeadpat()
            } else {
                CapriOverlayService.triggerLightningTeleport()
            }
        } catch (_: Exception) {}
    }

    @JavascriptInterface
    fun openExternalUrl(url: String) {
        try {
            if (!url.startsWith("https://") && !url.startsWith("http://")) return
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {}
    }

    @JavascriptInterface
    fun minimizeApp() {
        onMinimize()
    }
}
