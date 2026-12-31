package com.sza.fastmediasorter.ui.settings.fragments

import android.content.res.Configuration
import android.graphics.Rect
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.net.toUri
import androidx.core.view.isVisible
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import com.sza.fastmediasorter.BuildConfig
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.core.launcher.LauncherPrimaryWindowManager
import com.sza.fastmediasorter.core.launcher.LauncherRoleManager
import com.sza.fastmediasorter.core.logging.LogExportHelper
import com.sza.fastmediasorter.core.orientation.isWideLayout
import com.sza.fastmediasorter.core.power.PowerStateObserver
import com.sza.fastmediasorter.core.screencapture.MenuScreenshotLauncher
import com.sza.fastmediasorter.data.repository.AudioMetadataCacheRepository
import com.sza.fastmediasorter.databinding.FragmentSettingsGeneralBinding
import com.sza.fastmediasorter.domain.launcher.LauncherModeContract
import com.sza.fastmediasorter.domain.model.DeviceStorageState
import com.sza.fastmediasorter.domain.model.transfer.TransferDataKind
import com.sza.fastmediasorter.domain.repository.StreamingCacheRepository
import com.sza.fastmediasorter.domain.usecase.CalculateOptimalCacheSizeUseCase
import com.sza.fastmediasorter.domain.usecase.CredentialAuditor
import com.sza.fastmediasorter.domain.usecase.DeleteUnusedCredentialsUseCase
import com.sza.fastmediasorter.domain.usecase.EnsureAllFilesPredefinedResourceUseCase
import com.sza.fastmediasorter.domain.usecase.SaveTextFileToResourceUseCase
import com.sza.fastmediasorter.domain.usecase.sftpserver.ManageExchangeGrantsUseCase
import com.sza.fastmediasorter.domain.usecase.sftpserver.ManageExchangeProducerUseCase
import com.sza.fastmediasorter.domain.usecase.sftpserver.ManageSftpServerUseCase
import com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionHeader
import com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionsManager
import com.sza.fastmediasorter.ui.delivery.ExtensionsManagerFragment
import com.sza.fastmediasorter.ui.exchange.MyDevicesActivity
import com.sza.fastmediasorter.ui.settings.BackupRestoreViewModel
import com.sza.fastmediasorter.ui.settings.DataTransferDialogFragment
import com.sza.fastmediasorter.ui.settings.LauncherSettingsViewModel
import com.sza.fastmediasorter.ui.settings.SettingsActivity
import com.sza.fastmediasorter.ui.settings.SettingsProfileViewModel
import com.sza.fastmediasorter.ui.settings.SettingsViewModel
import com.sza.fastmediasorter.ui.settings.auth.AuthSessionsActivity
import com.sza.fastmediasorter.ui.settings.cloud.CrossDevicePacketListDialogFragment
import com.sza.fastmediasorter.ui.settings.helpers.GeneralSettingsActionHelpers
import com.sza.fastmediasorter.ui.settings.helpers.GeneralSettingsBackupHelper
import com.sza.fastmediasorter.ui.settings.helpers.GeneralSettingsCacheHelper
import com.sza.fastmediasorter.ui.settings.helpers.GeneralSettingsCredentialHelper
import com.sza.fastmediasorter.ui.settings.helpers.GeneralSettingsGridCellSizeHelper
import com.sza.fastmediasorter.ui.settings.helpers.GeneralSettingsHostContext
import com.sza.fastmediasorter.ui.settings.helpers.GeneralSettingsImportExportHelper
import com.sza.fastmediasorter.ui.settings.helpers.GeneralSettingsLauncherHelper
import com.sza.fastmediasorter.ui.settings.helpers.GeneralSettingsLogHelper
import com.sza.fastmediasorter.ui.settings.helpers.GeneralSettingsObserversHelper
import com.sza.fastmediasorter.ui.settings.helpers.GeneralSettingsPrefetchHelper
import com.sza.fastmediasorter.ui.settings.helpers.GeneralSettingsProfileHelper
import com.sza.fastmediasorter.ui.settings.helpers.GeneralSettingsResetHelper
import com.sza.fastmediasorter.ui.settings.helpers.GeneralSettingsViewSetupHelper
import com.sza.fastmediasorter.ui.settings.helpers.SftpServerSettingsPanelManager
import com.sza.fastmediasorter.ui.settings.helpers.UnusedCredentialsHelper
import com.sza.fastmediasorter.ui.settings.ticket.TicketComposerActivity
import com.sza.fastmediasorter.utils.collectOnLifecycle
import com.sza.fastmediasorter.utils.viewScoped
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.Locale
import javax.inject.Inject

// S1161: extends BaseSettingsFragment so the two-column grid for collapsed groups is installed here too.
// Three of the four top-level tabs extended Fragment directly, so the landscape columns reached only
// Management - the rule is meant to hold on every tab, including a build's own extension tabs.
@AndroidEntryPoint
@android.annotation.SuppressLint("SetTextI18n")
class GeneralSettingsFragment : BaseSettingsFragment() {

    private var _binding: FragmentSettingsGeneralBinding? = null
    private val binding get() = _binding!!

    @Inject lateinit var audioMetadataCacheRepository: AudioMetadataCacheRepository

    @Inject lateinit var credentialAuditor: CredentialAuditor

    @Inject lateinit var deleteUnusedCredentialsUseCase: DeleteUnusedCredentialsUseCase

    @Inject lateinit var streamingCacheRepository: StreamingCacheRepository

    /** S2707: the power-saving row needs the device fact, not a setting, to explain a dead threshold. */
    @Inject lateinit var powerStateObserver: PowerStateObserver

    @Inject lateinit var ensureAllFilesPredefinedResourceUseCase: EnsureAllFilesPredefinedResourceUseCase

    @Inject lateinit var saveTextFileToResourceUseCase: SaveTextFileToResourceUseCase

    // S1088 / S3024: gate + role plumbing and primary window policy for the General -> Interface settings.
    @Inject lateinit var launcherModeContract: LauncherModeContract

    @Inject lateinit var launcherRoleManager: LauncherRoleManager

    @Inject lateinit var launcherPrimaryWindowManager: LauncherPrimaryWindowManager

    // S1052: empty except on standard + noLegal (shared capture engine binds the menu launcher).
    // Gates the debug-only screenshot-test button relocated into the General-tab debug section.
    @Inject
    lateinit var menuScreenshotLaunchers: Set<@JvmSuppressWildcards MenuScreenshotLauncher>

    // S0547: gate the Downloadable Extensions row - lite/photos ship no downloadable sets, so the
    // screen would open empty. Same contract the welcome page already uses.
    @Inject lateinit var capabilityAvailability: com.sza.fastmediasorter.core.capability.CapabilityAvailability

    // S0391: gate decides whether the cloud group toggle row is visible on this flavor.
    @Inject lateinit var remoteSourceAvailabilityGate:
        com.sza.fastmediasorter.core.capability.RemoteSourceAvailabilityGate

    // S1190: asks Play for the chosen interface language before the switch is applied.
    @Inject lateinit var languageSplitInstaller: com.sza.fastmediasorter.core.util.LanguageSplitInstaller

    // S4949: the About companion lines link the store this build came from.
    @Inject lateinit var installSourceProvider: com.sza.fastmediasorter.core.capability.InstallSourceProvider

    private val viewModel: SettingsViewModel by activityViewModels()
    private val backupViewModel: BackupRestoreViewModel by viewModels()

    // S0200 Phase 06: ViewModel for the new "Google Account" Settings card.
    private val googleAccountViewModel: com.sza.fastmediasorter.ui.settings.GoogleAccountSettingsViewModel by viewModels()
    private val profileViewModel: SettingsProfileViewModel by viewModels()
    private val launcherViewModel: LauncherSettingsViewModel by viewModels()

    @Inject lateinit var cctChecker: com.sza.fastmediasorter.data.browser.CctAvailabilityChecker

    // S3041: embedded SFTP server card.
    @Inject lateinit var manageSftpServerUseCase: ManageSftpServerUseCase

    @Inject lateinit var manageExchangeProducerUseCase: ManageExchangeProducerUseCase

    @Inject lateinit var manageExchangeGrantsUseCase: ManageExchangeGrantsUseCase

    @Inject lateinit var mediaCapabilities: MediaCapabilities

    // Shared flag passed as lambdas to helpers that need to suppress listeners during programmatic updates
    private var isUpdatingSpinner = false

    // Activity result launchers must be registered at construction time (before onCreateView)
    private val importCredentialsLauncher: androidx.activity.result.ActivityResultLauncher<Array<String>> =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { credentialHelper.importCredentialsFromUri(it) }
        }

    private val importSettingsFileLauncher: androidx.activity.result.ActivityResultLauncher<String> =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            uri?.let { importExportHelper.importSettingsFromUri(it) }
        }

    private val saveLogsLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) {
            // Application context: the Toast must not depend on a view a tab swap may destroy mid-write.
            val appContext = requireContext().applicationContext
            lifecycleScope.launch {
                val result = LogExportHelper.writeZipToUri(appContext, uri)
                when (result) {
                    LogExportHelper.ExportResult.SaveSuccess ->
                        Toast.makeText(appContext, R.string.save_logs_success, Toast.LENGTH_SHORT).show()
                    LogExportHelper.ExportResult.NoLogs ->
                        Toast.makeText(appContext, R.string.export_logs_no_files, Toast.LENGTH_SHORT).show()
                    is LogExportHelper.ExportResult.Error ->
                        Toast.makeText(appContext, result.message, Toast.LENGTH_SHORT).show()
                    else -> Unit
                }
            }
        }
    }

    // S0404/S1107: returns from the API 29+ role dialog / home-settings screen; only refreshes the toggle
    // to the real component-enabled state (enabling the mode already happened before this launched). The
    // chooser can return after a tab swap nulls _binding, so guard before touching the view.
    private val launcherRoleLauncher: androidx.activity.result.ActivityResultLauncher<android.content.Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            // S1107: settles the onboarding request early when the result does reach us. It often does not -
            // the role dialog rebuilds the task and destroys this Fragment first - so the manager settles it
            // from durable state on the next visit as well; this is the fast path, not the guarantee.
            launcherRoleManager.clearRoleRequestPending()
            if (_binding != null) launcherHelper.refreshState()
        }

    // S0491: favorites + resource-share export/import SAF launchers (registered before STARTED, handled by backupHelper).
    private val importFavoritesLauncher: androidx.activity.result.ActivityResultLauncher<Array<String>> =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { backupViewModel.previewFavoritesImport(it) }
        }

    private val exportResourcesLauncher: androidx.activity.result.ActivityResultLauncher<String> =
        registerForActivityResult(
            ActivityResultContracts.CreateDocument(com.sza.fastmediasorter.domain.model.ResourceShareFormat.MIME_TYPE)
        ) { uri ->
            uri?.let { backupViewModel.exportAllResources(it) }
        }

    private val importResourcesLauncher: androidx.activity.result.ActivityResultLauncher<Array<String>> =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { backupViewModel.previewResourceImport(it) }
        }

    private val sftpServerRootPickerLauncher: androidx.activity.result.ActivityResultLauncher<android.content.Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (_binding != null) sftpServerPanel.onRootPickerResult(result.resultCode, result.data)
        }

    private val calculateOptimalCacheSizeUseCase by lazy { CalculateOptimalCacheSizeUseCase() }

    private val sftpServerPanel by viewScoped {
        SftpServerSettingsPanelManager(
            fragment = this,
            binding = binding,
            manageSftpServer = manageSftpServerUseCase,
            manageExchangeProducer = manageExchangeProducerUseCase,
            manageExchangeGrants = manageExchangeGrantsUseCase,
            capabilityAvailability = capabilityAvailability,
            mediaCapabilities = mediaCapabilities,
            launchRootPicker = sftpServerRootPickerLauncher::launch,
        )
    }

    // Helpers that capture binding are view-scoped: a new view on this instance gets new helpers
    // instead of ones wired to the destroyed binding. The rest stay plain lazy fields.
    private val sectionsManager by lazy { CollapsibleSectionsManager(requireContext()) }

    /** S1967: hands the base the sections this tab registered, so a search jump can open one. */
    override fun collapsibleSections(): CollapsibleSectionsManager = sectionsManager

    override fun expandSectionForSearchTarget(ancestorIds: List<Int>) {
        super.expandSectionForSearchTarget(ancestorIds)
        if (_binding != null) sftpServerPanel.revealForSearch(ancestorIds)
    }

    private val resetHelper by viewScoped { GeneralSettingsResetHelper(binding, viewModel, profileViewModel, this) }
    private val logHelper by viewScoped {
        GeneralSettingsLogHelper(
            binding = binding,
            fragment = this,
            saveLogsLauncher = saveLogsLauncher,
            getDestinationsUseCase = viewModel.getDestinationsUseCase,
            saveTextFileToResourceUseCase = saveTextFileToResourceUseCase,
        )
    }
    private val importExportHelper by viewScoped {
        GeneralSettingsImportExportHelper(binding, viewModel, this, importSettingsFileLauncher)
    }
    private val credentialHelper by lazy {
        GeneralSettingsCredentialHelper(viewModel, this, importCredentialsLauncher)
    }

    // S1649: the unused-credentials row lives in its own helper for the same reason the cache row
    // does - the fragment stays a wiring point rather than growing another screen's logic.
    private val unusedCredentialsHelper by viewScoped {
        UnusedCredentialsHelper(binding, this, credentialAuditor, deleteUnusedCredentialsUseCase)
    }
    private val cacheHelper by viewScoped {
        GeneralSettingsCacheHelper(
            binding,
            viewModel,
            this,
            audioMetadataCacheRepository,
            calculateOptimalCacheSizeUseCase,
            { isUpdatingSpinner = it },
        )
    }
    private val backupHelper by viewScoped {
        GeneralSettingsBackupHelper(
            binding,
            this,
            backupViewModel,
            importFavoritesLauncher,
            exportResourcesLauncher,
            importResourcesLauncher,
        )
    }
    private val googleAccountHelper by lazy {
        com.sza.fastmediasorter.ui.settings.helpers.GoogleAccountSettingsHelper(
            this,
            googleAccountViewModel,
            cctChecker
        )
    }
    private val prefetchHelper by viewScoped {
        GeneralSettingsPrefetchHelper(binding, viewModel, this, streamingCacheRepository)
    }
    private val gridCellSizeHelper by viewScoped {
        GeneralSettingsGridCellSizeHelper(binding, viewModel, this)
    }
    private val observersHelper by viewScoped {
        GeneralSettingsObserversHelper(
            binding,
            viewModel,
            this,
            { isUpdatingSpinner },
            { isUpdatingSpinner = it },
            capabilityAvailability,
            powerStateObserver.batteryLevelUnavailable,
            powerStateObserver.decision,
        )
    }
    private val viewSetupHelper by viewScoped {
        GeneralSettingsViewSetupHelper(
            hostContext = GeneralSettingsHostContext(binding, viewModel, this),
            isUpdatingSpinner = this::isUpdatingSpinner,
            actionHelpers = GeneralSettingsActionHelpers(
                cacheHelper,
                importExportHelper,
                credentialHelper,
                logHelper,
                resetHelper,
            ),
            ensureAllFilesPredefinedResourceUseCase = ensureAllFilesPredefinedResourceUseCase,
            remoteSourceAvailabilityGate = remoteSourceAvailabilityGate,
            languageSplitInstaller = languageSplitInstaller,
            installSourceProvider = installSourceProvider,
        )
    }

    // S0328: color theme spinner (Auto/Light/Dark) in General → Interface, after the language spinner.
    private val colorThemeHelper by viewScoped {
        com.sza.fastmediasorter.ui.settings.helpers.GeneralSettingsColorThemeHelper(
            binding,
            viewModel,
            this,
            { isUpdatingSpinner },
            { isUpdatingSpinner = it }
        )
    }
    private val profileHelper by viewScoped {
        GeneralSettingsProfileHelper(
            binding = binding,
            viewModel = profileViewModel,
            launcherViewModel = launcherViewModel,
            launcherModeContract = launcherModeContract,
            launcherPrimaryWindowManager = launcherPrimaryWindowManager,
            launcherRoleManager = launcherRoleManager,
            fragment = this,
        )
    }
    private val launcherHelper by viewScoped {
        GeneralSettingsLauncherHelper(
            binding,
            this,
            launcherModeContract,
            launcherRoleManager,
            launcherPrimaryWindowManager,
            launcherRoleLauncher,
        )
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentSettingsGeneralBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        // Row stacking now runs in BaseSettingsFragment, before the group cards are moved into the grid.
        // Repeating it here would re-stack an already re-parented tree.
        super.onViewCreated(view, savedInstanceState)
        setupGmsBanner()
        setupSavedAuthorizationsRow()
        setupDataTransferRow()
        setupCrossDeviceQueueRow()
        setupTicketInboxRow()
        logHelper.setupVersionInfo()
        // S0200 Phase 06: bind the new Google Account card after the layout is inflated.
        // S1693: stays findViewById - the card is included TWICE in this layout (bare includes, no
        // include-tag id), so no unambiguous binding field exists and the first-match lookup is the
        // contract the re-parented tree relies on.
        val googleSignInAvailable = capabilityAvailability.isCloudAvailable() &&
            com.sza.fastmediasorter.core.util.GmsAvailabilityChecker.isPlayServicesPresent(requireContext())
        view.findViewById<View>(R.id.cardGoogleAccount)?.let { card ->
            if (googleSignInAvailable) {
                googleAccountHelper.bind(card)
            } else {
                card.visibility = View.GONE
            }
        }
        viewSetupHelper.setup()
        colorThemeHelper.setup()
        profileHelper.setup()
        prefetchHelper.setup()
        collectOnLifecycle(viewModel.settings) { settings -> prefetchHelper.updateFromSettings(settings) }
        gridCellSizeHelper.setup()
        collectOnLifecycle(viewModel.settings) { settings -> gridCellSizeHelper.updateFromSettings(settings) }
        observersHelper.observeData()
        observersHelper.observeManualNetworkSyncState()
        observersHelper.refreshLastSyncStatus()
        cacheHelper.checkAndSuggestOptimalCacheSize()
        unusedCredentialsHelper.bind()
        sftpServerPanel.bind()
        setupGeneralLayouts()
        setupCollapsibleSections()
        expandExchangeSectionFromIntent()
        launcherHelper.setup()
        setupScreenshotTestButton()
        backupHelper.setupBackupButtons(googleDriveBackupAvailable = googleSignInAvailable)
        if (googleSignInAvailable) {
            backupHelper.observeBackupState()
            backupHelper.updateBackupAccountInfo()
        }
        backupHelper.setupExportImportButtons()
        backupHelper.observeExportImportState()
        importExportHelper.restoreImportPrompt()
        collectOnLifecycle(viewModel.deviceStorage) { state ->
            val text = when (state) {
                is DeviceStorageState.Success ->
                    getString(R.string.unit_size_gb, String.format(Locale.getDefault(), "%.1f", state.availableGb))
                is DeviceStorageState.Error -> state.message
            }
            binding.textDeviceStorageValue?.text = text
        }
        binding.btnDeviceStorageRefresh?.setOnClickListener {
            viewModel.refreshDeviceStorage()
        }
        binding.btnPermissionsManagement?.setOnClickListener {
            requireActivity().supportFragmentManager
                .beginTransaction()
                .replace(android.R.id.content, PermissionsManagementFragment())
                .addToBackStack(null)
                .commit()
        }
        // S0386 Phase 10: app-wide Downloadable Extensions aggregator lives on the General tab. Uses
        // the activity FragmentManager so the full-screen overlay attaches to a real container.
        // S0547: hide on flavors with nothing to download (lite/photos) - mirrors the welcome page gate.
        if (!capabilityAvailability.isExtensionsScreenAvailable(requireContext())) {
            binding.btnDownloadableExtensions?.visibility = View.GONE
        } else {
            binding.btnDownloadableExtensions?.setOnClickListener {
                requireActivity().supportFragmentManager
                    .beginTransaction()
                    .add(android.R.id.content, ExtensionsManagerFragment(), ExtensionsManagerFragment.TAG)
                    .addToBackStack(null)
                    .commit()
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        setupGeneralLayouts()
    }

    override fun onResume() {
        super.onResume()
        cacheHelper.updateCacheSize()
        observersHelper.refreshLastSyncStatus()
        launcherHelper.refreshState()
        // S1107: arm the onboarding HOME-role deep-link. The helper defers the actual request past the
        // first-run Settings recreation storm so it fires from a storm-surviving instance (issuing it from
        // a doomed instance made RequestRoleActivity resolve a null caller). Safe to call every onResume:
        // the helper self-guards against double-scheduling, and a request already issued settles here.
        launcherHelper.handleLauncherRoleDeepLink()
    }

    // S3292/S3295: leaving the screen does not move focus out of the freely typeable icon-size and
    // sync-interval fields, so their typed values would be thrown away unread. Commit here, while
    // the binding is still alive.
    override fun onPause() {
        viewSetupHelper.commitPendingIconSize()
        viewSetupHelper.commitPendingSyncInterval()
        super.onPause()
    }

    override fun onDestroyView() {
        profileHelper.release()
        observersHelper.dismissManualSyncProgressDialog()
        sectionsManager.clear()
        super.onDestroyView()
        _binding = null
    }

    // S1565: one call, and nothing more. Which kinds and which media the menu offers is
    // DataTransferMenuManager's decision, made inside the dialog.
    private fun setupDataTransferRow() {
        binding.rowDataTransfer.setOnRowClickListener {
            DataTransferDialogFragment().show(
                parentFragmentManager,
                DataTransferDialogFragment.TAG
            )
        }
        observeStagedTransferDocument()
    }

    // S3040: the pending-packet queue lives in the same App data card as the S1565 menu - the
    // strategic section 0 anchor "Settings -> Data / Cloud Transfer". Sending settings happens
    // inside the queue dialog, so the queue needs no send row of its own on the card.
    private fun setupCrossDeviceQueueRow() {
        binding.rowCrossDevicePackets.isVisible = capabilityAvailability.isCloudAvailable()
        binding.rowCrossDevicePackets.setOnRowClickListener {
            CrossDevicePacketListDialogFragment().show(
                parentFragmentManager,
                CrossDevicePacketListDialogFragment.TAG
            )
        }
    }

    // S4554: the third App data entry - a ticket filed into the SZA ticket inbox on the same Drive.
    // S4914: the composer is a full-screen form, no longer a dialog over this screen.
    private fun setupTicketInboxRow() {
        binding.rowTicketInbox.isVisible = capabilityAvailability.isCloudAvailable()
        binding.rowTicketInbox.setOnRowClickListener {
            startActivity(TicketComposerActivity.createIntent(requireContext()))
        }
    }

    /**
     * S1565: favorites and resources are applied through a preview the user answers, so the menu
     * stages those bytes as a document and hands it here. Strategic 5.1 requires the Drive path to
     * reach the same preview as a device file, which is what these two calls are.
     */
    private fun observeStagedTransferDocument() {
        parentFragmentManager.setFragmentResultListener(
            DataTransferDialogFragment.RESULT_KEY,
            viewLifecycleOwner
        ) { _, bundle ->
            val raw = bundle.getString(DataTransferDialogFragment.RESULT_URI)
            val uri = raw?.toUri() ?: return@setFragmentResultListener
            when (bundle.getString(DataTransferDialogFragment.RESULT_KIND)) {
                TransferDataKind.FAVORITES.name -> backupViewModel.previewFavoritesImport(uri)
                TransferDataKind.RESOURCES.name -> backupViewModel.previewResourceImport(uri)
                else -> Timber.w("Staged transfer document arrived for a kind that has no preview flow")
            }
        }
    }

    // S0255: Wire the saved-authorizations row inside the new "Authorization" group.
    // S0567: the SettingsSelectionRow owns the tooltip via ssr_help*; only the row click is wired here.
    // Row stays always enabled per strategic decision §6.2.
    private fun setupSavedAuthorizationsRow() {
        binding.rowSavedAuthorizations.setOnRowClickListener {
            AuthSessionsActivity.start(requireContext())
        }
        // S4116: the exchange account is shared by resources, broadcasts, the watch and cast, so it has its
        // own screen; a consumer needs only network sources, never the embedded server.
        binding.rowMyDevices.isVisible = mediaCapabilities.supportsLocalNetworkSources
        binding.rowMyDevices.setOnRowClickListener { MyDevicesActivity.start(requireContext()) }
    }

    // S1052: menu-screenshot test is a debug-only tool relocated here from the destinations tab. The
    // enclosing debug section is already BuildConfig.DEBUG-gated; the button adds the flavor axis -
    // shown only when a MenuScreenshotLauncher is bound (standard + noLegal). Mirrors the composite
    // gate in SettingsSearchCapabilityGate so search visibility cannot drift from UI visibility.
    private fun setupScreenshotTestButton() {
        val launcher = menuScreenshotLaunchers.firstOrNull()
        binding.btnTakeScreenshotNow.isVisible = BuildConfig.DEBUG && launcher != null
        if (BuildConfig.DEBUG && launcher != null) {
            binding.btnTakeScreenshotNow.setOnClickListener {
                launcher.launch(requireActivity())
            }
        }
    }

    private fun setupGmsBanner() {
        if (com.sza.fastmediasorter.core.util.GmsAvailabilityChecker.isOk) {
            binding.tvGmsSettingsLink.visibility = View.GONE
            return
        }
        binding.tvGmsSettingsLink.visibility = View.VISIBLE
        binding.tvGmsSettingsLink.setOnClickListener {
            com.sza.fastmediasorter.core.util.GmsAvailabilityChecker.openPlayServicesInStore(requireContext())
        }
    }

    // S0535: unified collapsible groups - one orchestrator + consolidated store, default collapsed.
    // Invisible headers (flavor-gated sections) are skipped so their bodies stay hidden.
    private fun setupCollapsibleSections() {
        fun register(header: CollapsibleSectionHeader, container: View, key: String) {
            if (!header.isVisible) return
            sectionsManager.register(header, container, key, defaultExpanded = false)
        }
        register(binding.headerInterface, binding.containerInterface, "general__interface")
        register(
            binding.headerMainWindowInterface,
            binding.containerMainWindowInterface,
            "general__main_window_interface",
        )
        register(binding.headerFileBrowser, binding.containerFileBrowser, "general__file_browser")
        register(binding.headerRemoteSources, binding.containerRemoteSources, "general__remote_sources")
        register(binding.headerSftpServer, binding.containerSftpServer, "general__sftp_server")
        register(binding.headerSftpExchange, binding.containerSftpExchange, "general__sftp_exchange")
        register(binding.headerAuthorization, binding.containerAuthorization, "general__authorization")
        register(binding.headerAppData, binding.containerAppData, "general__app_data")
        register(binding.headerSystem, binding.containerSystem, "general__system")
        register(binding.headerStatisticsLogs, binding.containerStatisticsLogs, "general__statistics_logs")
        if (BuildConfig.DEBUG) {
            register(binding.headerDebugSettings, binding.containerDebugSettings, "general__debug")
        }
        register(binding.headerAboutApp, binding.containerAboutApp, "general__about_app")
    }

    /** The deep link of the External control window. The extra is consumed so it does not fire again on rotation. */
    private fun expandExchangeSectionFromIntent() {
        val intent = requireActivity().intent
        val section = intent.getStringExtra(SettingsActivity.EXTRA_EXPAND_SECTION)
        val header = binding.headerSftpExchange
        if (section != SettingsActivity.SECTION_EXCHANGE || !header.isVisible) return
        intent.removeExtra(SettingsActivity.EXTRA_EXPAND_SECTION)
        header.setExpanded(true)
        header.post { header.requestRectangleOnScreen(Rect(0, 0, header.width, header.height), false) }
    }

    private fun setupGeneralLayouts() {
        val isWide = resources.configuration.isWideLayout()

        fun updateLayoutParams(view: View, isHorizontal: Boolean) {
            val params = view.layoutParams as LinearLayout.LayoutParams
            if (isHorizontal) {
                params.width = 0
                params.weight = 1f
            } else {
                params.width = ViewGroup.LayoutParams.MATCH_PARENT
                params.weight = 0f
            }
            view.layoutParams = params
        }

        binding.containerSync.orientation = if (isWide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        updateLayoutParams(binding.layoutEnableSync, isWide)
        updateLayoutParams(binding.layoutSyncControls, isWide)
    }
}
