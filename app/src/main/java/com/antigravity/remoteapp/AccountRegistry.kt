package com.antigravity.remoteapp

import android.content.Context
import android.util.Log
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Multi-account slot registry backed by Chromium's native Multi-Profile WebView API.
 *
 * The primary account always uses [DEFAULT_ACCOUNT_ID] ("default") mapped to Chromium's
 * [Profile.DEFAULT_PROFILE_NAME] ("Default") so existing logins and caches migrate with
 * zero data loss. Added accounts receive isolated profiles ("acct_<id>") with completely
 * separate cookies, IndexedDB, localStorage, HTTP cache, and partitioned native caches.
 */
data class AccountSlot(
    val id: String,
    val profileName: String,
    val email: String = "",
    val name: String = "",
    val avatarUrl: String = "",
    val plan: String = "",
    val lastOfficialUrl: String = KeepAliveService.START_URL,
    val selectedDeviceKey: String = "",
    val addedAt: Long = System.currentTimeMillis(),
    val lastUsedAt: Long = System.currentTimeMillis()
) {
    fun isSignedIn(): Boolean = email.isNotBlank() || name.isNotBlank()

    fun displayName(): String =
        name.ifBlank { email.substringBefore('@') }

    /** First name for list tags (falls back to the email local-part when no display name is known). */
    fun firstName(): String =
        name.trim().split(Regex("\\s+")).firstOrNull { it.isNotBlank() }
            ?: email.substringBefore('@').trim()

    fun shortBadge(): String =
        email.substringBefore('@').ifBlank { displayName() }.take(18)

    fun toStoredAccount(): StoredAccount =
        StoredAccount(email = email, name = name, avatarUrl = avatarUrl, plan = plan)

    fun toProfileJson(): String = JSONObject().apply {
        put("signedIn", email.isNotBlank() || name.isNotBlank())
        put("signedOut", email.isBlank() && name.isBlank())
        put("email", email)
        put("name", name)
        put("avatarUrl", avatarUrl)
        put("plan", plan)
    }.toString()
}

object AccountRegistry {
    private const val TAG = "AccountRegistry"
    private const val PREFS_NAME = "antigravity_account_registry"
    private const val KEY_SLOTS = "slots_json"
    private const val KEY_ACTIVE_ID = "active_account_id"

    const val DEFAULT_ACCOUNT_ID = "default"
    const val DEFAULT_PROFILE_NAME = Profile.DEFAULT_PROFILE_NAME
    const val MAX_ACCOUNTS = 10

    private val lock = Any()

    @Volatile
    private var cachedActiveId: String? = null

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isMultiProfileSupported(): Boolean = try {
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
    } catch (_: Throwable) {
        false
    }

    /** Generates a unique slot/profile id for a newly added account. */
    fun newSlotId(): String = "acct_" + UUID.randomUUID().toString().replace("-", "").take(8)

    fun activeAccountId(context: Context): String {
        cachedActiveId?.let { if (it.isNotBlank()) return it }
        val saved = prefs(context).getString(KEY_ACTIVE_ID, DEFAULT_ACCOUNT_ID)
            ?.trim().orEmpty().ifEmpty { DEFAULT_ACCOUNT_ID }
        cachedActiveId = saved
        return saved
    }

    fun setActiveAccountId(context: Context, accountId: String): AccountSlot? {
        val clean = accountId.trim().ifEmpty { DEFAULT_ACCOUNT_ID }
        synchronized(lock) {
            val slots = ensureInitializedLocked(context).toMutableList()
            val idx = slots.indexOfFirst { it.id == clean }
            if (idx < 0) return null
            val now = System.currentTimeMillis()
            val updated = slots[idx].copy(lastUsedAt = now)
            slots[idx] = updated
            saveLocked(context, slots)
            cachedActiveId = clean
            prefs(context).edit().putString(KEY_ACTIVE_ID, clean).apply()
            return updated
        }
    }

    fun list(context: Context): List<AccountSlot> = synchronized(lock) {
        ensureInitializedLocked(context)
    }

    fun canAddMore(context: Context): Boolean = list(context).size < MAX_ACCOUNTS

    /** Signed-in slots whose email looks like a real address (used for account sync/priority). */
    fun signedInSlots(context: Context): List<AccountSlot> =
        list(context).filter { it.isSignedIn() && it.email.contains('@') }

    fun activeSlot(context: Context): AccountSlot = synchronized(lock) {
        val slots = ensureInitializedLocked(context)
        val activeId = activeAccountId(context)
        slots.firstOrNull { it.id == activeId } ?: slots.first()
    }

    fun findById(context: Context, accountId: String): AccountSlot? =
        list(context).firstOrNull { it.id == accountId }

    fun findByEmail(context: Context, email: String): AccountSlot? {
        val clean = email.trim()
        if (clean.isEmpty()) return null
        return list(context).firstOrNull { it.email.equals(clean, ignoreCase = true) }
    }

    /**
     * Lowercase SHA-256 hex of the normalized (trimmed, lowercased) email. Returns "" when the
     * value is not a plausible email address, so callers can skip blank hashes safely.
     */
    fun emailHash(email: String): String {
        val clean = email.trim().lowercase()
        if (!clean.contains('@') || clean.any { it.isWhitespace() }) return ""
        return try {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            val bytes = digest.digest(clean.toByteArray(Charsets.UTF_8))
            buildString(bytes.size * 2) {
                for (b in bytes) {
                    val v = b.toInt() and 0xFF
                    append("0123456789abcdef"[v ushr 4])
                    append("0123456789abcdef"[v and 0x0F])
                }
            }
        } catch (_: Exception) {
            ""
        }
    }

    fun signedInEmailHashes(context: Context): Set<String> =
        signedInSlots(context).map { emailHash(it.email) }.filter { it.isNotBlank() }.toSet()

    fun findByEmailHash(context: Context, hash: String): AccountSlot? {
        val clean = hash.trim().lowercase()
        if (clean.isEmpty()) return null
        return list(context).firstOrNull { emailHash(it.email) == clean }
    }

    fun createOrUpdateSlot(
        context: Context,
        id: String,
        profileName: String,
        email: String,
        name: String = "",
        avatarUrl: String = "",
        plan: String = "",
        makeActive: Boolean = true
    ): AccountSlot = synchronized(lock) {
        val slots = ensureInitializedLocked(context).toMutableList()
        val now = System.currentTimeMillis()
        val existingIdx = slots.indexOfFirst { it.id == id }
        val slot = if (existingIdx >= 0) {
            val old = slots[existingIdx]
            old.copy(
                email = email.trim().ifEmpty { old.email },
                name = name.trim().ifEmpty { old.name },
                avatarUrl = avatarUrl.trim().ifEmpty { old.avatarUrl },
                plan = resolveSafePlan(old.plan, plan.trim(), ""),
                lastUsedAt = now
            ).also { slots[existingIdx] = it }
        } else {
            if (slots.size >= MAX_ACCOUNTS) {
                throw IllegalStateException("Maximum of $MAX_ACCOUNTS accounts reached")
            }
            AccountSlot(
                id = id,
                profileName = profileName,
                email = email.trim(),
                name = name.trim(),
                avatarUrl = avatarUrl.trim(),
                plan = plan.trim(),
                addedAt = now,
                lastUsedAt = now
            ).also { slots.add(it) }
        }
        saveLocked(context, slots)
        if (makeActive) {
            cachedActiveId = slot.id
            prefs(context).edit().putString(KEY_ACTIVE_ID, slot.id).apply()
        }
        slot
    }

    /** Updates profile metadata for [accountId] from an official page profile payload. */
    fun upsertProfileFromJson(context: Context, accountId: String, json: String): AccountSlot? {
        if (json.isBlank()) return null
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return null
        if (obj.optBoolean("signedOut", false)) return null
        val email = obj.optString("email", "").trim()
        val name = obj.optString("name", "").trim()
        val avatarUrl = obj.optString("avatarUrl", obj.optString("avatar", "")).trim()
        val tierSource = obj.optString("tierSource", "").trim()
        val incomingPlan = obj.optString("plan", "").trim()
        if (email.isEmpty() && name.isEmpty() && avatarUrl.isEmpty()) return null
        synchronized(lock) {
            val slots = ensureInitializedLocked(context).toMutableList()
            val idx = slots.indexOfFirst { it.id == accountId }
            if (idx < 0) return null
            val old = slots[idx]
            val resolvedPlan = resolveSafePlan(old.plan, incomingPlan, tierSource)
            val updated = old.copy(
                email = email.ifEmpty { old.email },
                name = name.ifEmpty { old.name },
                avatarUrl = avatarUrl.ifEmpty { old.avatarUrl },
                plan = resolvedPlan
            )
            slots[idx] = updated
            saveLocked(context, slots)
            return updated
        }
    }

    fun updateLastOfficialUrl(context: Context, accountId: String, url: String) {
        if (url.isBlank()) return
        synchronized(lock) {
            val slots = ensureInitializedLocked(context).toMutableList()
            val idx = slots.indexOfFirst { it.id == accountId }
            if (idx < 0) return
            if (slots[idx].lastOfficialUrl == url) return
            slots[idx] = slots[idx].copy(lastOfficialUrl = url)
            saveLocked(context, slots)
        }
    }

    fun updateSelectedDevice(context: Context, accountId: String, deviceKey: String) {
        synchronized(lock) {
            val slots = ensureInitializedLocked(context).toMutableList()
            val idx = slots.indexOfFirst { it.id == accountId }
            if (idx < 0) return
            if (slots[idx].selectedDeviceKey == deviceKey) return
            slots[idx] = slots[idx].copy(selectedDeviceKey = deviceKey)
            saveLocked(context, slots)
        }
    }

    /**
     * Removes [accountId] from the registry (if non-default) or clears its profile info (if default
     * and it is the only slot), deletes its Chromium Profile & partitioned caches, and returns the
     * next active [AccountSlot].
     */
    fun removeAccount(context: Context, accountId: String): AccountSlot = synchronized(lock) {
        val app = context.applicationContext
        val slots = ensureInitializedLocked(context).toMutableList()
        val target = slots.firstOrNull { it.id == accountId }
        if (target != null) {
            if (target.id == DEFAULT_ACCOUNT_ID) {
                if (slots.size > 1) {
                    slots.removeAll { it.id == DEFAULT_ACCOUNT_ID }
                } else {
                    slots[0] = target.copy(email = "", name = "", avatarUrl = "", plan = "")
                }
            } else {
                slots.removeAll { it.id == target.id }
            }
            saveLocked(app, slots)
            if (target.id != DEFAULT_ACCOUNT_ID) {
                deleteProfileData(app, target.id, target.profileName)
            }
        }
        val next = slots.maxByOrNull { it.lastUsedAt } ?: AccountSlot(DEFAULT_ACCOUNT_ID, DEFAULT_PROFILE_NAME).also {
            saveLocked(app, listOf(it))
        }
        cachedActiveId = next.id
        prefs(app).edit().putString(KEY_ACTIVE_ID, next.id).apply()
        next
    }

    /** Deletes Chromium profile (non-Default) and all partitioned native caches for [accountId]. */
    fun deleteProfileData(context: Context, accountId: String, profileName: String) {
        val app = context.applicationContext
        if (profileName != DEFAULT_PROFILE_NAME && isMultiProfileSupported()) {
            try {
                ProfileStore.getInstance().deleteProfile(profileName)
            } catch (e: Exception) {
                Log.w(TAG, "deleteProfile($profileName) skipped: ${e.javaClass.simpleName}")
            }
        }
        try {
            ShellCache.clear(app, accountId)
            PreloadCacheStore.clearMemory()
            ConversationBitmapCache.clearAccount(app, accountId)
            OutboxStore.clear(app, accountId)
            AppPrefs.clearAccountBridge(app, accountId)
            if (accountId != DEFAULT_ACCOUNT_ID) {
                File(app.filesDir, "accounts/$accountId").deleteRecursively()
                File(app.cacheDir, "preload_accounts/$accountId").deleteRecursively()
            }
        } catch (e: Exception) {
            Log.w(TAG, "deleteProfileData($accountId) cleanup partial: ${e.javaClass.simpleName}")
        }
    }

    /** Returns a realistic Chrome Mobile UA matching the device's actual WebView Chromium version. */
    fun resolveChromeMobileUserAgent(context: Context): String {
        val major = try {
            val ver = WebViewCompat.getCurrentWebViewPackage(context.applicationContext)?.versionName.orEmpty()
            ver.substringBefore('.').toIntOrNull()?.takeIf { it in 100..250 }
        } catch (_: Throwable) {
            null
        } ?: 131
        return "Mozilla/5.0 (Linux; Android 14; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$major.0.0.0 Mobile Safari/537.36"
    }

    private fun ensureInitializedLocked(context: Context): List<AccountSlot> {
        val raw = prefs(context).getString(KEY_SLOTS, null)
        if (!raw.isNullOrBlank()) {
            val parsed = parseSlots(raw)
            if (parsed.isNotEmpty()) return parsed
        }
        // Smooth first-run migration: seed primary "default" slot from existing ShellCache profile.
        val cachedProfile = runCatching { JSONObject(ShellCache.profileJson(context, DEFAULT_ACCOUNT_ID)) }.getOrNull()
        val email = cachedProfile?.optString("email", "").orEmpty().trim()
        val name = cachedProfile?.optString("name", "").orEmpty().trim()
        val avatarUrl = cachedProfile?.optString("avatarUrl", cachedProfile.optString("avatar", "")).orEmpty().trim()
        val plan = cachedProfile?.optString("plan", "").orEmpty().trim()
        val primary = AccountSlot(
            id = DEFAULT_ACCOUNT_ID,
            profileName = DEFAULT_PROFILE_NAME,
            email = email,
            name = name,
            avatarUrl = avatarUrl,
            plan = plan
        )
        val initial = listOf(primary)
        saveLocked(context, initial)
        cachedActiveId = DEFAULT_ACCOUNT_ID
        prefs(context).edit().putString(KEY_ACTIVE_ID, DEFAULT_ACCOUNT_ID).apply()
        return initial
    }

    private fun parseSlots(raw: String): List<AccountSlot> {
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<AccountSlot>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "").trim()
                if (id.isEmpty()) continue
                val profileName = o.optString("profileName", if (id == DEFAULT_ACCOUNT_ID) DEFAULT_PROFILE_NAME else id).trim()
                out.add(
                    AccountSlot(
                        id = id,
                        profileName = profileName.ifEmpty { DEFAULT_PROFILE_NAME },
                        email = o.optString("email", "").trim(),
                        name = o.optString("name", "").trim(),
                        avatarUrl = o.optString("avatarUrl", "").trim(),
                        plan = o.optString("plan", "").trim(),
                        lastOfficialUrl = o.optString("lastOfficialUrl", KeepAliveService.START_URL).ifBlank { KeepAliveService.START_URL },
                        selectedDeviceKey = o.optString("selectedDeviceKey", "").trim(),
                        addedAt = o.optLong("addedAt", System.currentTimeMillis()),
                        lastUsedAt = o.optLong("lastUsedAt", System.currentTimeMillis())
                    )
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveLocked(context: Context, slots: List<AccountSlot>) {
        val arr = JSONArray()
        for (s in slots) {
            arr.put(JSONObject().apply {
                put("id", s.id)
                put("profileName", s.profileName)
                put("email", s.email)
                put("name", s.name)
                put("avatarUrl", s.avatarUrl)
                put("plan", s.plan)
                put("lastOfficialUrl", s.lastOfficialUrl)
                put("selectedDeviceKey", s.selectedDeviceKey)
                put("addedAt", s.addedAt)
                put("lastUsedAt", s.lastUsedAt)
            })
        }
        prefs(context).edit().putString(KEY_SLOTS, arr.toString()).apply()
    }
}
