package com.sza.fastmediasorter.data.migration

import android.content.Context
import android.content.SharedPreferences
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.data.local.db.ResourceDao
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeNotEnrolledException
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeRefusedException
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeTokenStore
import com.sza.fastmediasorter.data.repository.DeviceExchangeAccountRepository
import com.sza.fastmediasorter.data.repository.settings.DeviceExchangeAccountStore
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeDirectorySource
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.IOException
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One-shot startup cleanup for pre-FMSAND-6125 installs that accumulated revoked or tokenless exchange accounts
 * alongside live accounts on the same server, or kept removed-account resources marked available.
 *
 * Unreachable or timed-out servers are never removed or marked revoked, and leave the sentinel unset so the
 * cleanup retries on the next launch.
 */
@Singleton
@Suppress("LongParameterList")
class ExchangeRevokedAccountCleanup internal constructor(
    private val sentinelPrefs: SharedPreferences,
    private val accountStore: DeviceExchangeAccountStore,
    private val tokenStore: DeviceExchangeTokenStore,
    private val accountRepository: DeviceExchangeAccountRepository,
    private val resourceDao: ResourceDao,
    private val ioDispatcher: CoroutineDispatcher,
    private val probeTimeoutMs: Long = PROBE_TIMEOUT_MS,
) {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        accountStore: DeviceExchangeAccountStore,
        tokenStore: DeviceExchangeTokenStore,
        accountRepository: DeviceExchangeAccountRepository,
        resourceDao: ResourceDao,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        sentinelPrefs = context.getSharedPreferences(SENTINEL_PREFS, Context.MODE_PRIVATE),
        accountStore = accountStore,
        tokenStore = tokenStore,
        accountRepository = accountRepository,
        resourceDao = resourceDao,
        ioDispatcher = ioDispatcher,
        probeTimeoutMs = PROBE_TIMEOUT_MS,
    )

    /** Idempotent startup pass. Returns true when cleanup completed without unreachable servers. */
    suspend fun runIfNeeded(): Boolean {
        if (sentinelPrefs.getBoolean(KEY_DONE, false)) return true
        return withContext(ioDispatcher) {
            try {
                val allReachable = runCleanupPass()
                if (allReachable) {
                    sentinelPrefs.edit().putBoolean(KEY_DONE, true).commit()
                }
                allReachable
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                Timber.w(e, "Exchange revoked account cleanup IO failure; will retry on next launch")
                false
            } catch (e: IllegalStateException) {
                Timber.w(e, "Exchange revoked account cleanup state failure; will retry on next launch")
                false
            }
        }
    }

    internal suspend fun runCleanupPass(): Boolean {
        val entries = accountStore.snapshot()
        val liveDirectories = mutableMapOf<String, DeviceExchangeDirectory>()
        var anyUnreachable = false

        for (entry in entries) {
            when {
                entry.revoked -> resourceDao.markExchangeAccountUnavailable(entry.identity)
                tokenStore.token(entry) == null -> accountRepository.markEntryRevoked(entry)
                else -> {
                    val outcome = probeEntry(entry)
                    if (outcome.directory != null) {
                        liveDirectories[entry.identity] = outcome.directory
                    }
                    if (outcome.unreachable) {
                        anyUnreachable = true
                    }
                }
            }
        }

        val afterProbe = accountStore.snapshot()
        mergeSameServerRevoked(afterProbe, liveDirectories)
        sweepOrphanedResources()
        Timber.i("Exchange revoked account cleanup finished: anyUnreachable=%s", anyUnreachable)
        return !anyUnreachable
    }

    private suspend fun probeEntry(entry: DeviceExchangeAccountEntry): ProbeOutcome = try {
        val directory = withTimeoutOrNull(probeTimeoutMs) {
            accountRepository.directory(entry)
        }
        if (directory != null) {
            ProbeOutcome(directory = directory, unreachable = false)
        } else {
            ProbeOutcome(directory = null, unreachable = true)
        }
    } catch (e: DeviceExchangeRefusedException) {
        if (e.reason == DeviceExchangeEnvelope.REASON_DEVICE_REVOKED) {
            accountRepository.markEntryRevoked(entry)
        }
        ProbeOutcome(directory = null, unreachable = false)
    } catch (_: DeviceExchangeNotEnrolledException) {
        accountRepository.markEntryRevoked(entry)
        ProbeOutcome(directory = null, unreachable = false)
    } catch (e: IOException) {
        Timber.i(e, "Exchange revoked account cleanup: server unreachable, leaving entry untouched")
        ProbeOutcome(directory = null, unreachable = true)
    }

    private suspend fun mergeSameServerRevoked(
        entries: List<DeviceExchangeAccountEntry>,
        liveDirectories: Map<String, DeviceExchangeDirectory>,
    ) {
        entries.groupBy { it.host.lowercase(Locale.ROOT) to it.port }.values.forEach { group ->
            val (revoked, live) = group.partition { it.revoked }
            if (revoked.isEmpty() || live.isEmpty()) return@forEach
            val targetLive = live.firstOrNull { it.outgoing } ?: live.first()
            accountRepository.replaceRevokedWithLive(
                revokedEntries = revoked,
                liveEntry = targetLive,
                preFetchedDirectory = liveDirectories[targetLive.identity],
            )
        }
    }

    private suspend fun sweepOrphanedResources() {
        val liveIdentities = accountStore.snapshot()
            .filter(DeviceExchangeAccountEntry::isLive)
            .mapTo(HashSet(), DeviceExchangeAccountEntry::identity)
        val orphanAccounts = resourceDao.getAllResourcesSync()
            .mapNotNull { it.exchangeAccount }
            .filter { account -> account != ExchangeDirectorySource.DRIVE_SOURCE && account !in liveIdentities }
            .distinct()
        orphanAccounts.forEach { account ->
            resourceDao.markExchangeAccountUnavailable(account)
        }
    }

    private class ProbeOutcome(
        val directory: DeviceExchangeDirectory?,
        val unreachable: Boolean,
    )

    companion object {
        internal const val SENTINEL_PREFS = "fms_exchange_revoked_cleanup_v1"
        internal const val KEY_DONE = "cleaned_v1"
        private const val PROBE_TIMEOUT_MS = 5_000L
    }
}
