package com.sza.fastmediasorter.ui.player

import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.databinding.ActivityPlayerUnifiedBinding
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.SyntheticResourceIds
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.testing.createMediaResource
import com.sza.fastmediasorter.ui.player.helpers.CommandPanelLayoutPlanner
import com.sza.fastmediasorter.ui.player.helpers.PlayerBigButtonsModeManager
import com.sza.fastmediasorter.ui.player.helpers.PlayerBindingSafeViews
import com.sza.fastmediasorter.ui.player.state.PlayerImageEditMode
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CommandPanelAvailabilityUpdaterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var binding: ActivityPlayerUnifiedBinding
    private lateinit var safeViews: PlayerBindingSafeViews
    private val capabilities = MediaCapabilities(
        supportsVideo = true,
        supportsAudio = true,
        supportsImages = true,
        supportsDocuments = true,
        supportsEpub = true,
        supportsCloud = false,
        supportsLocalNetworkSources = false,
        supportsDefaultPlayer = false,
        supportsCast = false,
        supportsMicRecording = false,
        supportsVrPlayer = false,
        supportsWearCompanion = false,
    )

    // Advanced only by the probe test: elsewhere the async permission probe and settings pass stay
    // queued, so each test judges the synchronous availability decision alone.
    private val scope = TestScope(StandardTestDispatcher())
    private var cachedState: PlayerViewModel.PlayerState? = null
    private var overflowCommands: List<CommandPanelLayoutPlanner.PlayerCommand>? = null
    private var bigButtonsBarCommands: List<CommandPanelLayoutPlanner.PlayerCommand>? = null

    @Before
    fun setUp() {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_FastMediaSorter_App)
        binding = ActivityPlayerUnifiedBinding.inflate(LayoutInflater.from(context))
        safeViews = PlayerBindingSafeViews(binding)
    }

    private fun updater(
        landscape: Boolean = true,
        bigButtons: Boolean = false,
        inPipMode: () -> Boolean = { false },
    ) = CommandPanelAvailabilityUpdater(
        binding = binding,
        safeViews = safeViews,
        planner = CommandPanelLayoutPlanner(capabilities),
        mediaCapabilities = capabilities,
        bigButtonsModeManager = PlayerBigButtonsModeManager(binding.root.context),
        settingsRepository = mockk<SettingsRepository>(relaxed = true),
        coroutineScope = scope,
        bigButtonsMode = bigButtons,
        getIsLandscapeMode = { landscape },
        getCastMediaManager = { null },
        getAllowVrLaunch = { false },
        shouldShowRandomNavigation = { false },
        isWifiConnected = { false },
        getOverflowableButtons = { emptyList() },
        barViewForCommand = { null },
        resolveAvailableCenterWidthPx = { 0 },
        resolveBigButtonsTopPanelSlotCount = { 0 },
        bigButtonsFixedButtons = { emptyList() },
        updateBigButtonsTopPanelContentDescriptions = {},
        updateSlideshowButtonColor = {},
        syncBigButtonsTopPanelLayout = {},
        onCachedStateChange = { cachedState = it },
        getLastKnownFavoriteVisible = { false },
        setLastKnownFavoriteVisible = {},
        getLastKnownAllowSeparateWindow = { false },
        setLastKnownAllowSeparateWindow = {},
        setLatestBigButtonsBarCommands = { bigButtonsBarCommands = it },
        setLatestOverflowCommands = { overflowCommands = it },
        reTriggerUpdate = {},
    ).apply {
        isInPipModeProvider = inPipMode
    }

    private fun file(type: MediaType, path: String = "/nonexistent/sample") =
        MediaFile(name = "sample", path = path, type = type, size = 1L, createdDate = 0L)

    private fun state(
        file: MediaFile?,
        block: PlayerViewModel.PlayerState.() -> PlayerViewModel.PlayerState = { this },
    ) = PlayerViewModel.PlayerState(files = listOfNotNull(file)).block()

    private fun addDestinationButtons() {
        safeViews.copyToButtonsGrid.addView(View(binding.root.context))
        safeViews.moveToButtonsGrid.addView(View(binding.root.context))
    }

    @Test
    fun `a state without a current file is cached and changes nothing else`() {
        val empty = state(null)

        updater().update(empty)

        assertSame(empty, cachedState)
        assertNull(overflowCommands)
    }

    @Test
    fun `a hidden panel hides navigation, overflow and destination panels`() {
        addDestinationButtons()

        updater().update(state(file(MediaType.IMAGE)) { copy(showCommandPanel = false) })

        assertFalse(binding.btnBack.isVisible)
        assertFalse(safeViews.btnOverflowMenu.isVisible)
        assertFalse(safeViews.copyToPanel.isVisible)
        assertFalse(safeViews.moveToPanel.isVisible)
        assertEquals(emptyList<CommandPanelLayoutPlanner.PlayerCommand>(), overflowCommands)
        assertEquals(emptyList<CommandPanelLayoutPlanner.PlayerCommand>(), bigButtonsBarCommands)
    }

    @Test
    fun `an audio file forces the panel even when the state hides it`() {
        updater().update(state(file(MediaType.AUDIO)) { copy(showCommandPanel = false) })

        assertTrue(binding.btnBack.isVisible)
        assertTrue(binding.btnNextCmd.isVisible)
    }

    @Test
    fun `copy panel needs destination buttons`() {
        updater().update(state(file(MediaType.IMAGE)))
        assertFalse(safeViews.copyToPanel.isVisible)

        addDestinationButtons()
        updater().update(state(file(MediaType.IMAGE)))
        assertTrue(safeViews.copyToPanel.isVisible)
    }

    @Test
    fun `move panel needs write permission while copy panel does not`() {
        addDestinationButtons()

        updater().update(state(file(MediaType.IMAGE)))

        assertTrue(safeViews.copyToPanel.isVisible)
        assertFalse(safeViews.moveToPanel.isVisible)
    }

    @Test
    fun `move panel waits for the local permission probe even for a writable file`() {
        addDestinationButtons()
        val writable = tempFolder.newFile("writable.jpg")

        updater().update(state(file(MediaType.IMAGE, writable.absolutePath)))

        assertFalse(safeViews.moveToPanel.isVisible)
    }

    @Test
    fun `an active image edit overlay keeps both destination panels hidden`() {
        addDestinationButtons()
        val writable = tempFolder.newFile("editing.jpg")

        updater().update(
            state(file(MediaType.IMAGE, writable.absolutePath)) { copy(imageEditMode = PlayerImageEditMode.DRAW) }
        )

        assertFalse(safeViews.copyToPanel.isVisible)
        assertFalse(safeViews.moveToPanel.isVisible)
    }

    @Test
    fun `disabled copying and moving hide their panels`() {
        addDestinationButtons()
        val writable = tempFolder.newFile("disabled.jpg")

        updater().update(
            state(file(MediaType.IMAGE, writable.absolutePath)) { copy(enableCopying = false, enableMoving = false) }
        )

        assertFalse(safeViews.copyToPanel.isVisible)
        assertFalse(safeViews.moveToPanel.isVisible)
    }

    @Test
    fun `an active file places HELP at the end of overflow commands`() {
        updater().update(state(file(MediaType.IMAGE)))

        assertTrue(safeViews.btnOverflowMenu.isVisible)
        assertEquals(CommandPanelLayoutPlanner.PlayerCommand.HELP, overflowCommands?.lastOrNull())
    }

    @Test
    fun `tv mode hides touch image edit icons in landscape top bar`() {
        val tvUpdater = updater(landscape = true).apply { isTvModeProvider = { true } }
        tvUpdater.update(state(file(MediaType.IMAGE, "/nonexistent/photo.jpg")))

        assertFalse(safeViews.btnCropCmd.isVisible)
        assertFalse(safeViews.btnCropToFileCmd.isVisible)
        assertFalse(safeViews.btnCompressCopyCmd.isVisible)
        assertFalse(safeViews.btnDrawOverlayCmd.isVisible)
        assertFalse(safeViews.btnEditCmd.isVisible)
        assertFalse(safeViews.btnImageTextSettingsCmd.isVisible)
        assertTrue(binding.btnFullscreenCmd.isVisible)
        assertTrue(binding.btnInfoCmd.isVisible)
    }

    @Test
    fun `animated gif shows btnPlayPauseCmd in portrait, landscape and big buttons layouts`() {
        val gifState = state(file(MediaType.GIF, "/nonexistent/anim.gif"))

        updater(landscape = false).apply { isAnimatedContentProvider = { true } }.update(gifState)
        assertTrue(binding.btnPlayPauseCmd.isVisible)

        updater(landscape = true).apply { isAnimatedContentProvider = { true } }.update(gifState)
        assertTrue(binding.btnPlayPauseCmd.isVisible)

        updater(landscape = false, bigButtons = true).apply { isAnimatedContentProvider = { true } }.update(gifState)
        assertTrue(binding.btnPlayPauseCmd.isVisible)
    }

    @Test
    fun `animated webp image shows btnPlayPauseCmd while static image hides it`() {
        val webpState = state(file(MediaType.IMAGE, "/nonexistent/anim.webp"))

        updater(landscape = false).apply { isAnimatedContentProvider = { true } }.update(webpState)
        assertTrue(binding.btnPlayPauseCmd.isVisible)

        updater(landscape = false).apply { isAnimatedContentProvider = { false } }.update(webpState)
        assertFalse(binding.btnPlayPauseCmd.isVisible)
    }

    @Test
    fun `video, audio, live stream and hidden panel keep btnPlayPauseCmd hidden`() {
        val animatedUpdater = updater(landscape = true).apply { isAnimatedContentProvider = { true } }

        animatedUpdater.update(state(file(MediaType.VIDEO, "/nonexistent/clip.mp4")))
        assertFalse(binding.btnPlayPauseCmd.isVisible)

        animatedUpdater.update(state(file(MediaType.AUDIO, "/nonexistent/track.mp3")))
        assertFalse(binding.btnPlayPauseCmd.isVisible)

        animatedUpdater.update(
            state(file(MediaType.VIDEO, "https://example.com/live.m3u8")) {
                copy(resource = createMediaResource(id = SyntheticResourceIds.STREAM))
            }.also { assertTrue(it.isLiveVideoStream) }
        )
        assertFalse(binding.btnPlayPauseCmd.isVisible)

        animatedUpdater.update(
            state(file(MediaType.GIF, "/nonexistent/anim.gif")) {
                copy(showCommandPanel = false)
            }
        )
        assertFalse(binding.btnPlayPauseCmd.isVisible)
    }

    @Test
    fun `PiP mode keeps copy and move panels hidden even when command panel is active and destinations exist`() {
        addDestinationButtons()
        val pipUpdater = updater(inPipMode = { true })

        val videoState = state(file(MediaType.VIDEO, "/nonexistent/clip.mp4")) {
            copy(showCommandPanel = true, enableCopying = true, enableMoving = true)
        }
        pipUpdater.update(videoState)
        assertFalse(safeViews.copyToPanel.isVisible)
        assertFalse(safeViews.moveToPanel.isVisible)

        pipUpdater.update(videoState)
        assertFalse(safeViews.copyToPanel.isVisible)
        assertFalse(safeViews.moveToPanel.isVisible)

        val audioState = state(file(MediaType.AUDIO, "/nonexistent/track.flac")) {
            copy(showCommandPanel = true, enableCopying = true, enableMoving = true)
        }
        pipUpdater.update(audioState)
        assertFalse(safeViews.copyToPanel.isVisible)
        assertFalse(safeViews.moveToPanel.isVisible)
    }

    @Test
    fun `exiting PiP mode allows subsequent update to show copy panel again`() {
        addDestinationButtons()
        var inPip = true
        val pipAwareUpdater = updater(inPipMode = { inPip })
        val videoState = state(file(MediaType.VIDEO, "/nonexistent/clip.mp4")) {
            copy(showCommandPanel = true, enableCopying = true, enableMoving = true)
        }

        pipAwareUpdater.update(videoState)
        assertFalse(safeViews.copyToPanel.isVisible)

        inPip = false
        pipAwareUpdater.update(videoState)
        assertTrue(safeViews.copyToPanel.isVisible)
    }

    @Test
    fun `landscape bar hides image text settings on regular photo unless translation or ocr is enabled`() {
        val landscapeUpdater = updater(landscape = true)
        landscapeUpdater.update(state(file(MediaType.IMAGE, "/nonexistent/photo.jpg")))
        assertFalse(safeViews.btnImageTextSettingsCmd.isVisible)

        landscapeUpdater.update(
            state(file(MediaType.IMAGE, "/nonexistent/photo.jpg")) { copy(enableTranslation = true) }
        )
        assertTrue(safeViews.btnImageTextSettingsCmd.isVisible)

        landscapeUpdater.update(
            state(file(MediaType.IMAGE, "/nonexistent/photo.jpg")) { copy(enableOcr = true) }
        )
        assertTrue(safeViews.btnImageTextSettingsCmd.isVisible)
    }

    @Test
    fun `delete and rename are enabled for a file of every writable remote resource in all layouts`() {
        val remotes = mapOf(
            ResourceType.CLOUD to "cloud://google_drive/file-id",
            ResourceType.SMB to "smb://server/share/note.txt",
            ResourceType.SFTP to "sftp://server/note.txt",
            ResourceType.FTP to "ftp://server/note.txt",
        )
        remotes.forEach { (type, path) ->
            val remoteState = resourceState(type, path)
            listOf(
                updater(landscape = true),
                updater(landscape = false),
                updater(landscape = false, bigButtons = true),
            ).forEach { layoutUpdater ->
                binding.btnDeleteCmd.isEnabled = false
                safeViews.btnRenameCmd.isEnabled = false

                layoutUpdater.update(remoteState)

                assertTrue("delete on $type", binding.btnDeleteCmd.isEnabled)
                assertTrue("rename on $type", safeViews.btnRenameCmd.isEnabled)
                assertEquals(1f, binding.btnDeleteCmd.alpha, 0f)
            }
        }
    }

    @Test
    fun `a read-only cloud resource offers neither delete nor rename`() {
        updater().update(resourceState(ResourceType.CLOUD, "cloud://google_drive/file-id", isReadOnly = true))

        assertFalse(binding.btnDeleteCmd.isVisible)
        assertFalse(safeViews.btnRenameCmd.isVisible)
        assertFalse(binding.btnDeleteCmd.isEnabled)
    }

    @Test
    fun `a file on the paired watch offers no delete, rename or move`() {
        addDestinationButtons()

        updater().update(resourceState(ResourceType.WEAR_WATCH, "wear://watch/token/note.txt"))

        assertFalse(binding.btnDeleteCmd.isVisible)
        assertFalse(safeViews.btnRenameCmd.isVisible)
        assertFalse(safeViews.moveToPanel.isVisible)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `an unreadable local file keeps delete undimmed only until the probe answers`() {
        val panelUpdater = updater()
        // A hidden panel skips the settings pass, so the permission probe is the only queued coroutine.
        val unreadable = resourceState(ResourceType.LOCAL, "/nonexistent/note.txt").copy(showCommandPanel = false)

        panelUpdater.update(unreadable)
        assertFalse(binding.btnDeleteCmd.isEnabled)
        assertEquals(1f, binding.btnDeleteCmd.alpha, 0f)

        // The probe stats the file on the real IO dispatcher, so its answer is awaited in real time.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PROBE_TIMEOUT_SECONDS)
        while (binding.btnDeleteCmd.alpha == 1f && System.nanoTime() < deadline) {
            scope.runCurrent()
            panelUpdater.update(unreadable)
            Thread.sleep(PROBE_POLL_MS)
        }

        assertFalse(binding.btnDeleteCmd.isEnabled)
        assertTrue(binding.btnDeleteCmd.alpha < 1f)
        assertTrue(safeViews.btnRenameCmd.alpha < 1f)
    }

    private fun resourceState(type: ResourceType, path: String, isReadOnly: Boolean = false) =
        state(file(MediaType.TEXT, path)) {
            copy(resource = createMediaResource(type = type, isWritable = true, isReadOnly = isReadOnly))
        }

    private companion object {
        const val PROBE_TIMEOUT_SECONDS = 5L
        const val PROBE_POLL_MS = 5L
    }
}
