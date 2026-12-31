package com.sza.fastmediasorter.ui.exchange

import androidx.annotation.StringRes
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeDiagnosis
import com.sza.fastmediasorter.domain.model.ExchangeLocalFailure
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.model.ExchangeSealState
import com.sza.fastmediasorter.domain.model.ExchangeServerCall
import com.sza.fastmediasorter.domain.model.ExchangeStreamHealth
import com.sza.fastmediasorter.domain.model.MyDevicesDirectorySnapshot
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.WatchExchangeHandoverOutcome
import com.sza.fastmediasorter.domain.usecase.exchange.DiagnoseExchangeFailureUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.ManageExchangeAccountsUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.ObserveExchangeServerStatusUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.ObserveExchangeServerStatusUseCase.ExchangeLiveStatusSnapshot
import com.sza.fastmediasorter.domain.usecase.exchange.toMyDevicesSnapshot
import com.sza.fastmediasorter.ui.exchange.helpers.ExchangeMessageText
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import timber.log.Timber

/**
 * Pure status, failure, and watch-message mapping helpers extracted from [MyDevicesViewModel]
 * so the ViewModel stays below detekt's `LargeClass` and `TooManyFunctions` ceilings.
 */
internal fun formatUnsupportedMajor(major: Int): ExchangeIntakeOutcome {
    Timber.i("DEVICE-EXCHANGE: connection string major %d refused as format-unsupported", major)
    return ExchangeIntakeOutcome.Refused(ExchangeMessageText.what(ExchangeMessage.FORMAT_UNSUPPORTED))
}

internal suspend fun loadDevicesState(
    entry: DeviceExchangeAccountEntry,
    devices: List<SftpRendezvousDevice>,
    accounts: ManageExchangeAccountsUseCase,
    statuses: MutableStateFlow<Map<String, ExchangeServerStatus>>,
    offlineFailures: MutableMap<String, ExchangeLocalFailure>,
): ExchangeDevicesState.Loaded {
    offlineFailures.remove(entry.identity)
    statuses.update { it + (entry.identity to ExchangeServerStatus.Online(devices.size)) }
    val states = accounts.sealStates(entry, devices)
    val notices = devices.mapNotNull { device ->
        val own = device.deviceId == entry.deviceId
        ExchangeSealState.noticeOf(states[device.deviceId], own, entry)?.let { device.deviceId to it }
    }.toMap()
    return ExchangeDevicesState.Loaded(entry, devices, notices)
}

internal fun mapExchangeCallFailure(
    call: ExchangeServerCall<*>,
    entry: DeviceExchangeAccountEntry,
    diagnose: DiagnoseExchangeFailureUseCase,
    statuses: MutableStateFlow<Map<String, ExchangeServerStatus>>,
    offlineFailures: MutableMap<String, ExchangeLocalFailure>,
): ExchangeDiagnosis {
    if (call is ExchangeServerCall.Unreachable && call.failure.message != ExchangeMessage.CERTIFICATE_CHANGED) {
        offlineFailures[entry.identity] = call.failure
    } else {
        offlineFailures.remove(entry.identity)
    }
    ExchangeServerStatus.fromFailure(call)?.let { failed ->
        statuses.update { it + (entry.identity to failed) }
    }
    return when (call) {
        is ExchangeServerCall.Refused -> diagnose(ExchangeMessage.ofWire(call.reason), entry.host)
        is ExchangeServerCall.Unreachable -> diagnose.fromLocal(call.failure, entry.host)
        is ExchangeServerCall.Done -> diagnose(ExchangeMessage.REFUSED, entry.host)
    }
}

internal fun mapWatchHandoverMessage(outcome: WatchExchangeHandoverOutcome): MyDevicesMessage = when (outcome) {
    WatchExchangeHandoverOutcome.Enrolled ->
        watchDialogMessage(R.string.exchange_devices_watch_enrolled)
    is WatchExchangeHandoverOutcome.WatchRefused ->
        watchDialogMessage(R.string.exchange_devices_watch_refused, listOf(reasonText(outcome.reason)))
    WatchExchangeHandoverOutcome.WatchDidNotAnswer ->
        watchDialogMessage(R.string.exchange_devices_watch_no_answer)
    is WatchExchangeHandoverOutcome.CodeRefused ->
        watchDialogMessage(R.string.exchange_devices_watch_code_refused, listOf(reasonText(outcome.reason)))
    WatchExchangeHandoverOutcome.ServerUnreachable ->
        watchDialogMessage(ExchangeMessageText.what(ExchangeMessage.UNREACHABLE_SERVER))
    WatchExchangeHandoverOutcome.NoConnectedWatch -> watchDialogMessage(
        R.string.exchange_devices_watch_none_guidance,
        listOf(MyDevicesMessage(R.string.exchange_devices_watch_none)),
    )
    WatchExchangeHandoverOutcome.CompanionOff -> watchDialogMessage(
        R.string.exchange_devices_watch_companion_off,
        action = MyDevicesMessageAction.OPEN_WEAR_SETTINGS,
    )
}

internal fun watchDialogMessage(
    @StringRes text: Int,
    args: List<Any> = emptyList(),
    action: MyDevicesMessageAction? = null,
) = MyDevicesMessage(
    text = text,
    args = args,
    staysOnScreen = true,
    action = action,
    title = R.string.exchange_devices_menu_connect_watch,
)

internal fun reasonText(reason: String) =
    MyDevicesMessage(ExchangeMessageText.what(ExchangeMessageText.ofHandoverReason(reason)))

internal fun seedOrRefreshStatus(
    entry: DeviceExchangeAccountEntry,
    observeServerStatus: ObserveExchangeServerStatusUseCase,
    statuses: MutableStateFlow<Map<String, ExchangeServerStatus>>,
    directoriesByIdentity: MutableStateFlow<Map<String, MyDevicesDirectorySnapshot>>,
    offlineFailures: MutableMap<String, ExchangeLocalFailure>,
    refresh: (DeviceExchangeAccountEntry) -> Unit,
) {
    if (entry.revoked) {
        offlineFailures.remove(entry.identity)
        statuses.update { it + (entry.identity to ExchangeServerStatus.Failed(ExchangeMessage.DEVICE_REVOKED)) }
        return
    }
    val liveDir = observeServerStatus.currentLiveDirectory(entry.identity)
    if (liveDir != null) {
        offlineFailures.remove(entry.identity)
        directoriesByIdentity.update { it + (entry.identity to liveDir.toMyDevicesSnapshot()) }
        statuses.update { it + (entry.identity to ExchangeServerStatus.Online(liveDir.devices.size)) }
        return
    }
    when (val health = observeServerStatus.currentStreamHealth(entry.identity)) {
        is ExchangeStreamHealth.Unreachable -> {
            health.failure?.let { offlineFailures[entry.identity] = it }
            statuses.update { it + (entry.identity to ExchangeServerStatus.Offline) }
        }
        ExchangeStreamHealth.CertificateChanged -> {
            val failed = ExchangeServerStatus.Failed(ExchangeMessage.CERTIFICATE_CHANGED)
            statuses.update { it + (entry.identity to failed) }
        }
        is ExchangeStreamHealth.Refused -> {
            val failed = ExchangeServerStatus.Failed(ExchangeMessage.ofWire(health.reason))
            statuses.update { it + (entry.identity to failed) }
        }
        ExchangeStreamHealth.SessionReplaced -> {
            val failed = ExchangeServerStatus.Failed(ExchangeMessage.SESSION_REPLACED)
            statuses.update { it + (entry.identity to failed) }
        }
        ExchangeStreamHealth.Connected, null -> refresh(entry)
    }
}

@Suppress("LongParameterList")
internal suspend fun applyLiveSnapshotToStatuses(
    snapshot: ExchangeLiveStatusSnapshot,
    statuses: MutableStateFlow<Map<String, ExchangeServerStatus>>,
    directoriesByIdentity: MutableStateFlow<Map<String, MyDevicesDirectorySnapshot>>,
    offlineFailures: MutableMap<String, ExchangeLocalFailure>,
    refreshJobs: MutableMap<String, Job>,
    entriesProvider: suspend () -> List<DeviceExchangeAccountEntry>,
    refresh: (DeviceExchangeAccountEntry) -> Unit,
) {
    val td = snapshot.tunnelDirectory
    if (td?.directory != null) {
        refreshJobs.remove(td.identity)?.cancel()
        offlineFailures.remove(td.identity)
        directoriesByIdentity.update { it + (td.identity to td.directory.toMyDevicesSnapshot()) }
        statuses.update { it + (td.identity to ExchangeServerStatus.Online(td.directory.devices.size)) }
    }
    snapshot.receiverDirectories.forEach { (identity, dir) ->
        refreshJobs.remove(identity)?.cancel()
        offlineFailures.remove(identity)
        directoriesByIdentity.update { it + (identity to dir.toMyDevicesSnapshot()) }
        statuses.update { it + (identity to ExchangeServerStatus.Online(dir.devices.size)) }
    }
    val trackers = StatusTrackers(
        statuses = statuses,
        directoriesByIdentity = directoriesByIdentity,
        offlineFailures = offlineFailures,
        refreshJobs = refreshJobs,
        entriesProvider = entriesProvider,
        refresh = refresh,
    )
    snapshot.streamHealth.forEach { (identity, health) ->
        applyHealthEntry(identity, health, td?.takeIf { it.directory != null }?.identity, trackers)
    }
}

private class StatusTrackers(
    private val statuses: MutableStateFlow<Map<String, ExchangeServerStatus>>,
    private val directoriesByIdentity: MutableStateFlow<Map<String, MyDevicesDirectorySnapshot>>,
    val offlineFailures: MutableMap<String, ExchangeLocalFailure>,
    val refreshJobs: MutableMap<String, Job>,
    val entriesProvider: suspend () -> List<DeviceExchangeAccountEntry>,
    val refresh: (DeviceExchangeAccountEntry) -> Unit,
) {
    fun setStatus(identity: String, status: ExchangeServerStatus) {
        statuses.update { it + (identity to status) }
    }

    fun isOnline(identity: String): Boolean = statuses.value[identity] is ExchangeServerStatus.Online

    fun hasDirectory(identity: String): Boolean = identity in directoriesByIdentity.value
}

private suspend fun applyHealthEntry(
    identity: String,
    health: ExchangeStreamHealth,
    tunnelIdentity: String?,
    t: StatusTrackers,
) {
    when (health) {
        is ExchangeStreamHealth.Unreachable -> {
            t.refreshJobs.remove(identity)?.cancel()
            health.failure?.let { t.offlineFailures[identity] = it }
            t.setStatus(identity, ExchangeServerStatus.Offline)
        }
        ExchangeStreamHealth.CertificateChanged -> {
            t.refreshJobs.remove(identity)?.cancel()
            t.offlineFailures.remove(identity)
            t.setStatus(identity, ExchangeServerStatus.Failed(ExchangeMessage.CERTIFICATE_CHANGED))
        }
        is ExchangeStreamHealth.Refused -> {
            t.refreshJobs.remove(identity)?.cancel()
            t.offlineFailures.remove(identity)
            t.setStatus(identity, ExchangeServerStatus.Failed(ExchangeMessage.ofWire(health.reason)))
        }
        ExchangeStreamHealth.SessionReplaced -> {
            t.refreshJobs.remove(identity)?.cancel()
            t.offlineFailures.remove(identity)
            t.setStatus(identity, ExchangeServerStatus.Failed(ExchangeMessage.SESSION_REPLACED))
        }
        ExchangeStreamHealth.Connected -> {
            t.offlineFailures.remove(identity)
            val handledByTunnel = tunnelIdentity == identity
            val needsRefresh = !t.isOnline(identity) || !t.hasDirectory(identity)
            if (!handledByTunnel && needsRefresh && t.refreshJobs[identity]?.isActive != true) {
                t.entriesProvider().firstOrNull { it.identity == identity }?.let(t.refresh)
            }
        }
    }
}

internal fun refreshUnmanagedEntries(
    managed: Map<String, ExchangeStreamHealth>,
    entries: List<DeviceExchangeAccountEntry>,
    refreshJobs: MutableMap<String, Job>,
    refresh: (DeviceExchangeAccountEntry) -> Unit,
) {
    entries.forEach { entry ->
        if (entry.isLive && entry.identity !in managed && refreshJobs[entry.identity]?.isActive != true) {
            refresh(entry)
        }
    }
}

internal fun buildExchangeServerCards(
    entries: List<DeviceExchangeAccountEntry>,
    known: Map<String, ExchangeServerStatus>,
    now: Long,
): List<ExchangeServerCard> {
    val rawCards = entries.map { entry ->
        val status = if (entry.revoked) {
            ExchangeServerStatus.Failed(ExchangeMessage.DEVICE_REVOKED)
        } else {
            known[entry.identity] ?: ExchangeServerStatus.Checking
        }
        ExchangeServerCard(entry, status)
    }
    val hasAnyOnline = rawCards.any { it.status is ExchangeServerStatus.Online }
    return rawCards
        .map { card ->
            card.copy(
                isStale = !card.isRevoked && card.entry.isStaleServerAt(
                    nowMs = now,
                    isOffline = card.isOffline,
                    hasAnotherOnlineServer = hasAnyOnline,
                ),
            )
        }
        .sortedWith(
            compareBy<ExchangeServerCard> { it.isStale }
                .thenBy { card ->
                    when (card.status) {
                        is ExchangeServerStatus.Online -> SERVER_SORT_ONLINE
                        ExchangeServerStatus.Checking -> SERVER_SORT_CHECKING
                        ExchangeServerStatus.Offline -> SERVER_SORT_OFFLINE
                        is ExchangeServerStatus.Failed -> SERVER_SORT_FAILED
                    }
                },
        )
}

internal fun revokedIdentitiesOf(
    entries: List<DeviceExchangeAccountEntry>,
    statusMap: Map<String, ExchangeServerStatus>,
): Set<String> = buildSet {
    statusMap.forEach { (identity, status) ->
        if (status is ExchangeServerStatus.Failed && status.message == ExchangeMessage.DEVICE_REVOKED) {
            add(identity)
        }
    }
    entries.filter { it.revoked }.forEach { add(it.identity) }
}

private const val SERVER_SORT_ONLINE = 0
private const val SERVER_SORT_CHECKING = 1
private const val SERVER_SORT_OFFLINE = 2
private const val SERVER_SORT_FAILED = 3
