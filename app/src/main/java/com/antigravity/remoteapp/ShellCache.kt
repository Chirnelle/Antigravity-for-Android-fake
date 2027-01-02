package com.antigravity.remoteapp

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Small persisted cache for shell DOM data so native layers stay populated across restarts. */
object ShellCache {
    private const val PREFS = "antigravity_shell_cache"
    private const val KEY_CONVERSATIONS = "conversations_json"
    private const val KEY_PROFILE = "profile_json"
    private const val KEY_CONVERSATIONS_AT = "conversations_at"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun keyPrefix(accountId: String): String =
        if (accountId == AccountRegistry.DEFAULT_ACCOUNT_ID || accountId.isBlank()) "" else "${accountId}_"

    fun conversationsJson(context: Context, accountId: String = AccountRegistry.activeAccountId(context)): String =
        prefs(context).getString(keyPrefix(accountId) + KEY_CONVERSATIONS, "[]").orEmpty()

    /**
     * Returns conversations for [accountId], automatically merging conversations from other
     * logged-in accounts that share the exact same PC computer (non-Remote deviceKey), and
     * tagging shared-computer items with `sourceAccountId` / `sourceAccountLabel`.
     */
    fun conversationsJsonMerged(context: Context, accountId: String = AccountRegistry.activeAccountId(context)): String {
        val merged = conversationsJsonMergedInner(context, accountId)
        // Every row (including Remote) carries the owning account's first name.
        return try {
            val slot = AccountRegistry.list(context).firstOrNull { it.id == accountId } ?: AccountRegistry.activeSlot(context)
            val label = slot.firstName()
            if (label.isBlank()) return merged
            val arr = itemsOf(merged)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("sourceAccountLabel", "").isBlank()) o.put("sourceAccountLabel", label)
            }
            arr.toString()
        } catch (_: Exception) {
            merged
        }
    }

    private fun conversationsJsonMergedInner(context: Context, accountId: String): String {
        val activeRaw = conversationsJson(context, accountId)
        try {
            ConversationDeviceParser.learnFromArray(context, itemsOf(activeRaw))
            for (sl in AccountRegistry.list(context)) ConversationDeviceParser.learnFromArray(context, itemsOf(conversationsJson(context, sl.id)))
        } catch (_: Exception) {}
        val slots = AccountRegistry.list(context)
        if (slots.size <= 1) return activeRaw
        return try {
            val activeArr = itemsOf(activeRaw)
            val activeSlot = slots.firstOrNull { it.id == accountId } ?: AccountRegistry.activeSlot(context)
            val activeLabel = activeSlot.firstName()

            // Collect non-Remote PC device keys present in the active account
            val activeDevices = HashSet<String>()
            for (i in 0 until activeArr.length()) {
                val o = activeArr.optJSONObject(i) ?: continue
                val dk = extractDeviceKey(o)
                if (dk.isNotEmpty() && dk != ConversationDeviceParser.KEY_REMOTE) {
                    activeDevices.add(dk.lowercase())
                }
            }

            // Determine which PC devices are shared with at least one other logged-in account
            val otherAccountsItems = ArrayList<Pair<AccountSlot, JSONArray>>()
            val sharedDevices = HashSet<String>()
            for (slot in slots) {
                if (slot.id == accountId) continue
                val otherArr = itemsOf(conversationsJson(context, slot.id))
                if (otherArr.length() == 0) continue
                otherAccountsItems.add(slot to otherArr)
                for (i in 0 until otherArr.length()) {
                    val o = otherArr.optJSONObject(i) ?: continue
                    val dk = extractDeviceKey(o).lowercase()
                    if (dk.isNotEmpty() && dk != ConversationDeviceParser.KEY_REMOTE &&
                        (activeDevices.isEmpty() || dk in activeDevices)
                    ) {
                        sharedDevices.add(dk)
                    }
                }
            }

            if (sharedDevices.isEmpty()) return activeRaw

            val mergedByKey = LinkedHashMap<String, JSONObject>()
            for (i in 0 until activeArr.length()) {
                val src = activeArr.optJSONObject(i) ?: continue
                val k = rowKey(src)
                if (k.isEmpty()) continue
                val copy = JSONObject(src.toString())
                val dk = extractDeviceKey(copy).lowercase()
                if (dk in sharedDevices) {
                    copy.put("sourceAccountId", activeSlot.id)
                    copy.put("sourceAccountLabel", activeLabel)
                }
                mergedByKey[k] = copy
            }

            for ((slot, arr) in otherAccountsItems) {
                val otherLabel = slot.firstName()
                for (i in 0 until arr.length()) {
                    val src = arr.optJSONObject(i) ?: continue
                    val dk = extractDeviceKey(src).lowercase()
                    if (dk !in sharedDevices) continue
                    val k = rowKey(src)
                    if (k.isEmpty()) continue
                    val existing = mergedByKey[k]
                    val incomingUpdated = ConversationDeviceParser.sanitizeUpdatedAt(
                        src.optLong("updatedAt", 0L),
                        src.optString("timeText", "")
                    )
                    val existingUpdated = if (existing == null) -1L else ConversationDeviceParser.sanitizeUpdatedAt(
                        existing.optLong("updatedAt", 0L),
                        existing.optString("timeText", "")
                    )
                    if (existing == null || incomingUpdated > existingUpdated) {
                        val copy = JSONObject(src.toString())
                        copy.put("sourceAccountId", slot.id)
                        copy.put("sourceAccountLabel", otherLabel)
                        mergedByKey[k] = copy
                    }
                }
            }

            val out = JSONArray()
            for (item in mergedByKey.values) {
                if (out.length() >= MAX_CONVERSATIONS) break
                out.put(item)
            }
            out.toString()
        } catch (_: Exception) {
            activeRaw
        }
    }

    private fun extractDeviceKey(o: JSONObject): String {
        val explicit = listOf("device", "deviceName", "host", "machine", "computerName")
            .mapNotNull { k -> o.optString(k, "").trim().takeIf { it.isNotEmpty() } }
            .firstOrNull()
        return ConversationDeviceParser.extractDevice(
            explicit,
            o.optString("preview", ""),
            o.optString("url", ""),
            o.optString("id", "")
        ).deviceKey
    }

    fun setConversationPinned(
        context: Context,
        conversationId: String,
        pinned: Boolean,
        accountId: String = AccountRegistry.activeAccountId(context)
    ) {
        val cid = conversationId.trim()
        if (cid.isEmpty()) return
        try {
            val arr = itemsOf(conversationsJson(context, accountId))
            var changed = false
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val k = rowKey(o)
                if (k == cid || k.substringAfterLast('~') == cid) {
                    o.put("pinned", pinned)
                    changed = true
                }
            }
            if (changed) {
                val p = keyPrefix(accountId)
                prefs(context).edit()
                    .putString(p + KEY_CONVERSATIONS, arr.toString())
                    .apply()
            }
        } catch (_: Exception) {}
    }

    fun conversationsUpdatedAt(context: Context, accountId: String = AccountRegistry.activeAccountId(context)): Long =
        prefs(context).getLong(keyPrefix(accountId) + KEY_CONVERSATIONS_AT, 0L)

    private const val MAX_CONVERSATIONS = 1500

    /**
     * Persists the conversation list merged with what is already stored. Sidebar syncs are
     * often partial/virtualized, so rows missing from [json] are kept (after the incoming
     * ones). The list is capped by item count, never by characters: cutting the JSON string
     * produced invalid JSON and an empty list on the next cold start.
     */
    fun saveConversations(context: Context, json: String, accountId: String = AccountRegistry.activeAccountId(context)) {
        val merged = try {
            mergeConversations(conversationsJson(context, accountId), json)
        } catch (_: Exception) {
            null
        } ?: return
        val p = keyPrefix(accountId)
        prefs(context).edit()
            .putString(p + KEY_CONVERSATIONS, merged)
            .putLong(p + KEY_CONVERSATIONS_AT, System.currentTimeMillis())
            .apply()
    }

    private fun itemsOf(json: String): JSONArray {
        val t = json.trim()
        if (t.isEmpty()) return JSONArray()
        return if (t.startsWith("[")) JSONArray(t) else JSONObject(t).optJSONArray("items") ?: JSONArray()
    }

    private fun rowKey(o: JSONObject): String =
        o.optString("id", "").trim().ifEmpty { o.optString("url", "").trim() }

    private fun mergeConversations(storedJson: String, incomingJson: String): String? {
        val incoming = itemsOf(incomingJson)
        if (incoming.length() == 0) return null
        val stored = try { itemsOf(storedJson) } catch (_: Exception) { JSONArray() }
        // Incoming live sidebar sync carries the authoritative PC pinned set at the top.
        val incomingPinnedKeys = HashSet<String>()
        for (i in 0 until incoming.length()) {
            val o = incoming.optJSONObject(i) ?: continue
            if (o.optBoolean("pinned", false)) {
                val k = rowKey(o)
                if (k.isNotEmpty()) incomingPinnedKeys.add(k)
            }
        }
        val syncHasAuthoritativePins = incomingPinnedKeys.isNotEmpty() || incoming.length() >= 3
        val out = JSONArray()
        val seen = HashSet<String>()
        for (i in 0 until incoming.length()) {
            if (out.length() >= MAX_CONVERSATIONS) break
            val o = incoming.optJSONObject(i) ?: continue
            val k = rowKey(o)
            if (k.isEmpty() || !seen.add(k)) continue
            out.put(o)
        }
        for (i in 0 until stored.length()) {
            if (out.length() >= MAX_CONVERSATIONS) break
            val o = stored.optJSONObject(i) ?: continue
            val k = rowKey(o)
            if (k.isEmpty() || !seen.add(k)) continue
            if (syncHasAuthoritativePins && o.optBoolean("pinned", false) && k !in incomingPinnedKeys) {
                val unpinned = JSONObject(o.toString())
                unpinned.put("pinned", false)
                out.put(unpinned)
            } else {
                out.put(o)
            }
        }
        return out.toString()
    }

    fun profileJson(context: Context, accountId: String = AccountRegistry.activeAccountId(context)): String =
        prefs(context).getString(keyPrefix(accountId) + KEY_PROFILE, "{}").orEmpty()

    fun saveProfile(context: Context, json: String, accountId: String = AccountRegistry.activeAccountId(context)) {
        prefs(context).edit()
            .putString(keyPrefix(accountId) + KEY_PROFILE, json.take(16_000))
            .apply()
    }

    fun clear(context: Context, accountId: String = AccountRegistry.activeAccountId(context)) {
        val p = keyPrefix(accountId)
        prefs(context).edit()
            .remove(p + KEY_CONVERSATIONS)
            .remove(p + KEY_PROFILE)
            .remove(p + KEY_CONVERSATIONS_AT)
            .apply()
    }
}
