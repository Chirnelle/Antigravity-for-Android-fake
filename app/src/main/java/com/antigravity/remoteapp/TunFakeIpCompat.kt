package com.antigravity.remoteapp

import android.content.Context
import android.net.ConnectivityManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

object TunFakeIpCompat {
    private const val TAG = "TunFakeIpCompat"
    private const val BLACKLIST_TTL_MS = 25_000L

    enum class Mode { INACTIVE, LOCAL_PROXY, EMBEDDED_DOH_PROXY, DIRECT_BYPASS, ICE_ONLY }

    data class State(
        val mode: Mode,
        val proxyPort: Int = 0,
        val iceIpMap: Map<String, String> = emptyMap(),
        val reason: String = "",
        val proxyHost: String = "127.0.0.1"
    )

    val DEFAULT_ICE_DOMAINS = listOf("rt.turns.goog", "stun.l.google.com")
    val PROBE_CHECK_DOMAINS = listOf("rt.turns.goog", "stun.l.google.com", "antigravity.google.com")
    val COMMON_LOCAL_HTTP_PORTS = listOf(7890, 7897, 10809, 2080, 7891, 10808, 8118, 1081)
    val BYPASS_RULES = listOf(
        "<local>", "127.0.0.1", "localhost",
        "192.168.*", "10.*",
        "172.16.*", "172.17.*", "172.18.*", "172.19.*",
        "172.20.*", "172.21.*", "172.22.*", "172.23.*",
        "172.24.*", "172.25.*", "172.26.*", "172.27.*",
        "172.28.*", "172.29.*", "172.30.*", "172.31.*",
        "100.64.*", "100.65.*", "100.66.*", "100.67.*",
        "100.68.*", "100.69.*", "100.7*", "100.8*", "100.9*",
        "100.10*", "100.11*", "100.120.*", "100.121.*", "100.122.*",
        "100.123.*", "100.124.*", "100.125.*", "100.126.*", "100.127.*"
    )

    @Volatile var state: State = State(Mode.INACTIVE)
    @Volatile var onIceMapUpdated: ((String) -> Unit)? = null
    @Volatile var onStateUpdated: ((State) -> Unit)? = null

    private val extraIceHosts = ConcurrentHashMap.newKeySet<String>()
    private val badProxies = ConcurrentHashMap<String, Long>()
    @Volatile private var systemProxyMarkedBadUntilMs: Long = 0L
    @Volatile private var lastLinkFingerprint: String = ""
    @Volatile private var appContextRef: Context? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "tun-fakeip-compat").apply { isDaemon = true }
    }
    private val linkChangeRunnable = Runnable {
        val ctx = appContextRef ?: return@Runnable
        evaluateAsync(ctx, force = true)
    }

    val isSelfHealed: Boolean
        get() = state.mode != Mode.INACTIVE

    fun getIceIpMapJson(): String = JSONObject().apply {
        state.iceIpMap.forEach { (k, v) -> put(k, v) }
    }.toString()

    fun statusSummary(): String = when (state.mode) {
        Mode.INACTIVE -> "Inactive (direct network healthy)"
        Mode.LOCAL_PROXY -> if (state.reason == "system-http-proxy") {
            "Active · Following system proxy (${state.proxyHost}:${state.proxyPort})"
        } else {
            "Active · Local proxy (${state.proxyHost}:${state.proxyPort})"
        }
        Mode.EMBEDDED_DOH_PROXY -> "Active · Built-in DoH smart tunnel (127.0.0.1:${state.proxyPort})"
        Mode.DIRECT_BYPASS -> "Active · Bypassing unresponsive system proxy (direct)"
        Mode.ICE_ONLY -> "Active · WebRTC real-IP rewrite"
    }

    private fun proxyKey(host: String, port: Int): String = "${host.trim().lowercase()}:$port"

    fun markProxyBad(host: String, port: Int, ttlMs: Long = BLACKLIST_TTL_MS) {
        if (host.isBlank() || port !in 1..65535) return
        badProxies[proxyKey(host, port)] = SystemClock.elapsedRealtime() + ttlMs
    }

    fun isProxyBlacklisted(host: String, port: Int): Boolean {
        if (host.isBlank() || port !in 1..65535) return false
        val key = proxyKey(host, port)
        val expires = badProxies[key] ?: return false
        if (SystemClock.elapsedRealtime() < expires) return true
        badProxies.remove(key, expires)
        return false
    }

    fun isSystemProxyMarkedBad(): Boolean =
        SystemClock.elapsedRealtime() < systemProxyMarkedBadUntilMs

    fun activeHealthyProxyOrNoProxy(): Proxy {
        val s = state
        if (s.mode == Mode.LOCAL_PROXY && s.proxyPort in 1..65535 && !isProxyBlacklisted(s.proxyHost, s.proxyPort)) {
            return Proxy(Proxy.Type.HTTP, InetSocketAddress(s.proxyHost, s.proxyPort))
        }
        return Proxy.NO_PROXY
    }

    fun onNetworkLinkChanged(context: Context, fingerprint: String = "") {
        appContextRef = context.applicationContext
        if (fingerprint.isNotEmpty() && fingerprint == lastLinkFingerprint) return
        lastLinkFingerprint = fingerprint
        mainHandler.removeCallbacks(linkChangeRunnable)
        mainHandler.postDelayed(linkChangeRunnable, 500L)
    }

    fun probeLocalHttpConnectProxy(port: Int, timeoutMs: Int = 750): Boolean =
        probeLocalHttpConnectProxy("127.0.0.1", port, timeoutMs)

    private fun singleConnectProbe(host: String, port: Int, target: String, timeoutMs: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), 250)
                socket.soTimeout = timeoutMs
                val req = "CONNECT $target HTTP/1.1\r\nHost: $target\r\nProxy-Connection: close\r\n\r\n"
                socket.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
                socket.getOutputStream().flush()
                val line = BufferedReader(InputStreamReader(socket.getInputStream())).readLine()
                line?.contains(" 200 ") == true
            }
        } catch (_: Exception) {
            false
        }
    }

    fun probeLocalHttpConnectProxy(host: String, port: Int, timeoutMs: Int = 750): Boolean {
        if (port !in 1..65535 || port == LocalSmartDnsProxy.currentPort()) return false
        val targetHost = host.trim().ifBlank { "127.0.0.1" }
        // Probe actual Antigravity origin first so broken upstream Clash nodes or domain rules are caught immediately.
        if (singleConnectProbe(targetHost, port, "antigravity.google.com:443", timeoutMs)) return true
        // Fallback probe for local proxy listeners during early route warmup.
        val isLoopback = targetHost == "127.0.0.1" || targetHost == "localhost" || targetHost.startsWith("127.")
        if (isLoopback && singleConnectProbe(targetHost, port, "www.gstatic.com:443", 500)) return true
        return false
    }

    fun evaluateAsync(
        context: Context,
        force: Boolean = false,
        escalateOnError: Boolean = false,
        onDone: ((State) -> Unit)? = null
    ) {
        val app = context.applicationContext
        appContextRef = app
        LocalSmartDnsProxy.init(app)
        worker.submit {
            val enabled = AppPrefs.isTunCompatEnabled(app)
            val userPort = AppPrefs.tunLocalProxyPort(app)

            if (!enabled) {
                clearProxyOverrideInternal()
                LocalSmartDnsProxy.stop()
                systemProxyMarkedBadUntilMs = 0L
                publishState(State(Mode.INACTIVE, reason = "disabled"), onDone)
                return@submit
            }

            val (hasVpn, _) = ProxyDiagnostics.detectActiveVpnOrProxy(app)
            val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val dp = cm?.defaultProxy
            val sysHost = dp?.host?.trim().orEmpty()
            val sysPort = dp?.port ?: -1
            val hasSysProxy = sysHost.isNotBlank() && sysPort in 1..65535
            val sysProxyHealthy = hasSysProxy &&
                !isProxyBlacklisted(sysHost, sysPort) &&
                probeLocalHttpConnectProxy(sysHost, sysPort)
            val sysProxyBroken = hasSysProxy && !sysProxyHealthy

            if (sysProxyBroken) {
                systemProxyMarkedBadUntilMs = SystemClock.elapsedRealtime() + BLACKLIST_TTL_MS
                Log.w(TAG, "System proxy $sysHost:$sysPort is unresponsive/blacklisted; activating self-heal bypass")
            } else if (sysProxyHealthy) {
                systemProxyMarkedBadUntilMs = 0L
            }

            val resolvedMap = LinkedHashMap<String, String>()
            val fakeIpDomains = mutableListOf<String>()
            val unresolvedDomains = mutableListOf<String>()

            for (domain in PROBE_CHECK_DOMAINS) {
                try {
                    val ips = InetAddress.getAllByName(domain)
                    if (ips.any { it.hostAddress?.let { ip -> ProxyDiagnostics.isFakeIp(ip) } == true }) {
                        fakeIpDomains.add(domain)
                    }
                } catch (_: Exception) {
                    unresolvedDomains.add(domain)
                }
            }

            for (domain in DEFAULT_ICE_DOMAINS + extraIceHosts) {
                val realIp = LocalSmartDnsProxy.resolveRealIpv4(domain, forceRefresh = force)
                if (realIp != null) {
                    resolvedMap[domain] = realIp
                } else if (domain !in unresolvedDomains) {
                    unresolvedDomains.add(domain)
                }
            }

            val needsCompat = fakeIpDomains.isNotEmpty() ||
                sysProxyBroken ||
                (hasVpn && (unresolvedDomains.isNotEmpty() || escalateOnError)) ||
                escalateOnError

            if (!needsCompat) {
                if (state.mode != Mode.INACTIVE) {
                    clearProxyOverrideInternal()
                    LocalSmartDnsProxy.stop()
                }
                publishState(State(Mode.INACTIVE, reason = if (hasVpn) "vpn-no-fakeip" else "direct"), onDone)
                return@submit
            }

            if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                var foundHost: String? = null
                var foundPort: Int? = null
                var useSystemProxy = false
                var foundReason = "local-http-proxy"

                if (userPort > 0 &&
                    userPort != LocalSmartDnsProxy.currentPort() &&
                    !isProxyBlacklisted("127.0.0.1", userPort) &&
                    probeLocalHttpConnectProxy("127.0.0.1", userPort)
                ) {
                    foundHost = "127.0.0.1"
                    foundPort = userPort
                    foundReason = "user-http-proxy"
                } else if (sysProxyHealthy) {
                    foundHost = sysHost
                    foundPort = sysPort
                    // Follow Android's dynamic LinkProperties.HttpProxy instead of pinning it;
                    // VPN apps like Clash change loopback IP/port on every reconnect.
                    useSystemProxy = true
                    foundReason = "system-http-proxy"
                } else {
                    val commonPort = COMMON_LOCAL_HTTP_PORTS.firstOrNull { port ->
                        port != LocalSmartDnsProxy.currentPort() &&
                            !isProxyBlacklisted("127.0.0.1", port) &&
                            probeLocalHttpConnectProxy("127.0.0.1", port)
                    }
                    if (commonPort != null) {
                        foundHost = "127.0.0.1"
                        foundPort = commonPort
                        foundReason = "local-http-proxy"
                    }
                }

                if (foundPort != null && foundHost != null) {
                    LocalSmartDnsProxy.stop()
                    if (useSystemProxy) {
                        clearProxyOverrideInternal()
                        publishState(State(Mode.LOCAL_PROXY, foundPort, resolvedMap, foundReason, foundHost), onDone)
                    } else {
                        applyProxyOverrideInternal("http://$foundHost:$foundPort")
                        publishState(State(Mode.LOCAL_PROXY, foundPort, resolvedMap, foundReason, foundHost), onDone)
                    }
                } else if (sysProxyBroken && !hasVpn && fakeIpDomains.isEmpty()) {
                    // Leftover dead Wi-Fi / global HTTP proxy with no VPN: bypass broken proxy directly!
                    LocalSmartDnsProxy.stop()
                    applyDirectOverrideInternal()
                    publishState(State(Mode.DIRECT_BYPASS, 0, resolvedMap, "bypass-dead-system-proxy"), onDone)
                } else {
                    // Fake-IP TUN without working HTTP proxy, or Clash HTTP proxy died while TUN is up:
                    // run built-in DoH smart tunnel so real IPs are resolved and tunneled cleanly.
                    val embeddedPort = LocalSmartDnsProxy.start()
                    if (embeddedPort > 0) {
                        applyProxyOverrideInternal("http://127.0.0.1:$embeddedPort")
                        publishState(State(Mode.EMBEDDED_DOH_PROXY, embeddedPort, resolvedMap, "embedded-doh-proxy"), onDone)
                    } else {
                        publishState(State(Mode.ICE_ONLY, 0, resolvedMap, "embedded-start-failed"), onDone)
                    }
                }
            } else {
                publishState(State(Mode.ICE_ONLY, 0, resolvedMap, "proxy-override-unsupported"), onDone)
            }
        }
    }

    fun registerExtraIceHostAsync(context: Context, host: String) {
        val cleanHost = host.lowercase().trim()
        if (cleanHost.isBlank() || state.iceIpMap.containsKey(cleanHost)) return
        extraIceHosts.add(cleanHost)
        LocalSmartDnsProxy.init(context.applicationContext)
        worker.submit {
            val ip = LocalSmartDnsProxy.resolveRealIpv4(cleanHost)
            if (ip != null) {
                val newState = state.copy(iceIpMap = state.iceIpMap + (cleanHost to ip))
                publishState(newState, null)
            }
        }
    }

    private fun applyProxyOverrideInternal(proxyUrl: String) {
        val cfg = ProxyConfig.Builder().addProxyRule(proxyUrl).apply {
            BYPASS_RULES.forEach { addBypassRule(it) }
        }.build()
        ProxyController.getInstance().setProxyOverride(cfg, { r -> mainHandler.post(r) }) {
            Log.i(TAG, "ProxyOverride applied: $proxyUrl")
        }
    }

    private fun applyDirectOverrideInternal() {
        val cfg = ProxyConfig.Builder().addDirect().build()
        ProxyController.getInstance().setProxyOverride(cfg, { r -> mainHandler.post(r) }) {
            Log.i(TAG, "ProxyOverride applied: DIRECT (bypassing unresponsive system proxy)")
        }
    }

    fun resetOnProxyError(context: Context, onDone: ((State) -> Unit)? = null) {
        val app = context.applicationContext
        appContextRef = app
        val cur = state
        if (cur.mode == Mode.LOCAL_PROXY && cur.proxyPort in 1..65535 && cur.proxyHost.isNotBlank()) {
            markProxyBad(cur.proxyHost, cur.proxyPort)
        }
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val dp = cm?.defaultProxy
        val sysHost = dp?.host?.trim().orEmpty()
        val sysPort = dp?.port ?: -1
        if (sysHost.isNotBlank() && sysPort in 1..65535) {
            markProxyBad(sysHost, sysPort)
            systemProxyMarkedBadUntilMs = SystemClock.elapsedRealtime() + BLACKLIST_TTL_MS
        }
        Log.w(TAG, "Blacklisted failing proxy and re-evaluating self-healing route (prev=${cur.mode} ${cur.proxyHost}:${cur.proxyPort} sys=$sysHost:$sysPort)")
        evaluateAsync(app, force = true, escalateOnError = true, onDone = onDone)
    }

    private fun clearProxyOverrideInternal() {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            ProxyController.getInstance().clearProxyOverride({ r -> mainHandler.post(r) }) {
                Log.i(TAG, "ProxyOverride cleared")
            }
        }
    }

    private fun publishState(newState: State, onDone: ((State) -> Unit)?) {
        state = newState
        Log.i(TAG, "state=${newState.mode} proxy=${newState.proxyHost}:${newState.proxyPort} ice=${newState.iceIpMap} reason=${newState.reason}")
        mainHandler.post {
            onIceMapUpdated?.invoke(getIceIpMapJson())
            onStateUpdated?.invoke(newState)
            onDone?.invoke(newState)
        }
    }
}
