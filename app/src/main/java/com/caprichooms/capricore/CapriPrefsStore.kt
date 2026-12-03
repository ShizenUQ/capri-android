package com.caprichooms.capricore

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

class CapriPrefsStore(private val context: Context) {

    private val stateFile = File(context.filesDir, "capricore_state.json")
    private val lock = Any()

    private val secretPrefs: SharedPreferences by lazy {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            "capricore_secure_keys",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    private var cachedState: JSONObject? = null

    private fun readDefaultPersonality(): String {
        return try {
            context.assets.open("PERSONALITY.md").bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            "You are Capri, a cyberpunk personal companion. Speak in the first person, naturally and concisely."
        }
    }

    private fun defaultState(): JSONObject {
        val defaultCompanion = JSONObject().apply {
            put("windowLayout", "vertical")
            put("expandOnReply", true)
            put("replyAutoHide", false)
            put("replyAutoHideSeconds", 18)
            put("glitchEnabled", true)
            put("glitchStrength", 55)
            put("glitchIntervalSeconds", 35)
            put("glitchEvents", true)
            put("floatEnabled", true)
            put("floatAmplitude", 6)
            put("floatPeriodSeconds", 11)
            put("teleportStyle", "lightning")
            put("teleportColor", "#ff3c68")
            put("teleportSound", "spark")
            put("memoryMonitor", false)
            put("processGraphs", false)
            put("interfaceTheme", JSONObject().apply {
                put("preset", "capri")
                put("hue", 174)
                put("saturation", 84)
                put("backgroundHue", 174)
                put("backgroundSaturation", 40)
                put("backgroundBrightness", 8)
                put("panelHue", JSONObject.NULL)
                put("panelSaturation", JSONObject.NULL)
            })
        }

        val defaultVoiceApi = JSONObject().apply {
            put("enabled", true)
            put("provider", "android")
            put("baseUrl", "https://localhost/android-tts")
            put("model", "system-tts")
            put("voice", "default")
            put("systemVoice", "")
            put("pitch", 1.0)
            put("speed", 1.0)
        }

        val defaultVoice = JSONObject().apply {
            put("enabled", true)
            put("volume", 100)
            put("ready", true)
            put("language", "en")
            put("error", JSONObject.NULL)
        }

        val defaultLanguages = JSONObject().apply {
            put("interface", "en")
            put("conversation", "en")
            put("customConversation", "")
            put("recognition", "follow")
            put("speech", "follow")
            put("autoDetect", false)
        }

        val defaultSkills = JSONObject().apply {
            put("capri.avatar-interaction", JSONObject().put("enabled", true).put("showButton", true))
            put("capri.attachment-viewer", JSONObject().put("enabled", false).put("showButton", false))
            put("capri.microphone", JSONObject().put("enabled", true).put("showButton", true))
            put("capri.voice-output", JSONObject().put("enabled", true).put("showButton", true))
            put("capri.reasoning", JSONObject().put("enabled", false).put("showButton", true).put("showComposer", true).put("effort", "medium"))
            put("capri.web-search", JSONObject().put("enabled", false).put("showButton", true).put("showComposer", true))
            put("capri.timers", JSONObject().put("enabled", true).put("showButton", true))
            put("capri.owner-memory", JSONObject().put("enabled", true).put("showButton", false).put("automatic", true))
        }

        return JSONObject().apply {
            put("profiles", JSONArray())
            put("activeProfileId", "")
            put("messages", JSONArray())
            put("savedMemory", JSONArray())
            put("personalityText", readDefaultPersonality())
            put("communicationStyle", "neutral")
            put("companion", defaultCompanion)
            put("voiceApi", defaultVoiceApi)
            put("voice", defaultVoice)
            put("voiceEffects", JSONObject().apply {
                put("enabled", false)
                put("preset", "clean")
                put("intensity", 40)
                put("mix", 25)
                put("reverb", 0)
                put("delay", 0)
                put("filter", 0)
                put("glitch", 0)
                put("electronicMix", 0)
                put("carrierHz", 60)
            })
            put("speech", JSONObject().put("trailingSilenceSeconds", 1).put("microphoneGain", 100))
            put("languages", defaultLanguages)
            put("dimming", JSONObject().put("enabled", false).put("level", 35).put("softness", 140))
            put("avatarLayout", JSONObject().put("x", 0.5).put("y", 1.0).put("zoom", 1.0).put("framing", "full"))
            put("avatarId", "neutral")
            put("presencePinned", true)
            put("skills", defaultSkills)
            put("timeObjects", JSONArray())
            put("initiative", JSONObject().apply {
                put("level", "off")
                put("hourlyLimit", JSONObject.NULL)
                put("quietStart", 23)
                put("quietEnd", 8)
                put("quietHoursEnabled", false)
                put("spontaneous", true)
                put("returnReactions", false)
                put("appReactions", false)
                put("screenComments", false)
                put("watchTogether", false)
                put("excludedApps", JSONArray())
            })
            put("overlayConfig", JSONObject().put("locked", false).put("edgeDock", true))
        }
    }

    private fun loadStateLocked(): JSONObject {
        cachedState?.let { return it }
        val loaded = if (stateFile.exists()) {
            try {
                JSONObject(stateFile.readText())
            } catch (_: Exception) {
                defaultState()
            }
        } else {
            defaultState()
        }
        val def = defaultState()
        val keys = def.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (!loaded.has(k)) loaded.put(k, def.get(k))
        }
        sanitizeLoadedStateLocked(loaded)
        cachedState = loaded
        return loaded
    }


    private fun sanitizeLoadedStateLocked(state: JSONObject) {
        val companion = state.optJSONObject("companion") ?: return
        val amp = companion.optDouble("floatAmplitude", 6.0)
        companion.put("floatAmplitude", amp.toInt().coerceIn(0, 24))
        val theme = companion.optJSONObject("interfaceTheme")
        if (theme != null) {
            val brightness = theme.optInt("backgroundBrightness", 8)
            if (brightness < 4 || brightness > 20) {
                theme.put("backgroundBrightness", 8)
            }
            if (!theme.has("hue")) theme.put("hue", 174)
            if (!theme.has("saturation")) theme.put("saturation", 84)
            if (!theme.has("panelHue")) theme.put("panelHue", JSONObject.NULL)
            if (!theme.has("panelSaturation")) theme.put("panelSaturation", JSONObject.NULL)
        }
        val speech = state.optJSONObject("speech")
        if (speech != null) {
            if (speech.has("pauseSeconds")) {
                val sec = speech.optDouble("pauseSeconds", 1.0).coerceIn(0.5, 5.0)
                speech.remove("pauseSeconds")
                if (!speech.has("trailingSilenceSeconds")) {
                    speech.put("trailingSilenceSeconds", sec)
                }
            }
            if (!speech.has("trailingSilenceSeconds")) speech.put("trailingSilenceSeconds", 1)
            if (!speech.has("microphoneGain")) speech.put("microphoneGain", 100)
        }
        val layout = state.optJSONObject("avatarLayout")
        if (layout != null && layout.optString("framing", "") == "face") {
            layout.put("framing", "full")
        }
        val initiative = state.optJSONObject("initiative")
        if (initiative != null && !initiative.has("excludedApps")) {
            initiative.put("excludedApps", JSONArray())
        }
    }

    private fun saveStateLocked(state: JSONObject) {
        cachedState = state
        stateFile.writeText(state.toString())
    }

    fun getBrainApiKey(profileId: String): String {
        if (profileId.isBlank()) return ""
        return secretPrefs.getString("brain_key_$profileId", "") ?: ""
    }

    fun setBrainApiKey(profileId: String, apiKey: String) {
        if (profileId.isBlank()) return
        if (apiKey.isBlank()) {
            secretPrefs.edit().remove("brain_key_$profileId").apply()
        } else {
            secretPrefs.edit().putString("brain_key_$profileId", apiKey.trim()).apply()
        }
    }

    fun removeBrainApiKey(profileId: String) {
        if (profileId.isBlank()) return
        secretPrefs.edit().remove("brain_key_$profileId").apply()
    }

    private val draftKey = "inference_draft_v1"

    /** API form draft (may contain a typed, not-yet-saved key): kept only in EncryptedSharedPreferences. */
    fun getInferenceDraft(): JSONObject {
        val raw = secretPrefs.getString(draftKey, "") ?: ""
        return try { if (raw.isBlank()) JSONObject() else JSONObject(raw) } catch (_: Exception) { JSONObject() }
    }

    fun saveInferenceDraft(draft: JSONObject) {
        secretPrefs.edit().putString(draftKey, draft.toString()).apply()
    }

    fun clearInferenceDraft() {
        secretPrefs.edit().remove(draftKey).apply()
    }

    fun getVoiceApiKey(): String {
        return secretPrefs.getString("voice_api_key", "") ?: ""
    }

    fun setVoiceApiKey(apiKey: String) {
        if (apiKey.isBlank()) {
            secretPrefs.edit().remove("voice_api_key").apply()
        } else {
            secretPrefs.edit().putString("voice_api_key", apiKey.trim()).apply()
        }
    }

    fun getBootstrapState(overlayActive: Boolean): JSONObject = synchronized(lock) {
        val state = loadStateLocked()
        val inference = buildInferenceSummaryLocked(state)
        return JSONObject().apply {
            put("avatar", JSONObject().put("id", state.optString("avatarId", "neutral")).put("revision", 1))
            put("avatarLayout", state.optJSONObject("avatarLayout"))
            put("companion", state.optJSONObject("companion"))
            put("messages", state.optJSONArray("messages"))
            put("inference", inference)
            put("voice", state.optJSONObject("voice"))
            put("voiceEffects", state.optJSONObject("voiceEffects"))
            put("speech", state.optJSONObject("speech"))
            put("languages", state.optJSONObject("languages"))
            put("dimming", state.optJSONObject("dimming"))
            put("skills", state.optJSONObject("skills"))
            put("presencePinned", state.optBoolean("presencePinned", true))
            put("time", state.optJSONArray("timeObjects"))
            put("initiative", state.optJSONObject("initiative"))
            put("overlayActive", overlayActive)
            put("thinking", JSONObject().put("enabled", state.optJSONObject("skills")?.optJSONObject("capri.reasoning")?.optBoolean("enabled", false) ?: false))
            put("internet", JSONObject().put("enabled", state.optJSONObject("skills")?.optJSONObject("capri.web-search")?.optBoolean("enabled", false) ?: false))
            put("backend", JSONObject().put("phase", "ready").put("message", if (inference.optBoolean("setupRequired", true)) "Add API Key in Settings" else "Connected"))
        }
    }

    private fun buildInferenceSummaryLocked(state: JSONObject): JSONObject {
        val activeId = state.optString("activeProfileId", "")
        val profiles = state.optJSONArray("profiles") ?: JSONArray()
        var active: JSONObject? = null
        for (i in 0 until profiles.length()) {
            val p = profiles.optJSONObject(i) ?: continue
            if (p.optString("id") == activeId) {
                active = p
                break
            }
        }
        if (active == null && profiles.length() > 0) {
            active = profiles.optJSONObject(0)
            if (active != null) state.put("activeProfileId", active.optString("id"))
        }
        return if (active != null) {
            val baseUrl = active.optString("baseUrl", "https://generativelanguage.googleapis.com/v1beta/openai")
            val host = try { java.net.URI(baseUrl).host ?: baseUrl } catch (_: Exception) { baseUrl }
            val hasKey = getBrainApiKey(active.optString("id")).isNotBlank()
            JSONObject().apply {
                put("remote", true)
                put("setupRequired", !hasKey && !baseUrl.startsWith("http://127.0.0.1") && !baseUrl.startsWith("http://localhost"))
                put("model", active.optString("model", "gemini-3.5-flash-lite"))
                put("providerHost", host)
                put("vision", active.optBoolean("vision", false))
                put("tools", active.optBoolean("tools", true))
            }
        } else {
            JSONObject().apply {
                put("remote", true)
                put("setupRequired", true)
                put("model", "gemini-3.5-flash-lite")
                put("providerHost", "generativelanguage.googleapis.com")
                put("vision", false)
                put("tools", true)
            }
        }
    }

    fun getInferenceStatus(): JSONObject = synchronized(lock) {
        val state = loadStateLocked()
        val rawProfiles = state.optJSONArray("profiles") ?: JSONArray()
        val outProfiles = JSONArray()
        for (i in 0 until rawProfiles.length()) {
            val p = rawProfiles.optJSONObject(i) ?: continue
            val id = p.optString("id")
            outProfiles.put(JSONObject(p.toString()).apply {
                put("hasKey", getBrainApiKey(id).isNotBlank())
                put("canConnect", getBrainApiKey(id).isNotBlank() || optString("baseUrl").startsWith("http://127.0.0.1") || optString("baseUrl").startsWith("http://localhost"))
            })
        }
        return JSONObject().apply {
            put("activeId", state.optString("activeProfileId", ""))
            put("profiles", outProfiles)
            put("setupRequired", buildInferenceSummaryLocked(state).optBoolean("setupRequired", true))
            put("secureStorage", true)
            put("localModel", "Cloud API")
            put("startup", JSONObject().put("skipLocalModelOnApi", true))
            put("inference", buildInferenceSummaryLocked(state))
        }
    }

    fun saveInferenceProfile(payload: JSONObject): JSONObject = synchronized(lock) {
        val state = loadStateLocked()
        val profiles = state.optJSONArray("profiles") ?: JSONArray()
        val settings = payload.optJSONObject("settings") ?: JSONObject()
        val id = payload.optString("id").takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val rawKey = payload.optString("key", "").trim()
        val normalizedUrl = CapriBrainClient.normalizeOpenAiBaseUrl(settings.optString("baseUrl", "https://generativelanguage.googleapis.com/v1beta/openai"))

        val profileObj = JSONObject().apply {
            put("id", id)
            put("name", payload.optString("name", "").trim())
            put("baseUrl", normalizedUrl)
            put("model", settings.optString("model", "gemini-3.5-flash-lite").trim().ifBlank { "gemini-3.5-flash-lite" })
            put("vision", settings.optBoolean("vision", false))
            put("tools", settings.optBoolean("tools", true))
            put("contextTokens", settings.optInt("contextTokens", 32768))
            put("enabled", true)
        }

        if (rawKey.isNotBlank()) {
            setBrainApiKey(id, rawKey)
        }

        var replaced = false
        val updated = JSONArray()
        for (i in 0 until profiles.length()) {
            val existing = profiles.optJSONObject(i) ?: continue
            if (existing.optString("id") == id) {
                updated.put(profileObj)
                replaced = true
            } else {
                updated.put(existing)
            }
        }
        if (!replaced) updated.put(profileObj)

        state.put("profiles", updated)
        if (state.optString("activeProfileId").isBlank() || !replaced) {
            state.put("activeProfileId", id)
        }
        saveStateLocked(state)
        return getInferenceStatus()
    }

    fun useInferenceProfile(id: String): JSONObject = synchronized(lock) {
        val state = loadStateLocked()
        state.put("activeProfileId", id)
        saveStateLocked(state)
        return getInferenceStatus()
    }

    fun removeInferenceProfile(id: String): JSONObject = synchronized(lock) {
        val state = loadStateLocked()
        val profiles = state.optJSONArray("profiles") ?: JSONArray()
        val next = JSONArray()
        for (i in 0 until profiles.length()) {
            val p = profiles.optJSONObject(i) ?: continue
            if (p.optString("id") != id) next.put(p)
        }
        removeBrainApiKey(id)
        state.put("profiles", next)
        if (state.optString("activeProfileId") == id) {
            state.put("activeProfileId", next.optJSONObject(0)?.optString("id") ?: "")
        }
        saveStateLocked(state)
        return getInferenceStatus()
    }

    fun getActiveProfile(): Pair<JSONObject?, String> = synchronized(lock) {
        val state = loadStateLocked()
        val activeId = state.optString("activeProfileId", "")
        val profiles = state.optJSONArray("profiles") ?: JSONArray()
        for (i in 0 until profiles.length()) {
            val p = profiles.optJSONObject(i) ?: continue
            if (p.optString("id") == activeId) {
                return Pair(p, getBrainApiKey(activeId))
            }
        }
        val first = profiles.optJSONObject(0)
        return if (first != null) Pair(first, getBrainApiKey(first.optString("id"))) else Pair(null, "")
    }

    fun getProfileById(id: String): Pair<JSONObject?, String> = synchronized(lock) {
        val state = loadStateLocked()
        val profiles = state.optJSONArray("profiles") ?: JSONArray()
        for (i in 0 until profiles.length()) {
            val p = profiles.optJSONObject(i) ?: continue
            if (p.optString("id") == id) return Pair(p, getBrainApiKey(id))
        }
        return Pair(null, "")
    }

    fun getVoiceApiStatus(): JSONObject = synchronized(lock) {
        val state = loadStateLocked()
        val v = state.optJSONObject("voiceApi") ?: JSONObject()
        val provider = v.optString("provider", "android")
        return JSONObject(v.toString()).apply {
            put("hasKey", getVoiceApiKey().isNotBlank())
            put("loadError", false)
            put("voice", state.optJSONObject("voice"))
            if (provider == "android") {
                put("enabled", v.optBoolean("enabled", true))
            }
        }
    }

    fun saveVoiceApi(payload: JSONObject): JSONObject = synchronized(lock) {
        val state = loadStateLocked()
        val settings = payload.optJSONObject("settings") ?: JSONObject()
        val rawKey = payload.optString("key", "").trim()
        if (rawKey.isNotBlank()) {
            setVoiceApiKey(rawKey)
        }
        val prev = state.optJSONObject("voiceApi") ?: JSONObject()
        val next = JSONObject().apply {
            put("enabled", settings.optBoolean("enabled", prev.optBoolean("enabled", true)))
            put("provider", settings.optString("provider", prev.optString("provider", "android")))
            put("baseUrl", CapriBrainClient.normalizeOpenAiBaseUrl(settings.optString("baseUrl", prev.optString("baseUrl", "https://api.openai.com/v1"))))
            put("model", settings.optString("model", prev.optString("model", "gpt-4o-mini-tts")))
            put("voice", settings.optString("voice", prev.optString("voice", "coral")))
            put("systemVoice", settings.optString("systemVoice", prev.optString("systemVoice", "")))
            put("pitch", settings.optDouble("pitch", prev.optDouble("pitch", 1.0)))
            put("speed", settings.optDouble("speed", prev.optDouble("speed", 1.0)))
        }
        state.put("voiceApi", next)
        saveStateLocked(state)
        return getVoiceApiStatus()
    }

    fun removeVoiceApi(): JSONObject = synchronized(lock) {
        val state = loadStateLocked()
        setVoiceApiKey("")
        state.put("voiceApi", JSONObject().apply {
            put("enabled", true)
            put("provider", "android")
            put("baseUrl", "https://localhost/android-tts")
            put("model", "system-tts")
            put("voice", "default")
            put("systemVoice", "")
            put("pitch", 1.0)
            put("speed", 1.0)
        })
        saveStateLocked(state)
        return getVoiceApiStatus()
    }

    fun setVoiceEnabled(enabled: Boolean): JSONObject = synchronized(lock) {
        val state = loadStateLocked()
        val voice = state.optJSONObject("voice") ?: JSONObject()
        voice.put("enabled", enabled)
        state.put("voice", voice)
        saveStateLocked(state)
        return JSONObject(voice.toString())
    }

    fun setVoiceVolume(volume: Int): JSONObject = synchronized(lock) {
        val state = loadStateLocked()
        val voice = state.optJSONObject("voice") ?: JSONObject()
        voice.put("volume", volume.coerceIn(0, 100))
        state.put("voice", voice)
        saveStateLocked(state)
        return JSONObject(voice.toString())
    }

    fun getVoiceSettings(): JSONObject = synchronized(lock) {
        JSONObject((loadStateLocked().optJSONObject("voice") ?: JSONObject()).toString())
    }

    fun getMessages(): JSONArray = synchronized(lock) {
        JSONArray((loadStateLocked().optJSONArray("messages") ?: JSONArray()).toString())
    }

    fun appendOrUpdateMessage(message: JSONObject) = synchronized(lock) {
        val state = loadStateLocked()
        val arr = state.optJSONArray("messages") ?: JSONArray()
        val msgId = message.optString("id")
        var updated = false
        for (i in 0 until arr.length()) {
            if (arr.optJSONObject(i)?.optString("id") == msgId) {
                arr.put(i, message)
                updated = true
                break
            }
        }
        if (!updated) arr.put(message)
        // Trim to last 200 messages
        val trimmed = if (arr.length() > 200) {
            JSONArray().apply {
                for (i in (arr.length() - 200) until arr.length()) put(arr.get(i))
            }
        } else arr
        state.put("messages", trimmed)
        saveStateLocked(state)
    }

    fun clearMessages() = synchronized(lock) {
        val state = loadStateLocked()
        state.put("messages", JSONArray())
        saveStateLocked(state)
    }

    fun getPersonality(): JSONObject = synchronized(lock) {
        val state = loadStateLocked()
        return JSONObject().apply {
            put("text", state.optString("personalityText", readDefaultPersonality()))
            put("communicationStyle", state.optString("communicationStyle", "neutral"))
        }
    }

    fun savePersonality(text: String): JSONObject = synchronized(lock) {
        val state = loadStateLocked()
        state.put("personalityText", text)
        saveStateLocked(state)
        return JSONObject().put("text", text)
    }

    fun getSavedMemory(): JSONObject = synchronized(lock) {
        val state = loadStateLocked()
        return JSONObject().put("items", state.optJSONArray("savedMemory") ?: JSONArray())
    }

    fun changeSavedMemory(change: JSONObject): JSONObject = synchronized(lock) {
        val state = loadStateLocked()
        val items = state.optJSONArray("savedMemory") ?: JSONArray()
        when (change.optString("op")) {
            "add" -> {
                val text = change.optString("text").trim()
                if (text.isNotBlank()) {
                    items.put(JSONObject().apply {
                        put("id", UUID.randomUUID().toString())
                        put("text", text)
                        put("createdAt", System.currentTimeMillis())
                    })
                }
            }
            "remove", "delete" -> {
                val id = change.optString("id")
                val next = JSONArray()
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i) ?: continue
                    if (item.optString("id") != id) next.put(item)
                }
                state.put("savedMemory", next)
                saveStateLocked(state)
                return JSONObject().put("items", next)
            }
            "clear" -> {
                state.put("savedMemory", JSONArray())
                saveStateLocked(state)
                return JSONObject().put("items", JSONArray())
            }
        }
        state.put("savedMemory", items)
        saveStateLocked(state)
        return JSONObject().put("items", items)
    }

    fun clearSavedMemory() = synchronized(lock) {
        val state = loadStateLocked()
        state.put("savedMemory", JSONArray())
        saveStateLocked(state)
    }

    fun saveCompanionSettings(value: JSONObject): JSONObject = synchronized(lock) {
        val state = loadStateLocked()
        state.put("companion", value)
        saveStateLocked(state)
        return JSONObject().put("settings", value).put("revision", System.currentTimeMillis().toString())
    }

    fun savePreference(key: String, value: Any?): JSONObject = synchronized(lock) {
        val state = loadStateLocked()
        state.put(key, value)
        saveStateLocked(state)
        return JSONObject().put("ok", true).put("revision", System.currentTimeMillis().toString())
    }

    fun setSkillConfig(payload: JSONObject) = synchronized(lock) {
        val state = loadStateLocked()
        val skills = state.optJSONObject("skills") ?: JSONObject()
        val id = payload.optString("id")
        if (id.isNotBlank()) {
            val current = skills.optJSONObject(id) ?: JSONObject()
            val keys = payload.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (k != "id") current.put(k, payload.get(k))
            }
            skills.put(id, current)
            state.put("skills", skills)
            saveStateLocked(state)
        }
    }

    fun getOverlayConfig(): JSONObject = synchronized(lock) {
        JSONObject((loadStateLocked().optJSONObject("overlayConfig") ?: JSONObject()).toString())
    }

    fun setOverlayConfig(cfg: JSONObject): JSONObject = synchronized(lock) {
        val state = loadStateLocked()
        val cur = state.optJSONObject("overlayConfig") ?: JSONObject()
        val keys = cfg.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            cur.put(k, cfg.get(k))
        }
        state.put("overlayConfig", cur)
        saveStateLocked(state)
        return JSONObject(cur.toString())
    }

    fun resetSettings(): JSONObject = synchronized(lock) {
        val state = loadStateLocked()
        val def = defaultState()
        state.put("companion", def.getJSONObject("companion"))
        state.put("dimming", def.getJSONObject("dimming"))
        state.put("avatarLayout", def.getJSONObject("avatarLayout"))
        saveStateLocked(state)
        return JSONObject().put("companion", state.getJSONObject("companion"))
    }

    fun getConversationLanguage(): String = synchronized(lock) {
        loadStateLocked().optJSONObject("languages")?.optString("conversation", "en") ?: "en"
    }

    fun getTimeObjects(): JSONArray = synchronized(lock) {
        JSONArray((loadStateLocked().optJSONArray("timeObjects") ?: JSONArray()).toString())
    }

    fun saveTimeObjects(arr: JSONArray) = synchronized(lock) {
        val state = loadStateLocked()
        state.put("timeObjects", arr)
        saveStateLocked(state)
    }
}
