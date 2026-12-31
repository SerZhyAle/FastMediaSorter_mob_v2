package com.sza.fastmediasorter.ui.player.helpers

import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.BackgroundAudioExitBehavior
import com.sza.fastmediasorter.domain.model.PlaybackOrderMode
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.ui.player.PlayerViewModel.PlayerEvent
import com.sza.fastmediasorter.ui.player.PlayerViewModel.PlayerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import timber.log.Timber
import kotlin.random.Random

/**
 * Player preferences the user changes from the player itself - slideshow, playback order, command
 * panel, exit behavior and the rotation sensor - mirrored into [PlayerState] and persisted.
 */
class PlayerPreferencesCoordinator(
    private val scope: CoroutineScope,
    private val settingsRepository: SettingsRepository,
    private val resourceRepository: ResourceRepository,
    private val stateFlow: StateFlow<PlayerState>,
    private val updateState: ((PlayerState) -> PlayerState) -> Unit,
    private val sendEvent: (PlayerEvent) -> Unit,
) {
    // MEDIA-VIEWER 5.2: a repeated start speeds up the running show only - the stored preference stays
    // unchanged, so the interval it held before the first speed-up is kept here until the show stops.
    private var storedSlideShowIntervalMs: Long? = null

    // S0162: set from PlayerActivity.onCreate via initRotationCapability()
    private var hasAccelerometer: Boolean = false
    private var rotationSettingsJob: Job? = null
    private var commandPanelSaveJob: Job? = null

    fun setSlideShowActive(isActive: Boolean) {
        val restored = if (isActive) null else storedSlideShowIntervalMs
        storedSlideShowIntervalMs = null
        updateState { current ->
            current.copy(isSlideShowActive = isActive, slideShowInterval = restored ?: current.slideShowInterval)
        }
    }

    fun setSlideShowInterval(interval: Long) {
        storedSlideShowIntervalMs = null
        updateState { it.copy(slideShowInterval = interval) }
        saveSlideshowSettings(interval, stateFlow.value.playToEndInSlideshow)
    }

    fun accelerateRunningSlideShow(interval: Long) {
        if (storedSlideShowIntervalMs == null) storedSlideShowIntervalMs = stateFlow.value.slideShowInterval
        updateState { it.copy(slideShowInterval = interval) }
    }

    fun setPlayToEndInSlideshow(playToEnd: Boolean) {
        updateState { it.copy(playToEndInSlideshow = playToEnd) }
        saveSlideshowSettings(storedSlideShowIntervalMs ?: stateFlow.value.slideShowInterval, playToEnd)
    }

    fun setSkipVideosInSlideshow(skipVideos: Boolean) {
        updateState { it.copy(skipVideosInSlideshow = skipVideos) }
        persist("Failed to save slideshow skip-videos setting") { it.copy(skipVideosInSlideshow = skipVideos) }
    }

    fun setSlideshowMusicEnabled(enabled: Boolean) {
        updateState { it.copy(enableSlideshowBackgroundMusic = enabled) }
        persist("Failed to save slideshow music settings") { it.copy(enableSlideshowBackgroundMusic = enabled) }
    }

    fun setSlideshowMusicResourceId(resourceId: Long?) {
        updateState { it.copy(slideshowMusicResourceId = resourceId) }
        persist("Failed to save slideshow music settings") { it.copy(slideshowMusicResourceId = resourceId) }
    }

    private fun saveSlideshowSettings(intervalMs: Long, playToEnd: Boolean) =
        persist("Failed to save slideshow settings") { settings ->
            settings.copy(
                slideshowInterval = (intervalMs / MILLIS_PER_SECOND).toInt(),
                playToEndInSlideshow = playToEnd,
            )
        }

    fun updateExitBehavior(behavior: BackgroundAudioExitBehavior) =
        persist("Failed to save background audio exit behavior") { it.copy(backgroundAudioExitBehavior = behavior) }

    private fun persist(failureMessage: String, transform: suspend (AppSettings) -> AppSettings) {
        scope.launch {
            runCatching { settingsRepository.updateSettings(transform) }
                .onFailure { it.errorUnlessCancellation(failureMessage) }
        }
    }

    fun setPlaybackOrderMode(mode: PlaybackOrderMode) {
        updateState { it.copy(playbackOrderMode = mode) }
        if (mode == PlaybackOrderMode.SHUFFLE && stateFlow.value.files.isNotEmpty()) {
            rebuildShuffleIndices()
        }
    }

    // The current file always heads the shuffled order, so a shuffle never jumps away from it.
    private fun rebuildShuffleIndices() {
        val files = stateFlow.value.files
        if (files.isEmpty()) return
        val indices = files.indices.toMutableList().also { it.shuffle(Random) }
        val current = stateFlow.value.currentIndex
        val pos = indices.indexOf(current)
        if (pos == 0 && indices.size > 1) {
            val swap = Random.nextInt(1, indices.size)
            indices[0] = indices[swap].also { indices[swap] = indices[0] }
        } else if (pos > 0) {
            indices.removeAt(pos)
            indices.add(0, current)
        }
        updateState { it.copy(shuffleIndices = indices) }
    }

    fun toggleCommandPanel() {
        val newShowCommandPanel = !stateFlow.value.showCommandPanel
        updateState { it.copy(showCommandPanel = newShowCommandPanel, commandChromeHidden = false) }
        val resource = stateFlow.value.resource ?: return
        // Only the latest toggle's value may land; a rapid second click supersedes the first write.
        commandPanelSaveJob?.cancel()
        commandPanelSaveJob = scope.launch {
            runCatching {
                val globalDefault = settingsRepository.getSettings().first().defaultShowCommandPanel
                // A value equal to the global default is stored as null, so the resource follows the default.
                val effective = newShowCommandPanel.takeIf { it != globalDefault }
                // Re-read the row: the snapshot taken at load time would revert every column
                // written elsewhere since then.
                val stored = resourceRepository.getResourceById(resource.id) ?: return@launch
                resourceRepository.updateResource(stored.copy(showCommandPanel = effective))
                Timber.d("toggleCommandPanel: saved $effective for resource ${resource.id} (default=$globalDefault)")
            }.onFailure { it.errorUnlessCancellation("Failed to save command panel preference") }
        }
    }

    /**
     * S0162: maps rotation-related settings into [PlayerState] for the ViewModel's lifetime. The
     * ViewModel outlives activity recreation, which calls this again, so only the first call collects.
     */
    fun initRotationCapability(hasAccelerometer: Boolean) {
        this.hasAccelerometer = hasAccelerometer
        if (rotationSettingsJob?.isActive == true) return
        rotationSettingsJob = scope.launch {
            settingsRepository.getSettings().collect { s ->
                updateState {
                    it.copy(
                        playerFollowSystemRotation = s.playerFollowSystemRotation,
                        playerRotationSensorEnabled = s.playerRotationSensorEnabled,
                        showRotationToggle = !s.playerFollowSystemRotation &&
                            this@PlayerPreferencesCoordinator.hasAccelerometer,
                    )
                }
            }
        }
    }

    /** S0162: the toggle is hidden while the player follows the OS rotation, so the call is ignored then. */
    fun toggleRotationSensor() {
        val current = stateFlow.value
        if (current.effectiveFollowSystemRotation) return
        val newEnabled = !current.playerRotationSensorEnabled
        updateState { it.copy(playerRotationSensorEnabled = newEnabled) }
        scope.launch {
            settingsRepository.updateSettings { it.copy(playerRotationSensorEnabled = newEnabled) }
            sendEvent(PlayerEvent.RotationSensorToggled(newEnabled))
        }
    }

    private companion object {
        const val MILLIS_PER_SECOND = 1000
    }
}
