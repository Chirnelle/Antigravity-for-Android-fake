package com.antigravity.remoteapp

import android.app.AlertDialog
import android.content.Context
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

object BridgeTrustDialogs {

    fun showTrustComputerDialog(
        context: Context,
        palette: ShellPalette,
        candidate: TrustCandidate,
        onScanQr: (() -> Unit)? = null,
        onTrusted: () -> Unit
    ): AlertDialog {
        val matchedSlot = AccountRegistry.findByEmailHash(context, candidate.activeAccountHash)
        val canTrust = candidate.agRunning && candidate.signedIn && matchedSlot != null &&
            (candidate.pairCode.isNotBlank() || candidate.legacyToken.isNotBlank())
        val canScanToReTrust = !canTrust && candidate.agRunning && candidate.signedIn &&
            matchedSlot != null && onScanQr != null

        val body = bodyLayout(context)
        val reasonText = when (candidate.reason) {
            "trust_expired" -> "Temporary trust expired after 3 hours and Antigravity closed on this computer. Trust again to reconnect."
            "trust_required" -> "Verify and trust this computer before sharing PC Bridge data."
            else -> "Confirm this is your computer before connecting PC Bridge."
        }
        addLine(context, body, reasonText, 14f, palette.text, bottomDp = 10)
        addInfo(context, body, palette, "Computer", candidate.displayName())
        if (candidate.fingerprint.isNotBlank()) {
            addInfo(context, body, palette, "Fingerprint", candidate.fingerprint)
        }
        addInfo(context, body, palette, "Address", candidate.url)

        when {
            matchedSlot != null -> addLine(
                context, body,
                "Matched account: ${matchedSlot.displayName()} (${matchedSlot.email})",
                13f, 0xFF1E8E3E.toInt(), medium = true, topDp = 6, bottomDp = 4
            )
            !candidate.agRunning || !candidate.signedIn -> addLine(
                context, body,
                "Antigravity on this computer is closed or signed out. Sign in on PC first.",
                13f, 0xFFC5221F.toInt(), medium = true, topDp = 6, bottomDp = 4
            )
            else -> addLine(
                context, body,
                "Account mismatch: PC is signed into ${candidate.activeAccountHint.ifBlank { "another account" }}, not signed in on this phone. Data sharing is blocked.",
                13f, 0xFFC5221F.toInt(), medium = true, topDp = 6, bottomDp = 4
            )
        }
        addLine(
            context, body,
            "Temporary trust lasts 3 hours and requires re-trusting once Antigravity closes on PC after 3 hours.",
            12f, palette.textSecondary, topDp = 6
        )

        return ShellDialog.showCustom(
            context = context,
            palette = palette,
            title = "Trust this computer?",
            content = body,
            positiveLabel = when {
                canTrust -> "Trust"
                canScanToReTrust -> "Scan QR"
                else -> "OK"
            },
            negativeLabel = if (canTrust || canScanToReTrust) "Cancel" else null,
            neutralLabel = if (canTrust) "Temp (3h)" else null,
            onPositive = {
                when {
                    canTrust -> trustAndPair(context, candidate, TrustMode.PERMANENT, onTrusted)
                    canScanToReTrust -> onScanQr?.invoke()
                }
            },
            onNeutral = {
                if (canTrust) trustAndPair(context, candidate, TrustMode.TEMPORARY, onTrusted)
            }
        )
    }

    fun showTrustedComputerDetailsDialog(
        context: Context,
        palette: ShellPalette,
        comp: TrustedComputer,
        onScanQr: () -> Unit,
        onChanged: () -> Unit
    ): AlertDialog {
        val body = bodyLayout(context)
        val trustModeText =
            if (comp.trustMode == TrustMode.TEMPORARY) "Temporary (3h + PC close)" else "Permanent"
        val matchedAccount =
            comp.lastMatchedEmail.ifBlank { comp.lastMatchedEmailHint }.ifBlank { "Not signed in" }
        val endpoint =
            "${TrustedComputerStore.endpointTypeLabel(comp)} · ${comp.activeUrl.ifBlank { "Not connected" }}"

        addInfo(context, body, palette, "Name", comp.displayName())
        addInfo(context, body, palette, "Fingerprint", comp.fingerprint.ifBlank { "—" })
        addInfo(context, body, palette, "Trust mode", trustModeText)
        addInfo(context, body, palette, "Status", statusLabel(comp.status))
        addInfo(context, body, palette, "Matched account", matchedAccount)
        addInfo(context, body, palette, "Endpoint", endpoint)

        return ShellDialog.showCustom(
            context = context,
            palette = palette,
            title = comp.displayName(),
            content = body,
            positiveLabel = "Revoke trust",
            negativeLabel = "Close",
            neutralLabel = if (comp.status == ComputerStatus.TRUST_EXPIRED) "Re-trust" else "Reconnect",
            isDestructive = true,
            onPositive = {
                ShellDialog.showConfirm(
                    context, palette, "Revoke trust?",
                    "Disconnect ${comp.displayName()} and stop automatic reconnection until you trust it again?",
                    "Revoke", "Cancel", isDestructive = true
                ) {
                    BridgeTrustManager.revokeTrustedComputer(context, comp.pcDeviceId) { ok ->
                        Toast.makeText(
                            context,
                            if (ok) "Trust revoked" else "Could not revoke trust",
                            Toast.LENGTH_SHORT
                        ).show()
                        onChanged()
                    }
                }
            },
            onNeutral = {
                if (comp.status == ComputerStatus.TRUST_EXPIRED) {
                    onScanQr()
                } else {
                    BridgeAutoDiscovery.discoverAndPairIfNeeded(
                        context.applicationContext,
                        force = true
                    ) { onChanged() }
                }
            }
        )
    }

    private fun trustAndPair(
        context: Context,
        candidate: TrustCandidate,
        mode: TrustMode,
        onTrusted: () -> Unit
    ) {
        BridgeTrustManager.trustAndPairComputer(context, candidate, mode) { ok, err ->
            if (ok) {
                val msg = if (mode == TrustMode.TEMPORARY) "Trusted for 3 hours" else "Computer trusted"
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                onTrusted()
            } else {
                Toast.makeText(context, err.ifBlank { "Could not trust computer" }, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun bodyLayout(context: Context): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(
            context.shellDp(24), context.shellDp(4),
            context.shellDp(24), context.shellDp(4)
        )
    }

    private fun addInfo(
        context: Context,
        parent: LinearLayout,
        palette: ShellPalette,
        label: String,
        value: String
    ) {
        addLine(context, parent, "$label: $value", 13f, palette.text, bottomDp = 4)
    }

    private fun addLine(
        context: Context,
        parent: LinearLayout,
        text: String,
        sizeSp: Float,
        color: Int,
        medium: Boolean = false,
        topDp: Int = 0,
        bottomDp: Int = 0
    ) {
        val tv = TextView(context).apply {
            this.text = text
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            typeface = if (medium) ShellFonts.medium(context) else ShellFonts.regular(context)
            setLineSpacing(context.shellSp(2f), 1f)
            setPadding(0, context.shellDp(topDp), 0, context.shellDp(bottomDp))
        }
        parent.addView(tv, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
    }

    private fun statusLabel(status: ComputerStatus): String = when (status) {
        ComputerStatus.CONNECTED -> "Connected"
        ComputerStatus.PAUSED_ACCOUNT_MISMATCH -> "Paused · Account mismatch"
        ComputerStatus.PAUSED_PC_SIGNED_OUT -> "Paused · PC signed out or closed"
        ComputerStatus.TRUST_EXPIRED -> "Expired · Re-trust required"
        ComputerStatus.OFFLINE -> "Offline"
    }
}
