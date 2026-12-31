package com.sza.fastmediasorter.wear.data.repository

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonSyntaxException
import com.sza.fastmediasorter.wear.domain.model.WearStreamPinDeltaItem
import com.sza.fastmediasorter.wear.domain.model.WearStreamPinsDeltaPayload
import com.sza.fastmediasorter.wear.domain.model.WearStreamPinsPayload
import com.sza.fastmediasorter.wear.domain.model.appendStreamPinDelta
import com.sza.fastmediasorter.wear.domain.model.foldWearStreamIdentity
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * S2497: the watch-authored stream pins store with offline-queued delta synchronisation to the phone.
 *
 * Separated from [WearFavoritesRepository] and [WearPhonePinsRepository]:
 * - Favourites represent media favorites (Heart icon) displayed on the Favorites screen.
 * - Pins represent stream ranking top-group placement (Pin icon) displayed on the Streams list.
 * - Phone pins represent the cache of the phone's decision.
 *
 * Persisted locally so that a watch offline or restarted preserves both the pinned order and any
 * pending pin deltas awaiting delivery to the phone.
 */
@Singleton
class WearStreamPinsRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val gson: Gson,
    private val phonePinsRepository: WearPhonePinsRepository
) {

    private val dir: File get() = File(context.filesDir, "streams")
    private val watchPinsFile: File get() = File(dir, "watch_pins.json")
    private val pendingDeltasFile: File get() = File(dir, "pending_pin_deltas.json")

    private val _watchPins = MutableStateFlow<Set<String>>(emptySet())

    // Held beside the set: a StateFlow drops a set that differs only in order.
    private val _watchPinOrder = MutableStateFlow<List<String>>(emptyList())

    /**
     * S3797: a pin change reads the pin set and the delta file, edits both in memory and writes both
     * back; interleaved, each change would write a copy missing the other's.
     */
    private val writeTurn = Mutex()

    init {
        val stored = readWatchPinsFromFile()
        _watchPins.value = stored
        _watchPinOrder.value = stored.toList()
    }

    /** Observes stream identities pinned locally on this watch. */
    fun observeWatchPins(): StateFlow<Set<String>> = _watchPins.asStateFlow()

    /** The watch's pins, topmost first. */
    fun observeWatchPinOrder(): StateFlow<List<String>> = _watchPinOrder.asStateFlow()

    /** Observes stream identities pinned on the phone. */
    fun observePhonePins(): StateFlow<Set<String>> = phonePinsRepository.observe()

    /** Synchronous snapshot of watch-pinned stream identities. */
    fun getWatchPins(): Set<String> = LinkedHashSet(_watchPinOrder.value)

    /** Checks whether a stream is pinned either on this watch or on the phone. */
    fun isPinned(urlOrIdentity: String): Boolean {
        val identity = foldWearStreamIdentity(urlOrIdentity)
        return identity in _watchPins.value || identity in phonePinsRepository.observe().value
    }

    /** Checks whether a stream is pinned specifically on this watch. */
    fun isPinnedOnWatch(urlOrIdentity: String): Boolean {
        val identity = foldWearStreamIdentity(urlOrIdentity)
        return identity in _watchPins.value
    }

    /** Toggles the watch-pinned state for a stream and queues a delta. Returns the new state. */
    suspend fun togglePin(urlOrIdentity: String): Boolean = storeWrite {
        val identity = foldWearStreamIdentity(urlOrIdentity)
        val wasPinned = isPinned(identity)
        val newPinned = !wasPinned
        setPinInternal(identity, newPinned)
        newPinned
    }

    /** Sets the watch-pinned state explicitly and queues a delta. */
    suspend fun setPin(urlOrIdentity: String, isPinned: Boolean) = storeWrite {
        val identity = foldWearStreamIdentity(urlOrIdentity)
        setPinInternal(identity, isPinned)
    }

    /**
     * Drops the watch's own copy of pins the phone has withdrawn, so the phone's result wins. A pin whose
     * change is still queued stays: the phone has not heard it yet. Queues nothing.
     */
    suspend fun dropPinsRemovedByPhone(removed: Set<String>) = storeWrite {
        val pending = readPendingDeltasFromFile().map { foldWearStreamIdentity(it.urlOrIdentity) }.toSet()
        val current = getWatchPins()
        val kept = current - (removed - pending)
        if (kept.size != current.size) saveWatchPins(kept)
    }

    /**
     * Takes a marks sync result: [added] stand on top in their order, [removed] go, every other pin stays.
     * Queues nothing for the phone.
     */
    suspend fun applySyncedPins(added: List<String>, removed: Set<String>) = storeWrite {
        val current = getWatchPins()
        val next = LinkedHashSet(added).apply { addAll(current - removed) }
        if (next.toList() != current.toList()) saveWatchPins(next)
    }

    private fun saveWatchPins(identities: Set<String>) {
        dir.mkdirs()
        val pinsPayload: WearStreamPinsPayload = WearStreamPinsPayload(identities = identities.toList())
        writeAtomically(watchPinsFile, gson.toJson(pinsPayload).toByteArray(Charsets.UTF_8))
        _watchPinOrder.value = identities.toList()
        _watchPins.value = identities
    }

    private suspend fun <T> storeWrite(block: () -> T): T = withContext(Dispatchers.IO) {
        writeTurn.withLock { block() }
    }

    private fun setPinInternal(identity: String, isPinned: Boolean) {
        val held = getWatchPins()
        val watchChanged = isPinned != (identity in held)
        // A new pin goes on top, as it does on the phone.
        val next = if (isPinned) LinkedHashSet(listOf(identity) + held) else held - identity
        val isPinnedOnPhone = identity in phonePinsRepository.observe().value
        val shouldQueueDelta = watchChanged || (!isPinned && isPinnedOnPhone)

        if (watchChanged || shouldQueueDelta) {
            dir.mkdirs()
            if (watchChanged) saveWatchPins(next)

            if (shouldQueueDelta) {
                val deltas = readPendingDeltasFromFile()
                val item = WearStreamPinDeltaItem(
                    urlOrIdentity = identity,
                    isPinned = isPinned,
                    changedAt = System.currentTimeMillis()
                )
                val updatedDeltas = appendStreamPinDelta(deltas, item)
                val deltaPayload: WearStreamPinsDeltaPayload = WearStreamPinsDeltaPayload(items = updatedDeltas)
                val deltasJson = gson.toJson(deltaPayload)
                writeAtomically(pendingDeltasFile, deltasJson.toByteArray(Charsets.UTF_8))
                Timber.d("WearStreamPinsRepository: pin=$isPinned saved, pending deltas=${updatedDeltas.size}")
                WearStreamMarksUserChanges.mark()
            }
        }
    }

    suspend fun getPendingDelta(): List<WearStreamPinDeltaItem> = withContext(Dispatchers.IO) {
        readPendingDeltasFromFile()
    }

    /**
     * S3974: drops only the [sent] entries, re-reading the queue under the write lock, so a pin
     * change queued while the send was in flight stays queued for the next one.
     */
    suspend fun removeSentDelta(sent: List<WearStreamPinDeltaItem>) = storeWrite {
        val sentSet = sent.toSet()
        val remaining = readPendingDeltasFromFile().filterNot { it in sentSet }
        val deltaPayload: WearStreamPinsDeltaPayload = WearStreamPinsDeltaPayload(items = remaining)
        val deltasJson = gson.toJson(deltaPayload)
        writeAtomically(pendingDeltasFile, deltasJson.toByteArray(Charsets.UTF_8))
    }

    private fun readWatchPinsFromFile(): Set<String> {
        val file = watchPinsFile
        if (!file.isFile) return emptySet()
        return try {
            val json = file.readText(Charsets.UTF_8)
            val payload = gson.fromJson(json, WearStreamPinsPayload::class.java)
            payload?.identities?.toSet().orEmpty()
        } catch (e: IOException) {
            Timber.w(e, "WearStreamPinsRepository: failed to read watch pins")
            emptySet()
        } catch (e: JsonSyntaxException) {
            Timber.w(e, "WearStreamPinsRepository: failed to read watch pins")
            emptySet()
        }
    }

    private fun readPendingDeltasFromFile(): List<WearStreamPinDeltaItem> {
        val file = pendingDeltasFile
        if (!file.isFile) return emptyList()
        return try {
            val json = file.readText(Charsets.UTF_8)
            val payload = gson.fromJson(json, WearStreamPinsDeltaPayload::class.java)
            payload?.items.orEmpty()
        } catch (e: IOException) {
            Timber.w(e, "WearStreamPinsRepository: failed to read pending deltas")
            emptyList()
        } catch (e: JsonSyntaxException) {
            Timber.w(e, "WearStreamPinsRepository: failed to read pending deltas")
            emptyList()
        }
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            target.writeBytes(bytes)
            tmp.delete()
        }
    }
}
