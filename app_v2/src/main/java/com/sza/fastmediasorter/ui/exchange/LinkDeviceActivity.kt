package com.sza.fastmediasorter.ui.exchange

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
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
import com.sza.fastmediasorter.ui.remotecontrol.helpers.RemoteDeviceWords
import com.sza.fastmediasorter.ui.remotecontrol.helpers.setContractElementId
import com.sza.fastmediasorter.ui.remotecontrol.helpers.setTitleElementId
import com.sza.fastmediasorter.util.queryIntentActivitiesCompat
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import timber.log.Timber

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
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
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
            ?: binding.btnLinkLocalHandover.takeIf { it.isVisible }
            ?: binding.btnLinkScanQr

    override fun setupViews() {
        setSupportActionBar(binding.toolbar)
        binding.toolbar.wrapTitle(TITLE_MAX_LINES)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setUpNavigation(this)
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
        binding.textLinkServerUpdate.isVisible = state.serverNeedsUpdate

        val statusText = state.statusMessageRes?.let(::getString)
        binding.textLinkStatus.isVisible = statusText != null
        binding.textLinkStatus.text = statusText.orEmpty()

        val errorText = state.errorMessageRes?.let(::getString)
        binding.textLinkError.isVisible = errorText != null
        binding.textLinkError.text = errorText.orEmpty()

        val invitePayload = state.inviteEncoded
        val showQrCard = invitePayload != null && state.pendingLink == null && state.pendingSasApproval == null
        binding.cardLinkQr.isVisible = showQrCard
        binding.btnLinkFileSave.isVisible = invitePayload != null
        binding.btnLinkShowQr.isVisible = state.hasCircleAccount && invitePayload == null
        binding.btnLinkStartSas.isVisible = state.sasPeers.isNotEmpty()
        val peerLabel = state.localHandoverAppLabel
        val showLocalHandover = state.localHandoverPackage != null &&
            peerLabel != null &&
            state.hasUnlinkedCircleAccount &&
            !state.linkedDone
        binding.btnLinkLocalHandover.isVisible = showLocalHandover
        if (showLocalHandover) {
            binding.btnLinkLocalHandover.text = getString(R.string.link_local_handover_action, peerLabel)
        }

        if (showQrCard && invitePayload != renderedQrPayload) {
            renderedQrPayload = invitePayload
            renderQrBitmap(invitePayload)
        }

        renderConfirmCard(state)
    }

    private fun renderConfirmCard(state: LinkDeviceUiState) {
        val approval = state.pendingSasApproval
        val joinerProgress = state.sasJoinerProgress
        val pendingLink = state.pendingLink

        when {
            approval != null -> {
                binding.cardLinkConfirm.isVisible = true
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
                binding.textLinkSasPrompt.isVisible = true
                binding.textLinkSasPrompt.text = getString(R.string.link_sas_prompt, joinerProgress.approverName)
                binding.textLinkSasCode.isVisible = true
                binding.textLinkSasCode.text = getString(R.string.link_sas_code, joinerProgress.code)
                binding.btnLinkConfirm.isVisible = false
                binding.btnLinkDecline.isVisible = false
            }
            pendingLink != null -> {
                binding.cardLinkConfirm.isVisible = true
                binding.textLinkSasPrompt.isVisible = false
                binding.textLinkSasCode.isVisible = false
                binding.btnLinkConfirm.isVisible = true
                binding.btnLinkConfirm.isEnabled = !state.isBusy
                binding.btnLinkDecline.isVisible = true
                binding.btnLinkDecline.isEnabled = !state.isBusy
            }
            else -> {
                binding.cardLinkConfirm.isVisible = false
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
        val label = runCatching { candidate.loadLabel(packageManager).toString().trim() }
            .getOrNull()
            ?.takeIf(String::isNotEmpty)
            ?: candidate.packageName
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

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    companion object {
        private const val TITLE_MAX_LINES = 2
        private const val ANY_MIME_TYPE = "*/*"
        private const val DEFAULT_LINK_FILENAME = "device-link${CircleLinkCodec.FILE_EXTENSION}"

        fun createIntent(context: Context): Intent = Intent(context, LinkDeviceActivity::class.java)
    }
}
