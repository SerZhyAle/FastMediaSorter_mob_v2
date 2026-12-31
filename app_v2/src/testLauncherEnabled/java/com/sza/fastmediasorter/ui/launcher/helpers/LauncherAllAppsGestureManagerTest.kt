package com.sza.fastmediasorter.ui.launcher.helpers

import android.app.Activity
import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.webkit.WebView
import android.widget.EditText
import android.widget.FrameLayout
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.ui.launcher.grid.LauncherDesktopLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LauncherAllAppsGestureManagerTest {

    private val context: Context = RuntimeEnvironment.getApplication()

    @Test
    fun `upward swipe dispatches at the bottom boundary`() {
        val harness = GestureHarness(canScrollDown = false)

        harness.swipe(fromX = 100f, fromY = 300f, toX = 100f, toY = 100f)

        assertEquals(listOf(LauncherAllAppsGestureManager.DesktopSwipeDirection.UP), harness.swipes)
    }

    @Test
    fun `upward swipe does not dispatch before the bottom boundary`() {
        val harness = GestureHarness(canScrollDown = true)

        harness.swipe(fromX = 100f, fromY = 300f, toX = 100f, toY = 100f)

        assertTrue(harness.swipes.isEmpty())
    }

    @Test
    fun `upward swipe dispatches on an unscrollable desktop`() {
        val harness = GestureHarness(canScrollDown = false, canScrollUp = false)

        harness.swipe(fromX = 100f, fromY = 300f, toX = 100f, toY = 100f)

        assertEquals(listOf(LauncherAllAppsGestureManager.DesktopSwipeDirection.UP), harness.swipes)
    }

    @Test
    fun `swipe does not dispatch in edit mode`() {
        val harness = GestureHarness(isEnabled = false)

        harness.swipe(fromX = 100f, fromY = 300f, toX = 100f, toY = 100f)

        assertTrue(harness.swipes.isEmpty())
    }

    @Test
    fun `equal diagonal swipe is rejected`() {
        val harness = GestureHarness()

        harness.swipe(fromX = 100f, fromY = 300f, toX = 300f, toY = 100f)

        assertTrue(harness.swipes.isEmpty())
    }

    @Test
    fun `horizontal swipe dispatches without vertical boundary checks`() {
        val harness = GestureHarness(canScrollDown = true, canScrollUp = true)

        harness.swipe(fromX = 100f, fromY = 100f, toX = 300f, toY = 100f)

        assertEquals(listOf(LauncherAllAppsGestureManager.DesktopSwipeDirection.RIGHT), harness.swipes)
    }

    @Test
    fun `swipe starting outside the viewport does not dispatch`() {
        val harness = GestureHarness(canScrollDown = false)

        val outside = VIEWPORT_SIZE + 100f
        harness.swipe(fromX = outside, fromY = outside + 200f, toX = outside, toY = outside)

        assertTrue(harness.swipes.isEmpty())
    }

    @Test
    fun `swipe starting on an eligible interactive cell dispatches`() {
        val harness = GestureHarness(
            startsOnInteractiveCell = true,
            isGestureStartAllowed = true,
        )

        harness.swipe(fromX = 100f, fromY = 300f, toX = 100f, toY = 100f)

        assertEquals(listOf(LauncherAllAppsGestureManager.DesktopSwipeDirection.UP), harness.swipes)
    }

    @Test
    fun `double tap on free desktop dispatches callback`() {
        val harness = GestureHarness()

        harness.doubleTap()

        assertEquals(1, harness.doubleTaps)
    }

    @Test
    fun `double tap on excluded gadget does not dispatch callback`() {
        val harness = GestureHarness(startsOnInteractiveCell = true)

        harness.doubleTap()

        assertEquals(0, harness.doubleTaps)
    }

    @Test
    fun `tap followed at once by a page swipe does not dispatch the double tap callback`() {
        val harness = GestureHarness()

        harness.tapThenSwipe()

        assertEquals(0, harness.doubleTaps)
    }

    @Test
    fun `second touch held past the long press timeout does not dispatch the double tap callback`() {
        val harness = GestureHarness()

        harness.tapThenHold()

        assertEquals(0, harness.doubleTaps)
    }

    @Test
    fun `horizontal swipe starting on horizontal-only gadget surface dispatches and cancels children`() {
        val harness = GestureHarness(
            isGestureStartAllowed = false,
            isHorizontalSwipeAllowedAtStart = true,
        )

        val consumed = harness.swipe(fromX = 100f, fromY = 200f, toX = 350f, toY = 200f)

        assertEquals(listOf(LauncherAllAppsGestureManager.DesktopSwipeDirection.RIGHT), harness.swipes)
        assertTrue(consumed.any { it })
    }

    @Test
    fun `vertical swipe starting on horizontal-only gadget surface is rejected`() {
        val harness = GestureHarness(
            isGestureStartAllowed = false,
            isHorizontalSwipeAllowedAtStart = true,
        )

        val consumed = harness.swipe(fromX = 100f, fromY = 300f, toX = 100f, toY = 100f)

        assertTrue(harness.swipes.isEmpty())
        assertTrue(consumed.none { it })
    }

    @Test
    fun `double tap starting on horizontal-only gadget surface does not dispatch callback`() {
        val harness = GestureHarness(
            isGestureStartAllowed = false,
            isHorizontalSwipeAllowedAtStart = true,
        )

        harness.doubleTap()

        assertEquals(0, harness.doubleTaps)
    }

    @Test
    fun `slow horizontal swipe claims move to cancel long press and dispatches on up`() {
        val harness = GestureHarness(
            isGestureStartAllowed = false,
            isHorizontalSwipeAllowedAtStart = true,
        )

        val consumed = harness.slowSwipe(fromX = 100f, fromY = 200f, toX = 350f, toY = 200f)

        assertTrue(consumed[1])
        assertTrue(consumed[2])
        assertEquals(listOf(LauncherAllAppsGestureManager.DesktopSwipeDirection.RIGHT), harness.swipes)
    }

    @Test
    fun `vertical scroll turning sideways does not hijack into horizontal swipe`() {
        val harness = GestureHarness(
            isGestureStartAllowed = false,
            isHorizontalSwipeAllowedAtStart = true,
        )

        val consumed = harness.verticalThenHorizontal(startX = 100f, startY = 300f)

        assertTrue(harness.swipes.isEmpty())
        assertTrue(consumed.none { it })
    }

    @Test
    fun `horizontal swipe on gadget yields when direction has no available action`() {
        val harness = GestureHarness(
            isGestureStartAllowed = false,
            isHorizontalSwipeAllowedAtStart = true,
            isHorizontalDirectionAvailable = { false },
        )

        val consumed = harness.swipe(fromX = 100f, fromY = 200f, toX = 350f, toY = 200f)

        assertTrue(harness.swipes.isEmpty())
        assertTrue(consumed.none { it })
    }

    @Test
    @Config(qualifiers = "w1200dp-h1200dp-mdpi")
    fun `desktop layout admits plain gadgets and unfocused empty edit text but refuses consumers`() {
        val host = FrameLayout(context)
        val gridScroll = FrameLayout(context)
        val desktop = LauncherDesktopLayout(context)
        val pageIndicator = View(context).apply { visibility = View.VISIBLE }
        val plainGadget = FrameLayout(context).apply { id = R.id.cardLauncherGadget }
        val emptyEditor = EditText(context)
        val filledEditor = EditText(context).apply { setText("query") }
        val focusedEditor = EditText(context)
        val hScrollChild = object : View(context) {
            override fun canScrollHorizontally(direction: Int): Boolean = true
        }
        val webView = WebView(context)
        val consumerGadget = FrameLayout(context).apply { id = R.id.cardLauncherGadget }

        plainGadget.addView(emptyEditor)
        consumerGadget.addView(filledEditor)
        consumerGadget.addView(focusedEditor)
        consumerGadget.addView(hScrollChild)
        consumerGadget.addView(webView)
        desktop.addView(plainGadget)
        desktop.addView(consumerGadget)
        gridScroll.addView(desktop)
        host.addView(gridScroll)
        host.addView(pageIndicator)
        // A detached view reports (0, 0) as its place on screen, so the subtree hit test needs a real window.
        Robolectric.buildActivity(Activity::class.java).setup().get().setContentView(host)

        host.layout(0, 0, 1000, 1000)
        gridScroll.layout(0, 0, 1000, 800)
        desktop.layout(0, 0, 1000, 800)
        plainGadget.layout(0, 0, 400, 300)
        emptyEditor.layout(20, 20, 380, 120)
        consumerGadget.layout(0, 300, 400, 700)
        filledEditor.layout(0, 0, 200, 100)
        focusedEditor.layout(200, 0, 400, 100)
        hScrollChild.layout(0, 100, 200, 200)
        // Robolectric's WebView hands setFrame() to an absent provider, so layout() would leave it empty.
        webView.left = 200
        webView.top = 100
        webView.right = 400
        webView.bottom = 200
        pageIndicator.layout(450, 800, 550, 860)
        focusedEditor.requestFocus()

        val origin = IntArray(2).also(host::getLocationOnScreen)
        fun allowsAt(x: Float, y: Float) = desktop.allowsHorizontalSwipeAtScreenPosition(
            gridScroll,
            pageIndicator,
            origin[0] + x,
            origin[1] + y,
        )

        assertTrue(allowsAt(10f, 10f))
        assertTrue(allowsAt(100f, 50f))
        assertFalse(allowsAt(50f, 350f))
        assertFalse(allowsAt(250f, 350f))
        assertFalse(allowsAt(50f, 450f))
        assertFalse(allowsAt(250f, 450f))
        assertTrue(allowsAt(100f, 830f))
        assertFalse(allowsAt(100f, 900f))
    }

    private inner class GestureHarness(
        canScrollDown: Boolean = false,
        canScrollUp: Boolean = false,
        isEnabled: Boolean = true,
        startsOnInteractiveCell: Boolean = false,
        isGestureStartAllowed: Boolean? = null,
        isHorizontalSwipeAllowedAtStart: Boolean? = null,
        isHorizontalDirectionAvailable: (LauncherAllAppsGestureManager.DesktopSwipeDirection) -> Boolean = { true },
    ) {
        val container = View(context)
        val swipes = mutableListOf<LauncherAllAppsGestureManager.DesktopSwipeDirection>()
        var doubleTaps = 0

        private val viewport = object : View(context) {
            override fun canScrollVertically(direction: Int): Boolean = when (direction) {
                1 -> canScrollDown
                -1 -> canScrollUp
                else -> false
            }
        }

        init {
            // getGlobalVisibleRect() is false on a zero-sized view, which would close the
            // manager's viewport gate for every event and make each assertion below vacuous.
            viewport.layout(0, 0, VIEWPORT_SIZE, VIEWPORT_SIZE)
        }

        private val manager = LauncherAllAppsGestureManager(
            container = container,
            viewport = viewport,
            isEnabled = { isEnabled },
            isTouchOnInteractiveCell = { startsOnInteractiveCell },
            onSwipe = { direction, _ -> swipes.add(direction) },
            onDoubleTap = { doubleTaps++ },
            isGestureStartAllowed = { isGestureStartAllowed ?: !startsOnInteractiveCell },
            isHorizontalSwipeAllowedAtStart = isHorizontalSwipeAllowedAtStart?.let { allowed -> { allowed } },
        ).apply {
            this.isHorizontalDirectionAvailable = isHorizontalDirectionAvailable
        }

        fun swipe(fromX: Float, fromY: Float, toX: Float, toY: Float): List<Boolean> = listOf(
            manager.onTouchEvent(event(MotionEvent.ACTION_DOWN, 0L, fromX, fromY)),
            manager.onTouchEvent(
                event(
                    MotionEvent.ACTION_MOVE,
                    FLING_DURATION_MS / 2,
                    (fromX + toX) / 2,
                    (fromY + toY) / 2,
                )
            ),
            manager.onTouchEvent(event(MotionEvent.ACTION_UP, FLING_DURATION_MS, toX, toY)),
        )

        fun slowSwipe(fromX: Float, fromY: Float, toX: Float, toY: Float): List<Boolean> = listOf(
            manager.onTouchEvent(event(MotionEvent.ACTION_DOWN, 0L, fromX, fromY)),
            manager.onTouchEvent(
                event(
                    MotionEvent.ACTION_MOVE,
                    SLOW_SWIPE_DURATION_MS / 2,
                    (fromX + toX) / 2,
                    (fromY + toY) / 2,
                )
            ),
            manager.onTouchEvent(event(MotionEvent.ACTION_UP, SLOW_SWIPE_DURATION_MS, toX, toY)),
        )

        fun verticalThenHorizontal(startX: Float, startY: Float): List<Boolean> = listOf(
            manager.onTouchEvent(event(MotionEvent.ACTION_DOWN, 0L, startX, startY)),
            manager.onTouchEvent(event(MotionEvent.ACTION_MOVE, 60L, startX, startY - 80f)),
            manager.onTouchEvent(event(MotionEvent.ACTION_MOVE, 140L, startX + 260f, startY - 80f)),
            manager.onTouchEvent(event(MotionEvent.ACTION_UP, 220L, startX + 260f, startY - 80f)),
        )

        fun doubleTap() {
            manager.onTouchEvent(event(MotionEvent.ACTION_DOWN, 0L, 100f, 100f))
            manager.onTouchEvent(event(MotionEvent.ACTION_UP, 50L, 100f, 100f))
            manager.onTouchEvent(event(MotionEvent.ACTION_DOWN, 100L, 100f, 100f))
            manager.onTouchEvent(event(MotionEvent.ACTION_UP, 150L, 100f, 100f))
        }

        fun tapThenSwipe() {
            manager.onTouchEvent(event(MotionEvent.ACTION_DOWN, 0L, 100f, 100f))
            manager.onTouchEvent(event(MotionEvent.ACTION_UP, 50L, 100f, 100f))
            manager.onTouchEvent(event(MotionEvent.ACTION_DOWN, 100L, 100f, 100f))
            manager.onTouchEvent(event(MotionEvent.ACTION_MOVE, 150L, 200f, 100f))
            manager.onTouchEvent(event(MotionEvent.ACTION_UP, 200L, 300f, 100f))
        }

        fun tapThenHold() {
            manager.onTouchEvent(event(MotionEvent.ACTION_DOWN, 0L, 100f, 100f))
            manager.onTouchEvent(event(MotionEvent.ACTION_UP, 50L, 100f, 100f))
            manager.onTouchEvent(event(MotionEvent.ACTION_DOWN, 100L, 100f, 100f))
            manager.onTouchEvent(event(MotionEvent.ACTION_UP, 100L + HOLD_DURATION_MS, 100f, 100f))
        }

        private fun event(action: Int, eventTime: Long, x: Float, y: Float): MotionEvent =
            MotionEvent.obtain(0L, eventTime, action, x, y, 0)
    }

    private companion object {
        const val FLING_DURATION_MS = 100L
        const val SLOW_SWIPE_DURATION_MS = 650L

        /** Past the platform long-press timeout (500 ms), so the second touch is a press, not a tap. */
        const val HOLD_DURATION_MS = 700L

        /** Large enough to contain every in-viewport coordinate the tests send. */
        const val VIEWPORT_SIZE = 1000
    }
}
