package com.sza.fastmediasorter.ui.player.helpers

import com.sza.fastmediasorter.domain.model.DisplayMode
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.SyntheticResourceIds
import com.sza.fastmediasorter.testutil.testMediaCapabilities
import com.sza.fastmediasorter.ui.player.PlayerViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for [CommandPanelLayoutPlanner.planLayout] single-promote logic.
 *
 * Uses CAST (barCapable=true) as a representative bar-capable command and
 * SLEEP_TIMER (barCapable=false) as a representative overflow-only command.
 *
 * Width is set so CAST fits on bar but we force it to overflow by reducing
 * availableWidthPx below the threshold, using a helper that puts given commands
 * directly into overflow (availableWidthPx = 0, overflowButtonSizePx = 0).
 *
 * Simpler approach: call planLayout() with widths tuned so target commands land
 * in overflow, and verify promote/no-promote outcome.
 */
class CommandPanelLayoutPlannerTest {

    private lateinit var planner: CommandPanelLayoutPlanner

    private val buttonSizePx = 100
    private val overflowButtonSizePx = 60
    // Fits exactly one command once overflow width is reserved.
    private val oneBarSlotWidth = buttonSizePx + overflowButtonSizePx
    // Reserve room for the overflow button but no bar-command slots.
    private val overflowOnlyWidth = overflowButtonSizePx

    @Before
    fun setUp() {
        planner = CommandPanelLayoutPlanner(testMediaCapabilities())
    }

    // ------------------------------------------------------------------
    // Helper: build a one-command list with the given command
    // ------------------------------------------------------------------

    private fun planWith(
        commands: List<CommandPanelLayoutPlanner.PlayerCommand>,
        widthPx: Int = overflowOnlyWidth
    ) = planner.planLayout(
        activeCommands = commands,
        availableWidthPx = widthPx,
        buttonSizePx = buttonSizePx,
        overflowButtonSizePx = overflowButtonSizePx
    )

    // ------------------------------------------------------------------
    // 1. Single barCapable in overflow → promote, hide overflow button
    // ------------------------------------------------------------------

    @Test
    fun `single barCapable in overflow is promoted to bar and overflow button hidden`() {
        // Width only allows one visible bar slot after reserving overflow,
        // so the second bar-capable command becomes the lone overflow item.
        val result = planWith(
            listOf(
                CommandPanelLayoutPlanner.PlayerCommand.CAST,
                CommandPanelLayoutPlanner.PlayerCommand.LYRICS
            ),
            widthPx = oneBarSlotWidth
        )

        assertTrue(
            "Higher-priority command should stay on bar",
            CommandPanelLayoutPlanner.PlayerCommand.CAST in result.barCommands
        )
        assertTrue(
            "Lone overflow bar-capable command should be promoted to bar",
            CommandPanelLayoutPlanner.PlayerCommand.LYRICS in result.barCommands
        )
        assertTrue("overflowCommands should be empty", result.overflowCommands.isEmpty())
        assertFalse("showOverflowButton should be false", result.showOverflowButton)
    }

    // ------------------------------------------------------------------
    // 2. Single overflow-only command → overflow button stays
    // ------------------------------------------------------------------

    @Test
    fun `single overflow-only command keeps overflow button visible`() {
        // SLEEP_TIMER is barCapable=false - must NOT be promoted.
        val result = planWith(listOf(CommandPanelLayoutPlanner.PlayerCommand.SLEEP_TIMER))

        assertTrue(
            "Overflow-only command should remain in overflow",
            CommandPanelLayoutPlanner.PlayerCommand.SLEEP_TIMER in result.overflowCommands
        )
        assertTrue("showOverflowButton should be true", result.showOverflowButton)
    }

    // ------------------------------------------------------------------
    // 3. Two barCapable commands in overflow → no promote, button stays
    // ------------------------------------------------------------------

    @Test
    fun `two barCapable commands in overflow are not promoted`() {
        val result = planWith(
            listOf(
                CommandPanelLayoutPlanner.PlayerCommand.CAST,
                CommandPanelLayoutPlanner.PlayerCommand.LYRICS
            )
        )

        // Both should be in overflow (or at most one on bar due to narrowWidth logic),
        // but showOverflowButton must be true since not all fit.
        assertTrue("showOverflowButton should be true", result.showOverflowButton)
    }

    // ------------------------------------------------------------------
    // 4. No overflow commands → overflow button hidden (baseline)
    // ------------------------------------------------------------------

    @Test
    fun `no active commands returns empty layout without overflow button`() {
        val result = planner.planLayout(
            activeCommands = emptyList(),
            availableWidthPx = 500,
            buttonSizePx = buttonSizePx,
            overflowButtonSizePx = overflowButtonSizePx
        )

        assertTrue("barCommands should be empty", result.barCommands.isEmpty())
        assertTrue("overflowCommands should be empty", result.overflowCommands.isEmpty())
        assertFalse("showOverflowButton should be false", result.showOverflowButton)
    }

    @Test
    fun `big buttons layout reserves one slot for overflow when commands exceed slot cap`() {
        val result = planner.planBigButtonsLayout(
            activeCommands = listOf(
                CommandPanelLayoutPlanner.PlayerCommand.DELETE,
                CommandPanelLayoutPlanner.PlayerCommand.FAVORITE,
                CommandPanelLayoutPlanner.PlayerCommand.SHARE,
                CommandPanelLayoutPlanner.PlayerCommand.INFO,
                CommandPanelLayoutPlanner.PlayerCommand.FULLSCREEN
            ),
            maxCommandSlots = 4
        )

        assertTrue("Only three commands may stay on bar when overflow also needs a slot", result.barCommands.size == 3)
        assertTrue("Overflow button should remain visible when one command spills", result.showOverflowButton)
        assertTrue("Spilled command should stay accessible in overflow", result.overflowCommands.contains(CommandPanelLayoutPlanner.PlayerCommand.INFO) || result.overflowCommands.contains(CommandPanelLayoutPlanner.PlayerCommand.FULLSCREEN))
    }

    @Test
    fun `file info yields direct slot to fullscreen in portrait and big buttons layouts`() {
        val commands = listOf(
            CommandPanelLayoutPlanner.PlayerCommand.DELETE,
            CommandPanelLayoutPlanner.PlayerCommand.FAVORITE,
            CommandPanelLayoutPlanner.PlayerCommand.SHARE,
            CommandPanelLayoutPlanner.PlayerCommand.INFO,
            CommandPanelLayoutPlanner.PlayerCommand.FULLSCREEN,
            CommandPanelLayoutPlanner.PlayerCommand.RANDOM
        )

        val portrait = planner.planLayout(
            activeCommands = commands,
            availableWidthPx = buttonSizePx * 4 + overflowButtonSizePx,
            buttonSizePx = buttonSizePx,
            overflowButtonSizePx = overflowButtonSizePx
        )
        val bigButtons = planner.planBigButtonsLayout(
            activeCommands = commands,
            maxCommandSlots = 5
        )

        val expectedDirect = listOf(
            CommandPanelLayoutPlanner.PlayerCommand.DELETE,
            CommandPanelLayoutPlanner.PlayerCommand.FAVORITE,
            CommandPanelLayoutPlanner.PlayerCommand.SHARE,
            CommandPanelLayoutPlanner.PlayerCommand.FULLSCREEN
        )

        assertTrue("Portrait direct commands should prefer fullscreen over file info", portrait.barCommands == expectedDirect)
        assertTrue("Portrait overflow should keep file info accessible", portrait.overflowCommands.contains(CommandPanelLayoutPlanner.PlayerCommand.INFO))
        assertTrue("Big buttons direct commands should prefer fullscreen over file info", bigButtons.barCommands == expectedDirect)
        assertTrue("Big buttons overflow should keep file info accessible", bigButtons.overflowCommands.contains(CommandPanelLayoutPlanner.PlayerCommand.INFO))
    }

    @Test
    fun `big buttons layout shows all bar capable commands when they fit exactly`() {
        val commands = listOf(
            CommandPanelLayoutPlanner.PlayerCommand.DELETE,
            CommandPanelLayoutPlanner.PlayerCommand.FAVORITE,
            CommandPanelLayoutPlanner.PlayerCommand.SHARE,
            CommandPanelLayoutPlanner.PlayerCommand.INFO
        )

        val result = planner.planBigButtonsLayout(
            activeCommands = commands,
            maxCommandSlots = 4
        )

        assertTrue("All commands should stay on bar when slot count matches", result.barCommands == commands)
        assertTrue("Overflow should be empty when everything fits", result.overflowCommands.isEmpty())
        assertFalse("Overflow button should stay hidden when everything fits", result.showOverflowButton)
    }

    @Test
    fun `big buttons layout keeps overflow only commands in overflow while using remaining bar slots`() {
        val result = planner.planBigButtonsLayout(
            activeCommands = listOf(
                CommandPanelLayoutPlanner.PlayerCommand.DELETE,
                CommandPanelLayoutPlanner.PlayerCommand.FAVORITE,
                CommandPanelLayoutPlanner.PlayerCommand.TRANSLATE_OFFICE
            ),
            maxCommandSlots = 3
        )

        assertTrue("Bar-capable commands should still use available bar slots", result.barCommands == listOf(
            CommandPanelLayoutPlanner.PlayerCommand.DELETE,
            CommandPanelLayoutPlanner.PlayerCommand.FAVORITE
        ))
        assertTrue("Overflow-only commands must remain in overflow", result.overflowCommands == listOf(CommandPanelLayoutPlanner.PlayerCommand.TRANSLATE_OFFICE))
        assertTrue("Overflow button should occupy the last slot when overflow-only items exist", result.showOverflowButton)
    }

    // ------------------------------------------------------------------
    // S0631: live video stream control profile
    // ------------------------------------------------------------------

    private fun streamVideoState(showRotationToggle: Boolean = true) = PlayerViewModel.PlayerState(
        files = listOf(
            MediaFile(
                name = "channel.m3u8",
                path = "http://example.com/live/channel.m3u8",
                type = MediaType.VIDEO,
                size = 0L,
                createdDate = 0L,
            )
        ),
        currentIndex = 0,
        resource = MediaResource(
            id = SyntheticResourceIds.STREAM,
            name = "Stream",
            path = "Stream",
            type = ResourceType.HTTP_STREAM,
        ),
        showRotationToggle = showRotationToggle,
    )

    private fun localVideoState() = PlayerViewModel.PlayerState(
        files = listOf(
            MediaFile(
                name = "clip.mp4",
                path = "/storage/emulated/0/clip.mp4",
                type = MediaType.VIDEO,
                size = 1_024L,
                createdDate = 0L,
            )
        ),
        currentIndex = 0,
        resource = MediaResource(
            id = 1L,
            name = "Local",
            path = "/storage/emulated/0",
            type = ResourceType.LOCAL,
            isWritable = true,
        ),
    )

    private fun localTextState() = PlayerViewModel.PlayerState(
        files = listOf(
            MediaFile(
                name = "note.txt",
                path = "/storage/emulated/0/note.txt",
                type = MediaType.TEXT,
                size = 64L,
                createdDate = 0L,
            )
        ),
        currentIndex = 0,
        resource = MediaResource(
            id = 1L,
            name = "Local",
            path = "/storage/emulated/0",
            type = ResourceType.LOCAL,
            isWritable = true,
        ),
    )

    @Test
    fun `live video stream yields exactly the owner-approved control set`() {
        val result = planner.buildActiveCommands(
            state = streamVideoState(showRotationToggle = true),
            canWrite = true,
            canRead = true,
            isWifiConnected = true,
            showFavorite = true,
            showRandom = true,
            allowSeparateWindow = true,
            allowVrLaunch = true,
        )

        // Sorted by priority: SEND_TO(25), FULLSCREEN(50), EDIT(210), CAST(230), SAVE_FRAME(235), TRIM_CLIP(236),
        // ROTATION_TOGGLE(490), INFO(495), STREAM_INFO(496), HELP(680). CAST present because
        // testMediaCapabilities().supportsCast is true and Wi-Fi is connected; ROTATION_TOGGLE
        // present because showRotationToggle is on.
        val expected = listOf(
            CommandPanelLayoutPlanner.PlayerCommand.SEND_TO,
            CommandPanelLayoutPlanner.PlayerCommand.FULLSCREEN,
            CommandPanelLayoutPlanner.PlayerCommand.EDIT,
            CommandPanelLayoutPlanner.PlayerCommand.CAST,
            CommandPanelLayoutPlanner.PlayerCommand.SAVE_FRAME,
            CommandPanelLayoutPlanner.PlayerCommand.TRIM_CLIP,
            CommandPanelLayoutPlanner.PlayerCommand.ROTATION_TOGGLE,
            CommandPanelLayoutPlanner.PlayerCommand.INFO,
            CommandPanelLayoutPlanner.PlayerCommand.STREAM_INFO,
            CommandPanelLayoutPlanner.PlayerCommand.HELP,
        )
        assertEquals("Stream profile must expose exactly the owner-approved set in priority order", expected, result)
        assertEquals("HELP must be last for a stream", CommandPanelLayoutPlanner.PlayerCommand.HELP, result.last())
        // Inapplicable file/navigation commands must never appear for a live video stream.
        assertFalse("DELETE must be hidden for a stream", result.contains(CommandPanelLayoutPlanner.PlayerCommand.DELETE))
        assertFalse("FAVORITE must be hidden for a stream", result.contains(CommandPanelLayoutPlanner.PlayerCommand.FAVORITE))
        assertFalse("SLEEP_TIMER must be hidden for a stream", result.contains(CommandPanelLayoutPlanner.PlayerCommand.SLEEP_TIMER))
        assertFalse("RANDOM must be hidden for a stream", result.contains(CommandPanelLayoutPlanner.PlayerCommand.RANDOM))
    }

    @Test
    fun `live video stream drops cast and rotation when unavailable`() {
        val result = planner.buildActiveCommands(
            state = streamVideoState(showRotationToggle = false),
            canWrite = true,
            canRead = true,
            isWifiConnected = false,
            showFavorite = true,
            showRandom = true,
        )

        val expected = listOf(
            CommandPanelLayoutPlanner.PlayerCommand.SEND_TO,
            CommandPanelLayoutPlanner.PlayerCommand.FULLSCREEN,
            CommandPanelLayoutPlanner.PlayerCommand.EDIT,
            CommandPanelLayoutPlanner.PlayerCommand.SAVE_FRAME,
            CommandPanelLayoutPlanner.PlayerCommand.TRIM_CLIP,
            CommandPanelLayoutPlanner.PlayerCommand.INFO,
            CommandPanelLayoutPlanner.PlayerCommand.STREAM_INFO,
            CommandPanelLayoutPlanner.PlayerCommand.HELP,
        )
        assertEquals("CAST drops without Wi-Fi, ROTATION_TOGGLE drops when the toggle is off", expected, result)
    }

    @Test
    fun `non-stream video keeps the full managed-file control set`() {
        val result = planner.buildActiveCommands(
            state = localVideoState(),
            canWrite = true,
            canRead = true,
            isWifiConnected = true,
            showFavorite = true,
            showRandom = false,
        )

        // Regression guard: the stream allowlist must not leak into ordinary files.
        assertTrue("Ordinary video keeps DELETE", result.contains(CommandPanelLayoutPlanner.PlayerCommand.DELETE))
        assertTrue("Ordinary video keeps FAVORITE", result.contains(CommandPanelLayoutPlanner.PlayerCommand.FAVORITE))
        assertTrue("Ordinary video keeps SLEEP_TIMER", result.contains(CommandPanelLayoutPlanner.PlayerCommand.SLEEP_TIMER))
        assertTrue("Ordinary video keeps SEND_TO", result.contains(CommandPanelLayoutPlanner.PlayerCommand.SEND_TO))
        assertEquals("Ordinary video keeps HELP last", CommandPanelLayoutPlanner.PlayerCommand.HELP, result.last())
        // S1474: the stream allowlist is hand-maintained with no compiler check, so the one thing that
        // can regress silently - the channel window offered over a local file - is pinned here.
        assertFalse(
            "STREAM_INFO must never appear for an ordinary file",
            result.contains(CommandPanelLayoutPlanner.PlayerCommand.STREAM_INFO),
        )
    }

    @Test
    fun `text file offers zoom in then zoom out right after reader settings`() {
        val result = planner.buildActiveCommands(
            state = localTextState(),
            canWrite = true,
            canRead = true,
            isWifiConnected = false,
            showFavorite = true,
            showRandom = false,
        )

        val readerSettings = result.indexOf(CommandPanelLayoutPlanner.PlayerCommand.READER_SETTINGS)
        assertTrue("A text file keeps READER_SETTINGS", readerSettings >= 0)
        assertEquals(
            "TEXT_ZOOM_IN directly follows READER_SETTINGS",
            CommandPanelLayoutPlanner.PlayerCommand.TEXT_ZOOM_IN,
            result[readerSettings + 1],
        )
        assertEquals(
            "TEXT_ZOOM_OUT directly follows TEXT_ZOOM_IN",
            CommandPanelLayoutPlanner.PlayerCommand.TEXT_ZOOM_OUT,
            result[readerSettings + 2],
        )
    }

    @Test
    fun `video never offers the text zoom entries`() {
        val result = planner.buildActiveCommands(
            state = localVideoState(),
            canWrite = true,
            canRead = true,
            isWifiConnected = true,
            showFavorite = true,
            showRandom = false,
        )

        assertFalse(
            "TEXT_ZOOM_IN is text-only",
            result.contains(CommandPanelLayoutPlanner.PlayerCommand.TEXT_ZOOM_IN),
        )
        assertFalse(
            "TEXT_ZOOM_OUT is text-only",
            result.contains(CommandPanelLayoutPlanner.PlayerCommand.TEXT_ZOOM_OUT),
        )
    }

    private fun localImageState() = PlayerViewModel.PlayerState(
        files = listOf(
            MediaFile(
                name = "photo.jpg",
                path = "/storage/emulated/0/photo.jpg",
                type = MediaType.IMAGE,
                size = 1_024L,
                createdDate = 0L,
            )
        ),
        currentIndex = 0,
        resource = MediaResource(
            id = 1L,
            name = "Local",
            path = "/storage/emulated/0",
            type = ResourceType.LOCAL,
            isWritable = true,
        ),
    )

    @Test
    fun `tv mode omits touch image editing commands while keeping viewing controls`() {
        val state = localImageState()
        val raw = planner.buildActiveCommands(
            state = state,
            canWrite = true,
            canRead = true,
            isWifiConnected = false,
            showFavorite = true,
        )
        val result = planner.filterForTvMode(raw, state)

        assertFalse(result.contains(CommandPanelLayoutPlanner.PlayerCommand.CROP))
        assertFalse(result.contains(CommandPanelLayoutPlanner.PlayerCommand.CROP_TO_FILE))
        assertFalse(result.contains(CommandPanelLayoutPlanner.PlayerCommand.COMPRESS_COPY))
        assertFalse(result.contains(CommandPanelLayoutPlanner.PlayerCommand.DRAW_OVERLAY))
        assertFalse(result.contains(CommandPanelLayoutPlanner.PlayerCommand.EDIT))
        assertFalse(result.contains(CommandPanelLayoutPlanner.PlayerCommand.IMAGE_TEXT_SETTINGS))
        assertTrue(result.contains(CommandPanelLayoutPlanner.PlayerCommand.DELETE))
        assertTrue(result.contains(CommandPanelLayoutPlanner.PlayerCommand.FAVORITE))
        assertTrue(result.contains(CommandPanelLayoutPlanner.PlayerCommand.FULLSCREEN))
        assertTrue(result.contains(CommandPanelLayoutPlanner.PlayerCommand.INFO))
        assertEquals(CommandPanelLayoutPlanner.PlayerCommand.HELP, result.last())
    }

    @Test
    fun `tv mode keeps video playback control edit command`() {
        val state = localVideoState()
        val raw = planner.buildActiveCommands(
            state = state,
            canWrite = true,
            canRead = true,
            isWifiConnected = false,
            showFavorite = true,
        )
        val result = planner.filterForTvMode(raw, state)

        assertTrue(result.contains(CommandPanelLayoutPlanner.PlayerCommand.EDIT))
    }

    @Test
    fun `slideshow settings is overflow-only for image and video and omitted for text and streams`() {
        val imageCommands = planner.buildActiveCommands(
            state = localImageState(),
            canWrite = true,
            canRead = true,
            isWifiConnected = false,
        )
        assertTrue(CommandPanelLayoutPlanner.PlayerCommand.SLIDESHOW_SETTINGS in imageCommands)
        assertFalse(CommandPanelLayoutPlanner.PlayerCommand.SLIDESHOW_SETTINGS.barCapable)

        val videoCommands = planner.buildActiveCommands(
            state = localVideoState(),
            canWrite = true,
            canRead = true,
            isWifiConnected = false,
        )
        assertTrue(CommandPanelLayoutPlanner.PlayerCommand.SLIDESHOW_SETTINGS in videoCommands)

        val textState = localImageState().copy(
            files = listOf(
                MediaFile(
                    name = "note.txt",
                    path = "/storage/emulated/0/note.txt",
                    type = MediaType.TEXT,
                    size = 64L,
                    createdDate = 0L,
                )
            ),
            currentIndex = 0,
        )
        val textCommands = planner.buildActiveCommands(
            state = textState,
            canWrite = true,
            canRead = true,
            isWifiConnected = false,
        )
        assertFalse(CommandPanelLayoutPlanner.PlayerCommand.SLIDESHOW_SETTINGS in textCommands)

        val streamCommands = planner.buildActiveCommands(
            state = streamVideoState(),
            canWrite = false,
            canRead = true,
            isWifiConnected = true,
        )
        assertFalse(CommandPanelLayoutPlanner.PlayerCommand.SLIDESHOW_SETTINGS in streamCommands)
    }

    @Test
    fun `image text settings is hidden on regular photo and shown when translation or ocr is enabled`() {
        val defaultCommands = planner.buildActiveCommands(
            state = localImageState(),
            canWrite = true,
            canRead = true,
            isWifiConnected = false,
        )
        assertFalse(CommandPanelLayoutPlanner.PlayerCommand.IMAGE_TEXT_SETTINGS in defaultCommands)

        val translationCommands = planner.buildActiveCommands(
            state = localImageState().copy(enableTranslation = true),
            canWrite = true,
            canRead = true,
            isWifiConnected = false,
        )
        assertTrue(CommandPanelLayoutPlanner.PlayerCommand.IMAGE_TEXT_SETTINGS in translationCommands)

        val ocrCommands = planner.buildActiveCommands(
            state = localImageState().copy(enableOcr = true),
            canWrite = true,
            canRead = true,
            isWifiConnected = false,
        )
        assertTrue(CommandPanelLayoutPlanner.PlayerCommand.IMAGE_TEXT_SETTINGS in ocrCommands)
    }

    @Test
    fun `photo menu exposes recognize and translate overflow action when translation is available`() {
        val disabledCommands = planner.buildActiveCommands(
            state = localImageState(),
            canWrite = true,
            canRead = true,
            isWifiConnected = false,
        )
        assertFalse(CommandPanelLayoutPlanner.PlayerCommand.RECOGNIZE_TRANSLATE_IMAGE in disabledCommands)

        val translatablePlanner = CommandPanelLayoutPlanner(testMediaCapabilities()) { true }
        val discoverableCommands = translatablePlanner.buildActiveCommands(
            state = localImageState(),
            canWrite = true,
            canRead = true,
            isWifiConnected = false,
        )
        assertTrue(CommandPanelLayoutPlanner.PlayerCommand.RECOGNIZE_TRANSLATE_IMAGE in discoverableCommands)
        assertFalse(CommandPanelLayoutPlanner.PlayerCommand.RECOGNIZE_TRANSLATE_IMAGE.barCapable)
        assertFalse(CommandPanelLayoutPlanner.PlayerCommand.TRANSLATE_IMAGE in discoverableCommands)

        val enabledCommands = translatablePlanner.buildActiveCommands(
            state = localImageState().copy(enableTranslation = true),
            canWrite = true,
            canRead = true,
            isWifiConnected = false,
        )
        assertTrue(CommandPanelLayoutPlanner.PlayerCommand.TRANSLATE_IMAGE in enabledCommands)
        assertFalse(CommandPanelLayoutPlanner.PlayerCommand.RECOGNIZE_TRANSLATE_IMAGE in enabledCommands)
    }

    @Test
    fun `overflow emits only the opposite browse view mode switch`() {
        val listModeState = localImageState()
        val listModeCommands = planner.buildActiveCommands(
            state = listModeState,
            canWrite = true,
            canRead = true,
            isWifiConnected = false,
        )
        assertTrue(CommandPanelLayoutPlanner.PlayerCommand.FILE_GRID in listModeCommands)
        assertFalse(CommandPanelLayoutPlanner.PlayerCommand.FILE_LIST in listModeCommands)

        val gridModeState = listModeState.copy(
            resource = listModeState.resource?.copy(displayMode = DisplayMode.GRID)
        )
        val gridModeCommands = planner.buildActiveCommands(
            state = gridModeState,
            canWrite = true,
            canRead = true,
            isWifiConnected = false,
        )
        assertTrue(CommandPanelLayoutPlanner.PlayerCommand.FILE_LIST in gridModeCommands)
        assertFalse(CommandPanelLayoutPlanner.PlayerCommand.FILE_GRID in gridModeCommands)
    }
}
