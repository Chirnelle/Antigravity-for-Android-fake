package com.antigravity.remoteapp

import android.app.TimePickerDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Native Automations hub (English UI):
 * - Primary engine: PC Antigravity Sidecar schedules via BridgeClient (/automations endpoints)
 * - Secondary engine: Cloud Remote automations
 * - Visible vertical scrollbar, 10-item page cap, Delete button to the left of Run, tap-only clicks.
 */
class NativeAutomationsView(context: Context) : FrameLayout(context) {

    data class AutomationItem(
        val id: String,
        val engine: String = "pc", // "pc" or "remote"
        val displayName: String,
        val description: String = "",
        val cron: String = "0 9 * * *",
        val timezone: String = CronScheduleHelper.defaultTimezone(),
        val model: String = "flash",
        val reuseConversation: Boolean = false,
        val prompt: String = "",
        val workspaceUri: String = "",
        val enabled: Boolean = false,
        val status: String = "disabled",
        val lastError: String = "",
        val lastRunAt: Long = 0L,
        val readOnly: Boolean = false
    )

    private data class AutomationTemplate(
        val title: String,
        val subtitle: String,
        val engine: String, // "both" | "pc" | "remote"
        val spec: CronScheduleHelper.ScheduleSpec,
        val model: String,
        val prompt: String
    )

    private val templates = listOf(
        AutomationTemplate(
            title = "Daily Morning Digest",
            subtitle = "Daily at 09:00 · Summarize progress and priorities",
            engine = "both",
            spec = CronScheduleHelper.ScheduleSpec(CronScheduleHelper.Cadence.DAILY, 9, 0),
            model = "flash",
            prompt = "Summarize my key progress and open items from the last 24 hours, and list the top 3 priorities for today."
        ),
        AutomationTemplate(
            title = "Daily Task Wrap-up",
            subtitle = "Daily at 18:00 · Review completed work and tomorrow's plan",
            engine = "both",
            spec = CronScheduleHelper.ScheduleSpec(CronScheduleHelper.Cadence.DAILY, 18, 0),
            model = "flash_lite",
            prompt = "Review today's completed tasks and pending items, and output a concise evening wrap-up checklist."
        ),
        AutomationTemplate(
            title = "Local Repo Health Check",
            subtitle = "Weekdays at 09:30 · Check local git status and tests",
            engine = "pc",
            spec = CronScheduleHelper.ScheduleSpec(CronScheduleHelper.Cadence.WEEKLY, 9, 30, setOf(1, 2, 3, 4, 5)),
            model = "flash",
            prompt = "Check git status, recent commits, and uncommitted changes in the workspace. Summarize any issues or failing tests."
        ),
        AutomationTemplate(
            title = "Cloud Daily Brief",
            subtitle = "Daily at 08:30 · Runs in the cloud even when PC is off",
            engine = "remote",
            spec = CronScheduleHelper.ScheduleSpec(CronScheduleHelper.Cadence.DAILY, 8, 30),
            model = "flash",
            prompt = "Compile a concise daily brief of key updates and action items in 3-5 bullet points."
        )
    )

    private fun templatesForActiveFilter(): List<AutomationTemplate> = when (activeFilter) {
        "remote" -> templates.filter { it.engine == "both" || it.engine == "remote" }
        else -> templates.filter { it.engine == "both" || it.engine == "pc" }
    }

    // Legacy callbacks retained for MainActivity compatibility.
    var onNew: (() -> Unit)? = null
    var onSetField: ((field: String, value: String) -> Unit)? = null
    var onAddTrigger: (() -> Unit)? = null
    var onRemoveTrigger: ((index: Int) -> Unit)? = null
    var onOpenDropdown: ((field: String) -> Unit)? = null
    var onChooseOption: ((field: String, value: String, label: String, index: Int) -> Unit)? = null
    var onSubmit: ((name: String, prompt: String) -> Unit)? = null
    var onCancel: (() -> Unit)? = null
    var onAction: ((id: String, value: String?, fieldsJson: String?) -> Unit)? = null

    var palette: ShellPalette = ShellPalette.of(false)
        set(value) {
            field = value
            setBackgroundColor(Color.WHITE)
            renderCurrentScreen()
        }

    var hasRendered: Boolean = false
        private set

    private enum class Screen { LIST, EDITOR, DETAIL }
    private var currentScreen = Screen.LIST
    private var activeFilter = "all" // "all" | "pc" | "remote"
    private var visibleLimit = PAGE_SIZE
    private val pcItems = ArrayList<AutomationItem>()
    private val remoteItems = ArrayList<AutomationItem>()
    private var editingItem: AutomationItem? = null
    private var detailItem: AutomationItem? = null
    private var detailLogsText: String = ""
    private var detailLogsLoading: Boolean = false
    private var isFetchingPc: Boolean = false
    private var pcBridgeError: String = ""
    private var topContentInsetPx: Int = 0
    private var bottomContentInsetPx: Int = 0

    // Editor state
    private var edName = ""
    private var edDesc = ""
    private var edEngine = "pc"
    private var edModel = "flash"
    private var edWorkspace = ""
    private var edReuse = false
    private var edPrompt = ""
    private var edSpec = CronScheduleHelper.ScheduleSpec()
    private var edSubmitting = false

    private val colorBg = Color.WHITE
    private val colorCard = 0xFFF5F7FA.toInt()
    private val colorBlue = 0xFF1A73E8.toInt()
    private val colorBlueSoft = 0xFFE8F0FE.toInt()
    private val colorBlueDisabled = 0xFFA8C7FA.toInt()
    private val colorText = 0xFF1F1F1F.toInt()
    private val colorSub = 0xFF5F6368.toInt()
    private val colorMuted = 0xFF80868B.toInt()
    private val colorGreen = 0xFF1E8E3E.toInt()
    private val colorRed = 0xFFD93025.toInt()
    private val colorRedSoft = 0xFFFCE8E6.toInt()
    private val colorBorder = 0xFFE2E6EC.toInt()
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private val prefs by lazy {
        context.applicationContext.getSharedPreferences("ag_automations_cache", Context.MODE_PRIVATE)
    }

    companion object {
        private const val PAGE_SIZE = 10
        private const val TAP_MAX_MS = 350L
    }

    init {
        setBackgroundColor(colorBg)
        isClickable = true
        isFocusable = true
        loadCachedPcItems()
        loadCachedRemoteItems()
        renderCurrentScreen()
    }

    /** Fires [action] only on a quick tap (<350ms, within touchSlop); long-press does nothing. */
    private fun View.onTapOnly(action: () -> Unit) {
        isClickable = true
        isFocusable = true
        setOnLongClickListener { true }
        var downAt = 0L
        var downX = 0f
        var downY = 0f
        var moved = false
        setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downAt = SystemClock.uptimeMillis()
                    downX = ev.x
                    downY = ev.y
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(ev.x - downX) > touchSlop || abs(ev.y - downY) > touchSlop) {
                        moved = true
                    }
                }
                MotionEvent.ACTION_UP -> {
                    val elapsed = SystemClock.uptimeMillis() - downAt
                    if (!moved && elapsed in 0..TAP_MAX_MS) {
                        v.performClick()
                        action()
                    }
                }
            }
            true
        }
    }

    fun setTopContentInset(px: Int) {
        val next = px.coerceAtLeast(0)
        if (next == topContentInsetPx) return
        topContentInsetPx = next
        renderCurrentScreen()
    }

    fun setBottomContentInset(px: Int) {
        val next = px.coerceAtLeast(0)
        if (next == bottomContentInsetPx) return
        bottomContentInsetPx = next
        renderCurrentScreen()
    }

    private fun dp(v: Int): Int = context.shellDp(v)
    private fun sp(v: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    private fun roundedBg(fill: Int, radiusDp: Int, strokeColor: Int = 0, strokeDp: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            if (strokeColor != 0 && strokeDp > 0) setStroke(dp(strokeDp), strokeColor)
        }

    private fun lp(
        w: Int = ViewGroup.LayoutParams.WRAP_CONTENT,
        h: Int = ViewGroup.LayoutParams.WRAP_CONTENT,
        weight: Float = 0f,
        left: Int = 0,
        top: Int = 0,
        right: Int = 0,
        bottom: Int = 0
    ): LinearLayout.LayoutParams = LinearLayout.LayoutParams(w, h, weight).apply {
        setMargins(dp(left), dp(top), dp(right), dp(bottom))
    }

    private fun tv(
        text: String,
        sizeSp: Float,
        color: Int,
        bold: Boolean = false,
        medium: Boolean = false,
        maxLines: Int = Int.MAX_VALUE
    ): TextView = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(sizeSp))
        setTextColor(color)
        typeface = when {
            bold -> ShellFonts.bold(context)
            medium -> ShellFonts.medium(context)
            else -> ShellFonts.regular(context)
        }
        this.maxLines = maxLines
        if (maxLines < Int.MAX_VALUE) ellipsize = TextUtils.TruncateAt.END
    }

    private fun chip(
        label: String,
        selected: Boolean,
        onClick: () -> Unit
    ): TextView = tv(
        label,
        13f,
        if (selected) colorBlue else colorSub,
        medium = true,
        maxLines = 1
    ).apply {
        background = roundedBg(if (selected) colorBlueSoft else colorCard, 18)
        setPadding(dp(14), dp(7), dp(14), dp(7))
        onTapOnly(onClick)
    }

    fun showLoading() {
        refreshFromPcBridge()
    }

    fun showError(msg: String) {
        pcBridgeError = msg
        renderCurrentScreen()
    }

    fun showNotice(msg: String) {
        if (msg.isNotBlank()) Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }

    fun showDropdown(field: String, rawJson: String) {
        // Retained for MainActivity binary compatibility.
    }

    /** Refreshes PC Sidecar automations via BridgeClient. */
    fun refreshFromPcBridge() {
        isFetchingPc = true
        pcBridgeError = ""
        if (currentScreen == Screen.LIST) renderCurrentScreen()
        BridgeClient.requestAutomations(context) { raw ->
            isFetchingPc = false
            if (raw.isNullOrBlank()) {
                pcBridgeError = "PC Bridge disconnected · showing cached items"
                renderCurrentScreen()
                return@requestAutomations
            }
            val obj = runCatching { JSONObject(raw) }.getOrNull()
            if (obj == null || !obj.optBoolean("ok", false)) {
                pcBridgeError = "PC Bridge unavailable · check desktop Bridge"
                renderCurrentScreen()
                return@requestAutomations
            }
            val arr = obj.optJSONArray("items") ?: JSONArray()
            pcItems.clear()
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                pcItems.add(parseItem(it, "pc"))
            }
            prefs.edit().putString("pc_items_json", arr.toString()).apply()
            hasRendered = true
            detailItem?.let { cur ->
                pcItems.firstOrNull { it.id == cur.id }?.let { detailItem = it }
            }
            renderCurrentScreen()
        }
    }

    /** Accepts optional Remote web DOM automations payload for unified display. */
    fun render(rawJson: String) {
        val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return
        val arr = obj.optJSONArray("items") ?: return
        val fromDom = ArrayList<AutomationItem>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("title", o.optString("name", "")).trim()
            if (name.isEmpty() || name.equals("No automations yet", ignoreCase = true) || name.equals("Automations", ignoreCase = true)) continue
            fromDom.add(
                AutomationItem(
                    id = o.optString("id", "remote_$i"),
                    engine = "remote",
                    displayName = name,
                    description = o.optString("schedule", o.optString("subtitle", "")),
                    cron = "",
                    enabled = o.optBoolean("enabled", true),
                    status = o.optString("status", "remote"),
                    readOnly = false
                )
            )
        }
        if (fromDom.isNotEmpty()) {
            val existingIds = remoteItems.map { it.id }.toSet()
            for (item in fromDom) {
                if (item.id !in existingIds) remoteItems.add(item)
            }
        }
        hasRendered = true
        if (currentScreen == Screen.LIST) renderCurrentScreen()
    }

    fun back(): Boolean {
        return when (currentScreen) {
            Screen.EDITOR -> {
                currentScreen = if (detailItem != null && editingItem != null) Screen.DETAIL else Screen.LIST
                editingItem = null
                renderCurrentScreen()
                true
            }
            Screen.DETAIL -> {
                currentScreen = Screen.LIST
                detailItem = null
                renderCurrentScreen()
                true
            }
            Screen.LIST -> false
        }
    }

    private fun loadCachedPcItems() {
        val raw = prefs.getString("pc_items_json", null) ?: return
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return
        pcItems.clear()
        for (i in 0 until arr.length()) {
            val it = arr.optJSONObject(i) ?: continue
            pcItems.add(parseItem(it, "pc"))
        }
        if (pcItems.isNotEmpty()) hasRendered = true
    }

    private fun loadCachedRemoteItems() {
        val raw = prefs.getString("remote_items_json", null)
        if (raw == null) {
            // Seed requested default cloud automation: daily 10:00 AM Good Morning.
            remoteItems.clear()
            remoteItems.add(
                AutomationItem(
                    id = "remote-good-morning-10am",
                    engine = "remote",
                    displayName = "Good Morning",
                    description = "Daily cloud greeting at 10:00",
                    cron = "0 10 * * *",
                    timezone = CronScheduleHelper.defaultTimezone(),
                    model = "flash",
                    reuseConversation = false,
                    prompt = "Say Good Morning to me warmly and wish me a great day.",
                    enabled = true,
                    status = "enabled",
                    readOnly = false
                )
            )
            saveCachedRemoteItems()
            hasRendered = true
            return
        }
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return
        remoteItems.clear()
        for (i in 0 until arr.length()) {
            val it = arr.optJSONObject(i) ?: continue
            remoteItems.add(parseItem(it, "remote"))
        }
        if (remoteItems.isNotEmpty()) hasRendered = true
    }

    private fun saveCachedRemoteItems() {
        val arr = JSONArray()
        for (it in remoteItems) {
            arr.put(JSONObject().apply {
                put("id", it.id)
                put("engine", "remote")
                put("displayName", it.displayName)
                put("description", it.description)
                put("cron", it.cron)
                put("timezone", it.timezone)
                put("model", it.model)
                put("reuseConversation", it.reuseConversation)
                put("prompt", it.prompt)
                put("enabled", it.enabled)
                put("status", it.status)
                put("lastRunAt", it.lastRunAt)
            })
        }
        prefs.edit().putString("remote_items_json", arr.toString()).apply()
    }

    private fun parseItem(o: JSONObject, defaultEngine: String): AutomationItem = AutomationItem(
        id = o.optString("id", ""),
        engine = o.optString("engine", defaultEngine),
        displayName = o.optString("displayName", o.optString("id", "Untitled")),
        description = o.optString("description", ""),
        cron = o.optString("cron", "0 9 * * *"),
        timezone = o.optString("timezone", CronScheduleHelper.defaultTimezone()),
        model = o.optString("model", "flash"),
        reuseConversation = o.optBoolean("reuseConversation", false),
        prompt = o.optString("prompt", ""),
        workspaceUri = o.optString("workspaceUri", ""),
        enabled = o.optBoolean("enabled", false),
        status = o.optString("status", "disabled"),
        lastError = o.optString("lastError", ""),
        lastRunAt = o.optLong("lastRunAt", 0L),
        readOnly = o.optBoolean("readOnly", false)
    )

    private fun renderCurrentScreen() {
        removeAllViews()
        when (currentScreen) {
            Screen.LIST -> buildListScreen()
            Screen.EDITOR -> buildEditorScreen()
            Screen.DETAIL -> buildDetailScreen()
        }
    }

    // ==================== SCREEN 1: LIST ====================

    private fun buildListScreen() {
        val scroll = ScrollView(context).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), topContentInsetPx + dp(14), dp(20), bottomContentInsetPx + dp(120))
        }
        scroll.addView(content, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(scroll, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Top header: Title + Refresh + "+ New"
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(tv("Automations", 26f, colorText, bold = true, maxLines = 1), lp(w = 0, weight = 1f))
        val refreshBtn = tv(if (isFetchingPc) "…" else "↻", 18f, colorSub, medium = true).apply {
            gravity = Gravity.CENTER
            background = roundedBg(colorCard, 18)
            onTapOnly { refreshFromPcBridge() }
        }
        header.addView(refreshBtn, lp(w = dp(36), h = dp(36), right = 8))
        val newBtn = tv("+ New", 14.5f, Color.WHITE, medium = true).apply {
            background = roundedBg(colorBlue, 20)
            setPadding(dp(16), dp(9), dp(16), dp(9))
            onTapOnly { openEditor(null) }
        }
        header.addView(newBtn)
        content.addView(header, lp(w = ViewGroup.LayoutParams.MATCH_PARENT, bottom = 14))

        // Filter row
        val filterRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        filterRow.addView(chip("All", activeFilter == "all") { activeFilter = "all"; visibleLimit = PAGE_SIZE; renderCurrentScreen() }, lp(right = 8))
        filterRow.addView(chip("PC", activeFilter == "pc") { activeFilter = "pc"; visibleLimit = PAGE_SIZE; renderCurrentScreen() }, lp(right = 8))
        filterRow.addView(chip("Remote", activeFilter == "remote") { activeFilter = "remote"; visibleLimit = PAGE_SIZE; renderCurrentScreen() })
        content.addView(filterRow, lp(bottom = 14))

        if (pcBridgeError.isNotBlank() && activeFilter != "remote") {
            val warnRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedBg(0xFFFEF7E0.toInt(), 12, 0xFFF5DF9D.toInt(), 1)
                setPadding(dp(12), dp(8), dp(10), dp(8))
            }
            warnRow.addView(tv(pcBridgeError, 12.5f, 0xFF5F4B00.toInt()), lp(w = 0, weight = 1f, right = 8))
            warnRow.addView(tv("Reconnect", 12.5f, colorBlue, medium = true).apply {
                background = roundedBg(Color.WHITE, 10)
                setPadding(dp(10), dp(4), dp(10), dp(4))
                onTapOnly {
                    pcBridgeError = "Reconnecting PC Bridge…"
                    renderCurrentScreen()
                    BridgeAutoDiscovery.discoverAndPairIfNeeded(context, force = true) {
                        refreshFromPcBridge()
                    }
                }
            })
            content.addView(warnRow, lp(w = ViewGroup.LayoutParams.MATCH_PARENT, bottom = 12))
        }

        val combined = when (activeFilter) {
            "pc" -> pcItems
            "remote" -> remoteItems
            else -> pcItems + remoteItems
        }

        if (combined.isEmpty()) {
            content.addView(
                tv("No automations yet", 16f, colorText, medium = true).apply { gravity = Gravity.CENTER },
                lp(w = ViewGroup.LayoutParams.MATCH_PARENT, top = 28, bottom = 6)
            )
            content.addView(
                tv("Tap + New above or start from a template below", 13.5f, colorSub).apply { gravity = Gravity.CENTER },
                lp(w = ViewGroup.LayoutParams.MATCH_PARENT, bottom = 20)
            )
            for (tpl in templatesForActiveFilter()) {
                content.addView(buildTemplateCard(tpl), lp(w = ViewGroup.LayoutParams.MATCH_PARENT, bottom = 10))
            }
            return
        }

        // Cap rendered items to visibleLimit (10 by default) so the list stays concise.
        val shown = combined.take(visibleLimit)
        for (item in shown) {
            content.addView(buildAutomationCard(item), lp(w = ViewGroup.LayoutParams.MATCH_PARENT, bottom = 12))
        }
        val remaining = combined.size - shown.size
        if (remaining > 0) {
            val moreBtn = tv("Show more ($remaining remaining)", 13.5f, colorBlue, medium = true).apply {
                gravity = Gravity.CENTER
                background = roundedBg(colorBlueSoft, 16)
                setPadding(dp(16), dp(10), dp(16), dp(10))
                onTapOnly {
                    visibleLimit += PAGE_SIZE
                    renderCurrentScreen()
                }
            }
            content.addView(moreBtn, lp(w = ViewGroup.LayoutParams.MATCH_PARENT, top = 4, bottom = 8))
        }
    }

    private fun buildTemplateCard(tpl: AutomationTemplate): View {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(colorCard, 18)
            setPadding(dp(16), dp(14), dp(14), dp(14))
            onTapOnly { openEditorWithTemplate(tpl) }
            val textCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            textCol.addView(tv(tpl.title, 15f, colorText, medium = true, maxLines = 1))
            textCol.addView(tv(tpl.subtitle, 12.5f, colorSub, maxLines = 1), lp(top = 3))
            addView(textCol, lp(w = 0, weight = 1f, right = 10))
            addView(tv("Use", 13f, colorBlue, medium = true).apply {
                background = roundedBg(colorBlueSoft, 14)
                setPadding(dp(12), dp(6), dp(12), dp(6))
            })
        }
    }

    private fun buildAutomationCard(item: AutomationItem): View {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(colorCard, 20)
            setPadding(dp(16), dp(14), dp(16), dp(12))
            onTapOnly { openDetail(item) }
        }

        // Row 1: Title + Switch
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        topRow.addView(tv(item.displayName, 16f, colorText, bold = true, maxLines = 1), lp(w = 0, weight = 1f, right = 8))
        val statusText = when {
            item.lastError.isNotBlank() -> "Error"
            item.lastRunAt > 0L -> "Last ${formatShortTime(item.lastRunAt)}"
            else -> ""
        }
        if (statusText.isNotEmpty()) {
            topRow.addView(
                tv(statusText, 12f, if (item.lastError.isNotBlank()) colorRed else colorSub, maxLines = 1),
                lp(right = 14)
            )
        }
        val toggle = Switch(context).apply {
            isChecked = item.enabled
            isEnabled = !item.readOnly
            scaleX = 1.5f
            scaleY = 1.5f
            setOnCheckedChangeListener { _, checked -> toggleItem(item, checked) }
        }
        topRow.addView(toggle, lp(right = 10))
        card.addView(topRow, lp(w = ViewGroup.LayoutParams.MATCH_PARENT))

        // Row 2: Schedule summary
        val scheduleLabel = if (item.cron.isNotBlank()) {
            CronScheduleHelper.describeCronEn(item.cron, item.timezone)
        } else {
            item.description.ifBlank { "Scheduled task" }
        }
        card.addView(tv(scheduleLabel, 13f, colorSub, maxLines = 1), lp(top = 4))

        // Row 3: Badges + Status + [Delete] [▶ Run]
        val metaRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val engineBadge = tv(if (item.engine == "pc") "PC" else "Remote", 11.5f, colorBlue, medium = true).apply {
            background = roundedBg(colorBlueSoft, 10)
            setPadding(dp(8), dp(3), dp(8), dp(3))
        }
        metaRow.addView(engineBadge, lp(right = 6))
        if (item.model.isNotBlank()) {
            val modelBadge = tv(item.model, 11.5f, colorSub, medium = true).apply {
                background = roundedBg(Color.WHITE, 10)
                setPadding(dp(8), dp(3), dp(8), dp(3))
            }
            metaRow.addView(modelBadge, lp(right = 6))
        }
        metaRow.addView(View(context), lp(w = 0, h = 1, weight = 1f))

        // Delete button placed directly to the LEFT of Run button
        if (!item.readOnly) {
            val delBtn = tv("Delete", 12.5f, colorRed, medium = true).apply {
                background = roundedBg(colorRedSoft, 14)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                onTapOnly { confirmDeleteItem(item) }
            }
            metaRow.addView(delBtn, lp(left = 6))
        }
        val runBtn = tv("▶ Run", 12.5f, colorBlue, medium = true).apply {
            background = roundedBg(Color.WHITE, 14)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            onTapOnly { runItemNow(item) }
        }
        metaRow.addView(runBtn, lp(left = 6))

        card.addView(metaRow, lp(w = ViewGroup.LayoutParams.MATCH_PARENT, top = 10))
        return card
    }

    // ==================== SCREEN 2: MODERN +NEW / EDIT ====================

    private fun openEditor(item: AutomationItem?) {
        editingItem = item
        if (item == null) {
            edName = ""
            edDesc = ""
            edEngine = if (activeFilter == "remote") "remote" else "pc"
            edModel = "flash"
            edWorkspace = ""
            edReuse = false
            edPrompt = ""
            edSpec = CronScheduleHelper.ScheduleSpec()
        } else {
            edName = item.displayName
            edDesc = item.description
            edEngine = item.engine
            edModel = item.model.ifBlank { "flash" }
            edWorkspace = item.workspaceUri
            edReuse = item.reuseConversation
            edPrompt = item.prompt
            edSpec = CronScheduleHelper.parseCron(item.cron, item.timezone)
        }
        edSubmitting = false
        currentScreen = Screen.EDITOR
        renderCurrentScreen()
    }

    private fun openEditorWithTemplate(tpl: AutomationTemplate) {
        editingItem = null
        edName = tpl.title
        edDesc = tpl.subtitle
        edEngine = when {
            activeFilter == "remote" || tpl.engine == "remote" -> "remote"
            else -> "pc"
        }
        edModel = tpl.model
        edWorkspace = ""
        edReuse = false
        edPrompt = tpl.prompt
        edSpec = tpl.spec.copy(timezone = CronScheduleHelper.defaultTimezone())
        edSubmitting = false
        currentScreen = Screen.EDITOR
        renderCurrentScreen()
    }

    private fun canSubmitEditor(): Boolean {
        if (edSubmitting) return false
        if (edName.trim().isEmpty() || edPrompt.trim().isEmpty()) return false
        return CronScheduleHelper.isValidCron(CronScheduleHelper.buildCron(edSpec))
    }

    private fun buildEditorScreen() {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(colorBg)
        }
        addView(root, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), topContentInsetPx + dp(10), dp(16), dp(10))
        }
        val closeBtn = tv("✕", 19f, colorText, medium = true).apply {
            gravity = Gravity.CENTER
            background = roundedBg(colorCard, 18)
            onTapOnly { back() }
        }
        topBar.addView(closeBtn, lp(w = dp(36), h = dp(36)))
        topBar.addView(
            tv(if (editingItem == null) "New Automation" else "Edit Automation", 17.5f, colorText, bold = true).apply {
                gravity = Gravity.CENTER
            },
            lp(w = 0, weight = 1f)
        )
        val saveBtn = tv(if (editingItem == null) "Create" else "Save", 14.5f, Color.WHITE, medium = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(8), dp(18), dp(8))
        }
        fun refreshSaveBtn() {
            val ok = canSubmitEditor()
            saveBtn.background = roundedBg(if (ok) colorBlue else colorBlueDisabled, 18)
            saveBtn.isEnabled = ok
        }
        refreshSaveBtn()
        saveBtn.onTapOnly { submitEditor() }
        topBar.addView(saveBtn)
        root.addView(topBar, lp(w = ViewGroup.LayoutParams.MATCH_PARENT))

        val scroll = ScrollView(context).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = true
        }
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), bottomContentInsetPx + dp(120))
        }
        scroll.addView(body, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(scroll, lp(w = ViewGroup.LayoutParams.MATCH_PARENT, h = 0, weight = 1f))

        // Card 1: Basic Info
        body.addView(sectionLabel("Basic Info"), lp(bottom = 8))
        val basicCard = groupCard()
        val nameInput = styledInput("Task name (e.g. Good Morning)", edName, singleLine = true) {
            edName = it
            refreshSaveBtn()
        }
        basicCard.addView(nameInput, lp(w = ViewGroup.LayoutParams.MATCH_PARENT))
        basicCard.addView(divider(), lp(w = ViewGroup.LayoutParams.MATCH_PARENT, top = 10, bottom = 10))
        val descInput = styledInput("Short description (optional)", edDesc, singleLine = true) { edDesc = it }
        basicCard.addView(descInput, lp(w = ViewGroup.LayoutParams.MATCH_PARENT))
        body.addView(basicCard, lp(w = ViewGroup.LayoutParams.MATCH_PARENT, bottom = 18))

        // Card 2: Runtime Environment
        body.addView(sectionLabel("Runtime"), lp(bottom = 8))
        val envCard = groupCard()
        val engineRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        engineRow.addView(chip("PC (Local)", edEngine == "pc") {
            edEngine = "pc"; renderCurrentScreen()
        }, lp(right = 8))
        engineRow.addView(chip("Remote (Cloud)", edEngine == "remote") {
            edEngine = "remote"; renderCurrentScreen()
        })
        envCard.addView(engineRow, lp(bottom = 8))
        envCard.addView(
            tv(
                if (edEngine == "pc") "Runs via local Antigravity Sidecar with full file, terminal, MCP, and plugin access."
                else "Runs in the cloud on schedule even when your computer is off.",
                12f,
                colorSub
            ),
            lp(bottom = 12)
        )
        envCard.addView(tv("Model", 13f, colorSub, medium = true), lp(bottom = 6))
        val modelRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        for ((id, label) in listOf("flash" to "Flash", "flash_lite" to "Flash Lite", "pro" to "Pro")) {
            modelRow.addView(chip(label, edModel == id) { edModel = id; renderCurrentScreen() }, lp(right = 8))
        }
        envCard.addView(modelRow, lp(bottom = 12))

        val reuseRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        val reuseTexts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        reuseTexts.addView(tv("Reuse same conversation", 14f, colorText, medium = true))
        reuseTexts.addView(tv("Append each run to the same thread for ongoing tracking", 12f, colorSub))
        reuseRow.addView(reuseTexts, lp(w = 0, weight = 1f, right = 14))
        reuseRow.addView(Switch(context).apply {
            isChecked = edReuse
            scaleX = 1.5f
            scaleY = 1.5f
            setOnCheckedChangeListener { _, checked -> edReuse = checked }
        }, lp(right = 10))
        envCard.addView(reuseRow, lp(w = ViewGroup.LayoutParams.MATCH_PARENT))
        body.addView(envCard, lp(w = ViewGroup.LayoutParams.MATCH_PARENT, bottom = 18))

        // Card 3: Visual Schedule Builder
        body.addView(sectionLabel("Schedule"), lp(bottom = 8))
        val schedCard = groupCard()
        val cadenceRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        for ((cad, label) in listOf(
            CronScheduleHelper.Cadence.HOURLY to "Hourly",
            CronScheduleHelper.Cadence.DAILY to "Daily",
            CronScheduleHelper.Cadence.WEEKLY to "Weekly",
            CronScheduleHelper.Cadence.CUSTOM to "Custom"
        )) {
            cadenceRow.addView(chip(label, edSpec.cadence == cad) {
                edSpec = edSpec.copy(cadence = cad)
                renderCurrentScreen()
            }, lp(right = 6))
        }
        schedCard.addView(cadenceRow, lp(bottom = 12))

        when (edSpec.cadence) {
            CronScheduleHelper.Cadence.HOURLY -> {
                schedCard.addView(tv("Minute offset", 12.5f, colorSub), lp(bottom = 6))
                val minRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                for (m in listOf(0, 15, 30, 45)) {
                    minRow.addView(chip(":%02d".format(m), edSpec.minute == m) {
                        edSpec = edSpec.copy(minute = m)
                        renderCurrentScreen()
                    }, lp(right = 8))
                }
                schedCard.addView(minRow, lp(bottom = 10))
            }
            CronScheduleHelper.Cadence.DAILY -> {
                schedCard.addView(buildTimePickerSection(), lp(w = ViewGroup.LayoutParams.MATCH_PARENT, bottom = 10))
            }
            CronScheduleHelper.Cadence.WEEKLY -> {
                val quickDays = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                quickDays.addView(chip("Weekdays", edSpec.weekdays == setOf(1, 2, 3, 4, 5)) {
                    edSpec = edSpec.copy(weekdays = setOf(1, 2, 3, 4, 5)); renderCurrentScreen()
                }, lp(right = 8))
                quickDays.addView(chip("Weekends", edSpec.weekdays == setOf(0, 6)) {
                    edSpec = edSpec.copy(weekdays = setOf(0, 6)); renderCurrentScreen()
                })
                schedCard.addView(quickDays, lp(bottom = 10))

                val daysRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                for ((dayNum, label) in listOf(1 to "M", 2 to "T", 3 to "W", 4 to "T", 5 to "F", 6 to "S", 0 to "S")) {
                    val sel = dayNum in edSpec.weekdays
                    val circle = tv(label, 13f, if (sel) Color.WHITE else colorText, medium = true).apply {
                        gravity = Gravity.CENTER
                        background = roundedBg(if (sel) colorBlue else Color.WHITE, 18)
                        onTapOnly {
                            val next = edSpec.weekdays.toMutableSet()
                            if (dayNum in next && next.size > 1) next.remove(dayNum) else next.add(dayNum)
                            edSpec = edSpec.copy(weekdays = next)
                            renderCurrentScreen()
                        }
                    }
                    daysRow.addView(circle, lp(w = dp(36), h = dp(36), right = 6))
                }
                schedCard.addView(daysRow, lp(bottom = 12))
                schedCard.addView(buildTimePickerSection(), lp(w = ViewGroup.LayoutParams.MATCH_PARENT, bottom = 10))
            }
            CronScheduleHelper.Cadence.CUSTOM -> {
                val cronInput = styledInput("5-field cron (e.g. */30 * * * *)", edSpec.customCron, singleLine = true) {
                    edSpec = edSpec.copy(customCron = it)
                    refreshSaveBtn()
                }
                schedCard.addView(cronInput, lp(w = ViewGroup.LayoutParams.MATCH_PARENT, bottom = 10))
            }
        }

        val preview = tv("Runs ${CronScheduleHelper.describeEn(edSpec)}", 12.5f, colorBlue, medium = true).apply {
            background = roundedBg(colorBlueSoft, 12)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        schedCard.addView(preview, lp(w = ViewGroup.LayoutParams.MATCH_PARENT))
        body.addView(schedCard, lp(w = ViewGroup.LayoutParams.MATCH_PARENT, bottom = 18))

        // Card 4: Instructions
        body.addView(sectionLabel("Instructions"), lp(bottom = 8))
        val promptCard = groupCard()
        val promptInput = styledInput(
            "What should the agent do on each run? Include data sources and desired output format.",
            edPrompt,
            singleLine = false
        ) {
            edPrompt = it
            refreshSaveBtn()
        }.apply {
            minLines = 5
            gravity = Gravity.TOP or Gravity.START
        }
        promptCard.addView(promptInput, lp(w = ViewGroup.LayoutParams.MATCH_PARENT))
        body.addView(promptCard, lp(w = ViewGroup.LayoutParams.MATCH_PARENT, bottom = 16))
    }

    private fun buildTimePickerSection(): View {
        val wrap = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val timeBtn = tv("Time  ${CronScheduleHelper.formatTime(edSpec.hour, edSpec.minute)}", 14f, colorText, medium = true).apply {
            background = roundedBg(Color.WHITE, 14, colorBorder, 1)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            onTapOnly {
                TimePickerDialog(context, { _, h, m ->
                    edSpec = edSpec.copy(hour = h, minute = m)
                    renderCurrentScreen()
                }, edSpec.hour, edSpec.minute, true).show()
            }
        }
        row.addView(timeBtn, lp(right = 8))
        for ((h, m) in listOf(9 to 0, 10 to 0, 18 to 0, 22 to 0)) {
            val label = CronScheduleHelper.formatTime(h, m)
            row.addView(chip(label, edSpec.hour == h && edSpec.minute == m) {
                edSpec = edSpec.copy(hour = h, minute = m)
                renderCurrentScreen()
            }, lp(right = 6))
        }
        wrap.addView(row)
        return wrap
    }

    private fun submitEditor() {
        if (!canSubmitEditor()) return
        val cron = CronScheduleHelper.buildCron(edSpec)
        if (edEngine == "remote") {
            val id = editingItem?.id ?: ("remote_" + System.currentTimeMillis().toString(16))
            val item = AutomationItem(
                id = id,
                engine = "remote",
                displayName = edName.trim(),
                description = edDesc.trim().ifBlank { CronScheduleHelper.describeCronEn(cron, edSpec.timezone) },
                cron = cron,
                timezone = edSpec.timezone,
                model = edModel,
                reuseConversation = edReuse,
                prompt = edPrompt.trim(),
                enabled = editingItem?.enabled ?: true,
                status = "enabled"
            )
            val idx = remoteItems.indexOfFirst { it.id == id }
            if (idx >= 0) remoteItems[idx] = item else remoteItems.add(0, item)
            saveCachedRemoteItems()
            onSubmit?.invoke(item.displayName, item.prompt)
            showNotice(if (editingItem == null) "Cloud automation created" else "Cloud automation updated")
            editingItem = null
            currentScreen = Screen.LIST
            renderCurrentScreen()
            return
        }
        edSubmitting = true
        val payload = JSONObject().apply {
            editingItem?.let { put("id", it.id) }
            put("displayName", edName.trim())
            put("description", edDesc.trim())
            put("cron", cron)
            put("timezone", edSpec.timezone)
            put("model", edModel)
            put("reuseConversation", edReuse)
            put("prompt", edPrompt.trim())
            put("workspaceUri", edWorkspace.trim())
            put("enabled", editingItem?.enabled ?: false)
        }
        val onDone: (String?) -> Unit = { raw ->
            edSubmitting = false
            val ok = runCatching { JSONObject(raw.orEmpty()).optBoolean("ok", false) }.getOrDefault(false)
            if (ok) {
                showNotice(if (editingItem == null) "Automation created (paused by default)" else "Changes saved")
                editingItem = null
                currentScreen = Screen.LIST
                refreshFromPcBridge()
            } else {
                showNotice("Save failed · check PC Bridge connection")
                renderCurrentScreen()
            }
        }
        if (editingItem == null) {
            BridgeClient.createAutomation(context, payload, onDone)
        } else {
            BridgeClient.updateAutomation(context, payload, onDone)
        }
    }

    // ==================== SCREEN 3: DETAIL & LOGS ====================

    private fun openDetail(item: AutomationItem) {
        detailItem = item
        detailLogsText = ""
        detailLogsLoading = item.engine == "pc"
        currentScreen = Screen.DETAIL
        renderCurrentScreen()
        if (item.engine == "pc") loadDetailLogs(item.id)
    }

    private fun loadDetailLogs(id: String) {
        detailLogsLoading = true
        renderCurrentScreen()
        BridgeClient.requestAutomationLogs(context, id) { raw ->
            detailLogsLoading = false
            val obj = runCatching { JSONObject(raw.orEmpty()) }.getOrNull()
            detailLogsText = obj?.optString("logs", "").orEmpty().ifBlank { "No run logs yet" }
            if (currentScreen == Screen.DETAIL && detailItem?.id == id) renderCurrentScreen()
        }
    }

    private fun buildDetailScreen() {
        val item = detailItem ?: run { currentScreen = Screen.LIST; buildListScreen(); return }
        val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        addView(root, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), topContentInsetPx + dp(10), dp(16), dp(10))
        }
        val backBtn = tv("←", 20f, colorText, medium = true).apply {
            gravity = Gravity.CENTER
            background = roundedBg(colorCard, 18)
            onTapOnly { back() }
        }
        topBar.addView(backBtn, lp(w = dp(36), h = dp(36), right = 12))
        topBar.addView(tv(item.displayName, 17.5f, colorText, bold = true, maxLines = 1), lp(w = 0, weight = 1f))
        if (!item.readOnly) {
            topBar.addView(tv("Edit", 14f, colorBlue, medium = true).apply {
                background = roundedBg(colorBlueSoft, 16)
                setPadding(dp(14), dp(7), dp(14), dp(7))
                onTapOnly { openEditor(item) }
            })
        }
        root.addView(topBar, lp(w = ViewGroup.LayoutParams.MATCH_PARENT))

        val scroll = ScrollView(context).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = true
        }
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), bottomContentInsetPx + dp(120))
        }
        scroll.addView(body, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(scroll, lp(w = ViewGroup.LayoutParams.MATCH_PARENT, h = 0, weight = 1f))

        val infoCard = groupCard()
        val statusRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        statusRow.addView(tv(if (item.enabled) "Active" else "Paused", 15f, if (item.enabled) colorGreen else colorSub, bold = true), lp(w = 0, weight = 1f, right = 14))
        statusRow.addView(Switch(context).apply {
            isChecked = item.enabled
            isEnabled = !item.readOnly
            scaleX = 1.5f
            scaleY = 1.5f
            setOnCheckedChangeListener { _, checked -> toggleItem(item, checked) }
        }, lp(right = 10))
        infoCard.addView(statusRow, lp(w = ViewGroup.LayoutParams.MATCH_PARENT, bottom = 8))
        infoCard.addView(tv("Schedule: ${CronScheduleHelper.describeCronEn(item.cron, item.timezone)}", 13.5f, colorSub), lp(bottom = 4))
        infoCard.addView(tv("Model: ${item.model} · ${if (item.reuseConversation) "Reuse thread" else "New thread each run"}", 13.5f, colorSub), lp(bottom = 10))
        if (item.prompt.isNotBlank()) {
            infoCard.addView(tv(item.prompt, 13.5f, colorText).apply {
                background = roundedBg(Color.WHITE, 12)
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }, lp(w = ViewGroup.LayoutParams.MATCH_PARENT, bottom = 12))
        }
        val runNow = tv("▶ Run Now", 14.5f, Color.WHITE, medium = true).apply {
            gravity = Gravity.CENTER
            background = roundedBg(colorBlue, 18)
            setPadding(dp(16), dp(11), dp(16), dp(11))
            onTapOnly { runItemNow(item) }
        }
        infoCard.addView(runNow, lp(w = ViewGroup.LayoutParams.MATCH_PARENT))
        body.addView(infoCard, lp(w = ViewGroup.LayoutParams.MATCH_PARENT, bottom = 16))

        val logsHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        logsHeader.addView(sectionLabel("Run Logs"), lp(w = 0, weight = 1f))
        if (item.engine == "pc") {
            logsHeader.addView(tv("Refresh", 13f, colorBlue, medium = true).apply {
                onTapOnly { loadDetailLogs(item.id) }
            })
        }
        body.addView(logsHeader, lp(w = ViewGroup.LayoutParams.MATCH_PARENT, bottom = 8))

        val logsCard = groupCard()
        logsCard.addView(
            tv(if (detailLogsLoading) "Loading logs…" else detailLogsText.ifBlank { "No run logs yet" }, 12.5f, colorSub),
            lp(w = ViewGroup.LayoutParams.MATCH_PARENT)
        )
        body.addView(logsCard, lp(w = ViewGroup.LayoutParams.MATCH_PARENT, bottom = 18))

        if (!item.readOnly) {
            val delBtn = tv("Delete Automation", 14.5f, colorRed, medium = true).apply {
                gravity = Gravity.CENTER
                background = roundedBg(colorRedSoft, 18)
                setPadding(dp(16), dp(12), dp(16), dp(12))
                onTapOnly { confirmDeleteItem(item) }
            }
            body.addView(delBtn, lp(w = ViewGroup.LayoutParams.MATCH_PARENT))
        }
    }

    // ==================== ACTIONS & HELPERS ====================

    private fun confirmDeleteItem(item: AutomationItem) {
        ShellDialog.showConfirm(
            context = context,
            palette = palette,
            title = "Delete Automation",
            message = "Delete \"${item.displayName}\"? It will no longer run on schedule.",
            positiveLabel = "Delete",
            negativeLabel = "Cancel",
            isDestructive = true
        ) {
            if (item.engine == "remote") {
                remoteItems.removeAll { it.id == item.id }
                saveCachedRemoteItems()
                showNotice("Deleted \"${item.displayName}\"")
                if (detailItem?.id == item.id) {
                    detailItem = null
                    currentScreen = Screen.LIST
                }
                renderCurrentScreen()
            } else {
                BridgeClient.deleteAutomation(context, item.id) { raw ->
                    val ok = runCatching { JSONObject(raw.orEmpty()).optBoolean("ok", false) }.getOrDefault(false)
                    if (ok) {
                        showNotice("Deleted \"${item.displayName}\"")
                        if (detailItem?.id == item.id) {
                            detailItem = null
                            currentScreen = Screen.LIST
                        }
                        refreshFromPcBridge()
                    } else {
                        showNotice("Delete failed · check PC Bridge")
                    }
                }
            }
        }
    }

    private fun toggleItem(item: AutomationItem, enabled: Boolean) {
        if (item.engine == "remote") {
            val idx = remoteItems.indexOfFirst { it.id == item.id }
            if (idx >= 0) remoteItems[idx] = remoteItems[idx].copy(enabled = enabled, status = if (enabled) "enabled" else "disabled")
            if (detailItem?.id == item.id) detailItem = detailItem?.copy(enabled = enabled)
            saveCachedRemoteItems()
            showNotice(if (enabled) "Enabled \"${item.displayName}\"" else "Paused \"${item.displayName}\"")
            renderCurrentScreen()
            return
        }
        BridgeClient.toggleAutomation(context, item.id, enabled) { raw ->
            val ok = runCatching { JSONObject(raw.orEmpty()).optBoolean("ok", false) }.getOrDefault(false)
            if (ok) {
                val idx = pcItems.indexOfFirst { it.id == item.id }
                if (idx >= 0) pcItems[idx] = pcItems[idx].copy(enabled = enabled)
                if (detailItem?.id == item.id) detailItem = detailItem?.copy(enabled = enabled)
                showNotice(if (enabled) "Enabled \"${item.displayName}\"" else "Paused \"${item.displayName}\"")
                renderCurrentScreen()
            } else {
                showNotice("Update failed · check PC Bridge")
                renderCurrentScreen()
            }
        }
    }

    private fun runItemNow(item: AutomationItem) {
        if (item.engine == "remote") {
            val now = System.currentTimeMillis()
            val idx = remoteItems.indexOfFirst { it.id == item.id }
            if (idx >= 0) remoteItems[idx] = remoteItems[idx].copy(lastRunAt = now)
            if (detailItem?.id == item.id) detailItem = detailItem?.copy(lastRunAt = now)
            saveCachedRemoteItems()
            onAction?.invoke("run", item.id, null)
            showNotice("Triggered \"${item.displayName}\"")
            renderCurrentScreen()
            return
        }
        showNotice("Running \"${item.displayName}\"…")
        BridgeClient.runAutomationNow(context, item.id) { raw ->
            val obj = runCatching { JSONObject(raw.orEmpty()) }.getOrNull()
            if (obj?.optBoolean("ok", false) == true) {
                showNotice("Triggered \"${item.displayName}\"")
                if (currentScreen == Screen.DETAIL) loadDetailLogs(item.id)
                refreshFromPcBridge()
            } else {
                showNotice("Run failed · check PC Bridge")
            }
        }
    }

    private fun sectionLabel(text: String): TextView = tv(text, 13f, colorSub, medium = true)

    private fun groupCard(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = roundedBg(colorCard, 20)
        setPadding(dp(16), dp(14), dp(16), dp(14))
    }

    private fun divider(): View = View(context).apply {
        setBackgroundColor(colorBorder)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1))
    }

    private fun styledInput(
        hintText: String,
        initial: String,
        singleLine: Boolean,
        onChange: (String) -> Unit
    ): EditText = EditText(context).apply {
        background = null
        hint = hintText
        setHintTextColor(colorMuted)
        setTextColor(colorText)
        setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(15f))
        typeface = ShellFonts.regular(context)
        isSingleLine = singleLine
        inputType = if (singleLine) {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        } else {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        setText(initial)
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                onChange(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })
    }

    private fun formatShortTime(tsMs: Long): String = try {
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(tsMs))
    } catch (_: Exception) {
        ""
    }
}
