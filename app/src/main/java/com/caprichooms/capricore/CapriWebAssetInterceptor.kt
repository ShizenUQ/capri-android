package com.caprichooms.capricore

import android.content.Context
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.InputStream

class CapriWebAssetInterceptor(private val context: Context) {

    private val assetLoader = WebViewAssetLoader.Builder()
        .setDomain("appassets.androidplatform.net")
        .addPathHandler("/", WebViewAssetLoader.AssetsPathHandler(context))
        .build()

    private val spriteMap = HashMap<String, String>()
    private val introMap = HashMap<String, String>()
    private val musicMap = HashMap<String, String>()

    init {
        loadManifests()
    }

    private fun loadManifests() {
        try {
            val spriteJson = JSONObject(readAssetText("assets/capri/sprites/v1/runtime-sprite-set.json"))
            val arr = spriteJson.optJSONArray("sprites")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id")
                    val file = obj.optString("file")
                    if (id.isNotBlank() && file.isNotBlank()) {
                        spriteMap[id] = "assets/capri/sprites/v1/$file"
                    }
                }
            }
        } catch (_: Exception) {}

        try {
            val poseJson = JSONObject(readAssetText("assets/capri/sprites/poses-v2/runtime-poses.json"))
            val arr = poseJson.optJSONArray("sprites")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id")
                    val file = obj.optString("file")
                    if (id.isNotBlank() && file.isNotBlank()) {
                        spriteMap[id] = "assets/capri/sprites/poses-v2/PNG/$file"
                    }
                }
            }
        } catch (_: Exception) {}

        try {
            val introJson = JSONObject(readAssetText("assets/capri/intro-v1/runtime-intro.json"))
            val arr = introJson.optJSONArray("frames")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id")
                    val file = obj.optString("file")
                    if (id.isNotBlank() && file.isNotBlank()) {
                        introMap[id] = "assets/capri/intro-v1/PNG/$file"
                    }
                }
            }
        } catch (_: Exception) {}

        try {
            val musicJson = JSONObject(readAssetText("assets/default/capri-music-v1/runtime-music.json"))
            val frames = musicJson.optJSONArray("frames")
            if (frames != null) {
                for (i in 0 until frames.length()) {
                    val obj = frames.optJSONObject(i) ?: continue
                    val id = obj.optString("id")
                    val file = obj.optString("file")
                    if (id.isNotBlank() && file.isNotBlank()) {
                        spriteMap[id] = "assets/default/capri-music-v1/$file"
                    }
                }
            }
            val notes = musicJson.optJSONArray("notes")
            if (notes != null) {
                for (i in 0 until notes.length()) {
                    val obj = notes.optJSONObject(i) ?: continue
                    val id = obj.optString("id")
                    val file = obj.optString("file")
                    if (id.isNotBlank() && file.isNotBlank()) {
                        musicMap[file] = "assets/default/capri-music-v1/$file"
                        musicMap["$id.png"] = "assets/default/capri-music-v1/$file"
                    }
                }
            }
        } catch (_: Exception) {}
    }

    private fun readAssetText(path: String): String {
        return context.assets.open(path).bufferedReader().use { it.readText() }
    }

    fun shouldIntercept(request: WebResourceRequest): WebResourceResponse? {
        val url = request.url ?: return null
        val scheme = url.scheme?.lowercase() ?: return null
        val host = url.host?.lowercase() ?: ""

        if (scheme == "capri" && host == "desktop") {
            return servePath(url.path ?: "/")
        }

        if (scheme == "https" && host == "appassets.androidplatform.net") {
            val rawPath = url.path ?: "/"
            val custom = serveMappedPath(rawPath)
            if (custom != null) return custom
            val loaded = assetLoader.shouldInterceptRequest(url)
            if (loaded != null) {
                if (rawPath.endsWith(".mjs") || rawPath.endsWith(".js")) {
                    loaded.mimeType = "text/javascript"
                } else if (rawPath.endsWith(".json")) {
                    loaded.mimeType = "application/json"
                }
                val headers = (loaded.responseHeaders ?: emptyMap()).toMutableMap()
                headers.putIfAbsent("Access-Control-Allow-Origin", "*")
                loaded.responseHeaders = headers
            }
            return loaded
        }

        return null
    }

    private fun servePath(rawPath: String): WebResourceResponse {
        val mapped = serveMappedPath(rawPath)
        if (mapped != null) return mapped
        val clean = sanitizeRelativePath(rawPath)
            ?: return emptyNotFound()
        return openAssetResponse(clean) ?: emptyNotFound()
    }

    private fun serveMappedPath(rawPath: String): WebResourceResponse? {
        val clean = sanitizeRelativePath(rawPath) ?: return emptyNotFound()
        val assetPath = when {
            clean == "" || clean == "/" -> "index.html"
            clean == "fonts/exo2.ttf" -> "fonts/exo2.ttf"
            clean == "sprite.png" -> "assets/capri/sprites/v1/capri-neutral.png"
            clean == "headpat-face.png" -> "assets/default/capri-headpat.png"
            clean == "capri-wave.webp" -> "assets/default/capri-wave.webp"
            clean.startsWith("brand/") -> "assets/default/$clean"
            clean.startsWith("hanging-cels/") -> "assets/default/$clean"
            clean.startsWith("sprites/") && clean.endsWith(".png") -> {
                val id = clean.removePrefix("sprites/").removeSuffix(".png")
                spriteMap[id] ?: return emptyNotFound()
            }
            clean.startsWith("intro/") && clean.endsWith(".png") -> {
                val id = clean.removePrefix("intro/").removeSuffix(".png")
                introMap[id] ?: return emptyNotFound()
            }
            clean.startsWith("music/") -> {
                val name = clean.removePrefix("music/")
                musicMap[name] ?: "assets/default/capri-music-v1/$name"
            }
            else -> return null
        }
        return openAssetResponse(assetPath)
    }

    private fun openAssetResponse(assetPath: String): WebResourceResponse? {
        return try {
            val stream: InputStream = context.assets.open(assetPath)
            val mime = mimeTypeFor(assetPath)
            val headers = mapOf(
                "Access-Control-Allow-Origin" to "*",
                "Cache-Control" to "no-cache"
            )
            WebResourceResponse(mime, "UTF-8", 200, "OK", headers, stream)
        } catch (_: Exception) {
            null
        }
    }

    private fun emptyNotFound(): WebResourceResponse {
        return WebResourceResponse(
            "text/plain",
            "UTF-8",
            404,
            "Not Found",
            mapOf("Access-Control-Allow-Origin" to "*"),
            ByteArrayInputStream(ByteArray(0))
        )
    }

    private fun sanitizeRelativePath(rawPath: String): String? {
        val decoded = Uri.decode(rawPath).trimStart('/')
        val segments = decoded.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == ".." || it == "." || it.contains('\\') }) return null
        return segments.joinToString("/")
    }

    private fun mimeTypeFor(path: String): String {
        val lower = path.lowercase()
        return when {
            lower.endsWith(".html") -> "text/html"
            lower.endsWith(".js") || lower.endsWith(".mjs") -> "text/javascript"
            lower.endsWith(".css") -> "text/css"
            lower.endsWith(".json") -> "application/json"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".svg") -> "image/svg+xml"
            lower.endsWith(".ttf") -> "font/ttf"
            lower.endsWith(".woff2") -> "font/woff2"
            lower.endsWith(".mp3") -> "audio/mpeg"
            lower.endsWith(".md") -> "text/markdown"
            else -> "application/octet-stream"
        }
    }
}
