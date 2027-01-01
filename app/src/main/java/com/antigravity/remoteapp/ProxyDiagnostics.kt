package com.antigravity.remoteapp

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.net.Inet4Address
import java.net.InetAddress

object ProxyDiagnostics {
    private val PROBE_DOMAINS = listOf("stun.l.google.com", "rt.turns.goog", "antigravity.google.com")
    private const val CACHE_TTL_MS = 12_000L
    @Volatile private var cachedResult: Result? = null

    data class Result(
        val hasVpn: Boolean,
        val proxyHost: String,
        val fakeIpDomains: List<Pair<String, String>>,
        val unresolvedDomains: List<String>,
        val checkedAtMs: Long,
        val isSystemProxyBroken: Boolean = false
    ) {
        val isProxyLikely: Boolean
            get() = isSystemProxyBroken ||
                fakeIpDomains.isNotEmpty() ||
                ((hasVpn || proxyHost.isNotBlank()) && unresolvedDomains.isNotEmpty())
        val isDnsBroken: Boolean
            get() = unresolvedDomains.isNotEmpty()
        /**
         * True when Fake-IP or stale system proxy was detected AND [TunFakeIpCompat] has already
         * engaged an active self-healing route + real-IP ICE map without raw DNS failures.
         */
        val isAutoHealed: Boolean
            get() = isProxyLikely && !isDnsBroken && TunFakeIpCompat.isSelfHealed
        val isUnhandledIssue: Boolean
            get() = (isProxyLikely || isDnsBroken) && !isAutoHealed
    }

    fun isFakeIp(ip: String): Boolean {
        return try {
            val addr = InetAddress.getByName(ip)
            if (addr is Inet4Address) {
                val b = addr.address
                val b0 = b[0].toInt() and 0xFF
                val b1 = b[1].toInt() and 0xFF
                (b0 == 28) || (b0 == 198 && (b1 == 18 || b1 == 19))
            } else false
        } catch (_: Exception) {
            false
        }
    }

    fun detectActiveVpnOrProxy(context: Context): Pair<Boolean, String> {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val net = cm?.activeNetwork
        val caps = cm?.getNetworkCapabilities(net)
        val hasVpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ?: false
        val dp = cm?.defaultProxy
        val proxy = if (!dp?.host.isNullOrBlank()) {
            val port = dp?.port ?: -1
            if (port > 0) "${dp?.host}:$port" else dp?.host.orEmpty()
        } else {
            System.getProperty("http.proxyHost") ?: System.getProperty("https.proxyHost") ?: ""
        }
        return hasVpn to proxy
    }

    fun checkAsync(context: Context, force: Boolean = false, onResult: (Result) -> Unit) {
        val now = SystemClock.elapsedRealtime()
        val existing = cachedResult
        if (!force && existing != null && (now - existing.checkedAtMs) < CACHE_TTL_MS) {
            onResult(existing)
            return
        }

        val app = context.applicationContext
        Thread({
            val (hasVpn, proxyHost) = detectActiveVpnOrProxy(app)
            val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val dp = cm?.defaultProxy
            val sysHost = dp?.host?.trim().orEmpty()
            val sysPort = dp?.port ?: -1
            val sysBroken = TunFakeIpCompat.isSystemProxyMarkedBad() ||
                (sysHost.isNotBlank() && sysPort in 1..65535 && !TunFakeIpCompat.probeLocalHttpConnectProxy(sysHost, sysPort, 600))

            val fakeIpDomains = mutableListOf<Pair<String, String>>()
            val unresolvedDomains = mutableListOf<String>()

            for (domain in PROBE_DOMAINS) {
                try {
                    val addrs = InetAddress.getAllByName(domain)
                    val ip = addrs.firstOrNull()?.hostAddress ?: ""
                    if (isFakeIp(ip)) {
                        fakeIpDomains.add(domain to ip)
                    }
                } catch (_: Exception) {
                    unresolvedDomains.add(domain)
                }
            }

            val result = Result(
                hasVpn = hasVpn,
                proxyHost = proxyHost,
                fakeIpDomains = fakeIpDomains,
                unresolvedDomains = unresolvedDomains,
                checkedAtMs = SystemClock.elapsedRealtime(),
                isSystemProxyBroken = sysBroken
            )
            cachedResult = result
            Handler(Looper.getMainLooper()).post { onResult(result) }
        }, "proxy-diagnostics").apply { isDaemon = true }.start()
    }

    fun shortWarning(result: Result): String = when {
        result.isSystemProxyBroken -> "Unresponsive proxy detected · auto-healing route"
        else -> "Proxy/VPN (fake-ip) is blocking connection · tap for advice"
    }

    fun buildAdviceMessage(result: Result, detail: String = ""): String {
        val sb = StringBuilder("Proxy / VPN may be interfering with the connection.\n")
        sb.append("• Auto-fix status: ${TunFakeIpCompat.statusSummary()}\n")
        if (result.isSystemProxyBroken && result.proxyHost.isNotBlank()) {
            sb.append("• System proxy is unresponsive (${result.proxyHost}) — fallback route activated\n")
        }
        result.fakeIpDomains.forEach { sb.append("• ${it.first} resolved to fake-ip (${it.second})\n") }
        result.unresolvedDomains.forEach { sb.append("• $it could not be resolved\n") }
        if (result.hasVpn) sb.append("• Active VPN/TUN detected\n")
        if (!result.isSystemProxyBroken && result.proxyHost.isNotBlank()) {
            sb.append("• System proxy detected: ${result.proxyHost}\n")
        }
        if (detail.isNotBlank()) sb.append("\n$detail\n")
        sb.append(
            "\nSuggestions:\n" +
                "1. Check that your Clash/VPN proxy node is reachable (not timed out), or switch to another node and tap Retry.\n" +
                "2. Optional: add +.turns.goog, stun.l.google.com, and antigravity.google.com to fake-ip-filter.\n" +
                "3. Or temporarily disable TUN / system proxy and tap Retry."
        )
        return sb.toString()
    }
}
