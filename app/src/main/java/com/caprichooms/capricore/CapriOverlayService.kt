package com.caprichooms.capricore

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.util.UUID
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.random.Random

class CapriOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var layoutParams: WindowManager.LayoutParams
    private lateinit var rootContainer: LinearLayout
    private lateinit var spriteView: CapriOverlaySpriteView
    private lateinit var speechBubble: LinearLayout
    private lateinit var speechTextView: TextView
    private lateinit var controlStrip: LinearLayout
    private lateinit var quickChatPanel: LinearLayout
    private lateinit var quickChatInput: EditText
    private lateinit var lockBtn: TextView
    private lateinit var dockBtn: TextView

    private val mainHandler = Handler(Looper.getMainLooper())
    private var removeRuntimeListener: (() -> Unit)? = null

    private var lockedPosition = false
    private var edgeDockEnabled = true
    private var speechHideRunnable: Runnable? = null

    companion object {
        private const val CHANNEL_ID = "capri_overlay_channel"
        private const val NOTIFICATION_ID = 4109
        private const val ACTION_STOP = "com.caprichooms.capricore.ACTION_STOP_OVERLAY"

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        private var instance: CapriOverlayService? = null

        fun start(context: Context) {
            val intent = Intent(context, CapriOverlayService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, CapriOverlayService::class.java))
        }

        fun updateConfig(context: Context, locked: Boolean, edgeDock: Boolean) {
            instance?.applyConfig(locked, edgeDock)
        }

        fun updateFrame(frameId: String) {
            instance?.mainHandler?.post {
                instance?.spriteView?.setFrameId(frameId)
            }
        }

        fun updateMouthShape(shape: String) {
            instance?.mainHandler?.post {
                instance?.spriteView?.setMouthShape(shape)
            }
        }

        fun updateAudioMouthLevel(speaking: Boolean, level: Double) {
            instance?.mainHandler?.post {
                val shape = when {
                    !speaking || level < 0.1 -> "closed"
                    level < 0.38 -> "small"
                    level < 0.68 -> "round"
                    else -> "wide"
                }
                instance?.spriteView?.setMouthShape(shape)
            }
        }

        fun updateSpeechBubble(text: String) {
            instance?.mainHandler?.post {
                instance?.showSpeech(text)
            }
        }

        fun triggerHeadpat() {
            instance?.mainHandler?.post {
                instance?.spriteView?.triggerHeadpatReaction()
            }
        }

        fun triggerLightningTeleport() {
            instance?.mainHandler?.post {
                instance?.spriteView?.triggerLightning()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        CapriCoreRuntime.ensureInit(this)
        instance = this
        isRunning = true

        createNotificationChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        val cfg = CapriCoreRuntime.prefs.getOverlayConfig()
        lockedPosition = cfg.optBoolean("locked", false)
        edgeDockEnabled = cfg.optBoolean("edgeDock", true)

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        try {
            if (!android.provider.Settings.canDrawOverlays(this)) {
                throw SecurityException("Display-over-other-apps permission is not granted")
            }
            buildOverlayView()
            windowManager.addView(rootContainer, layoutParams)
            spriteView.triggerLightning()
        } catch (e: Exception) {
            // Never crash the app when the overlay cannot be attached: report and stop cleanly.
            isRunning = false
            CapriCoreRuntime.broadcastEvent(
                JSONObject().put("type", "overlay.permission").put("granted", false)
                    .put("message", e.message ?: "Floating overlay could not start")
            )
            stopSelf()
            return
        }

        removeRuntimeListener = CapriCoreRuntime.addEventListener { event ->
            mainHandler.post {
                when (event.optString("type")) {
                    "microphone.native" -> {
                        val phase = event.optString("phase")
                        if (phase == "transcript") {
                            val t = event.optString("text", "")
                            if (t.isNotBlank() && quickChatPanel.visibility == View.VISIBLE) {
                                quickChatInput.setText(t)
                                quickChatInput.setSelection(t.length)
                            }
                        } else if (phase == "partial" && quickChatPanel.visibility == View.VISIBLE) {
                            val t = event.optString("text", "")
                            if (t.isNotBlank()) quickChatInput.setText(t)
                        }
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        instance = null
        removeRuntimeListener?.invoke()
        removeRuntimeListener = null
        speechHideRunnable?.let { mainHandler.removeCallbacks(it) }
        try {
            spriteView.stopAnimations()
            windowManager.removeView(rootContainer)
        } catch (_: Exception) {}
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun cyberpunkBox(bgColor: Int, borderColor: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(bgColor)
            setStroke(dp(1), borderColor)
            cornerRadius = dp(2).toFloat()
        }
    }

    private fun applyConfig(locked: Boolean, edgeDock: Boolean) {
        mainHandler.post {
            lockedPosition = locked
            edgeDockEnabled = edgeDock
            updateControlButtonStyles()
        }
    }

    private fun buildOverlayView() {
        val dm = resources.displayMetrics
        layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (dm.widthPixels - dp(196)).coerceAtLeast(16)
            y = (dm.heightPixels / 3)
        }

        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }

        // 1. Floating Speech Bubble (INCOMING TRANSMISSION)
        speechBubble = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cyberpunkBox(0xEB071018.toInt(), 0xCC8EF5ED.toInt())
            setPadding(dp(10), dp(6), dp(10), dp(7))
            visibility = View.GONE
            setOnClickListener {
                visibility = View.GONE
            }
        }
        val speechHeader = TextView(this).apply {
            text = "CAPRI // INCOMING TRANSMISSION"
            setTextColor(0xFF8EF5ED.toInt())
            textSize = 9f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f
        }
        speechTextView = TextView(this).apply {
            setTextColor(0xFFEFF4D7.toInt())
            textSize = 12f
            maxWidth = dp(220)
            maxLines = 5
        }
        speechBubble.addView(speechHeader)
        speechBubble.addView(speechTextView)
        val bubbleLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(4) }
        rootContainer.addView(speechBubble, bubbleLp)

        // 2. Capri Sprite Canvas View
        val spriteContainer = FrameLayout(this)
        spriteView = CapriOverlaySpriteView(this).apply {
            val bootstrapFrame = CapriCoreRuntime.prefs.getBootstrapState(true)
                .optJSONObject("avatar")?.optString("id", "neutral") ?: "neutral"
            setFrameId(bootstrapFrame)
        }
        spriteContainer.addView(spriteView, FrameLayout.LayoutParams(dp(176), dp(210)))
        setupSpriteTouch(spriteView)
        rootContainer.addView(spriteContainer)

        // 3. Compact Cyberpunk HUD Control Strip
        controlStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = cyberpunkBox(0xE608121B.toInt(), 0x998EF5ED.toInt())
            setPadding(dp(4), dp(3), dp(4), dp(3))
        }

        fun hudButton(label: String, color: Int = 0xFF8EF5ED.toInt(), onClick: () -> Unit): TextView {
            return TextView(this).apply {
                text = label
                setTextColor(color)
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setOnClickListener { onClick() }
            }
        }

        val chatBtn = hudButton("CHAT") { toggleQuickChat() }
        lockBtn = hudButton("LOCK") {
            lockedPosition = !lockedPosition
            CapriCoreRuntime.prefs.setOverlayConfig(JSONObject().put("locked", lockedPosition))
            updateControlButtonStyles()
        }
        dockBtn = hudButton("DOCK") {
            edgeDockEnabled = !edgeDockEnabled
            CapriCoreRuntime.prefs.setOverlayConfig(JSONObject().put("edgeDock", edgeDockEnabled))
            updateControlButtonStyles()
            if (edgeDockEnabled && !lockedPosition) snapToNearestEdge()
        }
        val appBtn = hudButton("APP", 0xFFF4ED75.toInt()) {
            val launch = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(launch)
        }
        val closeBtn = hudButton("×", 0xFFFF3C68.toInt()) {
            stopSelf()
        }

        controlStrip.addView(chatBtn)
        controlStrip.addView(lockBtn)
        controlStrip.addView(dockBtn)
        controlStrip.addView(appBtn)
        controlStrip.addView(closeBtn)
        updateControlButtonStyles()
        rootContainer.addView(controlStrip)

        // 4. Quick-Chat Popup Panel
        quickChatPanel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cyberpunkBox(0xF507111A.toInt(), 0xEE8EF5ED.toInt())
            setPadding(dp(8), dp(6), dp(8), dp(6))
            visibility = View.GONE
        }
        quickChatInput = EditText(this).apply {
            hint = "Talk to Capri…"
            setHintTextColor(0x889CB8BE.toInt())
            setTextColor(0xFFEFF4D7.toInt())
            textSize = 13f
            background = null
            maxLines = 2
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submitQuickChat()
                    true
                } else false
            }
        }
        val micBtn = hudButton("MIC", 0xFF8EF5ED.toInt()) {
            CapriCoreRuntime.speech.startListening(autoSend = false)
        }
        val sendBtn = hudButton("↗", 0xFFF4ED75.toInt()) {
            submitQuickChat()
        }
        quickChatPanel.addView(quickChatInput, LinearLayout.LayoutParams(dp(150), LinearLayout.LayoutParams.WRAP_CONTENT))
        quickChatPanel.addView(micBtn)
        quickChatPanel.addView(sendBtn)

        val chatLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(4) }
        rootContainer.addView(quickChatPanel, chatLp)
    }

    private fun updateControlButtonStyles() {
        lockBtn.setTextColor(if (lockedPosition) 0xFFFF3C68.toInt() else 0xFF8EF5ED.toInt())
        lockBtn.text = if (lockedPosition) "LOCKED" else "LOCK"
        dockBtn.setTextColor(if (edgeDockEnabled) 0xFF90F7A9.toInt() else 0xFF7A8F95.toInt())
    }

    private fun toggleQuickChat() {
        val opening = quickChatPanel.visibility != View.VISIBLE
        quickChatPanel.visibility = if (opening) View.VISIBLE else View.GONE
        if (opening) {
            layoutParams.flags = layoutParams.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            windowManager.updateViewLayout(rootContainer, layoutParams)
            quickChatInput.requestFocus()
            mainHandler.postDelayed({
                val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(quickChatInput, InputMethodManager.SHOW_IMPLICIT)
            }, 100)
        } else {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(quickChatInput.windowToken, 0)
            layoutParams.flags = layoutParams.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            windowManager.updateViewLayout(rootContainer, layoutParams)
        }
    }

    private fun submitQuickChat() {
        val text = quickChatInput.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        quickChatInput.setText("")
        toggleQuickChat()
        showSpeech("…")
        CapriCoreRuntime.brain.sendChatTurn(UUID.randomUUID().toString(), text, thinking = false, internet = false)
    }

    private fun showSpeech(text: String) {
        if (text.isBlank()) return
        speechTextView.text = text
        speechBubble.visibility = View.VISIBLE
        speechHideRunnable?.let { mainHandler.removeCallbacks(it) }
        val hideTask = Runnable { speechBubble.visibility = View.GONE }
        speechHideRunnable = hideTask
        mainHandler.postDelayed(hideTask, 12_000L)
    }

    private fun setupSpriteTouch(view: CapriOverlaySpriteView) {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var moved = false

        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = layoutParams.x
                    initialY = layoutParams.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > dp(6) || abs(dy) > dp(6)) {
                        moved = true
                    }
                    if (moved && !lockedPosition) {
                        layoutParams.x = initialX + dx
                        layoutParams.y = initialY + dy
                        windowManager.updateViewLayout(rootContainer, layoutParams)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        val relY = event.y / view.height.coerceAtLeast(1)
                        if (relY < 0.38f) {
                            view.triggerHeadpatReaction()
                        } else {
                            view.triggerBodyTapReaction()
                        }
                    } else if (!lockedPosition && edgeDockEnabled) {
                        snapToNearestEdge()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun snapToNearestEdge() {
        val dm = resources.displayMetrics
        val viewWidth = rootContainer.width.takeIf { it > 0 } ?: dp(184)
        val midX = layoutParams.x + viewWidth / 2
        val targetX = if (midX < dm.widthPixels / 2) dp(4) else (dm.widthPixels - viewWidth - dp(4))
        layoutParams.x = targetX
        layoutParams.y = layoutParams.y.coerceIn(dp(24), (dm.heightPixels - dp(240)).coerceAtLeast(dp(40)))
        windowManager.updateViewLayout(rootContainer, layoutParams)
        spriteView.triggerLightning()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "CapriCore Floating Companion",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps Capri floating over other apps"
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, CapriOverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Capri // Personal Link")
            .setContentText("Capri is perched above your screen")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Return to Frame", stopIntent)
            .setOngoing(true)
            .build()
    }

    // Native Sprite Renderer matching CapriCore expressions, blinking, lip-sync, headpat hearts, & lightning
    private inner class CapriOverlaySpriteView(context: Context) : View(context) {
        private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val fxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val heartPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            textSize = 32f
        }

        private val bitmapCache = HashMap<String, Bitmap>()
        private var baseFrameId = "neutral"
        private var mouthShape = "closed"
        private var blinkFrame: String? = null
        private var tempExpressionFrame: String? = null
        private var headpatActive = false
        private var lightningTicks = 0
        private var tapScale = 1.0f

        private val hearts = mutableListOf<FloatingHeart>()

        private val blinkRunnable = object : Runnable {
            override fun run() {
                if (!headpatActive && tempExpressionFrame == null) {
                    blinkFrame = "idle-blink_half"
                    invalidate()
                    mainHandler.postDelayed({
                        blinkFrame = "idle-blink_closed"
                        invalidate()
                        mainHandler.postDelayed({
                            blinkFrame = "idle-blink_half"
                            invalidate()
                            mainHandler.postDelayed({
                                blinkFrame = null
                                invalidate()
                            }, 65)
                        }, 90)
                    }, 55)
                }
                mainHandler.postDelayed(this, Random.nextLong(2900L, 5600L))
            }
        }

        private val fxTickRunnable = object : Runnable {
            override fun run() {
                var needsMore = false
                if (lightningTicks > 0) {
                    lightningTicks--
                    needsMore = true
                }
                if (tapScale > 1.005f) {
                    tapScale += (1.0f - tapScale) * 0.25f
                    needsMore = true
                } else {
                    tapScale = 1.0f
                }
                val iter = hearts.iterator()
                while (iter.hasNext()) {
                    val h = iter.next()
                    h.y -= 3.2f
                    h.x += h.vx
                    h.alpha -= 7
                    if (h.alpha <= 0) iter.remove() else needsMore = true
                }
                invalidate()
                if (needsMore) {
                    mainHandler.postDelayed(this, 32L)
                }
            }
        }

        init {
            mainHandler.postDelayed(blinkRunnable, 2200L)
        }

        fun stopAnimations() {
            mainHandler.removeCallbacks(blinkRunnable)
            mainHandler.removeCallbacks(fxTickRunnable)
        }

        fun setFrameId(id: String) {
            baseFrameId = id.ifBlank { "neutral" }
            invalidate()
        }

        fun setMouthShape(shape: String) {
            if (mouthShape != shape) {
                mouthShape = shape
                invalidate()
            }
        }

        fun triggerHeadpatReaction() {
            headpatActive = true
            repeat(5) {
                hearts.add(
                    FloatingHeart(
                        x = width * (0.3f + Random.nextFloat() * 0.4f),
                        y = height * 0.28f,
                        vx = (Random.nextFloat() - 0.5f) * 2.2f,
                        alpha = 255
                    )
                )
            }
            startFxLoop()
            mainHandler.postDelayed({
                headpatActive = false
                invalidate()
            }, 1500L)
        }

        fun triggerBodyTapReaction() {
            tapScale = 1.08f
            tempExpressionFrame = listOf("idle-surprised", "idle-happy", "idle-smirk").random()
            startFxLoop()
            mainHandler.postDelayed({
                tempExpressionFrame = null
                invalidate()
            }, 1100L)
        }

        fun triggerLightning() {
            lightningTicks = 12
            startFxLoop()
        }

        private fun startFxLoop() {
            mainHandler.removeCallbacks(fxTickRunnable)
            mainHandler.post(fxTickRunnable)
        }

        private fun resolveAssetForId(id: String): String {
            return when {
                id == "headpat" -> "assets/default/capri-headpat.png"
                id.startsWith("pose-") -> {
                    val name = id.removePrefix("pose-")
                    "assets/capri/sprites/poses-v2/PNG/capri-$name.png"
                }
                id == "neutral" -> "assets/capri/sprites/v1/capri-neutral.png"
                else -> "assets/capri/sprites/v1/capri-$id.png"
            }
        }

        private fun loadBitmap(id: String): Bitmap? {
            bitmapCache[id]?.let { return it }
            val path = resolveAssetForId(id)
            return try {
                context.assets.open(path).use { stream ->
                    val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                    BitmapFactory.decodeStream(stream, null, opts)?.also { bmp ->
                        bitmapCache[id] = bmp
                    }
                }
            } catch (_: Exception) {
                if (id != "neutral") loadBitmap("neutral") else null
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val activeId = when {
                headpatActive -> "headpat"
                tempExpressionFrame != null -> tempExpressionFrame!!
                mouthShape == "small" -> "idle-mouth_small"
                mouthShape == "round" -> "idle-mouth_round"
                mouthShape == "wide" -> "idle-mouth_wide"
                blinkFrame != null -> blinkFrame!!
                else -> baseFrameId
            }

            val bmp = loadBitmap(activeId) ?: loadBitmap("neutral") ?: return
            canvas.save()
            canvas.scale(tapScale, tapScale, width / 2f, height * 0.8f)
            val scale = minOf(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
            val drawW = bmp.width * scale
            val drawH = bmp.height * scale
            val left = (width - drawW) / 2f
            val top = height - drawH
            val dst = android.graphics.RectF(left, top, left + drawW, top + drawH)
            canvas.drawBitmap(bmp, null, dst, bitmapPaint)
            canvas.restore()

            // Draw Headpat Hearts
            for (h in hearts) {
                heartPaint.color = Color.argb(h.alpha.coerceIn(0, 255), 255, 60, 104)
                canvas.drawText("♥", h.x, h.y, heartPaint)
            }

            // Draw Lightning Teleport Arcs
            if (lightningTicks > 0) {
                val cx = width / 2f
                val cy = height / 2f
                repeat(4) { branch ->
                    val path = Path()
                    var px = cx + (Random.nextFloat() - 0.5f) * 30f
                    var py = cy + (Random.nextFloat() - 0.5f) * 40f
                    path.moveTo(px, py)
                    repeat(5) {
                        px += (Random.nextFloat() - 0.5f) * 85f
                        py += (Random.nextFloat() - 0.5f) * 95f
                        path.lineTo(px, py)
                    }
                    fxPaint.color = if (branch % 2 == 0) 0xEEFF3C68.toInt() else 0xEE8EF5ED.toInt()
                    fxPaint.strokeWidth = if (branch % 2 == 0) 5f else 3f
                    canvas.drawPath(path, fxPaint)
                }
            }
        }
    }

    private data class FloatingHeart(
        var x: Float,
        var y: Float,
        val vx: Float,
        var alpha: Int
    )
}
