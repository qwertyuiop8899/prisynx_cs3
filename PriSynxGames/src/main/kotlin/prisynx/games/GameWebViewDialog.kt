package prisynx.games

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout

object GameWebViewDialog {
    @SuppressLint("SetJavaScriptEnabled")
    fun show(activity: Activity, game: GameItem) {
        val url = LocalGameServer.emulatorUrl(game)
        Handler(Looper.getMainLooper()).post {
            if (activity.isFinishing) return@post
            val dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
            val root = FrameLayout(activity).apply {
                setBackgroundColor(Color.BLACK)
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            @Suppress("DEPRECATION")
            val webView = WebView(activity).apply {
                setBackgroundColor(Color.BLACK)
                isFocusable = true
                isFocusableInTouchMode = true
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    allowFileAccess = true
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    builtInZoomControls = false
                    displayZoomControls = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    cacheMode = WebSettings.LOAD_DEFAULT
                }
                webChromeClient = WebChromeClient()
                webViewClient = object : WebViewClient() {
                    private fun intercept(view: WebView, url: String): Boolean {
                        val game = NativeEngine.gameFromMenuUrl(url) ?: return false
                        Thread {
                            if (!NativeEngine.launch(activity, game)) {
                                Handler(Looper.getMainLooper()).post { runCatching { view.loadUrl(url) } }
                            }
                        }.start()
                        return true
                    }

                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                        request.isForMainFrame && intercept(view, request.url.toString())

                    @Deprecated("Deprecated in Java")
                    override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = intercept(view, url)
                }
            }
            if (Build.VERSION.SDK_INT >= 26) {
                webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            }
            root.addView(
                webView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            dialog.setContentView(root)
            dialog.window?.addFlags(
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
            )
            dialog.setOnShowListener {
                webView.requestFocus()
            }

            // Guard BACK so a gamepad B button doesn't accidentally close an active game.
            dialog.setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    val builder = AlertDialog.Builder(activity)
                        .setTitle(game.title)
                        .setMessage("Vuoi uscire dal gioco? (Salva prima dal menu dell'emulatore se serve)")
                        .setPositiveButton("Esci") { _, _ -> dialog.dismiss() }
                        .setNegativeButton("Riprendi", null)
                    if (webView.canGoBack()) {
                        builder.setNeutralButton("Torna al menu") { _, _ -> webView.goBack() }
                    }
                    builder.show()
                    true
                } else {
                    false
                }
            }
            dialog.setOnDismissListener {
                runCatching {
                    webView.loadUrl("about:blank")
                    webView.stopLoading()
                    webView.destroy()
                }
            }
            runCatching { prefer60Hz(activity, dialog) }
            dialog.show()
            webView.requestFocus()
            webView.loadUrl(url)
        }
    }

    /**
     * Many TVs/boxes in Europe output 50 Hz: 60 fps games then stutter and slow down.
     * Ask for a ~60 Hz mode with the same resolution while the game window is shown.
     */
    @Suppress("DEPRECATION")
    private fun prefer60Hz(activity: Activity, dialog: Dialog) {
        if (Build.VERSION.SDK_INT < 23) return
        val display = activity.windowManager.defaultDisplay
        val cur = display.mode
        if (cur.refreshRate >= 59f) return
        val best = display.supportedModes
            .filter {
                it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight &&
                    it.refreshRate in 59f..61f
            }
            .minByOrNull { kotlin.math.abs(it.refreshRate - 60f) } ?: return
        val window = dialog.window ?: return
        val lp = window.attributes
        lp.preferredDisplayModeId = best.modeId
        window.attributes = lp
    }
}
