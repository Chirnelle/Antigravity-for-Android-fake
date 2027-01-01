package com.antigravity.remoteapp

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * 1:1 native Google/Gemini grouped-card Settings sub-pages matching official Antigravity v2.43.1,
 * with direct synchronization to the connected PC Antigravity instance.
 */
class SettingsDetailView(
    context: Context,
    private val section: String,
    private val callbacks: Callbacks
) : ShellSubPageView(context, section) {

    interface Callbacks {
        fun activeModelName(): String
        fun connectedUrl(): String
        fun isNotificationGranted(): Boolean
        fun onOpenNotificationSystemSettings()
        fun onOpenBatterySettings()
        fun onOpenUpgradePlans()
        fun onScanQr()
        fun onOpenTerminal()
        fun onThemeChanged(mode: String)
        fun onAppearanceChanged(fontSize: String, contrast: String, font: String)
        fun onOpenUsagePopup()
        fun onApplyPcSetting(section: String, label: String, controlType: String, value: String)
        fun onFetchUsageJson(onResult: (String?) -> Unit)
    }

    private val appContext = context.applicationContext
    private val prefs = AppPrefs.get(appContext)
    private val rows = ArrayList<ShellRowView>()
    private val switches = ArrayList<Switch>()
    private var currentCard: LinearLayout? = null

    init {
        when (section) {
            "General" -> buildGeneral()
            "Appearance" -> buildAppearance()
            "Voice" -> buildVoice()
            "Notifications" -> buildOfficialNotifications()
            "Models" -> buildModels()
            "Usage" -> buildUsage()
            "Permissions" -> buildPermissions()
            "Browser" -> buildBrowser()
            "Environments" -> buildEnvironments()
            "Give Feedback" -> buildFeedback()
            else -> buildProjectOrUnlinked(section)
        }
        applyPalette()
    }

    private fun startSection(title: String) {
        currentCard = addCardSection(title)
    }

    private fun appendRow(row: ShellRowView) {
        val card = currentCard ?: addCardSection(null).also { currentCard = it }
        if (card.childCount > 0) addCardDivider(card)
        rows.add(row)
        card.addView(row)
    }

    // ---- Preferences: General (Fig. 3) -----------------------------------------
    private fun buildGeneral() {
        startSection("Interface Layout")
        val layoutCard = currentCard
        if (layoutCard != null) {
            val container = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(context.shellDp(14), context.shellDp(14), context.shellDp(14), context.shellDp(14))
            }
            val selectedKey = "pref_pc_interface_layout"
            var active = prefs.getString(selectedKey, "Software Engineering") ?: "Software Engineering"
            lateinit var kwCard: LinearLayout
            lateinit var seCard: LinearLayout

            fun styleOptionCard(card: LinearLayout, isSelected: Boolean) {
                card.background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = context.shellDp(16).toFloat()
                    setColor(if (isSelected) 0xFFEEF5FF.toInt() else Color.WHITE)
                    setStroke(
                        context.shellDp(if (isSelected) 2 else 1),
                        if (isSelected) 0xFF2F75C3.toInt() else 0xFFE6EAF0.toInt()
                    )
                }
            }

            fun makeOptionCard(title: String, desc: String, topGapDp: Int): LinearLayout {
                return LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(context.shellDp(16), context.shellDp(14), context.shellDp(16), context.shellDp(14))
                    isClickable = true
                    isFocusable = true
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = context.shellDp(topGapDp) }
                    addView(context.shellText(title, palette.text, 16f, bold = true))
                    addView(context.shellText(desc, palette.textSecondary, 13f, bold = false).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = context.shellDp(4) }
                    })
                }
            }

            kwCard = makeOptionCard(
                "Knowledge Work",
                "Simplified interface for research, writing, and everyday tasks.",
                0
            )
            seCard = makeOptionCard(
                "Software Engineering",
                "Full interface for coding, developer tools, and managing agents.",
                10
            )
            styleOptionCard(kwCard, active == "Knowledge Work")
            styleOptionCard(seCard, active != "Knowledge Work")

            kwCard.setOnClickListener {
                active = "Knowledge Work"
                prefs.edit().putString(selectedKey, active).apply()
                styleOptionCard(kwCard, true)
                styleOptionCard(seCard, false)
                callbacks.onApplyPcSetting("General", "Interface Layout", "button", active)
            }
            seCard.setOnClickListener {
                active = "Software Engineering"
                prefs.edit().putString(selectedKey, active).apply()
                styleOptionCard(kwCard, false)
                styleOptionCard(seCard, true)
                callbacks.onApplyPcSetting("General", "Interface Layout", "button", active)
            }
            container.addView(kwCard)
            container.addView(seCard)
            layoutCard.addView(container)
        }

        startSection("Application (Connected PC)")
        addSwitchRow(
            iconRes = R.drawable.ic_schedule,
            title = "Prevent sleep",
            summary = "Prevent the computer from sleeping while the app is running.",
            prefKey = "pref_pc_prevent_sleep",
            defaultValue = false
        ) { on ->
            callbacks.onApplyPcSetting("General", "Prevent sleep", "toggle", on.toString())
        }
        addSwitchRow(
            iconRes = R.drawable.ic_monitor,
            title = "Keep in menu bar",
            summary = "Keep the app accessible from the menu bar and running in the background when all windows are closed.",
            prefKey = "pref_pc_keep_menu_bar",
            defaultValue = false
        ) { on ->
            callbacks.onApplyPcSetting("General", "Keep in menu bar", "toggle", on.toString())
        }
        addSwitchRow(
            iconRes = R.drawable.ic_refresh,
            title = "Automatic check for updates",
            summary = "Automatically prompt you to restart the app when a new update is available.",
            prefKey = "pref_pc_auto_updates",
            defaultValue = false
        ) { on ->
            callbacks.onApplyPcSetting("General", "Automatic check for updates", "toggle", on.toString())
        }

        startSection("Version")
        addInfoRow(R.drawable.ic_settings, "App version", "2.43.1 (Android Shell ${appVersionLabel()})")
    }

    // ---- Preferences: Appearance (Figs. 4, 5, 6) -------------------------------
    private fun buildAppearance() {
        startSection("Chat")
        addPickerRow(
            iconRes = R.drawable.ic_nav_chat,
            title = "Conversation steps",
            prefKey = "pref_pc_conv_steps",
            defaultValue = "Verbose",
            options = arrayOf("Default", "Verbose")
        ) { picked ->
            callbacks.onApplyPcSetting("Appearance", "Conversation steps", "segment", picked)
        }

        fun pushAppearanceToApp() {
            val fs = prefs.getString("pref_pc_font_size", "14px") ?: "14px"
            val ct = prefs.getString("pref_pc_contrast", "Default") ?: "Default"
            val fn = prefs.getString("pref_pc_font", "Google Sans") ?: "Google Sans"
            callbacks.onAppearanceChanged(fs, ct, fn)
        }

        startSection("Appearance")
        addPickerRow(
            iconRes = R.drawable.ic_settings_browser,
            title = "Language",
            prefKey = "pref_pc_language",
            defaultValue = "English",
            options = arrayOf("English", "简体中文", "日本語")
        ) { picked ->
            callbacks.onApplyPcSetting("Appearance", "Language", "dropdown", picked)
        }
        addPickerRow(
            iconRes = R.drawable.ic_palette,
            title = "Theme",
            prefKey = "pref_pc_theme",
            defaultValue = "System",
            options = arrayOf("System", "Light", "Dark")
        ) { picked ->
            callbacks.onThemeChanged(picked)
            callbacks.onApplyPcSetting("Appearance", "Theme", "segment", picked)
        }
        addPickerRow(
            iconRes = R.drawable.ic_palette,
            title = "Contrast",
            prefKey = "pref_pc_contrast",
            defaultValue = "Default",
            options = arrayOf("Default", "Strong")
        ) { picked ->
            pushAppearanceToApp()
            callbacks.onApplyPcSetting("Appearance", "Contrast", "segment", picked)
        }
        addPickerRow(
            iconRes = R.drawable.ic_settings,
            title = "Font",
            prefKey = "pref_pc_font",
            defaultValue = "Google Sans",
            options = arrayOf("Google Sans", "Inter", "System")
        ) { picked ->
            pushAppearanceToApp()
            callbacks.onApplyPcSetting("Appearance", "Font", "dropdown", picked)
        }
        addPickerRow(
            iconRes = R.drawable.ic_settings,
            title = "Font size",
            prefKey = "pref_pc_font_size",
            defaultValue = "14px",
            options = arrayOf("12px", "13px", "14px", "15px", "16px", "18px")
        ) { picked ->
            pushAppearanceToApp()
            callbacks.onApplyPcSetting("Appearance", "Font size", "dropdown", picked)
        }
        addSwitchRow(
            iconRes = R.drawable.ic_settings_models,
            title = "Seasonal touches",
            summary = "Small holiday details through Jan 1",
            prefKey = "pref_pc_seasonal",
            defaultValue = true
        ) { on ->
            callbacks.onApplyPcSetting("Appearance", "Seasonal touches", "toggle", on.toString())
        }

        startSection("Light & Dark Theme")
        addInfoRow(R.drawable.ic_palette, "Light Theme", "Default Light · #FFFFFF / #0A0A0C / #2F75C3")
        addInfoRow(R.drawable.ic_palette, "Dark Theme", "Default Dark · #070708 / #FFFFFF / #2F71E3")

        // Collapsible Advanced Settings (Fig. 6)
        startSection("Advanced Settings")
        val advContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val toggleRow = ShellRowView(
            context, palette, null, "Advanced Settings",
            summary = "Chat Layout, Side Panel & Accessibility", showChevron = true
        )
        toggleRow.setOnClickListener {
            val expand = advContainer.visibility != View.VISIBLE
            advContainer.visibility = if (expand) View.VISIBLE else View.GONE
            toggleRow.updateSummary(if (expand) "Tap to collapse" else "Chat Layout, Side Panel & Accessibility")
        }
        appendRow(toggleRow)
        val savedCard = currentCard
        currentCard = advContainer
        addPickerRow(
            iconRes = R.drawable.ic_nav_chat,
            title = "Conversation width",
            prefKey = "pref_pc_conv_width",
            defaultValue = "Default",
            options = arrayOf("Narrow", "Default", "Wide", "Fill")
        ) { picked ->
            callbacks.onApplyPcSetting("Appearance", "Conversation width", "segment", picked)
        }
        addSwitchRow(
            iconRes = R.drawable.ic_settings_usage,
            title = "Context and quota indicator",
            summary = "Show how full the context window is next to the send button.",
            prefKey = "pref_pc_ctx_indicator",
            defaultValue = false
        ) { on ->
            callbacks.onApplyPcSetting("Appearance", "Context and quota indicator", "toggle", on.toString())
        }
        addSwitchRow(
            iconRes = R.drawable.ic_nav_chat,
            title = "Floating chat input",
            summary = "Show a floating input bar at the bottom when the side panel is maximized.",
            prefKey = "pref_pc_floating_input",
            defaultValue = true
        ) { on ->
            callbacks.onApplyPcSetting("Appearance", "Floating chat input", "toggle", on.toString())
        }
        addSwitchRow(
            iconRes = R.drawable.ic_settings,
            title = "Custom context menus",
            summary = "Replace the default browser right-click menu with quick actions.",
            prefKey = "pref_pc_custom_ctx_menu",
            defaultValue = true
        ) { on ->
            callbacks.onApplyPcSetting("Appearance", "Custom context menus", "toggle", on.toString())
        }
        addSwitchRow(
            iconRes = R.drawable.ic_settings,
            title = "Screen reader mode",
            summary = "Optimize the interface and terminal output for screen readers.",
            prefKey = "pref_pc_screen_reader",
            defaultValue = false
        ) { on ->
            callbacks.onApplyPcSetting("Appearance", "Screen reader mode", "toggle", on.toString())
        }
        currentCard = savedCard
        savedCard?.addView(advContainer)
    }

    // ---- Preferences: Voice (Fig. 7) -------------------------------------------
    private fun buildVoice() {
        startSection("Voice mode (Connected PC)")
        addPickerRow(
            iconRes = R.drawable.ic_mic,
            title = "Microphone",
            prefKey = "pref_pc_microphone",
            defaultValue = "System default",
            options = arrayOf("System default")
        ) { picked ->
            callbacks.onApplyPcSetting("Voice", "Microphone", "dropdown", picked)
        }

        startSection("Android Voice Input")
        addPickerRow(
            iconRes = R.drawable.ic_mic,
            title = "Recognition language",
            prefKey = "pref_voice_lang",
            defaultValue = "Auto-detect",
            options = arrayOf("Auto-detect", "English (US)", "Chinese (Mandarin)", "Japanese")
        )
        addSwitchRow(
            iconRes = R.drawable.ic_nav_chat,
            title = "Auto-send after dictation",
            summary = "Automatically send transcribed text when you stop speaking",
            prefKey = "pref_voice_autosend",
            defaultValue = false
        )
    }

    // ---- Preferences: Notifications (Fig. 8 + merged App Notifications) --------
    private fun buildOfficialNotifications() {
        startSection("General (Connected PC)")
        addSwitchRow(
            iconRes = R.drawable.ic_notifications,
            title = "Enable notifications for agent",
            summary = "Show system notifications when your action is needed or the agent finishes.",
            prefKey = "pref_pc_notif_agent",
            defaultValue = false
        ) { on ->
            callbacks.onApplyPcSetting("Notifications", "Enable notifications for agent", "toggle", on.toString())
        }

        startSection("Sound (Connected PC)")
        addSwitchRow(
            iconRes = R.drawable.ic_notifications,
            title = "Enable sounds for agent",
            summary = "Play a sound when your action is needed or the agent finishes.",
            prefKey = "pref_pc_sound_agent",
            defaultValue = true
        ) { on ->
            callbacks.onApplyPcSetting("Notifications", "Enable sounds for agent", "toggle", on.toString())
        }
        addVolumeSliderRow("Volume", "Set the volume of agent sounds.", "pref_pc_sound_volume", 100)

        startSection("Android Device & Quiet Hours")
        addActionRow(
            iconRes = R.drawable.ic_notifications,
            title = context.getString(R.string.notifications_permission),
            summary = if (callbacks.isNotificationGranted()) "Allowed — tap to manage channels" else context.getString(R.string.notifications_permission_denied)
        ) {
            callbacks.onOpenNotificationSystemSettings()
        }
        addSwitchRow(
            iconRes = R.drawable.ic_schedule,
            title = context.getString(R.string.notifications_quiet_hours),
            summary = context.getString(R.string.notifications_quiet_hint),
            prefKey = "quiet_hours_enabled",
            defaultValue = false
        )
        fun fmtHm(totalMin: Int): String = String.format(java.util.Locale.US, "%02d:%02d", (totalMin / 60) % 24, totalMin % 60)
        val startMin = prefs.getInt("quiet_start_min", 23 * 60)
        val endMin = prefs.getInt("quiet_end_min", 7 * 60)
        val startRow = ShellRowView(context, palette, null, context.getString(R.string.notifications_start_time), summary = fmtHm(startMin), showChevron = true)
        startRow.setOnClickListener {
            val cur = prefs.getInt("quiet_start_min", 23 * 60)
            android.app.TimePickerDialog(context, { _, h, m ->
                val v = h * 60 + m
                prefs.edit().putInt("quiet_start_min", v).apply()
                startRow.updateSummary(fmtHm(v))
            }, cur / 60, cur % 60, true).show()
        }
        appendRow(startRow)
        val endRow = ShellRowView(context, palette, null, context.getString(R.string.notifications_end_time), summary = fmtHm(endMin), showChevron = true)
        endRow.setOnClickListener {
            val cur = prefs.getInt("quiet_end_min", 7 * 60)
            android.app.TimePickerDialog(context, { _, h, m ->
                val v = h * 60 + m
                prefs.edit().putInt("quiet_end_min", v).apply()
                endRow.updateSummary(fmtHm(v))
            }, cur / 60, cur % 60, true).show()
        }
        appendRow(endRow)

        startSection("Test Sounds")
        addActionRow(
            iconRes = R.drawable.ic_notifications,
            title = "Test choice / approval sound",
            summary = "Plays the attention chime when Antigravity needs your input"
        ) {
            if (!AlertNotificationManager.hasOfficialSound(appContext, "choice")) {
                Toast.makeText(appContext, "未内置官方原版铃声，请先提供 Antigravity 原版音频文件", Toast.LENGTH_LONG).show()
            }
            if (!AlertNotificationManager.sendTestAlert(appContext, "choice")) {
                callbacks.onOpenNotificationSystemSettings()
            }
        }
        addActionRow(
            iconRes = R.drawable.ic_notifications,
            title = "Test task complete sound",
            summary = "Plays the completion chime when Antigravity finishes work"
        ) {
            if (!AlertNotificationManager.hasOfficialSound(appContext, "done")) {
                Toast.makeText(appContext, "未内置官方原版铃声，请先提供 Antigravity 原版音频文件", Toast.LENGTH_LONG).show()
            }
            if (!AlertNotificationManager.sendTestAlert(appContext, "done")) {
                callbacks.onOpenNotificationSystemSettings()
            }
        }
    }

    // ---- Agent: Models (Fig. 9) ------------------------------------------------
    private fun buildModels() {
        startSection("Orchestrator Settings (Connected PC)")
        addPickerRow(
            iconRes = R.drawable.ic_settings_models,
            title = "Orchestrator Model",
            prefKey = "pref_pc_orchestrator_model",
            defaultValue = "Gemini Neon High",
            options = arrayOf("Gemini Neon High", "Gemini Neon Medium", "Gemini Neon Low", "Gemini Carbon High", "Gemini Hydrogen High")
        ) { picked ->
            callbacks.onApplyPcSetting("Models", "Orchestrator Model", "dropdown", picked)
        }
        addPickerRow(
            iconRes = R.drawable.ic_settings_models,
            title = "Executor Model",
            prefKey = "pref_pc_executor_model",
            defaultValue = "Gemini Hydrogen Medium",
            options = arrayOf("Gemini Hydrogen Medium", "Gemini Hydrogen Low", "Gemini Flash", "Gemini Neon Low", "Gemini Neon Medium")
        ) { picked ->
            callbacks.onApplyPcSetting("Models", "Executor Model", "dropdown", picked)
        }

        startSection("Active Conversation")
        val model = callbacks.activeModelName().ifBlank { "Auto (synced from PC)" }
        addInfoRow(R.drawable.ic_settings_models, "Current model", model)
    }

    // ---- Agent: Usage (Fig. 10) ------------------------------------------------
    private fun buildUsage() {
        startSection("Plan")
        addActionRow(
            iconRes = R.drawable.ic_upgrade,
            title = "Your plan: Google AI Pro",
            summary = "Tap to upgrade to Google AI Ultra for higher rate limits"
        ) {
            callbacks.onOpenUpgradePlans()
        }

        startSection("Model Credits")
        addSwitchRow(
            iconRes = R.drawable.ic_settings_usage,
            title = "Enable AI credit overages",
            summary = "Use AI credits once out of model quota. Model quota is always used first.",
            prefKey = "pref_pc_credit_overages",
            defaultValue = false
        ) { on ->
            callbacks.onApplyPcSetting("Usage", "Enable AI credit overages", "toggle", on.toString())
        }

        startSection("Gemini Models")
        val gemWeekly = ShellRowView(context, palette, null, "Weekly Limit Remaining", summary = "Loading live quota from PC…", showChevron = false)
        val gemFiveHr = ShellRowView(context, palette, null, "Five Hour Limit Remaining", summary = "Loading live quota from PC…", showChevron = false)
        appendRow(gemWeekly)
        appendRow(gemFiveHr)

        startSection("Claude and GPT models")
        val tpWeekly = ShellRowView(context, palette, null, "Weekly Limit Remaining", summary = "Loading live quota from PC…", showChevron = false)
        val tpFiveHr = ShellRowView(context, palette, null, "Five Hour Limit Remaining", summary = "Loading live quota from PC…", showChevron = false)
        appendRow(tpWeekly)
        appendRow(tpFiveHr)

        fun refreshLiveUsage() {
            gemWeekly.updateSummary("Refreshing from PC…")
            callbacks.onFetchUsageJson { json ->
                post {
                    val parsed = NativeModelMenu.parseUsage(json)
                    if (parsed == null) {
                        gemWeekly.updateSummary("Unable to reach PC quota — tap below to view in web")
                        gemFiveHr.updateSummary("Check PC Bridge connection")
                        tpWeekly.updateSummary("—")
                        tpFiveHr.updateSummary("—")
                    } else {
                        val g = parsed.groups.firstOrNull { it.displayName.contains("gemini", true) } ?: parsed.groups.firstOrNull()
                        val tp = parsed.groups.firstOrNull { !it.displayName.contains("gemini", true) }
                        fun fmt(b: NativeUsageBucket?): String {
                            if (b == null) return "—"
                            val pct = kotlin.math.round(b.remainingPercent).toInt().coerceIn(0, 100)
                            val remMs = (b.resetAt - System.currentTimeMillis()).coerceAtLeast(0L)
                            val resetStr = if (b.resetAt > 0L && remMs > 0L) {
                                val hrs = remMs / 3_600_000L
                                val mins = (remMs % 3_600_000L) / 60_000L
                                if (hrs >= 24L) " · refreshes in ${hrs / 24L}d ${hrs % 24L}h"
                                else if (hrs > 0L) " · refreshes in ${hrs}h ${mins}m"
                                else " · refreshes in ${mins}m"
                            } else ""
                            return "$pct%$resetStr"
                        }
                        gemWeekly.updateSummary(fmt(g?.buckets?.firstOrNull { it.window.contains("week", true) } ?: g?.buckets?.getOrNull(0)))
                        gemFiveHr.updateSummary(fmt(g?.buckets?.firstOrNull { it.window.contains("5", true) || it.window.contains("hour", true) } ?: g?.buckets?.getOrNull(1)))
                        tpWeekly.updateSummary(fmt(tp?.buckets?.firstOrNull { it.window.contains("week", true) } ?: tp?.buckets?.getOrNull(0)))
                        tpFiveHr.updateSummary(fmt(tp?.buckets?.firstOrNull { it.window.contains("5", true) || it.window.contains("hour", true) } ?: tp?.buckets?.getOrNull(1)))
                    }
                }
            }
        }
        refreshLiveUsage()

        startSection("Actions")
        addActionRow(
            iconRes = R.drawable.ic_refresh,
            title = "Refresh live quota",
            summary = "Query latest model quota from connected PC"
        ) {
            refreshLiveUsage()
        }
    }

    // ---- Agent: Permissions (Fig. 11) ------------------------------------------
    private fun buildPermissions() {
        startSection("Permissions (Connected PC)")
        addPickerRow(
            iconRes = R.drawable.ic_monitor,
            title = "This computer",
            prefKey = "pref_pc_perm_local",
            defaultValue = "Turbo",
            options = arrayOf("Turbo", "Auto", "Ask")
        ) { picked ->
            callbacks.onApplyPcSetting("Permissions", "This computer", "dropdown", picked)
        }
        addPickerRow(
            iconRes = R.drawable.ic_cloud,
            title = "Remote",
            prefKey = "pref_pc_perm_remote",
            defaultValue = "Turbo",
            options = arrayOf("Turbo", "Auto", "Ask")
        ) { picked ->
            callbacks.onApplyPcSetting("Permissions", "Remote", "dropdown", picked)
        }

        startSection("Android App Permissions")
        addActionRow(
            iconRes = R.drawable.ic_notifications,
            title = "Notifications",
            summary = if (callbacks.isNotificationGranted()) "Allowed — tap to manage system channels" else "Disabled — tap to enable in system settings"
        ) {
            callbacks.onOpenNotificationSystemSettings()
        }
        addActionRow(
            iconRes = R.drawable.ic_schedule,
            title = "Background battery access",
            summary = "Keep remote connection & agent alerts alive while screen is off"
        ) {
            callbacks.onOpenBatterySettings()
        }
    }

    // ---- Agent: Browser (Fig. 12) ----------------------------------------------
    private fun buildBrowser() {
        startSection("Browser Subagent (Connected PC)")
        addPickerRow(
            iconRes = R.drawable.ic_settings_browser,
            title = "Browser JavaScript execution policy",
            prefKey = "pref_pc_browser_js_policy",
            defaultValue = "Always Proceed",
            options = arrayOf("Always Proceed", "Ask", "Disabled")
        ) { picked ->
            callbacks.onApplyPcSetting("Browser", "Browser JavaScript execution policy", "dropdown", picked)
        }
        addInfoRow(
            R.drawable.ic_settings_browser,
            "Browser actuation rules",
            "Allowed and denied URLs for /browser (synced from PC)"
        )
    }

    // ---- System: Environments --------------------------------------------------
    private fun buildEnvironments() {
        startSection("Connected Workstation")
        val url = callbacks.connectedUrl().ifBlank { KeepAliveService.START_URL }
        addInfoRow(R.drawable.ic_nav_terminal, "Remote endpoint", url)
        startSection("Quick Actions")
        addActionRow(
            iconRes = R.drawable.ic_qr_scan,
            title = "Scan PC QR code",
            summary = "Pair or switch to a desktop Antigravity Remote Control session"
        ) {
            callbacks.onScanQr()
        }
        addActionRow(
            iconRes = R.drawable.ic_nav_terminal,
            title = "Open remote terminal",
            summary = "Launch interactive terminal session on your paired PC"
        ) {
            callbacks.onOpenTerminal()
        }
    }

    // ---- Projects (Figs. 13-15) & Not in Project: Conversations ----------------
    private fun buildProjectOrUnlinked(name: String) {
        val isUnlinked = name.equals("Conversations", ignoreCase = true)
        if (!isUnlinked) {
            startSection("Folders")
            addInfoRow(R.drawable.ic_folder, "$name/", "Connected workspace folder on PC")
        }

        startSection("Plugins & Customizations")
        addInfoRow(
            R.drawable.ic_settings_usage,
            "Token budget",
            "Rules, Skills & MCP Tools budgets are managed on connected PC"
        )
        addInfoRow(
            R.drawable.ic_nav_plugins_outline,
            "Skills, Rules & Plugins",
            if (isUnlinked) "Global skills, rules & plugins active for unlinked conversations"
            else "Workspace & global skills, rules & plugins active for $name"
        )
    }

    private fun buildFeedback() {
        startSection("Send Feedback")
        addActionRow(
            iconRes = R.drawable.ic_feedback,
            title = "Write feedback note",
            summary = "Share a bug report or feature request"
        ) {
            ShellDialog.showInput(
                context = context,
                palette = palette,
                title = "Give Feedback",
                hint = "Describe what happened or what you'd like improved...",
                minLines = 3,
                positiveLabel = "Submit"
            ) {
                Toast.makeText(context, "Thank you for your feedback!", Toast.LENGTH_SHORT).show()
            }
        }
        addActionRow(
            iconRes = R.drawable.ic_diagnostics,
            title = "Copy diagnostic info",
            summary = "Copy app version and connection endpoint to clipboard"
        ) {
            val diag = "Antigravity Android ${appVersionLabel()}\nEndpoint: ${callbacks.connectedUrl()}"
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("Antigravity Diagnostics", diag))
            Toast.makeText(context, "Diagnostic info copied", Toast.LENGTH_SHORT).show()
        }
    }

    private fun appVersionLabel(): String {
        return try {
            val info = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
            "v${info.versionName ?: "1.3.0"}"
        } catch (_: Exception) {
            "v1.3.0"
        }
    }

    private fun addInfoRow(iconRes: Int, title: String, value: String) {
        val row = ShellRowView(context, palette, null, title, summary = value, showChevron = false)
        row.isClickable = false
        row.isFocusable = false
        appendRow(row)
    }

    private fun addActionRow(iconRes: Int, title: String, summary: String, onClick: () -> Unit) {
        val row = ShellRowView(context, palette, null, title, summary = summary, showChevron = true)
        row.setOnClickListener { onClick() }
        appendRow(row)
    }

    private fun addPickerRow(
        iconRes: Int,
        title: String,
        prefKey: String,
        defaultValue: String,
        options: Array<String>,
        onSelected: ((String) -> Unit)? = null
    ) {
        val current = prefs.getString(prefKey, defaultValue) ?: defaultValue
        val row = ShellRowView(context, palette, null, title, summary = current, showChevron = true)
        row.setOnClickListener {
            val active = prefs.getString(prefKey, defaultValue) ?: defaultValue
            val checked = options.indexOf(active).coerceAtLeast(0)
            ShellDialog.showSingleChoice(
                context = context,
                palette = palette,
                title = title,
                options = options,
                selectedIndex = checked
            ) { which ->
                val picked = options[which]
                prefs.edit().putString(prefKey, picked).apply()
                row.updateSummary(picked)
                onSelected?.invoke(picked)
            }
        }
        appendRow(row)
    }

    private fun addSwitchRow(
        iconRes: Int,
        title: String,
        summary: String,
        prefKey: String,
        defaultValue: Boolean,
        onChanged: ((Boolean) -> Unit)? = null
    ) {
        val row = ShellRowView(context, palette, null, title, summary = summary, showChevron = false)
        val sw = Switch(context).apply {
            isChecked = prefs.getBoolean(prefKey, defaultValue)
            isClickable = false
            isFocusable = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_VERTICAL
            )
        }
        switches.add(sw)
        row.trailingContainer.addView(sw)
        row.setOnClickListener {
            val next = !sw.isChecked
            sw.isChecked = next
            prefs.edit().putBoolean(prefKey, next).apply()
            onChanged?.invoke(next)
        }
        appendRow(row)
    }

    private fun addVolumeSliderRow(title: String, summary: String, prefKey: String, defaultValue: Int) {
        val card = currentCard ?: addCardSection(null).also { currentCard = it }
        if (card.childCount > 0) addCardDivider(card)
        val saved = prefs.getInt(prefKey, defaultValue).coerceIn(0, 100)
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.shellDp(18), context.shellDp(12), context.shellDp(18), context.shellDp(14))
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val labelCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        labelCol.addView(context.shellText(title, palette.text, 15.5f, bold = false))
        labelCol.addView(context.shellText(summary, palette.textSecondary, 12.5f, bold = false))
        val pctLabel = context.shellText("$saved%", palette.text, 14f, bold = true)
        header.addView(labelCol)
        header.addView(pctLabel)
        val seekBar = SeekBar(context).apply {
            max = 100
            progress = saved
            progressTintList = ColorStateList.valueOf(palette.accent)
            thumbTintList = ColorStateList.valueOf(palette.accent)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = context.shellDp(8) }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    pctLabel.text = "$progress%"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    val v = sb?.progress ?: saved
                    prefs.edit().putInt(prefKey, v).apply()
                }
            })
        }
        container.addView(header)
        container.addView(seekBar)
        card.addView(container)
    }

    override fun applyPalette() {
        super.applyPalette()
        rows.forEach { it.applyPalette(palette) }
        val thumb = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(palette.accent, 0xFF9AA0A6.toInt()))
        val track = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(palette.accent, if (palette.dark) 0x4DFFFFFF else 0x33000000))
        switches.forEach {
            it.thumbTintList = thumb
            it.trackTintList = track
        }
    }
}
