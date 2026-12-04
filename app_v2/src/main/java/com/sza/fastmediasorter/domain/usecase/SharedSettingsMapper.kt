package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.core.letterbox.LetterboxFillMath
import com.sza.fastmediasorter.core.theme.ColorThemePrefs
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.BrowseSwipeAction
import com.sza.fastmediasorter.domain.model.ResourceGridCellSize
import com.sza.fastmediasorter.domain.model.SettingsRestoreMode
import com.sza.fastmediasorter.domain.model.SharedSettingValue
import com.sza.fastmediasorter.domain.model.SharedSettingValue.BoolVal
import com.sza.fastmediasorter.domain.model.SharedSettingValue.IntVal
import com.sza.fastmediasorter.domain.model.SharedSettingValue.StringListVal
import com.sza.fastmediasorter.domain.model.SharedSettingValue.StringVal
import com.sza.fastmediasorter.domain.model.SortMode
import com.sza.fastmediasorter.domain.model.StereoMode
import com.sza.fastmediasorter.domain.model.StreamTrackLanguage
import java.util.Locale

/**
 * Bidirectional mapper between [AppSettings] (+ UI language) and the 39 `fms-a`-supported keys of
 * the `sza-settings-backup` 1.0 shared registry (contract SETTINGS-BACKUP 0.2, SHARED-KEY-REGISTRY.md).
 */
@Suppress("TooManyFunctions", "LargeClass")
object SharedSettingsMapper {

    private const val COLOR_THEME_SYSTEM = "AUTO"
    private const val COLOR_THEME_LIGHT = "LIGHT"
    private const val COLOR_THEME_DARK = "DARK"

    private const val BACKDROP_CANVAS_WAVES = "CANVAS_WAVES"
    private const val BACKDROP_CANVAS_BARS = "CANVAS_BARS"
    private const val BACKDROP_AVD_PULSE = "AVD_PULSE"
    private const val BACKDROP_VISUALIZATION = "VISUALIZATION"
    private const val BACKDROP_NONE = "NONE"

    private const val FORMAT_JPG = "JPG"
    private const val FORMAT_PNG = "PNG"

    private const val TOKEN_SYSTEM = "system"
    private const val TOKEN_LIGHT = "light"
    private const val TOKEN_DARK = "dark"
    private const val TOKEN_GRID = "grid"
    private const val TOKEN_LIST = "list"
    private const val TOKEN_NAME = "name"
    private const val TOKEN_DATE = "date"
    private const val TOKEN_SIZE = "size"
    private const val TOKEN_TYPE = "type"
    private const val TOKEN_AUTO = "auto"
    private const val TOKEN_OFF = "off"
    private const val TOKEN_DELETE = "delete"
    private const val TOKEN_SEND = "send"
    private const val TOKEN_INFO = "info"
    private const val TOKEN_SKIP = "skip"
    private const val TOKEN_OVERWRITE = "overwrite"
    private const val TOKEN_ASK = "ask"
    private const val TOKEN_RENAME = "rename"
    private const val TOKEN_ALWAYS = "always"
    private const val TOKEN_PERMANENT_ONLY = "permanentOnly"
    private const val TOKEN_NEVER = "never"
    private const val TOKEN_WAVE_PARTICLES = "waveParticles"
    private const val TOKEN_EQUALIZER_BARS = "equalizerBars"
    private const val TOKEN_VIDEO_BACKDROP = "videoBackdrop"
    private const val TOKEN_PHOTOS = "photos"
    private const val TOKEN_NONE = "none"
    private const val TOKEN_MONO = "mono"
    private const val TOKEN_SBS = "sbs"
    private const val TOKEN_OU = "ou"
    private const val TOKEN_ANAGLYPH_SBS = "anaglyphSbs"
    private const val TOKEN_ANAGLYPH_OU = "anaglyphOu"
    private const val TOKEN_FLAT = "flat"
    private const val TOKEN_VR180 = "vr180"
    private const val TOKEN_360 = "360"
    private const val TOKEN_JPG = "jpg"
    private const val TOKEN_PNG = "png"
    private const val TOKEN_SMALL = "small"
    private const val TOKEN_MEDIUM = "medium"
    private const val TOKEN_LARGE = "large"
    private const val TOKEN_XLARGE = "xlarge"
    private const val DEFAULT_LANGUAGE = "en"

    data class SharedSettingsApplyResult(
        val settings: AppSettings,
        val language: String?,
        val appliedCount: Int,
        val unknownEnumKeys: List<String>,
        val degradedOrClampedKeys: List<String>
    )

    private class ApplyState(
        var settings: AppSettings,
        var language: String?,
        val isReplace: Boolean
    ) {
        var appliedCount: Int = 0
        val unknownEnumKeys = mutableListOf<String>()
        val degradedOrClampedKeys = mutableListOf<String>()
    }

    fun toSharedSettings(settings: AppSettings, language: String): LinkedHashMap<String, SharedSettingValue> {
        val map = LinkedHashMap<String, SharedSettingValue>()
        putUiAndBrowseKeys(map, settings, language)
        putSortingAndViewerKeys(map, settings)
        putPlaybackVrStorageAndProgramsKeys(map, settings)
        return map
    }

    private fun putUiAndBrowseKeys(
        map: LinkedHashMap<String, SharedSettingValue>,
        settings: AppSettings,
        language: String
    ) {
        map["ui.language"] = StringVal(exportLanguage(language))
        map["ui.theme"] = StringVal(exportTheme(settings.colorTheme))
        map["ui.reduceMotion"] = BoolVal(settings.disableAnimations)
        map["ui.keepScreenOnPlayback"] = BoolVal(settings.keepScreenOnPlayer)
        map["browse.viewMode"] = StringVal(if (settings.defaultGridMode) TOKEN_GRID else TOKEN_LIST)
        map["browse.sortKey"] = StringVal(exportSortKey(settings.defaultSortMode))
        map["browse.sortDescending"] = BoolVal(settings.defaultSortMode.name.endsWith("_DESC"))
        map["browse.mediaKinds"] = StringListVal(exportMediaKinds(settings))
        map["browse.showHiddenFiles"] = BoolVal(settings.showHiddenFiles)
        map["browse.includeSubfolders"] = BoolVal(settings.showSubfoldersAsItems)
        map["browse.swipeLeftAction"] = StringVal(exportSwipeAction(settings.browseSwipeLeftAction))
        map["browse.swipeRightAction"] = StringVal(exportSwipeAction(settings.browseSwipeRightAction))
    }

    private fun putSortingAndViewerKeys(
        map: LinkedHashMap<String, SharedSettingValue>,
        settings: AppSettings
    ) {
        map["sorting.advanceAfterCopy"] = BoolVal(settings.goToNextAfterCopy)
        map["sorting.copyConflict"] = StringVal(if (settings.overwriteOnCopy) TOKEN_OVERWRITE else TOKEN_SKIP)
        map["sorting.moveConflict"] = StringVal(if (settings.overwriteOnMove) TOKEN_OVERWRITE else TOKEN_SKIP)
        map["sorting.useTrash"] = BoolVal(settings.useTrash)
        map["sorting.confirmDelete"] = StringVal(if (settings.confirmDelete) TOKEN_ALWAYS else TOKEN_NEVER)
        map["viewer.letterboxExtension"] = BoolVal(settings.dynamicBackgroundExtension)
        map["viewer.letterboxHalo"] = BoolVal(settings.letterboxHalo.enabled)
        map["viewer.letterboxHaloAnimated"] = BoolVal(settings.letterboxHalo.growth)
        map["viewer.letterboxHaloSpeed"] = StringVal(
            LetterboxFillMath.normalizeSpeed(settings.letterboxHalo.speed)
        )
        map["viewer.touchZonesEnabled"] = BoolVal(settings.nineZoneGridEnabled)
        map["viewer.resumeLastPlayback"] = BoolVal(settings.resumeOnNextLaunch)
    }

    private fun putPlaybackVrStorageAndProgramsKeys(
        map: LinkedHashMap<String, SharedSettingValue>,
        settings: AppSettings
    ) {
        map["slideshow.intervalSec"] = IntVal(
            settings.slideshowInterval.coerceIn(
                SharedSettingsKeyRegistry.SLIDESHOW_MIN_SEC,
                SharedSettingsKeyRegistry.SLIDESHOW_MAX_SEC
            )
        )
        map["slideshow.backgroundMusicEnabled"] = BoolVal(settings.enableSlideshowBackgroundMusic)
        map["playback.preferredAudioLanguage"] = StringVal(
            settings.streamsDefaultAudioLanguage.isoCodeOrNull().orEmpty()
        )
        map["playback.preferredSubtitleLanguage"] = StringVal(
            settings.streamsDefaultSubtitleLanguage.isoCodeOrNull().orEmpty()
        )
        map["playback.audioBackdrop"] = StringVal(exportAudioBackdrop(settings))
        map["playback.allowOnlineAudioLookup"] = BoolVal(settings.searchAudioCoversOnline)
        map["playback.controlsAutoHideSec"] = IntVal(
            settings.playerPanelAutoHideSeconds.coerceIn(
                SharedSettingsKeyRegistry.CONTROLS_HIDE_MIN_SEC,
                SharedSettingsKeyRegistry.CONTROLS_HIDE_MAX_SEC
            )
        )
        map["vr.stereoMode"] = StringVal(exportStereoMode(settings))
        map["vr.stereoProjection"] = StringVal(exportStereoProjection(settings.stereoDefaultProjection))
        map["vr.singleEyePhoto"] = BoolVal(settings.panelStereoSingleEye)
        map["vr.showFpsOverlay"] = BoolVal(settings.vrShowFps)
        map["capture.videoFrameFormat"] = StringVal(
            if (settings.videoSnapshotFormat.equals(FORMAT_PNG, ignoreCase = true)) TOKEN_PNG else TOKEN_JPG
        )
        map["storage.thumbnailSizeTier"] = StringVal(
            settings.resourceGridCellSize.name.lowercase(Locale.ROOT)
        )
        map["storage.thumbnailCacheBudgetMb"] = IntVal(
            settings.cacheSizeMb.coerceIn(
                SharedSettingsKeyRegistry.CACHE_BUDGET_MIN_MB,
                SharedSettingsKeyRegistry.CACHE_BUDGET_MAX_MB
            )
        )
        map["programs.enableFeedback"] = BoolVal(settings.enableFeedback)
        map["programs.dimClockEnabled"] = BoolVal(settings.dimClockOverlayEnabled)
    }

    fun applySharedSettings(
        settingsMap: Map<String, SharedSettingValue>,
        currentSettings: AppSettings,
        currentLanguage: String,
        mode: SettingsRestoreMode
    ): SharedSettingsApplyResult {
        val isReplace = mode == SettingsRestoreMode.REPLACE
        val baseSettings = if (isReplace) resetScopeToDefaults(currentSettings) else currentSettings
        val state = ApplyState(
            settings = baseSettings,
            language = if (isReplace) DEFAULT_LANGUAGE else null,
            isReplace = isReplace
        )

        applyUiGroup(settingsMap, state)
        applyBrowseGroup(settingsMap, state)
        applySortingGroup(settingsMap, state)
        applyViewerAndSlideshowGroup(settingsMap, state)
        applyPlaybackGroup(settingsMap, state)
        applyVrCaptureStorageProgramsGroup(settingsMap, state, currentLanguage)

        return SharedSettingsApplyResult(
            settings = state.settings,
            language = state.language,
            appliedCount = state.appliedCount,
            unknownEnumKeys = state.unknownEnumKeys.distinct(),
            degradedOrClampedKeys = state.degradedOrClampedKeys.distinct()
        )
    }

    private fun resetScopeToDefaults(current: AppSettings): AppSettings =
        AppSettings.DEFAULTS.copy(
            lastUsedResourceId = current.lastUsedResourceId,
            lastSelectedLocalFolder = current.lastSelectedLocalFolder,
            screenRecordingDisclosureAccepted = current.screenRecordingDisclosureAccepted,
            screenCaptureDisclosureAccepted = current.screenCaptureDisclosureAccepted,
            cameraLensSettings = current.cameraLensSettings,
            broadcast = AppSettings.DEFAULTS.broadcast.copy(
                cameraLensId = current.broadcast.cameraLensId,
                sourceDeviceId = current.broadcast.sourceDeviceId
            ),
            launcher = AppSettings.DEFAULTS.launcher.copy(
                stepsResetCount = current.launcher.stepsResetCount,
                stepsResetTimestamp = current.launcher.stepsResetTimestamp
            )
        )

    private fun applyUiGroup(map: Map<String, SharedSettingValue>, state: ApplyState) {
        (map["ui.language"] as? StringVal)?.let { value ->
            val normalized = normalizeSharedLanguage(value.value)
            if (normalized != null) {
                state.language = normalized
                state.appliedCount++
            } else {
                state.unknownEnumKeys.add("ui.language")
                if (state.isReplace) state.language = DEFAULT_LANGUAGE
            }
        }
        (map["ui.theme"] as? StringVal)?.let { value ->
            val mapped = when (value.value) {
                TOKEN_SYSTEM -> COLOR_THEME_SYSTEM
                TOKEN_LIGHT -> COLOR_THEME_LIGHT
                TOKEN_DARK -> COLOR_THEME_DARK
                else -> null
            }
            if (mapped != null) {
                state.settings = state.settings.copy(colorTheme = mapped)
                state.appliedCount++
            } else {
                state.unknownEnumKeys.add("ui.theme")
                if (state.isReplace) state.settings = state.settings.copy(colorTheme = COLOR_THEME_SYSTEM)
            }
        }
        (map["ui.reduceMotion"] as? BoolVal)?.let {
            state.settings = state.settings.copy(disableAnimations = it.value)
            state.appliedCount++
        }
        (map["ui.keepScreenOnPlayback"] as? BoolVal)?.let {
            state.settings = state.settings.copy(keepScreenOnPlayer = it.value)
            state.appliedCount++
        }
    }

    private fun applyBrowseGroup(map: Map<String, SharedSettingValue>, state: ApplyState) {
        (map["browse.viewMode"] as? StringVal)?.let { value ->
            when (value.value) {
                TOKEN_GRID -> {
                    state.settings = state.settings.copy(defaultGridMode = true)
                    state.appliedCount++
                }
                TOKEN_LIST -> {
                    state.settings = state.settings.copy(defaultGridMode = false)
                    state.appliedCount++
                }
                else -> {
                    state.unknownEnumKeys.add("browse.viewMode")
                    if (state.isReplace) state.settings = state.settings.copy(defaultGridMode = true)
                }
            }
        }
        applySortKeys(map, state)
        (map["browse.mediaKinds"] as? StringListVal)?.let { applyMediaKinds(it.value, state) }
        (map["browse.showHiddenFiles"] as? BoolVal)?.let {
            state.settings = state.settings.copy(showHiddenFiles = it.value)
            state.appliedCount++
        }
        (map["browse.includeSubfolders"] as? BoolVal)?.let {
            state.settings = state.settings.copy(showSubfoldersAsItems = it.value)
            state.appliedCount++
        }
        applySwipeAction(map["browse.swipeLeftAction"] as? StringVal, isLeft = true, state = state)
        applySwipeAction(map["browse.swipeRightAction"] as? StringVal, isLeft = false, state = state)
    }

    private fun applySortKeys(map: Map<String, SharedSettingValue>, state: ApplyState) {
        val keyVal = map["browse.sortKey"] as? StringVal
        val descVal = map["browse.sortDescending"] as? BoolVal
        if (keyVal == null && descVal == null) return

        val resolvedKey = if (keyVal != null) {
            when (keyVal.value) {
                TOKEN_NAME, TOKEN_DATE, TOKEN_SIZE, TOKEN_TYPE -> {
                    state.appliedCount++
                    keyVal.value
                }
                else -> {
                    state.unknownEnumKeys.add("browse.sortKey")
                    if (state.isReplace) TOKEN_NAME else exportSortKey(state.settings.defaultSortMode)
                }
            }
        } else {
            exportSortKey(state.settings.defaultSortMode)
        }

        val resolvedDesc = if (descVal != null) {
            state.appliedCount++
            descVal.value
        } else {
            state.settings.defaultSortMode.name.endsWith("_DESC")
        }

        state.settings = state.settings.copy(defaultSortMode = toSortMode(resolvedKey, resolvedDesc))
    }

    private fun applyMediaKinds(tokens: List<String>, state: ApplyState) {
        val valid = tokens.filter { it in SharedSettingsKeyRegistry.MEDIA_KINDS }.toSet()
        val hasUnknown = tokens.any { it !in SharedSettingsKeyRegistry.MEDIA_KINDS }
        if (tokens.isNotEmpty() && valid.isEmpty()) {
            state.unknownEnumKeys.add("browse.mediaKinds")
            if (state.isReplace) {
                state.settings = applyMediaFlags(state.settings, setOf("image", "video", "audio"))
            }
            return
        }
        if (hasUnknown) {
            state.degradedOrClampedKeys.add("browse.mediaKinds")
        }
        state.settings = applyMediaFlags(state.settings, valid)
        state.appliedCount++
    }

    private fun applyMediaFlags(settings: AppSettings, kinds: Set<String>): AppSettings {
        val docs = "document" in kinds
        return settings.copy(
            supportImages = "image" in kinds,
            supportVideos = "video" in kinds,
            supportAudio = "audio" in kinds,
            supportGifs = "gif" in kinds,
            supportText = docs,
            supportPdf = docs,
            supportEpub = docs,
            supportOfficeDocuments = docs,
            allFiles = "other" in kinds
        )
    }

    private fun applySwipeAction(value: StringVal?, isLeft: Boolean, state: ApplyState) {
        if (value == null) return
        val key = if (isLeft) "browse.swipeLeftAction" else "browse.swipeRightAction"
        val mapped = when (value.value) {
            TOKEN_DELETE -> BrowseSwipeAction.DELETE
            TOKEN_SEND -> BrowseSwipeAction.SEND_TO
            TOKEN_INFO -> BrowseSwipeAction.INFO
            TOKEN_OFF -> BrowseSwipeAction.NONE
            else -> null
        }
        if (mapped != null) {
            state.settings = if (isLeft) {
                state.settings.copy(browseSwipeLeftAction = mapped)
            } else {
                state.settings.copy(browseSwipeRightAction = mapped)
            }
            state.appliedCount++
        } else {
            state.unknownEnumKeys.add(key)
            if (state.isReplace) {
                val fallback = if (isLeft) BrowseSwipeAction.DELETE else BrowseSwipeAction.SEND_TO
                state.settings = if (isLeft) {
                    state.settings.copy(browseSwipeLeftAction = fallback)
                } else {
                    state.settings.copy(browseSwipeRightAction = fallback)
                }
            }
        }
    }

    private fun applySortingGroup(map: Map<String, SharedSettingValue>, state: ApplyState) {
        (map["sorting.advanceAfterCopy"] as? BoolVal)?.let {
            state.settings = state.settings.copy(goToNextAfterCopy = it.value)
            state.appliedCount++
        }
        applyConflictPolicy(map["sorting.copyConflict"] as? StringVal, isCopy = true, state = state)
        applyConflictPolicy(map["sorting.moveConflict"] as? StringVal, isCopy = false, state = state)
        (map["sorting.useTrash"] as? BoolVal)?.let {
            state.settings = state.settings.copy(useTrash = it.value)
            state.appliedCount++
        }
        (map["sorting.confirmDelete"] as? StringVal)?.let { value ->
            when (value.value) {
                TOKEN_ALWAYS -> {
                    state.settings = state.settings.copy(confirmDelete = true)
                    state.appliedCount++
                }
                TOKEN_NEVER -> {
                    state.settings = state.settings.copy(confirmDelete = false)
                    state.appliedCount++
                }
                TOKEN_PERMANENT_ONLY -> {
                    state.settings = state.settings.copy(confirmDelete = true)
                    state.degradedOrClampedKeys.add("sorting.confirmDelete")
                    state.appliedCount++
                }
                else -> {
                    state.unknownEnumKeys.add("sorting.confirmDelete")
                    if (state.isReplace) state.settings = state.settings.copy(confirmDelete = true)
                }
            }
        }
    }

    private fun applyConflictPolicy(value: StringVal?, isCopy: Boolean, state: ApplyState) {
        if (value == null) return
        val key = if (isCopy) "sorting.copyConflict" else "sorting.moveConflict"
        val overwrite = when (value.value) {
            TOKEN_OVERWRITE -> true
            TOKEN_SKIP -> false
            TOKEN_ASK, TOKEN_RENAME -> {
                state.degradedOrClampedKeys.add(key)
                false
            }
            else -> null
        }
        if (overwrite != null) {
            state.settings = if (isCopy) {
                state.settings.copy(overwriteOnCopy = overwrite)
            } else {
                state.settings.copy(overwriteOnMove = overwrite)
            }
            state.appliedCount++
        } else {
            state.unknownEnumKeys.add(key)
            if (state.isReplace) {
                state.settings = if (isCopy) {
                    state.settings.copy(overwriteOnCopy = false)
                } else {
                    state.settings.copy(overwriteOnMove = false)
                }
            }
        }
    }

    private fun applyViewerAndSlideshowGroup(map: Map<String, SharedSettingValue>, state: ApplyState) {
        (map["viewer.letterboxExtension"] as? BoolVal)?.let {
            state.settings = state.settings.copy(dynamicBackgroundExtension = it.value)
            state.appliedCount++
        }
        (map["viewer.letterboxHalo"] as? BoolVal)?.let {
            state.settings = state.settings.copy(letterboxHalo = state.settings.letterboxHalo.copy(enabled = it.value))
            state.appliedCount++
        }
        (map["viewer.letterboxHaloAnimated"] as? BoolVal)?.let {
            state.settings = state.settings.copy(letterboxHalo = state.settings.letterboxHalo.copy(growth = it.value))
            state.appliedCount++
        }
        (map["viewer.letterboxHaloSpeed"] as? StringVal)?.let { value ->
            when (value.value) {
                LetterboxFillMath.SPEED_SLOW, LetterboxFillMath.SPEED_MEDIUM, LetterboxFillMath.SPEED_FAST -> {
                    state.settings = state.settings.copy(
                        letterboxHalo = state.settings.letterboxHalo.copy(speed = value.value)
                    )
                    state.appliedCount++
                }
                else -> {
                    state.unknownEnumKeys.add("viewer.letterboxHaloSpeed")
                    if (state.isReplace) {
                        state.settings = state.settings.copy(
                            letterboxHalo = state.settings.letterboxHalo.copy(speed = LetterboxFillMath.SPEED_MEDIUM)
                        )
                    }
                }
            }
        }
        (map["viewer.touchZonesEnabled"] as? BoolVal)?.let {
            state.settings = state.settings.copy(nineZoneGridEnabled = it.value)
            state.appliedCount++
        }
        (map["viewer.resumeLastPlayback"] as? BoolVal)?.let {
            state.settings = state.settings.copy(resumeOnNextLaunch = it.value)
            state.appliedCount++
        }
        (map["slideshow.intervalSec"] as? IntVal)?.let { value ->
            val clamped = value.value.coerceIn(
                SharedSettingsKeyRegistry.SLIDESHOW_MIN_SEC,
                SharedSettingsKeyRegistry.SLIDESHOW_MAX_SEC
            )
            if (clamped != value.value) state.degradedOrClampedKeys.add("slideshow.intervalSec")
            state.settings = state.settings.copy(slideshowInterval = clamped)
            state.appliedCount++
        }
        (map["slideshow.backgroundMusicEnabled"] as? BoolVal)?.let {
            state.settings = state.settings.copy(enableSlideshowBackgroundMusic = it.value)
            state.appliedCount++
        }
    }

    private fun applyPlaybackGroup(map: Map<String, SharedSettingValue>, state: ApplyState) {
        applyStreamLanguage(
            value = map["playback.preferredAudioLanguage"] as? StringVal,
            key = "playback.preferredAudioLanguage",
            state = state
        ) { lang -> state.settings = state.settings.copy(streamsDefaultAudioLanguage = lang) }
        applyStreamLanguage(
            value = map["playback.preferredSubtitleLanguage"] as? StringVal,
            key = "playback.preferredSubtitleLanguage",
            state = state
        ) { lang -> state.settings = state.settings.copy(streamsDefaultSubtitleLanguage = lang) }

        (map["playback.audioBackdrop"] as? StringVal)?.let { value ->
            when (value.value) {
                TOKEN_WAVE_PARTICLES -> {
                    state.settings = state.settings.copy(
                        audioEmptyStateMode = BACKDROP_CANVAS_WAVES,
                        enablePhotosDuringAudio = false
                    )
                    state.appliedCount++
                }
                TOKEN_EQUALIZER_BARS -> {
                    state.settings = state.settings.copy(
                        audioEmptyStateMode = BACKDROP_CANVAS_BARS,
                        enablePhotosDuringAudio = false
                    )
                    state.appliedCount++
                }
                TOKEN_VIDEO_BACKDROP -> {
                    state.settings = state.settings.copy(
                        audioEmptyStateMode = BACKDROP_VISUALIZATION,
                        enablePhotosDuringAudio = false
                    )
                    state.appliedCount++
                }
                TOKEN_PHOTOS -> {
                    state.settings = state.settings.copy(enablePhotosDuringAudio = true)
                    state.appliedCount++
                }
                TOKEN_NONE -> {
                    state.settings = state.settings.copy(
                        audioEmptyStateMode = BACKDROP_NONE,
                        enablePhotosDuringAudio = false
                    )
                    state.appliedCount++
                }
                else -> {
                    state.unknownEnumKeys.add("playback.audioBackdrop")
                    if (state.isReplace) {
                        state.settings = state.settings.copy(
                            audioEmptyStateMode = BACKDROP_CANVAS_WAVES,
                            enablePhotosDuringAudio = false
                        )
                    }
                }
            }
        }
        (map["playback.allowOnlineAudioLookup"] as? BoolVal)?.let {
            state.settings = state.settings.copy(searchAudioCoversOnline = it.value)
            state.appliedCount++
        }
        (map["playback.controlsAutoHideSec"] as? IntVal)?.let { value ->
            val clamped = value.value.coerceIn(
                SharedSettingsKeyRegistry.CONTROLS_HIDE_MIN_SEC,
                SharedSettingsKeyRegistry.CONTROLS_HIDE_MAX_SEC
            )
            if (clamped != value.value) state.degradedOrClampedKeys.add("playback.controlsAutoHideSec")
            state.settings = state.settings.copy(playerPanelAutoHideSeconds = clamped)
            state.appliedCount++
        }
    }

    private fun applyStreamLanguage(
        value: StringVal?,
        key: String,
        state: ApplyState,
        assign: (StreamTrackLanguage) -> Unit
    ) {
        if (value == null) return
        val raw = value.value.trim()
        if (raw.length > SharedSettingsKeyRegistry.MAX_BCP47_LEN) {
            state.unknownEnumKeys.add(key)
            if (state.isReplace) assign(StreamTrackLanguage.DEFAULT)
            return
        }
        val lower = raw.lowercase(Locale.ROOT)
        val mapped = when {
            lower.isEmpty() -> StreamTrackLanguage.DEFAULT
            lower == "en" || lower.startsWith("en-") -> StreamTrackLanguage.ENGLISH
            lower == "ru" || lower.startsWith("ru-") -> StreamTrackLanguage.RUSSIAN
            lower == "uk" || lower.startsWith("uk-") -> StreamTrackLanguage.UKRAINIAN
            else -> null
        }
        if (mapped != null) {
            assign(mapped)
            state.appliedCount++
        } else {
            state.unknownEnumKeys.add(key)
            if (state.isReplace) assign(StreamTrackLanguage.DEFAULT)
        }
    }

    @Suppress("CyclomaticComplexMethod")
    private fun applyVrCaptureStorageProgramsGroup(
        map: Map<String, SharedSettingValue>,
        state: ApplyState,
        currentLanguage: String
    ) {
        (map["vr.stereoMode"] as? StringVal)?.let { applyVrStereoMode(it.value, state) }
        (map["vr.stereoProjection"] as? StringVal)?.let { applyVrStereoProjection(it.value, state) }
        (map["vr.singleEyePhoto"] as? BoolVal)?.let {
            state.settings = state.settings.copy(panelStereoSingleEye = it.value)
            state.appliedCount++
        }
        (map["vr.showFpsOverlay"] as? BoolVal)?.let {
            state.settings = state.settings.copy(vrShowFps = it.value)
            state.appliedCount++
        }
        (map["capture.videoFrameFormat"] as? StringVal)?.let { value ->
            when (value.value) {
                TOKEN_JPG -> {
                    state.settings = state.settings.copy(videoSnapshotFormat = FORMAT_JPG)
                    state.appliedCount++
                }
                TOKEN_PNG -> {
                    state.settings = state.settings.copy(videoSnapshotFormat = FORMAT_PNG)
                    state.appliedCount++
                }
                else -> {
                    state.unknownEnumKeys.add("capture.videoFrameFormat")
                    if (state.isReplace) state.settings = state.settings.copy(videoSnapshotFormat = FORMAT_JPG)
                }
            }
        }
        (map["storage.thumbnailSizeTier"] as? StringVal)?.let { applyThumbnailTier(it.value, state) }
        (map["storage.thumbnailCacheBudgetMb"] as? IntVal)?.let { value ->
            val clamped = value.value.coerceIn(
                SharedSettingsKeyRegistry.CACHE_BUDGET_MIN_MB,
                SharedSettingsKeyRegistry.CACHE_BUDGET_MAX_MB
            )
            if (clamped != value.value) state.degradedOrClampedKeys.add("storage.thumbnailCacheBudgetMb")
            state.settings = state.settings.copy(
                cacheSizeMb = clamped,
                isCacheSizeUserModified = clamped != AppSettings.DEFAULTS.cacheSizeMb
            )
            state.appliedCount++
        }
        (map["programs.enableFeedback"] as? BoolVal)?.let { value ->
            state.settings = state.settings.withPrograms { copy(enableFeedback = value.value) }
            state.appliedCount++
        }
        (map["programs.dimClockEnabled"] as? BoolVal)?.let { value ->
            state.settings = state.settings.copy(dimClockOverlayEnabled = value.value)
            state.appliedCount++
        }
        if (state.language == currentLanguage) {
            state.language = null
        }
    }

    private fun applyVrStereoMode(token: String, state: ApplyState) {
        when (token) {
            TOKEN_AUTO -> {
                state.settings = state.settings.copy(
                    stereoAutoDetectEnabled = true,
                    stereoDefaultLayout = StereoMode.MONO
                )
                state.appliedCount++
            }
            TOKEN_MONO -> {
                state.settings = state.settings.copy(
                    stereoAutoDetectEnabled = false,
                    stereoDefaultLayout = StereoMode.MONO
                )
                state.appliedCount++
            }
            TOKEN_SBS -> {
                state.settings = state.settings.copy(
                    stereoAutoDetectEnabled = false,
                    stereoDefaultLayout = StereoMode.SBS_FULL
                )
                state.appliedCount++
            }
            TOKEN_OU -> {
                state.settings = state.settings.copy(
                    stereoAutoDetectEnabled = false,
                    stereoDefaultLayout = StereoMode.OU
                )
                state.appliedCount++
            }
            TOKEN_ANAGLYPH_SBS, TOKEN_ANAGLYPH_OU -> {
                state.degradedOrClampedKeys.add("vr.stereoMode")
                if (state.isReplace) {
                    state.settings = state.settings.copy(
                        stereoAutoDetectEnabled = true,
                        stereoDefaultLayout = StereoMode.MONO
                    )
                }
            }
            else -> {
                state.unknownEnumKeys.add("vr.stereoMode")
                if (state.isReplace) {
                    state.settings = state.settings.copy(
                        stereoAutoDetectEnabled = true,
                        stereoDefaultLayout = StereoMode.MONO
                    )
                }
            }
        }
    }

    private fun applyVrStereoProjection(token: String, state: ApplyState) {
        val mapped = when (token) {
            TOKEN_AUTO -> StereoMode.AUTO
            TOKEN_FLAT -> StereoMode.MONO
            TOKEN_VR180 -> StereoMode.EQUIRECT_180_MONO
            TOKEN_360 -> StereoMode.EQUIRECT_360_MONO
            else -> null
        }
        if (mapped != null) {
            state.settings = state.settings.copy(stereoDefaultProjection = mapped)
            state.appliedCount++
        } else {
            state.unknownEnumKeys.add("vr.stereoProjection")
            if (state.isReplace) state.settings = state.settings.copy(stereoDefaultProjection = StereoMode.AUTO)
        }
    }

    private fun applyThumbnailTier(token: String, state: ApplyState) {
        when (token) {
            TOKEN_SMALL -> {
                state.settings = state.settings.copy(resourceGridCellSize = ResourceGridCellSize.SMALL)
                state.appliedCount++
            }
            TOKEN_MEDIUM -> {
                state.settings = state.settings.copy(resourceGridCellSize = ResourceGridCellSize.MEDIUM)
                state.appliedCount++
            }
            TOKEN_LARGE -> {
                state.settings = state.settings.copy(resourceGridCellSize = ResourceGridCellSize.LARGE)
                state.appliedCount++
            }
            TOKEN_XLARGE -> {
                state.settings = state.settings.copy(resourceGridCellSize = ResourceGridCellSize.LARGE)
                state.degradedOrClampedKeys.add("storage.thumbnailSizeTier")
                state.appliedCount++
            }
            else -> {
                state.unknownEnumKeys.add("storage.thumbnailSizeTier")
                if (state.isReplace) {
                    state.settings = state.settings.copy(resourceGridCellSize = ResourceGridCellSize.MEDIUM)
                }
            }
        }
    }

    private fun exportLanguage(language: String): String =
        normalizeSharedLanguage(language) ?: DEFAULT_LANGUAGE

    private fun normalizeSharedLanguage(language: String): String? {
        val trimmed = language.trim().lowercase(Locale.ROOT)
        if (trimmed.isEmpty()) return null
        val primary = trimmed.substringBefore('-')
        return primary.takeIf { it in SharedSettingsKeyRegistry.SUPPORTED_LANGUAGES }
    }

    private fun exportTheme(colorTheme: String): String =
        when (ColorThemePrefs.normalizeValue(colorTheme)) {
            COLOR_THEME_LIGHT, "LIGHT_GREEN", "LIGHT_BLUE", "LIGHT_RED" -> TOKEN_LIGHT
            COLOR_THEME_DARK, "DARK_GREEN", "DARK_BLUE", "DARK_RED" -> TOKEN_DARK
            else -> TOKEN_SYSTEM
        }

    private fun exportSortKey(mode: SortMode): String = when {
        mode.name.startsWith("DATE") -> TOKEN_DATE
        mode.name.startsWith("SIZE") -> TOKEN_SIZE
        mode.name.startsWith("TYPE") -> TOKEN_TYPE
        else -> TOKEN_NAME
    }

    private fun toSortMode(key: String, desc: Boolean): SortMode = when (key) {
        TOKEN_DATE -> if (desc) SortMode.DATE_DESC else SortMode.DATE_ASC
        TOKEN_SIZE -> if (desc) SortMode.SIZE_DESC else SortMode.SIZE_ASC
        TOKEN_TYPE -> if (desc) SortMode.TYPE_DESC else SortMode.TYPE_ASC
        else -> if (desc) SortMode.NAME_DESC else SortMode.NAME_ASC
    }

    private fun exportMediaKinds(settings: AppSettings): List<String> {
        val kinds = mutableListOf<String>()
        if (settings.supportImages) kinds.add("image")
        if (settings.supportVideos) kinds.add("video")
        if (settings.supportAudio) kinds.add("audio")
        if (hasDocumentSupport(settings)) {
            kinds.add("document")
        }
        if (settings.supportGifs) kinds.add("gif")
        if (settings.allFiles) kinds.add("other")
        return kinds
    }

    private fun hasDocumentSupport(settings: AppSettings): Boolean =
        settings.supportText || settings.supportPdf || settings.supportEpub || settings.supportOfficeDocuments

    private fun exportSwipeAction(action: BrowseSwipeAction): String = when (action) {
        BrowseSwipeAction.DELETE -> TOKEN_DELETE
        BrowseSwipeAction.SEND_TO -> TOKEN_SEND
        BrowseSwipeAction.INFO -> TOKEN_INFO
        else -> TOKEN_OFF
    }

    private fun exportAudioBackdrop(settings: AppSettings): String {
        if (settings.enablePhotosDuringAudio) return TOKEN_PHOTOS
        return when (settings.audioEmptyStateMode.uppercase(Locale.ROOT)) {
            BACKDROP_CANVAS_BARS -> TOKEN_EQUALIZER_BARS
            BACKDROP_VISUALIZATION -> TOKEN_VIDEO_BACKDROP
            BACKDROP_NONE -> TOKEN_NONE
            BACKDROP_CANVAS_WAVES, BACKDROP_AVD_PULSE -> TOKEN_WAVE_PARTICLES
            else -> TOKEN_WAVE_PARTICLES
        }
    }

    private fun exportStereoMode(settings: AppSettings): String {
        if (settings.stereoAutoDetectEnabled) return TOKEN_AUTO
        return when (settings.stereoDefaultLayout) {
            StereoMode.SBS_FULL, StereoMode.SBS_HALF -> TOKEN_SBS
            StereoMode.OU -> TOKEN_OU
            StereoMode.MONO -> TOKEN_MONO
            else -> TOKEN_AUTO
        }
    }

    private fun exportStereoProjection(mode: StereoMode): String = when (mode) {
        StereoMode.AUTO -> TOKEN_AUTO
        StereoMode.MONO -> TOKEN_FLAT
        StereoMode.EQUIRECT_180_MONO,
        StereoMode.EQUIRECT_180_SBS,
        StereoMode.VR180_FISHEYE_SBS,
        StereoMode.CYLINDER_180 -> TOKEN_VR180
        StereoMode.EQUIRECT_360_MONO,
        StereoMode.EQUIRECT_360_SBS,
        StereoMode.EQUIRECT_360_OU -> TOKEN_360
        else -> TOKEN_AUTO
    }
}
