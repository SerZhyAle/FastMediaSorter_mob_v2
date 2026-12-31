package com.sza.fastmediasorter.ui.addresource

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.snackbar.Snackbar
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.core.capability.RemoteSourceAvailabilityGate
import com.sza.fastmediasorter.core.ui.BaseActivity
import com.sza.fastmediasorter.data.cloud.DropboxClient
import com.sza.fastmediasorter.data.cloud.OneDriveRestClient
import com.sza.fastmediasorter.data.cloud.UnifiedCloudAuthManager
import com.sza.fastmediasorter.databinding.ActivityAddResourceBinding
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.usecase.intake.DispatchIntakeTextUseCase
import com.sza.fastmediasorter.ui.addresource.helpers.AddResourceFormRestoreManager
import com.sza.fastmediasorter.ui.addresource.helpers.AddResourceSftpQrCoordinator
import com.sza.fastmediasorter.ui.addresource.helpers.CreatedResourcePinManager
import com.sza.fastmediasorter.ui.addresource.helpers.CreatedResourcePlacementManager
import com.sza.fastmediasorter.ui.common.MediaTypeColorCatalog
import com.sza.fastmediasorter.ui.common.help.HelpOpenManager
import com.sza.fastmediasorter.ui.common.help.HelpToolbarEntryManager
import com.sza.fastmediasorter.ui.common.input.FocusDirection
import com.sza.fastmediasorter.ui.common.input.UiSurface
import com.sza.fastmediasorter.ui.exchange.ExchangeDirectoryViewModel
import com.sza.fastmediasorter.ui.exchange.helpers.ExchangeDirectoryDialogManager
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

@AndroidEntryPoint
@android.annotation.SuppressLint("SetTextI18n")
class AddResourceActivity : BaseActivity<ActivityAddResourceBinding>() {

    // S1045 hosted credentials for the whole activity; S3356: only the SMB and SFTP/FTP branches
    // carry an account-password input, so the answer follows the visible branch - the type picker,
    // the local folder branch and the cloud branch have nothing to hide and stay screenshotable.
    override fun isSensitiveScreen(): Boolean = showsCredentialBranch
    private var showsCredentialBranch = false

    private val viewModel: AddResourceViewModel by viewModels()
    private val directoryViewModel: ExchangeDirectoryViewModel by viewModels()
    private lateinit var directoryDialog: ExchangeDirectoryDialogManager

    private var copyResourceId: Long? = null
    private var pinShortcutOnCreate: Boolean = false

    private val keyboardDelegate = AddResourceKeyboardDelegate(object : AddResourceKeyboardDelegate.Callback {
        override fun navigateBack() { onBackPressedDispatcher.onBackPressed() }
        override fun showHelp() {
            HelpOpenManager.open(
                this@AddResourceActivity,
                AddResourceActivity::class.java.simpleName,
                UiSurface.ADD_RESOURCE,
            )
        }
        override fun activateFocused(): Boolean = activateFocusedViewOrAncestor()
        override fun moveFocus(direction: FocusDirection) {
            val focusDir = when (direction) {
                FocusDirection.UP, FocusDirection.PREVIOUS -> android.view.View.FOCUS_UP
                FocusDirection.DOWN, FocusDirection.NEXT -> android.view.View.FOCUS_DOWN
                FocusDirection.LEFT -> android.view.View.FOCUS_LEFT
                FocusDirection.RIGHT -> android.view.View.FOCUS_RIGHT
                FocusDirection.FIRST -> android.view.View.FOCUS_UP
                FocusDirection.LAST -> android.view.View.FOCUS_DOWN
            }
            currentFocus?.focusSearch(focusDir)?.requestFocus()
        }
        override fun isTextEditorFocused(): Boolean =
            (currentFocus as? android.widget.TextView)?.onCheckIsTextEditor() == true
    })

    @Inject lateinit var unifiedAuthManager: UnifiedCloudAuthManager

    @Inject lateinit var dropboxClient: dagger.Lazy<DropboxClient>

    @Inject lateinit var oneDriveClient: dagger.Lazy<OneDriveRestClient>

    @Inject lateinit var remoteSourceGate: RemoteSourceAvailabilityGate

    @Inject lateinit var mediaCapabilities: MediaCapabilities

    @Inject lateinit var createdResourcePinManager: CreatedResourcePinManager

    @Inject lateinit var createdResourcePlacementManager: CreatedResourcePlacementManager

    private lateinit var connectionManager: AddResourceConnectionManager
    private lateinit var scanManager: AddResourceScanManager
    private lateinit var formManager: AddResourceFormManager
    private lateinit var helper: AddResourceHelper
    private lateinit var watchPromptManager: AddResourceWatchPromptManager
    private val formRestoreManager by lazy { AddResourceFormRestoreManager(this, viewModel) }

    private lateinit var resourceToAddAdapter: com.sza.fastmediasorter.ui.addresource.ResourceToAddAdapter

    private val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        Timber.w("FOLDER_PICKER: SAF Result received, uri=$uri")
        if (uri != null) {
            Timber.i("FOLDER_PICKER: SAF Selected folder: $uri")
            // A pick pending across a recreation lands before setupViews() builds scanManager.
            runWhenFormRestored { scanManager.handleSelectedFolderUri(uri) }
        } else {
            Timber.w("FOLDER_PICKER: SAF User cancelled")
        }
    }

    // S0200 Phase 04c: googleSignInLauncher removed - Credential Manager handles sign-in
    // through GoogleIdentityRepository.signInPrimary (via UnifiedCloudAuthManager).

    private val sshKeyFilePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let { runWhenFormRestored { scanManager.loadSshKeyFromFile(it) } }
    }

    // S0421: .fmscfg has no registered MIME type, so the picker accepts any document.
    private val companionConfigPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let { viewModel.importCompanionConfig(it) }
    }

    private val sftpQrCoordinator by lazy {
        AddResourceSftpQrCoordinator(this, DispatchIntakeTextUseCase(), viewModel::setSftpPairingTunnel)
    }

    // S0988: camera QR scan returns the raw companion payload; the parser/import path is shared.
    private val companionQrScanLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            result.data?.getStringExtra(
                com.sza.fastmediasorter.ui.companionimport.qr.CompanionQrScanActivity.EXTRA_PAYLOAD
            )?.let { payload ->
                // S3041: the same scan reads an embedded-server pairing code; anything else is a companion config.
                // After setupViews(), which would otherwise reset the SFTP form the pairing code fills.
                runWhenFormRestored {
                    if (!sftpQrCoordinator.handle(payload)) viewModel.importCompanionConfigFromQr(payload)
                }
            }
        }
    }

    // FMSAND-5746: child creation screens (Stream editor, Cloud folder pickers) inherit
    // pinShortcutOnCreate and return RESULT_OK on save so AddResourceActivity closes back to
    // the caller surface (launcher desktop or MainActivity).
    private val childResourceCreatorLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            finish()
        }
    }

    internal fun launchChildResourceCreator(intent: Intent) {
        if (pinShortcutOnCreate) {
            intent.putExtra(CreatedResourcePlacementManager.EXTRA_PIN_SHORTCUT_ON_CREATE, true)
        }
        childResourceCreatorLauncher.launch(intent)
    }

    override fun getViewBinding(): ActivityAddResourceBinding =
        ActivityAddResourceBinding.inflate(layoutInflater)

    // S1519: lazy ViewStub-backed form bindings - each resource-type form inflates on first access.
    internal val forms by lazy { AddResourceFormBindings(binding) }

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        formRestoreManager.readSavedState(savedInstanceState)

        // S1331: registered here, not at btnScanNetwork - a recreated activity must have the listener
        // back before the restored discovery dialog resumes, otherwise the picked host is dropped.
        supportFragmentManager.setFragmentResultListener(NetworkDiscoveryDialog.RESULT_KEY, this) { _, bundle ->
            val hostIp = bundle.getString(NetworkDiscoveryDialog.RESULT_HOST_IP)
                ?: return@setFragmentResultListener
            runWhenFormRestored { scanDiscoveredHost(hostIp) }
        }

        copyResourceId = intent.getLongExtra(EXTRA_COPY_RESOURCE_ID, -1L).takeIf { it != -1L }
        pinShortcutOnCreate = intent.getBooleanExtra(EXTRA_PIN_SHORTCUT_ON_CREATE, false)

        val preselectedTab = intent.getStringExtra(EXTRA_PRESELECTED_TAB)?.let {
            try { com.sza.fastmediasorter.ui.main.ResourceTab.valueOf(it) } catch (e: IllegalArgumentException) { null }
        }

        copyResourceId?.let {
            binding.toolbar.title = getString(R.string.copy_resource_title)
        } ?: run {
            binding.toolbar.title = getString(R.string.add_resource_title)
            // A restored form outranks the entry navigation, which would reset it.
            if (!formRestoreManager.hasSavedForm) openEntrySection(preselectedTab)
        }
    }

    override fun onSaveInstanceState(outState: android.os.Bundle) {
        super.onSaveInstanceState(outState)
        formRestoreManager.writeState(outState)
    }

    /** An activity result must land after both the deferred setup and the restored form values. */
    private fun runWhenFormRestored(action: () -> Unit) {
        runWhenViewsReady { formRestoreManager.runWhenRestored(action) }
    }

    private fun openEntrySection(preselectedTab: com.sza.fastmediasorter.ui.main.ResourceTab?) {
        binding.root.post {
            when (preselectedTab) {
                com.sza.fastmediasorter.ui.main.ResourceTab.LOCAL -> showLocalFolderOptions()
                com.sza.fastmediasorter.ui.main.ResourceTab.SMB -> showSmbFolderOptions()
                com.sza.fastmediasorter.ui.main.ResourceTab.FTP_SFTP -> showSftpFolderOptions()
                com.sza.fastmediasorter.ui.main.ResourceTab.CLOUD -> showCloudStorageOptions()
                // ALL/FAVORITES carry no specific source type, so the type picker would show.
                // Apply the same single-option skip as the no-extra path (S0391).
                com.sza.fastmediasorter.ui.main.ResourceTab.ALL,
                com.sza.fastmediasorter.ui.main.ResourceTab.FAVORITES,
                null -> maybeSkipTypeSelection()
            }
        }
    }

    private fun scanDiscoveredHost(hostIp: String) {
        forms.smb.etSmbServer.setText(hostIp)
        viewModel.scanShares(
            hostIp,
            forms.smb.etSmbUsername.text?.toString()?.trim().orEmpty(),
            forms.smb.etSmbPassword.text?.toString()?.trim().orEmpty(),
            forms.smb.etSmbDomain.text?.toString()?.trim().orEmpty(),
            forms.smb.etSmbPort.text?.toString()?.trim()?.toIntOrNull() ?: DEFAULT_SMB_PORT
        )
    }

    /**
     * When the type picker would offer only the always-present Local card - every remote source is
     * disabled (S0391) or unsupported by the flavor - a one-option screen is pointless, so open the
     * Local folder options directly and skip it. Runs only on a fresh add (no preselected tab, not a
     * copy). Queries the gate directly rather than card visibility, because `setupViews()` (which
     * applies card visibility) is itself deferred by BaseActivity and may not have run yet -
     * `anyRemoteEnabled()` is exactly the predicate that drives remote-card visibility.
     */
    private fun maybeSkipTypeSelection() {
        if (!remoteSourceGate.anyRemoteEnabled()) {
            showLocalFolderOptions()
        }
    }

    /**
     * Initial focus for a non-touch open. On the first open the type-selection screen is shown
     * and btnAddToResources stays GONE until a local resource exists, so focusing it was a
     * no-op. Prefer the first visible resource-type card; fall back to btnAddToResources once
     * it becomes visible. S0289.
     */
    override fun getInitialFocusView(): android.view.View? {
        val isShown = { v: android.view.View -> v.visibility == android.view.View.VISIBLE }
        if (isShown(binding.btnAddToResources)) return binding.btnAddToResources
        return listOf(
            binding.cardLocalFolder,
            binding.cardMyDevices,
            binding.cardNetworkFolder,
            binding.cardSftpFolder,
            binding.cardCloudStorage,
            binding.cardStream,
            binding.cardPairedWatch,
        ).firstOrNull(isShown) ?: binding.btnAddToResources
    }

    override fun setupViews() {
        formManager = AddResourceFormManager(this, binding, viewModel, remoteSourceGate, mediaCapabilities)
        formManager.applyEdgeToEdgeInsets()
        formManager.updateResourceTypeGridColumns()

        connectionManager = AddResourceConnectionManager(
            this, viewModel, unifiedAuthManager, dropboxClient, oneDriveClient
        )
        scanManager = AddResourceScanManager(this, viewModel, folderPickerLauncher, mediaCapabilities)
        helper = AddResourceHelper(this)
        watchPromptManager = AddResourceWatchPromptManager(this, viewModel)
        directoryDialog = ExchangeDirectoryDialogManager(
            activity = this,
            viewModel = directoryViewModel,
            onAttachmentsCompleted = { createdResourceIds -> routeResourcesAdded(createdResourceIds) },
            onPartialResourcesCreated = ::placeCreatedResourcesWithoutFinish,
        )

        binding.toolbar.setUpNavigation(this)
        HelpToolbarEntryManager.install(binding.toolbar, this, getHelpSurfaceId(), UiSurface.ADD_RESOURCE)
        formManager.configureToolbarContrast()

        resourceToAddAdapter = ResourceToAddAdapter(
            onSelectionChanged = { resource, selected -> viewModel.toggleResourceSelection(resource, selected) },
            onNameChanged = { resource, newName -> viewModel.updateResourceName(resource, newName) },
            onDestinationChanged = { resource, isDestination -> viewModel.toggleDestination(resource, isDestination) },
            onScanSubdirectoriesChanged = { resource, scan -> viewModel.toggleScanSubdirectories(resource, scan) },
            onReadOnlyChanged = { resource, isReadOnly -> viewModel.toggleReadOnlyMode(resource, isReadOnly) },
            onMediaTypeToggled = { resource, type -> viewModel.toggleMediaType(resource, type) },
            onAllFilesChanged = { resource, allFiles -> viewModel.toggleAllFiles(resource, allFiles) },
            mediaTypeEntries = MediaTypeColorCatalog.supportedBadgeEntries(mediaCapabilities),
        )

        // Card navigation
        binding.cardLocalFolder.setOnClickListener {
            com.sza.fastmediasorter.utils.UserActionLogger.logButtonClick("LocalFolderCard", "AddResource")
            showLocalFolderOptions()
        }
        binding.cardNetworkFolder.setOnClickListener {
            com.sza.fastmediasorter.utils.UserActionLogger.logButtonClick("NetworkFolderCard", "AddResource")
            showSmbFolderOptions()
        }
        binding.cardSftpFolder.setOnClickListener {
            com.sza.fastmediasorter.utils.UserActionLogger.logButtonClick("SftpFolderCard", "AddResource")
            showSftpFolderOptions()
        }
        binding.cardCloudStorage.setOnClickListener {
            com.sza.fastmediasorter.utils.UserActionLogger.logButtonClick("CloudStorageCard", "AddResource")
            showCloudStorageOptions()
        }
        binding.cardStream.setOnClickListener {
            com.sza.fastmediasorter.utils.UserActionLogger.logButtonClick("StreamCard", "AddResource")
            launchChildResourceCreator(
                com.sza.fastmediasorter.ui.resourceeditor.ResourceEditorActivity.createAddIntent(
                    this,
                    ResourceType.HTTP_STREAM,
                    pinShortcutOnCreate = pinShortcutOnCreate,
                )
            )
        }
        binding.cardPairedWatch.setOnClickListener {
            com.sza.fastmediasorter.utils.UserActionLogger.logButtonClick("PairedWatchCard", "AddResource")
            watchPromptManager.promptForName()
        }
        binding.cardMyDevices.setOnClickListener {
            com.sza.fastmediasorter.utils.UserActionLogger.logButtonClick("MyDevicesCard", "AddResource")
            directoryDialog.show()
        }

        // S0991: import entry points next to the resource-type cards, sharing the same action source.
        binding.btnImportFromFile.setOnClickListener { launchCompanionFileImport() }
        binding.btnImportFromBarcode.isVisible = isBarcodeImportAvailable()
        binding.btnImportFromBarcode.setOnClickListener { launchCompanionQrScan() }

        binding.btnAddToResources.setOnClickListener {
            com.sza.fastmediasorter.utils.UserActionLogger.logButtonClick("AddSelectedLocal", "AddResource")
            viewModel.addSelectedResources()
        }

        formManager.applyFlavorRestrictions(isTvExperience())
        forms.setInflationHooks(formInflationHooks)
        formRestoreManager.restore()
        if (intent.getBooleanExtra(EXTRA_OPEN_MY_DEVICES_DIRECTORY, false)) {
            intent.removeExtra(EXTRA_OPEN_MY_DEVICES_DIRECTORY)
            directoryDialog.show()
        }
    }

    /**
     * S3735: each form is wired from its first inflation. [setupViews] only registers these hooks, so
     * a form the user never opens is never inflated.
     */
    private val formInflationHooks = object : AddResourceFormBindings.InflationHooks {
        override fun onLocal(form: com.sza.fastmediasorter.databinding.ViewAddResourceLocalBinding) {
            form.rvResourcesToAdd.adapter = resourceToAddAdapter
            // Local buttons
            form.btnScan.setOnClickListener {
                com.sza.fastmediasorter.utils.UserActionLogger.logButtonClick("ScanLocal", "AddResource")
                viewModel.scanLocalFolders()
            }
            form.btnAddManually.setOnClickListener {
                com.sza.fastmediasorter.utils.UserActionLogger.logButtonClick("AddLocalManually", "AddResource")
                val host = this@AddResourceActivity
                val hasAllFilesAccess =
                    com.sza.fastmediasorter.core.util.PermissionHelper.hasAllFilesAccessPermission(host)
                Timber.w(
                    "FOLDER_PICKER: Android SDK=${android.os.Build.VERSION.SDK_INT}, " +
                        "hasAllFilesAccess=$hasAllFilesAccess"
                )
                // S2012: gated on the merged manifest, not on the SDK level. Where all-files access is not
                // declared there is nothing to ask for, so the folder choices open directly and every
                // path-based entry inside them is already withdrawn.
                if (com.sza.fastmediasorter.core.util.StoragePermissionRule.requiresAllFilesAccess(host) &&
                    !hasAllFilesAccess
                ) {
                    scanManager.showAllFilesAccessPermissionDialog()
                } else {
                    scanManager.showFolderSelectionDialog()
                }
            }
            formManager.wireLocalForm(form)
            renderLocalResources(viewModel.state.value)
        }

        override fun onSmb(form: com.sza.fastmediasorter.databinding.ViewAddResourceSmbBinding) {
            // SMB buttons
            form.btnSmbTest.setOnClickListener {
                com.sza.fastmediasorter.utils.UserActionLogger.logButtonClick("SmbTest", "AddResource")
                connectionManager.testSmbConnection()
            }
            form.btnScanNetwork.setOnClickListener {
                com.sza.fastmediasorter.utils.UserActionLogger.logButtonClick("ScanNetwork", "AddResource")
                NetworkDiscoveryDialog.newInstance()
                    .show(supportFragmentManager, NetworkDiscoveryDialog.TAG)
            }
            form.btnScanShares.setOnClickListener {
                com.sza.fastmediasorter.utils.UserActionLogger.logButtonClick("ScanShares", "AddResource")
                form.etSmbServer.commitHostPort()
                val server = form.etSmbServer.text?.toString()?.trim().orEmpty()
                if (server.isEmpty()) {
                    val message = getString(R.string.server_address_required)
                    Toast.makeText(this@AddResourceActivity, message, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                viewModel.scanShares(
                    server,
                    form.etSmbUsername.text?.toString()?.trim().orEmpty(),
                    form.etSmbPassword.text?.toString()?.trim().orEmpty(),
                    form.etSmbDomain.text?.toString()?.trim().orEmpty(),
                    form.etSmbPort.text?.toString()?.trim()?.toIntOrNull() ?: DEFAULT_SMB_PORT
                )
            }
            form.btnSmbAddManually.setOnClickListener {
                com.sza.fastmediasorter.utils.UserActionLogger.logButtonClick("AddSmbManually", "AddResource")
                formManager.addSmbResourceManually(form.cbSmbReadOnlyMode.isChecked)
            }

            form.btnSmbProfilePreset.setOnClickListener { formManager.showProfilePresetDialog(isSmb = true) }
            formManager.wireSmbForm(form)
        }

        override fun onSftp(form: com.sza.fastmediasorter.databinding.ViewAddResourceSftpBinding) {
            // Protocol toggle
            form.rgProtocol.setOnCheckedChangeListener { _, checkedId ->
                val currentPort = form.etSftpPort.text.toString()
                when (checkedId) {
                    form.rbSftp.id -> if (currentPort.isBlank() || currentPort == "21") {
                        form.etSftpPort.setText(R.string.default_sftp_port)
                    }
                    form.rbFtp.id -> if (currentPort.isBlank() || currentPort == "22") {
                        form.etSftpPort.setText(R.string.default_ftp_port)
                    }
                }
                // Host-key pinning is an SSH concept; FTP has no host key, so hide the block for FTP.
                form.cardSftpServerVerification.isVisible = checkedId == form.rbSftp.id
            }

            // SFTP buttons
            form.btnSftpTest.setOnClickListener {
                com.sza.fastmediasorter.utils.UserActionLogger.logButtonClick("SftpTest", "AddResource")
                connectionManager.testSftpConnection()
            }
            form.btnSftpAddResource.setOnClickListener {
                com.sza.fastmediasorter.utils.UserActionLogger.logButtonClick("AddSftp", "AddResource")
                formManager.addSftpResource()
            }
            form.rgSftpAuthMethod.setOnCheckedChangeListener { _, checkedId ->
                form.layoutSftpPasswordAuth.isVisible = checkedId == R.id.rbSftpPassword
                form.layoutSftpSshKeyAuth.isVisible = checkedId == R.id.rbSftpSshKey
            }
            form.btnSftpLoadKey.setOnClickListener {
                com.sza.fastmediasorter.utils.UserActionLogger.logButtonClick("LoadSshKey", "AddResource")
                sshKeyFilePickerLauncher.launch(arrayOf("*/*"))
            }
            // S0991/S0992: both SFTP-header import buttons delegate to the single shared action source.
            form.btnSftpImportCompanion.setOnClickListener { launchCompanionFileImport() }
            // S0988: QR scan of a companion config. Hidden on camera-less devices and VR headsets
            // (Quest exposes no camera to CameraX), so the file import above stays the fallback there.
            form.btnSftpScanCompanionQr.isVisible = isBarcodeImportAvailable()
            form.btnSftpScanCompanionQr.setOnClickListener { launchCompanionQrScan() }
            // S0994: help link mirrors the file-import button's reachability (SFTP form is unreachable
            // without companion).
            form.btnSftpCompanionPublishHelp.setOnClickListener { openCompanionPublishGuide() }

            form.btnSftpProfilePreset.setOnClickListener { formManager.showProfilePresetDialog(isSmb = false) }
            formManager.wireSftpForm(form)
        }

        override fun onCloud(form: com.sza.fastmediasorter.databinding.ViewAddResourceCloudBinding) {
            val googleDriveAvailable =
                com.sza.fastmediasorter.core.util.GmsAvailabilityChecker.isPlayServicesPresent(
                    this@AddResourceActivity
                )
            form.cardGoogleDrive.isVisible = googleDriveAvailable
            if (googleDriveAvailable) {
                form.cardGoogleDrive.setOnClickListener {
                    com.sza.fastmediasorter.utils.UserActionLogger.logButtonClick("GoogleDriveCard", "AddResource")
                    viewModel.loadCloudAccounts(com.sza.fastmediasorter.data.cloud.CloudProvider.GOOGLE_DRIVE.name)
                }
            }
            form.cardDropbox.setOnClickListener {
                com.sza.fastmediasorter.utils.UserActionLogger.logButtonClick("DropboxCard", "AddResource")
                viewModel.loadCloudAccounts(com.sza.fastmediasorter.data.cloud.CloudProvider.DROPBOX.name)
            }
            form.cardOneDrive.setOnClickListener {
                com.sza.fastmediasorter.utils.UserActionLogger.logButtonClick("OneDriveCard", "AddResource")
                viewModel.loadCloudAccounts(com.sza.fastmediasorter.data.cloud.CloudProvider.ONEDRIVE.name)
            }
        }
    }

    // S0991/S0992: single action source shared by the type-screen entries and the SFTP-header buttons,
    // so the companion import path is wired once rather than duplicated per placement.
    private fun launchCompanionFileImport() {
        com.sza.fastmediasorter.utils.UserActionLogger.logButtonClick("ImportCompanionConfig", "AddResource")
        companionConfigPickerLauncher.launch(arrayOf("*/*"))
    }

    private fun launchCompanionQrScan() {
        com.sza.fastmediasorter.utils.UserActionLogger.logButtonClick("ScanCompanionQr", "AddResource")
        companionQrScanLauncher.launch(
            com.sza.fastmediasorter.ui.companionimport.qr.CompanionQrScanActivity.createIntent(this)
        )
    }

    private fun openCompanionPublishGuide() {
        com.sza.fastmediasorter.utils.UserActionLogger.logButtonClick("CompanionPublishGuide", "AddResource")
        val factory = com.sza.fastmediasorter.ui.common.support.SupportIntentFactory
        try {
            startActivity(factory.openUrl(factory.companionPublishGuideUrl()))
        } catch (e: android.content.ActivityNotFoundException) {
            Timber.w(e, "No browser to open companion publish-folders guide")
            Toast.makeText(this, R.string.settings_no_browser_for_docs, Toast.LENGTH_SHORT).show()
        }
    }

    private var isTvProfile: Boolean = false

    private fun isTvExperience(): Boolean = isTvDevice() || isTvProfile

    /** Barcode/QR import needs a camera and makes no sense on TV hardware or TV / media box profiles. */
    private fun isBarcodeImportAvailable(): Boolean =
        !isTvExperience() && packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_ANY)

    override fun observeData() {
        copyResourceId?.let { viewModel.loadResourceForCopy(it) }

        collectOnLifecycle(viewModel.isTvProfile) { tvProfile ->
            if (isTvProfile != tvProfile) {
                isTvProfile = tvProfile
                val isTv = isTvExperience()
                formManager.applyFlavorRestrictions(isTv)
                val barcodeAvailable = isBarcodeImportAvailable()
                binding.btnImportFromBarcode.isVisible = barcodeAvailable
                forms.sftpOrNull?.btnSftpScanCompanionQr?.isVisible = barcodeAvailable
            }
        }

        collectOnLifecycle(viewModel.state) { state ->
            val localResources = state.resourcesToAdd.filter { it.type == ResourceType.LOCAL }

            resourceToAddAdapter.setSizeFilteredOutByPath(state.sizeFilteredOutByPath)
            resourceToAddAdapter.submitList(localResources)
            resourceToAddAdapter.setSelectedPaths(state.selectedPaths)
            renderLocalResources(state)
        }

        collectOnLifecycle(viewModel.loading) { binding.progressBar.isVisible = it }

        collectOnLifecycle(viewModel.events) { event ->
            when (event) {
                is AddResourceEvent.ShowAccountPicker -> connectionManager.showAccountPicker(
                    event.providerName,
                    event.accounts
                )
                is AddResourceEvent.ShowError -> connectionManager.showError(event.message)
                is AddResourceEvent.ShowMessage -> showStagingMessage(event)
                is AddResourceEvent.ShowTestResult -> connectionManager.showTestResultDialog(
                    event.message,
                    event.isSuccess,
                    event.presentedFingerprint
                )
                is AddResourceEvent.LoadResourceForCopy -> prefillCopy(event)
                is AddResourceEvent.ResourcesAdded -> routeResourcesAdded(
                    createdResourceIds = event.createdResourceIds,
                    requestSystemPin = event.requestSystemPin,
                )
                AddResourceEvent.ShowNoSharesFound -> connectionManager.showNoSharesFoundDialog()
                is AddResourceEvent.ShowSharePicker -> connectionManager.showSharePickerDialog(
                    event.server,
                    event.shares,
                    event.manualShares
                )
                AddResourceEvent.ShowLocalNetworkPermission -> connectionManager.showLocalNetworkPermissionRationale()
                is AddResourceEvent.CompanionPasswordRequired -> connectionManager.showCompanionPasswordPrompt(event)
            }
        }

        connectionManager.observeAuthEvents()
    }

    /** A restored form already holds the source values plus the user's edits, so it is left alone. */
    private fun prefillCopy(event: AddResourceEvent.LoadResourceForCopy) {
        if (formRestoreManager.hasSavedForm) return
        Timber.d("LoadResourceForCopy event: ${event.resource.name}, type=${event.resource.type}")
        helper.preFillResourceData(
            event.resource,
            event.username,
            event.password,
            event.domain,
            event.sshKey,
            event.sshPassphrase
        )
    }

    /** Writes only to an inflated local form; the form's inflation hook replays the current state. */
    private fun renderLocalResources(state: AddResourceState) {
        val hasLocal = state.resourcesToAdd.any { it.type == ResourceType.LOCAL }
        binding.btnAddToResources.isVisible = hasLocal
        forms.localOrNull?.let {
            it.tvResourcesToAdd.isVisible = hasLocal
            it.rvResourcesToAdd.isVisible = hasLocal
        }
    }

    /**
     * S1423/S2859: closes the screen. A creation from inside the app still places its tiles into an
     * existing Resources section (S4088) and nowhere else. On a home-screen handoff the S2859
     * desktop placement runs first - the created resources land in the launcher's Resources
     * section - and the S1423 system pin is requested only on a foreign home screen, where the
     * section tile cannot reach (strategic ADR-2). `finish()` runs after the awaited work, never
     * before - finishing cancels `lifecycleScope` and would drop it. Silence when no pin was
     * requested is deliberate: the add confirmation has already been shown and the tile appearing
     * is the confirmation.
     */
    private fun routeResourcesAdded(createdResourceIds: List<Long>, requestSystemPin: Boolean = true) {
        lifecycleScope.launch {
            val pinMessage = createdResourcePlacementManager.completeResourceCreation(
                context = this@AddResourceActivity,
                resourceIds = createdResourceIds,
                pinShortcutOnCreate = pinShortcutOnCreate,
                pinManager = createdResourcePinManager,
                requestSystemPin = pinShortcutOnCreate && requestSystemPin,
            )
            if (pinMessage != null) {
                Toast.makeText(this@AddResourceActivity, pinMessage, Toast.LENGTH_LONG).show()
            }
            finishAfterHeldMessage()
        }
    }

    private fun placeCreatedResourcesWithoutFinish(createdResourceIds: List<Long>) {
        if (createdResourceIds.isEmpty()) return
        lifecycleScope.launch {
            val pinMessage = createdResourcePlacementManager.completeResourceCreation(
                context = this@AddResourceActivity,
                resourceIds = createdResourceIds,
                pinShortcutOnCreate = pinShortcutOnCreate,
                pinManager = createdResourcePinManager,
            )
            if (pinMessage != null) {
                Toast.makeText(this@AddResourceActivity, pinMessage, Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * Completed when the held add confirmation leaves the screen. Set by [showStagingMessage] right
     * before [routeResourcesAdded] runs, because the view model sends the message ahead of the
     * resources-added event and the collector handles them in that order.
     */
    private var closeHoldDismissed: CompletableDeferred<Unit>? = null

    /**
     * S4848: a Snackbar leaves with its activity, so a close that follows a held confirmation waits
     * for it first. The deferred is completed when the Snackbar is gone, so a message that has already
     * left the screen releases the wait at once instead of hanging the close.
     */
    private suspend fun finishAfterHeldMessage() {
        closeHoldDismissed?.await()
        finish()
    }

    /**
     * S4848: a Toast is one short thought readable at a glance, and it cannot show a list of names. The
     * add result keeps its names on a Snackbar; the held form stays on screen for its full long duration.
     */
    private fun showStagingMessage(request: AddResourceEvent.ShowMessage) {
        val snackbar = Snackbar.make(
            binding.root,
            request.message,
            if (request.awaitDismissBeforeClose) Snackbar.LENGTH_LONG else Snackbar.LENGTH_SHORT
        ).apply {
            if (binding.btnAddToResources.isVisible) {
                anchorView = binding.btnAddToResources
            }
        }
        if (request.awaitDismissBeforeClose) {
            val dismissed = CompletableDeferred<Unit>()
            closeHoldDismissed = dismissed
            snackbar.addCallback(object : Snackbar.Callback() {
                override fun onDismissed(transientBottomBar: Snackbar?, event: Int) {
                    transientBottomBar?.removeCallback(this)
                    dismissed.complete(Unit)
                }
            })
        }
        snackbar.show()
    }

    override fun onResumeWithViews() {
        connectionManager.handleResume()
        if (forms.cloudOrNull?.root?.isVisible == true) {
            connectionManager.updateCloudStorageStatus()
        }
        // S1992: the all-files-access screen returns no activity result, so a grant made there is
        // read here instead. lateinit, so guard - an early finish() can resume before setupViews().
        if (::scanManager.isInitialized) scanManager.onHostResumed()
    }

    // ========== Section Navigation ==========

    /**
     * S3356: the four `show*` functions below are the only writers of branch visibility - the copy
     * flow lands through them too - so this is the single point where the sensitive answer moves.
     */
    internal fun setCredentialBranch(showsCredentials: Boolean) {
        if (showsCredentialBranch == showsCredentials) return
        showsCredentialBranch = showsCredentials
        refreshSecureFlag()
    }

    internal fun showLocalFolderOptions() {
        setCredentialBranch(false)
        binding.scrollResourceTypes.isVisible = false
        binding.layoutResourceTypes.visibility = android.view.View.GONE
        binding.tvTitle.visibility = android.view.View.GONE
        binding.toolbar.title = getString(R.string.add_local_folder)
        forms.local.root.visibility = android.view.View.VISIBLE
    }

    internal fun showSmbFolderOptions(afterDefaults: (() -> Unit)? = null) {
        setCredentialBranch(true)
        binding.scrollResourceTypes.isVisible = false
        binding.layoutResourceTypes.isVisible = false
        binding.tvTitle.isVisible = false
        binding.toolbar.title = if (copyResourceId == null) {
            getString(R.string.create_network_resource_smb)
        } else {
            getString(R.string.copy_resource_title)
        }
        forms.smb.root.isVisible = true
        forms.sftpOrNull?.root?.isVisible = false
        formManager.setupIpAddressField()
        formManager.initSmbMediaTypes(afterDefaults)
    }

    internal fun showSftpFolderOptions(afterDefaults: (() -> Unit)? = null) {
        setCredentialBranch(true)
        binding.scrollResourceTypes.isVisible = false
        binding.layoutResourceTypes.isVisible = false
        binding.tvTitle.isVisible = false
        binding.toolbar.title = getString(R.string.add_sftp_ftp_title)
        forms.smbOrNull?.root?.isVisible = false
        forms.sftp.root.isVisible = true
        forms.cloudOrNull?.root?.isVisible = false
        if (forms.sftp.etSftpPort.text.isNullOrBlank()) forms.sftp.etSftpPort.setText(R.string.default_sftp_port)
        forms.sftp.rbSftp.isChecked = true
        // SFTP is the default protocol here; ensure the SSH-only host-key block is shown even when the radio state is unchanged.
        forms.sftp.cardSftpServerVerification.isVisible = true
        formManager.initSftpMediaTypes(afterDefaults)
    }

    internal fun showCloudStorageOptions() {
        setCredentialBranch(false)
        binding.scrollResourceTypes.isVisible = false
        binding.layoutResourceTypes.isVisible = false
        binding.tvTitle.isVisible = false
        binding.toolbar.title = getString(R.string.cloud_storage)
        forms.smbOrNull?.root?.isVisible = false
        forms.sftpOrNull?.root?.isVisible = false
        forms.cloud.root.isVisible = true
        connectionManager.updateCloudStorageStatus()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == com.sza.fastmediasorter.core.util.PermissionHelper.REQUEST_CODE_LOCAL_NETWORK) {
            com.sza.fastmediasorter.core.util.PermissionHelper.onLocalNetworkPermissionResult(this, grantResults)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyboardDelegate.handleKeyDown(keyCode, event)) return true
        return super.onKeyDown(keyCode, event)
    }

    companion object {
        private const val EXTRA_COPY_RESOURCE_ID = "extra_copy_resource_id"
        private const val EXTRA_PRESELECTED_TAB = "extra_preselected_tab"
        private const val EXTRA_PIN_SHORTCUT_ON_CREATE =
            CreatedResourcePlacementManager.EXTRA_PIN_SHORTCUT_ON_CREATE
        private const val EXTRA_OPEN_MY_DEVICES_DIRECTORY = "extra_open_my_devices_directory"
        internal const val DEFAULT_SMB_PORT = 445

        /**
         * S1423: [pinShortcutOnCreate] defaults to off so creation from inside the app keeps pinning
         * nothing; only a home-screen entry point opts in.
         */
        fun createIntent(
            context: Context,
            copyResourceId: Long? = null,
            preselectedTab: com.sza.fastmediasorter.ui.main.ResourceTab? = null,
            pinShortcutOnCreate: Boolean = false,
            openMyDevicesDirectory: Boolean = false,
        ): Intent {
            return Intent(context, AddResourceActivity::class.java).apply {
                copyResourceId?.let { putExtra(EXTRA_COPY_RESOURCE_ID, it) }
                preselectedTab?.let { putExtra(EXTRA_PRESELECTED_TAB, it.name) }
                if (pinShortcutOnCreate) {
                    putExtra(EXTRA_PIN_SHORTCUT_ON_CREATE, true)
                }
                if (openMyDevicesDirectory) {
                    putExtra(EXTRA_OPEN_MY_DEVICES_DIRECTORY, true)
                }
            }
        }
    }
}
