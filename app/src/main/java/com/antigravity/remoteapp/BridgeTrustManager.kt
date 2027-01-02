package com.antigravity.remoteapp

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.util.concurrent.CopyOnWriteArraySet

data class TrustCandidate(
    val url: String,
    val lanUrl: String = "",
    val tunnelUrl: String = "",
    val relayUrl: String = "",
    val pcDeviceId: String = "",
    val computerName: String = "",
    val hostname: String = "",
    val fingerprint: String = "",
    val pairCode: String = "",
    val legacyToken: String = "",
    val agRunning: Boolean = false,
    val signedIn: Boolean = false,
    val activeAccountHash: String = "",
    val activeAccountHint: String = "",
    val reason: String = "new"
) {
    fun displayName(): String =
        computerName.ifBlank { hostname }.ifBlank { pcDeviceId.take(12) }.ifBlank { url }
}

object BridgeTrustManager {
    private const val TAG = "BridgeTrustManager"
    private const val PROMPT_THROTTLE_MS = 90_000L
    private val mainHandler = Handler(Looper.getMainLooper())
    private val throttleLock = Any()
    private val promptThrottle = HashMap<String, Long>()

    private val pcAccountMatchedListeners =
        CopyOnWriteArraySet<(String, AccountSlot) -> Unit>()
    private val trustPromptListeners =
        CopyOnWriteArraySet<(TrustCandidate) -> Unit>()
    private val computersChangedListeners =
        CopyOnWriteArraySet<() -> Unit>()

    @Volatile
    var lastPendingCandidate: TrustCandidate? = null
    @Volatile
    var lastBlockReason: String = ""
    @Volatile
    var activePcDeviceId: String = ""

    fun addPcAccountMatchedListener(listener: (String, AccountSlot) -> Unit) {
        pcAccountMatchedListeners.add(listener)
    }

    fun removePcAccountMatchedListener(listener: (String, AccountSlot) -> Unit) {
        pcAccountMatchedListeners.remove(listener)
    }

    fun addTrustPromptListener(listener: (TrustCandidate) -> Unit) {
        trustPromptListeners.add(listener)
    }

    fun removeTrustPromptListener(listener: (TrustCandidate) -> Unit) {
        trustPromptListeners.remove(listener)
    }

    fun addComputersChangedListener(listener: () -> Unit) {
        computersChangedListeners.add(listener)
    }

    fun removeComputersChangedListener(listener: () -> Unit) {
        computersChangedListeners.remove(listener)
    }

    /** Comma-separated SHA-256 hashes of every signed-in account email. */
    fun accountHashesHeader(context: Context): String =
        AccountRegistry.signedInEmailHashes(context).joinToString(",")

    /** Best currently trusted PC endpoint and its stored bridge token. */
    fun activeTrustedEndpoint(context: Context): Pair<String, String>? {
        val computer = TrustedComputerStore.findById(context, activePcDeviceId)
            ?: TrustedComputerStore.activeComputer(context)
            ?: return null
        val url = computer.activeUrl.trim().trimEnd('/')
            .ifBlank { computer.lanUrl.trim().trimEnd('/') }
            .ifBlank { computer.tunnelUrl.trim().trimEnd('/') }
            .ifBlank { computer.relayUrl.trim().trimEnd('/') }
        if (url.isEmpty()) return null
        val token = TrustedComputerStore.tokenFor(context, computer.pcDeviceId)
            .ifBlank { AppPrefs.bridgeToken(context) }
        return url to token
    }

    fun notifyComputersChanged() {
        mainHandler.post {
            for (listener in computersChangedListeners) {
                try { listener() } catch (_: Exception) { }
            }
        }
    }

    internal fun notifyPcAccountMatched(pcDeviceId: String, slot: AccountSlot) {
        if (pcDeviceId.isNotBlank()) activePcDeviceId = pcDeviceId
        lastBlockReason = ""
        Log.i(TAG, "PC account matched: $pcDeviceId -> ${slot.email.ifBlank { slot.id }}")
        mainHandler.post {
            for (listener in pcAccountMatchedListeners) {
                try { listener(pcDeviceId, slot) } catch (_: Exception) { }
            }
        }
    }

    fun emitTrustCandidate(cand: TrustCandidate, force: Boolean = false) {
        if (!force && BridgeAutoDiscovery.isBridgeConnected &&
            cand.pcDeviceId.isNotBlank() && cand.pcDeviceId == activePcDeviceId) {
            lastPendingCandidate = null
            return
        }
        lastPendingCandidate = cand
        if (cand.reason == "trust_expired" || cand.reason == "trust_required") {
            lastBlockReason = cand.reason
        }
        val key = "${cand.pcDeviceId.ifBlank { cand.url }.trim()}:${cand.reason}"
        val now = System.currentTimeMillis()
        synchronized(throttleLock) {
            val last = promptThrottle[key] ?: 0L
            if (!force && last > 0L && now - last < PROMPT_THROTTLE_MS) {
                Log.d(TAG, "Trust prompt throttled for ${cand.displayName()}")
                notifyComputersChanged()
                return
            }
            promptThrottle[key] = now
            if (promptThrottle.size > 64) {
                val cutoff = now - PROMPT_THROTTLE_MS
                promptThrottle.entries.removeAll { it.value < cutoff }
            }
        }
        Log.i(TAG, "Trust candidate: ${cand.displayName()} reason=${cand.reason} url=${cand.url}")
        notifyComputersChanged()
        mainHandler.post {
            for (listener in trustPromptListeners) {
                try { listener(cand) } catch (_: Exception) { }
            }
        }
    }

    internal fun parseCandidateFromJson(
        baseUrl: String,
        obj: JSONObject,
        pairCode: String = "",
        legacyToken: String = "",
        reason: String = "new"
    ): TrustCandidate {
        fun pick(vararg keys: String): String {
            for (key in keys) {
                val v = obj.optString(key, "").trim()
                if (v.isNotEmpty()) return v
            }
            return ""
        }

        val lanUrl = pick("lan_url", "lanUrl").trimEnd('/')
        val tunnelUrl = pick("tunnel_url", "tunnelUrl").trimEnd('/')
        val relayUrl = pick("relay_url", "relayUrl").trimEnd('/')
        val cleanedBase = baseUrl.trim().trimEnd('/')
        val url = cleanedBase.ifBlank { lanUrl }.ifBlank { tunnelUrl }.ifBlank { relayUrl }
        var activeHash = pick("active_account_hash", "activeAccountHash")
        if (activeHash.isEmpty()) {
            val arr: JSONArray? = obj.optJSONArray("account_hashes")
                ?: obj.optJSONArray("accountHashes")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val h = arr.optString(i, "").trim()
                    if (h.isNotEmpty()) { activeHash = h; break }
                }
            }
        }
        return TrustCandidate(
            url = url,
            lanUrl = lanUrl,
            tunnelUrl = tunnelUrl,
            relayUrl = relayUrl,
            pcDeviceId = pick("pc_device_id", "pcDeviceId", "device_id", "deviceId"),
            computerName = pick("computer_name", "computerName", "name"),
            hostname = pick("hostname"),
            fingerprint = pick("fingerprint"),
            pairCode = pairCode.trim().ifEmpty { pick("pair_code", "pairCode") },
            legacyToken = legacyToken.trim().ifEmpty { pick("legacy_token", "legacyToken") },
            agRunning = obj.optBoolean("ag_running", obj.optBoolean("agRunning", false)),
            signedIn = obj.optBoolean("signed_in", obj.optBoolean("signedIn", false)),
            activeAccountHash = activeHash,
            activeAccountHint = pick("active_account_hint", "activeAccountHint", "email"),
            reason = reason
        )
    }

    internal fun readResponseJson(conn: HttpURLConnection, code: Int): JSONObject {
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = try {
            stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText().take(65536) }.orEmpty()
        } catch (_: Exception) {
            ""
        }
        if (text.isBlank()) return JSONObject()
        return try {
            JSONObject(text)
        } catch (_: Exception) {
            JSONObject().put("raw", text.take(512))
        }
    }
    fun checkDualGateHealth(
        app: Context,
        baseUrl: String,
        token: String,
        expectedPcId: String = "",
        forcePrompt: Boolean = false
    ): Boolean {
        val cleanUrl = baseUrl.trim().trimEnd('/')
        if (cleanUrl.isEmpty()) return false

        val (code, obj) = try {
            val conn = LocalSmartDnsProxy.openSmartHttpConnection("$cleanUrl/health").apply {
                requestMethod = "GET"
                connectTimeout = 2000
                readTimeout = 2000
                instanceFollowRedirects = false
                setRequestProperty("X-Bridge-Token", token)
                setRequestProperty("X-Account-Hashes", accountHashesHeader(app))
            }
            try {
                val responseCode = conn.responseCode
                responseCode to readResponseJson(conn, responseCode)
            } finally {
                try { conn.disconnect() } catch (_: Exception) { }
            }
        } catch (e: Exception) {
            Log.d(TAG, "checkDualGateHealth failed for $cleanUrl: ${e.javaClass.simpleName}")
            lastBlockReason = "offline"
            return false
        }

        if (code == 401) {
            val err = obj.optString("error").trim().lowercase()
            if (err == "trust_required" || err == "trust_expired") {
                val pcId = obj.optString("pc_device_id").trim().ifBlank { expectedPcId }
                if (err == "trust_expired" && pcId.isNotEmpty()) {
                    TrustedComputerStore.markTemporaryExpired(app, pcId)
                }
                lastBlockReason = err
                WebViewHolder.setPcLoggedInAccountIds(TrustedComputerStore.connectedAccountIds(app))
                val baseCand = parseCandidateFromJson(
                    cleanUrl,
                    obj,
                    legacyToken = if (err == "trust_required") token else "",
                    reason = err
                )
                val cand = if (baseCand.pcDeviceId.isBlank() && pcId.isNotBlank()) {
                    baseCand.copy(pcDeviceId = pcId)
                } else {
                    baseCand
                }
                emitTrustCandidate(cand, force = forcePrompt)
                return false
            }
        }

        if (code !in 200..299) return false

        val pcId = obj.optString("pc_device_id", "").trim()
            .ifBlank { obj.optString("pcDeviceId", "").trim() }
            .ifBlank { expectedPcId }
        val agRunning = obj.optBoolean("ag_running", obj.optBoolean("agRunning", false))
        val signedIn = obj.optBoolean("signed_in", obj.optBoolean("signedIn", false))
        val activeHash = obj.optString("active_account_hash", "").trim()
            .ifBlank { obj.optString("activeAccountHash", "").trim() }
        val activeHint = obj.optString("active_account_hint", "").trim()
            .ifBlank { obj.optString("activeAccountHint", "").trim() }
        val accountMatched = obj.optBoolean("account_matched", obj.optBoolean("accountMatched", false))
        val compName = obj.optString("computer_name", "").trim()
            .ifBlank { obj.optString("computerName", "").trim() }
        val host = obj.optString("hostname", "").trim()
        val fp = obj.optString("fingerprint", "").trim()

        // Gate 1: Trust
        val trusted = if (pcId.isNotEmpty()) TrustedComputerStore.findById(app, pcId) else null
        if (trusted == null || TrustedComputerStore.tokenFor(app, pcId).isEmpty()) {
            lastBlockReason = "trust_required"
            emitTrustCandidate(
                parseCandidateFromJson(cleanUrl, obj, legacyToken = token, reason = "trust_required"),
                force = forcePrompt
            )
            return false
        }

        // Local temporary-trust expiry
        if (trusted.isTemporaryExpired(agRunningNow = agRunning)) {
            TrustedComputerStore.markTemporaryExpired(app, pcId)
            lastBlockReason = "trust_expired"
            WebViewHolder.setPcLoggedInAccountIds(TrustedComputerStore.connectedAccountIds(app))
            emitTrustCandidate(
                parseCandidateFromJson(cleanUrl, obj, reason = "trust_expired"),
                force = forcePrompt
            )
            return false
        }

        // Gate 2: Same-Account
        if (!agRunning || !signedIn || activeHash.isEmpty()) {
            TrustedComputerStore.updateStatus(
                app,
                pcId,
                ComputerStatus.PAUSED_PC_SIGNED_OUT,
                activeUrl = cleanUrl,
                computerName = compName.ifBlank { null },
                hostname = host.ifBlank { null },
                fingerprint = fp.ifBlank { null },
                agRunning = agRunning,
                matchedAccountId = "",
                matchedEmail = "",
                matchedEmailHint = activeHint
            )
            lastBlockReason = "pc_signed_out"
            WebViewHolder.setPcLoggedInAccountIds(TrustedComputerStore.connectedAccountIds(app))
            notifyComputersChanged()
            return false
        }

        val matchedSlot = AccountRegistry.findByEmailHash(app, activeHash)
        if (matchedSlot == null || !accountMatched) {
            TrustedComputerStore.updateStatus(
                app,
                pcId,
                ComputerStatus.PAUSED_ACCOUNT_MISMATCH,
                activeUrl = cleanUrl,
                computerName = compName.ifBlank { null },
                hostname = host.ifBlank { null },
                fingerprint = fp.ifBlank { null },
                agRunning = true,
                matchedAccountId = "",
                matchedEmail = "",
                matchedEmailHint = activeHint
            )
            lastBlockReason = "account_mismatch"
            WebViewHolder.setPcLoggedInAccountIds(TrustedComputerStore.connectedAccountIds(app))
            notifyComputersChanged()
            return false
        }

        // Both gates pass
        val stateChanged = !BridgeAutoDiscovery.isBridgeConnected ||
            trusted.status != ComputerStatus.CONNECTED ||
            trusted.lastMatchedAccountId != matchedSlot.id ||
            trusted.activeUrl != cleanUrl ||
            activePcDeviceId != pcId ||
            lastPendingCandidate != null ||
            lastBlockReason.isNotEmpty()
        TrustedComputerStore.updateStatus(
            app,
            pcId,
            ComputerStatus.CONNECTED,
            activeUrl = cleanUrl,
            computerName = compName.ifBlank { null },
            hostname = host.ifBlank { null },
            fingerprint = fp.ifBlank { null },
            agRunning = true,
            matchedAccountId = matchedSlot.id,
            matchedEmail = matchedSlot.email,
            matchedEmailHint = activeHint
        )
        TrustedComputerStore.setActiveComputerId(app, pcId)
        activePcDeviceId = pcId
        lastBlockReason = ""
        lastPendingCandidate = null
        if (AppPrefs.bridgeUrl(app) != cleanUrl) AppPrefs.saveBridgeUrl(app, cleanUrl)
        if (AppPrefs.bridgeToken(app) != token) AppPrefs.saveBridgeToken(app, token)
        WebViewHolder.setPcLoggedInAccountIds(TrustedComputerStore.connectedAccountIds(app))
        BridgeAutoDiscovery.markConnectedFromTrust(true)
        if (stateChanged) {
            notifyPcAccountMatched(pcId, matchedSlot)
            notifyComputersChanged()
        }
        return true
    }

    fun probeComputerInfoSync(
        baseUrl: String,
        pairCode: String = "",
        legacyToken: String = "",
        reason: String = "new"
    ): TrustCandidate? {
        val cleanUrl = baseUrl.trim().trimEnd('/')
        if (cleanUrl.isEmpty()) return null
        return try {
            val conn = LocalSmartDnsProxy.openSmartHttpConnection("$cleanUrl/pair/info").apply {
                requestMethod = "GET"
                connectTimeout = 2000
                readTimeout = 2000
                instanceFollowRedirects = false
            }
            try {
                val code = conn.responseCode
                if (code !in 200..299) return null
                val obj = readResponseJson(conn, code)
                parseCandidateFromJson(
                    cleanUrl,
                    obj,
                    pairCode = pairCode,
                    legacyToken = legacyToken,
                    reason = reason
                )
            } finally {
                try { conn.disconnect() } catch (_: Exception) { }
            }
        } catch (e: Exception) {
            Log.d(TAG, "probeComputerInfoSync failed for $cleanUrl: ${e.javaClass.simpleName}")
            null
        }
    }

    fun probeComputerInfo(
        baseUrl: String,
        pairCode: String = "",
        legacyToken: String = "",
        reason: String = "new",
        onDone: (TrustCandidate?) -> Unit
    ) {
        Thread({
            val result = probeComputerInfoSync(baseUrl, pairCode, legacyToken, reason)
            mainHandler.post { onDone(result) }
        }, "bridge-probe-info").apply { isDaemon = true }.start()
    }

    private fun phoneDeviceId(app: Context): String {
        val fromPrefs = AppPrefs.deviceId(app).trim()
        if (fromPrefs.isNotEmpty()) return fromPrefs
        return try {
            Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID)
                .orEmpty().trim()
        } catch (_: Exception) {
            ""
        }
    }

    fun trustAndPairComputer(
        context: Context,
        candidate: TrustCandidate,
        trustMode: TrustMode,
        onDone: (Boolean, String) -> Unit
    ) {
        val app = context.applicationContext
        Thread({
            var ok = false
            var msg = ""
            try {
                var eff = candidate
                if (eff.activeAccountHash.isBlank() || eff.pcDeviceId.isBlank()) {
                    val reprobed = probeComputerInfoSync(
                        baseUrl = eff.url,
                        pairCode = eff.pairCode,
                        legacyToken = eff.legacyToken,
                        reason = eff.reason
                    )
                    if (reprobed != null) {
                        eff = eff.copy(
                            url = eff.url.ifBlank { reprobed.url },
                            pcDeviceId = reprobed.pcDeviceId.ifBlank { eff.pcDeviceId },
                            computerName = reprobed.computerName.ifBlank { eff.computerName },
                            hostname = reprobed.hostname.ifBlank { eff.hostname },
                            fingerprint = reprobed.fingerprint.ifBlank { eff.fingerprint },
                            agRunning = reprobed.agRunning,
                            signedIn = reprobed.signedIn,
                            activeAccountHash = reprobed.activeAccountHash.ifBlank { eff.activeAccountHash },
                            activeAccountHint = reprobed.activeAccountHint.ifBlank { eff.activeAccountHint },
                            lanUrl = eff.lanUrl.ifBlank { reprobed.lanUrl },
                            tunnelUrl = eff.tunnelUrl.ifBlank { reprobed.tunnelUrl },
                            relayUrl = eff.relayUrl.ifBlank { reprobed.relayUrl }
                        )
                    }
                }
                val cleanUrl = eff.url.trim().trimEnd('/')
                val hashes = AccountRegistry.signedInEmailHashes(app)

                if (hashes.isEmpty()) {
                    msg = "Sign in to your Google account on this phone first."
                } else if (!eff.agRunning || !eff.signedIn || eff.activeAccountHash.isBlank()) {
                    msg = "Antigravity on this computer is closed or signed out."
                } else if (eff.activeAccountHash !in hashes) {
                    msg = "This computer is signed into ${eff.activeAccountHint.ifBlank { "a different account" }}, which is not signed in on this phone."
                } else {
                    val useExchange = eff.pairCode.isNotBlank()
                    val useUpgrade = !useExchange && eff.legacyToken.isNotBlank()
                    if (!useExchange && !useUpgrade) {
                        msg = "Pairing code required. Please scan the PC pairing QR code."
                    } else {
                        val path = if (useExchange) "/pair/exchange" else "/pair/upgrade"
                        val bodyObj = JSONObject()
                            .put("device_id", phoneDeviceId(app))
                            .put("device_name", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
                            .put("trust_mode", trustMode.wire)
                            .put("account_hashes", JSONArray(hashes.toList()))
                        if (useExchange) bodyObj.put("pair_code", eff.pairCode)
                        val body = bodyObj.toString().toByteArray(Charsets.UTF_8)

                        var code = -1
                        var resp = JSONObject()
                        try {
                            val conn = LocalSmartDnsProxy.openSmartHttpConnection("$cleanUrl$path").apply {
                                requestMethod = "POST"
                                doOutput = true
                                connectTimeout = 8000
                                readTimeout = 8000
                                instanceFollowRedirects = false
                                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                                setRequestProperty("X-Account-Hashes", hashes.joinToString(","))
                                if (useUpgrade) setRequestProperty("X-Bridge-Token", eff.legacyToken)
                            }
                            try {
                                conn.outputStream.use { it.write(body) }
                                code = conn.responseCode
                                resp = readResponseJson(conn, code)
                            } finally {
                                try { conn.disconnect() } catch (_: Exception) { }
                            }
                        } catch (e: Exception) {
                            Log.d(TAG, "trustAndPairComputer request failed: ${e.javaClass.simpleName}")
                            code = -1
                        }

                        if (code == 200) {
                            val devToken = resp.optString("device_token").ifBlank {
                                resp.optString("token")
                            }.trim()
                            val pcId = resp.optString("pc_device_id").ifBlank { eff.pcDeviceId }
                                .ifBlank { cleanUrl }
                            val activeHash = resp.optString("active_account_hash").trim()
                                .ifBlank { eff.activeAccountHash }
                            val activeHint = resp.optString("active_account_hint").trim()
                                .ifBlank { eff.activeAccountHint }
                            val matched = AccountRegistry.findByEmailHash(app, activeHash)
                            val now = System.currentTimeMillis()
                            TrustedComputerStore.upsert(
                                app,
                                TrustedComputer(
                                    pcDeviceId = pcId,
                                    computerName = eff.computerName.ifBlank { eff.hostname }
                                        .ifBlank { pcId.take(12) },
                                    hostname = eff.hostname,
                                    fingerprint = eff.fingerprint,
                                    lanUrl = eff.lanUrl,
                                    tunnelUrl = eff.tunnelUrl,
                                    relayUrl = eff.relayUrl,
                                    activeUrl = cleanUrl,
                                    trustMode = trustMode,
                                    trustedAtMs = now,
                                    lastSeenAtMs = now,
                                    lastMatchedAccountId = matched?.id.orEmpty(),
                                    lastMatchedEmail = matched?.email.orEmpty(),
                                    lastMatchedEmailHint = activeHint,
                                    status = ComputerStatus.CONNECTED,
                                    agRunningLastKnown = true,
                                    sawClosedAfterGrace = false
                                ),
                                token = devToken,
                                makeActive = true
                            )
                            AppPrefs.saveBridgeUrl(app, cleanUrl)
                            AppPrefs.saveBridgeToken(app, devToken)
                            if (eff.lanUrl.isNotBlank()) AppPrefs.saveBridgeLanUrl(app, eff.lanUrl)
                            if (eff.tunnelUrl.isNotBlank()) AppPrefs.saveBridgeTunnelUrl(app, eff.tunnelUrl)
                            if (eff.relayUrl.isNotBlank()) AppPrefs.saveBridgeRelayUrl(app, eff.relayUrl)
                            activePcDeviceId = pcId
                            lastBlockReason = ""
                            lastPendingCandidate = null
                            WebViewHolder.setPcLoggedInAccountIds(
                                TrustedComputerStore.connectedAccountIds(app)
                            )
                            BridgeAutoDiscovery.markConnectedFromTrust(true)
                            if (matched != null) notifyPcAccountMatched(pcId, matched)
                            notifyComputersChanged()
                            ok = true
                            msg = ""
                        } else {
                            val err = resp.optString("error").trim().lowercase()
                            msg = when (err) {
                                "account_mismatch" ->
                                    "This computer is signed into a different account than the one on this phone."
                                "pc_signed_out" ->
                                    "Antigravity on this computer is closed or signed out."
                                "pair_code_expired" ->
                                    "The pairing code has expired. Please refresh the QR code on the computer."
                                "invalid_pair_code" ->
                                    "Invalid pairing code. Please scan the QR code again."
                                else ->
                                    if (err.isNotBlank()) "Pairing failed: $err" else "Pairing failed. Please try again."
                            }
                            ok = false
                        }
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "trustAndPairComputer failed: ${e.javaClass.simpleName}")
                ok = false
                msg = "Pairing failed. Please try again."
            }
            mainHandler.post { onDone(ok, msg) }
        }, "bridge-trust-pair").apply { isDaemon = true }.start()
    }

    fun revokeTrustedComputer(
        context: Context,
        pcDeviceId: String,
        onDone: ((Boolean) -> Unit)? = null
    ) {
        val app = context.applicationContext
        val existing = TrustedComputerStore.findById(app, pcDeviceId)
        val tok = TrustedComputerStore.tokenFor(app, pcDeviceId)
        TrustedComputerStore.revoke(app, pcDeviceId)
        if (lastPendingCandidate?.pcDeviceId == pcDeviceId) {
            lastPendingCandidate = null
        }
        val next = activeTrustedEndpoint(app)
        if (activePcDeviceId == pcDeviceId || next == null) {
            if (next != null) {
                AppPrefs.saveBridgeUrl(app, next.first)
                AppPrefs.saveBridgeToken(app, next.second)
            } else {
                AppPrefs.saveBridgeToken(app, "")
                AppPrefs.saveBridgeUrl(app, "")
                activePcDeviceId = ""
                BridgeAutoDiscovery.markConnectedFromTrust(false)
            }
        }
        WebViewHolder.setPcLoggedInAccountIds(TrustedComputerStore.connectedAccountIds(app))
        notifyComputersChanged()

        Thread({
            if (existing != null && tok.isNotBlank()) {
                val urls = listOf(existing.activeUrl, existing.lanUrl, existing.tunnelUrl)
                    .map { it.trim().trimEnd('/') }
                    .filter { it.isNotEmpty() }
                    .distinct()
                for (u in urls) {
                    try {
                        val conn = LocalSmartDnsProxy.openSmartHttpConnection("$u/pair/revoke").apply {
                            requestMethod = "POST"
                            connectTimeout = 3000
                            readTimeout = 3000
                            instanceFollowRedirects = false
                            setRequestProperty("X-Bridge-Token", tok)
                        }
                        try {
                            conn.responseCode
                        } finally {
                            try { conn.disconnect() } catch (_: Exception) { }
                        }
                        break
                    } catch (_: Exception) { }
                }
            }
            mainHandler.post { onDone?.invoke(true) }
        }, "bridge-trust-revoke").apply { isDaemon = true }.start()
    }

    fun onAuthOrAccountBlocked(
        context: Context,
        httpCode: Int,
        errorCode: String,
        pcDeviceId: String = ""
    ) {
        val app = context.applicationContext
        val pcId = pcDeviceId.ifBlank { activePcDeviceId }
            .ifBlank { TrustedComputerStore.activeComputer(app)?.pcDeviceId.orEmpty() }
        lastBlockReason = errorCode
        if (pcId.isNotBlank()) {
            when {
                errorCode == "trust_expired" ->
                    TrustedComputerStore.markTemporaryExpired(app, pcId)
                errorCode == "pc_signed_out" ->
                    TrustedComputerStore.updateStatus(
                        app, pcId, ComputerStatus.PAUSED_PC_SIGNED_OUT
                    )
                httpCode == 403 || errorCode == "account_mismatch" ->
                    TrustedComputerStore.updateStatus(
                        app, pcId, ComputerStatus.PAUSED_ACCOUNT_MISMATCH
                    )
            }
        }
        WebViewHolder.setPcLoggedInAccountIds(TrustedComputerStore.connectedAccountIds(app))
        BridgeAutoDiscovery.markConnectedFromTrust(false)
        notifyComputersChanged()
    }
}
