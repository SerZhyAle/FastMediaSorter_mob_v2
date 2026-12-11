package com.sza.fastmediasorter.ui.common

import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import androidx.core.view.children
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import kotlin.math.sign

/**
 * Activity-level bridge around [MouseEventHandler].
 *
 * Keeps the default mouse contract small and conservative:
 * - wheel is routed only when the Activity provides an explicit scroll target,
 *   or when the currently-focused view or one of its ancestors is scrollable;
 * - right-click / back / forward fall back to Activity hooks;
 * - screen-specific surfaces can override the hooks in BaseActivity descendants
 *   without re-implementing mouse parsing.
 */
class ActivityMouseDispatchHelper(
    private val rootViewProvider: () -> View?,
    private val focusedViewProvider: () -> View?,
    private val scrollTargetProvider: () -> View?,
    private val onContextClick: (View, Float, Float) -> Unit,
    private val onMiddleClick: (View) -> Unit,
    private val onNavigateBack: (View) -> Unit,
    private val onNavigateForward: (View) -> Unit,
) {

    private val mouseHandler = MouseEventHandler(
        // Activity-level helper owns only secondary buttons, wheel and hover. The primary (left)
        // click must pass through to the view under the cursor, so it is never consumed here.
        consumePrimaryClick = false,
        callbacks = object : MouseEventHandler.MouseEventCallbacks {
            override fun onRightClick(view: View, x: Float, y: Float) {
                resolveInteractionTarget()?.let { onContextClick(it, x, y) }
            }

            override fun onMiddleClick(view: View) {
                resolveInteractionTarget()?.let(onMiddleClick)
            }

            override fun onScrollWheel(
                view: View,
                deltaY: Float,
                deltaX: Float,
                withShift: Boolean,
                withCtrl: Boolean,
            ) {
                val scrollFactor = view.context.resources.displayMetrics.density * 64f
                val dx = (-deltaX * scrollFactor).toInt()
                val dy = (-deltaY * scrollFactor).toInt()
                resolveScrollTarget(dx, dy)?.scrollBy(dx, dy)
            }

            override fun onNavigateBack(view: View) {
                resolveInteractionTarget()?.let(onNavigateBack)
            }

            override fun onNavigateForward(view: View) {
                resolveInteractionTarget()?.let(onNavigateForward)
            }
        }
    )

    fun handleTouchEvent(event: MotionEvent?): Boolean {
        val root = rootViewProvider() ?: return false
        val inputEvent = event ?: return false
        return mouseHandler.handleMotionEvent(root, inputEvent)
    }

    fun handleGenericMotionEvent(event: MotionEvent?): Boolean {
        val root = rootViewProvider() ?: return false
        val inputEvent = event ?: return false
        return mouseHandler.handleGenericMotionEvent(root, inputEvent)
    }

    private fun resolveInteractionTarget(): View? = focusedViewProvider() ?: rootViewProvider()

    private fun resolveScrollTarget(dx: Int, dy: Int): View? {
        val explicitTarget = scrollTargetProvider()?.let { findBoundedScrollTarget(it, dx, dy) }
        // No usable explicit target: take the focused view, else its nearest ancestor that can
        // scroll. Without this, a mouse-only user on a long form cannot wheel-scroll to a field or
        // the Save button when focus sits on a non-scrollable child. S0289.
        return explicitTarget ?: generateSequence(focusedViewProvider()) { it.parent as? View }
            .firstOrNull { takesBoundedScroll(it, dx, dy) }
    }
}

/**
 * The view at or under [view] that can take this delta and stop at its own content bounds, or null.
 * `View.scrollBy` is clamped only by containers that override it; on any other view it shifts the
 * whole content off screen. A [ViewPager2] is such a view although it answers `canScroll*` for its
 * inner pager, so it resolves to a scroll container inside its current page.
 */
fun findBoundedScrollTarget(view: View, dx: Int, dy: Int): View? {
    if (takesBoundedScroll(view, dx, dy)) return view
    val candidates = when (view) {
        is ViewPager2 -> sequenceOf(view.currentPage()).filterNotNull()
        is ViewGroup -> view.children.filter { it.isVisible }
        else -> emptySequence()
    }
    return candidates.firstNotNullOfOrNull { findBoundedScrollTarget(it, dx, dy) }
}

private fun takesBoundedScroll(view: View, dx: Int, dy: Int): Boolean {
    val clampsOwnScroll = when (view) {
        is ScrollView, is NestedScrollView, is HorizontalScrollView, is WebView -> true
        // The pager's own list is excluded: a raw delta would leave it parked between two pages.
        is RecyclerView -> view.parent !is ViewPager2
        else -> false
    }
    val vertical = dy != 0 && view.canScrollVertically(dy.sign)
    val horizontal = dx != 0 && view.canScrollHorizontally(dx.sign)
    return clampsOwnScroll && (vertical || horizontal)
}

private fun ViewPager2.currentPage(): View? =
    (getChildAt(0) as? RecyclerView)?.layoutManager?.findViewByPosition(currentItem)