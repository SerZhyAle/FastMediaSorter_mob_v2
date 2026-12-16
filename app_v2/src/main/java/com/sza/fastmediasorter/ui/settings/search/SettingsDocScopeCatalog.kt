package com.sza.fastmediasorter.ui.settings.search

import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.ui.settings.SettingsSearchDestination

/**
 * One documentation-only settings surface: a layout outside [SettingsSearchLayoutCatalog] that
 * still hosts a persisted, user-facing setting.
 *
 * [hostKey] is the manifest `key` of the row/button on a cataloged settings screen that opens
 * this surface, so the published reference can tell the reader where to find it. A non-empty
 * value MUST name a view id already present in `docs/settings/settings-manifest.json`. An empty
 * value means the surface has no settings-screen entry point at all - it is reachable only from
 * the player, camera, or media UI - and the renderer must say so rather than invent a path.
 */
data class DocScopeSurface(
    val layoutResId: Int,
    val sectionId: String,
    val destination: SettingsSearchDestination,
    val hostKey: String
)

/**
 * S1313: source of truth for settings-bearing layouts that must appear in the published
 * documentation (`SETTINGS_REFERENCE*.md` / `settings-manifest.json`) but must NOT be added to
 * [SettingsSearchLayoutCatalog] - S1035 §6.6 already settled that in-app search indexes only the
 * settings-screen entry point for a dialog-hosted settings group, never the rows inside the
 * dialog itself (a dialog is not part of the activity view hierarchy
 * `SettingsActivity.navigateToTarget` can `findViewById` into, so indexing its rows would only
 * produce dead search results - the exact failure mode S0604 de-indexed transient buttons for).
 * This catalog and [SettingsSearchLayoutCatalog] are disjoint by construction;
 * `assert-settings-catalog-complete.ps1` gates that every settings-row layout on disk is in
 * exactly one of the two, or in `docs/settings/settings-scope-exclusions.json`.
 */
object SettingsDocScopeCatalog {

    val surfaces: List<DocScopeSurface> = listOf(
        DocScopeSurface(
            R.layout.dialog_launcher_settings,
            "launcher",
            SettingsSearchDestination.GENERAL,
            "rowLauncherSettings"
        ),
        // S2730: the wallpaper rows moved out of the launcher settings dialog into their own screen, so
        // they are a settings surface of its own; rowLauncherWallpaper is what opens it.
        DocScopeSurface(
            R.layout.dialog_launcher_wallpaper_settings,
            "launcher",
            SettingsSearchDestination.GENERAL,
            "rowLauncherWallpaper"
        ),
        // S1886: the reset confirmation carries its own density selector, so it is a settings surface
        // of its own; btnResetLauncher inside the launcher settings dialog is what opens it.
        DocScopeSurface(
            R.layout.dialog_launcher_reset_confirm,
            "launcher",
            SettingsSearchDestination.GENERAL,
            "btnResetLauncher"
        ),
        // S1565: the import/export menu is a dialog on the General tab, opened by rowDataTransfer.
        DocScopeSurface(
            R.layout.dialog_data_transfer,
            "general",
            SettingsSearchDestination.GENERAL,
            "rowDataTransfer"
        ),
        // S4231: the Drive channel switches live in the pending-transfers dialog, opened by rowCrossDevicePackets.
        DocScopeSurface(
            R.layout.dialog_cross_device_packets,
            "general",
            SettingsSearchDestination.GENERAL,
            "rowCrossDevicePackets"
        ),
        DocScopeSurface(
            R.layout.external_control_content,
            "general",
            SettingsSearchDestination.GENERAL,
            "btnOpenExternalControl"
        ),
        DocScopeSurface(
            R.layout.dialog_edge_gesture_config,
            "gestures",
            SettingsSearchDestination.OPERATIONS,
            "btnOpenEdgeGestureConfig"
        ),
        DocScopeSurface(
            R.layout.dialog_default_apps,
            "defaultApps",
            SettingsSearchDestination.OPERATIONS,
            "btnOpenDefaultAppsDialog"
        ),
        // Opened only from the camera-capture viewfinder (CameraSettingsCallbackHandler), never
        // from a settings screen - no settings-screen control leads here, so hostKey stays empty.
        DocScopeSurface(
            R.layout.dialog_camera_settings,
            "camera",
            SettingsSearchDestination.OPERATIONS,
            ""
        ),
        // S2024: opened only from the calculator's own popup menu, never from a settings screen - no
        // settings-screen control leads here, so hostKey stays empty.
        DocScopeSurface(
            R.layout.dialog_calculator_settings,
            "calculator",
            SettingsSearchDestination.OPERATIONS,
            ""
        ),
        // S1411 ADR-5: unlike the calculator above, this one is reachable from a settings-screen row
        // as well as from the tool's own gear button (§6.4), which is what the non-empty host key says.
        DocScopeSurface(
            R.layout.dialog_stopwatch_settings,
            "stopwatch",
            SettingsSearchDestination.OPERATIONS,
            "rowOpenStopwatchSettings"
        ),
        // S3365: the scheduled-operations program screen hosts the group's master toggle after the
        // settings card was extracted; the settings open button (S3929) reaches it, so it documents
        // under the same destination instead of the live search index.
        DocScopeSurface(
            R.layout.activity_scheduled_operations,
            "scheduled_operations",
            SettingsSearchDestination.OPERATIONS,
            "btnOpenScheduledOpsScreen"
        ),
        // Opened only from the camera-OCR capture flow (CameraOcrTranslateActivity), same reason.
        DocScopeSurface(
            R.layout.dialog_camera_ocr_settings,
            "camera",
            SettingsSearchDestination.OPERATIONS,
            ""
        ),
        // Opened from the on-screen translation overlay, not a settings screen.
        DocScopeSurface(
            R.layout.dialog_translation_settings,
            "translation",
            SettingsSearchDestination.MEDIA,
            ""
        ),
        // S1433: the GNSS track opt-in lives inside the Network Monitor's Satellites section, not on a
        // settings screen, so hostKey stays empty. It is registered as its own one-row layout rather than
        // as the whole GNSS fragment: this scan also indexes MaterialButtons, and the fragment's share
        // button is an action, not a setting.
        DocScopeSurface(
            R.layout.view_network_monitor_gnss_track,
            "networkMonitor",
            SettingsSearchDestination.OPERATIONS,
            ""
        ),
        // S4573: the folder the feedback goes to is chosen inside the Send feedback form, not on a settings
        // screen, so hostKey stays empty; the row is its own layout for the same reason as the GNSS one above.
        DocScopeSurface(
            R.layout.view_feedback_folder_row,
            "feedback",
            SettingsSearchDestination.OPERATIONS,
            ""
        )
    )

    private val byLayout: Map<Int, DocScopeSurface> = surfaces.associateBy { it.layoutResId }

    fun sectionFor(layoutResId: Int): DocScopeSurface? = byLayout[layoutResId]

    /**
     * S1788: Wear OS settings entry definition (Compose-based settings with no XML layout).
     */
    data class WearDocEntry(
        val key: String,
        val sectionId: String = "wear",
        val destination: SettingsSearchDestination = SettingsSearchDestination.MEDIA,
        val layout: String,
        val kind: String,
        val titleEn: String,
        val titleRu: String,
        val titleUk: String
    )

    /**
     * S1788: Catalog of Wear OS settings published to the settings manifest and reference docs.
     */
    val wearEntries: List<WearDocEntry> = listOf(
        WearDocEntry(
            key = "wearDownloadAlbumArt",
            layout = "wear_other_settings",
            kind = "TOGGLE_ROW",
            titleEn = "Download album art",
            titleRu = "Загружать обложки",
            titleUk = "Завантажувати обкладинки"
        ),
        WearDocEntry(
            key = "wearEnableAudio",
            layout = "wear_media_types_settings",
            kind = "TOGGLE_ROW",
            titleEn = "Audio",
            titleRu = "Аудио",
            titleUk = "Аудіо"
        ),
        WearDocEntry(
            key = "wearEnableDocuments",
            layout = "wear_media_types_settings",
            kind = "TOGGLE_ROW",
            titleEn = "Documents",
            titleRu = "Документы",
            titleUk = "Документи"
        ),
        WearDocEntry(
            key = "wearEnableImages",
            layout = "wear_media_types_settings",
            kind = "TOGGLE_ROW",
            titleEn = "Images",
            titleRu = "Изображения",
            titleUk = "Зображення"
        ),
        WearDocEntry(
            key = "wearEnableSlideshow",
            layout = "wear_slideshow_settings",
            kind = "TOGGLE_ROW",
            titleEn = "Enable slideshow",
            titleRu = "Включить слайд-шоу",
            titleUk = "Увімкнути слайд-шоу"
        ),
        WearDocEntry(
            key = "wearEnableVideo",
            layout = "wear_media_types_settings",
            kind = "TOGGLE_ROW",
            titleEn = "Video",
            titleRu = "Видео",
            titleUk = "Відео"
        ),
        // S1781: the watch's Screen section - one view shared by the home screen and the Resources
        // page, and a keep-awake flag that covers everything except the three players.
        WearDocEntry(
            key = "wearKeepScreenAwake",
            layout = "wear_screen_settings",
            kind = "TOGGLE_ROW",
            titleEn = "Keep screen on",
            titleRu = "Не гасить экран",
            titleUk = "Не гасити екран"
        ),
        WearDocEntry(
            key = "wearSlideshowInterval",
            layout = "wear_slideshow_settings",
            kind = "SPINNER",
            titleEn = "Slideshow interval",
            titleRu = "Интервал слайд-шоу",
            titleUk = "Інтервал слайд-шоу"
        ),
        WearDocEntry(
            key = "wearViewMode",
            layout = "wear_screen_settings",
            kind = "RADIO_GROUP",
            titleEn = "Screens view",
            titleRu = "Вид экранов",
            titleUk = "Вигляд екранів"
        ),
        // S1730: the file list keeps its own view, so the watch's Screen section carries two - one
        // for the navigation screens above and this one for the two file lists.
        WearDocEntry(
            key = "wearFileListViewMode",
            layout = "wear_screen_settings",
            kind = "RADIO_GROUP",
            titleEn = "Files view",
            titleRu = "Вид файлов",
            titleUk = "Вигляд файлів"
        ),
        // S1862: a radio group rather than a toggle, because the setting picks between two named
        // models and section 6 item 1 requires it to be able to stop the automatic send - an "off"
        // caption would not say that the note is then kept on the watch until sent by hand.
        WearDocEntry(
            key = "wearVoiceNoteSendPolicy",
            layout = "wear_other_settings",
            kind = "RADIO_GROUP",
            titleEn = "Voice note delivery",
            titleRu = "Доставка голосовых заметок",
            titleUk = "Доставка голосових нотаток"
        ),
        // S2000 introduced this as a phone-only choice. S2093 / ADR-3 split it: the mode is two values
        // and is now offered on the watch's Screen settings as well, while the picture it points at
        // stays a phone choice, because picking one means opening a gallery and sending a file.
        WearDocEntry(
            key = "wearBackgroundMode",
            layout = "wear_screen_settings",
            kind = "RADIO_GROUP",
            titleEn = "Watch Background",
            titleRu = "Фон на часах",
            titleUk = "Фон на годиннику"
        ),
        // S2773: the watch's screen geometry, in its Screen group beside the other view settings. A
        // toggle rather than a radio group because it names one thing rather than picking among
        // several, and it is drawn only in the sideload flavor - the published build lays out with the
        // reviewed geometry and offers no way back to the one the review refused (ADR-3). Documented
        // regardless of that gating, because Rule 22 covers the setting's existence, not its reach.
        WearDocEntry(
            key = "wearOriginalLayout",
            layout = "wear_screen_settings",
            kind = "TOGGLE_ROW",
            titleEn = "Original layout",
            titleRu = "Оригинальная раскладка",
            titleUk = "Оригінальне розкладення"
        ),
        // S2522: the watch's own colour scheme, at its canonical Screen position beside the background
        // it shares a group with. Editable from both sides, like the background mode above.
        WearDocEntry(
            key = "wearColorScheme",
            layout = "wear_screen_settings",
            kind = "RADIO_GROUP",
            titleEn = "Color scheme",
            titleRu = "Цветовая схема",
            titleUk = "Колірна схема"
        ),
        // S2093: a real watch row since S1781 that was never published - a pre-existing Rule 22 gap,
        // in scope here because strategic criterion 9 is that this reference lists the set the owner
        // actually has, and the parity gate fails the closure while it does not.
        WearDocEntry(
            key = "wearStreamsSection",
            layout = "wear_media_types_settings",
            kind = "TOGGLE_ROW",
            titleEn = "Streams",
            titleRu = "Трансляции",
            titleUk = "Трансляції"
        ),
        // S2093: a real watch row since S1718, likewise never published. ADR-2 keeps it watch-only -
        // it describes one physical watch and does not exist at all without a rotation sensor.
        WearDocEntry(
            key = "wearAutoRotation",
            layout = "wear_other_settings",
            kind = "TOGGLE_ROW",
            titleEn = "Auto rotation",
            titleRu = "Автоповорот",
            titleUk = "Автоповорот"
        ),
        WearDocEntry(
            key = "wearDisableAnimations",
            layout = "wear_other_settings",
            kind = "TOGGLE_ROW",
            titleEn = "Disable animations",
            titleRu = "Отключить анимацию",
            titleUk = "Вимкнути анімацію"
        ),
        WearDocEntry(
            key = "wearPowerSavingTrigger",
            layout = "wear_other_settings",
            kind = "STEPPER_ROW",
            titleEn = "Power saving",
            titleRu = "Энергосбережение",
            titleUk = "Енергозбереження"
        ),
        WearDocEntry(
            key = "wearBackgroundPlayback",
            layout = "wear_other_settings",
            kind = "TOGGLE_ROW",
            titleEn = "Keep playing in background",
            titleRu = "Продолжать воспроизведение в фоне",
            titleUk = "Продовжувати відтворення у фоні"
        ),
        WearDocEntry(
            key = "wearPanelAutoHide",
            layout = "wear_other_settings",
            kind = "SPINNER",
            titleEn = "Player panel auto-hide duration (s)",
            titleRu = "Автоскрытие панели плеера (сек)",
            titleUk = "Автоприховування панелі плеєра (сек)"
        ),
        // S3383: the watch's own FileDO switch. It governs the two menu entries that WRITE a
        // container; opening one arrives by file extension and is never behind it.
        WearDocEntry(
            key = "wearFileDoOperations",
            layout = "wear_other_settings",
            kind = "TOGGLE_ROW",
            titleEn = "FileDO encryption",
            titleRu = "Шифрование FileDO",
            titleUk = "Шифрування FileDO"
        ),
        // FMSAND-5668: lightweight standalone preset switch for the watch Tourist dashboard (noLegal).
        WearDocEntry(
            key = "wearTouristDayHikePreset",
            layout = "wear_other_settings",
            kind = "TOGGLE_ROW",
            titleEn = "Tourist: Day hike preset",
            titleRu = "Турист: пресет «Дневной поход»",
            titleUk = "Турист: пресет «Денний похід»"
        ),
        // S3558: the watch face buttons, chosen only in the companion window's own group and published to
        // the watch face by themselves. Phone-owned, so they are not WearSettingsRegistry entries - the
        // watch has no row for them - but the owner sets them here, which is what this reference lists.
        WearDocEntry(
            key = "wearFaceSlot1",
            layout = "wear_face_slots_settings",
            kind = "RADIO_GROUP",
            titleEn = "Left outer button",
            titleRu = "Левая внешняя кнопка",
            titleUk = "Ліва зовнішня кнопка"
        ),
        WearDocEntry(
            key = "wearFaceSlot2",
            layout = "wear_face_slots_settings",
            kind = "RADIO_GROUP",
            titleEn = "Left inner button",
            titleRu = "Левая внутренняя кнопка",
            titleUk = "Ліва внутрішня кнопка"
        ),
        WearDocEntry(
            key = "wearFaceSlot3",
            layout = "wear_face_slots_settings",
            kind = "RADIO_GROUP",
            titleEn = "Right inner button",
            titleRu = "Правая внутренняя кнопка",
            titleUk = "Права внутрішня кнопка"
        ),
        WearDocEntry(
            key = "wearFaceSlot4",
            layout = "wear_face_slots_settings",
            kind = "RADIO_GROUP",
            titleEn = "Right outer button",
            titleRu = "Правая внешняя кнопка",
            titleUk = "Права зовнішня кнопка"
        ),
        WearDocEntry(
            key = "wearFaceSlot5",
            layout = "wear_face_slots_settings",
            kind = "RADIO_GROUP",
            titleEn = "Top left button",
            titleRu = "Верхняя левая кнопка",
            titleUk = "Верхня ліва кнопка"
        ),
        WearDocEntry(
            key = "wearFaceSlot6",
            layout = "wear_face_slots_settings",
            kind = "RADIO_GROUP",
            titleEn = "Top right button",
            titleRu = "Верхняя правая кнопка",
            titleUk = "Верхня права кнопка"
        )
    )
}
