package com.sza.fastmediasorter.ui.common.dialog

import android.app.Dialog
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnAttach
import androidx.core.view.doOnDetach
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.ui.common.help.DialogHelpEntryManager.findHostView
import com.sza.fastmediasorter.utils.applySystemBarInsetPadding
import com.sza.fastmediasorter.utils.isShortWindow

/**
 * Applies system-bar and display-cutout inset padding to a floating [Dialog]'s decor view
 * (S3242), so dialog content clears the status/navigation bars and any cutout without a
 * hand-rolled `OnApplyWindowInsetsListener` per dialog.
 */
fun Dialog.applyDialogInsets(
    applyLeft: Boolean = true,
    applyTop: Boolean = true,
    applyRight: Boolean = true,
    applyBottom: Boolean = true,
) {
    val decorView = window?.decorView ?: return
    decorView.applySystemBarInsetPadding(
        applyLeft = applyLeft,
        applyTop = applyTop,
        applyRight = applyRight,
        applyBottom = applyBottom,
        // S4835: a centred floating window reads a 0 top inset because it does not overlap the status
        // bar; the fallback then guessed the bar height and drew an empty band above the dialog title.
        useStatusBarHeightFallback = false,
    )
}

/**
 * Lets the title and the vertical padding of [content] give way while the keyboard is up on a phone in
 * landscape. The title and the buttons alone fill what the keyboard leaves of the window, so the fields
 * between them would be squeezed to nothing. Call on a shown AppCompat or Material alert dialog.
 */
fun Dialog.yieldTitleToFieldsWhileTyping(content: View) {
    val decor = window?.decorView ?: return
    val title = decor.findHostView(androidx.appcompat.R.id.topPanel) ?: return
    val roomyTop = content.paddingTop
    val roomyBottom = content.paddingBottom
    val tightBottom = content.resources.getDimensionPixelSize(R.dimen.padding_tiny)
    // The keyboard resizes the window, so every change of it ends in a layout pass.
    val shareRoom = ViewTreeObserver.OnGlobalLayoutListener {
        val typing = content.resources.isShortWindow() &&
            ViewCompat.getRootWindowInsets(decor)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        if (title.isVisible == typing) {
            title.isVisible = !typing
            content.updatePadding(
                top = if (typing) 0 else roomyTop,
                bottom = if (typing) tightBottom else roomyBottom,
            )
        }
    }
    decor.viewTreeObserver.addOnGlobalLayoutListener(shareRoom)
    // A dialog just shown is not attached yet, and doOnDetach alone would run at once.
    decor.doOnAttach { attached ->
        attached.doOnDetach { it.viewTreeObserver.removeOnGlobalLayoutListener(shareRoom) }
    }
}

/**
 * Keeps every action of a shown AppCompat or Material alert dialog whole when its buttons stack (S5415).
 *
 * `AlertDialogLayout` reserves only the minimum height of the actions panel, which a stacked `ButtonBarLayout`
 * sets to the first button plus a 16 dp peek of the next, and gives the rest of the window to the message. At a
 * large font and display size a long message then leaves the second action as an unreadable sliver. Raising the
 * panel's minimum to the bar's full height makes the message the part that yields and scrolls.
 */
fun Dialog.keepActionRowWhole() {
    val panel = findViewById<ViewGroup>(androidx.appcompat.R.id.buttonPanel) ?: return
    val bar = panel.getChildAt(0) ?: return
    val raiseOnOverflow = object : View.OnLayoutChangeListener {
        override fun onLayoutChange(
            v: View,
            left: Int,
            top: Int,
            right: Int,
            bottom: Int,
            oldLeft: Int,
            oldTop: Int,
            oldRight: Int,
            oldBottom: Int,
        ) {
            val wanted = bar.measuredHeight + panel.paddingTop + panel.paddingBottom
            // fillViewport stretches a bar that fits to the panel, so only an overflowing bar reads taller
            // than it. One raise is enough: the bar keeps its height for the life of the dialog.
            if (wanted > panel.height && wanted > panel.minimumHeight) {
                bar.removeOnLayoutChangeListener(this)
                panel.removeOnLayoutChangeListener(this)
                panel.post { panel.minimumHeight = wanted }
            }
        }
    }
    // Observe panel too: inside ScrollView, bar keeps its measured height when async content shrinks panel.
    bar.addOnLayoutChangeListener(raiseOnOverflow)
    panel.addOnLayoutChangeListener(raiseOnOverflow)
}
