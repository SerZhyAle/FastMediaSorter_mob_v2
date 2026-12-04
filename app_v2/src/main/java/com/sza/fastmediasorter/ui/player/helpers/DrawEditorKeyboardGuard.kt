package com.sza.fastmediasorter.ui.player.helpers

import android.content.Context
import android.widget.Toast
import com.sza.fastmediasorter.R

/**
 * S5154: holds the file under an open draw editor. The editor captures touch only, so keyboard, gamepad
 * and wheel commands would otherwise replace the file, act on it or move the picture while the strokes
 * stay on the canvas. Those commands are consumed and reported through [onRefused]; exit, help, file
 * info, favourite and the playback controls still reach [delegate].
 */
class DrawEditorKeyboardGuard(
    private val delegate: PlayerKeyboardHandler.PlayerKeyboardCallback,
    private val isDrawing: () -> Boolean,
    private val onRefused: () -> Unit,
) : PlayerKeyboardHandler.PlayerKeyboardCallback by delegate {

    // Another file on screen

    override fun onNextFile() = unlessDrawing { delegate.onNextFile() }

    override fun onPreviousFile() = unlessDrawing { delegate.onPreviousFile() }

    override fun onNavigationScroll(verticalScroll: Float) =
        unlessDrawing { delegate.onNavigationScroll(verticalScroll) }

    override fun onStepFiles(offset: Int): Boolean = handledUnlessDrawing { delegate.onStepFiles(offset) }

    override fun onEdgeFile(last: Boolean): Boolean = handledUnlessDrawing { delegate.onEdgeFile(last) }

    override fun onRandomFile(): Boolean = handledUnlessDrawing { delegate.onRandomFile() }

    override fun onShowFileGrid(): Boolean = handledUnlessDrawing { delegate.onShowFileGrid() }

    override fun onShowFileList(): Boolean = handledUnlessDrawing { delegate.onShowFileList() }

    override fun onShowFileNumber(): Boolean = handledUnlessDrawing { delegate.onShowFileNumber() }

    override fun onToggleSlideshow() = unlessDrawing { delegate.onToggleSlideshow() }

    override fun onStartSlideshow(random: Boolean): Boolean =
        handledUnlessDrawing { delegate.onStartSlideshow(random) }

    // Acting on the file

    override fun onDeleteFile() = unlessDrawing { delegate.onDeleteFile() }

    override fun onShowRenameDialog() = unlessDrawing { delegate.onShowRenameDialog() }

    override fun onShowEditDialog() = unlessDrawing { delegate.onShowEditDialog() }

    override fun onToggleCopyPanel() = unlessDrawing { delegate.onToggleCopyPanel() }

    override fun onToggleMovePanel() = unlessDrawing { delegate.onToggleMovePanel() }

    override fun onMoveToSlot(slot: Int): Boolean = handledUnlessDrawing { delegate.onMoveToSlot(slot) }

    override fun onCopyToSlot(slot: Int): Boolean = handledUnlessDrawing { delegate.onCopyToSlot(slot) }

    override fun onSaveCurrent() = unlessDrawing { delegate.onSaveCurrent() }

    override fun onUndoOperation() = unlessDrawing { delegate.onUndoOperation() }

    // The picture under the strokes

    override fun onToggleCommandPanel() = unlessDrawing { delegate.onToggleCommandPanel() }

    override fun onShowContextMenu() = unlessDrawing { delegate.onShowContextMenu() }

    override fun onToggleFullscreen() = unlessDrawing { delegate.onToggleFullscreen() }

    override fun onToggleRotationSensor() = unlessDrawing { delegate.onToggleRotationSensor() }

    override fun onRotateContent(clockwise: Boolean): Boolean =
        handledUnlessDrawing { delegate.onRotateContent(clockwise) }

    override fun onZoom(action: ZoomAction): Boolean = handledUnlessDrawing { delegate.onZoom(action) }

    override fun onZoomAt(factor: Float, x: Float, y: Float): Boolean =
        handledUnlessDrawing { delegate.onZoomAt(factor, x, y) }

    private inline fun unlessDrawing(command: () -> Unit) {
        if (isDrawing()) onRefused() else command()
    }

    // A refused command reports itself handled, so the key never falls through to focus traversal.
    private inline fun handledUnlessDrawing(command: () -> Boolean): Boolean {
        val drawing = isDrawing()
        if (drawing) onRefused()
        return drawing || command()
    }
}

/** One replaceable toast: a held arrow key must not queue a column of identical hints. */
fun drawEditorRefusalHint(context: Context): () -> Unit {
    var shown: Toast? = null
    return {
        shown?.cancel()
        shown = Toast.makeText(context, R.string.draw_close_editor_first, Toast.LENGTH_SHORT).apply { show() }
    }
}
