package com.sza.fastmediasorter.ui.exchange

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.view.View
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.zxing.WriterException
import com.sza.core.exchange.circle.CircleLinkCodec
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.ui.BaseActivity
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.databinding.ActivityLinkDeviceBinding
import com.sza.fastmediasorter.domain.exchange.SasJoinerProgress
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverContract
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverValidation
import com.sza.fastmediasorter.ui.companionimport.qr.CompanionQrScanActivity
import com.sza.fastmediasorter.ui.companionimport.qr.QrCodeEncoder
import com.sza.fastmediasorter.ui.main.MainActivity
import com.sza.fastmediasorter.ui.remotecontrol.helpers.RemoteDeviceWords
import com.sza.fastmediasorter.ui.remotecontrol.helpers.setContractElementId
import com.sza.fastmediasorter.ui.remotecontrol.helpers.setTitleElementId
import com.sza.fastmediasorter.util.getApplicationInfoCompat
import com.sza.fastmediasorter.util.queryIntentActivitiesCompat
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.collectOnLifecycle
import com.sza.fastmediasorter.utils.queryDisplayName
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException

/**
 * Single-act "Link a device" screen (`link-screen`, `WINDOW.md` 0.29 section 4a):
 * - QR show (`link-qr`) & scan (`FMSLINK1:`),
 * - `.fmslink` file save (`link-file-save`) & open (`link-file-open`),
 * - 6-digit SAS commit-reveal prompt (`link-sas-prompt`, `link-sas-code`, `link-confirm`),
 * - honest one-sentence P8 opt-in disclosure (`link-opt-in-note`).
 */
@AndroidEntryPoint
class LinkDeviceActivity : BaseActivity<ActivityLinkDeviceBinding>() {

    private val viewModel: LinkDeviceViewModel by viewModels()

    private var renderedQrPayload: String? = null
    private var renderedServerOptions: List<LinkServerOption> = emptyList()
    private var launchedExternally: Boolean = false
    private var wasLinkedDone: Boolean = false

    private val scanQrLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val payload = result.data?.getStringExtra(CompanionQrScanActivity.EXTRA_PAYLOAD)
            if (result.resultCode == RESULT_OK && !payload.isNullOrBlank()) {
                viewModel.onQrScanned(payload)
            }
        }

    private val openLinkFileLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                viewModel.onLinkFileOpened(contentResolver, uri)
            }
        }

    private val saveLinkFileLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument(CircleLinkCodec.MEDIA_TYPE)) { uri ->
            if (uri != null) {
                viewModel.saveInviteToFile(contentResolver, uri)
            }
        }

    private val localHandoverLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) {
                viewModel.onLocalHandoverCanceled()
                return@registerForActivityResult
            }
            val data = result.data ?: run {
                viewModel.onLocalHandoverFailed()
                return@registerForActivityResult
            }
            val extraKeys = data.extras?.keySet().orEmpty()
            val validation = CircleLocalHandoverContract.validateResponse(
                formatVersion = data.getIntExtra(CircleLocalHandoverContract.EXTRA_RESULT_FORMAT_VERSION, 0),
                linkId = data.getStringExtra(CircleLocalHandoverContract.EXTRA_LINK_ID),
                inviterDeviceId = data.getStringExtra(CircleLocalHandoverContract.EXTRA_INVITER_DEVICE_ID),
                inviterE2eKey = data.getStringExtra(CircleLocalHandoverContract.EXTRA_INVITER_E2E_KEY),
                joinBoxJson = data.getStringExtra(CircleLocalHandoverContract.EXTRA_JOIN_BOX_JSON),
                extraKeys = extraKeys,
                endpoint = data.getStringExtra(CircleLocalHandoverContract.EXTRA_ENDPOINT),
                certificateFingerprint = data.getStringExtra(
                    CircleLocalHandoverContract.EXTRA_CERTIFICATE_FINGERPRINT,
                ),
                login = data.getStringExtra(CircleLocalHandoverContract.EXTRA_LOGIN),
                pairingCode = data.getStringExtra(CircleLocalHandoverContract.EXTRA_PAIRING_CODE),
            )
            when (validation) {
                is CircleLocalHandoverValidation.ValidResponse -> {
                    val label = viewModel.uiState.value.localHandoverAppLabel
                        ?: getString(R.string.app_name)
                    viewModel.onLocalHandoverResult(validation.response, label)
                }
                is CircleLocalHandoverValidation.Invalid -> {
                    Timber.i("LinkDeviceActivity: invalid handover response reason=%s", validation.reason)
                    viewModel.onLocalHandoverFailed()
                }
                is CircleLocalHandoverValidation.ValidRequest -> viewModel.onLocalHandoverFailed()
            }
        }

    override fun getViewBinding(): ActivityLinkDeviceBinding = ActivityLinkDeviceBinding.inflate(layoutInflater)

    override fun getMouseScrollTargetView(): View = binding.scrollLinkDevice

    override fun getInitialFocusView(): View =
        binding.btnLinkConfirm.takeIf { it.isVisible }
            ?: binding.btnLinkOpenMyDevices.takeIf { it.isVisible }
            ?: binding.btnLinkLocalHandover.takeIf { it.isVisible }
            ?: binding.btnLinkScanQr

    override fun setupViews() {
        setSupportActionBar(binding.toolbar)
        binding.toolbar.wrapTitle(TITLE_MAX_LINES)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setUpNavigation(this)
        launchedExternally = extractIncomingLinkUri(intent) != null
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    handleBackNavigation()
                }
            },
        )
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)
        bindElementIds()

        binding.btnLinkScanQr.setOnClickListener {
            scanQrLauncher.launch(CompanionQrScanActivity.createIntent(this))
        }
        binding.btnLinkFileOpen.setOnClickListener {
            launchOpenFile()
        }
        binding.btnLinkFileSave.setOnClickListener {
            launchSaveFile()
        }
        binding.btnLinkShowQr.setOnClickListener {
            viewModel.generateInvite()
        }
        binding.btnLinkChangeServer.setOnClickListener {
            showServerPickerDialog()
        }
        binding.btnLinkStartSas.setOnClickListener {
            showSasPeerPicker()
        }
        binding.btnLinkLocalHandover.setOnClickListener {
            launchLocalHandover()
        }
        discoverLocalHandoverPeer()
        binding.btnLinkConfirm.setOnClickListener {
            val state = viewModel.uiState.value
            when {
                state.pendingSasApproval != null -> viewModel.confirmIncomingSas()
                state.pendingLink != null -> viewModel.confirmPendingLink()
            }
        }
        binding.btnLinkDecline.setOnClickListener {
            val state = viewModel.uiState.value
            when {
                state.pendingSasApproval != null -> viewModel.declineIncomingSas()
                state.pendingLink != null -> viewModel.cancelPendingLink()
            }
        }
        binding.btnLinkOpenMyDevices.setOnClickListener {
            openMyDevices()
        }
        binding.headerLinkAddMore.setHeaderNextFocusUpId(R.id.btnLinkOpenMyDevices)
        binding.headerLinkAddMore.setHeaderNextFocusDownId(R.id.btnLinkScanQr)
        binding.headerLinkAddMore.setOnExpandedChangeListener { expanded ->
            viewModel.setAddMoreExpanded(expanded)
        }
        if (intent.getBooleanExtra(EXTRA_JOIN_ONLY, false)) {
            viewModel.setJoinOnlyMode(true)
        }
        handleIncomingIntent(intent, force = false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (extractIncomingLinkUri(intent) != null) {
            launchedExternally = true
        }
        handleIncomingIntent(intent, force = true)
    }

    private fun handleIncomingIntent(intent: Intent?, force: Boolean) {
        val uri = extractIncomingLinkUri(intent) ?: return
        Timber.d("FMSAND-6111: incoming link intent action=%s scheme=%s", intent?.action, uri.scheme)
        viewModel.onIncomingLinkFile(contentResolver, uri, force)
    }

    override fun observeData() {
        collectOnLifecycle(viewModel.uiState) { state ->
            render(state)
        }
    }

    private fun bindElementIds() {
        binding.toolbar.setTitleElementId(LinkDeviceElementIds.SCREEN)
        binding.textLinkOptInNote.setContractElementId(LinkDeviceElementIds.OPT_IN_NOTE)
        binding.textLinkQrCaption.setContractElementId(LinkDeviceElementIds.QR)
        binding.btnLinkFileSave.setContractElementId(LinkDeviceElementIds.FILE_SAVE)
        binding.btnLinkFileOpen.setContractElementId(LinkDeviceElementIds.FILE_OPEN)
        binding.textLinkSasPrompt.setContractElementId(LinkDeviceElementIds.SAS_PROMPT)
        binding.textLinkSasCode.setContractElementId(LinkDeviceElementIds.SAS_CODE)
        binding.btnLinkConfirm.setContractElementId(LinkDeviceElementIds.CONFIRM)
    }

    private fun render(state: LinkDeviceUiState) {
        binding.progressLinkDevice.isVisible = state.isBusy
        val serverLabel = renderServerHeader(state)

        val hasPendingConfirm = state.pendingLink != null ||
            state.pendingSasApproval != null ||
            state.sasJoinerProgress is SasJoinerProgress.ShowingCode
        val showDoneCard = state.linkedDone && !hasPendingConfirm
        renderDoneSection(state, showDoneCard)
        renderErrorText(state)

        val invitePayload = state.inviteEncoded
        val canOfferAdd = state.hasCircleAccount && !state.isBehindCircle && !state.joinOnlyMode
        val showQrCard = canOfferAdd && invitePayload != null && !hasPendingConfirm &&
            (!showDoneCard || state.addMoreExpanded)
        binding.cardLinkQr.isVisible = showQrCard
        binding.textLinkQrServer.isVisible = showQrCard && serverLabel != null
        binding.textLinkQrServer.text = serverLabel
            ?.let { getString(R.string.exchange_signin_server_summary, it) }
            .orEmpty()
        binding.btnLinkFileSave.isVisible = canOfferAdd && invitePayload != null
        binding.btnLinkShowQr.isVisible = canOfferAdd && invitePayload == null
        binding.btnLinkStartSas.isVisible = state.sasPeers.isNotEmpty()
        renderLocalHandoverButton(state)

        if (showQrCard && invitePayload != renderedQrPayload) {
            renderedQrPayload = invitePayload
            renderQrBitmap(invitePayload)
        }

        renderConfirmCard(state)
    }

    private fun renderDoneSection(state: LinkDeviceUiState, showDoneCard: Boolean) {
        binding.cardLinkDone.isVisible = showDoneCard
        if (showDoneCard) {
            binding.textLinkDoneMessage.text = if (state.linkedPeerNames.isNotEmpty()) {
                getString(R.string.link_done_with_devices, state.linkedPeerNames.joinToString(", "))
            } else {
                getString(R.string.link_done_no_devices)
            }
        }
        val statusText = state.statusMessageRes
            ?.takeUnless { showDoneCard && it == R.string.link_status_done }
            ?.let(::getString)
        binding.textLinkStatus.isVisible = statusText != null
        binding.textLinkStatus.text = statusText.orEmpty()

        binding.headerLinkAddMore.isVisible = showDoneCard
        binding.headerLinkAddMore.setExpanded(state.addMoreExpanded, notify = false)
        binding.layoutLinkActions.isVisible = !showDoneCard || state.addMoreExpanded

        if (showDoneCard && !wasLinkedDone) {
            binding.btnLinkOpenMyDevices.post {
                if (!isDestroyed && binding.btnLinkOpenMyDevices.isVisible) {
                    binding.btnLinkOpenMyDevices.requestFocus()
                }
            }
        }
        wasLinkedDone = showDoneCard
    }

    private fun renderServerHeader(state: LinkDeviceUiState): String? {
        binding.textLinkServerUpdate.isVisible = state.serverNeedsUpdate
        if (state.serverNeedsUpdate) {
            binding.textLinkServerUpdate.text = if (state.serverUpdateNames.isNotEmpty()) {
                getString(R.string.my_devices_server_update_named, state.serverUpdateNames.joinToString(", "))
            } else {
                getString(R.string.my_devices_server_update)
            }
        }
        val serverLabel = state.selectedServerLabel
        binding.layoutLinkServer.isVisible = serverLabel != null
        binding.textLinkServer.text = serverLabel
            ?.let { getString(R.string.exchange_signin_server_summary, it) }
            .orEmpty()
        binding.btnLinkChangeServer.isVisible = state.availableWorkingServers.size > 1
        val showChooseServer = state.needsServerSelection &&
            state.pendingLink == null &&
            state.pendingSasApproval == null
        binding.cardLinkChooseServer.isVisible = showChooseServer
        if (showChooseServer) {
            renderServerChoices(state.availableWorkingServers)
        }
        return serverLabel
    }

    private fun renderErrorText(state: LinkDeviceUiState) {
        val errorText = when {
            state.errorMessageRes != null -> getString(state.errorMessageRes)
            state.unreachableServerNames.isNotEmpty() && state.pendingLink == null && !state.linkedDone -> getString(
                R.string.link_error_servers_unreachable,
                state.unreachableServerNames.joinToString(", "),
            )
            else -> null
        }
        binding.textLinkError.isVisible = errorText != null
        binding.textLinkError.text = errorText.orEmpty()
    }

    private fun renderLocalHandoverButton(state: LinkDeviceUiState) {
        val peerLabel = state.localHandoverAppLabel
        val showLocalHandover = state.localHandoverPackage != null &&
            peerLabel != null &&
            (state.hasUnlinkedCircleAccount || state.isBehindCircle || state.canEnrollViaLocalHandover) &&
            !state.linkedDone
        binding.btnLinkLocalHandover.isVisible = showLocalHandover
        if (showLocalHandover) {
            binding.btnLinkLocalHandover.text = getString(R.string.link_local_handover_action, peerLabel)
        }
    }

    private fun renderServerChoices(options: List<LinkServerOption>) {
        if (options == renderedServerOptions) return
        renderedServerOptions = options
        val container = binding.containerLinkServerChoices
        container.removeAllViews()
        val gap = resources.getDimensionPixelSize(R.dimen.margin_small)
        options.forEachIndexed { index, option ->
            val button = MaterialButton(
                this,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle,
            ).apply {
                text = option.label
                isClickable = true
                isFocusable = true
                minHeight = resources.getDimensionPixelSize(R.dimen.touch_target_min_height)
                setOnClickListener { viewModel.selectServer(option.identity) }
            }
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                if (index > 0) topMargin = gap
            }
            container.addView(button, params)
        }
    }

    private fun showServerPickerDialog() {
        val options = viewModel.uiState.value.availableWorkingServers
        if (options.size < MIN_SERVERS_FOR_PICKER) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.link_choose_server_title)
            .setItems(options.map { it.label }.toTypedArray()) { _, which ->
                options.getOrNull(which)?.let { viewModel.selectServer(it.identity) }
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(this)
    }

    private fun renderConfirmCard(state: LinkDeviceUiState) {
        val approval = state.pendingSasApproval
        val joinerProgress = state.sasJoinerProgress
        val pendingLink = state.pendingLink

        when {
            approval != null -> {
                binding.cardLinkConfirm.isVisible = true
                binding.textLinkConfirmServer.isVisible = state.selectedServerLabel != null
                binding.textLinkConfirmServer.text = state.selectedServerLabel
                    ?.let { getString(R.string.exchange_signin_server_summary, it) }
                    .orEmpty()
                binding.textLinkSasPrompt.isVisible = true
                binding.textLinkSasPrompt.text = getString(R.string.link_sas_prompt, approval.joinerDeviceName)
                binding.textLinkSasCode.isVisible = true
                binding.textLinkSasCode.text = getString(R.string.link_sas_code, approval.code)
                binding.btnLinkConfirm.isVisible = true
                binding.btnLinkConfirm.isEnabled = !state.isBusy
                binding.btnLinkDecline.isVisible = true
                binding.btnLinkDecline.isEnabled = !state.isBusy
            }
            joinerProgress is SasJoinerProgress.ShowingCode -> {
                binding.cardLinkConfirm.isVisible = true
                binding.textLinkConfirmServer.isVisible = state.selectedServerLabel != null
                binding.textLinkConfirmServer.text = state.selectedServerLabel
                    ?.let { getString(R.string.exchange_signin_server_summary, it) }
                    .orEmpty()
                binding.textLinkSasPrompt.isVisible = true
                binding.textLinkSasPrompt.text = getString(R.string.link_sas_prompt, joinerProgress.approverName)
                binding.textLinkSasCode.isVisible = true
                binding.textLinkSasCode.text = getString(R.string.link_sas_code, joinerProgress.code)
                binding.btnLinkConfirm.isVisible = false
                binding.btnLinkDecline.isVisible = false
            }
            pendingLink != null -> {
                binding.cardLinkConfirm.isVisible = true
                val pendingEndpoint = pendingLink.endpoint?.trim().orEmpty()
                binding.textLinkConfirmServer.isVisible = pendingEndpoint.isNotEmpty()
                binding.textLinkConfirmServer.text = pendingEndpoint
                    .takeIf(String::isNotEmpty)
                    ?.let { getString(R.string.exchange_signin_server_summary, it) }
                    .orEmpty()
                val pendingLogin = pendingLink.login?.trim().orEmpty()
                binding.textLinkSasPrompt.isVisible = true
                binding.textLinkSasPrompt.text = if (pendingLogin.isNotEmpty()) {
                    getString(R.string.link_file_confirm_prompt, pendingLogin)
                } else {
                    getString(R.string.link_file_confirm_prompt_unnamed)
                }
                binding.textLinkSasCode.isVisible = false
                binding.btnLinkConfirm.isVisible = true
                binding.btnLinkConfirm.isEnabled = !state.isBusy
                binding.btnLinkDecline.isVisible = true
                binding.btnLinkDecline.isEnabled = !state.isBusy
            }
            else -> {
                binding.cardLinkConfirm.isVisible = false
                binding.textLinkConfirmServer.isVisible = false
            }
        }
    }

    private fun renderQrBitmap(payload: String) {
        val sizePx = resources.getDimensionPixelSize(R.dimen.sftp_server_qr_size)
        lifecycleScope.launch {
            val bitmap = try {
                QrCodeEncoder.encodeOffMain(payload, sizePx)
            } catch (error: WriterException) {
                Timber.w(error, "LinkDeviceActivity: QR render failed")
                null
            } catch (error: IllegalArgumentException) {
                Timber.w(error, "LinkDeviceActivity: QR render failed")
                null
            } catch (error: IllegalStateException) {
                error.rethrowIfCancellation()
                Timber.w(error, "LinkDeviceActivity: QR render failed")
                null
            }
            if (bitmap != null && !isDestroyed) {
                binding.imgLinkQr.setImageBitmap(bitmap)
            }
        }
    }

    private fun showSasPeerPicker() {
        val peers = viewModel.uiState.value.sasPeers
        if (peers.isEmpty()) return
        if (peers.size == 1) {
            viewModel.startSasJoin(peers.first())
            return
        }
        val names = peers.map { peer ->
            val program = peer.product.takeIf(String::isNotBlank)
                ?.let { RemoteDeviceWords.program(this, it) }
            if (program != null) "${peer.deviceName} - $program" else peer.deviceName
        }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.link_sas_start_action)
            .setItems(names) { _, which ->
                peers.getOrNull(which)?.let(viewModel::startSasJoin)
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(this)
    }

    private fun discoverLocalHandoverPeer() {
        val probe = Intent(CircleLocalHandoverContract.ACTION)
        val candidate = packageManager.queryIntentActivitiesCompat(probe)
            .firstOrNull { info -> info.activityInfo?.packageName != packageName }
            ?.activityInfo
        if (candidate == null) {
            viewModel.setLocalHandoverPeer(null, null)
            return
        }
        val label = resolvePeerAppLabel(packageManager, candidate)
        viewModel.setLocalHandoverPeer(candidate.packageName, label)
    }

    private fun launchLocalHandover() {
        val targetPackage = viewModel.uiState.value.localHandoverPackage ?: return
        lifecycleScope.launch {
            val request = viewModel.prepareLocalHandoverRequest(getString(R.string.app_name)) ?: run {
                viewModel.onLocalHandoverFailed()
                return@launch
            }
            val launchIntent = Intent(CircleLocalHandoverContract.ACTION).apply {
                setPackage(targetPackage)
                putExtra(CircleLocalHandoverContract.EXTRA_FORMAT_VERSION, request.formatVersion)
                if (request.needsEnroll) {
                    putExtra(CircleLocalHandoverContract.EXTRA_NEEDS_ENROLL, true)
                }
                putExtra(CircleLocalHandoverContract.EXTRA_JOINER_DEVICE_ID, request.joinerDeviceId)
                putExtra(CircleLocalHandoverContract.EXTRA_JOINER_E2E_KEY, request.joinerE2eKey)
                putExtra(CircleLocalHandoverContract.EXTRA_JOINER_DISPLAY_NAME, request.joinerDisplayName)
                putStringArrayListExtra(
                    CircleLocalHandoverContract.EXTRA_JOINER_CAPABILITIES,
                    ArrayList(request.joinerCapabilities),
                )
                request.serverScope?.let {
                    putExtra(CircleLocalHandoverContract.EXTRA_SERVER_SCOPE, it)
                }
            }
            try {
                localHandoverLauncher.launch(launchIntent)
            } catch (error: ActivityNotFoundException) {
                Timber.w(error, "LinkDeviceActivity: local handover target disappeared")
                viewModel.onLocalHandoverFailed()
            }
        }
    }

    private fun launchOpenFile() {
        try {
            openLinkFileLauncher.launch(arrayOf(ANY_MIME_TYPE))
        } catch (error: ActivityNotFoundException) {
            Timber.w(error, "LinkDeviceActivity: no document picker available")
            Toast.makeText(this, R.string.link_error_invalid, Toast.LENGTH_SHORT).show()
        }
    }

    private fun launchSaveFile() {
        try {
            saveLinkFileLauncher.launch(DEFAULT_LINK_FILENAME)
        } catch (error: ActivityNotFoundException) {
            Timber.w(error, "LinkDeviceActivity: no document creator available")
            Toast.makeText(this, R.string.link_error_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun openMyDevices() {
        if (launchedExternally || isTaskRoot) {
            startActivities(createAppMyDevicesTaskStack(this))
        } else {
            startActivity(createInAppMyDevicesIntent(this))
        }
        finish()
    }

    private fun handleBackNavigation() {
        val state = viewModel.uiState.value
        when {
            state.linkedDone && (launchedExternally || isTaskRoot) -> {
                startActivities(createAppMyDevicesTaskStack(this))
                finish()
            }
            isTaskRoot -> {
                startActivity(createMainAppIntent(this))
                finish()
            }
            else -> finish()
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        handleBackNavigation()
        return true
    }

    companion object {
        private const val TITLE_MAX_LINES = 2
        private const val MIN_SERVERS_FOR_PICKER = 2
        private const val SNIFF_HEADER_BYTES = 32
        private const val LINK_HEADER_PREFIX = "FMSLINK"
        private const val ANY_MIME_TYPE = "*/*"
        private const val DEFAULT_LINK_FILENAME = "device-link${CircleLinkCodec.FILE_EXTENSION}"
        const val EXTRA_JOIN_ONLY = "extra_join_only"

        fun createIntent(context: Context, joinOnly: Boolean = false): Intent =
            Intent(context, LinkDeviceActivity::class.java).apply {
                if (joinOnly) putExtra(EXTRA_JOIN_ONLY, true)
            }

        internal fun createInAppMyDevicesIntent(context: Context): Intent =
            Intent(context, MyDevicesActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        internal fun createMainAppIntent(context: Context): Intent =
            Intent(context, MainActivity::class.java)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP,
                )

        internal fun createAppMyDevicesTaskStack(context: Context): Array<Intent> = arrayOf(
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            Intent(context, MyDevicesActivity::class.java),
        )

        internal fun createIncomingLinkIntent(context: Context, uri: Uri): Intent =
            Intent(context, LinkDeviceActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                data = uri
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }

        internal fun extractIncomingLinkUri(intent: Intent?): Uri? = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            else -> null
        }

        internal suspend fun isLinkFile(
            contentResolver: ContentResolver,
            uri: Uri,
            ioDispatcher: CoroutineDispatcher,
        ): Boolean {
            val name = contentResolver.queryDisplayName(uri, ioDispatcher) ?: uri.lastPathSegment.orEmpty()
            if (name.endsWith(CircleLinkCodec.FILE_EXTENSION, ignoreCase = true)) return true
            return withContext(ioDispatcher) { hasLinkHeader(contentResolver, uri) }
        }

        private fun hasLinkHeader(contentResolver: ContentResolver, uri: Uri): Boolean = try {
            contentResolver.openInputStream(uri)?.use { input ->
                val buffer = ByteArray(SNIFF_HEADER_BYTES)
                var total = 0
                while (total < buffer.size) {
                    val read = input.read(buffer, total, buffer.size - total)
                    if (read <= 0) break
                    total += read
                }
                if (total == 0) {
                    false
                } else {
                    String(buffer, 0, total, Charsets.UTF_8)
                        .removePrefix("\uFEFF")
                        .trimStart()
                        .startsWith(LINK_HEADER_PREFIX)
                }
            } ?: false
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }

        internal fun resolvePeerAppLabel(
            packageManager: PackageManager,
            candidate: ActivityInfo,
        ): String {
            val appLabel = runCatching {
                val appInfo = candidate.applicationInfo
                    ?: packageManager.getApplicationInfoCompat(candidate.packageName)
                packageManager.getApplicationLabel(appInfo).toString().trim()
            }.getOrNull()?.takeIf(String::isNotEmpty)
            return appLabel ?: candidate.packageName
        }
    }
}
