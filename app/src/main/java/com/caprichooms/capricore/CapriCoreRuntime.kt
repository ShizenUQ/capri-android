package com.caprichooms.capricore

import android.content.Context
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArraySet

object CapriCoreRuntime {
    @Volatile
    private var initialized = false

    lateinit var prefs: CapriPrefsStore
        private set
    lateinit var voice: CapriVoiceEngine
        private set
    lateinit var speech: CapriSpeechRecognizerManager
        private set
    lateinit var brain: CapriBrainClient
        private set

    private val eventListeners = CopyOnWriteArraySet<(JSONObject) -> Unit>()
    private var micPermissionRequester: (() -> Unit)? = null

    fun ensureInit(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val appCtx = context.applicationContext
            prefs = CapriPrefsStore(appCtx)
            voice = CapriVoiceEngine(
                context = appCtx,
                prefs = prefs,
                emitEvent = { evt -> broadcastEvent(evt) },
                onMouthSync = { speaking, level ->
                    CapriOverlayService.updateAudioMouthLevel(speaking, level)
                }
            )
            speech = CapriSpeechRecognizerManager(
                context = appCtx,
                prefs = prefs,
                requestMicPermission = { micPermissionRequester?.invoke() },
                emitEvent = { evt -> broadcastEvent(evt) }
            )
            brain = CapriBrainClient(
                prefs = prefs,
                voiceEngine = voice,
                emitEvent = { evt -> broadcastEvent(evt) },
                onAssistantReply = { reply ->
                    CapriOverlayService.updateSpeechBubble(reply)
                }
            )
            initialized = true
        }
    }

    fun setMicPermissionRequester(requester: (() -> Unit)?) {
        micPermissionRequester = requester
    }

    fun addEventListener(listener: (JSONObject) -> Unit): () -> Unit {
        eventListeners.add(listener)
        return { eventListeners.remove(listener) }
    }

    fun broadcastEvent(event: JSONObject) {
        for (listener in eventListeners) {
            try {
                listener(event)
            } catch (_: Exception) {}
        }
    }
}
