package com.antigravity.remoteapp

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Process-wide network supervisor, started from [AntigravityApp.onCreate] and kept for the
 * whole process lifetime (foreground or background, with or without KeepAliveService).
 *
 * It follows the default network AND dynamic [LinkProperties] mutations (e.g. Clash rotating its
 * loopback HTTP proxy IP/port or toggling Fake-IP DNS without changing the underlying network ID).
 */
object ConnectionSupervisor {
    private const val TAG = "AG_CONN"
    private const val DEBOUNCE_MS = 1_500L
    private const val LINK_DEBOUNCE_MS = 650L
    private const val HARD_RELOAD_COOLDOWN_MS = 60_000L

    /** Listener: called on the main thread with true when a validated default network is ready. */
    val listeners = CopyOnWriteArraySet<(Boolean) -> Unit>()

    @Volatile
    var isOnline: Boolean = true
        private set

    private var started = false
    private var appContext: Context? = null
    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private var lastNetworkId: String = ""
    private var lastLinkSignature: String = ""
    private var lostSinceReady = false
    private var lastHardReloadAt = 0L

    private val readyRunnable = Runnable { onReady() }
    private val linkChangedRunnable = Runnable { onLinkMutated() }

    private fun isNetworkUsable(caps: NetworkCapabilities?): Boolean {
        if (caps == null) return false
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    private fun buildLinkSignature(lp: LinkProperties?): String {
        if (lp == null) return ""
        val proxy = lp.httpProxy?.let { "${it.host}:${it.port}" }.orEmpty()
        val dns = lp.dnsServers.joinToString(",") { it.hostAddress.orEmpty() }
        val iface = lp.interfaceName.orEmpty()
        return "$iface|$proxy|$dns"
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val usable = isNetworkUsable(caps)
            handler.post {
                if (!usable) return@post
                val id = network.toString()
                if (!isOnline || id != lastNetworkId) {
                    if (lastNetworkId.isNotEmpty() && id != lastNetworkId) lostSinceReady = true
                    lastNetworkId = id
                    isOnline = true
                    handler.removeCallbacks(readyRunnable)
                    handler.postDelayed(readyRunnable, DEBOUNCE_MS)
                }
            }
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            val sig = buildLinkSignature(linkProperties)
            handler.post {
                if (lastLinkSignature.isEmpty()) {
                    lastLinkSignature = sig
                    return@post
                }
                if (sig != lastLinkSignature) {
                    Log.i(TAG, "link properties changed ($lastLinkSignature -> $sig)")
                    lastLinkSignature = sig
                    appContext?.let { ctx ->
                        TunFakeIpCompat.onNetworkLinkChanged(ctx, sig)
                    }
                    handler.removeCallbacks(linkChangedRunnable)
                    handler.postDelayed(linkChangedRunnable, LINK_DEBOUNCE_MS)
                }
            }
        }

        override fun onLost(network: Network) {
            handler.post {
                if (network.toString() != lastNetworkId) return@post
                val cm = appContext?.getSystemService(ConnectivityManager::class.java)
                val active = cm?.activeNetwork
                if (active != null && active.toString() != network.toString() &&
                    isNetworkUsable(cm.getNetworkCapabilities(active))
                ) {
                    lastNetworkId = active.toString()
                    lastLinkSignature = buildLinkSignature(cm.getLinkProperties(active))
                    appContext?.let { TunFakeIpCompat.onNetworkLinkChanged(it, lastLinkSignature) }
                    handler.removeCallbacks(linkChangedRunnable)
                    handler.postDelayed(linkChangedRunnable, LINK_DEBOUNCE_MS)
                    return@post
                }
                Log.i(TAG, "default network lost")
                isOnline = false
                lostSinceReady = true
                handler.removeCallbacks(readyRunnable)
                notifyListeners(false)
            }
        }

        override fun onUnavailable() {
            handler.post {
                if (isOnline) {
                    isOnline = false
                    notifyListeners(false)
                }
            }
        }
    }

    fun start(context: Context) {
        if (started) return
        val app = context.applicationContext
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
        appContext = app
        LocalSmartDnsProxy.init(app)
        val active = cm.activeNetwork
        isOnline = isNetworkUsable(cm.getNetworkCapabilities(active))
        lastNetworkId = active?.toString().orEmpty()
        lastLinkSignature = buildLinkSignature(cm.getLinkProperties(active))
        try {
            cm.registerDefaultNetworkCallback(callback)
            started = true
        } catch (e: Exception) {
            Log.e(TAG, "registerDefaultNetworkCallback failed", e)
        }
    }

    private fun onLinkMutated() {
        if (!isOnline) return
        val ctx = appContext
        if (ctx != null) {
            BridgeAutoDiscovery.onNetworkChanged(ctx)
        }
        softReconnect()
        notifyListeners(true)
    }

    private fun onReady() {
        val recovery = lostSinceReady
        lostSinceReady = false
        Log.i(TAG, "default network ready recovery=$recovery")
        appContext?.let { TunFakeIpCompat.evaluateAsync(it, force = true) }
        if (!recovery) {
            WebViewHolder.loadInitialIfNeeded(KeepAliveService.START_URL)
            notifyListeners(true)
            return
        }
        softReconnect()
        notifyListeners(true)
        if (!MainActivity.isForeground) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastHardReloadAt >= HARD_RELOAD_COOLDOWN_MS) {
                lastHardReloadAt = now
                Log.i(TAG, "background recovery -> reload")
                WebViewHolder.warmReloadForRecovery(KeepAliveService.START_URL)
            }
        }
    }

    /** Asks the official page to reconnect its own streams without reloading. */
    fun softReconnect() {
        val wv = WebViewHolder.get() ?: return
        try {
            wv.evaluateJavascript(
                "(function(){try{if(typeof window.__agForceReconnect==='function')" +
                    "window.__agForceReconnect();}catch(e){}})();",
                null
            )
        } catch (e: Exception) {
            Log.d(TAG, "soft reconnect skipped: ${e.javaClass.simpleName}")
        }
    }

    /**
     * Silent refresh of the conversation list/statuses (and the open conversation, which is driven by
     * the same official page). Never reloads the page or touches scroll/navigation state; it only nudges
     * the official page's streams and forces a sidebar re-sync. Repeated a few times to catch the state flip.
     */
    fun silentRefresh() {
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        val js = "(function(){try{if(typeof window.__agForceReconnect==='function')window.__agForceReconnect();}catch(e){}" +
            "try{if(typeof window.__agShellSyncConversations==='function')window.__agShellSyncConversations(true);}catch(e){}})();"
        for (delay in longArrayOf(0L, 1_500L, 5_000L, 12_000L)) {
            main.postDelayed({
                try {
                    WebViewHolder.get()?.evaluateJavascript(js, null)
                } catch (e: Exception) {
                    Log.d(TAG, "silent refresh skipped: ${e.javaClass.simpleName}")
                }
            }, delay)
        }
    }

    private fun notifyListeners(online: Boolean) {
        for (l in listeners) {
            try {
                l(online)
            } catch (e: Exception) {
                Log.d(TAG, "listener failed: ${e.javaClass.simpleName}")
            }
        }
    }
}
