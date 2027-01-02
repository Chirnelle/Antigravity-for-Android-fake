package com.antigravity.remoteapp

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ParsedDevice(
    val deviceKey: String,
    val deviceLabel: String,
    val cleanPreview: String
)

/**
 * Resolves the authoritative device (full official Antigravity Environments computer name or cloud "Remote")
 * for each conversation row and formats relative times.
 *
 * Official Antigravity URL/ID conventions:
 * - PC / Remote-Control conversation: `rc~<instanceId>~<conversationId>` (e.g. `rc~3d6a8871-...-v2~...`)
 * - Cloud Remote conversation: bare UUID `<uuid>` or `/c/<uuid>` with NO `rc~` prefix.
 */
object ConversationDeviceParser {
    const val KEY_ALL = "__all__"
    const val KEY_REMOTE = "__remote__"
    const val LABEL_REMOTE = "Remote"

    private val TOKEN_REGEX = Regex("(?i)^(desktop-[a-z0-9]+-[a-z0-9][a-z0-9-]*)(?:\\s+|$)")
    private val ANY_TOKEN_REGEX = Regex("(?i)\\b(desktop-[a-z0-9]+-[a-z0-9][a-z0-9-]*)\\b")

    /** PC conversations live under `/c/rc~<instanceId>~<conversationId>`; cloud Remote ones have no `rc~`. */
    private val MACHINE_REGEX = Regex("rc~([0-9a-zA-Z_-]{8,64}?)~")
    private val VERSION_SUFFIX_REGEX = Regex("-v\\d+$", RegexOption.IGNORE_CASE)
    private val CLOUD_UUID_REGEX = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
    private val URL_CLOUD_UUID_REGEX = Regex("/c/([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})(?:[/?#]|$)")

    private val authoritativeInstances = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val machineDevices = java.util.concurrent.ConcurrentHashMap<String, String>()
    private var prefsRef: android.content.SharedPreferences? = null

    fun machineIdOf(idOrUrl: String): String? =
        MACHINE_REGEX.find(idOrUrl)?.groupValues?.get(1)?.lowercase(Locale.ROOT)

    private fun baseMachineId(instanceId: String): String =
        VERSION_SUFFIX_REGEX.replace(instanceId.lowercase(Locale.ROOT), "")

    /** True iff [id]/[url] is definitively an official cloud Remote conversation (UUID with no `rc~`). */
    fun isCloudRemoteConversation(id: String, url: String): Boolean {
        if (machineIdOf(id) != null || machineIdOf(url) != null) return false
        val trimmedId = id.trim()
        if (trimmedId.isNotEmpty() && CLOUD_UUID_REGEX.matches(trimmedId)) return true
        return URL_CLOUD_UUID_REGEX.containsMatchIn(url)
    }

    /** Loads the persisted instanceId -> official computer name map (call once with any context). */
    fun ensureLoaded(context: android.content.Context) {
        if (prefsRef != null) return
        val p = context.applicationContext.getSharedPreferences("conversation_device_map", android.content.Context.MODE_PRIVATE)
        prefsRef = p
        for ((k, v) in p.all) {
            if (v !is String || v.isBlank()) continue
            if (k.startsWith("inst:")) {
                authoritativeInstances.putIfAbsent(k.removePrefix("inst:"), v)
            } else {
                machineDevices.putIfAbsent(k, v)
            }
        }
    }

    /**
     * Registers authoritative `instanceId -> official Environments name` pairs from `ApiService/ListInstances`.
     * Returns true if any mapping changed.
     */
    fun registerInstances(context: android.content.Context?, instances: List<Pair<String, String>>): Boolean {
        if (context != null) ensureLoaded(context)
        var changed = false
        for ((rawId, rawName) in instances) {
            val id = rawId.trim().lowercase(Locale.ROOT)
            val name = rawName.trim()
            if (id.isEmpty() || name.isEmpty()) continue
            val base = baseMachineId(id)
            if (authoritativeInstances.put(id, name) != name) changed = true
            if (base != id && authoritativeInstances.put(base, name) != name) changed = true
            machineDevices[id] = name
            if (base != id) machineDevices[base] = name
        }
        if (changed) {
            val e = prefsRef?.edit()
            if (e != null) {
                for ((k, v) in authoritativeInstances) e.putString("inst:$k", v)
                for ((k, v) in machineDevices) e.putString(k, v)
                e.apply()
            }
        }
        return changed
    }

    private fun lookupMachineName(machineId: String): String? {
        val low = machineId.lowercase(Locale.ROOT)
        val base = baseMachineId(low)
        return authoritativeInstances[low]
            ?: authoritativeInstances[base]
            ?: machineDevices[low]
            ?: machineDevices[base]
    }

    /**
     * Learns which computer each `rc~<instanceId>~` belongs to from sibling rows whose explicit device or
     * subtext/preview carries a computer name, so rows showing only a workspace still resolve to their computer.
     */
    fun learnFromArray(context: android.content.Context, array: org.json.JSONArray) {
        ensureLoaded(context)
        var changed = false
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val id = o.optString("id", "")
            val url = o.optString("url", "")
            val mid = machineIdOf(id) ?: machineIdOf(url) ?: continue
            val explicit = listOf("device", "deviceName", "host", "machine", "computerName")
                .mapNotNull { k -> o.optString(k, "").trim().takeIf { it.isNotEmpty() && !it.equals(LABEL_REMOTE, ignoreCase = true) } }
                .firstOrNull()
            val preview = o.optString("preview", "").trim()
            val token = explicit
                ?: ANY_TOKEN_REGEX.find(preview)?.groupValues?.get(1)
                ?: continue
            val base = baseMachineId(mid)
            if (machineDevices.put(mid, token) != token) changed = true
            if (base != mid && machineDevices.put(base, token) != token) changed = true
        }
        if (changed) {
            val e = prefsRef?.edit()
            if (e != null) {
                for ((k, v) in machineDevices) e.putString(k, v)
                e.apply()
            }
        }
    }

    fun extractDevice(explicitDevice: String?, preview: String, url: String, id: String = ""): ParsedDevice {
        val rawPreview = preview.trim()
        val explicit = explicitDevice?.trim().orEmpty()
        val machineId = machineIdOf(id) ?: machineIdOf(url)

        // 1. Official cloud Remote conversation (UUID with no `rc~` prefix): NEVER treat stale preview as a PC.
        if (isCloudRemoteConversation(id, url)) {
            val cleaned = stripAnyDesktopPrefix(rawPreview)
            return ParsedDevice(KEY_REMOTE, LABEL_REMOTE, cleaned)
        }

        // 2. PC / Remote-Control conversation (`rc~<instanceId>~<convId>`): ALWAYS a PC, never Remote.
        if (machineId != null) {
            val resolved = lookupMachineName(machineId)
                ?: explicit.takeIf { it.isNotEmpty() && !it.equals(LABEL_REMOTE, ignoreCase = true) }
                ?: ANY_TOKEN_REGEX.find(rawPreview)?.groupValues?.get(1)
            if (!resolved.isNullOrBlank()) {
                val stripped = stripLeadingToken(rawPreview, resolved)
                return ParsedDevice(resolved, friendlyLabel(resolved), stripped)
            }
            return ParsedDevice("pc-$machineId", "PC", rawPreview)
        }

        // 3. Fallback for generic/synthetic inputs (no Antigravity UUID or `rc~` prefix).
        if (explicit.isNotEmpty() && !explicit.equals(LABEL_REMOTE, ignoreCase = true)) {
            val tokenOnly = TOKEN_REGEX.find(explicit)?.groupValues?.get(1) ?: explicit
            val stripped = stripLeadingToken(rawPreview, tokenOnly)
            return ParsedDevice(tokenOnly, friendlyLabel(tokenOnly), stripped)
        }
        val match = TOKEN_REGEX.find(rawPreview)
        if (match != null) {
            val token = match.groupValues[1]
            val rest = stripLeadingToken(rawPreview, token)
            return ParsedDevice(token, friendlyLabel(token), rest)
        }
        return ParsedDevice(KEY_REMOTE, LABEL_REMOTE, rawPreview)
    }

    private fun stripAnyDesktopPrefix(preview: String): String {
        var rest = preview.trim()
        while (true) {
            val m = TOKEN_REGEX.find(rest) ?: break
            val end = m.range.last + 1
            rest = if (end >= rest.length) "" else rest.substring(end).trimStart()
        }
        return rest.trim()
    }

    private fun stripLeadingToken(preview: String, token: String): String {
        var rest = preview.trim()
        while (true) {
            val m = TOKEN_REGEX.find(rest) ?: break
            if (!m.groupValues[1].equals(token, ignoreCase = true)) break
            val end = m.range.last + 1
            rest = if (end >= rest.length) "" else rest.substring(end).trimStart()
        }
        return rest.trim()
    }

    /** Returns the full official Antigravity Environments computer name without truncating the prefix. */
    fun friendlyLabel(deviceKey: String): String = deviceKey.trim()

    fun sanitizeUpdatedAt(
        updatedAtMs: Long,
        timeText: String,
        nowMs: Long = System.currentTimeMillis()
    ): Long {
        val tt = timeText.trim().lowercase(Locale.ROOT)
        val moMatch = Regex("^(\\d+)\\s*(?:mo|months?)\\b").find(tt)
        if (moMatch != null) {
            val n = (moMatch.groupValues[1].toLongOrNull() ?: 1L).coerceAtLeast(1L)
            if (updatedAtMs <= 0L || (nowMs - updatedAtMs) < 15L * 86_400_000L) {
                return (nowMs - n * 30L * 86_400_000L).coerceAtLeast(1L)
            }
        }
        if (updatedAtMs > 0L) return updatedAtMs
        if (tt.isEmpty()) return 0L
        if (tt == "now" || tt == "just now" || tt == "刚刚" || Regex("^<\\s*1\\s*(?:m|min|minute)s?(?:\\s*ago)?$").matches(tt)) {
            return nowMs
        }
        if (tt == "yesterday") return (nowMs - 86_400_000L).coerceAtLeast(1L)
        val tm = Regex("^(\\d+)\\s*(mins?|minutes?|secs?|seconds?|hrs?|hours?|days?|wks?|weeks?|yrs?|years?|s|m|h|d|w|y)\\b").find(tt)
        if (tm != null) {
            val n = (tm.groupValues[1].toLongOrNull() ?: 0L).coerceAtLeast(0L)
            val u = tm.groupValues[2]
            val mult = when {
                u == "s" || u.startsWith("sec") -> 1_000L
                u == "m" || u.startsWith("min") -> 60_000L
                u == "h" || u.startsWith("hr") || u.startsWith("hour") -> 3_600_000L
                u == "d" || u.startsWith("day") -> 86_400_000L
                u == "w" || u.startsWith("wk") || u.startsWith("week") -> 604_800_000L
                else -> 31_536_000_000L
            }
            return (nowMs - n * mult).coerceAtLeast(1L)
        }
        return 0L
    }

    fun formatRelativeTime(
        updatedAtMs: Long,
        fallbackTimeText: String,
        nowMs: Long = System.currentTimeMillis()
    ): String {
        val cleaned = fallbackTimeText.trim()
        if (updatedAtMs > 0L) {
            val diff = (nowMs - updatedAtMs).coerceAtLeast(0L)
            val minute = 60_000L
            val hour = 60L * minute
            val day = 24L * hour
            return when {
                diff < minute -> "Just now"
                diff < hour -> "${diff / minute}m ago"
                diff < day -> "${diff / hour}h ago"
                diff < 2L * day -> "Yesterday"
                diff < 7L * day -> "${diff / day}d ago"
                else -> SimpleDateFormat("MMM d", Locale.ENGLISH).format(Date(updatedAtMs))
            }
        }
        if (cleaned.isEmpty()) return ""
        val lower = cleaned.lowercase(Locale.ROOT)
        return when {
            lower == "now" || lower == "just now" -> "Just now"
            lower == "yesterday" -> "Yesterday"
            Regex("^\\d+\\s*m$").matches(lower) -> lower.replace(" ", "") + " ago"
            Regex("^\\d+\\s*h$").matches(lower) -> lower.replace(" ", "") + " ago"
            Regex("^\\d+\\s*d$").matches(lower) -> {
                val n = lower.removeSuffix("d").trim().toIntOrNull()
                if (n == 1) "Yesterday" else "${n ?: 1}d ago"
            }
            else -> cleaned
        }
    }
}
