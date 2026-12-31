package com.sza.fastmediasorter.ui.launcher.helpers

import android.graphics.Rect
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Recognizes directional swipes from an eligible surface in its gesture area.
 *
 * Yields to scrolling: an upward swipe fires only at the lower desktop boundary, and a downward
 * swipe fires only at the upper boundary. Horizontal swipes do not inspect vertical scrolling; instead
 * the host may refuse the horizontal axis for a gesture that started inside a horizontally scrolling
 * child of its own gesture area.
 *
 * The Activity forwards its raw event stream before child dispatch, because the device can route a desktop
 * touch around the NestedScrollView. Each host supplies the area and eligibility policy that match
 * its own child interactions.
 */
class LauncherAllAppsGestureManager(
    private val container: View,
    private val viewport: View,
    private val isEnabled: () -> Boolean,
    private val isTouchOnInteractiveCell: (MotionEvent) -> Boolean,
    private val onSwipe: (DesktopSwipeDirection, Boolean) -> Unit,
    private val onDoubleTap: (() -> Unit)? = null,
    private val gestureArea: View = viewport,
    private val isGestureStartAllowed: (MotionEvent) -> Boolean = { event ->
        !isTouchOnInteractiveCell(event)
    },
    // S2728: a host whose surface carries a horizontally scrolling child answers false there, so the
    // child's own scroll is not also read as a desktop swipe. Vertical swipes stay unaffected.
    // Null falls back to [isGestureStartAllowed] so existing callers keep full-surface-only gating.
    private val isHorizontalSwipeAllowedAtStart: ((MotionEvent) -> Boolean)? = null,
) {

    enum class DesktopSwipeDirection {
        UP,
        DOWN,
        LEFT,
        RIGHT,
    }

    /** Optional per-direction gate so horizontal-only surfaces yield when no page or action exists. */
    var isHorizontalDirectionAvailable: (DesktopSwipeDirection) -> Boolean = { true }

    private val configuration = ViewConfiguration.get(container.context)

    private val viewportBounds = Rect()

    private var gestureStartedOnEligibleSurface = false
    private var verticalAndDoubleTapAllowedForGesture = false

    // Decided at ACTION_DOWN and held for the gesture: by the time the fling is classified the finger has
    // usually left the strip it started in, so the start point is the only trustworthy answer.
    private var horizontalSwipeAllowedForGesture = true
    private var startedOnHorizontalOnlySurface = false
    private var horizontalDragClaimed = false
    private var horizontalSwipeDispatched = false
    private var downX = 0f
    private var downY = 0f
    private var downRawX = 0f

    private var secondTapDownX = 0f
    private var secondTapDownY = 0f
    private var secondTapDownTime = 0L
    private var secondTapStayedTap = false

    private val detector = GestureDetector(
        container.context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            // The detector calls onDoubleTap on the second ACTION_DOWN, before it is known whether that
            // touch is a tap or the start of a swipe; the decision is taken on its ACTION_UP instead.
            override fun onDoubleTapEvent(e: MotionEvent): Boolean = handleDoubleTapEvent(e)

            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean = handleFling(e1, e2, velocityX, velocityY)
        }
    )

    /**
     * Receives the Activity's raw event stream. Returns true when a horizontal desktop drag has been
     * claimed or a horizontal swipe dispatched so the host cancels child dispatch (preventing slow
     * drags from triggering long-press menus or gadget flings).
     */
    fun onTouchEvent(event: MotionEvent): Boolean = when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> handleDown(event)
        MotionEvent.ACTION_POINTER_DOWN -> {
            if (!horizontalDragClaimed) {
                gestureStartedOnEligibleSurface = false
            }
            horizontalDragClaimed
        }
        MotionEvent.ACTION_MOVE -> handleMove(event)
        MotionEvent.ACTION_UP -> handleUp(event)
        MotionEvent.ACTION_CANCEL -> {
            if (gestureStartedOnEligibleSurface) {
                detector.onTouchEvent(event)
            }
            resetGestureState()
            false
        }
        else -> {
            if (gestureStartedOnEligibleSurface) {
                detector.onTouchEvent(event)
            }
            horizontalDragClaimed
        }
    }

    private fun handleDown(event: MotionEvent): Boolean {
        val inArea = isTouchWithinGestureArea(event)
        val fullAllowed = inArea && isGestureStartAllowed(event)
        val horizontalAllowed = inArea && (isHorizontalSwipeAllowedAtStart?.invoke(event) ?: fullAllowed)
        gestureStartedOnEligibleSurface = fullAllowed || horizontalAllowed
        verticalAndDoubleTapAllowedForGesture = fullAllowed
        horizontalSwipeAllowedForGesture = horizontalAllowed
        startedOnHorizontalOnlySurface = !fullAllowed && horizontalAllowed
        horizontalDragClaimed = false
        horizontalSwipeDispatched = false
        downX = event.x
        downY = event.y
        downRawX = event.rawX
        if (gestureStartedOnEligibleSurface) {
            detector.onTouchEvent(event)
        }
        return false
    }

    private fun handleMove(event: MotionEvent): Boolean {
        if (!gestureStartedOnEligibleSurface) return false
        detector.onTouchEvent(event)
        return when {
            !isEnabled() -> false
            horizontalDragClaimed -> true
            horizontalSwipeAllowedForGesture -> evaluateHorizontalMove(event)
            else -> false
        }
    }

    private fun evaluateHorizontalMove(event: MotionEvent): Boolean {
        val dx = event.x - downX
        val dy = event.y - downY
        return when {
            abs(dy) > configuration.scaledTouchSlop && abs(dy) >= abs(dx) -> {
                horizontalSwipeAllowedForGesture = false
                false
            }
            isDominantHorizontalMove(dx, dy) && isHorizontalCandidateAdmitted(horizontalDirectionFor(dx)) -> {
                horizontalDragClaimed = true
                true
            }
            else -> false
        }
    }

    private fun handleUp(event: MotionEvent): Boolean {
        if (!gestureStartedOnEligibleSurface) return false
        val wasClaimed = horizontalDragClaimed
        detector.onTouchEvent(event)
        if (wasClaimed && !horizontalSwipeDispatched && isEnabled()) {
            maybeDispatchSlowHorizontalSwipe(event)
        }
        val consumed = wasClaimed || horizontalSwipeDispatched
        resetGestureState()
        return consumed
    }

    private fun maybeDispatchSlowHorizontalSwipe(event: MotionEvent) {
        val dx = event.x - downX
        val dy = event.y - downY
        val minDistance = maxOf(
            configuration.scaledPagingTouchSlop * SLOW_SWIPE_SLOP_MULTIPLIER,
            viewport.width * SLOW_SWIPE_VIEWPORT_FRACTION,
        )
        if (abs(dx) < minDistance || abs(dx) <= abs(dy) * HORIZONTAL_DOMINANCE_RATIO) return
        val direction = horizontalDirectionFor(dx)
        if (isHorizontalCandidateAdmitted(direction)) {
            horizontalSwipeDispatched = true
            onSwipe(direction, startedOnRightHalf(downRawX))
        }
    }

    private fun isDominantHorizontalMove(dx: Float, dy: Float): Boolean =
        abs(dx) > configuration.scaledPagingTouchSlop && abs(dx) > abs(dy) * HORIZONTAL_DOMINANCE_RATIO

    private fun horizontalDirectionFor(dx: Float): DesktopSwipeDirection =
        if (dx < 0f) DesktopSwipeDirection.LEFT else DesktopSwipeDirection.RIGHT

    private fun isHorizontalCandidateAdmitted(direction: DesktopSwipeDirection): Boolean =
        !startedOnHorizontalOnlySurface || isHorizontalDirectionAvailable(direction)

    private fun resetGestureState() {
        gestureStartedOnEligibleSurface = false
        verticalAndDoubleTapAllowedForGesture = false
        horizontalSwipeAllowedForGesture = true
        startedOnHorizontalOnlySurface = false
        horizontalDragClaimed = false
        horizontalSwipeDispatched = false
    }

    private fun handleFling(
        e1: MotionEvent?,
        e2: MotionEvent,
        velocityX: Float,
        velocityY: Float,
    ): Boolean = e1
        ?.takeIf { isEnabled() }
        ?.let { classifyDirection(it, e2, velocityX, velocityY) }
        ?.takeIf(::isEligibleAtViewportBoundary)
        ?.takeIf(::isAxisAdmitted)
        ?.also { direction ->
            if (direction == DesktopSwipeDirection.LEFT || direction == DesktopSwipeDirection.RIGHT) {
                horizontalSwipeDispatched = true
            }
            onSwipe(direction, startedOnRightHalf(e1.rawX))
        } != null

    /**
     * A double tap is committed only when the second touch lifts after staying a tap. Committing on its
     * DOWN made a tap followed by a page swipe turn the screen off, and the detector then swallows that
     * swipe's fling, so the user got a black screen instead of a page change.
     */
    private fun handleDoubleTapEvent(event: MotionEvent): Boolean = when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
            secondTapDownX = event.x
            secondTapDownY = event.y
            secondTapDownTime = event.eventTime
            secondTapStayedTap = true
            false
        }
        MotionEvent.ACTION_MOVE -> {
            if (movedPastTapSlop(event)) secondTapStayedTap = false
            false
        }
        MotionEvent.ACTION_UP -> secondTouchWasTap(event) && handleDoubleTap()
        else -> false
    }

    private fun movedPastTapSlop(event: MotionEvent): Boolean =
        hypot(event.x - secondTapDownX, event.y - secondTapDownY) > configuration.scaledTouchSlop

    private fun secondTouchWasTap(event: MotionEvent): Boolean =
        secondTapStayedTap && event.eventTime - secondTapDownTime < ViewConfiguration.getLongPressTimeout()

    private fun handleDoubleTap(): Boolean {
        val callback = onDoubleTap
        if (callback == null || !isEnabled() || !verticalAndDoubleTapAllowedForGesture) return false
        callback()
        return true
    }

    private fun isTouchWithinGestureArea(event: MotionEvent): Boolean =
        gestureArea.getGlobalVisibleRect(viewportBounds) &&
            viewportBounds.contains(event.rawX.toInt(), event.rawY.toInt())

    private fun startedOnRightHalf(rawX: Float): Boolean =
        gestureArea.getGlobalVisibleRect(viewportBounds) && rawX >= viewportBounds.centerX()

    private fun classifyDirection(
        e1: MotionEvent,
        e2: MotionEvent,
        velocityX: Float,
        velocityY: Float,
    ): DesktopSwipeDirection? {
        val distanceX = e2.x - e1.x
        val distanceY = e2.y - e1.y
        val clearlyHorizontal = if (startedOnHorizontalOnlySurface) {
            abs(distanceX) > abs(distanceY) * HORIZONTAL_DOMINANCE_RATIO
        } else {
            abs(distanceX) > abs(distanceY)
        }
        return when {
            abs(distanceY) > abs(distanceX) -> verticalDirection(distanceY, velocityY)
            clearlyHorizontal -> horizontalDirection(distanceX, velocityX)
            else -> null
        }
    }

    private fun verticalDirection(distance: Float, velocity: Float): DesktopSwipeDirection? = when {
        distance < -configuration.scaledPagingTouchSlop &&
            velocity < -configuration.scaledMinimumFlingVelocity -> DesktopSwipeDirection.UP
        distance > configuration.scaledPagingTouchSlop &&
            velocity > configuration.scaledMinimumFlingVelocity -> DesktopSwipeDirection.DOWN
        else -> null
    }

    private fun horizontalDirection(distance: Float, velocity: Float): DesktopSwipeDirection? = when {
        distance < -configuration.scaledPagingTouchSlop &&
            velocity < -configuration.scaledMinimumFlingVelocity -> DesktopSwipeDirection.LEFT
        distance > configuration.scaledPagingTouchSlop &&
            velocity > configuration.scaledMinimumFlingVelocity -> DesktopSwipeDirection.RIGHT
        else -> null
    }

    private fun isEligibleAtViewportBoundary(direction: DesktopSwipeDirection): Boolean = when (direction) {
        DesktopSwipeDirection.UP -> !viewport.canScrollVertically(1)
        DesktopSwipeDirection.DOWN -> !viewport.canScrollVertically(-1)
        DesktopSwipeDirection.LEFT,
        DesktopSwipeDirection.RIGHT,
        -> true
    }

    /** S2728: the axis the gesture ended up on, judged against where it started. */
    private fun isAxisAdmitted(direction: DesktopSwipeDirection): Boolean = when (direction) {
        DesktopSwipeDirection.LEFT,
        DesktopSwipeDirection.RIGHT,
        -> horizontalSwipeAllowedForGesture && isHorizontalCandidateAdmitted(direction)
        DesktopSwipeDirection.UP,
        DesktopSwipeDirection.DOWN,
        -> verticalAndDoubleTapAllowedForGesture
    }

    private companion object {
        const val HORIZONTAL_DOMINANCE_RATIO = 1.5f
        const val SLOW_SWIPE_SLOP_MULTIPLIER = 2f
        const val SLOW_SWIPE_VIEWPORT_FRACTION = 0.15f
    }
}
