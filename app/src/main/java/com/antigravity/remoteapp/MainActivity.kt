package com.antigravity.remoteapp

import android.Manifest
import android.app.TimePickerDialog
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.InputType
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.util.Base64
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.ConsoleMessage
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/** Native shell modes for MainActivity. */
enum class ShellMode {
    CONVERSATIONS, CONVERSATION_CARD, AUTOMATIONS, PLUGINS, PROFILE, MEOW, SETTINGS, PLAIN
}

/**
 * Single-activity host around the process-wide WebView and the native v1.3.0 shell.
 *
 * Layout is edge-to-edge with a full-screen root: native base layer (Conversations / Profile),
 * swipe-back WebView card, native chrome (bottom nav + permission guide), native subpage stack,
 * and a top overlay container for OAuth / snapshot overlays. The WebView is never destroyed,
 * paused or asked to pause timers.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        @Volatile
        private var coldStartNewChatDone: Boolean = false
        private const val TAG = "MainActivity"
        private val INSTANCE_ID = Regex("[A-Za-z0-9_-]{8,96}")
        private val INSTANCE_ROUTE = Regex("/r/([A-Za-z0-9_-]{8,96})")
        private val REMOTE_CONTROL_URL = Regex("^https://antigravity\\.google\\.com/r/", RegexOption.IGNORE_CASE)
        private const val PATCH_STYLE_ID = "ag_mobile_patch_style"
        private const val MAX_ATTACH_FILES = 10
        private const val MAX_ATTACH_BYTES = 3 * 1024 * 1024
        private const val MAX_TOTAL_ATTACH_BYTES = 15 * 1024 * 1024

        /** True while MainActivity is resumed; read by KeepAliveService warm-hold timeout. */
        @Volatile
        var isForeground = false

        private const val SNAPSHOT_TIMEOUT_MS = 6000L
        private const val REMOTE_SNAPSHOT_TIMEOUT_MS = 1500L
        private const val REMOTE_SNAPSHOT_STALE_MS = 10 * 60 * 1000L
        private const val CONTEXT_USAGE_INJECT_DELAY_MS = 1000L
        private const val SETTINGS_FALLBACK_DELAY_MS = 5000L
        private val BLOCKED_FETCH_DESTS = setOf(
            "image", "video", "audio", "track", "font", "embed", "object"
        )
        private val BLOCKED_MEDIA_FONT_EXTENSIONS = setOf(
            // Images
            "png", "jpg", "jpeg", "jfif", "gif", "webp", "bmp", "svg", "svgz", "ico", "cur",
            "avif", "jxl", "heic", "heif", "apng", "tif", "tiff",
            // Video
            "mp4", "m4v", "mov", "webm", "mkv", "avi", "wmv", "flv", "mpg", "mpeg", "ogv",
            "3gp", "3g2", "m3u8", "mpd", "m4s", "m2ts", "mts",
            // Audio
            "mp3", "wav", "ogg", "oga", "flac", "aac", "m4a", "opus", "weba", "wma", "aiff",
            "aif", "mid", "midi", "mka",
            // Fonts
            "woff", "woff2", "ttf", "otf", "eot", "sfnt", "ttc", "pfb", "pfm", "afm"
        )
        private val UUID_IN_URL_RE = Regex("[a-fA-F0-9]{8}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{12}")
        private val CONVERSATION_PATH_RE = Regex("/c/[a-fA-F0-9]{8}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{12}(?=/|$)")
        private val CONVERSATION_QUERY_KEYS = setOf("conversationid", "cascadeid", "conversation_id", "cascade_id")
        private val assetCache = HashMap<String, String>()
    }

    private lateinit var rootContainer: FrameLayout
    private lateinit var tabSwipeHost: TabSwipeContainer
    private lateinit var baseLayer: ConversationProfileTransitionLayout
    private lateinit var conversationsView: ConversationsView
    private lateinit var profileView: ProfileView
    private lateinit var meowView: MeowView
    private lateinit var webContainer: FrameLayout
    private lateinit var headlessEngineHost: FrameLayout
    private lateinit var webCardHost: SwipeBackCardLayout
    private lateinit var webTransitionVeil: FrameLayout
    private lateinit var webTransitionSnapshot: ImageView
    private lateinit var cardBackButton: ImageView
    private lateinit var chatTopBar: LinearLayout
    private lateinit var chatTopBackBtn: ImageView
    private lateinit var chatModelPill: LinearLayout
    private lateinit var chatModelText: TextView
    private lateinit var chatModelArrow: ImageView
    private lateinit var chatPermissionsBtn: ImageView
    private var veilHideRunnable: Runnable? = null
    private var activeWebCacheKey: String = ""
    private var pendingTargetConversationId: String = ""
    private var lastAllowedConversationUrl: String = ""
    private var conversationTransitionUntil: Long = 0L
    private var webReadyTargetKey: String = ""
    private var webLoadingMaskTargetKey: String = ""
    private var webLoadingMaskTimeout: Runnable? = null
    private val webLoadingMachine = WebLoadingStateMachine()
    private var webLoadingToken: Long = 0L
    private var webLoadingTickRunnable: Runnable? = null
    private var webLoadingRetryRunnable: Runnable? = null
    private var webLoadingLastErrorText: String = ""
    private var webMainFrameHttpStatus: Int = 0
    private var webLoadingLastMode: String = "newchat"
    private var webLoadingLastConversationId: String = ""
    private var webLoadingMaskHideRunnable: Runnable? = null
    private var webLoadingMaskProbeRunnable: Runnable? = null
    private var webLoadErrorRetryRunnable: Runnable? = null
    private var webLoadErrorRetryAttempt: Int = 0
    private var webLoadErrorUrl: String = ""
    private lateinit var chromeLayer: FrameLayout
    private lateinit var conversationsPullAura: PullAuraView
    private lateinit var sharedBottomFog: View
    private lateinit var navBar: ShellNavBarView
    private var navBarShown: Boolean = true
    private lateinit var subpageHost: FrameLayout
    private var lastSubpageTopInset = 0
    private lateinit var overlayContainer: FrameLayout

    private val subpageStack = ArrayDeque<ShellSubPageView>()
    private var connectionView: ConnectionSettingsView? = null
    private var notificationView: NotificationSettingsView? = null
    private var settingsFallbackView: SettingsFallbackView? = null
    private var settingsRootView: SettingsRootView? = null
    private var dataStorageView: DataStorageSettingsView? = null
    private var phoneAgentView: PhoneAgentView? = null
    private var phoneAgentSettingsView: PhoneAgentSettingsView? = null

    private var currentMode: ShellMode = ShellMode.CONVERSATIONS
    private var currentTab: ShellTab = ShellTab.CONVERSATIONS
    private var firstCardMode: String = "newchat"
    private var fromSettings: Boolean = false
    private var returnTabOnCardClose: ShellTab = ShellTab.CONVERSATIONS
    private var firstName: String = ""
    private var profileEmail: String = ""
    private var headerAvatarBitmap: android.graphics.Bitmap? = null
    private var headerAvatarInstant: Boolean = true
    private var lastTabBeforeProfile: ShellTab = ShellTab.CONVERSATIONS
    private var lastShellRoute: String = ""
    private var pendingSettingsCard: Boolean = false
    private var pendingOpenConversationUrl: String? = null
    private var settingsFallbackRunnable: Runnable? = null
    private var trustDialog: android.app.AlertDialog? = null
    private var pcAccountMatchedListener: ((String, AccountSlot) -> Unit)? = null
    private var trustPromptListener: ((TrustCandidate) -> Unit)? = null
    private var computersChangedListener: (() -> Unit)? = null
    private lateinit var conversationOverlay: ConversationOverlayView
    private var allowWebViewRendering: Boolean = false
    private var pendingConversationSendId: String = ""
    private var pendingConversationSendTimeout: Runnable? = null
    private val queueStore: MessageQueueStore by lazy { MessageQueueStore(applicationContext) }
    private var queueReqSeq = 0
    private val queueAckTimeouts = HashMap<String, Runnable>()
    private var activeQueueReqId = ""
    private var activeQueueKey = ""
    private var activeQueueItemId = ""
    private var queueFlushRunnable: Runnable? = null
    private var queueFlushKey = ""
    private var interruptStopReqId = ""
    private var interruptItemId = ""
    private var interruptKey = ""
    private var interruptSendReqId = ""
    private var lastQueueSnapshotWorking = false
    private var pendingRevertOrdinal: Int = -1
    private var pendingRevertText: String = ""
    private var pendingRevertTimeout: Runnable? = null
    private var pendingLegacyStorageRetry: (() -> Unit)? = null
    private var filePreviewCwd: String = ""
    private lateinit var conversationSidePanel: ConversationSidePanelView
    private lateinit var preloadedTabsView: PreloadedTabsView
    private lateinit var nativeAutomationsView: NativeAutomationsView
    private lateinit var nativePluginsView: NativePluginsView
    private lateinit var uiPluginPanelView: UiPluginPanelView
    private var automationsHarvestToken = 0
    private var currentPermissionPreset: String = "Turbo"
    private var currentModelName: String = ""
    private var olderLoadTimeout: Runnable? = null
    private var pendingFilePreviewReqId: String = ""
    private var pendingFilePreviewUri: String = ""
    private var pendingFilePreviewName: String = ""
    private var pendingFilePreviewTimeout: Runnable? = null
    private var filePreviewDialog: android.app.AlertDialog? = null
    private var filePreviewSeq: Int = 0
    private var locationPopupDialog: android.app.AlertDialog? = null
    private var locationPopupSeq: Int = 0
    private lateinit var webDialogController: WebDialogBridgeController
    private var attachSeq: Int = 0
    @Volatile private var lastAttachLabel: String = ""
    @Volatile private var lastAttachThumbnail: Bitmap? = null
    private val attachedComposerItems = mutableListOf<ComposerAttachmentItem>()
    private val pendingAttachBatches = HashMap<String, List<ComposerAttachmentItem>>()
    private var automationReqSeq: Int = 0

    private var oauthOverlay: FrameLayout? = null
    private var oauthWebView: WebView? = null
    private var pendingFileCallback: ValueCallback<Array<Uri>>? = null

    private var isDesktopUa = false
    private var currentDark = false
    private var currentPaletteDark = false
    private var currentBgColor = Color.WHITE

    private var insetLeft = 0
    private var insetTop = 0
    private var insetRight = 0
    private var insetBarsBottom = 0
    private var imeBottom = 0

    private var pendingBatteryAfterNotification = false
    private var permissionOnboardingStarted = false
    private var lastProxyDialogAtMs = 0L
    private var lastTunAutoReloadAtMs = 0L
    private var lastPreloadPrioritySig = ""
    private var proxyWarningDialog: AlertDialog? = null
    private var lastProxyResult: ProxyDiagnostics.Result? = null
    private var lastProxyDetail: String = ""

    private var deepLinkHandled = false
    private var pendingOpenTerminal = false
    private var lastConversationPreloadAt = 0L
    private val conversationRecoverBackoff = Backoff(baseMs = 3_000L, capMs = 60_000L)
    private var conversationRecoverRunnable: Runnable? = null
    private val webLoadErrorBackoff = Backoff(baseMs = 900L, capMs = 30_000L)
    private val networkListener: (Boolean) -> Unit = { online ->
        if (online) onNetworkRegained() else onNetworkLost()
    }

    // ---- Conversation-list connection banner (red, under the search bar) ----
    private var conversationsSyncedSinceArm = false
    private var conversationsStalled = false
    private var bannerProblemSince = 0L
    private var bannerGraceRunnable: Runnable? = null
    private val BANNER_GRACE_MS = 8_000L
    private var conversationsSyncWatchdog: Runnable? = null
    private val conversationsSyncTimeoutMs = 20_000L

    private fun updateConversationsConnectionBanner() {
        if (!::conversationsView.isInitialized) return
        val onboarding = isOnboardingPage()
        val netIssue = !ConnectionSupervisor.isOnline || webLoadErrorUrl.isNotBlank() || conversationsStalled
        val bridgeOffline = !BridgeAutoDiscovery.isBridgeConnected
        val proxyCase = lastProxyResult?.let { it.isUnhandledIssue || (netIssue && (it.isProxyLikely || it.isDnsBroken)) } == true
        val nowUp = SystemClock.uptimeMillis()
        val hasProblem = proxyCase || netIssue || bridgeOffline
        if (!hasProblem) bannerProblemSince = 0L else if (bannerProblemSince == 0L) bannerProblemSince = nowUp
        // Silent auto-repair: hide the banner during the retry grace period.
        val graceEnd = bannerProblemSince + BANNER_GRACE_MS
        val attempting = hasProblem && (nowUp < graceEnd || nowUp < conversationsRetryingUntil)
        bannerGraceRunnable?.let { uiHandler.removeCallbacks(it) }
        bannerGraceRunnable = null
        val blockReason = BridgeTrustManager.lastBlockReason
        val pendingCand = BridgeTrustManager.lastPendingCandidate
        when {
            onboarding && !conversationsSyncedSinceArm -> {
                conversationsView.setConnectionBanner(
                    "Complete account onboarding, tap to continue",
                    "onboarding"
                ) { openOnboardingOverlay() }
                if (!onboardingPromptedForSession) {
                    onboardingPromptedForSession = true
                    openOnboardingOverlay()
                }
            }
            !onboarding && attempting -> {
                conversationsView.setConnectionBanner(null)
                val wait = maxOf(graceEnd, conversationsRetryingUntil) - nowUp
                if (wait > 0) {
                    val runnable = Runnable { updateConversationsConnectionBanner() }
                    bannerGraceRunnable = runnable
                    uiHandler.postDelayed(runnable, wait + 100L)
                }
            }
            proxyCase ->
                conversationsView.setConnectionBanner(
                    "Proxy/VPN issue detected, tap for advice",
                    "advice"
                ) {
                    maybeDiagnoseProxyIssue(detail = lastProxyDetail, force = true, showDialog = true)
                }
            netIssue ->
                conversationsView.setConnectionBanner("Network issue, tap to retry", "retry") { retryConversationsNow() }
            bridgeOffline && blockReason == "account_mismatch" ->
                conversationsView.setConnectionBanner(
                    "PC paused: different account on PC, tap to view",
                    "view"
                ) { openConnectionSubpage() }
            bridgeOffline && (blockReason == "trust_required" || blockReason == "trust_expired") && pendingCand != null ->
                conversationsView.setConnectionBanner(
                    "Trust computer to connect PC Bridge, tap to review",
                    "review"
                ) { showTrustPrompt(pendingCand) }
            bridgeOffline ->
                conversationsView.setConnectionBanner("PC Bridge disconnected, tap to reconnect", "reconnect") {
                    conversationsView.setConnectionBanner("Reconnecting PC Bridge…")
                    val token = AppPrefs.bridgeToken(this).trim()
                    if (token.isEmpty()) {
                        BridgeAutoDiscovery.discoverAndPairIfNeeded(applicationContext, force = true) {
                            updateConversationsConnectionBanner()
                        }
                    } else {
                        BridgeAutoDiscovery.triggerPcReconnect(applicationContext) { result ->
                            updateConversationsConnectionBanner()
                            if (!result.connected && result.pcNotified) {
                                Toast.makeText(this, "Reconnect signal sent; still waiting for computer", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }
            else -> conversationsView.setConnectionBanner(null)
        }
    }

    private fun isPcBridgeLocalCommand(text: String): Boolean =
        text.trim().equals("/pc_bridge", ignoreCase = true)

    private fun handlePcBridgeLocalCommand(sendId: String = "") {
        if (sendId.isNotEmpty() && ::conversationOverlay.isInitialized) {
            conversationOverlay.onSendResult(sendId, true)
            attachedComposerItems.clear()
            pendingAttachBatches.clear()
        }
        val token = AppPrefs.bridgeToken(this).trim()
        if (token.isEmpty()) {
            Toast.makeText(this, "PC Bridge is not paired yet", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "Reconnecting PC Bridge…", Toast.LENGTH_SHORT).show()
        if (::conversationsView.isInitialized && currentMode == ShellMode.CONVERSATIONS) {
            conversationsView.setConnectionBanner("Reconnecting PC Bridge…")
        }
        BridgeAutoDiscovery.triggerPcReconnect(applicationContext) { result ->
            updateConversationsConnectionBanner()
            if (result.connected) {
                Toast.makeText(this, "PC Bridge reconnected", Toast.LENGTH_SHORT).show()
                if (::nativeAutomationsView.isInitialized && nativeAutomationsView.visibility == View.VISIBLE) {
                    nativeAutomationsView.refreshFromPcBridge()
                }
                if (::nativePluginsView.isInitialized) {
                    nativePluginsView.refreshInventory(showSpinner = false)
                }
            } else if (result.pcNotified) {
                Toast.makeText(this, "Reconnect signal sent; still waiting for computer", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, "Could not reach PC Bridge; check PC is online", Toast.LENGTH_LONG).show()
            }
        }
    }

    private var conversationsRetryingUntil = 0L

    private var onboardingPromptedForSession = false
    private var onboardingOverlay: FrameLayout? = null
    private var onboardingWebView: WebView? = null
    private var onboardingSawTargetPage = false
    private var onboardingCompletionCheckRunnable: Runnable? = null
    private val onboardingPopupWebViews = mutableListOf<WebView>()

    private fun isOnboardingUrl(url: String?): Boolean =
        !url.isNullOrBlank() && url.contains("onboarding", ignoreCase = true)

    private fun isOnboardingPage(): Boolean = isOnboardingUrl(WebViewHolder.currentUrl())

    /** Immediate manual retry: reset backoffs, nudge the page streams, and reload the official page. */
    private fun retryConversationsNow() {
        conversationsRetryingUntil = SystemClock.uptimeMillis() + 8_000L
        conversationRecoverBackoff.reset()
        webLoadErrorBackoff.reset()
        cancelWebLoadErrorRetry()
        BridgeAutoDiscovery.onNetworkChanged(applicationContext)
        TunFakeIpCompat.evaluateAsync(applicationContext, force = true) {
            ConnectionSupervisor.softReconnect()
            WebViewHolder.reloadOrLoad(KeepAliveService.START_URL)
            maybeDiagnoseProxyIssue(detail = "", force = true, showDialog = false)
        }
        armConversationsSyncWatchdog()
        updateConversationsConnectionBanner()
        uiHandler.postDelayed({ updateConversationsConnectionBanner() }, 8_100L)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun openOnboardingOverlay() {
        if (onboardingOverlay != null) return
        closeOAuthPopup(refreshMain = false)
        val slot = AccountRegistry.activeSlot(this)
        val overlay = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(0x99000000.toInt())
            setPadding(insetLeft, insetTop, insetRight, maxOf(insetBarsBottom, imeBottom))
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ).apply { setMargins(dp(12), dp(12), dp(12), dp(12)) }
        }
        val child = WebView(this)
        val isolated = slot.profileName != AccountRegistry.DEFAULT_PROFILE_NAME &&
            AccountRegistry.isMultiProfileSupported()
        if (isolated) runCatching { androidx.webkit.WebViewCompat.setProfile(child, slot.profileName) }
        val cm = (if (isolated) {
            runCatching {
                androidx.webkit.ProfileStore.getInstance().getProfile(slot.profileName)?.cookieManager
            }.getOrNull()
        } else null) ?: CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(child, true)
        child.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        )
        child.setBackgroundColor(Color.WHITE)
        child.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            setSupportMultipleWindows(true)
            userAgentString = AccountRegistry.resolveChromeMobileUserAgent(this@MainActivity)
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(12), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48))
        }
        topBar.addView(TextView(this).apply {
            text = "完成初次引导·${slot.email.ifBlank { slot.displayName() }}"
            setTextColor(0xFF1F1F1F.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = ShellFonts.medium(this@MainActivity)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        topBar.addView(TextView(this).apply {
            text = "⟳"
            setTextColor(0xFF444746.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            setOnClickListener { runCatching { child.reload() } }
        })
        topBar.addView(TextView(this).apply {
            text = "✕"
            setTextColor(0xFF444746.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            setOnClickListener { closeOnboardingOverlay(completed = false, refreshMain = true) }
        })
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3))
        }

        fun checkOnboardingUrl(u: String?) {
            if (u.isNullOrBlank()) return
            if (isOnboardingUrl(u)) {
                onboardingSawTargetPage = true
            } else if (onboardingSawTargetPage && isAntigravityHost(u) && !isOnboardingUrl(u)) {
                closeOnboardingOverlay(completed = true, refreshMain = true)
            }
        }

        child.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, u: String?) {
                super.onPageFinished(view, u)
                runCatching { cm.flush() }
                checkOnboardingUrl(u)
            }

            override fun doUpdateVisitedHistory(view: WebView?, u: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, u, isReload)
                checkOnboardingUrl(u)
            }
        }
        child.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progressBar.progress = newProgress
                progressBar.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
            }

            override fun onCreateWindow(
                view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?
            ): Boolean {
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                val popup = WebView(this@MainActivity)
                popup.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView?, req: WebResourceRequest?): Boolean {
                        val target = req?.url?.toString()
                        if (!target.isNullOrBlank()) child.loadUrl(target)
                        onboardingPopupWebViews.remove(popup)
                        runCatching { popup.destroy() }
                        return true
                    }
                }
                onboardingPopupWebViews.add(popup)
                transport.webView = popup
                resultMsg.sendToTarget()
                return true
            }
        }
        val startUrl = WebViewHolder.currentUrl().takeIf { isOnboardingUrl(it) }
            ?: "https://antigravity.google.com/remote?path=%2Fonboarding"
        child.loadUrl(startUrl)

        val checkRunnable = object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed || onboardingOverlay != overlay) {
                    onboardingCompletionCheckRunnable = null
                    return
                }
                onboardingWebView?.evaluateJavascript("window.location.href") { raw ->
                    val u = raw?.trim()?.trim('"')
                    checkOnboardingUrl(u)
                }
                onboardingCompletionCheckRunnable?.let { uiHandler.postDelayed(it, 1200L) }
            }
        }
        onboardingCompletionCheckRunnable = checkRunnable
        card.addView(topBar)
        card.addView(progressBar)
        card.addView(child)
        overlay.addView(card)
        overlayContainer.addView(overlay)
        onboardingOverlay = overlay
        onboardingWebView = child
        onboardingSawTargetPage = false
        updateSystemBarIcons()
        uiHandler.postDelayed(checkRunnable, 1200L)
    }

    private fun closeOnboardingOverlay(completed: Boolean, refreshMain: Boolean) {
        onboardingCompletionCheckRunnable?.let { uiHandler.removeCallbacks(it) }
        onboardingCompletionCheckRunnable = null
        onboardingOverlay?.let { ov ->
            (ov.parent as? ViewGroup)?.removeView(ov)
            ov.removeAllViews()
        }
        onboardingOverlay = null
        onboardingWebView?.let { wv ->
            runCatching { wv.stopLoading() }
            runCatching { wv.destroy() }
        }
        onboardingWebView = null
        onboardingPopupWebViews.forEach { runCatching { it.destroy() } }
        onboardingPopupWebViews.clear()
        onboardingSawTargetPage = false
        runCatching { CookieManager.getInstance().flush() }
        runCatching {
            val slot = AccountRegistry.activeSlot(this)
            if (slot.profileName != AccountRegistry.DEFAULT_PROFILE_NAME &&
                AccountRegistry.isMultiProfileSupported()
            ) {
                androidx.webkit.ProfileStore.getInstance()
                    .getProfile(slot.profileName)?.cookieManager?.flush()
            }
        }
        updateSystemBarIcons()
        if (completed) onboardingPromptedForSession = false
        if (refreshMain) {
            WebViewHolder.loadUrl(KeepAliveService.START_URL)
            conversationsStalled = false
            armConversationsSyncWatchdog()
            updateConversationsConnectionBanner()
        }
    }

    /** Starts (or restarts) the "list never synced" watchdog; a sync clears the stalled state. */
    private fun armConversationsSyncWatchdog() {
        conversationsSyncWatchdog?.let { uiHandler.removeCallbacks(it) }
        conversationsSyncedSinceArm = false
        val r = Runnable {
            conversationsSyncWatchdog = null
            if (!conversationsSyncedSinceArm) {
                conversationsStalled = true
                updateConversationsConnectionBanner()
            }
        }
        conversationsSyncWatchdog = r
        uiHandler.postDelayed(r, conversationsSyncTimeoutMs)
        uiHandler.postDelayed({ updateConversationsConnectionBanner() }, 4_000L)
    }

    private var lastPcPinsFetchAt = 0L

    private fun refreshPcPinnedConversations(force: Boolean = false) {
        if (!BridgeClient.isConfigured(this)) return
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastPcPinsFetchAt < 15_000L) return
        lastPcPinsFetchAt = now
        BridgeClient.requestPinnedConversations(this) { ids ->
            if (ids != null && ::conversationsView.isInitialized) {
                conversationsView.setPcPinnedOrder(ids)
            }
        }
    }

    private fun onConversationsSynced() {
        conversationsSyncedSinceArm = true
        conversationsStalled = false
        webLoadErrorUrl = ""
        webLoadErrorRetryAttempt = 0
        onboardingPromptedForSession = false
        if (lastProxyResult?.isAutoHealed == true) {
            lastProxyResult = null
            lastProxyDetail = ""
        }
        updateConversationsConnectionBanner()
    }
    private var snapshotOverlay: View? = null
    private var snapshotDismissRunnable: Runnable? = null
    private var bitmapCaptureRunnable: Runnable? = null
    private var snapshotSessionActive = false

    private val uiHandler = Handler(Looper.getMainLooper())

    private var newChatGuardUntil = 0L
    private var newChatFallbackRunnable: Runnable? = null
    private var lastShellHasConvView = false
    private var lastShellMode = ""

    private var nativeModels: List<NativeModelOption> = emptyList()
    private var nativeModelsLoadedAt = 0L
    private var nativeModelsLoading = false
    private var nativePendingShowMenu = false
    private var nativeModelUserSelected = false
    private var nativeSelectedModelId = ""
    private var nativeSelectedModelName = ""
    private var nativeSelectedThinkingId = ""
    private var nativeWebModels: List<NativeModelOption> = emptyList()
    private var nativeWebModelsLoadedAt = 0L
    private var nativeMenuRequestedAt = 0L

    private fun cancelNewChatFallback() {
        newChatFallbackRunnable?.let { uiHandler.removeCallbacks(it) }
        newChatFallbackRunnable = null
    }

    private val fileChooserLauncher: ActivityResultLauncher<Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = pendingFileCallback
            pendingFileCallback = null
            if (callback == null) return@registerForActivityResult
            val data = result.data
            if (result.resultCode != RESULT_OK || data == null) {
                callback.onReceiveValue(null)
                return@registerForActivityResult
            }
            val clip = data.clipData
            val uris: Array<Uri>? = when {
                clip != null -> Array(clip.itemCount) { index -> clip.getItemAt(index).uri }
                data.data != null -> arrayOf(data.data!!)
                else -> null
            }
            callback.onReceiveValue(uris)
        }
    private val attachmentPickerLauncher: ActivityResultLauncher<Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val data = result.data ?: return@registerForActivityResult
            val uris = LinkedHashSet<Uri>()
            val clip = data.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) clip.getItemAt(i)?.uri?.let { uris.add(it) }
            } else {
                data.data?.let { uris.add(it) }
            }
            if (uris.isNotEmpty()) attachPickedUris(uris.toList())
        }

    private val photoPickerLauncher: ActivityResultLauncher<PickVisualMediaRequest> =
        registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_ATTACH_FILES)) { uris ->
            if (!uris.isNullOrEmpty()) attachPickedUris(uris)
        }

    private val phoneAgentFolderLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri == null) return@registerForActivityResult
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            PhoneAgentConfig.addAllowedTreeUri(this, uri.toString())
            PhoneAgentConfig.setAllowFileAccess(this, true)
            phoneAgentSettingsView?.refreshAll()
            phoneAgentView?.refreshHeaderState()
        }


    private val notificationPermissionLauncher: ActivityResultLauncher<String> =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            AppPrefs.markNotificationPermissionPrompted(this)
            val fromOnboarding = pendingBatteryAfterNotification
            pendingBatteryAfterNotification = false
            refreshConnectionState()
            refreshNotificationState()
            if (fromOnboarding) {
                if (!isIgnoringBatteryOptimizations()) openBatteryOptimizationSettings()
            } else if (!granted) {
                Toast.makeText(this, R.string.guide_enable_notification, Toast.LENGTH_SHORT).show()
            }
        }

    private val cameraPermissionLauncher: ActivityResultLauncher<String> =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startQrScan()
            } else {
                Toast.makeText(this, R.string.qr_scan_camera_denied, Toast.LENGTH_SHORT).show()
            }
        }

    private val panelCameraPermissionLauncher: ActivityResultLauncher<String> =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                Toast.makeText(this, "Camera permission granted", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, R.string.qr_scan_camera_denied, Toast.LENGTH_SHORT).show()
            }
        }

    private val scanLauncher: ActivityResultLauncher<Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val contents = result.data?.getStringExtra(QrScannerActivity.EXTRA_QR_RESULT)
                ?: return@registerForActivityResult
            val trimmed = contents.trim()
            if (trimmed.startsWith("agbridge://", ignoreCase = true) || trimmed.contains("\"ag_bridge_pair\"")) {
                handlePairQrPayload(trimmed)
                return@registerForActivityResult
            }
            val parsed = QrPayloadParser.parse(trimmed)
            val url = parsed.url
            if (url == null) {
                val host = try { Uri.parse(trimmed).host.orEmpty() } catch (_: Exception) { "" }
                if (host.isNotBlank()) Log.w(TAG, "QR rejected host=$host")
                val msg = if (parsed.errorRes == R.string.qr_scan_not_official && host.isNotBlank()) {
                    "${getString(R.string.qr_scan_not_official)} ($host)"
                } else {
                    getString(parsed.errorRes ?: R.string.qr_scan_invalid)
                }
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                return@registerForActivityResult
            }
            Toast.makeText(this, R.string.qr_scan_opened, Toast.LENGTH_SHORT).show()
            openDeepLinkCard(url)
        }

    private val pairCameraPermissionLauncher: ActivityResultLauncher<String> =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                launchPairScanner()
            } else {
                Toast.makeText(this, R.string.qr_scan_camera_denied, Toast.LENGTH_SHORT).show()
            }
        }

    private val pairScanLauncher: ActivityResultLauncher<Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val contents = result.data?.getStringExtra(QrScannerActivity.EXTRA_QR_RESULT)
                ?: return@registerForActivityResult
            handlePairQrPayload(contents)
        }

    private val legacyStoragePermissionLauncher: ActivityResultLauncher<String> =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val retry = pendingLegacyStorageRetry
            pendingLegacyStorageRetry = null
            if (granted) {
                retry?.invoke()
            } else {
                Toast.makeText(this, "Storage permission is required to save to Downloads", Toast.LENGTH_SHORT).show()
            }
        }

    private var bridgeUrlReceiver: BroadcastReceiver? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(
            androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_NO
        )
        super.onCreate(savedInstanceState)
        bridgeUrlReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != PushService.ACTION_BRIDGE_URL_UPDATED) return
                val url = intent.getStringExtra(PushService.EXTRA_BRIDGE_URL)?.trim().orEmpty()
                if (url.isNotEmpty() && (url.startsWith("https://") || url == AppPrefs.bridgeUrl(applicationContext))) {
                    runOnUiThread {
                        BridgeClient.clearContextCache()
                        runCatching { BridgeAutoDiscovery.discoverAndPairIfNeeded(applicationContext) }
                        if (::preloadedTabsView.isInitialized) hidePreloadedTabs()
                        if (!isFinishing && !isDestroyed) {
                            WebViewHolder.reloadOrLoad(KeepAliveService.START_URL)
                        }
                        Toast.makeText(applicationContext, "已切换到新的电脑连接地址", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        ContextCompat.registerReceiver(
            this,
            bridgeUrlReceiver,
            IntentFilter(PushService.ACTION_BRIDGE_URL_UPDATED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        WindowCompat.setDecorFitsSystemWindows(window, false)
        configureCutoutMode()
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.navigationBarDividerColor = Color.TRANSPARENT
        }

        currentDark = false
        currentPaletteDark = false
        currentBgColor = Color.WHITE
        window.decorView.setBackgroundColor(Color.WHITE)

        rootContainer = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            clipChildren = false
            clipToPadding = false
            setBackgroundColor(currentBgColor)
        }

        baseLayer = ConversationProfileTransitionLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(currentBgColor)
        }
        conversationsView = ConversationsView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        profileView = ProfileView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            visibility = View.INVISIBLE
            onAddAccount = { handleAddAccount() }
            onSwitchAccount = { email -> switchAccount(email) }
        }
        meowView = MeowView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            visibility = View.GONE
            palette = ShellPalette.of(currentDark)
        }
        baseLayer.addView(profileView)
        baseLayer.addView(conversationsView)
        baseLayer.addView(meowView)

        webContainer = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(currentBgColor)
        }
        webCardHost = SwipeBackCardLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(currentBgColor)
            visibility = View.GONE
            swipeEnabled = false
        }
        webCardHost.addView(webContainer)

        webTransitionSnapshot = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.MATRIX
            visibility = View.GONE
        }
        webTransitionVeil = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(if (currentDark) 0xFF131314.toInt() else Color.WHITE)
            visibility = View.GONE
            isClickable = false
            isFocusable = false
            addView(webTransitionSnapshot)
        }

        cardBackButton = ImageView(this).apply {
            setImageResource(R.drawable.ic_arrow_back)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            contentDescription = getString(R.string.card_back)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = shellOvalBg(if (currentDark) 0xCC2D2E30.toInt() else 0xCCFFFFFF.toInt())
            setColorFilter(ShellPalette.of(currentDark).text)
            elevation = dp(4).toFloat()
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP or Gravity.START).apply {
                topMargin = dp(8)
                marginStart = dp(8)
            }
            setOnClickListener { handleCardBack() }
        }

        // Translucent top-to-bottom fading conversation top bar (108dp, fades from ~1/3 down)
        val initialPalette = ShellPalette.of(currentDark)
        chatTopBackBtn = shellIcon(R.drawable.ic_arrow_back, initialPalette.text, 24).apply {
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = shellOvalBg(if (currentDark) 0xFF282A2C.toInt() else Color.WHITE)
            elevation = dp(3).toFloat()
            contentDescription = getString(R.string.card_back)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            setOnClickListener { handleCardBack() }
        }
        chatModelText = shellText("Model", initialPalette.text, 20f, bold = false, maxLines = 1).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            ellipsize = android.text.TextUtils.TruncateAt.END
            maxWidth = dp(185)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        chatModelArrow = ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron_down_obtuse)
            setColorFilter(initialPalette.textSecondary)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply {
                marginStart = dp(5)
            }
        }
        chatModelPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            elevation = 0f
            setPadding(dp(8), dp(8), dp(10), dp(8))
            background = shellRippleBg(Color.TRANSPARENT, dp(18).toFloat(), initialPalette.ripple)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
                marginEnd = dp(12)
            }
            addView(chatModelText)
            addView(chatModelArrow)
            setOnClickListener { showNativeModelMenu() }
        }
        chatPermissionsBtn = shellIcon(R.drawable.ic_shield_check, initialPalette.textSecondary, 32).apply {
            setPadding(dp(11), dp(11), dp(11), dp(11))
            background = shellRippleBg(Color.TRANSPARENT, dp(27).toFloat(), initialPalette.ripple)
            contentDescription = "Permissions \u00B7 $currentPermissionPreset"
            layoutParams = LinearLayout.LayoutParams(dp(54), dp(54))
            setOnClickListener { showNativePermissionSettings() }
        }
        chatTopBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP or Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(32))
            background = chatTopBarGradient(currentDark)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(99),
                Gravity.TOP
            )
            addView(chatTopBackBtn)
            addView(chatModelPill)
            addView(chatPermissionsBtn)
        }

        chromeLayer = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isClickable = false
            isFocusable = false
            clipChildren = false
            clipToPadding = false
        }
        conversationsPullAura = PullAuraView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        chromeLayer.addView(conversationsPullAura)
        sharedBottomFog = View(this).apply {
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            background = bottomFogGradient(false)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(336),
                Gravity.BOTTOM
            )
        }
        chromeLayer.addView(sharedBottomFog)
        navBar = ShellNavBarView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                bottomMargin = dp(12)
            }
            palette = ShellPalette.of(currentDark)
            selectedTab = currentTab
            onTabSelected = { tab -> selectTab(tab) }
            onNewChatClick = { openNewChatCard() }
            onNewChatLongPress = { openPhoneAgentSubpage() }
        }
        chromeLayer.addView(navBar)

        subpageHost = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            visibility = View.GONE
        }

        overlayContainer = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isClickable = false
            isFocusable = false
        }

        headlessEngineHost = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.TRANSPARENT)
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }

        tabSwipeHost = TabSwipeContainer(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            clipChildren = false
            clipToPadding = false
            onSwipeLeft = { swipeToAdjacentTab(+1) }
            onSwipeRight = { swipeToAdjacentTab(-1) }
        }
        tabSwipeHost.addView(baseLayer)
        tabSwipeHost.addView(webCardHost)

        // Keep the headless engine at the bottom of the z-order, always VISIBLE and full-size,
        // behind the opaque native UI layers.
        rootContainer.addView(headlessEngineHost)
        rootContainer.addView(tabSwipeHost)
        rootContainer.addView(chromeLayer)
        rootContainer.addView(subpageHost)
        rootContainer.addView(overlayContainer)
        setContentView(rootContainer)

        conversationsView.palette = ShellPalette.of(currentDark)
        conversationsView.onConversationSelected = { item -> openConversationItem(item) }
        conversationsView.onNewChatRequested = { openNewChatCard() }
        conversationsView.onTerminalRequested = { openTerminalWithAuth() }
        conversationsView.onLoadMoreRequested = {
            WebViewHolder.postToAppFrame(JSONObject().put("cmd", "loadMoreConversations"))
        }
        conversationsView.onPullAuraChanged = { pullPx, progress ->
            updateConversationsPullAura(pullPx, progress)
        }
        conversationsView.onConversationAction = { item, action, newTitle ->
            val payload = JSONObject()
                .put("cmd", "conversationAction")
                .put("id", item.id)
                .put("action", action)
            if (!newTitle.isNullOrBlank()) {
                payload.put("newTitle", newTitle)
            }
            WebViewHolder.postToAppFrame(payload)
        }
        profileView.palette = ShellPalette.originalLightPalette()
        profileView.onAddAccount = { handleAddAccount() }
        profileView.onSwitchAccount = { accountId -> switchAccount(accountId) }
        profileView.onRemoveAccount = { slot -> confirmRemoveAccount(slot) }
        profileView.onScanConnect = { launchQrScan() }
        profileView.onSignIn = { openSignInFlow() }
        profileView.onSignOut = { confirmSignOut() }
        profileView.onUpgrade = { handleUpgrade() }
        profileView.onSettings = { openSettingsCard() }
        profileView.onBackClick = { handleBackPressed() }
        conversationsView.onProfileClick = { showProfileScreen() }
        conversationsView.onAvatarPreload = { profileView.ensureHighResAvatar() }
        profileView.onAvatarLoaded = { bitmap, instant ->
            headerAvatarBitmap = bitmap
            headerAvatarInstant = instant
            refreshHeaderProfile()
            if (::baseLayer.isInitialized) baseLayer.refreshSharedAvatarVisual()
        }
        baseLayer.palette = ShellPalette.originalLightPalette()
        baseLayer.onNavBarTransform = { visible, dyPx, alpha, interactive ->
            if (::navBar.isInitialized) {
                if (!visible) {
                    navBar.visibility = View.GONE
                } else {
                    navBar.visibility = View.VISIBLE
                    navBar.translationY = dyPx - insetBarsBottom
                    navBar.alpha = alpha
                    navBar.setInteractionEnabled(interactive)
                }
            }
            if (::sharedBottomFog.isInitialized) {
                if (!visible || currentTab == ShellTab.MEOW) {
                    sharedBottomFog.visibility = View.GONE
                    sharedBottomFog.alpha = 1f
                } else {
                    sharedBottomFog.visibility = View.VISIBLE
                    sharedBottomFog.alpha = alpha
                }
            }
        }
        baseLayer.onProfileEntered = { commitProfileModeAfterTransition() }
        baseLayer.onExitCompleted = { showConversationsScreen() }
        baseLayer.onAbortToConversations = { reconcileAbortToConversations() }
        baseLayer.onTransitionBusyChanged = { busy ->
            if (busy && ::conversationsPullAura.isInitialized) {
                conversationsPullAura.setPull(0f, 0f)
            }
            if (busy && ::navBar.isInitialized) {
                navBar.setInteractionEnabled(false)
            }
            updateTabSwipeEnabled()
        }
        baseLayer.attach(profileView, conversationsView)

        webCardHost.onSwipeBackCompleted = { handleCardClosedBySwipe() }

        window.decorView.setBackgroundColor(currentBgColor)
        applyWebTheme(currentDark, currentBgColor)

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            applySafeInsets(
                bars.left,
                bars.top,
                bars.right,
                bars.bottom,
                ime.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(rootContainer)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBackPressed()
            }
        })

        ConnectionSupervisor.start(applicationContext)
        ConnectionSupervisor.listeners.add(networkListener)
        ConversationBitmapCache.preloadRecentAsync(applicationContext)
        AndroidBridge.themeListener = { isDark, color -> applyWebTheme(isDark, color) }
        AndroidBridge.pageInteractiveListener = { _ ->
            Log.i("AG_PERF", "PageInteractive")
            resetWebLoadErrorRetry()
            dismissSnapshot()
        }
        AndroidBridge.conversationsListener = { json ->
            ShellCache.saveConversations(this, json)
            conversationsView.setConversationsJson(ShellCache.conversationsJsonMerged(this))
            conversationsView.setLoading(false)
            onConversationsSynced()
            refreshPcPinnedConversations()
            // Re-prioritize preload immediately when finished/pinned state changes (5s debounce).
            val sig = json.hashCode().toString()
            val now = SystemClock.uptimeMillis()
            val sigChanged = sig != lastPreloadPrioritySig
            if ((sigChanged && now - lastConversationPreloadAt > 5_000L) || now - lastConversationPreloadAt > 30_000L) {
                lastPreloadPrioritySig = sig
                lastConversationPreloadAt = now
                Thread { PreloadCacheStore.preloadRecentConversations(applicationContext) }.start()
            }
        }
        AndroidBridge.profileListener = { json ->
            val resolved = resolveProfileJson(json)
            ShellCache.saveProfile(this, resolved)
            AccountRegistry.upsertProfileFromJson(this, WebViewHolder.activeAccountId, resolved)
            MultiAccountStore(this).upsertFromProfileJson(resolved)
            profileView.applyProfileJson(resolved)
            profileView.refreshAccountList()
            syncProfileMembership(resolved)
            updateFirstNameFromProfile(resolved)
        }
        AndroidBridge.contextUsageLiveListener = { raw -> parseAndApplyContext(raw) }
        AndroidBridge.shellStateListener = { json -> handleShellState(json) }
        AndroidBridge.webConversationReadyListener = { json -> handleWebConversationReady(json) }
        AndroidBridge.webModelsListener = { raw -> handleWebModels(raw) }
        AndroidBridge.filePreviewListener = { raw -> handleFilePreviewResponse(raw) }
        AndroidBridge.automationsListener = { raw ->
            if (currentMode == ShellMode.AUTOMATIONS && ::nativeAutomationsView.isInitialized) {
                if (!raw.contains("\"field\"")) nativeAutomationsView.render(raw)
            }
        }
        AndroidBridge.automationsDropdownListener = { raw ->
            if (currentMode == ShellMode.AUTOMATIONS && ::nativeAutomationsView.isInitialized) {
                val field = runCatching { JSONObject(raw).optString("field", "") }.getOrDefault("")
                nativeAutomationsView.showDropdown(field, raw)
            }
        }
        AndroidBridge.locationPopupListener = { raw -> showNativeLocationPopup(raw) }
        webDialogController = WebDialogBridgeController(this) { js ->
            WebViewHolder.get()?.let { wv ->
                try { wv.evaluateJavascript(js, null) } catch (_: Exception) {}
            }
        }
        AndroidBridge.webDialogListener = { raw ->
            if (::webDialogController.isInitialized) webDialogController.showFromJson(raw)
        }
        AndroidBridge.instancesListener = { raw -> applyRemoteInstances(raw) }
        AndroidBridge.composerMenuListener = { json ->
            if (::conversationOverlay.isInitialized) conversationOverlay.onComposerMenuResult(json)
        }
        AndroidBridge.domDumpListener = { data, fromSubFrame -> saveDomDump(data, fromSubFrame) }
        conversationsView.onInstanceSelected = { id -> switchToInstance(id) }
        conversationsView.onComputerChosen = { label ->
            if (::conversationOverlay.isInitialized) conversationOverlay.setPreferredMachine(label)
        }
        AndroidBridge.webDialogClosedListener = { raw ->
            if (::webDialogController.isInitialized) webDialogController.onWebDialogClosed(raw)
        }
        AndroidBridge.swipeLockListener = { locked ->
            webCardHost.swipeLocked = locked
            if (::tabSwipeHost.isInitialized) tabSwipeHost.swipeLocked = locked
        }
        AndroidBridge.conversationViewListener = { json ->
            if (::conversationOverlay.isInitialized && currentMode == ShellMode.CONVERSATION_CARD) {
                conversationOverlay.onSnapshot(json)
            }
            runCatching {
                val obj = JSONObject(json)
                observeQueueWorking(currentQueueKey(), obj.optBoolean("working", false))
            }
            runCatching { PreloadCacheStore.saveConversationSnapshot(applicationContext, json) }
        }
        AndroidBridge.webActionAckListener = { raw ->
            if (!handleAttachActionAck(raw) && !handleLocationActionAck(raw) && !handleAutomationsActionAck(raw)) handleQueueActionAck(raw)
        }
        AndroidBridge.selectorOptionsListener = { raw ->
            if (::conversationOverlay.isInitialized && currentMode == ShellMode.CONVERSATION_CARD) {
                conversationOverlay.onSelectorOptions(raw)
            }
        }
        AndroidBridge.connectionSettingsListener = { openConnectionSubpage() }
        AndroidBridge.notificationSettingsListener = { openNotificationsSubpage() }
        AndroidBridge.shellActionResultListener = { action, ok ->
            when {
                action == "pcBridgeReconnect" -> {
                    handlePcBridgeLocalCommand()
                }
                action == "openSettings" && ok -> {
                    cancelSettingsFallbackCheck()
                    // Wait for handleShellState(isSettings) to reveal so the sheet is painted first.
                }
                action == "openSettings" && !ok && currentMode == ShellMode.SETTINGS -> {
                    hideWebTransitionVeil(0L)
                    showSettingsFallback()
                }
                action == "settingsBack" -> {
                    pendingSettingsBackRunnable?.let { uiHandler.removeCallbacks(it) }
                    pendingSettingsBackRunnable = null
                    if (!ok && currentMode == ShellMode.SETTINGS) {
                        animateCloseWebCard()
                    }
                }
                action == "marketBack" -> {
                    pendingMarketBackRunnable?.let { uiHandler.removeCallbacks(it) }
                    pendingMarketBackRunnable = null
                    if (!ok && currentMode == ShellMode.PLUGINS && ::nativePluginsView.isInitialized && nativePluginsView.isMarketplaceActive()) {
                        nativePluginsView.exitMarketplaceToLocal()
                    }
                }
                action.startsWith("conversationSent:") -> {
                    val sentId = action.removePrefix("conversationSent:")
                    if (sentId == pendingConversationSendId) {
                        pendingConversationSendTimeout?.let { uiHandler.removeCallbacks(it) }
                        pendingConversationSendTimeout = null
                        pendingConversationSendId = ""
                        if (!ok) Log.w(TAG, "AG_SEND failed: ${AndroidBridge.lastShellActionError.ifBlank { "(no reason)" }}")
                        if (::conversationOverlay.isInitialized) {
                            conversationOverlay.onSendResult(sentId, ok, if (ok) "" else AndroidBridge.lastShellActionError)
                        }
                        if (ok) {
                            attachedComposerItems.clear()
                            pendingAttachBatches.clear()
                            uiHandler.postDelayed({ requestConversationSnapshot() }, 260L)
                            uiHandler.postDelayed({ requestConversationSnapshot() }, 720L)
                        }
                    }
                }
                action == "openConversation" && ok -> {
                    pendingOpenConversationUrl = null
                }
                action == "openConversation" && !ok && currentMode == ShellMode.CONVERSATION_CARD -> {
                    val fallback = pendingOpenConversationUrl
                    pendingOpenConversationUrl = null
                    if (!fallback.isNullOrBlank() && QrPayloadParser.isOfficialUrl(fallback)) {
                        WebViewHolder.loadUrl(fallback)
                    } else {
                        hideWebTransitionVeil(80L)
                    }
                }
                action.startsWith("outboxSent:") -> {
                    val sentId = action.removePrefix("outboxSent:")
                    if (outboxInFlightId == sentId) outboxInFlightId = null
                    if (ok) {
                        OutboxStore.remove(this, sentId)
                        Toast.makeText(this, "Queued message sent to Antigravity", Toast.LENGTH_SHORT).show()
                        if (OutboxStore.count(this) > 0) {
                            uiHandler.postDelayed({ maybeFlushOutbox(lastShellConversationId) }, 1400L)
                        }
                    }
                }
                action == "revertMessage" -> {
                    pendingRevertTimeout?.let { uiHandler.removeCallbacks(it) }
                    pendingRevertTimeout = null
                    pendingRevertOrdinal = -1
                    val revertText = pendingRevertText
                    pendingRevertText = ""
                    if (ok) {
                        if (::conversationOverlay.isInitialized && revertText.isNotEmpty()) {
                            conversationOverlay.refillComposer(revertText)
                        }
                        uiHandler.postDelayed({ requestConversationSnapshot() }, 360L)
                        uiHandler.postDelayed({ requestConversationSnapshot() }, 950L)
                    } else {
                        Toast.makeText(this, "Undo is unavailable right now", Toast.LENGTH_SHORT).show()
                    }
                }
                action == "loadOlderMessages" -> {
                    olderLoadTimeout?.let { uiHandler.removeCallbacks(it) }
                    olderLoadTimeout = null
                    if (::conversationOverlay.isInitialized) conversationOverlay.onOlderLoadFinished(ok)
                    if (ok) {
                        uiHandler.postDelayed({ requestConversationSnapshot() }, 420L)
                        uiHandler.postDelayed({ requestConversationSnapshot() }, 1120L)
                    }
                }
                (action == "selectNewChatMachine" || action == "selectNewChatProject" ||
                    action == "selectNewChatBranch" || action == "selectSshHost" ||
                    action == "newProject" || action == "cloneFromRemote" ||
                    action == "workInNewWorktree" || action == "openProjectSettings") -> {
                    if (ok) {
                        uiHandler.postDelayed({ requestConversationSnapshot() }, 320L)
                        uiHandler.postDelayed({ requestConversationSnapshot() }, 900L)
                        uiHandler.postDelayed({
                            if (currentMode == ShellMode.CONVERSATION_CARD && firstCardMode == "newchat") {
                                WebViewHolder.postToAppFrame(JSONObject().put("cmd", "requestSelectorOptions"))
                            }
                        }, 380L)
                    }
                }
                action.startsWith("setPermissionPreset:") -> {
                    val presetVal = action.removePrefix("setPermissionPreset:").ifBlank { currentPermissionPreset.lowercase() }
                    if (ok) {
                        val nice = when (presetVal.lowercase()) {
                            "local" -> "Local"
                            "auto" -> "Auto"
                            "turbo" -> "Turbo"
                            else -> presetVal
                        }
                        currentPermissionPreset = nice
                        updatePermissionButtonDesc()
                        if (::conversationOverlay.isInitialized) conversationOverlay.applyPermissionPreset(nice)
                        Toast.makeText(this, "Permission preset: $nice", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, "Preset cannot be changed while the agent is running", Toast.LENGTH_SHORT).show()
                    }
                }
                (action == "openTab:automations" || action == "openTab:plugins") && !ok &&
                    (currentMode == ShellMode.AUTOMATIONS || currentMode == ShellMode.PLUGINS) -> {
                    val targetTab = if (currentMode == ShellMode.PLUGINS) "plugins" else "automations"
                    val cur = WebViewHolder.currentUrl()
                    if (Regex("/(?:remote/)?r(?:/|$)", RegexOption.IGNORE_CASE).containsMatchIn(cur)) {
                        pendingWebTabAfterLoad = targetTab
                        showWebTransitionVeil(targetTab, 4500L)
                        WebViewHolder.loadUrl(KeepAliveService.START_URL)
                    } else {
                        hideWebTransitionVeil(80L)
                    }
                }
            }
        }

        if (!AppPrefs.isLightweight(this)) {
            startKeepAliveService()
        } else {
            stopService(Intent(this, KeepAliveService::class.java))
        }
        Thread {
            LocalStorageManager.pruneExpiredCache(applicationContext)
            PreloadCacheStore.warmUp(applicationContext)
        }.start()
        val bridgeConnListener: (Boolean) -> Unit = { connected ->
            if (connected) {
                trustDialog?.let { runCatching { it.dismiss() } }
                trustDialog = null
            }
            updateConversationsConnectionBanner()
            if (connected && ::nativeAutomationsView.isInitialized && nativeAutomationsView.visibility == View.VISIBLE) {
                nativeAutomationsView.refreshFromPcBridge()
            }
            if (connected && ::nativePluginsView.isInitialized) {
                nativePluginsView.refreshInventory(showSpinner = false)
            }
        }
        BridgeAutoDiscovery.addConnectionListener(bridgeConnListener)
        BridgeAutoDiscovery.discoverAndPairIfNeeded(applicationContext)
        BridgeAutoDiscovery.startAutoReconnect(applicationContext)
        WebViewHolder.setPcLoggedInAccountIds(TrustedComputerStore.connectedAccountIds(applicationContext))
        WebViewHolder.onBackgroundConversationsSynced = { _ ->
            if (::conversationsView.isInitialized) {
                conversationsView.setConversationsJson(ShellCache.conversationsJsonMerged(this))
            }
        }
        pcAccountMatchedListener = { _, slot ->
            WebViewHolder.setPcLoggedInAccountIds(TrustedComputerStore.connectedAccountIds(applicationContext))
            if (slot.id != AccountRegistry.activeAccountId(applicationContext)) {
                WebViewHolder.ensureBackgroundHotSession(applicationContext, slot)
            }
            if (::profileView.isInitialized) profileView.refreshAccountList()
            refreshConnectionState()
            if (::conversationsView.isInitialized) {
                conversationsView.setConversationsJson(ShellCache.conversationsJsonMerged(this))
            }
        }
        trustPromptListener = { cand ->
            if (isForeground && !isFinishing && !isDestroyed) showTrustPrompt(cand)
        }
        computersChangedListener = {
            refreshConnectionState()
            if (::profileView.isInitialized) profileView.refreshAccountList()
            updateConversationsConnectionBanner()
        }
        pcAccountMatchedListener?.let { BridgeTrustManager.addPcAccountMatchedListener(it) }
        trustPromptListener?.let { BridgeTrustManager.addTrustPromptListener(it) }
        computersChangedListener?.let { BridgeTrustManager.addComputersChangedListener(it) }

        attachMainWebView()
        webContainer.addView(webTransitionVeil)
        conversationOverlay = ConversationOverlayView(this).apply {
            visibility = View.GONE
            onSwipeLeftSidePanel = {
                if (::conversationSidePanel.isInitialized && !conversationSidePanel.isOpen()) {
                    conversationSidePanel.setTopContentInset(insetTop)
                    if (::chatTopBar.isInitialized) chatTopBar.visibility = View.GONE
                    if (::cardBackButton.isInitialized) cardBackButton.visibility = View.GONE
                    conversationSidePanel.open(conversationOverlay.currentConversationId())
                    conversationSidePanel.bringToFront()
                }
            }
            maskActionListener = object : ConversationOverlayView.MaskActionListener {
                override fun onMaskRetry() { this@MainActivity.retryCurrentConversationLoad() }
                override fun onMaskResetConnection() { this@MainActivity.resetConversationConnection() }
                override fun onMaskBackToList() { this@MainActivity.showConversationsScreen(animateCardOut = true) }
            }
            listener = object : ConversationOverlayView.Listener {
                override fun onEnqueueMessage(requestId: String, text: String) {
                    val key = currentQueueKey()
                    val added = queueStore.enqueue(key, text)
                    if (added == null) Toast.makeText(this@MainActivity, "队列已满", Toast.LENGTH_SHORT).show()
                    syncQueueUi()
                }

                override fun onRemoveQueued(id: String) {
                    queueStore.removeIfPending(currentQueueKey(), id)
                    syncQueueUi()
                }

                override fun onInterruptQueued(id: String) {
                    startInterrupt(currentQueueKey(), id)
                }

                private fun sendConversationMessagePayload(id: String, text: String, tokensJson: String?) {
                    if (isPcBridgeLocalCommand(text)) {
                        handlePcBridgeLocalCommand(id)
                        return
                    }
                    if (firstCardMode == "newchat") {
                        conversationTransitionUntil = SystemClock.uptimeMillis() + 30000L
                    }
                    pendingConversationSendTimeout?.let { uiHandler.removeCallbacks(it) }
                    pendingConversationSendId = id
                    val timeout = Runnable {
                        if (pendingConversationSendId == id) {
                            pendingConversationSendId = ""
                            pendingConversationSendTimeout = null
                            Log.w(TAG, "AG_SEND failed: timed out waiting for the page")
                            if (::conversationOverlay.isInitialized) conversationOverlay.onSendResult(id, false)
                        }
                    }
                    pendingConversationSendTimeout = timeout
                    val hasAtt = ::conversationOverlay.isInitialized && conversationOverlay.hasAttachments()
                    val cmd = JSONObject()
                        .put("cmd", "sendConversationMessage")
                        .put("id", id)
                        .put("text", text)
                    if (hasAtt) cmd.put("hasAttachment", true)
                    var tokenCount = 0
                    if (!tokensJson.isNullOrEmpty() && tokensJson != "[]" && tokensJson.length <= 6000) {
                        runCatching {
                            val arr = org.json.JSONArray(tokensJson)
                            tokenCount = arr.length()
                            cmd.put("tokens", arr)
                        }
                    }
                    if (firstCardMode == "newchat" && ::conversationOverlay.isInitialized) {
                        // The page switches the official location to match the native picker first.
                        conversationOverlay.machineSelectionJson()?.let { cmd.put("machine", it) }
                    }
                    // Must outlast the page's own flow (location pick, menu waits, confirmation) so its
                    // precise failure reason arrives instead of a bare timeout.
                    val timeoutMs = 16000L + 7000L * tokenCount.coerceAtMost(3) + (if (hasAtt) 4000L else 0L)
                    uiHandler.postDelayed(timeout, timeoutMs)
                    if (!WebViewHolder.postToAppFrame(cmd)) {
                        uiHandler.removeCallbacks(timeout)
                        pendingConversationSendTimeout = null
                        pendingConversationSendId = ""
                        Log.w(TAG, "AG_SEND failed: page not reachable (no frame)")
                        conversationOverlay.onSendResult(id, false)
                    }
                }

                override fun onSendMessage(id: String, text: String) {
                    sendConversationMessagePayload(id, text, null)
                }

                override fun onSendMessageWithTokens(id: String, text: String, tokensJson: String) {
                    sendConversationMessagePayload(id, text, tokensJson)
                }

                override fun onAttachImageUris(uris: List<Uri>) {
                    if (uris.isNotEmpty()) attachPickedUris(uris)
                }

                override fun onClearAttachments() {
                    attachedComposerItems.clear()
                    pendingAttachBatches.clear()
                    val cmd = JSONObject()
                        .put("cmd", "removePickedAttachments")
                        .put("requestId", "clr:" + SystemClock.uptimeMillis())
                    if (!WebViewHolder.postToAppFrame(cmd) && ::conversationOverlay.isInitialized) {
                        conversationOverlay.setAttachedCount(0)
                    }
                }

                override fun onRemoveAttachment(index: Int) {
                    if (index in attachedComposerItems.indices) {
                        attachedComposerItems.removeAt(index)
                    }
                    if (::conversationOverlay.isInitialized) {
                        conversationOverlay.setAttachments(attachedComposerItems)
                    }
                    val cmd = JSONObject()
                        .put("cmd", "removeAttachmentAt")
                        .put("requestId", "rem:" + (++attachSeq))
                        .put("index", index)
                    WebViewHolder.postToAppFrame(cmd)
                }

                override fun onEditMessage(id: String, userOrdinal: Int, text: String) {
                    if (isPcBridgeLocalCommand(text)) {
                        handlePcBridgeLocalCommand(id)
                        return
                    }
                    pendingConversationSendTimeout?.let { uiHandler.removeCallbacks(it) }
                    pendingConversationSendId = id
                    val timeout = Runnable {
                        if (pendingConversationSendId == id) {
                            pendingConversationSendId = ""
                            pendingConversationSendTimeout = null
                            if (::conversationOverlay.isInitialized) conversationOverlay.onSendResult(id, false)
                        }
                    }
                    pendingConversationSendTimeout = timeout
                    uiHandler.postDelayed(timeout, 12000L)
                    val cmd = JSONObject()
                        .put("cmd", "editConversationMessage")
                        .put("id", id)
                        .put("index", userOrdinal)
                        .put("text", text)
                    if (!WebViewHolder.postToAppFrame(cmd)) {
                        uiHandler.removeCallbacks(timeout)
                        pendingConversationSendTimeout = null
                        pendingConversationSendId = ""
                        conversationOverlay.onSendResult(id, false)
                    }
                }

                override fun onStopGeneration() {
                    if (::webDialogController.isInitialized && webDialogController.isStopButtonBlocked()) return
                    WebViewHolder.postToAppFrame(JSONObject().put("cmd", "stopConversation"))
                }

                override fun onAddContext() {
                    showComposerPlusMenu()
                }

                override fun onVoiceInput() {
                    Toast.makeText(this@MainActivity, "Voice input is not available in the native view yet", Toast.LENGTH_SHORT).show()
                }

                override fun onReviewRequested(index: Int) {
                    if (!WebViewHolder.postToAppFrame(JSONObject().put("cmd", "clickChangedFilesReview"))) {
                        Toast.makeText(this@MainActivity, "Review unavailable", Toast.LENGTH_SHORT).show()
                    }
                }

                override fun onRevertMessage(userOrdinal: Int, text: String) {
                    ShellDialog.showConfirm(
                        context = this@MainActivity,
                        palette = ShellPalette.of(false),
                        title = "Revert this message?",
                        message = "This message and later responses will be removed. The text will return to your composer so you can rewrite it.",
                        positiveLabel = "Revert",
                        negativeLabel = "Cancel",
                        isDestructive = true
                    ) {
                        pendingRevertOrdinal = userOrdinal
                        pendingRevertText = text
                        pendingRevertTimeout?.let { uiHandler.removeCallbacks(it) }
                        pendingRevertTimeout = null
                        val cmd = JSONObject()
                            .put("cmd", "revertMessage")
                            .put("index", userOrdinal)
                            .put("text", text)
                        if (!WebViewHolder.postToAppFrame(cmd)) {
                            pendingRevertOrdinal = -1
                            pendingRevertText = ""
                            Toast.makeText(this@MainActivity, "Undo is unavailable right now", Toast.LENGTH_SHORT).show()
                        } else {
                            val timeout = Runnable {
                                pendingRevertTimeout = null
                                if (pendingRevertOrdinal == userOrdinal) {
                                    pendingRevertOrdinal = -1
                                    pendingRevertText = ""
                                    Toast.makeText(this@MainActivity, "Undo is unavailable right now", Toast.LENGTH_SHORT).show()
                                }
                            }
                            pendingRevertTimeout = timeout
                            uiHandler.postDelayed(timeout, 5000L)
                        }
                    }
                }

                override fun onLoadOlder() {
                    olderLoadTimeout?.let { uiHandler.removeCallbacks(it) }
                    olderLoadTimeout = null
                    if (!WebViewHolder.postToAppFrame(JSONObject().put("cmd", "loadOlderMessages"))) {
                        if (::conversationOverlay.isInitialized) conversationOverlay.onOlderLoadFinished(false)
                        return
                    }
                    val timeout = Runnable {
                        olderLoadTimeout = null
                        if (::conversationOverlay.isInitialized) conversationOverlay.onOlderLoadFinished(false)
                        requestConversationSnapshot()
                    }
                    olderLoadTimeout = timeout
                    uiHandler.postDelayed(timeout, 3800L)
                }

                override fun onComposerMenuQuery(requestId: String, trigger: String, category: String, query: String) {
                    WebViewHolder.postToAppFrame(
                        JSONObject()
                            .put("cmd", "composerMenuQuery")
                            .put("requestId", requestId)
                            .put("trigger", trigger)
                            .put("category", category)
                            .put("query", query)
                    )
                }

                override fun onMachineSelected(id: String, label: String) {
        if (id == "phone") {
            leaveNativeConversation()
            openPhoneAgentSubpage()
            return
        }
                    WebViewHolder.postToAppFrame(
                        JSONObject().put("cmd", "selectNewChatMachine").put("value", id).put("label", label).put("user", true)
                    )
                }

                override fun onProjectSelected(id: String, label: String) {
                    WebViewHolder.postToAppFrame(
                        JSONObject().put("cmd", "selectNewChatProject").put("value", id).put("label", label)
                    )
                }

                override fun onBranchSelected(branch: String) {
                    if (branch.isNotBlank()) {
                        WebViewHolder.postToAppFrame(
                            JSONObject().put("cmd", "selectNewChatBranch").put("value", branch)
                        )
                    }
                }

                override fun onSshHostSelected(id: String, label: String) {
                    WebViewHolder.postToAppFrame(
                        JSONObject().put("cmd", "selectSshHost").put("value", id).put("label", label).put("user", true)
                    )
                }

                override fun onNewProject() {
                    WebViewHolder.postToAppFrame(JSONObject().put("cmd", "newProject"))
                }

                override fun onCloneFromRemote() {
                    WebViewHolder.postToAppFrame(JSONObject().put("cmd", "cloneFromRemote"))
                }

                override fun onWorkInNewWorktree() {
                    WebViewHolder.postToAppFrame(JSONObject().put("cmd", "workInNewWorktree"))
                }

                override fun onOpenProjectSettings(id: String, label: String) {
                    WebViewHolder.postToAppFrame(
                        JSONObject().put("cmd", "openProjectSettings").put("value", id).put("label", label)
                    )
                }

                override fun onOpenFile(uri: String, name: String, added: Int, removed: Int, cwd: String) {
                    showFilePreviewNative(uri, name, added, removed, cwd)
                }
            }
        }
        webContainer.addView(conversationOverlay)
        webContainer.addView(chatTopBar)
        webContainer.addView(cardBackButton)
        preloadedTabsView = PreloadedTabsView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            palette = ShellPalette.of(false)
        }
        webContainer.addView(preloadedTabsView)
        nativeAutomationsView = NativeAutomationsView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            palette = ShellPalette.of(false)
            visibility = View.GONE
            onNew = {
                sendAutomationsPort(JSONObject().put("cmd", "openAutomationNew").put("requestId", nextAutomationReqId()))
            }
            onSetField = { field, value ->
                sendAutomationsPort(
                    JSONObject().put("cmd", "setAutomationField")
                        .put("field", field).put("value", value)
                        .put("requestId", nextAutomationReqId())
                )
            }
            onAddTrigger = {
                sendAutomationsPort(JSONObject().put("cmd", "addAutomationTrigger").put("requestId", nextAutomationReqId()))
            }
            onRemoveTrigger = {
                sendAutomationsPort(JSONObject().put("cmd", "removeAutomationTrigger").put("requestId", nextAutomationReqId()))
            }
            onSubmit = { name, prompt ->
                sendAutomationsPort(
                    JSONObject().put("cmd", "submitAutomationNew")
                        .put("name", name).put("prompt", prompt)
                        .put("requestId", nextAutomationReqId())
                )
            }
            onCancel = {
                sendAutomationsPort(JSONObject().put("cmd", "cancelAutomationNew").put("requestId", nextAutomationReqId()))
            }
            onOpenDropdown = { field ->
                sendAutomationsPort(
                    JSONObject().put("cmd", "openAutomationDropdown")
                        .put("field", field).put("requestId", nextAutomationReqId())
                )
            }
            onChooseOption = { field, value, label, index ->
                sendAutomationsPort(
                    JSONObject().put("cmd", "chooseAutomationOption")
                        .put("field", field).put("value", value).put("label", label)
                        .put("index", index).put("requestId", nextAutomationReqId())
                )
            }
            onAction = { actionId, value, fieldsJson -> requestAutomationAction(actionId, value, fieldsJson) }
        }
        webContainer.addView(nativeAutomationsView)
        nativePluginsView = NativePluginsView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            palette = ShellPalette.of(false)
            visibility = View.GONE
            onMarketplaceModeChanged = { isMarketplace, headerHeightPx ->
                applyPluginsMarketplaceLayout(isMarketplace, headerHeightPx)
            }
            onRequestBridgeReconnect = {
                handlePcBridgeLocalCommand()
            }
            onUiPluginsUpdated = { entries ->
                if (::conversationsView.isInitialized) {
                    conversationsView.setUiPlugins(entries)
                }
            }
            onOpenUiPlugin = { entry ->
                openUiPluginPanel(entry)
            }
            onMarketBackRequested = {
                requestMarketplaceBack()
            }
        }
        webContainer.addView(nativePluginsView)
        uiPluginPanelView = UiPluginPanelView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            visibility = View.GONE
        }
        rootContainer.addView(uiPluginPanelView)
        conversationsView.onUiPluginSelected = { entry ->
            openUiPluginPanel(entry)
        }
        nativePluginsView.refreshInventory(showSpinner = false)
        conversationSidePanel = ConversationSidePanelView(this).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            visibility = View.GONE
            onOpenFile = { path, name -> showFilePreviewNative(path, name, 0, 0, "") }
            onInsertMention = { path -> if (::conversationOverlay.isInitialized) conversationOverlay.appendMentionToComposer(path) }
            onClose = {
                if (currentMode == ShellMode.CONVERSATION_CARD && ::chatTopBar.isInitialized) {
                    chatTopBar.visibility = View.VISIBLE
                    chatTopBar.bringToFront()
                }
            }
        }
        webContainer.addView(conversationSidePanel)

        conversationsView.setConversationsJson(ShellCache.conversationsJsonMerged(this))
        conversationsView.setLoading(true)
        refreshPcPinnedConversations(force = true)
        val cachedProfile = resolveProfileJson(ShellCache.profileJson(this))
        if (cachedProfile != ShellCache.profileJson(this)) ShellCache.saveProfile(this, cachedProfile)
        profileView.applyProfileJson(cachedProfile)
        syncProfileMembership(cachedProfile)
        updateFirstNameFromProfile(cachedProfile)

        deepLinkHandled = false
        val initialDeepLink = officialDeepLink(intent)
        handleDeepLink(intent)
        val isColdStart = savedInstanceState == null && !coldStartNewChatDone
        coldStartNewChatDone = true
        val hasSignedInAccount = AccountRegistry.activeSlot(this).isSignedIn() ||
            runCatching { JSONObject(cachedProfile).optBoolean("signedIn", false) }.getOrDefault(false)
        if (!hasSignedInAccount) {
            showConversationsScreen()
            openSignInFlow()
        } else if (initialDeepLink == null && !pendingOpenTerminal) {
            showConversationsScreen()
            if (isColdStart) {
                openNewChatCard(coldStart = true)
            }
        } else if (initialDeepLink != null) {
            showConversationsScreen()
            openDeepLinkCard(initialDeepLink)
        } else {
            showConversationsScreen()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        deepLinkHandled = false
        val link = officialDeepLink(intent)
        handleDeepLink(intent)
        if (link != null) {
            openDeepLinkCard(link)
        } else if (!pendingOpenTerminal) {
            showConversationsScreen()
            openNewChatCard()
        }
    }

    override fun onResume() {
        super.onResume()
        isForeground = true
        if (::meowView.isInitialized && currentMode == ShellMode.MEOW) {
            meowView.setPageActive(true)
        }
        if (AppPrefs.isLightweight(this)) {
            KeepAliveService.cancelWarmHold(this)
            WebViewHolder.setRendererImportant()
        }
        if (::rootContainer.isInitialized) {
            ViewCompat.requestApplyInsets(rootContainer)
            updateWebInsets()
        }
        if (::rootContainer.isInitialized) {
            rootContainer.post { maybeRunPermissionOnboarding() }
        } else {
            maybeRunPermissionOnboarding()
        }
        if (!AppPrefs.isTunCompatEnabled(this)) maybeDiagnoseProxyIssue(detail = "", force = false, showDialog = true)
        val connection = connectionView
        if (connection != null && subpageStack.contains(connection)) {
            refreshConnectionState()
        }
        val notifications = notificationView
        if (notifications != null && subpageStack.contains(notifications)) {
            refreshNotificationState()
        }
        val webView = WebViewHolder.get()
        if (webView != null) {
            try {
                webView.onResume()
                webView.resumeTimers()
            } catch (_: Exception) {}
            webView.postDelayed({
                try {
                    webView.evaluateJavascript(
                        "(function(){try{if(typeof window.__agForceReconnect==='function')" +
                            "window.__agForceReconnect();}catch(e){}})();",
                        null
                    )
                } catch (e: Exception) {
                    Log.d(TAG, "Force reconnect evaluation skipped: ${e.javaClass.simpleName}")
                }
            }, 250L)
        }
        maybeOpenPendingTerminal()
        // Retries are parked while in background; pick them up again.
        if (ConnectionSupervisor.isOnline) onNetworkRegained() else onNetworkLost()
        if (!conversationsSyncedSinceArm || conversationsSyncWatchdog == null) armConversationsSyncWatchdog()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::rootContainer.isInitialized) {
            rootContainer.post {
                ViewCompat.requestApplyInsets(rootContainer)
                updateWebInsets()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        if (AppPrefs.isLightweight(this) && AppPrefs.isWarmHoldEnabled(this)) {
            // Start while the Activity is still visible: from onStop Android 12+ may refuse
            // background foreground-service starts. onResume cancels it again if we return.
            KeepAliveService.startWarmHold(this)
        }
    }

    override fun onStop() {
        if (::baseLayer.isInitialized) baseLayer.onHostStopped()
        isForeground = false
        if (::meowView.isInitialized) meowView.setPageActive(false)
        if (::conversationOverlay.isInitialized) {
            runCatching {
                conversationOverlay.currentLiveSnapshotJson()?.let { snapJson ->
                    val appCtx = applicationContext
                    Thread {
                        runCatching { PreloadCacheStore.saveConversationSnapshot(appCtx, snapJson) }
                    }.start()
                }
            }
        }
        exportSnapshotNow()
        CookieManager.getInstance().flush()
        if (AppPrefs.isLightweight(this)) {
            if (AppPrefs.isWarmHoldEnabled(this)) {
                // Warm hold was already requested in onPause (while still visible, which
                // Android 12+ requires for starting a foreground service).
                WebViewHolder.setRendererImportant()
            } else {
                WebViewHolder.setRendererIdle()
            }
        }
        super.onStop()
    }

    override fun onDestroy() {
        isForeground = false
        trustDialog?.dismiss()
        trustDialog = null
        pcAccountMatchedListener?.let { BridgeTrustManager.removePcAccountMatchedListener(it) }
        pcAccountMatchedListener = null
        trustPromptListener?.let { BridgeTrustManager.removeTrustPromptListener(it) }
        trustPromptListener = null
        computersChangedListener?.let { BridgeTrustManager.removeComputersChangedListener(it) }
        computersChangedListener = null
        WebViewHolder.onBackgroundConversationsSynced = null
        proxyWarningDialog?.dismiss()
        proxyWarningDialog = null
        bridgeUrlReceiver?.let { runCatching { unregisterReceiver(it) } }
        bridgeUrlReceiver = null
        snapshotSessionActive = false
        cancelSettingsFallbackCheck()
        snapshotDismissRunnable?.let { uiHandler.removeCallbacks(it) }
        snapshotDismissRunnable = null
        pendingConversationSendTimeout?.let { uiHandler.removeCallbacks(it) }
        pendingConversationSendTimeout = null
        cancelWebLoadErrorRetry()
        pendingRevertTimeout?.let { uiHandler.removeCallbacks(it) }
        pendingRevertTimeout = null
        pendingLegacyStorageRetry = null
        olderLoadTimeout?.let { uiHandler.removeCallbacks(it) }
        olderLoadTimeout = null
        pendingFilePreviewTimeout?.let { uiHandler.removeCallbacks(it) }
        pendingFilePreviewTimeout = null
        pendingFilePreviewReqId = ""
        filePreviewDialog?.let { runCatching { it.dismiss() } }
        filePreviewDialog = null
        locationPopupDialog?.let { runCatching { it.dismiss() } }
        locationPopupDialog = null
        val overlay = snapshotOverlay
        snapshotOverlay = null
        (overlay?.parent as? ViewGroup)?.removeView(overlay)
        closeOAuthPopup(refreshMain = false)
        closeOnboardingOverlay(completed = false, refreshMain = false)
        AndroidBridge.themeListener = null
        AndroidBridge.pageInteractiveListener = null
        AndroidBridge.conversationsListener = null
        AndroidBridge.profileListener = null
        AndroidBridge.contextUsageLiveListener = null
        uiHandler.removeCallbacks(contextPollRunnable)
        contextPollGeneration++
        AndroidBridge.conversationViewListener = null
        AndroidBridge.selectorOptionsListener = null
        AndroidBridge.shellStateListener = null
        AndroidBridge.webConversationReadyListener = null
        AndroidBridge.swipeLockListener = null
        AndroidBridge.connectionSettingsListener = null
        AndroidBridge.notificationSettingsListener = null
        AndroidBridge.shellActionResultListener = null
        AndroidBridge.filePreviewListener = null
        AndroidBridge.automationsListener = null
        AndroidBridge.automationsDropdownListener = null
        AndroidBridge.locationPopupListener = null
        AndroidBridge.webDialogListener = null
        AndroidBridge.webDialogClosedListener = null
        pendingMarketBackRunnable?.let { uiHandler.removeCallbacks(it) }
        pendingMarketBackRunnable = null
        AndroidBridge.instancesListener = null
        AndroidBridge.composerMenuListener = null
        AndroidBridge.domDumpListener = null
        if (::webDialogController.isInitialized) webDialogController.release()
        AndroidBridge.webModelsListener = null
        AndroidBridge.webActionAckListener = null
        queueFlushRunnable?.let { uiHandler.removeCallbacks(it) }
        queueFlushRunnable = null
        queueFlushKey = ""
        queueAckTimeouts.values.forEach { uiHandler.removeCallbacks(it) }
        queueAckTimeouts.clear()
        cancelWebLoadingTick()
        cancelWebLoadingRetry()
        if (::conversationOverlay.isInitialized) conversationOverlay.maskActionListener = null
        try {
            biometricPrompt?.cancelAuthentication()
        } catch (e: Exception) {
            Log.d(TAG, "Biometric cancel skipped: ${e.javaClass.simpleName}")
        }
        ConnectionSupervisor.listeners.remove(networkListener)
        conversationRecoverRunnable?.let { uiHandler.removeCallbacks(it) }
        conversationRecoverRunnable = null
        if (::meowView.isInitialized) meowView.destroyWebView()
        // Drop clients that capture this Activity so the process-wide WebView does not leak it.
        WebViewHolder.resetToCoreClients()
        if (::headlessEngineHost.isInitialized) {
            WebViewHolder.detachFromActivity(headlessEngineHost)
        } else if (::webContainer.isInitialized) {
            WebViewHolder.detachFromActivity(webContainer)
        }
        super.onDestroy()
    }

    // ---- Window / layout / theme --------------------------------------------

    private fun configureCutoutMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun applySafeInsets(left: Int, top: Int, right: Int, barsBottom: Int, imeBottom: Int) {
        insetLeft = left
        insetTop = top
        insetRight = right
        insetBarsBottom = barsBottom
        this.imeBottom = imeBottom
        if (::navBar.isInitialized) {
            navBar.setBottomInset(barsBottom)
        }
        val navTotalHeight = barsBottom
        if (::conversationsView.isInitialized) {
            conversationsView.setTopContentInset(top)
            conversationsView.setBottomContentInset(navTotalHeight)
        }
        if (::profileView.isInitialized) {
            profileView.setTopContentInset(top)
            profileView.setBottomContentInset(navTotalHeight)
        }
        if (::nativeAutomationsView.isInitialized) {
            nativeAutomationsView.setTopContentInset(top)
            nativeAutomationsView.setBottomContentInset(navTotalHeight)
        }
        if (::nativePluginsView.isInitialized) {
            nativePluginsView.setTopContentInset(top)
            nativePluginsView.setBottomContentInset(navTotalHeight)
        }
        if (::uiPluginPanelView.isInitialized) {
            uiPluginPanelView.setTopContentInset(top)
        }
        if (::meowView.isInitialized) meowView.setSafeInsets(top, navTotalHeight)
        if (::conversationOverlay.isInitialized) conversationOverlay.setBottomContentInset(barsBottom)
        updateWebInsets()
    }

    private fun updateWebInsets() {
        if (!::rootContainer.isInitialized) return
        val top = insetTop
        val ime = imeBottom
        val activeBg = if (currentMode == ShellMode.PROFILE) {
            ShellPalette.originalLightPalette().background
        } else {
            Color.WHITE
        }
        rootContainer.setBackgroundColor(activeBg)
        if (::baseLayer.isInitialized) {
            // Full-bleed behind transparent status bar; child pages apply their own top content inset.
            baseLayer.setPadding(0, 0, 0, 0)
        }
        if (::webContainer.isInitialized) {
            val webBottom = ime
            // Full-bleed behind transparent status bar so chatTopBar's fog gradient starts at y=0
            // (very top of phone screen) and scrolled text softly peeks through like Gemini.
            webContainer.setPadding(0, 0, 0, webBottom)
        }
        if (::sharedBottomFog.isInitialized) {
            val fogH = insetBarsBottom + dp(12 + 76 + 248)
            val fogLp = sharedBottomFog.layoutParams as? FrameLayout.LayoutParams
            if (fogLp != null && fogLp.height != fogH) {
                fogLp.height = fogH
                sharedBottomFog.layoutParams = fogLp
            }
        }
        if (::chatTopBar.isInitialized) {
            val barLp = chatTopBar.layoutParams as? FrameLayout.LayoutParams
            val targetH = top + dp(56)
            if (barLp != null && barLp.height != targetH) {
                barLp.height = targetH
                chatTopBar.layoutParams = barLp
            }
            chatTopBar.setPadding(dp(10), top + dp(4), dp(10), dp(10))
        }
        if (::conversationSidePanel.isInitialized) {
            conversationSidePanel.setTopContentInset(top)
        }
        if (::headlessEngineHost.isInitialized) {
            headlessEngineHost.setPadding(0, top, 0, ime)
        }
        lastSubpageTopInset = top
        if (::subpageHost.isInitialized) {
            subpageHost.setPadding(0, 0, 0, ime)
            for (i in 0 until subpageHost.childCount) {
                subpageHost.getChildAt(i).setPadding(0, top, 0, 0)
            }
        }
        oauthOverlay?.setPadding(0, top, 0, ime)
        onboardingOverlay?.setPadding(insetLeft, top, insetRight, ime)
        snapshotOverlay?.setPadding(0, top, 0, ime)
    }

    @Suppress("UNUSED_PARAMETER")
    private fun applyWebTheme(isDark: Boolean, color: Int) {
        currentDark = false
        currentBgColor = Color.WHITE
        if (::rootContainer.isInitialized) {
            rootContainer.setBackgroundColor(Color.WHITE)
        }
        if (::webContainer.isInitialized) {
            webContainer.setBackgroundColor(Color.WHITE)
        }
        if (::webCardHost.isInitialized) {
            webCardHost.setBackgroundColor(Color.WHITE)
        }
        window.decorView.setBackgroundColor(Color.WHITE)
        applyPaletteToShell(false)
        currentPaletteDark = false
        updateSystemBarIcons()
    }

    @Suppress("UNUSED_PARAMETER")
    private fun applyPaletteToShell(isDark: Boolean) {
        val palette = ShellPalette.of(false)
        if (::navBar.isInitialized) {
            navBar.palette = palette
        }
        if (::conversationsPullAura.isInitialized) {
            conversationsPullAura.setPalette(palette)
        }
        if (::conversationsView.isInitialized) {
            conversationsView.palette = palette
        }
        if (::profileView.isInitialized) {
            profileView.palette = ShellPalette.originalLightPalette()
        }
        if (::baseLayer.isInitialized) {
            baseLayer.palette = ShellPalette.originalLightPalette()
        }
        if (::meowView.isInitialized) {
            meowView.palette = palette
        }
        if (::cardBackButton.isInitialized) {
            cardBackButton.background = shellOvalBg(0xCCFFFFFF.toInt())
            cardBackButton.setColorFilter(palette.text)
        }
        if (::preloadedTabsView.isInitialized) {
            preloadedTabsView.palette = palette
        }
        if (::nativeAutomationsView.isInitialized) {
            nativeAutomationsView.palette = palette
        }
        if (::nativePluginsView.isInitialized) {
            nativePluginsView.palette = palette
        }
        if (::chatTopBar.isInitialized) {
            chatTopBar.background = chatTopBarGradient(false)
            chatTopBackBtn.setColorFilter(palette.text)
            chatTopBackBtn.background = shellOvalBg(Color.WHITE)
            chatModelPill.background = shellRippleBg(Color.TRANSPARENT, dp(18).toFloat(), palette.ripple)
            chatModelText.setTextColor(palette.text)
            chatPermissionsBtn.setColorFilter(palette.textSecondary)
            chatPermissionsBtn.background = shellRippleBg(Color.TRANSPARENT, dp(27).toFloat(), palette.ripple)
        }
        connectionView?.palette = palette
        notificationView?.palette = palette
        settingsFallbackView?.palette = palette
        settingsRootView?.palette = palette
        dataStorageView?.palette = palette
        phoneAgentView?.palette = palette
        phoneAgentSettingsView?.palette = palette
        for (page in subpageStack) {
            page.palette = palette
        }
    }

    private fun updateSystemBarIcons() {
        val lightIcons = true
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = lightIcons
            isAppearanceLightNavigationBars = lightIcons
        }
    }

    private fun startKeepAliveService() {
        try {
            ContextCompat.startForegroundService(this, Intent(this, KeepAliveService::class.java))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start KeepAliveService", e)
        }
    }

    private fun officialDeepLink(intent: Intent?): String? {
        val link = intent?.getStringExtra(AlertNotificationManager.EXTRA_DEEP_LINK)?.trim().orEmpty()
        return if (link.isNotEmpty() && QrPayloadParser.isOfficialUrl(link)) link else null
    }

    private fun handleDeepLink(intent: Intent?) {
        if (deepLinkHandled) return
        deepLinkHandled = true
        val link = officialDeepLink(intent)
        if (link != null) {
            dismissSnapshot()
            WebViewHolder.loadUrl(link)
        }
        if (intent != null && intent.getBooleanExtra(AlertNotificationManager.EXTRA_OPEN_TERMINAL, false)) {
            intent.removeExtra(AlertNotificationManager.EXTRA_OPEN_TERMINAL)
            pendingOpenTerminal = true
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                maybeOpenPendingTerminal()
            }
        }
    }

    private fun maybeOpenPendingTerminal() {
        if (!pendingOpenTerminal) return
        pendingOpenTerminal = false
        if (isFinishing || isDestroyed) return
        openTerminalWithAuth()
    }

    // ---- Cold-start snapshot overlay -----------------------------------------

    private fun showSnapshotOverlay(snapshot: ChatSnapshot, replace: Boolean = false) {
        if (isFinishing || isDestroyed) return
        val existing = snapshotOverlay
        if (existing != null) {
            if (!replace) return
            snapshotDismissRunnable?.let { uiHandler.removeCallbacks(it) }
            snapshotDismissRunnable = null
            existing.animate().cancel()
            (existing.parent as? ViewGroup)?.removeView(existing)
            snapshotOverlay = null
        }
        val view = SnapshotOverlayView(this, snapshot, currentDark) { dismissSnapshot() }
        view.setPadding(0, insetTop, 0, imeBottom)
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        overlayContainer.addView(view, lp)
        snapshotOverlay = view
        Log.i("AG_PERF", "SnapshotOverlayVisible replace=$replace messages=${snapshot.messages.size} url=${snapshot.url}")
        val runnable = Runnable { dismissSnapshot() }
        snapshotDismissRunnable = runnable
        uiHandler.postDelayed(runnable, SNAPSHOT_TIMEOUT_MS)
    }

    private fun dismissSnapshot() {
        snapshotSessionActive = false
        snapshotDismissRunnable?.let { uiHandler.removeCallbacks(it) }
        snapshotDismissRunnable = null
        val view = snapshotOverlay ?: return
        snapshotOverlay = null
        view.animate().cancel()
        view.animate().alpha(0f).setDuration(160).withEndAction {
            (view.parent as? ViewGroup)?.removeView(view)
        }.start()
    }

    /** Path B: refresh the preview from the PC transcript cache when local data is missing/stale. */
    private fun maybeFetchRemoteSnapshot(url: String?, local: ChatSnapshot?) {
        if (!BridgeClient.isConfigured(this)) return
        if (local != null && System.currentTimeMillis() - local.updatedAt <= REMOTE_SNAPSHOT_STALE_MS) return
        val cid = extractConversationId(url) ?: local?.conversationId?.takeIf { it.isNotBlank() } ?: return
        val targetUrl = url?.takeIf { QrPayloadParser.isOfficialUrl(it) } ?: local?.url ?: return
        val timedOut = AtomicBoolean(false)
        uiHandler.postDelayed({ timedOut.set(true) }, REMOTE_SNAPSHOT_TIMEOUT_MS)
        val appContext = applicationContext
        Thread({
            val response = try {
                BridgeClient.fetchRecentConversation(appContext, cid, 30)
            } catch (e: Exception) {
                Log.d(TAG, "Remote snapshot skipped: ${e.javaClass.simpleName}")
                null
            } ?: return@Thread
            if (timedOut.get()) return@Thread
            val parsed = parseRemoteSnapshot(response, cid, targetUrl) ?: return@Thread
            runOnUiThread {
                if (isFinishing || isDestroyed || !snapshotSessionActive) return@runOnUiThread
                showSnapshotOverlay(parsed, replace = true)
                // Cache the remote transcript locally so the next cold start is instant/offline.
                ChatSnapshotStore.saveAsync(appContext, snapshotToStoreJson(parsed))
            }
        }, "snapshot-remote").apply { isDaemon = true }.start()
    }

    private fun parseRemoteSnapshot(obj: JSONObject, expectedCid: String, url: String): ChatSnapshot? {
        if (!obj.optBoolean("ok", false)) return null
        val cid = obj.optString("conversationId", "").trim()
        if (cid.isNotEmpty() && cid != expectedCid) return null
        val arr = obj.optJSONArray("messages") ?: return null
        val messages = ArrayList<ChatSnapshot.Message>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val text = item.optString("text", "").trim()
            if (text.isEmpty()) continue
            val role = if (item.optString("role", "").equals("user", ignoreCase = true)) "user" else "assistant"
            messages.add(ChatSnapshot.Message(role, text))
        }
        if (messages.isEmpty()) return null
        val updatedSec = obj.optDouble("updated_at", 0.0)
        val updatedAt = if (updatedSec.isFinite() && updatedSec > 0) {
            (updatedSec * 1000).toLong()
        } else {
            System.currentTimeMillis()
        }
        return ChatSnapshot(
            url = url,
            conversationId = expectedCid,
            title = "",
            updatedAt = updatedAt,
            messages = messages.takeLast(30)
        )
    }

    private fun snapshotToStoreJson(snapshot: ChatSnapshot): String {
        val messages = org.json.JSONArray()
        for (m in snapshot.messages) {
            messages.put(JSONObject().put("role", m.role).put("text", m.text))
        }
        return JSONObject()
            .put("url", snapshot.url)
            .put("conversationId", snapshot.conversationId)
            .put("title", snapshot.title.take(200))
            .put("updatedAt", snapshot.updatedAt)
            .put("messages", messages)
            .toString()
    }

    private fun extractConversationId(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return UUID_IN_URL_RE.find(url)?.groupValues?.getOrNull(1)
    }

    private fun exportSnapshotNow() {
        val wv = WebViewHolder.get() ?: return
        if (!QrPayloadParser.isOfficialUrl(wv.url)) return
        try {
            wv.evaluateJavascript(
                "(function(){try{if(typeof window.__agExportSnapshot==='function')" +
                    "window.__agExportSnapshot();}catch(e){}})();",
                null
            )
        } catch (e: Exception) {
            Log.d(TAG, "Snapshot export skipped: ${e.javaClass.simpleName}")
        }
    }

    private fun webEngineHost(): FrameLayout =
        if (::conversationOverlay.isInitialized &&
            currentMode == ShellMode.CONVERSATION_CARD &&
            conversationOverlay.isWebMessageMode() &&
            conversationOverlay.visibility == View.VISIBLE
        ) conversationOverlay.messageWebHost()
        else if (allowWebViewRendering && ::webContainer.isInitialized) webContainer else headlessEngineHost

    private fun attachMainWebView() {
        if (WebViewHolder.get() == null) {
            WebViewHolder.init(applicationContext)
        }
        val webView = WebViewHolder.attachToActivity(this, headlessEngineHost)
        WebViewHolder.configure(webView)
        (webView as? HeadlessWebView)?.setRenderingAllowed(false)
        isDesktopUa = AppPrefs.get(this).getBoolean(AppPrefs.KEY_DESKTOP_UA, false)
        applyUserAgent(webView)
        webView.webViewClient = createMainWebViewClient()
        webView.webChromeClient = createWebChromeClient()
    }

    private fun mountWebViewIn(host: FrameLayout, allowRendering: Boolean) {
        if (!::headlessEngineHost.isInitialized || !::webContainer.isInitialized) return
        allowWebViewRendering = allowRendering
        var wv = WebViewHolder.get()
        if (wv == null) {
            attachMainWebView()
            wv = WebViewHolder.get() ?: return
        }
        if (wv.parent !== host) {
            WebViewHolder.attachToActivity(this, host)
        }
        if (host.indexOfChild(wv) != 0) {
            (wv.parent as? ViewGroup)?.removeView(wv)
            host.addView(
                wv,
                0,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        (wv as? HeadlessWebView)?.setRenderingAllowed(allowRendering)
    }

    private fun requestConversationSnapshot() {
        val wv = WebViewHolder.get()
        if (!WebViewHolder.postToAppFrame(JSONObject().put("cmd", "requestConversation")) && wv != null) {
            try {
                wv.evaluateJavascript(
                    "(function(){try{if(window.__agShellRequestConversation)window.__agShellRequestConversation();}catch(e){}})();",
                    null
                )
            } catch (_: Exception) {
            }
        }
    }

    private fun normalizeWebTargetKey(mode: String, id: String): String {
        if (mode != "conversation") return "newchat"
        val short = id.trim().substringAfterLast('~').substringAfterLast('/')
        return if (short.isBlank()) "" else "conversation:$short"
    }

    private fun currentWebTargetKeyForReady(): String {
        if (currentMode != ShellMode.CONVERSATION_CARD) return ""
        if (firstCardMode != "conversation") return "newchat"
        val target = pendingTargetConversationId.trim().ifBlank {
            if (::conversationOverlay.isInitialized) conversationOverlay.currentConversationId().trim() else ""
        }.ifBlank { lastShellConversationId.trim() }
        return normalizeWebTargetKey("conversation", target)
    }

    private fun cancelWebLoadingTick() {
        webLoadingTickRunnable?.let { uiHandler.removeCallbacks(it) }
        webLoadingTickRunnable = null
    }

    private fun cancelWebLoadingRetry() {
        webLoadingRetryRunnable?.let { uiHandler.removeCallbacks(it) }
        webLoadingRetryRunnable = null
    }

    private fun startWebLoadingTick(token: Long) {
        cancelWebLoadingTick()
        val r = object : Runnable {
            override fun run() {
                if (webLoadingToken != token || !::conversationOverlay.isInitialized || currentMode != ShellMode.CONVERSATION_CARD) return
                val now = SystemClock.uptimeMillis()
                val phase = webLoadingMachine.onTick(token, now)
                when (phase) {
                    WebLoadingPhase.LOADING -> conversationOverlay.renderLoadingMaskPhase(phase, "", false)
                    WebLoadingPhase.RETRYING -> conversationOverlay.renderLoadingMaskPhase(
                        phase,
                        webLoadingLastErrorText.ifBlank { "连接中断，正在重试…" },
                        false
                    )
                    WebLoadingPhase.SOFT_TIMEOUT -> conversationOverlay.renderLoadingMaskPhase(phase, "正在恢复会话…", false)
                    WebLoadingPhase.ERROR_RECOVERABLE -> {
                        conversationOverlay.renderLoadingMaskPhase(
                            phase,
                            webLoadingLastErrorText.ifBlank { "加载超时，请检查网络或代理设置后重试" },
                            true
                        )
                        webLoadingTickRunnable = null
                        scheduleConversationAutoRecover()
                        return
                    }
                    WebLoadingPhase.BLOCKED -> {
                        conversationOverlay.renderLoadingMaskPhase(
                            phase,
                            webLoadingLastErrorText.ifBlank { "访问被拒绝，请检查网络代理或所在地区后重试" },
                            true
                        )
                        webLoadingTickRunnable = null
                        return
                    }
                    WebLoadingPhase.SIGNED_OUT -> {
                        conversationOverlay.renderLoadingMaskPhase(phase, "登录已过期，请重新登录", false)
                        webLoadingTickRunnable = null
                        return
                    }
                    WebLoadingPhase.READY -> {
                        webLoadingTickRunnable = null
                        return
                    }
                    else -> {}
                }
                webLoadingTickRunnable = this
                uiHandler.postDelayed(this, 1000L)
            }
        }
        webLoadingTickRunnable = r
        uiHandler.postDelayed(r, 1000L)
        r.run()
    }

    private fun retryCurrentConversationLoad() {
        cancelWebLoadingTick()
        cancelWebLoadingRetry()
        val mode = webLoadingLastMode.ifBlank { "newchat" }
        val cid = webLoadingLastConversationId
        val target = lastAllowedConversationUrl.trim()
        showNativeConversation(mode, cid, skipLoadingMask = false)
        if (target.isNotBlank() && QrPayloadParser.isOfficialUrl(target)) WebViewHolder.loadUrl(target)
        requestConversationSnapshot()
    }

    private fun resetConversationConnection() {
        cancelWebLoadingTick()
        cancelWebLoadingRetry()
        val fallback = lastAllowedConversationUrl.ifBlank { KeepAliveService.START_URL }
        try {
            val rebuilt = WebViewHolder.recreateAfterRenderProcessGone(this, webEngineHost(), fallback)
            rebuilt.webViewClient = createMainWebViewClient()
            rebuilt.webChromeClient = createWebChromeClient()
            isDesktopUa = AppPrefs.get(this).getBoolean(AppPrefs.KEY_DESKTOP_UA, false)
            applyUserAgent(rebuilt)
            (rebuilt as? HeadlessWebView)?.setRenderingAllowed(allowWebViewRendering)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to reset WebView for conversation", e)
            WebViewHolder.reloadOrLoad(fallback)
        }
        showNativeConversation(webLoadingLastMode.ifBlank { "newchat" }, webLoadingLastConversationId, skipLoadingMask = false)
    }

    private fun cancelWebLoadingMaskCallbacks() {
        webLoadingMaskTimeout?.let { uiHandler.removeCallbacks(it) }
        webLoadingMaskTimeout = null
        webLoadingMaskHideRunnable?.let { uiHandler.removeCallbacks(it) }
        webLoadingMaskHideRunnable = null
        webLoadingMaskProbeRunnable?.let { uiHandler.removeCallbacks(it) }
        webLoadingMaskProbeRunnable = null
    }

    private fun clearWebLoadingMask() {
        cancelWebLoadingMaskCallbacks()
        webLoadingMaskTargetKey = ""
        webMainFrameHttpStatus = 0
        if (::conversationOverlay.isInitialized) conversationOverlay.resetWebLoadingMask()
    }

    private fun scheduleWebLoadingMaskTimeout(targetKey: String) {
        webLoadingMaskTimeout?.let { uiHandler.removeCallbacks(it) }
        val runnable = Runnable {
            if (currentMode == ShellMode.CONVERSATION_CARD && webLoadingMaskTargetKey == targetKey) {
                requestConversationSnapshot()
                scheduleWebLoadingMaskTimeout(targetKey)
            }
        }
        webLoadingMaskTimeout = runnable
        uiHandler.postDelayed(runnable, 12000L)
        startWebLoadingMaskProbe(targetKey)
    }

    private fun startWebLoadingMaskProbe(targetKey: String) {
        webLoadingMaskProbeRunnable?.let { uiHandler.removeCallbacks(it) }
        webLoadingMaskProbeRunnable = null
        val runnable = object : Runnable {
            override fun run() {
                if (webLoadingMaskProbeRunnable !== this) return
                if (currentMode != ShellMode.CONVERSATION_CARD || webLoadingMaskTargetKey != targetKey ||
                    !::conversationOverlay.isInitialized ||
                    !(conversationOverlay.isWebLoadingMaskShowing() || conversationOverlay.silentLoading)) {
                    webLoadingMaskProbeRunnable = null
                    return
                }
                val wv = WebViewHolder.get()
                if (wv == null) {
                    uiHandler.postDelayed(this, 1500L)
                    return
                }
                try {
                    wv.evaluateJavascript("(function(){try{return window.__agShellProbeReady?window.__agShellProbeReady():'';}catch(e){return '';}})();") { raw ->
                        if (currentMode == ShellMode.CONVERSATION_CARD && webLoadingMaskTargetKey == targetKey) {
                            try {
                                val decoded = if (raw.isNullOrBlank() || raw == "null") "" else {
                                    val v = JSONTokener(raw).nextValue()
                                    v as? String ?: ""
                                }
                                if (decoded.isNotBlank()) handleWebConversationReady(decoded)
                            } catch (_: Exception) {
                            }
                        }
                    }
                } catch (_: Exception) {
                }
                if (webLoadingMaskProbeRunnable === this) {
                    uiHandler.postDelayed(this, 1500L)
                }
            }
        }
        webLoadingMaskProbeRunnable = runnable
        uiHandler.postDelayed(runnable, 1500L)
    }

    private fun cancelWebLoadErrorRetry() {
        webLoadErrorRetryRunnable?.let { uiHandler.removeCallbacks(it) }
        webLoadErrorRetryRunnable = null
    }

    private fun resetWebLoadErrorRetry() {
        cancelWebLoadErrorRetry()
        webLoadErrorBackoff.reset()
        webLoadErrorRetryAttempt = 0
        webLoadErrorUrl = ""
        updateConversationsConnectionBanner()
    }

    private fun sameRecoveryTarget(a: String?, b: String?): Boolean {
        if (a.isNullOrBlank() || b.isNullOrBlank()) return false
        return try {
            val ua = Uri.parse(a)
            val ub = Uri.parse(b)
            ua.host.equals(ub.host, ignoreCase = true) &&
                ua.path.orEmpty().trimEnd('/') == ub.path.orEmpty().trimEnd('/')
        } catch (_: Exception) {
            a == b
        }
    }

    private fun coverMainFrameLoadError() {
        if (currentMode == ShellMode.CONVERSATION_CARD && ::conversationOverlay.isInitialized &&
            conversationOverlay.visibility == View.VISIBLE && conversationOverlay.silentLoading) {
            // Keep the cached transcript visible; retries continue in the background and a
            // hard failure is surfaced by the loading state machine.
            val key = currentWebTargetKeyForReady()
            if (key.isNotBlank()) {
                webLoadingMaskTargetKey = key
                scheduleWebLoadingMaskTimeout(key)
            }
        } else if (currentMode == ShellMode.CONVERSATION_CARD && ::conversationOverlay.isInitialized &&
            conversationOverlay.visibility == View.VISIBLE) {
            val key = currentWebTargetKeyForReady()
            cancelWebLoadingMaskCallbacks()
            if (key.isNotBlank()) webLoadingMaskTargetKey = key
            conversationOverlay.showWebLoadingMask(welcomeMode = false)
            conversationOverlay.bringWebLoadingMaskToFront()
            if (key.isNotBlank()) scheduleWebLoadingMaskTimeout(key)
        } else if (currentMode != ShellMode.SETTINGS && ::webTransitionVeil.isInitialized) {
            showWebTransitionVeil(null, 0L)
        }
    }

    private fun scheduleWebLoadingRetryRun(delayMs: Long, target: String) {
        cancelWebLoadingRetry()
        val r = Runnable {
            webLoadingRetryRunnable = null
            if (currentMode != ShellMode.CONVERSATION_CARD || !::conversationOverlay.isInitialized) return@Runnable
            val url = target.ifBlank { lastAllowedConversationUrl.trim() }.ifBlank { KeepAliveService.START_URL }
            conversationOverlay.renderLoadingMaskPhase(
                WebLoadingPhase.RETRYING,
                webLoadingLastErrorText.ifBlank { "连接中断，正在重试…" },
                false
            )
            if (QrPayloadParser.isOfficialUrl(url)) WebViewHolder.loadUrl(url) else WebViewHolder.reloadOrLoad(KeepAliveService.START_URL)
        }
        webLoadingRetryRunnable = r
        uiHandler.postDelayed(r, delayMs.coerceAtLeast(200L))
    }

    private fun handleMainFrameLoadError(failedUrl: String?, errorCode: Int, description: String?) {
        if (errorCode == -3 || errorCode == WebViewClient.ERROR_UNSUPPORTED_SCHEME) return
        val descStr = description.orEmpty()
        val isProxyConnErr = errorCode == -5 ||
            errorCode == -111 ||
            errorCode == -130 ||
            errorCode == -131 ||
            errorCode == -155 ||
            descStr.contains("ERR_PROXY", ignoreCase = true) ||
            descStr.contains("PROXY_CONNECTION_FAILED", ignoreCase = true) ||
            descStr.contains("ERR_TUNNEL", ignoreCase = true) ||
            descStr.contains("TUNNEL_CONNECTION_FAILED", ignoreCase = true)
        val hasActiveProxyEnv = TunFakeIpCompat.state.mode != TunFakeIpCompat.Mode.INACTIVE ||
            ProxyDiagnostics.detectActiveVpnOrProxy(applicationContext).let { it.first || it.second.isNotBlank() }
        val isProxyTimeoutOrReset = hasActiveProxyEnv && (
            errorCode == -105 || errorCode == -118 || errorCode == -8 || errorCode == -101 || errorCode == -100 ||
                descStr.contains("ERR_NAME_NOT_RESOLVED", ignoreCase = true) ||
                descStr.contains("ERR_TIMED_OUT", ignoreCase = true) ||
                descStr.contains("ERR_CONNECTION_TIMED_OUT", ignoreCase = true) ||
                descStr.contains("ERR_CONNECTION_RESET", ignoreCase = true) ||
                descStr.contains("ERR_CONNECTION_CLOSED", ignoreCase = true)
            )
        if (isProxyConnErr) {
            TunFakeIpCompat.resetOnProxyError(applicationContext)
        } else if (isProxyTimeoutOrReset) {
            TunFakeIpCompat.evaluateAsync(applicationContext, force = true, escalateOnError = true)
        }
        val cleanFailed = failedUrl?.trim().orEmpty()
        val inGuard = isConversationWebGuardActive()
        val allowedOfficial = if (inGuard) lastAllowedConversationUrl.trim().ifBlank { cleanFailed } else cleanFailed
        if (!inGuard && !isAntigravityHost(allowedOfficial) && !isAllowedConversationWebUrl(allowedOfficial)) return
        val target = sequenceOf(
            if (inGuard) lastAllowedConversationUrl.trim() else "",
            cleanFailed,
            WebViewHolder.lastOfficialUrl,
            KeepAliveService.START_URL
        ).firstOrNull { it.isNotBlank() && QrPayloadParser.isOfficialUrl(it) } ?: KeepAliveService.START_URL
        if (webLoadErrorUrl.isNotBlank() && webLoadErrorUrl != target) webLoadErrorRetryAttempt = 0
        webLoadErrorUrl = target
        updateConversationsConnectionBanner()
        if (webLoadErrorRetryAttempt > 0) {
            Log.w(TAG, "Main-frame load error retry failed: code=$errorCode target=$target desc=${description ?: ""}")
        } else {
            Log.w(TAG, "Main-frame load error: code=$errorCode target=$target desc=${description ?: ""} - covering and retrying")
        }
        coverMainFrameLoadError()
        if (currentMode == ShellMode.CONVERSATION_CARD && ::conversationOverlay.isInitialized && webLoadingToken != 0L) {
            val errDesc = description?.trim().orEmpty().ifBlank { "ERR_CONNECTION_CLOSED" }
            when (val decision = webLoadingMachine.onMainFrameError(webLoadingToken, errorCode, description, SystemClock.uptimeMillis())) {
                is WebLoadErrorDecision.ScheduleRetry -> {
                    webLoadingLastErrorText = if (decision.message.isNotBlank()) {
                        "${decision.message}，正在重试 ${decision.attempt}/2…"
                    } else {
                        "连接中断 ($errDesc)，正在重试 ${decision.attempt}/2…"
                    }
                    conversationOverlay.renderLoadingMaskPhase(WebLoadingPhase.RETRYING, webLoadingLastErrorText, false)
                    scheduleWebLoadingRetryRun(decision.delayMs, target)
                }
                is WebLoadErrorDecision.GiveUp -> {
                    webLoadingLastErrorText = decision.message
                    cancelWebLoadingTick()
                    cancelWebLoadingRetry()
                    cancelWebLoadErrorRetry()
                    if (decision.kind != null) {
                        conversationOverlay.renderLoadingMaskPhase(
                            WebLoadingPhase.BLOCKED,
                            decision.message,
                            true
                        )
                    } else {
                        conversationOverlay.renderLoadingMaskPhase(
                            WebLoadingPhase.ERROR_RECOVERABLE,
                            "加载失败: ${decision.message}",
                            true
                        )
                    }
                    maybeDiagnoseProxyIssue(detail = decision.message, force = true, showDialog = true)
                    // Never stay on the error screen forever: keep retrying with backoff.
                    scheduleConversationAutoRecover()
                }
                is WebLoadErrorDecision.Ignore -> {
                    val currentPhase = webLoadingMachine.phase
                    if (currentPhase != WebLoadingPhase.BLOCKED &&
                        currentPhase != WebLoadingPhase.SIGNED_OUT &&
                        currentPhase != WebLoadingPhase.ERROR_RECOVERABLE &&
                        currentPhase != WebLoadingPhase.READY
                    ) {
                        scheduleWebLoadErrorRetry()
                    }
                }
            }
        } else {
            scheduleWebLoadErrorRetry()
        }
    }

    private fun reportConversationBlocked(kind: WebBlockKind, pageMessage: String = "", httpStatus: Int = 0) {
        if (currentMode != ShellMode.CONVERSATION_CARD || webLoadingToken == 0L) return
        if (!::conversationOverlay.isInitialized || !conversationOverlay.isWebLoadingMaskShowing()) return
        val status = httpStatus.takeIf { it > 0 } ?: webMainFrameHttpStatus
        if (!webLoadingMachine.onBlocked(webLoadingToken, kind, pageMessage, status, SystemClock.uptimeMillis())) return
        cancelWebLoadingTick()
        cancelWebLoadingRetry()
        cancelWebLoadErrorRetry()
        val message = webLoadingMachine.lastBlockMessage
        webLoadingLastErrorText = message
        conversationOverlay.renderLoadingMaskPhase(WebLoadingPhase.BLOCKED, message, true)
        Log.w(TAG, "Conversation loading blocked: kind=${kind.key} status=$status")
    }

    private fun reportConversationAuthRequired(message: String = "登录已过期，请重新登录") {
        if (currentMode != ShellMode.CONVERSATION_CARD || webLoadingToken == 0L) return
        if (!::conversationOverlay.isInitialized || !conversationOverlay.isWebLoadingMaskShowing()) return
        if (!webLoadingMachine.forceSignedOut(webLoadingToken, "auth_redirect")) return
        cancelWebLoadingTick()
        cancelWebLoadingRetry()
        cancelWebLoadErrorRetry()
        webLoadingLastErrorText = message
        conversationOverlay.renderLoadingMaskPhase(WebLoadingPhase.SIGNED_OUT, message, false)
        Log.w(TAG, "Conversation loading requires sign-in")
    }

    private fun maybeReportGuardBlock(url: String?): Boolean {
        val clean = url?.trim().orEmpty()
        if (clean.isEmpty() || !isConversationWebGuardActive()) return false
        if (webLoadingToken == 0L || !::conversationOverlay.isInitialized ||
            !conversationOverlay.isWebLoadingMaskShowing()
        ) return false
        val phase = webLoadingMachine.phase
        if (phase == WebLoadingPhase.BLOCKED || phase == WebLoadingPhase.SIGNED_OUT ||
            phase == WebLoadingPhase.READY || phase == WebLoadingPhase.ERROR_RECOVERABLE
        ) return false
        val uri = runCatching { Uri.parse(clean) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host?.lowercase(Locale.US).orEmpty()
        if (host.isBlank()) return false
        if (isAntigravityHost(clean)) {
            val path = uri.path.orEmpty().lowercase(Locale.US)
            if (Regex("/(?:signin|oauth|accounts|login|logout)(?:/|$)").containsMatchIn(path)) {
                reportConversationAuthRequired("登录已过期，请重新登录")
                return true
            }
            if (Regex("/(?:region|restricted|unavailable|not-available|unsupported|blocked|not-eligible|eligibility|geo)(?:/|$)").containsMatchIn(path)) {
                val hint = path.trim('/').ifBlank { "区域限制" }
                reportConversationBlocked(
                    WebBlockKind.REGION,
                    "当前地区暂不支持访问 Antigravity（$hint），请更换网络或地区后重试",
                    webMainFrameHttpStatus
                )
                return true
            }
            return false
        }
        if (host == "accounts.google.com" || host.endsWith(".accounts.google.com")) {
            reportConversationAuthRequired("登录已过期，请重新登录")
            return true
        }
        reportConversationBlocked(
            WebBlockKind.PROXY,
            "网络代理或网络认证页面拦截了会话加载（$host），请检查系统代理/VPN 设置后重试",
            webMainFrameHttpStatus
        )
        return true
    }

    private fun scheduleWebLoadErrorRetry() {
        cancelWebLoadErrorRetry()
        // Offline or in background: do not spin. ConnectionSupervisor / onResume restart it.
        if (!ConnectionSupervisor.isOnline || !isForeground) {
            Log.i("AG_CONN", "load-error retry parked online=${ConnectionSupervisor.isOnline} fg=$isForeground")
            return
        }
        val attempt = ++webLoadErrorRetryAttempt
        val delayMs = webLoadErrorBackoff.nextDelayMs()
        val r = Runnable {
            webLoadErrorRetryRunnable = null
            val target = webLoadErrorUrl
            if (target.isNotBlank() && QrPayloadParser.isOfficialUrl(target)) {
                Log.i(TAG, "Retrying main-frame load attempt=$attempt target=$target")
                coverMainFrameLoadError()
                WebViewHolder.loadUrl(target)
            } else {
                WebViewHolder.reloadOrLoad(KeepAliveService.START_URL)
            }
        }
        webLoadErrorRetryRunnable = r
        uiHandler.postDelayed(r, delayMs)
    }

    private fun scheduleConversationAutoRecover() {
        conversationRecoverRunnable?.let { uiHandler.removeCallbacks(it) }
        conversationRecoverRunnable = null
        if (!isForeground) return // onResume / network callback resume it
        val delay = conversationRecoverBackoff.nextDelayMs()
        Log.i("AG_CONN", "conversation auto-recover in ${delay}ms attempt=${conversationRecoverBackoff.attempt}")
        val r = Runnable {
            conversationRecoverRunnable = null
            if (ConnectionSupervisor.isOnline) resumeStalledConversationLoad()
        }
        conversationRecoverRunnable = r
        uiHandler.postDelayed(r, delay)
    }

    /** Restarts a conversation load that gave up (error / proxy block) once the network is usable. */
    private fun resumeStalledConversationLoad() {
        if (currentMode != ShellMode.CONVERSATION_CARD || !::conversationOverlay.isInitialized || webLoadingToken == 0L) return
        if (!webLoadingMachine.onNetworkAvailable(SystemClock.uptimeMillis())) return
        Log.i("AG_CONN", "resuming stalled conversation load")
        startWebLoadingTick(webLoadingToken)
        scheduleWebLoadingRetryRun(0L, lastAllowedConversationUrl)
    }

    private fun onNetworkLost() {
        if (isFinishing || isDestroyed) return
        updateConversationsConnectionBanner()
        if (::conversationOverlay.isInitialized) {
            conversationOverlay.setNetworkOffline(true)
        }
    }

    private fun onNetworkRegained() {
        if (isFinishing || isDestroyed) return
        updateConversationsConnectionBanner()
        if (!conversationsSyncedSinceArm && conversationsSyncWatchdog == null) armConversationsSyncWatchdog()
        if (::conversationOverlay.isInitialized) {
            conversationOverlay.setNetworkOffline(false)
        }
        conversationRecoverBackoff.reset()
        webLoadErrorBackoff.reset()
        BridgeAutoDiscovery.onNetworkChanged(applicationContext)
        TunFakeIpCompat.evaluateAsync(applicationContext, force = true)
        resumeStalledConversationLoad()
        if (webLoadErrorUrl.isNotBlank() && webLoadErrorRetryRunnable == null &&
            currentMode != ShellMode.CONVERSATION_CARD) {
            scheduleWebLoadErrorRetry()
        }
    }

    private fun onWebTargetReady(key: String) {
        if (!::conversationOverlay.isInitialized) return
        if (webLoadingMaskTargetKey.isNotBlank() && webLoadingMaskTargetKey != key) return
        if (webLoadingMaskTargetKey.isBlank() && !conversationOverlay.isWebLoadingMaskShowing()) return
        conversationOverlay.onLivePageReady()
        conversationRecoverBackoff.reset()
        conversationRecoverRunnable?.let { uiHandler.removeCallbacks(it) }
        conversationRecoverRunnable = null
        cancelWebLoadingTick()
        cancelWebLoadingRetry()
        webLoadingMaskTimeout?.let { uiHandler.removeCallbacks(it) }
        webLoadingMaskTimeout = null
        webLoadingMaskHideRunnable?.let { uiHandler.removeCallbacks(it) }
        webLoadingMaskProbeRunnable?.let { uiHandler.removeCallbacks(it) }
        webLoadingMaskProbeRunnable = null
        val activeKey = webLoadingMaskTargetKey.ifBlank { key }
        webLoadingMaskTargetKey = activeKey
        val runnable = Runnable {
            if (currentMode == ShellMode.CONVERSATION_CARD && webLoadingMaskTargetKey == activeKey) {
                if (::conversationOverlay.isInitialized) conversationOverlay.hideWebLoadingMask(true)
                webLoadingMaskTargetKey = ""
                webLoadingMaskHideRunnable = null
            }
        }
        webLoadingMaskHideRunnable = runnable
        uiHandler.postDelayed(runnable, 60L)
        scheduleConversationBitmapCapture(webLoadingLastConversationId)
    }

    private fun scheduleConversationBitmapCapture(conversationId: String) {
        bitmapCaptureRunnable?.let { uiHandler.removeCallbacks(it) }
        bitmapCaptureRunnable = null
        val cid = conversationId.trim()
        if (cid.isEmpty() || webLoadingLastMode != "conversation") return
        val r = Runnable {
            bitmapCaptureRunnable = null
            captureConversationBitmap(cid)
        }
        bitmapCaptureRunnable = r
        uiHandler.postDelayed(r, 650L)
    }

    private fun captureConversationBitmap(conversationId: String) {
        val cid = conversationId.trim()
        if (cid.isEmpty() || isFinishing || isDestroyed) return
        if (!::conversationOverlay.isInitialized || !::webCardHost.isInitialized) return
        if (currentMode != ShellMode.CONVERSATION_CARD) return
        if (conversationOverlay.visibility != View.VISIBLE) return
        if (webCardHost.visibility != View.VISIBLE || webCardHost.alpha < 0.99f ||
            kotlin.math.abs(webCardHost.translationX) > 1f) return
        if (webReadyTargetKey != normalizeWebTargetKey("conversation", cid)) return
        if (conversationOverlay.hasNativeCacheVisible() ||
            conversationOverlay.isWebLoadingMaskShowing() ||
            conversationOverlay.isSilentStatusVisible()) return
        ConversationBitmapCache.capture(this, conversationOverlay.messageWebHost(), cid)
    }

    private fun currentQueueKey(): String =
        if (::conversationOverlay.isInitialized) conversationOverlay.currentQueueKey() else "__new__"

    private fun syncQueueUi() {
        if (::conversationOverlay.isInitialized) conversationOverlay.updateQueuedMessages(queueStore.list(currentQueueKey()))
    }

    private fun postQueueSend(reqId: String, text: String): Boolean {
        val cmd = JSONObject().put("cmd", "sendConversationMessage").put("id", reqId).put("text", text)
        return WebViewHolder.postToAppFrame(cmd)
    }

    private fun postQueueStop(reqId: String): Boolean =
        WebViewHolder.postToAppFrame(JSONObject().put("cmd", "stopConversation").put("id", reqId))

    private fun scheduleQueueAckTimeout(reqId: String, delayMs: Long, onTimeout: () -> Unit) {
        cancelQueueAckTimeout(reqId)
        val r = Runnable {
            queueAckTimeouts.remove(reqId)
            onTimeout()
        }
        queueAckTimeouts[reqId] = r
        uiHandler.postDelayed(r, delayMs)
    }

    private fun cancelQueueAckTimeout(reqId: String) {
        queueAckTimeouts.remove(reqId)?.let { uiHandler.removeCallbacks(it) }
    }

    private fun observeQueueWorking(key: String, working: Boolean) {
        if (key.isBlank()) return
        val now = SystemClock.uptimeMillis()
        queueStore.onWorkingChanged(key, working, now)
        if (working) {
            if (queueFlushKey == key) {
                queueFlushRunnable?.let { uiHandler.removeCallbacks(it) }
                queueFlushRunnable = null
            }
            return
        }
        if (!queueStore.canAutoFlush(key, now) || interruptItemId.isNotBlank() || activeQueueReqId.isNotBlank()) return
        queueFlushKey = key
        queueFlushRunnable?.let { uiHandler.removeCallbacks(it) }
        val r = Runnable {
            queueFlushRunnable = null
            if (queueFlushKey != key) return@Runnable
            val now2 = SystemClock.uptimeMillis()
            if (!queueStore.canAutoFlush(key, now2) || interruptItemId.isNotBlank() || activeQueueReqId.isNotBlank()) return@Runnable
            val item = queueStore.list(key).firstOrNull { it.state == QueueItemState.PENDING } ?: return@Runnable
            if (!queueStore.markSending(key, item.id)) return@Runnable
            val reqId = "qs-${++queueReqSeq}"
            activeQueueReqId = reqId
            activeQueueKey = key
            activeQueueItemId = item.id
            syncQueueUi()
            scheduleQueueAckTimeout(reqId, 6000L) {
                if (activeQueueReqId == reqId) completeQueueSend(reqId, false)
            }
            if (!postQueueSend(reqId, item.text)) completeQueueSend(reqId, false)
        }
        queueFlushRunnable = r
        uiHandler.postDelayed(r, 400L)
    }

    private fun startInterrupt(key: String, id: String) {
        if (activeQueueReqId.isNotBlank() || interruptItemId.isNotBlank()) {
            Toast.makeText(this@MainActivity, "正在发送上一条消息，请稍候", Toast.LENGTH_SHORT).show()
            return
        }
        val item = queueStore.list(key).firstOrNull { it.id == id } ?: return
        if (item.state != QueueItemState.PENDING) return
        if (!queueStore.markInterrupting(key, id)) return
        interruptItemId = id
        interruptKey = key
        syncQueueUi()
        val reqId = "stop-${++queueReqSeq}"
        interruptStopReqId = reqId
        scheduleQueueAckTimeout(reqId, 4500L) {
            if (interruptStopReqId == reqId) {
                interruptStopReqId = ""
                failInterrupt("中断超时，消息已保留在队列顶部")
            }
        }
        if (!postQueueStop(reqId)) {
            cancelQueueAckTimeout(reqId)
            interruptStopReqId = ""
            failInterrupt("中断请求发送失败，消息已保留在队列顶部")
        }
    }

    private fun startInterruptSend() {
        val key = interruptKey
        val itemId = interruptItemId
        val item = queueStore.list(key).firstOrNull { it.id == itemId }
        if (item == null) {
            failInterrupt("消息已不在队列中")
            return
        }
        if (!queueStore.markSending(key, itemId)) {
            failInterrupt("消息状态异常，已保留在队列顶部")
            return
        }
        val reqId = "qs-${++queueReqSeq}"
        interruptSendReqId = reqId
        activeQueueReqId = reqId
        activeQueueKey = key
        activeQueueItemId = itemId
        syncQueueUi()
        scheduleQueueAckTimeout(reqId, 6000L) {
            if (activeQueueReqId == reqId) completeQueueSend(reqId, false)
        }
        if (!postQueueSend(reqId, item.text)) completeQueueSend(reqId, false)
    }

    private fun failInterrupt(msg: String) {
        cancelQueueAckTimeout(interruptStopReqId)
        cancelQueueAckTimeout(interruptSendReqId)
        cancelQueueAckTimeout(activeQueueReqId)
        interruptStopReqId = ""
        if (interruptKey.isNotBlank() && interruptItemId.isNotBlank()) {
            queueStore.rollbackToHeadPending(interruptKey, interruptItemId)
        }
        interruptSendReqId = ""
        interruptItemId = ""
        interruptKey = ""
        activeQueueReqId = ""
        activeQueueKey = ""
        activeQueueItemId = ""
        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
        syncQueueUi()
    }

    private fun completeQueueSend(reqId: String, ok: Boolean) {
        cancelQueueAckTimeout(reqId)
        val key = when (reqId) {
            activeQueueReqId -> activeQueueKey.ifBlank { interruptKey }
            interruptSendReqId -> interruptKey
            else -> ""
        }
        val itemId = when (reqId) {
            activeQueueReqId -> activeQueueItemId.ifBlank { interruptItemId }
            interruptSendReqId -> interruptItemId
            else -> ""
        }
        if (ok) {
            if (key.isNotBlank() && itemId.isNotBlank()) queueStore.completeSent(key, itemId)
            if (key.isNotBlank()) queueStore.onTurnDispatched(key, SystemClock.uptimeMillis())
        } else {
            if (key.isNotBlank() && itemId.isNotBlank()) queueStore.rollbackToHeadPending(key, itemId)
            Toast.makeText(this@MainActivity, "消息发送失败，已保留在队列", Toast.LENGTH_SHORT).show()
        }
        if (reqId == activeQueueReqId) {
            activeQueueReqId = ""
            activeQueueKey = ""
            activeQueueItemId = ""
        }
        if (reqId == interruptSendReqId) {
            interruptSendReqId = ""
            interruptItemId = ""
            interruptKey = ""
        }
        syncQueueUi()
    }

    private fun handleQueueActionAck(raw: String) {
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val reqId = obj.optString("requestId").trim()
        if (reqId.isBlank()) return
        val action = obj.optString("action").trim()
        val ok = obj.optBoolean("ok", false)
        val mode = obj.optString("mode").trim()
        if (reqId == interruptStopReqId) {
            cancelQueueAckTimeout(reqId)
            interruptStopReqId = ""
            if (ok || mode == "already_idle" || !lastQueueSnapshotWorking) {
                startInterruptSend()
            } else {
                failInterrupt(obj.optString("reason").trim().ifBlank { "当前回复未能中断，消息已保留在队列顶部" })
            }
            return
        }
        if (reqId == activeQueueReqId || reqId == interruptSendReqId) {
            cancelQueueAckTimeout(reqId)
            completeQueueSend(reqId, action == "conversationSent" && ok)
        }
    }

    private fun handleWebConversationReady(json: String) {
        if (json.isBlank()) return
        try {
            val obj = JSONObject(json)
            if (currentMode != ShellMode.CONVERSATION_CARD || !::conversationOverlay.isInitialized) return
            if (!conversationOverlay.isWebMessageMode() || conversationOverlay.visibility != View.VISIBLE) return
            val mode = obj.optString("mode", "").trim()
            val cid = obj.optString("canonicalConversationId", "").trim()
                .ifBlank { obj.optString("conversationId", "").trim() }
            val blockedKind = WebBlockKind.fromKey(obj.optString("blockedKind", ""))
            if (blockedKind != null) {
                reportConversationBlocked(
                    blockedKind,
                    obj.optString("blockedMessage", "").trim(),
                    webMainFrameHttpStatus
                )
                return
            }
            val snap = WebReadySnapshot(
                mode = mode,
                conversationId = cid,
                route = obj.optString("route", ""),
                url = obj.optString("url", ""),
                hasConversationView = obj.optBoolean("hasConversationView", false),
                hasComposer = obj.optBoolean("composerPresent", false) || obj.optBoolean("composerReady", false),
                composerCovered = obj.optBoolean("composerCovered", false),
                sidebarHidden = obj.optBoolean("sidebarHidden", false),
                connecting = obj.optBoolean("connecting", false) || obj.optBoolean("isConnecting", false),
                signedOut = obj.optBoolean("signedOut", false) || obj.optBoolean("isSignedOut", false),
                welcomeVisible = obj.optBoolean("welcomeVisible", false)
            )
            if (mode == "newchat" && snap.welcomeVisible && snap.hasComposer) {
                conversationOverlay.hidePreloadedNewChat()
            }
            val decision = webLoadingMachine.evaluateReady(webLoadingToken, snap, SystemClock.uptimeMillis())
            when (decision) {
                is WebReadyDecision.Ignore, is WebReadyDecision.Wait -> return
                is WebReadyDecision.Blocked -> {
                    cancelWebLoadingTick()
                    cancelWebLoadingRetry()
                    cancelWebLoadErrorRetry()
                    webLoadingLastErrorText = decision.message
                    conversationOverlay.renderLoadingMaskPhase(WebLoadingPhase.BLOCKED, decision.message, true)
                    return
                }
                is WebReadyDecision.SignedOut -> {
                    cancelWebLoadingTick()
                    conversationOverlay.renderLoadingMaskPhase(WebLoadingPhase.SIGNED_OUT, "登录已过期，请重新登录", false)
                    return
                }
                is WebReadyDecision.Ready -> {
                    cancelWebLoadingTick()
                    cancelWebLoadingRetry()
                    if (decision.needsCssRefresh) requestConversationSnapshot()
                    val maskKey = webLoadingMaskTargetKey.trim()
                    val currentKey = currentWebTargetKeyForReady().trim()
                    val key = when {
                        maskKey.isNotBlank() -> maskKey
                        currentKey.isNotBlank() -> currentKey
                        mode == "newchat" -> "newchat"
                        cid.isNotBlank() -> "conversation:$cid"
                        else -> ""
                    }
                    if (key.isBlank()) return
                    webReadyTargetKey = key
                    resetWebLoadErrorRetry()
                    onWebTargetReady(key)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun showNativeConversation(mode: String, conversationId: String = "", skipLoadingMask: Boolean = false) {
        if (::baseLayer.isInitialized) {
            baseLayer.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            baseLayer.findFocus()?.clearFocus()
        }
        if (::conversationsView.isInitialized) {
            conversationsView.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            conversationsView.findFocus()?.clearFocus()
        }
        hidePreloadedTabs()
        hideNativeAutomations()
        olderLoadTimeout?.let { uiHandler.removeCallbacks(it) }
        olderLoadTimeout = null
        val webTargetKey = normalizeWebTargetKey(mode, conversationId)
        webLoadingLastMode = mode
        webLoadingLastConversationId = conversationId
        webMainFrameHttpStatus = 0
        var usedCache = false
        if (::conversationOverlay.isInitialized) {
            bitmapCaptureRunnable?.let { uiHandler.removeCallbacks(it) }
            bitmapCaptureRunnable = null
            if (webLoadingLastMode == "conversation" && webLoadingLastConversationId.isNotBlank() &&
                webLoadingLastConversationId != conversationId) {
                captureConversationBitmap(webLoadingLastConversationId)
            }
            runCatching {
                conversationOverlay.currentLiveSnapshotJson()?.let { snapJson ->
                    val appCtx = applicationContext
                    Thread {
                        runCatching { PreloadCacheStore.saveConversationSnapshot(appCtx, snapJson) }
                    }.start()
                }
            }
            conversationOverlay.setUserFirstName(firstName)
            conversationOverlay.setBottomContentInset(insetBarsBottom)
            conversationOverlay.setWebMessageMode(true)
            conversationOverlay.prepareForTarget(mode, conversationId)
            queueFlushRunnable?.let { uiHandler.removeCallbacks(it) }
            queueFlushRunnable = null
            queueFlushKey = ""
            if (mode == "conversation" && conversationId.isNotBlank()) {
                val overlayJson = PreloadCacheStore.preloadedOverlayJson(this, conversationId)
                val cachedBmp = ConversationBitmapCache.get(this, conversationId)
                if (cachedBmp != null) {
                    conversationOverlay.showCachedBitmap(cachedBmp, overlayJson)
                    usedCache = true
                } else if (!overlayJson.isNullOrBlank()) {
                    // No pixel-exact WebView screenshot yet: apply header meta only and let
                    // the opaque white mask + bouncing icon cover the loading WebView.
                    conversationOverlay.applyCachedMetaOnly(overlayJson)
                }
            }
            // New chat reuses the preloaded welcome view (logo + greeting) immediately; never show the loading mask or icon animation for it.
            // Conversation switches keep the full-screen white mask + bouncing Antigravity icon until the live page is ready.
            // With a cached transcript on screen, load the live page silently behind it: no
            // white mask / bouncing icon, the reader's position stays where it is. The loading
            // state machine still runs so hard failures (blocked / signed out) surface.
            val silent = usedCache && mode != "newchat" && !skipLoadingMask
            val shouldShowLoadingMask = mode != "newchat" && !skipLoadingMask && !silent
            if (silent) {
                cancelWebLoadingMaskCallbacks()
                webLoadingMaskTargetKey = webTargetKey
                webLoadingLastErrorText = ""
                conversationOverlay.beginSilentLoading()
                webLoadingToken = webLoadingMachine.beginNavigation(webTargetKey, SystemClock.uptimeMillis())
                startWebLoadingTick(webLoadingToken)
            } else if (!shouldShowLoadingMask) {
                cancelWebLoadingTick()
                cancelWebLoadingRetry()
                webLoadingMachine.reset()
                webLoadingToken = 0L
                clearWebLoadingMask()
            } else {
                cancelWebLoadingMaskCallbacks()
                webLoadingMaskTargetKey = webTargetKey
                webLoadingLastErrorText = ""
                webLoadingToken = webLoadingMachine.beginNavigation(webTargetKey, SystemClock.uptimeMillis())
                conversationOverlay.showWebLoadingMask(welcomeMode = false)
                conversationOverlay.renderLoadingMaskPhase(WebLoadingPhase.LOADING, "", false)
                startWebLoadingTick(webLoadingToken)
            }
            syncQueueUi()
            conversationOverlay.visibility = View.VISIBLE
            mountWebViewIn(conversationOverlay.messageWebHost(), true)
            conversationOverlay.bringCacheOverlayToFront()
            WebViewHolder.get()?.let { wv ->
                try {
                    wv.onResume()
                    wv.resumeTimers()
                } catch (_: Exception) {}
                wv.setBackgroundColor(Color.WHITE)
            }
            if (shouldShowLoadingMask) {
                conversationOverlay.bringWebLoadingMaskToFront()
                scheduleWebLoadingMaskTimeout(webTargetKey)
            } else if (silent) {
                scheduleWebLoadingMaskTimeout(webTargetKey)
            }
        } else {
            mountWebViewIn(headlessEngineHost, false)
        }
        hideWebTransitionVeil(0L)
        requestConversationSnapshot()
        if (mode == "newchat") {
            uiHandler.postDelayed({ requestConversationSnapshot() }, 320L)
            uiHandler.postDelayed({ requestConversationSnapshot() }, 900L)
        } else if (usedCache) {
            uiHandler.postDelayed({ requestConversationSnapshot() }, 650L)
        } else {
            uiHandler.postDelayed({ requestConversationSnapshot() }, 300L)
        }
        uiHandler.removeCallbacks(contextPollRunnable)
        contextPollGeneration++
        contextPollInFlight = false
        contextPollFailures = 0
        contextPollDelayMs = 1800L
        uiHandler.postDelayed(contextPollRunnable, 350L)
    }

    private fun leaveNativeConversation() {
        pendingConversationSendTimeout?.let { uiHandler.removeCallbacks(it) }
        pendingConversationSendTimeout = null
        pendingConversationSendId = ""
        queueFlushRunnable?.let { uiHandler.removeCallbacks(it) }
        queueFlushRunnable = null
        queueFlushKey = ""
        pendingRevertTimeout?.let { uiHandler.removeCallbacks(it) }
        pendingRevertTimeout = null
        pendingRevertOrdinal = -1
        pendingRevertText = ""
        olderLoadTimeout?.let { uiHandler.removeCallbacks(it) }
        olderLoadTimeout = null
        clearWebLoadingMask()
        cancelWebLoadingTick()
        cancelWebLoadingRetry()
        webLoadingMachine.reset()
        webLoadingToken = 0L
        if (::conversationOverlay.isInitialized) {
            bitmapCaptureRunnable?.let { uiHandler.removeCallbacks(it) }
            bitmapCaptureRunnable = null
            runCatching {
                conversationOverlay.currentLiveSnapshotJson()?.let { snapJson ->
                    val appCtx = applicationContext
                    Thread {
                        runCatching { PreloadCacheStore.saveConversationSnapshot(appCtx, snapJson) }
                    }.start()
                }
            }
            conversationOverlay.visibility = View.GONE
        }
        if (::baseLayer.isInitialized) {
            baseLayer.descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        }
        if (::conversationsView.isInitialized) {
            conversationsView.descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        }
        allowWebViewRendering = false
        if (::headlessEngineHost.isInitialized && ::webContainer.isInitialized) {
            mountWebViewIn(headlessEngineHost, false)
        }
        if (::conversationOverlay.isInitialized) {
            conversationOverlay.setWebMessageMode(false)
        }
        lastAllowedConversationUrl = ""
        conversationTransitionUntil = 0L
    }

    private fun hidePreloadedTabs() {
        if (::preloadedTabsView.isInitialized) preloadedTabsView.hide()
    }

    private fun hideNativeAutomations() {
        if (::nativeAutomationsView.isInitialized) nativeAutomationsView.visibility = View.GONE
        if (::nativePluginsView.isInitialized && currentMode != ShellMode.PLUGINS) {
            nativePluginsView.visibility = View.GONE
            resetWebViewTopMargin()
        }
        hideWebTransitionVeil(0L)
    }

    private fun resetWebViewTopMargin() {
        val wv = WebViewHolder.get() ?: return
        val lp = wv.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        if (lp.topMargin != 0) {
            lp.topMargin = 0
            wv.layoutParams = lp
        }
    }

    private fun applyPluginsMarketplaceLayout(isMarketplace: Boolean, headerHeightPx: Int) {
        if (currentMode != ShellMode.PLUGINS) return
        if (isMarketplace) {
            mountWebViewIn(webContainer, true)
            val wv = WebViewHolder.get()
            if (wv != null) {
                val lp = (wv.layoutParams as? FrameLayout.LayoutParams)
                    ?: FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                lp.topMargin = headerHeightPx.coerceAtLeast(0)
                wv.layoutParams = lp
            }
            if (::nativePluginsView.isInitialized) {
                nativePluginsView.bringToFront()
            }
            evaluateShellMode("plugins")
            // Explicitly force navigation to Plugins/Marketplace so stale Automations/Lobby pages never appear.
            if (!WebViewHolder.postToAppFrame(JSONObject().put("cmd", "openTab").put("tab", "plugins"))) {
                wv?.evaluateJavascript(
                    "(function(){try{if(window.__agShellOpenTab)window.__agShellOpenTab('plugins');if(window.__agEnforceMarketView)window.__agEnforceMarketView();}catch(e){}})();",
                    null
                )
            } else {
                wv?.evaluateJavascript(
                    "(function(){try{if(window.__agEnforceMarketView)window.__agEnforceMarketView();}catch(e){}})();",
                    null
                )
            }
        } else {
            pendingMarketBackRunnable?.let { uiHandler.removeCallbacks(it) }
            pendingMarketBackRunnable = null
            resetWebViewTopMargin()
            mountWebViewIn(headlessEngineHost, false)
            if (::nativePluginsView.isInitialized) {
                nativePluginsView.bringToFront()
            }
        }
    }

    private var pendingMarketBackRunnable: Runnable? = null

    private fun requestMarketplaceBack() {
        if (!::nativePluginsView.isInitialized || !nativePluginsView.isMarketplaceActive()) return
        pendingMarketBackRunnable?.let { uiHandler.removeCallbacks(it) }
        val fallback = Runnable {
            pendingMarketBackRunnable = null
            if (!::nativePluginsView.isInitialized || !nativePluginsView.isMarketplaceActive()) return@Runnable
            if (nativePluginsView.isWebMarketDetailActive()) {
                WebViewHolder.get()?.evaluateJavascript(
                    "(function(){try{if(window.__agExitMarketDetail)window.__agExitMarketDetail();}catch(e){}})();",
                    null
                )
            } else {
                nativePluginsView.exitMarketplaceToLocal()
            }
        }
        pendingMarketBackRunnable = fallback
        uiHandler.postDelayed(fallback, 260L)
        if (!WebViewHolder.postToAppFrame(JSONObject().put("cmd", "marketBack"))) {
            val wv = WebViewHolder.get()
            if (wv != null && WebViewHolder.isOfficialPage()) {
                wv.evaluateJavascript(
                    "(function(){try{return (typeof window.__agHandleMarketBack==='function')?(window.__agHandleMarketBack()?'detail':'list'):'none';}catch(e){return 'none';}})();"
                ) { res ->
                    pendingMarketBackRunnable?.let { uiHandler.removeCallbacks(it) }
                    pendingMarketBackRunnable = null
                    val cleaned = res?.trim()?.trim('"').orEmpty()
                    if (cleaned != "detail") {
                        if (::nativePluginsView.isInitialized && nativePluginsView.isMarketplaceActive()) {
                            nativePluginsView.exitMarketplaceToLocal()
                        }
                    }
                }
            } else {
                uiHandler.removeCallbacks(fallback)
                pendingMarketBackRunnable = null
                nativePluginsView.exitMarketplaceToLocal()
            }
        }
    }

    private fun requestAutomationsHarvest(delayMs: Long = 0L) {
        val token = ++automationsHarvestToken
        val delays = longArrayOf(delayMs, delayMs + 650L, delayMs + 1700L)
        for (d in delays) {
            uiHandler.postDelayed({
                if (token != automationsHarvestToken || currentMode != ShellMode.AUTOMATIONS) return@postDelayed
                WebViewHolder.postToAllFrames(JSONObject().put("cmd", "harvestAutomations"))
                val wv = WebViewHolder.get()
                if (wv != null && WebViewHolder.isOfficialPage()) {
                    runCatching {
                        wv.evaluateJavascript(
                            "(function(){try{if(window.__agShellHarvestAutomations)window.__agShellHarvestAutomations();}catch(e){}})();",
                            null
                        )
                    }
                }
            }, d.coerceAtLeast(0L))
        }
    }

    private fun requestAutomationAction(actionId: String, value: String?, fieldsJson: String?) {
        if (actionId.isBlank()) return
        if (!WebViewHolder.isOfficialPage()) {
            Toast.makeText(this, "官方页面尚未就绪", Toast.LENGTH_SHORT).show()
            return
        }
        val cmd = JSONObject()
            .put("cmd", "performAutomationAction")
            .put("actionId", actionId)
            .put("requestId", "autom:" + SystemClock.uptimeMillis())
        if (value != null) cmd.put("value", value)
        if (!fieldsJson.isNullOrBlank()) {
            runCatching { cmd.put("fields", JSONObject(fieldsJson)) }
        }
        WebViewHolder.postToAllFrames(cmd)
    }

    private fun handleAutomationsActionAck(raw: String): Boolean {
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return false
        if (obj.optString("action").trim() != "automationsAction") return false
        val ok = obj.optBoolean("ok", false)
        if (!ok) {
            val reason = obj.optString("reason").trim()
            val msg = when (reason) {
                "automation_action_missing" -> "该操作已刷新，请重试"
                "automation_action_disabled" -> "该操作当前不可用"
                "automation_form_missing" -> "自动化表单已关闭"
                "automation_option_missing" -> "该选项已失效"
                "automation_option_failed" -> "选项未应用"
                "automation_field_missing" -> "找不到表单字段"
                "automation_submit_missing" -> "找不到创建按钮"
                "automation_submit_disabled" -> "请先填完必填项"
                "automation_submit_unconfirmed" -> "创建未确认，请重试"
                "automation_new_missing" -> "找不到新建按钮"
                "automation_new_failed" -> "无法打开新建表单"
                "automation_add_trigger_missing" -> "找不到添加触发器按钮"
                "automation_remove_trigger_missing" -> "找不到移除触发器按钮"
                "automation_cancel_failed" -> "无法取消表单"
                else -> "操作未成功" + if (reason.isNotBlank()) "（$reason）" else ""
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
        if (currentMode == ShellMode.AUTOMATIONS) requestAutomationsHarvest(180L)
        return true
    }

    private fun nextAutomationReqId(): String = "au:" + (++automationReqSeq)

    private fun sendAutomationsPort(cmd: JSONObject): Boolean {
        val quiet = cmd.optString("cmd") == "setAutomationField"
        if (!WebViewHolder.isOfficialPage() || WebViewHolder.get() == null) {
            if (!quiet) Toast.makeText(this, "Automations are not ready yet", Toast.LENGTH_SHORT).show()
            return false
        }
        val sent = try {
            WebViewHolder.postToAllFrames(cmd)
            true
        } catch (_: Exception) {
            false
        }
        if (!sent && !quiet) Toast.makeText(this, "Automations are not ready yet", Toast.LENGTH_SHORT).show()
        return sent
    }

    private fun showNativeLocationPopup(raw: String) {
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
        fun sendClose() {
            WebViewHolder.postToAllFrames(
                JSONObject().put("cmd", "closeLocationPopup")
                    .put("requestId", "loc:" + (++locationPopupSeq))
            )
        }
        if (currentMode != ShellMode.PLUGINS) {
            sendClose()
            return
        }
        val items = obj.optJSONArray("items")
        if (!obj.optBoolean("ok", false) || items == null || items.length() == 0) {
            val reason = obj.optString("reason", "").trim()
            if (reason == "no_options" || reason.isBlank()) {
                Toast.makeText(this, "No locations available", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Couldn't open location list", Toast.LENGTH_SHORT).show()
            }
            sendClose()
            return
        }
        locationPopupDialog?.let { runCatching { it.dismiss() } }
        locationPopupDialog = null
        val palette = ShellPalette.of(false)
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        var selected = false
        var dlgRef: android.app.AlertDialog? = null
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val idx = item.optInt("index", i)
            val label = item.optString("label", "").trim().ifEmpty { "Location" }
            val subtitle = item.optString("subtitle", "").trim()
            val isSelected = item.optBoolean("selected", false)
            val disabled = item.optBoolean("disabled", false)
            val kind = item.optString("kind", "").lowercase()
            val testid = item.optString("testid", "").lowercase()
            val iconRes = when {
                kind.contains("ssh") || testid.contains("ssh") || kind.contains("terminal") -> R.drawable.ic_nav_terminal
                kind.contains("local") || kind.contains("this") || testid.contains("this") || testid.contains("local") -> R.drawable.ic_monitor
                else -> R.drawable.ic_cloud
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(60)
                setPadding(dp(18), dp(10), dp(18), dp(10))
                isFocusable = true
                isEnabled = !disabled
                alpha = if (disabled) 0.42f else 1f
                background = shellRippleBg(Color.TRANSPARENT, 0f, palette.ripple)
            }
            val icon = ImageView(this).apply {
                setImageResource(iconRes)
                setColorFilter(if (isSelected) 0xFF0B57D0.toInt() else 0xFF1F1F1F.toInt())
            }
            row.addView(icon, LinearLayout.LayoutParams(dp(22), dp(22)))
            val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            textCol.addView(TextView(this).apply {
                text = label
                textSize = 16f
                setTextColor(0xFF1F1F1F.toInt())
                typeface = ShellFonts.medium(this@MainActivity)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            if (subtitle.isNotEmpty()) {
                textCol.addView(TextView(this).apply {
                    text = subtitle
                    textSize = 13f
                    setTextColor(0xFF5F6368.toInt())
                    typeface = ShellFonts.regular(this@MainActivity)
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
            }
            row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(14)
                rightMargin = dp(10)
            })
            if (isSelected) {
                val check = ImageView(this).apply {
                    setImageResource(R.drawable.ic_check)
                    setColorFilter(0xFF0B57D0.toInt())
                }
                row.addView(check, LinearLayout.LayoutParams(dp(20), dp(20)))
            }
            row.setOnClickListener {
                if (disabled) return@setOnClickListener
                selected = true
                if (locationPopupDialog === dlgRef) locationPopupDialog = null
                runCatching { dlgRef?.dismiss() }
                val reqId = "loc:" + (++locationPopupSeq)
                val sent = runCatching {
                    WebViewHolder.postToAllFrames(
                        JSONObject().put("cmd", "selectLocationPopup")
                            .put("index", idx).put("requestId", reqId)
                    )
                }.isSuccess
                if (!sent) Toast.makeText(this@MainActivity, "Couldn't change location", Toast.LENGTH_SHORT).show()
            }
            list.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val scroll = ScrollView(this).apply { addView(list) }
        val dlg = ShellDialog.showCustom(
            context = this,
            palette = palette,
            title = "Select location",
            content = scroll,
            positiveLabel = null,
            negativeLabel = "Cancel",
            onPositive = null
        )
        dlgRef = dlg
        locationPopupDialog = dlg
        dlg.setOnDismissListener {
            if (locationPopupDialog === dlg) locationPopupDialog = null
            if (!selected) sendClose()
        }
    }

    private fun handleLocationActionAck(raw: String): Boolean {
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return false
        if (obj.optString("action", "").trim() != "locationPopup") return false
        if (!obj.optBoolean("ok", false)) {
            val reason = obj.optString("reason", "").trim()
            val msg = when (reason) {
                "location_option_missing" -> "Location is no longer available"
                "location_option_failed" -> "Could not change location"
                else -> "Could not change location" + if (reason.isNotBlank()) " ($reason)" else ""
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
        return true
    }

    // ---- WebView clients ----------------------------------------------------

    private fun createMainWebViewClient(): WebViewClient {
        return object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val reqUrl = request?.url?.toString().orEmpty()
                if (reqUrl.startsWith("https://appassets.androidplatform.net/assets/fonts/gemini_sans.ttf", ignoreCase = true)) {
                    return try {
                        WebResourceResponse(
                            "font/ttf",
                            null,
                            200,
                            "OK",
                            mapOf(
                                "Access-Control-Allow-Origin" to "*",
                                "Cache-Control" to "public, max-age=31536000"
                            ),
                            assets.open("fonts/gemini_sans.ttf")
                        )
                    } catch (_: Exception) {
                        null
                    }
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                val current = url ?: view?.url
                if (webLoadErrorUrl.isNotBlank() && !current.isNullOrBlank() && !sameRecoveryTarget(current, webLoadErrorUrl)) {
                    resetWebLoadErrorRetry()
                }
                if (isConversationWebGuardActive()) {
                    if (!isAllowedConversationWebUrl(current)) {
                        if (maybeReportGuardBlock(current)) {
                            try { view?.stopLoading() } catch (_: Exception) {}
                            return
                        }
                        Log.w(TAG, "Blocked off-conversation page start: $current")
                        try { view?.stopLoading() } catch (_: Exception) {}
                        uiHandler.post { if (isConversationWebGuardActive()) restoreAllowedConversationPage() }
                        return
                    }
                    lastAllowedConversationUrl = current.orEmpty()
                }
                // New document: the previous page's frame proxies are dead (see postToAppFrame).
                WebViewHolder.resetFrameProxies()
                WebViewHolder.updateKnownUrl(current)
                Log.i("AG_PERF", "PageStarted")
                if (!isAntigravityHost(current)) {
                    dismissSnapshot()
                    hideWebTransitionVeil(0L)
                } else if (currentMode != ShellMode.SETTINGS) {
                    showWebTransitionVeil(null, 0L)
                }
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                super.onPageCommitVisible(view, url)
                injectPatchCss(view)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val currentUrl = url ?: view?.url
                if (isConversationWebGuardActive()) {
                    if (!isAllowedConversationWebUrl(currentUrl)) {
                        if (maybeReportGuardBlock(currentUrl)) return
                        Log.w(TAG, "Blocked off-conversation page finish: $currentUrl")
                        uiHandler.post { if (isConversationWebGuardActive()) restoreAllowedConversationPage() }
                        return
                    }
                    lastAllowedConversationUrl = currentUrl.orEmpty()
                }
                WebViewHolder.updateKnownUrl(currentUrl)
                if (isOnboardingUrl(currentUrl)) uiHandler.post { updateConversationsConnectionBanner() }
                CookieManager.getInstance().flush()
                Log.i("AG_PERF", "PageFinished")
                if (!isAntigravityHost(currentUrl)) dismissSnapshot()
                injectAssets(view)
                evaluateShellMode(currentJsMode())
                syncUserToJs()
                val deferredTab = pendingWebTabAfterLoad
                if (deferredTab.isNotBlank() && isAntigravityHost(currentUrl) &&
                    !Regex("/(?:remote/)?r(?:/|$)", RegexOption.IGNORE_CASE).containsMatchIn(currentUrl.orEmpty())
                ) {
                    pendingWebTabAfterLoad = ""
                    val fireTab = {
                        if ((deferredTab == "automations" && currentMode == ShellMode.AUTOMATIONS) ||
                            (deferredTab == "plugins" && currentMode == ShellMode.PLUGINS)
                        ) {
                            WebViewHolder.postToAppFrame(JSONObject().put("cmd", "openTab").put("tab", deferredTab))
                            if (deferredTab == "automations" && currentMode == ShellMode.AUTOMATIONS) {
                                requestAutomationsHarvest(500L)
                            }
                        }
                    }
                    uiHandler.postDelayed(fireTab, 350L)
                    uiHandler.postDelayed(fireTab, 1100L)
                }
                if (oauthWebView != null && isAntigravityHost(currentUrl)) {
                    postCloseOAuthPopup()
                }
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                val current = url ?: view?.url
                if (isConversationWebGuardActive()) {
                    if (!isAllowedConversationWebUrl(current)) {
                        if (maybeReportGuardBlock(current)) return
                        Log.w(TAG, "Blocked off-conversation history: $current")
                        uiHandler.post { if (isConversationWebGuardActive()) restoreAllowedConversationPage() }
                        return
                    }
                    lastAllowedConversationUrl = current.orEmpty()
                }
                WebViewHolder.updateKnownUrl(current)
                if (isOnboardingUrl(current)) uiHandler.post { updateConversationsConnectionBanner() }
                if (!isAntigravityHost(current)) dismissSnapshot()
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                if (request != null && request.isForMainFrame) {
                    val reqUrl = request.url?.toString()
                    if (isConversationWebGuardActive() && !isAllowedConversationWebUrl(reqUrl)) {
                        if (maybeReportGuardBlock(reqUrl)) return true
                        Log.w(TAG, "Blocked off-conversation navigation: $reqUrl")
                        return true
                    }
                    if (!isAntigravityHost(reqUrl)) {
                        dismissSnapshot()
                    }
                }
                return super.shouldOverrideUrlLoading(view, request)
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: android.webkit.WebResourceResponse?
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                if (request?.isForMainFrame != true) return
                val reqUrl = request.url?.toString().orEmpty()
                val status = errorResponse?.statusCode ?: 0
                if (status <= 0) return
                if (status == 407 || ((status == 502 || status == 504) && (
                        TunFakeIpCompat.state.mode != TunFakeIpCompat.Mode.INACTIVE ||
                            ProxyDiagnostics.detectActiveVpnOrProxy(applicationContext).second.isNotBlank()
                        ))
                ) {
                    Log.w(TAG, "Main-frame proxy HTTP $status on $reqUrl — triggering proxy self-heal")
                    TunFakeIpCompat.resetOnProxyError(applicationContext)
                }
                if (status == 404) {
                    Log.w(TAG, "Main-frame 404 on $reqUrl — recovering")
                    runOnUiThread {
                        if (currentMode == ShellMode.SETTINGS) {
                            showSettingsFallback()
                        } else if (isConversationWebGuardActive()) {
                            restoreAllowedConversationPage()
                        } else if (isAntigravityHost(reqUrl)) {
                            WebViewHolder.loadUrl(KeepAliveService.START_URL)
                        }
                    }
                    return
                }
                if (currentMode == ShellMode.CONVERSATION_CARD) webMainFrameHttpStatus = status
                val block = WebBlockClassifier.fromHttpStatus(status, reqUrl)
                if (block != null && currentMode == ShellMode.CONVERSATION_CARD) {
                    Log.w(TAG, "Main-frame HTTP $status on $reqUrl — blocking kind=${block.kind.key}")
                    runOnUiThread {
                        if (currentMode == ShellMode.CONVERSATION_CARD) {
                            reportConversationBlocked(block.kind, "", status)
                        }
                    }
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame != true) return
                val failedUrl = request.url?.toString() ?: view?.url
                val code = error?.errorCode ?: 0
                val desc = error?.description?.toString()
                uiHandler.post { handleMainFrameLoadError(failedUrl, code, desc) }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                Log.w(TAG, "AG_PERF RenderProcessGone didCrash=${detail?.didCrash() ?: false}")
                // Always return true: returning false lets Android kill the whole app process.
                if (view == null) return true
                if (isDestroyed || isFinishing) {
                    // Never rebuild into a dead Activity (leak + invisible WebView).
                    WebViewHolder.recreateHeadless()
                    return true
                }
                return try {
                    val previewEnabled = AppPrefs.isSnapshotPreviewEnabled(this@MainActivity)
                    snapshotSessionActive = previewEnabled
                    if (previewEnabled) {
                        // Snapshot file can be up to 16 MB: read/parse off the UI thread.
                        val appCtx = applicationContext
                        Thread({
                            val local = ChatSnapshotStore.load(appCtx)
                            runOnUiThread {
                                if (isFinishing || isDestroyed || !snapshotSessionActive) return@runOnUiThread
                                local?.let { showSnapshotOverlay(it) }
                                maybeFetchRemoteSnapshot(WebViewHolder.lastOfficialUrl, local)
                            }
                        }, "snapshot-load").apply { isDaemon = true }.start()
                    }
                    val rebuilt = WebViewHolder.recreateAfterRenderProcessGone(
                        this@MainActivity,
                        webEngineHost(),
                        WebViewHolder.lastOfficialUrl
                    )
                    rebuilt.webViewClient = createMainWebViewClient()
                    rebuilt.webChromeClient = createWebChromeClient()
                    isDesktopUa = AppPrefs.get(this@MainActivity).getBoolean(AppPrefs.KEY_DESKTOP_UA, false)
                    applyUserAgent(rebuilt)
                    (rebuilt as? HeadlessWebView)?.setRenderingAllowed(allowWebViewRendering)
                    true
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to recreate WebView after renderer exit", e)
                    WebViewHolder.recreateHeadless()
                    true
                }
            }
        }
    }

    private fun headerValue(headers: Map<String, String>, name: String): String {
        for ((key, value) in headers) {
            if (key.equals(name, ignoreCase = true)) return value
        }
        return ""
    }

    private fun shouldBlockMediaOrFont(request: WebResourceRequest): Boolean {
        val url = request.url ?: return false
        val scheme = url.scheme?.lowercase(Locale.US).orEmpty()
        if (scheme != "http" && scheme != "https") return false
        val host = url.host?.lowercase(Locale.US).orEmpty()
        val path = url.path?.lowercase(Locale.US).orEmpty()
        val query = url.query?.lowercase(Locale.US).orEmpty()
        if (host == "fonts.googleapis.com" || host == "fonts.gstatic.com" || host.endsWith(".fonts.gstatic.com")) {
            return true
        }
        if (path.contains("/videoplayback") || query.contains("mime=video") || query.contains("mime=audio")) {
            return true
        }
        val lastSegment = path.substringAfterLast('/')
        val ext = if (lastSegment.contains('.')) lastSegment.substringAfterLast('.') else ""
        if (ext.isNotEmpty() && ext in BLOCKED_MEDIA_FONT_EXTENSIONS) return true
        if (request.isForMainFrame) return false
        val headers = try {
            request.requestHeaders
        } catch (_: Exception) {
            emptyMap<String, String>()
        }
        val dest = headerValue(headers, "Sec-Fetch-Dest").lowercase(Locale.US)
        if (dest in BLOCKED_FETCH_DESTS) return true
        val accept = headerValue(headers, "Accept").lowercase(Locale.US)
        if (accept.startsWith("image/") || accept.startsWith("video/") || accept.startsWith("audio/") ||
            accept.startsWith("font/") || accept.contains("application/font") ||
            accept.contains("application/vnd.ms-fontobject") || accept.contains("application/x-font")
        ) {
            return true
        }
        return false
    }

    private fun blockedMediaFontResponse(): WebResourceResponse {
        val headers = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Cache-Control" to "public, max-age=86400"
        )
        return WebResourceResponse(
            "text/plain",
            "utf-8",
            204,
            "No Content",
            headers,
            ByteArrayInputStream(ByteArray(0))
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebChromeClient(): WebChromeClient {
        return object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                val msg = consoleMessage?.message().orEmpty()
                if (msg.startsWith("[AG-WebRTC-HOST] ")) {
                    TunFakeIpCompat.registerExtraIceHostAsync(applicationContext, msg.removePrefix("[AG-WebRTC-HOST] ").trim())
                    return super.onConsoleMessage(consoleMessage)
                }
                // Our own TUN rewrite diagnostic logs may legitimately contain hostnames such as
                // rt.turns.goog. They are informational only and must never be treated as errors.
                if (msg.startsWith("[AG-WebRTC-TUN]")) {
                    return super.onConsoleMessage(consoleMessage)
                }
                val lowerMsg = msg.lowercase()
                // Expected WebRTC -> WebChannel fallback transitions are informational; treating them
                // as failures caused a proxy/tunnel reload loop that killed the WebChannel session.
                if (lowerMsg.contains("fell back to the webchannel") ||
                    lowerMsg.contains("falling back to webchannel") ||
                    lowerMsg.contains("webrtc transport fell back") ||
                    lowerMsg.contains("liveness probe timed out")
                ) {
                    Log.i(TAG, "Ignoring expected WebRTC->WebChannel fallback log: ${msg.take(160)}")
                    return super.onConsoleMessage(consoleMessage)
                }
                if (msg.contains("stun.l.google.com", ignoreCase = true) ||
                    msg.contains("rt.turns.goog", ignoreCase = true) ||
                    msg.contains("tunnel session closed", ignoreCase = true) ||
                    msg.contains("instance is unreachable", ignoreCase = true) ||
                    msg.contains("errorcode: -105", ignoreCase = true) ||
                    (msg.contains("streamAgentStateUpdates", ignoreCase = true) && (
                        lowerMsg.contains("http status code: 0") ||
                        lowerMsg.contains("failed to fetch") ||
                        lowerMsg.contains("err_name_not_resolved") ||
                        lowerMsg.contains("err_connection") ||
                        lowerMsg.contains("network error")
                    ))
                ) {
                    handleWebRtcOrTunnelError(msg.take(180))
                }
                return super.onConsoleMessage(consoleMessage)
            }

            override fun onShowCustomView(view: View?, callback: WebChromeClient.CustomViewCallback?) {
                // Headless engine: refuse fullscreen media surfaces immediately.
                try {
                    callback?.onCustomViewHidden()
                } catch (_: Exception) {
                }
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                if (resultMsg == null) return false
                if (isConversationWebGuardActive()) {
                    Log.w(TAG, "Blocked off-conversation create window")
                    return false
                }
                return openOAuthPopup(resultMsg)
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: WebChromeClient.FileChooserParams?
            ): Boolean {
                if (filePathCallback == null) return false
                pendingFileCallback?.onReceiveValue(null)
                pendingFileCallback = filePathCallback

                val accepts = fileChooserParams?.acceptTypes
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() && it != "*/*" }
                    .orEmpty()
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = when {
                        accepts.isEmpty() -> "*/*"
                        accepts.size == 1 -> accepts[0]
                        else -> "*/*"
                    }
                    if (accepts.size > 1) {
                        putExtra(Intent.EXTRA_MIME_TYPES, accepts.toTypedArray())
                    }
                    putExtra(
                        Intent.EXTRA_ALLOW_MULTIPLE,
                        fileChooserParams?.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
                    )
                }
                return try {
                    fileChooserLauncher.launch(
                        Intent.createChooser(intent, getString(R.string.file_chooser_title))
                    )
                    true
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to launch file chooser", e)
                    pendingFileCallback = null
                    filePathCallback.onReceiveValue(null)
                    false
                }
            }
        }
    }

    // ---- Asset injection ----------------------------------------------------

    private fun injectAssets(view: WebView?) {
        if (view == null) return
        injectPatchCss(view)
        evaluateAssetJs(view, "keepalive_inject.js")
        evaluateAssetJs(view, "instances_tap.js")
        evaluateAssetJs(view, "snapshot_extract.js")
        evaluateAssetJs(view, "shell_ui.js")
        evaluateAssetJs(view, "web_dialog_bridge.js")
        view.postDelayed({
            if (WebViewHolder.get() === view && QrPayloadParser.isOfficialUrl(view.url)) {
                evaluateAssetJs(view, "context_usage.js")
            }
        }, CONTEXT_USAGE_INJECT_DELAY_MS)
    }

    private fun injectPatchCss(view: WebView?) {
        if (view == null) return
        try {
            val css = loadAssetCached("mobile_patch.css")
            val quotedCss = JSONObject.quote(css)
            val js = "(function(){try{" +
                "var id='$PATCH_STYLE_ID';" +
                "var s=document.getElementById(id);" +
                "if(!s){s=document.createElement('style');s.id=id;(document.head||document.documentElement).appendChild(s);}" +
                "s.textContent=$quotedCss;" +
                "}catch(e){}})();"
            view.evaluateJavascript(js, null)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to inject mobile_patch.css", e)
        }
    }

    private fun loadAssetCached(assetName: String): String {
        synchronized(assetCache) {
            assetCache[assetName]?.let { return it }
        }
        val content = assets.open(assetName).bufferedReader().use { it.readText() }
        synchronized(assetCache) { assetCache[assetName] = content }
        return content
    }

    private fun evaluateAssetJs(view: WebView, assetName: String) {
        try {
            val js = loadAssetCached(assetName)
            view.evaluateJavascript(js, null)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to inject $assetName", e)
        }
    }

    private fun currentJsMode(): String = when (currentMode) {
        ShellMode.CONVERSATION_CARD -> firstCardMode
        ShellMode.SETTINGS -> "settings"
        ShellMode.AUTOMATIONS -> "automations"
        ShellMode.PLUGINS -> "plugins"
        else -> "plain"
    }

    private fun evaluateShellMode(mode: String) {
        WebViewHolder.currentModeForFrames = mode
        WebViewHolder.postToAllFrames(JSONObject().put("cmd", "setMode").put("mode", mode))
        val wv = WebViewHolder.get() ?: return
        try {
            val quoted = JSONObject.quote(mode)
            val js = "(function(){try{if(window.__agShellSetMode){window.__agShellSetMode($quoted);}}catch(e){}})();"
            wv.evaluateJavascript(js, null)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to evaluate shell mode", e)
        }
    }

    private fun syncUserToJs() {
        if (firstName.isBlank()) return
        WebViewHolder.currentFirstNameForFrames = firstName
        WebViewHolder.postToAllFrames(JSONObject().put("cmd", "setUser").put("name", firstName))
        val wv = WebViewHolder.get() ?: return
        try {
            val payload = JSONObject().put("name", firstName).toString()
            val js = "(function(){try{if(window.__agShellSetUser){window.__agShellSetUser($payload);}}catch(e){}})();"
            wv.evaluateJavascript(js, null)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to sync user to JS", e)
        }
    }

    private fun deriveNewChatUrl(url: String?): String {
        if (url.isNullOrBlank() || !QrPayloadParser.isOfficialUrl(url)) return KeepAliveService.START_URL
        if (Regex("/(?:remote/)?r(?:/|$)", RegexOption.IGNORE_CASE).containsMatchIn(url)) return KeepAliveService.START_URL
        return try {
            val uri = Uri.parse(url)
            val path = uri.path.orEmpty()
                .replace(Regex("/c/[^/]+"), "")
                .replace(Regex("/(?:sidecars|customizations|plugins|automations|settings)(?:/.*)?$", RegexOption.IGNORE_CASE), "")
            val keptQuery = uri.encodedQuery
                ?.split("&")
                ?.filter { part ->
                    val key = part.substringBefore("=").lowercase()
                    val valPart = part.substringAfter("=", "")
                    if (key in CONVERSATION_QUERY_KEYS) return@filter false
                    if (key == "p" && (valPart.startsWith("c/", true) || valPart.startsWith("c%2f", true))) return@filter false
                    true
                }
                ?.joinToString("&")
                .orEmpty()
            val builder = Uri.Builder()
                .scheme(uri.scheme)
                .authority(uri.authority)
                .encodedPath(path.ifEmpty { "/" })
            if (keptQuery.isNotEmpty()) builder.encodedQuery(keptQuery)
            builder.build().toString().ifBlank { KeepAliveService.START_URL }
        } catch (e: Exception) {
            KeepAliveService.START_URL
        }
    }

    // ---- Google OAuth multi-window popup ------------------------------------

    @SuppressLint("SetJavaScriptEnabled")
    private fun openOAuthPopup(resultMsg: Message): Boolean {
        val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
        closeOAuthPopup(refreshMain = false)
        dismissSnapshot()

        val overlay = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.WHITE)
            setPadding(insetLeft, insetTop, insetRight, maxOf(insetBarsBottom, imeBottom))
        }
        val child = WebView(this)
        child.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        child.setBackgroundColor(Color.WHITE)
        child.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            userAgentString = currentUserAgent()
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(child, true)
        }
        child.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                CookieManager.getInstance().flush()
                val currentUrl = url ?: view?.url
                if (isAntigravityHost(currentUrl)) {
                    postCloseOAuthPopup()
                }
            }
            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                postCloseOAuthPopup()
                return true
            }
        }
        child.webChromeClient = object : WebChromeClient() {
            override fun onCloseWindow(window: WebView?) {
                postCloseOAuthPopup()
            }
        }

        val closeButton = TextView(this).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
            background = roundedDrawable(0xCC222222.toInt(), dp(20).toFloat())
            contentDescription = getString(R.string.guide_dismiss)
            layoutParams = FrameLayout.LayoutParams(dp(40), dp(40), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(12)
                marginEnd = dp(12)
            }
            setOnClickListener { closeOAuthPopup(refreshMain = true) }
        }

        overlay.addView(child)
        overlay.addView(closeButton)
        overlayContainer.addView(overlay)
        oauthOverlay = overlay
        oauthWebView = child
        updateSystemBarIcons()

        transport.webView = child
        resultMsg.sendToTarget()
        return true
    }

    private fun postCloseOAuthPopup() {
        rootContainer.post { closeOAuthPopup(refreshMain = true) }
    }

    private fun closeOAuthPopup(refreshMain: Boolean) {
        val overlay = oauthOverlay
        val child = oauthWebView
        if (overlay == null && child == null) return
        oauthOverlay = null
        oauthWebView = null
        if (overlay != null) {
            (overlay.parent as? ViewGroup)?.removeView(overlay)
            overlay.removeAllViews()
        }
        if (child != null) {
            try {
                child.stopLoading()
                child.destroy()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to destroy OAuth popup WebView", e)
            }
        }
        updateSystemBarIcons()
        if (refreshMain) {
            CookieManager.getInstance().flush()
            WebViewHolder.reloadOrLoad(KeepAliveService.START_URL)
        }
    }

    private fun isAntigravityHost(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val host = try {
            Uri.parse(url).host?.lowercase()
        } catch (e: Exception) {
            null
        } ?: return false
        return host == "antigravity.google.com" ||
            host.endsWith(".antigravity.google.com") ||
            host == "antigravity.google" ||
            host.endsWith(".antigravity.google")
    }

    private fun isConversationWebGuardActive(): Boolean =
        ::conversationOverlay.isInitialized &&
            currentMode == ShellMode.CONVERSATION_CARD &&
            conversationOverlay.isWebMessageMode() &&
            conversationOverlay.visibility == View.VISIBLE

    private fun extractConversationIdFromUrl(url: String?): String {
        if (url.isNullOrBlank()) return ""
        return try {
            val parsed = Uri.parse(url)
            Regex("/c/([A-Za-z0-9_~-]{6,})", RegexOption.IGNORE_CASE)
                .find(parsed.path.orEmpty())?.groupValues?.getOrNull(1)
                ?: Regex(
                    "(?:/c/|[?&]p=c/|[?&](?:conversationId|cascadeId|conversation_id|cascade_id)=)([A-Za-z0-9_~-]{6,})",
                    RegexOption.IGNORE_CASE
                ).find(Uri.decode(url))?.groupValues?.getOrNull(1)
                ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun conversationIdsMatch(a: String?, b: String?): Boolean {
        val na = a?.trim().orEmpty()
        val nb = b?.trim().orEmpty()
        if (na.isBlank() || nb.isBlank()) return false
        if (na.equals(nb, ignoreCase = true)) return true
        if (na.substringAfterLast('~').equals(nb.substringAfterLast('~'), ignoreCase = true)) return true
        return na.endsWith(nb, ignoreCase = true) || nb.endsWith(na, ignoreCase = true)
    }

    private fun currentConversationTargetId(): String {
        if (pendingTargetConversationId.trim().isNotBlank()) return pendingTargetConversationId.trim()
        if (::conversationOverlay.isInitialized) {
            val cid = conversationOverlay.currentConversationId().trim()
            if (cid.isNotBlank()) return cid
        }
        return extractConversationIdFromUrl(WebViewHolder.currentUrl())
    }

    private fun isAllowedConversationWebUrl(url: String?): Boolean {
        if (url.isNullOrBlank() || !isAntigravityHost(url)) return false
        val path = try {
            Uri.parse(url).path.orEmpty()
        } catch (_: Exception) {
            ""
        }
        if (Regex(
                "/(?:settings|sidecars|automations|customizations|plugins|signin|oauth|accounts|login|logout|upgrade)(?:/|$)",
                RegexOption.IGNORE_CASE
            ).containsMatchIn(path)
        ) return false
        val cid = extractConversationIdFromUrl(url)
        val target = currentConversationTargetId()
        val grace = SystemClock.uptimeMillis() < conversationTransitionUntil
        return if (firstCardMode == "conversation") {
            if (cid.isNotBlank()) target.isBlank() || conversationIdsMatch(cid, target) else grace
        } else {
            if (cid.isNotBlank()) grace else true
        }
    }

    private fun restoreAllowedConversationPage() {
        if (!isConversationWebGuardActive()) return
        val phase = webLoadingMachine.phase
        if (phase == WebLoadingPhase.BLOCKED || phase == WebLoadingPhase.SIGNED_OUT) return
        val current = WebViewHolder.currentUrl()
        val candidates = listOf(
            lastAllowedConversationUrl,
            pendingOpenConversationUrl.orEmpty(),
            WebViewHolder.lastOfficialUrl
        )
        val target = candidates.map { it.trim() }
            .firstOrNull { it.isNotBlank() && it != current && isAllowedConversationWebUrl(it) }
            ?: return
        // Loop guard: if the allowed URL keeps redirecting to a rejected URL (e.g. expired
        // session -> other /c/ or /r/), stop after 3 restores per target in 30 s and surface
        // a recoverable error instead of reloading forever.
        val now = SystemClock.uptimeMillis()
        if (target != restoreGuardTarget || now - restoreGuardWindowStart > 30_000L) {
            restoreGuardTarget = target
            restoreGuardWindowStart = now
            restoreGuardCount = 0
        }
        if (++restoreGuardCount > 3) {
            Log.w(TAG, "Restore loop detected for $target; giving up")
            if (currentMode == ShellMode.CONVERSATION_CARD && ::conversationOverlay.isInitialized) {
                conversationOverlay.renderLoadingMaskPhase(
                    WebLoadingPhase.ERROR_RECOVERABLE,
                    "会话页面反复跳转，可能登录已过期或会话不可用",
                    true
                )
            }
            return
        }
        try { WebViewHolder.get()?.stopLoading() } catch (_: Exception) {}
        Log.w(TAG, "Restoring allowed conversation page: $target")
        WebViewHolder.loadUrl(target)
    }

    private var restoreGuardTarget = ""
    private var restoreGuardWindowStart = 0L
    private var restoreGuardCount = 0

    // ---- Official QR pairing -------------------------------------------------

    private fun launchQrScan() {
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
            Toast.makeText(this, R.string.qr_scan_no_camera, Toast.LENGTH_SHORT).show()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startQrScan()
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startQrScan() {
        try {
            scanLauncher.launch(
                QrScannerActivity.createIntent(
                    context = this,
                    title = "Scan to connect",
                    prompt = getString(R.string.qr_scan_prompt)
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch QR scanner", e)
            Toast.makeText(this, R.string.qr_scan_failed, Toast.LENGTH_SHORT).show()
        }
    }

    // ---- Remote terminal with biometric/device-credential gate --------------

    private fun startPairQrScan() {
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
            Toast.makeText(this, R.string.qr_scan_no_camera, Toast.LENGTH_SHORT).show()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            launchPairScanner()
        } else {
            pairCameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun launchPairScanner() {
        try {
            pairScanLauncher.launch(
                QrScannerActivity.createIntent(
                    context = this,
                    title = "Pair PC Bridge",
                    prompt = getString(R.string.bridge_pair_prompt)
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch bridge pair QR scanner", e)
            Toast.makeText(this, R.string.qr_scan_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun handlePairQrPayload(raw: String) {
        val parsed = BridgePairParser.parse(raw)
        val url = parsed.url
        val code = parsed.pairCode
        if (url.isNullOrBlank() || code.isNullOrBlank()) {
            val detail = parsed.error.orEmpty()
            val message = if (detail.isBlank()) {
                getString(R.string.bridge_pair_invalid)
            } else {
                getString(R.string.bridge_pair_invalid) + "（" + detail + "）"
            }
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(this, "Checking computer info…", Toast.LENGTH_SHORT).show()
        BridgeTrustManager.probeComputerInfo(url, pairCode = code, reason = "qr") { probed ->
            if (isFinishing || isDestroyed) return@probeComputerInfo
            val cand = probed ?: TrustCandidate(url = url, pairCode = code, reason = "qr")
            showTrustPrompt(cand)
        }
    }

    private fun showTrustPrompt(candidate: TrustCandidate) {
        if (isFinishing || isDestroyed) return
        trustDialog?.let { if (it.isShowing) return }
        trustDialog = BridgeTrustDialogs.showTrustComputerDialog(
            context = this,
            palette = ShellPalette.of(currentDark),
            candidate = candidate,
            onScanQr = { launchQrScan() }
        ) {
            trustDialog = null
            BridgeClient.clearContextCache()
            refreshConnectionState()
            if (::profileView.isInitialized) profileView.refreshAccountList()
            updateConversationsConnectionBanner()
        }.also { dlg ->
            dlg.setOnDismissListener { if (trustDialog === dlg) trustDialog = null }
        }
    }

    private fun pairBridgeWithCode(baseUrl: String, pairCode: String) {
        val app = applicationContext
        val allowPrivate = AppPrefs.isAllowPrivateHttp(this)
        Thread({
            try {
                val res = BridgeClient.exchangePairCode(
                    baseUrl,
                    pairCode,
                    AppPrefs.deviceId(app),
                    Build.MODEL.orEmpty(),
                    allowPrivate
                )
                val token = res.optString("token", "").trim()
                if (token.isEmpty()) throw BridgeException("invalid_response", "missing token")
                val normalized = BridgeClient.normalizeBaseUrl(baseUrl, allowPrivate)
                AppPrefs.get(app).edit()
                    .putString(AppPrefs.KEY_BRIDGE_URL, normalized)
                    .putBoolean(AppPrefs.KEY_ALLOW_PRIVATE_HTTP, allowPrivate)
                    .apply()
                AppPrefs.saveBridgeToken(app, token)
                BridgeClient.clearContextCache()
                val healthOk = try {
                    BridgeClient.checkHealth(app).optBoolean("ok", false)
                } catch (e: Exception) {
                    false
                }
                Log.i(TAG, "Bridge paired; health=$healthOk server=${res.optString("server_version")}")
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    Toast.makeText(this, R.string.bridge_pair_success, Toast.LENGTH_LONG).show()
                    FcmConfig.requestToken(this) { fcm ->
                        if (!fcm.isNullOrBlank()) FcmConfig.syncTokenIfBridgeConfigured(this, fcm)
                    }
                }
            } catch (e: Exception) {
                val detail = when (e) {
                    is BridgeException -> e.message?.takeIf { it.isNotBlank() } ?: e.code
                    else -> e.message ?: e.javaClass.simpleName
                }
                Log.w(TAG, "Bridge pair failed: $detail")
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(
                            this,
                            getString(R.string.bridge_pair_failed, detail),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }, "bridge-pair").start()
    }

    private var biometricPrompt: BiometricPrompt? = null

    private fun openTerminalWithAuth() {
        val authenticators = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
        } else {
            BiometricManager.Authenticators.BIOMETRIC_STRONG
        }
        val manager = BiometricManager.from(this)
        if (manager.canAuthenticate(authenticators) != BiometricManager.BIOMETRIC_SUCCESS) {
            Toast.makeText(this, R.string.terminal_auth_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        val prompt = BiometricPrompt(
            this,
            ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(
                    result: BiometricPrompt.AuthenticationResult
                ) {
                    super.onAuthenticationSucceeded(result)
                    TerminalGate.grant()
                    try {
                        startActivity(Intent(this@MainActivity, TerminalActivity::class.java))
                    } catch (e: Exception) {
                        TerminalGate.revoke()
                        Log.e(TAG, "Failed to start TerminalActivity", e)
                        Toast.makeText(
                            this@MainActivity,
                            R.string.terminal_offline,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    super.onAuthenticationError(errorCode, errString)
                    if (errorCode != BiometricPrompt.ERROR_NEGATIVE_BUTTON &&
                        errorCode != BiometricPrompt.ERROR_USER_CANCELED &&
                        errorCode != BiometricPrompt.ERROR_CANCELED
                    ) {
                        Toast.makeText(
                            this@MainActivity,
                            R.string.terminal_auth_failed,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        )
        biometricPrompt = prompt
        val infoBuilder = BiometricPrompt.PromptInfo.Builder()
            .setTitle(getString(R.string.terminal_auth_title))
            .setSubtitle(getString(R.string.terminal_auth_subtitle))
            .setAllowedAuthenticators(authenticators)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            infoBuilder.setNegativeButtonText(getString(R.string.terminal_auth_cancel))
        }
        try {
            prompt.authenticate(infoBuilder.build())
        } catch (e: Exception) {
            Log.e(TAG, "Biometric prompt failed to start", e)
            Toast.makeText(this, R.string.terminal_auth_failed, Toast.LENGTH_SHORT).show()
        }
    }

    // ---- Floating capsule ---------------------------------------------------

    // ---- Native shell navigation & cards -----------------------------------

    private val mainTabOrder = listOf(
        ShellTab.CONVERSATIONS,
        ShellTab.AUTOMATIONS,
        ShellTab.PLUGINS,
        ShellTab.MEOW
    )

    private fun mainTabIndex(tab: ShellTab): Int = mainTabOrder.indexOf(tab).coerceAtLeast(0)

    private fun swipeToAdjacentTab(delta: Int) {
        if (subpageStack.isNotEmpty()) return
        if (currentMode == ShellMode.CONVERSATION_CARD || currentMode == ShellMode.SETTINGS) return
        val idx = mainTabIndex(currentTab)
        val nextIdx = idx + delta
        if (nextIdx !in mainTabOrder.indices) return
        selectTab(mainTabOrder[nextIdx])
    }

    private fun updateTabSwipeEnabled() {
        if (!::tabSwipeHost.isInitialized) return
        val busy = ::baseLayer.isInitialized && baseLayer.isTransitionBusy()
        tabSwipeHost.swipeEnabled = !busy && subpageStack.isEmpty() && (
            currentMode == ShellMode.CONVERSATIONS ||
                currentMode == ShellMode.AUTOMATIONS ||
                currentMode == ShellMode.PLUGINS ||
                currentMode == ShellMode.MEOW
            )
        if (::baseLayer.isInitialized) {
            baseLayer.setGestureEnabled(
                currentMode == ShellMode.CONVERSATIONS && subpageStack.isEmpty() && !busy
            )
        }
    }

    private fun animateTabSlideIn(targetView: View, direction: Int) {
        if (direction == 0) return
        val width = rootContainer.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val offset = width * 0.24f * direction
        targetView.animate().cancel()
        targetView.translationX = offset
        targetView.alpha = 0.72f
        targetView.animate()
            .translationX(0f)
            .alpha(1f)
            .setDuration(210L)
            .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f))
            .start()
    }

    private fun selectTab(tab: ShellTab) {
        if (tab == ShellTab.TERMINAL) {
            openTerminalWithAuth()
            return
        }
        val prevTab = currentTab
        val prevMode = currentMode
        val fromMainTab = prevMode == ShellMode.CONVERSATIONS ||
            prevMode == ShellMode.AUTOMATIONS ||
            prevMode == ShellMode.PLUGINS ||
            prevMode == ShellMode.MEOW
        val dir = if (fromMainTab && prevTab != tab) {
            if (mainTabIndex(tab) > mainTabIndex(prevTab)) +1 else -1
        } else 0
        when (tab) {
            ShellTab.CONVERSATIONS -> {
                showConversationsScreen(animateCardOut = false)
                if (dir != 0) animateTabSlideIn(conversationsView, dir)
            }
            ShellTab.AUTOMATIONS -> {
                showWebTab(ShellMode.AUTOMATIONS)
                if (dir != 0) animateTabSlideIn(webCardHost, dir)
            }
            ShellTab.PLUGINS -> {
                showWebTab(ShellMode.PLUGINS)
                if (dir != 0) animateTabSlideIn(webCardHost, dir)
            }
            ShellTab.MEOW -> {
                showMeowScreen()
                if (dir != 0) animateTabSlideIn(meowView, dir)
            }
            ShellTab.PROFILE -> {
                showProfileScreen()
                if (dir != 0 && !baseLayer.isTransitionBusy() && currentMode == ShellMode.PROFILE) {
                    animateTabSlideIn(profileView, dir)
                }
            }
            ShellTab.TERMINAL -> Unit
        }
    }

    private fun showConversationsScreen(animateCardOut: Boolean = false) {
        captureCurrentWebPageSnapshot()
        leaveNativeConversation()
        hidePreloadedTabs()
        hideNativeAutomations()
        if (subpageStack.isNotEmpty()) {
            subpageStack.clear()
            subpageHost.removeAllViews()
            subpageHost.visibility = View.GONE
        }
        currentMode = ShellMode.CONVERSATIONS
        currentTab = ShellTab.CONVERSATIONS
        fromSettings = false
        pendingSettingsCard = false
        settingsSheetConfirmedVisible = false
        settingsFallbackRunnable?.let { uiHandler.removeCallbacks(it) }
        settingsFallbackRunnable = null
        navBar.selectedTab = ShellTab.CONVERSATIONS
        baseLayer.visibility = View.VISIBLE
        conversationsView.visibility = View.VISIBLE
        profileView.visibility = View.INVISIBLE
        if (::meowView.isInitialized) {
            meowView.visibility = View.GONE
            meowView.setPageActive(false)
        }
        showNavBarAnimated()
        baseLayer.onShowConversationsStatic()
        cardBackButton.visibility = View.GONE
        webCardHost.swipeEnabled = false
        if (webCardHost.visibility == View.VISIBLE && animateCardOut) {
            webCardHost.animate().cancel()
            val width = webCardHost.width.coerceAtLeast(1).toFloat()
            webCardHost.animate()
                .withLayer()
                .translationX(width)
                .alpha(0f)
                .setDuration(200L)
                .withEndAction { handleCardClosedBySwipe() }
                .start()
            return
        }
        webCardHost.animate().cancel()
        webCardHost.translationX = 0f
        webCardHost.translationY = 0f
        webCardHost.alpha = 1f
        webCardHost.visibility = View.GONE
        updateWebInsets()
        updateTabSwipeEnabled()
        evaluateShellMode("plain")
    }

    private fun showProfileScreen() {
        if (!::baseLayer.isInitialized || baseLayer.isTransitionBusy()) return
        if (::profileView.isInitialized) profileView.ensureHighResAvatar()
        if (currentMode == ShellMode.CONVERSATIONS && baseLayer.startClickEnterProfile()) {
            return
        }
        baseLayer.visibility = View.VISIBLE
        baseLayer.onShowProfileStatic()
        commitProfileModeAfterTransition()
    }

    private fun commitProfileModeAfterTransition() {
        captureCurrentWebPageSnapshot()
        leaveNativeConversation()
        hidePreloadedTabs()
        hideNativeAutomations()
        if (subpageStack.isNotEmpty()) {
            subpageStack.clear()
            subpageHost.removeAllViews()
            subpageHost.visibility = View.GONE
        }
        val sourceTab = if (currentMode == ShellMode.PROFILE) lastTabBeforeProfile else currentTab
        if (sourceTab != ShellTab.PROFILE && sourceTab != ShellTab.TERMINAL) {
            lastTabBeforeProfile = sourceTab
        }
        if (lastTabBeforeProfile == ShellTab.PROFILE) lastTabBeforeProfile = ShellTab.CONVERSATIONS
        currentMode = ShellMode.PROFILE
        if (::conversationsPullAura.isInitialized) conversationsPullAura.setPull(0f, 0f)
        currentTab = ShellTab.PROFILE
        fromSettings = false
        pendingSettingsCard = false
        settingsSheetConfirmedVisible = false
        settingsFallbackRunnable?.let { uiHandler.removeCallbacks(it) }
        settingsFallbackRunnable = null
        navBar.selectedTab = lastTabBeforeProfile
        baseLayer.visibility = View.VISIBLE
        profileView.visibility = View.VISIBLE
        conversationsView.visibility = View.GONE
        if (::meowView.isInitialized) {
            meowView.visibility = View.GONE
            meowView.setPageActive(false)
        }
        navBar.visibility = View.GONE
        navBar.alpha = 1f
        navBar.setInteractionEnabled(true)
        if (::sharedBottomFog.isInitialized) {
            sharedBottomFog.visibility = View.GONE
            sharedBottomFog.alpha = 1f
        }
        cardBackButton.visibility = View.GONE
        if (::chatTopBar.isInitialized) chatTopBar.visibility = View.GONE
        webCardHost.animate().cancel()
        webCardHost.translationX = 0f
        webCardHost.translationY = 0f
        webCardHost.alpha = 1f
        webCardHost.visibility = View.GONE
        webCardHost.swipeEnabled = false
        updateWebInsets()
        updateTabSwipeEnabled()
        evaluateShellMode("plain")
    }

    private fun showMeowScreen() {
        captureCurrentWebPageSnapshot()
        leaveNativeConversation()
        hidePreloadedTabs()
        hideNativeAutomations()
        if (subpageStack.isNotEmpty()) {
            subpageStack.clear()
            subpageHost.removeAllViews()
            subpageHost.visibility = View.GONE
        }
        currentMode = ShellMode.MEOW
        if (::conversationsPullAura.isInitialized) conversationsPullAura.setPull(0f, 0f)
        currentTab = ShellTab.MEOW
        fromSettings = false
        pendingSettingsCard = false
        settingsSheetConfirmedVisible = false
        settingsFallbackRunnable?.let { uiHandler.removeCallbacks(it) }
        settingsFallbackRunnable = null
        navBar.selectedTab = ShellTab.MEOW
        baseLayer.visibility = View.VISIBLE
        conversationsView.visibility = View.GONE
        profileView.visibility = View.INVISIBLE
        meowView.visibility = View.VISIBLE
        meowView.setPageActive(true)
        navBar.visibility = View.VISIBLE
        baseLayer.onOtherTabStatic()
        cardBackButton.visibility = View.GONE
        if (::chatTopBar.isInitialized) chatTopBar.visibility = View.GONE
        webCardHost.animate().cancel()
        webCardHost.translationX = 0f
        webCardHost.translationY = 0f
        webCardHost.alpha = 1f
        webCardHost.visibility = View.GONE
        webCardHost.swipeEnabled = false
        updateWebInsets()
        updateTabSwipeEnabled()
        evaluateShellMode("plain")
    }

    private fun openNewChatCard(coldStart: Boolean = false) {
        cancelNewChatFallback()
        captureCurrentWebPageSnapshot()
        hidePreloadedTabs()
        hideNativeAutomations()
        val liveNewChatReady = activeWebCacheKey == "newchat" && webReadyTargetKey == "newchat" &&
            !Regex("/c/[A-Za-z0-9_~-]{6,}", RegexOption.IGNORE_CASE).containsMatchIn(WebViewHolder.currentUrl() + " " + lastShellRoute)
        val wasOther = activeWebCacheKey.isNotBlank() && activeWebCacheKey != "newchat"
        activeWebCacheKey = "newchat"
        pendingTargetConversationId = ""
        val url = deriveNewChatUrl(WebViewHolder.lastOfficialUrl)
        lastAllowedConversationUrl = url
        conversationTransitionUntil = SystemClock.uptimeMillis() + 4500L
        newChatGuardUntil = conversationTransitionUntil
        baseLayer.visibility = View.VISIBLE
        conversationsView.visibility = View.VISIBLE
        profileView.visibility = View.INVISIBLE
        if (::meowView.isInitialized) {
            meowView.visibility = View.GONE
            meowView.setPageActive(false)
        }
        currentMode = ShellMode.CONVERSATION_CARD
        firstCardMode = "newchat"
        if (::conversationsPullAura.isInitialized) conversationsPullAura.setPull(0f, 0f)
        fromSettings = false
        pendingSettingsCard = false
        settingsSheetConfirmedVisible = false
        hideNavBarAnimated()
        cardBackButton.visibility = View.GONE
        if (::chatTopBar.isInitialized) {
            chatTopBar.visibility = View.VISIBLE
            chatTopBar.bringToFront()
        }
        webCardHost.animate().cancel()
        webCardHost.translationX = 0f
        webCardHost.swipeEnabled = true
        if (coldStart) {
            webCardHost.translationY = 0f
            webCardHost.alpha = 1f
            webCardHost.visibility = View.VISIBLE
        } else {
            val slideH = (webCardHost.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels).toFloat()
            webCardHost.translationY = slideH
            webCardHost.alpha = 1f
            webCardHost.visibility = View.VISIBLE
            webCardHost.animate()
                .withLayer()
                .translationY(0f)
                .setDuration(260L)
                .setInterpolator(android.view.animation.DecelerateInterpolator(1.8f))
                .start()
        }
        if (!liveNewChatReady) {
            if (WebViewHolder.isOfficialPage() && WebViewHolder.postToAppFrame(JSONObject().put("cmd", "openNewChat"))) {
                // Instant SPA transition inside the live iframe — zero reconnect/reload!
            } else {
                WebViewHolder.loadUrl(url)
            }
        }
        val fallback = Runnable {
            newChatFallbackRunnable = null
            if (currentMode != ShellMode.CONVERSATION_CARD || firstCardMode != "newchat" || activeWebCacheKey != "newchat") return@Runnable
            val convPattern = Regex("/c/[A-Za-z0-9_~-]{6,}", RegexOption.IGNORE_CASE)
            val stillInConversation = lastShellHasConvView || lastShellMode == "conversation" ||
                convPattern.containsMatchIn(WebViewHolder.currentUrl()) ||
                convPattern.containsMatchIn(lastShellRoute)
            if (!stillInConversation) {
                newChatGuardUntil = 0L
                return@Runnable
            }
            val safeNewChatUrl = deriveNewChatUrl(WebViewHolder.lastOfficialUrl)
            lastAllowedConversationUrl = safeNewChatUrl
            WebViewHolder.loadUrl(safeNewChatUrl)
            newChatGuardUntil = maxOf(newChatGuardUntil, SystemClock.uptimeMillis() + 2000L)
        }
        newChatFallbackRunnable = fallback
        uiHandler.postDelayed(fallback, 850L)
        updateWebInsets()
        updateTabSwipeEnabled()
        evaluateShellMode("newchat")
        syncUserToJs()
        showNativeConversation("newchat", "", skipLoadingMask = true)
        if (coldStart && ::conversationOverlay.isInitialized) {
            conversationOverlay.playColdStartReveal(if (::chatTopBar.isInitialized) chatTopBar else null)
        } else if (::chatTopBar.isInitialized) {
            chatTopBar.alpha = 1f
        }
    }

    private fun updateConversationsPullAura(pullPx: Float, progress: Float) {
        if (!::conversationsPullAura.isInitialized) return
        if (currentMode == ShellMode.CONVERSATIONS && pullPx > 1f && progress > 0.001f) {
            conversationsPullAura.setPull(pullPx, progress)
        } else {
            conversationsPullAura.setPull(0f, 0f)
        }
    }

    private fun openConversationItem(item: ConversationsView.ConversationItem) {
        cancelNewChatFallback()
        newChatGuardUntil = 0L
        if (!isNetworkConnected()) {
            openOfflineConversationSnapshot(item)
            return
        }
        captureCurrentWebPageSnapshot()
        hidePreloadedTabs()
        hideNativeAutomations()
        val targetKey = "chat:${item.id}"
        val shortId = item.id.substringAfterLast('~')
        val liveWebKey = normalizeWebTargetKey("conversation", shortId)
        val alreadyOnTarget = activeWebCacheKey == targetKey &&
            (lastShellRoute.contains(shortId, ignoreCase = true) || WebViewHolder.currentUrl().contains(shortId, ignoreCase = true))
        val skipLoadingMask = alreadyOnTarget && webReadyTargetKey == liveWebKey
        baseLayer.visibility = View.VISIBLE
        conversationsView.visibility = View.VISIBLE
        profileView.visibility = View.INVISIBLE
        if (::meowView.isInitialized) {
            meowView.visibility = View.GONE
            meowView.setPageActive(false)
        }
        currentMode = ShellMode.CONVERSATION_CARD
        firstCardMode = "conversation"
        if (::conversationsPullAura.isInitialized) conversationsPullAura.setPull(0f, 0f)
        fromSettings = false
        pendingSettingsCard = false
        settingsSheetConfirmedVisible = false
        hideNavBarAnimated()
        cardBackButton.visibility = View.GONE
        if (::chatTopBar.isInitialized) {
            chatTopBar.visibility = View.VISIBLE
            chatTopBar.bringToFront()
        }
        webCardHost.animate().cancel()
        val slideW = (webCardHost.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels).toFloat()
        webCardHost.translationX = slideW * 0.42f
        webCardHost.alpha = 0f
        webCardHost.swipeEnabled = true
        pendingTargetConversationId = shortId
        val directConversationUrl = when {
            QrPayloadParser.isOfficialUrl(item.url) -> item.url
            item.id.startsWith("rc~") -> "https://antigravity.google.com/remote/c/${item.id}"
            else -> ""
        }
        if (directConversationUrl.isNotBlank()) {
            lastAllowedConversationUrl = directConversationUrl
            conversationTransitionUntil = SystemClock.uptimeMillis() + 4500L
        }
        pendingOpenConversationUrl = if (alreadyOnTarget) null else directConversationUrl.takeIf { it.isNotBlank() }
        webCardHost.visibility = View.VISIBLE
        webCardHost.animate()
            .withLayer()
            .translationX(0f)
            .alpha(1f)
            .setDuration(220L)
            .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f))
            .start()
        activeWebCacheKey = targetKey
        updateWebInsets()
        updateTabSwipeEnabled()
        evaluateShellMode("conversation")
        syncUserToJs()
        showNativeConversation("conversation", shortId, skipLoadingMask = skipLoadingMask)
        if (alreadyOnTarget) return

        val cmd = JSONObject()
            .put("cmd", "openConversation")
            .put("id", item.id)
            .put("title", item.title)
            .put("url", directConversationUrl.ifBlank { item.url })
        if (WebViewHolder.postToAppFrame(cmd)) {
            return
        }
        if (directConversationUrl.isNotBlank()) {
            WebViewHolder.loadUrl(directConversationUrl)
        } else {
            pendingOpenConversationUrl = null
            Toast.makeText(this, R.string.toast_conversation_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun reconcileAbortToConversations() {
        if (currentMode == ShellMode.PROFILE) {
            currentMode = ShellMode.CONVERSATIONS
            currentTab = ShellTab.CONVERSATIONS
            baseLayer.visibility = View.VISIBLE
            profileView.visibility = View.INVISIBLE
            conversationsView.visibility = View.VISIBLE
            navBar.selectedTab = ShellTab.CONVERSATIONS
            navBar.visibility = View.VISIBLE
            navBar.alpha = 1f
            navBar.translationY = -insetBarsBottom.toFloat()
            navBar.setInteractionEnabled(true)
            updateWebInsets()
        }
        updateTabSwipeEnabled()
    }

    private fun showWebTab(mode: ShellMode) {
        val tab: ShellTab
        val tabName: String
        when (mode) {
            ShellMode.AUTOMATIONS -> {
                tab = ShellTab.AUTOMATIONS
                tabName = "automations"
            }
            ShellMode.PLUGINS -> {
                tab = ShellTab.PLUGINS
                tabName = "plugins"
            }
            else -> return
        }
        if (subpageStack.isNotEmpty()) {
            subpageStack.clear()
            subpageHost.removeAllViews()
            subpageHost.visibility = View.GONE
        }
        currentMode = mode
        if (::conversationsPullAura.isInitialized) conversationsPullAura.setPull(0f, 0f)
        currentTab = tab
        if (::meowView.isInitialized) {
            meowView.visibility = View.GONE
            meowView.setPageActive(false)
        }
        fromSettings = false
        pendingSettingsCard = false
        settingsSheetConfirmedVisible = false
        settingsFallbackRunnable?.let { uiHandler.removeCallbacks(it) }
        settingsFallbackRunnable = null
        navBar.selectedTab = tab
        baseLayer.visibility = View.INVISIBLE
        if (::sharedBottomFog.isInitialized) sharedBottomFog.visibility = View.VISIBLE
        showNavBarAnimated()
        baseLayer.onOtherTabStatic()
        cardBackButton.visibility = View.GONE
        if (::chatTopBar.isInitialized) chatTopBar.visibility = View.GONE
        webCardHost.animate().cancel()
        webCardHost.translationX = 0f
        webCardHost.alpha = 1f
        webCardHost.swipeEnabled = false
        captureCurrentWebPageSnapshot()
        pendingTargetConversationId = ""
        leaveNativeConversation()
        if (mode == ShellMode.PLUGINS) {
            val isMkt = ::nativePluginsView.isInitialized && nativePluginsView.isMarketplaceActive()
            if (isMkt) {
                mountWebViewIn(webContainer, true)
            } else {
                resetWebViewTopMargin()
                mountWebViewIn(headlessEngineHost, false)
            }
        } else {
            resetWebViewTopMargin()
            mountWebViewIn(headlessEngineHost, false)
        }
        val alreadyOnTarget = activeWebCacheKey == tabName && (
            (tabName == "automations" && (lastShellRoute.contains("sidecars", true) || lastShellRoute.contains("automations", true))) ||
                (tabName == "plugins" && (lastShellRoute.contains("customizations", true) || lastShellRoute.contains("plugins", true)))
            )
        val curUrl = WebViewHolder.currentUrl()
        val onPcInstanceRoute = Regex("/(?:remote/)?r(?:/|$)", RegexOption.IGNORE_CASE).containsMatchIn(curUrl)
        if (mode == ShellMode.AUTOMATIONS) {
            hidePreloadedTabs()
            if (::preloadedTabsView.isInitialized) preloadedTabsView.palette = ShellPalette.of(false)
            if (::nativeAutomationsView.isInitialized) {
                nativeAutomationsView.palette = ShellPalette.of(false)
                if (!alreadyOnTarget) {
                    nativeAutomationsView.showLoading()
                }
                nativeAutomationsView.visibility = View.VISIBLE
                nativeAutomationsView.bringToFront()
            }
            hideWebTransitionVeil(0L)
        } else {
            if (::nativeAutomationsView.isInitialized) nativeAutomationsView.visibility = View.GONE
            hidePreloadedTabs()
            if (::nativePluginsView.isInitialized) {
                nativePluginsView.palette = ShellPalette.of(false)
                nativePluginsView.visibility = View.VISIBLE
                nativePluginsView.bringToFront()
                nativePluginsView.onShown()
            }
            hideWebTransitionVeil(0L)
        }
        webCardHost.visibility = View.VISIBLE
        activeWebCacheKey = tabName
        updateWebInsets()
        updateTabSwipeEnabled()
        evaluateShellMode(tabName)
        if (mode == ShellMode.AUTOMATIONS) requestAutomationsHarvest(200L)
        if (alreadyOnTarget) return
        if (!WebViewHolder.isOfficialPage()) {
            pendingWebTabAfterLoad = tabName
            if (mode == ShellMode.AUTOMATIONS) requestAutomationsHarvest(800L)
            WebViewHolder.loadUrl(KeepAliveService.START_URL)
            return
        }
        if (onPcInstanceRoute && tabName == "automations") {
            // Automations lives on the outer All-Computers lobby, not inside /r/<instance> PC iframes.
            pendingWebTabAfterLoad = tabName
            if (mode == ShellMode.AUTOMATIONS) requestAutomationsHarvest(800L)
            WebViewHolder.loadUrl(KeepAliveService.START_URL)
            return
        }
        pendingWebTabAfterLoad = ""
        if (!WebViewHolder.postToAppFrame(JSONObject().put("cmd", "openTab").put("tab", tabName))) {
            val wv = WebViewHolder.get()
            if (wv != null) {
                try {
                    val js = "(function(){try{if(window.__agShellOpenTab)" +
                        "window.__agShellOpenTab(${JSONObject.quote(tabName)});}catch(e){}})();"
                    wv.evaluateJavascript(js, null)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to open shell tab", e)
                }
            }
        }
        if (mode == ShellMode.AUTOMATIONS) requestAutomationsHarvest(500L)
    }

    private var pendingSettingsBackRunnable: Runnable? = null
    private var settingsSheetConfirmedVisible: Boolean = false
    private var pendingWebTabAfterLoad: String = ""

    private fun handleCardBack() {
        captureCurrentWebPageSnapshot()
        if (currentMode == ShellMode.SETTINGS && webCardHost.visibility == View.VISIBLE) {
            animateCloseWebCard()
            return
        }
        val page = subpageStack.removeLastOrNull()
        if (page != null) {
            (page.parent as? ViewGroup)?.removeView(page)
            if (subpageStack.isEmpty()) {
                subpageHost.visibility = View.GONE
                val inCard = currentMode == ShellMode.CONVERSATION_CARD || currentMode == ShellMode.SETTINGS
                val hideNav = inCard || currentMode == ShellMode.PROFILE
                navBar.visibility = if (hideNav) View.GONE else View.VISIBLE
                cardBackButton.visibility = if (inCard) View.VISIBLE else View.GONE
            } else {
                subpageStack.last().visibility = View.VISIBLE
            }
            return
        }
        if (webCardHost.visibility != View.VISIBLE) {
            showConversationsScreen()
            return
        }
        if (currentMode == ShellMode.SETTINGS) {
            val sent = WebViewHolder.postToAppFrame(JSONObject().put("cmd", "settingsBack"))
            if (sent) {
                pendingSettingsBackRunnable?.let { uiHandler.removeCallbacks(it) }
                val r = Runnable {
                    pendingSettingsBackRunnable = null
                    if (currentMode == ShellMode.SETTINGS) animateCloseWebCard()
                }
                pendingSettingsBackRunnable = r
                uiHandler.postDelayed(r, 380L)
                return
            }
        }
        animateCloseWebCard()
    }

    private fun animateCloseWebCard() {
        webCardHost.animate().cancel()
        val width = webCardHost.width.coerceAtLeast(1).toFloat()
        webCardHost.animate()
            .translationX(width)
            .alpha(0f)
            .setDuration(200L)
            .withEndAction { handleCardClosedBySwipe() }
            .start()
    }

    private fun handleCardClosedBySwipe() {
        webCardHost.animate().cancel()
        webCardHost.translationX = 0f
        webCardHost.translationY = 0f
        webCardHost.alpha = 1f
        webCardHost.visibility = View.GONE
        webCardHost.swipeEnabled = false
        leaveNativeConversation()
        settingsFallbackRunnable?.let { uiHandler.removeCallbacks(it) }
        settingsFallbackRunnable = null
        pendingSettingsCard = false
        settingsSheetConfirmedVisible = false
        if (!WebViewHolder.isOfficialPage()) {
            WebViewHolder.loadUrl(WebViewHolder.lastOfficialUrl)
        }
        if (fromSettings) {
            fromSettings = false
            WebViewHolder.postToAllFrames(JSONObject().put("cmd", "closeSettings"))
            if (subpageStack.isNotEmpty()) {
                currentMode = ShellMode.PROFILE
                cardBackButton.visibility = View.GONE
                navBar.visibility = View.GONE
                subpageHost.visibility = View.VISIBLE
                subpageStack.last().visibility = View.VISIBLE
                return
            }
            selectTab(returnTabOnCardClose)
            return
        }
        showConversationsScreen()
    }

    private fun showSettingsFallback() {
        if (currentMode != ShellMode.SETTINGS) return
        pendingSettingsCard = false
        settingsSheetConfirmedVisible = false
        settingsFallbackRunnable?.let { uiHandler.removeCallbacks(it) }
        settingsFallbackRunnable = null
        val view = settingsFallbackView ?: SettingsFallbackView(this).also { settingsFallbackView = it }
        view.onOpenConnection = { openConnectionSubpage() }
        view.onOpenNotifications = { openNotificationsSubpage() }
        view.onRetryOfficial = { openSettingsCard() }
        if (subpageStack.lastOrNull() !== view) {
            pushSubpage(view)
        }
    }

    private fun openSettingsCard() {
        leaveNativeConversation()
        returnTabOnCardClose = currentTab
        val view = settingsRootView ?: SettingsRootView(this).also { sv ->
            sv.onOpenOfficialSection = { section -> openOfficialSettingsSection(section) }
            sv.onOpenConnection = { openConnectionSubpage() }
            sv.onOpenNotifications = { openNotificationsSubpage() }
            sv.onOpenDataStorage = { openDataStorageSubpage() }
            sv.onOpenPhoneAgent = { openPhoneAgentSettingsSubpage() }
            settingsRootView = sv
        }
        if (::conversationOverlay.isInitialized) {
            view.setProjects(conversationOverlay.currentProjectLabels())
        }
        pushSubpage(view)
    }

    private fun openDataStorageSubpage() {
        val view = dataStorageView ?: DataStorageSettingsView(this).also {
            dataStorageView = it
            it.onDomDumpRequested = { requestDomDump() }
        }
        view.refreshAll()
        pushSubpage(view)
    }

    private fun openPhoneAgentSubpage() {
        leaveNativeConversation()
        val bridge = object : PhoneAgentHostBridge {
            override fun listRecentConversations(): List<String> =
                conversationsView.currentItems().take(20).map { it.title }

            override fun openAppTarget(target: String): Boolean {
                when (target.trim().lowercase()) {
                    "conversations" -> {
                        popSubpage()
                        selectTab(ShellTab.CONVERSATIONS)
                    }
                    "automations" -> {
                        popSubpage()
                        selectTab(ShellTab.AUTOMATIONS)
                    }
                    "plugins" -> {
                        popSubpage()
                        selectTab(ShellTab.PLUGINS)
                    }
                    "meow" -> {
                        popSubpage()
                        selectTab(ShellTab.MEOW)
                    }
                    "terminal" -> {
                        popSubpage()
                        openTerminalWithAuth()
                    }
                    else -> return false
                }
                return true
            }
        }
        val view = phoneAgentView ?: PhoneAgentView(this, bridge).also { phoneAgentView = it }
        view.onOpenSettings = { openPhoneAgentSettingsSubpage() }
        view.onCloseAgent = { popSubpage() }
        view.refreshHeaderState()
        pushSubpage(view)
    }

    private fun openPhoneAgentSettingsSubpage() {
        val view = phoneAgentSettingsView ?: PhoneAgentSettingsView(this).also {
            phoneAgentSettingsView = it
        }
        view.onRequestAddFolder = { phoneAgentFolderLauncher.launch(null) }
        view.onConfigChanged = { phoneAgentView?.refreshHeaderState() }
        view.refreshAll()
        pushSubpage(view)
    }

    // ---- Computer switching (official ListInstances via instances_tap.js) ----

    private fun currentInstanceIdFromUrl(): String {
        val url = WebViewHolder.currentUrl().ifBlank { WebViewHolder.lastOfficialUrl }
        return INSTANCE_ROUTE.find(url)?.groupValues?.getOrNull(1).orEmpty()
    }

    private fun applyRemoteInstances(raw: String) {
        val list = try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id").trim()
                if (!INSTANCE_ID.matches(id)) return@mapNotNull null
                // status 1 = online on 2.43.1 (observed); anything else shown as offline.
                ConversationsView.RemoteInstance(id, o.optString("name").trim(), o.optInt("status", -1) == 1)
            }
        } catch (e: Exception) {
            Log.w(TAG, "instances parse failed", e)
            return
        }
        conversationsView.setInstances(list, currentInstanceIdFromUrl())
        if (::nativePluginsView.isInitialized) {
            nativePluginsView.setRemoteInstances(list)
        }
    }

    /**
     * A computer was picked in the list pill. The Remote Agents app (/remote) already lists every
     * computer's conversations, so no navigation is needed: the list filters, and new chats default
     * to that computer (onComputerChosen). /r/<id> is a different app (Remote Control, inside a
     * usercontent iframe), so the WebView only leaves it when it is stuck there.
     */
    private fun switchToInstance(id: String) {
        if (!INSTANCE_ID.matches(id)) return
        conversationsView.setCurrentInstance(id)
        if (REMOTE_CONTROL_URL.containsMatchIn(WebViewHolder.lastKnownMainUrl)) {
            lastAllowedConversationUrl = ""
            pendingOpenConversationUrl = null
            WebViewHolder.loadUrl(KeepAliveService.START_URL)
        }
    }

    // ---- Debug: DOM export ----

    private fun requestDomDump() {
        val wv = WebViewHolder.get()
        if (wv == null || !WebViewHolder.isOfficialPage()) {
            Toast.makeText(this, R.string.dom_dump_failed, Toast.LENGTH_SHORT).show()
            return
        }
        val reason = JSONObject.quote("manual:" + currentMode.name.lowercase())
        wv.evaluateJavascript("(function(){try{return window.__agDomDump?window.__agDomDump($reason):-1;}catch(e){return -1;}})()") { result ->
            if (result == null || result.trim() == "-1" || result.trim() == "null") {
                Toast.makeText(this, R.string.dom_dump_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun saveDomDump(data: String, fromSubFrame: Boolean) {
        val app = applicationContext
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
        val name = "ag-dom-$stamp-${if (fromSubFrame) "app" else "outer"}.json"
        Thread({
            val entry = FileDownloadManager.saveToPublicDownloads(app, name, "application/json", data.toByteArray(Charsets.UTF_8))
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (entry != null) {
                    Toast.makeText(this, getString(R.string.dom_dump_saved, entry.relativePath + entry.displayName), Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this, R.string.dom_dump_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }, "dom-dump-save").start()
    }

    private fun openOfficialSettingsSection(section: String) {
        val detail = SettingsDetailView(
            context = this,
            section = section,
            callbacks = object : SettingsDetailView.Callbacks {
                override fun activeModelName(): String {
                    return if (::chatModelText.isInitialized) chatModelText.text?.toString().orEmpty() else ""
                }
                override fun connectedUrl(): String = WebViewHolder.lastOfficialUrl
                override fun isNotificationGranted(): Boolean = isNotificationPermissionGranted()
                override fun onOpenNotificationSystemSettings() = openAppNotificationSystemSettings()
                override fun onOpenBatterySettings() = openBatteryOptimizationSettings()
                override fun onOpenUpgradePlans() = handleUpgrade()
                override fun onScanQr() {
                    closeAllSubpages()
                    launchQrScan()
                }
                override fun onOpenTerminal() {
                    closeAllSubpages()
                    openTerminalWithAuth()
                }
                override fun onThemeChanged(mode: String) {
                    val dark = mode.equals("Dark", ignoreCase = true)
                    AppPrefs.saveTheme(this@MainActivity, dark, if (dark) 0xFF131314.toInt() else Color.WHITE)
                    applyWebTheme(dark, if (dark) 0xFF131314.toInt() else Color.WHITE)
                }
                override fun onAppearanceChanged(fontSize: String, contrast: String, font: String) {
                    val wv = WebViewHolder.get() ?: return
                    val safeSize = fontSize.replace("'", "")
                    val safeFont = font.replace("'", "")
                    val js = "(function(){try{" +
                        "document.documentElement.style.fontSize='$safeSize';" +
                        "if('$safeFont'!=='System'){document.documentElement.style.setProperty('--ag-font-family','$safeFont');}" +
                        "document.documentElement.setAttribute('data-ag-contrast','$contrast');" +
                        "}catch(e){}})();"
                    wv.evaluateJavascript(js, null)
                }
                override fun onOpenUsagePopup() {
                    showNativeUsagePopup()
                }
                override fun onApplyPcSetting(section: String, label: String, controlType: String, value: String) {
                    WebViewHolder.postToAppFrame(
                        JSONObject()
                            .put("cmd", "applyOfficialSetting")
                            .put("section", section)
                            .put("label", label)
                            .put("controlType", controlType)
                            .put("value", value)
                    )
                }
                override fun onFetchUsageJson(onResult: (String?) -> Unit) {
                    BridgeClient.requestUsage(this@MainActivity) { json ->
                        onResult(json)
                    }
                }
            }
        )
        pushSubpage(detail)
    }

    /** Opens an official PC Antigravity settings section directly inside the live WebView sheet. */
    private fun openLiveWebSettingsSection(sectionName: String) {
        closeAllSubpages()
        currentMode = ShellMode.SETTINGS
        fromSettings = true
        pendingSettingsCard = true
        hideNavBarAnimated()
        if (::chatTopBar.isInitialized) chatTopBar.visibility = View.GONE
        cardBackButton.visibility = View.VISIBLE
        cardBackButton.bringToFront()
        webCardHost.animate().cancel()
        webCardHost.translationX = 0f
        webCardHost.translationY = 0f
        webCardHost.alpha = 1f
        webCardHost.swipeEnabled = true
        webCardHost.visibility = View.VISIBLE
        mountWebViewIn(webContainer, true)
        evaluateShellMode("settings")
        WebViewHolder.postToAppFrame(
            JSONObject()
                .put("cmd", "openSettingsSection")
                .put("section", sectionName)
        )
    }

    private fun openAppNotificationSystemSettings() {
        try {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                }
            } else {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", packageName, null)
                }
            }
            startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to open system notification settings", e)
            requestNotificationPermission()
        }
    }

    private fun clearCacheAndReconnect() {
        WebViewHolder.get()?.clearCache(true)
        BridgeClient.clearContextCache()
        WebViewHolder.reloadOrLoad(KeepAliveService.START_URL)
        Toast.makeText(this, R.string.connection_cache_cleared, Toast.LENGTH_SHORT).show()
    }

    private fun refreshHeaderProfile() {
        if (::conversationsView.isInitialized) {
            val key = if (::profileView.isInitialized) profileView.currentAvatarKey() else ""
            conversationsView.updateProfileAvatar(firstName, profileEmail, headerAvatarBitmap, key, headerAvatarInstant)
        }
    }

    /** Keeps the resolved paid tier when live profile feeds arrive without a plan (tierSource=unknown). */
    private fun resolveProfileJson(rawJson: String?): String {
        val raw = rawJson.orEmpty()
        if (raw.isBlank()) return ShellCache.profileJson(this)
        val incoming = try {
            JSONObject(raw)
        } catch (_: Exception) {
            return ShellCache.profileJson(this)
        }
        if (incoming.optBoolean("signedOut", false)) return raw
        val email = incoming.optString("email", "").trim()
        val active = MultiAccountStore(this).active()
        val fallbackPlan = if (active != null && (email.isEmpty() || active.email.equals(email, ignoreCase = true))) {
            active.plan
        } else {
            ""
        }
        return mergeProfileJson(ShellCache.profileJson(this), raw, fallbackPlan)
    }

    private fun syncProfileMembership(json: String?) {
        val membership = profileMembershipFromJson(json)
        if (::navBar.isInitialized) {
            navBar.setProfileMembership(membership.signedIn, membership.googleMember)
        }
        if (::conversationsView.isInitialized) {
            conversationsView.setProfileMembership(membership.signedIn, membership.googleMember)
            try {
                val obj = JSONObject(json ?: "{}")
                if (obj.optBoolean("signedOut", false)) {
                    profileEmail = ""
                    headerAvatarBitmap = null
                    headerAvatarInstant = true
                } else {
                    val email = obj.optString("email", "").trim()
                    if (email.isNotEmpty()) profileEmail = email
                }
            } catch (_: Exception) {
            }
            refreshHeaderProfile()
        }
    }

    private fun updateFirstNameFromProfile(json: String) {
        if (json.isBlank()) return
        try {
            val obj = JSONObject(json)
            if (obj.optBoolean("signedOut", false)) {
                profileEmail = ""
                headerAvatarBitmap = null
                headerAvatarInstant = true
            } else {
                val email = obj.optString("email", "").trim()
                if (email.isNotEmpty()) profileEmail = email
            }
            val rawName = obj.optString("name", "").trim()
            val next = rawName.substringBefore(' ').trim()
            if (next != firstName) {
                firstName = next
                syncUserToJs()
            }
            if (::conversationOverlay.isInitialized) conversationOverlay.setUserFirstName(firstName)
        } catch (_: Exception) {
        }
        refreshHeaderProfile()
    }

    private fun openDeepLinkCard(url: String) {
        cancelNewChatFallback()
        newChatGuardUntil = 0L
        closeAllSubpages()
        fromSettings = false
        returnTabOnCardClose = ShellTab.CONVERSATIONS
        currentMode = ShellMode.CONVERSATION_CARD
        val isOfficial = isAntigravityHost(url)
        val hasSpecificConversation = isOfficial &&
            Regex("/c/[a-zA-Z0-9_-]{6,}|[?&]p=c(?:/|%2f)[a-zA-Z0-9_-]{6,}", RegexOption.IGNORE_CASE)
                .containsMatchIn(url)
        val convId = Regex("/c/([a-zA-Z0-9_~-]{6,})", RegexOption.IGNORE_CASE)
            .find(url)?.groupValues?.getOrNull(1)
            ?: Regex("[?&](?:conversationId|cascadeId|p=c/)([a-zA-Z0-9_~-]{6,})", RegexOption.IGNORE_CASE)
                .find(url)?.groupValues?.getOrNull(1).orEmpty()
        val targetMode = when {
            !isOfficial -> "plain"
            hasSpecificConversation -> "conversation"
            else -> "newchat"
        }
        firstCardMode = if (targetMode == "conversation") "conversation" else "newchat"
        val deepTargetKey = normalizeWebTargetKey(
            if (firstCardMode == "conversation") "conversation" else "newchat",
            if (firstCardMode == "conversation") convId else ""
        )
        val sameDeepLive = isOfficial && deepTargetKey.isNotBlank() && webReadyTargetKey == deepTargetKey &&
            url.trim() == WebViewHolder.currentUrl().trim()
        activeWebCacheKey = firstCardMode
        pendingTargetConversationId = ""
        baseLayer.visibility = View.VISIBLE
        conversationsView.visibility = View.VISIBLE
        profileView.visibility = View.INVISIBLE
        if (::meowView.isInitialized) {
            meowView.visibility = View.GONE
            meowView.setPageActive(false)
        }
        webCardHost.animate().cancel()
        webCardHost.translationX = 0f
        webCardHost.alpha = 1f
        webCardHost.swipeEnabled = true
        navBar.visibility = View.GONE
        if (::conversationsPullAura.isInitialized) conversationsPullAura.setPull(0f, 0f)
        if (isOfficial) {
            cardBackButton.visibility = View.GONE
            if (::chatTopBar.isInitialized) {
                chatTopBar.visibility = View.VISIBLE
                chatTopBar.bringToFront()
            }
        } else {
            cardBackButton.visibility = View.VISIBLE
            if (::chatTopBar.isInitialized) chatTopBar.visibility = View.GONE
            hideWebTransitionVeil(0L)
        }
        webCardHost.visibility = View.VISIBLE
        updateWebInsets()
        if (isOfficial) {
            lastAllowedConversationUrl = url
            conversationTransitionUntil = SystemClock.uptimeMillis() + 4500L
            showNativeConversation(
                if (firstCardMode == "conversation") "conversation" else "newchat",
                if (firstCardMode == "conversation") convId else "",
                skipLoadingMask = sameDeepLive
            )
        } else {
            mountWebViewIn(webContainer, true)
        }
        if (!sameDeepLive) WebViewHolder.loadUrl(url)
        evaluateShellMode(targetMode)
    }

    private fun openUiPluginPanel(entry: NativePluginsView.UiPluginEntry) {
        if (!::uiPluginPanelView.isInitialized) return
        uiPluginPanelView.setTopContentInset(insetTop)
        uiPluginPanelView.open(entry)
    }

    private fun handleBackPressed() {
        if (::uiPluginPanelView.isInitialized && uiPluginPanelView.close()) return
        if (::webDialogController.isInitialized && webDialogController.dismissIfShowing()) return
        if (::conversationsView.isInitialized && conversationsView.dismissLongPressMenu()) return
        if (::conversationSidePanel.isInitialized && conversationSidePanel.visibility == View.VISIBLE) {
            conversationSidePanel.goBack()
            return
        }
        if (onboardingOverlay != null) {
            val wv = onboardingWebView
            if (wv != null && wv.canGoBack()) {
                wv.goBack()
            } else {
                closeOnboardingOverlay(completed = false, refreshMain = true)
            }
            return
        }
        if (oauthOverlay != null) {
            closeOAuthPopup(refreshMain = false)
            return
        }
        if (snapshotOverlay != null) {
            dismissSnapshot()
            return
        }
        if (::baseLayer.isInitialized && baseLayer.isTransitionBusy()) {
            baseLayer.cancelActiveTransitionToConversations()
            return
        }
        if (currentMode == ShellMode.SETTINGS && webCardHost.visibility == View.VISIBLE) {
            animateCloseWebCard()
            return
        }
        if (subpageStack.isNotEmpty()) {
            popSubpage()
            return
        }
        if (currentMode == ShellMode.CONVERSATION_CARD || currentMode == ShellMode.SETTINGS) {
            handleCardBack()
            return
        }
        if (currentMode == ShellMode.MEOW) {
            selectTab(ShellTab.CONVERSATIONS)
            return
        }
        if (currentMode == ShellMode.PROFILE) {
            if (lastTabBeforeProfile == ShellTab.CONVERSATIONS && baseLayer.startReverseToConversations()) {
                return
            }
            navBar.visibility = View.GONE
            selectTab(lastTabBeforeProfile)
            return
        }
        if (currentMode == ShellMode.AUTOMATIONS || currentMode == ShellMode.PLUGINS) {
            if (currentMode == ShellMode.PLUGINS) {
                if (::nativePluginsView.isInitialized && nativePluginsView.back()) return
                showConversationsScreen()
                return
            }
            if (::nativeAutomationsView.isInitialized && nativeAutomationsView.back()) return
            showConversationsScreen()
            return
        }
        moveTaskToBack(true)
    }

    private fun cancelSettingsFallbackCheck() {
        pendingSettingsCard = false
        settingsSheetConfirmedVisible = false
        settingsFallbackRunnable?.let { uiHandler.removeCallbacks(it) }
        settingsFallbackRunnable = null
    }

    private val initialSignInPickerLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val pickedEmail = if (result.resultCode == android.app.Activity.RESULT_OK) {
                result.data?.getStringExtra(android.accounts.AccountManager.KEY_ACCOUNT_NAME)?.trim().orEmpty()
            } else ""
            val loginUrl = if (pickedEmail.isNotEmpty()) {
                "https://accounts.google.com/ServiceLogin?hl=en&Email=" + Uri.encode(pickedEmail) +
                    "&continue=https%3A%2F%2Fantigravity.google.com%2F"
            } else {
                "https://accounts.google.com/ServiceLogin?hl=en&continue=https%3A%2F%2Fantigravity.google.com%2F"
            }
            openDeepLinkCard(loginUrl)
        }

    private val accountPickerLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val pickedEmail = if (result.resultCode == android.app.Activity.RESULT_OK) {
                result.data?.getStringExtra(android.accounts.AccountManager.KEY_ACCOUNT_NAME)?.trim().orEmpty()
            } else ""
            if (pickedEmail.isNotEmpty()) {
                val existing = AccountRegistry.findByEmail(this, pickedEmail)
                if (existing != null) {
                    switchAccount(existing.id)
                    return@registerForActivityResult
                }
            }
            openIsolatedAddAccountPopup(prefillEmail = pickedEmail.ifEmpty { null })
        }

    private fun handleAddAccount() {
        if (!AccountRegistry.isMultiProfileSupported()) {
            Toast.makeText(this, "Please update Android System WebView (119+) for multi-account support", Toast.LENGTH_LONG).show()
            return
        }
        if (!AccountRegistry.canAddMore(this)) {
            Toast.makeText(this, "Maximum of ${AccountRegistry.MAX_ACCOUNTS} accounts reached", Toast.LENGTH_LONG).show()
            return
        }
        try {
            val intent = android.accounts.AccountManager.newChooseAccountIntent(
                null,
                null,
                arrayOf("com.google"),
                null,
                null,
                null,
                null
            )
            accountPickerLauncher.launch(intent)
        } catch (_: Exception) {
            openIsolatedAddAccountPopup(prefillEmail = null)
        }
    }

    private fun confirmRemoveAccount(slot: AccountSlot) {
        ShellDialog.showConfirm(
            context = this,
            palette = ShellPalette.of(currentDark),
            title = "Remove Account",
            message = "Remove ${slot.email.ifBlank { slot.displayName() }} and its isolated local data? Other accounts will not be affected.",
            positiveLabel = "Remove",
            negativeLabel = getString(R.string.action_cancel),
            isDestructive = true
        ) {
            val wasActive = slot.id == WebViewHolder.activeAccountId
            WebViewHolder.destroySession(slot.id)
            val next = AccountRegistry.removeAccount(this, slot.id)
            if (wasActive) {
                switchAccount(next.id)
            } else if (::profileView.isInitialized) {
                profileView.refreshAccountList()
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            WebViewHolder.evictBackgroundSessions(keepInactiveCount = 0)
        } else if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            WebViewHolder.evictBackgroundSessions(keepInactiveCount = 1)
        }
    }

    private fun confirmSignOut() {
        val currentId = WebViewHolder.activeAccountId
        val currentSlot = AccountRegistry.activeSlot(this)
        ShellDialog.showConfirm(
            context = this,
            palette = ShellPalette.of(currentDark),
            title = getString(R.string.profile_sign_out_title),
            message = getString(R.string.profile_sign_out_msg),
            positiveLabel = getString(R.string.profile_sign_out_ok),
            negativeLabel = getString(R.string.action_cancel),
            isDestructive = true
        ) {
            val appCtx = applicationContext
            val isDefault = currentSlot.profileName == AccountRegistry.DEFAULT_PROFILE_NAME
            val profile = if (!isDefault && AccountRegistry.isMultiProfileSupported()) {
                runCatching { androidx.webkit.ProfileStore.getInstance().getProfile(currentSlot.profileName) }.getOrNull()
            } else null
            try { (profile?.webStorage ?: android.webkit.WebStorage.getInstance()).deleteAllData() } catch (_: Exception) {}
            ShellCache.clear(this, currentId)
            ConversationBitmapCache.clearAccount(this, currentId)
            OutboxStore.clear(this, currentId)
            WebViewHolder.destroySession(currentId)
            val nextSlot = AccountRegistry.removeAccount(this, currentId)
            if (nextSlot.id != currentId) {
                switchAccount(nextSlot.id)
                return@showConfirm
            }
            conversationsView.setConversations(emptyList())
            profileView.applyProfileJson("{\"signedOut\":true}")
            profileView.refreshAccountList()
            firstName = ""
            profileEmail = ""
            headerAvatarBitmap = null
            headerAvatarInstant = true
            conversationsView.updateProfileAvatar(null, null, null)
            navBar.setAvatarBitmap(null)
            syncProfileMembership("{\"signedOut\":true}")
            val reload = {
                if (!isFinishing && !isDestroyed) {
                    WebViewHolder.init(appCtx)
                    WebViewHolder.attachToActivity(this, webContainer)
                    WebViewHolder.loadUrl(KeepAliveService.START_URL)
                    if (AccountRegistry.activeSlot(this).isSignedIn()) {
                        openNewChatCard()
                    } else {
                        openSignInFlow()
                    }
                }
            }
            try {
                val cm = profile?.cookieManager ?: android.webkit.CookieManager.getInstance()
                cm.removeAllCookies { _ ->
                    try { cm.flush() } catch (_: Exception) {}
                    runOnUiThread { reload() }
                }
            } catch (_: Exception) {
                reload()
            }
        }
    }

    private fun openSignInFlow() {
        try {
            val intent = android.accounts.AccountManager.newChooseAccountIntent(
                null,
                null,
                arrayOf("com.google"),
                null,
                null,
                null,
                null
            )
            initialSignInPickerLauncher.launch(intent)
        } catch (_: Exception) {
            openDeepLinkCard("https://accounts.google.com/ServiceLogin?hl=en&continue=https%3A%2F%2Fantigravity.google.com%2F")
        }
    }

    private fun handleUpgrade() {
        try {
            val intent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://one.google.com/about/google-ai-plans/")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open Google AI plans", e)
            Toast.makeText(this, R.string.toast_upgrade_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun routeMatchesCacheKey(key: String): Boolean = when {
        key == "automations" -> lastShellRoute.contains("sidecars", true) || lastShellRoute.contains("automations", true)
        key == "plugins" -> lastShellRoute.contains("customizations", true) || lastShellRoute.contains("plugins", true)
        key == "settings" -> lastShellRoute.contains("settings", true)
        key.startsWith("chat:") -> {
            val shortId = key.removePrefix("chat:").substringAfterLast('~')
            shortId.isNotBlank() && (lastShellRoute.contains(shortId, true) || WebViewHolder.currentUrl().contains(shortId, true))
        }
        else -> false
    }

    private fun captureCurrentWebPageSnapshot() {
        // The main WebView is headless and must never be rasterized into a native bitmap.
    }

    private fun showWebTransitionVeil(cacheKey: String? = null, maxDurationMs: Long = 0L) {
        if (!::webTransitionVeil.isInitialized) return
        veilHideRunnable?.let { uiHandler.removeCallbacks(it) }
        veilHideRunnable = null
        webTransitionVeil.animate().cancel()
        // Place the opaque blank backdrop UNDERNEATH the native card content (index 0). The
        // headless engine lives in its own zero-alpha host at root index 0, so it can never
        // render over or through this veil.
        webTransitionVeil.setBackgroundColor(if (currentDark) 0xFF131314.toInt() else Color.WHITE)
        webTransitionSnapshot.setImageDrawable(null)
        webTransitionSnapshot.visibility = View.GONE
        webTransitionVeil.alpha = 1f
        webTransitionVeil.visibility = View.VISIBLE
        val wv = WebViewHolder.get()
        val renderedInCard = allowWebViewRendering && wv?.parent === webContainer
        val veilIndex = if (renderedInCard) 1 else 0
        if (webTransitionVeil.parent === webContainer && webContainer.indexOfChild(webTransitionVeil) != veilIndex) {
            webContainer.removeView(webTransitionVeil)
            webContainer.addView(webTransitionVeil, veilIndex.coerceAtMost(webContainer.childCount))
        }
        if (::conversationSidePanel.isInitialized && conversationSidePanel.visibility == View.VISIBLE) {
            if (::chatTopBar.isInitialized) chatTopBar.visibility = View.GONE
            conversationSidePanel.bringToFront()
        } else if (::chatTopBar.isInitialized && chatTopBar.visibility == View.VISIBLE) {
            chatTopBar.bringToFront()
        }
        if (::cardBackButton.isInitialized && cardBackButton.visibility == View.VISIBLE) cardBackButton.bringToFront()
        if (maxDurationMs > 0L) {
            val r = Runnable { hideWebTransitionVeil(0L) }
            veilHideRunnable = r
            uiHandler.postDelayed(r, maxDurationMs)
        }
    }

    private fun hideWebTransitionVeil(delayMs: Long = 60L) {
        if (!::webTransitionVeil.isInitialized) return
        veilHideRunnable?.let { uiHandler.removeCallbacks(it) }
        veilHideRunnable = null
        if (webTransitionVeil.visibility != View.VISIBLE) {
            return
        }
        val fade = Runnable {
            if (!::webTransitionVeil.isInitialized) return@Runnable
            if (webTransitionVeil.visibility != View.VISIBLE) return@Runnable
            webTransitionVeil.post {
                if (!::webTransitionVeil.isInitialized || webTransitionVeil.visibility != View.VISIBLE) return@post
                webTransitionVeil.animate().cancel()
                webTransitionVeil.animate()
                    .alpha(0f)
                    .setDuration(120L)
                    .withEndAction {
                        webTransitionVeil.visibility = View.GONE
                        webTransitionVeil.alpha = 1f
                        webTransitionSnapshot.setImageDrawable(null)
                        webTransitionSnapshot.visibility = View.GONE
                    }
                    .start()
            }
        }
        if (delayMs > 0L) uiHandler.postDelayed(fade, delayMs) else fade.run()
    }

    private fun handleShellState(json: String) {
        if (json.isBlank()) return
        try {
            val obj = JSONObject(json)
            val route = obj.optString("route", "")
            val url = obj.optString("url", "")
            val cid = obj.optString("conversationId", "")
            if (cid.isNotBlank()) lastShellConversationId = cid
            val activeDevice = obj.optString("activeComputerName", "").trim()
            if (activeDevice.isNotBlank() && ::conversationOverlay.isInitialized) conversationOverlay.setLocalDeviceName(activeDevice)
            if (route.isNotBlank()) lastShellRoute = route
            val isSettings = obj.optBoolean("isSettings", false)
            val settingsInjected = obj.optBoolean("settingsInjected", false)
            val isPlugins = obj.optBoolean("isPlugins", false)
            val isMarketDetail = obj.optBoolean("isMarketDetail", false)
            if (::nativePluginsView.isInitialized) {
                nativePluginsView.setWebMarketDetailActive(isPlugins && isMarketDetail)
            }
            val isAutomations = obj.optBoolean("isAutomations", false)
            val isConnecting = obj.optBoolean("isConnecting", false)
            val isSignedOut = obj.optBoolean("isSignedOut", false)
            val welcomeVisible = obj.optBoolean("welcomeVisible", false)
            val hasConvView = obj.optBoolean("hasConversationView", false)
            val hasComposer = obj.optBoolean("hasComposer", false)
            lastShellHasConvView = hasConvView
            lastShellMode = when {
                hasConvView || route.equals("conversation", ignoreCase = true) -> "conversation"
                route.equals("newchat", ignoreCase = true) -> "newchat"
                else -> ""
            }
            val permissionPreset = obj.optString("permissionPreset", "").trim()
            if (permissionPreset.isNotBlank()) {
                val nicePreset = when (permissionPreset.lowercase()) {
                    "local" -> "Local"
                    "auto" -> "Auto"
                    "turbo" -> "Turbo"
                    else -> permissionPreset
                }
                currentPermissionPreset = nicePreset
                updatePermissionButtonDesc()
                if (::conversationOverlay.isInitialized) conversationOverlay.applyPermissionPreset(nicePreset)
            }
            val blockedKind = WebBlockKind.fromKey(obj.optString("blockedKind", ""))
            if (blockedKind != null && currentMode == ShellMode.CONVERSATION_CARD &&
                webLoadingToken != 0L && ::conversationOverlay.isInitialized &&
                conversationOverlay.isWebLoadingMaskShowing()
            ) {
                reportConversationBlocked(
                    blockedKind,
                    obj.optString("blockedMessage", "").trim(),
                    webMainFrameHttpStatus
                )
                return
            }
            if (isSignedOut && !isConnecting) {
                if (::conversationOverlay.isInitialized && webLoadingMaskTargetKey.isNotBlank()) {
                    clearWebLoadingMask()
                }
                if (currentMode == ShellMode.CONVERSATION_CARD) {
                    requestConversationSnapshot()
                    return
                }
                hideWebTransitionVeil(120L)
                return
            }
            if (isConnecting && currentMode != ShellMode.SETTINGS) {
                if (currentMode == ShellMode.CONVERSATION_CARD) {
                    requestConversationSnapshot()
                    return
                }
                // Never reveal the WebView while Antigravity is showing "Connecting to instance...".
                if (::webTransitionVeil.isInitialized && webTransitionVeil.visibility != View.VISIBLE) {
                    showWebTransitionVeil(null, 0L)
                }
                return
            }
            if (currentMode == ShellMode.CONVERSATION_CARD && firstCardMode == "newchat" &&
                hasComposer && welcomeVisible && !isSignedOut && !isConnecting) {
                if (::conversationOverlay.isInitialized) conversationOverlay.hidePreloadedNewChat()
                if (webLoadingMaskTargetKey == "newchat" &&
                    (lastShellMode == "newchat" || route.equals("newchat", ignoreCase = true))) {
                    onWebTargetReady("newchat")
                }
            }
            val modelName = obj.optString("modelName", "").trim()
            if (modelName.isNotBlank() && !nativeModelUserSelected) {
                currentModelName = modelName
                if (::chatModelText.isInitialized) chatModelText.text = formatModelPillLabel(modelName)
            }
            if (isSettings || settingsInjected) {
                cancelSettingsFallbackCheck()
                if (currentMode == ShellMode.SETTINGS) {
                    settingsSheetConfirmedVisible = true
                    hideWebTransitionVeil(140L)
                }
            } else if (currentMode == ShellMode.SETTINGS && settingsSheetConfirmedVisible && !pendingSettingsCard && subpageStack.isEmpty()) {
                // Only auto-return to Profile if the Settings sheet had actually appeared and was later dismissed.
                settingsSheetConfirmedVisible = false
                handleCardClosedBySwipe()
            }
            if (currentMode == ShellMode.PLUGINS && isPlugins) {
                hideWebTransitionVeil(160L)
                hidePreloadedTabs()
            }
            if (currentMode == ShellMode.AUTOMATIONS && isAutomations) {
                hideWebTransitionVeil(160L)
                hidePreloadedTabs()
            }
            if (currentMode == ShellMode.CONVERSATION_CARD && firstCardMode == "conversation" && hasConvView) {
                val target = pendingTargetConversationId
                val targetLooksLikeUuid = target.length >= 32 && target.contains('-')
                val matched = !targetLooksLikeUuid ||
                    cid.equals(target, ignoreCase = true) ||
                    cid.endsWith(target, ignoreCase = true) ||
                    route.contains(target, ignoreCase = true) ||
                    url.contains(target, ignoreCase = true)
                if (matched) {
                    pendingTargetConversationId = ""
                    pendingOpenConversationUrl = null
                    conversationTransitionUntil = 0L
                    val resolvedUrl = WebViewHolder.currentUrl()
                    if (isAntigravityHost(resolvedUrl)) lastAllowedConversationUrl = resolvedUrl
                    if (::conversationOverlay.isInitialized) conversationOverlay.onRouteResolved("conversation", cid)
                    hideWebTransitionVeil(120L)
                    requestConversationSnapshot()
                }
            }
            if (currentMode == ShellMode.CONVERSATION_CARD && firstCardMode == "newchat") {
                if (!hasConvView && !isPlugins && !isAutomations && !isSettings && hasComposer && welcomeVisible) {
                    cancelNewChatFallback()
                    newChatGuardUntil = 0L
                    hideWebTransitionVeil(180L)
                } else if (hasConvView && SystemClock.uptimeMillis() >= newChatGuardUntil) {
                    cancelNewChatFallback()
                    newChatGuardUntil = 0L
                    firstCardMode = "conversation"
                    evaluateShellMode("conversation")
                    conversationTransitionUntil = 0L
                    val resolvedUrl = WebViewHolder.currentUrl()
                    if (isAntigravityHost(resolvedUrl)) lastAllowedConversationUrl = resolvedUrl
                    if (::conversationOverlay.isInitialized) conversationOverlay.onRouteResolved("conversation", cid)
                    hideWebTransitionVeil(140L)
                    requestConversationSnapshot()
                }
            }
            if (hasComposer && OutboxStore.count(this) > 0) {
                maybeFlushOutbox(cid)
            }
        } catch (_: Exception) {
        }
    }

    private var outboxInFlightId: String? = null
    private var lastOutboxDispatchAt: Long = 0L
    private var lastShellConversationId: String = ""

    private fun isNetworkConnected(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
                ?: return true
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            true
        }
    }

    private fun openOfflineConversationSnapshot(item: ConversationsView.ConversationItem) {
        val snap = ChatSnapshotStore.loadForConversation(this, item.id)
            ?: ChatSnapshotStore.load(this)?.takeIf {
                val tail = item.id.substringAfterLast('~')
                it.conversationId.equals(item.id, ignoreCase = true) ||
                    (tail.isNotEmpty() && it.conversationId.endsWith(tail, ignoreCase = true))
            }
        if (snap != null) {
            dismissSnapshot()
            val view = SnapshotOverlayView(
                context = this,
                snapshot = snap,
                dark = currentDark,
                onSkip = { dismissSnapshot() },
                offlineMode = true,
                onQueueMessage = { showQueueOfflineMessageDialog(item.id, item.title) }
            )
            snapshotOverlay = view
            overlayContainer.addView(
                view,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
            overlayContainer.visibility = View.VISIBLE
            return
        }
        ShellDialog.showConfirm(
            context = this,
            palette = ShellPalette.of(currentDark),
            title = "Offline",
            message = "This conversation hasn't been cached on this device yet. You can queue a message and it will send automatically when your PC is back online.",
            positiveLabel = "Queue message",
            negativeLabel = "Close"
        ) {
            showQueueOfflineMessageDialog(item.id, item.title)
        }
    }

    private fun showQueueOfflineMessageDialog(conversationId: String, title: String) {
        ShellDialog.showInput(
            context = this,
            palette = ShellPalette.of(currentDark),
            title = "Queue offline message",
            hint = "Will auto-send when your PC is online...",
            minLines = 3,
            positiveLabel = "Queue"
        ) { raw ->
            val msg = OutboxStore.enqueue(this, conversationId, title, raw)
            if (msg != null) {
                Toast.makeText(this, "Queued (${OutboxStore.count(this)}) · auto-sends when PC is online", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun maybeFlushOutbox(currentCid: String) {
        val now = System.currentTimeMillis()
        if (outboxInFlightId != null || now - lastOutboxDispatchAt < 2500L) return
        val first = OutboxStore.list(this).firstOrNull() ?: return
        if (isPcBridgeLocalCommand(first.text)) {
            OutboxStore.remove(this, first.id)
            handlePcBridgeLocalCommand()
            if (OutboxStore.count(this) > 0) {
                uiHandler.postDelayed({ maybeFlushOutbox(currentCid) }, 1400L)
            }
            return
        }
        lastOutboxDispatchAt = now
        val targetTail = first.conversationId.substringAfterLast('~')
        val curTail = currentCid.substringAfterLast('~')
        if (targetTail.isNotEmpty() && !curTail.equals(targetTail, ignoreCase = true)) {
            WebViewHolder.postToAppFrame(
                JSONObject()
                    .put("cmd", "openConversation")
                    .put("id", first.conversationId)
                    .put("title", first.title)
            )
            return
        }
        outboxInFlightId = first.id
        val sent = WebViewHolder.postToAppFrame(
            JSONObject()
                .put("cmd", "sendQueuedMessage")
                .put("id", first.id)
                .put("conversationId", first.conversationId)
                .put("text", first.text)
        )
        if (!sent) {
            outboxInFlightId = null
        } else {
            uiHandler.postDelayed({
                if (outboxInFlightId == first.id) outboxInFlightId = null
            }, 6000L)
        }
    }

    private fun pushSubpage(view: ShellSubPageView) {
        val previous = subpageStack.lastOrNull()
        view.palette = ShellPalette.of(currentDark)
        view.setPadding(0, lastSubpageTopInset, 0, 0)
        view.onBack = { popSubpage() }
        if (!subpageStack.contains(view)) {
            subpageStack.addLast(view)
        }
        if (view.parent == null) {
            subpageHost.addView(
                view,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        } else {
            view.bringToFront()
        }
        view.animate().cancel()
        view.visibility = View.VISIBLE
        subpageHost.visibility = View.VISIBLE
        navBar.visibility = View.GONE
        cardBackButton.visibility = View.GONE
        val slideWidth = (subpageHost.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels).toFloat()
        view.translationX = slideWidth
        view.animate()
            .translationX(0f)
            .setDuration(190L)
            .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f))
            .withEndAction {
                if (previous != null && previous !== view && subpageStack.lastOrNull() === view) {
                    previous.visibility = View.GONE
                }
            }
            .start()
    }

    private fun popSubpage() {
        val top = subpageStack.removeLastOrNull() ?: return
        val next = subpageStack.lastOrNull()
        if (next != null) {
            next.visibility = View.VISIBLE
        } else {
            val inCard = currentMode == ShellMode.CONVERSATION_CARD || currentMode == ShellMode.SETTINGS
            val hideNav = inCard || currentMode == ShellMode.PROFILE
            navBar.visibility = if (hideNav) View.GONE else View.VISIBLE
            cardBackButton.visibility = if (inCard) View.VISIBLE else View.GONE
        }
        val slideWidth = (subpageHost.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels).toFloat()
        top.animate().cancel()
        top.animate()
            .translationX(slideWidth)
            .setDuration(165L)
            .setInterpolator(android.view.animation.DecelerateInterpolator(1.4f))
            .withEndAction {
                top.translationX = 0f
                (top.parent as? ViewGroup)?.removeView(top)
                if (subpageStack.isEmpty()) {
                    subpageHost.visibility = View.GONE
                }
            }
            .start()
    }

    private fun closeAllSubpages() {
        while (subpageStack.isNotEmpty()) {
            val top = subpageStack.removeLastOrNull() ?: break
            (top.parent as? ViewGroup)?.removeView(top)
        }
        subpageHost.removeAllViews()
        subpageHost.visibility = View.GONE
    }

    private fun openConnectionSubpage() {
        val view = connectionView ?: ConnectionSettingsView(this).also { cv ->
            cv.onClearCache = {
                ShellDialog.showConfirm(
                    context = this,
                    palette = ShellPalette.of(currentDark),
                    title = getString(R.string.connection_clear_cache_confirm_title),
                    message = getString(R.string.connection_clear_cache_confirm_msg),
                    positiveLabel = getString(R.string.connection_clear_cache_ok),
                    negativeLabel = getString(R.string.action_cancel),
                    isDestructive = true
                ) {
                    clearCacheAndReconnect()
                }
            }
            cv.onBridgeSettings = { openBridgeSettingsDialog() }
            cv.onRotatePairingQr = { promptRotatePairingQr() }
            cv.onDiagnostics = { showDiagnosticsDialog() }
            cv.onPcStatus = { showPcStatusDialog() }
            cv.onTrustedComputerClick = { comp ->
                BridgeTrustDialogs.showTrustedComputerDetailsDialog(
                    context = this,
                    palette = ShellPalette.of(currentDark),
                    comp = comp,
                    onScanQr = { launchQrScan() }
                ) {
                    refreshConnectionState()
                    if (::profileView.isInitialized) profileView.refreshAccountList()
                    updateConversationsConnectionBanner()
                }
            }
            cv.onPendingCandidateClick = { cand -> showTrustPrompt(cand) }
            cv.onScanNewComputer = { launchQrScan() }
            cv.onToggleLightweight = { next -> applyLightweightMode(next) }
            cv.onKeepAlivePermissions = {
                when {
                    !isIgnoringBatteryOptimizations() -> openBatteryOptimizationSettings()
                    !isNotificationPermissionGranted() -> requestNotificationPermission()
                    else -> Toast.makeText(this, R.string.toast_battery_opt_disabled, Toast.LENGTH_SHORT).show()
                }
            }
            connectionView = cv
        }
        pushSubpage(view)
        refreshConnectionState()
    }

    private fun openNotificationsSubpage() {
        val view = notificationView ?: NotificationSettingsView(this).also { nv ->
            nv.onRequestNotificationPermission = {
                if (!isNotificationPermissionGranted() &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    (!AppPrefs.isNotificationPermissionPrompted(this) ||
                        shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS))
                ) {
                    requestNotificationPermission()
                } else {
                    openAppNotificationSystemSettings()
                }
            }
            notificationView = nv
        }
        pushSubpage(view)
        refreshNotificationState()
    }

    private fun refreshConnectionState() {
        connectionView?.refreshState(
            lightweight = AppPrefs.isLightweight(this),
            batteryOptimizationIgnored = isIgnoringBatteryOptimizations(),
            notificationsAllowed = isNotificationPermissionGranted()
        )
        connectionView?.refreshTrustedComputers(TrustedComputerStore.list(this), BridgeTrustManager.lastPendingCandidate)
    }

    private fun refreshNotificationState() {
        notificationView?.refreshState(
            notificationsAllowed = isNotificationPermissionGranted(),
            batteryIgnored = isIgnoringBatteryOptimizations()
        )
        notificationView?.refreshQuietHours()
    }

    private fun isNotificationPermissionGranted(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun applyLightweightMode(useLightweight: Boolean) {
        val prefs = AppPrefs.get(this)
        prefs.edit().putBoolean(AppPrefs.KEY_LIGHTWEIGHT, useLightweight).apply()
        if (useLightweight) {
            try {
                startService(
                    Intent(this, KeepAliveService::class.java)
                        .setAction(KeepAliveService.ACTION_STOP)
                )
            } catch (e: Exception) {
                Log.w(TAG, "ACTION_STOP failed, calling stopService: ${e.javaClass.simpleName}")
                try {
                    stopService(Intent(this, KeepAliveService::class.java))
                } catch (e2: Exception) {
                    Log.w(TAG, "stopService failed: ${e2.javaClass.simpleName}")
                }
            }
            Toast.makeText(this, R.string.toast_lightweight_on, Toast.LENGTH_LONG).show()
        } else {
            if (WebViewHolder.get() == null) {
                attachMainWebView()
                WebViewHolder.loadInitialIfNeeded(WebViewHolder.lastOfficialUrl)
            }
            KeepAliveService.cancelWarmHold(this)
            WebViewHolder.setRendererImportant()
            startKeepAliveService()
            Toast.makeText(this, R.string.toast_lightweight_off, Toast.LENGTH_SHORT).show()
        }
        refreshConnectionState()
    }

    private fun currentUserAgent(): String =
        if (isDesktopUa) WebViewHolder.DESKTOP_UA else WebViewHolder.MOBILE_UA

    private fun applyUserAgent(webView: WebView) {
        webView.settings.userAgentString = currentUserAgent()
    }

    // ---- PC bridge / FCM settings dialog ------------------------------------

    private fun promptRotatePairingQr() {
        if (!BridgeClient.isConfigured(this)) {
            Toast.makeText(this, "PC Bridge is not paired yet", Toast.LENGTH_SHORT).show()
            return
        }
        val palette = ShellPalette.of(currentDark)
        ShellDialog.showList(
            context = this,
            palette = palette,
            title = "Refresh pairing QR",
            items = arrayOf(
                "Refresh QR code only (invalidates old QR)",
                "Refresh QR & revoke leaked key"
            )
        ) { idx ->
            val rotateToken = (idx == 1)
            Toast.makeText(this, "Updating pairing QR on PC…", Toast.LENGTH_SHORT).show()
            Thread {
                try {
                    val res = BridgeClient.rotatePairingQr(applicationContext, rotateToken = rotateToken)
                    val code = res.optString("pair_code", "").trim()
                    val rotated = res.optBoolean("token_rotated", false)
                    runOnUiThread {
                        val msg = buildString {
                            append("Previous QR code has been invalidated.")
                            if (rotated) append("\nOld bridge key revoked and rotated automatically.")
                            if (code.isNotEmpty()) append("\n\nNew one-time code (60s): $code")
                        }
                        ShellDialog.showConfirm(
                            context = this,
                            palette = ShellPalette.of(currentDark),
                            title = "Pairing QR updated",
                            message = msg,
                            positiveLabel = "OK",
                            negativeLabel = null,
                            onConfirm = {}
                        )
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        Toast.makeText(
                            this,
                            "Failed to refresh QR: ${e.message ?: e.javaClass.simpleName}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }.start()
        }
    }

    private fun openBridgeSettingsDialog() {
        val pad = dp(20)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(8), pad, dp(4))
        }
        val urlInput = EditText(this).apply {
            hint = getString(R.string.bridge_url_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            setText(AppPrefs.bridgeUrl(this@MainActivity))
        }
        val tokenInput = EditText(this).apply {
            hint = getString(R.string.bridge_token_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
            setText(AppPrefs.bridgeToken(this@MainActivity))
        }
        val allowPrivateSwitch = Switch(this).apply {
            text = getString(R.string.bridge_allow_private_http)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            isChecked = AppPrefs.isAllowPrivateHttp(this@MainActivity)
            setPadding(0, dp(8), 0, dp(2))
        }
        val fcmLabel = TextView(this).apply {
            text = getString(R.string.bridge_fcm_token_label)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(12), 0, dp(4))
        }
        val notConfiguredText = getString(R.string.bridge_fcm_not_configured)
        val savedToken = FcmConfig.getSavedToken(this)
        val tokenView = TextView(this).apply {
            text = savedToken.ifEmpty { notConfiguredText }
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = roundedDrawable(0x14000000, dp(6).toFloat())
        }
        val copyButton = makeGuideButton(R.string.bridge_copy_token) {
            val value = tokenView.text?.toString().orEmpty().trim()
            if (value.isEmpty() || value == notConfiguredText) {
                Toast.makeText(this, R.string.bridge_fcm_not_configured, Toast.LENGTH_SHORT).show()
            } else {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                clipboard?.setPrimaryClip(ClipData.newPlainText("FCM Token", value))
                Toast.makeText(this, R.string.bridge_copied, Toast.LENGTH_SHORT).show()
            }
        }
        val pairButton = makeGuideButton(R.string.bridge_pair_scan) { startPairQrScan() }
        val diagnoseButton = makeGuideButton(R.string.menu_diagnostics) { showDiagnosticsDialog() }
        val syncButton = makeGuideButton(R.string.bridge_sync_fcm) {
            FcmConfig.requestToken(this@MainActivity) { token ->
                if (token.isNullOrBlank()) {
                    Toast.makeText(this@MainActivity, R.string.bridge_fcm_not_configured, Toast.LENGTH_SHORT).show()
                } else {
                    FcmConfig.syncTokenIfBridgeConfigured(this@MainActivity, token)
                    Toast.makeText(this@MainActivity, R.string.toast_fcm_syncing, Toast.LENGTH_SHORT).show()
                }
            }
        }
        layout.addView(urlInput)
        layout.addView(tokenInput, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })
        layout.addView(allowPrivateSwitch)
        layout.addView(fcmLabel)
        layout.addView(tokenView)
        fun addAction(button: TextView) {
            layout.addView(button, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
                marginStart = 0
            })
        }
        addAction(copyButton)
        addAction(pairButton)
        addAction(diagnoseButton)
        addAction(syncButton)
        val scroll = ScrollView(this).apply { addView(layout) }

        FcmConfig.requestToken(this) { token ->
            if (!token.isNullOrBlank()) {
                tokenView.text = token
            }
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.bridge_dialog_title)
            .setView(scroll)
            .setPositiveButton(R.string.bridge_save, null)
            .setNegativeButton(R.string.bridge_cancel, null)
            .create()
        dialog.setOnShowListener {
            ShellDialog.styleAlertDialog(dialog, ShellPalette.of(currentDark))
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val rawUrl = urlInput.text?.toString().orEmpty().trim()
                val allowPrivate = allowPrivateSwitch.isChecked
                val normalizedUrl = if (rawUrl.isEmpty()) {
                    ""
                } else {
                    try {
                        BridgeClient.normalizeBaseUrl(rawUrl, allowPrivate)
                    } catch (e: BridgeException) {
                        val hint = if (e.code == "insecure_url") {
                            getString(R.string.bridge_invalid_url)
                        } else {
                            e.message?.takeIf { it.isNotBlank() } ?: getString(R.string.bridge_invalid_url)
                        }
                        Toast.makeText(this, hint, Toast.LENGTH_LONG).show()
                        return@setOnClickListener
                    } catch (e: Exception) {
                        Toast.makeText(this, R.string.bridge_invalid_url, Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                }
                val token = tokenInput.text?.toString().orEmpty().trim()
                AppPrefs.get(this).edit()
                    .putString(AppPrefs.KEY_BRIDGE_URL, normalizedUrl)
                    .putBoolean(AppPrefs.KEY_ALLOW_PRIVATE_HTTP, allowPrivate)
                    .apply()
                AppPrefs.saveBridgeToken(this, token)
                BridgeClient.clearContextCache()
                Toast.makeText(this, R.string.bridge_saved, Toast.LENGTH_SHORT).show()
                if (BridgeClient.isConfigured(this)) {
                    FcmConfig.requestToken(this) { fcm ->
                        if (!fcm.isNullOrBlank()) FcmConfig.syncTokenIfBridgeConfigured(this, fcm)
                    }
                }
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    // ---- Permission onboarding ----------------------------------------------

    private fun maybeRunPermissionOnboarding() {
        if (permissionOnboardingStarted) return
        val needNotification = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !isNotificationPermissionGranted() &&
            !AppPrefs.isNotificationPermissionPrompted(this)
        val onboardingDone = AppPrefs.isPermissionOnboardingDone(this)
        if (onboardingDone && !needNotification) return
        permissionOnboardingStarted = true
        AppPrefs.markPermissionOnboardingDone(this)
        if (needNotification) {
            pendingBatteryAfterNotification = !onboardingDone && !isIgnoringBatteryOptimizations()
            val host = if (::rootContainer.isInitialized) rootContainer else window.decorView
            host.postDelayed({
                if (!isFinishing && !isDestroyed && !isNotificationPermissionGranted()) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }, 450L)
        } else if (!onboardingDone && !isIgnoringBatteryOptimizations()) {
            openBatteryOptimizationSettings()
        }
    }

    private fun makeGuideButton(
        labelRes: Int,
        color: Int = 0xFF1A73E8.toInt(),
        onClick: () -> Unit
    ): TextView = TextView(this).apply {
        text = getString(labelRes)
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        gravity = Gravity.CENTER
        setPadding(dp(8), dp(4), dp(8), dp(4))
        minHeight = dp(36)
        background = roundedDrawable(color, dp(8).toFloat())
        isClickable = true
        isFocusable = true
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(4) }
        setOnClickListener { onClick() }
    }

    /**
     * WebRTC / tunnel 失败（含 Chromium net error -105）时的统一处理：
     * 1) 先强制重新评估 TUN/FakeIP 兼容层（带升级），
     * 2) 若刚好从 INACTIVE 变为已激活，则自动 reload WebView 让代理/ICE 映射生效，
     * 3) 否则回退到常规代理诊断（含弹窗，受既有节流保护）。
     */
    private fun handleWebRtcOrTunnelError(detail: String) {
        if (isFinishing || isDestroyed) return
        val previousMode = TunFakeIpCompat.state.mode
        TunFakeIpCompat.evaluateAsync(this, force = true, escalateOnError = true) { newState ->
            if (isFinishing || isDestroyed) return@evaluateAsync
            val newlyActivated = previousMode == TunFakeIpCompat.Mode.INACTIVE &&
                newState.mode != TunFakeIpCompat.Mode.INACTIVE
            if (newlyActivated) {
                val now = SystemClock.elapsedRealtime()
                if (lastTunAutoReloadAtMs == 0L || now - lastTunAutoReloadAtMs >= 45_000L) {
                    lastTunAutoReloadAtMs = now
                    Log.i(TAG, "TUN compat activated (${newState.mode}); auto-reloading WebView. detail=$detail")
                    lastProxyResult = null
                    updateConversationsConnectionBanner()
                    val webView = WebViewHolder.get()
                    if (webView != null) webView.reload() else maybeDiagnoseProxyIssue(detail = detail, force = false, showDialog = true)
                } else {
                    Log.i(TAG, "TUN compat activated (${newState.mode}); reload suppressed by 45s cooldown. detail=$detail")
                }
                return@evaluateAsync
            }
            if (newState.mode != TunFakeIpCompat.Mode.INACTIVE) {
                // 兼容层已激活：绝不 reload（会打断 WebChannel 回退恢复），也不再弹代理告警框。
                Log.i(TAG, "TUN compat already active (${newState.mode}); letting WebView/WebChannel recover without reload. detail=$detail")
                maybeDiagnoseProxyIssue(detail = detail, force = false, showDialog = false)
                return@evaluateAsync
            }
            maybeDiagnoseProxyIssue(detail = detail, force = false, showDialog = true)
        }
    }

    private fun maybeDiagnoseProxyIssue(detail: String = "", force: Boolean = false, showDialog: Boolean = true) {
        ProxyDiagnostics.checkAsync(this, force = force) { result ->
            if (isFinishing || isDestroyed) return@checkAsync
            val netCurrentlyBroken = !ConnectionSupervisor.isOnline || webLoadErrorUrl.isNotBlank() || conversationsStalled
            val hasActionableProxyIssue = result.isUnhandledIssue ||
                (netCurrentlyBroken && (result.isProxyLikely || result.isDnsBroken))
            if (!hasActionableProxyIssue && !(force && showDialog && (result.isProxyLikely || result.isDnsBroken))) {
                if (lastProxyResult != null) {
                    lastProxyResult = null
                    lastProxyDetail = ""
                    updateConversationsConnectionBanner()
                }
                return@checkAsync
            }
            lastProxyResult = result
            if (detail.isNotBlank()) lastProxyDetail = detail
            updateConversationsConnectionBanner()
            Log.w(
                TAG,
                "ProxyDiagnostics hit: vpn=${result.hasVpn} proxy=${result.proxyHost} fake=${result.fakeIpDomains} unresolved=${result.unresolvedDomains}"
            )
            if (currentMode == ShellMode.CONVERSATION_CARD &&
                ::conversationOverlay.isInitialized &&
                conversationOverlay.isWebLoadingMaskShowing()
            ) {
                conversationOverlay.renderLoadingMaskPhase(
                    WebLoadingPhase.ERROR_RECOVERABLE,
                    ProxyDiagnostics.shortWarning(result),
                    true
                )
            }
            if (!showDialog) return@checkAsync
            val now = SystemClock.elapsedRealtime()
            if (!force && lastProxyDialogAtMs > 0L && now - lastProxyDialogAtMs < 60_000L) return@checkAsync
            if (proxyWarningDialog?.isShowing == true) return@checkAsync
            lastProxyDialogAtMs = now
            showStyledProxyWarningDialog(result, lastProxyDetail)
        }
    }

    private fun showStyledProxyWarningDialog(result: ProxyDiagnostics.Result, detail: String) {
        val palette = ShellPalette.of(false)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(20), dp(22), dp(20))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(24).toFloat()
                setColor(palette.surface)
                setStroke(dp(1), palette.divider)
            }
        }

        val badge = TextView(this).apply {
            text = "Proxy / VPN Issue"
            setTextColor(0xFF5F4B00.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = ShellFonts.medium(this@MainActivity)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(0xFFFEF7E0.toInt())
                setStroke(dp(1), 0xFFF5DF9D.toInt())
            }
        }
        card.addView(
            badge,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        val titleView = TextView(this).apply {
            text = "Proxy/VPN connection issue"
            setTextColor(palette.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = ShellFonts.bold(this@MainActivity)
            setPadding(0, dp(12), 0, dp(8))
        }
        card.addView(
            titleView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        val bodyScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
        }
        val bodyContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val findings = buildString {
            append("• Auto-fix status: ${TunFakeIpCompat.statusSummary()}\n")
            if (result.isSystemProxyBroken && result.proxyHost.isNotBlank()) {
                append("• System proxy unresponsive (${result.proxyHost}) — bypassed automatically\n")
            }
            result.fakeIpDomains.forEach { append("• ${it.first} resolved to fake-ip (${it.second})\n") }
            result.unresolvedDomains.forEach { append("• $it could not be resolved\n") }
            if (result.hasVpn) append("• Active VPN/TUN detected\n")
            if (!result.isSystemProxyBroken && result.proxyHost.isNotBlank()) {
                append("• System proxy detected: ${result.proxyHost}\n")
            }
            if (detail.isNotBlank()) append("\n$detail")
        }.trim()

        if (findings.isNotEmpty()) {
            val findingsView = TextView(this).apply {
                text = findings
                setTextColor(palette.textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = ShellFonts.regular(this@MainActivity)
                setLineSpacing(0f, 1.32f)
            }
            bodyContent.addView(
                findingsView,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(12)
                }
            )
        }

        val adviceCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(16).toFloat()
                setColor(palette.surfaceAlt)
            }
        }
        val adviceTitle = TextView(this).apply {
            text = "Suggestions"
            setTextColor(palette.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = ShellFonts.medium(this@MainActivity)
            setPadding(0, 0, 0, dp(4))
        }
        val adviceBody = TextView(this).apply {
            text = "1. Add stun.l.google.com and rt.turns.goog to your proxy fake-ip-filter (real DNS).\n2. Or temporarily disable TUN mode (use rule/system proxy) and tap Retry.\n3. If the instance is still unreachable, return to Conversations and reopen it."
            setTextColor(palette.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = ShellFonts.regular(this@MainActivity)
            setLineSpacing(0f, 1.35f)
        }
        adviceCard.addView(adviceTitle)
        adviceCard.addView(adviceBody)
        bodyContent.addView(
            adviceCard,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        bodyScroll.addView(bodyContent)
        card.addView(
            bodyScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(16), 0, 0)
        }

        val dialog = AlertDialog.Builder(this)
            .setView(card)
            .setCancelable(true)
            .create()

        val dismissBtn = TextView(this).apply {
            text = "Got it"
            setTextColor(palette.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = ShellFonts.medium(this@MainActivity)
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(palette.surfaceAlt)
            }
            setOnClickListener { dialog.dismiss() }
        }
        val retryBtn = TextView(this).apply {
            text = "Retry"
            setTextColor(palette.onAccent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = ShellFonts.medium(this@MainActivity)
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(palette.accent)
            }
            setOnClickListener {
                dialog.dismiss()
                TunFakeIpCompat.resetOnProxyError(applicationContext) {
                    ConnectionSupervisor.softReconnect()
                    WebViewHolder.reloadOrLoad(KeepAliveService.START_URL)
                    maybeDiagnoseProxyIssue(detail = "", force = true, showDialog = false)
                }
            }
        }
        btnRow.addView(
            dismissBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(10)
            }
        )
        btnRow.addView(
            retryBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        card.addView(btnRow)

        dialog.setOnDismissListener { proxyWarningDialog = null }
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        proxyWarningDialog = dialog
        dialog.show()
        dialog.window?.let { win ->
            val targetWidth = (resources.displayMetrics.widthPixels * 0.88f).toInt()
            win.setLayout(targetWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun openBatteryOptimizationSettings() {
        if (isIgnoringBatteryOptimizations()) {
            Toast.makeText(this, R.string.toast_battery_opt_disabled, Toast.LENGTH_SHORT).show()
            return
        }
        val direct = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName")
        )
        try {
            startActivity(direct)
        } catch (e: Exception) {
            Log.w(TAG, "Direct battery optimization request unavailable, falling back", e)
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e2: Exception) {
                Log.e(TAG, "Battery optimization settings unavailable", e2)
                Toast.makeText(this, R.string.toast_battery_settings_unavailable, Toast.LENGTH_SHORT).show()
            }
        }
    }

    // ---- PC status / quiet hours -------------------------------------------

    private fun showPcStatusDialog() {
        val statusView = TextView(this).apply {
            text = getString(R.string.pc_status_loading)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(20), dp(12), dp(20), dp(12))
            setTextIsSelectable(true)
            setLineSpacing(0f, 1.15f)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.pc_status_title)
            .setView(ScrollView(this).apply { addView(statusView) })
            .setPositiveButton(R.string.action_refresh, null)
            .setNegativeButton(R.string.action_close, null)
            .create()
        dialog.setOnShowListener {
            ShellDialog.styleAlertDialog(dialog, ShellPalette.of(currentDark))
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                statusView.text = getString(R.string.pc_status_loading)
                Thread({
                    val text = fetchPcStatusDetailed()
                    runOnUiThread { if (dialog.isShowing) statusView.text = text }
                }, "pc-status-dialog-refresh").start()
            }
        }
        var dismissed = false
        var generation = 0
        fun load() {
            val gen = ++generation
            statusView.text = getString(R.string.pc_status_loading)
            Thread({
                val text = fetchPcStatusDetailed()
                runOnUiThread {
                    if (!dismissed && gen == generation && dialog.isShowing) {
                        statusView.text = text
                    }
                }
            }, "pc-status-dialog").start()
        }
        dialog.setOnShowListener {
            ShellDialog.styleAlertDialog(dialog, ShellPalette.of(currentDark))
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { load() }
        }
        dialog.setOnDismissListener { dismissed = true }
        dialog.show()
        load()
    }

    private fun fetchPcStatusDetailed(): String {
        if (!BridgeClient.isConfigured(this)) {
            return "Bridge is not configured. Enter the URL and token in Settings > Connection > PC bridge & push settings."
        }
        return try {
            formatPcStatusDetailed(BridgeClient.fetchPcStatus(this))
        } catch (e: BridgeException) {
            "Failed (${e.code}): ${e.message.orEmpty()}"
        } catch (e: Exception) {
            "Failed: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    private fun formatPcStatusDetailed(data: JSONObject): String {
        val bridge = data.optJSONObject("bridge")
        val presence = data.optJSONObject("presence")
        val keepalive = data.optJSONObject("keepalive")
        val ag = data.optJSONObject("antigravity")
        val sb = StringBuilder()
        sb.append("● Bridge: online")
        if (bridge != null) {
            sb.append(" (uptime ").append(formatDurationSeconds(bridge.optLong("uptime_sec", 0L)))
                .append(", terminals ").append(bridge.optInt("active_terminals", 0))
                .append(", SSE ").append(bridge.optInt("active_streams", 0)).append(")")
        }
        sb.append("\n")
        val usingPc = presence?.optBoolean("using_pc", false) ?: false
        val locked = presence?.optBoolean("locked", false) ?: false
        sb.append("● PC: ").append(if (usingPc) "active" else "idle/away")
        if (presence != null) {
            sb.append(" (idle ").append(formatDurationSeconds(presence.optLong("idle_sec", 0L)))
                .append(if (locked) ", locked" else "").append(")")
        }
        sb.append("\n")
        val kaRunning = keepalive?.optBoolean("running", false) ?: false
        sb.append("● Keep-alive: ").append(if (kaRunning) "running" else "stopped")
        if (keepalive != null) {
            sb.append(" (mode ").append(keepalive.optString("mode", "-"))
            val age = keepalive.optLong("age_sec", -1L)
            if (age >= 0L) sb.append(", heartbeat ").append(age).append("s ago")
            sb.append(")")
        }
        sb.append("\n")
        val proc = ag?.optBoolean("process_running", false) ?: false
        sb.append("● Host process: ").append(if (proc) "running" else "not detected")
        if (ag != null) sb.append(" (").append(ag.optInt("process_count", 0)).append(")")
        return sb.toString()
    }

    private fun formatDurationSeconds(seconds: Long): String {
        val safe = maxOf(0L, seconds)
        return when {
            safe < 60L -> "${safe}s"
            safe < 3600L -> "${safe / 60}m"
            else -> "${safe / 3600}h${(safe % 3600) / 60}m"
        }
    }

    private fun tokenSuffix(token: String): String =
        if (token.length <= 6) token else token.substring(token.length - 6)

    private fun showDiagnosticsDialog() {
        val pad = dp(20)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(8), pad, dp(10))
        }
        val statusView = TextView(this).apply {
            text = "Running diagnostics…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextIsSelectable(true)
            setLineSpacing(0f, 1.15f)
        }
        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        var runCheck: () -> Unit = {}
        val syncButton = makeGuideButton(R.string.bridge_sync_fcm) {
            FcmConfig.requestToken(this@MainActivity) { token ->
                if (token.isNullOrBlank()) {
                    Toast.makeText(this@MainActivity, R.string.bridge_fcm_not_configured, Toast.LENGTH_SHORT).show()
                } else {
                    FcmConfig.syncTokenIfBridgeConfigured(this@MainActivity, token)
                    Toast.makeText(this@MainActivity, R.string.toast_fcm_sync_started, Toast.LENGTH_SHORT).show()
                    uiHandler.postDelayed({ runCheck() }, 1500L)
                }
            }
        }
        val refreshButton = makeGuideButton(R.string.menu_diagnostics) { runCheck() }
        buttonRow.addView(refreshButton)
        buttonRow.addView(syncButton)
        layout.addView(statusView)
        layout.addView(buttonRow)
        val scroll = ScrollView(this).apply { addView(layout) }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.menu_diagnostics)
            .setView(scroll)
            .setNegativeButton(R.string.action_close, null)
            .create()
        dialog.setOnShowListener {
            ShellDialog.styleAlertDialog(dialog, ShellPalette.of(currentDark))
        }
        var generation = 0
        var dismissed = false
        runCheck = {
            val gen = ++generation
            statusView.text = "Running diagnostics…\n"
            val app = applicationContext
            fun publish(text: String) {
                runOnUiThread {
                    if (!dismissed && gen == generation && dialog.isShowing) {
                        statusView.text = text
                    }
                }
            }
            Thread({
                val sb = StringBuilder()
                val url = AppPrefs.bridgeUrl(app)
                val token = AppPrefs.bridgeToken(app)
                val allowPrivate = AppPrefs.isAllowPrivateHttp(app)
                var normalized: String? = null
                when {
                    url.isBlank() -> sb.append("1. Configuration\n   Bridge URL is missing\n\n")
                    token.isBlank() -> sb.append("1. Configuration\n   Bridge token is missing\n\n")
                    else -> {
                        try {
                            normalized = BridgeClient.normalizeBaseUrl(url, allowPrivate)
                            sb.append("1. Configuration\n   Valid; private LAN HTTP=")
                                .append(if (allowPrivate) "allowed" else "disabled")
                                .append("; token stored encrypted (length ").append(token.length).append(")\n\n")
                        } catch (e: BridgeException) {
                            sb.append("1. Configuration\n   Invalid (").append(e.code).append("): ")
                                .append(e.message.orEmpty()).append("\n\n")
                        } catch (e: Exception) {
                            sb.append("1. Configuration\n   Invalid: ").append(e.message ?: e.javaClass.simpleName).append("\n\n")
                        }
                    }
                }
                publish(sb.toString())
                var health: JSONObject? = null
                if (normalized != null) {
                    val started = SystemClock.elapsedRealtime()
                    try {
                        health = BridgeClient.checkHealth(app)
                        val elapsed = SystemClock.elapsedRealtime() - started
                        sb.append("2. PC bridge connection\n   Online, /health took ${elapsed}ms\n\n")
                    } catch (e: BridgeException) {
                        val hint = when (e.code) {
                            "unauthorized" -> "Invalid or expired token (HTTP 401/403)"
                            "offline" -> "Unreachable (PC offline, firewall, or wrong URL)"
                            "insecure_url" -> "Public HTTP rejected; use HTTPS or enable private LAN HTTP"
                            "not_configured" -> "Bridge is not fully configured"
                            else -> "${e.code}: ${e.message.orEmpty()}"
                        }
                        sb.append("2. PC bridge connection\n   Failed: ").append(hint).append("\n\n")
                    } catch (e: Exception) {
                        sb.append("2. PC bridge connection\n   Failed: ").append(e.message ?: e.javaClass.simpleName).append("\n\n")
                    }
                } else {
                    sb.append("2. PC bridge connection\n   Skipped: incomplete configuration\n\n")
                }
                publish(sb.toString())
                if (health != null) {
                    val proto = health.optInt("protocol_version", 0)
                    val sse = health.optBoolean("sse_supported", false)
                    val terminals = health.optInt("active_terminals", 0)
                    val streams = health.optInt("active_sse_streams", 0)
                    val pair = health.optBoolean("pair_supported", false)
                    val version = health.optString("version", health.optString("server_version", "-"))
                    sb.append("3. Protocol & capabilities\n   protocol_version=").append(proto)
                        .append(", version=").append(version)
                        .append(", SSE=").append(if (sse) "supported" else "unsupported")
                        .append(", active_terminals=").append(terminals)
                        .append(", active_sse_streams=").append(streams)
                        .append(", QR pairing=").append(if (pair) "supported" else "unsupported")
                        .append("\n\n")
                } else {
                    sb.append("3. Protocol & capabilities\n   Unknown: /health failed\n\n")
                }
                publish(sb.toString())
                val fcmConfigured = FcmConfig.initIfConfigured(app)
                val localToken = FcmConfig.getSavedToken(app)
                val localSuffix = tokenSuffix(localToken)
                val pcSuffix = health?.optString("fcm_token_suffix", "").orEmpty()
                val synced = AppPrefs.get(app).getString(AppPrefs.KEY_FCM_SYNCED_TOKEN, "").orEmpty()
                val sameSuffix = localSuffix.isNotEmpty() && pcSuffix.isNotEmpty() && localSuffix == pcSuffix
                sb.append("4. FCM push status\n   Firebase config=")
                    .append(if (fcmConfigured) "loaded" else "missing fcm-config.json")
                    .append("\n   Local token suffix=").append(localSuffix.ifEmpty { "none" })
                    .append("\n   PC token suffix=").append(pcSuffix.ifEmpty { if (health == null) "unknown" else "unregistered" })
                    .append("\n   Match=").append(
                        when {
                            sameSuffix -> "matched"
                            localSuffix.isEmpty() || pcSuffix.isEmpty() -> "incomplete"
                            else -> "mismatch — tap Sync FCM token now"
                        }
                    )
                    .append("\n   Last sync=").append(if (synced.isEmpty()) "never" else "recorded")
                publish(sb.toString())
            }, "bridge-diag").start()
        }
        dialog.setOnDismissListener { dismissed = true }
        dialog.show()
        runCheck()
    }

    // ---- Small UI helpers ---------------------------------------------------

    private fun mergedNativeModels(): List<NativeModelOption> {
        val out = ArrayList<NativeModelOption>()
        val indexByKey = HashMap<String, Int>()
        for (m in nativeWebModels) {
            val key = m.displayName.lowercase()
            if (!indexByKey.containsKey(key)) {
                indexByKey[key] = out.size
                out.add(m)
            }
        }
        for (m in nativeModels) {
            val key = m.displayName.lowercase()
            val idx = indexByKey[key]
            if (idx == null) {
                indexByKey[key] = out.size
                out.add(m)
            } else {
                val cur = out[idx]
                out[idx] = cur.copy(
                    subtitle = m.subtitle.ifBlank { cur.subtitle },
                    thinkingLevels = if (m.thinkingLevels.isNotEmpty()) m.thinkingLevels else cur.thinkingLevels,
                    supportsThinking = cur.supportsThinking || m.supportsThinking,
                    defaultThinkingLevel = m.defaultThinkingLevel.ifBlank { cur.defaultThinkingLevel }
                )
            }
        }
        return out
    }

    private fun requestWebModelsHarvest() {
        if (!WebViewHolder.isOfficialPage()) return
        WebViewHolder.postToAppFrame(JSONObject().put("cmd", "harvestModels"))
    }

    private fun hydrateModelCache() {
        if (nativeWebModels.isEmpty()) {
            AppPrefs.loadWebModelsCache(this)?.takeIf { it.models.isNotEmpty() }?.let {
                nativeWebModels = it.models
                nativeWebModelsLoadedAt = it.savedAt
            }
        }
        if (nativeModels.isEmpty()) {
            AppPrefs.loadNativeModelsCache(this)?.takeIf { it.models.isNotEmpty() }?.let {
                nativeModels = it.models
                nativeModelsLoadedAt = it.savedAt
            }
        }
    }

    private fun currentNativeSelectedId(models: List<NativeModelOption>): String = when {
        nativeSelectedModelId.isNotBlank() && models.any {
            it.id == nativeSelectedModelId || it.name == nativeSelectedModelId || it.displayName == nativeSelectedModelId
        } -> nativeSelectedModelId
        nativeSelectedModelName.isNotBlank() -> nativeSelectedModelName
        currentModelName.isNotBlank() -> currentModelName
        else -> models.first().id
    }

    private fun handleWebModels(raw: String) {
        val parsed = NativeModelMenu.parseWebModels(raw)
        if (parsed == null || parsed.isEmpty()) return
        val changed = parsed != nativeWebModels
        nativeWebModels = parsed
        nativeWebModelsLoadedAt = System.currentTimeMillis()
        AppPrefs.saveWebModelsCache(this, parsed)
        if (changed) {
            if (NativeModelMenu.isModelMenuShowing()) {
                val merged = mergedNativeModels()
                NativeModelMenu.refreshModelMenuInPlace(merged, currentNativeSelectedId(merged)) {
                    handleNativeModelSelected(it)
                }
            } else if (nativePendingShowMenu) {
                showNativeModelMenuNow()
            }
        }
    }

    private fun showNativeModelMenu() {
        if (isFinishing || isDestroyed) return
        nativeMenuRequestedAt = SystemClock.uptimeMillis()
        hydrateModelCache()
        val models = mergedNativeModels()
        val hadCache = models.isNotEmpty()
        if (hadCache) {
            showNativeModelMenuNow()
        }
        val now = System.currentTimeMillis()
        val webStale = nativeWebModels.isEmpty() || now - nativeWebModelsLoadedAt > 15 * 60 * 1000L
        val pcStale = nativeModels.isEmpty() || now - nativeModelsLoadedAt > 15 * 60 * 1000L
        if (webStale) requestWebModelsHarvest()
        if (pcStale && !nativeModelsLoading) {
            nativeModelsLoading = true
            if (!hadCache) nativePendingShowMenu = true
            BridgeClient.requestModels(this) { json ->
                val run = Runnable {
                    nativeModelsLoading = false
                    val pending = nativePendingShowMenu
                    nativePendingShowMenu = false
                    if (isFinishing || isDestroyed) return@Runnable
                    val parsed = NativeModelMenu.parseModels(json)
                    if (parsed != null && parsed.isNotEmpty()) {
                        nativeModels = parsed
                        nativeModelsLoadedAt = System.currentTimeMillis()
                        AppPrefs.saveNativeModelsCache(this, parsed)
                        val merged = mergedNativeModels()
                        if (NativeModelMenu.isModelMenuShowing()) {
                            NativeModelMenu.refreshModelMenuInPlace(merged, currentNativeSelectedId(merged)) {
                                handleNativeModelSelected(it)
                            }
                        } else if (pending) {
                            showNativeModelMenuNow()
                        }
                    } else if (!hadCache && pending) {
                        Toast.makeText(this, "Unable to load models from PC", Toast.LENGTH_SHORT).show()
                    }
                }
                if (Looper.myLooper() == Looper.getMainLooper()) run.run() else uiHandler.post(run)
            }
        }
    }

    private fun showNativeModelMenuNow() {
        if (isFinishing || isDestroyed || !::chatModelPill.isInitialized) return
        nativeMenuRequestedAt = 0L
        val models = mergedNativeModels()
        if (models.isEmpty()) return
        if (::chatModelArrow.isInitialized) {
            chatModelArrow.animate().cancel()
            chatModelArrow.animate().rotation(180f).setDuration(160L).start()
        }
        NativeModelMenu.onAllDismissed = {
            if (::chatModelArrow.isInitialized) {
                chatModelArrow.post {
                    if (!NativeModelMenu.isShowing()) {
                        chatModelArrow.animate().cancel()
                        chatModelArrow.animate().rotation(0f).setDuration(160L).start()
                    }
                }
            }
        }
        NativeModelMenu.showModelMenu(
            this,
            chatModelPill,
            currentDark,
            models,
            currentNativeSelectedId(models),
            nativeSelectedThinkingId,
            onModelSelected = { model -> handleNativeModelSelected(model) },
            onViewUsage = { showNativeUsagePopup() }
        )
    }

    private fun handleNativeModelSelected(model: NativeModelOption) {
        if (model.thinkingLevels.isEmpty()) {
            applyNativeModelSelection(model, null)
            return
        }
        val levelIds = model.thinkingLevels.map { it.id }
        val levelId = when {
            nativeSelectedModelId == model.id && nativeSelectedThinkingId in levelIds -> nativeSelectedThinkingId
            model.defaultThinkingLevel in levelIds -> model.defaultThinkingLevel
            else -> model.thinkingLevels.last().id
        }
        NativeModelMenu.showThinkingMenu(this, chatModelPill, currentDark, model, levelId) { level ->
            applyNativeModelSelection(model, level)
        }
    }

    private fun applyNativeModelSelection(model: NativeModelOption, level: NativeThinkingLevel?) {
        nativeModelUserSelected = true
        nativeSelectedModelId = model.id
        val name = model.displayName.ifBlank { model.name }
        nativeSelectedModelName = name
        nativeSelectedThinkingId = level?.id ?: ""
        val label = if (level != null) "$name ${level.label}" else name
        currentModelName = label
        if (::chatModelText.isInitialized) chatModelText.text = formatModelPillLabel(label)
        WebViewHolder.postToAppFrame(JSONObject().apply {
            put("cmd", "selectNativeModel")
            put("id", model.id)
            put("name", model.name)
            put("displayName", model.displayName)
            put("thinkingLevel", level?.id ?: "")
            put("thinkingLevelLabel", level?.label ?: "")
        })
    }

    private fun showNativeUsagePopup() {
        if (isFinishing || isDestroyed || !::chatModelPill.isInitialized) return
        NativeModelMenu.showUsagePopup(this, chatModelPill, currentDark, null, loading = true, error = false)
        BridgeClient.requestUsage(this) { json ->
            val run = Runnable {
                if (isFinishing || isDestroyed) return@Runnable
                val parsed = NativeModelMenu.parseUsage(json)
                if (json == null || parsed == null) {
                    NativeModelMenu.showUsagePopup(this, chatModelPill, currentDark, null, loading = false, error = true)
                } else {
                    NativeModelMenu.showUsagePopup(this, chatModelPill, currentDark, parsed, loading = false, error = false)
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) run.run() else uiHandler.post(run)
        }
    }

    private fun showNativePermissionSettings() {
        val cid = if (::conversationOverlay.isInitialized) conversationOverlay.currentConversationId() else ""
        PermissionSettingsDialog.show(this, ShellPalette.of(false), PermissionSettingsDialog.Callbacks(
            currentPreset = { currentPermissionPreset },
            onSelectPreset = { picked ->
                currentPermissionPreset = picked
                updatePermissionButtonDesc()
                if (::conversationOverlay.isInitialized) conversationOverlay.applyPermissionPreset(picked)
                if (!WebViewHolder.postToAppFrame(JSONObject().put("cmd", "setPermissionPreset").put("value", picked))) {
                    Toast.makeText(this, "Could not change permission preset", Toast.LENGTH_SHORT).show()
                }
            },
            loadInsights = { cb -> BridgeClient.requestSessionInsights(applicationContext, cid) { res -> cb(res) } }
        ))
    }

    private fun updatePermissionButtonDesc() {
        if (::chatPermissionsBtn.isInitialized) {
            chatPermissionsBtn.contentDescription = "Permissions \u00B7 $currentPermissionPreset"
        }
    }

    private fun openAppSystemSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", packageName, null)
                }
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to open app system settings", e)
        }
    }

    private fun dismissFilePreviewDialog() {
        filePreviewDialog?.let { runCatching { it.dismiss() } }
        filePreviewDialog = null
    }

    private fun showFilePreviewDialog(
        file: JSONObject,
        loading: Boolean = false,
        error: String? = null,
        bitmap: Bitmap? = null,
        sizeBytes: Long = 0L,
        mime: String = "",
        onRetry: (() -> Unit)? = null,
        onDownload: (() -> Unit)? = null
    ) {
        dismissFilePreviewDialog()
        filePreviewDialog = FilePreviewDialog.show(
            context = this,
            palette = ShellPalette.of(false),
            file = file,
            loading = loading,
            error = error,
            bitmap = bitmap,
            sizeBytes = sizeBytes,
            mime = mime,
            onRetry = onRetry,
            onDownload = onDownload
        )
    }

    private fun showFilePreviewNative(uri: String, name: String, added: Int, removed: Int, cwd: String = "") {
        pendingFilePreviewTimeout?.let { uiHandler.removeCallbacks(it) }
        pendingFilePreviewTimeout = null
        pendingFilePreviewReqId = ""
        pendingFilePreviewUri = uri
        pendingFilePreviewName = name
        filePreviewCwd = cwd
        val token = ++filePreviewSeq
        val safeName = name.trim().ifBlank { uri.substringAfterLast('/').ifBlank { "File" } }
        val isImage = FileDownloadManager.isImageName(safeName)
        val cached = if (uri.isNotBlank()) PreloadCacheStore.loadFilePreviewCache(this, uri) else null
        val cachedKind = cached?.optString("kind", "")?.trim()?.lowercase().orEmpty()
        val cachedText = cached?.optString("text", "").orEmpty()
        val cachedMime = cached?.optString("mime", "")?.trim().orEmpty()
        val cachedSize = cached?.optLong("size", 0L) ?: 0L
        val file = JSONObject()
            .put("uri", uri)
            .put("name", safeName)
            .put("added", added)
            .put("removed", removed)
        if (cached != null) {
            val cachedName = cached.optString("name", "").trim().ifBlank { safeName }
            file.put("name", cachedName)
            file.put("added", cached.optInt("added", added))
            file.put("removed", cached.optInt("removed", removed))
        }
        val downloadAction: (() -> Unit)? = if (uri.isNotBlank()) {
            { startFileDownload(uri, safeName, cwd, cachedSize) }
        } else null

        if (cachedText.isNotBlank() && cachedKind != "image") {
            file.put("text", cachedText)
            val showMime = cachedMime.ifBlank { FileDownloadManager.guessMime(safeName) }
            showFilePreviewDialog(
                file = file,
                sizeBytes = cachedSize,
                mime = showMime,
                onDownload = downloadAction
            )
            return
        }
        if (isImage && uri.isNotBlank()) {
            val cachedBitmap = PreloadCacheStore.loadFilePreviewBitmap(this, uri)
            if (cachedBitmap != null) {
                val showMime = cachedMime.ifBlank { FileDownloadManager.guessMime(safeName) }
                showFilePreviewDialog(
                    file = file,
                    bitmap = cachedBitmap,
                    sizeBytes = cachedSize,
                    mime = showMime,
                    onDownload = downloadAction
                )
                return
            }
        }
        if (BridgeClient.isConfigured(this) && uri.isNotBlank()) {
            val retry: () -> Unit = { showFilePreviewNative(uri, safeName, added, removed, cwd) }
            showFilePreviewDialog(file = file, loading = true, onRetry = retry)
            Thread { fetchFilePreviewFromBridge(token, uri, safeName, added, removed, cwd, isImage) }.start()
        } else {
            requestNativeFilePreview(uri, safeName, added, removed)
        }
    }

    private fun fetchFilePreviewFromBridge(
        token: Int,
        uri: String,
        name: String,
        added: Int,
        removed: Int,
        cwd: String,
        isImage: Boolean
    ) {
        val baseFile = JSONObject()
            .put("uri", uri)
            .put("name", name)
            .put("added", added)
            .put("removed", removed)
        try {
            val stat = BridgeClient.fetchFileStat(applicationContext, uri, cwd, if (::conversationOverlay.isInitialized) conversationOverlay.currentConversationId().ifBlank { null } else null)
            if (!stat.optBoolean("ok", true)) {
                throw BridgeException("server", stat.optString("error", "stat_failed"))
            }
            val exists = stat.optBoolean("exists", false)
            val isFile = stat.optBoolean("is_file", false)
            if (!exists || !isFile) {
                if (token != filePreviewSeq) return
                uiHandler.post {
                    if (token != filePreviewSeq) return@post
                    val err = if (!exists) {
                        "This file could not be found on the connected computer."
                    } else {
                        "This path is not a file."
                    }
                    showFilePreviewDialog(
                        file = baseFile,
                        error = err,
                        onRetry = { showFilePreviewNative(uri, name, added, removed, cwd) }
                    )
                }
                return
            }
            val size = stat.optLong("size", 0L).coerceAtLeast(0L)
            val remoteName = stat.optString("name", "").trim().ifBlank { name }
            val mime = FileDownloadManager.guessMime(remoteName)
            val displayFile = JSONObject()
                .put("uri", uri)
                .put("name", remoteName)
                .put("added", added)
                .put("removed", removed)
            val limit = if (isImage) BridgeClient.IMAGE_INLINE_MAX_BYTES else BridgeClient.TEXT_INLINE_MAX_BYTES
            if (size > limit) {
                if (token != filePreviewSeq) return
                uiHandler.post {
                    if (token != filePreviewSeq) return@post
                    dismissFilePreviewDialog()
                    val sizeLabel = FilePreviewDialog.formatSize(size).ifBlank { "$size bytes" }
                    val limitLabel = if (isImage) "10 MB" else "1 MB"
                    ShellDialog.showConfirm(
                        context = this@MainActivity,
                        palette = ShellPalette.of(false),
                        title = "Download file?",
                        message = "\"$remoteName\" is $sizeLabel, which is larger than the $limitLabel inline preview limit. Download it to Downloads/Antigravity?",
                        positiveLabel = "Download",
                        negativeLabel = "Cancel",
                        isDestructive = false
                    ) {
                        startFileDownload(uri, remoteName, cwd, size)
                    }
                }
                return
            }
            val maxInlineBytes = if (isImage) {
                BridgeClient.IMAGE_INLINE_MAX_BYTES.toInt()
            } else {
                BridgeClient.TEXT_INLINE_MAX_BYTES.toInt()
            }
            val bytes = BridgeClient.fetchFileBytes(
                context = applicationContext,
                path = uri,
                cwd = cwd,
                    conversationId = if (::conversationOverlay.isInitialized) conversationOverlay.currentConversationId().ifBlank { null } else null,
                maxBytes = maxInlineBytes,
                readTimeoutMs = 15000
            )
            if (token != filePreviewSeq) return
            val actualSize = if (bytes.isNotEmpty()) bytes.size.toLong() else size
            if (isImage) {
                PreloadCacheStore.saveFilePreviewBytes(applicationContext, uri, remoteName, added, removed, mime, bytes)
                val bmp = PreloadCacheStore.decodeBitmapBytes(bytes, 2048)
                if (token != filePreviewSeq) return
                uiHandler.post {
                    if (token != filePreviewSeq) return@post
                    showFilePreviewDialog(
                        file = displayFile,
                        error = if (bmp == null) "Could not decode this image for preview." else null,
                        bitmap = bmp,
                        sizeBytes = actualSize,
                        mime = mime,
                        onRetry = { showFilePreviewNative(uri, remoteName, added, removed, cwd) },
                        onDownload = { startFileDownload(uri, remoteName, cwd, actualSize) }
                    )
                }
            } else {
                var binary = false
                val scanLen = minOf(bytes.size, 4096)
                for (i in 0 until scanLen) {
                    if (bytes[i] == 0.toByte()) {
                        binary = true
                        break
                    }
                }
                if (binary) {
                    if (token != filePreviewSeq) return
                    uiHandler.post {
                        if (token != filePreviewSeq) return@post
                        showFilePreviewDialog(
                            file = displayFile,
                            error = "This binary file cannot be previewed inline. Download it to view it.",
                            sizeBytes = actualSize,
                            mime = mime,
                            onRetry = { showFilePreviewNative(uri, remoteName, added, removed, cwd) },
                            onDownload = { startFileDownload(uri, remoteName, cwd, actualSize) }
                        )
                    }
                    return
                }
                val text = bytes.toString(Charsets.UTF_8)
                PreloadCacheStore.saveFilePreviewCache(applicationContext, uri, remoteName, added, removed, text)
                if (token != filePreviewSeq) return
                uiHandler.post {
                    if (token != filePreviewSeq) return@post
                    displayFile.put("text", text)
                    showFilePreviewDialog(
                        file = displayFile,
                        sizeBytes = actualSize,
                        mime = mime,
                        onRetry = { showFilePreviewNative(uri, remoteName, added, removed, cwd) },
                        onDownload = { startFileDownload(uri, remoteName, cwd, actualSize) }
                    )
                }
            }
        } catch (e: BridgeException) {
            if (token != filePreviewSeq) return
            if (e.code == "unsupported") {
                uiHandler.post {
                    if (token != filePreviewSeq) return@post
                    requestNativeFilePreview(uri, name, added, removed)
                }
                return
            }
            uiHandler.post {
                if (token != filePreviewSeq) return@post
                val msg = when (e.code) {
                    "unauthorized" -> "The PC bridge rejected the request. Reconnect the bridge and try again."
                    "offline" -> "Could not reach the connected computer."
                    "too_large" -> "This file is too large to preview inline."
                    else -> "Could not load this file (${e.code})."
                }
                showFilePreviewDialog(
                    file = baseFile,
                    error = msg,
                    onRetry = { showFilePreviewNative(uri, name, added, removed, cwd) },
                    onDownload = if (uri.isNotBlank()) {
                        { startFileDownload(uri, name, cwd, 0L) }
                    } else null
                )
            }
        } catch (e: Exception) {
            if (token != filePreviewSeq) return
            uiHandler.post {
                if (token != filePreviewSeq) return@post
                showFilePreviewDialog(
                    file = baseFile,
                    error = "Could not load this file.",
                    onRetry = { showFilePreviewNative(uri, name, added, removed, cwd) },
                    onDownload = if (uri.isNotBlank()) {
                        { startFileDownload(uri, name, cwd, 0L) }
                    } else null
                )
            }
        }
    }

    private fun startFileDownload(uri: String, name: String, cwd: String, knownSize: Long = 0L) {
        if (uri.isBlank()) {
            Toast.makeText(this, "No file path is available", Toast.LENGTH_SHORT).show()
            return
        }
        if (!BridgeClient.isConfigured(this)) {
            Toast.makeText(this, "Connect to your PC to download this file", Toast.LENGTH_SHORT).show()
            return
        }
        val safeName = name.trim().ifBlank { uri.substringAfterLast('/').ifBlank { "file" } }
        val sizeLabel = FilePreviewDialog.formatSize(knownSize)
        Toast.makeText(
            this,
            if (sizeLabel.isNotBlank()) "Downloading $sizeLabel…" else "Downloading…",
            Toast.LENGTH_SHORT
        ).show()
        Thread {
            try {
                val bytes = BridgeClient.fetchFileBytes(
                    context = applicationContext,
                    path = uri,
                    cwd = cwd,
                    conversationId = if (::conversationOverlay.isInitialized) conversationOverlay.currentConversationId().ifBlank { null } else null,
                    maxBytes = BridgeClient.DOWNLOAD_MAX_BYTES.toInt(),
                    readTimeoutMs = 30000
                )
                val mime = FileDownloadManager.guessMime(safeName)
                uiHandler.post { saveDownloadedToPublic(safeName, mime, bytes) }
            } catch (e: BridgeException) {
                uiHandler.post {
                    val msg = when (e.code) {
                        "too_large" -> "File is too large to download (max 64 MB)"
                        "unsupported" -> "Downloading requires the updated PC bridge"
                        "unauthorized" -> "PC bridge is not authorized"
                        "offline" -> "Could not reach the connected computer"
                        else -> "Download failed (${e.code})"
                    }
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                uiHandler.post {
                    Toast.makeText(this@MainActivity, "Download failed", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun saveDownloadedToPublic(name: String, mime: String, bytes: ByteArray) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && !FileDownloadManager.hasLegacyStoragePermission(this)) {
            pendingLegacyStorageRetry = { saveDownloadedToPublic(name, mime, bytes) }
            legacyStoragePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        val entry = FileDownloadManager.saveToPublicDownloads(this, name, mime, bytes)
        if (entry != null) {
            Toast.makeText(this, "Saved to Download/Antigravity/${entry.displayName}", Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(this, "Could not save to Downloads/Antigravity", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestNativeFilePreview(uri: String, name: String, added: Int, removed: Int) {
        pendingFilePreviewTimeout?.let { uiHandler.removeCallbacks(it) }
        pendingFilePreviewTimeout = null
        val reqId = "fp_${SystemClock.uptimeMillis()}_${++filePreviewSeq}"
        pendingFilePreviewReqId = reqId
        pendingFilePreviewUri = uri
        pendingFilePreviewName = name
        val file = JSONObject()
            .put("uri", uri)
            .put("name", name)
            .put("added", added)
            .put("removed", removed)
        val retry: () -> Unit = { requestNativeFilePreview(uri, name, added, removed) }
        showFilePreviewDialog(file = file, loading = true, onRetry = retry)
        val cmd = JSONObject()
            .put("cmd", "openFilePreview")
            .put("requestId", reqId)
            .put("uri", uri)
            .put("name", name)
            .put("added", added)
            .put("removed", removed)
        val download: (() -> Unit)? = if (uri.isNotBlank() && BridgeClient.isConfigured(this)) {
            { startFileDownload(uri, name, filePreviewCwd, 0L) }
        } else null
        if (!WebViewHolder.postToAppFrame(cmd)) {
            showFilePreviewDialog(
                file = file,
                error = "Open the conversation to load the file preview.",
                onRetry = retry,
                onDownload = download
            )
            return
        }
        val timeout = Runnable {
            pendingFilePreviewTimeout = null
            if (pendingFilePreviewReqId == reqId) {
                pendingFilePreviewReqId = ""
                showFilePreviewDialog(
                    file = file,
                    error = "File preview timed out. Retry or download the file.",
                    onRetry = retry,
                    onDownload = download
                )
            }
        }
        pendingFilePreviewTimeout = timeout
        uiHandler.postDelayed(timeout, 3400L)
    }

    private fun handleFilePreviewResponse(raw: String) {
        val obj = try {
            JSONObject(raw)
        } catch (_: Exception) {
            return
        }
        val uri = obj.optString("uri", "").trim()
        val name = obj.optString("name", "").trim()
        val added = obj.optInt("added", 0)
        val removed = obj.optInt("removed", 0)
        val text = obj.optString("text", "")
        val reqId = obj.optString("requestId", "").trim()
        val matchesPending = reqId.isNotEmpty() && reqId == pendingFilePreviewReqId
        val matchesUri = uri.isNotEmpty() && uri == pendingFilePreviewUri
        if (!matchesPending && !matchesUri) return
        pendingFilePreviewTimeout?.let { uiHandler.removeCallbacks(it) }
        pendingFilePreviewTimeout = null
        pendingFilePreviewReqId = ""
        if (text.isNotBlank() && uri.isNotEmpty()) {
            Thread {
                PreloadCacheStore.saveFilePreviewCache(applicationContext, uri, name, added, removed, text)
            }.start()
        }
        if (text.isBlank()) return
        val displayName = name.ifBlank { pendingFilePreviewName }
        val file = JSONObject()
            .put("uri", uri)
            .put("name", displayName)
            .put("added", added)
            .put("removed", removed)
            .put("text", text)
        val sizeBytes = text.toByteArray(Charsets.UTF_8).size.toLong()
        val retry: () -> Unit = { showFilePreviewNative(uri, displayName, added, removed, filePreviewCwd) }
        val download: (() -> Unit)? = if (uri.isNotBlank() && BridgeClient.isConfigured(this)) {
            { startFileDownload(uri, displayName, filePreviewCwd, sizeBytes) }
        } else null
        showFilePreviewDialog(
            file = file,
            sizeBytes = sizeBytes,
            mime = FileDownloadManager.guessMime(displayName),
            onRetry = retry,
            onDownload = download
        )
    }

    private fun showNavBarAnimated() {
        if (!::navBar.isInitialized) return
        if (::sharedBottomFog.isInitialized) {
            sharedBottomFog.visibility = if (currentTab == ShellTab.MEOW) View.GONE else View.VISIBLE
        }
        if (navBarShown && navBar.visibility == View.VISIBLE) return
        navBarShown = true
        navBar.animate().cancel()
        navBar.alpha = 1f
        navBar.translationY = (dp(108) + insetBarsBottom).toFloat()
        navBar.visibility = View.VISIBLE
        navBar.animate()
            .withLayer()
            .translationY(0f)
            .setDuration(260L)
            .setInterpolator(android.view.animation.OvershootInterpolator(0.85f))
            .start()
    }

    private fun hideNavBarAnimated() {
        if (!::navBar.isInitialized) return
        if (::sharedBottomFog.isInitialized) {
            sharedBottomFog.visibility = View.GONE
        }
        if (!navBarShown && navBar.visibility != View.VISIBLE) return
        navBarShown = false
        navBar.animate().cancel()
        navBar.animate()
            .withLayer()
            .translationY((dp(108) + insetBarsBottom).toFloat())
            .setDuration(150L)
            .setInterpolator(android.view.animation.AccelerateInterpolator(1.4f))
            .withEndAction {
                if (!navBarShown) {
                    navBar.visibility = View.GONE
                    navBar.translationY = 0f
                }
            }
            .start()
    }

    private fun bottomFogGradient(isDark: Boolean): GradientDrawable {
        val base = if (isDark) 0x00131314 else 0x00FFFFFF
        val colors = intArrayOf(
            base,
            (0x26 shl 24) or base,
            (0x6B shl 24) or base,
            (0xC2 shl 24) or base,
            (0xFF shl 24) or base
        )
        return GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, colors)
    }

    private fun chatTopBarGradient(isDark: Boolean): android.graphics.drawable.Drawable {
        // Lighter, more transparent top mist starting at y=0 so text softly peeks through.
        val base = if (isDark) 0x00131314 else 0x00FFFFFF
        val colors = intArrayOf(
            (0xB8 shl 24) or base,
            (0x7A shl 24) or base,
            (0x2E shl 24) or base,
            (0x0A shl 24) or base,
            base
        )
        val stops = floatArrayOf(0f, 0.22f, 0.52f, 0.78f, 1f)
        return object : android.graphics.drawable.Drawable() {
            private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            override fun draw(canvas: android.graphics.Canvas) {
                val b = bounds
                if (b.width() <= 0 || b.height() <= 0) return
                paint.shader = android.graphics.LinearGradient(
                    0f, b.top.toFloat(), 0f, b.bottom.toFloat(),
                    colors, stops, android.graphics.Shader.TileMode.CLAMP
                )
                canvas.drawRect(b, paint)
            }
            override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
            override fun setColorFilter(cf: android.graphics.ColorFilter?) { paint.colorFilter = cf; invalidateSelf() }
            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
        }
    }

    private fun formatModelPillLabel(raw: String): CharSequence {
        val cleaned = raw.trim()
            .replace(Regex("^gemini\\s+", RegexOption.IGNORE_CASE), "")
            .trim()
        val levelRegex = Regex("^(.*?)\\s+(Minimal|Low|Medium|High|XHigh|Max|Off)$", RegexOption.IGNORE_CASE)
        val match = levelRegex.matchEntire(cleaned)
        if (match == null) {
            return cleaned.ifBlank { raw }
        }
        val core = match.groupValues[1].trim()
        val level = match.groupValues[2].trim()
        val palette = ShellPalette.of(currentDark)
        val sb = SpannableStringBuilder()
        sb.append(core)
        val start = sb.length
        sb.append(" ").append(level)
        sb.setSpan(
            ForegroundColorSpan(palette.textSecondary),
            start,
            sb.length,
            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        sb.setSpan(
            android.text.style.TypefaceSpan("sans-serif"),
            start,
            sb.length,
            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        sb.setSpan(
            android.text.style.StyleSpan(Typeface.NORMAL),
            start,
            sb.length,
            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        return sb
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun roundedDrawable(color: Int, cornerRadiusPx: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = cornerRadiusPx
        }
    private fun showComposerPlusMenu() {
        val items = arrayOf("Photos", "Folder", "Browser", "Drive")
        AlertDialog.Builder(this).setTitle("Add context").setItems(items) { _, which ->
            when (which) {
                0 -> launchPhotoGalleryPicker()
                1 -> {
                    val i = Intent(Intent.ACTION_GET_CONTENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    try { attachmentPickerLauncher.launch(Intent.createChooser(i, "Select file")) } catch (_: Exception) { Toast.makeText(this, "No file manager available", Toast.LENGTH_SHORT).show() }
                }
                2 -> showComposerBrowserDialog()
                3 -> Toast.makeText(this, "Google Drive picker is coming soon", Toast.LENGTH_SHORT).show()
            }
        }.show()
    }

    private fun launchPhotoGalleryPicker() {
        try {
            if (ActivityResultContracts.PickVisualMedia.isPhotoPickerAvailable(this)) {
                photoPickerLauncher.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                )
                return
            }
        } catch (_: Exception) {}
        try {
            val pickIntent = Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI).apply {
                type = "image/*"
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
            attachmentPickerLauncher.launch(pickIntent)
            return
        } catch (_: Exception) {}
        val fallback = Intent(Intent.ACTION_GET_CONTENT)
            .setType("image/*")
            .addCategory(Intent.CATEGORY_OPENABLE)
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        try {
            attachmentPickerLauncher.launch(Intent.createChooser(fallback, "Select photo"))
        } catch (_: Exception) {
            Toast.makeText(this, "No photo picker available", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showComposerBrowserDialog() {
        val input = EditText(this).apply { hint = "Enter URL or web task"; setSingleLine(); setPadding(48, 24, 48, 12) }
        AlertDialog.Builder(this).setTitle("Browser").setView(input)
            .setPositiveButton("Open") { _, _ ->
                val text = input.text?.toString()?.trim().orEmpty()
                if (text.isEmpty()) {
                    if (::conversationOverlay.isInitialized) conversationOverlay.insertComposerText("/browser ", true)
                } else if (text.startsWith("http://", true) || text.startsWith("https://", true)) {
                    try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(text))) } catch (_: Exception) { Toast.makeText(this, "No browser available", Toast.LENGTH_SHORT).show() }
                } else {
                    if (::conversationOverlay.isInitialized) conversationOverlay.insertComposerText("/browser " + text + " ", true)
                }
            }.setNegativeButton("Cancel", null).show()
    }
    private class AttachmentTooLargeException : Exception()

    private data class EncodedAttachment(val name: String, val mime: String, val bytes: ByteArray)

    private fun guessAttachmentMime(name: String): String =
        AttachmentUtils.guessMimeFromName(name)

    private fun readAttachmentBytesLimited(uri: Uri, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(32 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n == 0) continue
                if (out.size() + n > limit) throw AttachmentTooLargeException()
                out.write(buf, 0, n)
            }
        } ?: throw IllegalStateException("empty")
        return out.toByteArray()
    }

    private fun compressAttachmentImage(uri: Uri): ByteArray? {
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return null
            val maxDim = 2048
            var sample = 1
            while (maxOf(w, h) / sample > maxDim) sample *= 2
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            } ?: return null
            var out = decoded
            if (maxOf(decoded.width, decoded.height) > maxDim) {
                val ratio = maxDim.toFloat() / maxOf(decoded.width, decoded.height).toFloat()
                val nw = (decoded.width * ratio).toInt().coerceAtLeast(1)
                val nh = (decoded.height * ratio).toInt().coerceAtLeast(1)
                out = Bitmap.createScaledBitmap(decoded, nw, nh, true)
                if (out !== decoded) decoded.recycle()
            }
            val baos = ByteArrayOutputStream()
            out.compress(Bitmap.CompressFormat.JPEG, 84, baos)
            if (baos.size() > 2_600_000) {
                baos.reset()
                out.compress(Bitmap.CompressFormat.JPEG, 72, baos)
            }
            if (baos.size() > 3_200_000) {
                baos.reset()
                out.compress(Bitmap.CompressFormat.JPEG, 60, baos)
            }
            out.recycle()
            if (baos.size() > MAX_ATTACH_BYTES) throw AttachmentTooLargeException()
            return baos.toByteArray()
        } catch (_: AttachmentTooLargeException) {
            throw AttachmentTooLargeException()
        } catch (_: OutOfMemoryError) {
            return null
        } catch (_: Exception) {
            return null
        }
    }

    private fun encodeAttachment(uri: Uri): EncodedAttachment {
        val cr = contentResolver
        var name = "file"
        var sizeHint = -1L
        try {
            cr.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null, null, null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (ni >= 0) c.getString(ni)?.takeIf { it.isNotBlank() }?.let { name = it }
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (si >= 0 && !c.isNull(si)) sizeHint = c.getLong(si)
                }
            }
        } catch (_: Exception) {}
        if (name == "file") {
            name = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "file"
        }
        val mime = cr.getType(uri)?.takeIf { it.isNotBlank() } ?: guessAttachmentMime(name)
        if (AttachmentUtils.isImageMime(mime) && !mime.equals("image/gif", true)) {
            val bytes = compressAttachmentImage(uri) ?: readAttachmentBytesLimited(uri, MAX_ATTACH_BYTES)
            val finalMime = if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) "image/jpeg" else mime
            val finalName = AttachmentUtils.normalizeFileNameForMime(name, finalMime, "image")
            return EncodedAttachment(finalName, finalMime, bytes)
        }
        if (sizeHint > MAX_ATTACH_BYTES) throw AttachmentTooLargeException()
        val bytes = readAttachmentBytesLimited(uri, MAX_ATTACH_BYTES)
        val finalName = AttachmentUtils.normalizeFileNameForMime(name, mime, "file")
        return EncodedAttachment(finalName, mime, bytes)
    }

    private fun decodeAttachmentThumbnail(bytes: ByteArray, targetPx: Int = 96): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return null
            var sample = 1
            while (maxOf(w, h) / (sample * 2) >= targetPx) sample *= 2
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    private fun attachPickedUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val remaining = MAX_ATTACH_FILES - attachedComposerItems.size
        if (remaining <= 0) {
            Toast.makeText(this, "Up to $MAX_ATTACH_FILES attachments", Toast.LENGTH_SHORT).show()
            return
        }
        if (uris.size > remaining) {
            Toast.makeText(this, "Up to $MAX_ATTACH_FILES attachments (extra items skipped)", Toast.LENGTH_SHORT).show()
        }
        val limited = uris.take(remaining)
        val requestId = "att:" + (++attachSeq)
        if (::conversationOverlay.isInitialized) conversationOverlay.setAttachmentLoading("Attaching…")
        Toast.makeText(this, "Preparing attachments…", Toast.LENGTH_SHORT).show()
        Thread {
            val files = JSONArray()
            val batchItems = ArrayList<ComposerAttachmentItem>()
            var totalBytes = 0
            var tooLarge = false
            var failed = false
            for ((idx, uri) in limited.withIndex()) {
                val enc = try {
                    encodeAttachment(uri)
                } catch (_: AttachmentTooLargeException) {
                    tooLarge = true
                    null
                } catch (_: Exception) {
                    failed = true
                    null
                }
                if (enc == null) continue
                if (totalBytes + enc.bytes.size > MAX_TOTAL_ATTACH_BYTES) {
                    tooLarge = true
                    break
                }
                totalBytes += enc.bytes.size
                val isImg = AttachmentUtils.isImageMime(enc.mime)
                val thumb = if (isImg) decodeAttachmentThumbnail(enc.bytes, 192) else null
                batchItems.add(
                    ComposerAttachmentItem(
                        id = "$requestId:$idx",
                        name = enc.name,
                        mime = enc.mime,
                        isImage = isImg,
                        thumbnail = thumb,
                        fullImageBytes = if (isImg) enc.bytes else null
                    )
                )
                val b64 = Base64.encodeToString(enc.bytes, Base64.NO_WRAP)
                files.put(
                    JSONObject().put("name", enc.name).put("mime", enc.mime).put("base64", b64)
                )
            }
            if (files.length() == 0) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (::conversationOverlay.isInitialized) conversationOverlay.setAttachments(attachedComposerItems)
                    val msg = if (tooLarge) {
                        "File is too large (max ${MAX_ATTACH_BYTES / (1024 * 1024)} MB)"
                    } else {
                        "Could not read selected file"
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
                return@Thread
            }
            val first = files.optJSONObject(0)
            val firstItem = batchItems.firstOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (tooLarge) {
                    Toast.makeText(this, "Some files were skipped (size limit)", Toast.LENGTH_SHORT).show()
                } else if (failed) {
                    Toast.makeText(this, "Some files could not be read", Toast.LENGTH_SHORT).show()
                }
                lastAttachLabel = first?.optString("name", "").orEmpty().trim()
                if (firstItem != null) lastAttachThumbnail = firstItem.thumbnail
                val cmd = JSONObject()
                    .put("cmd", "attachPickedFile")
                    .put("requestId", requestId)
                    .put("name", lastAttachLabel.ifEmpty { "file" })
                    .put("mime", first?.optString("mime", "application/octet-stream") ?: "application/octet-stream")
                    .put("base64", first?.optString("base64", "") ?: "")
                    .put("files", files)
                pendingAttachBatches[requestId] = batchItems
                if (!WebViewHolder.postToAppFrame(cmd)) {
                    pendingAttachBatches.remove(requestId)
                    if (::conversationOverlay.isInitialized) conversationOverlay.setAttachments(attachedComposerItems)
                    Toast.makeText(this, "Could not attach file", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun handleAttachActionAck(raw: String): Boolean {
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return false
        val action = obj.optString("action", "").trim()
        if (action != "attachFile" && action != "clearAttachments" && action != "removeAttachmentAt") return false
        val ok = obj.optBoolean("ok", false)
        val count = obj.optInt("count", 0).coerceAtLeast(0)
        val reason = obj.optString("reason", "").trim()
        val reqId = obj.optString("requestId", "").trim()
        if (action == "attachFile") {
            if (ok) {
                val batch = pendingAttachBatches.remove(reqId)
                if (!batch.isNullOrEmpty()) {
                    for (item in batch) {
                        if (attachedComposerItems.size >= MAX_ATTACH_FILES) break
                        attachedComposerItems.add(item)
                    }
                }
                if (::conversationOverlay.isInitialized) {
                    if (attachedComposerItems.isNotEmpty()) {
                        conversationOverlay.setAttachments(attachedComposerItems)
                    } else {
                        conversationOverlay.setAttachedCount(count, if (count == 1) lastAttachLabel else null)
                    }
                }
            } else {
                pendingAttachBatches.remove(reqId)
                if (::conversationOverlay.isInitialized) conversationOverlay.setAttachments(attachedComposerItems)
                val msg = when (reason) {
                    "empty_file" -> "The selected file was empty"
                    "datatransfer_unsupported" -> "Attachments are not supported on this page"
                    "file_input_missing" -> "Could not find the attachment control"
                    "attachment_timeout" -> "Attachment did not finish in time"
                    "attach_failed" -> "Could not attach file"
                    else -> "Could not attach file" + if (reason.isNotBlank()) " ($reason)" else ""
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        } else if (action == "clearAttachments") {
            if (ok) {
                attachedComposerItems.clear()
                pendingAttachBatches.clear()
                if (::conversationOverlay.isInitialized) conversationOverlay.setAttachments(emptyList())
            } else {
                Toast.makeText(this, "Could not remove attachment", Toast.LENGTH_SHORT).show()
            }
        } else {
            if (ok && count == 0) {
                attachedComposerItems.clear()
                if (::conversationOverlay.isInitialized) conversationOverlay.setAttachments(emptyList())
            } else if (::conversationOverlay.isInitialized) {
                conversationOverlay.setAttachments(attachedComposerItems)
            }
        }
        return true
    }
    @SuppressLint("SetJavaScriptEnabled")
    private fun openAccountPopup(url: String) {
        closeOAuthPopup(refreshMain = false)
        val overlay = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundColor(Color.WHITE)
            setPadding(insetLeft, insetTop, insetRight, maxOf(insetBarsBottom, imeBottom))
        }
        val child = WebView(this)
        child.layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        child.setBackgroundColor(Color.WHITE)
        child.settings.apply {
            javaScriptEnabled = true; domStorageEnabled = true; databaseEnabled = true
            setSupportMultipleWindows(true); javaScriptCanOpenWindowsAutomatically = true
            userAgentString = currentUserAgent()
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true); setAcceptThirdPartyCookies(child, true)
        }
        child.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, u: String?) {
                super.onPageFinished(view, u)
                CookieManager.getInstance().flush()
                if (isAntigravityHost(u ?: view?.url)) postCloseOAuthPopup()
            }
            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                postCloseOAuthPopup()
                return true
            }
        }
        child.webChromeClient = object : WebChromeClient() {
            override fun onCloseWindow(window: WebView?) { postCloseOAuthPopup() }
        }
        child.loadUrl(url)
        val closeButton = TextView(this).apply {
            text = "✕"; setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f); gravity = Gravity.CENTER
            background = roundedDrawable(0xCC222222.toInt(), dp(20).toFloat())
            layoutParams = FrameLayout.LayoutParams(dp(40), dp(40), Gravity.TOP or Gravity.END).apply { topMargin = dp(12); marginEnd = dp(12) }
            setOnClickListener { closeOAuthPopup(refreshMain = true) }
        }
        overlay.addView(child); overlay.addView(closeButton)
        overlayContainer.addView(overlay)
        oauthOverlay = overlay; oauthWebView = child
        updateSystemBarIcons()
    }
    @SuppressLint("SetJavaScriptEnabled")
    private fun openIsolatedAddAccountPopup(prefillEmail: String?) {
        closeOAuthPopup(refreshMain = false)
        val newSlotId = AccountRegistry.newSlotId()
        val profileName = newSlotId
        var completed = false

        val overlay = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundColor(Color.WHITE)
            setPadding(insetLeft, insetTop, insetRight, maxOf(insetBarsBottom, imeBottom))
        }
        val child = WebView(this)
        if (AccountRegistry.isMultiProfileSupported()) {
            try {
                androidx.webkit.WebViewCompat.setProfile(child, profileName)
            } catch (e: Exception) {
                Log.e(TAG, "Add-account setProfile($profileName) failed", e)
            }
        }
        child.layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
            topMargin = dp(48)
        }
        child.setBackgroundColor(Color.WHITE)
        child.isFocusable = true
        child.isFocusableInTouchMode = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            child.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
        }
        child.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            userAgentString = AccountRegistry.resolveChromeMobileUserAgent(this@MainActivity)
        }
        val profileCm = runCatching {
            androidx.webkit.ProfileStore.getInstance().getProfile(profileName)?.cookieManager
        }.getOrNull() ?: CookieManager.getInstance()
        profileCm.setAcceptCookie(true)
        profileCm.setAcceptThirdPartyCookies(child, true)

        fun finishCancel() {
            if (!completed) {
                AccountRegistry.deleteProfileData(this@MainActivity, newSlotId, profileName)
            }
            closeOAuthPopup(refreshMain = false)
        }

        child.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, u: String?) {
                super.onPageFinished(view, u)
                runCatching { profileCm.flush() }
                val urlNow = u ?: view?.url
                if (!completed && isAntigravityHost(urlNow)) {
                    completed = true
                    AccountRegistry.createOrUpdateSlot(
                        context = this@MainActivity,
                        id = newSlotId,
                        profileName = profileName,
                        email = prefillEmail.orEmpty(),
                        makeActive = true
                    )
                    rootContainer.post {
                        closeOAuthPopup(refreshMain = false)
                        switchAccount(newSlotId)
                    }
                }
            }
            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                rootContainer.post { finishCancel() }
                return true
            }
        }
        child.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?): Boolean {
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                val sub = WebView(this@MainActivity)
                if (AccountRegistry.isMultiProfileSupported()) {
                    runCatching { androidx.webkit.WebViewCompat.setProfile(sub, profileName) }
                }
                sub.settings.apply {
                    javaScriptEnabled = true; domStorageEnabled = true; databaseEnabled = true
                    userAgentString = AccountRegistry.resolveChromeMobileUserAgent(this@MainActivity)
                }
                profileCm.setAcceptThirdPartyCookies(sub, true)
                sub.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(v: WebView?, u: String?) {
                        runCatching { profileCm.flush() }
                    }
                }
                transport.webView = sub
                resultMsg.sendToTarget()
                return true
            }
            override fun onCloseWindow(window: WebView?) {
                rootContainer.post { finishCancel() }
            }
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(16), dp(4), dp(12), dp(4))
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48), Gravity.TOP)
        }
        topBar.addView(TextView(this).apply {
            text = if (!prefillEmail.isNullOrBlank()) "Sign in · $prefillEmail" else "Add Account (Isolated)"
            setTextColor(0xFF1F1F1F.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = ShellFonts.medium(this@MainActivity)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val afm = getSystemService(android.view.autofill.AutofillManager::class.java)
            if (afm != null && !afm.hasEnabledAutofillServices()) {
                topBar.addView(TextView(this).apply {
                    text = "Autofill"
                    setTextColor(0xFF1A73E8.toInt())
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                    setOnClickListener {
                        runCatching {
                            startActivity(Intent(android.provider.Settings.ACTION_REQUEST_SET_AUTOFILL_SERVICE).apply {
                                data = Uri.parse("package:$packageName")
                            })
                        }
                    }
                })
            }
        }
        topBar.addView(TextView(this).apply {
            text = "✕"
            setTextColor(0xFF444746.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            setOnClickListener { finishCancel() }
        })

        val loginUrl = if (!prefillEmail.isNullOrBlank()) {
            "https://accounts.google.com/ServiceLogin?Email=" + Uri.encode(prefillEmail) + "&continue=https%3A%2F%2Fantigravity.google.com%2F"
        } else {
            KeepAliveService.START_URL
        }
        child.loadUrl(loginUrl)
        overlay.addView(child)
        overlay.addView(topBar)
        overlayContainer.addView(overlay)
        oauthOverlay = overlay
        oauthWebView = child
        updateSystemBarIcons()
    }

    private var switchBannerView: TextView? = null
    private var switchBannerHideRunnable: Runnable? = null

    private fun showAccountSwitchBanner(displayName: String) {
        switchBannerHideRunnable?.let { uiHandler.removeCallbacks(it) }
        switchBannerView?.let { old ->
            old.animate().cancel()
            (old.parent as? ViewGroup)?.removeView(old)
        }
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(20).toFloat()
            setColor(Color.WHITE)
            setStroke(dp(1), 0x1F000000)
        }
        val banner = TextView(this).apply {
            text = "Switched to $displayName"
            setTextColor(0xFF1F1F1F.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = ShellFonts.medium(this@MainActivity)
            gravity = Gravity.CENTER
            background = bg
            elevation = dp(6).toFloat()
            setPadding(dp(18), dp(10), dp(18), dp(10))
            alpha = 0f
            translationY = dp(10).toFloat()
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                bottomMargin = insetBarsBottom + dp(92)
            }
        }
        overlayContainer.addView(banner)
        switchBannerView = banner
        banner.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(180L)
            .start()
        val hide = Runnable {
            banner.animate()
                .alpha(0f)
                .translationY(dp(6).toFloat())
                .setDuration(220L)
                .withEndAction {
                    (banner.parent as? ViewGroup)?.removeView(banner)
                    if (switchBannerView === banner) switchBannerView = null
                }
                .start()
        }
        switchBannerHideRunnable = hide
        uiHandler.postDelayed(hide, 1500L)
    }

    private fun switchAccount(accountIdOrEmail: String) {
        val target = AccountRegistry.findById(this, accountIdOrEmail)
            ?: AccountRegistry.findByEmail(this, accountIdOrEmail)
            ?: return
        val prevId = WebViewHolder.activeAccountId
        if (target.id == prevId && WebViewHolder.get() != null) {
            if (::profileView.isInitialized) profileView.refreshAccountList()
            if (currentMode != ShellMode.PROFILE || !baseLayer.startReverseToConversations()) {
                selectTab(ShellTab.CONVERSATIONS)
            }
            return
        }
        BridgeClient.clearContextCache()
        onboardingPromptedForSession = false
        closeOnboardingOverlay(completed = false, refreshMain = false)
        val result = WebViewHolder.switchAccount(this, headlessEngineHost, target)
        result.webView.webViewClient = createMainWebViewClient()
        val cachedConvs = ShellCache.conversationsJsonMerged(this, target.id)
        conversationsView.setConversationsJson(cachedConvs)
        conversationsView.setLoading(cachedConvs == "[]" && !result.wasHot)
        val cachedProfile = ShellCache.profileJson(this, target.id).ifBlank { target.toProfileJson() }
        if (::profileView.isInitialized) {
            profileView.applyProfileJson(cachedProfile)
            profileView.refreshAccountList()
        }
        syncProfileMembership(cachedProfile)
        updateFirstNameFromProfile(cachedProfile)
        ConversationBitmapCache.preloadRecentAsync(this)
        armConversationsSyncWatchdog()
        if (currentMode != ShellMode.PROFILE || !baseLayer.startReverseToConversations()) {
            selectTab(ShellTab.CONVERSATIONS)
        }
        showAccountSwitchBanner(target.displayName())
    }
    private var contextPollInFlight = false
    private var contextPollFailures = 0
    private var contextPollDelayMs = 1800L
    private var contextPollGeneration = 0

    private val contextPollRunnable = object : Runnable {
        override fun run() {
            if (currentMode != ShellMode.CONVERSATION_CARD || !::conversationOverlay.isInitialized || conversationOverlay.visibility != View.VISIBLE) return
            if (contextPollInFlight) return
            val cid = conversationOverlay.currentConversationId()
            if (cid.isBlank()) { uiHandler.postDelayed(this, 1200L); return }
            val generation = contextPollGeneration
            contextPollInFlight = true
            BridgeClient.requestContextUsage(applicationContext, cid, currentModelName) { res ->
                uiHandler.post {
                    if (generation != contextPollGeneration) return@post
                    contextPollInFlight = false
                    val sameTarget = ::conversationOverlay.isInitialized && conversationOverlay.currentConversationId().ifBlank { cid } == cid
                    val ok = sameTarget && parseAndApplyContext(res)
                    if (ok) {
                        contextPollFailures = 0
                        contextPollDelayMs = 1800L
                    } else {
                        contextPollFailures++
                        contextPollDelayMs = (contextPollDelayMs * 2).coerceAtLeast(4000L).coerceAtMost(20000L)
                        if (contextPollFailures == 2) {
                            BridgeAutoDiscovery.discoverAndPairIfNeeded(applicationContext)
                        }
                    }
                    if (generation == contextPollGeneration &&
                        currentMode == ShellMode.CONVERSATION_CARD &&
                        ::conversationOverlay.isInitialized &&
                        conversationOverlay.visibility == View.VISIBLE &&
                        conversationOverlay.currentConversationId().ifBlank { cid } == cid
                    ) {
                        uiHandler.postDelayed(this, contextPollDelayMs)
                    }
                }
            }
        }
    }

    private fun parseAndApplyContext(raw: String?): Boolean {
        if (raw.isNullOrBlank() || !::conversationOverlay.isInitialized) return false
        return try {
            val o = JSONObject(raw)
            if (o.optBoolean("ok", true) == false && !o.has("usage")) return false
            val data = o.optJSONObject("usage") ?: o
            var pct = data.optDouble("pct", Double.NaN)
            if (pct.isNaN()) pct = data.optDouble("contextPct", Double.NaN)
            if (pct.isNaN()) {
                val cur = data.optDouble("currentTokens", -1.0)
                val lim = data.optDouble("maxTokens", 0.0)
                if (cur >= 0 && lim > 0) pct = cur / lim * 100.0
            }
            if (!pct.isNaN() && pct >= 0.0) {
                val txt = o.optString("text", "").ifBlank { data.optString("text", "") }
                conversationOverlay.setContextUsage(pct, txt.ifBlank { null })
                true
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
    }
}
