package com.sza.fastmediasorter.ui.exchange.helpers

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.view.Gravity
import android.view.LayoutInflater
import android.widget.EditText
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.clipboard.copyTextToClipboard
import com.sza.fastmediasorter.databinding.DialogExchangeEditAddressBinding
import com.sza.fastmediasorter.databinding.DialogExchangeServerDevicesBinding
import com.sza.fastmediasorter.databinding.DialogExchangeShareServerBinding
import com.sza.fastmediasorter.databinding.DialogExchangeSignInBinding
import com.sza.fastmediasorter.databinding.DialogExchangeTrustBinding
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeConnectionString
import com.sza.fastmediasorter.domain.model.ExchangeConnectionStringResult
import com.sza.fastmediasorter.domain.model.ExchangeDeviceNamePolicy
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.ui.addresource.AddResourceActivity
import com.sza.fastmediasorter.ui.common.dialog.keepActionRowWhole
import com.sza.fastmediasorter.ui.common.help.DialogHelpEntryManager
import com.sza.fastmediasorter.ui.companionimport.qr.QrCodeEncoder
import com.sza.fastmediasorter.ui.exchange.ExchangeDevicesState
import com.sza.fastmediasorter.ui.exchange.ExchangePairingCodeDisplay
import com.sza.fastmediasorter.ui.exchange.ExchangeServerStatus
import com.sza.fastmediasorter.ui.exchange.ExchangeSignInRequest
import com.sza.fastmediasorter.ui.exchange.ExchangeSignInState
import com.sza.fastmediasorter.ui.exchange.MyDevicesMessage
import com.sza.fastmediasorter.ui.exchange.MyDevicesMessageAction
import com.sza.fastmediasorter.ui.exchange.MyDevicesViewModel
import com.sza.fastmediasorter.ui.scheduledops.ScheduledOperationsActivity
import com.sza.fastmediasorter.ui.settings.SettingsActivity
import com.sza.fastmediasorter.util.showBoundTo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Every dialog of the "My devices" screen: sign-in with the certificate check of amendment D, the device list
 * with revoke and the pairing code, the address edit, removal and passing the server on. The view model owns
 * every decision; this class only shows its states and forwards what the user chose.
 */
class MyDevicesDialogManager(
    private val activity: AppCompatActivity,
    private val viewModel: MyDevicesViewModel,
    private val launchers: ExchangeIntakeLaunchers,
) {

    private var signInDialog: AlertDialog? = null
    private var signInPanel: ExchangeFailurePanel? = null
    private var intake: ExchangeSignInIntakeManager? = null
    private var lastSignInState: ExchangeSignInState? = null
    private var suppressSignInDismiss = false
    private var devicesDialog: AlertDialog? = null
    private var devicesBinding: DialogExchangeServerDevicesBinding? = null
    private var devicesAdapter: ExchangeDeviceAdapter? = null
    private var devicesPanel: ExchangeFailurePanel? = null
    private var pairingRefreshRunnable: Runnable? = null
    private var messageDialog: AlertDialog? = null
    private var progressToast: Toast? = null

    fun resolve(message: MyDevicesMessage): String = resolve(activity, message)

    // The held address, pin and login refill the form, so the same identity re-enrolls its own deviceId.
    fun showSignInAgain(entry: DeviceExchangeAccountEntry) {
        devicesDialog?.dismiss()
        showSignIn(initialDeviceName = entry.deviceName)
        viewModel.signInAgainString(entry)?.let(::applyIntakeText)
    }

    fun showMessage(message: MyDevicesMessage) {
        val text = resolve(message)
        if (message.isProgress) {
            progressToast?.cancel()
            progressToast = Toast.makeText(activity, text, Toast.LENGTH_SHORT).also { it.show() }
            return
        }
        progressToast?.cancel()
        progressToast = null
        if (!shouldShowAsDialog(message, text)) {
            toast(text)
            return
        }
        messageDialog?.dismiss()
        val builder = MaterialAlertDialogBuilder(activity)
            .setMessage(text)
            .setNegativeButton(R.string.close, null)
            .setOnDismissListener { messageDialog = null }
        message.title?.let(builder::setTitle)
        if (message.action == MyDevicesMessageAction.OPEN_WEAR_SETTINGS) {
            builder.setPositiveButton(R.string.exchange_devices_watch_open_settings) { _, _ ->
                activity.startActivity(
                    Intent(activity, SettingsActivity::class.java)
                        .putExtra(SettingsActivity.EXTRA_INITIAL_TAB, SettingsActivity.TAB_OPERATIONS)
                        .putExtra(SettingsActivity.EXTRA_EXPAND_SECTION, SettingsActivity.SECTION_WEAR)
                )
            }
        }
        messageDialog = builder.showBoundTo(activity)
    }

    fun showSignIn(
        prefill: ExchangeConnectionString? = null,
        initialDeviceName: String? = null,
        onDismiss: (() -> Unit)? = null,
    ) {
        suppressSignInDismiss = false
        viewModel.resetSignIn()
        val binding = DialogExchangeSignInBinding.inflate(LayoutInflater.from(activity))
        binding.etExchangeSignInDeviceName.setText(
            initialDeviceName?.takeIf(String::isNotBlank) ?: viewModel.defaultDeviceName(),
        )
        val panel = ExchangeFailurePanel(binding.exchangeFailurePanel, activity)
        val intakeManager = ExchangeSignInIntakeManager(activity, binding, viewModel, launchers, panel) { registers ->
            signInDialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.setText(
                if (registers) R.string.exchange_signin_register_submit else R.string.exchange_devices_signin_submit
            )
        }.also { it.bind() }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.exchange_devices_signin_title)
            .setIcon(R.drawable.ic_exchange_mark_small)
            .setView(binding.root)
            .setPositiveButton(R.string.exchange_devices_signin_submit, null)
            .setNegativeButton(R.string.cancel, null)
            .setOnDismissListener {
                signInDialog = null
                signInPanel = null
                intake?.unbind()
                intake = null
                lastSignInState = null
                if (!suppressSignInDismiss) {
                    viewModel.resetSignIn()
                    onDismiss?.invoke()
                }
            }
            .create()
            .apply { window?.setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL) }
            .showBoundTo(activity) ?: return
        dialog.keepActionRowWhole()
        DialogHelpEntryManager.attach(dialog, "dialog_exchange_sign_in")
        bindOutsideTouchGuard(
            dialog,
            listOf(
                binding.etExchangeSignInIntake,
                binding.etExchangeSignInAddress,
                binding.etExchangeSignInLogin,
                binding.etExchangeSignInSecret,
                binding.etExchangeSignInPasswordRepeat,
                binding.etExchangeSignInDeviceName,
                binding.etExchangeSignInInvitationPassword,
            ),
        )
        // Set after show(): a builder listener would dismiss the dialog before the server has answered.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { submitSignIn(binding) }
        signInDialog = dialog
        signInPanel = panel
        intake = intakeManager
        prefill?.let { intakeManager.applyText(it.encode()) }
    }

    /** A QR or an outside string arrives while no form is open: the form opens already filled. */
    fun applyIntakeText(text: String) {
        if (intake == null) showSignIn()
        intake?.applyText(text)
    }

    fun applyIntakeFile(result: ExchangeConnectionStringResult) {
        if (intake == null) showSignIn()
        intake?.applyFile(result)
    }

    fun dismissSignInQuietly() {
        suppressSignInDismiss = true
        signInDialog?.dismiss()
    }

    fun renderSignIn(state: ExchangeSignInState) {
        // A collector restarted by the lifecycle replays the same state; its trust/opt-in dialog is already up.
        if (state === lastSignInState) return
        lastSignInState = state
        val panel = signInPanel
        val busy = state is ExchangeSignInState.InProgress
        signInDialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = !busy
        when (state) {
            ExchangeSignInState.InProgress -> panel?.showProgress(
                activity.getString(
                    if (intake?.registers == true) {
                        R.string.exchange_signin_register_progress
                    } else {
                        R.string.exchange_devices_signin_progress
                    }
                )
            )
            is ExchangeSignInState.Failed -> panel?.showFailure(state.diagnosis)
            else -> panel?.hide()
        }
        when (state) {
            is ExchangeSignInState.NeedsTrust -> showTrust(state)
            is ExchangeSignInState.CertificateRefused -> showCertificateRefused(state)
            is ExchangeSignInState.Done -> {
                suppressSignInDismiss = true
                signInDialog?.dismiss()
                val done = if (state.registered) {
                    R.string.exchange_signin_register_done
                } else {
                    R.string.exchange_devices_signin_done
                }
                toast(activity.getString(done, state.endpoint.toString()))
            }
            else -> Unit
        }
    }

    private fun submitSignIn(binding: DialogExchangeSignInBinding) {
        val endpoint = viewModel.parseAddress(binding.etExchangeSignInAddress.text?.toString().orEmpty())
        val login = binding.etExchangeSignInLogin.text?.toString()?.trim().orEmpty()
        val secret = binding.etExchangeSignInSecret.text?.toString().orEmpty()
        binding.tilExchangeSignInAddress.error =
            if (endpoint == null) activity.getString(R.string.exchange_devices_signin_address_invalid) else null
        val loginValid = viewModel.isValidLogin(login)
        binding.tilExchangeSignInLogin.error =
            if (loginValid) null else activity.getString(R.string.exchange_devices_signin_login_invalid)
        binding.tilExchangeSignInSecret.error =
            if (secret.isEmpty()) activity.getString(R.string.exchange_devices_signin_secret_empty) else null
        val registration = registrationFields(binding, secret)
        if (endpoint == null || !loginValid || secret.isEmpty()) {
            rejectSignInSubmit(binding)
            return
        }
        if (registration == null) {
            rejectSignInSubmit(binding)
            return
        }
        val deviceName = ExchangeDeviceNamePolicy.sanitizeUserInput(
            binding.etExchangeSignInDeviceName.text?.toString(),
        )
        viewModel.signIn(
            ExchangeSignInRequest(
                endpoint,
                login,
                secret,
                pairingCode = !registration.registers && binding.checkExchangeSignInUseCode.isChecked,
                invitation = registration.invitation,
                invitationPassword = registration.invitationPassword,
                stringPin = intake?.pinFor(endpoint),
                deviceName = deviceName,
            ),
        )
    }

    private fun rejectSignInSubmit(binding: DialogExchangeSignInBinding) {
        signInPanel?.hide()
        viewModel.resetSignIn()
        focusFirstSignInError(binding)
    }

    private fun focusFirstSignInError(binding: DialogExchangeSignInBinding) {
        val firstInvalid = listOf(
            binding.tilExchangeSignInAddress to binding.etExchangeSignInAddress,
            binding.tilExchangeSignInLogin to binding.etExchangeSignInLogin,
            binding.tilExchangeSignInSecret to binding.etExchangeSignInSecret,
            binding.tilExchangeSignInPasswordRepeat to binding.etExchangeSignInPasswordRepeat,
            binding.tilExchangeSignInInvitationPassword to binding.etExchangeSignInInvitationPassword,
        ).firstOrNull { (layout, _) -> layout.isVisible && !layout.error.isNullOrEmpty() } ?: return
        val (fieldLayout, input) = firstInvalid
        binding.root.post {
            if (!fieldLayout.isVisible) return@post
            input.requestFocus()
            val rect = Rect(0, 0, fieldLayout.width, fieldLayout.height)
            fieldLayout.requestRectangleOnScreen(rect, true)
        }
    }

    private class Registration(val registers: Boolean, val invitation: String?, val invitationPassword: String?)

    // A forgotten password has no recovery (19 item AT), so registration asks for it twice. Null = a field error.
    private fun registrationFields(binding: DialogExchangeSignInBinding, secret: String): Registration? {
        val intakeManager = intake?.takeIf { it.registers } ?: return Registration(false, null, null)
        val repeat = binding.etExchangeSignInPasswordRepeat.text?.toString().orEmpty()
        val mismatch = repeat != secret
        binding.tilExchangeSignInPasswordRepeat.error =
            if (mismatch) activity.getString(R.string.exchange_signin_password_mismatch) else null
        val shared = binding.etExchangeSignInInvitationPassword.text?.toString().orEmpty()
            .takeIf { intakeManager.usesInvitationPassword }
        val sharedMissing = shared?.isEmpty() == true
        binding.tilExchangeSignInInvitationPassword.error =
            if (sharedMissing) activity.getString(R.string.exchange_signin_invitation_password_empty) else null
        return Registration(true, intakeManager.invitation, shared).takeUnless { mismatch || sharedMissing }
    }

    private fun showTrust(state: ExchangeSignInState.NeedsTrust) {
        val binding = DialogExchangeTrustBinding.inflate(LayoutInflater.from(activity))
        binding.textExchangeTrustMessage.text = if (state.pinned != null) {
            ExchangeMessageText.twoParts(activity, ExchangeMessage.CERTIFICATE_CHANGED)
        } else {
            activity.getString(R.string.exchange_devices_cert_message)
        }
        binding.textExchangeTrustDetails.text = state.pinned?.let { pinned ->
            activity.getString(R.string.exchange_failure_certificate_fingerprints, pinned, state.presented)
        } ?: state.presented
        binding.textExchangeTrustDetails.isVisible = false
        binding.btnExchangeTrustDetails.setOnClickListener {
            binding.textExchangeTrustDetails.isVisible = !binding.textExchangeTrustDetails.isVisible
        }
        // A changed certificate is the dangerous case: its dialog opens on the safe button (S4051 owner rule).
        val theme = state.pinned?.let { R.style.ThemeOverlay_FastMediaSorter_MaterialAlertDialog_Destructive } ?: 0
        MaterialAlertDialogBuilder(activity, theme)
            .setTitle(R.string.exchange_devices_cert_title)
            .setView(binding.root)
            .setPositiveButton(R.string.exchange_devices_cert_accept) { _, _ ->
                viewModel.signIn(state.request, acceptedPin = state.presented)
            }
            .setNegativeButton(R.string.cancel) { _, _ -> viewModel.resetSignIn() }
            .setOnCancelListener { viewModel.resetSignIn() }
            .showBoundTo(activity)
            ?.let { DialogHelpEntryManager.attach(it, "dialog_exchange_trust") }
    }

    private fun showCertificateRefused(state: ExchangeSignInState.CertificateRefused) {
        val binding = DialogExchangeTrustBinding.inflate(LayoutInflater.from(activity))
        binding.textExchangeTrustMessage.text =
            ExchangeMessageText.twoParts(activity, ExchangeMessage.CERTIFICATE_NOT_NAMED)
        binding.textExchangeTrustDetails.text = activity.getString(
            R.string.exchange_failure_certificate_not_named_fingerprints,
            state.expected,
            state.presented,
        )
        binding.textExchangeTrustDetails.isVisible = false
        binding.btnExchangeTrustDetails.setOnClickListener {
            binding.textExchangeTrustDetails.isVisible = !binding.textExchangeTrustDetails.isVisible
        }
        val titleRes = ExchangeMessageText.title(ExchangeMessage.CERTIFICATE_NOT_NAMED)
            ?: R.string.exchange_failure_dialog_title
        MaterialAlertDialogBuilder(activity)
            .setTitle(titleRes)
            .setView(binding.root)
            .setNegativeButton(R.string.close) { _, _ -> viewModel.resetSignIn() }
            .setOnCancelListener { viewModel.resetSignIn() }
            .showBoundTo(activity)
            ?.let { DialogHelpEntryManager.attach(it, "dialog_exchange_trust") }
    }

    fun showDevices(entry: DeviceExchangeAccountEntry) {
        val binding = DialogExchangeServerDevicesBinding.inflate(LayoutInflater.from(activity))
        binding.rvExchangeDevices.layoutManager = LinearLayoutManager(activity)
        binding.rvExchangeDevices.adapter = ExchangeDeviceAdapter(
            context = activity,
            ownDeviceId = entry.deviceId,
            onDeviceClick = { device -> showDeviceFoldersHint(entry, device) },
            onRevoke = { device, revokeLabel ->
                confirmRevoke(revokeLabel) { viewModel.revokeDevice(entry, device) }
            },
        ).also { devicesAdapter = it }
        binding.btnExchangeDevicesPairing.setOnClickListener { viewModel.issuePairingCode(entry) }
        binding.btnExchangeDevicesSignInAgain.setOnClickListener { showSignInAgain(entry) }
        devicesDialog = MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(R.string.exchange_devices_list_title, devicesDialogTitleArg(entry)))
            .setView(binding.root)
            .setNegativeButton(R.string.close, null)
            .setOnDismissListener {
                cancelPairingRefresh()
                devicesDialog = null
                devicesBinding = null
                devicesAdapter = null
                devicesPanel = null
                viewModel.closeDevices()
            }
            .showBoundTo(activity)
        devicesDialog?.let { DialogHelpEntryManager.attach(it, "dialog_exchange_server_devices") }
        devicesBinding = binding
        devicesPanel = ExchangeFailurePanel(binding.exchangeFailurePanel, activity).also {
            it.showProgress(activity.getString(R.string.exchange_devices_list_loading))
        }
        viewModel.openDevices(entry)
    }

    fun renderDevices(state: ExchangeDevicesState) {
        val binding = devicesBinding ?: return
        val panel = devicesPanel ?: return
        binding.btnExchangeDevicesPairing.isVisible = state is ExchangeDevicesState.Loaded
        val signInActionLabel = (state as? ExchangeDevicesState.Failed)?.diagnosis?.message
            ?.let(::devicesSignInActionLabel)
        binding.btnExchangeDevicesSignInAgain.isVisible = signInActionLabel != null
        signInActionLabel?.let(binding.btnExchangeDevicesSignInAgain::setText)
        when (state) {
            ExchangeDevicesState.Closed, ExchangeDevicesState.Loading ->
                panel.showProgress(activity.getString(R.string.exchange_devices_list_loading))
            is ExchangeDevicesState.Failed -> panel.showFailure(state.diagnosis)
            is ExchangeDevicesState.Loaded -> if (state.devices.isEmpty()) {
                panel.showProgress(activity.getString(R.string.exchange_devices_list_empty))
            } else {
                panel.hide()
            }
        }
        if (state is ExchangeDevicesState.Loaded) {
            devicesAdapter?.submit(state.devices, state.notices)
        }
    }

    fun renderPairingCode(pairing: ExchangePairingCodeDisplay?) {
        val binding = devicesBinding ?: return
        cancelPairingRefresh()
        if (pairing == null) {
            binding.textExchangeDevicesPairing.text = null
            binding.textExchangeDevicesPairing.isVisible = false
        } else {
            val nowMs = System.currentTimeMillis()
            binding.textExchangeDevicesPairing.text = ExchangeTimeFormatter.formatPairingCode(
                context = activity,
                code = pairing.code,
                expiresAtMs = pairing.expiresAtMs,
                rawExpiresAt = pairing.rawExpiresAt,
                nowMs = nowMs,
            )
            binding.textExchangeDevicesPairing.isVisible = true
            schedulePairingRefresh(binding, pairing, nowMs)
        }
    }

    private fun schedulePairingRefresh(
        binding: DialogExchangeServerDevicesBinding,
        pairing: ExchangePairingCodeDisplay,
        nowMs: Long,
    ) {
        val expiresAtMs = pairing.expiresAtMs ?: return
        val delayMs = ExchangeTimeFormatter.nextPairingTickDelayMs(expiresAtMs, nowMs) ?: return
        val runnable = Runnable { renderPairingCode(pairing) }
        pairingRefreshRunnable = runnable
        binding.textExchangeDevicesPairing.postDelayed(runnable, delayMs)
    }

    private fun cancelPairingRefresh() {
        pairingRefreshRunnable?.let { devicesBinding?.textExchangeDevicesPairing?.removeCallbacks(it) }
        pairingRefreshRunnable = null
    }

    private fun showDeviceFoldersHint(entry: DeviceExchangeAccountEntry, device: SftpRendezvousDevice) {
        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle(device.deviceName)
            .setMessage(R.string.exchange_devices_device_folders_hint)
            .setPositiveButton(R.string.exchange_devices_open_from_my_devices) { _, _ ->
                devicesDialog?.dismiss()
                activity.startActivity(AddResourceActivity.createIntent(activity, openMyDevicesDirectory = true))
            }
            .setNegativeButton(R.string.close, null)
        if (entry.takesPartInSchedule && device.supportsRemoteSchedule) {
            builder.setNeutralButton(R.string.remote_schedule_open_action) { _, _ ->
                devicesDialog?.dismiss()
                activity.startActivity(
                    ScheduledOperationsActivity.createRemoteIntent(activity, entry.identity, device.deviceId),
                )
            }
        }
        builder.showBoundTo(activity)
    }

    private fun confirmRevoke(name: String, onConfirm: () -> Unit) {
        MaterialAlertDialogBuilder(activity, R.style.ThemeOverlay_FastMediaSorter_MaterialAlertDialog_Destructive)
            .setTitle(activity.getString(R.string.exchange_devices_revoke_confirm_title, name))
            .setMessage(R.string.exchange_devices_revoke_confirm_message)
            .setPositiveButton(R.string.exchange_devices_revoke) { _, _ -> onConfirm() }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(activity)
    }

    fun showEditAddress(entry: DeviceExchangeAccountEntry) {
        val binding = DialogExchangeEditAddressBinding.inflate(LayoutInflater.from(activity))
        binding.etExchangeEditAddress.setText(ExchangeServerCardAdapter.address(entry))
        viewModel.announcedEndpoint(entry)?.let { announced ->
            binding.textExchangeEditAnnounced.text =
                activity.getString(R.string.exchange_devices_edit_announced, announced.toString())
            binding.textExchangeEditAnnounced.isVisible = true
            binding.btnExchangeEditUseAnnounced.isVisible = true
            binding.btnExchangeEditUseAnnounced.setOnClickListener {
                binding.etExchangeEditAddress.setText(announced.toString())
            }
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.exchange_devices_edit_title)
            .setView(binding.root)
            .setPositiveButton(R.string.save, null)
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(activity) ?: return
        DialogHelpEntryManager.attach(dialog, "dialog_exchange_edit_address")
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val endpoint = viewModel.parseAddress(binding.etExchangeEditAddress.text?.toString().orEmpty())
            if (endpoint == null) {
                binding.tilExchangeEditAddress.error =
                    activity.getString(R.string.exchange_devices_signin_address_invalid)
            } else {
                viewModel.changeAddress(entry, endpoint)
                dialog.dismiss()
            }
        }
    }

    /**
     * DEVICE-EXCHANGE 1.13 item FK: turning the notes sync on is the person's act after the honest text, and a
     * server that cannot seal offers no notes sync at all; turning it off needs no confirmation and deletes nothing.
     */
    fun toggleSyncNotes(entry: DeviceExchangeAccountEntry) {
        when {
            entry.syncNotes -> viewModel.setSyncNotes(entry, false)
            !entry.serverSeals ->
                showMessage(MyDevicesMessage(R.string.exchange_failure_server_no_e2e, staysOnScreen = true))
            else -> MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.exchange_sync_notes_consent_title)
                .setMessage(R.string.exchange_sync_notes_consent_message)
                .setPositiveButton(R.string.exchange_sync_notes_consent_confirm) { _, _ ->
                    viewModel.setSyncNotes(entry, true)
                }
                .setNegativeButton(R.string.cancel, null)
                .showBoundTo(activity)
        }
    }

    fun confirmRemove(entry: DeviceExchangeAccountEntry) {
        MaterialAlertDialogBuilder(activity, R.style.ThemeOverlay_FastMediaSorter_MaterialAlertDialog_Destructive)
            .setTitle(
                activity.getString(R.string.exchange_devices_remove_title, ExchangeServerCardAdapter.address(entry))
            )
            .setMessage(R.string.exchange_devices_remove_message)
            .setPositiveButton(R.string.exchange_devices_menu_sign_out) { _, _ -> viewModel.remove(entry) }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(activity)
    }

    fun showShare(entry: DeviceExchangeAccountEntry) {
        val text = viewModel.connectionString(entry)
        if (text == null) {
            showMessage(MyDevicesMessage(R.string.exchange_devices_share_unavailable, staysOnScreen = true))
            return
        }
        val binding = DialogExchangeShareServerBinding.inflate(LayoutInflater.from(activity))
        binding.textExchangeShareString.text = text
        MaterialAlertDialogBuilder(
            activity,
            R.style.ThemeOverlay_FastMediaSorter_MaterialAlertDialog_NeutralAction,
        )
            .setTitle(R.string.exchange_devices_menu_share)
            .setView(binding.root)
            .setPositiveButton(R.string.exchange_devices_share_send) { _, _ -> send(text) }
            .setNeutralButton(R.string.copy) { _, _ ->
                activity.copyTextToClipboard(activity.getString(R.string.exchange_devices_qr_description), text)
            }
            .setNegativeButton(R.string.close, null)
            .showBoundTo(activity)
            ?.let { DialogHelpEntryManager.attach(it, "dialog_exchange_share_server") }
        activity.lifecycleScope.launch {
            val sizePx = activity.resources.getDimensionPixelSize(R.dimen.sftp_server_qr_size)
            val bitmap = withContext(Dispatchers.Default) { QrCodeEncoder.encode(text, sizePx) }
            binding.imageExchangeShareQr.setImageBitmap(bitmap)
        }
    }

    private fun send(text: String) {
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        activity.startActivity(Intent.createChooser(intent, activity.getString(R.string.exchange_devices_menu_share)))
    }

    private fun toast(text: String) {
        Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
    }

    companion object {
        private const val MAX_TOAST_CHARS = 55

        internal fun shouldShowAsDialog(message: MyDevicesMessage, resolvedText: String): Boolean =
            message.staysOnScreen ||
                message.action != null ||
                '\n' in resolvedText ||
                resolvedText.length > MAX_TOAST_CHARS

        internal fun hasTypedText(values: Iterable<CharSequence?>): Boolean =
            values.any { !it.isNullOrEmpty() }

        internal fun bindOutsideTouchGuard(dialog: AlertDialog, fields: List<EditText>) {
            val update = { dialog.setCanceledOnTouchOutside(!hasTypedText(fields.map { it.text })) }
            fields.forEach { field -> field.doAfterTextChanged { update() } }
            update()
        }

        internal fun devicesDialogTitleArg(entry: DeviceExchangeAccountEntry): String =
            entry.login.takeIf { it.isNotBlank() } ?: entry.host

        fun resolve(context: Context, message: MyDevicesMessage): String {
            val args = message.args.map { arg -> if (arg is MyDevicesMessage) resolve(context, arg) else arg }

            // Resources.getString takes varargs; the message carries at most two arguments, so the copy is free.
            @Suppress("SpreadOperator")
            val text = context.getString(message.text, *args.toTypedArray())
            return text
        }

        @StringRes
        internal fun devicesSignInActionLabel(message: ExchangeMessage): Int? = when {
            !ExchangeServerStatus.canReverifyOrSignInAgain(message) -> null
            message == ExchangeMessage.CERTIFICATE_CHANGED -> R.string.exchange_failure_reverify_sign_in
            else -> R.string.exchange_devices_menu_sign_in_again
        }
    }
}
