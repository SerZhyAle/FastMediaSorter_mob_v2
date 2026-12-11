package com.sza.fastmediasorter.domain.notes

/**
 * Payload produced for Google Keep export, separating optional note title ([subject]) from body text
 * and recording whether list formatting was applied (S5285).
 */
data class KeepExportPayload(
    val subject: String?,
    val body: String,
    val exportedAsChecklist: Boolean,
)

/**
 * Formats a note for Google Keep based on whether it was authored/saved as a checklist or plain text.
 *
 * When [explicitChecklistMode] is null (for example when sharing directly from the Notes list),
 * checklist detection falls back to [NoteChecklistCodec.isChecklistDocument].
 */
object NoteKeepExportFormatter {

    private const val TXT_EXTENSION = ".txt"
    private const val LF = "\n"

    fun format(
        text: String,
        displayName: String?,
        explicitChecklistMode: Boolean? = null,
    ): KeepExportPayload {
        val asChecklist = explicitChecklistMode ?: NoteChecklistCodec.isChecklistDocument(text)
        val fallbackTitle = cleanDisplayTitle(displayName)
        if (!asChecklist) {
            return KeepExportPayload(
                subject = fallbackTitle,
                body = text,
                exportedAsChecklist = false,
            )
        }
        val document = NoteChecklistCodec.fromText(text)
        val nonBlankItems = document.items.filter { it.text.isNotBlank() }
        val subject = document.title ?: fallbackTitle
        return if (nonBlankItems.isEmpty()) {
            KeepExportPayload(
                subject = subject,
                body = text,
                exportedAsChecklist = false,
            )
        } else {
            val body = nonBlankItems.joinToString(LF) { item ->
                NoteChecklistCodec.canonicalPrefix(item.state) + item.text
            }
            KeepExportPayload(
                subject = subject,
                body = body,
                exportedAsChecklist = true,
            )
        }
    }

    private fun cleanDisplayTitle(displayName: String?): String? {
        val trimmed = displayName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val withoutExtension = if (trimmed.endsWith(TXT_EXTENSION, ignoreCase = true)) {
            trimmed.dropLast(TXT_EXTENSION.length)
        } else {
            trimmed
        }
        return withoutExtension.trim().takeIf { it.isNotEmpty() }
    }
}
