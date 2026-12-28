package com.antigravity.remoteapp

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Full-screen native card host for an Antigravity UI Plugin (sidecar Web UI)
 * served through PC Bridge's `/ui-plugin/<sidecarId>/` reverse proxy.
 */
class UiPluginPanelView(context: Context) : FrameLayout(context) {

    var onClose: (() -> Unit)? = null

    private val density = context.resources.displayMetrics.density
    private var topInsetPx = 0
    private var clearHistoryOnNextFinish = false

    private val topBar: LinearLayout
    private val titleView: TextView
    private val webView: WebView

    @SuppressLint("SetJavaScriptEnabled")
    constructor(context: Context, unused: Boolean = false) : this(context)

    init {
        setBackgroundColor(Color.WHITE)
        isClickable = true
        isFocusable = true

        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
        addView(col)

        topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        col.addView(topBar, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val backBtn = TextView(context).apply {
            text = "←"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTextColor(Color.parseColor("#202124"))
            gravity = Gravity.CENTER
            setOnClickListener { close(force = true) }
        }
        topBar.addView(backBtn, LinearLayout.LayoutParams(dp(38), dp(38)))

        titleView = TextView(context).apply {
            text = "Plugin"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.parseColor("#202124"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8), 0, dp(8), 0)
        }
        topBar.addView(titleView, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        val reloadBtn = TextView(context).apply {
            text = "↻"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(Color.parseColor("#5F6368"))
            gravity = Gravity.CENTER
            setOnClickListener { webView.reload() }
        }
        topBar.addView(reloadBtn, LinearLayout.LayoutParams(dp(38), dp(38)))

        col.addView(View(context).apply {
            setBackgroundColor(Color.parseColor("#F0F0F0"))
        }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1)))

        webView = WebView(context).apply {
            setBackgroundColor(Color.WHITE)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.loadsImagesAutomatically = true
            settings.blockNetworkImage = false
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            android.webkit.CookieManager.getInstance().setAcceptCookie(true)
            android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    return false
                }
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (clearHistoryOnNextFinish && !url.isNullOrBlank() && url != "about:blank") {
                        clearHistoryOnNextFinish = false
                        view?.clearHistory()
                    }
                }
                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: android.webkit.WebResourceError?
                ) {
                    if (request?.isForMainFrame == true) {
                        val desc = error?.description?.toString().orEmpty().ifBlank { "Failed to load panel" }
                        view?.loadData(
                            "<html><body style='font-family:sans-serif;padding:24px;color:#5F6368'><h3>Unable to load panel</h3><p>$desc</p></body></html>",
                            "text/html",
                            "utf-8"
                        )
                    }
                }
            }
        }
        col.addView(webView, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
    }

    fun setTopContentInset(px: Int) {
        topInsetPx = px.coerceAtLeast(0)
        topBar.setPadding(dp(12), topInsetPx + dp(8), dp(12), dp(8))
    }

    fun open(entry: NativePluginsView.UiPluginEntry) {
        titleView.text = entry.title.ifBlank { entry.id }
        val url = BridgeClient.buildAuthenticatedUrl(context, entry.proxyPath)
        clearHistoryOnNextFinish = true
        webView.clearHistory()
        if (url != null) {
            webView.loadUrl(url)
        } else {
            webView.loadData(
                "<html><body style='font-family:sans-serif;padding:24px;color:#5F6368'>PC Bridge is not connected.</body></html>",
                "text/html",
                "utf-8"
            )
        }
        visibility = View.VISIBLE
        bringToFront()
        translationX = width.takeIf { it > 0 }?.toFloat() ?: 400f
        animate().translationX(0f).setDuration(220).start()
    }

    fun close(force: Boolean = false): Boolean {
        if (visibility != View.VISIBLE) return false
        if (!force && webView.canGoBack()) {
            val hist = webView.copyBackForwardList()
            val prevUrl = if (hist.currentIndex > 0) hist.getItemAtIndex(hist.currentIndex - 1)?.url.orEmpty() else ""
            if (prevUrl.isNotBlank() && prevUrl != "about:blank") {
                webView.goBack()
                return true
            }
        }
        visibility = View.GONE
        webView.loadUrl("about:blank")
        webView.clearHistory()
        onClose?.invoke()
        return true
    }

    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
}
