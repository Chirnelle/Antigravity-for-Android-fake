package com.antigravity.remoteapp

import android.app.Activity
import android.content.Context
import android.content.MutableContextWrapper
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.ServiceWorkerController
import android.webkit.WebSettings
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject

/**
 * Process-wide owner of the single WebView. The WebView is never destroyed or paused unless
 * the renderer process is killed by the system (onRenderProcessGone), in which case it is
 * rebuilt and navigated back to the last official URL instead of the home page.
 */
object WebViewHolder {

    const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private const val BLANK_URL = "about:blank"
    private const val TAG = "WebViewHolder"
    private val SHELL_ALLOWED_ORIGINS = setOf(
        "https://antigravity.google.com",
        "https://antigravity.static.usercontent.goog"
    )

    private val REMOTE_AGENTS_URL =
        Regex("^https://antigravity\\.google\\.com/remote(?:[/?#]|$)", RegexOption.IGNORE_CASE)

    @Volatile
    var lastKnownMainUrl: String = ""

    @Volatile
    var lastOfficialUrl: String = KeepAliveService.START_URL

    @Volatile
    var hasAppIframe: Boolean = false
        private set

    /**
     * True once the origin-checked agShellPort is installed. Sensitive calls are then only
     * accepted over the port (whose sourceOrigin/isMainFrame Android verifies), never over the
     * AndroidBridge JavascriptInterface, which any frame inside an official page can reach.
     */
    @Volatile
    var portBridgeActive: Boolean = false
        private set

    @Volatile
    var currentModeForFrames: String = "newchat"

    @Volatile
    var currentFirstNameForFrames: String = ""

    private var appContext: Context? = null
    private var contextWrapper: MutableContextWrapper? = null
    private var webView: WebView? = null
    private var hasRequestedLoad = false

    private const val DEFAULT_HOT_SESSIONS = 4
    private const val HIGH_RAM_HOT_SESSIONS = 5

    /** Keeps one extra hot WebView on 12 GB+ devices, where RAM is plentiful. */
    private fun maxHotSessions(): Int = try {
        val am = appContext?.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        if (am != null) {
            val mi = android.app.ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            if (mi.totalMem >= 11L * 1024L * 1024L * 1024L) HIGH_RAM_HOT_SESSIONS else DEFAULT_HOT_SESSIONS
        } else {
            DEFAULT_HOT_SESSIONS
        }
    } catch (_: Throwable) {
        DEFAULT_HOT_SESSIONS
    }

    /** Account ids that the PC-side client reports as currently logged in. */
    @Volatile
    private var pcLoggedInAccountIds: Set<String> = emptySet()

    @Volatile var onBackgroundConversationsSynced: ((String) -> Unit)? = null

    fun setPcLoggedInAccountIds(ids: Set<String>) {
        pcLoggedInAccountIds = ids.toSet()
    }

    fun getPcLoggedInAccountIds(): Set<String> = pcLoggedInAccountIds

    /**
     * Resident priority for a hot session: active foreground (3) > PC-logged-in (2) >
     * locally signed-in (1) > everything else (0).
     */
    private fun keepPriority(session: AccountWebSession): Int {
        if (session.accountId == activeAccountId) return 3
        if (session.accountId in pcLoggedInAccountIds) return 2
        if (appContext?.let { AccountRegistry.findById(it, session.accountId)?.isSignedIn() } == true) return 1
        return 0
    }

    data class SwitchResult(val webView: WebView, val wasHot: Boolean)

    private class AccountWebSession(
        val accountId: String,
        val profileName: String,
        val contextWrapper: MutableContextWrapper,
        val webView: HeadlessWebView,
        @Volatile var lastKnownMainUrl: String = "",
        @Volatile var lastOfficialUrl: String = KeepAliveService.START_URL,
        @Volatile var hasAppIframe: Boolean = false,
        @Volatile var hasRequestedLoad: Boolean = false,
        @Volatile var topReplyProxy: JavaScriptReplyProxy? = null,
        @Volatile var iframeReplyProxy: JavaScriptReplyProxy? = null,
        @Volatile var lastUsedAt: Long = System.currentTimeMillis()
    )

    private val sessions = LinkedHashMap<String, AccountWebSession>()

    @Volatile
    var activeAccountId: String = AccountRegistry.DEFAULT_ACCOUNT_ID
        private set

    fun isHot(accountId: String): Boolean = sessions.containsKey(accountId)

    fun activeHotIds(): Set<String> = sessions.keys.toSet()

    private fun activeSession(): AccountWebSession? = sessions[activeAccountId]

    private fun mirrorActiveSession(session: AccountWebSession) {
        contextWrapper = session.contextWrapper
        webView = session.webView
        hasRequestedLoad = session.hasRequestedLoad
        lastKnownMainUrl = session.lastKnownMainUrl
        lastOfficialUrl = session.lastOfficialUrl
        hasAppIframe = session.hasAppIframe
        topReplyProxy = session.topReplyProxy
        iframeReplyProxy = session.iframeReplyProxy
    }

    private fun applyProfileCookiePolicy(wv: WebView, profileName: String) {
        try {
            val cm = if (profileName != AccountRegistry.DEFAULT_PROFILE_NAME && AccountRegistry.isMultiProfileSupported()) {
                ProfileStore.getInstance().getProfile(profileName)?.cookieManager ?: CookieManager.getInstance()
            } else {
                CookieManager.getInstance()
            }
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(wv, true)
        } catch (e: Exception) {
            Log.d(TAG, "applyProfileCookiePolicy($profileName) skipped: ${e.javaClass.simpleName}")
        }
    }

    private fun createSession(app: Context, slot: AccountSlot): AccountWebSession {
        val wrapper = MutableContextWrapper(app)
        val wv = HeadlessWebView(wrapper)
        if (slot.profileName != AccountRegistry.DEFAULT_PROFILE_NAME && AccountRegistry.isMultiProfileSupported()) {
            try {
                WebViewCompat.setProfile(wv, slot.profileName)
                Log.i(TAG, "Bound WebView to isolated Chromium profile=${slot.profileName} (acct=${slot.id})")
            } catch (e: Exception) {
                Log.e(TAG, "WebViewCompat.setProfile(${slot.profileName}) failed", e)
            }
        }
        wv.setBackgroundColor(android.graphics.Color.WHITE)
        wv.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        wv.addJavascriptInterface(AndroidBridge(app, slot.id), "AndroidBridge")
        wv.webViewClient = CoreWebViewClient()
        configure(wv)
        wv.settings.userAgentString = AccountRegistry.resolveChromeMobileUserAgent(app)
        applyProfileCookiePolicy(wv, slot.profileName)
        val savedUrl = sanitizeBootUrl(slot.lastOfficialUrl)
        val session = AccountWebSession(
            accountId = slot.id,
            profileName = slot.profileName,
            contextWrapper = wrapper,
            webView = wv,
            lastOfficialUrl = savedUrl
        )
        installDualFrameBridge(wv, app, session)
        sessions[slot.id] = session
        evictIfOverCapLocked(excludeAccountId = slot.id)
        return session
    }

    private fun evictIfOverCapLocked(excludeAccountId: String) {
        while (sessions.size > maxHotSessions()) {
            val victim = sessions.values
                .filter { it.accountId != excludeAccountId && it.accountId != activeAccountId }
                .minWithOrNull(
                    compareBy<AccountWebSession> { keepPriority(it) }.thenBy { it.lastUsedAt }
                )
                ?: break
            sessions.remove(victim.accountId)
            try {
                (victim.webView.parent as? ViewGroup)?.removeView(victim.webView)
                victim.contextWrapper.baseContext = appContext ?: victim.contextWrapper.applicationContext
                victim.webView.destroy()
                Log.i(TAG, "Evicted LRU background WebView session=${victim.accountId} (disk profile preserved)")
            } catch (e: Exception) {
                Log.d(TAG, "evict session cleanup skipped: ${e.javaClass.simpleName}")
            }
        }
    }

    /**
     * Switches the foreground active account with zero reload when [targetSlot] is already
     * alive in the hot pool. The previous account's WebView is detached from [container]
     * without destroying or navigating it away, preserving its full DOM and connection.
     */
    fun switchAccount(activity: Activity, container: ViewGroup, targetSlot: AccountSlot): SwitchResult {
        val app = activity.applicationContext
        appContext = app
        // Park previous session cleanly without destroying or reloading it.
        activeSession()?.let { prev ->
            prev.lastKnownMainUrl = lastKnownMainUrl
            prev.lastOfficialUrl = lastOfficialUrl
            prev.hasAppIframe = hasAppIframe
            prev.hasRequestedLoad = hasRequestedLoad
            prev.topReplyProxy = topReplyProxy
            prev.iframeReplyProxy = iframeReplyProxy
            prev.lastUsedAt = System.currentTimeMillis()
            if (prev.accountId != targetSlot.id) {
                try {
                    if (prev.webView.parent === container) container.removeView(prev.webView)
                    (prev.webView.parent as? ViewGroup)?.removeView(prev.webView)
                    prev.contextWrapper.baseContext = app
                    prev.webView.webViewClient = CoreWebViewClient()
                } catch (_: Exception) {}
            }
        }

        activeAccountId = targetSlot.id
        AccountRegistry.setActiveAccountId(app, targetSlot.id)

        val existing = sessions[targetSlot.id]
        val wasHot = existing != null
        val session = existing ?: createSession(app, targetSlot)
        session.lastUsedAt = System.currentTimeMillis()
        session.contextWrapper.baseContext = activity
        mirrorActiveSession(session)

        val wv = session.webView
        val parent = wv.parent as? ViewGroup
        if (parent !== container) {
            parent?.removeView(wv)
            container.addView(wv)
        }
        if (!wasHot || !session.hasRequestedLoad) {
            session.hasRequestedLoad = true
            hasRequestedLoad = true
            wv.loadUrl(sanitizeBootUrl(targetSlot.lastOfficialUrl))
        }
        return SwitchResult(webView = wv, wasHot = wasHot)
    }

    fun destroySession(accountId: String) {
        runOnMain {
            val victim = sessions.remove(accountId) ?: return@runOnMain
            try {
                (victim.webView.parent as? ViewGroup)?.removeView(victim.webView)
                victim.contextWrapper.baseContext = appContext ?: victim.contextWrapper.applicationContext
                victim.webView.destroy()
            } catch (_: Exception) {}
            if (accountId == activeAccountId) {
                webView = null
                hasRequestedLoad = false
                resetFrameProxies()
            }
        }
    }

    /** Releases inactive background WebViews under system memory pressure; disk profiles remain intact. */
    fun evictBackgroundSessions(keepInactiveCount: Int = 0) {
        runOnMain {
            val inactive = sessions.values
                .filter { it.accountId != activeAccountId }
                .sortedWith(
                    compareByDescending<AccountWebSession> { keepPriority(it) }
                        .thenByDescending { it.lastUsedAt }
                )
            if (inactive.size <= keepInactiveCount) return@runOnMain
            for (victim in inactive.drop(keepInactiveCount)) {
                sessions.remove(victim.accountId)
                try {
                    (victim.webView.parent as? ViewGroup)?.removeView(victim.webView)
                    victim.contextWrapper.baseContext = appContext ?: victim.contextWrapper.applicationContext
                    victim.webView.destroy()
                    Log.i(TAG, "Trimmed background WebView session=${victim.accountId}")
                } catch (_: Exception) {}
            }
        }
    }

    /**
     * Warms (or refreshes) a background hot WebView for [slot] without ever attaching it to a
     * visible container or changing [activeAccountId], so switches to it are instant.
     */
    fun ensureBackgroundHotSession(app: Context, slot: AccountSlot) {
        runOnMain {
            val application = app.applicationContext
            appContext = application
            val existing = sessions[slot.id]
            if (existing != null) {
                existing.lastUsedAt = System.currentTimeMillis()
                if (!existing.hasRequestedLoad) {
                    existing.hasRequestedLoad = true
                    existing.webView.loadUrl(sanitizeBootUrl(slot.lastOfficialUrl))
                }
            } else {
                val session = createSession(application, slot)
                session.hasRequestedLoad = true
                session.webView.loadUrl(sanitizeBootUrl(slot.lastOfficialUrl))
            }
            Log.i(TAG, "Warmed background WebView session=${slot.id} (pcPriority=${slot.id in pcLoggedInAccountIds})")
        }
    }

    @Volatile
    private var topReplyProxy: JavaScriptReplyProxy? = null

    @Volatile
    private var iframeReplyProxy: JavaScriptReplyProxy? = null

    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    /** Called on the main thread after the singleton was rebuilt without an Activity. */
    @Volatile
    var onHeadlessRecreated: ((WebView) -> Unit)? = null

    private val rendererGoneTimes = ArrayDeque<Long>()
    private const val RENDERER_REBUILD_WINDOW_MS = 10 * 60_000L
    private const val RENDERER_REBUILD_MAX = 3

    /**
     * Process-scoped client used whenever no Activity owns the WebView (boot / service start /
     * after MainActivity.onDestroy). It never references an Activity, tracks the main URL and,
     * crucially, handles renderer death so Android does not kill the whole process.
     */
    class CoreWebViewClient : WebViewClient() {
        override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
            super.onPageStarted(view, url, favicon)
            // A new document replaces every frame: drop reply proxies of the old one so commands
            // are not posted into a frame that no longer exists.
            resetFrameProxies()
            updateKnownUrl(url)
        }

        override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
            super.doUpdateVisitedHistory(view, url, isReload)
            updateKnownUrl(url)
        }

        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            Log.w(TAG, "Core client: renderer gone didCrash=${detail?.didCrash() ?: false}")
            recreateHeadless()
            return true
        }
    }

    /** Restores the Activity-independent client (call from Activity.onDestroy to avoid leaks). */
    fun resetToCoreClients() {
        runOnMain {
            val wv = webView ?: return@runOnMain
            try {
                wv.webViewClient = CoreWebViewClient()
                wv.webChromeClient = null
            } catch (e: Exception) {
                Log.d(TAG, "resetToCoreClients skipped: ${e.javaClass.simpleName}")
            }
        }
    }

    /** Crash-loop guard: allows at most RENDERER_REBUILD_MAX rebuilds per 10 minutes. */
    fun allowRendererRebuild(now: Long = android.os.SystemClock.elapsedRealtime()): Boolean {
        synchronized(rendererGoneTimes) {
            while (rendererGoneTimes.isNotEmpty() && now - rendererGoneTimes.first() > RENDERER_REBUILD_WINDOW_MS) {
                rendererGoneTimes.removeFirst()
            }
            if (rendererGoneTimes.size >= RENDERER_REBUILD_MAX) return false
            rendererGoneTimes.addLast(now)
            return true
        }
    }

    /**
     * Rebuilds the singleton with the application context only (no Activity). When the
     * crash-loop guard trips, the WebView is just dropped; the next Activity start re-inits it.
     */
    fun recreateHeadless() {
        runOnMain {
            val old = webView
            webView = null
            hasRequestedLoad = false
            resetFrameProxies()
            try {
                (old?.parent as? ViewGroup)?.removeView(old)
                old?.destroy()
            } catch (e: Exception) {
                Log.d(TAG, "old WebView cleanup skipped: ${e.javaClass.simpleName}")
            }
            val app = appContext ?: return@runOnMain
            if (!allowRendererRebuild()) {
                Log.w(TAG, "Renderer crash loop detected; deferring rebuild to next foreground")
                return@runOnMain
            }
            val target = sanitizeBootUrl(
                listOf(lastOfficialUrl, lastKnownMainUrl).firstOrNull { QrPayloadParser.isOfficialUrl(it) }
            )
            init(app)
            loadUrl(target)
            webView?.let { wv -> onHeadlessRecreated?.invoke(wv) }
        }
    }

    fun init(ctx: Context) {
        if (webView != null) return
        val app = ctx.applicationContext
        appContext = app
        val slot = AccountRegistry.activeSlot(app)
        activeAccountId = slot.id
        val savedOfficial = if (slot.id == AccountRegistry.DEFAULT_ACCOUNT_ID) {
            try {
                AppPrefs.get(app).getString(AppPrefs.KEY_LAST_OFFICIAL_URL, "").orEmpty().trim()
            } catch (e: Exception) {
                ""
            }.ifBlank { slot.lastOfficialUrl }
        } else {
            slot.lastOfficialUrl
        }
        val session = sessions[slot.id] ?: createSession(app, slot.copy(lastOfficialUrl = sanitizeBootUrl(savedOfficial)))
        mirrorActiveSession(session)
    }

    fun get(): WebView? = webView

    /** Normalizes any official URL to a safe cold-boot URL (never /remote/r/ or sub-tabs). */
    fun sanitizeBootUrl(url: String?): String {
        val trimmed = url?.trim().orEmpty()
        if (trimmed.isEmpty() || !QrPayloadParser.isOfficialUrl(trimmed)) {
            return KeepAliveService.START_URL
        }
        if (Regex("/(?:remote/)?r(?:/|$)", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)) {
            return KeepAliveService.START_URL
        }
        val stripped = trimmed
            .replace(Regex("/c/[^/?#]+", RegexOption.IGNORE_CASE), "")
            .replace(
                Regex("/(?:sidecars|customizations|plugins|automations|settings)(?:/[^?#]*)?(?=\\?|#|$)", RegexOption.IGNORE_CASE),
                ""
            )
            .ifBlank { KeepAliveService.START_URL }
        // Bare root antigravity.google.com auto-redirects to /r/<pc-instance> ("Connecting to instance...").
        // Always boot into /remote (All Computers lobby) which renders New Chat, Automations, and Plugins directly.
        if (Regex("^https?://antigravity\\.google\\.com/?(?:\\?.*|#.*)?$", RegexOption.IGNORE_CASE).matches(stripped)) {
            return KeepAliveService.START_URL
        }
        return stripped
    }

    /** Records the latest main-frame URL snapshot for cross-thread origin checks. */
    fun updateKnownUrl(url: String?) {
        val trimmed = url?.trim().orEmpty()
        lastKnownMainUrl = trimmed
        if (QrPayloadParser.isOfficialUrl(trimmed)) {
            val safeOfficial = sanitizeBootUrl(trimmed)
            lastOfficialUrl = safeOfficial
            val app = appContext
            if (app != null) {
                try {
                    val prefs = AppPrefs.get(app)
                    if (prefs.getString(AppPrefs.KEY_LAST_OFFICIAL_URL, "") != safeOfficial) {
                        prefs.edit().putString(AppPrefs.KEY_LAST_OFFICIAL_URL, safeOfficial).apply()
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "Persist last official URL skipped: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    fun currentUrl(): String = webView?.url.orEmpty()

    fun isOfficialPage(): Boolean = QrPayloadParser.isOfficialUrl(webView?.url)

    fun attachToActivity(activity: Activity, container: ViewGroup): WebView {
        if (webView == null) init(activity.applicationContext)
        val wv = webView as WebView
        runOnMain {
            contextWrapper?.setBaseContext(activity)
            (wv.parent as? ViewGroup)?.removeView(wv)
            container.addView(
                wv,
                0,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        return wv
    }

    fun detachFromActivity(container: ViewGroup) {
        runOnMain {
            val wv = webView ?: return@runOnMain
            val parent = wv.parent as? ViewGroup
            if (parent === container) {
                container.removeView(wv)
            } else {
                parent?.removeView(wv)
            }
            contextWrapper?.setBaseContext(appContext ?: container.context.applicationContext)
        }
    }

    fun configure(wv: WebView) {
        val apply = {
            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                setSupportMultipleWindows(true)
                javaScriptCanOpenWindowsAutomatically = true
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                userAgentString = MOBILE_UA
                // Visible hybrid WebView needs page images/fonts/icons to render its UI.
                loadsImagesAutomatically = true
                blockNetworkImage = false
                mediaPlaybackRequiresUserGesture = true
            }
            try {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    wv.setForceDarkAllowed(false)
                }
            } catch (_: Exception) {}
            try {
                if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.ALGORITHMIC_DARKENING)) {
                    androidx.webkit.WebSettingsCompat.setAlgorithmicDarkeningAllowed(wv.settings, false)
                }
            } catch (_: Exception) {}
            try {
                if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.FORCE_DARK)) {
                    androidx.webkit.WebSettingsCompat.setForceDark(
                        wv.settings,
                        androidx.webkit.WebSettingsCompat.FORCE_DARK_OFF
                    )
                }
            } catch (_: Exception) {}
            try {
                wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            } catch (e: Exception) {
                Log.d(TAG, "setRendererPriorityPolicy skipped: ${e.javaClass.simpleName}")
            }
            try {
                ServiceWorkerController.getInstance().serviceWorkerWebSettings.apply {
                    cacheMode = WebSettings.LOAD_DEFAULT
                    allowContentAccess = true
                }
            } catch (e: Exception) {
                Log.d(TAG, "ServiceWorker settings skipped: ${e.javaClass.simpleName}")
            }
            CookieManager.getInstance().apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(wv, true)
            }
            Unit
        }
        runOnMain(apply)
    }

    fun setRendererImportant() {
        runOnMain {
            try {
                webView?.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            } catch (e: Exception) { /* noop */ }
        }
    }

    fun setRendererIdle() {
        runOnMain {
            try {
                webView?.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_BOUND, true)
            } catch (e: Exception) { /* noop */ }
        }
    }

    fun loadInitialIfNeeded(url: String?) {
        val target = validUrl(url) ?: return
        runOnMain {
            val wv = webView ?: return@runOnMain
            if (!hasRequestedLoad) {
                hasRequestedLoad = true
                wv.loadUrl(target)
            }
        }
    }

    /**
     * Reloads the current page when present (preserving the active conversation URL), or
     * loads the fallback URL only when blank. An official current URL always takes priority.
     */
    fun reloadOrLoad(url: String?) {
        val target = validUrl(url)
        runOnMain {
            val wv = webView ?: return@runOnMain
            val current = wv.url
            if (isBlankPage(wv)) {
                if (target != null) {
                    hasRequestedLoad = true
                    Log.i("AG_PERF", "LoadInitial")
                    wv.loadUrl(target)
                }
            } else if (QrPayloadParser.isOfficialUrl(current)) {
                Log.i("AG_PERF", "ReloadCurrent")
                wv.reload()
            } else {
                Log.i("AG_PERF", "ReloadCurrentNonOfficial")
                wv.reload()
            }
        }
    }
    fun loadUrl(url: String?) {
        val target = validUrl(url) ?: return
        runOnMain {
            val wv = webView ?: return@runOnMain
            hasRequestedLoad = true
            wv.loadUrl(target)
        }
    }

    fun warmReloadForRecovery(url: String?) {
        reloadOrLoad(url)
    }

    /**
     * Rebuilds the singleton WebView after the system kills its renderer process and
     * restores the last official conversation URL (falling back to START_URL).
     */
    fun recreateAfterRenderProcessGone(activity: Activity, container: ViewGroup, fallbackUrl: String? = null): WebView {
        val old = webView
        webView = null
        hasRequestedLoad = false
        resetFrameProxies()
        try {
            (old?.parent as? ViewGroup)?.removeView(old)
            old?.destroy()
        } catch (e: Exception) {
            Log.d(TAG, "old WebView cleanup skipped: ${e.javaClass.simpleName}")
        }
        val candidate = listOf(lastOfficialUrl, fallbackUrl, lastKnownMainUrl)
            .firstOrNull { QrPayloadParser.isOfficialUrl(it) }
        val target = sanitizeBootUrl(candidate)
        init(activity.applicationContext)
        val wv = attachToActivity(activity, container)
        configure(wv)
        loadUrl(target)
        Log.i(TAG, "WebView recreated after renderer exit -> $target")
        return wv
    }

    fun resetFrameProxies() {
        topReplyProxy = null
        iframeReplyProxy = null
        hasAppIframe = false
    }

    fun postToAllFrames(payload: JSONObject) {
        val text = payload.toString()
        runOnMain {
            try { topReplyProxy?.postMessage(text) } catch (e: Exception) {
                Log.d(TAG, "topReplyProxy post failed: ${e.javaClass.simpleName}")
            }
            try { iframeReplyProxy?.postMessage(text) } catch (e: Exception) {
                Log.d(TAG, "iframeReplyProxy post failed: ${e.javaClass.simpleName}")
            }
        }
    }

    /**
     * The Remote Agents app (/remote…) renders its UI in the main frame. Only the Remote Control
     * app (/r/<id>, where the bare root also redirects) hosts it in the usercontent iframe.
     */
    private fun mainFrameHostsApp(): Boolean =
        REMOTE_AGENTS_URL.containsMatchIn(lastKnownMainUrl)

    fun postToAppFrame(payload: JSONObject): Boolean {
        // Before this fix a once-seen iframe proxy won forever, so on /remote every command
        // (send, new chat, menus) went to a dead Remote Control iframe and silently vanished.
        val target = if (mainFrameHostsApp()) {
            topReplyProxy
        } else {
            (if (hasAppIframe) iframeReplyProxy else null) ?: topReplyProxy
        } ?: return false
        val text = payload.toString()
        runOnMain {
            try {
                target.postMessage(text)
            } catch (e: Exception) {
                Log.d(TAG, "postToAppFrame failed: ${e.javaClass.simpleName}")
            }
        }
        return true
    }

    fun postContextUsageToFrames(requestId: String, json: String?) {
        val msg = JSONObject().apply {
            put("cmd", "contextUsage")
            put("requestId", requestId)
            if (!json.isNullOrBlank()) {
                try {
                    put("data", JSONObject(json))
                } catch (_: Exception) {
                    put("data", JSONObject.NULL)
                }
            } else {
                put("data", JSONObject.NULL)
            }
        }
        postToAllFrames(msg)
    }

    private fun installDualFrameBridge(wv: WebView, app: Context, session: AccountWebSession) {
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                WebViewCompat.addWebMessageListener(
                    wv,
                    "agShellPort",
                    SHELL_ALLOWED_ORIGINS
                ) { _, message, sourceOrigin, isMainFrame, replyProxy ->
                    val originStr = sourceOrigin.toString()
                    if (isMainFrame) {
                        session.topReplyProxy = replyProxy
                        if (session.accountId == activeAccountId) topReplyProxy = replyProxy
                    } else if (originStr.contains("antigravity.static.usercontent.goog")) {
                        session.iframeReplyProxy = replyProxy
                        session.hasAppIframe = true
                        if (session.accountId == activeAccountId) {
                            iframeReplyProxy = replyProxy
                            hasAppIframe = true
                        }
                    }
                    handleShellPortMessage(app, session, message.data, isMainFrame, replyProxy)
                }
                portBridgeActive = true
                Log.i(TAG, "WebMessageListener agShellPort installed (acct=${session.accountId})")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to install agShellPort listener", e)
        }

        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                val css = readAssetSafe(app, "mobile_patch.css")
                val shellJs = readAssetSafe(app, "shell_ui.js")
                val ctxJs = readAssetSafe(app, "context_usage.js")
                val guardJs = readAssetSafe(app, "headless_guard.js")
                val instancesJs = readAssetSafe(app, "instances_tap.js")
                val domDumpJs = readAssetSafe(app, "dom_dump.js")
                val webrtcTunFixJs = readAssetSafe(app, "webrtc_tun_fix.js")
                val bootstrap = buildString {
                    append("(function(){\n")
                    append("  if (window.__agDocStartInstalled) return;\n")
                    append("  window.__agDocStartInstalled = true;\n")
                    append("  try{\n").append(guardJs).append("\n  }catch(e){}\n")
                    append("  try{ window.__agIceIpMap = ").append(TunFakeIpCompat.getIceIpMapJson()).append(";\n").append(webrtcTunFixJs).append("\n  }catch(e){}\n")
                    // Patch XHR/fetch before the shell starts polling ListInstances.
                    append("  try{\n").append(instancesJs).append("\n  }catch(e){}\n")
                    append("  try{\n").append(domDumpJs).append("\n  }catch(e){}\n")
                    append("  var cssText = ").append(JSONObject.quote(css)).append(";\n")
                    append("  function injectCss(){\n")
                    append("    try{\n")
                    append("      var target = document.head || document.documentElement;\n")
                    append("      if(!target) return false;\n")
                    append("      var s = document.getElementById('ag-mobile-patch-css');\n")
                    append("      if(!s){ s = document.createElement('style'); s.id='ag-mobile-patch-css'; target.appendChild(s); }\n")
                    append("      if(s.textContent !== cssText) s.textContent = cssText;\n")
                    append("      return true;\n")
                    append("    }catch(e){ return false; }\n")
                    append("  }\n")
                    append("  if (!injectCss()) {\n")
                    append("    try {\n")
                    append("      var cssMo = new MutationObserver(function(){ if (injectCss()) { try{ cssMo.disconnect(); }catch(e){} } });\n")
                    append("      cssMo.observe(document, { childList: true, subtree: true });\n")
                    append("    } catch(e){}\n")
                    append("  }\n")
                    append("  function runBoot(){\n")
                    append("    injectCss();\n")
                    append("    try{\n").append(shellJs).append("\n}catch(e){}\n")
                    append("    setTimeout(function(){ injectCss(); try{\n").append(ctxJs).append("\n}catch(e){} }, 500);\n")
                    append("  }\n")
                    append("  if (document.readyState === 'loading') {\n")
                    append("    document.addEventListener('DOMContentLoaded', runBoot, { once: true });\n")
                    append("  } else {\n")
                    append("    runBoot();\n")
                    append("  }\n")
                    append("})();\n")
                }
                WebViewCompat.addDocumentStartJavaScript(wv, bootstrap, SHELL_ALLOWED_ORIGINS)
                TunFakeIpCompat.onIceMapUpdated = { mapJson -> pushIceIpMapToWebViews(mapJson) }
                Log.i(TAG, "DocumentStartJavaScript installed for outer + iframe (${bootstrap.length} chars)")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to install DocumentStartJavaScript", e)
        }
    }

    fun pushIceIpMapToWebViews(mapJson: String) {
        if (mapJson.isBlank()) return
        val js = "try{if(window.__agUpdateIceIpMap)window.__agUpdateIceIpMap($mapJson);}catch(e){}"
        val portCmd = try {
            JSONObject().put("cmd", "setIceIpMap").put("data", JSONObject(mapJson)).toString()
        } catch (_: Exception) { "" }
        runOnMain {
            val seen = HashSet<WebView>()
            sessions.values.forEach { s ->
                if (seen.add(s.webView)) {
                    try { s.webView.evaluateJavascript(js, null) } catch (_: Exception) {}
                }
                if (portCmd.isNotEmpty()) {
                    try { s.topReplyProxy?.postMessage(portCmd) } catch (_: Exception) {}
                    try { s.iframeReplyProxy?.postMessage(portCmd) } catch (_: Exception) {}
                }
            }
            val active = webView
            if (active != null && seen.add(active)) {
                try { active.evaluateJavascript(js, null) } catch (_: Exception) {}
            }
            if (portCmd.isNotEmpty()) {
                try { topReplyProxy?.postMessage(portCmd) } catch (_: Exception) {}
                try { iframeReplyProxy?.postMessage(portCmd) } catch (_: Exception) {}
            }
        }
    }

    private fun handleShellPortMessage(
        app: Context,
        session: AccountWebSession,
        raw: String?,
        isMainFrame: Boolean,
        replyProxy: JavaScriptReplyProxy
    ) {
        if (raw.isNullOrBlank()) return
        val isForeground = session.accountId == activeAccountId
        try {
            val obj = JSONObject(raw)
            if (!isForeground) {
                // Background hot-pooled account: keep its partitioned caches fresh silently, never touch foreground UI.
                when (obj.optString("type")) {
                    "hello" -> {
                        try {
                            val mapStr = TunFakeIpCompat.getIceIpMapJson()
                            if (mapStr.length > 2) {
                                replyProxy.postMessage(
                                    JSONObject().put("cmd", "setIceIpMap").put("data", JSONObject(mapStr)).toString()
                                )
                            }
                        } catch (_: Exception) {}
                    }
                    "conversations" -> {
                        val data = obj.optString("data", "")
                        if (data.isNotBlank() && data.length <= 120_000) {
                            ShellCache.saveConversations(app, data, session.accountId)
                            val bgCb = onBackgroundConversationsSynced
                            if (bgCb != null) runOnMain { bgCb(session.accountId) }
                        }
                    }
                    "profile" -> {
                        val data = obj.optString("data", "")
                        if (data.isNotBlank() && data.length <= 16_000) {
                            ShellCache.saveProfile(app, data, session.accountId)
                            AccountRegistry.upsertProfileFromJson(app, session.accountId, data)
                        }
                    }
                }
                return
            }
            when (obj.optString("type")) {
                "hello" -> {
                    Log.i(TAG, "agShellPort hello from ${if (isMainFrame) "outer" else "iframe"} url=${obj.optString("url").take(80)}")
                    try {
                        val mapStr = TunFakeIpCompat.getIceIpMapJson()
                        if (mapStr.length > 2) {
                            replyProxy.postMessage(
                                JSONObject().put("cmd", "setIceIpMap").put("data", JSONObject(mapStr)).toString()
                            )
                        }
                        replyProxy.postMessage(
                            JSONObject().put("cmd", "setMode").put("mode", currentModeForFrames).toString()
                        )
                        if (currentFirstNameForFrames.isNotBlank()) {
                            replyProxy.postMessage(
                                JSONObject().put("cmd", "setUser").put("name", currentFirstNameForFrames).toString()
                            )
                        }
                        if (currentModeForFrames == "conversation" || currentModeForFrames == "newchat") {
                            replyProxy.postMessage(
                                JSONObject().put("cmd", "requestConversation").toString()
                            )
                        }
                    } catch (_: Exception) {}
                }
                "conversations" -> {
                    val data = obj.optString("data", "")
                    if (data.isNotBlank() && data.length <= 120_000) {
                        runOnMain {
                            if (isOfficialPage()) AndroidBridge.conversationsListener?.invoke(data)
                        }
                    }
                }
                "profile" -> {
                    val data = obj.optString("data", "")
                    if (data.isNotBlank() && data.length <= 16_000) {
                        runOnMain {
                            if (isOfficialPage()) AndroidBridge.profileListener?.invoke(data)
                        }
                    }
                }
                "conversationView" -> {
                    val data = obj.optJSONObject("data")?.toString() ?: obj.optString("data", "")
                    if (data.isNotBlank() && data.length <= 2_000_000) {
                        runOnMain {
                            if (isOfficialPage()) AndroidBridge.conversationViewListener?.invoke(data)
                        }
                    }
                }
                "selectorOptions" -> {
                    val data = obj.optJSONObject("data")?.toString() ?: obj.optString("data", "")
                    if (data.isNotBlank() && data.length <= 160_000) {
                        runOnMain {
                            if (isOfficialPage()) AndroidBridge.selectorOptionsListener?.invoke(data)
                        }
                    }
                }
                "shellState" -> {
                    obj.put("fromIframe", !isMainFrame)
                    val data = obj.toString()
                    runOnMain {
                        if (isOfficialPage()) AndroidBridge.shellStateListener?.invoke(data)
                    }
                }
                "webConversationReady" -> {
                    if (raw.length <= 64000) {
                        val data = obj.toString()
                        runOnMain {
                            if (isOfficialPage()) AndroidBridge.webConversationReadyListener?.invoke(data)
                        }
                    }
                }
                "instances" -> {
                    // Computer list read from the official ListInstances poll (main frame only).
                    val data = obj.optString("data", "")
                    if (isMainFrame && data.isNotBlank() && data.length <= 64_000) {
                        runOnMain { if (isOfficialPage()) AndroidBridge.instancesListener?.invoke(data) }
                    }
                }
                "domDump" -> {
                    val data = obj.optString("data", "")
                    if (data.isNotBlank() && data.length <= 3_000_000) {
                        runOnMain { if (isOfficialPage()) AndroidBridge.domDumpListener?.invoke(data, !isMainFrame) }
                    }
                }
                "webDialog" -> {
                    val data = obj.optString("data", "")
                    if (data.isNotBlank() && data.length <= 32_768) {
                        runOnMain { if (isOfficialPage()) runCatching { AndroidBridge.webDialogListener?.invoke(data) } }
                    }
                }
                "webDialogClosed" -> {
                    val data = obj.optString("data", "")
                    if (data.isNotBlank() && data.length <= 4_096) {
                        runOnMain { if (isOfficialPage()) runCatching { AndroidBridge.webDialogClosedListener?.invoke(data) } }
                    }
                }
                "webActionAck" -> {
                    val data = obj.optString("data", "")
                    if (data.isNotBlank() && data.length <= 16_384) {
                        runOnMain { if (isOfficialPage()) runCatching { AndroidBridge.webActionAckListener?.invoke(data) } }
                    }
                }
                "marketPluginDetail" -> {
                    val data = obj.optString("data", "")
                    if (data.isNotBlank() && data.length <= 196_608) {
                        runOnMain { if (isOfficialPage()) runCatching { AndroidBridge.marketPluginDetailListener?.invoke(data) } }
                    }
                }
                "marketPluginAddResult" -> {
                    val data = obj.optString("data", "")
                    if (data.isNotBlank() && data.length <= 8_192) {
                        runOnMain { if (isOfficialPage()) runCatching { AndroidBridge.marketPluginAddResultListener?.invoke(data) } }
                    }
                }
                "saveChatSnapshot" -> {
                    // Only the top-level official page exports transcript snapshots.
                    val data = obj.optString("data", "")
                    if (isMainFrame && data.isNotBlank() && data.length <= 300_000) {
                        ChatSnapshotStore.saveAsync(app, data)
                    }
                }
                "pageInteractive" -> {
                    val cid = obj.optString("data", "").trim().take(64)
                    runOnMain { if (isOfficialPage()) AndroidBridge.pageInteractiveListener?.invoke(cid) }
                }
                "swipeLock" -> {
                    val locked = obj.optBoolean("locked", false)
                    runOnMain {
                        if (isOfficialPage()) AndroidBridge.swipeLockListener?.invoke(locked)
                    }
                }
                "openConnectionSettings" -> {
                    runOnMain {
                        if (isOfficialPage()) AndroidBridge.connectionSettingsListener?.invoke()
                    }
                }
                "openNotificationSettings" -> {
                    runOnMain {
                        if (isOfficialPage()) AndroidBridge.notificationSettingsListener?.invoke()
                    }
                }
                "theme" -> {
                    runOnMain {
                        if (isOfficialPage()) {
                            AppPrefs.saveTheme(app, false, android.graphics.Color.WHITE)
                            AndroidBridge.themeListener?.invoke(false, android.graphics.Color.WHITE)
                        }
                    }
                }
                "contextUsageRequest" -> {
                    val cid = obj.optString("conversationId", "").trim()
                    val model = obj.optString("modelName", "").trim()
                    val reqId = obj.optString("requestId", "").trim()
                    if (reqId.isNotEmpty()) {
                        BridgeClient.requestContextUsage(app, cid, model) { json ->
                            postContextUsageToFrames(reqId, json)
                        }
                    }
                }
                "contextUsageLive" -> {
                    runOnMain { if (isOfficialPage()) AndroidBridge.contextUsageLiveListener?.invoke(obj.toString()) }
                }
                "composerData" -> {
                    val data = obj.optJSONObject("data")?.toString() ?: obj.optString("data", "")
                    if (data.isNotBlank() && data.length <= 250_000) {
                        runOnMain { if (isOfficialPage()) AndroidBridge.composerDataListener?.invoke(data) }
                    }
                }
                "actionResult" -> {
                    val action = obj.optString("action", "")
                    val ok = obj.optBoolean("ok", false)
                    val error = obj.optString("error", "")
                    runOnMain {
                        AndroidBridge.lastShellActionError = error
                        AndroidBridge.shellActionResultListener?.invoke(action, ok)
                    }
                }
                "composerMenu" -> {
                    val data = obj.optString("data", "")
                    if (data.isNotBlank() && data.length <= 200_000) {
                        runOnMain { AndroidBridge.composerMenuListener?.invoke(data) }
                    }
                }
                "automationsDropdown" -> {
                    if (raw.length <= 120_000) {
                        val data = obj.toString()
                        runOnMain {
                            if (isOfficialPage()) AndroidBridge.automationsDropdownListener?.invoke(data)
                        }
                    }
                }
                "locationPopup" -> {
                    if (raw.length <= 64_000) {
                        val data = obj.toString()
                        runOnMain {
                            if (isOfficialPage()) AndroidBridge.locationPopupListener?.invoke(data)
                        }
                    }
                }
                "tabCache" -> {
                    val tab = obj.optString("tab", "").trim().lowercase()
                    val data = obj.optJSONObject("data")?.toString() ?: obj.optString("data", "")
                    if ((tab == "automations" || tab == "plugins") && data.isNotBlank() && data.length <= 140_000) {
                        val appCtx = app.applicationContext
                        Thread {
                            PreloadCacheStore.saveTabCache(appCtx, tab, data)
                        }.start()
                    }
                }
                "filePreview" -> {
                    val data = obj.optJSONObject("data")?.toString() ?: obj.optString("data", "")
                    if (data.isNotBlank() && data.length <= 1_500_000) {
                        runOnMain {
                            if (isOfficialPage()) AndroidBridge.filePreviewListener?.invoke(data)
                        }
                    }
                }
                "webModels" -> {
                    val data = obj.optJSONObject("data")?.toString() ?: obj.optString("data", "")
                    if (data.isNotBlank() && data.length <= 60_000) {
                        runOnMain { if (isOfficialPage()) AndroidBridge.webModelsListener?.invoke(data) }
                    }
                }
                "localNotify" -> {
                    val kind = obj.optString("kind", "done").trim().ifEmpty { "done" }
                    val title = obj.optString("title", "").trim().take(120)
                    val body = obj.optString("body", "").trim().take(320)
                    val cid = obj.optString("conversationId", "").trim().take(120)
                    val url = obj.optString("url", "").trim()
                    AlertNotificationManager.showAlert(
                        context = app,
                        title = title,
                        body = body,
                        usingPc = false,
                        deepLink = url,
                        sessionId = cid,
                        eventType = kind
                    )
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "agShellPort parse failed: ${e.javaClass.simpleName}")
        }
    }

    private fun readAssetSafe(app: Context, name: String): String = try {
        app.assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText() }
    } catch (e: Exception) {
        Log.e(TAG, "Failed to read asset $name", e)
        ""
    }

    private fun validUrl(url: String?): String? {
        val trimmed = url?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.equals(BLANK_URL, ignoreCase = true)) return null
        return trimmed
    }

    private fun isBlankPage(wv: WebView): Boolean {
        val current = wv.url
        return current.isNullOrBlank() || current.equals(BLANK_URL, ignoreCase = true)
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }
}
