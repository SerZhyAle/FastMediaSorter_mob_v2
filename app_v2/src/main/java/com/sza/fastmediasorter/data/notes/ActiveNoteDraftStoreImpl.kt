package com.sza.fastmediasorter.data.notes

import android.content.Context
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.domain.notes.ActiveNoteDraft
import com.sza.fastmediasorter.domain.notes.ActiveNoteDraftStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * File-backed JSON implementation of [ActiveNoteDraftStore].
 *
 * Updates an in-memory [StateFlow] synchronously before dispatching atomic temp-then-rename IO onto
 * an application-lived scope so Activity teardown never cancels a flush and NotesActivity observes
 * the latest draft immediately on resume without main-thread disk IO.
 */
@Singleton
class ActiveNoteDraftStoreImpl private constructor(
    private val fileProvider: () -> File,
    private val ioDispatcher: CoroutineDispatcher,
) : ActiveNoteDraftStore {

    internal constructor(
        file: File,
        ioDispatcher: CoroutineDispatcher,
    ) : this(
        fileProvider = { file },
        ioDispatcher = ioDispatcher,
    )

    @Inject
    constructor(
        @ApplicationContext context: Context,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        // Defer context.filesDir until an IO call so Hilt construction on main never hits disk.
        fileProvider = { File(File(context.filesDir, DIRECTORY), FILE_NAME) },
        ioDispatcher = ioDispatcher,
    )

    private val file: File by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { fileProvider() }

    private val ioScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val ioMutex = Mutex()
    private val stateLock = Any()
    private val generation = AtomicLong(0L)

    @Volatile
    private var loadedFromDisk = false

    private val _draft = MutableStateFlow<ActiveNoteDraft?>(null)
    override val draft: StateFlow<ActiveNoteDraft?> = _draft.asStateFlow()

    override suspend fun read(): ActiveNoteDraft? {
        if (loadedFromDisk) return _draft.value
        return ioMutex.withLock {
            if (loadedFromDisk) return@withLock _draft.value
            val beforeGen = generation.get()
            val diskDraft = withContext(ioDispatcher) { readLocked() }
            synchronized(stateLock) {
                if (!loadedFromDisk && generation.get() == beforeGen) {
                    _draft.value = diskDraft
                    loadedFromDisk = true
                }
                _draft.value
            }
        }
    }

    override fun saveAsync(draft: ActiveNoteDraft) {
        val gen = synchronized(stateLock) {
            loadedFromDisk = true
            _draft.value = draft
            generation.incrementAndGet()
        }
        ioScope.launch {
            ioMutex.withLock {
                if (generation.get() == gen) {
                    writeLockedSafe(draft)
                }
            }
        }
    }

    override suspend fun save(draft: ActiveNoteDraft) {
        val gen = synchronized(stateLock) {
            loadedFromDisk = true
            _draft.value = draft
            generation.incrementAndGet()
        }
        ioMutex.withLock {
            withContext(ioDispatcher) {
                if (generation.get() == gen) {
                    writeLockedSafe(draft)
                }
            }
        }
    }

    override fun clearAsync(expectedPath: String?) {
        val decision = beginClear(expectedPath) ?: return
        ioScope.launch {
            ioMutex.withLock {
                performClearLocked(expectedPath, decision)
            }
        }
    }

    override suspend fun clear(expectedPath: String?) {
        val decision = beginClear(expectedPath) ?: return
        ioMutex.withLock {
            withContext(ioDispatcher) {
                performClearLocked(expectedPath, decision)
            }
        }
    }

    private fun beginClear(expectedPath: String?): ClearDecision? = synchronized(stateLock) {
        if (expectedPath == null) {
            loadedFromDisk = true
            _draft.value = null
            return ClearDecision(gen = generation.incrementAndGet(), checkDiskPath = false)
        }
        if (loadedFromDisk) {
            if (_draft.value?.filePath != expectedPath) return null
            _draft.value = null
            return ClearDecision(gen = generation.incrementAndGet(), checkDiskPath = false)
        }
        ClearDecision(gen = generation.incrementAndGet(), checkDiskPath = true)
    }

    private fun performClearLocked(expectedPath: String?, decision: ClearDecision) {
        if (generation.get() != decision.gen) return
        if (decision.checkDiskPath && expectedPath != null) {
            val diskDraft = readLocked()
            if (diskDraft == null || diskDraft.filePath == expectedPath) {
                deleteLocked()
                synchronized(stateLock) {
                    if (generation.get() == decision.gen) {
                        _draft.value = null
                        loadedFromDisk = true
                    }
                }
            } else {
                synchronized(stateLock) {
                    if (generation.get() == decision.gen) {
                        _draft.value = diskDraft
                        loadedFromDisk = true
                    }
                }
            }
            return
        }
        deleteLocked()
    }

    private fun readLocked(): ActiveNoteDraft? {
        if (!file.isFile) return null
        return runCatching {
            val json = JsonParser.parseString(file.readText(Charsets.UTF_8)).asJsonObject
            draftOf(json)
        }.onFailure { error ->
            Timber.w("ActiveNoteDraftStore: draft unreadable, ignoring (%s)", error.javaClass.simpleName)
        }.getOrNull()
    }

    private fun writeLockedSafe(draft: ActiveNoteDraft) {
        try {
            val parent = file.parentFile?.takeIf { it.isDirectory || it.mkdirs() }
                ?: throw IOException("Cannot create notes draft directory")
            val temp = File(parent, "$FILE_NAME$TEMP_SUFFIX")
            temp.writeText(jsonOf(draft).toString(), Charsets.UTF_8)
            val replaced = temp.renameTo(file) || (file.delete() && temp.renameTo(file))
            if (!replaced) {
                file.writeText(jsonOf(draft).toString(), Charsets.UTF_8)
                temp.delete()
            }
        } catch (e: IOException) {
            Timber.e(e, "ActiveNoteDraftStore: failed to persist active draft")
        }
    }

    private fun deleteLocked() {
        try {
            if (file.exists() && !file.delete()) {
                Timber.w("ActiveNoteDraftStore: failed to delete draft file %s", file.name)
            }
        } catch (e: SecurityException) {
            Timber.e(e, "ActiveNoteDraftStore: security error deleting draft file")
        }
    }

    private fun jsonOf(draft: ActiveNoteDraft): JsonObject = JsonObject().apply {
        addProperty(KEY_VERSION, FILE_VERSION)
        addProperty(KEY_FILE_PATH, draft.filePath)
        addProperty(KEY_INTENDED_NAME, draft.intendedName)
        addProperty(KEY_TARGET_PARENT_PATH, draft.targetParentPath)
        addProperty(KEY_CONTENT, draft.content)
        addProperty(KEY_IS_DEFERRED, draft.isDeferredNewNote)
        addProperty(KEY_IS_CHECKLIST, draft.isChecklistMode)
        addProperty(KEY_SELECTION_START, draft.selectionStart)
        addProperty(KEY_SELECTION_END, draft.selectionEnd)
        addProperty(KEY_UPDATED_AT_MS, draft.updatedAtMs)
    }

    private fun draftOf(json: JsonObject): ActiveNoteDraft? {
        val filePath = json.stringOrNull(KEY_FILE_PATH)?.takeIf { it.isNotBlank() }
        val content = json.stringOrNull(KEY_CONTENT)
        if (filePath == null || content == null) return null
        val intendedName = json.stringOrNull(KEY_INTENDED_NAME)?.takeIf { it.isNotBlank() }
            ?: File(filePath).name
        val targetParentPath = json.stringOrNull(KEY_TARGET_PARENT_PATH)?.takeIf { it.isNotBlank() }
            ?: File(filePath).parent.orEmpty()
        return ActiveNoteDraft(
            filePath = filePath,
            intendedName = intendedName,
            targetParentPath = targetParentPath,
            content = content,
            isDeferredNewNote = json.get(KEY_IS_DEFERRED)?.asBoolean ?: false,
            isChecklistMode = json.get(KEY_IS_CHECKLIST)?.asBoolean ?: false,
            selectionStart = json.get(KEY_SELECTION_START)?.asInt ?: 0,
            selectionEnd = json.get(KEY_SELECTION_END)?.asInt ?: 0,
            updatedAtMs = json.get(KEY_UPDATED_AT_MS)?.asLong ?: 0L,
        )
    }

    private fun JsonObject.stringOrNull(key: String): String? =
        get(key)?.takeUnless(JsonElement::isJsonNull)?.asString

    private data class ClearDecision(val gen: Long, val checkDiskPath: Boolean)

    private companion object {
        const val DIRECTORY = "notes-draft"
        const val FILE_NAME = "active-draft.json"
        const val TEMP_SUFFIX = ".tmp"
        const val FILE_VERSION = 1
        const val KEY_VERSION = "version"
        const val KEY_FILE_PATH = "filePath"
        const val KEY_INTENDED_NAME = "intendedName"
        const val KEY_TARGET_PARENT_PATH = "targetParentPath"
        const val KEY_CONTENT = "content"
        const val KEY_IS_DEFERRED = "isDeferredNewNote"
        const val KEY_IS_CHECKLIST = "isChecklistMode"
        const val KEY_SELECTION_START = "selectionStart"
        const val KEY_SELECTION_END = "selectionEnd"
        const val KEY_UPDATED_AT_MS = "updatedAtMs"
    }
}
