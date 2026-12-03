package com.caprichooms.capricore

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class CapriBrainClient(
    private val prefs: CapriPrefsStore,
    private val voiceEngine: CapriVoiceEngine,
    private val emitEvent: (JSONObject) -> Unit,
    private val onAssistantReply: (String) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()

    private val modelsHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    private val chatHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    data class ModelsResult(val models: List<String>, val elapsedMs: Long, val baseUrl: String = "")

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        fun isLoopbackHost(host: String?): Boolean {
            if (host == null) return false
            return host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]"
        }

        /**
         * Normalizes a user-entered OpenAI-compatible base URL so `/v1` is never duplicated or
         * missing, and pasted full endpoints (`.../chat/completions`, `.../models`) are trimmed.
         *  - Google Gemini -> https://generativelanguage.googleapis.com/v1beta/openai
         *  - Groq          -> https://api.groq.com/openai/v1
         *  - OpenRouter    -> https://openrouter.ai/api/v1
         *  - OpenAI / DeepSeek / custom hosts keep their path, defaulting to /v1.
         */
        fun normalizeOpenAiBaseUrl(raw: String): String {
            var trimmed = raw.trim().trim('"', '\'').trimEnd('/')
            if (trimmed.isEmpty()) return "https://generativelanguage.googleapis.com/v1beta/openai"
            if (!trimmed.contains("://")) trimmed = "https://$trimmed"

            // Strip accidental full endpoint paths pasted by users (repeat: ".../v1/models/")
            var changed = true
            while (changed) {
                changed = false
                for (suffix in listOf("/chat/completions", "/completions", "/models", "/messages")) {
                    if (trimmed.endsWith(suffix, ignoreCase = true)) {
                        trimmed = trimmed.substring(0, trimmed.length - suffix.length).trimEnd('/')
                        changed = true
                    }
                }
            }
            // Prevent duplicated /v1/v1 segments
            while (trimmed.contains("/v1/v1", ignoreCase = true)) {
                trimmed = trimmed.replace("/v1/v1", "/v1", ignoreCase = true)
            }

            val uri = try {
                URI(trimmed)
            } catch (_: Exception) {
                throw IllegalArgumentException("Invalid Base URL")
            }
            val scheme = uri.scheme?.lowercase() ?: ""
            val host = uri.host?.lowercase()
            if (host.isNullOrBlank()) throw IllegalArgumentException("Invalid Base URL (no host)")
            if (scheme != "https" && !(scheme == "http" && isLoopbackHost(host))) {
                throw IllegalArgumentException("Base URL must use HTTPS (HTTP allowed only for localhost)")
            }

            var path = (uri.path ?: "").trimEnd('/')
            when (host) {
                "generativelanguage.googleapis.com" -> {
                    // Gemini's OpenAI-compatible surface lives at /v1beta/openai (no extra /v1).
                    path = "/v1beta/openai"
                }
                "api.groq.com" -> {
                    if (path.isEmpty() || path == "/v1" || path == "/openai") path = "/openai/v1"
                }
                "openrouter.ai" -> {
                    if (path.isEmpty() || path == "/v1" || path == "/api") path = "/api/v1"
                }
                else -> if (path.isEmpty()) path = "/v1"
            }

            return URI(
                uri.scheme,
                null,
                uri.host,
                uri.port,
                path,
                null,
                null
            ).toString().trimEnd('/')
        }

        /** Human readable error for any failure (never null/blank), used for status banners. */
        fun describeError(t: Throwable): String {
            val msg = t.message?.trim().orEmpty()
            return when (t) {
                is java.net.SocketTimeoutException, is java.io.InterruptedIOException ->
                    "Network error: request timed out after 8 s. Check your connection and Base URL."
                is java.net.UnknownHostException ->
                    "Network error: cannot resolve host (${msg.ifBlank { "unknown host" }}). Check the Base URL and your internet connection."
                is javax.net.ssl.SSLException ->
                    "Network error: secure connection failed (${msg.ifBlank { "SSL error" }})."
                is java.net.ConnectException ->
                    "Network error: could not connect (${msg.ifBlank { "connection refused" }})."
                is java.io.IOException -> "Network error: ${msg.ifBlank { t.javaClass.simpleName }}"
                is org.json.JSONException -> "The server replied with something that is not a model list."
                else -> msg.ifBlank { t.javaClass.simpleName }
            }
        }

        fun buildEndpoint(baseUrl: String, resource: String): String {
            val cleanBase = normalizeOpenAiBaseUrl(baseUrl)
            var cleanRes = resource.trimStart('/')
            if (cleanRes.startsWith("v1/") && (cleanBase.endsWith("/v1") || cleanBase.contains("/v1beta/openai") || cleanBase.endsWith("/api/v1"))) {
                cleanRes = cleanRes.removePrefix("v1/")
            }
            return "$cleanBase/$cleanRes"
        }
    }

    fun fetchModels(rawBaseUrl: String, apiKey: String): ModelsResult {
        val cleanBase = normalizeOpenAiBaseUrl(rawBaseUrl)
        val url = buildEndpoint(cleanBase, "models")
        val host = URI(cleanBase).host?.lowercase() ?: ""
        val isAnthropic = host == "api.anthropic.com"

        val reqBuilder = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "application/json")

        if (apiKey.isNotBlank()) {
            if (isAnthropic) {
                reqBuilder.header("x-api-key", apiKey)
                reqBuilder.header("anthropic-version", "2023-06-01")
            } else {
                reqBuilder.header("Authorization", "Bearer $apiKey")
            }
        }

        val started = System.nanoTime()
        modelsHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val msg = parseApiError(bodyStr, resp.code)
                throw IllegalStateException(msg)
            }
            val models = mutableListOf<String>()
            val trimmedBody = bodyStr.trim()
            if (trimmedBody.isEmpty()) throw IllegalStateException("Empty response from $url")
            if (trimmedBody.startsWith("[")) {
                val arr = JSONArray(trimmedBody)
                for (i in 0 until arr.length()) {
                    val raw = arr.optJSONObject(i)?.optString("id")?.ifBlank { null }
                        ?: arr.optJSONObject(i)?.optString("name")?.ifBlank { null }
                        ?: arr.optString(i, "")
                    val cleaned = raw.trim().removePrefix("models/")
                    if (cleaned.isNotBlank()) models.add(cleaned)
                }
            } else {
                val json = JSONObject(trimmedBody)
                val dataArr = json.optJSONArray("data")
                if (dataArr != null) {
                    for (i in 0 until dataArr.length()) {
                        val item = dataArr.optJSONObject(i)
                        val rawId = item?.optString("id")?.ifBlank { null }
                            ?: item?.optString("name")
                            ?: dataArr.optString(i, "")
                        val cleaned = rawId.trim().removePrefix("models/")
                        if (cleaned.isNotBlank()) models.add(cleaned)
                    }
                } else {
                    val modelsArr = json.optJSONArray("models")
                    if (modelsArr != null) {
                        for (i in 0 until modelsArr.length()) {
                            val item = modelsArr.optJSONObject(i)
                            val rawName = item?.optString("name")?.ifBlank { null }
                                ?: item?.optString("id")
                                ?: modelsArr.optString(i, "")
                            val cleaned = rawName.trim().removePrefix("models/")
                            if (cleaned.isNotBlank()) models.add(cleaned)
                        }
                    }
                }
            }
            return ModelsResult(models.distinct().sorted(), elapsedMs, cleanBase)
        }
    }

    fun testProfile(profileId: String): Long {
        val (profile, key) = prefs.getProfileById(profileId)
        val p = profile ?: throw IllegalStateException("Profile not found")
        val baseUrl = p.optString("baseUrl")
        val res = fetchModels(baseUrl, key)
        return res.elapsedMs
    }

    fun sendChatTurn(
        turnId: String,
        userText: String,
        thinking: Boolean = false,
        internet: Boolean = false
    ) {
        val trimmed = userText.trim()
        if (trimmed.isEmpty()) return

        val (profile, apiKey) = prefs.getActiveProfile()
        val now = System.currentTimeMillis()
        val userMsgId = UUID.randomUUID().toString()
        val assistantMsgId = UUID.randomUUID().toString()

        val userMsg = JSONObject().apply {
            put("id", userMsgId)
            put("role", "user")
            put("text", trimmed)
            put("createdAt", now)
        }
        val assistantMsg = JSONObject().apply {
            put("id", assistantMsgId)
            put("turnId", turnId)
            put("role", "assistant")
            put("text", "")
            put("status", "streaming")
            put("createdAt", now + 1)
        }

        prefs.appendOrUpdateMessage(userMsg)
        prefs.appendOrUpdateMessage(assistantMsg)

        emitEvent(JSONObject().apply {
            put("type", "turn.started")
            put("turnId", turnId)
            put("source", "user")
            put("silent", false)
            put("user", userMsg)
            put("assistant", assistantMsg)
        })

        if (profile == null) {
            failTurn(turnId, assistantMsg, "No API connection configured. Open Settings (⚙) → API connections to add your Gemini, Groq, or OpenAI key.")
            return
        }

        val baseUrl = profile.optString("baseUrl")
        val model = profile.optString("model", "gemini-3.5-flash-lite")
        val isLocal = isLoopbackHost(try { URI(baseUrl).host?.lowercase() } catch (_: Exception) { null })
        if (apiKey.isBlank() && !isLocal) {
            failTurn(turnId, assistantMsg, "API key is missing for $model. Open Settings (⚙) → API connections to enter your key.")
            return
        }

        val job = scope.launch {
            try {
                val host = try { URI(baseUrl).host?.lowercase() ?: "" } catch (_: Exception) { "" }
                val replyText = if (host == "api.anthropic.com") {
                    streamAnthropic(turnId, baseUrl, apiKey, model, thinking)
                } else {
                    streamOpenAiCompatible(turnId, baseUrl, apiKey, model, thinking)
                }

                val finalText = replyText.ifBlank { "..." }
                val completedMsg = JSONObject(assistantMsg.toString()).apply {
                    put("text", finalText)
                    put("status", "completed")
                }
                prefs.appendOrUpdateMessage(completedMsg)
                emitEvent(JSONObject().apply {
                    put("type", "turn.completed")
                    put("turnId", turnId)
                    put("assistant", completedMsg)
                })
                onAssistantReply(finalText)
                voiceEngine.speak(finalText, turnId)
            } catch (_: CancellationException) {
                val cancelledMsg = JSONObject(assistantMsg.toString()).apply {
                    put("status", "cancelled")
                }
                prefs.appendOrUpdateMessage(cancelledMsg)
                emitEvent(JSONObject().apply {
                    put("type", "turn.cancelled")
                    put("turnId", turnId)
                    put("assistant", cancelledMsg)
                    put("message", "Cancelled.")
                })
            } catch (err: Exception) {
                failTurn(turnId, assistantMsg, describeError(err))
            } finally {
                activeJobs.remove(turnId)
            }
        }
        activeJobs[turnId] = job
    }

    fun cancelTurn(turnId: String?) {
        if (turnId.isNullOrBlank()) {
            activeJobs.values.forEach { it.cancel() }
            activeJobs.clear()
        } else {
            activeJobs.remove(turnId)?.cancel()
        }
        voiceEngine.stop()
    }

    private fun failTurn(turnId: String, assistantMsg: JSONObject, errorMessage: String) {
        val failedMsg = JSONObject(assistantMsg.toString()).apply {
            put("text", errorMessage)
            put("status", "failed")
        }
        prefs.appendOrUpdateMessage(failedMsg)
        emitEvent(JSONObject().apply {
            put("type", "turn.failed")
            put("turnId", turnId)
            put("assistant", failedMsg)
            put("message", errorMessage)
        })
    }

    private fun buildSystemPrompt(thinking: Boolean): String {
        val personality = prefs.getPersonality()
        val pText = personality.optString("text", "")
        val style = personality.optString("communicationStyle", "neutral")
        val lang = prefs.getConversationLanguage()
        val memoryItems = prefs.getSavedMemory().optJSONArray("items") ?: JSONArray()

        val sb = StringBuilder()
        sb.append(pText.trim())
        sb.append("\n\nYou are currently running inside CapriCore Mobile on Android.")
        if (lang.isNotBlank() && lang != "en") {
            sb.append("\nReply in the user's configured language code: ").append(lang).append(".")
        }
        if (style.isNotBlank() && style != "neutral") {
            sb.append("\nCommunication tone preference: ").append(style).append(".")
        }
        if (thinking) {
            sb.append("\nThink through the request carefully before giving a clear, concise response.")
        }
        if (memoryItems.length() > 0) {
            sb.append("\n\nSaved personal memory about the user:\n")
            for (i in 0 until memoryItems.length()) {
                val item = memoryItems.optJSONObject(i)?.optString("text")?.trim()
                if (!item.isNullOrBlank()) sb.append("- ").append(item).append("\n")
            }
        }
        return sb.toString()
    }

    private fun buildOpenAiMessages(thinking: Boolean): JSONArray {
        val arr = JSONArray()
        arr.put(JSONObject().put("role", "system").put("content", buildSystemPrompt(thinking)))
        val history = prefs.getMessages()
        val start = maxOf(0, history.length() - 24)
        for (i in start until history.length()) {
            val m = history.optJSONObject(i) ?: continue
            val role = m.optString("role")
            val text = m.optString("text")
            val status = m.optString("status")
            if ((role == "user" || role == "assistant") && text.isNotBlank() && status != "streaming" && status != "failed") {
                arr.put(JSONObject().put("role", role).put("content", text))
            }
        }
        return arr
    }

    private fun streamOpenAiCompatible(
        turnId: String,
        baseUrl: String,
        apiKey: String,
        model: String,
        thinking: Boolean
    ): String {
        val url = buildEndpoint(baseUrl, "chat/completions")
        val bodyJson = JSONObject().apply {
            put("model", model)
            put("messages", buildOpenAiMessages(thinking))
            put("stream", true)
        }
        val reqBuilder = Request.Builder()
            .url(url)
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA))
            .header("Accept", "text/event-stream")
        if (apiKey.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer $apiKey")
        }

        val full = StringBuilder()
        chatHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                val errBody = resp.body?.string().orEmpty()
                throw IllegalStateException(parseApiError(errBody, resp.code))
            }
            val contentType = resp.header("Content-Type").orEmpty().lowercase()
            val bodyStream = resp.body?.byteStream() ?: throw IllegalStateException("Empty response body")
            if (!contentType.contains("text/event-stream")) {
                val raw = bodyStream.bufferedReader().readText()
                val parsed = JSONObject(raw)
                val msg = parsed.optJSONArray("choices")?.optJSONObject(0)
                    ?.optJSONObject("message")?.optString("content").orEmpty()
                if (msg.isNotEmpty()) {
                    full.append(msg)
                    emitEvent(JSONObject().put("type", "turn.delta").put("turnId", turnId).put("text", msg))
                }
                return full.toString()
            }

            BufferedReader(InputStreamReader(bodyStream)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val current = line ?: continue
                    if (!current.startsWith("data:")) continue
                    val data = current.removePrefix("data:").trim()
                    if (data == "[DONE]") break
                    if (data.isEmpty()) continue
                    try {
                        val chunk = JSONObject(data)
                        val choices = chunk.optJSONArray("choices") ?: continue
                        val delta = choices.optJSONObject(0)?.optJSONObject("delta") ?: continue
                        val text = delta.optString("content", "")
                        if (text.isNotEmpty()) {
                            full.append(text)
                            emitEvent(JSONObject().put("type", "turn.delta").put("turnId", turnId).put("text", text))
                        }
                    } catch (_: Exception) {
                        // Ignore partial/keepalive SSE payloads
                    }
                }
            }
        }
        return full.toString()
    }

    private fun streamAnthropic(
        turnId: String,
        baseUrl: String,
        apiKey: String,
        model: String,
        thinking: Boolean
    ): String {
        val url = buildEndpoint(baseUrl, "messages")
        val msgs = JSONArray()
        val history = prefs.getMessages()
        val start = maxOf(0, history.length() - 24)
        for (i in start until history.length()) {
            val m = history.optJSONObject(i) ?: continue
            val role = m.optString("role")
            val text = m.optString("text")
            val status = m.optString("status")
            if ((role == "user" || role == "assistant") && text.isNotBlank() && status != "streaming" && status != "failed") {
                msgs.put(JSONObject().put("role", role).put("content", text))
            }
        }
        val bodyJson = JSONObject().apply {
            put("model", model)
            put("max_tokens", 2048)
            put("system", buildSystemPrompt(thinking))
            put("messages", msgs)
            put("stream", true)
        }
        val req = Request.Builder()
            .url(url)
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA))
            .header("x-api-key", apiKey)
            .header("anthropic-version", "2023-06-01")
            .header("Accept", "text/event-stream")
            .build()

        val full = StringBuilder()
        chatHttpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException(parseApiError(resp.body?.string().orEmpty(), resp.code))
            }
            val stream = resp.body?.byteStream() ?: throw IllegalStateException("Empty Anthropic response")
            BufferedReader(InputStreamReader(stream)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val cur = line ?: continue
                    if (!cur.startsWith("data:")) continue
                    val data = cur.removePrefix("data:").trim()
                    if (data.isEmpty() || data == "[DONE]") continue
                    try {
                        val evt = JSONObject(data)
                        if (evt.optString("type") == "content_block_delta") {
                            val text = evt.optJSONObject("delta")?.optString("text", "").orEmpty()
                            if (text.isNotEmpty()) {
                                full.append(text)
                                emitEvent(JSONObject().put("type", "turn.delta").put("turnId", turnId).put("text", text))
                            }
                        }
                    } catch (_: Exception) {}
                }
            }
        }
        return full.toString()
    }

    private fun parseApiError(body: String, code: Int): String {
        val trimmed = body.trim()
        try {
            // Gemini sometimes wraps errors in a JSON array: [{"error": {...}}]
            val json = if (trimmed.startsWith("[")) {
                JSONArray(trimmed).optJSONObject(0) ?: JSONObject()
            } else {
                JSONObject(trimmed)
            }
            val errObj = json.optJSONObject("error")
            val msg = errObj?.optString("message")?.takeIf { it.isNotBlank() }
                ?: json.optString("message").takeIf { it.isNotBlank() }
                ?: json.optString("error").takeIf { it.isNotBlank() }
            if (msg != null) return "HTTP $code: $msg"
        } catch (_: Exception) {}
        val snippet = trimmed.replace(Regex("\\s+"), " ").take(160)
        return if (snippet.isNotEmpty() && !snippet.startsWith("<")) "HTTP $code: $snippet" else "API error (HTTP $code)"
    }
}
