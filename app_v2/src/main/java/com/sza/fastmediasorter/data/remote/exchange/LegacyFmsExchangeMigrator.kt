package com.sza.fastmediasorter.data.remote.exchange

import com.sza.core.exchange.EntryStore
import com.sza.core.exchange.ExchangeAccountEntry
import com.sza.core.exchange.ExchangeAccountState
import com.sza.core.exchange.SecretStore
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.fastmediasorter.data.repository.settings.DeviceExchangeAccountStore
import com.sza.fastmediasorter.data.repository.settings.ExchangeE2eTrustStore
import com.sza.fastmediasorter.data.repository.settings.ExchangeGrantRepository
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeGrant
import java.util.Locale
import java.util.UUID
import com.sza.core.exchange.DeviceExchangeAccountEntry as CoreDeviceExchangeAccountEntry
import com.sza.core.exchange.e2e.E2eDeviceKey as CoreE2eDeviceKey
import com.sza.core.exchange.session.DeviceExchangeE2eKeyStore as CoreDeviceExchangeE2eKeyStore
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey as LegacyE2eDeviceKey

/** Read-only facade over the legacy phone exchange stores so migration runs with no Keystore in JVM tests. */
interface LegacyFmsExchangeSource {
    suspend fun accounts(): List<DeviceExchangeAccountEntry>
    suspend fun token(entry: DeviceExchangeAccountEntry): String?
    suspend fun existingE2eKey(deviceId: String): LegacyE2eDeviceKey?
    suspend fun trustedPeerKeys(ownDeviceId: String): Map<String, String>
    suspend fun grantSenderKeys(ownDeviceId: String): Map<String, String>
    suspend fun strictGrants(): List<ExchangeGrant>
    suspend fun grantPassword(login: String): String?
    suspend fun broadcastGuests(sourceKey: String): List<String>
}

enum class ExchangeMigrationItemStatus {
    MIGRATED,
    ALREADY_PRESENT,
    ABSENT,
    SAVE_REFUSED,
}

/**
 * Result of migrating one legacy account entry into [com.sza.core.exchange] stores.
 *
 * [autoAttach], [outgoing], [pinCapable], and [syncNotes] are retained explicitly because
 * [ExchangeAccountEntry] does not store those phone-local flags.
 */
data class MigratedFmsAccount(
    val entry: ExchangeAccountEntry,
    val deviceEntry: CoreDeviceExchangeAccountEntry,
    val autoAttach: Boolean,
    val outgoing: Boolean,
    val pinCapable: Boolean,
    val syncNotes: Boolean,
    val tokenStatus: ExchangeMigrationItemStatus,
    val hasE2eKey: Boolean,
    val e2eKem: String?,
) {
    override fun toString(): String =
        "MigratedFmsAccount(entryId=${entry.entryId}, deviceId=${entry.deviceId}, " +
            "tokenStatus=$tokenStatus, hasE2eKey=$hasE2eKey, outgoing=$outgoing, " +
            "autoAttach=$autoAttach, pinCapable=$pinCapable, syncNotes=$syncNotes)"
}

/** Strict-mode grant record kept without widening access or leaking grant identifiers/passwords. */
data class MigratedStrictGrant(
    val grant: ExchangeGrant,
    val hasPassword: Boolean,
) {
    override fun toString(): String =
        "MigratedStrictGrant(kind=${grant.kind}, hasPassword=$hasPassword)"
}

/** Snapshot returned by [LegacyFmsExchangeMigrator.migrate] without raw credentials in [toString]. */
data class MigratedFmsExchangeState(
    val accounts: List<MigratedFmsAccount>,
    val circleStatesByDeviceId: Map<String, CircleMembershipState>,
    val grantSendersByDeviceId: Map<String, Map<String, String>>,
    val strictGrants: List<MigratedStrictGrant>,
    val broadcastGuestsBySource: Map<String, List<String>>,
    val savedAccountCount: Int,
    val failedAccountCount: Int,
) {
    val allStrictMode: Boolean
        get() = circleStatesByDeviceId.values.all { it.mode == CircleMode.STRICT && it.identity == null }

    override fun toString(): String =
        "MigratedFmsExchangeState(accounts=${accounts.size}, saved=$savedAccountCount, " +
            "failed=$failedAccountCount, strictGrants=${strictGrants.size}, " +
            "broadcastSources=${broadcastGuestsBySource.size}, allStrictMode=$allStrictMode)"
}

/**
 * Exposes an existing legacy [DeviceExchangeE2eKeyStore] through the `sza-core-exchange` interface.
 *
 * `core-exchange` ships no persistent key store to `importKey` into (only an in-memory one), so wrapping
 * the legacy store keeps every P-256 private scalar in place with zero regeneration and zero key loss.
 */
class BridgedCoreE2eKeyStore(
    private val legacy: DeviceExchangeE2eKeyStore,
) : CoreDeviceExchangeE2eKeyStore {

    override suspend fun keyFor(deviceId: String): CoreE2eDeviceKey? =
        legacy.keyFor(deviceId)?.toCoreDeviceKey()

    override suspend fun existing(deviceId: String): CoreE2eDeviceKey? =
        legacy.existing(deviceId)?.toCoreDeviceKey()

    override suspend fun forget(deviceId: String) = legacy.forget(deviceId)
}

/**
 * Idempotent upgrade adapter bridging legacy FastMediaSorter phone exchange stores into
 * `com.sza.core.exchange` stores (ANDROID-CORE-ENGINE rule 13, canon invariant 6).
 *
 * Keeps every migrated device in [CircleMode.STRICT] with a null circle identity so an upgrade
 * never widens access before the person explicitly links devices in personal mode.
 */
class LegacyFmsExchangeMigrator(
    private val source: LegacyFmsExchangeSource,
    private val targetEntryStore: EntryStore,
    private val targetSecretStore: SecretStore,
    private val deviceName: String = DEFAULT_DEVICE_NAME,
    private val entryIdGenerator: () -> String = { UUID.randomUUID().toString() },
    private val nowMs: () -> Long = System::currentTimeMillis,
) {

    /**
     * Migrates legacy accounts, tokens, TOFU trust, and strict-mode grant metadata into the target stores.
     * Existing [ExchangeAccountEntry.entryId] and [ExchangeAccountEntry.createdAt] values are reused when
     * the same identity is already present, and existing target tokens are never overwritten.
     */
    suspend fun migrate(
        broadcastSourceKeys: Collection<String> = emptyList(),
    ): MigratedFmsExchangeState {
        val existingByIdentity = targetEntryStore.getAccountEntries().associateBy { it.identity }
        val migratedAccounts = mutableListOf<MigratedFmsAccount>()
        val circleStates = linkedMapOf<String, CircleMembershipState>()
        val grantSenders = linkedMapOf<String, Map<String, String>>()
        var savedCount = 0
        var failedCount = 0

        for (legacy in source.accounts()) {
            val endpoint = formatEndpoint(legacy.host, legacy.port)
            val normalizedLogin = ExchangeAccountEntry.normalizeLogin(legacy.login)
            val identity = "${ExchangeAccountEntry.normalizeEndpoint(endpoint)}/$normalizedLogin"
            val previous = existingByIdentity[identity]
            val entryId = previous?.entryId ?: entryIdGenerator()
            val coreEntry = toCoreAccountEntry(legacy, endpoint, normalizedLogin, entryId, previous?.createdAt)
            val coreDeviceEntry = toCoreDeviceEntry(legacy, entryId)

            if (targetEntryStore.saveAccountEntry(coreEntry)) {
                savedCount++
            } else {
                failedCount++
            }

            val tokenStatus = migrateToken(legacy, coreDeviceEntry)
            val existingKey = source.existingE2eKey(legacy.deviceId)
            val coreKey = existingKey?.toCoreDeviceKey()
            val trusted = source.trustedPeerKeys(legacy.deviceId)
            // Never call link() or bootstrap(): upgrades always remain STRICT until explicit user action.
            circleStates[legacy.deviceId] = CircleMembershipState.restore(
                mode = CircleMode.STRICT,
                identity = null,
                trusted = trusted,
                removedDeviceIds = emptySet(),
            )
            grantSenders[legacy.deviceId] = source.grantSenderKeys(legacy.deviceId)

            migratedAccounts += MigratedFmsAccount(
                entry = coreEntry,
                deviceEntry = coreDeviceEntry,
                autoAttach = legacy.autoAttach,
                outgoing = legacy.outgoing,
                pinCapable = legacy.pinCapable,
                syncNotes = legacy.syncNotes,
                tokenStatus = tokenStatus,
                hasE2eKey = coreKey != null,
                e2eKem = coreKey?.kem,
            )
        }

        val strictGrants = source.strictGrants().map { grant ->
            MigratedStrictGrant(
                grant = grant,
                hasPassword = !source.grantPassword(grant.login).isNullOrEmpty(),
            )
        }
        val broadcastGuests = broadcastSourceKeys.distinct().associateWith { key ->
            source.broadcastGuests(key)
        }

        return MigratedFmsExchangeState(
            accounts = migratedAccounts,
            circleStatesByDeviceId = circleStates,
            grantSendersByDeviceId = grantSenders,
            strictGrants = strictGrants,
            broadcastGuestsBySource = broadcastGuests,
            savedAccountCount = savedCount,
            failedAccountCount = failedCount,
        )
    }

    /** Reads a strict-mode grant password on demand without placing it in the snapshot DTO. */
    suspend fun strictGrantPassword(login: String): String? =
        source.grantPassword(login)?.takeUnless(String::isEmpty)

    private suspend fun migrateToken(
        legacy: DeviceExchangeAccountEntry,
        coreDeviceEntry: CoreDeviceExchangeAccountEntry,
    ): ExchangeMigrationItemStatus {
        val existingToken = targetSecretStore.token(coreDeviceEntry)
        val legacyToken = if (existingToken.isNullOrEmpty()) source.token(legacy)?.takeUnless(String::isEmpty) else null
        return when {
            !existingToken.isNullOrEmpty() -> ExchangeMigrationItemStatus.ALREADY_PRESENT
            legacyToken == null -> ExchangeMigrationItemStatus.ABSENT
            targetSecretStore.save(coreDeviceEntry, legacyToken) -> ExchangeMigrationItemStatus.MIGRATED
            else -> ExchangeMigrationItemStatus.SAVE_REFUSED
        }
    }

    private fun toCoreAccountEntry(
        legacy: DeviceExchangeAccountEntry,
        endpoint: String,
        normalizedLogin: String,
        entryId: String,
        existingCreatedAt: Long?,
    ): ExchangeAccountEntry = ExchangeAccountEntry(
        entryId = entryId,
        endpoint = endpoint,
        login = normalizedLogin,
        pin = legacy.pinnedCertificate,
        deviceId = legacy.deviceId,
        deviceName = legacy.deviceName ?: deviceName,
        state = ExchangeAccountState.Connected,
        createdAt = existingCreatedAt ?: nowMs(),
        accountKind = legacy.accountKind ?: CoreDeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
        pinnedPublicKey = legacy.pinnedKey,
        publicEndpoint = legacy.publicEndpoint,
        features = legacy.features,
        serverVersion = legacy.serverVersion,
    )

    private fun toCoreDeviceEntry(
        legacy: DeviceExchangeAccountEntry,
        entryId: String,
    ): CoreDeviceExchangeAccountEntry = CoreDeviceExchangeAccountEntry(
        host = legacy.host,
        port = legacy.port,
        login = legacy.login,
        deviceId = legacy.deviceId,
        pinnedCertificate = legacy.pinnedCertificate,
        entryId = entryId,
        autoAttach = legacy.autoAttach,
        publicEndpoint = legacy.publicEndpoint,
        outgoing = legacy.outgoing,
        pinCapable = legacy.pinCapable,
        features = legacy.features,
        accountKind = legacy.accountKind,
        pinnedKey = legacy.pinnedKey,
        syncNotes = legacy.syncNotes,
        serverVersion = legacy.serverVersion,
    )

    companion object {
        private const val DEFAULT_DEVICE_NAME = "Android"

        /** Bundles the legacy FastMediaSorter phone stores migrated by [fromLegacyStores]. */
        data class LegacyExchangeStores(
            val accountStore: DeviceExchangeAccountStore,
            val tokenStore: DeviceExchangeTokenStore,
            val e2eKeyStore: DeviceExchangeE2eKeyStore,
            val trustStore: ExchangeE2eTrustStore,
            val grantRepository: ExchangeGrantRepository,
        )

        /** Creates a migrator backed by the live FastMediaSorter phone exchange stores. */
        fun fromLegacyStores(
            legacy: LegacyExchangeStores,
            targetEntryStore: EntryStore,
            targetSecretStore: SecretStore,
            deviceName: String = DEFAULT_DEVICE_NAME,
            entryIdGenerator: () -> String = { UUID.randomUUID().toString() },
            nowMs: () -> Long = System::currentTimeMillis,
        ): LegacyFmsExchangeMigrator = LegacyFmsExchangeMigrator(
            source = object : LegacyFmsExchangeSource {
                override suspend fun accounts(): List<DeviceExchangeAccountEntry> = legacy.accountStore.snapshot()
                override suspend fun token(entry: DeviceExchangeAccountEntry): String? = legacy.tokenStore.token(entry)
                override suspend fun existingE2eKey(deviceId: String): LegacyE2eDeviceKey? =
                    legacy.e2eKeyStore.existing(deviceId)
                override suspend fun trustedPeerKeys(ownDeviceId: String): Map<String, String> =
                    legacy.trustStore.trusted(ownDeviceId)
                override suspend fun grantSenderKeys(ownDeviceId: String): Map<String, String> =
                    legacy.trustStore.grantSenders(ownDeviceId)
                override suspend fun strictGrants(): List<ExchangeGrant> = legacy.grantRepository.snapshot()
                override suspend fun grantPassword(login: String): String? = legacy.grantRepository.password(login)
                override suspend fun broadcastGuests(sourceKey: String): List<String> =
                    legacy.grantRepository.broadcastGuests(sourceKey)
            },
            targetEntryStore = targetEntryStore,
            targetSecretStore = targetSecretStore,
            deviceName = deviceName,
            entryIdGenerator = entryIdGenerator,
            nowMs = nowMs,
        )

        private fun formatEndpoint(host: String, port: Int): String {
            val lower = host.trim().lowercase(Locale.ROOT)
            return if (':' in lower && !lower.startsWith("[")) "[$lower]:$port" else "$lower:$port"
        }
    }
}

internal fun LegacyE2eDeviceKey.toCoreDeviceKey(): CoreE2eDeviceKey {
    val scalar = exportPrivateForSecretStore()
    return try {
        CoreE2eDeviceKey.fromPrivate(scalar)
    } finally {
        scalar.fill(0)
    }
}
