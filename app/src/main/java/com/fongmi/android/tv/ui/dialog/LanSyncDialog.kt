package com.fongmi.android.tv.ui.dialog

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.text.InputType
import android.text.format.DateFormat
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.fongmi.android.tv.R
import com.fongmi.android.tv.sync.lan.LanSyncCoordinator
import com.fongmi.android.tv.sync.lan.LanSyncDiscovery
import com.fongmi.android.tv.sync.lan.LanSyncManager
import com.fongmi.android.tv.sync.lan.LanSyncProtocol
import com.fongmi.android.tv.sync.lan.LanSyncSettings
import com.fongmi.android.tv.utils.ResUtil
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

/** Shared Material 3 dialog for TV and mobile LAN incremental playback history sync settings. */
object LanSyncDialog {

    @JvmStatic
    fun show(context: Context, onChanged: Runnable?): AlertDialog {
        val builder = MaterialAlertDialogBuilder(context)
        val themed = builder.context
        val saved = LanSyncSettings.get()

        val form = LinearLayout(themed).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ResUtil.dp2px(24), ResUtil.dp2px(8), ResUtil.dp2px(24), ResUtil.dp2px(8))
        }

        val enabledBox = check(themed, form, R.string.lan_sync_enable, saved.enabled)
        val p2pBox = check(themed, form, R.string.lan_sync_allow_p2p, saved.allowP2pFallback)
        val relayUrlInput = field(
            themed,
            form,
            R.string.lan_sync_relay_url,
            saved.relayUrl,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        )

        val scanButton = MaterialButton(
            themed,
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            setText(R.string.lan_sync_scan)
            isFocusable = true
        }
        form.addView(
            scanButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = ResUtil.dp2px(12)
            }
        )

        val tokenInput = field(
            themed,
            form,
            R.string.lan_sync_token,
            saved.token,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        )

        val status = TextView(themed).apply {
            text = statusSummary(context)
        }
        form.addView(
            status,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = ResUtil.dp2px(4)
                bottomMargin = ResUtil.dp2px(8)
            }
        )

        val progress = LinearProgressIndicator(themed).apply {
            isIndeterminate = true
            visibility = View.GONE
        }
        form.addView(
            progress,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        val scroll = ScrollView(themed).apply { addView(form) }
        val dialog = builder.setTitle(R.string.lan_sync_title)
            .setView(scroll)
            .setPositiveButton(R.string.lan_sync_now, null)
            .setNeutralButton(R.string.lan_sync_save, null)
            .setNegativeButton(R.string.dialog_negative, null)
            .show()

        var scanning = false
        var syncing = false
        var scanGeneration = 0L
        var scanPickerDialog: AlertDialog? = null
        var showingLiveSummary = true

        fun dismissScanPicker() {
            val picker = scanPickerDialog
            scanPickerDialog = null
            dismissDialogSafely(
                isShowing = picker?.isShowing == true,
                isDestroyed = isContextDestroyed(context)
            ) {
                picker?.dismiss()
            }
        }

        fun updateBusyUi() {
            progress.visibility = if (scanning || syncing) View.VISIBLE else View.GONE
            scanButton.isEnabled = !scanning && !syncing
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = !scanning && !syncing
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.isEnabled = !syncing
        }

        val statusListener = createLifecycleStatusListener(
            manager = LanSyncManager.get(),
            isAlive = { isContextAlive(context) }
        ) {
            onChanged?.run()
            if (showingLiveSummary && !scanning && !syncing && dialog.isShowing) {
                status.text = statusSummary(context)
            }
        }
        LanSyncManager.get().addStatusListener(statusListener)

        fun cleanupDialogHooks() {
            scanGeneration += 1L
            scanning = false
            dismissScanPicker()
            LanSyncManager.get().removeStatusListener(statusListener)
        }

        form.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit

            override fun onViewDetachedFromWindow(v: View) {
                cleanupDialogHooks()
            }
        })

        dialog.setOnDismissListener {
            cleanupDialogHooks()
        }

        fun saveForm(): LanSyncSettings.Options {
            val previous = LanSyncSettings.get()
            val options = buildOptionsForSave(
                enabled = enabledBox.isChecked,
                draftRelayUrl = text(relayUrlInput),
                draftToken = text(tokenInput),
                allowP2pFallback = p2pBox.isChecked,
                previous = previous
            )
            val previousFingerprint = previous.fingerprint()
            LanSyncSettings.save(options)
            val persisted = LanSyncSettings.get()
            if (text(relayUrlInput) != persisted.relayUrl) {
                relayUrlInput.setText(persisted.relayUrl)
                relayUrlInput.setSelection(persisted.relayUrl.length)
            }
            if (text(tokenInput) != persisted.token) {
                tokenInput.setText(persisted.token)
                tokenInput.setSelection(persisted.token.length)
            }
            if (persisted.fingerprint() != previousFingerprint) {
                LanSyncManager.get().onSettingsChanged()
            }
            onChanged?.run()
            return persisted
        }

        scanButton.setOnClickListener {
            if (scanning || syncing) return@setOnClickListener
            dismissScanPicker()
            val myScanGen = ++scanGeneration
            scanning = true
            showingLiveSummary = false
            updateBusyUi()
            status.setText(R.string.lan_sync_scanning)
            LanSyncManager.get().scanLan { nodes ->
                if (myScanGen != scanGeneration) return@scanLan
                scanning = false
                if (!dialog.isShowing || !isContextAlive(context)) return@scanLan
                updateBusyUi()
                if (syncing) return@scanLan
                if (nodes.isEmpty()) {
                    status.setText(R.string.lan_sync_scan_empty)
                    return@scanLan
                }
                showingLiveSummary = true
                status.text = statusSummary(context)
                val currentToken = text(tokenInput).trim()
                val expectedHash = if (currentToken.isNotEmpty()) {
                    LanSyncProtocol.groupHash(currentToken)
                } else {
                    ""
                }
                val labels = Array(nodes.size) { index ->
                    formatDiscoveredNodeLabel(context, nodes[index], expectedHash)
                }
                val currentRelay = try {
                    LanSyncSettings.normalizeRelayUrl(text(relayUrlInput))
                } catch (_: IllegalArgumentException) {
                    ""
                }
                val selectedIndex = findSelectedRelayIndex(nodes, currentRelay)
                dismissScanPicker()
                val pickerDialog = MaterialAlertDialogBuilder(themed)
                    .setTitle(R.string.lan_sync_scan_title)
                    .setSingleChoiceItems(labels, selectedIndex) { picker, which ->
                        val picked = nodes[which]
                        showingLiveSummary = false
                        if (picked.role.equals(LanSyncCoordinator.ROLE_RELAY, ignoreCase = true)) {
                            relayUrlInput.setText(picked.baseUrl)
                            relayUrlInput.setSelection(picked.baseUrl.length)
                            status.text = context.getString(
                                R.string.lan_sync_relay_selected,
                                displayHostPort(picked.baseUrl)
                            )
                        } else {
                            val peerName = picked.name.ifBlank { picked.nodeId }
                            status.text = context.getString(
                                R.string.lan_sync_peer_selected,
                                peerName,
                                displayHostPort(picked.baseUrl)
                            )
                        }
                        picker.dismiss()
                    }
                    .setNegativeButton(R.string.dialog_negative, null)
                    .show()
                scanPickerDialog = pickerDialog
                pickerDialog.setOnDismissListener {
                    if (scanPickerDialog === pickerDialog) {
                        scanPickerDialog = null
                    }
                }
            }
        }

        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            scanGeneration += 1L
            dismissScanPicker()
            if (scanning) {
                scanning = false
                updateBusyUi()
            }
            try {
                saveForm()
                dialog.dismiss()
            } catch (error: RuntimeException) {
                showingLiveSummary = false
                status.setText(errorTextRes(error.message))
            }
        }

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (scanning || syncing) return@setOnClickListener
            scanGeneration += 1L
            dismissScanPicker()
            val persisted = try {
                saveForm()
            } catch (error: RuntimeException) {
                showingLiveSummary = false
                status.setText(errorTextRes(error.message))
                return@setOnClickListener
            }
            if (!persisted.enabled) {
                showingLiveSummary = false
                status.setText(R.string.lan_sync_enable_first)
                return@setOnClickListener
            }
            syncing = true
            showingLiveSummary = false
            updateBusyUi()
            status.setText(R.string.lan_sync_running)
            LanSyncManager.get().syncNow { result ->
                syncing = false
                if (isContextAlive(context)) {
                    onChanged?.run()
                }
                if (!dialog.isShowing || !isContextAlive(context)) return@syncNow
                updateBusyUi()
                status.text = formatSyncResult(context, result)
            }
            onChanged?.run()
        }

        return dialog
    }

    internal fun buildOptionsForSave(
        enabled: Boolean,
        draftRelayUrl: String,
        draftToken: String,
        allowP2pFallback: Boolean,
        previous: LanSyncSettings.Options
    ): LanSyncSettings.Options {
        if (enabled) {
            return LanSyncSettings.Options(
                enabled = true,
                relayUrl = draftRelayUrl,
                token = draftToken,
                allowP2pFallback = allowP2pFallback
            )
        }
        val safeRelayUrl = try {
            LanSyncSettings.normalizeRelayUrl(draftRelayUrl)
        } catch (_: IllegalArgumentException) {
            try {
                LanSyncSettings.normalizeRelayUrl(previous.relayUrl)
            } catch (_: IllegalArgumentException) {
                ""
            }
        }
        val trimmedDraftToken = draftToken.trim()
        val safeToken = when {
            trimmedDraftToken.isEmpty() || LanSyncSettings.isValidToken(trimmedDraftToken) -> trimmedDraftToken
            previous.token.trim().let { it.isEmpty() || LanSyncSettings.isValidToken(it) } -> previous.token.trim()
            else -> ""
        }
        return LanSyncSettings.Options(
            enabled = false,
            relayUrl = safeRelayUrl,
            token = safeToken,
            allowP2pFallback = allowP2pFallback
        )
    }

    @JvmStatic
    fun statusSummary(context: Context): String = formatStatusSummary(
        context = context,
        running = LanSyncManager.get().isRunning(),
        options = LanSyncSettings.get(),
        last = LanSyncSettings.lastStatus()
    )

    internal fun formatStatusSummary(
        context: Context,
        running: Boolean,
        options: LanSyncSettings.Options,
        last: LanSyncSettings.LastStatus
    ): String = formatStatusSummary(
        running = running,
        options = options,
        last = last,
        getString = { resId, args ->
            if (args.isEmpty()) context.getString(resId) else context.getString(resId, *args)
        },
        formatTime = { timeMs -> DateFormat.format("MM-dd HH:mm", timeMs) }
    )

    internal fun formatStatusSummary(
        running: Boolean,
        options: LanSyncSettings.Options,
        last: LanSyncSettings.LastStatus,
        getString: (Int, Array<out Any>) -> String,
        formatTime: (Long) -> CharSequence
    ): String {
        if (!options.enabled) return getString(R.string.lan_sync_status_off, emptyArray())
        if (running) return getString(R.string.lan_sync_running, emptyArray())
        if (last.errorCode == LanSyncCoordinator.CODE_AUTH_MISMATCH ||
            last.errorCode == LanSyncCoordinator.CODE_UNAUTHORIZED
        ) {
            return getString(R.string.lan_sync_status_auth_mismatch, emptyArray())
        }
        if (last.timeMs > 0L) {
            val formattedTime = formatTime(last.timeMs)
            if (last.mode.equals(LanSyncCoordinator.Mode.RELAY.name, ignoreCase = true)) {
                return getString(R.string.lan_sync_status_relay_time, arrayOf(formattedTime))
            }
            if (last.mode.equals(LanSyncCoordinator.Mode.P2P.name, ignoreCase = true)) {
                return getString(R.string.lan_sync_status_p2p_time, arrayOf(formattedTime))
            }
        }
        return getString(R.string.lan_sync_status_on, emptyArray())
    }

    internal fun formatSyncResult(context: Context, result: LanSyncManager.SyncResult): String {
        if (!result.success) {
            return context.getString(errorTextRes(result.errorCode))
        }
        val modeLabel = context.getString(
            if (result.mode == LanSyncCoordinator.Mode.RELAY) {
                R.string.lan_sync_mode_relay
            } else {
                R.string.lan_sync_mode_p2p
            }
        )
        return context.getString(
            R.string.lan_sync_finished,
            modeLabel,
            result.updated,
            result.deleted,
            result.skipped,
            result.pushed
        )
    }

    internal fun formatDiscoveredNodeLabel(
        context: Context,
        node: LanSyncDiscovery.DiscoveredNode,
        expectedGroupHash: String
    ): String {
        val displayName = node.name.ifBlank { node.nodeId }
        val isRelay = node.role.equals(LanSyncCoordinator.ROLE_RELAY, ignoreCase = true)
        val roleLabel = context.getString(
            if (isRelay) R.string.lan_sync_role_relay else R.string.lan_sync_role_peer
        )
        val hostPort = displayHostPort(node.baseUrl)
        if (expectedGroupHash.isEmpty()) {
            return context.getString(R.string.lan_sync_node_item, displayName, roleLabel, hostPort)
        }
        val matched = node.groupHash.equals(expectedGroupHash, ignoreCase = true)
        val authLabel = context.getString(
            if (matched) R.string.lan_sync_node_match else R.string.lan_sync_node_mismatch
        )
        return context.getString(
            R.string.lan_sync_node_item_auth,
            displayName,
            roleLabel,
            hostPort,
            authLabel
        )
    }

    internal fun errorTextRes(code: String?): Int = when (code) {
        LanSyncCoordinator.CODE_AUTH_MISMATCH,
        LanSyncCoordinator.CODE_UNAUTHORIZED -> R.string.lan_sync_auth_error
        LanSyncCoordinator.CODE_RATE_LIMITED -> R.string.lan_sync_rate_limited
        LanSyncCoordinator.CODE_NO_REACHABLE_TARGET -> R.string.lan_sync_no_target
        LanSyncManager.CODE_SYNC_BUSY -> R.string.lan_sync_busy
        LanSyncCoordinator.CODE_TOKEN_REQUIRED -> R.string.lan_sync_token_required
        LanSyncSettings.CODE_INVALID_TOKEN -> R.string.lan_sync_invalid_token
        LanSyncManager.CODE_INVALID_RELAY_URL -> R.string.lan_sync_invalid_url
        LanSyncCoordinator.CODE_SYNC_NOT_ENABLED -> R.string.lan_sync_enable_first
        else -> R.string.lan_sync_error
    }

    internal fun displayHostPort(baseUrl: String): String =
        baseUrl.trim().trimEnd('/').removePrefix("http://").removePrefix("https://")

    internal fun createLifecycleStatusListener(
        manager: LanSyncManager,
        isAlive: () -> Boolean,
        onAlive: () -> Unit
    ): Runnable = object : Runnable {
        override fun run() {
            if (!isAlive()) {
                manager.removeStatusListener(this)
                return
            }
            onAlive()
        }
    }

    internal fun dismissDialogSafely(
        isShowing: Boolean,
        isDestroyed: Boolean,
        dismiss: () -> Unit
    ) {
        if (!isShowing || isDestroyed) return
        try {
            dismiss()
        } catch (_: IllegalArgumentException) {
        }
    }

    internal fun findSelectedRelayIndex(
        nodes: List<LanSyncDiscovery.DiscoveredNode>,
        normalizedCurrentRelay: String
    ): Int {
        if (normalizedCurrentRelay.isEmpty()) return -1
        return nodes.indexOfFirst { node ->
            if (!node.role.equals(LanSyncCoordinator.ROLE_RELAY, ignoreCase = true)) {
                false
            } else {
                val normalizedNode = try {
                    LanSyncSettings.normalizeRelayUrl(node.baseUrl)
                } catch (_: IllegalArgumentException) {
                    node.baseUrl
                }
                normalizedNode.equals(normalizedCurrentRelay, ignoreCase = true)
            }
        }
    }

    internal fun isActivityContextAlive(isFinishing: Boolean, isDestroyed: Boolean): Boolean =
        !isFinishing && !isDestroyed

    private fun isContextAlive(context: Context): Boolean {
        var current: Context? = context
        while (current is ContextWrapper) {
            if (current is Activity) {
                return isActivityContextAlive(current.isFinishing, current.isDestroyed)
            }
            current = current.baseContext
        }
        return true
    }

    private fun isContextDestroyed(context: Context): Boolean {
        var current: Context? = context
        while (current is ContextWrapper) {
            if (current is Activity) {
                return current.isDestroyed
            }
            current = current.baseContext
        }
        return false
    }

    private fun text(input: TextInputEditText): String = input.text?.toString().orEmpty()

    private fun field(
        context: Context,
        parent: LinearLayout,
        hint: Int,
        value: String,
        type: Int
    ): TextInputEditText {
        val layout = TextInputLayout(context).apply {
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            this.hint = context.getString(hint)
        }
        val input = TextInputEditText(layout.context).apply {
            isSingleLine = true
            inputType = type
            setText(value)
        }
        layout.addView(
            input,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        if ((type and InputType.TYPE_MASK_VARIATION) == InputType.TYPE_TEXT_VARIATION_PASSWORD) {
            layout.endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
        }
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = ResUtil.dp2px(8)
        }
        parent.addView(layout, params)
        return input
    }

    private fun check(
        context: Context,
        parent: LinearLayout,
        label: Int,
        checked: Boolean
    ): MaterialCheckBox {
        val box = MaterialCheckBox(context).apply {
            setText(label)
            isChecked = checked
        }
        parent.addView(box)
        return box
    }
}
