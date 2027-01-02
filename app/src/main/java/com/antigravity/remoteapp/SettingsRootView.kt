package com.antigravity.remoteapp

import android.content.Context
import android.widget.LinearLayout

/**
 * 100% native Google/Gemini grouped-card Settings root page:
 * Darker soft backdrop (`palette.background`), small gray category headers above each
 * rounded white card (`Preferences`, `Agent`, `System`, `App`), leading icons,
 * right chevrons, and subtle dividers between items inside the same card.
 */
class SettingsRootView(context: Context) : ShellSubPageView(context, R.string.profile_settings) {

    var onOpenOfficialSection: ((String) -> Unit)? = null
    var onOpenConnection: (() -> Unit)? = null
    var onOpenNotifications: (() -> Unit)? = null
    var onOpenDataStorage: (() -> Unit)? = null
    var onOpenPhoneAgent: (() -> Unit)? = null

    private val rows = ArrayList<ShellRowView>()
    private val projectsCard: LinearLayout
    private val projectRows = ArrayList<ShellRowView>()

    init {
        val prefCard = addCardSection("Preferences")
        addCardItem(prefCard, R.drawable.ic_settings, "General") { onOpenOfficialSection?.invoke("General") }
        addCardDivider(prefCard)
        addCardItem(prefCard, R.drawable.ic_palette, "Appearance") { onOpenOfficialSection?.invoke("Appearance") }
        addCardDivider(prefCard)
        addCardItem(prefCard, R.drawable.ic_mic, "Voice") { onOpenOfficialSection?.invoke("Voice") }
        addCardDivider(prefCard)
        addCardItem(prefCard, R.drawable.ic_notifications, "Notifications") { onOpenOfficialSection?.invoke("Notifications") }

        val agentCard = addCardSection("Agent")
        addCardItem(agentCard, R.drawable.ic_settings_models, "Models") { onOpenOfficialSection?.invoke("Models") }
        addCardDivider(agentCard)
        addCardItem(agentCard, R.drawable.ic_settings_usage, "Usage") { onOpenOfficialSection?.invoke("Usage") }
        addCardDivider(agentCard)
        addCardItem(agentCard, R.drawable.ic_shield_check, "Permissions") { onOpenOfficialSection?.invoke("Permissions") }
        addCardDivider(agentCard)
        addCardItem(agentCard, R.drawable.ic_settings_browser, "Browser") { onOpenOfficialSection?.invoke("Browser") }

        val systemCard = addCardSection("System")
        addCardItem(systemCard, R.drawable.ic_nav_terminal, "Environments") { onOpenOfficialSection?.invoke("Environments") }
        addCardDivider(systemCard)
        addCardItem(systemCard, R.drawable.ic_feedback, "Give Feedback") { onOpenOfficialSection?.invoke("Give Feedback") }

        projectsCard = addCardSection("Projects")
        setProjects(emptyList())

        val unlinkedCard = addCardSection("Not in Project")
        addCardItem(unlinkedCard, R.drawable.ic_nav_chat_outline, "Conversations") { onOpenOfficialSection?.invoke("Conversations") }

        val appCard = addCardSection("App")
        addCardItem(appCard, R.drawable.ic_link, "Connection") { onOpenConnection?.invoke() }
        addCardDivider(appCard)
        addCardItem(appCard, R.drawable.ic_storage, "Data & Storage") { onOpenDataStorage?.invoke() }
        addCardDivider(appCard)
        addCardItem(appCard, R.drawable.ic_gemini_sparkle, "Phone Agent") { onOpenPhoneAgent?.invoke() }

        applyPalette()
    }

    /** Populates the Projects card with the connected PC's projects. */
    fun setProjects(projects: List<String>) {
        projectsCard.removeAllViews()
        projectRows.clear()
        val unique = projects.map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals("No Project", true) && !it.equals("Select project", true) }
            .distinct()
        if (unique.isEmpty()) {
            val emptyRow = ShellRowView(
                context, palette, R.drawable.ic_folder, "No synced projects yet",
                summary = "Open a PC new-chat or web settings to sync", showChevron = false
            )
            projectRows.add(emptyRow)
            projectsCard.addView(emptyRow)
            return
        }
        unique.forEachIndexed { idx, name ->
            if (idx > 0) addCardDivider(projectsCard)
            val row = ShellRowView(context, palette, R.drawable.ic_folder, name, summary = null, showChevron = true)
            row.setOnClickListener { onOpenOfficialSection?.invoke(name) }
            projectRows.add(row)
            projectsCard.addView(row)
        }
    }

    private fun addCardItem(card: LinearLayout, iconRes: Int, title: String, onClick: () -> Unit) {
        val row = ShellRowView(context, palette, iconRes, title, summary = null, showChevron = true)
        row.setOnClickListener { onClick() }
        rows.add(row)
        card.addView(row)
    }

    override fun applyPalette() {
        super.applyPalette()
        rows.forEach { it.applyPalette(palette) }
        projectRows.forEach { it.applyPalette(palette) }
    }
}
