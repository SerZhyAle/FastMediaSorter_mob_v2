package com.sza.fastmediasorter.ui.player.helpers

import android.app.Activity
import android.content.ComponentName
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.view.View
import android.widget.ImageButton
import androidx.core.view.isVisible
import androidx.media3.ui.PlayerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.ui.main.MainActivity
import com.sza.fastmediasorter.ui.player.PlayerActivity
import com.sza.fastmediasorter.ui.player.StandalonePlayerActivity
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PictureInPictureManagerTest {

    private lateinit var activity: Activity
    private lateinit var playerView: PlayerView
    private var manager: PictureInPictureManager? = null

    @Before
    fun setUp() {
        activity = spyk(Robolectric.buildActivity(Activity::class.java).setup().get())
        Shadows.shadowOf(activity.packageManager)
            .setSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE, true)
        playerView = mockk(relaxed = true)
    }

    @After
    fun tearDown() {
        manager?.release()
    }

    private fun viewWithId(id: Int, visibility: Int): View = View(activity).apply {
        this.id = id
        this.visibility = visibility
    }

    private fun createManager(
        pv: PlayerView = playerView,
        chrome: List<View>,
        isVideoPlaying: () -> Boolean = { true },
    ): PictureInPictureManager = PictureInPictureManager(
        activity = activity,
        playerView = pv,
        chromeToHide = chrome,
        getPlayer = { null },
        onPlay = {},
        onPause = {},
        isVideoPlaying = isVideoPlaying,
    ).also { manager = it }

    @Test
    fun `entering and exiting PiP hides chrome and restores exact prior visibilities`() {
        val topPanel = viewWithId(R.id.topCommandPanel, View.VISIBLE)
        val copyPanel = viewWithId(R.id.copyToPanel, View.INVISIBLE)
        val toolbar = viewWithId(R.id.toolbar, View.GONE)
        val pip = createManager(chrome = listOf(topPanel, copyPanel, toolbar))

        pip.onPictureInPictureModeChanged(true)

        assertTrue(pip.isInPipMode)
        assertEquals(View.GONE, topPanel.visibility)
        assertEquals(View.GONE, copyPanel.visibility)
        assertEquals(View.GONE, toolbar.visibility)
        verify { playerView.useController = false }

        pip.onPictureInPictureModeChanged(false)

        assertFalse(pip.isInPipMode)
        assertEquals(View.VISIBLE, topPanel.visibility)
        assertEquals(View.INVISIBLE, copyPanel.visibility)
        assertEquals(View.GONE, toolbar.visibility)
        verify { playerView.useController = true }
        verify { playerView.showController() }
    }

    @Test
    fun `repeated PiP entry callbacks do not overwrite saved visibilities with GONE`() {
        val topPanel = viewWithId(R.id.topCommandPanel, View.VISIBLE)
        val copyPanel = viewWithId(R.id.copyToPanel, View.VISIBLE)
        val movePanel = viewWithId(R.id.moveToPanel, View.INVISIBLE)
        val pip = createManager(chrome = listOf(topPanel, copyPanel, movePanel))

        pip.onPictureInPictureModeChanged(true)
        pip.onPictureInPictureModeChanged(true)
        pip.onPictureInPictureModeChanged(false)

        assertEquals(View.VISIBLE, topPanel.visibility)
        assertEquals(View.VISIBLE, copyPanel.visibility)
        assertEquals(View.INVISIBLE, movePanel.visibility)
    }

    @Test
    fun `rebind during PiP hides fresh views and restores pre-PiP visibilities by id on exit`() {
        val oldTopPanel = viewWithId(R.id.topCommandPanel, View.VISIBLE)
        val oldCopyPanel = viewWithId(R.id.copyToPanel, View.VISIBLE)
        val oldMovePanel = viewWithId(R.id.moveToPanel, View.VISIBLE)
        val oldToolbar = viewWithId(R.id.toolbar, View.GONE)
        val pip = createManager(chrome = listOf(oldTopPanel, oldCopyPanel, oldMovePanel, oldToolbar))

        pip.onPictureInPictureModeChanged(true)

        val newPlayerView = mockk<PlayerView>(relaxed = true)
        val newTopPanel = viewWithId(R.id.topCommandPanel, View.VISIBLE)
        val newCopyPanel = viewWithId(R.id.copyToPanel, View.VISIBLE)
        val newMovePanel = viewWithId(R.id.moveToPanel, View.VISIBLE)
        val newToolbar = viewWithId(R.id.toolbar, View.VISIBLE)

        pip.rebind(newPlayerView, listOf(newTopPanel, newCopyPanel, newMovePanel, newToolbar))

        assertEquals(View.GONE, newTopPanel.visibility)
        assertEquals(View.GONE, newCopyPanel.visibility)
        assertEquals(View.GONE, newMovePanel.visibility)
        assertEquals(View.GONE, newToolbar.visibility)
        verify { newPlayerView.useController = false }

        pip.onPictureInPictureModeChanged(false)

        assertEquals(View.VISIBLE, newTopPanel.visibility)
        assertEquals(View.VISIBLE, newCopyPanel.visibility)
        assertEquals(View.VISIBLE, newMovePanel.visibility)
        assertEquals(View.GONE, newToolbar.visibility)
        verify { newPlayerView.useController = true }
        verify { newPlayerView.showController() }
    }

    @Test
    fun `rebind preserves PiP button configuration`() {
        val oldButton = ImageButton(activity)
        val newButton = ImageButton(activity).apply { isVisible = false }
        every { playerView.findViewById<ImageButton>(R.id.btnPictureInPicture) } returns oldButton
        val newPlayerView = mockk<PlayerView>(relaxed = true) {
            every { findViewById<ImageButton>(R.id.btnPictureInPicture) } returns newButton
        }
        val pip = createManager(chrome = emptyList())

        pip.setupPipButton(enablePip = true, isAudio = false)
        assertTrue(pip.isEnabled)
        assertTrue(oldButton.isVisible)

        pip.rebind(newPlayerView, emptyList())
        assertTrue(pip.isEnabled)
        assertTrue(newButton.isVisible)

        pip.setupPipButton(enablePip = true, isAudio = true)
        assertFalse(pip.isEnabled)
        assertFalse(newButton.isVisible)
    }

    @Test
    fun `onUserLeaveHint does not enter PiP when isVideoPlaying returns false`() {
        val pip = createManager(chrome = emptyList(), isVideoPlaying = { false })

        pip.onUserLeaveHint(enablePip = true)

        verify(exactly = 0) { activity.enterPictureInPictureMode(any()) }
    }

    // The Int-flags overload: Robolectric's package manager does not implement the ComponentInfoFlags one.
    @Suppress("DEPRECATION")
    @Test
    fun `PlayerActivity manifest isolates taskAffinity while preserving standard launchMode`() {
        val app = RuntimeEnvironment.getApplication()
        val mainInfo = app.packageManager.getActivityInfo(
            ComponentName(app, MainActivity::class.java),
            0,
        )
        val playerInfo = app.packageManager.getActivityInfo(
            ComponentName(app, PlayerActivity::class.java),
            0,
        )
        val standaloneInfo = app.packageManager.getActivityInfo(
            ComponentName(app, StandalonePlayerActivity::class.java),
            0,
        )

        assertNotEquals(
            "PlayerActivity must not share MainActivity taskAffinity",
            mainInfo.taskAffinity,
            playerInfo.taskAffinity,
        )
        assertNotEquals(
            "PlayerActivity must not share StandalonePlayerActivity taskAffinity",
            standaloneInfo.taskAffinity,
            playerInfo.taskAffinity,
        )
        assertEquals(
            "PlayerActivity must keep standard launchMode for multi-window tear-off and ActivityResult",
            ActivityInfo.LAUNCH_MULTIPLE,
            playerInfo.launchMode,
        )
        assertTrue(
            "PlayerActivity must auto-remove isolated PiP/widget tasks from Recents on finish",
            (playerInfo.flags and ActivityInfo.FLAG_AUTO_REMOVE_FROM_RECENTS) != 0,
        )
    }
}
