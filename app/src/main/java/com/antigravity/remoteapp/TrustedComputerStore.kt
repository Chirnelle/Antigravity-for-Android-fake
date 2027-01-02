package com.antigravity.remoteapp

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

enum class TrustMode(val wire: String) {
    PERMANENT("permanent"),
    TEMPORARY("temporary");

    companion object {
        fun fromWire(v: String?): TrustMode =
            if (v.equals("temporary", ignoreCase = true)) TEMPORARY else PERMANENT
    }
}

enum class ComputerStatus {
    CONNECTED,
    PAUSED_ACCOUNT_MISMATCH,
    PAUSED_PC_SIGNED_OUT,
    TRUST_EXPIRED,
    OFFLINE
}

data class TrustedComputer(
    val pcDeviceId: String,
    val computerName: String,
    val hostname: String = "",
    val fingerprint: String = "",
    val lanUrl: String = "",
    val tunnelUrl: String = "",
    val relayUrl: String = "",
    val activeUrl: String = "",
    val trustMode: TrustMode = TrustMode.PERMANENT,
    val trustedAtMs: Long = System.currentTimeMillis(),
    val lastSeenAtMs: Long = System.currentTimeMillis(),
    val lastMatchedAccountId: String = "",
    val lastMatchedEmail: String = "",
    val lastMatchedEmailHint: String = "",
    val status: ComputerStatus = ComputerStatus.OFFLINE,
    val agRunningLastKnown: Boolean = false,
    val sawClosedAfterGrace: Boolean = false
) {
    fun displayName(): String =
        computerName.ifBlank { hostname }.ifBlank { pcDeviceId.take(12) }

    fun isTemporaryExpired(
        nowMs: Long = System.currentTimeMillis(),
        agRunningNow: Boolean? = null
    ): Boolean {
        if (trustMode != TrustMode.TEMPORARY) return false
        if (sawClosedAfterGrace) return true
        if (nowMs - trustedAtMs < TrustedComputerStore.TEMP_TRUST_GRACE_MS) return false
        return agRunningNow == false
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("pcDeviceId", pcDeviceId)
        put("computerName", computerName)
        put("hostname", hostname)
        put("fingerprint", fingerprint)
        put("lanUrl", lanUrl)
        put("tunnelUrl", tunnelUrl)
        put("relayUrl", relayUrl)
        put("activeUrl", activeUrl)
        put("trustMode", trustMode.wire)
        put("trustedAtMs", trustedAtMs)
        put("lastSeenAtMs", lastSeenAtMs)
        put("lastMatchedAccountId", lastMatchedAccountId)
        put("lastMatchedEmail", lastMatchedEmail)
        put("lastMatchedEmailHint", lastMatchedEmailHint)
        put("status", status.name)
        put("agRunningLastKnown", agRunningLastKnown)
        put("sawClosedAfterGrace", sawClosedAfterGrace)
    }

    companion object {
        fun fromJson(o: JSONObject): TrustedComputer? {
            val id = o.optString("pcDeviceId", "").trim()
            if (id.isEmpty()) return null
            return TrustedComputer(
                pcDeviceId = id,
                computerName = o.optString("computerName", ""),
                hostname = o.optString("hostname", ""),
                fingerprint = o.optString("fingerprint", ""),
                lanUrl = o.optString("lanUrl", ""),
                tunnelUrl = o.optString("tunnelUrl", ""),
                relayUrl = o.optString("relayUrl", ""),
                activeUrl = o.optString("activeUrl", ""),
                trustMode = TrustMode.fromWire(o.optString("trustMode", "")),
                trustedAtMs = o.optLong("trustedAtMs", System.currentTimeMillis()),
                lastSeenAtMs = o.optLong("lastSeenAtMs", System.currentTimeMillis()),
                lastMatchedAccountId = o.optString("lastMatchedAccountId", ""),
                lastMatchedEmail = o.optString("lastMatchedEmail", ""),
                lastMatchedEmailHint = o.optString("lastMatchedEmailHint", ""),
                status = statusFromWire(o.optString("status", "")),
                agRunningLastKnown = o.optBoolean("agRunningLastKnown", false),
                sawClosedAfterGrace = o.optBoolean("sawClosedAfterGrace", false)
            )
        }

        private fun statusFromWire(v: String?): ComputerStatus =
            ComputerStatus.values().firstOrNull { it.name.equals(v, ignoreCase = true) }
                ?: ComputerStatus.OFFLINE
    }
}

object TrustedComputerStore {
    const val TEMP_TRUST_GRACE_MS = 3L * 60L * 60L * 1000L
    private const val PREFS_NAME = "antigravity_trusted_computers"
    private const val KEY_COMPUTERS = "computers_json"
    private const val KEY_ACTIVE_ID = "active_pc_id"

    private val lock = Any()

    private fun tokenKey(pcDeviceId: String): String = "tok_enc_$pcDeviceId"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun readListLocked(p: SharedPreferences): MutableList<TrustedComputer> {
        val raw = p.getString(KEY_COMPUTERS, null) ?: return mutableListOf()
        val out = mutableListOf<TrustedComputer>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                TrustedComputer.fromJson(o)?.let { out.add(it) }
            }
        } catch (_: Throwable) {
            return mutableListOf()
        }
        return out
    }

    private fun writeListLocked(p: SharedPreferences, items: List<TrustedComputer>) {
        val arr = JSONArray()
        items.forEach { arr.put(it.toJson()) }
        p.edit().putString(KEY_COMPUTERS, arr.toString()).apply()
    }

    private fun normalizeUrl(url: String): String =
        url.trim().lowercase().trimEnd('/')

    fun list(context: Context): List<TrustedComputer> = synchronized(lock) {
        readListLocked(prefs(context))
    }

    fun findById(context: Context, pcDeviceId: String): TrustedComputer? = synchronized(lock) {
        if (pcDeviceId.isBlank()) return null
        readListLocked(prefs(context)).firstOrNull { it.pcDeviceId == pcDeviceId }
    }

    fun findByUrl(context: Context, url: String): TrustedComputer? = synchronized(lock) {
        val target = normalizeUrl(url)
        if (target.isEmpty()) return null
        readListLocked(prefs(context)).firstOrNull { c ->
            c.activeUrl.isNotBlank() && normalizeUrl(c.activeUrl) == target ||
                c.lanUrl.isNotBlank() && normalizeUrl(c.lanUrl) == target ||
                c.tunnelUrl.isNotBlank() && normalizeUrl(c.tunnelUrl) == target ||
                c.relayUrl.isNotBlank() && normalizeUrl(c.relayUrl) == target
        }
    }

    fun activeComputer(context: Context): TrustedComputer? = synchronized(lock) {
        val p = prefs(context)
        val id = p.getString(KEY_ACTIVE_ID, "") ?: ""
        if (id.isBlank()) return null
        readListLocked(p).firstOrNull { it.pcDeviceId == id }
    }

    fun setActiveComputerId(context: Context, pcDeviceId: String) {
        synchronized(lock) {
            prefs(context).edit().putString(KEY_ACTIVE_ID, pcDeviceId).apply()
        }
    }

    fun tokenFor(context: Context, pcDeviceId: String): String = synchronized(lock) {
        val p = prefs(context)
        val key = tokenKey(pcDeviceId)
        val blob = p.getString(key, null)
        if (blob.isNullOrBlank()) return ""
        return when (val r = SecretStore.decryptChecked(blob)) {
            is SecretStore.DecryptResult.Ok -> r.value
            SecretStore.DecryptResult.Permanent -> {
                p.edit().remove(key).apply()
                ""
            }
            SecretStore.DecryptResult.Transient -> ""
        }
    }

    fun saveTokenFor(context: Context, pcDeviceId: String, token: String) {
        synchronized(lock) {
            val p = prefs(context)
            val key = tokenKey(pcDeviceId)
            if (token.isBlank()) {
                p.edit().remove(key).apply()
                return
            }
            val enc = SecretStore.encrypt(token)
            if (enc == null) {
                p.edit().remove(key).apply()
            } else {
                p.edit().putString(key, enc).apply()
            }
        }
    }

    fun upsert(
        context: Context,
        computer: TrustedComputer,
        token: String? = null,
        makeActive: Boolean = false
    ): TrustedComputer = synchronized(lock) {
        val p = prefs(context)
        val items = readListLocked(p)
        val idx = items.indexOfFirst { it.pcDeviceId == computer.pcDeviceId }
        if (idx >= 0) items[idx] = computer else items.add(computer)
        writeListLocked(p, items)
        if (token != null) saveTokenFor(context, computer.pcDeviceId, token)
        if (makeActive) p.edit().putString(KEY_ACTIVE_ID, computer.pcDeviceId).apply()
        computer
    }

    fun updateStatus(
        context: Context,
        pcDeviceId: String,
        status: ComputerStatus,
        activeUrl: String? = null,
        lanUrl: String? = null,
        tunnelUrl: String? = null,
        relayUrl: String? = null,
        computerName: String? = null,
        hostname: String? = null,
        fingerprint: String? = null,
        agRunning: Boolean? = null,
        matchedAccountId: String? = null,
        matchedEmail: String? = null,
        matchedEmailHint: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): TrustedComputer? = synchronized(lock) {
        val p = prefs(context)
        val items = readListLocked(p)
        val idx = items.indexOfFirst { it.pcDeviceId == pcDeviceId }
        if (idx < 0) return null
        var c = items[idx]
        if (activeUrl != null) c = c.copy(activeUrl = activeUrl)
        if (lanUrl != null) c = c.copy(lanUrl = lanUrl)
        if (tunnelUrl != null) c = c.copy(tunnelUrl = tunnelUrl)
        if (relayUrl != null) c = c.copy(relayUrl = relayUrl)
        if (computerName != null) c = c.copy(computerName = computerName)
        if (hostname != null) c = c.copy(hostname = hostname)
        if (fingerprint != null) c = c.copy(fingerprint = fingerprint)
        if (agRunning != null) c = c.copy(agRunningLastKnown = agRunning)
        if (matchedAccountId != null) c = c.copy(lastMatchedAccountId = matchedAccountId)
        if (matchedEmail != null) c = c.copy(lastMatchedEmail = matchedEmail)
        if (matchedEmailHint != null) c = c.copy(lastMatchedEmailHint = matchedEmailHint)
        c = c.copy(status = status, lastSeenAtMs = nowMs)

        var expiredNow = false
        if (c.trustMode == TrustMode.TEMPORARY &&
            c.sawClosedAfterGrace.not() &&
            nowMs - c.trustedAtMs >= TEMP_TRUST_GRACE_MS &&
            agRunning == false
        ) {
            c = c.copy(sawClosedAfterGrace = true, status = ComputerStatus.TRUST_EXPIRED)
            expiredNow = true
        }
        items[idx] = c
        writeListLocked(p, items)
        if (expiredNow) p.edit().remove(tokenKey(pcDeviceId)).apply()
        c
    }

    fun markTemporaryExpired(context: Context, pcDeviceId: String): TrustedComputer? =
        synchronized(lock) {
            val p = prefs(context)
            val items = readListLocked(p)
            val idx = items.indexOfFirst { it.pcDeviceId == pcDeviceId }
            if (idx < 0) return null
            val c = items[idx].copy(
                sawClosedAfterGrace = true,
                status = ComputerStatus.TRUST_EXPIRED
            )
            items[idx] = c
            writeListLocked(p, items)
            p.edit().remove(tokenKey(pcDeviceId)).apply()
            c
        }

    fun revoke(context: Context, pcDeviceId: String): TrustedComputer? = synchronized(lock) {
        val p = prefs(context)
        val items = readListLocked(p)
        val idx = items.indexOfFirst { it.pcDeviceId == pcDeviceId }
        if (idx < 0) return null
        val removed = items.removeAt(idx)
        writeListLocked(p, items)
        val editor = p.edit().remove(tokenKey(pcDeviceId))
        if (p.getString(KEY_ACTIVE_ID, "") == pcDeviceId) editor.remove(KEY_ACTIVE_ID)
        editor.apply()
        removed
    }

    fun hasAnyTrusted(context: Context): Boolean =
        list(context).any {
            it.status != ComputerStatus.TRUST_EXPIRED &&
                tokenFor(context, it.pcDeviceId).isNotEmpty()
        }

    fun isTrustedAndValid(
        context: Context,
        pcDeviceId: String,
        nowMs: Long = System.currentTimeMillis(),
        agRunningNow: Boolean? = null
    ): Boolean = synchronized(lock) {
        val c = findById(context, pcDeviceId) ?: return false
        if (c.status == ComputerStatus.TRUST_EXPIRED) return false
        if (c.isTemporaryExpired(nowMs, agRunningNow)) return false
        tokenFor(context, pcDeviceId).isNotEmpty()
    }

    fun connectedAccountIds(context: Context): Set<String> =
        list(context)
            .filter {
                it.status == ComputerStatus.CONNECTED && !it.isTemporaryExpired()
            }
            .map { it.lastMatchedAccountId }
            .filter { it.isNotBlank() }
            .toSet()

    fun endpointTypeLabel(computer: TrustedComputer): String {
        val url = computer.activeUrl.trim()
        if (url.isEmpty()) return "Not connected"
        val relay = computer.relayUrl.trim()
        if (relay.isNotEmpty() && url == relay) return "Cloud Run"
        val tunnel = computer.tunnelUrl.trim()
        if (url.contains("trycloudflare.com", ignoreCase = true) ||
            (tunnel.isNotEmpty() && url == tunnel)
        ) return "Cloudflare"
        val lower = url.lowercase()
        if (lower.startsWith("http://192.168.") ||
            lower.startsWith("http://10.") ||
            lower.startsWith("http://172.") ||
            lower.startsWith("http://127.")
        ) return "LAN"
        return "Custom"
    }
}
