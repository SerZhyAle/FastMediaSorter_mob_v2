package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.data.repository.settings.BackupSettingsKeys

/**
 * Normative 41-key shared registry and wire bounds for `sza-settings-backup` 1.0
 * (contract SETTINGS-BACKUP 0.2, SHARED-KEY-REGISTRY.md).
 */
object SharedSettingsKeyRegistry {

    const val FORMAT_ID = "sza-settings-backup"
    const val WIRE_MAJOR = 1
    const val WIRE_MINOR = 0
    const val PRODUCER_FMS_A = "fms-a"

    const val MAX_BACKUP_BYTES = 1_048_576
    const val MAX_BACKUP_DEPTH = 8

    const val SLIDESHOW_MIN_SEC = 1
    const val SLIDESHOW_MAX_SEC = 3600
    const val CONTROLS_HIDE_MIN_SEC = 1
    const val CONTROLS_HIDE_MAX_SEC = 15
    const val CACHE_BUDGET_MIN_MB = 0
    const val CACHE_BUDGET_MAX_MB = 16_384
    const val MAX_BCP47_LEN = 12

    val EXCLUDED_CATEGORIES: List<String> = listOf(
        "credentials",
        "passwords",
        "pins",
        "tokens",
        "privateKeys",
        "deviceKeys",
        "serverConnections",
        "secretUrls",
        "localPaths",
        "folderHandles",
        "history",
        "trash",
        "installState"
    )

    val SUPPORTED_LANGUAGES: Set<String> = setOf(
        "en", "ru", "uk", "de", "fr", "es", "it", "pt", "pl", "tr", "ja", "ko", "zh"
    )

    val MEDIA_KINDS: Set<String> = setOf("image", "video", "audio", "document", "gif", "other")

    enum class KeyType {
        BOOLEAN,
        INTEGER,
        STRING,
        STRING_ARRAY
    }

    data class KeySpec(
        val key: String,
        val type: KeyType,
        val supportedByFmsA: Boolean
    )

    private val KEY_SPECS: List<KeySpec> = listOf(
        KeySpec("ui.language", KeyType.STRING, supportedByFmsA = true),
        KeySpec("ui.theme", KeyType.STRING, supportedByFmsA = true),
        KeySpec("ui.reduceMotion", KeyType.BOOLEAN, supportedByFmsA = true),
        KeySpec("ui.keepScreenOnPlayback", KeyType.BOOLEAN, supportedByFmsA = true),
        KeySpec("browse.viewMode", KeyType.STRING, supportedByFmsA = true),
        KeySpec("browse.sortKey", KeyType.STRING, supportedByFmsA = true),
        KeySpec("browse.sortDescending", KeyType.BOOLEAN, supportedByFmsA = true),
        KeySpec("browse.mediaKinds", KeyType.STRING_ARRAY, supportedByFmsA = true),
        KeySpec("browse.showHiddenFiles", KeyType.BOOLEAN, supportedByFmsA = true),
        KeySpec("browse.includeSubfolders", KeyType.BOOLEAN, supportedByFmsA = true),
        KeySpec("browse.swipeLeftAction", KeyType.STRING, supportedByFmsA = true),
        KeySpec("browse.swipeRightAction", KeyType.STRING, supportedByFmsA = true),
        KeySpec("sorting.advanceAfterCopy", KeyType.BOOLEAN, supportedByFmsA = true),
        KeySpec("sorting.copyConflict", KeyType.STRING, supportedByFmsA = true),
        KeySpec("sorting.moveConflict", KeyType.STRING, supportedByFmsA = true),
        KeySpec("sorting.useTrash", KeyType.BOOLEAN, supportedByFmsA = true),
        KeySpec("sorting.confirmDelete", KeyType.STRING, supportedByFmsA = true),
        KeySpec("viewer.letterboxExtension", KeyType.BOOLEAN, supportedByFmsA = true),
        KeySpec("viewer.letterboxHalo", KeyType.BOOLEAN, supportedByFmsA = true),
        KeySpec("viewer.letterboxHaloAnimated", KeyType.BOOLEAN, supportedByFmsA = true),
        KeySpec("viewer.letterboxHaloSpeed", KeyType.STRING, supportedByFmsA = true),
        KeySpec("viewer.touchZonesEnabled", KeyType.BOOLEAN, supportedByFmsA = true),
        KeySpec("viewer.resumeLastPlayback", KeyType.BOOLEAN, supportedByFmsA = true),
        KeySpec("slideshow.intervalSec", KeyType.INTEGER, supportedByFmsA = true),
        KeySpec("slideshow.backgroundMusicEnabled", KeyType.BOOLEAN, supportedByFmsA = true),
        KeySpec("playback.preferredAudioLanguage", KeyType.STRING, supportedByFmsA = true),
        KeySpec("playback.preferredSubtitleLanguage", KeyType.STRING, supportedByFmsA = true),
        KeySpec("playback.endAction", KeyType.STRING, supportedByFmsA = false),
        KeySpec("playback.audioBackdrop", KeyType.STRING, supportedByFmsA = true),
        KeySpec("playback.allowOnlineAudioLookup", KeyType.BOOLEAN, supportedByFmsA = true),
        KeySpec("playback.controlsAutoHideSec", KeyType.INTEGER, supportedByFmsA = true),
        KeySpec("vr.stereoMode", KeyType.STRING, supportedByFmsA = true),
        KeySpec("vr.stereoProjection", KeyType.STRING, supportedByFmsA = true),
        KeySpec("vr.singleEyePhoto", KeyType.BOOLEAN, supportedByFmsA = true),
        KeySpec("vr.showFpsOverlay", KeyType.BOOLEAN, supportedByFmsA = true),
        KeySpec("capture.videoFrameFormat", KeyType.STRING, supportedByFmsA = true),
        KeySpec("storage.thumbnailSizeTier", KeyType.STRING, supportedByFmsA = true),
        KeySpec("storage.thumbnailCacheBudgetMb", KeyType.INTEGER, supportedByFmsA = true),
        KeySpec("storage.decodeCacheBudgetMb", KeyType.INTEGER, supportedByFmsA = false),
        KeySpec("programs.enableFeedback", KeyType.BOOLEAN, supportedByFmsA = true),
        KeySpec("programs.dimClockEnabled", KeyType.BOOLEAN, supportedByFmsA = true)
    )

    val KEYS: Map<String, KeySpec> = LinkedHashMap<String, KeySpec>(KEY_SPECS.size).apply {
        KEY_SPECS.forEach { put(it.key, it) }
    }

    private val EXTENSION_LOCAL_AND_BOUND_KEYS: Set<String> = setOf(
        "launcher_wallpaper_image_path",
        "launcher_synced_resource_paths",
        "sftp_server_root_uris",
        "stopwatch_music_uri",
        "broadcast_port",
        "default_user",
        "launcher_weather_last_location",
        "broadcast_pending_rows",
        "drive_channel_received_packets",
        "embedded_game_state"
    )

    private val EXTENSION_EXCLUDED_PREFIXES: List<String> = listOf(
        "sftp_server_",
        "sftp_exchange_",
        "sftp_rendezvous_"
    )

    /**
     * Allowlist gate for `extensions.fms-a` (SETTINGS-BACKUP 0.2 section 4): requires the key to be in
     * [BackupSettingsKeys.isAllowed] and rejects local paths, resource ids, server bindings, and history.
     */
    fun isAllowedInFmsAExtension(key: String): Boolean =
        BackupSettingsKeys.isAllowed(key) &&
            key !in EXTENSION_LOCAL_AND_BOUND_KEYS &&
            !key.endsWith("_resource_id") &&
            EXTENSION_EXCLUDED_PREFIXES.none { key.startsWith(it) }
}
