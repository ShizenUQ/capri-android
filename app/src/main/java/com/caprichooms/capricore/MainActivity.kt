package com.caprichooms.capricore

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var assetInterceptor: CapriWebAssetInterceptor
    private var removeEventListener: (() -> Unit)? = null

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            CapriCoreRuntime.speech.startListening(autoSend = true)
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { _ ->
        val granted = Settings.canDrawOverlays(this)
        dispatchJsEvent(JSONObject().apply {
            put("type", "overlay.permission")
            put("granted", granted)
        })
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, true)
        window.statusBarColor = Color.parseColor("#060B11")
        window.navigationBarColor = Color.parseColor("#060B11")
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        CapriCoreRuntime.ensureInit(this)
        CapriCoreRuntime.setMicPermissionRequester {
            runOnUiThread {
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
        requestNotificationsIfNeeded()

        assetInterceptor = CapriWebAssetInterceptor(this)

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#060B11"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            overScrollMode = WebView.OVER_SCROLL_NEVER
        }

        val bridge = CapriAndroidBridge(
            context = this,
            prefs = CapriCoreRuntime.prefs,
            brain = CapriCoreRuntime.brain,
            voice = CapriCoreRuntime.voice,
            speech = CapriCoreRuntime.speech,
            resolveAsync = { reqId, ok, payload ->
                runOnUiThread {
                    val escaped = JSONObject.quote(payload)
                    webView.evaluateJavascript(
                        "window.__capriResolveAsync && window.__capriResolveAsync(${JSONObject.quote(reqId)}, $ok, $escaped);",
                        null
                    )
                }
            },
            emitEvent = { event ->
                dispatchJsEvent(event)
            },
            onMinimize = {
                runOnUiThread { moveTaskToBack(true) }
            },
            onRequestOverlayPermission = {
                runOnUiThread {
                    if (!Settings.canDrawOverlays(this)) {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                        overlayPermissionLauncher.launch(intent)
                    }
                }
            }
        )
        webView.addJavascriptInterface(bridge, "CapriAndroidBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                if (request == null) return null
                return assetInterceptor.shouldIntercept(request)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url?.toString() ?: return false
                if (url.startsWith("https://appassets.androidplatform.net/")) return false
                if (url.startsWith("https://") || url.startsWith("http://")) {
                    bridge.openExternalUrl(url)
                }
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                return true
            }
        }

        setContentView(webView)

        removeEventListener = CapriCoreRuntime.addEventListener { event ->
            dispatchJsEvent(event)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                dispatchJsEvent(JSONObject().put("type", "android.back"))
            }
        })

        webView.loadUrl("https://appassets.androidplatform.net/index.html")
    }

    private fun dispatchJsEvent(event: JSONObject) {
        val jsonText = event.toString()
        runOnUiThread {
            if (::webView.isInitialized) {
                webView.evaluateJavascript(
                    "window.__capriDispatchNativeEvent && window.__capriDispatchNativeEvent(${JSONObject.quote(jsonText)});",
                    null
                )
            }
        }
    }

    private fun requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        removeEventListener?.invoke()
        removeEventListener = null
        CapriCoreRuntime.setMicPermissionRequester(null)
        webView.destroy()
    }
}
