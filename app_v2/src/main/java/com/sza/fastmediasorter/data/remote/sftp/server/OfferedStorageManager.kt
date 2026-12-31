package com.sza.fastmediasorter.data.remote.sftp.server

import android.content.Context
import com.sza.core.exchange.offered.DeviceStorage
import com.sza.core.exchange.offered.MutationOrigin
import com.sza.core.exchange.offered.OfferedAccess
import com.sza.core.exchange.offered.OfferedEntry
import com.sza.core.exchange.offered.OfferedMutation
import com.sza.core.exchange.offered.OfferedState
import com.sza.core.exchange.offered.OfferedStorageModel
import com.sza.fastmediasorter.data.repository.settings.OfferedStorageStateStore
import com.sza.fastmediasorter.data.repository.settings.SftpServerSettingsStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Android coordinator over `com.sza.core.exchange.offered.OfferedStorageModel` (`REMOTE-CONTROL` 0.29
 * rule 33 P10/P10a/P11).
 *
 * Manages Untouched (`AllStorages`), `Custom`, Reset ("Show all storages again"), Empty state, pre-link
 * share seeding (preserving existing shares, PINs, and `readOnly`), and local-only mutation enforcement
 * across both direct filesystem volumes and persisted SAF tree roots.
 */
@Singleton
class OfferedStorageManager internal constructor(
    private val store: OfferedStorageStateStore,
    private val enumerator: OfferedStorageEnumerator,
    private val confinement: SftpPathConfinement,
    private val serverSettingsStore: SftpServerSettingsStore? = null,
    private val context: Context? = null,
) {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        store: OfferedStorageStateStore,
        enumerator: OfferedStorageEnumerator,
        serverSettingsStore: SftpServerSettingsStore,
    ) : this(
        store = store,
        enumerator = enumerator,
        confinement = SftpPathConfinement.forContext(context),
        serverSettingsStore = serverSettingsStore,
        context = context,
    )

    private val model = OfferedStorageModel(
        store = store,
        storages = { enumerator.enumerateGrantedStorages() },
        canonicalize = { file -> canonicalizeForModel(file) },
    )

    private val mutableChanges = MutableStateFlow(0L)

    /** Monotonic change counter bumped on every local P10a edit and storage attach/detach notification. */
    val changes: StateFlow<Long> = mutableChanges.asStateFlow()

    val stateFlow: StateFlow<OfferedState> get() = store.stateFlow

    val state: OfferedState get() = model.state

    val entries: List<OfferedEntry> get() = model.entries

    /** True when nothing is exposed (Empty state in Custom mode, or no granted storages in Untouched mode). */
    val isEmpty: Boolean get() = model.isEmpty

    /**
     * Granted storages not yet included in the current Custom list (pending offers in Custom mode; empty in
     * Untouched mode where every granted storage is already offered automatically).
     */
    fun offeredToAdd(): List<DeviceStorage> {
        val current = store.load() as? OfferedState.Custom ?: return emptyList()
        val listedSaf = current.entries.mapNotNull { it.path.takeIf(::isSafUri) }.toSet()
        val listedFs = current.entries
            .filterNot { isSafUri(it.path) }
            .mapNotNull { confinement.canonicalOrNull(File(it.path))?.path }
            .toSet()
        return enumerator.enumerateGrantedStorages().filter { storage ->
            if (isSafUri(storage.path)) {
                storage.path !in listedSaf
            } else {
                val canonical = confinement.canonicalOrNull(File(storage.path))?.path ?: storage.path
                canonical !in listedFs
            }
        }
    }

    /** True when the UI should offer "Add all storages" beside the current Custom list. */
    fun canAddAllStorages(): Boolean = state is OfferedState.Custom && offeredToAdd().isNotEmpty()

    /** True when the active list came from pre-link strict shares and remains a non-empty Custom list. */
    fun hasPreLinkCustomShare(): Boolean =
        store.isPreLinkSeeded() && state is OfferedState.Custom && entries.isNotEmpty()

    fun storagePermissionRequirement(): StoragePermissionRequirement =
        enumerator.storagePermissionRequirement()

    /**
     * Adds a filesystem directory or SAF tree URI in Custom mode (local-only per P11).
     * Refuses app-private and Keystore directories.
     */
    @Synchronized
    fun add(
        origin: MutationOrigin,
        path: String,
        name: String,
        readOnly: Boolean = false,
    ): OfferedMutation {
        val trimmedName = name.trim()
        val trimmedPath = path.trim()
        val result = when {
            origin != MutationOrigin.LOCAL -> OfferedMutation.REFUSED_REMOTE
            trimmedName.isBlank() || trimmedPath.isBlank() -> OfferedMutation.INVALID
            isSafUri(trimmedPath) -> addSafEntryLocked(trimmedPath, trimmedName, readOnly)
            !confinement.isPathAllowedAsOfferedRoot(trimmedPath) -> OfferedMutation.INVALID
            else -> model.add(origin, trimmedPath, trimmedName, readOnly)
        }
        if (result == OfferedMutation.APPLIED) bumpChanges()
        return result
    }

    @Synchronized
    fun rename(origin: MutationOrigin, id: String, name: String): OfferedMutation {
        val result = model.rename(origin, id, name.trim())
        if (result == OfferedMutation.APPLIED) bumpChanges()
        return result
    }

    @Synchronized
    fun setReadOnly(origin: MutationOrigin, id: String, readOnly: Boolean): OfferedMutation {
        val result = model.setReadOnly(origin, id, readOnly)
        if (result == OfferedMutation.APPLIED) bumpChanges()
        return result
    }

    @Synchronized
    fun remove(origin: MutationOrigin, id: String): OfferedMutation {
        val result = model.remove(origin, id)
        if (result == OfferedMutation.APPLIED) bumpChanges()
        return result
    }

    /** Reset ("Show all storages again"): returns to Untouched [OfferedState.AllStorages] (local-only). */
    @Synchronized
    fun showAllStorages(origin: MutationOrigin): OfferedMutation {
        val result = model.showAllStorages(origin)
        if (result == OfferedMutation.APPLIED) bumpChanges()
        return result
    }

    /**
     * "Add all storages" beside pre-link/custom shares: appends every unadded granted storage into Custom
     * state while preserving existing shares, names, PINs, and `readOnly` settings.
     */
    @Synchronized
    fun addAllStorages(origin: MutationOrigin): OfferedMutation {
        if (origin != MutationOrigin.LOCAL) return OfferedMutation.REFUSED_REMOTE
        val current = store.load()
        val pending = if (current is OfferedState.Custom) offeredToAdd() else emptyList()
        if (current is OfferedState.Custom && pending.isNotEmpty()) {
            var list = current.entries
            val usedIds = list.map { it.id }.toMutableSet()
            pending.filter { isSafUri(it.path) || confinement.isPathAllowedAsOfferedRoot(it.path) }.forEach { storage ->
                val normalizedPath = if (isSafUri(storage.path)) {
                    storage.path
                } else {
                    confinement.canonicalOrNull(File(storage.path))?.path ?: storage.path
                }
                val id = nextUniqueId(usedIds, list.size + 1)
                usedIds += id
                list = list + OfferedEntry(id = id, path = normalizedPath, name = storage.name, readOnly = false)
            }
            store.save(OfferedState.Custom(list))
            bumpChanges()
        }
        return OfferedMutation.APPLIED
    }

    /**
     * Resolves an absolute filesystem path against the offered list, rejecting app-private/Keystore paths
     * and enforcing narrowest-rule `readOnly`.
     */
    fun resolve(requestedPath: String): OfferedAccess? {
        val requestedFile = if (!isSafUri(requestedPath)) File(requestedPath) else null
        val access = if (requestedFile != null && requestedFile.isAbsolute && !confinement.isExcluded(requestedFile)) {
            model.resolve(requestedPath)?.takeUnless { confinement.isExcluded(it.path) }
        } else {
            null
        }
        return access?.let { found ->
            val rules = readOnlyRules()
            if (confinement.isReadOnly(found.path, rules) && !found.entry.readOnly) {
                found.copy(entry = found.entry.copy(readOnly = true))
            } else {
                found
            }
        }
    }

    /** Builds the active narrowest-rule `readOnly` rules across all filesystem-backed offered entries. */
    fun readOnlyRules(): List<SftpPathConfinement.ReadOnlyRule> = entries
        .filterNot { isSafUri(it.path) }
        .mapNotNull { entry ->
            val canonical = confinement.canonicalOrNull(File(entry.path)) ?: return@mapNotNull null
            if (confinement.isExcluded(canonical)) return@mapNotNull null
            SftpPathConfinement.ReadOnlyRule(canonicalRoot = canonical, readOnly = entry.readOnly)
        }

    /**
     * Idempotently seeds pre-link shared folders as [OfferedState.Custom] when no P10a state has been
     * saved yet, preserving existing shares, PINs, and `readOnly` settings. Leaves fresh installs with no
     * pre-link shares in Untouched [OfferedState.AllStorages].
     */
    @Synchronized
    fun seedPreLinkEntriesIfNeeded(preLinkEntries: List<OfferedEntry>): Boolean {
        val cleaned = if (preLinkEntries.isNotEmpty() && !store.hasPersistedState()) {
            preLinkEntries.distinctBy { it.path }.filter { entry ->
                isSafUri(entry.path) || confinement.isPathAllowedAsOfferedRoot(entry.path)
            }
        } else {
            emptyList()
        }
        val seeded = cleaned.isNotEmpty() && store.seedIfUninitialized(OfferedState.Custom(cleaned))
        if (seeded) bumpChanges()
        return seeded
    }

    /** Convenience seeding from [SftpServerSettingsStore.rootUris] before the first personal-mode share. */
    suspend fun seedPreLinkSharesIfNeeded(): Boolean {
        val rootUris = if (!store.hasPersistedState()) {
            serverSettingsStore?.snapshot()?.rootUris.orEmpty()
        } else {
            emptyList()
        }
        val entries = rootUris.distinct().mapIndexed { index, uri ->
            val name = context?.let { SftpServedRoots.displayName(it, listOf(uri)) }
                ?: SftpServedRoots.fallbackFolderName(uri)
                ?: "$FALLBACK_PRELINK_NAME ${index + 1}"
            OfferedEntry(
                id = "$PRELINK_ID_PREFIX${index + 1}",
                path = uri,
                name = name,
                readOnly = false,
            )
        }
        return entries.isNotEmpty() && seedPreLinkEntriesIfNeeded(entries)
    }

    /** Signals that attached/detached Android storages changed so live observers re-evaluate roots. */
    fun notifyStoragesChanged() {
        bumpChanges()
    }

    fun pathConfinement(): SftpPathConfinement = confinement

    private fun addSafEntryLocked(uri: String, name: String, readOnly: Boolean): OfferedMutation {
        val current = entries
        if (current.any { it.path == uri }) return OfferedMutation.INVALID
        val usedIds = current.map { it.id }.toSet()
        val id = nextUniqueId(usedIds, current.size + 1)
        store.save(OfferedState.Custom(current + OfferedEntry(id = id, path = uri, name = name, readOnly = readOnly)))
        return OfferedMutation.APPLIED
    }

    private fun nextUniqueId(used: Set<String>, start: Int): String {
        var number = start
        while ("$ENTRY_ID_PREFIX$number" in used) number++
        return "$ENTRY_ID_PREFIX$number"
    }

    private fun canonicalizeForModel(file: File): File =
        if (isSafUri(file.path)) file else confinement.canonicalOrNull(file) ?: file.canonicalFile

    private fun bumpChanges() {
        mutableChanges.value = mutableChanges.value + 1L
    }

    companion object {
        private const val SAF_PREFIX = "content://"
        private const val ENTRY_ID_PREFIX = "entry-"
        private const val PRELINK_ID_PREFIX = "prelink-"
        private const val FALLBACK_PRELINK_NAME = "Folder"

        fun isSafUri(path: String): Boolean = path.startsWith(SAF_PREFIX)
    }
}
