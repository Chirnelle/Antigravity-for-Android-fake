package com.antigravity.remoteapp

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.view.Gravity
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Switch

/** Native Connection subpage opened from Settings; deliberately contains only the six core entries. */
class ConnectionSettingsView(context: Context) : ShellSubPageView(context, R.string.connection_title) {

    var onClearCache: (() -> Unit)? = null
    var onBridgeSettings: (() -> Unit)? = null
    var onRotatePairingQr: (() -> Unit)? = null
    var onDiagnostics: (() -> Unit)? = null
    var onPcStatus: (() -> Unit)? = null
    var onToggleLightweight: ((Boolean) -> Unit)? = null
    var onToggleTunCompat: ((Boolean) -> Unit)? = null
    var onConfigureTunPort: (() -> Unit)? = null
    var onKeepAlivePermissions: (() -> Unit)? = null
    var onTrustedComputerClick: ((TrustedComputer) -> Unit)? = null
    var onPendingCandidateClick: ((TrustCandidate) -> Unit)? = null
    var onScanNewComputer: (() -> Unit)? = null

    private val clearCacheRow = ShellRowView(context, palette, R.drawable.ic_refresh, context.getString(R.string.connection_clear_cache), context.getString(R.string.connection_clear_cache_desc))
    private val bridgeRow = ShellRowView(context, palette, R.drawable.ic_link, context.getString(R.string.connection_bridge), context.getString(R.string.connection_bridge_desc))
    private val rotateQrRow = ShellRowView(context, palette, R.drawable.ic_qr_scan, "Refresh pairing QR", "Invalidate old QR code and generate a fresh one")
    private val diagnosticsRow = ShellRowView(context, palette, R.drawable.ic_diagnostics, context.getString(R.string.connection_diagnostics), context.getString(R.string.connection_diagnostics_desc))
    private val pcStatusRow = ShellRowView(context, palette, R.drawable.ic_monitor, context.getString(R.string.connection_pc_status), context.getString(R.string.connection_pc_status_desc))
    private val lightweightRow = ShellRowView(context, palette, R.drawable.ic_nav_automation, context.getString(R.string.connection_lightweight), context.getString(R.string.connection_lightweight_off_desc), showChevron = false)
    private val tunCompatRow = ShellRowView(context, palette, R.drawable.ic_shield_check, "TUN / Fake-IP 自动兼容", "自动绕过代理 fake-ip 导致的 WebRTC 断连", showChevron = false)
    private val permissionsRow = ShellRowView(context, palette, R.drawable.ic_shield_check, context.getString(R.string.connection_keepalive_permissions), context.getString(R.string.connection_keepalive_permissions_desc))
    private val lightweightSwitch = Switch(context)
    private val tunCompatSwitch = Switch(context)
    private var suppressToggle = false
    private val trustedCard: LinearLayout = addCardSection("Trusted computers")

    init {
        lightweightSwitch.apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL)
            isClickable = false
            isFocusable = false
            setPadding(context.shellDp(6), 0, context.shellDp(6), 0)
        }
        lightweightRow.trailingContainer.addView(lightweightSwitch)
        tunCompatSwitch.apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL)
            isClickable = false
            isFocusable = false
            setPadding(context.shellDp(6), 0, context.shellDp(6), 0)
        }
        tunCompatRow.trailingContainer.addView(tunCompatSwitch)

        clearCacheRow.setOnClickListener { onClearCache?.invoke() }
        bridgeRow.setOnClickListener { onBridgeSettings?.invoke() }
        rotateQrRow.setOnClickListener { onRotatePairingQr?.invoke() }
        diagnosticsRow.setOnClickListener { onDiagnostics?.invoke() }
        pcStatusRow.setOnClickListener { onPcStatus?.invoke() }
        lightweightRow.setOnClickListener {
            val next = !lightweightSwitch.isChecked
            lightweightSwitch.isChecked = next
            if (!suppressToggle) onToggleLightweight?.invoke(next)
        }
        tunCompatRow.setOnClickListener {
            val next = !tunCompatSwitch.isChecked
            tunCompatSwitch.isChecked = next
            if (!suppressToggle) onToggleTunCompat?.invoke(next)
        }
        tunCompatRow.setOnLongClickListener { onConfigureTunPort?.invoke(); true }
        permissionsRow.setOnClickListener { onKeepAlivePermissions?.invoke() }

        val remoteCard = addCardSection("Remote bridge & status")
        remoteCard.addView(bridgeRow)
        addCardDivider(remoteCard)
        remoteCard.addView(rotateQrRow)
        addCardDivider(remoteCard)
        remoteCard.addView(pcStatusRow)
        addCardDivider(remoteCard)
        remoteCard.addView(diagnosticsRow)

        val keepAliveCard = addCardSection("Keep-alive & recovery")
        keepAliveCard.addView(lightweightRow)
        addCardDivider(keepAliveCard)
        keepAliveCard.addView(tunCompatRow)
        addCardDivider(keepAliveCard)
        keepAliveCard.addView(permissionsRow)
        addCardDivider(keepAliveCard)
        keepAliveCard.addView(clearCacheRow)
        applyPalette()
    }

    fun refreshState(lightweight: Boolean, batteryOptimizationIgnored: Boolean, notificationsAllowed: Boolean, tunCompatEnabled: Boolean = true, tunCompatSummary: String = "") {
        suppressToggle = true
        lightweightSwitch.isChecked = lightweight
        tunCompatSwitch.isChecked = tunCompatEnabled
        suppressToggle = false
        lightweightRow.updateSummary(context.getString(
            if (lightweight) R.string.connection_lightweight_on_desc else R.string.connection_lightweight_off_desc
        ))
        tunCompatRow.updateSummary(if (tunCompatEnabled) "${tunCompatSummary.ifBlank { "自动检测中" }}（长按可指定本地代理端口）" else "已关闭（长按可指定本地代理端口）")
        val batteryText = context.getString(
            if (batteryOptimizationIgnored) R.string.connection_permissions_battery_ok else R.string.connection_permissions_battery_needed
        )
        val notifyText = context.getString(
            if (notificationsAllowed) R.string.connection_permissions_notify_ok else R.string.connection_permissions_notify_needed
        )
        permissionsRow.updateSummary("$batteryText · $notifyText")
    }

    fun refreshTrustedComputers(computers: List<TrustedComputer>, pending: TrustCandidate? = null) {
        trustedCard.removeAllViews()
        if (pending != null) {
            val pendingRow = ShellRowView(
                context,
                palette,
                R.drawable.ic_monitor,
                "New computer: ${pending.displayName()}",
                "Tap to review & trust (${pending.fingerprint.ifBlank { pending.url }})"
            )
            pendingRow.setOnClickListener { onPendingCandidateClick?.invoke(pending) }
            trustedCard.addView(pendingRow)
            if (computers.isNotEmpty()) addCardDivider(trustedCard)
        }
        if (computers.isEmpty() && pending == null) {
            val emptyRow = ShellRowView(
                context,
                palette,
                R.drawable.ic_monitor,
                "No trusted computers",
                "Scan the PC pairing QR code to trust a computer"
            )
            emptyRow.setOnClickListener { onScanNewComputer?.invoke() }
            trustedCard.addView(emptyRow)
            return
        }
        computers.forEachIndexed { index, comp ->
            if (index > 0) addCardDivider(trustedCard)
            val trustBadge = if (comp.trustMode == TrustMode.TEMPORARY) "Temporary (3h + close)" else "Permanent"
            val statusText = when (comp.status) {
                ComputerStatus.CONNECTED ->
                    "Connected · ${comp.lastMatchedEmail.substringBefore('@').ifBlank { comp.lastMatchedEmailHint }} · ${TrustedComputerStore.endpointTypeLabel(comp)}"
                ComputerStatus.PAUSED_ACCOUNT_MISMATCH ->
                    "Paused · Account mismatch (${comp.lastMatchedEmailHint.ifBlank { "other account" }})"
                ComputerStatus.PAUSED_PC_SIGNED_OUT -> "Paused · PC signed out or closed"
                ComputerStatus.TRUST_EXPIRED -> "Expired · Re-trust required"
                ComputerStatus.OFFLINE -> "Offline · ${TrustedComputerStore.endpointTypeLabel(comp)}"
            }
            val row = ShellRowView(
                context,
                palette,
                R.drawable.ic_monitor,
                comp.displayName(),
                "$statusText · $trustBadge"
            )
            row.setOnClickListener { onTrustedComputerClick?.invoke(comp) }
            trustedCard.addView(row)
        }
    }

    override fun applyPalette() {
        super.applyPalette()
        val list = ArrayList<ShellRowView>()
        list.add(clearCacheRow); list.add(bridgeRow); list.add(rotateQrRow); list.add(diagnosticsRow); list.add(pcStatusRow); list.add(lightweightRow); list.add(tunCompatRow); list.add(permissionsRow)
        list.forEach { it.applyPalette(palette) }
        val states = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(palette.accent, 0xFF9AA0A6.toInt()))
        val trackStates = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(palette.accent, if (palette.dark) 0x4DFFFFFF else 0x33000000)
        )
        lightweightSwitch.thumbTintList = states
        lightweightSwitch.trackTintList = trackStates
        tunCompatSwitch.thumbTintList = states
        tunCompatSwitch.trackTintList = trackStates
        refreshTrustedComputers(TrustedComputerStore.list(context), BridgeTrustManager.lastPendingCandidate)
    }
}
