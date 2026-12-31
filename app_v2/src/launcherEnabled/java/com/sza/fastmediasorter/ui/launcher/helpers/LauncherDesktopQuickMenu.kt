package com.sza.fastmediasorter.ui.launcher.helpers

import android.graphics.Rect
import android.view.View
import android.widget.ListPopupWindow
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import com.sza.fastmediasorter.R

/**
 * S1466: the desktop entry points the quick menu and the edit-mode drag spend, passed as one value.
 *
 * A bundle rather than one constructor parameter each, because [LauncherEditModeManager] already carries
 * a long parameter list of its own, and the screen hands all of these to it from the same place.
 *
 * @param addItem the picker with no square named - the taskbar "+" path, where the repository picks the
 *   position (S1209).
 * @param addItemAtSlot the same picker told which square was pressed.
 * @param pagePrevious S3205: the edge-hold drag turns to the previous screen through the one paging owner.
 * @param pageNext S3205: the same, towards the next screen.
 * @param screenCount S3205: read at hover time, so an edge with no screen behind it arms nothing.
 */
class LauncherDesktopActions(
    val addItem: () -> Unit,
    val addItemAtSlot: (row: Int, col: Int) -> Unit,
    val wallpaper: () -> Unit,
    val launcherSettings: () -> Unit,
    val pagePrevious: () -> Unit,
    val pageNext: () -> Unit,
    val screenCount: () -> Int,
)

/**
 * S1466: the menu a long press on an empty desktop square opens.
 *
 * Presentation reuses [LauncherAppMenuRow] and [LauncherAppShortcutAdapter] for the same reason
 * [LauncherCellActionMenuManager] does: a long press on the desktop and a long press on a cell are one
 * gesture to the user, so they may not produce two different-looking lists.
 *
 * The first four actions are the owner's, fixed in S1466 strategic 3.3 in this order, and this class only
 * shows them - whether the gesture is allowed to open a menu at all is the caller's decision, and that
 * guard belongs where the gesture is read.
 *
 * S2397 appends the lock action fifth rather than inserting it, so the four positions the owner fixed do
 * not shift under a user who already knows them.
 */
class LauncherDesktopQuickMenu(
    private val onAddItem: () -> Unit,
    private val onEditDesktop: () -> Unit,
    private val onWallpaper: () -> Unit,
    private val onLauncherSettings: () -> Unit,
    private val onLockChanges: () -> Unit,
) {

    internal data class PopupPlacement(
        val horizontalOffsetPx: Int,
        val verticalOffsetPx: Int,
        val maxHeightPx: Int,
    )

    private var window: ListPopupWindow? = null

    /**
     * Opens the menu at the pressed point of [anchor], given in that view's own coordinates.
     *
     * Offset down and right of the press rather than centred on it: the square under the finger is where
     * the new item will land, and a menu covering it hides the answer to "where am I adding this"
     * (strategic risk 4).
     */
    fun show(anchor: View, xPx: Int, yPx: Int) {
        // A second long press replaces the first menu instead of stacking a second window on it.
        dismiss()
        val context = anchor.context
        val rows = listOf(
            LauncherAppMenuRow.Action(
                label = context.getString(R.string.launcher_quick_menu_add_item),
                iconRes = R.drawable.ic_add,
                onSelected = onAddItem,
            ),
            LauncherAppMenuRow.Action(
                label = context.getString(R.string.launcher_quick_menu_edit_desktop),
                iconRes = R.drawable.ic_edit,
                onSelected = onEditDesktop,
            ),
            LauncherAppMenuRow.Action(
                label = context.getString(R.string.launcher_quick_menu_wallpaper),
                iconRes = R.drawable.ic_image,
                onSelected = onWallpaper,
            ),
            LauncherAppMenuRow.Action(
                label = context.getString(R.string.launcher_menu_launcher_settings),
                iconRes = R.drawable.ic_settings,
                onSelected = onLauncherSettings,
            ),
            LauncherAppMenuRow.Action(
                label = context.getString(R.string.launcher_quick_menu_lock_changes),
                iconRes = R.drawable.ic_lock,
                onSelected = onLockChanges,
            ),
        )
        val adapter = LauncherAppShortcutAdapter(context, rows)
        val popupWidthPx = context.resources.getDimensionPixelSize(R.dimen.launcher_shortcut_popup_width)
        // Anchor to the visible scroll viewport so offsets stay bounded above the taskbar on tablets.
        val hostAnchor = (anchor.parent as? NestedScrollView) ?: anchor
        val popup = ListPopupWindow(context)
        popup.anchorView = hostAnchor
        // Modal so D-pad, keyboard and mouse focus enter the list instead of staying on the desktop.
        popup.isModal = true
        popup.width = popupWidthPx
        val bgPadding = Rect()
        popup.background?.getPadding(bgPadding)
        val menuHeightPx = estimateMenuHeightPx(adapter, popupWidthPx, rows.size) + bgPadding.top + bgPadding.bottom
        val placement = resolvePlacement(
            anchor = anchor,
            hostAnchor = hostAnchor,
            xPx = xPx,
            yPx = yPx,
            popupWidthPx = popupWidthPx,
            menuHeightPx = menuHeightPx,
        )
        popup.horizontalOffset = placement.horizontalOffsetPx
        popup.verticalOffset = placement.verticalOffsetPx
        if (placement.maxHeightPx != ListPopupWindow.WRAP_CONTENT) {
            popup.height = placement.maxHeightPx
        }
        popup.setAdapter(adapter)
        popup.setOnItemClickListener { _, _, position, _ ->
            popup.dismiss()
            rows[position].onSelected.invoke()
        }
        popup.setOnDismissListener { window = null }
        window = popup
        popup.show()
    }

    private fun resolvePlacement(
        anchor: View,
        hostAnchor: View,
        xPx: Int,
        yPx: Int,
        popupWidthPx: Int,
        menuHeightPx: Int,
    ): PopupPlacement {
        val anchorPos = IntArray(2)
        val hostPos = IntArray(2)
        anchor.getLocationInWindow(anchorPos)
        hostAnchor.getLocationInWindow(hostPos)
        val visibleRect = Rect()
        val hasVisibleRect = hostAnchor.getGlobalVisibleRect(visibleRect)
        val rootView = anchor.rootView
        val insets = ViewCompat.getRootWindowInsets(hostAnchor)?.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
        )
        val safeLeft = maxOf(
            if (hasVisibleRect) visibleRect.left else hostPos[0],
            insets?.left ?: 0,
        )
        val safeTop = maxOf(
            if (hasVisibleRect) visibleRect.top else hostPos[1],
            insets?.top ?: 0,
        )
        val safeRight = minOf(
            if (hasVisibleRect) visibleRect.right else hostPos[0] + hostAnchor.width,
            (rootView.width - (insets?.right ?: 0)).takeIf { it > 0 } ?: Int.MAX_VALUE,
        )
        val safeBottom = minOf(
            if (hasVisibleRect) visibleRect.bottom else hostPos[1] + hostAnchor.height,
            (rootView.height - (insets?.bottom ?: 0)).takeIf { it > 0 } ?: Int.MAX_VALUE,
        )
        return computePopupPlacement(
            pressWindowX = anchorPos[0] + xPx,
            pressWindowY = anchorPos[1] + yPx,
            hostLeft = hostPos[0],
            hostBottom = hostPos[1] + hostAnchor.height,
            safeLeft = safeLeft,
            safeTop = safeTop,
            safeRight = safeRight,
            safeBottom = safeBottom,
            popupWidthPx = popupWidthPx,
            menuHeightPx = menuHeightPx,
        )
    }

    /**
     * One measured row stands in for the whole list: `item_launcher_app_shortcut.xml` is a fixed
     * single-line (`maxLines="1"`) layout, so every row is the same height regardless of label length,
     * and this stays correct under the user's font-scale setting because it measures rather than
     * assuming a hardcoded row-height dimension (none exists in this repo).
     */
    private fun estimateMenuHeightPx(adapter: LauncherAppShortcutAdapter, widthPx: Int, rowCount: Int): Int {
        val sampleRow = adapter.getView(0, null, null)
        val widthSpec = View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        sampleRow.measure(widthSpec, heightSpec)
        return sampleRow.measuredHeight * rowCount
    }

    /** Closes any open menu; the host calls this on its teardown edge. */
    fun dismiss() {
        window?.dismiss()
        window = null
    }

    internal companion object {
        /** Enough to clear the fingertip without detaching the menu from the square it belongs to. */
        const val POPUP_GAP_PX = 8

        @Suppress("LongParameterList")
        fun computePopupPlacement(
            pressWindowX: Int,
            pressWindowY: Int,
            hostLeft: Int,
            hostBottom: Int,
            safeLeft: Int,
            safeTop: Int,
            safeRight: Int,
            safeBottom: Int,
            popupWidthPx: Int,
            menuHeightPx: Int,
        ): PopupPlacement {
            val availableHeight = (safeBottom - safeTop).coerceAtLeast(1)
            val effectiveMenuHeight = menuHeightPx.coerceAtMost(availableHeight)
            val spaceBelow = safeBottom - pressWindowY
            val spaceAbove = pressWindowY - safeTop
            val opensAbove = spaceBelow < effectiveMenuHeight + POPUP_GAP_PX && spaceAbove >= spaceBelow
            val rawTop = if (opensAbove) {
                pressWindowY - effectiveMenuHeight - POPUP_GAP_PX
            } else {
                pressWindowY + POPUP_GAP_PX
            }
            val maxTop = maxOf(safeTop, safeBottom - effectiveMenuHeight)
            val clampedTop = rawTop.coerceIn(safeTop, maxTop)
            val maxLeft = maxOf(safeLeft, safeRight - popupWidthPx)
            val desiredLeft = (pressWindowX + POPUP_GAP_PX).coerceIn(safeLeft, maxLeft)
            val maxHeightPx = if (menuHeightPx > availableHeight) {
                availableHeight
            } else {
                ListPopupWindow.WRAP_CONTENT
            }
            return PopupPlacement(
                horizontalOffsetPx = desiredLeft - hostLeft,
                verticalOffsetPx = clampedTop - hostBottom,
                maxHeightPx = maxHeightPx,
            )
        }
    }
}
