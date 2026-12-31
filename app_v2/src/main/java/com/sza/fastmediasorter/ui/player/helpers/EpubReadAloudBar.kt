package com.sza.fastmediasorter.ui.player.helpers

import androidx.core.view.isVisible
import com.sza.fastmediasorter.R

/** Shows the on-screen read-aloud strip while [delegate] speaks or is paused. */
class EpubReadAloudBar(
    private val safeViews: PlayerBindingSafeViews,
    private val delegate: EpubTtsDelegate,
) {

    init {
        delegate.onStateChanged = ::render
    }

    /** A re-inflated layout starts with the strip hidden and its buttons unwired while speech goes on. */
    fun refresh() = render(delegate.state())

    private fun render(state: TtsReadAloudManager.TtsState) {
        val paused = state == TtsReadAloudManager.TtsState.PAUSED
        val active = paused || state == TtsReadAloudManager.TtsState.READING
        safeViews.epubReadAloudBar.isVisible = active
        if (!active) return

        safeViews.tvEpubReadAloudStatus.setText(
            if (paused) R.string.epub_read_aloud_paused else R.string.epub_read_aloud_status,
        )
        safeViews.btnEpubReadAloudPause.apply {
            setIconResource(if (paused) R.drawable.ic_play else R.drawable.ic_pause)
            contentDescription = context.getString(
                if (paused) R.string.epub_read_aloud_resume else R.string.epub_read_aloud_pause,
            )
            setOnClickListener { if (paused) delegate.resume() else delegate.pause() }
        }
        safeViews.btnEpubReadAloudStop.setOnClickListener { delegate.stop() }
    }
}
