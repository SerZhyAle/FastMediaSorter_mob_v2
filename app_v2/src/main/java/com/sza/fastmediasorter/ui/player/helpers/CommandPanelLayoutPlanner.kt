package com.sza.fastmediasorter.ui.player.helpers

import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.domain.model.DisplayMode
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.ui.player.PlayerViewModel

// S0238: VR-entry button visibility - open for video and pixel-media (image, gif).
// Audio / docs / text / pdf / epub do not benefit from VR.
private val VR_BUTTON_MEDIA_TYPES = setOf(MediaType.VIDEO, MediaType.IMAGE, MediaType.GIF)

// Touch-only image editing commands hidden on TV hardware and TV / media box profiles.
private val TV_HIDDEN_IMAGE_COMMANDS = setOf(
    CommandPanelLayoutPlanner.PlayerCommand.CROP,
    CommandPanelLayoutPlanner.PlayerCommand.CROP_TO_FILE,
    CommandPanelLayoutPlanner.PlayerCommand.COMPRESS_COPY,
    CommandPanelLayoutPlanner.PlayerCommand.DRAW_OVERLAY,
    CommandPanelLayoutPlanner.PlayerCommand.EDIT,
)

// S0995: overflow-only priority for ROTATE_CONTENT, one step below DRAW_OVERLAY(650). Named (not a
// bare literal) so the newest entry passes the detekt MagicNumber gate; the pre-existing entries'
// literal priorities are already covered by the detekt baseline.
private const val ROTATE_CONTENT_PRIORITY = 660
private const val FILE_GRID_PRIORITY = 670
private const val FILE_LIST_PRIORITY = 680
private const val FILE_NUMBER_PRIORITY = 690
private const val FRAME_FORWARD_PRIORITY = 700
private const val FRAME_BACK_PRIORITY = 710
private const val AB_LOOP_PRIORITY = 720

// S1364: the counter-clockwise twin sits immediately after its forward partner so the two always
// render adjacently in the sorted overflow list.
private const val ROTATE_CONTENT_CCW_PRIORITY = 670
private const val COMPARE_WITH_NEXT_PRIORITY = 492

// S4325: lowest-priority overflow-only command so Help always renders at the bottom of the menu. It has to
// stay above the highest overflow-only priority (AB_LOOP_PRIORITY), or a newer command sorts under it.
private const val HELP_PRIORITY = 730

// S1474: "about this channel", one past INFO(495) so the window reads directly under the file details
// wherever both are offered. Top-level like the two above, and necessarily so: an enum entry is
// constructed before its own companion object exists, so the constant cannot live there.
private const val STREAM_INFO_PRIORITY = 496

// S4866: the swipe font-size pair as menu entries, between READER_SETTINGS(530) and READ_ALOUD(540) so the
// three text-reading controls stay adjacent without renumbering either neighbour.
private const val TEXT_ZOOM_IN_PRIORITY = 532
private const val TEXT_ZOOM_OUT_PRIORITY = 534

// S1451: named rather than left a bare literal because S1406 froze this one finding in the detekt
// baseline without re-seeding the ID snapshot, so the two control files disagreed and the absorption
// gate failed on it. Its neighbours 392/394 stay literal: their findings sit in BOTH control files
// as long-settled debt, which is the accepted state for entries that predate the naming convention.
private const val OFFICE_TEXT_SETTINGS_PRIORITY = 393
private const val RECOGNIZE_TRANSLATE_IMAGE_PRIORITY = 401
private const val TRIM_CLIP_PRIORITY = 236
private const val SLIDESHOW_SETTINGS_PRIORITY = 65

/**
 * Priority-driven portrait layout planner for the player command panel center group.
 *
 * Determines which commands appear directly on the command bar versus in the
 * overflow (three-dots) menu for portrait orientation. Only center-group adaptive
 * commands participate in the plan.
 *
 * Fixed button groups are NOT subject to adaptive width planning:
 *   - Back (left anchor)
 *   - Previous, Next (right anchor - always visible)
 */
class CommandPanelLayoutPlanner(
    private val mediaCapabilities: MediaCapabilities,
    private val allowImageTranslate: () -> Boolean = { false },
) {

    /**
     * Every command that participates in adaptive portrait layout planning.
     *
     * Priority: lower number = shown on bar first (highest priority stays on bar longest).
     * [barCapable] = has a dedicated command-bar view; [menuItemId] = overflow menu item.
     * [titleResId] = string resource for menu title.
     * [iconResId]  = drawable resource for menu icon; 0 means the icon is set dynamically.
     */
    @Suppress("unused") // entries are resolved at runtime via their properties
    enum class PlayerCommand(
        val priority: Int,
        val menuItemId: Int,
        val barCapable: Boolean,
        val titleResId: Int,
        val iconResId: Int
    ) {
        // ── Group 1 : high-priority adaptive commands (priorities 10-70) ──────────
        // Lowest priority numbers = first on bar (leftmost), last to overflow.
        // Previous/Next are fixed right anchors - not in this group.

        DELETE(10, R.id.menu_delete, true, R.string.delete, R.drawable.ic_delete),
        FAVORITE(20, R.id.menu_favorite, true, R.string.favorite, R.drawable.ic_star_outline),

        // S0459: unified «Send to..» menu. Overflow-only (barCapable = false): it has no dedicated
        // command-bar view (CommandPanelController.barViewForCommand returns null for it), so it must
        // render as the native nested submenu in the ⋯ overflow (ADR-2). Marking it barCapable routed
        // it into the bar-slot set where, lacking a view, it silently vanished in BOTH orientations -
        // portrait (planLayout puts priority-25 on the bar, then barViewForCommand(SEND_TO)?.isVisible
        // is a no-op on null) and landscape (the overflow filter `!barCapable` drops it). Priority 25
        // keeps it at the top of the overflow list.
        // Replaces the player's ad-hoc SHARE/Telegram/Lens/Keep-text commands (consolidated in Phase 05).
        SEND_TO(25, R.id.menu_send_to, false, R.string.share_to_menu_title, R.drawable.ic_send_plane),

        // S0459: SHARE / GOOGLE_LENS_IMAGE are no longer emitted on the player panel (the unified
        // SEND_TO covers Share), but the enum entries stay because CommandPanelController.barViewForCommand
        // still maps them to the live btnShareCmd / btnGoogleLensImageCmd standalone-host views (the in-app
        // player's own Lens button). The Browse per-file Lens item was folded into the unified «Send to..»
        // menu in Phase 08 (§11.7 audit); SEND_TO_TELEGRAM was removed in Phase 07 - both former Browse
        // consumers now route through the unified menu.
        SHARE(30, R.id.menu_share, true, R.string.share, R.drawable.ic_share),
        FULLSCREEN(50, R.id.menu_fullscreen, true, R.string.fullscreen_mode, R.drawable.ic_fullscreen),
        SLIDESHOW(60, R.id.menu_slideshow, true, R.string.slideshow, R.drawable.ic_slideshow),
        SLIDESHOW_SETTINGS(
            SLIDESHOW_SETTINGS_PRIORITY,
            R.id.menu_slideshow_settings,
            false,
            R.string.slideshow_settings,
            R.drawable.ic_settings,
        ),
        RANDOM(70, R.id.menu_random, true, R.string.random_file_description, R.drawable.ic_random_nav),
        FILE_GRID(FILE_GRID_PRIORITY, R.id.menu_file_grid, false, R.string.player_file_grid, R.drawable.ic_view_grid),
        FILE_LIST(FILE_LIST_PRIORITY, R.id.menu_file_list, false, R.string.player_file_list, R.drawable.ic_view_list),
        FILE_NUMBER(
            FILE_NUMBER_PRIORITY,
            R.id.menu_file_number,
            false,
            R.string.player_file_jump,
            R.drawable.ic_go_to_page
        ),
        FRAME_FORWARD(
            FRAME_FORWARD_PRIORITY,
            R.id.menu_frame_forward,
            false,
            R.string.player_frame_forward,
            R.drawable.ic_frame_forward
        ),
        FRAME_BACK(
            FRAME_BACK_PRIORITY,
            R.id.menu_frame_back,
            false,
            R.string.player_frame_back_unavailable,
            R.drawable.ic_frame_back
        ),
        AB_LOOP(
            AB_LOOP_PRIORITY,
            R.id.menu_ab_loop,
            false,
            R.string.player_loop_title,
            R.drawable.ic_repeat_one
        ),

        // ── Group 2 : current command-bar commands (priorities 200-499) ──────────────

        BLACK_SCREEN(195, R.id.menu_black_screen, true, R.string.black_screen_button_title, R.drawable.ic_black_screen),
        RENAME(200, R.id.menu_rename, true, R.string.rename, R.drawable.ic_rename),
        EDIT(
            210,
            R.id.menu_edit,
            true,
            R.string.menu_edit_adjust,
            R.drawable.ic_edit
        ),
        UNDO(220, R.id.menu_undo, true, R.string.undo, R.drawable.ic_undo),
        CAST(230, R.id.menu_cast, true, R.string.cast_to_chromecast, R.drawable.ic_cast),

        // Low-priority direct video action: show on command bar when space permits,
        // otherwise let adaptive portrait layout spill it to overflow.
        SAVE_FRAME(235, R.id.menu_save_frame, true, R.string.menu_save_frame, R.drawable.ic_save_frame),
        TRIM_CLIP(TRIM_CLIP_PRIORITY, R.id.menu_trim_clip, false, R.string.menu_trim_clip, R.drawable.ic_trim_clip),
        LYRICS(
            240,
            R.id.menu_lyrics,
            true,
            R.string.lyrics,
            R.drawable.ic_lyrics
        ),
        SEARCH_YOUTUBE_MUSIC(
            250,
            R.id.menu_search_youtube_music,
            true,
            R.string.search_in_youtube_music,
            R.drawable.ic_search
        ),

        // S0162: Rotation toggle - low-priority, shows on bar only when space permits
        ROTATION_TOGGLE(
            490,
            R.id.menu_rotation_toggle,
            true,
            R.string.menu_autorotate_screen_title,
            R.drawable.ic_screen_rotation
        ),

        // File details are useful but rarely urgent; keep them bar-capable only after
        // primary playback, navigation, and media actions have taken their slots.
        INFO(495, R.id.menu_info, true, R.string.file_information, R.drawable.ic_info),

        COMPARE_WITH_NEXT(
            COMPARE_WITH_NEXT_PRIORITY,
            R.id.menu_compare_with_next,
            false,
            R.string.compare_with_next,
            R.drawable.ic_compare_photos,
        ),

        // S1474: about the playing channel. Overflow-only by the owner's ruling of 2026-08-07
        // («Только в меню»), so no command-bar slot is ever taken from playback for it.
        STREAM_INFO(
            STREAM_INFO_PRIORITY,
            R.id.menu_stream_info,
            false,
            R.string.stream_info_menu_title,
            R.drawable.ic_info,
        ),

        // PDF
        SEARCH_PDF(260, R.id.menu_search, true, R.string.search, R.drawable.ic_search),

        // icon replaced asynchronously by LanguageBadgeDrawable
        TRANSLATE_PDF(270, R.id.menu_translate, true, R.string.translate, R.drawable.ic_translate),
        PDF_TEXT_SETTINGS(
            280,
            R.id.menu_text_settings,
            true,
            R.string.translation_settings,
            R.drawable.ic_text_settings
        ),
        OCR_PDF(290, R.id.menu_ocr, true, R.string.ocr_button_description, R.drawable.ic_ocr),
        GOOGLE_LENS_PDF(300, R.id.menu_google_lens, true, R.string.search_google_lens, R.drawable.ic_search),

        // TEXT
        SEARCH_TEXT(310, R.id.menu_search, true, R.string.search, R.drawable.ic_search),

        // Edit is the primary text action - rank it ahead of RENAME(200) so it reaches
        // the command bar before the less-frequent rename.
        EDIT_TEXT(
            199,
            R.id.menu_edit_text,
            true,
            R.string.menu_edit_file_text,
            R.drawable.ic_edit
        ),

        // icon replaced asynchronously
        TRANSLATE_TEXT(330, R.id.menu_translate, true, R.string.translate, R.drawable.ic_translate),
        TEXT_SETTINGS(340, R.id.menu_text_settings, true, R.string.translation_settings, R.drawable.ic_text_settings),

        // S1252: not R.string.copy - in the grouped Browse menu this renders one tap below the
        // file-level Copy, and both read the same word for different objects (the text vs the file).
        COPY_TEXT(
            350,
            R.id.menu_copy_text,
            true,
            R.string.copy_to_clipboard,
            R.drawable.ic_copy
        ),

        // EPUB
        SEARCH_EPUB(360, R.id.menu_search, true, R.string.search, R.drawable.ic_search),

        // icon replaced asynchronously
        TRANSLATE_EPUB(370, R.id.menu_translate, true, R.string.translate, R.drawable.ic_translate),
        EPUB_TEXT_SETTINGS(
            380,
            R.id.menu_text_settings,
            true,
            R.string.translation_settings,
            R.drawable.ic_text_settings
        ),
        OCR_EPUB(390, R.id.menu_ocr, true, R.string.ocr_button_description, R.drawable.ic_ocr),

        // OFFICE: overflow-only to avoid reusing text/PDF inline buttons with mismatched listeners.
        TRANSLATE_OFFICE(392, R.id.menu_translate, false, R.string.translate, R.drawable.ic_translate),

        // S1406: emitted ungated by isOffice, like the other *_TEXT_SETTINGS entries - this is the
        // dialog the user opens to turn translation back on, so gating it on the setting would
        // strand them. Office was the one type without it, which is why a hidden long-press on the
        // OCR row had to stand in for it.
        OFFICE_TEXT_SETTINGS(
            OFFICE_TEXT_SETTINGS_PRIORITY,
            R.id.menu_text_settings,
            false,
            R.string.translation_settings,
            R.drawable.ic_text_settings
        ),
        OCR_OFFICE(394, R.id.menu_ocr, false, R.string.ocr_button_description, R.drawable.ic_ocr),

        // IMAGE / GIF
        // icon replaced asynchronously
        TRANSLATE_IMAGE(400, R.id.menu_translate, true, R.string.recognize_translate_text, R.drawable.ic_translate),

        // Overflow-only photo entry when translation is not yet turned on globally, so users do not
        // have to guess to open settings and tap OK just to recognize or translate text on a photo.
        RECOGNIZE_TRANSLATE_IMAGE(
            RECOGNIZE_TRANSLATE_IMAGE_PRIORITY,
            R.id.menu_translate,
            false,
            R.string.recognize_translate_text,
            R.drawable.ic_translate
        ),
        IMAGE_TEXT_SETTINGS(
            410,
            R.id.menu_text_settings,
            true,
            R.string.translation_settings,
            R.drawable.ic_text_settings
        ),
        OCR_IMAGE(420, R.id.menu_ocr, true, R.string.ocr_button_description, R.drawable.ic_ocr),
        GOOGLE_LENS_IMAGE(430, R.id.menu_google_lens, true, R.string.search_google_lens, R.drawable.ic_search),

        // ── Group 3 : overflow-only commands (priorities 500-699) ───────────────────

        SLEEP_TIMER(500, R.id.menu_sleep_timer, true, R.string.menu_sleep_timer, R.drawable.ic_sleep_timer),
        REOPEN_ENCODING(
            510,
            R.id.menu_reopen_encoding,
            false,
            R.string.reopen_with_encoding,
            R.drawable.ic_refresh
        ),
        TOGGLE_MARKDOWN(
            520,
            R.id.menu_toggle_markdown,
            false,
            R.string.toggle_markdown,
            R.drawable.ic_document
        ),
        READER_SETTINGS(
            530,
            R.id.menu_reader_settings,
            false,
            R.string.reader_settings,
            R.drawable.ic_settings
        ),
        TEXT_ZOOM_IN(
            TEXT_ZOOM_IN_PRIORITY,
            R.id.menu_text_zoom_in,
            false,
            R.string.zoom_in,
            R.drawable.ic_zoom_in
        ),
        TEXT_ZOOM_OUT(
            TEXT_ZOOM_OUT_PRIORITY,
            R.id.menu_text_zoom_out,
            false,
            R.string.zoom_out,
            R.drawable.ic_zoom_out
        ),
        READ_ALOUD(540, R.id.menu_read_aloud, false, R.string.read_aloud, R.drawable.ic_read_aloud),
        PDF_SCROLL_MODE(550, R.id.menu_pdf_scroll_mode, false, R.string.pdf_scroll_mode, R.drawable.ic_view_list),
        PDF_COLOR_MODE(560, R.id.menu_pdf_color_mode, false, R.string.pdf_night_mode, R.drawable.ic_night_mode),
        PDF_THUMBNAILS(570, R.id.menu_pdf_thumbnails, false, R.string.pdf_thumbnails, R.drawable.ic_view_list),
        EPUB_READER_SETTINGS(
            580,
            R.id.menu_epub_reader_settings,
            false,
            R.string.epub_reader_settings,
            R.drawable.ic_settings
        ),
        EPUB_SEARCH_ALL(
            590,
            R.id.menu_epub_search_all,
            false,
            R.string.epub_search_all_chapters,
            R.drawable.ic_search
        ),

        // Low-priority bar-capable command: appears on bar only when all higher-priority
        // commands fit and space remains; otherwise spills to overflow (⋯ menu).
        PRINT(600, R.id.menu_print, true, R.string.menu_print, R.drawable.ic_print),
        OPEN_IN_VR(605, R.id.menu_open_in_vr, false, R.string.player_vr_overflow_open, R.drawable.ic_vr_headset),

        // S0028: multi-window - overflow-only; shown only when VR+setting allows it
        OPEN_IN_SEPARATE_WINDOW(
            610,
            R.id.menu_open_in_separate_window,
            true,
            R.string.action_open_in_separate_window,
            R.drawable.ic_open_in_browse
        ),

        // S0106: Image crop & compress (IMAGE only - static formats JPEG/PNG/WebP)
        // S0217: bar-capable; inline when planner has room, otherwise spills to overflow.
        CROP(620, R.id.menu_crop, true, R.string.menu_crop, R.drawable.ic_crop),
        CROP_TO_FILE(630, R.id.menu_crop_to_file, true, R.string.menu_crop_to_file, R.drawable.ic_crop_to_file),
        COMPRESS_COPY(640, R.id.menu_compress_copy, true, R.string.menu_compress_copy, R.drawable.ic_compress),

        // S0107: Draw overlay - annotate static images (IMAGE only, not GIF/APNG)
        DRAW_OVERLAY(650, R.id.menu_draw_overlay, true, R.string.menu_draw_overlay, R.drawable.ic_draw_overlay),

        // S0995: manual 90° visual frame rotation (image + video). Overflow-only (barCapable = false),
        // lowest priority so it never displaces a primary action onto the bar. Distinct from
        // ROTATION_TOGGLE (screen sensor) and from destructive file rotation.
        ROTATE_CONTENT(
            ROTATE_CONTENT_PRIORITY,
            R.id.menu_rotate_content,
            false,
            R.string.rotate_content_90_title,
            R.drawable.ic_rotate_90
        ),

        // S1364: reverse of ROTATE_CONTENT, same guard and same overflow-only treatment.
        ROTATE_CONTENT_CCW(
            ROTATE_CONTENT_CCW_PRIORITY,
            R.id.menu_rotate_content_ccw,
            false,
            R.string.rotate_content_ccw_title,
            R.drawable.ic_rotate_90_ccw
        ),

        // S4325: in-app player help page (CONTEXT-HELP rule 3). Overflow-only at the bottom of the
        // menu so phones without a hardware F1 key have a touch route to player help in every state.
        HELP(
            HELP_PRIORITY,
            R.id.menu_help,
            false,
            R.string.help,
            R.drawable.ic_help_outline
        );

        companion object {
            /**
             * S1365: [EDIT] dispatches by media type - playback control for video and audio, the PDF
             * export sheet for PDF, the image correction dialog for stills - so no single [titleResId]
             * describes it. Every surface that renders this command resolves its label here, so the
             * next wording change lands in one place instead of three.
             */
            fun editTitleResFor(type: MediaType?): Int {
                val titleRes = when (type) {
                    MediaType.VIDEO, MediaType.AUDIO -> R.string.control
                    MediaType.PDF -> R.string.pdf_edit_title
                    else -> R.string.menu_edit_adjust
                }
                return titleRes
            }
        }
    }

    data class LayoutResult(
        val barCommands: List<PlayerCommand>,
        val overflowCommands: List<PlayerCommand>,
        val showOverflowButton: Boolean
    )

    /** Supplied by [CommandPanelAvailabilityUpdater] so watched exchange broadcasts show CAST without Wi-Fi. */
    var isExchangeBroadcastCastAvailableProvider: (String) -> Boolean = { false }

    /**
     * S0631's owner-approved subset for a playing channel, extracted from [buildActiveCommands] so that
     * function stays inside its length budget. S4325 adds [PlayerCommand.HELP] at the bottom.
     */
    private fun liveVideoStreamCommands(
        state: PlayerViewModel.PlayerState,
        isWifiConnected: Boolean,
    ): List<PlayerCommand> = buildList {
        val allowExchangeBroadcastCast =
            state.currentFile?.path?.let(isExchangeBroadcastCastAvailableProvider) == true
        add(PlayerCommand.SEND_TO)
        add(PlayerCommand.FULLSCREEN)
        add(PlayerCommand.EDIT)
        add(PlayerCommand.SAVE_FRAME)
        add(PlayerCommand.TRIM_CLIP)
        add(PlayerCommand.INFO)
        add(PlayerCommand.STREAM_INFO)
        if (state.showRotationToggle) add(PlayerCommand.ROTATION_TOGGLE)
        if (allowExchangeBroadcastCast || (mediaCapabilities.supportsCast && isWifiConnected)) {
            add(PlayerCommand.CAST)
        }
        add(PlayerCommand.HELP)
    }.sortedBy { it.priority }

    /**
     * Build the ordered list of adaptive commands that are currently active for this
     * [state]. Overflow-only commands are always included when their conditions are met.
     *
     * @param canWrite        Whether the current resource is writable.
     * @param canRead         Whether the current resource is readable.
     * @param isWifiConnected Whether a Wi-Fi connection is currently available.
     * @param showFavorite    Whether the Favorite button should be included (async setting).
     * @param showRandom      Whether the Random navigation button should be included.
     */
    private fun videoKeyboardCommands(type: MediaType): List<PlayerCommand> =
        if (type == MediaType.VIDEO) {
            listOf(PlayerCommand.FRAME_FORWARD, PlayerCommand.FRAME_BACK, PlayerCommand.AB_LOOP)
        } else {
            emptyList()
        }

    fun buildActiveCommands(
        state: PlayerViewModel.PlayerState,
        canWrite: Boolean,
        canRead: Boolean,
        isWifiConnected: Boolean,
        showFavorite: Boolean = true,
        showRandom: Boolean = false,
        allowSeparateWindow: Boolean = false,
        allowVrLaunch: Boolean = false,
    ): List<PlayerCommand> {
        val file = state.currentFile ?: return emptyList()

        // S0631: live video stream profile. A stream is not a managed file, so delete/rename/edit-file/
        // copy/move/slideshow/favorite/sleep-timer etc. are inapplicable and hidden. Return only the
        // owner-approved subset, regardless of nominal writability. EDIT routes to the video control
        // dialog (PlayerCommandPanelCallbackImpl.onEditClicked VIDEO); SEND_TO shares the stream link
        // (Phase 03). PiP is a separate overlay button, not a command-panel item.
        if (state.isLiveVideoStream) {
            return liveVideoStreamCommands(state, isWifiConnected)
        }

        val isImage = file.type == MediaType.IMAGE || file.type == MediaType.GIF
        val isVideo = file.type == MediaType.VIDEO || file.type == MediaType.AUDIO
        val isAudio = file.type == MediaType.AUDIO
        val isPdf = file.type == MediaType.PDF
        val isText = file.type == MediaType.TEXT
        val isEpub = file.type == MediaType.EPUB
        // S0301 Phase 05: the embedded Office viewer is a read-only document surface. It gets the
        // PDF/EPUB-style view + translate/OCR/print parity, but never an EDIT command.
        val isOffice = file.type == MediaType.OFFICE_DOCUMENT
        val isReadOnly = state.resource?.isReadOnly == true

        return buildList {
            // ── Group 1 : high-priority adaptive buttons ──────────────────────────────
            if (canWrite && state.allowDelete) add(PlayerCommand.DELETE)
            if (showFavorite) add(PlayerCommand.FAVORITE)
            // S0459: the unified «Send to..» menu is now the single outbound entry on the player.
            // SHARE / Telegram / image-Lens / Keep-text are reached through its receiver registry.
            add(PlayerCommand.SEND_TO)
            if (!isAudio && (isImage || isVideo || isPdf || isText || isEpub || isOffice)) add(PlayerCommand.FULLSCREEN)
            if (isImage || isVideo) add(PlayerCommand.SLIDESHOW_SETTINGS)
            if (showRandom) add(PlayerCommand.RANDOM)
            // Expose only the switch to the opposite browse view mode instead of listing both.
            if (state.resource?.displayMode == DisplayMode.GRID) {
                add(PlayerCommand.FILE_LIST)
            } else {
                add(PlayerCommand.FILE_GRID)
            }
            add(PlayerCommand.FILE_NUMBER)
            addAll(videoKeyboardCommands(file.type))

            // ── Group 2 ──────────────────────────────────────────────────────────────
            if ((isAudio || isVideo) && state.showBlackScreenButton) add(PlayerCommand.BLACK_SCREEN)
            if (canWrite && state.allowRename) add(PlayerCommand.RENAME)
            if ((isImage && canWrite) || (isVideo && !isAudio) || isPdf) add(PlayerCommand.EDIT)
            if (state.lastOperation != null && canWrite) add(PlayerCommand.UNDO)
            if (mediaCapabilities.supportsCast && (isImage || isVideo) && isWifiConnected) add(PlayerCommand.CAST)
            if (isAudio) add(PlayerCommand.LYRICS)
            if (isAudio) add(PlayerCommand.SEARCH_YOUTUBE_MUSIC)
            // S0162: Rotation toggle - only when global delegation is OFF and device has accelerometer
            if (state.showRotationToggle) add(PlayerCommand.ROTATION_TOGGLE)
            if (isImage) add(PlayerCommand.COMPARE_WITH_NEXT)
            add(PlayerCommand.INFO)

            if (isPdf) add(PlayerCommand.SEARCH_PDF)
            if (isPdf && state.enableTranslation) add(PlayerCommand.TRANSLATE_PDF)
            if (isPdf) add(PlayerCommand.PDF_TEXT_SETTINGS)
            if (isPdf && state.enableOcr) add(PlayerCommand.OCR_PDF)
            if (isPdf && state.enableGoogleLens) add(PlayerCommand.GOOGLE_LENS_PDF)

            if (isText) add(PlayerCommand.SEARCH_TEXT)
            if (isText && canWrite && !isReadOnly) add(PlayerCommand.EDIT_TEXT)
            if (isText && state.enableTranslation) add(PlayerCommand.TRANSLATE_TEXT)
            if (isText) add(PlayerCommand.TEXT_SETTINGS)
            if (isText || isPdf) add(PlayerCommand.COPY_TEXT)

            if (isEpub) add(PlayerCommand.SEARCH_EPUB)
            if (isEpub && state.enableTranslation) add(PlayerCommand.TRANSLATE_EPUB)
            if (isEpub) add(PlayerCommand.EPUB_TEXT_SETTINGS)
            if (isEpub && state.enableOcr) add(PlayerCommand.OCR_EPUB)

            if (isOffice && state.enableTranslation) add(PlayerCommand.TRANSLATE_OFFICE)
            if (isOffice) add(PlayerCommand.OFFICE_TEXT_SETTINGS)
            if (isOffice && state.enableOcr) add(PlayerCommand.OCR_OFFICE)

            addImageTranslateAndOcrCommands(isImage, state)
            // S0459: image Google Lens is now a unified-menu receiver (GOOGLE_LENS_PDF stays - distinct
            // page-bitmap capability not covered by the image-Uri Lens receiver).

            // ── Group 3 (overflow-only) ───────────────────────────────────────────
            if (isAudio || isVideo) add(PlayerCommand.SLEEP_TIMER)
            if (isText) add(PlayerCommand.REOPEN_ENCODING)
            if (isText && file.name.endsWith(".md", ignoreCase = true)) add(PlayerCommand.TOGGLE_MARKDOWN)
            if (isText) add(PlayerCommand.READER_SETTINGS)
            if (isText) add(PlayerCommand.TEXT_ZOOM_IN)
            if (isText) add(PlayerCommand.TEXT_ZOOM_OUT)
            if (isText || isPdf || isEpub) add(PlayerCommand.READ_ALOUD)
            if (isPdf) add(PlayerCommand.PDF_SCROLL_MODE)
            if (isPdf) add(PlayerCommand.PDF_COLOR_MODE)
            if (isPdf) add(PlayerCommand.PDF_THUMBNAILS)
            if (isEpub) add(PlayerCommand.EPUB_READER_SETTINGS)
            if (isEpub) add(PlayerCommand.EPUB_SEARCH_ALL)
            if (allowVrLaunch) add(PlayerCommand.OPEN_IN_VR)
            if (file.type == MediaType.VIDEO) add(PlayerCommand.SAVE_FRAME)
            if (canTrimMedia(file.type)) add(PlayerCommand.TRIM_CLIP)
            if (allowSeparateWindow) add(PlayerCommand.OPEN_IN_SEPARATE_WINDOW)
            addImageEditAndRotateCommands(isImage, isVideo, isAudio, file.name, canWrite, isReadOnly)
            add(PlayerCommand.HELP)
        }.sortedBy { it.priority }
    }

    private fun MutableList<PlayerCommand>.addImageTranslateAndOcrCommands(
        isImage: Boolean,
        state: PlayerViewModel.PlayerState,
    ) {
        if (!isImage) return
        if (state.enableTranslation) {
            add(PlayerCommand.TRANSLATE_IMAGE)
        } else if (allowImageTranslate()) {
            add(PlayerCommand.RECOGNIZE_TRANSLATE_IMAGE)
        }
        if (state.enableTranslation || state.enableOcr) add(PlayerCommand.IMAGE_TEXT_SETTINGS)
        if (state.enableOcr) add(PlayerCommand.OCR_IMAGE)
    }

    private fun MutableList<PlayerCommand>.addImageEditAndRotateCommands(
        isImage: Boolean,
        isVideo: Boolean,
        isAudio: Boolean,
        fileName: String,
        canWrite: Boolean,
        isReadOnly: Boolean,
    ) {
        val isStaticBitmap = isImage && !fileName.lowercase().endsWith(".gif") &&
            !fileName.lowercase().endsWith(".apng")
        if (isStaticBitmap && canWrite && !isReadOnly) add(PlayerCommand.CROP)
        if (isStaticBitmap) add(PlayerCommand.CROP_TO_FILE)
        if (isStaticBitmap) add(PlayerCommand.COMPRESS_COPY)
        if (isStaticBitmap) add(PlayerCommand.DRAW_OVERLAY)
        if (isImage || (isVideo && !isAudio)) add(PlayerCommand.ROTATE_CONTENT)
        if (isImage || (isVideo && !isAudio)) add(PlayerCommand.ROTATE_CONTENT_CCW)
    }

    private fun canTrimMedia(type: MediaType): Boolean = when (type) {
        MediaType.VIDEO -> mediaCapabilities.supportsVideo
        MediaType.AUDIO -> mediaCapabilities.supportsAudio
        else -> false
    }

    /** Removes touch-only image editing commands when running in TV mode; video and PDF stay untouched. */
    fun filterForTvMode(
        commands: List<PlayerCommand>,
        state: PlayerViewModel.PlayerState,
    ): List<PlayerCommand> {
        val type = state.currentFile?.type
        val isImage = type == MediaType.IMAGE || type == MediaType.GIF
        if (!isImage) return commands
        val keepTextSettings = state.enableOcr || state.enableTranslation
        return commands.filterNot { cmd ->
            cmd in TV_HIDDEN_IMAGE_COMMANDS || (!keepTextSettings && cmd == PlayerCommand.IMAGE_TEXT_SETTINGS)
        }
    }

    /**
     * Compute portrait layout for the center command group.
     *
     * @param activeCommands       Commands eligible for display in the current state,
     *                             sorted by priority.
     * @param availableWidthPx     Pixel width available for the center group (between
     *                             the left Back anchor and the right fixed-button group).
     * @param buttonSizePx         Width of one bar command button in pixels.
     * @param overflowButtonSizePx Width of the overflow (three-dots) button in pixels.
     */
    fun planLayout(
        activeCommands: List<PlayerCommand>,
        availableWidthPx: Int,
        buttonSizePx: Int,
        overflowButtonSizePx: Int
    ): LayoutResult {
        if (activeCommands.isEmpty()) {
            return LayoutResult(emptyList(), emptyList(), showOverflowButton = false)
        }

        val sorted = activeCommands.sortedBy { it.priority }
        val barCapable = sorted.filter { it.barCapable }
        val overflowOnly = sorted.filter { !it.barCapable }

        // Extreme narrow: no usable width at all
        if (availableWidthPx <= 0) {
            return LayoutResult(
                barCommands = emptyList(),
                overflowCommands = sorted,
                showOverflowButton = sorted.isNotEmpty()
            )
        }

        // If all bar-capable commands fit and there are no overflow-only active commands,
        // no overflow button is needed.
        val hasOverflowOnlyActive = overflowOnly.isNotEmpty()
        if (!hasOverflowOnlyActive && barCapable.size * buttonSizePx <= availableWidthPx) {
            return LayoutResult(
                barCommands = barCapable,
                overflowCommands = emptyList(),
                showOverflowButton = false
            )
        }

        // Overflow button is needed; reserve its width.
        val widthForBarCommands = availableWidthPx - overflowButtonSizePx
        if (widthForBarCommands <= 0) {
            // Extreme narrow: overflow button only, everything in overflow
            return LayoutResult(
                barCommands = emptyList(),
                overflowCommands = sorted,
                showOverflowButton = sorted.isNotEmpty()
            )
        }

        val maxBarSlots = widthForBarCommands / buttonSizePx
        val onBar = barCapable.take(maxBarSlots)
        val spilledToOverflow = barCapable.drop(maxBarSlots)
        val allOverflow = (spilledToOverflow + overflowOnly).sortedBy { it.priority }

        // Single bar-capable overflow item: promote to bar, hide overflow button
        val singlePromote = allOverflow.singleOrNull { it.barCapable }
        if (singlePromote != null && allOverflow.size == 1) {
            return LayoutResult(
                barCommands = onBar + singlePromote,
                overflowCommands = emptyList(),
                showOverflowButton = false
            )
        }

        return LayoutResult(
            barCommands = onBar,
            overflowCommands = allOverflow,
            showOverflowButton = allOverflow.isNotEmpty()
        )
    }

    /**
     * Compute Big Buttons Mode layout for the top panel command area after fixed buttons have
     * already reserved their slots. When overflow is required, the overflow trigger consumes one
     * of the remaining command slots so the total visible top-panel button count still caps out.
     */
    fun planBigButtonsLayout(
        activeCommands: List<PlayerCommand>,
        maxCommandSlots: Int
    ): LayoutResult {
        if (activeCommands.isEmpty()) {
            return LayoutResult(emptyList(), emptyList(), showOverflowButton = false)
        }

        val sorted = activeCommands.sortedBy { it.priority }
        if (maxCommandSlots <= 0) {
            return LayoutResult(
                barCommands = emptyList(),
                overflowCommands = sorted,
                showOverflowButton = true
            )
        }

        val barCapable = sorted.filter { it.barCapable }
        val overflowOnly = sorted.filterNot { it.barCapable }

        if (overflowOnly.isEmpty() && barCapable.size <= maxCommandSlots) {
            return LayoutResult(
                barCommands = barCapable,
                overflowCommands = emptyList(),
                showOverflowButton = false
            )
        }

        val visibleBarSlots = (maxCommandSlots - 1).coerceAtLeast(0)
        val onBar = barCapable.take(visibleBarSlots)
        val overflow = (barCapable.drop(visibleBarSlots) + overflowOnly)
            .sortedBy { it.priority }

        return LayoutResult(
            barCommands = onBar,
            overflowCommands = overflow,
            showOverflowButton = overflow.isNotEmpty()
        )
    }
}
