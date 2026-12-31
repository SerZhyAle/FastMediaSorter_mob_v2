package com.sza.fastmediasorter.ui.player

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.RadioButton
import android.widget.SeekBar
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.DialogPlaybackControlBinding
import com.sza.fastmediasorter.di.MediaCapabilitiesEntryPoint
import com.sza.fastmediasorter.di.StreamTrackPreferenceEntryPoint
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.StereoMode
import com.sza.fastmediasorter.domain.usecase.streams.StreamTrackPreferenceUseCase
import com.sza.fastmediasorter.ui.common.dialog.DialogWindowSizer
import com.sza.fastmediasorter.ui.common.dialog.applyDialogInsets
import com.sza.fastmediasorter.ui.dialog.DialogKeyboardDelegate
import com.sza.fastmediasorter.ui.player.contracts.PlayerHostCapabilities
import com.sza.fastmediasorter.util.showBoundTo
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.launch
import timber.log.Timber
import kotlin.math.abs
import kotlin.math.roundToInt

class PlaybackControlDialogFragment : DialogFragment() {

    private enum class StereoFamily {
        FLAT,
        SPHERICAL,
    }

    private enum class ControlSection(val buttonId: Int) {
        VOLUME(R.id.btnSectionVolume),
        BALANCE(R.id.btnSectionBalance),
        AUDIO(R.id.btnSectionAudio),
        SUBTITLES(R.id.btnSectionSubtitles),
        STEREO(R.id.btnSectionStereo),
        HUE(R.id.btnSectionHue),
        BRIGHTNESS(R.id.btnSectionBrightness),
        SPEED(R.id.btnSectionSpeed)
    }

    private var _binding: DialogPlaybackControlBinding? = null
    private val binding: DialogPlaybackControlBinding
        get() = _binding!!

    private val speedSteps = listOf(
        SLOWEST_VIDEO_SPEED, 0.25f, SLOW_VIDEO_SPEED, 0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f, 2.5f, 3.0f
    )
    private val hueProgressCenter = 180
    private val brightnessProgressCenter = 50
    private var isUpdatingStereoControls = false

    // S4683: the speed the dialog last committed for the player, so the mute offer fires on the
    // crossing into slow playback instead of on every further low-speed adjustment.
    private var lastCommittedSpeed: Float = 1.0f

    private val prefs by lazy {
        requireContext().getSharedPreferences(PlaybackControlPreferences.PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val currentMediaType: MediaType?
        get() = host().currentMediaType.value

    // S0670: snapshotted once when the dialog opens (see onViewCreated). A null player handle means
    // the track set is not yet knowable, so both default to true - show the tab rather than false-hide it.
    private var hasMultipleAudioTracks = true
    private var hasSubtitles = true

    // S0763: the "3D" section is additionally gated by the user's 3D/VR master toggle. Snapshotted
    // once on open (the rail stays stable for this dialog) from the host's cached settings. Default
    // true keeps the prior behavior if the host has not resolved the setting yet.
    private var is3dVrEnabled = true

    // Snapshotted once on open so the section rail cannot change while this dialog is visible.
    private var sourceIsStream = false
    private var sourceIsLive = false

    // S0670: the 3D tab is a VR-build capability (vr + noLegal), gated by flavor, not by detected
    // stereo content. The VR-player capability flag is unusable here - it is true only on noLegal
    // (vr keeps it false under S0241) - so this reads the dedicated supportsVrMediaControls flag.
    private val supportsVrMediaControls: Boolean by lazy {
        EntryPointAccessors.fromApplication(
            requireContext().applicationContext,
            MediaCapabilitiesEntryPoint::class.java
        ).mediaCapabilities().supportsVrMediaControls
    }

    // S1144 (ADR-9): this dialog is not an @AndroidEntryPoint, so the use case is resolved the same way
    // supportsVrMediaControls above resolves its own dependency.
    private val streamTrackPreferenceUseCase: StreamTrackPreferenceUseCase by lazy {
        EntryPointAccessors.fromApplication(
            requireContext().applicationContext,
            StreamTrackPreferenceEntryPoint::class.java
        ).streamTrackPreferenceUseCase()
    }

    /**
     * S1144: persists a manual track pick against the playing channel. No-op for local playback and for
     * a stream whose URL is not knowable right now - remembering is a convenience, never a precondition
     * for the selection the user just made. The write runs on the host activity's scope: closing the
     * dialog right after the pick would cancel it on the dialog's own view scope.
     */
    private fun rememberStreamTrackPick(write: suspend (String) -> Unit) {
        if (!sourceIsStream) return
        val url = host().currentMediaFile.value?.path ?: return
        requireActivity().lifecycleScope.launch { write(url) }
    }

    private val activeSections: List<ControlSection>
        get() = when (currentMediaType) {
            MediaType.AUDIO -> listOf(ControlSection.VOLUME, ControlSection.BALANCE, ControlSection.SPEED)
            else -> buildList {
                add(ControlSection.VOLUME)
                // Never hidden by content capability: mono disables the controls, it does not remove
                // the tab (S1267 strategic §2 goal 3).
                add(ControlSection.BALANCE)
                if (hasMultipleAudioTracks) add(ControlSection.AUDIO)
                if (hasSubtitles) add(ControlSection.SUBTITLES)
                if (supportsVrMediaControls && is3dVrEnabled) add(ControlSection.STEREO)
                if (!sourceIsStream || host().supportsColorAdjustmentForActiveSource) {
                    add(ControlSection.HUE)
                    add(ControlSection.BRIGHTNESS)
                }
                if (!sourceIsLive) add(ControlSection.SPEED)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Pass 0 so the dialog inherits the host Activity's DayNight theme (Theme.FastMediaSorter)
        // instead of forcing the light-only ThemeOverlay_Material3_MaterialAlertDialog overlay.
        setStyle(STYLE_NORMAL, 0)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = DialogPlaybackControlBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        Timber.d("PlaybackControlDialog: onViewCreated mediaType=$currentMediaType")
        // S0670: snapshot track availability before building the section rail so audio/subtitle tabs
        // hide when there is nothing to choose. Read once - the rail must stay stable for this dialog.
        host().videoPlayerHandle?.let { handle ->
            hasMultipleAudioTracks = handle.getAvailableAudioTracks().size > 1
            hasSubtitles = handle.getAvailableSubtitleTracks().isNotEmpty()
        }
        // S0763: snapshot the 3D/VR master-toggle state before building the section rail.
        is3dVrEnabled = host().is3dVrEnabled
        sourceIsStream = host().activeSourceIsStream
        sourceIsLive = host().activeSourceIsLive
        setupSectionNavigation(savedInstanceState?.getString(STATE_SELECTED_SECTION))
        setupVolumeTab()
        setupBalanceTab()
        if (currentMediaType == MediaType.VIDEO) {
            setupAudioTab()
            setupSubtitleTab()
            setupStereoSection()
            setupHueTab()
            setupBrightnessTab()
        }
        setupSpeedTab()
        // All changes are applied immediately from the controls, so the explicit action here is
        // only to close the dialog in an obvious way for touch users.
        binding.btnClosePlaybackControl.setOnClickListener { dismiss() }
    }

    override fun onStart() {
        super.onStart()
        val displayMetrics = resources.displayMetrics
        val hostInsets = requireActivity().window?.decorView
            ?.let(ViewCompat::getRootWindowInsets)
            ?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        val usableWidth = (displayMetrics.widthPixels - (hostInsets?.left ?: 0) - (hostInsets?.right ?: 0))
            .coerceAtLeast(0)
        val wideMaxWidth = DialogWindowSizer.resolveWidthPx(resources, wide = true)
        val targetWidth = if (usableWidth > 0) {
            minOf((usableWidth * DIALOG_WIDTH_FRACTION).roundToInt(), wideMaxWidth)
        } else {
            wideMaxWidth
        }
        dialog?.window?.setLayout(targetWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog?.applyDialogInsets()
        // Bound the dialog to the usable screen height (excluding system bars and display cutout):
        // cap the resizable area so the section selector stays fully visible and only the bounded
        // region scrolls instead of pushing the dialog off-screen. The pre-draw pass subtracts the
        // static chrome (title + selector strip) so the cap is exact; maxHeightPx no-ops when
        // unchanged, so it settles in one reflow.
        val maxDialogHeight = DialogWindowSizer.resolveBoundedHeightPx(
            requireContext(),
            DIALOG_HEIGHT_FRACTION
        )
        val minResizableHeight = (MIN_RESIZABLE_HEIGHT_DP * displayMetrics.density).roundToInt()
        binding.playbackResizableArea.maxHeightPx = maxDialogHeight
        binding.root.doOnPreDraw {
            val chrome = binding.root.height - binding.playbackResizableArea.height
            binding.playbackResizableArea.maxHeightPx =
                (maxDialogHeight - chrome).coerceAtLeast(minResizableHeight)
        }
        // Controls apply immediately, so there is no positive action - no-op confirm keeps
        // Esc-dismiss and focus traversal without a false Enter-confirm. Initial focus is left to
        // the section navigation, which checks a section button on open.
        DialogKeyboardDelegate.applyToDialogFragment(dialog, onConfirm = {})
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SELECTED_SECTION, selectedSectionName())
    }

    private fun setupSectionNavigation(savedSectionName: String?) {
        ControlSection.entries.forEach { section ->
            sectionButton(section).isVisible = activeSections.contains(section)
        }

        val selectedSection = resolveInitialSection(savedSectionName)
        binding.groupPlaybackSections.check(selectedSection.buttonId)
        updateVisibleSection(selectedSection)
        updateNavigationState(selectedSection)

        binding.groupPlaybackSections.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val section = activeSections.firstOrNull { it.buttonId == checkedId } ?: return@addOnButtonCheckedListener
            Timber.d("PlaybackControlDialog: section selected -> $section")
            prefs.edit()
                .putString(PlaybackControlPreferences.KEY_LAST_SECTION, section.name)
                .putInt(PlaybackControlPreferences.KEY_LAST_TAB, activeSections.indexOf(section))
                .apply()
            updateVisibleSection(section)
            updateNavigationState(section)
        }
    }

    private fun resolveInitialSection(savedSectionName: String?): ControlSection {
        sectionByName(savedSectionName)?.takeIf { activeSections.contains(it) }?.let { return it }
        sectionByName(prefs.getString(PlaybackControlPreferences.KEY_LAST_SECTION, null))
            ?.takeIf { activeSections.contains(it) }
            ?.let { return it }

        val legacyIndex = prefs.getInt(PlaybackControlPreferences.KEY_LAST_TAB, 0)
        return activeSections.getOrNull(legacyIndex)
            ?: activeSections.firstOrNull()
            ?: ControlSection.VOLUME
    }

    private fun sectionByName(sectionName: String?): ControlSection? =
        ControlSection.entries.firstOrNull { it.name == sectionName }

    private fun selectedSectionName(): String {
        val checkedId = binding.groupPlaybackSections.checkedButtonId
        return activeSections.firstOrNull { it.buttonId == checkedId }?.name ?: ControlSection.VOLUME.name
    }

    private fun updateNavigationState(selectedSection: ControlSection) {
        ControlSection.entries.forEach { section ->
            val button = sectionButton(section)
            val isActive = activeSections.contains(section)
            val isSelected = section == selectedSection
            button.isVisible = isActive
            button.isEnabled = isActive
            button.isSelected = isSelected
            button.isChecked = isSelected
            button.contentDescription = button.text
            ViewCompat.setStateDescription(
                button,
                if (isSelected) getString(R.string.selected_label) else null
            )
        }
    }

    private fun sectionButton(section: ControlSection): MaterialButton =
        binding.root.findViewById(section.buttonId)

    private fun updateVisibleSection(section: ControlSection?) {
        binding.sectionVolume.isVisible = false
        binding.sectionBalance.isVisible = false
        binding.sectionAudio.isVisible = false
        binding.sectionSubtitles.isVisible = false
        binding.sectionStereo3d.isVisible = false
        binding.sectionHue.isVisible = false
        binding.sectionBrightness.isVisible = false
        binding.sectionSpeed.isVisible = false

        when (section) {
            ControlSection.VOLUME -> binding.sectionVolume.isVisible = true
            ControlSection.BALANCE -> binding.sectionBalance.isVisible = true
            ControlSection.AUDIO -> binding.sectionAudio.isVisible = true
            ControlSection.SUBTITLES -> binding.sectionSubtitles.isVisible = true
            ControlSection.STEREO -> binding.sectionStereo3d.isVisible = true
            ControlSection.HUE -> binding.sectionHue.isVisible = true
            ControlSection.BRIGHTNESS -> binding.sectionBrightness.isVisible = true
            ControlSection.SPEED -> binding.sectionSpeed.isVisible = true
            null -> binding.sectionVolume.isVisible = true
        }
    }

    private fun setupBalanceTab() {
        val leftGain = prefs.getFloat(PlaybackControlPreferences.KEY_BALANCE_LEFT_GAIN, BALANCE_DEFAULT_GAIN)
        val rightGain = prefs.getFloat(PlaybackControlPreferences.KEY_BALANCE_RIGHT_GAIN, BALANCE_DEFAULT_GAIN)
        updateBalanceLabel(leftGain, rightGain)

        bindBalancePreset(binding.btnBalance5050, BALANCE_EVEN_GAIN, BALANCE_EVEN_GAIN)
        bindBalancePreset(binding.btnBalance3070, BALANCE_QUIET_GAIN, BALANCE_LOUD_GAIN)
        bindBalancePreset(binding.btnBalance7030, BALANCE_LOUD_GAIN, BALANCE_QUIET_GAIN)

        // Mono has no sides to balance: keep the section visible and disable its controls, the same
        // shape setupVolumeTab() uses for maxVolume == 0.
        val isStereo = host().supportsChannelBalanceForActiveSource
        binding.tvBalanceNoStereo.isVisible = !isStereo
        binding.btnBalance5050.isEnabled = isStereo
        binding.btnBalance3070.isEnabled = isStereo
        binding.btnBalance7030.isEnabled = isStereo
    }

    private fun bindBalancePreset(button: MaterialButton, leftGain: Float, rightGain: Float) {
        // The numeric label alone ("30/70") does not say "balance" out of context, unlike the volume
        // presets whose own text is self-explanatory.
        button.contentDescription = getString(
            R.string.playback_control_balance_description,
            gainToPercent(leftGain),
            gainToPercent(rightGain)
        )
        button.setOnClickListener {
            prefs.edit()
                .putFloat(PlaybackControlPreferences.KEY_BALANCE_LEFT_GAIN, leftGain)
                .putFloat(PlaybackControlPreferences.KEY_BALANCE_RIGHT_GAIN, rightGain)
                .apply()
            host().setChannelBalance(leftGain, rightGain)
            updateBalanceLabel(leftGain, rightGain)
        }
    }

    private fun updateBalanceLabel(leftGain: Float, rightGain: Float) {
        val label = balancePresetLabel(leftGain, rightGain)
            ?: "${gainToPercent(leftGain)}/${gainToPercent(rightGain)}"
        binding.tvBalanceValue.text = getString(R.string.playback_control_balance_value, label)
    }

    // Null for a persisted pair matching no preset - including the unity default, which is why a
    // first open reads as the raw pair rather than as a preset name.
    private fun balancePresetLabel(leftGain: Float, rightGain: Float): String? = when {
        leftGain == BALANCE_EVEN_GAIN && rightGain == BALANCE_EVEN_GAIN ->
            getString(R.string.playback_control_balance_50_50)
        leftGain == BALANCE_QUIET_GAIN && rightGain == BALANCE_LOUD_GAIN ->
            getString(R.string.playback_control_balance_30_70)
        leftGain == BALANCE_LOUD_GAIN && rightGain == BALANCE_QUIET_GAIN ->
            getString(R.string.playback_control_balance_70_30)
        else -> null
    }

    private fun gainToPercent(gain: Float): Int = (gain * PERCENT_SCALE).roundToInt()

    private fun setupVolumeTab() {
        // S2907: control player volume (0.0-1.0) instead of system AudioManager volume. On car
        // stereos and TV boxes the system STREAM_MUSIC volume is often fixed, so the previous
        // AudioManager.setStreamVolume calls were no-ops. The seek bar works in percent (0-100).
        val currentVolume = host().getPlayerVolume()
        val currentPercent = (currentVolume * PERCENT_SCALE).roundToInt()

        binding.seekVolume.max = MAX_VOLUME_PERCENT
        binding.seekVolume.progress = currentPercent
        updateVolumeLabel(currentPercent)
        syncMuteToggleUi(currentPercent)

        binding.btnVolumeHalf.setOnClickListener {
            applyVolumePreset(VOLUME_HALF)
        }
        binding.btnVolumeMax.setOnClickListener {
            applyVolumePreset(VOLUME_MAX)
        }

        binding.seekVolume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val volume = progress / PERCENT_SCALE
                host().setPlayerVolume(volume)
                if (progress > 0) {
                    prefs.edit().putInt(PlaybackControlPreferences.KEY_LAST_NON_ZERO_VOLUME, progress).apply()
                }
                updateVolumeLabel(progress)
                syncMuteToggleUi(progress)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.btnMuteToggle.setOnClickListener {
            val liveVolume = host().getPlayerVolume()
            if (liveVolume == 0f) {
                val restorePercent = prefs.getInt(
                    PlaybackControlPreferences.KEY_LAST_NON_ZERO_VOLUME,
                    HALF_VOLUME_PERCENT
                )
                applyVolumePreset(restorePercent / PERCENT_SCALE)
            } else {
                mutePlayer()
            }
        }
    }

    private fun applyVolumePreset(volume: Float) {
        val targetVolume = volume.coerceIn(0f, 1f)
        val percent = (targetVolume * PERCENT_SCALE).roundToInt()
        host().setPlayerVolume(targetVolume)
        binding.seekVolume.progress = percent
        if (percent > 0) {
            prefs.edit().putInt(PlaybackControlPreferences.KEY_LAST_NON_ZERO_VOLUME, percent).apply()
        }
        updateVolumeLabel(percent)
        syncMuteToggleUi(percent)
    }

    // S2907 mute path shared by the volume toggle and the S4683 low-speed offer: remember the
    // volume to restore, then silence the player.
    private fun mutePlayer() {
        val liveVolume = host().getPlayerVolume()
        if (liveVolume <= VOLUME_MUTED) return
        prefs.edit()
            .putInt(
                PlaybackControlPreferences.KEY_LAST_NON_ZERO_VOLUME,
                (liveVolume * PERCENT_SCALE).roundToInt()
            )
            .apply()
        applyVolumePreset(VOLUME_MUTED)
    }

    private fun syncMuteToggleUi(percent: Int) {
        val isMuted = percent == 0
        binding.btnMuteToggle.isSelected = isMuted
        binding.btnMuteToggle.setText(
            if (isMuted) R.string.playback_control_unmute else R.string.playback_control_mute
        )
        ViewCompat.setStateDescription(
            binding.btnMuteToggle,
            getString(
                if (isMuted) R.string.playback_control_mute_active else R.string.playback_control_mute_inactive
            )
        )
    }

    private fun setupAudioTab() {
        val handle = host().videoPlayerHandle ?: return
        val tracks = handle.getAvailableAudioTracks()
        binding.groupAudioTracks.removeAllViews()
        binding.tvAudioEmpty.isVisible = tracks.isEmpty()

        tracks.forEach { track ->
            val button = RadioButton(requireContext()).apply {
                text = track.label
                // RadioGroup records the id of a pre-checked child inside addView, before it
                // would assign one itself; without an id here that mark is never cleared.
                id = View.generateViewId()
                isChecked = track.isSelected
                minHeight = (48 * resources.displayMetrics.density).roundToInt()
                // Audio/subtitle rows are added at runtime, so they need explicit focus flags to
                // participate in D-pad/gamepad navigation the same way as the XML-defined controls.
                isFocusable = true
                isFocusableInTouchMode = false
                setOnClickListener {
                    handle.selectAudioTrack(track.groupIndex, track.trackIndex)
                    rememberStreamTrackPick { url ->
                        streamTrackPreferenceUseCase.writeAudio(url, track.language)
                    }
                }
            }
            binding.groupAudioTracks.addView(button)
        }
    }

    private fun setupSubtitleTab() {
        val handle = host().videoPlayerHandle ?: return
        val tracks = handle.getAvailableSubtitleTracks()
        binding.groupSubtitleTracks.removeAllViews()
        binding.tvSubtitleEmpty.isVisible = tracks.isEmpty()

        val offButton = RadioButton(requireContext()).apply {
            text = getString(R.string.subtitle_off)
            // RadioGroup records the id of a pre-checked child inside addView, before it
            // would assign one itself; without an id here that mark is never cleared.
            id = View.generateViewId()
            isChecked = tracks.none { it.isSelected }
            minHeight = (48 * resources.displayMetrics.density).roundToInt()
            isFocusable = true
            isFocusableInTouchMode = false
            setOnClickListener {
                val groupIndex = tracks.firstOrNull()?.groupIndex ?: 0
                handle.selectSubtitleTrack(groupIndex, -1)
                rememberStreamTrackPick { url ->
                    streamTrackPreferenceUseCase.writeSubtitle(url, null, false)
                }
            }
        }
        binding.groupSubtitleTracks.addView(offButton)

        tracks.forEach { track ->
            val button = RadioButton(requireContext()).apply {
                text = track.label
                // RadioGroup records the id of a pre-checked child inside addView, before it
                // would assign one itself; without an id here that mark is never cleared.
                id = View.generateViewId()
                isChecked = track.isSelected
                minHeight = (48 * resources.displayMetrics.density).roundToInt()
                isFocusable = true
                isFocusableInTouchMode = false
                setOnClickListener {
                    handle.selectSubtitleTrack(track.groupIndex, track.trackIndex)
                    rememberStreamTrackPick { url ->
                        streamTrackPreferenceUseCase.writeSubtitle(url, track.language, true)
                    }
                }
            }
            binding.groupSubtitleTracks.addView(button)
        }
    }

    private fun setupStereoSection() {
        val currentMode = host().stereoMode.value
        bindStereoMode(currentMode)

        // Stereo mode is session-scoped in the ViewModel; switching it here immediately updates
        // the Media3 effects pipeline via the existing collector in PlayerManagerInitializer.
        binding.radioGroup3D.setOnCheckedChangeListener { _, checkedId ->
            if (isUpdatingStereoControls) return@setOnCheckedChangeListener
            val mode = when (checkedId) {
                R.id.radio3DSbs -> StereoMode.SBS_FULL
                R.id.radio3DOU -> StereoMode.OU
                R.id.radio3DMono -> StereoMode.MONO
                else -> StereoMode.AUTO
            }
            handleStereoModeSelection(mode)
        }

        binding.radioGroupSpherical3D.setOnCheckedChangeListener { _, checkedId ->
            if (isUpdatingStereoControls) return@setOnCheckedChangeListener
            val mode = when (checkedId) {
                R.id.radio360Mono -> StereoMode.EQUIRECT_360_MONO
                R.id.radio360Sbs -> StereoMode.EQUIRECT_360_SBS
                R.id.radio360Ou -> StereoMode.EQUIRECT_360_OU
                R.id.radioVr180 -> StereoMode.VR180_FISHEYE_SBS
                R.id.radioCylinder180 -> StereoMode.CYLINDER_180
                else -> StereoMode.AUTO
            }
            handleStereoModeSelection(mode)
        }

        binding.switchVrOverrideFormatType.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingStereoControls) return@setOnCheckedChangeListener
            updateStereoFamilyAvailability(resolveStereoFamily(host().stereoMode.value), isChecked)
        }
    }

    private fun bindStereoMode(mode: StereoMode) {
        isUpdatingStereoControls = true
        binding.radioGroup3D.check(flatRadioIdFor(mode))
        binding.radioGroupSpherical3D.check(sphericalRadioIdFor(mode))
        binding.switchVrOverrideFormatType.setCheckedSilently(false)
        updateStereoFamilyAvailability(resolveStereoFamily(mode), allowCrossFamilyOverride = false)
        updateStereoDetectedLabel(mode)
        isUpdatingStereoControls = false
    }

    private fun handleStereoModeSelection(mode: StereoMode) {
        Timber.d("PlaybackControlDialog: Stereo mode selected → $mode")

        host().rememberStereoModeForCurrentFile(mode)
        host().setStereoMode(mode)

        // Bind UI to the user's choice, not the resolved effective renderer mode.
        // When AUTO is selected, effectiveStereoMode is already resolved to the detected
        // value - using it here would jump the radio off AUTO immediately. ADR-1 (S0030).
        bindStereoMode(mode)

        if (mode != StereoMode.AUTO) {
            val effectiveMode = host().stereoMode.value
            host().showMessage(
                getString(R.string.playback_settings_3d_manual_toast, stereoModeLabel(effectiveMode))
            )
        }
    }

    private fun updateStereoDetectedLabel(mode: StereoMode) {
        if (mode == StereoMode.AUTO) {
            // When user is on AUTO, show the detected mode as secondary info if available.
            // This satisfies strategic completion criteria §11.4 (S0030): the radio stays on
            // AUTO while the user can still see which concrete mode is actually being used.
            val detected = host().detectedStereoMode.value
            val hasInfo = detected != StereoMode.UNKNOWN && detected != StereoMode.AUTO
            binding.tvStereoDetected.isVisible = hasInfo
            if (hasInfo) {
                binding.tvStereoDetected.text = getString(
                    R.string.playback_settings_3d_current, stereoModeLabel(detected)
                )
            }
            return
        }
        binding.tvStereoDetected.isVisible = true
        binding.tvStereoDetected.text = getString(R.string.playback_settings_3d_current, stereoModeLabel(mode))
    }

    private fun updateStereoFamilyAvailability(activeFamily: StereoFamily, allowCrossFamilyOverride: Boolean) {
        val flatEnabled = allowCrossFamilyOverride || activeFamily == StereoFamily.FLAT
        val sphericalEnabled = allowCrossFamilyOverride || activeFamily == StereoFamily.SPHERICAL
        setGroupEnabled(binding.radioGroup3D, flatEnabled)
        setGroupEnabled(binding.radioGroupSpherical3D, sphericalEnabled)
    }

    private fun setGroupEnabled(group: ViewGroup, enabled: Boolean) {
        group.alpha = if (enabled) 1f else 0.5f
        group.isEnabled = enabled
        for (index in 0 until group.childCount) {
            group.getChildAt(index).isEnabled = enabled
        }
    }

    private fun resolveStereoFamily(mode: StereoMode): StereoFamily {
        if (mode.isSpherical()) return StereoFamily.SPHERICAL
        // Explicit flat modes (SBS/OU/MONO) always map to FLAT regardless of detectedStereoMode.
        // Only AUTO/UNKNOWN fall back to the detected result so the correct group is pre-selected.
        if (mode != StereoMode.AUTO && mode != StereoMode.UNKNOWN) return StereoFamily.FLAT
        val detectedMode = host().detectedStereoMode.value
        return if (detectedMode.isSpherical()) StereoFamily.SPHERICAL else StereoFamily.FLAT
    }

    private fun flatRadioIdFor(mode: StereoMode): Int = when (mode) {
        StereoMode.SBS_FULL, StereoMode.SBS_HALF -> R.id.radio3DSbs
        StereoMode.OU -> R.id.radio3DOU
        StereoMode.MONO -> R.id.radio3DMono
        else -> R.id.radio3DAuto
    }

    private fun sphericalRadioIdFor(mode: StereoMode): Int = when (mode) {
        StereoMode.EQUIRECT_360_MONO, StereoMode.EQUIRECT_180_MONO -> R.id.radio360Mono
        StereoMode.EQUIRECT_360_SBS, StereoMode.EQUIRECT_180_SBS -> R.id.radio360Sbs
        StereoMode.EQUIRECT_360_OU -> R.id.radio360Ou
        StereoMode.VR180_FISHEYE_SBS -> R.id.radioVr180
        StereoMode.CYLINDER_180 -> R.id.radioCylinder180
        else -> R.id.radio360Auto
    }

    private fun stereoModeLabel(mode: StereoMode): String = getString(
        when (mode) {
            StereoMode.SBS_FULL, StereoMode.SBS_HALF -> R.string.playback_settings_3d_sbs
            StereoMode.OU -> R.string.playback_settings_3d_ou
            StereoMode.MONO -> R.string.playback_settings_3d_mono
            StereoMode.EQUIRECT_360_MONO, StereoMode.EQUIRECT_180_MONO -> R.string.playback_settings_3d_360_mono
            StereoMode.EQUIRECT_360_SBS, StereoMode.EQUIRECT_180_SBS -> R.string.playback_settings_3d_360_sbs
            StereoMode.EQUIRECT_360_OU -> R.string.playback_settings_3d_360_ou
            StereoMode.VR180_FISHEYE_SBS -> R.string.playback_settings_3d_vr180
            StereoMode.CYLINDER_180 -> R.string.playback_settings_3d_cylinder_180
            else -> R.string.playback_settings_3d_auto
        }
    )

    private fun setupHueTab() {
        val handle = host().videoPlayerHandle ?: return
        val savedHue = prefs.getFloat(
            PlaybackControlPreferences.KEY_HUE_DEGREES,
            handle.getHueAdjustmentDegrees()
        )
        binding.seekHue.max = hueProgressCenter * 2
        binding.seekHue.progress = hueToProgress(savedHue)
        updateHueLabel(savedHue)

        // Align the player with persisted state even if the dialog opens after player recreation.
        handle.setHueAdjustmentDegrees(savedHue)

        binding.seekHue.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val hueDegrees = progressToHue(progress)
                Timber.d("PlaybackControlDialog: HUE slider → $hueDegrees° (progress=$progress)")
                prefs.edit().putFloat(PlaybackControlPreferences.KEY_HUE_DEGREES, hueDegrees).apply()
                handle.setHueAdjustmentDegrees(hueDegrees)
                updateHueLabel(hueDegrees)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.btnResetHue.setOnClickListener {
            resetHue()
        }
    }

    private fun setupBrightnessTab() {
        val handle = host().videoPlayerHandle ?: return
        val brightnessProgress = prefs.getInt(
            PlaybackControlPreferences.KEY_BRIGHTNESS_PERCENT,
            handle.getBrightnessProgress()
        )
        binding.seekBrightness.progress = brightnessProgress
        updateBrightnessLabel(handle.getBrightnessPercentOffset())

        // Align the player with persisted state, as setupHueTab does for HUE.
        handle.setBrightnessProgress(brightnessProgress)

        binding.seekBrightness.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                Timber.d("PlaybackControlDialog: Brightness slider → progress=$progress")
                prefs.edit().putInt(PlaybackControlPreferences.KEY_BRIGHTNESS_PERCENT, progress).apply()
                handle.setBrightnessProgress(progress)
                updateBrightnessLabel(handle.getBrightnessPercentOffset())
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.btnResetBrightness.setOnClickListener {
            resetBrightness()
        }
    }

    private fun setupSpeedTab() {
        val currentSpeed = host().videoPlayerHandle?.getPlaybackSpeed() ?: 1.0f
        val selectedIndex = speedSteps.indices.minByOrNull { index -> abs(speedSteps[index] - currentSpeed) }
            ?: speedSteps.indexOf(1.0f)
        // Drive max from speedSteps so XML and code stay in sync
        binding.seekSpeed.max = speedSteps.size - 1
        binding.seekSpeed.progress = selectedIndex
        updateSpeedLabel(speedSteps[selectedIndex])
        lastCommittedSpeed = speedSteps[selectedIndex]

        binding.seekSpeed.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val speed = speedSteps.getOrElse(progress) { 1.0f }
                Timber.d("PlaybackControlDialog: Speed slider → ${speed}x (progress=$progress)")
                host().videoPlayerHandle?.setPlaybackSpeed(speed)
                updateSpeedLabel(speed)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                host().videoPlayerHandle?.getPlaybackSpeed()?.let(::maybeOfferMuteForLowSpeed)
            }
        })

        binding.btnResetSpeed.setOnClickListener {
            resetSpeed()
        }

        binding.btnSpeed05.setOnClickListener { applySpeedPreset(0.5f) }
        binding.btnSpeed15.setOnClickListener { applySpeedPreset(1.5f) }
        binding.btnSpeed20.setOnClickListener { applySpeedPreset(2.0f) }
    }

    private fun applySpeedPreset(speed: Float) {
        val index = speedSteps.indices.minByOrNull { abs(speedSteps[it] - speed) } ?: return
        binding.seekSpeed.progress = index
        host().videoPlayerHandle?.setPlaybackSpeed(speed)
        updateSpeedLabel(speed)
        maybeOfferMuteForLowSpeed(speed)
    }

    // S4683: below the threshold the audio track stops being intelligible, so offer to mute it once
    // per crossing into slow speed. A muted player has nothing to offer; declining changes nothing.
    private fun maybeOfferMuteForLowSpeed(speed: Float) {
        val crossedIntoSlowSpeed =
            speed < SPEED_MUTE_OFFER_THRESHOLD && lastCommittedSpeed >= SPEED_MUTE_OFFER_THRESHOLD
        lastCommittedSpeed = speed
        if (!crossedIntoSlowSpeed) return
        if (host().getPlayerVolume() <= VOLUME_MUTED) return
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.playback_control_low_speed_mute_title)
            .setMessage(R.string.playback_control_low_speed_mute_message)
            .setPositiveButton(R.string.playback_control_mute) { _, _ -> mutePlayer() }
            .setNegativeButton(R.string.playback_control_low_speed_mute_cancel, null)
            .showBoundTo(this)
    }

    private fun updateVolumeLabel(percent: Int) {
        binding.tvVolumeValue.text = getString(R.string.volume_level, percent)
    }

    private fun updateBrightnessLabel(progress: Int) {
        binding.tvBrightnessValue.text = getString(R.string.playback_control_brightness_value, progress)
    }

    private fun updateHueLabel(hueDegrees: Float) {
        binding.tvHueValue.text = getString(R.string.playback_control_hue_value, hueDegrees.toInt())
    }

    private fun updateSpeedLabel(speed: Float) {
        binding.tvSpeedValue.text = getString(R.string.playback_control_speed_value, speed)
    }

    private fun hueToProgress(hueDegrees: Float): Int =
        (hueDegrees.coerceIn(-180f, 180f) + hueProgressCenter).toInt()

    private fun progressToHue(progress: Int): Float =
        (progress.coerceIn(0, hueProgressCenter * 2) - hueProgressCenter).toFloat()

    private fun resetHue() {
        val handle = host().videoPlayerHandle ?: return
        prefs.edit().putFloat(PlaybackControlPreferences.KEY_HUE_DEGREES, 0f).apply()
        binding.seekHue.progress = hueToProgress(0f)
        handle.setHueAdjustmentDegrees(0f)
        updateHueLabel(0f)
    }

    private fun resetBrightness() {
        val handle = host().videoPlayerHandle ?: return
        prefs.edit().putInt(PlaybackControlPreferences.KEY_BRIGHTNESS_PERCENT, brightnessProgressCenter).apply()
        binding.seekBrightness.progress = brightnessProgressCenter
        handle.setBrightnessProgress(brightnessProgressCenter)
        updateBrightnessLabel(handle.getBrightnessPercentOffset())
    }

    private fun resetSpeed() {
        val defaultSpeed = 1.0f
        val defaultIndex = speedSteps.indexOf(defaultSpeed).coerceAtLeast(0)
        binding.seekSpeed.progress = defaultIndex
        host().videoPlayerHandle?.setPlaybackSpeed(defaultSpeed)
        updateSpeedLabel(defaultSpeed)
        lastCommittedSpeed = defaultSpeed
    }

    /** Returns the host activity cast to [PlayerHostCapabilities]. Both [PlayerActivity] and
     * [StandalonePlayerActivity] implement this interface; if neither does, this will throw an
     * informative ClassCastException at the call site. */
    private fun host(): PlayerHostCapabilities = requireActivity() as PlayerHostCapabilities

    companion object {
        const val TAG = "PlaybackControlDialog"
        private const val STATE_SELECTED_SECTION = "selected_section"
        private const val DIALOG_WIDTH_FRACTION = 0.95f
        private const val DIALOG_HEIGHT_FRACTION = 0.90
        private const val MIN_RESIZABLE_HEIGHT_DP = 96
        private const val SLOWEST_VIDEO_SPEED = 0.1f
        private const val SLOW_VIDEO_SPEED = 0.3f

        // S4683: below this speed the audio track stops being useful, so the dialog offers to mute.
        private const val SPEED_MUTE_OFFER_THRESHOLD = 0.5f

        // S1267 ADR-1: the first number of a preset label is always the LEFT channel.
        private const val BALANCE_DEFAULT_GAIN = 1f
        private const val BALANCE_EVEN_GAIN = 0.5f
        private const val BALANCE_QUIET_GAIN = 0.3f
        private const val BALANCE_LOUD_GAIN = 0.7f
        private const val PERCENT_SCALE = 100f

        // S2907: player volume is 0.0-1.0; the seek bar works in percent (0-100).
        private const val MAX_VOLUME_PERCENT = 100
        private const val HALF_VOLUME_PERCENT = 50
        private const val VOLUME_HALF = 0.5f
        private const val VOLUME_MAX = 1.0f
        private const val VOLUME_MUTED = 0f

        fun newInstance(): PlaybackControlDialogFragment = PlaybackControlDialogFragment()
    }
}
