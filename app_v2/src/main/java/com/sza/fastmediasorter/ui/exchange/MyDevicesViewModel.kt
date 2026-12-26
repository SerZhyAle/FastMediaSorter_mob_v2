package com.sza.fastmediasorter.ui.exchange

import android.content.ContentResolver
import android.net.Uri
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangeAddressChange
import com.sza.fastmediasorter.domain.model.DeviceExchangeEnrollResult
import com.sza.fastmediasorter.domain.model.DeviceExchangeRemoval
import com.sza.fastmediasorter.domain.model.ExchangeConnectionString
import com.sza.fastmediasorter.domain.model.ExchangeConnectionStringCodec
import com.sza.fastmediasorter.domain.model.ExchangeConnectionStringRefusal
import com.sza.fastmediasorter.domain.model.ExchangeConnectionStringResult
import com.sza.fastmediasorter.domain.model.ExchangeDiagnosis
import com.sza.fastmediasorter.domain.model.ExchangeEndpoint
import com.sza.fastmediasorter.domain.model.ExchangeLocalFailure
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.model.ExchangeSealState
import com.sza.fastmediasorter.domain.model.ExchangeServerCall
import com.sza.fastmediasorter.domain.model.ExchangeSettingsGetResult
import com.sza.fastmediasorter.domain.model.ExchangeSettingsSaveResult
import com.sza.fastmediasorter.domain.model.ExchangeStreamHealth
import com.sza.fastmediasorter.domain.model.IntakeTextDispatch
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.SftpTunnelState
import com.sza.fastmediasorter.domain.model.WatchExchangeHandoverOutcome
import com.sza.fastmediasorter.domain.remotecontrol.ManageRemoteControlUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.ApplyStandardSettingsUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.DiagnoseExchangeFailureUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.ManageExchangeAccountsUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.ObserveExchangeServerStatusUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.ObserveExchangeServerStatusUseCase.ExchangeLiveStatusSnapshot
import com.sza.fastmediasorter.domain.usecase.exchange.ResolveStandardSettingsSealUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.SaveStandardSettingsUseCase
import com.sza.fastmediasorter.domain.usecase.intake.DispatchIntakeTextUseCase
import com.sza.fastmediasorter.domain.usecase.sftpserver.ExchangeProducerLeave
import com.sza.fastmediasorter.domain.usecase.sftpserver.ManageExchangeProducerUseCase
import com.sza.fastmediasorter.domain.usecase.wear.ConnectWatchToExchangeEntryUseCase
import com.sza.fastmediasorter.ui.exchange.helpers.ExchangeMessageText
import com.sza.fastmediasorter.ui.exchange.helpers.ExchangeTimeFormatter
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import java.util.Locale
import javax.inject.Inject

/** What a server card says about its connection, read from one `list` of its account. */
sealed interface ExchangeServerStatus {
    data object Checking : ExchangeServerStatus
    data class Online(val deviceCount: Int) : ExchangeServerStatus
    data class Failed(val message: ExchangeMessage) : ExchangeServerStatus

    /** The server did not answer; what the person added stays in the list (item CZ `server-offline`). */
    data object Offline : ExchangeServerStatus

    companion object {
        private val SIGN_IN_AGAIN_MESSAGES = setOf(
            ExchangeMessage.SIGNED_OUT,
            ExchangeMessage.DEVICE_REVOKED,
            ExchangeMessage.BAD_CREDENTIALS,
        )

        /** True when signing in again can recover from this server refusal. */
        fun requiresSignInAgain(message: ExchangeMessage): Boolean = message in SIGN_IN_AGAIN_MESSAGES

        /** True when the failure can be recovered through the sign-in / certificate re-verification flow. */
        fun canReverifyOrSignInAgain(message: ExchangeMessage): Boolean =
            requiresSignInAgain(message) || message == ExchangeMessage.CERTIFICATE_CHANGED

        /** Card status derived from a failed server call, or null when the call succeeded. */
        fun fromFailure(call: ExchangeServerCall<*>): ExchangeServerStatus? = when (call) {
            is ExchangeServerCall.Refused -> Failed(ExchangeMessage.ofWire(call.reason))
            is ExchangeServerCall.Unreachable -> if (call.failure.message == ExchangeMessage.CERTIFICATE_CHANGED) {
                Failed(ExchangeMessage.CERTIFICATE_CHANGED)
            } else {
                Offline
            }
            is ExchangeServerCall.Done -> null
        }
    }
}

data class ExchangeServerCard(val entry: DeviceExchangeAccountEntry, val status: ExchangeServerStatus) {
    val needsSignInAgain: Boolean
        get() = status is ExchangeServerStatus.Failed && ExchangeServerStatus.requiresSignInAgain(status.message)

    val isOffline: Boolean
        get() = status is ExchangeServerStatus.Offline
}

/** Optional action button shown inside a closable My devices message dialog. */
enum class MyDevicesMessageAction {
    OPEN_WEAR_SETTINGS,
}

/** A text the screen shows once; [args] fill its placeholders, a nested message resolved first. */
data class MyDevicesMessage(
    @StringRes val text: Int,
    val args: List<Any> = emptyList(),
    val staysOnScreen: Boolean = false,
    val action: MyDevicesMessageAction? = null,
    @StringRes val title: Int? = null,
    val isProgress: Boolean = false,
)

/**
 * What the user typed into the sign-in dialog; the secrets leave memory with the dialog. With [invitation] (from
 * an invitation string) or [invitationPassword] (typed) the form registers a new account instead (19 item AQ).
 */
class ExchangeSignInRequest(
    val endpoint: ExchangeEndpoint,
    val login: String,
    val secret: String,
    val pairingCode: Boolean,
    val invitation: String? = null,
    val invitationPassword: String? = null,
    val stringPin: String? = null,
) {
    val registers: Boolean get() = invitation != null || invitationPassword != null

    override fun toString(): String = "ExchangeSignInRequest(pairingCode=$pairingCode, registers=$registers)"
}

sealed interface ExchangeSignInState {
    data object Idle : ExchangeSignInState
    data object InProgress : ExchangeSignInState
    data class Failed(val diagnosis: ExchangeDiagnosis) : ExchangeSignInState

    /** The user must see [presented] and accept it before the entry pins it (amendment D). */
    data class NeedsTrust(
        val request: ExchangeSignInRequest,
        val presented: String,
        val pinned: String?,
    ) : ExchangeSignInState

    /**
     * A connection string named [expected] on a first contact, and the server presented [presented] instead
     * (contract DEVICE-EXCHANGE 5.5 "Trust"): refused with both fingerprints shown and no option to pin.
     */
    data class CertificateRefused(
        val expected: String,
        val presented: String,
    ) : ExchangeSignInState

    /**
     * Sign-in or registration succeeded. [askRemoteControl] flags the one-time REMOTE-CONTROL 0.15 rule 8 prompt
     * so the caller confirms the account first and asks about external control second.
     */
    data class Done(
        val endpoint: ExchangeEndpoint,
        val registered: Boolean = false,
        val login: String = "",
        val askRemoteControl: Boolean = false,
    ) : ExchangeSignInState {
        val entryIdentity: String
            get() = endpoint.host.lowercase(Locale.ROOT) + ":" + endpoint.port + "/" + login.lowercase(Locale.ROOT)
    }
}

/** Account-ready confirmation card shown at the top of My devices after an external sign-in or registration. */
data class ExchangePostSignInBanner(
    val endpoint: String,
    val identity: String,
    val registered: Boolean,
)

/** A password change or an account deletion asked from its own dialog, which stays open until it ends. */
sealed interface ExchangeAccountActionState {
    data object Idle : ExchangeAccountActionState
    data object InProgress : ExchangeAccountActionState
    data class Failed(val diagnosis: ExchangeDiagnosis) : ExchangeAccountActionState
    data class Done(val message: MyDevicesMessage) : ExchangeAccountActionState
}

/** What the sign-in form does with one piece of intake text or file content (S4155). */
sealed interface ExchangeIntakeOutcome {
    /** A server string was read; the form shows it, and the password stays for the user to type. */
    data class Filled(val value: ExchangeConnectionString) : ExchangeIntakeOutcome

    /** Anything else is one message: [text] is the single refusal or the update-app notice. */
    data class Refused(@StringRes val text: Int) : ExchangeIntakeOutcome
}

/** An issued one-time pairing code with parsed local-formatting expiry; the code itself is omitted from logs. */
data class ExchangePairingCodeDisplay(
    val code: String,
    val expiresAtMs: Long?,
    val rawExpiresAt: String?,
) {
    override fun toString(): String = "ExchangePairingCodeDisplay(expiresAtMs=$expiresAtMs)"
}

/** The device list of the server card the user opened. */
sealed interface ExchangeDevicesState {
    data object Closed : ExchangeDevicesState
    data object Loading : ExchangeDevicesState
    data class Loaded(
        val entry: DeviceExchangeAccountEntry,
        val devices: List<SftpRendezvousDevice>,
        /** The table row each device's line shows in place of its details (27 item DR); absent for none. */
        val notices: Map<String, ExchangeMessage> = emptyMap(),
    ) : ExchangeDevicesState
    data class Failed(val diagnosis: ExchangeDiagnosis) : ExchangeDevicesState
}

// Adding remoteControl puts this existing 9-parameter ViewModel constructor at the detekt threshold of 10.
@Suppress("LongParameterList")
@HiltViewModel
class MyDevicesViewModel @Inject constructor(
    private val accounts: ManageExchangeAccountsUseCase,
    private val producer: ManageExchangeProducerUseCase,
    private val connectWatchToEntry: ConnectWatchToExchangeEntryUseCase,
    private val diagnose: DiagnoseExchangeFailureUseCase,
    private val dispatchIntakeText: DispatchIntakeTextUseCase,
    private val saveStandardSettingsUseCase: SaveStandardSettingsUseCase,
    private val applyStandardSettingsUseCase: ApplyStandardSettingsUseCase,
    private val resolveStandardSettingsSeal: ResolveStandardSettingsSealUseCase,
    private val remoteControl: ManageRemoteControlUseCase,
    private val observeServerStatus: ObserveExchangeServerStatusUseCase,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {

    private val statuses = MutableStateFlow<Map<String, ExchangeServerStatus>>(emptyMap())
    private val offlineFailures = mutableMapOf<String, ExchangeLocalFailure>()
    private val refreshJobs = mutableMapOf<String, Job>()
    private var devicesJob: Job? = null
    private val messageChannel = Channel<MyDevicesMessage>(Channel.BUFFERED)
    private val failureChannel = Channel<ExchangeDiagnosis>(Channel.BUFFERED)
    private val signInState = MutableStateFlow<ExchangeSignInState>(ExchangeSignInState.Idle)
    private val devicesState = MutableStateFlow<ExchangeDevicesState>(ExchangeDevicesState.Closed)
    private val pairingState = MutableStateFlow<ExchangePairingCodeDisplay?>(null)
    private val accountActionState = MutableStateFlow<ExchangeAccountActionState>(ExchangeAccountActionState.Idle)
    private val postSignInBannerState = MutableStateFlow<ExchangePostSignInBanner?>(null)
    private val pendingRemoteControlPromptState = MutableStateFlow(false)
    private var postSignInInitialized = false
    private var remoteControlPromptShown = false
    private var lastFailureEntryValue: DeviceExchangeAccountEntry? = null

    val lastFailureEntry: DeviceExchangeAccountEntry?
        get() = lastFailureEntryValue

    val cards: StateFlow<List<ExchangeServerCard>> = combine(accounts.entries, statuses) { entries, known ->
        entries.map { entry -> ExchangeServerCard(entry, known[entry.identity] ?: ExchangeServerStatus.Checking) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())

    val messages: Flow<MyDevicesMessage> = messageChannel.receiveAsFlow()

    /** Failures of the screen that used to be toasts: each opens the failure dialog with its walk. */
    val failures: Flow<ExchangeDiagnosis> = failureChannel.receiveAsFlow()
    val signIn: StateFlow<ExchangeSignInState> = signInState.asStateFlow()
    val devices: StateFlow<ExchangeDevicesState> = devicesState.asStateFlow()
    val pairingCode: StateFlow<ExchangePairingCodeDisplay?> = pairingState.asStateFlow()
    val accountAction: StateFlow<ExchangeAccountActionState> = accountActionState.asStateFlow()
    val postSignInBanner: StateFlow<ExchangePostSignInBanner?> = postSignInBannerState.asStateFlow()
    val pendingRemoteControlPrompt: StateFlow<Boolean> = pendingRemoteControlPromptState.asStateFlow()

    /**
     * Collect while "My devices" is visible (`STARTED`) so open cards follow live stream drops, recoveries, and
     * network changes without displacing active control streams or polling in the background.
     */
    val liveStatusSync: Flow<Unit> = channelFlow {
        observeServerStatus.wakeReconnect()
        var latestManaged: Map<String, ExchangeStreamHealth> = emptyMap()
        var seenConnectivity = false
        var lastOnline = true
        var lastReconnect = 0L
        launch {
            observeServerStatus.observeLive().collect { snapshot ->
                latestManaged = snapshot.streamHealth
                applyLiveSnapshotToStatuses(
                    snapshot = snapshot,
                    statuses = statuses,
                    offlineFailures = offlineFailures,
                    refreshJobs = refreshJobs,
                    entriesProvider = { accounts.entries.first() },
                    refresh = { entry -> refreshStatus(entry, showChecking = false) },
                )
                val netChanged = seenConnectivity &&
                    (snapshot.internetAvailable != lastOnline || snapshot.reconnectSignal != lastReconnect)
                seenConnectivity = true
                lastOnline = snapshot.internetAvailable
                lastReconnect = snapshot.reconnectSignal
                if (netChanged) {
                    refreshUnmanagedEntries(
                        managed = latestManaged,
                        entries = accounts.entries.first(),
                        refreshJobs = refreshJobs,
                        refresh = { entry -> refreshStatus(entry, showChecking = false) },
                    )
                }
            }
        }
        launch {
            while (true) {
                delay(UNMANAGED_POLL_INTERVAL_MS)
                refreshUnmanagedEntries(
                    managed = latestManaged,
                    entries = accounts.entries.first(),
                    refreshJobs = refreshJobs,
                    refresh = { entry -> refreshStatus(entry, showChecking = false) },
                )
            }
        }
    }

    init {
        viewModelScope.launch {
            accounts.entries.collect { entries ->
                entries.filter { it.identity !in statuses.value }.forEach { entry ->
                    seedOrRefreshStatus(
                        entry = entry,
                        observeServerStatus = observeServerStatus,
                        statuses = statuses,
                        offlineFailures = offlineFailures,
                        refresh = { refreshStatus(it) },
                    )
                }
            }
        }
        viewModelScope.launch {
            combine(producer.outgoing, producer.tunnelState, ::Pair).collect { (outgoing, tunnel) ->
                if (outgoing == null) return@collect
                val refusal = when (tunnel) {
                    SftpTunnelState.CertificateChanged ->
                        ExchangeServerStatus.Failed(ExchangeMessage.CERTIFICATE_CHANGED)
                    is SftpTunnelState.Refused ->
                        ExchangeServerStatus.Failed(ExchangeMessage.ofWire(tunnel.reason))
                    else -> null
                }
                if (refusal != null) {
                    statuses.update { it + (outgoing.identity to refusal) }
                }
            }
        }
    }

    /** Re-checks every known server card so certificate changes or refusals show without opening the card. */
    fun refreshStatuses() {
        observeServerStatus.wakeReconnect()
        viewModelScope.launch {
            accounts.entries.first().forEach { entry ->
                val liveDir = observeServerStatus.currentLiveDirectory(entry.identity)
                if (liveDir != null) {
                    offlineFailures.remove(entry.identity)
                    statuses.update { it + (entry.identity to ExchangeServerStatus.Online(liveDir.devices.size)) }
                } else {
                    refreshStatus(entry, showChecking = statuses.value[entry.identity] == null)
                }
            }
        }
    }

    /** Opens the shared connection check ladder for an unreachable server card (DEVICE-EXCHANGE 25 items CY-DA). */
    fun showUnreachableChecks(entry: DeviceExchangeAccountEntry) {
        val failure = offlineFailures[entry.identity]
        val diagnosis = if (failure != null) {
            diagnose.fromLocal(failure, entry.host)
        } else {
            diagnose(ExchangeMessage.UNREACHABLE_SERVER, entry.host)
        }
        lastFailureEntryValue = entry
        failureChannel.trySend(diagnosis)
    }

    fun parseAddress(text: String): ExchangeEndpoint? = accounts.parseAddress(text)

    fun isValidLogin(login: String): Boolean = accounts.isValidLogin(login)

    fun connectionString(entry: DeviceExchangeAccountEntry): String? = accounts.connectionString(entry)

    fun announcedEndpoint(entry: DeviceExchangeAccountEntry): ExchangeEndpoint? = accounts.announcedEndpoint(entry)

    /** S4536: Save as STANDARD - this device's [groups] go to [entry]'s server as the shared profile. */
    suspend fun saveStandardSettings(
        entry: DeviceExchangeAccountEntry,
        groups: Set<String>,
    ): ExchangeSettingsSaveResult = saveStandardSettingsUseCase(entry, groups)

    /** S4536: Read STANDARD - [entry]'s server profile is applied to this device for [groups] only. */
    suspend fun readStandardSettings(
        entry: DeviceExchangeAccountEntry,
        groups: Set<String>,
    ): ExchangeSettingsGetResult = applyStandardSettingsUseCase(entry, groups)

    /** Whether Save as STANDARD seals for [entry] (1.28 item GY); the dialog words its disclosure by it. */
    suspend fun standardSettingsSealed(entry: DeviceExchangeAccountEntry): Boolean =
        resolveStandardSettingsSeal(entry)

    fun intakeText(text: String): ExchangeIntakeOutcome = when (val kind = dispatchIntakeText.dispatch(text)) {
        is IntakeTextDispatch.ExchangeString -> ExchangeIntakeOutcome.Filled(kind.value)
        is IntakeTextDispatch.NewerExchangeMajor -> formatUnsupported(kind.major)
        else -> ExchangeIntakeOutcome.Refused(R.string.exchange_signin_refused)
    }

    fun intakeFile(result: ExchangeConnectionStringResult): ExchangeIntakeOutcome = when (result) {
        is ExchangeConnectionStringResult.Read -> ExchangeIntakeOutcome.Filled(result.value)
        is ExchangeConnectionStringResult.NewerMajor -> formatUnsupported(result.major)
        is ExchangeConnectionStringResult.Refused -> ExchangeIntakeOutcome.Refused(R.string.exchange_signin_refused)
    }

    private fun formatUnsupported(major: Int): ExchangeIntakeOutcome {
        Timber.i("DEVICE-EXCHANGE: connection string major %d refused as format-unsupported", major)
        return ExchangeIntakeOutcome.Refused(ExchangeMessageText.what(ExchangeMessage.FORMAT_UNSUPPORTED))
    }

    suspend fun readConnectionFile(
        contentResolver: ContentResolver,
        uri: Uri,
    ): ExchangeConnectionStringResult = withContext(ioDispatcher) {
        try {
            contentResolver.openInputStream(uri)?.use(ExchangeConnectionStringCodec::readFile)
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        } ?: ExchangeConnectionStringResult.Refused(ExchangeConnectionStringRefusal.NOT_A_STRING)
    }

    fun signIn(request: ExchangeSignInRequest, acceptedPin: String? = null) {
        val pin = acceptedPin ?: request.stringPin
        val pinFromString = acceptedPin == null && request.stringPin != null
        signInState.value = ExchangeSignInState.InProgress
        viewModelScope.launch {
            val result = if (request.registers) {
                accounts.register(
                    request.endpoint,
                    request.login,
                    request.secret,
                    request.invitation,
                    request.invitationPassword,
                    pin,
                    pinFromString,
                )
            } else {
                accounts.signIn(
                    request.endpoint,
                    request.login,
                    request.secret,
                    request.pairingCode,
                    pin,
                    pinFromString,
                )
            }
            Timber.d("My devices sign-in result: %s registers=%s", result.javaClass.simpleName, request.registers)
            // A card refused as signed-out, revoked, or cert-changed keeps its status until re-read with fresh pin.
            if (result is DeviceExchangeEnrollResult.Enrolled) {
                val failedIdentities = statuses.value.filterValues { it is ExchangeServerStatus.Failed }.keys
                if (failedIdentities.isNotEmpty()) {
                    accounts.entries.first()
                        .filter { it.identity in failedIdentities }
                        .forEach { refreshStatus(it) }
                }
            }
            signInState.value = when (result) {
                is DeviceExchangeEnrollResult.Enrolled -> {
                    val shouldAsk = !remoteControl.firstSignInPrompted.first() &&
                        !remoteControl.listening.first() &&
                        result.welcome.accountKind != DeviceExchangeAccountEntry.ACCOUNT_KIND_GUEST &&
                        DeviceExchangeAccountEntry.carriesCommands(result.welcome.features)
                    ExchangeSignInState.Done(
                        endpoint = request.endpoint,
                        registered = request.registers,
                        login = request.login,
                        askRemoteControl = shouldAsk,
                    )
                }
                is DeviceExchangeEnrollResult.CertificateUntrusted ->
                    ExchangeSignInState.NeedsTrust(request, result.presented, pinned = null)
                is DeviceExchangeEnrollResult.CertificateChanged ->
                    ExchangeSignInState.NeedsTrust(request, result.presented, result.pinned)
                is DeviceExchangeEnrollResult.CertificateNotNamed ->
                    ExchangeSignInState.CertificateRefused(result.expected, result.presented)
                is DeviceExchangeEnrollResult.Refused -> ExchangeSignInState.Failed(
                    diagnose(
                        ExchangeMessage.ofWire(result.reason, oneTimeCode = request.pairingCode),
                        request.endpoint.host,
                    )
                )
                is DeviceExchangeEnrollResult.Unreachable ->
                    ExchangeSignInState.Failed(diagnose.fromCause(result.cause, request.endpoint.host))
                is DeviceExchangeEnrollResult.NoAnswer ->
                    ExchangeSignInState.Failed(diagnose(ExchangeMessage.UNANSWERED, request.endpoint.host))
            }
        }
    }

    fun resetSignIn() {
        signInState.value = ExchangeSignInState.Idle
    }

    fun initPostSignIn(endpoint: String, identity: String, registered: Boolean, askRemoteControl: Boolean) {
        if (postSignInInitialized) return
        postSignInInitialized = true
        postSignInBannerState.value = ExchangePostSignInBanner(endpoint, identity, registered)
        if (askRemoteControl) {
            showRemoteControlPrompt()
        }
    }

    fun showRemoteControlPrompt() {
        if (remoteControlPromptShown) return
        remoteControlPromptShown = true
        pendingRemoteControlPromptState.value = true
        // Record exposure up front so leaving via Back or Home counts as Not now (REMOTE-CONTROL 0.15 rule 8).
        viewModelScope.launch { remoteControl.declineFirstSignInPrompt() }
    }

    fun acceptFirstSignInRemoteControl() {
        if (!pendingRemoteControlPromptState.value) return
        pendingRemoteControlPromptState.value = false
        viewModelScope.launch { remoteControl.enableWithCurrentDevices() }
    }

    fun declineFirstSignInRemoteControl() {
        if (!pendingRemoteControlPromptState.value) return
        pendingRemoteControlPromptState.value = false
        viewModelScope.launch { remoteControl.declineFirstSignInPrompt() }
    }

    /** The held address, pin and login that refill the sign-in form after `signed-out` (19 item AT). */
    fun signInAgainString(entry: DeviceExchangeAccountEntry): String? = accounts.signInAgainString(entry)

    fun changePassword(entry: DeviceExchangeAccountEntry, oldPassword: String, newPassword: String) {
        accountActionState.value = ExchangeAccountActionState.InProgress
        viewModelScope.launch {
            accountActionState.value = when (val call = accounts.changePassword(entry, oldPassword, newPassword)) {
                is ExchangeServerCall.Done -> {
                    refreshStatus(entry)
                    ExchangeAccountActionState.Done(MyDevicesMessage(R.string.exchange_password_done))
                }
                else -> ExchangeAccountActionState.Failed(callFailure(call, entry))
            }
        }
    }

    fun deleteAccount(entry: DeviceExchangeAccountEntry, password: String) {
        accountActionState.value = ExchangeAccountActionState.InProgress
        viewModelScope.launch {
            accountActionState.value = when (val call = accounts.deleteAccount(entry, password)) {
                is ExchangeServerCall.Done -> {
                    refreshJobs.remove(entry.identity)?.cancel()
                    offlineFailures.remove(entry.identity)
                    statuses.update { it - entry.identity }
                    ExchangeAccountActionState.Done(MyDevicesMessage(R.string.exchange_delete_done))
                }
                else -> ExchangeAccountActionState.Failed(callFailure(call, entry))
            }
        }
    }

    fun resetAccountAction() {
        accountActionState.value = ExchangeAccountActionState.Idle
    }

    fun openDevices(entry: DeviceExchangeAccountEntry) {
        devicesJob?.cancel()
        devicesState.value = ExchangeDevicesState.Loading
        pairingState.value = null
        devicesJob = viewModelScope.launch {
            observeServerStatus.observeDirectory(entry).collect { call ->
                devicesState.value = when (call) {
                    is ExchangeServerCall.Done -> buildLoadedDevicesState(entry, call.value.devices)
                    is ExchangeServerCall.Refused, is ExchangeServerCall.Unreachable ->
                        ExchangeDevicesState.Failed(callFailure(call, entry))
                }
            }
        }
    }

    fun closeDevices() {
        devicesJob?.cancel()
        devicesJob = null
        devicesState.value = ExchangeDevicesState.Closed
        pairingState.value = null
    }

    fun revokeDevice(entry: DeviceExchangeAccountEntry, device: SftpRendezvousDevice) {
        viewModelScope.launch {
            when (val call = accounts.revokeDevice(entry, device.deviceId)) {
                is ExchangeServerCall.Done -> {
                    post(MyDevicesMessage(R.string.exchange_devices_revoked))
                    var updatedCount: Int? = null
                    devicesState.update { state ->
                        if (state is ExchangeDevicesState.Loaded) {
                            val remaining = state.devices.filterNot { it.deviceId == device.deviceId }
                            updatedCount = remaining.size
                            state.copy(devices = remaining)
                        } else {
                            state
                        }
                    }
                    updatedCount?.let { count ->
                        statuses.update { it + (entry.identity to ExchangeServerStatus.Online(count)) }
                    } ?: refreshStatus(entry)
                }
                else -> {
                    lastFailureEntryValue = entry
                    failureChannel.trySend(callFailure(call, entry))
                }
            }
        }
    }

    fun issuePairingCode(entry: DeviceExchangeAccountEntry) {
        viewModelScope.launch {
            pairingState.value = when (val call = accounts.issuePairingCode(entry)) {
                is ExchangeServerCall.Done -> ExchangePairingCodeDisplay(
                    code = call.value.code,
                    expiresAtMs = ExchangeTimeFormatter.parseIsoInstantMs(call.value.expiresAt),
                    rawExpiresAt = call.value.expiresAt,
                )
                else -> {
                    lastFailureEntryValue = entry
                    failureChannel.trySend(callFailure(call, entry))
                    null
                }
            }
        }
    }

    fun changeAddress(entry: DeviceExchangeAccountEntry, endpoint: ExchangeEndpoint) {
        viewModelScope.launch {
            val message = when (val change = accounts.changeAddress(entry, endpoint)) {
                is DeviceExchangeAddressChange.Changed -> {
                    refreshStatus(change.entry)
                    MyDevicesMessage(R.string.exchange_devices_edit_done)
                }
                DeviceExchangeAddressChange.IdentityTaken ->
                    MyDevicesMessage(R.string.exchange_devices_edit_identity_taken, staysOnScreen = true)
                DeviceExchangeAddressChange.TokenNotMoved ->
                    MyDevicesMessage(R.string.exchange_devices_edit_token_not_moved, staysOnScreen = true)
            }
            post(message)
        }
    }

    fun makeOutgoing(entry: DeviceExchangeAccountEntry) {
        viewModelScope.launch {
            val left = producer.makeOutgoing(entry)
            post(MyDevicesMessage(R.string.exchange_devices_outgoing_done, listOf(entry.host)))
            if (left == ExchangeProducerLeave.LEFT_LOCALLY) {
                post(MyDevicesMessage(R.string.exchange_devices_left_locally, staysOnScreen = true))
            }
        }
    }

    fun setAutoAttach(entry: DeviceExchangeAccountEntry, enabled: Boolean) {
        viewModelScope.launch { accounts.setAutoAttach(entry, enabled) }
    }

    fun setSyncNotes(entry: DeviceExchangeAccountEntry, enabled: Boolean) {
        viewModelScope.launch { accounts.setSyncNotes(entry, enabled) }
    }

    fun remove(entry: DeviceExchangeAccountEntry) {
        viewModelScope.launch {
            val message = when (accounts.remove(entry)) {
                DeviceExchangeRemoval.REVOKED -> MyDevicesMessage(R.string.exchange_devices_removed)
                DeviceExchangeRemoval.FORGOTTEN_LOCALLY ->
                    MyDevicesMessage(R.string.exchange_devices_removed_locally, staysOnScreen = true)
            }
            refreshJobs.remove(entry.identity)?.cancel()
            offlineFailures.remove(entry.identity)
            statuses.update { it - entry.identity }
            post(message)
        }
    }

    fun connectWatch(entry: DeviceExchangeAccountEntry) {
        post(MyDevicesMessage(R.string.exchange_devices_watch_progress, isProgress = true))
        viewModelScope.launch {
            val outcome = connectWatchToEntry(entry)
            if (outcome == WatchExchangeHandoverOutcome.Enrolled) {
                refreshStatus(entry)
            }
            post(watchMessage(outcome))
        }
    }

    private fun refreshStatus(entry: DeviceExchangeAccountEntry, showChecking: Boolean = true) {
        refreshJobs.remove(entry.identity)?.cancel()
        if (showChecking) {
            statuses.update { it + (entry.identity to ExchangeServerStatus.Checking) }
        }
        refreshJobs[entry.identity] = viewModelScope.launch {
            val call = accounts.directory(entry)
            val status = when (call) {
                is ExchangeServerCall.Done -> {
                    offlineFailures.remove(entry.identity)
                    ExchangeServerStatus.Online(call.value.devices.size)
                }
                is ExchangeServerCall.Unreachable -> {
                    if (call.failure.message == ExchangeMessage.CERTIFICATE_CHANGED) {
                        offlineFailures.remove(entry.identity)
                    } else {
                        offlineFailures[entry.identity] = call.failure
                    }
                    ExchangeServerStatus.fromFailure(call) ?: ExchangeServerStatus.Offline
                }
                is ExchangeServerCall.Refused -> {
                    offlineFailures.remove(entry.identity)
                    ExchangeServerStatus.fromFailure(call) ?: ExchangeServerStatus.Offline
                }
            }
            statuses.update { it + (entry.identity to status) }
        }
    }

    private suspend fun buildLoadedDevicesState(
        entry: DeviceExchangeAccountEntry,
        devices: List<SftpRendezvousDevice>,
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

    private fun callFailure(call: ExchangeServerCall<*>, entry: DeviceExchangeAccountEntry): ExchangeDiagnosis {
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

    private fun watchMessage(outcome: WatchExchangeHandoverOutcome): MyDevicesMessage = when (outcome) {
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

    private fun post(message: MyDevicesMessage) {
        messageChannel.trySend(message)
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        const val UNMANAGED_POLL_INTERVAL_MS = 20_000L
    }
}

private fun watchDialogMessage(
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

private fun reasonText(reason: String) =
    MyDevicesMessage(ExchangeMessageText.what(ExchangeMessageText.ofHandoverReason(reason)))

private fun seedOrRefreshStatus(
    entry: DeviceExchangeAccountEntry,
    observeServerStatus: ObserveExchangeServerStatusUseCase,
    statuses: MutableStateFlow<Map<String, ExchangeServerStatus>>,
    offlineFailures: MutableMap<String, ExchangeLocalFailure>,
    refresh: (DeviceExchangeAccountEntry) -> Unit,
) {
    val liveDir = observeServerStatus.currentLiveDirectory(entry.identity)
    if (liveDir != null) {
        offlineFailures.remove(entry.identity)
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

private suspend fun applyLiveSnapshotToStatuses(
    snapshot: ExchangeLiveStatusSnapshot,
    statuses: MutableStateFlow<Map<String, ExchangeServerStatus>>,
    offlineFailures: MutableMap<String, ExchangeLocalFailure>,
    refreshJobs: MutableMap<String, Job>,
    entriesProvider: suspend () -> List<DeviceExchangeAccountEntry>,
    refresh: (DeviceExchangeAccountEntry) -> Unit,
) {
    val td = snapshot.tunnelDirectory
    if (td?.directory != null) {
        refreshJobs.remove(td.identity)?.cancel()
        offlineFailures.remove(td.identity)
        statuses.update { it + (td.identity to ExchangeServerStatus.Online(td.directory.devices.size)) }
    }
    snapshot.streamHealth.forEach { (identity, health) ->
        when (health) {
            is ExchangeStreamHealth.Unreachable -> {
                refreshJobs.remove(identity)?.cancel()
                health.failure?.let { offlineFailures[identity] = it }
                statuses.update { it + (identity to ExchangeServerStatus.Offline) }
            }
            ExchangeStreamHealth.CertificateChanged -> {
                refreshJobs.remove(identity)?.cancel()
                offlineFailures.remove(identity)
                val failed = ExchangeServerStatus.Failed(ExchangeMessage.CERTIFICATE_CHANGED)
                statuses.update { it + (identity to failed) }
            }
            is ExchangeStreamHealth.Refused -> {
                refreshJobs.remove(identity)?.cancel()
                offlineFailures.remove(identity)
                val failed = ExchangeServerStatus.Failed(ExchangeMessage.ofWire(health.reason))
                statuses.update { it + (identity to failed) }
            }
            ExchangeStreamHealth.SessionReplaced -> {
                refreshJobs.remove(identity)?.cancel()
                offlineFailures.remove(identity)
                val failed = ExchangeServerStatus.Failed(ExchangeMessage.SESSION_REPLACED)
                statuses.update { it + (identity to failed) }
            }
            ExchangeStreamHealth.Connected -> {
                offlineFailures.remove(identity)
                val handledByTunnel = td?.identity == identity
                if (!handledByTunnel &&
                    statuses.value[identity] !is ExchangeServerStatus.Online &&
                    refreshJobs[identity]?.isActive != true
                ) {
                    entriesProvider().firstOrNull { it.identity == identity }?.let(refresh)
                }
            }
        }
    }
}

private fun refreshUnmanagedEntries(
    managed: Map<String, ExchangeStreamHealth>,
    entries: List<DeviceExchangeAccountEntry>,
    refreshJobs: MutableMap<String, Job>,
    refresh: (DeviceExchangeAccountEntry) -> Unit,
) {
    entries.forEach { entry ->
        if (entry.identity !in managed && refreshJobs[entry.identity]?.isActive != true) {
            refresh(entry)
        }
    }
}
