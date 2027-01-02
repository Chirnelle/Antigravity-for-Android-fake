package com.antigravity.remoteapp

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** LLM backends the on-device phone agent can talk to. */
enum class PhoneAgentProvider(
    val id: String,
    val label: String,
    val defaultBaseUrl: String,
    val defaultModel: String
) {
    GEMINI(
        id = "gemini",
        label = "Gemini API",
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
        defaultModel = "gemini-2.5-flash"
    ),
    OPENAI(
        id = "openai",
        label = "OpenAI Compatible",
        defaultBaseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-4o-mini"
    );

    companion object {
        fun fromId(id: String?): PhoneAgentProvider {
            val needle = id?.trim()?.lowercase().orEmpty()
            if (needle.isEmpty()) return GEMINI
            return entries.firstOrNull { it.id.equals(needle, ignoreCase = true) } ?: GEMINI
        }
    }
}

/** Risk buckets used by the tool guard before execution. */
enum class PhoneAgentRisk { READ_ONLY, STANDARD, CONFIRM_REQUIRED, FORBIDDEN }

/** One row of the local tool audit log. */
data class PhoneAgentAuditEntry(
    val timestampMs: Long,
    val tool: String,
    val outcome: String,
    val detail: String
)

/**
 * Pure-Kotlin guardrails for the phone agent. Deliberately free of Android APIs so it can be
 * unit-tested and reused from any layer.
 */
object PhoneAgentSecurity {
    private val FORBIDDEN_TOOL_FRAGMENTS = listOf(
        "permission",
        "whitelist",
        "api_key",
        "apikey",
        "master_switch",
        "disable_guard",
        "phone_agent_config",
        "phone_agent_settings",
        "secret"
    )

    private val FORBIDDEN_TAB_TARGETS = setOf(
        "settings",
        "permissions",
        "phone_agent_settings",
        "security"
    )

    private val READ_ONLY_TOOLS = setOf(
        "get_device_status",
        "get_clipboard",
        "list_allowed_apps",
        "list_authorized_folders",
        "list_files",
        "read_text_file",
        "app_list_conversations"
    )

    private val STANDARD_TOOLS = setOf(
        "set_alarm",
        "set_timer",
        "post_notification",
        "launch_app",
        "app_open_tab"
    )

    private val CONFIRM_REQUIRED_TOOLS = setOf(
        "set_clipboard",
        "write_text_file"
    )

    private val BEARER_RE = Regex("(?i)bearer\\s+[A-Za-z0-9._~+/=\\-]+")
    private val KEY_PARAM_RE = Regex("(?i)\\b(api[_-]?key|access[_-]?token|token|key|secret)\\s*=\\s*[^\\s&\"']+")
    private val SK_RE = Regex("\\bsk-[A-Za-z0-9_\\-]{4,}")
    private val AIZA_RE = Regex("\\bAIza[0-9A-Za-z_\\-]{8,}")
    private val MULTI_SPACE_RE = Regex("\\s{2,}")

    fun classifyRisk(toolName: String, args: Map<String, Any?> = emptyMap()): PhoneAgentRisk {
        val name = toolName.trim().lowercase()
        if (name.isEmpty()) return PhoneAgentRisk.FORBIDDEN
        if (FORBIDDEN_TOOL_FRAGMENTS.any { name.contains(it) }) return PhoneAgentRisk.FORBIDDEN

        if (name == "app_open_tab") {
            val target = args["target"]?.toString()?.trim()?.lowercase().orEmpty()
            val tabName = args["tab"]?.toString()?.trim()?.lowercase().orEmpty()
            val candidate = if (target.isNotEmpty()) target else tabName
            if (candidate in FORBIDDEN_TAB_TARGETS) return PhoneAgentRisk.FORBIDDEN
            if (candidate.contains("permission")) return PhoneAgentRisk.FORBIDDEN
        }

        return when {
            name in READ_ONLY_TOOLS -> PhoneAgentRisk.READ_ONLY
            name in STANDARD_TOOLS -> PhoneAgentRisk.STANDARD
            name in CONFIRM_REQUIRED_TOOLS -> PhoneAgentRisk.CONFIRM_REQUIRED
            else -> PhoneAgentRisk.FORBIDDEN
        }
    }

    /** True only for a non-blank path that stays inside its sandbox root. */
    fun isSafeRelativePath(path: String): Boolean {
        if (path.isBlank()) return false
        if (path.startsWith("/")) return false
        if (path.contains("..")) return false
        if (path.contains("\\")) return false
        if (path.any { it.code < 32 }) return false
        return true
    }

    /** Scrubs credentials and newlines before a detail string is persisted or logged. */
    fun sanitizeForAudit(raw: String, maxLen: Int = 220): String {
        var out = raw.replace("\r\n", "\n").replace('\r', '\n')
        out = BEARER_RE.replace(out) { "Bearer [REDACTED]" }
        out = KEY_PARAM_RE.replace(out) { m -> m.groupValues[1] + "=[REDACTED]" }
        out = SK_RE.replace(out, "[REDACTED]")
        out = AIZA_RE.replace(out, "[REDACTED]")
        out = out.replace('\n', ' ').replace('\t', ' ')
        out = MULTI_SPACE_RE.replace(out, " ").trim()
        val limit = if (maxLen > 0) maxLen else 1
        if (out.length > limit) {
            out = if (limit <= 1) out.take(limit) else out.take(limit - 1).trimEnd() + "\u2026"
        }
        return out
    }
}

/** Persistent phone-agent settings backed by [AppPrefs] and [SecretStore]. */
object PhoneAgentConfig {
    private const val KEY_ENABLED = "phone_agent_enabled"
    private const val KEY_PROVIDER = "phone_agent_provider"
    private const val KEY_BASE_URL = "phone_agent_base_url"
    private const val KEY_MODEL = "phone_agent_model"
    private const val KEY_API_KEY_ENC = "phone_agent_api_key_enc"
    private const val KEY_ALLOW_SYSTEM_ACTIONS = "phone_agent_allow_system_actions"
    private const val KEY_ALLOW_APP_LAUNCH = "phone_agent_allow_app_launch"
    private const val KEY_ALLOW_IN_APP_CONTROL = "phone_agent_allow_in_app_control"
    private const val KEY_ALLOW_FILE_ACCESS = "phone_agent_allow_file_access"
    private const val KEY_ALLOWED_APPS = "phone_agent_allowed_apps"
    private const val KEY_ALLOWED_TREE_URIS = "phone_agent_allowed_tree_uris"
    private const val KEY_AUDIT = "phone_agent_audit_log"

    private const val AUDIT_LIMIT = 100
    private const val AUDIT_TS = "ts"
    private const val AUDIT_TOOL = "tool"
    private const val AUDIT_OUTCOME = "outcome"
    private const val AUDIT_DETAIL = "detail"

    // ---- Core switches -----------------------------------------------------

    fun isEnabled(context: Context): Boolean =
        AppPrefs.get(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        AppPrefs.get(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    // ---- Provider / endpoint ----------------------------------------------

    fun getProvider(context: Context): PhoneAgentProvider =
        PhoneAgentProvider.fromId(AppPrefs.get(context).getString(KEY_PROVIDER, null))

    fun setProvider(context: Context, provider: PhoneAgentProvider) {
        AppPrefs.get(context).edit().putString(KEY_PROVIDER, provider.id).apply()
    }

    fun getBaseUrl(context: Context): String {
        val stored = AppPrefs.get(context).getString(KEY_BASE_URL, "").orEmpty().trim()
        val resolved = if (stored.isEmpty()) getProvider(context).defaultBaseUrl else stored
        return resolved.trim().trimEnd('/')
    }

    fun setBaseUrl(context: Context, baseUrl: String) {
        val trimmed = baseUrl.trim()
        if (trimmed.isEmpty()) {
            AppPrefs.get(context).edit().remove(KEY_BASE_URL).apply()
        } else {
            AppPrefs.get(context).edit().putString(KEY_BASE_URL, trimmed).apply()
        }
    }

    fun getModel(context: Context): String {
        val stored = AppPrefs.get(context).getString(KEY_MODEL, "").orEmpty().trim()
        return if (stored.isEmpty()) getProvider(context).defaultModel else stored
    }

    fun setModel(context: Context, model: String) {
        val trimmed = model.trim()
        if (trimmed.isEmpty()) {
            AppPrefs.get(context).edit().remove(KEY_MODEL).apply()
        } else {
            AppPrefs.get(context).edit().putString(KEY_MODEL, trimmed).apply()
        }
    }

    // ---- API key (encrypted at rest) --------------------------------------

    fun getApiKey(context: Context): String {
        val blob = AppPrefs.get(context).getString(KEY_API_KEY_ENC, "").orEmpty()
        if (blob.isBlank()) return ""
        return SecretStore.decrypt(blob).orEmpty()
    }

    fun setApiKey(context: Context, apiKey: String) {
        val prefs = AppPrefs.get(context)
        val trimmed = apiKey.trim()
        if (trimmed.isEmpty()) {
            prefs.edit().remove(KEY_API_KEY_ENC).apply()
            return
        }
        val encrypted = SecretStore.encrypt(trimmed)
        if (encrypted != null) {
            prefs.edit().putString(KEY_API_KEY_ENC, encrypted).apply()
        }
    }

    fun hasApiKey(context: Context): Boolean = getApiKey(context).isNotBlank()

    // ---- Capability toggles ------------------------------------------------

    fun allowSystemActions(context: Context): Boolean =
        AppPrefs.get(context).getBoolean(KEY_ALLOW_SYSTEM_ACTIONS, true)

    fun setAllowSystemActions(context: Context, allowed: Boolean) {
        AppPrefs.get(context).edit().putBoolean(KEY_ALLOW_SYSTEM_ACTIONS, allowed).apply()
    }

    fun allowAppLaunch(context: Context): Boolean =
        AppPrefs.get(context).getBoolean(KEY_ALLOW_APP_LAUNCH, true)

    fun setAllowAppLaunch(context: Context, allowed: Boolean) {
        AppPrefs.get(context).edit().putBoolean(KEY_ALLOW_APP_LAUNCH, allowed).apply()
    }

    fun allowInAppControl(context: Context): Boolean =
        AppPrefs.get(context).getBoolean(KEY_ALLOW_IN_APP_CONTROL, true)

    fun setAllowInAppControl(context: Context, allowed: Boolean) {
        AppPrefs.get(context).edit().putBoolean(KEY_ALLOW_IN_APP_CONTROL, allowed).apply()
    }

    fun allowFileAccess(context: Context): Boolean =
        AppPrefs.get(context).getBoolean(KEY_ALLOW_FILE_ACCESS, false)

    fun setAllowFileAccess(context: Context, allowed: Boolean) {
        AppPrefs.get(context).edit().putBoolean(KEY_ALLOW_FILE_ACCESS, allowed).apply()
    }

    // ---- Allowed apps ------------------------------------------------------

    fun getAllowedApps(context: Context): Set<String> {
        val raw = AppPrefs.get(context).getString(KEY_ALLOWED_APPS, "").orEmpty()
        if (raw.isBlank()) return emptySet()
        return try {
            val array = JSONArray(raw)
            val out = LinkedHashSet<String>()
            for (i in 0 until array.length()) {
                val value = array.optString(i, "").trim()
                if (value.isNotEmpty()) out.add(value)
            }
            out
        } catch (e: Exception) {
            emptySet()
        }
    }

    fun setAllowedApps(context: Context, apps: Set<String>) {
        val array = JSONArray()
        for (app in apps) {
            val trimmed = app.trim()
            if (trimmed.isNotEmpty()) array.put(trimmed)
        }
        AppPrefs.get(context).edit().putString(KEY_ALLOWED_APPS, array.toString()).apply()
    }

    // ---- Allowed SAF tree URIs --------------------------------------------

    fun getAllowedTreeUris(context: Context): List<String> {
        val raw = AppPrefs.get(context).getString(KEY_ALLOWED_TREE_URIS, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return try {
            val array = JSONArray(raw)
            val out = ArrayList<String>(array.length())
            for (i in 0 until array.length()) {
                val value = array.optString(i, "").trim()
                if (value.isNotEmpty() && !out.contains(value)) out.add(value)
            }
            out
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun addAllowedTreeUri(context: Context, uri: String) {
        val trimmed = uri.trim()
        if (trimmed.isEmpty()) return
        val current = getAllowedTreeUris(context)
        if (current.contains(trimmed)) return
        saveTreeUris(context, current + trimmed)
    }

    fun removeAllowedTreeUri(context: Context, uri: String) {
        val trimmed = uri.trim()
        if (trimmed.isEmpty()) return
        val current = getAllowedTreeUris(context)
        if (!current.contains(trimmed)) return
        saveTreeUris(context, current.filter { it != trimmed })
    }

    private fun saveTreeUris(context: Context, uris: List<String>) {
        val array = JSONArray()
        for (uri in uris) array.put(uri)
        AppPrefs.get(context).edit().putString(KEY_ALLOWED_TREE_URIS, array.toString()).apply()
    }

    // ---- Audit log (newest first, capped at 100) ---------------------------

    @Synchronized
    fun appendAudit(
        context: Context,
        tool: String,
        outcome: String,
        detail: String = "",
        timestampMs: Long = System.currentTimeMillis()
    ) {
        val prefs = AppPrefs.get(context)
        val entries = ArrayList<JSONObject>(AUDIT_LIMIT)
        entries.add(
            JSONObject()
                .put(AUDIT_TS, timestampMs)
                .put(AUDIT_TOOL, tool)
                .put(AUDIT_OUTCOME, outcome)
                .put(AUDIT_DETAIL, PhoneAgentSecurity.sanitizeForAudit(detail))
        )
        val existing = readAuditArray(prefs.getString(KEY_AUDIT, null))
        var i = 0
        while (i < existing.length() && entries.size < AUDIT_LIMIT) {
            val obj = existing.optJSONObject(i)
            if (obj != null) entries.add(obj)
            i++
        }
        val array = JSONArray()
        for (entry in entries) array.put(entry)
        prefs.edit().putString(KEY_AUDIT, array.toString()).apply()
    }

    @Synchronized
    fun getAuditEntries(context: Context): List<PhoneAgentAuditEntry> {
        val array = readAuditArray(AppPrefs.get(context).getString(KEY_AUDIT, null))
        val out = ArrayList<PhoneAgentAuditEntry>(minOf(array.length(), AUDIT_LIMIT))
        for (i in 0 until array.length()) {
            if (out.size >= AUDIT_LIMIT) break
            val obj = array.optJSONObject(i) ?: continue
            out.add(
                PhoneAgentAuditEntry(
                    timestampMs = obj.optLong(AUDIT_TS, 0L),
                    tool = obj.optString(AUDIT_TOOL, ""),
                    outcome = obj.optString(AUDIT_OUTCOME, ""),
                    detail = obj.optString(AUDIT_DETAIL, "")
                )
            )
        }
        return out
    }

    @Synchronized
    fun clearAudit(context: Context) {
        AppPrefs.get(context).edit().remove(KEY_AUDIT).apply()
    }

    private fun readAuditArray(raw: String?): JSONArray {
        if (raw.isNullOrBlank()) return JSONArray()
        return try {
            JSONArray(raw)
        } catch (e: Exception) {
            JSONArray()
        }
    }
}
