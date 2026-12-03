package com.sza.fastmediasorter.ui.player.helpers

import android.content.Context
import android.view.View
import android.widget.Toast
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.utils.CharsetDetector
import java.nio.charset.Charset

/**
 * What the viewer says about content it cannot show faithfully: the refusal of a binary file, and the
 * once-per-file notices about a guessed encoding or bytes the charset cannot decode.
 */
internal class TextContentNoticeManager(
    private val context: Context,
    private val safeViews: PlayerBindingSafeViews,
) {
    private val announced = mutableSetOf<String>()

    // View ids rather than views: a re-inflate replaces the tree while the refusal stands.
    private var hiddenActions: Set<Int> = emptySet()

    /** True while the shown file is refused as binary: nothing may edit, copy, translate or send it. */
    var isRefused = false
        private set

    /** A new file is being shown; the loader sets every action's visibility afresh. */
    fun reset() {
        isRefused = false
        hiddenActions = emptySet()
    }

    /** Show the warning in place of the text and take the content actions away. */
    fun refuse() {
        if (!isRefused) hiddenActions = contentActions().filter { it.isVisible }.map { it.id }.toSet()
        isRefused = true
        contentActions().forEach { it.isVisible = false }
        safeViews.textPageNavigation.isVisible = false
        safeViews.tvTextContent.text = context.getString(R.string.text_file_binary_refused)
    }

    /** The same file now reads as text: give back what [refuse] took. */
    fun lift() {
        if (!isRefused) return
        contentActions().filter { it.id in hiddenActions }.forEach { it.isVisible = true }
        reset()
    }

    /**
     * Another owner of the command panel may show a hidden action again, so each action asks here.
     * @return true when the action must not run; the reason has been shown.
     */
    fun refuseAction(): Boolean {
        if (isRefused) show(context.getString(R.string.text_file_binary_refused))
        return isRefused
    }

    fun announceDetection(path: String, detection: CharsetDetector.Detection) {
        val charset = detection.charset.name()
        if (!detection.recognized && announced.add("guessed|$charset|$path")) {
            show(context.getString(R.string.text_encoding_guessed, charset))
        }
    }

    fun announceUnreadableBytes(path: String, charset: Charset) {
        if (announced.add("unreadable|${charset.name()}|$path")) repeatUnreadableBytes(charset)
    }

    /** Said again on entering the editor, where saving would keep the replacement marks. */
    fun repeatUnreadableBytes(charset: Charset) {
        show(context.getString(R.string.text_unreadable_bytes, charset.name()))
    }

    private fun contentActions(): List<View> = listOf(
        safeViews.btnCopyTextCmd,
        safeViews.btnSearchTextCmd,
        safeViews.btnEditTextCmd,
        safeViews.btnTranslateTextCmd,
    )

    private fun show(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }
}
