package com.antigravity.remoteapp

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Zero-touch LAN UDP auto-discovery, proactive PC beacon listener, automatic LAN/Tunnel
 * failover, and persistent health keeper for Antigravity PC Bridge.
 */
object BridgeAutoDiscovery {
    private const val TAG = "BridgeAutoDiscovery"
    private const val DISCOVERY_PORT = 45876
    private const val BEACON_PORT = 45877
    private const val RECONNECT_PORT = 45878
    private const val PROBE_PAYLOAD = "AG_BRIDGE_DISCOVER"
    private const val RECONNECT_PREFIX = "AG_BRIDGE_RECONNECT"
    private const val HEALTH_INTERVAL_MS = 30_000L
    private val inFlight = AtomicBoolean(false)
    private val discoveryLock = Any()
    private val keeperRunning = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val connectionListeners = CopyOnWriteArraySet<(Boolean) -> Unit>()

    @Volatile
    var isBridgeConnected: Boolean = false
        private set

    private var beaconSocket: DatagramSocket? = null
    private var keeperAppContext: Context? = null

    fun addConnectionListener(listener: (Boolean) -> Unit) {
        connectionListeners.add(listener)
    }

    fun removeConnectionListener(listener: (Boolean) -> Unit) {
        connectionListeners.remove(listener)
    }

    private fun updateConnected(connected: Boolean) {
        val changed = isBridgeConnected != connected
        isBridgeConnected = connected
        if (changed) {
            mainHandler.post {
                for (l in connectionListeners) {
                    try { l(connected) } catch (_: Exception) {}
                }
            }
        }
    }

    internal fun markConnectedFromTrust(connected: Boolean) { updateConnected(connected) }

    /** Starts passive UDP 45877 beacon listener (PC proactive announce) + 30s health/failover loop. */
    fun startAutoReconnect(context: Context) {
        val app = context.applicationContext
        keeperAppContext = app
        if (!keeperRunning.compareAndSet(false, true)) return

        Thread({
            while (keeperRunning.get()) {
                var sock: DatagramSocket? = null
                try {
                    sock = DatagramSocket(null).apply {
                        reuseAddress = true
                        soTimeout = 5000
                        bind(java.net.InetSocketAddress(BEACON_PORT))
                    }
                    beaconSocket = sock
                    val buf = ByteArray(2048)
                    while (keeperRunning.get()) {
                        try {
                            val pkt = DatagramPacket(buf, buf.size)
                            sock.receive(pkt)
                            val raw = String(pkt.data, 0, pkt.length, Charsets.UTF_8).trim()
                            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: continue
                            if (obj.optString("type").equals("ag_bridge_announce", ignoreCase = true)) {
                                handleAnnouncePayload(app, obj)
                            }
                        } catch (_: java.net.SocketTimeoutException) {
                            // Loop to check keeperRunning.
                        }
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "Beacon listener retry: ${e.javaClass.simpleName}")
                    try { Thread.sleep(4000L) } catch (_: InterruptedException) { break }
                } finally {
                    try { sock?.close() } catch (_: Exception) {}
                    if (beaconSocket === sock) beaconSocket = null
                }
            }
        }, "bridge-beacon-rx").apply { isDaemon = true }.start()

        Thread({
            while (keeperRunning.get()) {
                try {
                    Thread.sleep(HEALTH_INTERVAL_MS)
                    if (!keeperRunning.get()) break
                    discoverAndPairIfNeeded(app, force = false)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "bridge-health-keeper").apply { isDaemon = true }.start()
    }

    fun stopAutoReconnect() {
        keeperRunning.set(false)
        try { beaconSocket?.close() } catch (_: Exception) {}
        beaconSocket = null
    }

    /** Called on Wi-Fi/cellular change to immediately fail over between LAN and Tunnel URLs. */
    fun onNetworkChanged(context: Context) {
        discoverAndPairIfNeeded(context.applicationContext, force = false)
    }

    private fun handleAnnouncePayload(app: Context, obj: JSONObject) {
        val lanUrl = obj.optString("url", "").trim().trimEnd('/')
        val tunnelUrl = obj.optString("tunnel_url", "").trim().trimEnd('/')
        val relayUrl = obj.optString("relay_url", "").trim().trimEnd('/')
        val pairCode = obj.optString("pair_code", "").trim()
        val pcDeviceId = obj.optString("pc_device_id", "").trim()
        val compName = obj.optString("computer_name", "").trim()
        val host = obj.optString("host", "").trim()
        val fp = obj.optString("fingerprint", "").trim()
        val pairWindowOpen = obj.optBoolean("pair_window_open", false)
        if (lanUrl.isNotEmpty()) AppPrefs.saveBridgeLanUrl(app, lanUrl)
        if (tunnelUrl.isNotEmpty()) AppPrefs.saveBridgeTunnelUrl(app, tunnelUrl)
        if (relayUrl.startsWith("https://", ignoreCase = true)) AppPrefs.saveBridgeRelayUrl(app, relayUrl)

        val trusted = if (pcDeviceId.isNotEmpty()) TrustedComputerStore.findById(app, pcDeviceId) else null
        if (trusted != null) {
            TrustedComputerStore.upsert(
                app,
                trusted.copy(
                    computerName = compName.ifEmpty { trusted.computerName },
                    hostname = host.ifEmpty { trusted.hostname },
                    fingerprint = fp.ifEmpty { trusted.fingerprint },
                    lanUrl = lanUrl.ifEmpty { trusted.lanUrl },
                    tunnelUrl = tunnelUrl.ifEmpty { trusted.tunnelUrl },
                    relayUrl = if (relayUrl.startsWith("https://", ignoreCase = true)) relayUrl else trusted.relayUrl,
                    lastSeenAtMs = System.currentTimeMillis()
                )
            )
            val tok = TrustedComputerStore.tokenFor(app, pcDeviceId)
            if (trusted.status != ComputerStatus.TRUST_EXPIRED && lanUrl.isNotEmpty() &&
                tok.isNotEmpty() && isBridgeHealthy(app, lanUrl, tok, pcDeviceId)) {
                if (AppPrefs.bridgeUrl(app) != lanUrl) {
                    AppPrefs.saveBridgeUrl(app, lanUrl)
                    Log.i(TAG, "Proactive PC beacon switched Bridge to LAN $lanUrl")
                }
                updateConnected(true)
                return
            }
        }
        val expiredKnown = trusted != null && (trusted.status == ComputerStatus.TRUST_EXPIRED || trusted.isTemporaryExpired())
        val needsTrust = trusted == null || expiredKnown
        if (needsTrust && lanUrl.isNotEmpty() && (expiredKnown || pairCode.isNotEmpty() || pairWindowOpen)) {
            val reason = if (trusted != null) "trust_expired" else "new"
            val cand = BridgeTrustManager.probeComputerInfoSync(
                lanUrl,
                pairCode = pairCode,
                reason = reason
            ) ?: TrustCandidate(
                url = lanUrl,
                lanUrl = lanUrl,
                tunnelUrl = tunnelUrl,
                relayUrl = relayUrl,
                pcDeviceId = pcDeviceId,
                computerName = compName,
                hostname = host,
                fingerprint = fp,
                pairCode = pairCode,
                reason = reason
            )
            BridgeTrustManager.emitTrustCandidate(cand, force = false)
        }
    }

    data class DiscoveryResult(
        val connected: Boolean,
        val url: String = "",
        val host: String = ""
    )

    data class ReconnectResult(
        val connected: Boolean,
        val pcNotified: Boolean
    )

    private fun discoverAndPairSync(app: Context, force: Boolean): DiscoveryResult {
        synchronized(discoveryLock) {
            var result = DiscoveryResult(false)
            try {
                val trustedComputers = TrustedComputerStore.list(app)
                if (trustedComputers.isNotEmpty()) {
                    val activeId = TrustedComputerStore.activeComputer(app)?.pcDeviceId ?: ""
                    val ordered = trustedComputers.sortedBy { if (it.pcDeviceId == activeId) 0 else 1 }
                    for (comp in ordered) {
                        if (comp.status == ComputerStatus.TRUST_EXPIRED || comp.isTemporaryExpired()) {
                            for (u in listOf(comp.activeUrl, comp.lanUrl, comp.tunnelUrl).map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }.distinct()) {
                                val probed = BridgeTrustManager.probeComputerInfoSync(u, reason = "trust_expired")
                                if (probed != null) {
                                    BridgeTrustManager.emitTrustCandidate(
                                        probed.copy(
                                            pcDeviceId = probed.pcDeviceId.ifBlank { comp.pcDeviceId },
                                            computerName = probed.computerName.ifBlank { comp.computerName },
                                            hostname = probed.hostname.ifBlank { comp.hostname },
                                            fingerprint = probed.fingerprint.ifBlank { comp.fingerprint },
                                            reason = "trust_expired"
                                        ),
                                        force = force
                                    )
                                    break
                                }
                            }
                            continue
                        }
                        val tok = TrustedComputerStore.tokenFor(app, comp.pcDeviceId)
                        if (tok.isBlank()) continue
                        val candidateUrls = LinkedHashSet<String>()
                        for (u in listOf(comp.activeUrl, comp.lanUrl, comp.tunnelUrl, comp.relayUrl)) {
                            val clean = u.trim().trimEnd('/')
                            if (clean.isNotEmpty()) candidateUrls.add(clean)
                        }
                        for (u in candidateUrls) {
                            if (isBridgeHealthy(app, u, tok, comp.pcDeviceId, forcePrompt = force)) {
                                if (AppPrefs.bridgeUrl(app) != u) AppPrefs.saveBridgeUrl(app, u)
                                updateConnected(true)
                                return DiscoveryResult(true, u, comp.displayName())
                            }
                        }
                        if (comp.relayUrl.isNotBlank()) {
                            val resolved = tryPromoteFromRelayDirectory(app, comp.relayUrl, tok, allowRelayFallback = true)
                            if (resolved != null &&
                                isBridgeHealthy(app, resolved, tok, comp.pcDeviceId, forcePrompt = force)) {
                                updateConnected(true)
                                return DiscoveryResult(true, resolved, comp.displayName())
                            }
                        }
                    }
                } else {
                    // Strict upgrade for legacy paired computer: never auto-bootstrap or auto-connect.
                    // A healthy legacy endpoint surfaces trust_required and emits the one-time Trust Dialog.
                    val legacyUrl = AppPrefs.bridgeUrl(app)
                    val legacyToken = AppPrefs.bridgeToken(app)
                    if (legacyUrl.isNotBlank() && legacyToken.isNotBlank()) {
                        if (isBridgeHealthy(app, legacyUrl, legacyToken, forcePrompt = force)) {
                            updateConnected(true)
                            return DiscoveryResult(true, legacyUrl, "")
                        }
                    }
                }
                val announced = broadcastProbe()
                if (announced != null) {
                    val url = announced.optString("url", "").trim().trimEnd('/')
                    val tunnelUrl = announced.optString("tunnel_url", "").trim().trimEnd('/')
                    val relayUrl = announced.optString("relay_url", "").trim().trimEnd('/')
                    val host = announced.optString("host", "").trim()
                    val pairCode = announced.optString("pair_code", "").trim()
                    val pcDeviceId = announced.optString("pc_device_id", "").trim()
                    val compName = announced.optString("computer_name", "").trim()
                    val fp = announced.optString("fingerprint", "").trim()
                    val pairWindowOpen = announced.optBoolean("pair_window_open", false)
                    if (url.isNotEmpty()) AppPrefs.saveBridgeLanUrl(app, url)
                    if (tunnelUrl.isNotEmpty()) AppPrefs.saveBridgeTunnelUrl(app, tunnelUrl)
                    if (relayUrl.startsWith("https://", ignoreCase = true)) AppPrefs.saveBridgeRelayUrl(app, relayUrl)
                    val trustedMatch = if (pcDeviceId.isNotEmpty()) TrustedComputerStore.findById(app, pcDeviceId) else null
                    val matchedToken = if (trustedMatch != null) TrustedComputerStore.tokenFor(app, pcDeviceId) else ""
                    if (url.isNotEmpty() && trustedMatch != null && matchedToken.isNotEmpty() &&
                        isBridgeHealthy(app, url, matchedToken, pcDeviceId, forcePrompt = force)) {
                        AppPrefs.saveBridgeUrl(app, url)
                        result = DiscoveryResult(true, url, trustedMatch.displayName().ifBlank { host })
                        updateConnected(true)
                    } else if (url.isNotEmpty() && (pairCode.isNotEmpty() || pairWindowOpen)) {
                        val reason = if (trustedMatch != null && trustedMatch.status == ComputerStatus.TRUST_EXPIRED) "trust_expired" else "new"
                        val cand = BridgeTrustManager.probeComputerInfoSync(
                            url,
                            pairCode = pairCode,
                            reason = reason
                        ) ?: TrustCandidate(
                            url = url,
                            lanUrl = url,
                            tunnelUrl = tunnelUrl,
                            relayUrl = relayUrl,
                            pcDeviceId = pcDeviceId.ifEmpty { trustedMatch?.pcDeviceId ?: "" },
                            computerName = compName.ifEmpty { host.ifEmpty { trustedMatch?.computerName ?: "" } },
                            hostname = host,
                            fingerprint = fp,
                            pairCode = pairCode,
                            reason = reason
                        )
                        BridgeTrustManager.emitTrustCandidate(cand, force = force)
                    }
                }
                if (!result.connected) updateConnected(false)
            } catch (e: Exception) {
                Log.d(TAG, "LAN discovery skipped: ${e.javaClass.simpleName}: ${e.message}")
            }
            return result
        }
    }

    fun discoverAndPairIfNeeded(
        context: Context,
        force: Boolean = false,
        onDone: ((DiscoveryResult) -> Unit)? = null
    ) {
        val app = context.applicationContext
        if (!inFlight.compareAndSet(false, true)) return
        Thread {
            val result = try {
                discoverAndPairSync(app, force)
            } finally {
                inFlight.set(false)
            }
            onDone?.let { cb -> mainHandler.post { cb(result) } }
        }.start()
    }

    private fun hmacSha256Hex(token: String, message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(token.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(message.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun sendReconnectBroadcast(app: Context, token: String): Boolean {
        if (token.isBlank()) return false
        val ts = System.currentTimeMillis()
        val sig = try {
            hmacSha256Hex(token, "ag-bridge-reconnect:$ts")
        } catch (_: Exception) {
            return false
        }
        val payload = "$RECONNECT_PREFIX $ts $sig".toByteArray(Charsets.UTF_8)
        var socket: DatagramSocket? = null
        var sentAny = false
        try {
            socket = DatagramSocket().apply {
                broadcast = true
                soTimeout = 500
            }
            val targets = LinkedHashSet<InetAddress>()
            targets.add(InetAddress.getByName("255.255.255.255"))
            try {
                val ifaces = NetworkInterface.getNetworkInterfaces()
                while (ifaces != null && ifaces.hasMoreElements()) {
                    val iface = ifaces.nextElement()
                    if (!iface.isUp || iface.isLoopback) continue
                    for (ia in iface.interfaceAddresses) {
                        val bcast = ia.broadcast
                        if (bcast is Inet4Address) targets.add(bcast)
                    }
                }
            } catch (_: Exception) {
            }
            for (candidateUrl in listOf(
                AppPrefs.bridgeLanUrl(app),
                AppPrefs.bridgeUrl(app),
                AppPrefs.bridgeTunnelUrl(app)
            )) {
                val host = runCatching { java.net.URI(candidateUrl).host }.getOrNull().orEmpty()
                if (host.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$"))) {
                    runCatching { targets.add(InetAddress.getByName(host)) }
                }
            }
            for (round in 0..1) {
                for (addr in targets) {
                    try {
                        socket.send(DatagramPacket(payload, payload.size, addr, RECONNECT_PORT))
                        sentAny = true
                    } catch (_: Exception) {
                    }
                }
                if (round == 0) {
                    try { Thread.sleep(120L) } catch (_: InterruptedException) {}
                }
            }
        } catch (_: Exception) {
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }
        return sentAny
    }

    /**
     * Tells the PC to restart its bridge (UDP HMAC broadcast + HTTP POST /bridge/reconnect),
     * then polls discovery until the restarted bridge answers again.
     */
    fun triggerPcReconnect(context: Context, onDone: ((ReconnectResult) -> Unit)? = null) {
        val app = context.applicationContext
        Thread({
            // If PC Bridge is already reachable and passes dual-gate check, connect immediately without restarting it.
            val quickCheck = discoverAndPairSync(app, force = true)
            if (quickCheck.connected) {
                mainHandler.post { onDone?.invoke(ReconnectResult(true, false)) }
                return@Thread
            }
            var token = AppPrefs.bridgeToken(app).trim()
            if (token.isEmpty()) {
                val bootstrapped = tryBootstrapFromCloudRun(app)
                if (bootstrapped != null && bootstrapped.connected) {
                    mainHandler.post { onDone?.invoke(ReconnectResult(true, true)) }
                    return@Thread
                }
                token = AppPrefs.bridgeToken(app).trim()
            }
            val relayUrl = AppPrefs.bridgeRelayUrl(app)
                .ifBlank { BuildConfig.BOOTSTRAP_RELAY_URL.trim().trimEnd('/') }
            if (token.isEmpty() && (relayUrl.isEmpty() || BuildConfig.BOOTSTRAP_KEY.isBlank())) {
                mainHandler.post { onDone?.invoke(ReconnectResult(false, false)) }
                return@Thread
            }
            var pcNotified = if (token.isNotEmpty()) sendReconnectBroadcast(app, token) else false
            val candidates = LinkedHashSet<String>()
            for (raw in listOf(
                AppPrefs.bridgeUrl(app),
                AppPrefs.bridgeLanUrl(app),
                AppPrefs.bridgeTunnelUrl(app)
            )) {
                val u = raw.trim().trimEnd('/')
                if (u.isNotEmpty()) candidates.add(u)
            }
            var directHttpNotified = false
            if (token.isNotEmpty()) {
                for (candidate in candidates) {
                    if (BridgeClient.requestBridgeReconnectTo(app, candidate, token)) {
                        pcNotified = true
                        directHttpNotified = true
                        break
                    }
                }
            }
            // If direct LAN/Cloudflare reconnect didn't reach PC, queue reconnect via Cloud Run mailbox.
            if (!directHttpNotified && relayUrl.startsWith("https://", ignoreCase = true)) {
                if (requestRelayReconnect(relayUrl, token)) {
                    pcNotified = true
                }
            }
            try { Thread.sleep(900L) } catch (_: InterruptedException) {}
            val deadline = System.currentTimeMillis() + 25_000L
            var connected = false
            while (System.currentTimeMillis() < deadline) {
                connected = discoverAndPairSync(app, force = true).connected
                if (connected) break
                try { Thread.sleep(1200L) } catch (_: InterruptedException) { break }
            }
            val result = ReconnectResult(connected || isBridgeConnected, pcNotified)
            mainHandler.post { onDone?.invoke(result) }
        }, "bridge-pc-reconnect").apply { isDaemon = true }.start()
    }

    private fun buildBootstrapAuthHeader(): String {
        val key = BuildConfig.BOOTSTRAP_KEY.trim()
        if (key.isEmpty()) return ""
        val ts = System.currentTimeMillis() / 1000L
        val sig = runCatching { hmacSha256Hex(key, "ag-bootstrap-auth:$ts") }.getOrNull().orEmpty()
        return if (sig.isNotEmpty()) "$ts.$sig" else ""
    }

    private fun decryptBootstrapEnvelope(bootstrapKey: String, ivB64: String, ctB64: String): JSONObject? {
        return try {
            val aesKey = MessageDigest.getInstance("SHA-256")
                .digest("ag-bootstrap-v1:$bootstrapKey".toByteArray(Charsets.UTF_8))
            val iv = Base64.decode(ivB64, Base64.DEFAULT)
            val ct = Base64.decode(ctB64, Base64.DEFAULT)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD("ag-bootstrap-v1".toByteArray(Charsets.UTF_8))
            val plain = cipher.doFinal(ct).toString(Charsets.UTF_8)
            JSONObject(plain)
        } catch (e: Exception) {
            Log.w(TAG, "Bootstrap envelope decrypt failed: ${e.javaClass.simpleName}")
            null
        }
    }

    /**
     * Zero-touch bootstrap via Cloud Run `GET /_relay/bootstrap` using personal BuildConfig
     * BOOTSTRAP_RELAY_URL + BOOTSTRAP_KEY. Decrypts AES-256-GCM envelope locally so Cloud Run
     * never sees plaintext bridge tokens.
     */
    private fun tryBootstrapFromCloudRun(app: Context): DiscoveryResult? {
        val relayUrl = AppPrefs.bridgeRelayUrl(app)
            .ifBlank { BuildConfig.BOOTSTRAP_RELAY_URL.trim().trimEnd('/') }
        val bootstrapKey = BuildConfig.BOOTSTRAP_KEY.trim()
        if (TrustedComputerStore.list(app).isEmpty()) return null
        if (!relayUrl.startsWith("https://", ignoreCase = true) || bootstrapKey.isEmpty()) return null
        val authHdr = buildBootstrapAuthHeader()
        if (authHdr.isEmpty()) return null
        return try {
            val conn = LocalSmartDnsProxy.openSmartHttpConnection("$relayUrl/_relay/bootstrap").apply {
                requestMethod = "GET"
                connectTimeout = 4000
                readTimeout = 4000
                instanceFollowRedirects = false
                setRequestProperty("X-Bootstrap-Auth", authHdr)
            }
            val respJson = try {
                if (conn.responseCode !in 200..299) return null
                JSONObject(conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().take(32768) })
            } finally {
                conn.disconnect()
            }
            val env = respJson.optJSONObject("envelope") ?: return null
            val iv = env.optString("iv", "").trim()
            val ct = env.optString("ct", "").trim()
            if (iv.isEmpty() || ct.isEmpty()) return null
            val payload = decryptBootstrapEnvelope(bootstrapKey, iv, ct) ?: return null
            val bridgeToken = payload.optString("bridge_token", "").trim()
            if (bridgeToken.isEmpty()) return null

            val cfUrl = payload.optString("cf_url", "").ifBlank { respJson.optString("cf_url", "") }.trim().trimEnd('/')
            val lanUrl = payload.optString("lan_url", "").trim().trimEnd('/')
            val envRelay = payload.optString("relay_url", "").ifBlank { relayUrl }.trim().trimEnd('/')
            AppPrefs.saveBridgeToken(app, bridgeToken)
            if (envRelay.startsWith("https://", ignoreCase = true)) AppPrefs.saveBridgeRelayUrl(app, envRelay)
            if (lanUrl.isNotEmpty()) AppPrefs.saveBridgeLanUrl(app, lanUrl)
            if (cfUrl.startsWith("https://", ignoreCase = true)) AppPrefs.saveBridgeTunnelUrl(app, cfUrl)

            val preferred = listOf(cfUrl, lanUrl, envRelay)
                .filter { it.isNotEmpty() }
                .firstOrNull {
                    isBridgeHealthy(
                        app,
                        it,
                        bridgeToken,
                        TrustedComputerStore.findByUrl(app, it)?.pcDeviceId ?: ""
                    )
                }
                ?: cfUrl.ifBlank { lanUrl.ifBlank { envRelay } }
            if (preferred.isNotEmpty()) {
                AppPrefs.saveBridgeUrl(app, preferred)
            }
            FcmConfig.ensureFromBridgeIfNeeded(app, force = true)
            Log.i(TAG, "Zero-touch Cloud Run bootstrap succeeded -> $preferred")
            DiscoveryResult(preferred.isNotEmpty(), preferred, "bootstrap")
        } catch (e: Exception) {
            Log.d(TAG, "Cloud Run bootstrap skipped: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun requestRelayReconnect(relayUrl: String, token: String): Boolean {
        val cleanRelay = relayUrl.trim().trimEnd('/')
        if (!cleanRelay.startsWith("https://", ignoreCase = true)) return false
        return try {
            val conn = LocalSmartDnsProxy.openSmartHttpConnection("$cleanRelay/_relay/reconnect").apply {
                requestMethod = "POST"
                connectTimeout = 3500
                readTimeout = 3500
                instanceFollowRedirects = false
                doOutput = true
                if (token.isNotEmpty()) setRequestProperty("X-Bridge-Token", token)
                val authHdr = buildBootstrapAuthHeader()
                if (authHdr.isNotEmpty()) setRequestProperty("X-Bootstrap-Auth", authHdr)
                setRequestProperty("Content-Type", "application/json")
            }
            try {
                conn.outputStream.use { it.write("{}".toByteArray(Charsets.UTF_8)) }
                conn.responseCode in 200..299
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Queries Cloud Run `GET /_relay/endpoint` (lightweight directory; no persistent WS needed):
     * 1. Prefers fresh verified Cloudflare URL (`cf_url`) whenever `cf_healthy == true`.
     * 2. Falls back to Cloud Run relay URL itself only when `allowRelayFallback == true` and PC tunnel is active.
     */
    private fun tryPromoteFromRelayDirectory(
        app: Context,
        relayUrl: String,
        token: String,
        allowRelayFallback: Boolean
    ): String? {
        val cleanRelay = relayUrl.trim().trimEnd('/')
        if (!cleanRelay.startsWith("https://", ignoreCase = true) || token.isEmpty()) return null
        val info = queryRelayEndpoint(cleanRelay, token) ?: return null
        val cfUrl = info.optString("cf_url", "").trim().trimEnd('/')
        val cfHealthy = info.optBoolean("cf_healthy", false)
        val fallbackActive = info.optBoolean("fallback_active", false)
        val pcConnected = info.optBoolean("pc_connected", false)
        val updatedAt = info.optLong("updated_at", 0L)

        if (cfHealthy && cfUrl.startsWith("https://", ignoreCase = true)) {
            if (PushService.verifyBridgeIdentity(cfUrl, token) &&
                isBridgeHealthy(app, cfUrl, token, TrustedComputerStore.findByUrl(app, cfUrl)?.pcDeviceId ?: "")) {
                AppPrefs.saveBridgeTunnelUrl(app, cfUrl)
                AppPrefs.saveBridgeUrl(app, cfUrl)
                if (updatedAt > 0L) AppPrefs.saveBridgeUrlUpdatedAt(app, updatedAt)
                Log.i(TAG, "Dual-insurance Cloud Run directory switched Bridge to Cloudflare $cfUrl")
                return cfUrl
            }
        }
        if (allowRelayFallback && (fallbackActive || pcConnected)) {
            if (PushService.verifyBridgeIdentity(cleanRelay, token) &&
                isBridgeHealthy(app, cleanRelay, token, TrustedComputerStore.findByUrl(app, cleanRelay)?.pcDeviceId ?: "")) {
                AppPrefs.saveBridgeUrl(app, cleanRelay)
                if (updatedAt > 0L) AppPrefs.saveBridgeUrlUpdatedAt(app, updatedAt)
                Log.i(TAG, "Dual-insurance failover switched Bridge to Cloud Run fallback $cleanRelay")
                return cleanRelay
            }
        }
        return null
    }

    private fun queryRelayEndpoint(relayUrl: String, token: String): JSONObject? {
        return try {
            val conn = LocalSmartDnsProxy.openSmartHttpConnection("$relayUrl/_relay/endpoint").apply {
                requestMethod = "GET"
                connectTimeout = 2500
                readTimeout = 2500
                instanceFollowRedirects = false
                setRequestProperty("X-Bridge-Token", token)
            }
            try {
                if (conn.responseCode !in 200..299) return null
                val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().take(8192) }
                JSONObject(text)
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun isBridgeHealthy(
        app: Context,
        baseUrl: String,
        token: String,
        expectedPcId: String = "",
        forcePrompt: Boolean = false
    ): Boolean = BridgeTrustManager.checkDualGateHealth(app, baseUrl, token, expectedPcId, forcePrompt)

    private fun broadcastProbe(): JSONObject? {
        var socket: DatagramSocket? = null
        return try {
            socket = DatagramSocket().apply {
                broadcast = true
                soTimeout = 1600
            }
            val payload = PROBE_PAYLOAD.toByteArray(Charsets.UTF_8)
            val targets = LinkedHashSet<InetAddress>()
            targets.add(InetAddress.getByName("255.255.255.255"))
            try {
                val ifaces = NetworkInterface.getNetworkInterfaces()
                while (ifaces != null && ifaces.hasMoreElements()) {
                    val iface = ifaces.nextElement()
                    if (!iface.isUp || iface.isLoopback) continue
                    for (ia in iface.interfaceAddresses) {
                        val bcast = ia.broadcast
                        if (bcast is Inet4Address) targets.add(bcast)
                    }
                }
            } catch (_: Exception) {
            }
            for (addr in targets) {
                try {
                    socket.send(DatagramPacket(payload, payload.size, addr, DISCOVERY_PORT))
                } catch (_: Exception) {
                }
            }
            val buf = ByteArray(2048)
            val resp = DatagramPacket(buf, buf.size)
            socket.receive(resp)
            val text = String(resp.data, 0, resp.length, Charsets.UTF_8).trim()
            val obj = JSONObject(text)
            if (obj.optString("type") == "ag_bridge_announce") obj else null
        } catch (_: Exception) {
            null
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun exchangePairCode(app: Context, baseUrl: String, pairCode: String): String {
        val deviceId = try {
            Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
        } catch (_: Exception) {
            ""
        }
        val body = JSONObject()
            .put("pair_code", pairCode)
            .put("device_id", deviceId)
            .put("device_name", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            .toString()
            .toByteArray(Charsets.UTF_8)

        val conn = LocalSmartDnsProxy.openSmartHttpConnection("${baseUrl.trimEnd('/')}/pair/exchange").apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 3500
            readTimeout = 3500
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        return try {
            conn.outputStream.use { it.write(body) }
            if (conn.responseCode !in 200..299) return ""
            val respText = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            JSONObject(respText).optString("token", "").trim()
        } catch (_: Exception) {
            ""
        } finally {
            conn.disconnect()
        }
    }
}
