package com.sza.fastmediasorter.core.panel

import android.content.Context
import android.content.res.Configuration
import androidx.annotation.StringRes
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale

/**
 * S5068: a launcher desktop cell at six columns draws its caption on two lines, and a caption that needs a
 * third ends in an ellipsis. The catalog label is shared with menus and dialogs, so a route whose label
 * does not fit carries a [InternalRouteCatalog.Route.captionRes] and every other route has none.
 *
 * S5077: the same rule judges the OS-shortcut and launcher-action catalogs, whose cells the resolver draws
 * through the same lookup, so one list of cells below stands for all three.
 *
 * The wrap model is the measurement, not a layout call: the two frames that opened S5068 showed
 * "clipboard to.." and "clipboard fr.." on the last line, so a line holds about [LINE_CHARS] characters.
 */
@Suppress("FunctionNaming") // backtick test names, project convention
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LauncherRouteCaptionFitTest {

    /** One desktop cell: [labelRes] is the shared wording, [drawnRes] what the cell shows. */
    private class Cell(
        val id: String,
        @StringRes val labelRes: Int,
        @StringRes val drawnRes: Int,
        val hasCaption: Boolean,
    )

    @Test
    fun `what a desktop cell draws for every cell fits two lines in every authored language`() {
        val overflowing = LANGUAGES.flatMap { language ->
            val context = contextFor(language)
            cells().mapNotNull { cell ->
                val text = context.getString(cell.drawnRes)
                "$language ${cell.id} '$text'".takeIf { lineCount(text) > MAX_LINES }
            }
        }

        assertEquals(
            "cell captions needing a third line; give the entry a captionRes: $overflowing",
            emptyList<String>(),
            overflowing,
        )
    }

    @Test
    fun `a cell carries a caption only when its label overflows in some authored language`() {
        val needless = cells()
            .filter { it.hasCaption }
            .filter { cell ->
                LANGUAGES.all { language ->
                    lineCount(contextFor(language).getString(cell.labelRes)) <= MAX_LINES
                }
            }
            .map { it.id }

        assertEquals(
            "captions for labels that already fit; drop the captionRes: $needless",
            emptyList<String>(),
            needless,
        )
    }

    private fun cells(): List<Cell> =
        InternalRouteCatalog.all().map {
            Cell("route ${it.key}", it.labelRes, it.captionRes ?: it.labelRes, it.captionRes != null)
        } + OsShortcutCatalog.all().map {
            Cell("os ${it.key}", it.labelRes, OsShortcutCatalog.cellLabelRes(it), it.captionRes != null)
        } + LauncherActionCatalog.all.map {
            Cell("action ${it.key}", it.labelRes, it.captionRes ?: it.labelRes, it.captionRes != null)
        }

    private fun contextFor(language: String): Context {
        val base = RuntimeEnvironment.getApplication()
        val configuration = Configuration(base.resources.configuration)
        configuration.setLocale(Locale.forLanguageTag(language))
        return base.createConfigurationContext(configuration)
    }

    /**
     * Greedy wrap at [LINE_CHARS], breaking at a space or right after a hyphen, which is where Android's
     * line breaker splits "Quick-access". A piece wider than a line cannot wrap and counts as overflow.
     */
    private fun lineCount(text: String): Int {
        var lines = 1
        var used = 0
        for (word in text.split(' ').filter { it.isNotEmpty() }) {
            for ((index, piece) in hyphenPieces(word).withIndex()) {
                val gap = if (used == 0 || index > 0) 0 else 1
                when {
                    piece.length > LINE_CHARS -> return Int.MAX_VALUE
                    used + gap + piece.length <= LINE_CHARS -> used += gap + piece.length
                    else -> {
                        lines++
                        used = piece.length
                    }
                }
            }
        }
        return lines
    }

    private fun hyphenPieces(word: String): List<String> {
        val pieces = mutableListOf<String>()
        var start = 0
        word.forEachIndexed { index, char ->
            if (char == '-' && index < word.lastIndex) {
                pieces += word.substring(start, index + 1)
                start = index + 1
            }
        }
        pieces += word.substring(start)
        return pieces
    }

    private companion object {
        val LANGUAGES = listOf("en", "ru", "uk")
        const val MAX_LINES = 2
        const val LINE_CHARS = 12
    }
}
