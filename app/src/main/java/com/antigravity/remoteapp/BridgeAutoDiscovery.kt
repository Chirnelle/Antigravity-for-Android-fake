package com.antigravity.remoteapp

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zero-touch LAN UDP auto-discovery, proactive PC beacon listener, automatic LAN/Tunnel
 * failover, and persistent health keeper for Antigravity PC Bridge.
 */
object BridgeAutoDiscovery {
    private const val TAG = "BridgeAutoDiscovery"
    private const val DISCOVERY_PORT = 45876
    private const val BEACON_PORT = 45877
    private const val PROBE_PAYLOAD = "AG_BRIDGE_DISCOVER"
    private const val HEALTH_INTERVAL_MS = 30_000L
    private val inFlight = AtomicBoolean(false)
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
        val pairCode = obj.optString("pair_code", "").trim()
        if (lanUrl.isNotEmpty()) AppPrefs.saveBridgeLanUrl(app, lanUrl)
        if (tunnelUrl.isNotEmpty()) AppPrefs.saveBridgeTunnelUrl(app, tunnelUrl)

        val token = AppPrefs.bridgeToken(app)
        if (lanUrl.isNotEmpty() && token.isNotEmpty() && isBridgeHealthy(lanUrl, token)) {
            if (AppPrefs.bridgeUrl(app) != lanUrl) {
                AppPrefs.saveBridgeUrl(app, lanUrl)
                Log.i(TAG, "Proactive PC beacon switched Bridge to LAN $lanUrl")
            }
            updateConnected(true)
            return
        }
        if (lanUrl.isNotEmpty() && pairCode.isNotEmpty()) {
            val exchanged = exchangePairCode(app, lanUrl, pairCode)
            if (exchanged.isNotEmpty()) {
                AppPrefs.saveBridgeUrl(app, lanUrl)
                AppPrefs.saveBridgeToken(app, exchanged)
                Log.i(TAG, "Proactive PC beacon auto-paired at $lanUrl")
                updateConnected(true)
            }
        }
    }

    data class DiscoveryResult(
        val connected: Boolean,
        val url: String = "",
        val host: String = ""
    )

    fun discoverAndPairIfNeeded(
        context: Context,
        force: Boolean = false,
        onDone: ((DiscoveryResult) -> Unit)? = null
    ) {
        val app = context.applicationContext
        if (!inFlight.compareAndSet(false, true)) return
        Thread {
            var result = DiscoveryResult(false)
            try {
                val existingUrl = AppPrefs.bridgeUrl(app)
                val existingToken = AppPrefs.bridgeToken(app)
                if (!force && existingUrl.isNotEmpty() && existingToken.isNotEmpty()) {
                    if (isBridgeHealthy(existingUrl, existingToken)) {
                        result = DiscoveryResult(true, existingUrl, "")
                        updateConnected(true)
                        return@Thread
                    }
                }
                // Automatic failover across remembered LAN and Tunnel endpoints before UDP probe.
                if (existingToken.isNotEmpty()) {
                    for (candidate in listOf(AppPrefs.bridgeLanUrl(app), AppPrefs.bridgeTunnelUrl(app))) {
                        if (candidate.isNotEmpty() && candidate != existingUrl && isBridgeHealthy(candidate, existingToken)) {
                            AppPrefs.saveBridgeUrl(app, candidate)
                            Log.i(TAG, "Bridge failover succeeded -> $candidate")
                            result = DiscoveryResult(true, candidate, "")
                            updateConnected(true)
                            return@Thread
                        }
                    }
                }
                val announced = broadcastProbe()
                if (announced != null) {
                    val url = announced.optString("url", "").trim().trimEnd('/')
                    val tunnelUrl = announced.optString("tunnel_url", "").trim().trimEnd('/')
                    val host = announced.optString("host", "").trim()
                    val pairCode = announced.optString("pair_code", "").trim()
                    if (url.isNotEmpty()) AppPrefs.saveBridgeLanUrl(app, url)
                    if (tunnelUrl.isNotEmpty()) AppPrefs.saveBridgeTunnelUrl(app, tunnelUrl)
                    if (url.isNotEmpty() && pairCode.isNotEmpty()) {
                        val exchangedToken = exchangePairCode(app, url, pairCode)
                        if (exchangedToken.isNotEmpty()) {
                            AppPrefs.saveBridgeUrl(app, url)
                            AppPrefs.saveBridgeToken(app, exchangedToken)
                            Log.i(TAG, "Auto-paired PC Bridge at $url ($host)")
                            result = DiscoveryResult(true, url, host)
                            updateConnected(true)
                        }
                    } else if (url.isNotEmpty() && existingToken.isNotEmpty() && isBridgeHealthy(url, existingToken)) {
                        AppPrefs.saveBridgeUrl(app, url)
                        result = DiscoveryResult(true, url, host)
                        updateConnected(true)
                    }
                }
                if (!result.connected) updateConnected(false)
            } catch (e: Exception) {
                Log.d(TAG, "LAN discovery skipped: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                inFlight.set(false)
                onDone?.let { cb -> mainHandler.post { cb(result) } }
            }
        }.start()
    }

    private fun isBridgeHealthy(baseUrl: String, token: String): Boolean {
        return try {
            val conn = (URL("${baseUrl.trimEnd('/')}/health").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 1500
                readTimeout = 1500
                setRequestProperty("X-Bridge-Token", token)
            }
            try {
                conn.responseCode in 200..299
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            false
        }
    }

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

        val conn = (URL("${baseUrl.trimEnd('/')}/pair/exchange").openConnection() as HttpURLConnection).apply {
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
