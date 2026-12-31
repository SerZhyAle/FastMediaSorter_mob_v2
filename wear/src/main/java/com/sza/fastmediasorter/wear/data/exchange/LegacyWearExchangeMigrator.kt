package com.sza.fastmediasorter.wear.data.exchange

import com.sza.core.exchange.DeviceExchangeAccountEntry
import com.sza.core.exchange.EntryStore
import com.sza.core.exchange.ExchangeAccountEntry
import com.sza.core.exchange.ExchangeAccountState
import com.sza.core.exchange.SecretStore
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import java.util.Locale
import java.util.UUID
import com.sza.core.exchange.e2e.E2eDeviceKey as CoreE2eDeviceKey
import com.sza.core.exchange.session.DeviceExchangeE2eKeyStore as CoreDeviceExchangeE2eKeyStore
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey as LegacyE2eDeviceKey

enum class WearExchangeMigrationItemStatus {
    MIGRATED,
    ALREADY_PRESENT,
    ABSENT,
    SAVE_REFUSED,
}

/**
 * Result of migrating one legacy watch exchange entry into [com.sza.core.exchange] stores.
 *
 * [outgoing] and [marksSync] are preserved explicitly because [ExchangeAccountEntry] does not store
 * those watch-local flags.
 */
data class MigratedWearAccount(
    val entry: ExchangeAccountEntry,
    val deviceEntry: DeviceExchangeAccountEntry,
    val outgoing: Boolean,
    val marksSync: Boolean,
    val tokenStatus: WearExchangeMigrationItemStatus,
    val hasE2eKey: Boolean,
    val e2eKem: String?,
) {
    override fun toString(): String =
        "MigratedWearAccount(entryId=${entry.entryId}, deviceId=${entry.deviceId}, " +
            "tokenStatus=$tokenStatus, hasE2eKey=$hasE2eKey, outgoing=$outgoing, marksSync=$marksSync)"
}

/** Snapshot returned by [LegacyWearExchangeMigrator.migrate] without secrets in [toString]. */
data class MigratedWearExchangeState(
    val accounts: List<MigratedWearAccount>,
    val circleStatesByDeviceId: Map<String, CircleMembershipState>,
    val savedAccountCount: Int,
    val failedAccountCount: Int,
) {
    val allStrictMode: Boolean
        get() = circleStatesByDeviceId.values.all { it.mode == CircleMode.STRICT && it.identity == null }

    override fun toString(): String =
        "MigratedWearExchangeState(accounts=${accounts.size}, saved=$savedAccountCount, " +
            "failed=$failedAccountCount, allStrictMode=$allStrictMode)"
}

/**
 * Exposes [WearExchangeE2eStore] through the `sza-core-exchange` key-store interface without key loss.
 * `core-exchange` ships no persistent key store to `importKey` into, so the keys stay where they are.
 */
class BridgedWearCoreE2eKeyStore(
    private val legacy: WearExchangeE2eStore,
) : CoreDeviceExchangeE2eKeyStore {

    override suspend fun keyFor(deviceId: String): CoreE2eDeviceKey? =
        legacy.keyFor(deviceId)?.toCoreDeviceKey()

    override suspend fun existing(deviceId: String): CoreE2eDeviceKey? =
        legacy.existing(deviceId)?.toCoreDeviceKey()

    override suspend fun forget(deviceId: String) = legacy.forget(deviceId)
}

/**
 * Idempotent upgrade adapter bridging [WearExchangeEntryStore] and [WearExchangeE2eStore] into
 * `com.sza.core.exchange` stores (ANDROID-CORE-ENGINE rule 13, canon invariant 6).
 *
 * Keeps every migrated watch entry in [CircleMode.STRICT] with null circle identity until explicit linking.
 */
class LegacyWearExchangeMigrator(
    private val legacyEntryStore: WearExchangeEntryStore,
    private val legacyE2eStore: WearExchangeE2eStore,
    private val targetEntryStore: EntryStore,
    private val targetSecretStore: SecretStore,
    private val deviceName: String = DEFAULT_DEVICE_NAME,
    private val entryIdGenerator: () -> String = { UUID.randomUUID().toString() },
    private val nowMs: () -> Long = System::currentTimeMillis,
) {

    val bridgedKeyStore: CoreDeviceExchangeE2eKeyStore = BridgedWearCoreE2eKeyStore(legacyE2eStore)

    /**
     * Migrates watch exchange accounts, tokens, and trusted peer keys without regenerating keys or
     * widening mode to [CircleMode.PERSONAL].
     */
    suspend fun migrate(): MigratedWearExchangeState {
        val existingByIdentity = targetEntryStore.getAccountEntries().associateBy { it.identity }
        val migratedAccounts = mutableListOf<MigratedWearAccount>()
        val circleStates = linkedMapOf<String, CircleMembershipState>()
        var savedCount = 0
        var failedCount = 0

        for (legacy in legacyEntryStore.all()) {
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
            val coreKey = legacyE2eStore.existing(legacy.deviceId)?.toCoreDeviceKey()
            val trusted = legacyE2eStore.trusted(legacy.deviceId)
            // Never call link() or bootstrap(): upgrades stay STRICT until the person links explicitly.
            circleStates[legacy.deviceId] = CircleMembershipState.restore(
                mode = CircleMode.STRICT,
                identity = null,
                trusted = trusted,
                removedDeviceIds = emptySet(),
            )

            migratedAccounts += MigratedWearAccount(
                entry = coreEntry,
                deviceEntry = coreDeviceEntry,
                outgoing = legacy.outgoing,
                marksSync = legacy.marksSync,
                tokenStatus = tokenStatus,
                hasE2eKey = coreKey != null,
                e2eKem = coreKey?.kem,
            )
        }

        return MigratedWearExchangeState(
            accounts = migratedAccounts,
            circleStatesByDeviceId = circleStates,
            savedAccountCount = savedCount,
            failedAccountCount = failedCount,
        )
    }

    private suspend fun migrateToken(
        legacy: WearExchangeEntry,
        coreDeviceEntry: DeviceExchangeAccountEntry,
    ): WearExchangeMigrationItemStatus {
        if (!targetSecretStore.token(coreDeviceEntry).isNullOrEmpty()) {
            return WearExchangeMigrationItemStatus.ALREADY_PRESENT
        }
        val legacyToken = legacyEntryStore.token(legacy.identity)?.takeUnless(String::isEmpty)
        return when {
            legacyToken == null -> WearExchangeMigrationItemStatus.ABSENT
            targetSecretStore.save(coreDeviceEntry, legacyToken) -> WearExchangeMigrationItemStatus.MIGRATED
            else -> WearExchangeMigrationItemStatus.SAVE_REFUSED
        }
    }

    private fun toCoreAccountEntry(
        legacy: WearExchangeEntry,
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
        accountKind = legacy.accountKind ?: DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
        pinnedPublicKey = legacy.pinnedKey,
        features = legacy.features,
    )

    private fun toCoreDeviceEntry(
        legacy: WearExchangeEntry,
        entryId: String,
    ): DeviceExchangeAccountEntry = DeviceExchangeAccountEntry(
        host = legacy.host,
        port = legacy.port,
        login = legacy.login,
        deviceId = legacy.deviceId,
        pinnedCertificate = legacy.pinnedCertificate,
        entryId = entryId,
        outgoing = legacy.outgoing,
        features = legacy.features,
        accountKind = legacy.accountKind,
        pinnedKey = legacy.pinnedKey,
    )

    private companion object {
        const val DEFAULT_DEVICE_NAME = "Wear OS"

        fun formatEndpoint(host: String, port: Int): String {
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
