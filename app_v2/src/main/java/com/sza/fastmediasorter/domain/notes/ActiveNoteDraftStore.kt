package com.sza.fastmediasorter.domain.notes

import kotlinx.coroutines.flow.StateFlow

/**
 * Snapshot of the last unsaved note being edited so accidental Back presses or app restarts
 * restore the draft onto the editor screen (CAPTURE-OUTPUT 0.9 section 5: private crash-recovery
 * state, never placed in user-visible capture folders).
 */
data class ActiveNoteDraft(
    val filePath: String,
    val intendedName: String,
    val targetParentPath: String,
    val content: String,
    val isDeferredNewNote: Boolean,
    val isChecklistMode: Boolean = false,
    val selectionStart: Int = 0,
    val selectionEnd: Int = 0,
    val updatedAtMs: Long = 0L,
) {
    /** First non-blank trimmed line for compact UI previews, falling back to the filename stem. */
    fun previewLine(): String {
        val line = content.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
        return (line ?: intendedName.substringBeforeLast('.')).take(MAX_PREVIEW_CHARS)
    }

    private companion object {
        const val MAX_PREVIEW_CHARS = 120
    }
}

/**
 * Persistent app-private store holding the single active unsaved note draft across pauses,
 * Back presses, and full app restarts.
 */
interface ActiveNoteDraftStore {
    val draft: StateFlow<ActiveNoteDraft?>

    suspend fun read(): ActiveNoteDraft?

    fun saveAsync(draft: ActiveNoteDraft)

    suspend fun save(draft: ActiveNoteDraft)

    fun clearAsync(expectedPath: String? = null)

    suspend fun clear(expectedPath: String? = null)

    /**
     * Clears the stored active draft and any per-file editor auto-save draft for [expectedPath]
     * when their normalised content matches one of [matchingContents], preserving genuinely
     * diverged unsaved user edits.
     */
    suspend fun clearIfContentMatches(expectedPath: String, matchingContents: Set<String>)
}
