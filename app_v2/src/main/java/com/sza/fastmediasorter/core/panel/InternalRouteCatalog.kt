package com.sza.fastmediasorter.core.panel

import android.content.Context
import android.content.Intent
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.ui.exchange.ExchangeClipboardActivity
import com.sza.fastmediasorter.ui.search.UnifiedSearchActivity
import com.sza.fastmediasorter.ui.settings.SettingsActivity
import com.sza.fastmediasorter.ui.wear.WatchListenLaunchActivity

/**
 * Static descriptor table of our own launchable features offered in the app-launch panel
 * (strategic S0663 §5.1.B). Each entry pairs a stable route key with the label/icon the matching
 * widget already uses and a reference to its intent builder in [AppLaunchPanelRouteIntents]. No
 * availability logic lives here - that is [com.sza.fastmediasorter.domain.usecase.panel.ResolvePanelRouteAvailabilityUseCase].
 */
object InternalRouteCatalog {

    /**
     * One feature route. [intent] reuses the widget entry point; [settingsIntent] (non-null only for
     * routes with a runtime on/off toggle, e.g. the game) is used when the feature is compiled in but
     * disabled by a setting, so the tile opens the relevant setting instead of dead-launching (§6.1).
     *
     * [captionRes] (S5068) is the wording a launcher cell or quick-launch tile draws when [labelRes] cannot wrap into
     * the cell's two caption lines. It stays null where the label already fits, so the shared label
     * remains the one wording; it must read as the route's whole name, because nothing else is spoken.
     */
    data class Route(
        val key: String,
        @StringRes val labelRes: Int,
        @DrawableRes val iconRes: Int,
        val intent: (Context) -> Intent,
        val settingsIntent: ((Context) -> Intent)? = null,
        @StringRes val captionRes: Int? = null,
    )

    // S1103: launch the quick-access panel overlay from a launcher cell.
    const val KEY_APP_LAUNCH_PANEL = "app_launch_panel"
    const val KEY_ALL_APPS = "all_apps"
    const val KEY_CALCULATOR = "calculator"

    // S1411: a built-in stopwatch present wherever the calculator is present.
    const val KEY_STOPWATCH = "stopwatch"
    const val KEY_NETWORK_MONITOR = "network_monitor"
    const val KEY_GAME = "game"
    const val KEY_OCR = "ocr"
    const val KEY_STREAMS = "streams"
    const val KEY_FAVORITES = "favorites"
    const val KEY_UNIFIED_SEARCH = "unified_search"
    const val KEY_BROADCAST = "broadcast"
    const val KEY_QUICK_CAMERA = "quick_camera"
    const val KEY_QUICK_VOICE = "quick_voice"
    const val KEY_SCREEN_RECORDING = "screen_recording"
    const val KEY_LINK_DOWNLOAD = "link_download"

    // S1796: the screen itself used as a lamp - a program like its neighbours, with its own toggle.
    const val KEY_FRONT_FLASHLIGHT = "front_flashlight"
    const val KEY_PHYSICAL_FLASHLIGHT = "physical_flashlight"

    // S2516: torch and screen lit together behind a lock only a hardware key opens.
    const val KEY_WATER_FLASHLIGHT = "water_flashlight"

    // S3216: siren and strobe on the Morse SOS cadence, and the same signal on the paired watch. The
    // key is spelled to match `WearAppId.SOS.canonicalKey`, which is what lets one saved key address
    // the program on either device.
    const val KEY_SOS = "sos"

    // S2211: black screen as an autonomous sub-program.
    const val KEY_BLACK_SCREEN = "black_screen"

    // S1924: the front camera shown as a mirror, lit by the window around it.
    const val KEY_MIRROR = "mirror"

    // S1733: system information as a program of its own, reachable without going into settings.
    const val KEY_SYSTEM_INFO = "system_info"

    // S2922: Tourist dashboard sub-program - real-time telemetry and navigation tiles.
    const val KEY_TOURIST_INFO = "tourist_info"

    // S4568: notes as a sub-program of their own instead of an action buried in a resource's menu.
    const val KEY_NOTES = "notes"
    const val KEY_FEEDBACK = "feedback"
    const val KEY_TICKET_COMPOSER = "ticket_composer"
    const val KEY_WEAR_COMPANION = "wear_companion"

    // S2881: two routes, not one - a registry entry resolves to exactly one intent, so the plain and
    // the record variant cannot share an entry and still appear as two items on the non-widget surfaces.
    const val KEY_WATCH_LISTEN = "watch_listen"
    const val KEY_WATCH_LISTEN_RECORD = "watch_listen_record"

    // S4226: the clipboard on the exchange server - two routes, one per direction, for the S2881 reason.
    const val KEY_CLIPBOARD_SEND = "exchange_clipboard_send"
    const val KEY_CLIPBOARD_GET = "exchange_clipboard_get"
    const val KEY_FILLER = "storage_filler"

    // S0978: the camera/video gesture actions that already have a Context-generic trampoline, offered
    // as panel routes too (labels reused from the left-edge gesture picker so wording never drifts).
    const val KEY_TAKE_PHOTO_SEND_TO = "take_photo_send_to"
    const val KEY_TAKE_PHOTO_EDIT = "take_photo_edit"
    const val KEY_TAKE_PHOTO_OCR_TRANSLATE = "take_photo_ocr_translate"
    const val KEY_START_VIDEO_RECORDING = "start_video_recording"

    // S1170: the destinations the mechanical home-screen widgets fire that no route covered yet, so a
    // launcher desktop cell can express the same tap. Label and icon are taken from the matching
    // HomeWidgetCatalog entry rather than minted fresh - the two surfaces must never word it differently.
    const val KEY_CAMERA_PHOTOS = "camera_photos"
    const val KEY_CAMERA_LAUNCH = "camera_launch"
    const val KEY_CONTINUE_READING = "continue_reading"
    const val KEY_RANDOM_MUSIC = "random_music"
    const val KEY_SCHEDULED_TASKS = "scheduled_tasks"
    const val KEY_AUTO_SORT_RULES = "auto_sort_rules"

    private val routes: List<Route> = listOf(
        Route(
            key = KEY_ALL_APPS,
            labelRes = R.string.launcher_action_all_apps,
            iconRes = R.drawable.ic_apps,
            intent = AppLaunchPanelRouteIntents::allApps,
        ),
        Route(
            key = KEY_APP_LAUNCH_PANEL,
            labelRes = R.string.app_launch_panel_route_launch_panel,
            iconRes = R.drawable.ic_quick_launch,
            intent = AppLaunchPanelRouteIntents::appLaunchPanel,
            captionRes = R.string.launcher_cell_caption_app_launch_panel,
        ),
        Route(
            key = KEY_CALCULATOR,
            labelRes = R.string.app_launch_panel_route_calculator,
            iconRes = R.drawable.ic_calculator,
            intent = AppLaunchPanelRouteIntents::calculator,
            settingsIntent = AppLaunchPanelRouteIntents::calculatorSettings,
        ),
        // S1411: label reused from the screen's own title, the way the network monitor and system
        // information reuse theirs - two wordings for one program drift apart.
        Route(
            key = KEY_STOPWATCH,
            labelRes = R.string.stopwatch_title,
            iconRes = R.drawable.ic_stopwatch,
            intent = AppLaunchPanelRouteIntents::stopwatch,
            settingsIntent = AppLaunchPanelRouteIntents::stopwatchSettings,
        ),
        Route(
            key = KEY_NETWORK_MONITOR,
            labelRes = R.string.network_monitor_title,
            iconRes = R.drawable.ic_network_monitor,
            intent = AppLaunchPanelRouteIntents::networkMonitor,
            settingsIntent = AppLaunchPanelRouteIntents::networkMonitorSettings,
        ),
        Route(
            key = KEY_GAME,
            labelRes = R.string.app_launch_panel_route_game,
            iconRes = R.drawable.ic_game_kryvavitsa,
            intent = AppLaunchPanelRouteIntents::game,
            settingsIntent = { com.sza.fastmediasorter.core.game.GameLaunchIntents.settingsGameToggle(it) },
        ),
        // S1733: label reused from the settings dialog rather than minted fresh, the way the network
        // monitor reuses its own title - two wordings for one program drift apart.
        Route(
            key = KEY_SYSTEM_INFO,
            labelRes = R.string.settings_system_info_title,
            iconRes = R.drawable.ic_info,
            intent = AppLaunchPanelRouteIntents::systemInfo,
            settingsIntent = AppLaunchPanelRouteIntents::systemInfoSettings,
        ),
        // S2922: Tourist dashboard sub-program.
        Route(
            key = KEY_TOURIST_INFO,
            labelRes = R.string.tourist_info_title,
            iconRes = R.drawable.ic_tourist,
            intent = AppLaunchPanelRouteIntents::touristInfo,
            settingsIntent = AppLaunchPanelRouteIntents::touristSettings,
        ),
        Route(
            key = KEY_NOTES,
            labelRes = R.string.notes_title,
            iconRes = R.drawable.ic_send_note,
            intent = AppLaunchPanelRouteIntents::notes,
            settingsIntent = AppLaunchPanelRouteIntents::notesSettings,
        ),
        Route(
            key = KEY_FEEDBACK,
            labelRes = R.string.feedback_title,
            iconRes = R.drawable.ic_send_plane,
            intent = AppLaunchPanelRouteIntents::feedback,
            settingsIntent = AppLaunchPanelRouteIntents::feedbackSettings,
        ),
        // S4974: label and toolbar icon reused from TicketComposerActivity so wording and glyph stay in sync.
        Route(
            key = KEY_TICKET_COMPOSER,
            labelRes = R.string.ticket_inbox_row_title,
            iconRes = R.drawable.ic_send_plane,
            intent = AppLaunchPanelRouteIntents::ticketComposer,
        ),
        // S1883: label reused from the button that has always opened the companion, for the same reason
        // system information reuses its settings string - two wordings for one program drift apart.
        Route(
            key = KEY_WEAR_COMPANION,
            labelRes = R.string.wear_companion,
            iconRes = R.drawable.ic_watch,
            intent = AppLaunchPanelRouteIntents::wearCompanion,
            settingsIntent = AppLaunchPanelRouteIntents::wearCompanionSettings,
        ),
        // S2881: the listen calls stand beside the companion they extend, and read the watch icon
        // like it; the record variant takes the microphone, because recording is what separates it.
        // Their rows are the one place this catalog names an activity directly: the trampoline's own
        // createIntent already carries the NEW_TASK flag, and the intents builder object sat at its
        // TooManyFunctions ceiling.
        Route(
            key = KEY_WATCH_LISTEN,
            labelRes = R.string.watch_listen_label,
            iconRes = R.drawable.ic_watch_listen,
            intent = { WatchListenLaunchActivity.createIntent(it, record = false) },
        ),
        Route(
            key = KEY_WATCH_LISTEN_RECORD,
            labelRes = R.string.watch_listen_record_label,
            iconRes = R.drawable.ic_watch_listen_record,
            intent = { WatchListenLaunchActivity.createIntent(it, record = true) },
        ),
        // S4226: both open the translucent clipboard window, which reads the clip on focus; it names the
        // activity directly for the reason the watch-listen rows above give.
        Route(
            key = KEY_CLIPBOARD_SEND,
            labelRes = R.string.exchange_clipboard_send_label,
            iconRes = R.drawable.ic_clipboard_send_server,
            intent = { ExchangeClipboardActivity.createIntent(it, send = true) },
            captionRes = R.string.launcher_cell_caption_clipboard_send,
        ),
        Route(
            key = KEY_CLIPBOARD_GET,
            labelRes = R.string.exchange_clipboard_get_label,
            iconRes = R.drawable.ic_clipboard_get_server,
            intent = { ExchangeClipboardActivity.createIntent(it, send = false) },
            captionRes = R.string.launcher_cell_caption_clipboard_get,
        ),
        Route(
            key = KEY_FILLER,
            labelRes = R.string.filler_title,
            iconRes = R.drawable.ic_storage,
            intent = AppLaunchPanelRouteIntents::filler,
            // S4542: built inline because the route-intents object sits at its TooManyFunctions ceiling;
            // NEW_TASK matches the panel flags, since a tile may fire from outside any activity task.
            settingsIntent = {
                SettingsActivity.openProgramsSectionIntent(it).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
        ),
        // S1736 §6.7, owner ruling 2026-09-05: this is the one pair where the menu's wording wins over
        // the route's - the route said "Photo OCR translate", which is jargon and worse Russian than the
        // settings title every other surface already shows.
        Route(
            key = KEY_OCR,
            labelRes = R.string.setting_camera_ocr_translation_title,
            iconRes = R.drawable.ic_camera_ocr_translate,
            intent = AppLaunchPanelRouteIntents::ocr,
            captionRes = R.string.launcher_cell_caption_ocr,
        ),
        Route(
            key = KEY_STREAMS,
            labelRes = R.string.app_launch_panel_route_streams,
            iconRes = R.drawable.ic_stream,
            intent = AppLaunchPanelRouteIntents::streams,
        ),
        Route(
            key = KEY_FAVORITES,
            labelRes = R.string.app_launch_panel_route_favorites,
            iconRes = R.drawable.ic_resource_favorites,
            intent = AppLaunchPanelRouteIntents::favorites,
        ),
        Route(
            key = KEY_UNIFIED_SEARCH,
            labelRes = R.string.unified_search_title,
            iconRes = R.drawable.ic_search,
            intent = UnifiedSearchActivity::createShortcutIntent,
        ),
        Route(
            key = KEY_BROADCAST,
            labelRes = R.string.broadcast_menu_label,
            iconRes = R.drawable.ic_live_broadcast,
            intent = AppLaunchPanelRouteIntents::broadcast,
            settingsIntent = AppLaunchPanelRouteIntents::broadcastSettings,
        ),
        // S0912: the four routes below reuse the exact label/icon the Programs-and-Scenarios main-menu
        // entry already uses for the same feature, so the panel picker never drifts from that wording.
        Route(
            key = KEY_QUICK_CAMERA,
            labelRes = R.string.widget_camera_quick_capture_label,
            iconRes = R.drawable.ic_camera_capture,
            intent = AppLaunchPanelRouteIntents::quickCamera,
        ),
        Route(
            key = KEY_QUICK_VOICE,
            labelRes = R.string.quick_voice_menu_label,
            iconRes = R.drawable.ic_microphone,
            intent = AppLaunchPanelRouteIntents::quickVoice,
        ),
        Route(
            key = KEY_SCREEN_RECORDING,
            labelRes = R.string.screen_recording_menu_label,
            iconRes = R.drawable.ic_display,
            intent = AppLaunchPanelRouteIntents::screenRecording,
        ),
        Route(
            key = KEY_LINK_DOWNLOAD,
            labelRes = R.string.download_by_link_menu_label,
            iconRes = R.drawable.ic_cloud_download,
            intent = AppLaunchPanelRouteIntents::linkDownload,
            captionRes = R.string.launcher_cell_caption_link_download,
        ),
        Route(
            key = KEY_FRONT_FLASHLIGHT,
            labelRes = R.string.front_flashlight_title,
            iconRes = R.drawable.ic_front_flashlight,
            intent = AppLaunchPanelRouteIntents::frontFlashlight,
            settingsIntent = AppLaunchPanelRouteIntents::frontFlashlightSettings,
        ),
        Route(
            key = KEY_PHYSICAL_FLASHLIGHT,
            labelRes = R.string.physical_flashlight_title,
            iconRes = R.drawable.ic_camera_flash_on,
            intent = AppLaunchPanelRouteIntents::physicalFlashlight,
        ),
        Route(
            key = KEY_WATER_FLASHLIGHT,
            labelRes = R.string.water_flashlight_title,
            iconRes = R.drawable.ic_water_flashlight,
            intent = AppLaunchPanelRouteIntents::waterFlashlight,
            settingsIntent = AppLaunchPanelRouteIntents::frontFlashlightSettings,
        ),
        // S3216: label reused from the screen's own title, the way the water flashlight reuses its own -
        // two wordings for one program drift apart. Its switch is on the Operations tab beside the
        // lights, so a disabled route opens that tab exactly as the calculator's does.
        Route(
            key = KEY_SOS,
            labelRes = R.string.sos_title,
            iconRes = R.drawable.ic_sos,
            intent = AppLaunchPanelRouteIntents::sos,
            settingsIntent = AppLaunchPanelRouteIntents::frontFlashlightSettings,
            captionRes = R.string.launcher_cell_caption_sos,
        ),
        Route(
            key = KEY_BLACK_SCREEN,
            labelRes = R.string.launcher_action_black_screen,
            iconRes = R.drawable.ic_black_screen,
            intent = AppLaunchPanelRouteIntents::blackScreen,
        ),
        Route(
            key = KEY_MIRROR,
            labelRes = R.string.mirror_title,
            iconRes = R.drawable.ic_mirror,
            intent = AppLaunchPanelRouteIntents::mirror,
            settingsIntent = AppLaunchPanelRouteIntents::mirrorSettings,
        ),
        // S0978: camera/video gesture actions with an existing standalone trampoline. Labels reuse the
        // left-edge gesture picker's own strings; order follows the ScreenshotGestureAction enum order.
        Route(
            key = KEY_TAKE_PHOTO_SEND_TO,
            labelRes = R.string.screenshot_gesture_action_take_photo_send_to,
            iconRes = R.drawable.ic_send_plane,
            intent = AppLaunchPanelRouteIntents::takePhotoSendTo,
            captionRes = R.string.launcher_cell_caption_take_photo_send_to,
        ),
        Route(
            key = KEY_TAKE_PHOTO_EDIT,
            labelRes = R.string.screenshot_gesture_action_take_photo_edit,
            iconRes = R.drawable.ic_edit,
            intent = AppLaunchPanelRouteIntents::takePhotoEdit,
            captionRes = R.string.launcher_cell_caption_take_photo_edit,
        ),
        Route(
            key = KEY_TAKE_PHOTO_OCR_TRANSLATE,
            labelRes = R.string.screenshot_gesture_action_take_photo_ocr_translate,
            iconRes = R.drawable.ic_camera_ocr_translate,
            intent = AppLaunchPanelRouteIntents::takePhotoOcrTranslate,
            captionRes = R.string.launcher_cell_caption_take_photo_ocr_translate,
        ),
        Route(
            key = KEY_START_VIDEO_RECORDING,
            labelRes = R.string.screenshot_gesture_action_start_video_recording,
            iconRes = R.drawable.ic_video,
            intent = AppLaunchPanelRouteIntents::startVideoRecording,
        ),
        // S1170: label and icon are the widget picker's own, so the desktop cell, the picker row and the
        // Android-home widget all read the same. No new string keys are minted for these five.
        Route(
            key = KEY_CAMERA_PHOTOS,
            labelRes = R.string.widget_camera_photos_label,
            iconRes = R.drawable.ic_widget_camera_photos,
            intent = AppLaunchPanelRouteIntents::cameraPhotos,
        ),
        Route(
            key = KEY_CAMERA_LAUNCH,
            labelRes = R.string.widget_camera_launch_label,
            iconRes = R.drawable.ic_widget_camera_launch_accent,
            intent = AppLaunchPanelRouteIntents::cameraLaunch,
        ),
        Route(
            key = KEY_CONTINUE_READING,
            labelRes = R.string.widget_continue_reading_label,
            iconRes = R.drawable.ic_widget_continue_reading,
            intent = AppLaunchPanelRouteIntents::continueReading,
        ),
        Route(
            key = KEY_RANDOM_MUSIC,
            labelRes = R.string.widget_random_music_label,
            iconRes = R.drawable.ic_widget_random_music,
            intent = AppLaunchPanelRouteIntents::randomMusic,
        ),
        Route(
            key = KEY_SCHEDULED_TASKS,
            labelRes = R.string.widget_scheduled_tasks_label,
            iconRes = R.drawable.ic_widget_scheduled_tasks,
            intent = AppLaunchPanelRouteIntents::scheduledTasks,
        ),
        Route(
            key = KEY_AUTO_SORT_RULES,
            labelRes = R.string.auto_sort_rules_title,
            iconRes = R.drawable.ic_sort,
            intent = AppLaunchPanelRouteIntents::autoSortRules,
            captionRes = R.string.launcher_cell_caption_auto_sort_rules,
        ),
    )

    fun all(): List<Route> = routes

    fun byKey(key: String): Route? = routes.firstOrNull { it.key == key }
}
