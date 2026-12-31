package com.sza.fastmediasorter.ui.browse.managers

import android.app.Activity
import android.os.Build
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ActivityBrowseBinding
import com.sza.fastmediasorter.utils.getStatusBarHeightSafe
import com.sza.fastmediasorter.utils.isShortWindowSearchTyping
import com.sza.fastmediasorter.utils.setStatusBarHidden

/**
 * Applies edge-to-edge window insets to BrowseActivity layout.
 * Pushes top bar below status bar and bottom bar above navigation bar.
 *
 * Extracted from BrowseActivity (Wave 1.5 decomposition - IV.1).
 */
object BrowseEdgeToEdgeHelper {

    fun apply(binding: ActivityBrowseBinding) {
        val topBarOrigPaddingLeft = binding.layoutControls.paddingLeft
        val topBarOrigPaddingTop = binding.layoutControls.paddingTop
        val topBarOrigPaddingRight = binding.layoutControls.paddingRight
        val topBarOrigPaddingBottom = binding.layoutControls.paddingBottom

        // S2368: layoutSearch is constrained to the same parent top as layoutControls and swaps
        // places with it, so it needs the same status-bar inset. Without it the overlay drew from
        // y=0 while the bar it replaces sat at y=147 - its close button landed inside the status
        // bar's own window, which consumed the touch, leaving no way to dismiss the search.
        val searchOrigPaddingLeft = binding.layoutSearch.paddingLeft
        val searchOrigPaddingTop = binding.layoutSearch.paddingTop
        val searchOrigPaddingRight = binding.layoutSearch.paddingRight
        val searchOrigPaddingBottom = binding.layoutSearch.paddingBottom

        val rootOrigPaddingBottom = binding.root.paddingBottom

        // S5336: only a status bar this listener hid is shown again.
        var statusBarHidden = false

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val typing = isShortSearchTyping(binding, insets)
            if (typing != statusBarHidden) {
                statusBarHidden = typing
                (binding.root.context as? Activity)?.window?.setStatusBarHidden(typing)
            }
            // The safe lookup falls back to the platform dimen, which would keep the hidden bar's band.
            val statusBarHeight = if (typing) {
                insets.getInsets(WindowInsetsCompat.Type.displayCutout()).top
            } else {
                insets.getStatusBarHeightSafe(binding.root.resources)
            }

            // S4852: nothing else lifts the bottom strips above the keyboard on an edge-to-edge window,
            // so the "Filters: .." line sat under it exactly while a search was being typed.
            val rootBottom = rootOrigPaddingBottom + imeBottom(insets)
            if (binding.root.paddingBottom != rootBottom) {
                binding.root.updatePadding(bottom = rootBottom)
            }

            // S5441: in landscape the cutout and a side navigation bar take a strip on the left or right.
            // Padding the root keeps the toolbar, list and bottom strips out of it; top and bottom are above.
            val sideInsets = insets.getInsets(
                WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.navigationBars()
            )
            if (binding.root.paddingLeft != sideInsets.left || binding.root.paddingRight != sideInsets.right) {
                binding.root.updatePadding(left = sideInsets.left, right = sideInsets.right)
            }

            binding.layoutControls.setPadding(
                topBarOrigPaddingLeft,
                topBarOrigPaddingTop + statusBarHeight,
                topBarOrigPaddingRight,
                topBarOrigPaddingBottom
            )

            binding.layoutSearch.setPadding(
                searchOrigPaddingLeft,
                searchOrigPaddingTop + statusBarHeight,
                searchOrigPaddingRight,
                searchOrigPaddingBottom
            )

            applyBottomInsets(binding, insets)

            insets
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    /**
     * Settles every navigation-bar inset below the file list: which bottom strip carries it, and how
     * much height the list itself must reserve. Call after any bottom-bar visibility change - the
     * insets listener alone does not fire on those.
     */
    fun applyBottomInsets(binding: ActivityBrowseBinding, insets: WindowInsetsCompat? = null) {
        val rootInsets = insets ?: ViewCompat.getRootWindowInsets(binding.root)
        applyShortSearchChrome(binding, rootInsets != null && isShortSearchTyping(binding, rootInsets))
        // The keyboard covers the navigation-bar band and the root is already lifted above it, so
        // counting the nav inset again would leave an empty band between the strip and the keyboard.
        val navBottom = if (rootInsets == null || imeBottom(rootInsets) > 0) {
            0
        } else {
            rootInsets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
        }
        applyBottomStripInsets(binding, navBottom)
        applyNowPlayingBarInset(binding, navBottom)
        applyListBottomInset(binding, navBottom)
        applyScrollStripInset(binding, navBottom)
    }

    private fun isShortSearchTyping(binding: ActivityBrowseBinding, insets: WindowInsetsCompat): Boolean =
        binding.root.resources.isShortWindowSearchTyping(binding.layoutSearch.isVisible, imeBottom(insets))

    /**
     * S5336: the resource line and the filter strip give their rows to the results; kept, they also
     * drew over each other. The filter strip is otherwise shown exactly when it has text.
     */
    private fun applyShortSearchChrome(binding: ActivityBrowseBinding, typing: Boolean) {
        binding.layoutResourceInfo.isVisible = !typing
        binding.tvFilterWarning.isVisible = !typing && binding.tvFilterWarning.text.isNotEmpty()
    }

    /**
     * The lower scroll strip is anchored to the bottom of the list, which already ends above any
     * visible bottom strip. Only when none is shown does the list reach the screen edge and the strip
     * need the navigation-bar inset itself; adding it unconditionally lifted the strip a nav-bar
     * height clear of the operations bar.
     *
     * S3282: reassigning layoutParams calls requestLayout, so it is skipped for an unchanged margin.
     */
    private fun applyScrollStripInset(binding: ActivityBrowseBinding, navBottom: Int) {
        val baseMargin = binding.root.resources.getDimensionPixelSize(R.dimen.margin_small)
        val target = baseMargin + if (isBottomBarShown(binding)) 0 else navBottom
        (binding.barScrollBottom.layoutParams as? ViewGroup.MarginLayoutParams)
            ?.takeIf { it.bottomMargin != target }
            ?.let {
                it.bottomMargin = target
                binding.barScrollBottom.layoutParams = it
            }
    }

    /**
     * Below API 30 the platform resizes the window for the keyboard itself, so the inset would be
     * applied on top of a window that already shrank.
     */
    private fun imeBottom(insets: WindowInsetsCompat): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
        } else {
            0
        }

    /**
     * Bottom strips stack upward from the parent bottom: filter warning, transfer indicator (S1227),
     * operations bar. Only the lowest *visible* strip may carry the nav-bar inset - handing it to all
     * of them leaves a nav-bar-high empty band inside every strip that has another one below it.
     * Original bottom padding is re-read from the same dimens the layouts declare, so re-applying on
     * a visibility change never accumulates.
     */
    private fun applyBottomStripInsets(binding: ActivityBrowseBinding, navBottom: Int) {
        val resources = binding.root.resources
        val stripPadding = resources.getDimensionPixelSize(R.dimen.padding_small)
        val barPadding = resources.getDimensionPixelSize(R.dimen.control_bar_padding)
        // Lowest first: the first visible entry owns the inset.
        val strips = listOf(
            binding.tvFilterWarning to stripPadding,
            binding.tvTransferIndicator to stripPadding,
            binding.layoutOperations to barPadding,
        )
        var ownerFound = false
        strips.forEach { (view, originalBottom) ->
            val ownsInset = !ownerFound && view.isVisible
            if (ownsInset) ownerFound = true
            val target = originalBottom + if (ownsInset) navBottom else 0
            if (view.paddingBottom != target) {
                view.updatePadding(bottom = target)
            }
        }
    }

    /**
     * The now-playing bar stands on the strips. With none shown it is the lowest row itself, and its
     * buttons would lie under the navigation bar. It has a fixed height, so it takes a margin.
     */
    private fun applyNowPlayingBarInset(binding: ActivityBrowseBinding, navBottom: Int) {
        val bar = binding.browseNowPlayingBar.root
        val target = if (isBottomStripShown(binding)) 0 else navBottom
        (bar.layoutParams as? ViewGroup.MarginLayoutParams)
            ?.takeIf { it.bottomMargin != target }
            ?.let {
                it.bottomMargin = target
                bar.layoutParams = it
            }
    }

    /**
     * Reserve navigation-bar height at the bottom of the file list and clip rows above it so list
     * items never bleed underneath the translucent 3-button navigation bar (matching
     * MainLayoutChromeManager). Applied only while no opaque bottom strip is shown - a visible
     * strip already lifts the list above the nav bar and owns that inset. Owns rvMediaFiles'
     * bottom padding and clipToPadding.
     */
    private fun applyListBottomInset(binding: ActivityBrowseBinding, navBottom: Int) {
        val target = if (isBottomBarShown(binding)) 0 else navBottom
        if (binding.rvMediaFiles.paddingBottom != target) {
            binding.rvMediaFiles.updatePadding(bottom = target)
        }
        if (!binding.rvMediaFiles.clipToPadding) {
            binding.rvMediaFiles.clipToPadding = true
        }
    }

    /** True while anything is visible below the list, i.e. the list does not end at the screen edge. */
    private fun isBottomBarShown(binding: ActivityBrowseBinding): Boolean =
        isBottomStripShown(binding) || binding.browseNowPlayingBar.root.isVisible

    private fun isBottomStripShown(binding: ActivityBrowseBinding): Boolean =
        binding.layoutOperations.isVisible ||
            binding.tvTransferIndicator.isVisible ||
            binding.tvFilterWarning.isVisible
}
