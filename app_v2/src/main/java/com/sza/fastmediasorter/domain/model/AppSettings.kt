package com.sza.fastmediasorter.domain.model

import com.sza.fastmediasorter.domain.model.launcher.LauncherSettings
import com.sza.fastmediasorter.domain.model.programs.ProgramsSettings
import com.sza.fastmediasorter.domain.model.sos.SosMode
import kotlin.math.abs

/**
 * S3173: neutral default broadcast title. It must not name the carrier - one setting serves audio,
 * camera and camera+audio sessions, and the descriptor already carries `mode` for the receiver to
 * tell them apart. Resource-backed wherever a Context is available; this constant is the fallback
 * for the layers that have none.
 */
const val DEFAULT_BROADCAST_STREAM_TITLE = "Phone Stream"

/**
 * S3173: the pre-fix default, persisted verbatim into DataStore by every settings write. An
 * installation carrying it never chose it, so it is read as absent rather than broadcast.
 */
const val LEGACY_BROADCAST_STREAM_TITLE = "Phone Audio Stream"

/**
 * Application settings model
 * Based on V2 Specification: Settings Screen
 *
 * Device-profile presets (S0327): every preset-able field here has a row in
 * `app_v2/src/main/assets/device_profile_presets.csv`. When you ADD a field, add a matching CSV row
 * (run `scripts/check_device_profile_presets.ps1` to verify, or `-AddMissing` to scaffold an empty
 * row) and, if it should be applied, a `when` case in `DeviceProfilePresetApplier`. State/credential
 * fields (e.g. defaultUser, lastUsedResourceId) intentionally have empty CSV rows and are never
 * applied. See `dev/DEVICE_PROFILE_PRESET_MATRIX.md`.
 */
data class AppSettings(
    // UI State settings (Persisted view modes)
    val isResourceGridMode: Boolean = false, // Resource list view mode (List/Grid)
    // S4041: the wide-window table preference, kept apart from the grid flag so a narrow window, which
    // cannot show the table, leaves it in place for the next wide one.
    val isResourceTableMode: Boolean = false,
    // S1285: cell size step for the resource grid. Scales the configuration's span count; MEDIUM is
    // the identity, so an absent stored value leaves the grid exactly as it was.
    val resourceGridCellSize: ResourceGridCellSize = ResourceGridCellSize.MEDIUM,
    val resourceOpsInOverflowMenu: Boolean = true, // S0160: collapse resource action buttons into ⋮ overflow menu

    // S0328: app color theme override. AUTO = follow device night-mode (default, no behavior change),
    // LIGHT = force light, DARK = force dark. Applied at process start via AppCompatDelegate.
    val colorTheme: String = "AUTO",

    // General settings
    val language: String = "en",
    // S2209: disable visual transition and decorative animations across the main app.
    val disableAnimations: Boolean = false,
    // S2536: the stricter sibling of the switch above - when the app drops all continuous drawing and
    // stops holding the screen on its own. The default matches yesterday's behaviour on a charged
    // phone; it only starts acting below 20 percent.
    val powerSavingTrigger: PowerSavingTrigger = PowerSavingTrigger.DEFAULT,
    // S2716: the measurement system every unit-bearing surface reads. Metric by default, so an install
    // that never opens the setting keeps showing Celsius.
    val unitSystem: UnitSystem = UnitSystem.DEFAULT,
    val preventSleep: Boolean = true,
    // S0438: dependent player-scoped keep-screen-on. Effective only when preventSleep is off;
    // when preventSleep is on, this is logically treated as on and hidden in the settings UI.
    val keepScreenOnPlayer: Boolean = true,
    val showSmallControls: Boolean = false,
    // S1411 ADR-7: what the tool does once opened. The `enableStopwatch` switch in [programs] decides
    // whether it is reachable; these four decide how it behaves, and they live in the shared store so
    // an update keeps them.
    val stopwatchParticipantCount: Int = STOPWATCH_DEFAULT_PARTICIPANTS,
    val stopwatchMusicEnabled: Boolean = false,
    val stopwatchMusicUri: String = "",
    val stopwatchVolumeKeysControl: Boolean = true,
    val defaultUser: String = "",
    // S1254: rename-proof mask marker for the startup settings dump (see SensitiveSetting).
    @field:SensitiveSetting
    val defaultPassword: String = "",
    val networkParallelism: Int = 4, // Parallel threads for network operations (1, 2, 4, 8, 12, 24)
    val cacheSizeMb: Int = 2048, // Glide disk cache size in MB (512, 1024, 2048, 4096, 8192, 16384) - Default: 2GB after installation
    val isCacheSizeUserModified: Boolean = false, // Flag indicating if user manually changed cache size

    // Network sync settings
    val enableBackgroundSync: Boolean = false,
    val backgroundSyncIntervalHours: Int = 4, // hours (1-24)

    // S0391: per-source runtime availability toggles. Default true preserves current behavior on
    // upgrade; a disabled source is gated everywhere via RemoteSourceAvailabilityGate (compile-time
    // support AND user toggle), never deleting already-added resources.
    val smbEnabled: Boolean = true,
    val sftpEnabled: Boolean = true,
    val ftpEnabled: Boolean = true,
    val googleDriveEnabled: Boolean = true,
    val oneDriveEnabled: Boolean = true,
    val dropboxEnabled: Boolean = true,

    val allFiles: Boolean = false, // Show all file types (not just media). When ON: auto-enables all media types.
    val showHiddenFiles: Boolean = false, // Show hidden files and folders (those starting with a dot). Depends on allFiles being ON.
    val showSubfoldersAsItems: Boolean = false, // Show subfolders as separate browsable items instead of flat file list

    // Media Files settings
    val supportImages: Boolean = true,
    val imageSizeMin: Long = 1024L, // 1KB
    val imageSizeMax: Long = 10485760L, // 10MB
    val loadFullSizeImages: Boolean = true, // Load full resolution images (for zoom support)
    // Off by default on every device profile (owner call, 2026-07-29): cropping silently discards
    // picture edges, so the app never does it until the user asks for it.
    val cropImagesToFullscreen: Boolean = false,
    val supportGifs: Boolean = true,
    val supportVideos: Boolean = true,
    val videoSizeMin: Long = DEFAULT_VIDEO_SIZE_MIN,
    val videoSizeMax: Long = 107374182400L, // 100GB
    val supportAudio: Boolean = true,
    val audioSizeMin: Long = 0L, // 0MB
    val audioSizeMax: Long = 1073741824L, // 1GB
    val searchAudioCoversOnline: Boolean = false, // Search for audio covers online (iTunes API) when embedded cover not found
    val searchAudioCoversOnlyOnWifi: Boolean = true, // Search for covers only when connected to Wi-Fi
    val saveAudioMetadataLocally: Boolean = true, // Save downloaded covers and metadata to local cache
    val enablePhotosDuringAudio: Boolean = false, // Enable random photos from resource during audio playback
    val audioBackgroundPhotosResourceId: String? = null, // ID of resource containing photos for audio background
    // S2247: enabled by default - a stream started from the launcher keeps playing after the screen
    // turns off, via the foreground service. The setting is the off-switch, not the opt-in.
    val enablePersistentAudioPlayback: Boolean = true,
    val backgroundAudioExitBehavior: BackgroundAudioExitBehavior = BackgroundAudioExitBehavior.ASK, // What to do when leaving player while background audio is active
    val showNowPlayingPanel: Boolean = false, // Show mini now-playing bar when browsing non-audio/video files while background audio is active
    val audioEmptyStateMode: String = "CANVAS_WAVES", // Animation mode when no cover art: NONE, AVD_PULSE, CANVAS_BARS, CANVAS_WAVES, VISUALIZATION (GIF_LOOP=legacy alias)

    val supportText: Boolean = true, // Optional support for text files
    val supportPdf: Boolean = true, // Optional support for PDF files
    val supportEpub: Boolean = true, // Optional support for EPUB files
    val supportOfficeDocuments: Boolean = true, // Optional support for Office document files
    val showPdfThumbnails: Boolean = false, // "Large PDF Thumbnails" - increases size limit for network PDF thumbnails
    val textSizeMax: Long = 104857600L, // 100MB max for internal text viewer
    val showTextLineNumbers: Boolean = false, // Show line numbers for text files
    val textReaderTheme: String = "SYSTEM", // Reader theme: LIGHT, DARK, SEPIA (SYSTEM follows device dark-mode)
    val markdownRendered: Boolean = true, // Render Markdown (.md) or show raw text
    val syntaxHighlighting: Boolean = true, // Enable syntax highlighting for code files
    val pdfScrollMode: Boolean = false, // PDF vertical scroll mode (true) vs page mode (false)
    val pdfColorMode: String = "NORMAL", // PDF color mode: NORMAL, NIGHT, SEPIA
    val epubLineHeight: Float = 1.6f, // EPUB line height multiplier (1.0 - 3.0)
    val epubHorizontalMargin: Int = 16, // EPUB horizontal margin in px (0 - 48)

    // S0575: Streams feature master switch (internet stream sources). Default OFF; the per-device-profile preset raises it for streaming-oriented devices.
    val enableStreams: Boolean = false,
    // S0659: Streams default profile - seeds the list screen on first open / after a cleared session; remembered session state overrides these on later opens.
    val streamsDefaultSort: StreamDefaultSort = StreamDefaultSort.NAME,
    val streamsDefaultMediaFilter: StreamMediaTypeFilter = StreamMediaTypeFilter.ALL,
    val streamsCatalogRefreshPolicy: StreamsCatalogRefreshPolicy = StreamsCatalogRefreshPolicy.ON_OPEN,
    // S1144: global default track languages for streams; a per-channel preference overrides them (ADR-4).
    val streamsDefaultAudioLanguage: StreamTrackLanguage = StreamTrackLanguage.DEFAULT,
    val streamsDefaultSubtitleLanguage: StreamTrackLanguage = StreamTrackLanguage.DEFAULT,
    // S0756: show pinned stream channels as a horizontal panel on the main window (entry button + pinned
    // channels in pin order). Default OFF; effective only when [enableStreams] is on and the flavor ships Streams.
    val showStreamsPanelInMainWindow: Boolean = false,
    // S1148: opt-in resilient radio playback - bigger start-up cushion (5 s / 10 s after a stall) and
    // silent loader-level reconnects on network errors instead of a full player restart. Default OFF =
    // factory ExoPlayer behavior; mirrored to SharedPreferences for synchronous reads at player build.
    val streamsSmartBuffering: Boolean = false,
    // S1143: opt-in - an audio channel opens in the full-screen visualizer player instead of the inline
    // mini-control. Default OFF keeps the inline path as the only owner of the stream.
    val streamsVisualizeAsMusic: Boolean = false,
    // S4116: a cast from another device of the user plays without asking; off by default (DEVICE-EXCHANGE 7.8).
    val streamsCastPlayAtOnce: Boolean = false,
    // S4247, LIVE-BROADCAST item S: off asks "Play" when a waited-for broadcast starts.
    val streamsPendingPlayAtOnce: Boolean = false,

    // S2817: an absent preference preserves the broadcast session defaults used before settings existed.
    val enableBroadcasting: Boolean = false,
    // S3222: the session parameters themselves are a nested group - see [BroadcastSettings] for why the
    // constructor cannot hold them inline. The switch above stays flat: it is a program toggle beside
    // enableCalculator and enableStopwatch, not a parameter of the session.
    val broadcast: BroadcastSettings = BroadcastSettings(),

    // Translation settings (always available, works with Images/PDF/TXT)
    val enableTranslation: Boolean = false, // S0386: default OFF - translation engine delivered on demand
    val translationSourceLanguage: String = "auto", // Source language code (auto = auto-detect, en, ru, uk, etc.)
    // OCR-OVERLAY rule 2: recognition language is its own choice. Empty follows translationSourceLanguage,
    // so a store written before the split keeps its recognition language without a migration write.
    val ocrLanguage: String = "",
    val translationTargetLanguage: String = "ru", // Target language code (en, ru, uk, etc.)
    val translationLensStyle: Boolean = true, // Google Lens style - draw translated text blocks over original positions (for images and PDFs)
    // S0452: share-command visibility overrides. Empty = every target follows its registry default
    // rule. A target id in enabledShareTargets is explicitly ON; in disabledShareTargets explicitly
    // OFF. Two sets are needed to persist turning OFF a default-ON target (and vice versa).
    val enabledShareTargets: Set<String> = emptySet(),
    val disabledShareTargets: Set<String> = emptySet(),
    val enableOcr: Boolean = false, // S0386: default OFF - OCR engines delivered on demand
    val cameraOcrTranslationEnabled: Boolean = false, // Opt-in quick Photo-OCR-Translation flow
    val cameraOcrOnly: Boolean = false, // Under camera-ocr-translation: only perform OCR, no translation
    val ocrDefaultFontSize: String = "AUTO", // Default font size for OCR results (AUTO, MINIMUM, SMALL, MEDIUM, LARGE, HUGE)
    val ocrDefaultFontFamily: String = "DEFAULT", // Default font family for OCR results (DEFAULT, SERIF, MONOSPACE)
    val ocrEngineType: String = "TESSERACT",
    val paddleOcrModel: String = "CYRILLIC",

    // Playback and Sorting settings
    val defaultSortMode: SortMode = SortMode.NAME_ASC,
    val slideshowInterval: Int = 10, // seconds (default 10, range 1-3600)
    val enableSlideshowBackgroundMusic: Boolean = false, // Enable background music during image/GIF slideshows
    val slideshowMusicResourceId: Long? = null, // ID of resource containing music files for slideshow background
    val playToEndInSlideshow: Boolean = true,
    val allowRename: Boolean = true,
    val allowDelete: Boolean = true,
    val useTrash: Boolean = false, // Move deleted files to trash instead of permanent delete
    // S3382: reveals the two FileDO container operations in every file's operation menu. Default
    // OFF - encrypting a file behind a credential the owner then forgets is unrecoverable, and the
    // format carries no recovery. Opening a .fd-sec file does not depend on this flag.
    val enableFileDoOperations: Boolean = false,
    val confirmDelete: Boolean = true, // Confirm before deleting files (used by Safe Mode)
    val confirmMove: Boolean = false, // Confirm before moving files (used by Safe Mode)
    val defaultGridMode: Boolean = false,
    val hideGridActionButtons: Boolean = true, // Hide quick action buttons (copy/move/rename/delete) on grid thumbnails
    val fileOpsInOverflowMenu: Boolean = true, // Collapse file op buttons into a single ⋮ overflow menu per row
    val fileOpsOverflowMenuHintShown: Boolean = false, // True after the one-time "ops moved to menu" Toast was shown
    // S2533: action run by a horizontal swipe over a Browse file row. Read and written only through
    // BrowseSwipeDirection, which owns the direction-to-field mapping.
    val browseSwipeLeftAction: BrowseSwipeAction = BrowseSwipeAction.DELETE,
    val browseSwipeRightAction: BrowseSwipeAction = BrowseSwipeAction.SEND_TO,
    val hideSystemUiInFullscreen: Boolean = true, // Hide OS system UI (status bar, navigation bar) in fullscreen/slideshow mode
    val defaultIconSize: Int = 96, // dp (must be 32 + 8*N for slider validation)
    val defaultShowCommandPanel: Boolean = true, // Play media with command panel visible by default
    val playerPanelAutoHideSeconds: Int = 10, // seconds (default 10, range 1-600)
    // S0820: video files opened from Browse enter fullscreen immediately when this is on;
    // per-resource showCommandPanel override still wins.
    val openVideoInFullscreen: Boolean = true,
    val showDetailedErrors: Boolean = false,
    val showPlayerHintOnFirstRun: Boolean = true, // Show touch zones hint overlay on first PlayerActivity launch
    val alwaysShowTouchZonesOverlay: Boolean = false, // Always show semi-transparent touch zones overlay in fullscreen mode
    val nineZoneGridEnabled: Boolean = true, // When false, the fullscreen player uses the simpler 3-zone tap layout instead of the 9-zone grid (S0620)
    val showVideoThumbnails: Boolean = true, // Extract and show first frame for video thumbnails (may be slow for network files)
    val enablePlayerWarmup: Boolean = false, // Optional Browse-side player infrastructure warm-up (no media preload)
    val rendererMigrationEnabled: Boolean = false, // Migration boundary flag for the static image renderer pipeline

    // Safe Mode settings (Phase 2.1) - Master toggle for confirmations
    val enableSafeMode: Boolean = true, // When ON: show confirmDelete/confirmMove dialogs. When OFF: skip confirmations

    // Scheduled operations
    val enableScheduledOperations: Boolean = true,
    val scheduledOperationsPaused: Boolean = false, // S0353: durable Pause All state for scheduled operations

    // Destinations settings
    val enableCopying: Boolean = true,
    val goToNextAfterCopy: Boolean = true,
    val overwriteOnCopy: Boolean = false,
    val enableMoving: Boolean = true,
    val overwriteOnMove: Boolean = false,
    val enableUndo: Boolean = true,
    val maxRecipients: Int = 10, // Maximum number of destination buttons (1-10)
    val disableCameraCapture: Boolean = false, // Hide camera-capture button in Browse globally
    val skipCameraFilenameDialog: Boolean = false, // Skip rename dialog after capture; use timestamp name
    val cameraCaptureOpenForEditing: Boolean = false, // Open the captured photo in the drawing editor after saving
    val cameraCaptureCopyToClipboard: Boolean = false, // Also place a captured photo on the system clipboard (S0469)
    val cameraGeotagEnabled: Boolean = false, // S0766: opt-in GPS geotag of in-app camera photos (default off)
    val cameraGridEnabled: Boolean = false, // Opt-in persistent 3x3 framing grid in camera preview
    // S1658: remembered in-app camera frame shape - 0 = 4:3, 1 = 16:9 (default), 2 = full screen.
    // Decoded by CameraAspectSelection, which owns what each value asks the capture pipeline for.
    val cameraAspectRatio: Int = 1,
    // S1658: opaque per-lens capture memory (profile plus manual values), encoded by
    // CameraLensSettingsMemory. Not a user-editable setting - it has no settings row and gets none.
    val cameraLensSettings: String = "",
    // S0371: video recording to resource. disableVideoCapture mirrors disableCameraCapture's inverted
    // persistence (master toggle stored as a negative flag); videoCaptureOpenInPlayer is opt-in
    // (default OFF) - after a recording is saved it optionally opens in the player, never the editor.
    val disableVideoCapture: Boolean = false, // Hide video-capture command in Browse globally
    val videoCaptureOpenInPlayer: Boolean = false, // Open the recorded video in the player after saving
    // S0375: default destination for video recordings when the current resource is not a usable
    // target; null = fallback to the camera folder (DCIM/Camera).
    val videoRecordingDestinationResourceId: String? = null,
    val micRecordingEnabled: Boolean = false, // S0100: Show mic record button in Browse
    val micRecordingAskFilename: Boolean = true, // S0100: Show rename dialog before saving recording
    // S0367: default destination for microphone recordings; null = the public recordings folder.
    // Resolved by MicRecordingSaver.
    val micRecordingDestinationResourceId: String? = null,
    // S0367: default destination for camera photos; null = fallback to device camera folder (DCIM/Camera).
    // Resolved by CaptureDestinationPolicy.resolveCameraDestination.
    val cameraPhotosDestinationResourceId: String? = null,
    val gestureOverlayEnabled: Boolean = false,
    // S1470: zone/action/payload fields live in ScreenshotGestureSettings - AppSettings' synthetic
    // all-defaults constructor was one field short of the JVM's 255-argument-slot ceiling.
    val screenshotGesture: ScreenshotGestureSettings = ScreenshotGestureSettings(),
    val screenshotDestinationResourceId: String? = null,
    // S0468: also place each gesture screenshot on the system clipboard, ready to paste elsewhere.
    val copyScreenshotToClipboard: Boolean = false,
    val screenCaptureDisclosureAccepted: Boolean = false,
    // S0774: screen video recording scenario (programs block). Direct toggle (like micRecordingEnabled).
    val screenRecordingEnabled: Boolean = false,
    // S0774: default destination for screen recordings; null = the public Movies folder.
    // Resolved by CaptureDestinationPolicy.resolveScreenRecordingDestination.
    val screenRecordingDestinationResourceId: String? = null,
    // S0774: user accepted the continuous-recording disclosure (separate from the one-shot screenshot one).
    val screenRecordingDisclosureAccepted: Boolean = false,

    // Player UI settings
    val copyPanelCollapsed: Boolean = false,
    val movePanelCollapsed: Boolean = false,
    // S0781: main-window resource-type filter strip collapsed state (mirror of copy/movePanelCollapsed).
    val resourceTypeTabCollapsed: Boolean = false,
    // S0807: main-window programs panel collapsed into its labelled strip (mirror of resourceTypeTabCollapsed).
    val programsPanelCollapsed: Boolean = false,
    // S0808: main-window streams panel collapsed into its labelled strip (mirror of programsPanelCollapsed).
    val streamsPanelCollapsed: Boolean = false,
    val enablePictureInPicture: Boolean = true,

    // Last used resource for quick slideshow
    val lastUsedResourceId: Long = -1L,

    // File list caching
    val defaultRememberFileList: Boolean = false,

    // Dynamic Background Effect
    val dynamicBackgroundExtension: Boolean = false,
    // S3702: LETTERBOX-HALO over those bars, nested under the switch above
    val letterboxHalo: LetterboxHaloSettings = LetterboxHaloSettings(),

    // Phase 5: Use as primary media player (enables ACTION_VIEW aliases + MediaButtonReceiver)
    val isPrimaryMediaPlayer: Boolean = false,

    // Phase 6: Accept shared media files (enables ACTION_SEND aliases in Share sheet)
    // S0133: default ON - fresh installs register in OS share-sheet on first app launch (via bootstrap).
    val acceptSharedFiles: Boolean = true,

    // X.11: Background thumbnail pre-generation
    val enableThumbnailPreload: Boolean = false, // Background thumbnail pre-generation (opt-in, consumes network bandwidth)
    val thumbnailPreloadWifiOnly: Boolean = true, // Restrict preload to unmetered (Wi-Fi) connections

    // Last selected folder for folder picker persistence (FR-8).
    // Stores the content:// URI string from OpenDocumentTree.
    val lastSelectedLocalFolder: String? = null,

    // Compact elements mode (0.5x scale)
    val useCompactElements: Boolean = false,

    // Video frame snapshot destination (Save Frame command in player).
    // Stores the destination resource ID; null = Pictures/Frames (CaptureDestinationPolicy.resolveFrameDestination).
    val videoSnapshotResourceId: Long? = null,

    // Video frame snapshot file format: "JPG" (85% quality, default per CAPTURE-OUTPUT rule 1) or "PNG" (lossless).
    val videoSnapshotFormat: String = "JPG",

    // S0470: also place each extracted video frame on the system clipboard (default off - no upgrade behaviour change).
    val videoFrameCopyToClipboard: Boolean = false,

    // Link auto-download (S0003): when an incoming Share-sheet payload is a plain http(s) URL
    // and `linkAutoDownloadEnabled` is on, the receiver tries to fetch the referenced file
    // (direct media or HTML-embedded media candidate) into the resource referenced by
    // `linkAutoDownloadResourceId` (or Downloads when null/unavailable).
    // `linkAutoDownloadOpenInPlayer` controls whether the resulting file opens automatically.
    // S0981: default OFF - owner call after device-test surfaced that a background-triggered
    // player launch can fail to visually snap to foreground; opt-in avoids surprising the user
    // with a launch they did not just initiate. Pre-existing installs are force-reset once by
    // S0981OpenInPlayerDefaultOff (data/migration) since this default is fully persisted on save.
    val linkAutoDownloadEnabled: Boolean = true,
    val linkAutoDownloadResourceId: Long? = null,
    val linkAutoDownloadOpenInPlayer: Boolean = false,
    // S5241: the person's standing consent to fetch a link another app sends, with no confirmation.
    // A recorded departure from SYSTEM-SHARING rule 4, so it stays off until the person turns it on.
    val linkDownloadWithoutAsking: Boolean = false,
    // Suppress completion notifications and success toasts after a received-link download succeeds;
    // errors, sign-in prompts, and partial batch failures stay visible.
    val linkDownloadSuppressSuccessNotification: Boolean = false,

    // S0116 §5.1 pillar J: quality preference applied to streaming variant selection
    // and direct-file candidates with declared resolution.
    // `linkDownloadMaxResolution` allowed values: "480p", "720p", "1080p", "best".
    // `linkDownloadAudioOnly` requests audio-only rendition when the manifest exposes one.
    val linkDownloadMaxResolution: String = "1080p",
    val linkDownloadAudioOnly: Boolean = false,
    val linkDownloadLoginWallHeuristicEnabled: Boolean = true,

    // VR settings (spec §5.7/§8 - visible only when SUPPORT_VR_PLAYER == true).
    val vrRenderingMode: String = "CINEMA", // Cinema (flat screen in VR) / FULL_SBS / FULL_OU
    val vrAutoImmersive: Boolean = true, // Auto-enter immersive on stereo content; off → stay in Cinema/2D, manual entry only
    val vrPlayerEntryPromptDismissed: Boolean = false, // One-time player prompt for XR-capable devices with master toggle OFF
    // Global VR kill-switch: when true, bypasses all 3D/VR classification; all content plays as plain 2D
    val disable3dVr: Boolean = false,
    // S0264: panel-mode crop of SBS/OU stereo content to a single eye; default ON for every flavor.
    // Immersive VR rendering overrides this flag at runtime via VideoPlayerManager.vrImmersiveActive,
    // so a true default is safe on VR builds (no double crop while immersive).
    val panelStereoSingleEye: Boolean = true,
    val vrShowFps: Boolean = false, // Display diagnostic FPS counter in immersive HUD
    val playerShowFps: Boolean = false, // S0021: Display diagnostic FPS counter over the flat (non-immersive) player

    // S0326: Global 3D/VR default settings (Settings → Media → 3D/VR).
    // Detection-source flags below are flavor-independent (flat stereo exists on every flavor);
    // they configure StereoDetector and feed the global-default fallback slot in
    // PlayerStereoModeCoordinator. Per-file override and a positive detection always win over these.
    val stereoAutoDetectEnabled: Boolean = true, // Master switch for automatic 3D/VR format recognition
    val stereoTrustFilename: Boolean = true, // Trust filename markers (_SBS, _TB, 180, 360, ..)
    val stereoTrustMetadata: Boolean = true, // Trust embedded metadata (MP4 st3d/sv3d, Matroska StereoMode, GPano/PhotoSphere XMP)
    val stereoTrustAspectRatio: Boolean = false, // Aspect-ratio heuristic - off by default (the false-positive source)
    val stereoAmbiguityBestGuess: Boolean = false, // On ambiguity: false → open as 2D, true → apply best guess
    // Global default applied by the coordinator ONLY when detection returned UNKNOWN; MONO == plain 2D.
    val stereoDefaultLayout: StereoMode = StereoMode.MONO, // Flat-stereo default: MONO / SBS_FULL / OU
    val stereoDefaultProjection: StereoMode = StereoMode.MONO, // Projection default: MONO (flat) / EQUIRECT_180_MONO / EQUIRECT_360_MONO / CYLINDER_180

    // Playback resume on next launch: if true, app reopens last played file on cold start
    val resumeOnNextLaunch: Boolean = true,

    // Adaptive pre-cache strategy (spec §5)
    val prefetchCacheMultiplier: PrefetchCacheMultiplier = PrefetchCacheMultiplier.AUTO,
    val streamingCacheCleanupMode: StreamingCacheCleanupMode = StreamingCacheCleanupMode.ASK,
    val streamingCacheTtlDays: Int = 7, // 0 = off, 1, 3, 7, 30

    // S0050: Black Screen mode - show/hide the black-screen toolbar button in audio/video players
    val showBlackScreenButton: Boolean = false,
    // S3256: Dim screen clock and status overlay on dimmed phone/watch screen
    val dimClockOverlayEnabled: Boolean = false,

    // S0028: Multi-window mode - allow opening Browse/Player in a separate window
    val allowSeparateWindow: Boolean = false,

    // S0162 / S0439: Screen rotation control
    // Program-scope follow-OS flag. true = every app window EXCEPT the player follows OS auto-rotate.
    val programFollowSystemRotation: Boolean = true,
    // Player-scope follow-OS flag, independent of the program-scope flag: governs the player family only.
    val playerFollowSystemRotation: Boolean = false,
    // Per-session sensor state (persisted; restored on next player launch).
    // Active only when the player is not following the OS.
    // true = screen follows physical rotation; false = screen locked to current orientation
    val playerRotationSensorEnabled: Boolean = true,

    // S0656: local usage statistics, ON by default. Data is collected only on-device and is
    // anonymous; nothing is transmitted without an explicit user action (S0473 introduced the flag
    // OFF, S0656 flips the default ON now that the privacy concern is resolved). Gates the detailed
    // StatsSink write path; the always-on baseline launch record is independent of this flag. Never
    // applied by a device profile (empty CSV row), so a profile cannot silently change collection.
    val enableStatistics: Boolean = true,

    // S1045: secure by default - block screenshots/Recents preview on screens exposing credentials.
    // User-disableable so power users on trusted devices can screen-record credential screens.
    val secureSensitiveScreens: Boolean = true,

    // S2300: the launcher-mode desktop group, nested rather than inline because this constructor had
    // reached the JVM ceiling of 255 descriptor slots and every build crashed on launch. The count and
    // the failure are recorded on [LauncherSettings].
    val launcher: LauncherSettings = LauncherSettings(),

    // S4547: the program switches and remembered program values, nested for the same 255-slot
    // ceiling the launcher group records; see [ProgramsSettings].
    val programs: ProgramsSettings = ProgramsSettings(),
) {

    // S2300: the launcher group moved into [launcher] to get this class back under the JVM descriptor
    // ceiling. These read-through properties keep every existing `settings.launcherXxx` call site
    // valid; a write goes through `copy(launcher = launcher.copy(..))`.
    val launcherDensityFactor: Float get() = launcher.densityFactor
    val launcherScreenCount: Int get() = launcher.screenCount
    val launcherShowScreenNumber: Boolean get() = launcher.showScreenNumber
    val launcherTaskbarPlacement: String get() = launcher.taskbarPlacement
    val launcherTaskbarPlacementLandscape: String get() = launcher.taskbarPlacementLandscape
    val launcherTaskbarRows: Int get() = launcher.taskbarRows
    val launcherTaskbarShowRecents: Boolean get() = launcher.taskbarShowRecents
    val launcherTaskbarShowPinned: Boolean get() = launcher.taskbarShowPinned
    val launcherTaskbarShowTray: Boolean get() = launcher.taskbarShowTray
    val launcherReplaceSystemStatusArea: Boolean get() = launcher.replaceSystemStatusArea
    val launcherTopStatusStripMode: Boolean get() = launcher.topStatusStripMode
    val launcherForeignNotificationsEnabled: Boolean get() = launcher.foreignNotificationsEnabled
    val launcherTrayShowClock: Boolean get() = launcher.trayShowClock
    val launcherTrayShowBluetooth: Boolean get() = launcher.trayShowBluetooth
    val launcherTrayShowTethering: Boolean get() = launcher.trayShowTethering
    val launcherTrayShowSim1: Boolean get() = launcher.trayShowSim1
    val launcherTrayShowSim2: Boolean get() = launcher.trayShowSim2
    val launcherTrayShowNetwork: Boolean get() = launcher.trayShowNetwork
    val launcherTrayShowBattery: Boolean get() = launcher.trayShowBattery
    val launcherTrayShowSpeed: Boolean get() = launcher.trayShowSpeed
    val launcherRotationHintShown: Boolean get() = launcher.rotationHintShown
    val launcherDesktopLocked: Boolean get() = launcher.desktopLocked
    val launcherDesktopDoubleTapLockEnabled: Boolean get() = launcher.desktopDoubleTapLockEnabled
    val launcherDesktopSwipeUpAction: LauncherDesktopSwipeAction get() = launcher.desktopSwipeUpAction
    val launcherDesktopSwipeDownAction: LauncherDesktopSwipeAction get() = launcher.desktopSwipeDownAction
    val launcherDesktopSwipeLeftAction: LauncherDesktopSwipeAction get() = launcher.desktopSwipeLeftAction
    val launcherDesktopSwipeRightAction: LauncherDesktopSwipeAction get() = launcher.desktopSwipeRightAction
    val launcherDesktopSwipeUpPayload: String get() = launcher.desktopSwipeUpPayload
    val launcherDesktopSwipeDownPayload: String get() = launcher.desktopSwipeDownPayload
    val launcherDesktopSwipeLeftPayload: String get() = launcher.desktopSwipeLeftPayload
    val launcherDesktopSwipeRightPayload: String get() = launcher.desktopSwipeRightPayload
    val launcherAllAppsSwipeUpAction: LauncherAllAppsSwipeAction get() = launcher.allAppsSwipeUpAction
    val launcherAllAppsSwipeDownAction: LauncherAllAppsSwipeAction get() = launcher.allAppsSwipeDownAction
    val launcherAllAppsSwipeLeftAction: LauncherAllAppsSwipeAction get() = launcher.allAppsSwipeLeftAction
    val launcherAllAppsSwipeRightAction: LauncherAllAppsSwipeAction get() = launcher.allAppsSwipeRightAction
    val launcherAllAppsSwipeUpPayload: String get() = launcher.allAppsSwipeUpPayload
    val launcherAllAppsSwipeDownPayload: String get() = launcher.allAppsSwipeDownPayload
    val launcherAllAppsSwipeLeftPayload: String get() = launcher.allAppsSwipeLeftPayload
    val launcherAllAppsSwipeRightPayload: String get() = launcher.allAppsSwipeRightPayload
    val launcherWallpaperMode: String get() = launcher.wallpaperMode
    val launcherWallpaperImagePath: String get() = launcher.wallpaperImagePath
    val launcherWallpaperCameraId: String get() = launcher.wallpaperCameraId
    val launcherWallpaperIntensity: Float get() = launcher.wallpaperIntensity
    val launcherWallpaperAnimationSpeed: Float get() = launcher.wallpaperAnimationSpeed
    val launcherWallpaperParticleDensity: Float get() = launcher.wallpaperParticleDensity
    val allAppsSortOrder: String get() = launcher.allAppsSortOrder
    val allAppsSortDescending: Boolean get() = launcher.allAppsSortDescending
    val launcherScreenBlackoutTimeoutSeconds: Int get() = launcher.screenBlackoutTimeoutSeconds
    val launcherScreenBlackoutTimeoutOnChargeSeconds: Int
        get() = launcher.screenBlackoutTimeoutOnChargeSeconds
    val launcherKeepScreenOnWhileCharging: Boolean get() = launcher.keepScreenOnWhileCharging
    val launcherOfferIncomingLinksOnDesktop: Boolean get() = launcher.offerIncomingLinksOnDesktop
    val launcherWidgetBackdropAlpha: Float get() = launcher.widgetBackdropAlpha
    val launcherWeatherLastLocation: String get() = launcher.weatherLastLocation
    val launcherStepsResetCount: Long get() = launcher.stepsResetCount
    val launcherStepsResetTimestamp: Long get() = launcher.stepsResetTimestamp
    val launcherAnimationPalette: String get() = launcher.animationPalette
    val launcherCaptionSize: String get() = launcher.captionSize
    val launcherSingleLineCaptions: Boolean get() = launcher.singleLineCaptions
    val launcherStrongFocusFrame: Boolean get() = launcher.strongFocusFrame

    // S4547: the program group moved into [programs] for the same ceiling as [launcher]; these keep
    // every `settings.<name>` read valid, and a write goes through [withPrograms].
    val enableCalculator: Boolean get() = programs.enableCalculator
    val enableStopwatch: Boolean get() = programs.enableStopwatch
    val embeddedGameEnabled: Boolean get() = programs.embeddedGameEnabled
    val frontFlashlightEnabled: Boolean get() = programs.frontFlashlightEnabled
    val frontFlashlightColor: Int get() = programs.frontFlashlightColor
    val waterFlashlightEnabled: Boolean get() = programs.waterFlashlightEnabled
    val enableSos: Boolean get() = programs.enableSos
    val enableFiller: Boolean get() = programs.enableFiller
    val sosMode: SosMode get() = programs.sosMode
    val flashlightShortcutNotificationEnabled: Boolean get() = programs.flashlightShortcutNotificationEnabled
    val mirrorEnabled: Boolean get() = programs.mirrorEnabled
    val mirrorZoomRatio: Float get() = programs.mirrorZoomRatio
    val mirrorHorizontallyFlipped: Boolean get() = programs.mirrorHorizontallyFlipped
    val mirrorBacklightOn: Boolean get() = programs.mirrorBacklightOn
    val enableNetworkMonitor: Boolean get() = programs.enableNetworkMonitor
    val recordGnssTrack: Boolean get() = programs.recordGnssTrack
    val enableSystemInfo: Boolean get() = programs.enableSystemInfo
    val enableTourist: Boolean get() = programs.enableTourist
    val enableNotes: Boolean get() = programs.enableNotes
    val enableFeedback: Boolean get() = programs.enableFeedback
    val feedbackInboxResourceId: Long? get() = programs.feedbackInboxResourceId
    val feedbackDirectChannel: Boolean get() = programs.feedbackDirectChannel
    val enableWearCompanion: Boolean get() = programs.enableWearCompanion
    val suppressWearMediaTakeover: Boolean get() = programs.suppressWearMediaTakeover
    val showProgramsPanelInMainWindow: Boolean get() = programs.showProgramsPanelInMainWindow
    val enableFavorites: Boolean get() = programs.enableFavorites
    companion object {
        /**
         * S2603: 100KB, the only home of the `video_size_min` default.
         *
         * The value was written out independently in four places and two of them drifted to 1MB, so
         * which bound a fresh install applied depended on whether the snapshot came from
         * [AppSettings] or from DataStore. 100KB is the value that was already in force: the store
         * fallback, the legacy-import fallback and every `videoSizeMin` row of
         * `device_profile_presets.csv` all carried it. Named here so the store, the backup DTO and
         * the importer read one constant instead of repeating a literal that can drift again.
         */
        const val DEFAULT_VIDEO_SIZE_MIN: Long = 102400L

        /** S1796: opaque white - the flashlight starts as a plain white lamp until a colour is picked. */
        const val FRONT_FLASHLIGHT_DEFAULT_COLOR: Int = 0xFFFFFFFF.toInt()

        /**
         * S1924: the mirror opens at 2x (owner ruling 2026-09-06, replacing the 3x of the original
         * capture). Only the FIRST open uses it - the screen writes the chosen preset back, so every
         * later open restores what the user last left.
         */
        const val MIRROR_DEFAULT_ZOOM_RATIO: Float = 2f

        /** S1411: one runner is the plain case; the split screen is something the user asks for. */
        const val STOPWATCH_DEFAULT_PARTICIPANTS: Int = 1

        /** S1411 §2.4: the only counts the split screen is designed for. */
        val STOPWATCH_PARTICIPANT_OPTIONS = listOf(1, 2, 4)

        /**
         * S1748/S2253/S2320: canonical default - launcher surfaces read as plates over the wallpaper
         * on a fresh install. The 2% that preceded it was indistinguishable from fully transparent.
         */
        const val DEFAULT_LAUNCHER_WIDGET_BACKDROP_ALPHA: Float = 0.25f

        /** S1748: selectable widget backdrop opacity levels. */
        val LAUNCHER_WIDGET_BACKDROP_ALPHA_OPTIONS = listOf(0.0f, 0.25f, 0.50f, 0.70f, 0.85f, 1.0f)

        /**
         * S2320: the option nearest [value].
         *
         * A stored alpha is an arbitrary float, and S2320 dropped an option that installs still carry.
         * Snapping on read keeps the settings row and the painted surfaces on one number: without it
         * the row falls back to the default for a value no option matches while the surfaces keep
         * painting the stored one.
         */
        fun snapLauncherWidgetBackdropAlpha(value: Float): Float =
            LAUNCHER_WIDGET_BACKDROP_ALPHA_OPTIONS.minBy { option -> abs(option - value) }

        /**
         * S2730: how strongly the branded desktop backdrop is drawn, 1.0 being the full-strength
         * animation the audio player visualizer still uses.
         *
         * The default carries the two dimming steps taken against the original backdrop - 30% off in
         * S2544, a further 20% off what remained in S2729 - which lived in `LauncherWallpaperManager`
         * as a constant until this ticket made the value user-settable. An install that never opens the
         * new screen therefore keeps exactly the look S2729 shipped.
         */
        const val DEFAULT_LAUNCHER_WALLPAPER_INTENSITY: Float = 0.56f

        /** S2730: multiplier on the backdrop's per-frame time advance, 1.0 being the shipped speed. */
        const val DEFAULT_LAUNCHER_WALLPAPER_ANIMATION_SPEED: Float = 1.0f

        /** S2730: multiplier on the backdrop's seeded particle count, 1.0 being the shipped count. */
        const val DEFAULT_LAUNCHER_WALLPAPER_PARTICLE_DENSITY: Float = 1.0f

        /**
         * S2730: whether the desktop draws its screen number while paging.
         *
         * Off, because the owner asked for an opt-in and because S2323 shipped the badge only on the
         * no-animation branch - defaulting it on would put a number over every existing install's
         * desktop without being asked.
         */
        const val DEFAULT_LAUNCHER_SHOW_SCREEN_NUMBER: Boolean = false

        /** FMSAND-5684: selectable launcher shortcut caption size tokens in settings-row order. */
        const val LAUNCHER_CAPTION_SIZE_DEFAULT = "DEFAULT"
        const val LAUNCHER_CAPTION_SIZE_LARGE = "LARGE"
        const val LAUNCHER_CAPTION_SIZE_EXTRA_LARGE = "EXTRA_LARGE"
        const val DEFAULT_LAUNCHER_CAPTION_SIZE = LAUNCHER_CAPTION_SIZE_DEFAULT

        val LAUNCHER_CAPTION_SIZE_OPTIONS = listOf(
            LAUNCHER_CAPTION_SIZE_DEFAULT,
            LAUNCHER_CAPTION_SIZE_LARGE,
            LAUNCHER_CAPTION_SIZE_EXTRA_LARGE,
        )

        /**
         * S2730: the intensity a slider may write.
         *
         * The floor is above zero because a fully transparent backdrop is what the `NONE` wallpaper mode
         * already means - a slider that reaches it would give the same state two disagreeing controls.
         */
        val LAUNCHER_WALLPAPER_INTENSITY_RANGE = 0.15f..1.0f

        /**
         * S2730: the animation speed a slider may write.
         *
         * Capped at twice the shipped speed: the strategic spec forbids opening a combination more
         * expensive to draw than today's, and the frame cost rises with the time advance.
         */
        val LAUNCHER_WALLPAPER_ANIMATION_SPEED_RANGE = 0.25f..2.0f

        /**
         * S2730: the particle density a slider may write.
         *
         * Zero is allowed and means no particles at all - the waves alone - while the ceiling is the
         * shipped count, so the slider can only ever make the frame cheaper.
         */
        val LAUNCHER_WALLPAPER_PARTICLE_DENSITY_RANGE = 0.0f..1.0f

        /** S2730: the intensity actually applied, whatever a stored or newer value claims. */
        fun coerceLauncherWallpaperIntensity(value: Float): Float =
            coerceWallpaperValue(value, LAUNCHER_WALLPAPER_INTENSITY_RANGE, DEFAULT_LAUNCHER_WALLPAPER_INTENSITY)

        /** S2730: the animation speed actually applied, whatever a stored or newer value claims. */
        fun coerceLauncherWallpaperAnimationSpeed(value: Float): Float = coerceWallpaperValue(
            value,
            LAUNCHER_WALLPAPER_ANIMATION_SPEED_RANGE,
            DEFAULT_LAUNCHER_WALLPAPER_ANIMATION_SPEED,
        )

        /** S2730: the particle density actually applied, whatever a stored or newer value claims. */
        fun coerceLauncherWallpaperParticleDensity(value: Float): Float = coerceWallpaperValue(
            value,
            LAUNCHER_WALLPAPER_PARTICLE_DENSITY_RANGE,
            DEFAULT_LAUNCHER_WALLPAPER_PARTICLE_DENSITY,
        )

        /**
         * The non-finite case is checked first because `coerceIn` returns NaN unchanged, and a NaN that
         * reaches a Material slider crashes it on the next measure pass. A backup file is plain JSON, so
         * a NaN or an infinity is one hand-edit away.
         */
        private fun coerceWallpaperValue(value: Float, range: ClosedFloatingPointRange<Float>, fallback: Float) =
            if (value.isFinite()) value.coerceIn(range) else fallback

        /** S1741: preset screen blackout timeout seconds for launcher settings selector (0 = Off). */
        val LAUNCHER_SCREEN_TIMEOUT_PRESETS = listOf(0, 5, 15, 30, 60, 300)

        /**
         * S2384: the launcher turns the screen off after this long by default. Paired with the
         * `launcherScreenBlackoutTimeoutSeconds` cells of `device_profile_presets.csv` - a profile
         * overrides this value, so moving one without the other changes nothing for whoever applied
         * a profile.
         */
        const val DEFAULT_LAUNCHER_SCREEN_TIMEOUT_SECONDS = 30

        /**
         * S3284: the launcher never blacks out on its own while the charger is attached.
         *
         * Off rather than a copy of [DEFAULT_LAUNCHER_SCREEN_TIMEOUT_SECONDS] because a plugged-in
         * device is the case the owner wants the desktop readable in - a dock, a car head unit, a
         * bedside stand - and the on-charge timeout fully overrides the battery one, so a non-zero
         * default would change behaviour for every existing install that never opens the new row.
         */
        const val DEFAULT_LAUNCHER_SCREEN_TIMEOUT_ON_CHARGE_SECONDS = 0

        /** S0404: selectable launcher grid densities (see [launcherDensityFactor]). */
        val LAUNCHER_DENSITY_OPTIONS = listOf(0.75f, 1.0f, 1.25f, 1.5f)

        /**
         * S2320 shipped the dense grid; S2903 reversed it to sparse; S3031 moved it to standard, because the
         * per-profile CSV row (`launcherDensityFactor` in `device_profile_presets.csv`) now carries an explicit
         * value for every named profile, so the factory default only governs OTHER and the brief pre-onboarding
         * window, where standard is the neutral choice. The car-head-unit concern from S2903 is covered by the
         * CSV cell for that profile. Named rather than written at the field, so the settings row and the reset
         * dialog can derive their selected index from it instead of carrying a position that outlives the value.
         */
        const val DEFAULT_LAUNCHER_DENSITY_FACTOR: Float = 1.0f

        /** S1643: taskbar anchored to the bottom screen edge - the pre-S1643 layout and the default. */
        const val LAUNCHER_TASKBAR_PLACEMENT_BOTTOM = "BOTTOM"

        /** S1643: taskbar anchored to the top screen edge, below the launcher's own status strip. */
        const val LAUNCHER_TASKBAR_PLACEMENT_TOP = "TOP"

        /** S3523: taskbar drawn as a column along the left screen edge, below the launcher's status strip. */
        const val LAUNCHER_TASKBAR_PLACEMENT_LEFT = "LEFT"

        /** S3523: taskbar drawn as a column along the right screen edge, below the launcher's status strip. */
        const val LAUNCHER_TASKBAR_PLACEMENT_RIGHT = "RIGHT"

        /**
         * S1643: placement tokens in the order the settings row offers them. S3523 appended the two side
         * edges, so the index of every earlier token is unchanged.
         */
        val LAUNCHER_TASKBAR_PLACEMENT_OPTIONS = listOf(
            LAUNCHER_TASKBAR_PLACEMENT_BOTTOM,
            LAUNCHER_TASKBAR_PLACEMENT_TOP,
            LAUNCHER_TASKBAR_PLACEMENT_LEFT,
            LAUNCHER_TASKBAR_PLACEMENT_RIGHT,
        )

        /** FMSAND-5683: default landscape taskbar edge moves the bar to the side on fresh installs. */
        const val DEFAULT_LAUNCHER_TASKBAR_PLACEMENT_LANDSCAPE = LAUNCHER_TASKBAR_PLACEMENT_RIGHT

        /**
         * S3131: one row - the pre-S3131 taskbar, so an update moves nobody's bar until they ask.
         */
        const val DEFAULT_LAUNCHER_TASKBAR_ROWS: Int = 1

        /** S3131: the floor of the taskbar row count, and the shape every earlier build drew. */
        const val MIN_LAUNCHER_TASKBAR_ROWS: Int = 1

        /**
         * S3131: three rows take about a third of a phone's short side; five would leave the desktop
         * fewer than two cell rows, so the range stops here (strategic §6.1).
         */
        const val MAX_LAUNCHER_TASKBAR_ROWS: Int = 3

        /** S1101: branded procedural waves-and-particles animation - the default desktop wallpaper. */
        const val LAUNCHER_WALLPAPER_BRANDED = "BRANDED"

        /** S1434: one fresh, motionless frame of the branded waves-and-particles wallpaper. */
        const val LAUNCHER_WALLPAPER_STATIC_STRIPES = "STATIC_STRIPES"

        /** S1101: flat theme surface, the pre-S1101 look. */
        const val LAUNCHER_WALLPAPER_NONE = "NONE"

        /** S1101: user-picked still image or GIF, copied into app-private storage. */
        const val LAUNCHER_WALLPAPER_IMAGE = "IMAGE"

        /** S2076: live frame from a device camera, lens named by [launcherWallpaperCameraId]. */
        const val LAUNCHER_WALLPAPER_CAMERA = "CAMERA"

        /** S2210: one-shot photo capture wallpaper from a device camera. */
        const val LAUNCHER_WALLPAPER_INSTANT_PHOTO = "INSTANT_PHOTO"

        /** S1101: wallpaper tokens in the order the settings row offers them. */
        val LAUNCHER_WALLPAPER_MODES = listOf(
            LAUNCHER_WALLPAPER_BRANDED,
            LAUNCHER_WALLPAPER_STATIC_STRIPES,
            LAUNCHER_WALLPAPER_NONE,
            LAUNCHER_WALLPAPER_IMAGE,
            LAUNCHER_WALLPAPER_CAMERA,
            LAUNCHER_WALLPAPER_INSTANT_PHOTO,
        )

        /** S2223: animation color palette tokens. */
        const val ANIMATION_PALETTE_DYNAMIC = "DYNAMIC"
        const val ANIMATION_PALETTE_GREEN = "GREEN"
        const val ANIMATION_PALETTE_PINK = "PINK"
        const val ANIMATION_PALETTE_BLUE = "BLUE"

        val ANIMATION_PALETTE_OPTIONS = listOf(
            ANIMATION_PALETTE_DYNAMIC,
            ANIMATION_PALETTE_GREEN,
            ANIMATION_PALETTE_PINK,
            ANIMATION_PALETTE_BLUE,
        )

        /**
         * S2631: the fresh-install settings as one instance, for every code path that has to restate a
         * default instead of simply omitting the argument.
         *
         * A backup DTO field and a legacy-import fallback each need a value when the stored key is
         * absent, and both used to spell that value out again; 23 of those copies had drifted away from
         * the constructor above, so a restore produced settings a fresh install never would. S2603
         * solved the same drift for one field with a named constant, but 23 named constants would only
         * rename the literals, so the whole default set is exposed once instead - reading
         * `AppSettings.DEFAULTS.someField` has no second value to drift from. The nested [launcher]
         * group is reachable through it too.
         *
         * Declared last in the companion on purpose: constructing an `AppSettings` evaluates every
         * parameter default, and a default that reads a companion member declared below this line would
         * see it uninitialised. Today all of them are `const val` and inlined, so the order is not yet
         * load-bearing - it is kept so that adding a non-const one later cannot quietly break it.
         */
        val DEFAULTS = AppSettings()
    }

    /**
     * S2300: edits the nested launcher group - `settings.withLauncher { copy(desktopLocked = true) }`.
     *
     * Writing the nested copy by hand at a call site reads as `x.copy(launcher = x.launcher.copy(..))`,
     * which names the receiver twice and pushes most call sites past the line limit.
     */
    fun withLauncher(edit: LauncherSettings.() -> LauncherSettings): AppSettings = copy(launcher = launcher.edit())

    /**
     * S4547: edits the nested program group - `settings.withPrograms { copy(enableSos = true) }`, the
     * same shape as [withLauncher].
     */
    fun withPrograms(edit: ProgramsSettings.() -> ProgramsSettings): AppSettings = copy(programs = programs.edit())

    /** Recognition language code: [ocrLanguage] when chosen, otherwise the translation source as before the split. */
    fun effectiveOcrLanguage(): String = ocrLanguage.ifBlank { translationSourceLanguage }

    /**
     * Returns set of MediaTypes that are globally enabled in app settings.
     * Resource-level mediaTypes should be intersected with this set.
     */
    fun getGloballyEnabledMediaTypes(): Set<MediaType> {
        // If 'All Files' mode is ON, return all known types regardless of individual settings
        if (allFiles) {
            return MediaType.entries.toSet()
        }

        // Otherwise, return individually enabled types
        val types = mutableSetOf<MediaType>()
        if (supportImages) types.add(MediaType.IMAGE)
        if (supportVideos) types.add(MediaType.VIDEO)
        if (supportAudio) types.add(MediaType.AUDIO)
        if (supportGifs) types.add(MediaType.GIF)
        if (supportText) types.add(MediaType.TEXT)
        if (supportPdf) types.add(MediaType.PDF)
        if (supportEpub) types.add(MediaType.EPUB)
        if (supportOfficeDocuments) types.add(MediaType.OFFICE_DOCUMENT)
        return types
    }

    /** S0847: whether the given edge band is enabled for gesture detection. */
    fun screenshotGestureZoneEnabled(zone: ScreenshotGestureZone): Boolean = when (zone) {
        ScreenshotGestureZone.LEFT_TOP -> screenshotGesture.zoneLeftTopEnabled
        ScreenshotGestureZone.LEFT_BOTTOM -> screenshotGesture.zoneLeftBottomEnabled
        ScreenshotGestureZone.RIGHT_TOP -> screenshotGesture.zoneRightTopEnabled
        ScreenshotGestureZone.RIGHT_BOTTOM -> screenshotGesture.zoneRightBottomEnabled
    }

    /** S1008: whether the given edge band shows the grey strip guide (visible only while the band is enabled). */
    fun screenshotGestureZoneStripVisible(zone: ScreenshotGestureZone): Boolean = when (zone) {
        ScreenshotGestureZone.LEFT_TOP -> screenshotGesture.zoneLeftTopStripVisible
        ScreenshotGestureZone.LEFT_BOTTOM -> screenshotGesture.zoneLeftBottomStripVisible
        ScreenshotGestureZone.RIGHT_TOP -> screenshotGesture.zoneRightTopStripVisible
        ScreenshotGestureZone.RIGHT_BOTTOM -> screenshotGesture.zoneRightBottomStripVisible
    }

    /** S0847: resolves the action bound to a specific edge band + drag direction (one of 12 slots). */
    fun screenshotGestureAction(
        zone: ScreenshotGestureZone,
        direction: ScreenshotGestureDirection
    ): ScreenshotGestureAction = when (zone) {
        ScreenshotGestureZone.LEFT_TOP -> when (direction) {
            ScreenshotGestureDirection.DOWN -> screenshotGesture.leftTopDown
            ScreenshotGestureDirection.RIGHT -> screenshotGesture.leftTopRight
            ScreenshotGestureDirection.UP -> screenshotGesture.leftTopUp
        }
        ScreenshotGestureZone.LEFT_BOTTOM -> when (direction) {
            ScreenshotGestureDirection.DOWN -> screenshotGesture.leftBottomDown
            ScreenshotGestureDirection.RIGHT -> screenshotGesture.leftBottomRight
            ScreenshotGestureDirection.UP -> screenshotGesture.leftBottomUp
        }
        ScreenshotGestureZone.RIGHT_TOP -> when (direction) {
            ScreenshotGestureDirection.DOWN -> screenshotGesture.rightTopDown
            ScreenshotGestureDirection.RIGHT -> screenshotGesture.rightTopRight
            ScreenshotGestureDirection.UP -> screenshotGesture.rightTopUp
        }
        ScreenshotGestureZone.RIGHT_BOTTOM -> when (direction) {
            ScreenshotGestureDirection.DOWN -> screenshotGesture.rightBottomDown
            ScreenshotGestureDirection.RIGHT -> screenshotGesture.rightBottomRight
            ScreenshotGestureDirection.UP -> screenshotGesture.rightBottomUp
        }
    }

    /**
     * S1038: resolves the generic per-slot payload for a specific edge band + drag direction (one of
     * 12 slots). Value-agnostic and shared with S1036 per ADR-3 - the URL for the "open URL" action
     * here, the app package for the S1036 app-selection action. Empty string means no payload set.
     */
    fun screenshotGesturePayload(
        zone: ScreenshotGestureZone,
        direction: ScreenshotGestureDirection
    ): String = when (zone) {
        ScreenshotGestureZone.LEFT_TOP -> when (direction) {
            ScreenshotGestureDirection.DOWN -> screenshotGesture.payloadLeftTopDown
            ScreenshotGestureDirection.RIGHT -> screenshotGesture.payloadLeftTopRight
            ScreenshotGestureDirection.UP -> screenshotGesture.payloadLeftTopUp
        }
        ScreenshotGestureZone.LEFT_BOTTOM -> when (direction) {
            ScreenshotGestureDirection.DOWN -> screenshotGesture.payloadLeftBottomDown
            ScreenshotGestureDirection.RIGHT -> screenshotGesture.payloadLeftBottomRight
            ScreenshotGestureDirection.UP -> screenshotGesture.payloadLeftBottomUp
        }
        ScreenshotGestureZone.RIGHT_TOP -> when (direction) {
            ScreenshotGestureDirection.DOWN -> screenshotGesture.payloadRightTopDown
            ScreenshotGestureDirection.RIGHT -> screenshotGesture.payloadRightTopRight
            ScreenshotGestureDirection.UP -> screenshotGesture.payloadRightTopUp
        }
        ScreenshotGestureZone.RIGHT_BOTTOM -> when (direction) {
            ScreenshotGestureDirection.DOWN -> screenshotGesture.payloadRightBottomDown
            ScreenshotGestureDirection.RIGHT -> screenshotGesture.payloadRightBottomRight
            ScreenshotGestureDirection.UP -> screenshotGesture.payloadRightBottomUp
        }
    }
}
