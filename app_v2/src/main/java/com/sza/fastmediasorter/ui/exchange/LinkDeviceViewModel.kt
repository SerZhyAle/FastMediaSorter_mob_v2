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
import com.sza.fastmediasorter.domain.exchange.CircleLinkEvent
import com.sza.fastmediasorter.domain.exchange.CircleLinkParseResult
import com.sza.fastmediasorter.domain.exchange.CircleLocalHandoverUseCase
import com.sza.fastmediasorter.domain.exchange.CircleLocalJoinResult
import com.sza.fastmediasorter.domain.exchange.PendingSasApproval
import com.sza.fastmediasorter.domain.exchange.SasJoinerProgress
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverRequest
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverResponse
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangeEnrollResult
import com.sza.fastmediasorter.domain.model.ExchangeEndpoint
import com.sza.fastmediasorter.domain.model.ExchangeServerCall
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.usecase.exchange.ManageExchangeAccountsUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import java.security.GeneralSecurityException
import javax.inject.Inject

/** UI state for `LinkDeviceActivity` (`link-screen`, `WINDOW.md` 0.29 section 4a). */
data class LinkDeviceUiState(
    val hasCircleAccount: Boolean = false,
    val hasUnlinkedCircleAccount: Boolean = false,
    val localHandoverPackage: String? = null,
    val localHandoverAppLabel: String? = null,
    val serverNeedsUpdate: Boolean = false,
    val inviteEncoded: String? = null,
    val inviteExpiresAtUnix: Long? = null,
    val pendingLink: CircleLink? = null,
    val sasPeers: List<SftpRendezvousDevice> = emptyList(),
    val sasJoinerProgress: SasJoinerProgress = SasJoinerProgress.Idle,
    val pendingSasApproval: PendingSasApproval? = null,
    val isBusy: Boolean = false,
    val linkedDone: Boolean = false,
    @StringRes val statusMessageRes: Int? = null,
    @StringRes val errorMessageRes: Int? = null,
)

/**
 * ViewModel for `LinkDeviceActivity` (`link-screen`): creates single-use `FMSLINK1:` QR / `.fmslink`
 * invites, opens scanned/file links with P8 opt-in confirmation, drives 6-digit SAS commit-reveal
 * linking (joiner & approver roles), and handles same-phone family app handover.
 */
@HiltViewModel
class LinkDeviceViewModel @Inject constructor(
    private val accounts: ManageExchangeAccountsUseCase,
    private val coordinator: CircleLinkCoordinator,
    private val localHandover: CircleLocalHandoverUseCase,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {

    private val mutableUiState = MutableStateFlow(LinkDeviceUiState())
    val uiState: StateFlow<LinkDeviceUiState> = mutableUiState.asStateFlow()

    private var primaryEntry: DeviceExchangeAccountEntry? = null
    private var joinerEntry: DeviceExchangeAccountEntry? = null

    init {
        viewModelScope.launch {
            accounts.entries.collect { entries ->
                val memberEntries = entries.filter { it.mayProduce }
                val circleEntry = memberEntries.firstOrNull { it.takesPartInCircle }
                    ?: memberEntries.firstOrNull { it.outgoing }
                    ?: memberEntries.firstOrNull()
                primaryEntry = circleEntry
                val unlinked = withContext(ioDispatcher) { localHandover.findJoinerCandidateEntry() }
                joinerEntry = unlinked
                mutableUiState.update { state ->
                    state.copy(
                        hasCircleAccount = circleEntry?.takesPartInCircle == true,
                        hasUnlinkedCircleAccount = unlinked != null,
                        serverNeedsUpdate = memberEntries.any { it.circleServerNeedsUpdate },
                    )
                }
                if (circleEntry != null && circleEntry.takesPartInCircle) {
                    loadSasPeers(circleEntry)
                    if (mutableUiState.value.inviteEncoded == null && mutableUiState.value.pendingLink == null) {
                        generateInvite()
                    }
                }
            }
        }
        viewModelScope.launch {
            coordinator.pendingSasApproval.collect { approval ->
                mutableUiState.update { it.copy(pendingSasApproval = approval) }
            }
        }
        viewModelScope.launch {
            coordinator.sasJoinerProgress.collect { progress ->
                mutableUiState.update { state ->
                    state.copy(
                        sasJoinerProgress = progress,
                        linkedDone = state.linkedDone || progress is SasJoinerProgress.Completed,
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
            }
        }
        viewModelScope.launch {
            coordinator.events.collect { event ->
                if (event is CircleLinkEvent.PeerJoined || event is CircleLinkEvent.SelfJoined) {
                    mutableUiState.update {
                        it.copy(
                            linkedDone = true,
                            isBusy = false,
                            statusMessageRes = R.string.link_status_done,
                            errorMessageRes = null,
                        )
                    }
                }
            }
        }
    }

    fun generateInvite() {
        val entry = primaryEntry
        if (entry == null) {
            mutableUiState.update { it.copy(errorMessageRes = R.string.link_error_no_account) }
            return
        }
        if (!entry.takesPartInCircle) {
            mutableUiState.update { it.copy(errorMessageRes = R.string.my_devices_server_update) }
            return
        }
        mutableUiState.update { it.copy(isBusy = true, errorMessageRes = null, statusMessageRes = null) }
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

    fun onLinkFileOpened(contentResolver: ContentResolver, uri: Uri) {
        viewModelScope.launch {
            val bytes = withContext(ioDispatcher) { readLinkBytes(contentResolver, uri) }
            if (bytes == null) {
                mutableUiState.update { it.copy(errorMessageRes = R.string.link_error_invalid) }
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
        val link = mutableUiState.value.pendingLink
        val endpoint = link?.endpoint?.let(ExchangeEndpoint::parse)
        val login = link?.login
        val pairingCode = link?.pairingCode
        val valid = endpoint != null && login != null && pairingCode != null
        if (link == null) {
            return
        } else if (!valid) {
            mutableUiState.update { it.copy(errorMessageRes = R.string.link_error_invalid, pendingLink = null) }
            return
        }
        mutableUiState.update {
            it.copy(
                isBusy = true,
                statusMessageRes = R.string.link_status_waiting,
                errorMessageRes = null,
            )
        }
        launchPendingLinkJoin(link, requireNotNull(endpoint), requireNotNull(login), requireNotNull(pairingCode))
    }

    private fun launchPendingLinkJoin(
        link: CircleLink,
        endpoint: ExchangeEndpoint,
        login: String,
        pairingCode: String,
    ) {
        viewModelScope.launch {
            try {
                val enroll = withContext(ioDispatcher) {
                    accounts.signIn(
                        endpoint = endpoint,
                        login = login,
                        secret = pairingCode,
                        pairingCode = true,
                        acceptedPin = link.certificateFingerprint,
                        pinFromString = link.certificateFingerprint != null,
                    )
                }
                if (enroll !is DeviceExchangeEnrollResult.Enrolled) {
                    onLinkJoinFailed()
                    return@launch
                }
                val expectedIdentity = "${endpoint.host.lowercase()}:${endpoint.port}/${login.lowercase()}"
                val entry = accounts.entries.first().firstOrNull { it.identity == expectedIdentity }
                    ?: accounts.entries.first().lastOrNull()
                if (entry == null) {
                    onLinkJoinFailed()
                    return@launch
                }
                val joined = withContext(ioDispatcher) { coordinator.completeLinkJoin(entry, link) }
                mutableUiState.update {
                    if (joined) {
                        it.copy(
                            isBusy = false,
                            pendingLink = null,
                            linkedDone = true,
                            statusMessageRes = R.string.link_status_done,
                            errorMessageRes = null,
                        )
                    } else {
                        it.copy(
                            isBusy = false,
                            statusMessageRes = null,
                            errorMessageRes = R.string.link_error_failed,
                        )
                    }
                }
            } catch (error: IOException) {
                onLinkJoinFailed(error)
            } catch (error: GeneralSecurityException) {
                onLinkJoinFailed(error)
            } catch (error: IllegalArgumentException) {
                onLinkJoinFailed(error)
            } catch (error: IllegalStateException) {
                error.rethrowIfCancellation()
                onLinkJoinFailed(error)
            }
        }
    }

    private fun onLinkJoinFailed(error: Throwable? = null) {
        if (error != null) Timber.w(error, "LinkDeviceViewModel: link join failed")
        mutableUiState.update {
            it.copy(isBusy = false, statusMessageRes = null, errorMessageRes = R.string.link_error_failed)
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
                withContext(ioDispatcher) { coordinator.startSasJoin(entry, peer) }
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
            mutableUiState.update {
                it.copy(
                    isBusy = false,
                    statusMessageRes = if (ok) R.string.link_status_done else null,
                    errorMessageRes = if (ok) null else R.string.link_sas_aborted,
                )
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

    /** Builds a secret-free request for launching the sibling family app's handover Activity. */
    suspend fun prepareLocalHandoverRequest(displayName: String): CircleLocalHandoverRequest? {
        val entry = withContext(ioDispatcher) {
            joinerEntry ?: localHandover.findJoinerCandidateEntry()?.also { joinerEntry = it }
        } ?: return null
        return withContext(ioDispatcher) { localHandover.buildRequest(entry, displayName) }
    }

    fun onLocalHandoverResult(response: CircleLocalHandoverResponse, inviterProgramLabel: String) {
        val entry = joinerEntry ?: primaryEntry
        if (entry == null) {
            mutableUiState.update { it.copy(errorMessageRes = R.string.link_local_handover_error) }
            return
        }
        mutableUiState.update {
            it.copy(isBusy = true, statusMessageRes = R.string.link_status_waiting, errorMessageRes = null)
        }
        viewModelScope.launch {
            val result = try {
                withContext(ioDispatcher) {
                    localHandover.completeHandover(entry, response, inviterProgramLabel)
                }
            } catch (error: IOException) {
                onHandoverException(error)
            } catch (error: GeneralSecurityException) {
                onHandoverException(error)
            } catch (error: IllegalArgumentException) {
                onHandoverException(error)
            } catch (error: IllegalStateException) {
                error.rethrowIfCancellation()
                onHandoverException(error)
            }
            mutableUiState.update { state ->
                when (result) {
                    is CircleLocalJoinResult.Joined -> state.copy(
                        isBusy = false,
                        hasUnlinkedCircleAccount = false,
                        linkedDone = true,
                        statusMessageRes = R.string.link_status_done,
                        errorMessageRes = null,
                    )
                    is CircleLocalJoinResult.Failed -> state.copy(
                        isBusy = false,
                        statusMessageRes = null,
                        errorMessageRes = R.string.link_local_handover_error,
                    )
                }
            }
        }
    }

    private fun onHandoverException(error: Throwable): CircleLocalJoinResult.Failed {
        Timber.w(error, "LinkDeviceViewModel: local handover completion failed")
        return CircleLocalJoinResult.Failed("exception")
    }

    fun onLocalHandoverFailed() {
        mutableUiState.update {
            it.copy(
                isBusy = false,
                statusMessageRes = null,
                errorMessageRes = R.string.link_local_handover_error,
            )
        }
    }

    override fun onCleared() {
        coordinator.resetSasJoinerProgress()
        super.onCleared()
    }

    private fun loadSasPeers(entry: DeviceExchangeAccountEntry) {
        viewModelScope.launch {
            val call = withContext(ioDispatcher) { accounts.directory(entry) }
            if (call is ExchangeServerCall.Done) {
                val peers = call.value.devices.filter {
                    it.deviceId != entry.deviceId && it.supportsCircleV1 && it.circle != null
                }
                mutableUiState.update { it.copy(sasPeers = peers) }
            }
        }
    }

    private fun applyParseResult(result: CircleLinkParseResult) {
        mutableUiState.update { state ->
            when (result) {
                is CircleLinkParseResult.Valid -> state.copy(
                    pendingLink = result.link,
                    errorMessageRes = null,
                    statusMessageRes = null,
                )
                CircleLinkParseResult.Expired -> state.copy(
                    pendingLink = null,
                    errorMessageRes = R.string.link_error_expired,
                )
                CircleLinkParseResult.UnsupportedVersion -> state.copy(
                    pendingLink = null,
                    errorMessageRes = R.string.link_error_unsupported,
                )
                CircleLinkParseResult.Invalid -> state.copy(
                    pendingLink = null,
                    errorMessageRes = R.string.link_error_invalid,
                )
            }
        }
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
}
