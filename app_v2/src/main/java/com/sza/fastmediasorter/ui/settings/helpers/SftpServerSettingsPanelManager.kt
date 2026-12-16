package com.sza.fastmediasorter.ui.settings.helpers

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.CapabilityAvailability
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.core.util.PermissionHelper
import com.sza.fastmediasorter.databinding.FragmentSettingsGeneralBinding
import com.sza.fastmediasorter.domain.model.SftpServerAuthMode
import com.sza.fastmediasorter.domain.model.SftpServerConfig
import com.sza.fastmediasorter.domain.model.SftpServerFailure
import com.sza.fastmediasorter.domain.model.SftpServerState
import com.sza.fastmediasorter.domain.usecase.sftpserver.ManageExchangeGrantsUseCase
import com.sza.fastmediasorter.domain.usecase.sftpserver.ManageExchangeProducerUseCase
import com.sza.fastmediasorter.domain.usecase.sftpserver.ManageSftpServerUseCase
import com.sza.fastmediasorter.service.SftpServerService
import com.sza.fastmediasorter.ui.common.support.MediaExchangePortalLinks
import com.sza.fastmediasorter.ui.companionimport.qr.QrCodeEncoder
import com.sza.fastmediasorter.utils.collectOnLifecycle
import com.sza.fastmediasorter.utils.queryTreeDisplayName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Binds the "Share from phone" card on the General settings tab: the on/off toggle, the shared-folder
 * list, the port, the login mode and the running status with the credentials a client needs.
 *
 * The toggle mirrors the server's real state rather than a stored wish, so a server the system
 * stopped - at the data-sync daily limit, or with the app swiped away - reads as off here too. The
 * stored wish is what `SftpServerResumeCoordinator` acts on at the next foreground (S4225).
 */
@Suppress("TooManyFunctions")
class SftpServerSettingsPanelManager(
    private val fragment: Fragment,
    private val binding: FragmentSettingsGeneralBinding,
    private val manageSftpServer: ManageSftpServerUseCase,
    manageExchangeProducer: ManageExchangeProducerUseCase,
    manageExchangeGrants: ManageExchangeGrantsUseCase,
    private val capabilityAvailability: CapabilityAvailability,
    private val mediaCapabilities: MediaCapabilities,
    private val launchRootPicker: (Intent) -> Unit,
) {

    private val outwardAccess = ExchangeOutwardAccessDialogManager(fragment, manageExchangeGrants)

    private val context get() = fragment.requireContext()
    private var lastConfig: SftpServerConfig? = null

    // Every emission re-reads the credentials; the read of an older emission must not write its password last.
    private var credentialsJob: Job? = null

    // A re-render replaces the rows, so the name lookups of the previous render are dropped with them.
    private var rootNamesJob: Job? = null

    // The code the QR image shows now: a tap on the button of the code already shown hides it.
    private var shownCode: String? = null
    private var otherAppsExpanded: Boolean = false
    private var passwordVisible: Boolean = false
    private var lastUsername: String? = null
    private var lastPassword: String? = null

    private val exchangePanel =
        SftpExchangeSettingsPanelManager(fragment, binding, manageSftpServer, manageExchangeProducer)

    /**
     * Hides the "Share from phone" card and the "Access from anywhere" card that follows it when the
     * server cannot run here; returns whether the cards are shown.
     */
    fun bind(): Boolean {
        val available = capabilityAvailability.isSftpServerAvailable(mediaCapabilities)
        binding.cardSftpServer.isVisible = available
        binding.headerSftpServer.isVisible = available
        binding.cardSftpExchange.isVisible = available
        binding.headerSftpExchange.isVisible = available
        if (!available) return false
        bindControls()
        fragment.collectOnLifecycle(
            combine(manageSftpServer.config, manageSftpServer.state, ::Pair)
        ) { (config, state) ->
            render(config, state)
        }
        exchangePanel.bind()
        return true
    }

    /** A search result can point at a control inside the "For other apps" fold, which no section header opens. */
    fun revealForSearch(ancestorIds: List<Int>) {
        if (R.id.containerSftpServerOtherApps in ancestorIds) showOtherApps(true)
    }

    /** The system folder picker, asking for a grant that survives a restart. */
    fun buildRootPickerIntent(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
        Intent.FLAG_GRANT_READ_URI_PERMISSION or
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
    )

    fun onRootPickerResult(resultCode: Int, data: Intent?) {
        val uri = data?.data
        if (resultCode != Activity.RESULT_OK || uri == null) return
        try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        } catch (e: SecurityException) {
            // Without a persistable grant the folder would vanish from the server at the next restart.
            Timber.w(e, "SftpServerSettingsPanelManager: folder grant not persistable")
            Toast.makeText(context, R.string.settings_sftp_server_failure_no_folders, Toast.LENGTH_LONG).show()
            return
        }
        // Roots are read per login, so a running server serves the new folder without a restart.
        launchInView { manageSftpServer.addRoot(uri.toString()) }
    }

    private fun bindControls() {
        binding.rowSftpServerEnabled.setOnCheckedChangeListener(::onToggle)
        binding.btnSftpServerPortal.setOnClickListener {
            MediaExchangePortalLinks.open(fragment.requireActivity(), MediaExchangePortalLinks.Page.PHONE_SHARING)
        }
        binding.btnSftpServerAddRoot.setOnClickListener { launchRootPicker(buildRootPickerIntent()) }
        binding.etSftpServerPort.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) savePort()
            false
        }
        binding.etSftpServerPort.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) savePort() }
        binding.radioSftpServerAuth.setOnCheckedChangeListener { _, checkedId ->
            val mode = if (checkedId == R.id.radioSftpServerAuthKey) {
                SftpServerAuthMode.PUBLIC_KEY
            } else {
                SftpServerAuthMode.PASSWORD
            }
            if (mode != lastConfig?.authMode) {
                launchInView { manageSftpServer.setAuthMode(mode) }
                notifyApplyIfRunning()
            }
        }
        binding.etSftpServerAuthorizedKeys.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) saveAuthorizedKeys()
        }
        binding.btnSftpServerShowQr.setOnClickListener { toggleQr { manageSftpServer.pairingCode() } }
        binding.btnSftpServerLegacyQr.setOnClickListener { toggleQr { manageSftpServer.legacyPairingCode() } }
        binding.btnSftpServerNewPassword.setOnClickListener {
            launchInView { manageSftpServer.regeneratePassword() }
            notifyApplyIfRunning()
        }
        binding.btnSftpServerOtherAppsToggle.setOnClickListener { showOtherApps(!otherAppsExpanded) }
        binding.btnSftpServerTogglePassword.setOnClickListener {
            passwordVisible = !passwordVisible
            renderCredentialsText()
        }
    }

    /**
     * A tap flips what the card shows, so the command comes from the server's state, not from the
     * switch's own checked value: a switch drawn off while internally checked turned every tap on an
     * "Off" card into a stop (S3532).
     */
    private fun onToggle(checked: Boolean) {
        val state = manageSftpServer.state.value
        val start = !state.isActive()
        if (checked != start) {
            Timber.w("SftpServerSettingsPanelManager: switch read %s against %s; following the server", checked, state)
            binding.rowSftpServerEnabled.setCheckedSilently(start)
        }
        if (start && !PermissionHelper.hasLocalNetworkPermission(context)) {
            PermissionHelper.requestLocalNetworkPermission(fragment.requireActivity())
        }
        launchInView { manageSftpServer.setEnabled(start) }
        if (start) SftpServerService.start(context) else SftpServerService.stop(context)
    }

    private fun SftpServerState.isActive(): Boolean =
        this is SftpServerState.Running || this is SftpServerState.Starting

    private fun render(config: SftpServerConfig, state: SftpServerState) {
        lastConfig = config
        binding.rowSftpServerEnabled.setCheckedSilently(state.isActive())
        binding.textSftpServerStatus.text = statusText(config, state)
        // The switch above already says "off"; a lone status line would repeat it without a subject.
        binding.textSftpServerStatus.isVisible = state != SftpServerState.Stopped
        renderCredentials(state)
        renderQrAvailability(state)
        renderRoots(config.rootUris)
        renderAuth(config)
        if (!binding.etSftpServerPort.hasFocus()) binding.etSftpServerPort.setText(config.port.toString())
    }

    private fun statusText(config: SftpServerConfig, state: SftpServerState): String = when (state) {
        SftpServerState.Stopped -> context.getString(R.string.settings_sftp_server_status_off)
        SftpServerState.Starting -> context.getString(R.string.settings_sftp_server_status_starting)
        is SftpServerState.Running -> if (state.addresses.isNotEmpty()) {
            context.getString(R.string.settings_sftp_server_status_running_plain)
        } else {
            context.getString(R.string.settings_sftp_server_status_no_network)
        }
        is SftpServerState.Failed -> failureText(state.reason, config.port)
        is SftpServerState.Paused -> context.getString(R.string.settings_sftp_server_status_paused)
    }

    private fun failureText(reason: SftpServerFailure, port: Int): String = when (reason) {
        SftpServerFailure.UNAVAILABLE -> context.getString(R.string.settings_sftp_server_failure_unavailable)
        SftpServerFailure.NO_SHARED_FOLDERS -> context.getString(R.string.settings_sftp_server_failure_no_folders)
        SftpServerFailure.NO_CREDENTIAL -> context.getString(R.string.settings_sftp_server_failure_no_credential)
        SftpServerFailure.PORT_IN_USE -> context.getString(R.string.settings_sftp_server_failure_port, port)
        SftpServerFailure.LOCAL_NETWORK_DENIED ->
            context.getString(R.string.settings_sftp_server_failure_local_network)
        SftpServerFailure.START_FAILED -> context.getString(R.string.settings_sftp_server_failure_generic)
    }

    private fun showOtherApps(expanded: Boolean) {
        otherAppsExpanded = expanded
        binding.containerSftpServerOtherApps.isVisible = expanded
    }

    /** These two failure texts tell the person to change the port or the key, and both sit inside the fold. */
    private fun SftpServerState.namesFoldedControl(): Boolean =
        this is SftpServerState.Failed &&
            (reason == SftpServerFailure.PORT_IN_USE || reason == SftpServerFailure.NO_CREDENTIAL)

    private fun renderCredentials(state: SftpServerState) {
        val running = state is SftpServerState.Running
        if (state.namesFoldedControl()) showOtherApps(true)
        credentialsJob?.cancel()
        if (!running) {
            passwordVisible = false
            lastUsername = null
            lastPassword = null
            binding.textSftpServerAddress.isVisible = false
            binding.textSftpServerCredentials.isVisible = false
            binding.btnSftpServerTogglePassword.isVisible = false
            return
        }
        val address = state.addresses.firstOrNull()?.let { "$it:${state.port}" }
        binding.textSftpServerAddress.isVisible = address != null
        if (address != null) {
            binding.textSftpServerAddress.text = context.getString(R.string.settings_sftp_other_apps_address, address)
        }
        binding.textSftpServerCredentials.isVisible = true
        credentialsJob = launchInView {
            val credentials = manageSftpServer.clientCredentials()
            lastUsername = credentials.username
            lastPassword = credentials.password
            renderCredentialsText()
        }
    }

    private fun renderCredentialsText() {
        val username = lastUsername ?: return
        val password = lastPassword
        binding.textSftpServerCredentials.text = formatCredentials(
            username = username,
            password = password,
            revealed = passwordVisible,
            formatPassword = { user, pass ->
                context.getString(R.string.settings_sftp_server_credentials_password, user, pass)
            },
            formatKey = { user ->
                context.getString(R.string.settings_sftp_server_credentials_key, user)
            },
        )
        binding.btnSftpServerTogglePassword.isVisible = password != null
        if (password != null) {
            val labelRes = if (passwordVisible) {
                R.string.settings_sftp_server_hide_password
            } else {
                R.string.settings_sftp_server_show_password
            }
            binding.btnSftpServerTogglePassword.setText(labelRes)
        }
    }

    private fun renderQrAvailability(state: SftpServerState) {
        val running = state is SftpServerState.Running
        binding.btnSftpServerShowQr.isVisible = running
        if (!running) hideQr()
    }

    /**
     * The code is rebuilt on every show, so it always carries the current address and password. The
     * legacy button shows the same server's `FMSSFTP1` code in the same place; tapping the button of
     * the code already on screen hides it.
     */
    private fun toggleQr(codeSource: suspend () -> String?) {
        launchInView {
            val code = codeSource()
            if (code == null || (binding.imageSftpServerQr.isVisible && code == shownCode)) {
                hideQr()
                return@launchInView
            }
            val sizePx = context.resources.getDimensionPixelSize(R.dimen.sftp_server_qr_size)
            val bitmap = withContext(Dispatchers.Default) { QrCodeEncoder.encode(code, sizePx) }
            shownCode = code
            binding.imageSftpServerQr.setImageBitmap(bitmap)
            binding.imageSftpServerQr.isVisible = true
            binding.btnSftpServerShowQr.setText(R.string.settings_sftp_server_hide_qr)
        }
    }

    private fun hideQr() {
        shownCode = null
        binding.imageSftpServerQr.isVisible = false
        binding.imageSftpServerQr.setImageDrawable(null)
        binding.btnSftpServerShowQr.setText(R.string.settings_sftp_server_show_qr)
    }
    private fun renderAuth(config: SftpServerConfig) {
        val keyMode = config.authMode == SftpServerAuthMode.PUBLIC_KEY
        val checkedId = if (keyMode) R.id.radioSftpServerAuthKey else R.id.radioSftpServerAuthPassword
        if (binding.radioSftpServerAuth.checkedRadioButtonId != checkedId) {
            binding.radioSftpServerAuth.check(checkedId)
        }
        binding.tilSftpServerAuthorizedKeys.isVisible = keyMode
        binding.btnSftpServerNewPassword.isVisible = !keyMode
        if (!binding.etSftpServerAuthorizedKeys.hasFocus()) {
            binding.etSftpServerAuthorizedKeys.setText(config.authorizedKeys.joinToString("\n"))
        }
    }

    private fun renderRoots(rootUris: List<String>) {
        rootNamesJob?.cancel()
        val container = binding.containerSftpServerRoots
        container.removeAllViews()
        if (rootUris.isEmpty()) {
            container.addView(TextView(context).apply { setText(R.string.settings_sftp_server_roots_empty) })
            return
        }
        val rows = rootUris.map { treeUri -> RootRow(treeUri).also { container.addView(it.view) } }
        // A cloud provider can hold the display-name query for seconds, so the rows appear with the last
        // path segment at once and take the provider's name when it answers.
        rootNamesJob = launchInView {
            rows.forEach { it.showName(context.queryTreeDisplayName(Uri.parse(it.treeUri))) }
        }
    }

    private inner class RootRow(val treeUri: String) {
        private val label = TextView(context)
        private var shownName: String = ""

        // Contract DEVICE-EXCHANGE items BD and BE: outward access is given per folder, so it opens from the row.
        private val outwardButton = ImageButton(context).apply {
            setImageResource(R.drawable.ic_share)
            setBackgroundResource(android.R.color.transparent)
            isFocusable = true
            minimumWidth = touchTargetPx()
            minimumHeight = touchTargetPx()
            setOnClickListener { outwardAccess.show(treeUri, shownName) }
        }
        private val removeButton = ImageButton(context).apply {
            setImageResource(R.drawable.ic_remove_circle_outline)
            setBackgroundResource(android.R.color.transparent)
            isFocusable = true
            setOnClickListener { launchInView { manageSftpServer.removeRoot(treeUri) } }
        }
        val view = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(outwardButton)
            addView(removeButton)
        }

        init {
            showName(null)
        }

        fun showName(resolvedName: String?) {
            val name = resolvedName ?: Uri.parse(treeUri).lastPathSegment
            label.text = name
            shownName = name.orEmpty()
            outwardButton.contentDescription = context.getString(R.string.exchange_outward_open, name)
            removeButton.contentDescription =
                context.getString(R.string.settings_sftp_server_remove_root, name)
        }
    }

    private fun savePort() {
        val port = binding.etSftpServerPort.text?.toString()?.toIntOrNull()
        val valid = port != null && port in SftpServerConfig.MIN_PORT..SftpServerConfig.MAX_PORT
        binding.tilSftpServerPort.error =
            if (valid) null else context.getString(R.string.settings_sftp_server_port_invalid)
        if (!valid || port == lastConfig?.port) return
        launchInView { manageSftpServer.setPort(requireNotNull(port)) }
        notifyApplyIfRunning()
    }

    private fun saveAuthorizedKeys() {
        val lines = binding.etSftpServerAuthorizedKeys.text?.toString().orEmpty().lines()
        if (lines.map(String::trim).filter(String::isNotEmpty) == lastConfig?.authorizedKeys) return
        launchInView { manageSftpServer.setAuthorizedKeys(lines) }
        notifyApplyIfRunning()
    }

    /** A running server keeps the settings it started with; say so instead of restarting under a client. */
    private fun notifyApplyIfRunning() {
        if (manageSftpServer.state.value is SftpServerState.Running) {
            Toast.makeText(context, R.string.settings_sftp_server_apply_hint, Toast.LENGTH_LONG).show()
        }
    }

    private fun launchInView(block: suspend () -> Unit): Job =
        fragment.viewLifecycleOwner.lifecycleScope.launch { block() }

    private fun touchTargetPx(): Int = context.resources.getDimensionPixelSize(R.dimen.touch_target_min_height)

    companion object {
        const val MASKED_PASSWORD = "\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022"

        fun formatCredentials(
            username: String,
            password: String?,
            revealed: Boolean,
            formatPassword: (String, String) -> String,
            formatKey: (String) -> String,
        ): String = when (password) {
            null -> formatKey(username)
            else -> formatPassword(username, if (revealed) password else MASKED_PASSWORD)
        }
    }
}
