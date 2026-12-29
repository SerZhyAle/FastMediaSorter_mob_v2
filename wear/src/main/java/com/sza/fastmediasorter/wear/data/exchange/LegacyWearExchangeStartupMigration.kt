package com.sza.fastmediasorter.wear.data.exchange

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.google.gson.reflect.TypeToken
import com.sza.core.exchange.EntryStore
import com.sza.core.exchange.ExchangeAccountEntry
import com.sza.core.exchange.ExchangeAccountState
import com.sza.core.exchange.android.AndroidKeystoreKeyCipher
import com.sza.core.exchange.android.PreferencesSecretStore
import com.sza.core.exchange.circle.CircleMode
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import com.sza.core.exchange.DeviceExchangeAccountEntry as CoreDeviceExchangeAccountEntry

/**
 * Idempotent watch startup wiring for [LegacyWearExchangeMigrator] (ANDROID-CORE-ENGINE rule 13,
 * canon invariants 6 and 11).
 *
 * Migrates existing watch exchange entries, tokens, and trusted peer keys into `com.sza.core.exchange`
 * stores while strictly keeping every device in [CircleMode.STRICT] until explicitly linked via the paired
 * phone. Never overwrites an already persisted `PERSONAL` state on re-run.
 */
@Singleton
class LegacyWearExchangeStartupMigration internal constructor(
    private val sentinelPrefs: SharedPreferences,
    private val circleStore: WearExchangeCircleStore,
    private val migratorProvider: () -> LegacyWearExchangeMigrator,
) {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        entryStore: WearExchangeEntryStore,
        e2eStore: WearExchangeE2eStore,
        circleStore: WearExchangeCircleStore,
        profile: WearExchangeDeviceProfile,
    ) : this(
        sentinelPrefs = context.getSharedPreferences(SENTINEL_PREFS, Context.MODE_PRIVATE),
        circleStore = circleStore,
        migratorProvider = {
            val coreEntryStore = WearSharedPreferencesCoreEntryStore(
                context.getSharedPreferences(CORE_ENTRIES_PREFS, Context.MODE_PRIVATE),
            )
            val coreSecretStore = PreferencesSecretStore(
                preferences = context.getSharedPreferences(CORE_TOKENS_PREFS, Context.MODE_PRIVATE),
                cipher = AndroidKeystoreKeyCipher(CORE_TOKENS_KEY_ALIAS),
            )
            LegacyWearExchangeMigrator(
                legacyEntryStore = entryStore,
                legacyE2eStore = e2eStore,
                targetEntryStore = coreEntryStore,
                targetSecretStore = coreSecretStore,
                deviceName = profile.deviceName,
            )
        },
    )

    /** Idempotent. Safe to invoke from `FastMediaSorterWearApp.onCreate` off the main thread. */
    suspend fun runIfNeeded(): MigratedWearExchangeState? {
        if (sentinelPrefs.getBoolean(KEY_DONE, false)) return null
        return try {
            runMigration().also { result ->
                if (result.failedAccountCount == 0) {
                    sentinelPrefs.edit().putBoolean(KEY_DONE, true).commit()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Timber.w(e, "Wear legacy exchange migration IO failure; will retry on next launch")
            null
        } catch (e: GeneralSecurityException) {
            Timber.w(e, "Wear legacy exchange migration Keystore failure; will retry on next launch")
            null
        } catch (e: IllegalStateException) {
            Timber.w(e, "Wear legacy exchange migration state failure; will retry on next launch")
            null
        }
    }

    /** Runs one idempotent migration pass and seeds missing circle states in [CircleMode.STRICT]. */
    internal suspend fun runMigration(): MigratedWearExchangeState {
        val migrated = migratorProvider().migrate()
        for ((deviceId, strictState) in migrated.circleStatesByDeviceId) {
            // Never overwrite an already persisted circle state (especially an explicitly linked PERSONAL one).
            if (circleStore.existing(deviceId) == null) {
                check(strictState.mode == CircleMode.STRICT && strictState.identity == null) {
                    "watch migration must never widen access out of STRICT"
                }
                circleStore.save(deviceId, strictState)
            }
        }
        Timber.i("Wear legacy exchange migration completed: %s", migrated)
        return migrated
    }

    companion object {
        const val CORE_ENTRIES_PREFS = "wear_exchange_core_entries_v1"
        const val CORE_TOKENS_PREFS = "wear_exchange_core_tokens_v1"
        private const val CORE_TOKENS_KEY_ALIAS = "fms-wear-core-exchange-tokens-v1"
        private const val SENTINEL_PREFS = "fms_wear_legacy_exchange_migration_v1"
        private const val KEY_DONE = "migrated_v1"
    }
}

/**
 * Backup-excluded [EntryStore] for migrated watch [ExchangeAccountEntry] metadata (no tokens or passwords).
 */
internal class WearSharedPreferencesCoreEntryStore(
    private val preferences: SharedPreferences,
) : EntryStore {

    private val lock = Any()
    private val gson = Gson()
    private val listType = TypeToken.getParameterized(List::class.java, ExchangeAccountEntry::class.java).type

    override suspend fun getEntry(): CoreDeviceExchangeAccountEntry? =
        getAccountEntry()?.toDeviceExchangeAccountEntry()

    override suspend fun saveEntry(entry: CoreDeviceExchangeAccountEntry): Boolean =
        saveAccountEntry(
            ExchangeAccountEntry(
                entryId = entry.entryId.ifEmpty { UUID.randomUUID().toString() },
                endpoint = "${entry.host.lowercase(Locale.ROOT)}:${entry.port}",
                login = entry.login.lowercase(Locale.ROOT),
                pin = entry.pinnedCertificate,
                deviceId = entry.deviceId,
                deviceName = DEFAULT_DEVICE_NAME,
                pinnedPublicKey = entry.pinnedKey,
                publicEndpoint = entry.publicEndpoint,
                features = entry.features,
                accountKind = entry.accountKind ?: ACCOUNT_KIND_MEMBER,
                serverVersion = entry.serverVersion,
            ),
        )

    override suspend fun removeEntry() {
        synchronized(lock) { writeAll(readAll().drop(1)) }
    }

    override suspend fun hasAccount(): Boolean = synchronized(lock) { readAll().isNotEmpty() }

    override suspend fun getAccountEntry(): ExchangeAccountEntry? = synchronized(lock) { readAll().firstOrNull() }

    override suspend fun getAccountEntries(): List<ExchangeAccountEntry> = synchronized(lock) { readAll() }

    override suspend fun saveAccountEntry(entry: ExchangeAccountEntry): Boolean = synchronized(lock) {
        val current = readAll()
        val index = current.indexOfFirst { it.entryId == entry.entryId || it.identity == entry.identity }
        val updated = if (index >= 0) current.toMutableList().apply { set(index, entry) } else current + entry
        writeAll(updated)
    }

    override suspend fun addAccountEntry(entry: ExchangeAccountEntry): Boolean = saveAccountEntry(entry)

    override suspend fun updateState(entryId: String, state: ExchangeAccountState) {
        synchronized(lock) {
            writeAll(readAll().map { if (it.entryId == entryId) it.copy(state = state) else it })
        }
    }

    override suspend fun updateState(state: ExchangeAccountState) {
        synchronized(lock) { writeAll(readAll().map { it.copy(state = state) }) }
    }

    override suspend fun getEntryById(entryId: String): ExchangeAccountEntry? = synchronized(lock) {
        readAll().firstOrNull { it.entryId == entryId }
    }

    override suspend fun removeEntry(entryId: String) {
        synchronized(lock) { writeAll(readAll().filterNot { it.entryId == entryId }) }
    }

    private fun readAll(): List<ExchangeAccountEntry> {
        val raw = preferences.getString(KEY_ENTRIES, null) ?: return emptyList()
        return try {
            gson.fromJson<List<ExchangeAccountEntry>>(raw, listType).orEmpty()
        } catch (e: JsonParseException) {
            Timber.w(e, "Wear core exchange entry store unreadable; treating as empty")
            emptyList()
        }
    }

    private fun writeAll(entries: List<ExchangeAccountEntry>): Boolean =
        preferences.edit().putString(KEY_ENTRIES, gson.toJson(entries)).commit()

    private companion object {
        const val KEY_ENTRIES = "entries_v1"
        const val DEFAULT_DEVICE_NAME = "Wear OS"
        const val ACCOUNT_KIND_MEMBER = "member"
    }
}
