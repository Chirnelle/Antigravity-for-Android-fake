package com.antigravity.remoteapp

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView

/** Native Phone Agent settings subpage: master switch, Mode B model config, permissions, whitelist, audit log. */
class PhoneAgentSettingsView(context: Context) : ShellSubPageView(context, "Phone Agent") {

    var onRequestAddFolder: (() -> Unit)? = null
    var onConfigChanged: (() -> Unit)? = null

    private val appContext = context.applicationContext
    private val switches = ArrayList<Switch>()

    private val enabledSwitch = Switch(context)
    private val providerButton = TextView(context)
    private val baseUrlField = EditText(context)
    private val modelField = EditText(context)
    private val apiKeyField = EditText(context)
    private val allowedAppsRow = ShellRowView(context, palette, R.drawable.ic_nav_plugins, "Allowed Apps", "", showChevron = true)
    private val addFolderRow = ShellRowView(context, palette, R.drawable.ic_folder, "Add Authorized Folder (SAF)", "Grant the agent read/write access to a folder", showChevron = true)
    private val folderListContainer = LinearLayout(context)
    private val auditListContainer = LinearLayout(context)

    private fun dp(v: Int) = context.shellDp(v)

    init {
        buildMasterCard()
        buildModelCard()
        buildPermissionsCard()
        buildWhitelistCard()
        buildAuditCard()
        refreshAll()
    }

    // ---- Card 1: Master Control ---------------------------------------------

    private fun buildMasterCard() {
        val card = addCardSection("Master Control")
        card.addView(switchRow("Enable Phone Agent", "Allow the assistant to act on this device", enabledSwitch) {
            PhoneAgentConfig.setEnabled(context, it)
            refreshAll()
            onConfigChanged?.invoke()
        })
        addCardDivider(card)
        card.addView(TextView(context).apply {
            text = "Agent 严禁自行修改任何权限、白名单或 API Key"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(palette.textSecondary)
            setPadding(dp(20), dp(10), dp(20), dp(14))
        })
    }

    // ---- Card 2: Model & API (Mode B) ---------------------------------------

    private fun buildModelCard() {
        val card = addCardSection("Model & API (Mode B)")
        providerButton.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = ShellFonts.medium(context)
            setTextColor(palette.accent)
            setPadding(dp(20), dp(14), dp(20), dp(14))
            isClickable = true
            setOnClickListener {
                val next = if (PhoneAgentConfig.getProvider(context) == PhoneAgentProvider.GEMINI) PhoneAgentProvider.OPENAI else PhoneAgentProvider.GEMINI
                PhoneAgentConfig.setProvider(context, next)
                PhoneAgentConfig.setBaseUrl(context, next.defaultBaseUrl)
                PhoneAgentConfig.setModel(context, next.defaultModel)
                refreshAll()
                onConfigChanged?.invoke()
            }
        }
        card.addView(providerButton)
        addCardDivider(card)
        card.addView(inputRow("Base URL", baseUrlField, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI, "https://..."))
        addCardDivider(card)
        card.addView(inputRow("Model", modelField, InputType.TYPE_CLASS_TEXT, "e.g. gemini-2.5-flash"))
        addCardDivider(card)
        card.addView(inputRow("API Key", apiKeyField, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, "Paste API key"))
        card.addView(buttonRow(
            listOf(
                "Gemini 2.5 Flash" to {
                    PhoneAgentConfig.setProvider(context, PhoneAgentProvider.GEMINI)
                    PhoneAgentConfig.setBaseUrl(context, PhoneAgentProvider.GEMINI.defaultBaseUrl)
                    PhoneAgentConfig.setModel(context, "gemini-2.5-flash")
                    refreshAll(); onConfigChanged?.invoke()
                },
                "DeepSeek" to {
                    PhoneAgentConfig.getProvider(context).let { PhoneAgentConfig.setProvider(context, PhoneAgentProvider.OPENAI) }
                    PhoneAgentConfig.setBaseUrl(context, "https://api.deepseek.com/v1")
                    PhoneAgentConfig.setModel(context, "deepseek-chat")
                    refreshAll(); onConfigChanged?.invoke()
                },
                "GPT-4o-mini" to {
                    PhoneAgentConfig.setProvider(context, PhoneAgentProvider.OPENAI)
                    PhoneAgentConfig.setBaseUrl(context, PhoneAgentProvider.OPENAI.defaultBaseUrl)
                    PhoneAgentConfig.setModel(context, "gpt-4o-mini")
                    refreshAll(); onConfigChanged?.invoke()
                }
            )
        ))
        card.addView(buttonRow(
            listOf(
                "Save" to {
                    PhoneAgentConfig.setBaseUrl(context, baseUrlField.text.toString())
                    PhoneAgentConfig.setModel(context, modelField.text.toString())
                    val key = apiKeyField.text.toString().trim()
                    if (key.isNotEmpty()) PhoneAgentConfig.setApiKey(context, key)
                    refreshAll(); onConfigChanged?.invoke()
                },
                "Clear Key" to {
                    PhoneAgentConfig.setApiKey(context, "")
                    refreshAll(); onConfigChanged?.invoke()
                }
            )
        ))
    }

    // ---- Card 3: Capabilities & Permissions ---------------------------------

    private data class CapRow(
        val title: String,
        val summary: String,
        val getter: () -> Boolean,
        val setter: (Boolean) -> Unit
    )

    private fun buildPermissionsCard() {
        val card = addCardSection("Capabilities & Permissions")
        val rows = listOf(
            CapRow("System Actions", "Alarms, timers, notifications", { PhoneAgentConfig.allowSystemActions(context) }, { v: Boolean -> PhoneAgentConfig.setAllowSystemActions(context, v) }),
            CapRow("Launch Whitelisted Apps", "Only apps in the whitelist below", { PhoneAgentConfig.allowAppLaunch(context) }, { v: Boolean -> PhoneAgentConfig.setAllowAppLaunch(context, v) }),
            CapRow("In-App Control", "Navigate tabs inside Antigravity", { PhoneAgentConfig.allowInAppControl(context) }, { v: Boolean -> PhoneAgentConfig.setAllowInAppControl(context, v) }),
            CapRow("File Access (SAF)", "Read/write inside authorized folders", { PhoneAgentConfig.allowFileAccess(context) }, { v: Boolean -> PhoneAgentConfig.setAllowFileAccess(context, v) })
        )
        rows.forEachIndexed { index, (title, summary, getter, setter) ->
            val sw = Switch(context)
            sw.isChecked = getter()
            sw.setOnCheckedChangeListener { _, checked -> setter(checked); onConfigChanged?.invoke() }
            card.addView(switchRow(title, summary, sw) { refreshAll() })
            if (index != rows.lastIndex) addCardDivider(card)
        }
    }

    // ---- Card 4: App Whitelist & Folders ------------------------------------

    private fun buildWhitelistCard() {
        val card = addCardSection("App Whitelist & Folders")
        allowedAppsRow.setOnClickListener { pickAllowedApps() }
        addFolderRow.setOnClickListener { onRequestAddFolder?.invoke() }
        card.addView(allowedAppsRow)
        addCardDivider(card)
        card.addView(addFolderRow)
        addCardDivider(card)
        folderListContainer.orientation = LinearLayout.VERTICAL
        card.addView(folderListContainer)
    }

    // ---- Card 5: Audit Log ---------------------------------------------------

    private fun buildAuditCard() {
        val card = addCardSection("Audit Log")
        auditListContainer.orientation = LinearLayout.VERTICAL
        card.addView(auditListContainer)
        card.addView(buttonRow(listOf("Clear" to {
            PhoneAgentConfig.clearAudit(context)
            refreshAll(); onConfigChanged?.invoke()
        })))
    }

    // ---- Builders -------------------------------------------------------------

    private fun switchRow(title: String, summary: String, sw: Switch, onToggle: (Boolean) -> Unit): View {
        val row = ShellRowView(context, palette, null, title, summary, showChevron = false)
        sw.isClickable = false
        sw.isFocusable = false
        sw.setOnCheckedChangeListener { _, checked -> onToggle(checked) }
        switches.add(sw)
        row.trailingContainer.addView(sw, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL
        ))
        if (sw === enabledSwitch) {
            sw.setOnCheckedChangeListener { _, checked -> PhoneAgentConfig.setEnabled(context, checked); refreshAll(); onConfigChanged?.invoke() }
        }
        return row
    }

    private fun inputRow(label: String, field: EditText, fieldInputType: Int, hintText: String): View {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        column.addView(TextView(context).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(palette.textSecondary)
            typeface = ShellFonts.medium(context)
        })
        field.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(palette.text)
            setHintTextColor(0xFF9AA0A6.toInt())
            this.inputType = fieldInputType
            hint = hintText
            setPadding(0, dp(4), 0, 0)
        }
        column.addView(field)
        return column
    }

    private fun buttonRow(buttons: List<Pair<String, () -> Unit>>): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(20), dp(8), dp(20), dp(14))
        }
        buttons.forEach { (label, action) ->
            val btn = TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = ShellFonts.medium(context)
                setTextColor(palette.accent)
                background = shellRoundedBg(palette.accentContainer, dp(16).toFloat())
                setPadding(dp(14), dp(8), dp(14), dp(8))
                isClickable = true
                setOnClickListener { action() }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
            }
            row.addView(btn)
        }
        return row
    }

    private fun pickAllowedApps() {
        val apps = launchableApps()
        if (apps.isEmpty()) {
            AlertDialog.Builder(context).setTitle("Allowed Apps").setMessage("No launchable apps found.").setPositiveButton("OK", null).show()
            return
        }
        val labels = apps.map { it.first }.toTypedArray()
        val pkgs = apps.map { it.second }
        val current = PhoneAgentConfig.getAllowedApps(context)
        val checked = BooleanArray(pkgs.size) { pkgs[it] in current }
        AlertDialog.Builder(context)
            .setTitle("Allowed Apps")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton("Save") { _, _ ->
                val next = LinkedHashSet(current)
                pkgs.forEachIndexed { i, pkg -> if (checked[i]) next.add(pkg) else next.remove(pkg) }
                PhoneAgentConfig.setAllowedApps(context, next)
                refreshAll(); onConfigChanged?.invoke()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun launchableApps(): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        val seen = HashSet<String>()
        try {
            val pm = context.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            @Suppress("DEPRECATION")
            val resolved = pm.queryIntentActivities(intent, 0)
            for (info in resolved) {
                val pkg = info.activityInfo?.packageName ?: continue
                if (!seen.add(pkg)) continue
                out.add((info.loadLabel(pm)?.toString() ?: pkg) to pkg)
            }
        } catch (_: Exception) { }
        return out.sortedBy { it.first.lowercase() }
    }

    // ---- Refresh ---------------------------------------------------------------

    fun refreshAll() {
        val hasKey = PhoneAgentConfig.hasApiKey(context)
        enabledSwitch.isChecked = PhoneAgentConfig.isEnabled(context)
        providerButton.text = PhoneAgentConfig.getProvider(context).label
        baseUrlField.setText(PhoneAgentConfig.getBaseUrl(context))
        modelField.setText(PhoneAgentConfig.getModel(context))
        apiKeyField.setText("")
        apiKeyField.hint = if (hasKey) "Saved (encrypted)" else "Paste API key"
        val allowed = PhoneAgentConfig.getAllowedApps(context)
        allowedAppsRow.updateSummary(if (allowed.isEmpty()) "None selected" else allowed.size.toString() + " app(s) allowed")
        refreshFolders()
        refreshAudit()
    }

    private fun refreshFolders() {
        folderListContainer.removeAllViews()
        val uris = PhoneAgentConfig.getAllowedTreeUris(context)
        if (uris.isEmpty()) {
            folderListContainer.addView(TextView(context).apply {
                text = "No authorized folders yet"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTextColor(palette.textSecondary)
                setPadding(dp(20), dp(12), dp(20), dp(14))
            })
            return
        }
        uris.forEach { uri ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(20), dp(10), dp(20), dp(10))
            }
            row.addView(TextView(context).apply {
                text = uri
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(palette.text)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(TextView(context).apply {
                text = "Remove"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(0xFFB3261E.toInt())
                typeface = ShellFonts.medium(context)
                setPadding(dp(10), dp(4), dp(4), dp(4))
                isClickable = true
                setOnClickListener {
                    PhoneAgentConfig.removeAllowedTreeUri(context, uri)
                    refreshFolders(); onConfigChanged?.invoke()
                }
            })
            folderListContainer.addView(row)
        }
    }

    private fun refreshAudit() {
        auditListContainer.removeAllViews()
        val entries = PhoneAgentConfig.getAuditEntries(context).take(20)
        if (entries.isEmpty()) {
            auditListContainer.addView(TextView(context).apply {
                text = "No tool activity recorded yet"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTextColor(palette.textSecondary)
                setPadding(dp(20), dp(12), dp(20), dp(14))
            })
            return
        }
        entries.forEach { entry ->
            auditListContainer.addView(TextView(context).apply {
                text = entry.tool + " · " + entry.outcome + (if (entry.detail.isNotBlank()) " · " + entry.detail else "")
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(palette.textSecondary)
                setPadding(dp(20), dp(8), dp(20), dp(8))
            })
        }
    }

    override fun applyPalette() {
        super.applyPalette()
        val thumb = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(palette.accent, 0xFF9AA0A6.toInt()))
        val track = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(palette.accent, 0x33000000))
        switches.forEach { it.thumbTintList = thumb; it.trackTintList = track }
    }
}
