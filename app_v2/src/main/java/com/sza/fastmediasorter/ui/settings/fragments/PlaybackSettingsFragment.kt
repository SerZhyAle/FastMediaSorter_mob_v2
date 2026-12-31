package com.sza.fastmediasorter.ui.settings.fragments

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.databinding.FragmentSettingsPlaybackBinding
import com.sza.fastmediasorter.domain.model.BackgroundAudioExitBehavior
import com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionsManager
import com.sza.fastmediasorter.ui.player.helpers.PlayerLayoutModePrefs
import com.sza.fastmediasorter.ui.settings.SettingsOptionLabels
import com.sza.fastmediasorter.ui.settings.SettingsViewModel
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

// S1161: see GeneralSettingsFragment - the collapsed-group grid is installed by the base class, so every
// settings tab gets the landscape columns rather than only Management.
@AndroidEntryPoint
class PlaybackSettingsFragment : BaseSettingsFragment() {
    private var _binding: FragmentSettingsPlaybackBinding? = null
    private val binding get() = _binding!!
    private val viewModel: SettingsViewModel by activityViewModels()

    // S1379: the compile-time "does this build ship background audio" axis has one sanctioned reader
    // (CLAUDE.md Rule 14) - this screen used to read the build flag itself, which is what the
    // contract's own KDoc already claimed it did not.
    @Inject lateinit var capabilityAvailability: com.sza.fastmediasorter.core.capability.CapabilityAvailability

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    @Inject lateinit var mediaCapabilities: com.sza.fastmediasorter.core.capability.MediaCapabilities

    // One lookup at a time: an older one finishing late would overwrite the label with a stale name.
    private var musicSourceLabelJob: Job? = null

    // S0439: player rotation toggle is hidden on devices without an orientation sensor.
    private val hasAccelerometer: Boolean by lazy {
        requireContext().packageManager.hasSystemFeature(PackageManager.FEATURE_SENSOR_ACCELEROMETER)
    }

    // S0535: unified collapsible groups - one orchestrator + consolidated store replaces the
    // fragment-local section state machine (was a UI-layer business-logic violation).
    private val sectionsManager by lazy { CollapsibleSectionsManager(requireContext()) }

    /** S1967: hands the base the sections this tab registered, so a search jump can open one. */
    override fun collapsibleSections(): CollapsibleSectionsManager = sectionsManager

    // S0577: background-audio block (moved from AudioSettingsFragment). The POST_NOTIFICATIONS
    // request (API 33+) is wired to the persistent-playback toggle.
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            viewModel.updateSettings { it.copy(enablePersistentAudioPlayback = true) }
            if (_binding == null) return@registerForActivityResult
            updateNotificationPermissionButtonVisibility()
        } else {
            val viewBinding = _binding ?: return@registerForActivityResult
            viewBinding.rowEnablePersistentAudioPlayback.setCheckedSilently(false)
            Snackbar.make(
                viewBinding.root,
                R.string.notification_permission_required_for_background,
                Snackbar.LENGTH_LONG,
            ).show()
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentSettingsPlaybackBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        // Row stacking now runs in BaseSettingsFragment, before the group cards are moved into the grid.
        // Repeating it here would re-stack an already re-parented tree.
        super.onViewCreated(view, savedInstanceState)
        try {
            setupViews()
            setupBackgroundAudioSection()
            setupCollapsibleSections()
        } catch (e: Exception) {
            timber.log.Timber.tag("PlaybackSettings").e(e, "Error setting up views")
            Toast.makeText(context, getString(R.string.error_init_settings), Toast.LENGTH_LONG).show()
        }
        observeData()
    }

    // Slideshow music sits next to the interval since S5338; it was on the Media tab before.
    private fun setupSlideshowMusicRows() {
        binding.rowSlideshowBackgroundMusic.isVisible = mediaCapabilities.supportsAudio
        binding.rowSlideshowBackgroundMusic.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(enableSlideshowBackgroundMusic = isChecked) }
        }
        binding.rowMusicSource.setOnRowClickListener {
            com.sza.fastmediasorter.ui.dialog.ResourcePickerDialog(
                context = requireContext(),
                lifecycleOwner = viewLifecycleOwner,
                getResourcesUseCase = viewModel.getResourcesUseCase,
                currentSelection = viewModel.settings.value.slideshowMusicResourceId,
                title = getString(R.string.select_music_source),
                allowClear = true,
                filter = { it.supportsAudio() },
                onResourceSelected = { resource ->
                    viewModel.updateSettings { current -> current.copy(slideshowMusicResourceId = resource?.id) }
                }
            ).show()
        }
    }

    private fun applySlideshowMusicRows(enabled: Boolean, resourceId: Long?) {
        if (binding.rowSlideshowBackgroundMusic.isChecked != enabled) {
            binding.rowSlideshowBackgroundMusic.setCheckedSilently(enabled)
        }
        binding.rowMusicSource.isVisible = mediaCapabilities.supportsAudio && enabled
        musicSourceLabelJob?.cancel()
        if (resourceId == null) {
            binding.rowMusicSource.setValue(getString(R.string.no_music_source_selected))
            return
        }
        musicSourceLabelJob = viewLifecycleOwner.lifecycleScope.launch {
            val resource = viewModel.resourceRepository.getResourceById(resourceId)
            _binding?.rowMusicSource?.setValue(resource?.name ?: getString(R.string.resource_not_found))
        }
    }

    override fun onDestroyView() {
        musicSourceLabelJob = null
        sectionsManager.clear()
        super.onDestroyView()
        _binding = null
    }

    private fun setupViews() {
        // S0594: each visible entry maps to an explicit SortMode value (see SettingsOptionLabels),
        // so the persisted value cannot drift from the displayed label if SortMode is reordered.
        val sortModes = SettingsOptionLabels.playbackSortModes
        val sortModeEntries: List<CharSequence> = sortModes.map { getString(SettingsOptionLabels.sortModeLabel(it)) }
        binding.spinnerSortMode.setEntries(sortModeEntries)
        binding.spinnerSortMode.setOnItemSelectedListener { position ->
            if (isUpdatingFromSettings) return@setOnItemSelectedListener
            val sortMode = sortModes.getOrNull(position) ?: return@setOnItemSelectedListener
            viewModel.updateSettings { it.copy(defaultSortMode = sortMode) }
        }

        // S0567: Slideshow interval migrated to SettingsInputRow (numeric). The fixed-option dropdown
        // is dropped (ADR-1); the field stays free-form with the same 1..3600 clamp on commit.
        binding.etSlideshowInterval.text = getString(R.string.number_format, viewModel.settings.value.slideshowInterval)
        binding.etSlideshowInterval.setOnCommitListener { value ->
            val seconds = value.toString().toIntOrNull() ?: 5
            val clampedSeconds = seconds.coerceIn(1, 3600)
            if (seconds != clampedSeconds) {
                binding.etSlideshowInterval.text = getString(R.string.number_format, clampedSeconds)
            }
            val current = viewModel.settings.value
            if (clampedSeconds != current.slideshowInterval) {
                viewModel.updateSettings { it.copy(slideshowInterval = clampedSeconds) }
            }
        }

        // Switches (migrated to SettingsToggleRow under S0258)
        binding.rowPlayToEnd.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(playToEndInSlideshow = isChecked) }
        }
        binding.rowSkipVideosInSlideshow.isVisible = mediaCapabilities.supportsVideo
        binding.rowSkipVideosInSlideshow.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(skipVideosInSlideshow = isChecked) }
        }
        setupSlideshowMusicRows()

        binding.rowAllowRename.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(allowRename = isChecked) }
        }

        binding.rowAllowDelete.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(allowDelete = isChecked) }
        }

        binding.rowConfirmDelete.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(confirmDelete = isChecked) }
        }

        binding.rowHideSystemUiInFullscreen.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(hideSystemUiInFullscreen = isChecked) }
        }

        // S0439: player-scope Follow OS auto-rotate - listener persists the player flag.
        // Visibility is reactive (accelerometer present; independent of the program-wide toggle) - set in the settings observer.
        if (hasAccelerometer) {
            binding.rowFollowSystemRotationPlayer.setOnCheckedChangeListener { isChecked ->
                if (isUpdatingFromSettings) return@setOnCheckedChangeListener
                viewModel.updateSettings { it.copy(playerFollowSystemRotation = isChecked) }
            }
        }

        binding.rowShowCommandPanel.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(defaultShowCommandPanel = isChecked) }
        }

        binding.rowPlayerPanelAutoHide.text =
            getString(R.string.number_format, viewModel.settings.value.playerPanelAutoHideSeconds)
        binding.rowPlayerPanelAutoHide.setOnCommitListener { value ->
            val seconds = value.toString().toIntOrNull() ?: AUTO_HIDE_SECONDS_DEFAULT
            val clampedSeconds = seconds.coerceIn(AUTO_HIDE_SECONDS_MIN, AUTO_HIDE_SECONDS_MAX)
            if (seconds != clampedSeconds) {
                binding.rowPlayerPanelAutoHide.text = getString(R.string.number_format, clampedSeconds)
            }
            val current = viewModel.settings.value
            if (clampedSeconds != current.playerPanelAutoHideSeconds) {
                viewModel.updateSettings { it.copy(playerPanelAutoHideSeconds = clampedSeconds) }
            }
        }

        binding.rowSmallControls.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(showSmallControls = isChecked) }
        }

        binding.rowShowBlackScreenButton.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(showBlackScreenButton = isChecked) }
        }

        binding.rowShowPlayerHint.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(showPlayerHintOnFirstRun = isChecked) }
        }

        binding.rowAlwaysShowTouchZones.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(alwaysShowTouchZonesOverlay = isChecked) }
        }

        // S0620: the switch reads "Disable 9-zone tracking", so checked == grid OFF.
        binding.rowDisableNineZone.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(nineZoneGridEnabled = !isChecked) }
            applyNineZoneVisibility(gridEnabled = !isChecked)
        }

        // S0567: slideshow help folded into the SettingsInputRow (sir_showHelp); standalone icon removed.
        // Help for touch zones is now inline on rowAlwaysShowTouchZones (folded by SettingsToggleRow).

        binding.btnShowHintNow.setOnClickListener {
            // Reset first-run flag to trigger hint on next PlayerActivity launch
            viewModel.resetPlayerFirstRun()
            Toast.makeText(
                requireContext(),
                R.string.hint_will_be_shown_next_time,
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.btnResetPlaybackSection.setOnClickListener {
            MaterialAlertDialogBuilder(
                requireContext(),
                R.style.ThemeOverlay_FastMediaSorter_MaterialAlertDialog_Destructive
            )
                .setTitle(R.string.reset_playback_section_title)
                .setMessage(R.string.reset_playback_section_message)
                .setPositiveButton(R.string.ok) { _, _ ->
                    viewModel.resetPlaybackSection()
                    Toast.makeText(
                        requireContext(),
                        R.string.reset_playback_section_success,
                        Toast.LENGTH_SHORT
                    ).show()
                }
                .setNegativeButton(R.string.cancel, null)
                .showBoundTo(this@PlaybackSettingsFragment)
        }

        // Help for command panel is now inline on rowShowCommandPanel (folded by SettingsToggleRow).

        // PiP is only supported on Android 12+ (API 31)
        binding.layoutPip.isVisible = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        binding.rowEnablePip.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(enablePictureInPicture = isChecked) }
        }

        // Panel single-eye 3D crop (spec_panel-stereo-single-eye)
        binding.rowPanelStereoSingleEye.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(panelStereoSingleEye = isChecked) }
        }

        // S0158: Big Buttons Mode - stored in PlayerLayoutModePrefs (SharedPreferences, not DataStore).
        // ADR-2: change takes effect on next player open; no restart required.
        withSettingsUpdate {
            binding.rowBigButtonsMode.setCheckedSilently(PlayerLayoutModePrefs.isBigButtonsMode(requireContext()))
        }
        binding.rowBigButtonsMode.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings) return@setOnCheckedChangeListener
            PlayerLayoutModePrefs.setBigButtonsMode(requireContext(), isChecked)
        }
        // Help for big buttons mode is now inline on rowBigButtonsMode (folded by SettingsToggleRow).
    }

    // Both fields are edited by hand, so a rewrite while the user is typing would fight the caret -
    // each one is written back only when the stored value and the shown text actually differ.
    private fun applyIntervalFields(slideshowInterval: Int, autoHideSeconds: Int) {
        if (binding.etSlideshowInterval.text.toString().toIntOrNull() != slideshowInterval) {
            binding.etSlideshowInterval.text = getString(R.string.number_format, slideshowInterval)
        }
        if (binding.rowPlayerPanelAutoHide.text.toString().toIntOrNull() != autoHideSeconds) {
            binding.rowPlayerPanelAutoHide.text = getString(R.string.number_format, autoHideSeconds)
        }
    }

    private fun observeData() {
        collectOnLifecycle(viewModel.settings) { settings ->
            isUpdatingFromSettings = true

            // S0594: select by explicit value lookup; a mode outside the visible subset yields
            // -1 (unselected), preserving the legacy behaviour for modes the selector omits.
            val sortIndex = SettingsOptionLabels.playbackSortModes.indexOf(settings.defaultSortMode)
            binding.spinnerSortMode.setSelection(sortIndex)

            applyIntervalFields(settings.slideshowInterval, settings.playerPanelAutoHideSeconds)

            // Switches (only update if value changed; setCheckedSilently avoids listener re-entry)
            if (binding.rowPlayToEnd.isChecked != settings.playToEndInSlideshow) {
                binding.rowPlayToEnd.setCheckedSilently(settings.playToEndInSlideshow)
            }
            if (binding.rowSkipVideosInSlideshow.isChecked != settings.skipVideosInSlideshow) {
                binding.rowSkipVideosInSlideshow.setCheckedSilently(settings.skipVideosInSlideshow)
            }
            applySlideshowMusicRows(settings.enableSlideshowBackgroundMusic, settings.slideshowMusicResourceId)
            if (binding.rowAllowRename.isChecked != settings.allowRename) {
                binding.rowAllowRename.setCheckedSilently(settings.allowRename)
            }
            if (binding.rowAllowDelete.isChecked != settings.allowDelete) {
                binding.rowAllowDelete.setCheckedSilently(settings.allowDelete)
            }
            if (binding.rowConfirmDelete.isChecked != settings.confirmDelete) {
                binding.rowConfirmDelete.setCheckedSilently(settings.confirmDelete)
            }
            if (binding.rowHideSystemUiInFullscreen.isChecked != settings.hideSystemUiInFullscreen) {
                binding.rowHideSystemUiInFullscreen.setCheckedSilently(settings.hideSystemUiInFullscreen)
            }
            // Player toggle is independent of the program-wide toggle: shown whenever an accelerometer is present.
            binding.layoutFollowSystemRotationPlayer.isVisible = hasAccelerometer
            if (binding.rowFollowSystemRotationPlayer.isChecked != settings.playerFollowSystemRotation) {
                binding.rowFollowSystemRotationPlayer.setCheckedSilently(settings.playerFollowSystemRotation)
            }
            if (binding.rowShowCommandPanel.isChecked != settings.defaultShowCommandPanel) {
                binding.rowShowCommandPanel.setCheckedSilently(settings.defaultShowCommandPanel)
            }
            if (binding.rowShowBlackScreenButton.isChecked != settings.showBlackScreenButton) {
                binding.rowShowBlackScreenButton.setCheckedSilently(settings.showBlackScreenButton)
            }
            if (binding.rowSmallControls.isChecked != settings.showSmallControls) {
                binding.rowSmallControls.setCheckedSilently(settings.showSmallControls)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (binding.rowEnablePip.isChecked != settings.enablePictureInPicture) {
                    binding.rowEnablePip.setCheckedSilently(settings.enablePictureInPicture)
                }
            }
            if (binding.rowPanelStereoSingleEye.isChecked != settings.panelStereoSingleEye) {
                binding.rowPanelStereoSingleEye.setCheckedSilently(settings.panelStereoSingleEye)
            }
            if (binding.rowShowPlayerHint.isChecked != settings.showPlayerHintOnFirstRun) {
                binding.rowShowPlayerHint.setCheckedSilently(settings.showPlayerHintOnFirstRun)
            }
            if (binding.rowAlwaysShowTouchZones.isChecked != settings.alwaysShowTouchZonesOverlay) {
                binding.rowAlwaysShowTouchZones.setCheckedSilently(settings.alwaysShowTouchZonesOverlay)
            }
            // S0620: switch shows the inverse of the stored flag (checked == grid disabled).
            if (binding.rowDisableNineZone.isChecked != !settings.nineZoneGridEnabled) {
                binding.rowDisableNineZone.setCheckedSilently(!settings.nineZoneGridEnabled)
            }
            applyNineZoneVisibility(gridEnabled = settings.nineZoneGridEnabled)

            // S0577: background-audio block (moved from Media/Audio).
            if (capabilityAvailability.isPersistentAudioPlaybackAvailable()) {
                if (binding.rowEnablePersistentAudioPlayback.isChecked != settings.enablePersistentAudioPlayback) {
                    binding.rowEnablePersistentAudioPlayback.setCheckedSilently(
                        settings.enablePersistentAudioPlayback
                    )
                }
                if (binding.rowShowNowPlayingPanel.isChecked != settings.showNowPlayingPanel) {
                    binding.rowShowNowPlayingPanel.setCheckedSilently(settings.showNowPlayingPanel)
                }
                updateNotificationPermissionButtonVisibility()
                val radioId = when (settings.backgroundAudioExitBehavior) {
                    BackgroundAudioExitBehavior.ALWAYS_STOP -> R.id.radioExitBehaviorAlwaysStop
                    BackgroundAudioExitBehavior.ALWAYS_CONTINUE -> R.id.radioExitBehaviorAlwaysContinue
                    BackgroundAudioExitBehavior.ASK -> R.id.radioExitBehaviorAsk
                }
                if (binding.radioGroupExitBehavior.checkedRadioButtonId != radioId) {
                    binding.radioGroupExitBehavior.check(radioId)
                }
                updateExitBehaviorVisibility()
            }

            isUpdatingFromSettings = false
        }
    }

    /**
     * S0620: when the 9-zone grid is disabled, hide every 9-zone-specific control in the block
     * (the hint/overlay toggles, the scheme button, the grid map + legend) and show the short
     * 3-zone explanation in their place. Re-show them when the grid is enabled.
     */
    private fun applyNineZoneVisibility(gridEnabled: Boolean) {
        binding.groupTouchZoneToggles.isVisible = gridEnabled
        binding.groupTouchZoneScheme.isVisible = gridEnabled
        binding.groupTouchZoneLegend.isVisible = gridEnabled
        binding.tvThreeZoneExplanation.isVisible = !gridEnabled
    }

    private fun setupCollapsibleSections() {
        sectionsManager.register(binding.headerSortingSlideshow, binding.containerSortingSlideshow, "playback__sorting")
        sectionsManager.register(binding.headerFileOperations, binding.containerFileOperations, "playback__file_ops")
        sectionsManager.register(binding.headerPlayerUI, binding.containerPlayerUI, "playback__player_ui")
        sectionsManager.register(binding.headerTouchZones, binding.containerTouchZones, "playback__touch_zones")
        sectionsManager.register(binding.headerBackgroundAudio, binding.containerBackgroundAudio, "playback__bg_audio")
    }

    // ── S0577: Background Audio Section (moved from AudioSettingsFragment) ──

    private fun setupBackgroundAudioSection() {
        if (!capabilityAvailability.isPersistentAudioPlaybackAvailable()) {
            // No background audio on lite/photos - hide the whole group.
            binding.cardBackgroundAudio.isVisible = false
            return
        }

        binding.rowEnablePersistentAudioPlayback.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings) return@setOnCheckedChangeListener
            if (isChecked) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !isNotificationPermissionGranted()) {
                    notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                    return@setOnCheckedChangeListener
                }
                showBatteryOptimizationHintIfNeeded()
            }
            viewModel.updateSettings { it.copy(enablePersistentAudioPlayback = isChecked) }
            updateNotificationPermissionButtonVisibility()
            updateExitBehaviorVisibility()
        }

        binding.rowShowNowPlayingPanel.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(showNowPlayingPanel = isChecked) }
        }

        binding.btnNotificationPermission.setOnClickListener {
            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, requireContext().packageName)
            }
            startActivity(intent)
        }

        updateNotificationPermissionButtonVisibility()
        setupExitBehaviorSection()
    }

    private fun setupExitBehaviorSection() {
        binding.radioGroupExitBehavior.setOnCheckedChangeListener { _, checkedId ->
            if (isUpdatingFromSettings) return@setOnCheckedChangeListener
            val behavior = when (checkedId) {
                R.id.radioExitBehaviorAlwaysStop -> BackgroundAudioExitBehavior.ALWAYS_STOP
                R.id.radioExitBehaviorAlwaysContinue -> BackgroundAudioExitBehavior.ALWAYS_CONTINUE
                else -> BackgroundAudioExitBehavior.ASK
            }
            viewModel.updateSettings { it.copy(backgroundAudioExitBehavior = behavior) }
        }
        updateExitBehaviorVisibility()
    }

    private fun updateExitBehaviorVisibility() {
        if (!capabilityAvailability.isPersistentAudioPlaybackAvailable()) return
        binding.layoutExitBehaviorSection.isVisible = binding.rowEnablePersistentAudioPlayback.isChecked
    }

    private fun isNotificationPermissionGranted(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                requireContext(),
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun updateNotificationPermissionButtonVisibility() {
        if (!capabilityAvailability.isPersistentAudioPlaybackAvailable()) return
        binding.btnNotificationPermission.isVisible =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !isNotificationPermissionGranted() &&
            binding.rowEnablePersistentAudioPlayback.isChecked
    }

    private fun showBatteryOptimizationHintIfNeeded() {
        // Taken before the launch so the IO block never reaches into the fragment.
        val appContext = requireContext().applicationContext
        // Bound to the view: leaving the screen before the flag arrives drops a hint nobody can see.
        viewLifecycleOwner.lifecycleScope.launch {
            val (prefs, alreadyShown) = withContext(ioDispatcher) {
                val hintPrefs = appContext.getSharedPreferences(PREFS_NAME_HINT, Context.MODE_PRIVATE)
                hintPrefs to hintPrefs.getBoolean(KEY_HAS_SHOWN_BATTERY_HINT, false)
            }
            if (alreadyShown) return@launch

            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.battery_optimization_hint_title)
                .setMessage(R.string.battery_optimization_hint_message)
                .setPositiveButton(R.string.ok) { _, _ ->
                    prefs.edit().putBoolean(KEY_HAS_SHOWN_BATTERY_HINT, true).apply()
                }
                .setCancelable(false)
                .showBoundTo(this@PlaybackSettingsFragment)
        }
    }

    companion object {
        private const val AUTO_HIDE_SECONDS_DEFAULT = 15
        private const val AUTO_HIDE_SECONDS_MIN = 1
        private const val AUTO_HIDE_SECONDS_MAX = 600

        // S0577: re-used from AudioSettingsFragment - same prefs file/key so the one-shot battery hint
        // is not re-shown after the block moved tabs.
        private const val PREFS_NAME_HINT = "playback_sections_state"
        private const val KEY_HAS_SHOWN_BATTERY_HINT = "has_shown_battery_hint_background_audio"
    }
}
