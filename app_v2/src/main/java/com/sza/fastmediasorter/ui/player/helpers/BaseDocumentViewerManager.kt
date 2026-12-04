package com.sza.fastmediasorter.ui.player.helpers

import android.view.View

/**
 * Base class for document viewers (PDF, EPUB): holds the layout root they are drawn into.
 *
 * Page and chapter turning by tap is not done here. It is the player's 3x3 touch-zone grid
 * (`PlayerTouchZoneCallbackImpl.onPageUp` / `onPageDown`) that drives the document viewers.
 */
abstract class BaseDocumentViewerManager(
    // S0380: decoupled from ActivityPlayerUnifiedBinding to any layout root so the document viewers
    // can drive a trimmed standalone layout as well as the full unified player layout.
    // S1549: var, not val - a host that re-inflates its layout re-points the viewer instead of
    // recreating it, because the renderer, page index and file descriptor live in the subclass.
    protected var root: View
) {

    /**
     * S1549: aim this viewer at a freshly inflated hierarchy, keeping all reading state.
     * Subclasses override to re-point their own view seams and move any live child view they
     * created into the new tree; they must call super.
     */
    open fun rebindLayoutRoot(newRoot: View) {
        root = newRoot
    }
}
