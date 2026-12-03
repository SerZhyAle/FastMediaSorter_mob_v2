package com.sza.fastmediasorter.ui.settings.helpers

import android.content.Intent
import android.view.ContextThemeWrapper
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.BuildConfig
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.InstallSourceProvider
import com.sza.fastmediasorter.core.capability.RemoteSourceAvailabilityGate
import com.sza.fastmediasorter.core.logging.DebugLogMirrorPrefs
import com.sza.fastmediasorter.core.logging.LoggingHelper
import com.sza.fastmediasorter.core.util.LanguageSplitInstaller
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.domain.model.PowerSavingTrigger
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.UnitSystem
import com.sza.fastmediasorter.domain.usecase.EnsureAllFilesPredefinedResourceUseCase
import com.sza.fastmediasorter.ui.common.dialog.AppDialog
import com.sza.fastmediasorter.ui.common.widget.SettingsToggleRow
import com.sza.fastmediasorter.ui.statistics.StatisticsActivity
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.collectOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import kotlin.math.roundToInt
import kotlin.reflect.KMutableProperty0

/** Owns the entire setupViews() body: switch/spinner/input setup + button wiring. */
class GeneralSettingsViewSetupHelper(
    private val hostContext: GeneralSettingsHostContext,
    private val isUpdatingSpinner: KMutableProperty0<Boolean>,
    private val actionHelpers: GeneralSettingsActionHelpers,
    private val ensureAllFilesPredefinedResourceUseCase: EnsureAllFilesPredefinedResourceUseCase,
    private val remoteSourceAvailabilityGate: RemoteSourceAvailabilityGate,
    private val languageSplitInstaller: LanguageSplitInstaller,
    private val installSourceProvider: InstallSourceProvider,
) {
    // S1351: delegating properties, not a body-wide holder-prefix rewrite - every setupXxx
    // function below keeps reading the bare short name it always did (binding.xxx, viewModel.xxx,
    // cacheHelper.xxx, ...), only the constructor arity shrank. Prefixing every call site with
    // hostContext./actionHelpers. instead pushed ~30 already-dense lines over MaxLineLength.
    private val binding get() = hostContext.binding
    private val viewModel get() = hostContext.viewModel
    private val fragment get() = hostContext.fragment
    private val cacheHelper get() = actionHelpers.cacheHelper
    private val importExportHelper get() = actionHelpers.importExportHelper
    private val credentialHelper get() = actionHelpers.credentialHelper
    private val logHelper get() = actionHelpers.logHelper
    private val resetHelper get() = actionHelpers.resetHelper

    // S3295: held rather than constructed inline, so onPause() has a commit point for the freely
    // typeable sync-interval field.
    private val syncSetupHelper by lazy { GeneralSettingsSyncSetupHelper(hostContext, isUpdatingSpinner) }

    // S2601: the setup order is observable - every group below installs listeners that read the same
    // viewModel.settings, so the delegated groups keep the exact positions their inline versions held.
    fun setup() {
        GeneralSettingsLanguageSetupHelper(hostContext, languageSplitInstaller).setup()
        setupSwitches()
        setupStatisticsRow()
        setupRemoteSources()
        setupTooltips()
        setupIconSizeInput()
        setupNetworkParallelism()
        setupCacheSizeInput()
        syncSetupHelper.setup()
        GeneralSettingsDefaultCredentialsSetupHelper(hostContext).setup()
        GeneralSettingsLinkButtonsSetupHelper(hostContext, installSourceProvider).setup()
        setupActionButtons()
    }

    // The switch goes back to on before the dialog opens: the shared destructive dialog has no cancel
    // callback, so a dismissed confirmation must never leave the switch showing off.
    private fun confirmStatisticsSwitchOff() {
        binding.rowEnableStatistics.setCheckedSilently(true)
        AppDialog.destructive(
            owner = fragment,
            context = fragment.requireContext(),
            title = fragment.getString(R.string.statistics_switch_off_title),
            message = fragment.getString(R.string.statistics_switch_off_body),
            confirmLabel = fragment.getString(R.string.statistics_switch_off_confirm),
        ) { viewModel.setStatisticsCollectionEnabled(false) }
    }

    private fun setupSwitches() {
        setupAllFilesResourceButton()
        binding.rowEnableFavorites.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingSpinner.get()) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.withPrograms { copy(enableFavorites = isChecked) } }
        }
        // S0473: the statistics switch. Routed through a dedicated VM method (not updateSettings) so the
        // switch-off scenario also erases detailed activity; the VM does the work off the UI thread.
        binding.rowEnableStatistics.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingSpinner.get()) return@setOnCheckedChangeListener
            if (viewModel.settings.value.enableStatistics == isChecked) return@setOnCheckedChangeListener
            if (isChecked) {
                viewModel.setStatisticsCollectionEnabled(true)
            } else {
                confirmStatisticsSwitchOff()
            }
        }
        // S1045: secure-sensitive-screens toggle (default ON) - plain settings write like enableFavorites.
        binding.rowSecureSensitiveScreens.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingSpinner.get()) return@setOnCheckedChangeListener
            val current = viewModel.settings.value
            if (current.secureSensitiveScreens == isChecked) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(secureSensitiveScreens = isChecked) }
        }
        // S0028: Multi-window toggle. Relocated from VideoSettings to General → Interface (bottom of section).
        binding.rowAllowSeparateWindow.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingSpinner.get()) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(allowSeparateWindow = isChecked) }
        }
        binding.rowDefaultGridMode.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingSpinner.get()) return@setOnCheckedChangeListener
            val current = viewModel.settings.value
            if (current.defaultGridMode == isChecked) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(defaultGridMode = isChecked) }
        }
        binding.rowHideGridActionButtons.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingSpinner.get()) return@setOnCheckedChangeListener
            val current = viewModel.settings.value
            if (current.hideGridActionButtons == isChecked) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(hideGridActionButtons = isChecked) }
        }
        binding.rowFileOpsInOverflowMenu.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingSpinner.get()) return@setOnCheckedChangeListener
            val current = viewModel.settings.value
            if (current.fileOpsInOverflowMenu == isChecked) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(fileOpsInOverflowMenu = isChecked) }
        }
        GeneralSettingsBrowseSwipeSetupHelper(hostContext).setup()
        binding.rowDisableAnimations?.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingSpinner.get()) return@setOnCheckedChangeListener
            val current = viewModel.settings.value
            if (current.disableAnimations == isChecked) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(disableAnimations = isChecked) }
        }
        // S2536: entries come from app:sdr_entries in the layout, in PowerSavingTrigger declaration
        // order, so the position IS the ordinal and no parallel lookup table can drift out of step.
        binding.rowPowerSaving?.setOnItemSelectedListener { position ->
            if (isUpdatingSpinner.get()) return@setOnItemSelectedListener
            val trigger = PowerSavingTrigger.entries.getOrNull(position)
                ?: return@setOnItemSelectedListener
            val current = viewModel.settings.value
            if (current.powerSavingTrigger == trigger) return@setOnItemSelectedListener
            viewModel.updateSettings { it.copy(powerSavingTrigger = trigger) }
        }
        // S2731: entries come from app:sdr_entries in the layout, in UnitSystem declaration order,
        // so the position IS the ordinal and no parallel lookup table can drift out of step.
        binding.rowUnitSystem?.setOnItemSelectedListener { position ->
            if (isUpdatingSpinner.get()) return@setOnItemSelectedListener
            val system = UnitSystem.entries.getOrNull(position) ?: return@setOnItemSelectedListener
            val current = viewModel.settings.value
            if (current.unitSystem == system) return@setOnItemSelectedListener
            viewModel.updateSettings { it.copy(unitSystem = system) }
        }
        binding.rowCompactElements?.let { row ->
            row.setOnCheckedChangeListener { isChecked ->
                if (isUpdatingSpinner.get()) return@setOnCheckedChangeListener
                val current = viewModel.settings.value
                if (current.useCompactElements == isChecked) return@setOnCheckedChangeListener
                // Player controls layout is bound to this flag at inflate time (see PlayerLayoutModePrefs);
                // the switch only takes effect after an app restart, so confirm with the user first.
                MaterialAlertDialogBuilder(fragment.requireContext())
                    .setTitle(R.string.restart_app_title)
                    .setMessage(R.string.restart_app_compact_elements_message)
                    .setCancelable(false)
                    .setPositiveButton(R.string.restart) { _, _ ->
                        // S4785: restartApp finishes this activity, which cancels viewModelScope; a write
                        // launched there and not yet handed to DataStore is lost and the switch snaps back.
                        val activity = fragment.requireActivity()
                        fragment.viewLifecycleOwner.lifecycleScope.launch {
                            viewModel.updateSettingsAwaitingWrite { it.copy(useCompactElements = isChecked) }
                            LocaleHelper.markReturnToSettings(activity)
                            LocaleHelper.restartApp(activity)
                        }
                    }
                    .setNegativeButton(R.string.cancel) { dialog, _ ->
                        isUpdatingSpinner.set(true)
                        row.setCheckedSilently(current.useCompactElements)
                        isUpdatingSpinner.set(false)
                        dialog.dismiss()
                    }
                    .showBoundTo(fragment)
            }
        }
        // S0911: main-window programs panel toggle (moved from Operations > Additional Programs).
        binding.rowShowProgramsPanel.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingSpinner.get()) return@setOnCheckedChangeListener
            val current = viewModel.settings.value
            if (current.showProgramsPanelInMainWindow == isChecked) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.withPrograms { copy(showProgramsPanelInMainWindow = isChecked) } }
        }
        // S0911: main-window streams panel toggle (moved from Media > Streams).
        binding.rowShowStreamsPanel.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingSpinner.get()) return@setOnCheckedChangeListener
            val current = viewModel.settings.value
            if (current.showStreamsPanelInMainWindow == isChecked) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(showStreamsPanelInMainWindow = isChecked) }
        }
        // S0160: resource ops overflow toggle
        binding.rowResourceOpsInOverflowMenu?.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingSpinner.get()) return@setOnCheckedChangeListener
            val current = viewModel.settings.value
            if (current.resourceOpsInOverflowMenu == isChecked) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(resourceOpsInOverflowMenu = isChecked) }
        }
        binding.rowAllFiles.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingSpinner.get()) {
                Timber.d("GeneralSettings: rowAllFiles listener blocked by isUpdatingSpinner")
                return@setOnCheckedChangeListener
            }
            Timber.d("GeneralSettings: User changed All Files to $isChecked")
            val current = viewModel.settings.value
            if (current.allFiles == isChecked) {
                Timber.d("GeneralSettings: All Files already $isChecked, ignoring duplicate event")
                return@setOnCheckedChangeListener
            }
            viewModel.updateSettings { it.copy(allFiles = isChecked) }
            if (!isChecked) {
                binding.rowShowHiddenFiles.setCheckedSilently(false)
                viewModel.updateSettings { it.copy(showHiddenFiles = false) }
            }
        }
        binding.rowShowHiddenFiles.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingSpinner.get()) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(showHiddenFiles = isChecked) }
        }
        binding.rowShowSubfoldersAsItems.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingSpinner.get()) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(showSubfoldersAsItems = isChecked) }
        }
    }

    /**
     * The "Statistics" navigation row under the opt-in toggle. It stays visible with collection
     * off, because the dashboard still presents the always-on Usage baseline (contract
     * USAGE-STATISTICS 0.1 rule 2); this supersedes the earlier hide-when-off rule (S0473 ADR-3).
     */
    private fun setupStatisticsRow() {
        binding.rowOpenStatistics.setOnRowClickListener {
            fragment.startActivity(Intent(fragment.requireContext(), StatisticsActivity::class.java))
        }
    }

    /**
     * S0391: the three remote-source group toggles. Each mass-writes its member flags; the display
     * state (group ON if any member ON) is kept in sync by [GeneralSettingsObserversHelper]. The
     * cloud row is hidden on flavors without cloud support. Turning a group OFF while it still has
     * saved resources asks for confirmation first (folders are hidden, never deleted).
     */
    private fun setupRemoteSources() {
        binding.rowSourceCloud.visibility =
            if (remoteSourceAvailabilityGate.isCloudGroupSupported()) View.VISIBLE else View.GONE

        binding.rowSourceSmb.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingSpinner.get()) return@setOnCheckedChangeListener
            applyRemoteSourceToggle(
                row = binding.rowSourceSmb,
                enabled = isChecked,
                affectedTypes = listOf(ResourceType.SMB),
            ) { it.copy(smbEnabled = isChecked) }
        }
        binding.rowSourceFtp.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingSpinner.get()) return@setOnCheckedChangeListener
            applyRemoteSourceToggle(
                row = binding.rowSourceFtp,
                enabled = isChecked,
                affectedTypes = listOf(ResourceType.SFTP, ResourceType.FTP),
            ) { it.copy(sftpEnabled = isChecked, ftpEnabled = isChecked) }
        }
        binding.rowSourceCloud.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingSpinner.get()) return@setOnCheckedChangeListener
            applyRemoteSourceToggle(
                row = binding.rowSourceCloud,
                enabled = isChecked,
                affectedTypes = listOf(ResourceType.CLOUD),
            ) { it.copy(googleDriveEnabled = isChecked, oneDriveEnabled = isChecked, dropboxEnabled = isChecked) }
        }
    }

    /**
     * Persists a group toggle. Enabling is immediate; disabling a group that still has saved
     * resources of [affectedTypes] first confirms with the user (revert on cancel), since the
     * folders become hidden, not deleted.
     */
    @androidx.annotation.VisibleForTesting
    internal fun applyRemoteSourceToggle(
        row: SettingsToggleRow,
        enabled: Boolean,
        affectedTypes: List<ResourceType>,
        transform: (
            com.sza.fastmediasorter.domain.model.AppSettings
        ) -> com.sza.fastmediasorter.domain.model.AppSettings,
    ) {
        // The transform overload applies the slice to the persisted snapshot at write time; a
        // snapshot captured before the dialog would revert anything changed while it was open.
        if (enabled || !groupHasResources(affectedTypes)) {
            viewModel.updateSettings(transform)
            return
        }
        MaterialAlertDialogBuilder(fragment.requireContext())
            .setTitle(R.string.settings_remote_source_disable_confirm_title)
            .setMessage(R.string.settings_remote_source_disable_confirm_message)
            .setCancelable(false)
            .setPositiveButton(R.string.yes) { _, _ -> viewModel.updateSettings(transform) }
            .setNegativeButton(R.string.cancel) { dialog, _ ->
                isUpdatingSpinner.set(true)
                row.setCheckedSilently(true)
                isUpdatingSpinner.set(false)
                dialog.dismiss()
            }
            .showBoundTo(fragment)
    }

    private fun groupHasResources(types: List<ResourceType>): Boolean =
        viewModel.resources.value.any { it.type in types }

    private fun setupAllFilesResourceButton() {
        // defStyleAttr must be the Material outlined-button attr: MaterialButton's built-in
        // defStyleRes is the FILLED button, which would win over the theme overlay and render a
        // solid blue button. Passing materialButtonOutlinedStyle gives the real outlined base.
        val button = MaterialButton(
            ContextThemeWrapper(fragment.requireContext(), R.style.Widget_FastMediaSorter_SettingsButton_Outlined),
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            text = fragment.getString(R.string.settings_all_files_create_resource)
            isAllCaps = false
            setOnClickListener {
                isEnabled = false
                fragment.viewLifecycleOwner.lifecycleScope.launch {
                    ensureAllFilesPredefinedResourceUseCase()
                        .onSuccess { result ->
                            if (result.created && fragment.isAdded) {
                                Toast.makeText(
                                    fragment.requireContext(),
                                    R.string.settings_all_files_resource_created,
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                        .onFailure { error ->
                            Timber.e(error, "GeneralSettings: failed to create All Files resource")
                            if (fragment.isAdded) {
                                Toast.makeText(
                                    fragment.requireContext(),
                                    R.string.settings_unknown_error,
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    isEnabled = true
                }
            }
        }
        // The button lives under the row, not in the row's trailing slot: that slot is wrap_content and
        // its width comes out of the weighted text group, so a long label squeezed the subtitle to a
        // sliver. Hidden until the first resources emission, like the slot it replaces.
        button.visibility = View.GONE
        binding.layoutAllFiles.addView(
            button,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        fragment.viewLifecycleOwner.collectOnLifecycle(viewModel.resources) { resources ->
            button.isVisible = resources.none(ensureAllFilesPredefinedResourceUseCase::isPredefinedResource)
        }
    }

    private fun setupTooltips() {
        binding.iconHelpDefaultCredentials.setOnClickListener {
            com.sza.fastmediasorter.ui.dialog.TooltipDialog.show(
                fragment.requireContext(),
                R.string.tooltip_default_credentials_title,
                R.string.tooltip_default_credentials_message
            )
        }
        binding.iconHelpGridSize.setOnClickListener {
            com.sza.fastmediasorter.ui.dialog.TooltipDialog.show(
                fragment.requireContext(),
                R.string.tooltip_grid_size_title,
                R.string.tooltip_grid_size_message
            )
        }
    }

    // S0567: Network Parallelism migrated to SettingsInputRow (numeric, free-form). The fixed-option
    // dropdown is dropped (ADR-1); the value commits on focus loss / IME done with the same 1..32 clamp.
    private fun setupNetworkParallelism() {
        binding.actvNetworkParallelism.text = fragment.getString(R.string.number_format, viewModel.settings.value.networkParallelism)
        binding.actvNetworkParallelism.setOnCommitListener { value ->
            if (isUpdatingSpinner.get()) return@setOnCommitListener
            val limit = value.toString().toIntOrNull()
            if (limit != null && limit in 1..32) {
                val current = viewModel.settings.value
                if (current.networkParallelism != limit) {
                    viewModel.updateSettings { it.copy(networkParallelism = limit) }
                    com.sza.fastmediasorter.data.network.ConnectionThrottleManager.setUserNetworkLimit(limit)
                }
            } else {
                binding.actvNetworkParallelism.text = fragment.getString(R.string.number_format, viewModel.settings.value.networkParallelism)
            }
        }
    }

    // S0567: Cache Size migrated to SettingsInputRow (numeric, free-form). The fixed-option dropdown
    // is dropped (ADR-1); the value commits on focus loss / IME done with the same 512..16384 range.
    private fun setupCacheSizeInput() {
        binding.actvCacheSizeLimit.text = fragment.getString(R.string.number_format, viewModel.settings.value.cacheSizeMb)
        binding.actvCacheSizeLimit.setOnCommitListener { value ->
            if (isUpdatingSpinner.get()) return@setOnCommitListener
            val sizeMb = value.toString().toIntOrNull()
            if (sizeMb != null && sizeMb in 512..16384) {
                if (viewModel.settings.value.cacheSizeMb != sizeMb) cacheHelper.showCacheSizeRestartDialog(sizeMb)
            } else {
                binding.actvCacheSizeLimit.text = fragment.getString(R.string.number_format, viewModel.settings.value.cacheSizeMb)
                Toast.makeText(
                    fragment.requireContext(),
                    fragment.getString(R.string.settings_cache_size_range_error),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun setupIconSizeInput() {
        val iconSizeOptions = (ICON_SIZE_MIN..ICON_SIZE_MAX step ICON_SIZE_STEP).map { it.toString() }.toTypedArray()
        val iconSizeAdapter = ArrayAdapter(
            fragment.requireContext(),
            android.R.layout.simple_dropdown_item_1line,
            iconSizeOptions
        )
        binding.etIconSize.setAdapter(iconSizeAdapter)
        binding.etIconSize.setText(
            fragment.getString(R.string.number_format, viewModel.settings.value.defaultIconSize),
            false
        )
        binding.etIconSize.setOnItemClickListener { _, _, position, _ ->
            if (isUpdatingSpinner.get()) return@setOnItemClickListener
            val size = iconSizeOptions[position].toInt()
            val current = viewModel.settings.value
            if (current.defaultIconSize != size) {
                viewModel.updateSettings { it.copy(defaultIconSize = size) }
            }
        }
        binding.etIconSize.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) commitPendingIconSize()
        }
        binding.etIconSize.setOnEditorActionListener { view, actionId, event ->
            // S3295: the ACTION_DOWN filter this listener carried since S3292 made the ENTER path
            // dead - the field declares no imeOptions, so TextView delivers ENTER as IME_NULL on
            // ACTION_UP. Focus loss and onPause still committed, which is why it went unseen.
            val isCommit = actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_NEXT ||
                actionId == EditorInfo.IME_ACTION_GO ||
                event?.keyCode == KeyEvent.KEYCODE_ENTER
            if (!isCommit) return@setOnEditorActionListener false
            commitPendingIconSize()
            view.clearFocus()
            true
        }
    }

    /**
     * Commits whatever stands in the icon-size field. The field is freely typeable but used to persist
     * only on focus loss, so leaving the screen threw the typed number away without a word (S3292).
     * A value off the 32..256 step-8 grid is snapped rather than rejected, and the snapped number is
     * written back so the field always shows what the store holds.
     */
    fun commitPendingIconSize() {
        if (isUpdatingSpinner.get()) return
        val current = viewModel.settings.value
        val typed = binding.etIconSize.text.toString().toIntOrNull()
        val size = typed?.let { snapIconSize(it) } ?: current.defaultIconSize
        if (size != current.defaultIconSize) {
            viewModel.updateSettings { it.copy(defaultIconSize = size) }
        }
        if (typed != size) {
            binding.etIconSize.setText(fragment.getString(R.string.number_format, size), false)
        }
    }

    fun commitPendingSyncInterval() = syncSetupHelper.commitPendingInterval()

    private fun snapIconSize(value: Int): Int {
        val clamped = value.coerceIn(ICON_SIZE_MIN, ICON_SIZE_MAX)
        val steps = ((clamped - ICON_SIZE_MIN).toDouble() / ICON_SIZE_STEP).roundToInt()
        return ICON_SIZE_MIN + steps * ICON_SIZE_STEP
    }

    private fun setupActionButtons() {
        binding.btnResetSettings.setOnClickListener { resetHelper.showResetSettingsConfirmation() }
        binding.btnResetGeneralSection.setOnClickListener { resetHelper.showResetGeneralSectionConfirmation() }

        binding.headerDebugSettings.visibility = if (BuildConfig.DEBUG) View.VISIBLE else View.GONE
        binding.containerDebugSettings.visibility = if (BuildConfig.DEBUG) View.VISIBLE else View.GONE
        if (BuildConfig.DEBUG) {
            setupDebugLogMirrorRow()
        }

        if (BuildConfig.DEBUG && com.sza.fastmediasorter.ui.settings.IntegrationTestDialog.isAvailable()) {
            binding.btnIntegrationTests.visibility = View.VISIBLE
            binding.btnIntegrationTests.setOnClickListener {
                com.sza.fastmediasorter.ui.settings.IntegrationTestDialog()
                    .show(fragment.childFragmentManager, com.sza.fastmediasorter.ui.settings.IntegrationTestDialog.TAG)
            }
            binding.btnImportTestCredentials.visibility = View.VISIBLE
            binding.btnImportTestCredentials.setOnClickListener { credentialHelper.importTestCredentials() }
        } else {
            binding.btnIntegrationTests.visibility = View.GONE
            binding.btnImportTestCredentials.visibility = View.GONE
        }

        binding.btnExportSettings.setOnClickListener { importExportHelper.showExportSettingsConfirmation() }
        binding.btnImportSettings.setOnClickListener { importExportHelper.showImportSettingsChoice() }

        logHelper.setupButtons()

        binding.btnAutoCalculateCache.setOnClickListener { cacheHelper.autoCalculateCacheSize() }
        binding.btnClearCache.setOnClickListener { cacheHelper.clearCache() }
        binding.btnResetSmbConnections.setOnClickListener { resetHelper.resetSmbConnections() }
        cacheHelper.updateCacheSize()
    }

    /**
     * S1357: the mirror flag is stored outside AppSettings (see [DebugLogMirrorPrefs]), so the row
     * is seeded from that store directly. Switching it off also drops the folder already selected
     * this session - otherwise it would keep receiving writes until the process restarts.
     */
    private fun setupDebugLogMirrorRow() {
        val context = fragment.requireContext().applicationContext
        binding.rowDebugLogMirror.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingSpinner.get()) return@setOnCheckedChangeListener
            DebugLogMirrorPrefs.setEnabled(context, isChecked)
            if (!isChecked) {
                LoggingHelper.clearDebugMirrorTarget()
            }
        }
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            val enabled = withContext(Dispatchers.IO) { DebugLogMirrorPrefs.isEnabled(context) }
            isUpdatingSpinner.set(true)
            binding.rowDebugLogMirror.setCheckedSilently(enabled)
            isUpdatingSpinner.set(false)
        }
    }

    private companion object {
        const val ICON_SIZE_MIN = 32
        const val ICON_SIZE_MAX = 256
        const val ICON_SIZE_STEP = 8
    }
}
