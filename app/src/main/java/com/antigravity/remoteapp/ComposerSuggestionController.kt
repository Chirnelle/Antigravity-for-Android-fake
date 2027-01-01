package com.antigravity.remoteapp

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.util.TypedValue
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView

/**
 * Native popup for "/" and "@" in the composer.
 *
 * The list mirrors the official composer's "Mentions" menu: each token change asks the page
 * (shell_ui.js composerMenuQuery) to type the same trigger into the hidden official editor and
 * report what the official menu lists: commands, skills, rules, conversations, plugins. Results
 * are cached per query so the popup paints at once. The static lists below are only a
 * placeholder until the page answers, or when no page is loaded.
 */
internal class ComposerSuggestionController(private val context: Context, private val editor: EditText) {
    private data class Item(
        val group: String,
        val label: String,
        val desc: String,
        val insert: String,
        /** A drill-down row of the official menu (Rules, Conversation): picking it opens its list. */
        val category: Boolean = false,
        /** The category this item was listed under ("" for top-level items). */
        val parent: String = "",
        /** The text typed after the trigger when the official menu listed this item. */
        val query: String = ""
    )
    var onPick: ((String) -> Unit)? = null
    /** Asks the page for the official list: (requestId, trigger, category, query). */
    var onLiveQuery: ((String, String, String, String) -> Unit)? = null
    private val main = Handler(Looper.getMainLooper())
    private var popup: PopupWindow? = null
    private var tokenStart = -1
    private var tokenChar = ""
    private var tokenQuery = ""
    private var tokenCategory = ""
    private var commands: List<Item>? = null
    private var mentions: List<Item>? = null
    private val liveCache = object : LinkedHashMap<String, List<Item>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Item>>?): Boolean = size > 48
    }
    /** Lower-case typed prefix ("rules" in "@rules:") -> official category label. */
    private val knownCategories = LinkedHashMap<String, String>().apply {
        put("rules", "Rules")
        put("conversation", "Conversation")
    }
    private var liveSeq = 0
    private val liveRunnable = Runnable { fireLiveQuery() }
    private val fallbackCommands = listOf(
        Item("", "btw", "Ask a quick question without interrupting the main conversation.", "/btw "),
        Item("", "goal", "Run until the specified goal is completely finished.", "/goal "),
        Item("", "compact", "Compact the conversation now.", "/compact "),
        Item("", "schedule", "Run an instruction on a recurring schedule or as a one-time timer.", "/schedule "),
        Item("", "browser", "Invoke a browser agent for web tasks.", "/browser "),
        Item("", "plan", "Plan carefully before executing a task.", "/plan "),
        Item("", "grill-me", "Interview me to align on a plan.", "/grill-me "),
        Item("", "teamwork", "Invoke a team of agents to autonomously tackle large projects.", "/teamwork ")
    )
    private val localPcBridgeItem = Item("Local", "pc_bridge", "Reconnect PC Bridge on your computer.", "/pc_bridge")
    private val fallbackMentions = listOf(
        Item("Browse", "Rules", "Browse rules", "", category = true),
        Item("Browse", "Conversation", "Search conversations", "", category = true)
    )
    private val watcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) {
            if (s == null) return
            val sel = editor.selectionStart.coerceIn(0, s.length)
            if (inToken(s, sel)) { reset(); return }
            val text = s.toString()
            var st = sel
            while (st > 0 && !text[st - 1].isWhitespace()) st--
            val tok = text.substring(st, sel)
            val ok = tok.length in 1..64 && (tok.startsWith("/") || tok.startsWith("@")) && (st == 0 || text[st - 1].isWhitespace())
            if (!ok) { reset(); return }
            tokenStart = st
            tokenChar = tok.substring(0, 1)
            val body = tok.substring(1)
            val cat = if (tokenChar == "@") CATEGORY_TOKEN.matchEntire(body) else null
            if (cat != null) {
                val typed = cat.groupValues[1]
                tokenCategory = knownCategories[typed.lowercase()] ?: typed
                tokenQuery = cat.groupValues[2]
            } else {
                tokenCategory = ""
                tokenQuery = body
            }
            ensureLoaded()
            main.post { showFiltered() }
            main.removeCallbacks(liveRunnable)
            main.postDelayed(liveRunnable, 160L)
        }
    }
    fun attach() { editor.addTextChangedListener(watcher) }

    private fun currentKey(): String = "$tokenChar|${tokenCategory.lowercase()}|$tokenQuery"

    private fun reset() {
        tokenStart = -1
        tokenCategory = ""
        main.removeCallbacks(liveRunnable)
        dismiss()
    }

    private fun fireLiveQuery() {
        if (tokenStart < 0) return
        val cb = onLiveQuery ?: return
        cb("cq${++liveSeq}", tokenChar, tokenCategory, tokenQuery)
    }

    /** Result of a live query: the items the official menu showed for (trigger, category, query). */
    fun onLiveResult(json: String) {
        val o = try { org.json.JSONObject(json) } catch (_: Exception) { return }
        if (!o.optBoolean("ok", false)) return
        val trigger = o.optString("trigger")
        if (trigger != "/" && trigger != "@") return
        val category = o.optString("category").trim()
        val query = o.optString("query")
        val arr = o.optJSONArray("items") ?: return
        val list = ArrayList<Item>()
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val label = row.optString("label").trim()
            if (label.isEmpty()) continue
            val isCat = row.optBoolean("category", false)
            if (isCat) knownCategories[typedCategory(label)] = label
            val insert = when {
                isCat -> ""
                trigger == "/" -> "/$label "
                else -> "@$label "
            }
            list.add(Item(row.optString("section").trim(), label, row.optString("description").trim(), insert, isCat, category, query))
        }
        val key = "$trigger|${category.lowercase()}|$query"
        liveCache[key] = list
        if (tokenStart >= 0 && key == currentKey()) showFiltered()
    }

    private fun typedCategory(label: String): String = label.lowercase().replace(WHITESPACE, "")

    private fun ensureLoaded() {
        if (tokenChar == "/" && commands == null) {
            commands = fallbackCommands
            BridgeClient.requestCommands(context) { json -> main.post { parseCommands(json); if (tokenChar == "/") showFiltered() } }
        } else if (tokenChar == "@" && mentions == null) {
            mentions = fallbackMentions
            BridgeClient.requestMentions(context) { json -> main.post { parseMentions(json); if (tokenChar == "@") showFiltered() } }
        }
    }
    private fun parseCommands(json: String?) {
        try {
            val arr = org.json.JSONObject(json ?: return).optJSONArray("commands") ?: return
            val out = ArrayList<Item>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("name").trim().trimStart('/')
                if (name.isEmpty()) continue
                val ins = o.optString("insert").ifBlank { "/$name" }.let { if (it.endsWith(" ")) it else "$it " }
                out.add(Item("", name, o.optString("description"), ins))
            }
            if (out.isNotEmpty()) commands = out
        } catch (_: Exception) {}
    }
    private fun parseMentions(json: String?) {
        try {
            val arr = org.json.JSONObject(json ?: return).optJSONArray("mentions") ?: return
            val out = ArrayList<Item>(fallbackMentions)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val rawIns = o.optString("insert")
                if (rawIns.isBlank()) continue
                val label = o.optString("label").ifBlank { o.optString("id") }
                if (out.any { it.label.equals(label, true) }) continue
                val ins = if (rawIns.endsWith(" ")) rawIns else "$rawIns "
                out.add(Item(o.optString("group", "Browse"), label, o.optString("description"), ins))
            }
            mentions = out
        } catch (_: Exception) {}
    }
    private fun inToken(ed: Editable, pos: Int): Boolean =
        ComposerTokenUtils.findSpanAt(ed, pos) != null || ComposerTokenUtils.findSpanAt(ed, pos - 1) != null

    private fun showFiltered() {
        if (tokenStart < 0) return
        val ed = editor.text ?: return
        if (inToken(ed, editor.selectionStart.coerceIn(0, ed.length))) { reset(); return }
        // The official answer for exactly this query wins (already filtered by the page). Until it
        // arrives, filter the official unfiltered list for this trigger/category, else the fallback.
        val live = liveCache[currentKey()]
        val baseFiltered: List<Item> = if (live != null) {
            live.take(40)
        } else {
            val base: List<Item> = liveCache["$tokenChar|${tokenCategory.lowercase()}|"]
                ?: if (tokenCategory.isNotEmpty()) emptyList() else ((if (tokenChar == "/") commands else mentions) ?: emptyList())
            val q = tokenQuery.trim().lowercase()
            base.filter { q.isEmpty() || it.label.lowercase().contains(q) || it.desc.lowercase().contains(q) }.take(40)
        }
        val filtered: List<Item> = if (tokenChar == "/" && tokenCategory.isEmpty()) {
            val q = tokenQuery.trim().lowercase()
            val showLocal = q.isEmpty() || "pc_bridge".contains(q) || localPcBridgeItem.desc.lowercase().contains(q)
            if (showLocal && baseFiltered.none { it.label.equals("pc_bridge", ignoreCase = true) }) {
                listOf(localPcBridgeItem) + baseFiltered.take(39)
            } else {
                baseFiltered
            }
        } else {
            baseFiltered
        }
        if (filtered.isEmpty()) { dismiss(); return }
        val dark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val fg = if (dark) 0xFFE8EAED.toInt() else 0xFF202124.toInt()
        val muted = if (dark) 0xFF9AA0A6.toInt() else 0xFF5F6368.toInt()
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setCornerRadius(dp(16).toFloat())
                setStroke(dp(1), if (dark) 0xFF3C4043.toInt() else 0xFFE3E3E8.toInt())
                setColor(if (dark) 0xFF202124.toInt() else Color.WHITE)
            }
            setPadding(dp(4), dp(4), dp(4), dp(4))
            elevation = dp(8).toFloat()
        }
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
        }
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }
        if (tokenCategory.isNotEmpty()) {
            list.addView(TextView(context).apply {
                text = tokenCategory; textSize = 12f; setTextColor(muted)
                setPadding(dp(14), dp(8), dp(14), dp(4)); typeface = ShellFonts.medium(context)
            })
        }
        var lastGroup = ""
        for (item in filtered) {
            if (tokenCategory.isEmpty() && item.group.isNotEmpty() && item.group != lastGroup) {
                lastGroup = item.group
                list.addView(TextView(context).apply {
                    text = item.group; textSize = 12f; setTextColor(muted)
                    setPadding(dp(14), dp(8), dp(14), dp(4)); typeface = ShellFonts.medium(context)
                })
            }
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                minimumHeight = dp(44)
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(8), dp(14), dp(8))
                isClickable = true
                background = rowBackground(dark)
                setOnClickListener { applyPick(item) }
            }
            row.addView(TextView(context).apply {
                text = when {
                    tokenChar == "/" -> "/" + item.label
                    item.category -> item.label + "  ›"
                    else -> item.label
                }
                textSize = 14f; setTextColor(fg); typeface = ShellFonts.medium(context)
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            })
            if (item.desc.isNotBlank()) row.addView(TextView(context).apply {
                text = item.desc; textSize = 12f; setTextColor(muted)
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            })
            list.addView(row)
        }
        scroll.addView(list, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val w = (editor.width.takeIf { it > 0 } ?: (context.resources.displayMetrics.widthPixels - dp(48))).coerceAtLeast(dp(260))
        val loc = IntArray(2)
        editor.getLocationOnScreen(loc)
        val maxH = dp(280).coerceAtMost((loc[1] - dp(12)).coerceAtLeast(dp(120)))
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.AT_MOST), View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST))
        val h = root.measuredHeight.coerceIn(dp(64), maxH)
        dismiss()
        val pw = PopupWindow(root, w, h, false).apply {
            inputMethodMode = PopupWindow.INPUT_METHOD_NEEDED
            isOutsideTouchable = true
            isFocusable = false
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = dp(8).toFloat()
        }
        popup = pw
        try { pw.showAsDropDown(editor, 0, -(h + dp(8))) } catch (_: Exception) { pw.dismiss(); popup = null }
    }
    private fun rowBackground(dark: Boolean): Drawable {
        val ripple = ColorStateList.valueOf(if (dark) 0x33FFFFFF else 0x1A202124)
        val mask = GradientDrawable().apply { setCornerRadius(dp(12).toFloat()); setColor(Color.WHITE) }
        if (Build.VERSION.SDK_INT >= 26) return RippleDrawable(ripple, null, mask)
        val tv = TypedValue()
        return if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
            context.getDrawable(tv.resourceId) ?: ColorDrawable(Color.TRANSPARENT)
        } else ColorDrawable(Color.TRANSPARENT)
    }
    private fun applyPick(item: Item) {
        val ed = editor.text ?: return
        val sel = editor.selectionStart.coerceIn(0, ed.length)
        val st = tokenStart.coerceAtLeast(0)
        if (st > sel) return
        if (item.category) {
            // Same as the official menu: the row becomes "@rules:" and its own list opens
            // (afterTextChanged re-parses the token and asks the page for that list).
            val typed = typedCategory(item.label)
            knownCategories[typed] = item.label
            val prefix = "@$typed:"
            ed.replace(st, sel, prefix)
            editor.setSelection((st + prefix.length).coerceAtMost(ed.length))
            return
        }
        val kind = if (tokenChar == "/") "command" else "mention"
        val value = item.insert.trimEnd()
        val label = if (kind == "command") "/" + item.label else "@" + item.label
        ed.replace(st, sel, item.insert)
        val spanEnd = (st + value.length).coerceAtMost(ed.length)
        if (spanEnd > st) {
            ed.getSpans(st, spanEnd, ComposerTokenSpan::class.java).forEach { ed.removeSpan(it) }
            ed.setSpan(
                ComposerTokenSpan(kind, value, label, item.parent, item.query),
                st, spanEnd, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        editor.setSelection((st + item.insert.length).coerceAtMost(ed.length))
        reset()
        onPick?.invoke(label)
    }
    fun isShowing(): Boolean = popup?.isShowing == true
    fun dismiss() {
        try { popup?.dismiss() } catch (_: Exception) {}
        popup = null
    }
    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

    private companion object {
        val CATEGORY_TOKEN = Regex("^([A-Za-z][A-Za-z0-9_-]{0,30}):(.*)$")
        val WHITESPACE = Regex("\\s+")
    }
}
