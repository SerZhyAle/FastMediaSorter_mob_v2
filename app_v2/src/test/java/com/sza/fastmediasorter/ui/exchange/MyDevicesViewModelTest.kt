package com.sza.fastmediasorter.ui.exchange

import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.remote.sftp.anywhere.TunnelDirectory
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangeAddressChange
import com.sza.fastmediasorter.domain.model.DeviceExchangeEnrollResult
import com.sza.fastmediasorter.domain.model.DeviceExchangeInvitation
import com.sza.fastmediasorter.domain.model.DeviceExchangePairingCode
import com.sza.fastmediasorter.domain.model.DeviceExchangeRemoval
import com.sza.fastmediasorter.domain.model.DeviceExchangeWelcome
import com.sza.fastmediasorter.domain.model.ExchangeCheckStep
import com.sza.fastmediasorter.domain.model.ExchangeDiagnosis
import com.sza.fastmediasorter.domain.model.ExchangeEndpoint
import com.sza.fastmediasorter.domain.model.ExchangeLocalFailure
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.model.ExchangeServerCall
import com.sza.fastmediasorter.domain.model.ExchangeStreamHealth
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
import com.sza.fastmediasorter.testing.MainDispatcherRule
import com.sza.fastmediasorter.ui.exchange.helpers.MyDevicesDialogManager
import io.mockk.MockKMatcherScope
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MyDevicesViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val entries = MutableStateFlow<List<DeviceExchangeAccountEntry>>(emptyList())
    private val outgoingEntry = MutableStateFlow<DeviceExchangeAccountEntry?>(null)
    private val tunnelState = MutableStateFlow<SftpTunnelState>(SftpTunnelState.Off)
    private val liveStatus = MutableStateFlow(
        ExchangeLiveStatusSnapshot(
            streamHealth = emptyMap(),
            tunnelDirectory = null,
            internetAvailable = true,
            reconnectSignal = 0L,
        )
    )
    private val accounts = mockk<ManageExchangeAccountsUseCase> {
        every { entries } returns this@MyDevicesViewModelTest.entries
    }
    private val producer = mockk<ManageExchangeProducerUseCase>(relaxed = true) {
        every { outgoing } returns outgoingEntry
        every { tunnelState } returns this@MyDevicesViewModelTest.tunnelState
    }
    private val connectWatchToEntry = mockk<ConnectWatchToExchangeEntryUseCase>(relaxed = true)
    private val diagnose = mockk<DiagnoseExchangeFailureUseCase>(relaxed = true)
    private val dispatchIntakeText = mockk<DispatchIntakeTextUseCase>(relaxed = true)
    private val saveStandardSettings = mockk<SaveStandardSettingsUseCase>(relaxed = true)
    private val applyStandardSettings = mockk<ApplyStandardSettingsUseCase>(relaxed = true)
    private val resolveStandardSettingsSeal = mockk<ResolveStandardSettingsSealUseCase>(relaxed = true)
    private val remoteControl = mockk<ManageRemoteControlUseCase>(relaxed = true) {
        every { firstSignInPrompted } returns flowOf(true)
        every { listening } returns flowOf(false)
    }
    private val observeServerStatus = mockk<ObserveExchangeServerStatusUseCase>(relaxed = true) {
        every { observeLive() } returns liveStatus
        every { currentLiveDirectory(any()) } returns null
        every { currentStreamHealth(any()) } returns null
    }

    private fun TestScope.createModel() = MyDevicesViewModel(
        accounts = accounts,
        producer = producer,
        connectWatchToEntry = connectWatchToEntry,
        diagnose = diagnose,
        dispatchIntakeText = dispatchIntakeText,
        saveStandardSettingsUseCase = saveStandardSettings,
        applyStandardSettingsUseCase = applyStandardSettings,
        resolveStandardSettingsSeal = resolveStandardSettingsSeal,
        remoteControl = remoteControl,
        observeServerStatus = observeServerStatus,
        ioDispatcher = StandardTestDispatcher(testScheduler),
    )

    @Test
    fun `first contact string pin mismatch emits CertificateRefused with no trust prompt`() = runTest {
        coEvery {
            accounts.signIn(SERVER, LOGIN, SECRET, false, STRING_PIN, true)
        } returns DeviceExchangeEnrollResult.CertificateNotNamed(STRING_PIN, SERVER_PIN)
        val model = createModel()
        val request = ExchangeSignInRequest(SERVER, LOGIN, SECRET, pairingCode = false, stringPin = STRING_PIN)

        model.signIn(request)
        advanceUntilIdle()

        assertEquals(ExchangeSignInState.CertificateRefused(STRING_PIN, SERVER_PIN), model.signIn.value)
        assertFalse(model.signIn.value is ExchangeSignInState.NeedsTrust)
    }

    @Test
    fun `first contact registration string pin mismatch emits CertificateRefused`() = runTest {
        coEvery {
            accounts.register(SERVER, LOGIN, SECRET, oneTimeInvitation(), STRING_PIN, true)
        } returns DeviceExchangeEnrollResult.CertificateNotNamed(STRING_PIN, SERVER_PIN)
        val model = createModel()
        val request = ExchangeSignInRequest(
            endpoint = SERVER,
            login = LOGIN,
            secret = SECRET,
            pairingCode = false,
            invitation = INVITATION,
            stringPin = STRING_PIN,
        )

        model.signIn(request)
        advanceUntilIdle()

        assertEquals(ExchangeSignInState.CertificateRefused(STRING_PIN, SERVER_PIN), model.signIn.value)
    }

    @Test
    fun `held entry pin change emits NeedsTrust and explicit trust confirms with pinFromString false`() = runTest {
        coEvery {
            accounts.signIn(SERVER, LOGIN, SECRET, false, STRING_PIN, true)
        } returns DeviceExchangeEnrollResult.CertificateChanged(HELD_PIN, SERVER_PIN)
        coEvery {
            accounts.signIn(SERVER, LOGIN, SECRET, false, SERVER_PIN, false)
        } returns DeviceExchangeEnrollResult.Enrolled(
            DeviceExchangeWelcome(LOGIN, null, null, emptyList(), null)
        )
        val model = createModel()
        val request = ExchangeSignInRequest(SERVER, LOGIN, SECRET, pairingCode = false, stringPin = STRING_PIN)

        model.signIn(request)
        advanceUntilIdle()

        assertEquals(ExchangeSignInState.NeedsTrust(request, SERVER_PIN, HELD_PIN), model.signIn.value)

        model.signIn(request, acceptedPin = SERVER_PIN)
        advanceUntilIdle()

        coVerify(exactly = 1) { accounts.signIn(SERVER, LOGIN, SECRET, false, SERVER_PIN, false) }
        assertEquals(
            ExchangeSignInState.Done(SERVER, registered = false, login = LOGIN, askRemoteControl = false),
            model.signIn.value,
        )
    }

    @Test
    fun `first non-guest command-capable registration emits Done with askRemoteControl true`() = runTest {
        every { remoteControl.firstSignInPrompted } returns flowOf(false)
        every { remoteControl.listening } returns flowOf(false)
        coEvery {
            accounts.register(SERVER, LOGIN, SECRET, oneTimeInvitation(), STRING_PIN, true)
        } returns DeviceExchangeEnrollResult.Enrolled(
            DeviceExchangeWelcome(
                LOGIN,
                null,
                null,
                COMMAND_FEATURES,
                serverVersion = null,
                accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
            )
        )
        val model = createModel()
        val request = ExchangeSignInRequest(
            endpoint = SERVER,
            login = LOGIN,
            secret = SECRET,
            pairingCode = false,
            invitation = INVITATION,
            stringPin = STRING_PIN,
        )

        model.signIn(request)
        advanceUntilIdle()

        assertEquals(
            ExchangeSignInState.Done(SERVER, registered = true, login = LOGIN, askRemoteControl = true),
            model.signIn.value,
        )
    }

    @Test
    fun `first guest sign-in emits Done with askRemoteControl false`() = runTest {
        every { remoteControl.firstSignInPrompted } returns flowOf(false)
        every { remoteControl.listening } returns flowOf(false)
        coEvery {
            accounts.signIn(SERVER, LOGIN, SECRET, false, STRING_PIN, true)
        } returns DeviceExchangeEnrollResult.Enrolled(
            DeviceExchangeWelcome(
                LOGIN,
                null,
                null,
                COMMAND_FEATURES,
                serverVersion = null,
                accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_GUEST,
            )
        )
        val model = createModel()
        val request = ExchangeSignInRequest(SERVER, LOGIN, SECRET, pairingCode = false, stringPin = STRING_PIN)

        model.signIn(request)
        advanceUntilIdle()

        assertEquals(
            ExchangeSignInState.Done(SERVER, registered = false, login = LOGIN, askRemoteControl = false),
            model.signIn.value,
        )
    }

    @Test
    fun `initPostSignIn sets banner, shows remote control prompt once, and records exposure`() = runTest {
        val model = createModel()
        val identity = "exchange.example.org:8443/$LOGIN"

        model.initPostSignIn(SERVER.toString(), identity, registered = true, askRemoteControl = true)
        advanceUntilIdle()

        assertEquals(
            ExchangePostSignInBanner(SERVER.toString(), identity, registered = true),
            model.postSignInBanner.value,
        )
        assertTrue(model.pendingRemoteControlPrompt.value)
        coVerify(exactly = 1) { remoteControl.declineFirstSignInPrompt() }

        model.acceptFirstSignInRemoteControl()
        advanceUntilIdle()

        assertFalse(model.pendingRemoteControlPrompt.value)
        coVerify(exactly = 1) { remoteControl.enableWithCurrentDevices() }
    }

    @Test
    fun `declineFirstSignInRemoteControl clears pending prompt`() = runTest {
        val model = createModel()

        model.showRemoteControlPrompt()
        advanceUntilIdle()
        assertTrue(model.pendingRemoteControlPrompt.value)

        model.declineFirstSignInRemoteControl()
        advanceUntilIdle()
        assertFalse(model.pendingRemoteControlPrompt.value)
        coVerify(atLeast = 1) { remoteControl.declineFirstSignInPrompt() }

        model.showRemoteControlPrompt()
        advanceUntilIdle()
        assertFalse(model.pendingRemoteControlPrompt.value)
    }

    @Test
    fun `requiresSignInAgain and card needsSignInAgain match signed-out, revoked, and bad-credentials only`() {
        assertTrue(ExchangeServerStatus.requiresSignInAgain(ExchangeMessage.SIGNED_OUT))
        assertTrue(ExchangeServerStatus.requiresSignInAgain(ExchangeMessage.DEVICE_REVOKED))
        assertTrue(ExchangeServerStatus.requiresSignInAgain(ExchangeMessage.BAD_CREDENTIALS))
        assertFalse(ExchangeServerStatus.requiresSignInAgain(ExchangeMessage.UNAVAILABLE))
        assertFalse(ExchangeServerStatus.requiresSignInAgain(ExchangeMessage.SERVER_OFFLINE))
        assertFalse(ExchangeServerStatus.requiresSignInAgain(ExchangeMessage.RATE_LIMITED))

        assertTrue(ExchangeServerCard(ENTRY, ExchangeServerStatus.Failed(ExchangeMessage.SIGNED_OUT)).needsSignInAgain)
        assertTrue(
            ExchangeServerCard(ENTRY, ExchangeServerStatus.Failed(ExchangeMessage.DEVICE_REVOKED)).needsSignInAgain
        )
        assertTrue(
            ExchangeServerCard(ENTRY, ExchangeServerStatus.Failed(ExchangeMessage.BAD_CREDENTIALS)).needsSignInAgain
        )
        assertFalse(ExchangeServerCard(ENTRY, ExchangeServerStatus.Online(2)).needsSignInAgain)
        assertFalse(ExchangeServerCard(ENTRY, ExchangeServerStatus.Offline).needsSignInAgain)
        assertFalse(ExchangeServerCard(ENTRY, ExchangeServerStatus.Checking).needsSignInAgain)
    }

    @Test
    fun `connectWatch with CompanionOff emits progress then closable settings dialog message`() = runTest {
        coEvery { connectWatchToEntry(ENTRY) } returns WatchExchangeHandoverOutcome.CompanionOff
        val model = createModel()

        model.connectWatch(ENTRY)
        advanceUntilIdle()

        val emitted = model.messages.take(2).toList()
        assertEquals(MyDevicesMessage(R.string.exchange_devices_watch_progress, isProgress = true), emitted[0])
        assertEquals(
            MyDevicesMessage(
                text = R.string.exchange_devices_watch_companion_off,
                staysOnScreen = true,
                action = MyDevicesMessageAction.OPEN_WEAR_SETTINGS,
                title = R.string.exchange_devices_menu_connect_watch,
            ),
            emitted[1],
        )
    }

    @Test
    fun `connectWatch with NoConnectedWatch emits closable guidance message`() = runTest {
        coEvery { connectWatchToEntry(ENTRY) } returns WatchExchangeHandoverOutcome.NoConnectedWatch
        val model = createModel()

        model.connectWatch(ENTRY)
        advanceUntilIdle()

        val emitted = model.messages.take(2).toList()
        assertEquals(
            MyDevicesMessage(
                text = R.string.exchange_devices_watch_none_guidance,
                args = listOf(MyDevicesMessage(R.string.exchange_devices_watch_none)),
                staysOnScreen = true,
                title = R.string.exchange_devices_menu_connect_watch,
            ),
            emitted[1],
        )
    }

    @Test
    fun `long MyDevices messages stay on screen while short confirmations remain toasts`() = runTest {
        coEvery { accounts.remove(ENTRY) } returnsMany listOf(
            DeviceExchangeRemoval.FORGOTTEN_LOCALLY,
            DeviceExchangeRemoval.REVOKED,
        )
        coEvery { producer.makeOutgoing(ENTRY) } returns ExchangeProducerLeave.LEFT_LOCALLY
        coEvery { accounts.changeAddress(ENTRY, SERVER) } returnsMany listOf(
            DeviceExchangeAddressChange.IdentityTaken,
            DeviceExchangeAddressChange.TokenNotMoved,
        )
        val model = createModel()

        model.remove(ENTRY)
        model.remove(ENTRY)
        model.makeOutgoing(ENTRY)
        model.changeAddress(ENTRY, SERVER)
        model.changeAddress(ENTRY, SERVER)
        advanceUntilIdle()

        val emitted = model.messages.take(6).toList()
        assertEquals(MyDevicesMessage(R.string.exchange_devices_removed_locally, staysOnScreen = true), emitted[0])
        assertEquals(MyDevicesMessage(R.string.exchange_devices_removed), emitted[1])
        assertEquals(MyDevicesMessage(R.string.exchange_devices_outgoing_done, listOf(ENTRY.host)), emitted[2])
        assertEquals(MyDevicesMessage(R.string.exchange_devices_left_locally, staysOnScreen = true), emitted[3])
        assertEquals(MyDevicesMessage(R.string.exchange_devices_edit_identity_taken, staysOnScreen = true), emitted[4])
        assertEquals(MyDevicesMessage(R.string.exchange_devices_edit_token_not_moved, staysOnScreen = true), emitted[5])
    }

    @Test
    fun `shouldShowAsDialog escalates explicit, actionable, multiline, and long messages`() {
        val short = MyDevicesMessage(R.string.exchange_devices_removed)
        assertFalse(MyDevicesDialogManager.shouldShowAsDialog(short, "Server removed"))
        assertTrue(MyDevicesDialogManager.shouldShowAsDialog(short.copy(staysOnScreen = true), "Short"))
        assertTrue(
            MyDevicesDialogManager.shouldShowAsDialog(
                short.copy(action = MyDevicesMessageAction.OPEN_WEAR_SETTINGS),
                "Short",
            )
        )
        assertTrue(MyDevicesDialogManager.shouldShowAsDialog(short, "Line one\nLine two"))
        assertTrue(
            MyDevicesDialogManager.shouldShowAsDialog(
                short,
                "Server removed on this phone. The server was not reached.",
            )
        )
    }

    @Test
    fun `issuePairingCode parses ISO expiry and keeps raw fallback for unparseable or missing expiry`() = runTest {
        coEvery { accounts.issuePairingCode(ENTRY) } returnsMany listOf(
            ExchangeServerCall.Done(DeviceExchangePairingCode("CODE-1", "2026-12-12T00:03:00Z")),
            ExchangeServerCall.Done(DeviceExchangePairingCode("CODE-2", "soon")),
            ExchangeServerCall.Done(DeviceExchangePairingCode("CODE-3", null)),
        )
        val model = createModel()

        model.issuePairingCode(ENTRY)
        advanceUntilIdle()
        val parsed = model.pairingCode.value
        assertEquals(
            ExchangePairingCodeDisplay(
                code = "CODE-1",
                expiresAtMs = java.time.Instant.parse("2026-12-12T00:03:00Z").toEpochMilli(),
                rawExpiresAt = "2026-12-12T00:03:00Z",
            ),
            parsed,
        )
        assertFalse(parsed.toString().contains("CODE-1"))

        model.issuePairingCode(ENTRY)
        advanceUntilIdle()
        assertEquals(ExchangePairingCodeDisplay("CODE-2", null, "soon"), model.pairingCode.value)

        model.issuePairingCode(ENTRY)
        advanceUntilIdle()
        assertEquals(ExchangePairingCodeDisplay("CODE-3", null, null), model.pairingCode.value)
    }

    @Test
    fun `revokeDevice updates server card deviceCount immediately`() = runTest {
        val own = sampleDevice(deviceId = "dev-1", product = "fms-android")
        val other = sampleDevice(deviceId = "dev-2", product = "fms-wear")
        val dir = DeviceExchangeDirectory(1L, listOf(own, other), emptyList(), emptyList())
        entries.value = listOf(ENTRY)
        coEvery { accounts.directory(ENTRY) } returns ExchangeServerCall.Done(dir)
        every { observeServerStatus.observeDirectory(ENTRY) } returns flowOf(ExchangeServerCall.Done(dir))
        coEvery { accounts.sealStates(ENTRY, any()) } returns emptyMap()
        coEvery { accounts.revokeDevice(ENTRY, other.deviceId) } returns ExchangeServerCall.Done(Unit)
        val model = createModel()
        val collector = backgroundScope.launch { model.cards.collect {} }

        model.openDevices(ENTRY)
        advanceUntilIdle()
        assertEquals(ExchangeServerStatus.Online(2), model.cards.value.single().status)

        model.revokeDevice(ENTRY, other)
        advanceUntilIdle()

        assertEquals(ExchangeServerStatus.Online(1), model.cards.value.single().status)
        collector.cancel()
    }

    @Test
    fun `connectWatch with Enrolled refreshes server card deviceCount`() = runTest {
        val own = sampleDevice(deviceId = "dev-1", product = "fms-android")
        val watch = sampleDevice(deviceId = "dev-2", product = "fms-wear")
        entries.value = listOf(ENTRY)
        coEvery { accounts.directory(ENTRY) } returnsMany listOf(
            ExchangeServerCall.Done(DeviceExchangeDirectory(1L, listOf(own), emptyList(), emptyList())),
            ExchangeServerCall.Done(DeviceExchangeDirectory(2L, listOf(own, watch), emptyList(), emptyList())),
        )
        coEvery { connectWatchToEntry(ENTRY) } returns WatchExchangeHandoverOutcome.Enrolled
        val model = createModel()
        val collector = backgroundScope.launch { model.cards.collect {} }

        advanceUntilIdle()
        assertEquals(ExchangeServerStatus.Online(1), model.cards.value.single().status)

        model.connectWatch(ENTRY)
        advanceUntilIdle()

        assertEquals(ExchangeServerStatus.Online(2), model.cards.value.single().status)
        collector.cancel()
    }

    @Test
    fun `directory certificate change sets card status to Failed CERTIFICATE_CHANGED`() = runTest {
        entries.value = listOf(ENTRY)
        coEvery { accounts.directory(ENTRY) } returns ExchangeServerCall.Unreachable(
            ExchangeLocalFailure(ExchangeMessage.CERTIFICATE_CHANGED)
        )
        val model = createModel()
        val collector = backgroundScope.launch { model.cards.collect {} }

        advanceUntilIdle()

        assertEquals(
            ExchangeServerStatus.Failed(ExchangeMessage.CERTIFICATE_CHANGED),
            model.cards.value.single().status,
        )
        collector.cancel()
    }

    @Test
    fun `tunnel CertificateChanged immediately flips Online outgoing server card to Failed`() = runTest {
        val own = sampleDevice(deviceId = "dev-1", product = "fms-android")
        entries.value = listOf(ENTRY)
        outgoingEntry.value = ENTRY
        coEvery { accounts.directory(ENTRY) } returns ExchangeServerCall.Done(
            DeviceExchangeDirectory(1L, listOf(own), emptyList(), emptyList())
        )
        val model = createModel()
        val collector = backgroundScope.launch { model.cards.collect {} }

        advanceUntilIdle()
        assertEquals(ExchangeServerStatus.Online(1), model.cards.value.single().status)

        tunnelState.value = SftpTunnelState.CertificateChanged
        advanceUntilIdle()

        assertEquals(
            ExchangeServerStatus.Failed(ExchangeMessage.CERTIFICATE_CHANGED),
            model.cards.value.single().status,
        )
        collector.cancel()
    }

    @Test
    fun `liveStatusSync flips Online card to Offline on stream Unreachable and back to Online via tunnelDirectory`() =
        runTest {
            val own = sampleDevice(deviceId = "dev-1", product = "fms-android")
            val dir = DeviceExchangeDirectory(1L, listOf(own), emptyList(), emptyList())
            entries.value = listOf(ENTRY)
            coEvery { accounts.directory(ENTRY) } returns ExchangeServerCall.Done(dir)
            val model = createModel()
            val cardsJob = backgroundScope.launch { model.cards.collect {} }
            val syncJob = backgroundScope.launch { model.liveStatusSync.collect {} }

            runCurrent()
            assertEquals(ExchangeServerStatus.Online(1), model.cards.value.single().status)

            liveStatus.value = liveStatus.value.copy(
                streamHealth = mapOf(
                    ENTRY.identity to ExchangeStreamHealth.Unreachable(
                        ExchangeLocalFailure(ExchangeMessage.UNREACHABLE_SERVER)
                    )
                ),
            )
            runCurrent()
            assertEquals(ExchangeServerStatus.Offline, model.cards.value.single().status)
            assertTrue(model.cards.value.single().isOffline)

            liveStatus.value = liveStatus.value.copy(
                streamHealth = mapOf(ENTRY.identity to ExchangeStreamHealth.Connected),
                tunnelDirectory = TunnelDirectory(ENTRY.identity, dir),
            )
            runCurrent()
            assertEquals(ExchangeServerStatus.Online(1), model.cards.value.single().status)
            assertFalse(model.cards.value.single().isOffline)

            syncJob.cancel()
            cardsJob.cancel()
        }

    @Test
    fun `liveStatusSync refreshes unmanaged entry on reconnectSignal and keepalive poll`() = runTest {
        val own = sampleDevice(deviceId = "dev-1", product = "fms-android")
        val dir = DeviceExchangeDirectory(1L, listOf(own), emptyList(), emptyList())
        entries.value = listOf(ENTRY)
        coEvery { accounts.directory(ENTRY) } returnsMany listOf(
            ExchangeServerCall.Done(dir),
            ExchangeServerCall.Unreachable(ExchangeLocalFailure(ExchangeMessage.UNREACHABLE_SERVER)),
            ExchangeServerCall.Done(dir),
        )
        val model = createModel()
        val cardsJob = backgroundScope.launch { model.cards.collect {} }
        val syncJob = backgroundScope.launch { model.liveStatusSync.collect {} }

        runCurrent()
        assertEquals(ExchangeServerStatus.Online(1), model.cards.value.single().status)

        advanceTimeBy(POLL_INTERVAL_MS)
        runCurrent()
        assertEquals(ExchangeServerStatus.Offline, model.cards.value.single().status)

        liveStatus.value = liveStatus.value.copy(reconnectSignal = 1L)
        runCurrent()
        assertEquals(ExchangeServerStatus.Online(1), model.cards.value.single().status)

        syncJob.cancel()
        cardsJob.cancel()
    }

    @Test
    fun `showUnreachableChecks emits diagnosis using stored local failure or UNREACHABLE_SERVER fallback`() = runTest {
        val tlsFailure = ExchangeLocalFailure(ExchangeMessage.TLS_FAILED, certificateTimeInvalid = true)
        val tlsDiagnosis = ExchangeDiagnosis(
            ExchangeMessage.TLS_FAILED,
            listOf(ExchangeCheckStep.DEVICE_CLOCK, ExchangeCheckStep.CERTIFICATE),
        )
        val fallbackDiagnosis = ExchangeDiagnosis(
            ExchangeMessage.UNREACHABLE_SERVER,
            listOf(ExchangeCheckStep.PC_ASLEEP, ExchangeCheckStep.SERVER_INTERNET),
        )
        every { diagnose.fromLocal(tlsFailure, ENTRY.host) } returns tlsDiagnosis
        every { diagnose(ExchangeMessage.UNREACHABLE_SERVER, ENTRY.host) } returns fallbackDiagnosis
        entries.value = listOf(ENTRY)
        coEvery { accounts.directory(ENTRY) } returns ExchangeServerCall.Unreachable(tlsFailure)

        val model = createModel()
        val cardsJob = backgroundScope.launch { model.cards.collect {} }
        advanceUntilIdle()
        assertEquals(ExchangeServerStatus.Offline, model.cards.value.single().status)

        model.showUnreachableChecks(ENTRY)
        assertEquals(tlsDiagnosis, model.failures.take(1).toList().single())

        val otherEntry = ENTRY.copy(host = "other.example.org")
        model.showUnreachableChecks(otherEntry)
        coVerify(exactly = 1) { diagnose(ExchangeMessage.UNREACHABLE_SERVER, otherEntry.host) }
        assertEquals(otherEntry, model.lastFailureEntry)
        cardsJob.cancel()
    }

    @Test
    fun `canReverifyOrSignInAgain includes CERTIFICATE_CHANGED while requiresSignInAgain excludes it`() {
        assertFalse(ExchangeServerStatus.requiresSignInAgain(ExchangeMessage.CERTIFICATE_CHANGED))
        assertTrue(ExchangeServerStatus.canReverifyOrSignInAgain(ExchangeMessage.CERTIFICATE_CHANGED))
        assertTrue(ExchangeServerStatus.canReverifyOrSignInAgain(ExchangeMessage.SIGNED_OUT))
        assertTrue(ExchangeServerStatus.canReverifyOrSignInAgain(ExchangeMessage.DEVICE_REVOKED))
        assertTrue(ExchangeServerStatus.canReverifyOrSignInAgain(ExchangeMessage.BAD_CREDENTIALS))
        assertFalse(ExchangeServerStatus.canReverifyOrSignInAgain(ExchangeMessage.UNAVAILABLE))
    }

    @Test
    fun `openDevices on certificate-changed forwards pinned and presented fingerprints into Failed diagnosis`() =
        runTest {
            val failure = ExchangeLocalFailure(
                message = ExchangeMessage.CERTIFICATE_CHANGED,
                pinnedFingerprint = HELD_PIN,
                presentedFingerprint = SERVER_PIN,
            )
            val expectedDiagnosis = ExchangeDiagnosis(
                message = ExchangeMessage.CERTIFICATE_CHANGED,
                steps = listOf(ExchangeCheckStep.CERTIFICATE),
                pinnedFingerprint = HELD_PIN,
                presentedFingerprint = SERVER_PIN,
            )
            every { diagnose.fromLocal(failure, ENTRY.host) } returns expectedDiagnosis
            every { observeServerStatus.observeDirectory(ENTRY) } returns flowOf(
                ExchangeServerCall.Unreachable(failure),
            )
            val model = createModel()

            model.openDevices(ENTRY)
            advanceUntilIdle()

            val state = model.devices.value as ExchangeDevicesState.Failed
            assertEquals(expectedDiagnosis, state.diagnosis)
            assertEquals(HELD_PIN, state.diagnosis.pinnedFingerprint)
            assertEquals(SERVER_PIN, state.diagnosis.presentedFingerprint)
        }

    @Test
    fun `Enrolled recovery refreshes failed card using fresh entry from accounts entries`() = runTest {
        val oldEntry = ENTRY.copy(pinnedCertificate = HELD_PIN)
        val newEntry = ENTRY.copy(pinnedCertificate = SERVER_PIN)
        val own = sampleDevice(deviceId = "dev-1", product = "fms-android")
        entries.value = listOf(oldEntry)
        val certFailure = ExchangeLocalFailure(
            message = ExchangeMessage.CERTIFICATE_CHANGED,
            pinnedFingerprint = HELD_PIN,
            presentedFingerprint = SERVER_PIN,
        )
        coEvery { accounts.directory(oldEntry) } returns ExchangeServerCall.Unreachable(certFailure)
        coEvery { accounts.directory(newEntry) } returns ExchangeServerCall.Done(
            DeviceExchangeDirectory(1L, listOf(own), emptyList(), emptyList())
        )
        coEvery {
            accounts.signIn(SERVER, LOGIN, SECRET, false, SERVER_PIN, false)
        } answers {
            entries.value = listOf(newEntry)
            DeviceExchangeEnrollResult.Enrolled(DeviceExchangeWelcome(LOGIN, null, null, emptyList(), null))
        }
        val model = createModel()
        val cardsJob = backgroundScope.launch { model.cards.collect {} }

        advanceUntilIdle()
        assertEquals(
            ExchangeServerStatus.Failed(ExchangeMessage.CERTIFICATE_CHANGED),
            model.cards.value.single().status,
        )

        val request = ExchangeSignInRequest(SERVER, LOGIN, SECRET, pairingCode = false)
        model.signIn(request, acceptedPin = SERVER_PIN)
        advanceUntilIdle()

        coVerify(exactly = 1) { accounts.directory(newEntry) }
        assertEquals(ExchangeServerStatus.Online(1), model.cards.value.single().status)
        cardsJob.cancel()
    }

    @Test
    fun `issuePairingCode failure records lastFailureEntry for inline failure dialog action`() = runTest {
        val failure = ExchangeLocalFailure(
            message = ExchangeMessage.CERTIFICATE_CHANGED,
            pinnedFingerprint = HELD_PIN,
            presentedFingerprint = SERVER_PIN,
        )
        val diagnosis = ExchangeDiagnosis(
            message = ExchangeMessage.CERTIFICATE_CHANGED,
            steps = listOf(ExchangeCheckStep.CERTIFICATE),
            pinnedFingerprint = HELD_PIN,
            presentedFingerprint = SERVER_PIN,
        )
        every { diagnose.fromLocal(failure, ENTRY.host) } returns diagnosis
        coEvery { accounts.issuePairingCode(ENTRY) } returns ExchangeServerCall.Unreachable(failure)
        val model = createModel()

        model.issuePairingCode(ENTRY)
        advanceUntilIdle()

        assertEquals(ENTRY, model.lastFailureEntry)
        assertEquals(diagnosis, model.failures.take(1).toList().single())
    }

    // OneTime carries a secret and has no value equality, so a stub has to match its content.
    private fun MockKMatcherScope.oneTimeInvitation(): DeviceExchangeInvitation =
        match { (it as? DeviceExchangeInvitation.OneTime)?.value == INVITATION }

    private fun sampleDevice(deviceId: String, product: String) = SftpRendezvousDevice(
        deviceId = deviceId,
        deviceName = deviceId,
        product = product,
        productVersion = null,
        platform = null,
        roles = emptyList(),
        presence = SftpRendezvousDevice.PRESENCE_ONLINE,
        updatedAtMs = 0L,
        writtenAtMs = 0L,
        ttlSeconds = 60L,
    )

    private companion object {
        val SERVER = ExchangeEndpoint("exchange.example.org", 8443)
        val ENTRY = DeviceExchangeAccountEntry(
            host = SERVER.host,
            port = SERVER.port,
            login = "alice",
            deviceId = "dev-1",
            pinnedCertificate = null,
        )
        val COMMAND_FEATURES = listOf(
            DeviceExchangeAccountEntry.FEATURE_COMMAND,
            DeviceExchangeAccountEntry.FEATURE_SEALED,
        )
        const val LOGIN = "alice"
        const val SECRET = "secret-password"
        const val INVITATION = "q3Vb7YtK0xP2mN9s-_R4wA"
        const val HELD_PIN = "SHA256:heldLeafFingerprint"
        const val STRING_PIN = "SHA256:stringLeafFingerprint"
        const val SERVER_PIN = "SHA256:presentedServerLeaf"
        const val POLL_INTERVAL_MS = 20_000L
    }
}
