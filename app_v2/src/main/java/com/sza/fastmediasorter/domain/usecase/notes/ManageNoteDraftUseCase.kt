package com.sza.fastmediasorter.domain.usecase.notes

import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.data.local.staging.LocalStagingRegistry
import com.sza.fastmediasorter.data.local.staging.StagedKind
import com.sza.fastmediasorter.domain.notes.ActiveNoteDraft
import com.sza.fastmediasorter.domain.notes.ActiveNoteDraftStore
import com.sza.fastmediasorter.util.NotesFolderPolicy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

/**
 * Coordinates active unsaved note drafts for the Notes screen: validating drafts against disk,
 * re-staging deferred notes after process restarts, and clearing discarded or deleted drafts.
 */
class ManageNoteDraftUseCase @Inject constructor(
    private val activeNoteDraftStore: ActiveNoteDraftStore,
    private val localStagingRegistry: LocalStagingRegistry,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    val draft: StateFlow<ActiveNoteDraft?> = activeNoteDraftStore.draft

    /**
     * Reads the persisted active draft, dropping it if it is a blank deferred note or already
     * matches the saved file on disk.
     */
    suspend fun readValidDraft(): ActiveNoteDraft? {
        val current = activeNoteDraftStore.read() ?: return null
        return if (isStale(current)) {
            activeNoteDraftStore.clear(current.filePath)
            null
        } else {
            current
        }
    }

    /** Ensures a draft whose file is not yet on disk is registered in [LocalStagingRegistry]. */
    suspend fun ensureDeferredStaged(draft: ActiveNoteDraft, resourceId: Long) {
        val file = File(draft.filePath)
        val exists = withContext(ioDispatcher) { file.exists() }
        if (!exists && localStagingRegistry.lookup(file) == null) {
            val parentPath = draft.targetParentPath.ifBlank { NotesFolderPolicy.notesDirectory().absolutePath }
            localStagingRegistry.register(
                file = file,
                targetResourceId = resourceId,
                targetParentPath = parentPath,
                intendedName = draft.intendedName.ifBlank { file.name },
                kind = StagedKind.TEXT_NOTE,
                location = LocalStagingRegistry.Location.LOCAL_DEFERRED,
            )
        }
    }

    /** Explicitly discards [draft] from both staging memory and persistent draft storage. */
    suspend fun discard(draft: ActiveNoteDraft) {
        localStagingRegistry.unregister(File(draft.filePath))
        activeNoteDraftStore.clear(draft.filePath)
    }

    /** Clears the stored draft when its target path was deleted. */
    suspend fun clearIfMatches(path: String) {
        activeNoteDraftStore.clear(path)
    }

    private suspend fun isStale(draft: ActiveNoteDraft): Boolean = withContext(ioDispatcher) {
        val file = File(draft.filePath)
        if (!file.exists()) {
            draft.content.isBlank()
        } else {
            runCatching { file.readText(Charsets.UTF_8) == draft.content }.getOrDefault(false)
        }
    }
}
