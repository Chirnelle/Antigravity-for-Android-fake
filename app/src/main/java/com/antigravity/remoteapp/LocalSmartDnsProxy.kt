package com.antigravity.remoteapp

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object LocalSmartDnsProxy {
    private const val TAG = "LocalSmartDnsProxy"
    private const val DNS_TTL_MS = 300_000L

    private data class DnsCacheEntry(val ip: String, val expiresAtMs: Long)

    private val dnsCache = ConcurrentHashMap<String, DnsCacheEntry>()
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "local-smart-dns").apply { isDaemon = true }
    }

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var isRunning = false

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        ensureNonVpnTracker(app)
    }

    @Volatile private var trackedNonVpnNetwork: Network? = null
    private val nonVpnTrackerStarted = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun ensureNonVpnTracker(context: Context) {
        if (!nonVpnTrackerStarted.compareAndSet(false, true)) return
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        try {
            val req = android.net.NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            cm.registerNetworkCallback(req, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    trackedNonVpnNetwork = network
                }
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    ) {
                        trackedNonVpnNetwork = network
                    }
                }
                override fun onLost(network: Network) {
                    if (trackedNonVpnNetwork == network) trackedNonVpnNetwork = null
                }
            })
        } catch (_: Exception) {
            nonVpnTrackerStarted.set(false)
        }
    }

    @Suppress("DEPRECATION")
    fun findPhysicalNetwork(context: Context? = appContext): Network? {
        val ctx = context ?: return trackedNonVpnNetwork
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return trackedNonVpnNetwork
        val tracked = trackedNonVpnNetwork
        if (tracked != null) {
            val tCaps = runCatching { cm.getNetworkCapabilities(tracked) }.getOrNull()
            if (tCaps != null && tCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && !tCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                if (tCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || tCaps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return tracked
            }
        }
        return try {
            var bestNet: Network? = null
            var bestScore = -1
            for (net in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                val validatedBonus = if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) 10 else 0
                val transportScore = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 30
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 25
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 20
                    else -> 10
                }
                val score = transportScore + validatedBonus
                if (score > bestScore) {
                    bestScore = score
                    bestNet = net
                }
            }
            bestNet
        } catch (_: Exception) {
            null
        }
    }

    fun isIpLiteral(host: String): Boolean {
        val clean = host.trim().trim('[', ']')
        if (clean.isEmpty()) return false
        if (clean.contains(':')) return true // IPv6
        val parts = clean.split('.')
        return parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }
    }

    /**
     * Returns true for loopback, RFC1918 LAN, link-local, Tailscale CGNAT (100.64.0.0/10),
     * IPv6 ULA/link-local, and mDNS `.local` hosts so LAN Bridge traffic never detours
     * through a stale or dead system HTTP proxy.
     */
    fun isBypassProxyHost(rawHost: String): Boolean {
        val h = rawHost.trim().lowercase().trim('[', ']')
        if (h.isEmpty()) return false
        if (h == "localhost" || h == "::1" || h == "10.0.2.2" || h.endsWith(".local")) return true
        if (h.contains(':')) {
            return h.startsWith("fe80:") || h.startsWith("fc") || h.startsWith("fd")
        }
        val parts = h.split('.')
        if (parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }) {
            val b0 = parts[0].toInt()
            val b1 = parts[1].toInt()
            if (b0 == 127 || b0 == 10) return true
            if (b0 == 192 && b1 == 168) return true
            if (b0 == 172 && b1 in 16..31) return true
            if (b0 == 169 && b1 == 254) return true
            // Tailscale / CGNAT 100.64.0.0/10
            if (b0 == 100 && b1 in 64..127) return true
        }
        return false
    }

    /**
     * Opens an [HttpURLConnection] that automatically bypasses system proxies for LAN/private
     * endpoints and routes around dead/blacklisted system loopback proxies.
     */
    fun openSmartHttpConnection(urlStr: String, forceNoProxy: Boolean = false): HttpURLConnection {
        val url = URL(urlStr)
        val host = url.host.orEmpty()
        if (forceNoProxy || isBypassProxyHost(host)) {
            return url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
        }
        if (TunFakeIpCompat.isSystemProxyMarkedBad()) {
            return url.openConnection(TunFakeIpCompat.activeHealthyProxyOrNoProxy()) as HttpURLConnection
        }
        return url.openConnection() as HttpURLConnection
    }

    fun parseDohJsonAnswer(json: String): String? {
        val answerMatch = Regex("\"Answer\"\\s*:\\s*\\[(.*?)\\]", RegexOption.DOT_MATCHES_ALL).find(json)
            ?: return null
        val answerBody = answerMatch.groupValues[1]
        val typeOneRegex = Regex("\"type\"\\s*:\\s*1\\b")
        val dataIpRegex = Regex("\"data\"\\s*:\\s*\"(\\d{1,3}(?:\\.\\d{1,3}){3})\"")
        for (objMatch in Regex("\\{[^}]*\\}").findAll(answerBody)) {
            val entry = objMatch.value
            if (!typeOneRegex.containsMatchIn(entry)) continue
            val ip = dataIpRegex.find(entry)?.groupValues?.get(1) ?: continue
            if (isValidIp(ip)) return ip
        }
        return null
    }

    private fun isValidIp(ip: String): Boolean {
        if (ProxyDiagnostics.isFakeIp(ip)) return false
        val parts = ip.split('.').mapNotNull { it.toIntOrNull() }
        if (parts.size != 4) return false
        if (parts.any { it !in 0..255 }) return false
        if (parts[0] == 0 || parts[0] == 127) return false
        return true
    }

    fun parseConnectTarget(requestLine: String): Pair<String, Int>? {
        val parts = requestLine.trim().split(Regex("\\s+"))
        if (parts.size < 2 || !parts[0].equals("CONNECT", ignoreCase = true)) return null
        val target = parts[1]
        val host: String
        val port: Int
        if (target.startsWith("[")) {
            val closingBracket = target.indexOf(']')
            if (closingBracket == -1 || closingBracket + 2 > target.length) return null
            if (target[closingBracket + 1] != ':') return null
            host = target.substring(1, closingBracket)
            port = target.substring(closingBracket + 2).toIntOrNull() ?: return null
        } else {
            val split = target.split(':')
            if (split.size != 2) return null
            host = split[0]
            port = split[1].toIntOrNull() ?: return null
        }
        return if (host.isNotBlank() && port in 1..65535) host to port else null
    }

    fun shouldForceDoh(host: String): Boolean {
        val h = host.trim().lowercase()
        val whitelist = listOf("rt.turns.goog", "stun.l.google.com", "antigravity.google.com")
        if (h in whitelist) return true
        if (h.endsWith(".turns.goog") || h.endsWith(".l.google.com") ||
            h.endsWith(".usercontent.goog") || h.endsWith(".google.com") ||
            h.endsWith(".gstatic.com")
        ) return true
        return false
    }

    private fun queryDohEndpoint(urlStr: String, physNet: Network?, directBypass: Boolean, timeoutMs: Int): String? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(urlStr)
            conn = when {
                directBypass && physNet != null -> physNet.openConnection(url, Proxy.NO_PROXY) as HttpURLConnection
                directBypass -> url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
                else -> openSmartHttpConnection(urlStr)
            }
            conn.requestMethod = "GET"
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.setRequestProperty("Accept", "application/dns-json")
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            if (conn.responseCode !in 200..299) return null
            val json = conn.inputStream.bufferedReader().use { it.readText() }
            parseDohJsonAnswer(json)
        } catch (e: Exception) {
            Log.d(TAG, "DoH probe skipped ($urlStr): ${e.javaClass.simpleName}")
            null
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    fun resolveRealIpv4(host: String, forceRefresh: Boolean = false): String? {
        val cleanHost = host.trim().lowercase().trim('[', ']')
        if (cleanHost.isEmpty()) return null
        if (isIpLiteral(cleanHost)) {
            return if (cleanHost.contains(':') || isValidIp(cleanHost)) cleanHost else null
        }

        val now = System.currentTimeMillis()
        val cached = dnsCache[cleanHost]
        if (!forceRefresh && cached != null && now < cached.expiresAtMs && isValidIp(cached.ip)) {
            return cached.ip
        }
        val staleIp = cached?.ip?.takeIf { isValidIp(it) }
        val physNet = findPhysicalNetwork()

        // Tier 1A: GFW-reachable direct DoH over physical network (bypasses dead Clash proxy & Fake-IP TUN!)
        val directDohUrls = listOf(
            "https://223.5.5.5/resolve?name=$cleanHost&type=1",
            "https://223.6.6.6/resolve?name=$cleanHost&type=1",
            "https://dns.alidns.com/resolve?name=$cleanHost&type=1"
        )
        for (u in directDohUrls) {
            val ip = queryDohEndpoint(u, physNet, directBypass = true, timeoutMs = 1600)
            if (ip != null) {
                dnsCache[cleanHost] = DnsCacheEntry(ip, System.currentTimeMillis() + DNS_TTL_MS)
                return ip
            }
        }

        // Tier 1B: Global DoH endpoints via active proxy/route
        val globalDohUrls = listOf(
            "https://1.1.1.1/dns-query?name=$cleanHost&type=A",
            "https://8.8.8.8/resolve?name=$cleanHost&type=A"
        )
        for (u in globalDohUrls) {
            val ip = queryDohEndpoint(u, physNet = null, directBypass = false, timeoutMs = 1800)
            if (ip != null) {
                dnsCache[cleanHost] = DnsCacheEntry(ip, System.currentTimeMillis() + DNS_TTL_MS)
                return ip
            }
        }

        // Tier 2: Physical non-VPN network OS DNS resolver (immune to Clash TUN 172.19.0.2 Fake-IP)
        if (physNet != null) {
            try {
                val fut = executor.submit(Callable {
                    physNet.getAllByName(cleanHost)
                        .firstOrNull { it is Inet4Address && isValidIp(it.hostAddress.orEmpty()) }
                        ?.hostAddress
                })
                val physIp = fut.get(1500, TimeUnit.MILLISECONDS)
                if (!physIp.isNullOrBlank() && isValidIp(physIp)) {
                    dnsCache[cleanHost] = DnsCacheEntry(physIp, System.currentTimeMillis() + DNS_TTL_MS)
                    return physIp
                }
            } catch (_: Exception) {
            }
        }

        // Tier 3: Last known good cached IP
        if (staleIp != null) return staleIp

        // Tier 4: Google STUN/TURN Anycast bootstrap table so WebRTC ICE never stalls in total DNS blackout
        val bootstrapIp = when {
            cleanHost == "stun.l.google.com" || cleanHost.endsWith(".l.google.com") -> "74.125.250.129"
            cleanHost == "rt.turns.goog" || cleanHost.endsWith(".turns.goog") -> "74.125.247.129"
            else -> null
        }
        if (bootstrapIp != null) {
            dnsCache[cleanHost] = DnsCacheEntry(bootstrapIp, System.currentTimeMillis() + 60_000L)
            return bootstrapIp
        }
        return null
    }

    @Synchronized
    fun start(): Int {
        val existing = serverSocket
        if (isRunning && existing != null && !existing.isClosed && existing.localPort > 0) {
            return existing.localPort
        }
        stop()
        return try {
            val ss = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
            serverSocket = ss
            isRunning = true
            Thread({
                while (isRunning && !ss.isClosed) {
                    try {
                        val client = ss.accept()
                        executor.execute { handleClient(client) }
                    } catch (e: Exception) {
                        if (isRunning && !ss.isClosed) Log.w(TAG, "Accept error: ${e.message}")
                    }
                }
            }, "local-smart-dns-accept").apply { isDaemon = true }.start()
            ss.localPort
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start LocalSmartDnsProxy", e)
            isRunning = false
            -1
        }
    }

    private fun readAsciiLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (sb.length < 4096) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun connectRemoteSocket(ip: String, port: Int): Socket {
        try {
            val s = Socket()
            s.connect(InetSocketAddress(ip, port), 5_500)
            return s
        } catch (primaryErr: Exception) {
            val physNet = findPhysicalNetwork() ?: throw primaryErr
            val fallback = physNet.socketFactory.createSocket()
            try {
                fallback.connect(InetSocketAddress(ip, port), 5_500)
                return fallback
            } catch (e: Exception) {
                runCatching { fallback.close() }
                throw primaryErr
            }
        }
    }

    private fun handleClient(client: Socket) {
        var remote: Socket? = null
        try {
            client.soTimeout = 8_000
            val rawIn = client.getInputStream()
            val requestLine = readAsciiLine(rawIn) ?: return
            // Drain all HTTP headers strictly byte-by-byte without BufferedReader over-read buffering,
            // preventing leftover header bytes or swallowed TLS ClientHello bytes!
            while (true) {
                val hdr = readAsciiLine(rawIn) ?: break
                if (hdr.isEmpty()) break
            }

            if (requestLine.startsWith("CONNECT", ignoreCase = true)) {
                val target = parseConnectTarget(requestLine)
                if (target == null) {
                    client.getOutputStream().write("HTTP/1.1 400 Bad Request\r\n\r\n".toByteArray())
                    client.getOutputStream().flush()
                    return
                }
                val ip = if (isIpLiteral(target.first)) target.first else resolveRealIpv4(target.first)
                if (ip == null) {
                    client.getOutputStream().write("HTTP/1.1 502 Bad Gateway\r\n\r\n".toByteArray())
                    client.getOutputStream().flush()
                    return
                }

                remote = connectRemoteSocket(ip, target.second).apply {
                    tcpNoDelay = true
                    soTimeout = 0
                }
                client.soTimeout = 0
                client.tcpNoDelay = true
                client.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                client.getOutputStream().flush()

                relay(client, remote)
            } else {
                client.getOutputStream().write("HTTP/1.1 405 Method Not Allowed\r\n\r\n".toByteArray())
                client.getOutputStream().flush()
            }
        } catch (e: Exception) {
            Log.d(TAG, "Tunnel closed: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            runCatching { remote?.close() }
            runCatching { client.close() }
        }
    }

    private fun copyStream(input: InputStream, output: OutputStream) {
        try {
            val buffer = ByteArray(16_384)
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                output.write(buffer, 0, count)
                output.flush()
            }
        } catch (_: Exception) {
        }
    }

    private fun relay(s1: Socket, s2: Socket) {
        val t1 = Thread {
            copyStream(s1.inputStream, s2.outputStream)
            runCatching { s2.shutdownOutput() }
        }
        val t2 = Thread {
            copyStream(s2.inputStream, s1.outputStream)
            runCatching { s1.shutdownOutput() }
        }
        t1.isDaemon = true
        t2.isDaemon = true
        t1.start()
        t2.start()
        try {
            t1.join()
            t2.join()
        } finally {
            runCatching { s1.close() }
            runCatching { s2.close() }
        }
    }

    @Synchronized
    fun stop() {
        isRunning = false
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    fun currentPort(): Int = serverSocket?.takeIf { !it.isClosed }?.localPort ?: -1
    fun isRunning(): Boolean = isRunning && currentPort() > 0
}
