package com.sza.fastmediasorter.domain.notes

/**
 * Three-state lifecycle of a checklist item in the notes editor (S5285).
 * Order of taps on a row: [PLAIN] -> [READY] -> [DONE] -> [PLAIN].
 */
enum class NoteChecklistItemState {
    PLAIN,
    READY,
    DONE,
    ;

    fun next(): NoteChecklistItemState = when (this) {
        PLAIN -> READY
        READY -> DONE
        DONE -> PLAIN
    }
}

data class NoteChecklistItem(
    val id: Long,
    val text: String,
    val state: NoteChecklistItemState,
)

data class NoteChecklistDocument(
    val title: String? = null,
    val items: List<NoteChecklistItem>,
)

data class ParsedChecklistLine(
    val state: NoteChecklistItemState,
    val text: String,
)

/**
 * Converts plain note text to and from human-readable three-state checklist text (S5285).
 *
 * Canonical prefixes are `- ` ([NoteChecklistItemState.PLAIN]), `+ ` ([NoteChecklistItemState.READY]),
 * and `[x] ` ([NoteChecklistItemState.DONE]). Sync and legacy prefixes (`[ ] `, `[+] `, `[~] `, `[X] `)
 * are accepted on read so existing synced checklists open cleanly in list mode.
 */
object NoteChecklistCodec {

    const val PREFIX_PLAIN = "- "
    const val PREFIX_READY = "+ "
    const val PREFIX_DONE = "[x] "

    private const val ALT_PREFIX_PLAIN = "[ ] "
    private const val ALT_PREFIX_READY_PLUS = "[+] "
    private const val ALT_PREFIX_READY_TILDE = "[~] "
    private const val ALT_PREFIX_DONE_UPPER = "[X] "
    private const val LF = "\n"
    private const val TITLE_HEADER_MIN_LINES = 3

    private val PREFIX_RULES = listOf(
        PREFIX_PLAIN to NoteChecklistItemState.PLAIN,
        ALT_PREFIX_PLAIN to NoteChecklistItemState.PLAIN,
        PREFIX_READY to NoteChecklistItemState.READY,
        ALT_PREFIX_READY_PLUS to NoteChecklistItemState.READY,
        ALT_PREFIX_READY_TILDE to NoteChecklistItemState.READY,
        PREFIX_DONE to NoteChecklistItemState.DONE,
        ALT_PREFIX_DONE_UPPER to NoteChecklistItemState.DONE,
    )

    fun canonicalPrefix(state: NoteChecklistItemState): String = when (state) {
        NoteChecklistItemState.PLAIN -> PREFIX_PLAIN
        NoteChecklistItemState.READY -> PREFIX_READY
        NoteChecklistItemState.DONE -> PREFIX_DONE
    }

    fun parseLine(line: String): ParsedChecklistLine? {
        for ((prefix, state) in PREFIX_RULES) {
            if (line.startsWith(prefix)) {
                return ParsedChecklistLine(state = state, text = line.substring(prefix.length))
            }
        }
        return null
    }

    fun isChecklistLine(line: String): Boolean = parseLine(line) != null

    /**
     * Returns true when [text] represents a list note: either every non-empty line is a checklist
     * line, or a non-checklist title line is followed by a blank line and all remaining non-empty
     * lines are checklist lines.
     */
    fun isChecklistDocument(text: String): Boolean {
        val lines = normaliseLineEnds(text).split(LF)
        val bodyLines = if (hasTitleHeader(lines)) lines.drop(2) else lines
        val nonEmpty = bodyLines.filter(String::isNotEmpty)
        return nonEmpty.isNotEmpty() && nonEmpty.all(::isChecklistLine)
    }

    /**
     * Parses [text] into a [NoteChecklistDocument]. A non-item first line followed by a blank line is the
     * title, whether or not the rest is a checklist yet. When [text] is plain text, each other non-empty
     * line becomes a [NoteChecklistItemState.PLAIN] item; a completely blank note yields one empty item
     * so the list editor opens with a row ready to fill.
     */
    fun fromText(
        text: String,
        idGenerator: (Int) -> Long = { index -> (index + 1).toLong() },
    ): NoteChecklistDocument {
        val lines = normaliseLineEnds(text).split(LF)
        val hasTitle = hasTitleShape(lines)
        val title = if (hasTitle) lines[0] else null
        val bodyLines = if (hasTitle) lines.drop(2) else lines
        val nonEmpty = bodyLines.filter(String::isNotEmpty)
        val items = if (nonEmpty.isEmpty()) {
            listOf(NoteChecklistItem(id = idGenerator(0), text = "", state = NoteChecklistItemState.PLAIN))
        } else {
            nonEmpty.mapIndexed { index, line ->
                val parsed = parseLine(line)
                NoteChecklistItem(
                    id = idGenerator(index),
                    text = parsed?.text ?: line,
                    state = parsed?.state ?: NoteChecklistItemState.PLAIN,
                )
            }
        }
        return NoteChecklistDocument(title = title, items = items)
    }

    fun serialize(document: NoteChecklistDocument): String {
        val singleBlank = document.title == null &&
            document.items.size == 1 &&
            document.items[0].text.isEmpty() &&
            document.items[0].state == NoteChecklistItemState.PLAIN
        val body = if (singleBlank) {
            ""
        } else {
            document.items.joinToString(LF) { item -> canonicalPrefix(item.state) + item.text }
        }
        return document.title?.let { title -> "$title$LF$LF$body" } ?: body
    }

    fun toPlainText(document: NoteChecklistDocument): String {
        val body = document.items.joinToString(LF) { it.text }
        return document.title?.let { title -> "$title$LF$LF$body" } ?: body
    }

    /**
     * Text for leaving list mode, where [source] is the buffer the list mode was opened from. A file that
     * already carried the prefixes keeps them: stripping would rewrite the user's Markdown bullets.
     */
    fun restoreText(source: String, edited: NoteChecklistDocument): String {
        val original = fromText(source)
        // Untouched items return the source verbatim, with its blank lines and prefix spelling.
        if (edited.title == original.title && edited.contentKeys() == original.contentKeys()) return source
        return if (isChecklistDocument(source)) serialize(edited) else toPlainText(edited)
    }

    private fun NoteChecklistDocument.contentKeys() = items.map { it.state to it.text }

    /**
     * Converts [text] into list format ([toListMode] = true) or strips checklist prefixes back to
     * plain text ([toListMode] = false) without dropping title or line contents.
     */
    fun toggleMode(text: String, toListMode: Boolean): String = if (toListMode) {
        serialize(fromText(text))
    } else {
        val lines = normaliseLineEnds(text).split(LF)
        if (hasTitleHeader(lines)) {
            toPlainText(fromText(text))
        } else {
            lines.joinToString(LF) { line -> parseLine(line)?.text ?: line }
        }
    }

    private fun hasTitleHeader(lines: List<String>): Boolean =
        hasTitleShape(lines) && lines.drop(2).filter(String::isNotEmpty).all(::isChecklistLine)

    // Parsing keeps a plain note's first line as the title even before its body is a checklist, so a
    // text-to-list toggle does not turn the title into an item; only checklist detection needs the tail rule.
    private fun hasTitleShape(lines: List<String>): Boolean =
        lines.size >= TITLE_HEADER_MIN_LINES &&
            lines[0].isNotBlank() &&
            !isChecklistLine(lines[0]) &&
            lines[1].isEmpty() &&
            lines.drop(2).any(String::isNotEmpty)

    private fun normaliseLineEnds(text: String): String =
        text.replace("\r\n", LF).replace('\r', '\n')
}
