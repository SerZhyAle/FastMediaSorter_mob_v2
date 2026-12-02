package com.sza.fastmediasorter.ui.launcher.menu

import android.view.View
import androidx.appcompat.widget.PopupMenu
import com.sza.fastmediasorter.R

class LauncherCategoryEditMenuManager {
    private var popup: PopupMenu? = null

    fun show(
        anchor: View,
        canMoveUp: Boolean,
        canMoveDown: Boolean,
        onMove: (Int) -> Unit,
        onRename: () -> Unit,
        onChangeColor: () -> Unit,
    ): Boolean {
        dismiss()
        if (!anchor.isAttachedToWindow) return false

        val menu = PopupMenu(anchor.context, anchor)
        menu.setForceShowIcon(true)
        menu.addAction(R.string.launcher_app_category_move_up, R.drawable.ic_arrow_upward, canMoveUp) { onMove(-1) }
        menu.addAction(
            R.string.launcher_app_category_move_down,
            R.drawable.ic_arrow_downward,
            canMoveDown,
        ) { onMove(1) }
        menu.addAction(R.string.launcher_app_category_rename_title, R.drawable.ic_rename, action = onRename)
        menu.addAction(R.string.launcher_app_category_change_color, R.drawable.ic_color_palette, action = onChangeColor)
        menu.setOnDismissListener { if (popup === menu) popup = null }
        popup = menu
        menu.show()
        return true
    }

    fun dismiss() {
        popup?.dismiss()
        popup = null
    }

    private fun PopupMenu.addAction(label: Int, icon: Int, enabled: Boolean = true, action: () -> Unit) {
        menu.add(label).setIcon(icon).setEnabled(enabled).setOnMenuItemClickListener {
            action()
            true
        }
    }
}
