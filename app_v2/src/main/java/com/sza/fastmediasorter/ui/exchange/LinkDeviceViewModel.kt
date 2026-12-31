package com.sza.fastmediasorter.ui.exchange

import android.content.ContentResolver
import android.net.Uri
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.core.exchange.circle.CircleLink
import com.sza.core.exchange.circle.CircleLinkCodec
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.exchange.CircleLinkCoordinator
import com.sza.fastmediasorter.domain.exchange.CircleLinkEnrollRefusal
import com.sza.fastmediasorter.domain.exchange.CircleLinkEvent
import com.sza.fastmediasorter.domain.exchange.CircleLinkParseResult
import com.sza.fastmediasorter.domain.exchange.CircleLocalHandoverUseCase
import com.sza.fastmediasorter.domain.exchange.CircleLocalJoinResult
import com.sza.fastmediasorter.domain.exchange.PendingSasApproval
import com.sza.fastmediasorter.domain.exchange.SasJoinerProgress
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverContract
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverRequest
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverResponse
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangeEnrollResult
import com.sza.fastmediasorter.domain.model.ExchangeEndpoint
import com.sza.fastmediasorter.domain.model.ExchangeServerCall
import com.sza.fastmediasorter.domain.model.ExchangeStreamHealth
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.usecase.exchange.ManageExchangeAccountsUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.ManagePersonalDevicesUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.ObserveExchangeServerStatusUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.Locale
import javax.inject.Inject

/** Selectable working exchange server option shown when two or more circle-capable servers answer. */
data class LinkServerOption(
    val identity: String,
    val label: String,
)

/** UI state for `LinkDeviceActivity` (`link-screen`, `WINDOW.md` 0.29 section 4a). */
data class LinkDeviceUiState(
    val hasCircleAccount: Boolean = false,
    val hasUnlinkedCircleAccount: Boolean = false,
    val canEnrollViaLocalHandover: Boolean = false,
    val isBehindCircle: Boolean = false,
    val joinOnlyMode: Boolean = false,
    val localHandoverPackage: String? = null,
    val localHandoverAppLabel: String? = null,
    val serverNeedsUpdate: Boolean = false,
    val serverUpdateNames: List<String> = emptyList(),
    val selectedServerLabel: String? = null,
    val availableWorkingServers: List<LinkServerOption> = emptyList(),
    val needsServerSelection: Boolean = false,
    val unreachableServerNames: List<String> = emptyList(),
    val inviteEncoded: String? = null,
    val inviteExpiresAtUnix: Long? = null,
    val pendingLink: CircleLink? = null,
    val sasPeers: List<SftpRendezvousDevice> = emptyList(),
    val sasJoinerProgress: SasJoinerProgress = SasJoinerProgress.Idle,
    val pendingSasApproval: PendingSasApproval? = null,
    val isBusy: Boolean = false,
    val linkedDone: Boolean = false,
    val linkedPeerNames: List<String> = emptyList(),
    val addMoreExpanded: Boolean = false,
    @StringRes val statusMessageRes: Int? = null,
    @StringRes val errorMessageRes: Int? = null,
)

private sealed interface ServerProbe {
    val entry: DeviceExchangeAccountEntry

    data class Working(
        override val entry: DeviceExchangeAccountEntry,
        val devices: List<SftpRendezvousDevice>,
    ) : ServerProbe

    data class NotWorking(
        override val entry: DeviceExchangeAccountEntry,
    ) : ServerProbe
}

/**
 * ViewModel for `LinkDeviceActivity` (`link-screen`): creates single-use `FMSLINK1:` QR / `.fmslink`
 * invites, opens scanned/file links with P8 opt-in confirmation, drives 6-digit SAS commit-reveal
 * linking (joiner & approver roles), and handles same-phone family app handover.
 */
@HiltViewModel
class LinkDeviceViewModel internal constructor(
    private val accounts: ManageExchangeAccountsUseCase,
    private val coordinator: CircleLinkCoordinator,
    private val localHandover: CircleLocalHandoverUseCase,
    private val observeServerStatus: ObserveExchangeServerStatusUseCase,
    private val ioDispatcher: CoroutineDispatcher,
    private val probeTimeoutMs: Long,
) : ViewModel() {

    @Inject
    constructor(
        accounts: ManageExchangeAccountsUseCase,
        coordinator: CircleLinkCoordinator,
        localHandover: CircleLocalHandoverUseCase,
        observeServerStatus: ObserveExchangeServerStatusUseCase,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        accounts = accounts,
        coordinator = coordinator,
        localHandover = localHandover,
        observeServerStatus = observeServerStatus,
        ioDispatcher = ioDispatcher,
        probeTimeoutMs = SERVER_PROBE_TIMEOUT_MS,
    )

    private val mutableUiState = MutableStateFlow(LinkDeviceUiState())
    val uiState: StateFlow<LinkDeviceUiState> = mutableUiState.asStateFlow()

    private var primaryEntry: DeviceExchangeAccountEntry? = null
    private var joinerEntry: DeviceExchangeAccountEntry? = null
    private var pendingAccountlessDeviceId: String? = null
    private var linkedEntryIdentity: String? = null
    private var userSelectedIdentity: String? = null
    private var invitedServerIdentity: String? = null
    private var workingCircleEntries: List<DeviceExchangeAccountEntry> = emptyList()
    private var cachedDirectoriesByIdentity: Map<String, List<SftpRendezvousDevice>> = emptyMap()
    private var behindByIdentity: Map<String, Boolean> = emptyMap()
    private var serverResolutionJob: Job? = null
    private var incomingLinkOpened = false
    private var handledIncomingUri: String? = null
    private var joiningPendingLink = false

    init {
        viewModelScope.launch {
            accounts.entries.collect { entries ->
                if (joiningPendingLink) return@collect
                serverResolutionJob?.cancel()
                serverResolutionJob = launch { resolveServers(entries) }
            }
        }
        viewModelScope.launch {
            coordinator.pendingSasApproval.collect { approval ->
                mutableUiState.update { it.copy(pendingSasApproval = approval) }
            }
        }
        viewModelScope.launch {
            coordinator.sasJoinerProgress.collect { progress ->
                mutableUiState.update { state -> reduceSasJoinerProgress(state, progress) }
                if (progress is SasJoinerProgress.Completed) {
                    launch { loadLinkedPeerNames(primaryEntry) }
                }
            }
        }
        viewModelScope.launch {
            coordinator.events.collect { event ->
                if (event is CircleLinkEvent.PeerJoined || event is CircleLinkEvent.SelfJoined) {
                    val eventIdentity = when (event) {
                        is CircleLinkEvent.PeerJoined -> event.entryIdentity
                        is CircleLinkEvent.SelfJoined -> event.entryIdentity
                    }
                    val extraPeer = (event as? CircleLinkEvent.PeerJoined)?.deviceName
                    val eventEntry = workingCircleEntries.firstOrNull { it.identity == eventIdentity } ?: primaryEntry
                    linkedEntryIdentity = eventIdentity
                    onLinkCompleted(eventEntry)
                    launch { loadLinkedPeerNames(eventEntry, extraPeer) }
                }
            }
        }
    }

    private suspend fun resolveServers(entries: List<DeviceExchangeAccountEntry>) {
        val memberEntries = entries.filter { it.mayProduce }
        val results = coroutineScope {
            memberEntries.map { entry ->
                async { probeSingleMemberEntry(entry, observeServerStatus, accounts, ioDispatcher, probeTimeoutMs) }
            }.awaitAll()
        }
        val workingResults = results.filterIsInstance<ServerProbe.Working>()
        cachedDirectoriesByIdentity = workingResults.associate { it.entry.identity to it.devices }
        val workingCircle = workingResults.map { it.entry }.filter { it.takesPartInCircle }
        workingCircleEntries = workingCircle
        val workingUpdateNames = workingResults
            .map { it.entry }
            .filter { it.circleServerNeedsUpdate }
            .map { it.serverLabel() }
        val unreachableCircleNames = if (workingCircle.isEmpty()) {
            memberEntries.filter { it.takesPartInCircle }.map { it.serverLabel() }
        } else {
            emptyList()
        }
        val selected = selectWorkingCircleEntry(workingCircle, userSelectedIdentity)
        primaryEntry = selected
        behindByIdentity = workingCircle.associate { entry ->
            val cached = cachedDirectoriesByIdentity[entry.identity].orEmpty()
            entry.identity to coordinator.isEntryBehind(entry, cached)
        }
        val selectedBehind = selected?.let { behindByIdentity[it.identity] == true } == true
        val unlinked = withContext(ioDispatcher) { localHandover.findJoinerCandidateEntry() }
        joinerEntry = unlinked
        val canEnrollLocal = memberEntries.isEmpty() && !localHandover.isEnrollHandoverOnCooldown()
        val selectionChanged = selected?.identity != invitedServerIdentity
        if (selected == null || selectionChanged) {
            invitedServerIdentity = null
        }
        val sasPeers = selected?.let { filterSasPeers(it) }.orEmpty()
        val refreshedPeerNames = computeRefreshedPeerNames(
            linkedDone = mutableUiState.value.linkedDone,
            workingCircle = workingCircle,
            linkedIdentity = linkedEntryIdentity,
            fallback = selected,
            directories = cachedDirectoriesByIdentity,
        )
        mutableUiState.update { state ->
            applyResolvedState(
                state = state,
                workingCircle = workingCircle,
                selected = selected,
                selectedBehind = selectedBehind,
                hasUnlinked = unlinked != null,
                canEnrollLocal = canEnrollLocal,
                workingUpdateNames = workingUpdateNames,
                unreachableCircleNames = unreachableCircleNames,
                sasPeers = sasPeers,
                refreshedPeerNames = refreshedPeerNames,
                clearInvite = selected == null || selectionChanged || selectedBehind || state.joinOnlyMode,
            )
        }
        if (shouldAutoGenerateInvite(incomingLinkOpened, mutableUiState.value, selected)) {
            generateInvite()
        }
    }

    fun setJoinOnlyMode(joinOnly: Boolean) {
        mutableUiState.update { state -> reduceJoinOnlyMode(state, joinOnly) }
    }

    private fun filterSasPeers(entry: DeviceExchangeAccountEntry): List<SftpRendezvousDevice> =
        cachedDirectoriesByIdentity[entry.identity].orEmpty().filter {
            it.deviceId != entry.deviceId && it.supportsCircleV1 && it.circle != null
        }

    fun selectServer(identity: String) {
        val selected = workingCircleEntries.firstOrNull { it.identity == identity } ?: return
        userSelectedIdentity = selected.identity
        primaryEntry = selected
        invitedServerIdentity = null
        val behind = behindByIdentity[selected.identity] == true
        mutableUiState.update { state ->
            state.copy(
                hasCircleAccount = true,
                isBehindCircle = behind,
                selectedServerLabel = selected.serverLabel(),
                needsServerSelection = false,
                sasPeers = filterSasPeers(selected),
                inviteEncoded = null,
                inviteExpiresAtUnix = null,
                errorMessageRes = null,
            )
        }
        if (!behind && !mutableUiState.value.joinOnlyMode) {
            generateInvite()
        }
    }

    fun generateInvite() {
        val currentUi = mutableUiState.value
        val entry = primaryEntry
        when {
            currentUi.isBehindCircle || currentUi.joinOnlyMode -> Unit
            entry == null -> mutableUiState.update {
                val err = if (it.unreachableServerNames.isEmpty()) R.string.link_error_no_account else null
                it.copy(errorMessageRes = err)
            }
            !entry.takesPartInCircle ->
                mutableUiState.update { it.copy(errorMessageRes = R.string.my_devices_server_update) }
            else -> launchInviteCreation(entry)
        }
    }

    private fun launchInviteCreation(entry: DeviceExchangeAccountEntry) {
        invitedServerIdentity = entry.identity
        mutableUiState.update {
            it.copy(
                isBusy = true,
                addMoreExpanded = if (it.linkedDone) true else it.addMoreExpanded,
                errorMessageRes = null,
                statusMessageRes = null,
            )
        }
        viewModelScope.launch {
            try {
                val created = withContext(ioDispatcher) { coordinator.createInviteLink(entry) }
                mutableUiState.update {
                    it.copy(
                        inviteEncoded = created.encoded,
                        inviteExpiresAtUnix = created.expiresAtUnix,
                        isBusy = false,
                        errorMessageRes = null,
                    )
                }
            } catch (error: IOException) {
                onInviteFailed(error)
            } catch (error: GeneralSecurityException) {
                onInviteFailed(error)
            } catch (error: IllegalArgumentException) {
                onInviteFailed(error)
            } catch (error: IllegalStateException) {
                error.rethrowIfCancellation()
                onInviteFailed(error)
            }
        }
    }

    private fun onInviteFailed(error: Throwable) {
        Timber.w(error, "LinkDeviceViewModel: failed to create FMSLINK1 invite")
        mutableUiState.update {
            it.copy(isBusy = false, errorMessageRes = R.string.link_error_failed)
        }
    }

    fun onQrScanned(payload: String) {
        applyParseResult(coordinator.parseLinkText(payload))
    }

    fun onIncomingLinkFile(contentResolver: ContentResolver, uri: Uri, force: Boolean = false) {
        val uriKey = uri.toString()
        if (!force && uriKey == handledIncomingUri) return
        handledIncomingUri = uriKey
        incomingLinkOpened = true
        onLinkFileOpened(contentResolver, uri)
    }

    fun onLinkFileOpened(contentResolver: ContentResolver, uri: Uri) {
        incomingLinkOpened = true
        mutableUiState.update { it.copy(isBusy = true, errorMessageRes = null, statusMessageRes = null) }
        viewModelScope.launch {
            val bytes = withContext(ioDispatcher) { readLinkBytes(contentResolver, uri) }
            if (bytes == null) {
                mutableUiState.update { it.copy(isBusy = false, errorMessageRes = R.string.link_error_invalid) }
                return@launch
            }
            applyParseResult(coordinator.parseLinkFile(bytes))
        }
    }

    fun saveInviteToFile(contentResolver: ContentResolver, uri: Uri) {
        val encoded = mutableUiState.value.inviteEncoded ?: return
        viewModelScope.launch {
            val saved = withContext(ioDispatcher) {
                try {
                    contentResolver.openOutputStream(uri)?.use { stream ->
                        // Section 4.1: UTF-8, one non-empty line, no BOM, no trailing newline.
                        stream.write(encoded.toByteArray(Charsets.UTF_8))
                        stream.flush()
                    } != null
                } catch (error: IOException) {
                    Timber.w(error, "LinkDeviceViewModel: failed writing .fmslink file")
                    false
                } catch (error: SecurityException) {
                    Timber.w(error, "LinkDeviceViewModel: no permission to write .fmslink file")
                    false
                }
            }
            mutableUiState.update {
                if (saved) {
                    it.copy(statusMessageRes = R.string.link_file_saved, errorMessageRes = null)
                } else {
                    it.copy(errorMessageRes = R.string.link_error_failed)
                }
            }
        }
    }

    /** Single-act confirmation (`link-confirm`): enrolls with the parsed `FMSLINK1:` link and joins the circle. */
    fun confirmPendingLink() {
        val link = mutableUiState.value.pendingLink ?: return
        val endpoint = link.endpoint?.let(ExchangeEndpoint::parse)
        val login = link.login
        val pairingCode = link.pairingCode
        when {
            coordinator.isLinkConsumed(link.linkId) -> mutableUiState.update {
                it.copy(errorMessageRes = R.string.link_error_used_or_expired, pendingLink = null)
            }
            coordinator.isLinkExpired(link) -> mutableUiState.update {
                it.copy(errorMessageRes = R.string.link_error_expired, pendingLink = null)
            }
            endpoint == null || login == null || pairingCode == null -> mutableUiState.update {
                it.copy(errorMessageRes = R.string.link_error_invalid, pendingLink = null)
            }
            else -> {
                mutableUiState.update {
                    it.copy(
                        isBusy = true,
                        statusMessageRes = R.string.link_status_waiting,
                        errorMessageRes = null,
                    )
                }
                launchPendingLinkJoin(link, endpoint, login, pairingCode)
            }
        }
    }

    private fun launchPendingLinkJoin(
        link: CircleLink,
        endpoint: ExchangeEndpoint,
        login: String,
        pairingCode: String,
    ) {
        viewModelScope.launch {
            joiningPendingLink = true
            try {
                performPendingLinkJoin(
                    accounts = accounts,
                    coordinator = coordinator,
                    ioDispatcher = ioDispatcher,
                    link = link,
                    endpoint = endpoint,
                    login = login,
                    pairingCode = pairingCode,
                    onJoined = { entry ->
                        onLinkCompleted(entry)
                        loadLinkedPeerNames(entry)
                    },
                    onFailure = { update -> mutableUiState.update(update) },
                )
            } finally {
                joiningPendingLink = false
            }
        }
    }

    fun cancelPendingLink() {
        mutableUiState.update { it.copy(pendingLink = null, errorMessageRes = null, statusMessageRes = null) }
    }

    fun startSasJoin(peer: SftpRendezvousDevice) {
        val entry = primaryEntry ?: return
        mutableUiState.update { it.copy(isBusy = true, errorMessageRes = null) }
        viewModelScope.launch {
            try {
                val activeEntry = withContext(ioDispatcher) {
                    val needsFresh = !entry.revoked && coordinator.requiresFreshIdentityForRejoin(entry)
                    if (needsFresh) {
                        accounts.rotateIdentityForRejoin(entry)?.also { primaryEntry = it } ?: entry
                    } else {
                        entry
                    }
                }
                withContext(ioDispatcher) { coordinator.startSasJoin(activeEntry, peer) }
            } catch (error: IOException) {
                onSasJoinFailed(error)
            } catch (error: GeneralSecurityException) {
                onSasJoinFailed(error)
            } catch (error: IllegalArgumentException) {
                onSasJoinFailed(error)
            } catch (error: IllegalStateException) {
                error.rethrowIfCancellation()
                onSasJoinFailed(error)
            } finally {
                mutableUiState.update { it.copy(isBusy = false) }
            }
        }
    }

    private fun onSasJoinFailed(error: Throwable) {
        Timber.w(error, "LinkDeviceViewModel: SAS join failed")
        mutableUiState.update { it.copy(errorMessageRes = R.string.link_sas_aborted) }
    }

    fun confirmIncomingSas() {
        val sessionId = mutableUiState.value.pendingSasApproval?.sessionId ?: return
        mutableUiState.update { it.copy(isBusy = true, errorMessageRes = null) }
        viewModelScope.launch {
            val ok = withContext(ioDispatcher) {
                runCatching { coordinator.confirmSasApproval(sessionId) }
                    .onFailure { it.rethrowIfCancellation() }
                    .getOrDefault(false)
            }
            if (ok) {
                onLinkCompleted(primaryEntry)
                loadLinkedPeerNames(primaryEntry)
            } else {
                mutableUiState.update {
                    it.copy(
                        isBusy = false,
                        statusMessageRes = null,
                        errorMessageRes = R.string.link_sas_aborted,
                    )
                }
            }
        }
    }

    fun declineIncomingSas() {
        val sessionId = mutableUiState.value.pendingSasApproval?.sessionId ?: return
        viewModelScope.launch {
            withContext(ioDispatcher) { coordinator.declineSasApproval(sessionId) }
        }
    }

    fun setLocalHandoverPeer(packageName: String?, appLabel: String?) {
        mutableUiState.update {
            it.copy(
                localHandoverPackage = packageName,
                localHandoverAppLabel = appLabel,
            )
        }
    }

    /** Builds a secret-free v1 or v2 request for launching the sibling family app's handover Activity. */
    suspend fun prepareLocalHandoverRequest(displayName: String): CircleLocalHandoverRequest? {
        val entry = withContext(ioDispatcher) {
            joinerEntry
                ?: localHandover.findJoinerCandidateEntry()?.also { joinerEntry = it }
                ?: if (mutableUiState.value.isBehindCircle) primaryEntry else null
        }
        val request = if (entry != null) {
            val needsFresh = withContext(ioDispatcher) { coordinator.requiresFreshIdentityForRejoin(entry) }
            if (needsFresh && entry.revoked) {
                prepareAccountlessRequest(displayName)
            } else {
                val effectiveEntry = if (needsFresh) {
                    withContext(ioDispatcher) {
                        accounts.rotateIdentityForRejoin(entry)?.also { rotated ->
                            if (joinerEntry?.identity == rotated.identity) joinerEntry = rotated
                            if (primaryEntry?.identity == rotated.identity) primaryEntry = rotated
                        } ?: entry
                    }
                } else {
                    entry
                }
                clearPendingAccountlessKey()
                withContext(ioDispatcher) { localHandover.buildRequest(effectiveEntry, displayName) }
            }
        } else {
            prepareAccountlessRequest(displayName)
        }
        return request
    }

    private suspend fun prepareAccountlessRequest(displayName: String): CircleLocalHandoverRequest? {
        val blocked = workingCircleEntries.isNotEmpty() || accounts.entries.first().any { it.mayProduce }
        val request = if (blocked) {
            null
        } else {
            clearPendingAccountlessKey()
            withContext(ioDispatcher) { localHandover.buildAccountlessRequest(displayName) }
        }
        if (request != null) {
            pendingAccountlessDeviceId = request.joinerDeviceId
        } else if (!blocked) {
            mutableUiState.update { it.copy(canEnrollViaLocalHandover = false) }
        }
        return request
    }

    private suspend fun clearPendingAccountlessKey() {
        val staleId = pendingAccountlessDeviceId
        pendingAccountlessDeviceId = null
        if (staleId != null) {
            withContext(ioDispatcher) { localHandover.cleanupPreGeneratedKey(staleId) }
        }
    }

    fun onLocalHandoverResult(response: CircleLocalHandoverResponse, inviterProgramLabel: String) {
        val preGenId = pendingAccountlessDeviceId
        pendingAccountlessDeviceId = null
        if (response.formatVersion == CircleLocalHandoverContract.FORMAT_VERSION_V2) {
            handleV2HandoverResult(preGenId, response, inviterProgramLabel)
            return
        }
        if (preGenId != null) {
            cancelPendingAccountless(preGenId, showError = true)
            return
        }
        handleV1HandoverResult(response, inviterProgramLabel)
    }

    private fun handleV2HandoverResult(
        preGenId: String?,
        response: CircleLocalHandoverResponse,
        inviterProgramLabel: String,
    ) {
        if (preGenId == null) {
            onLocalHandoverFailed()
            return
        }
        mutableUiState.update {
            it.copy(isBusy = true, statusMessageRes = R.string.link_status_waiting, errorMessageRes = null)
        }
        viewModelScope.launch {
            joiningPendingLink = true
            try {
                val result = runHandoverCall(ioDispatcher) {
                    localHandover.completeAccountlessHandover(preGenId, response, inviterProgramLabel)
                }
                if (result is CircleLocalJoinResult.Joined) {
                    val enrolledEntry = accounts.entries.first()
                        .firstOrNull { it.identity == result.entryIdentity }
                    onLinkCompleted(enrolledEntry, clearUnlinked = true)
                    loadLinkedPeerNames(enrolledEntry)
                } else {
                    mutableUiState.update(::reduceLocalHandoverFailure)
                }
            } finally {
                joiningPendingLink = false
            }
        }
    }

    private fun handleV1HandoverResult(response: CircleLocalHandoverResponse, inviterProgramLabel: String) {
        val entry = joinerEntry ?: primaryEntry
        if (entry == null) {
            mutableUiState.update { it.copy(errorMessageRes = R.string.link_local_handover_error) }
            return
        }
        mutableUiState.update {
            it.copy(isBusy = true, statusMessageRes = R.string.link_status_waiting, errorMessageRes = null)
        }
        viewModelScope.launch {
            val result = runHandoverCall(ioDispatcher) {
                localHandover.completeHandover(entry, response, inviterProgramLabel)
            }
            if (result is CircleLocalJoinResult.Joined) {
                onLinkCompleted(entry, clearUnlinked = true)
                loadLinkedPeerNames(entry)
            } else {
                mutableUiState.update(::reduceLocalHandoverFailure)
            }
        }
    }

    fun onLocalHandoverCanceled() {
        val preGenId = pendingAccountlessDeviceId
        pendingAccountlessDeviceId = null
        if (preGenId != null) {
            cancelPendingAccountless(preGenId, showError = false)
        } else {
            mutableUiState.update { it.copy(isBusy = false, statusMessageRes = null) }
        }
    }

    fun onLocalHandoverFailed() {
        val preGenId = pendingAccountlessDeviceId
        pendingAccountlessDeviceId = null
        if (preGenId != null) {
            cancelPendingAccountless(preGenId, showError = true)
        } else {
            mutableUiState.update(::reduceLocalHandoverFailure)
        }
    }

    private fun cancelPendingAccountless(preGenId: String, showError: Boolean) {
        mutableUiState.update {
            it.copy(
                isBusy = false,
                statusMessageRes = null,
                canEnrollViaLocalHandover = false,
                errorMessageRes = if (showError) R.string.link_local_handover_error else it.errorMessageRes,
            )
        }
        viewModelScope.launch {
            withContext(ioDispatcher) { localHandover.cancelAccountlessHandover(preGenId) }
        }
    }

    override fun onCleared() {
        coordinator.resetSasJoinerProgress()
        super.onCleared()
    }

    private fun applyParseResult(result: CircleLinkParseResult) {
        mutableUiState.update { state -> reduceParseResult(state, result) }
    }

    fun setAddMoreExpanded(expanded: Boolean) {
        mutableUiState.update { it.copy(addMoreExpanded = expanded) }
    }

    private fun onLinkCompleted(entry: DeviceExchangeAccountEntry?, clearUnlinked: Boolean = false) {
        if (entry != null) {
            linkedEntryIdentity = entry.identity
            primaryEntry = entry
        }
        mutableUiState.update { state -> reduceCompletedLinkState(state, entry, clearUnlinked) }
    }

    private suspend fun loadLinkedPeerNames(entry: DeviceExchangeAccountEntry?, extraPeerName: String? = null) {
        val targetEntry = entry
            ?: linkedEntryIdentity?.let { id -> workingCircleEntries.firstOrNull { it.identity == id } }
            ?: primaryEntry
        if (targetEntry == null) {
            if (!extraPeerName.isNullOrBlank()) {
                mutableUiState.update { state -> reduceExtraPeerName(state, extraPeerName) }
            }
            return
        }
        val (devices, fetched) = fetchPeerDevices(
            targetEntry = targetEntry,
            observeServerStatus = observeServerStatus,
            cached = cachedDirectoriesByIdentity[targetEntry.identity],
            accounts = accounts,
            ioDispatcher = ioDispatcher,
            probeTimeoutMs = probeTimeoutMs,
        )
        if (fetched) {
            cachedDirectoriesByIdentity = cachedDirectoriesByIdentity + (targetEntry.identity to devices)
        }
        val names = extractLinkedPeerNames(devices, targetEntry.deviceId, listOfNotNull(extraPeerName))
        val sasPeers = filterSasPeers(targetEntry)
        mutableUiState.update { state -> reduceLoadedPeerNames(state, targetEntry, names, sasPeers) }
    }

    companion object {
        internal const val SERVER_PROBE_TIMEOUT_MS = 5_000L
    }
}

private const val MIN_SERVERS_FOR_PICKER = 2

private suspend fun probeSingleMemberEntry(
    entry: DeviceExchangeAccountEntry,
    observeServerStatus: ObserveExchangeServerStatusUseCase,
    accounts: ManageExchangeAccountsUseCase,
    ioDispatcher: CoroutineDispatcher,
    probeTimeoutMs: Long,
): ServerProbe {
    val liveDir = observeServerStatus.currentLiveDirectory(entry.identity)
    val health = observeServerStatus.currentStreamHealth(entry.identity)
    val knownDown = health is ExchangeStreamHealth.Unreachable ||
        health is ExchangeStreamHealth.Refused ||
        health == ExchangeStreamHealth.CertificateChanged
    return when {
        liveDir != null -> ServerProbe.Working(entry, liveDir.devices)
        knownDown -> ServerProbe.NotWorking(entry)
        else -> {
            val call = withTimeoutOrNull(probeTimeoutMs) {
                withContext(ioDispatcher) { accounts.directory(entry) }
            }
            if (call is ExchangeServerCall.Done) {
                ServerProbe.Working(entry, call.value.devices)
            } else {
                ServerProbe.NotWorking(entry)
            }
        }
    }
}

private fun reduceExtraPeerName(state: LinkDeviceUiState, extraPeerName: String): LinkDeviceUiState =
    state.copy(
        linkedPeerNames = extractLinkedPeerNames(
            devices = emptyList(),
            selfDeviceId = "",
            extraPeerNames = state.linkedPeerNames + extraPeerName,
        ),
    )

private fun reduceLoadedPeerNames(
    state: LinkDeviceUiState,
    targetEntry: DeviceExchangeAccountEntry,
    names: List<String>,
    sasPeers: List<SftpRendezvousDevice>,
): LinkDeviceUiState = state.copy(
    linkedPeerNames = names,
    selectedServerLabel = state.selectedServerLabel ?: targetEntry.serverLabel(),
    sasPeers = state.sasPeers.ifEmpty { sasPeers },
)

private fun reduceJoinOnlyMode(state: LinkDeviceUiState, joinOnly: Boolean): LinkDeviceUiState = state.copy(
    joinOnlyMode = joinOnly,
    inviteEncoded = if (joinOnly) null else state.inviteEncoded,
    inviteExpiresAtUnix = if (joinOnly) null else state.inviteExpiresAtUnix,
)

private suspend fun runHandoverCall(
    ioDispatcher: CoroutineDispatcher,
    block: suspend () -> CircleLocalJoinResult,
): CircleLocalJoinResult = try {
    withContext(ioDispatcher) { block() }
} catch (error: IOException) {
    Timber.w(error, "LinkDeviceViewModel: local handover completion failed")
    CircleLocalJoinResult.Failed("exception")
} catch (error: GeneralSecurityException) {
    Timber.w(error, "LinkDeviceViewModel: local handover completion failed")
    CircleLocalJoinResult.Failed("exception")
} catch (error: IllegalArgumentException) {
    Timber.w(error, "LinkDeviceViewModel: local handover completion failed")
    CircleLocalJoinResult.Failed("exception")
} catch (error: IllegalStateException) {
    error.rethrowIfCancellation()
    Timber.w(error, "LinkDeviceViewModel: local handover completion failed")
    CircleLocalJoinResult.Failed("exception")
}

private fun reduceLocalHandoverFailure(state: LinkDeviceUiState): LinkDeviceUiState = state.copy(
    isBusy = false,
    statusMessageRes = null,
    canEnrollViaLocalHandover = false,
    errorMessageRes = R.string.link_local_handover_error,
)

@Suppress("LongParameterList")
private suspend fun performPendingLinkJoin(
    accounts: ManageExchangeAccountsUseCase,
    coordinator: CircleLinkCoordinator,
    ioDispatcher: CoroutineDispatcher,
    link: CircleLink,
    endpoint: ExchangeEndpoint,
    login: String,
    pairingCode: String,
    onJoined: suspend (DeviceExchangeAccountEntry) -> Unit,
    onFailure: ((LinkDeviceUiState) -> LinkDeviceUiState) -> Unit,
) {
    try {
        val expectedIdentity =
            "${endpoint.host.lowercase(Locale.ROOT)}:${endpoint.port}/${login.lowercase(Locale.ROOT)}"
        val existingEntry = accounts.entries.first().firstOrNull { it.identity == expectedIdentity }
        val forceFresh = existingEntry != null && withContext(ioDispatcher) {
            coordinator.requiresFreshIdentityForRejoin(existingEntry)
        }
        val enroll = withContext(ioDispatcher) {
            accounts.signIn(
                endpoint = endpoint,
                login = login,
                secret = pairingCode,
                pairingCode = true,
                acceptedPin = link.certificateFingerprint,
                pinFromString = link.certificateFingerprint != null,
                forceFreshIdentity = forceFresh,
            )
        }
        if (enroll !is DeviceExchangeEnrollResult.Enrolled) {
            val (errorRes, clearPending) = resolveEnrollRefusal(enroll)
            onFailure {
                it.copy(
                    isBusy = false,
                    pendingLink = if (clearPending) null else it.pendingLink,
                    statusMessageRes = null,
                    errorMessageRes = errorRes,
                )
            }
            return
        }
        val entry = accounts.entries.first().firstOrNull { it.identity == expectedIdentity }
        if (entry == null) {
            onFailure { it.copy(isBusy = false, statusMessageRes = null, errorMessageRes = R.string.link_error_failed) }
            return
        }
        val joined = withContext(ioDispatcher) { coordinator.completeLinkJoin(entry, link) }
        if (joined) {
            onJoined(entry)
        } else {
            onFailure { reduceLinkJoinIncomplete(it, coordinator.isLinkExpired(link)) }
        }
    } catch (error: IOException) {
        logAndFailLinkJoin(error, onFailure)
    } catch (error: GeneralSecurityException) {
        logAndFailLinkJoin(error, onFailure)
    } catch (error: IllegalArgumentException) {
        logAndFailLinkJoin(error, onFailure)
    } catch (error: IllegalStateException) {
        error.rethrowIfCancellation()
        logAndFailLinkJoin(error, onFailure)
    }
}

private fun reduceLinkJoinIncomplete(state: LinkDeviceUiState, expired: Boolean): LinkDeviceUiState =
    if (expired) {
        state.copy(
            isBusy = false,
            pendingLink = null,
            statusMessageRes = null,
            errorMessageRes = R.string.link_error_expired,
        )
    } else {
        state.copy(isBusy = false, statusMessageRes = null, errorMessageRes = R.string.link_error_failed)
    }

private fun logAndFailLinkJoin(
    error: Throwable,
    onFailure: ((LinkDeviceUiState) -> LinkDeviceUiState) -> Unit,
) {
    Timber.w(error, "LinkDeviceViewModel: link join failed")
    onFailure { it.copy(isBusy = false, statusMessageRes = null, errorMessageRes = R.string.link_error_failed) }
}

@Suppress("LongParameterList")
private suspend fun fetchPeerDevices(
    targetEntry: DeviceExchangeAccountEntry,
    observeServerStatus: ObserveExchangeServerStatusUseCase,
    cached: List<SftpRendezvousDevice>?,
    accounts: ManageExchangeAccountsUseCase,
    ioDispatcher: CoroutineDispatcher,
    probeTimeoutMs: Long,
): Pair<List<SftpRendezvousDevice>, Boolean> {
    val liveDevices = observeServerStatus.currentLiveDirectory(targetEntry.identity)?.devices
    return when {
        liveDevices?.any { it.deviceId != targetEntry.deviceId } == true -> liveDevices to false
        cached?.any { it.deviceId != targetEntry.deviceId } == true -> cached to false
        else -> {
            val call = withTimeoutOrNull(probeTimeoutMs) {
                withContext(ioDispatcher) { accounts.directory(targetEntry) }
            }
            val fetched = (call as? ExchangeServerCall.Done)?.value?.devices.orEmpty()
            fetched to fetched.isNotEmpty()
        }
    }
}

private fun selectWorkingCircleEntry(
    workingCircle: List<DeviceExchangeAccountEntry>,
    userSelectedIdentity: String?,
): DeviceExchangeAccountEntry? = when {
    workingCircle.size == 1 -> workingCircle.single()
    workingCircle.size >= MIN_SERVERS_FOR_PICKER ->
        userSelectedIdentity?.let { id -> workingCircle.firstOrNull { it.identity == id } }
    else -> null
}

private fun computeRefreshedPeerNames(
    linkedDone: Boolean,
    workingCircle: List<DeviceExchangeAccountEntry>,
    linkedIdentity: String?,
    fallback: DeviceExchangeAccountEntry?,
    directories: Map<String, List<SftpRendezvousDevice>>,
): List<String> {
    val linkedEntry = if (linkedDone) {
        linkedIdentity?.let { id -> workingCircle.firstOrNull { it.identity == id } } ?: fallback
    } else {
        null
    }
    return linkedEntry?.let { entry ->
        extractLinkedPeerNames(directories[entry.identity].orEmpty(), entry.deviceId)
    }.orEmpty()
}

@Suppress("LongParameterList")
private fun applyResolvedState(
    state: LinkDeviceUiState,
    workingCircle: List<DeviceExchangeAccountEntry>,
    selected: DeviceExchangeAccountEntry?,
    selectedBehind: Boolean,
    hasUnlinked: Boolean,
    canEnrollLocal: Boolean,
    workingUpdateNames: List<String>,
    unreachableCircleNames: List<String>,
    sasPeers: List<SftpRendezvousDevice>,
    refreshedPeerNames: List<String>,
    clearInvite: Boolean,
): LinkDeviceUiState = state.copy(
    hasCircleAccount = selected != null,
    isBehindCircle = selectedBehind,
    hasUnlinkedCircleAccount = hasUnlinked,
    canEnrollViaLocalHandover = canEnrollLocal,
    serverNeedsUpdate = workingUpdateNames.isNotEmpty(),
    serverUpdateNames = workingUpdateNames,
    selectedServerLabel = selected?.serverLabel(),
    availableWorkingServers = workingCircle.map { LinkServerOption(it.identity, it.serverLabel()) },
    needsServerSelection = workingCircle.size >= MIN_SERVERS_FOR_PICKER && selected == null,
    unreachableServerNames = if (state.linkedDone) emptyList() else unreachableCircleNames,
    sasPeers = sasPeers,
    linkedPeerNames = refreshedPeerNames.ifEmpty { state.linkedPeerNames },
    inviteEncoded = if (clearInvite) null else state.inviteEncoded,
    inviteExpiresAtUnix = if (clearInvite) null else state.inviteExpiresAtUnix,
)

private fun shouldAutoGenerateInvite(
    incomingLinkOpened: Boolean,
    state: LinkDeviceUiState,
    selected: DeviceExchangeAccountEntry?,
): Boolean = !incomingLinkOpened &&
    !state.isBehindCircle &&
    !state.joinOnlyMode &&
    !state.linkedDone &&
    selected != null &&
    state.inviteEncoded == null &&
    state.pendingLink == null

private fun reduceSasJoinerProgress(
    state: LinkDeviceUiState,
    progress: SasJoinerProgress,
): LinkDeviceUiState {
    val completed = progress is SasJoinerProgress.Completed
    return state.copy(
        sasJoinerProgress = progress,
        linkedDone = state.linkedDone || completed,
        addMoreExpanded = if (completed) false else state.addMoreExpanded,
        inviteEncoded = if (completed) null else state.inviteEncoded,
        inviteExpiresAtUnix = if (completed) null else state.inviteExpiresAtUnix,
        unreachableServerNames = if (completed) emptyList() else state.unreachableServerNames,
        statusMessageRes = when (progress) {
            is SasJoinerProgress.WaitingForChallenge -> R.string.link_status_waiting
            is SasJoinerProgress.ShowingCode -> R.string.link_sas_waiting_approver
            SasJoinerProgress.Completed -> R.string.link_status_done
            else -> state.statusMessageRes
        },
        errorMessageRes = if (progress is SasJoinerProgress.Aborted) {
            R.string.link_sas_aborted
        } else {
            state.errorMessageRes
        },
    )
}

private fun reduceCompletedLinkState(
    state: LinkDeviceUiState,
    entry: DeviceExchangeAccountEntry?,
    clearUnlinked: Boolean,
): LinkDeviceUiState = state.copy(
    isBusy = false,
    pendingLink = null,
    linkedDone = true,
    addMoreExpanded = false,
    inviteEncoded = null,
    inviteExpiresAtUnix = null,
    hasCircleAccount = entry != null || state.hasCircleAccount,
    hasUnlinkedCircleAccount = if (clearUnlinked) false else state.hasUnlinkedCircleAccount,
    canEnrollViaLocalHandover = false,
    selectedServerLabel = entry?.serverLabel() ?: state.selectedServerLabel,
    statusMessageRes = R.string.link_status_done,
    errorMessageRes = null,
    unreachableServerNames = emptyList(),
)

private fun resolveEnrollRefusal(result: DeviceExchangeEnrollResult): Pair<Int, Boolean> = when (result) {
    is DeviceExchangeEnrollResult.Refused -> when (CircleLinkCoordinator.classifyEnrollRefusal(result.reason)) {
        CircleLinkEnrollRefusal.USED_OR_EXPIRED -> R.string.link_error_used_or_expired to true
        CircleLinkEnrollRefusal.RATE_LIMITED -> R.string.exchange_failure_rate_limited to false
        CircleLinkEnrollRefusal.UNSUPPORTED -> R.string.link_error_unsupported to true
        CircleLinkEnrollRefusal.FAILED -> R.string.link_error_failed to false
    }
    else -> R.string.link_error_failed to false
}

private fun reduceParseResult(
    state: LinkDeviceUiState,
    result: CircleLinkParseResult,
): LinkDeviceUiState = when (result) {
    is CircleLinkParseResult.Valid -> state.copy(
        isBusy = false,
        pendingLink = result.link,
        errorMessageRes = null,
        statusMessageRes = null,
    )
    CircleLinkParseResult.Expired -> state.copy(
        isBusy = false,
        pendingLink = null,
        errorMessageRes = R.string.link_error_expired,
    )
    CircleLinkParseResult.AlreadyUsed -> state.copy(
        isBusy = false,
        pendingLink = null,
        errorMessageRes = R.string.link_error_used_or_expired,
    )
    CircleLinkParseResult.UnsupportedVersion -> state.copy(
        isBusy = false,
        pendingLink = null,
        errorMessageRes = R.string.link_error_unsupported,
    )
    CircleLinkParseResult.Invalid -> state.copy(
        isBusy = false,
        pendingLink = null,
        errorMessageRes = R.string.link_error_invalid,
    )
}

private fun readLinkBytes(contentResolver: ContentResolver, uri: Uri): ByteArray? = try {
    contentResolver.openInputStream(uri)?.use { input ->
        val maxRead = CircleLinkCodec.MAX_FILE_BYTES + 1
        val buffer = ByteArray(maxRead)
        var total = 0
        while (total < maxRead) {
            val read = input.read(buffer, total, maxRead - total)
            if (read < 0) break
            total += read
        }
        buffer.copyOf(total)
    }
} catch (error: IOException) {
    Timber.w(error, "LinkDeviceViewModel: failed reading .fmslink file")
    null
} catch (error: SecurityException) {
    Timber.w(error, "LinkDeviceViewModel: no permission reading .fmslink file")
    null
}

internal fun extractLinkedPeerNames(
    devices: List<SftpRendezvousDevice>,
    selfDeviceId: String,
    extraPeerNames: List<String> = emptyList(),
    nowMs: Long = System.currentTimeMillis(),
): List<String> {
    val nonSelf = devices.filter { it.deviceId != selfDeviceId && it.deviceName.isNotBlank() }
    val circlePeers = nonSelf.filter { it.circle != null }
    val scoped = circlePeers.ifEmpty { nonSelf }
    val recent = scoped.filter { device ->
        if (device.isOnline) {
            true
        } else {
            val seenAt = device.lastSeenMs ?: device.updatedAtMs.takeIf { it > 0L }
            seenAt == null || (nowMs - seenAt) <= ManagePersonalDevicesUseCase.OLD_RECORD_AGE_MS
        }
    }
    val rawNames = recent.map { it.deviceName.trim() } +
        extraPeerNames.map(String::trim).filter(String::isNotEmpty)
    val byKey = LinkedHashMap<String, MutableList<String>>()
    for (raw in rawNames) {
        val base = ManagePersonalDevicesUseCase.extractComputerName(raw)
        if (base.isEmpty()) continue
        val key = base.lowercase(Locale.ROOT)
        byKey.getOrPut(key) { mutableListOf() }.add(raw)
    }
    return byKey.values
        .map { group ->
            val bare = group.firstOrNull { it == ManagePersonalDevicesUseCase.extractComputerName(it) }
            bare ?: ManagePersonalDevicesUseCase.extractComputerName(group.first())
        }
        .sortedWith(compareBy { it.lowercase(Locale.ROOT) })
}
