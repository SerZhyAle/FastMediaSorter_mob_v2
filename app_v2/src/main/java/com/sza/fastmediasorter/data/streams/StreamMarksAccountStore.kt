package com.sza.fastmediasorter.data.streams

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.cloud.DriveStreamMarksCarrier
import com.sza.fastmediasorter.data.cloud.GoogleDriveBrowserAuthManager
import com.sza.fastmediasorter.data.cloud.GoogleDriveRestClient
import com.sza.fastmediasorter.data.cloud.helpers.GoogleDriveAppDataApi
import com.sza.fastmediasorter.data.remote.exchange.ExchangeStreamMarksCarriers
import com.sza.fastmediasorter.data.repository.DeviceExchangeAccountRepository
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.streams.marks.MarksFailure
import com.sza.fastmediasorter.domain.streams.marks.MarksSyncResult
import com.sza.fastmediasorter.domain.streams.marks.StreamMarkAddress
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksCarrier
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksRecordStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/** Kind of account that can carry stream marks (STREAM-MARKS-SYNC rules 24 and 30). */
enum class StreamMarksAccountKind {
    GOOGLE_DRIVE,
    EXCHANGE_SERVER,
}

/** Stored outcome of the last sync attempt for one account (rules 26, 27 and 36). */
data class StreamMarksLastOutcome(
    val failure: MarksFailure? = null,
    val pinsAdded: Int = 0,
    val pinsRemoved: Int = 0,
    val favoritesAdded: Int = 0,
    val favoritesRemoved: Int = 0,
    val channelsAdded: Int = 0,
    val staying: Int = 0,
    val hasNewer: Boolean = false,
    val isJoin: Boolean = false,
    val awaitsOthers: Boolean = false,
    val refusal: MarksFailure? = null,
) {
    val isSuccess: Boolean get() = failure == null

    companion object {
        fun fromResult(result: MarksSyncResult): StreamMarksLastOutcome = StreamMarksLastOutcome(
            pinsAdded = result.pinsAdded,
            pinsRemoved = result.pinsRemoved,
            favoritesAdded = result.favoritesAdded,
            favoritesRemoved = result.favoritesRemoved,
            channelsAdded = result.channelsAdded,
            staying = result.staying,
            hasNewer = result.hasNewer,
            isJoin = result.isJoin,
            awaitsOthers = result.awaitsOthers,
            refusal = result.refusal,
        )

        fun fromFailure(failure: MarksFailure): StreamMarksLastOutcome =
            StreamMarksLastOutcome(failure = failure)
    }
}

/** One account shown in the stream-marks sync list (rules 24 and 30). */
data class StreamMarksAccountItem(
    val key: String,
    val kind: StreamMarksAccountKind,
    val displayName: String,
    val enabled: Boolean,
    val canTakePart: Boolean,
    val isGuest: Boolean = false,
    val lastSyncAtMs: Long? = null,
    val lastOutcome: StreamMarksLastOutcome? = null,
) {
    // Rule 29: displayName holds an email, login or server address and must not reach a log line.
    override fun toString(): String =
        "StreamMarksAccountItem(kind=$kind, enabled=$enabled, canTakePart=$canTakePart, " +
            "isGuest=$isGuest, lastSyncAtMs=$lastSyncAtMs, lastOutcome=$lastOutcome)"
}

/** Supplies the live Drive and exchange accounts and builds their carriers. */
interface StreamMarksAccountSources {
    val exchangeEntries: Flow<List<DeviceExchangeAccountEntry>>
    fun driveAccountEmail(): String?
    fun driveCarrier(accountKey: String): StreamMarksCarrier
    fun exchangeKeyOf(entry: DeviceExchangeAccountEntry): String
    fun exchangeCarrierOf(entry: DeviceExchangeAccountEntry): StreamMarksCarrier
}

/** Production [StreamMarksAccountSources] backed by Google Drive and the exchange account repository. */
@Singleton
class DefaultStreamMarksAccountSources @Inject constructor(
    private val exchangeAccounts: DeviceExchangeAccountRepository,
    private val exchangeCarriers: ExchangeStreamMarksCarriers,
    private val driveClient: GoogleDriveRestClient,
    private val driveBrowserAuth: GoogleDriveBrowserAuthManager,
    private val driveAppDataApi: GoogleDriveAppDataApi,
) : StreamMarksAccountSources {

    override val exchangeEntries: Flow<List<DeviceExchangeAccountEntry>>
        get() = exchangeAccounts.entries

    override fun driveAccountEmail(): String? =
        driveClient.getAccountEmail()?.takeIf { it.isNotBlank() }
            ?: driveBrowserAuth.peekStoredAccountEmail()?.takeIf { it.isNotBlank() }

    override fun driveCarrier(accountKey: String): StreamMarksCarrier =
        DriveStreamMarksCarrier(driveAppDataApi, accountKey)

    override fun exchangeKeyOf(entry: DeviceExchangeAccountEntry): String =
        exchangeCarriers.keyOf(entry)

    override fun exchangeCarrierOf(entry: DeviceExchangeAccountEntry): StreamMarksCarrier =
        exchangeCarriers.carrierOf(entry)
}

/**
 * Private per-device choice of which accounts sync stream marks, with the time and outcome of the last sync.
 *
 * The backing file lives under `noBackupFilesDir` so a system restore never turns sync on silently (rule 24).
 * No email, login or server address is ever written to the file or logged (rule 29).
 */
class StreamMarksAccountStore(
    location: () -> File,
    private val io: CoroutineDispatcher,
    private val records: StreamMarksRecordStore,
    private val sources: StreamMarksAccountSources,
) {
    private val file by lazy(location)
    private val mutex = Mutex()
    private val revision = MutableStateFlow(0L)

    /** Google Drive first (when signed in), then every entry of [StreamMarksAccountSources.exchangeEntries]. */
    suspend fun accounts(): List<StreamMarksAccountItem> {
        val entries = sources.exchangeEntries.first()
        return buildAccounts(entries)
    }

    /** Reactive view of [accounts], updating when exchange entries or local choices change. */
    fun observeAccounts(): Flow<List<StreamMarksAccountItem>> =
        combine(sources.exchangeEntries, revision) { entries, _ -> buildAccounts(entries) }

    /** Carriers of the accounts that are currently turned on and allowed to take part, Drive first. */
    suspend fun enabledCarriers(): List<StreamMarksCarrier> {
        val entries = sources.exchangeEntries.first()
        val stored = loadAndPrune(entries)
        val carriers = mutableListOf<StreamMarksCarrier>()
        val driveEmail = sources.driveAccountEmail()?.takeIf { it.isNotBlank() }
        if (driveEmail != null) {
            val driveKey = driveKeyOf(driveEmail)
            if (stored[driveKey]?.enabled == true) {
                carriers += sources.driveCarrier(driveKey)
            }
        }
        entries.forEach { entry ->
            if (entry.takesPartInStreamMarks) {
                val key = sources.exchangeKeyOf(entry)
                if (stored[key]?.enabled == true) {
                    carriers += sources.exchangeCarrierOf(entry)
                }
            }
        }
        return carriers
    }

    /** True when at least one eligible account is turned on. */
    suspend fun hasEnabledAccount(): Boolean = accounts().any { it.enabled && it.canTakePart }

    /**
     * Turns sync on or off for [accountKey]. Turning an account off drops its joined mark from
     * [StreamMarksRecordStore.accounts] while keeping the merged state, so turning it on again joins (rule 19).
     */
    suspend fun setEnabled(accountKey: String, enabled: Boolean) {
        val entries = sources.exchangeEntries.first()
        mutex.withLock {
            val current = loadAndPruneLocked(entries).toMutableMap()
            val existing = current[accountKey]
            val deviceId = entries.firstOrNull { sources.exchangeKeyOf(it) == accountKey }?.deviceId
            current[accountKey] = StoredAccountChoice(
                enabled = enabled,
                deviceId = deviceId ?: existing?.deviceId,
                lastSyncAtMs = existing?.lastSyncAtMs,
                lastOutcome = existing?.lastOutcome,
            )
            withContext(io) { save(current) }
            if (!enabled) {
                dropJoinedMarksLocked(setOf(accountKey))
            }
            revision.value++
        }
    }

    /**
     * Deletes this installation's published document from [accountKey] (rule 25), then drops its joined mark
     * from [StreamMarksRecordStore.accounts] (rule 19) and ensures the choice is off.
     *
     * Returns true when the account's carrier was found and withdrawn, false when no matching account is present.
     */
    suspend fun withdraw(accountKey: String): Boolean {
        val entries = sources.exchangeEntries.first()
        val carrier = carrierFor(accountKey, entries) ?: return false
        val record = records.read()
        carrier.withdraw(record)
        mutex.withLock {
            val current = loadAndPruneLocked(entries).toMutableMap()
            val existing = current[accountKey]
            if (existing != null && existing.enabled) {
                current[accountKey] = existing.copy(enabled = false)
                withContext(io) { save(current) }
            }
            dropJoinedMarksLocked(setOf(accountKey))
            revision.value++
        }
        return true
    }

    /** Persists the time and outcome of the last sync attempt for [accountKey]. */
    suspend fun recordOutcome(accountKey: String, syncedAtMs: Long, outcome: StreamMarksLastOutcome) {
        val entries = sources.exchangeEntries.first()
        mutex.withLock {
            val current = loadAndPruneLocked(entries).toMutableMap()
            val existing = current[accountKey]
            val deviceId = entries.firstOrNull { sources.exchangeKeyOf(it) == accountKey }?.deviceId
            current[accountKey] = StoredAccountChoice(
                enabled = existing?.enabled == true,
                deviceId = deviceId ?: existing?.deviceId,
                lastSyncAtMs = syncedAtMs,
                lastOutcome = outcome,
            )
            withContext(io) { save(current) }
            revision.value++
        }
    }

    private suspend fun buildAccounts(entries: List<DeviceExchangeAccountEntry>): List<StreamMarksAccountItem> {
        val stored = loadAndPrune(entries)
        val items = mutableListOf<StreamMarksAccountItem>()
        val driveEmail = sources.driveAccountEmail()?.takeIf { it.isNotBlank() }
        if (driveEmail != null) {
            val key = driveKeyOf(driveEmail)
            val saved = stored[key]
            items += StreamMarksAccountItem(
                key = key,
                kind = StreamMarksAccountKind.GOOGLE_DRIVE,
                displayName = driveEmail,
                enabled = saved?.enabled == true,
                canTakePart = true,
                isGuest = false,
                lastSyncAtMs = saved?.lastSyncAtMs,
                lastOutcome = saved?.lastOutcome,
            )
        }
        entries.forEach { entry ->
            val key = sources.exchangeKeyOf(entry)
            val saved = stored[key]
            val canTakePart = entry.takesPartInStreamMarks
            items += StreamMarksAccountItem(
                key = key,
                kind = StreamMarksAccountKind.EXCHANGE_SERVER,
                displayName = displayNameOf(entry),
                enabled = canTakePart && saved?.enabled == true,
                canTakePart = canTakePart,
                isGuest = entry.accountKind == DeviceExchangeAccountEntry.ACCOUNT_KIND_GUEST,
                lastSyncAtMs = saved?.lastSyncAtMs,
                lastOutcome = saved?.lastOutcome,
            )
        }
        return items
    }

    private fun carrierFor(
        accountKey: String,
        entries: List<DeviceExchangeAccountEntry>,
    ): StreamMarksCarrier? {
        val driveEmail = sources.driveAccountEmail()?.takeIf { it.isNotBlank() }
        return if (driveEmail != null && driveKeyOf(driveEmail) == accountKey) {
            sources.driveCarrier(accountKey)
        } else {
            entries.firstOrNull { sources.exchangeKeyOf(it) == accountKey }
                ?.let(sources::exchangeCarrierOf)
        }
    }

    private suspend fun loadAndPrune(entries: List<DeviceExchangeAccountEntry>): Map<String, StoredAccountChoice> =
        mutex.withLock { loadAndPruneLocked(entries) }

    // Rule 24: an exchange entry removed by the user takes its choice with it, so reconnecting it asks again.
    private suspend fun loadAndPruneLocked(
        entries: List<DeviceExchangeAccountEntry>,
    ): Map<String, StoredAccountChoice> {
        val loaded = withContext(io) { load() }
        val entriesByKey = entries.associateBy(sources::exchangeKeyOf)
        val staleKeys = loaded.entries.mapNotNull { (key, choice) ->
            if (!key.startsWith(EXCHANGE_KEY_PREFIX)) return@mapNotNull null
            val current = entriesByKey[key]
            val isRemoved = current == null
            val isReEnrolled = current != null && choice.deviceId != null && choice.deviceId != current.deviceId
            if (isRemoved || isReEnrolled) key else null
        }.toSet()
        if (staleKeys.isEmpty()) return loaded
        val cleaned = loaded - staleKeys
        withContext(io) { save(cleaned) }
        dropJoinedMarksLocked(staleKeys)
        Timber.d("StreamMarksAccountStore: pruned %d removed exchange account choices", staleKeys.size)
        return cleaned
    }

    private suspend fun dropJoinedMarksLocked(keys: Set<String>) {
        val record = records.read()
        val remaining = record.accounts - keys
        if (remaining.size != record.accounts.size) {
            records.commit(record.copy(accounts = remaining))
        }
    }

    private fun load(): Map<String, StoredAccountChoice> {
        if (!file.exists()) return emptyMap()
        return runCatching {
            val root = JsonParser.parseString(file.readText()).asJsonObject
            StreamMarksAccountCodec.readAccounts(root)
        }.getOrElse { error ->
            error.rethrowIfCancellation()
            Timber.w("StreamMarksAccountStore: unreadable choice file (%s)", error.javaClass.simpleName)
            emptyMap()
        }
    }

    // Atomic replace: a crash mid-write leaves the previous choice file intact.
    private fun save(accounts: Map<String, StoredAccountChoice>) {
        file.parentFile?.mkdirs()
        val draft = File(file.path + DRAFT_SUFFIX)
        draft.writeText(StreamMarksAccountCodec.writeAccounts(accounts).toString())
        val moved = draft.renameTo(file) || (file.delete() && draft.renameTo(file))
        if (!moved) throw IOException("stream marks account choices were not replaced")
    }

    private fun displayNameOf(entry: DeviceExchangeAccountEntry): String =
        if (entry.login.isNotBlank()) "${entry.login}@${entry.host}" else entry.host

    companion object {
        const val DRIVE_KEY_PREFIX = "drive:"
        const val EXCHANGE_KEY_PREFIX = "exchange:"
        private const val DRAFT_SUFFIX = ".new"

        /** Rule 24/29: hashed lowercase Google account address so another Google account reads as off. */
        fun driveKeyOf(accountEmail: String): String =
            DRIVE_KEY_PREFIX + StreamMarkAddress.idOf(accountEmail.trim().lowercase(Locale.ROOT))
    }
}

internal data class StoredAccountChoice(
    val enabled: Boolean,
    val deviceId: String? = null,
    val lastSyncAtMs: Long? = null,
    val lastOutcome: StreamMarksLastOutcome? = null,
)

private object StreamMarksAccountCodec {

    private const val FILE_VERSION = 1
    private const val KEY_VERSION = "version"
    private const val KEY_ACCOUNTS = "accounts"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_DEVICE_ID = "deviceId"
    private const val KEY_LAST_SYNC_AT = "lastSyncAtMs"
    private const val KEY_LAST_OUTCOME = "lastOutcome"
    private const val KEY_FAILURE = "failure"
    private const val KEY_PINS_ADDED = "pinsAdded"
    private const val KEY_PINS_REMOVED = "pinsRemoved"
    private const val KEY_FAVORITES_ADDED = "favoritesAdded"
    private const val KEY_FAVORITES_REMOVED = "favoritesRemoved"
    private const val KEY_CHANNELS_ADDED = "channelsAdded"
    private const val KEY_STAYING = "staying"
    private const val KEY_HAS_NEWER = "hasNewer"
    private const val KEY_IS_JOIN = "isJoin"
    private const val KEY_AWAITS_OTHERS = "awaitsOthers"
    private const val KEY_REFUSAL = "refusal"

    fun readAccounts(root: JsonObject): Map<String, StoredAccountChoice> {
        val accountsObj = root.objectOrNull(KEY_ACCOUNTS) ?: return emptyMap()
        val result = LinkedHashMap<String, StoredAccountChoice>()
        accountsObj.keySet().forEach { key ->
            val obj = accountsObj.objectOrNull(key) ?: return@forEach
            result[key] = StoredAccountChoice(
                enabled = obj.boolOrNull(KEY_ENABLED) == true,
                deviceId = obj.stringOrNull(KEY_DEVICE_ID),
                lastSyncAtMs = obj.longOrNull(KEY_LAST_SYNC_AT),
                lastOutcome = obj.objectOrNull(KEY_LAST_OUTCOME)?.let(::readOutcome),
            )
        }
        return result
    }

    fun writeAccounts(accounts: Map<String, StoredAccountChoice>): JsonObject {
        val accountsObj = JsonObject()
        accounts.forEach { (key, choice) ->
            val item = JsonObject().apply {
                addProperty(KEY_ENABLED, choice.enabled)
                choice.deviceId?.let { addProperty(KEY_DEVICE_ID, it) }
                choice.lastSyncAtMs?.let { addProperty(KEY_LAST_SYNC_AT, it) }
                choice.lastOutcome?.let { add(KEY_LAST_OUTCOME, writeOutcome(it)) }
            }
            accountsObj.add(key, item)
        }
        return JsonObject().apply {
            addProperty(KEY_VERSION, FILE_VERSION)
            add(KEY_ACCOUNTS, accountsObj)
        }
    }

    private fun readOutcome(obj: JsonObject): StreamMarksLastOutcome = StreamMarksLastOutcome(
        failure = obj.stringOrNull(KEY_FAILURE)?.let(::parseFailure),
        pinsAdded = obj.intOrZero(KEY_PINS_ADDED),
        pinsRemoved = obj.intOrZero(KEY_PINS_REMOVED),
        favoritesAdded = obj.intOrZero(KEY_FAVORITES_ADDED),
        favoritesRemoved = obj.intOrZero(KEY_FAVORITES_REMOVED),
        channelsAdded = obj.intOrZero(KEY_CHANNELS_ADDED),
        staying = obj.intOrZero(KEY_STAYING),
        hasNewer = obj.boolOrNull(KEY_HAS_NEWER) == true,
        isJoin = obj.boolOrNull(KEY_IS_JOIN) == true,
        awaitsOthers = obj.boolOrNull(KEY_AWAITS_OTHERS) == true,
        refusal = obj.stringOrNull(KEY_REFUSAL)?.let(::parseFailure),
    )

    private fun writeOutcome(outcome: StreamMarksLastOutcome): JsonObject = JsonObject().apply {
        outcome.failure?.let { addProperty(KEY_FAILURE, it.name) }
        addProperty(KEY_PINS_ADDED, outcome.pinsAdded)
        addProperty(KEY_PINS_REMOVED, outcome.pinsRemoved)
        addProperty(KEY_FAVORITES_ADDED, outcome.favoritesAdded)
        addProperty(KEY_FAVORITES_REMOVED, outcome.favoritesRemoved)
        addProperty(KEY_CHANNELS_ADDED, outcome.channelsAdded)
        addProperty(KEY_STAYING, outcome.staying)
        addProperty(KEY_HAS_NEWER, outcome.hasNewer)
        addProperty(KEY_IS_JOIN, outcome.isJoin)
        addProperty(KEY_AWAITS_OTHERS, outcome.awaitsOthers)
        outcome.refusal?.let { addProperty(KEY_REFUSAL, it.name) }
    }

    private fun parseFailure(name: String): MarksFailure? =
        MarksFailure.entries.firstOrNull { it.name == name }

    private fun JsonElement?.isPrimitiveString(): Boolean =
        this != null && isJsonPrimitive && asJsonPrimitive.isString

    private fun JsonObject.stringOrNull(key: String): String? =
        get(key)?.takeIf { it.isPrimitiveString() }?.asString

    private fun JsonObject.objectOrNull(key: String): JsonObject? =
        get(key)?.takeIf { it.isJsonObject }?.asJsonObject

    private fun JsonObject.boolOrNull(key: String): Boolean? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean

    private fun JsonObject.longOrNull(key: String): Long? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong

    private fun JsonObject.intOrZero(key: String): Int = longOrNull(key)?.toInt() ?: 0
}
