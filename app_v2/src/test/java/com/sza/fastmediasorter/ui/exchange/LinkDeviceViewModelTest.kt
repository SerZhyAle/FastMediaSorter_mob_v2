package com.sza.fastmediasorter.ui.exchange

import android.content.ContentResolver
import android.net.Uri
import com.sza.core.exchange.circle.CircleLink
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.domain.exchange.CircleLinkCoordinator
import com.sza.fastmediasorter.domain.exchange.CircleLinkEvent
import com.sza.fastmediasorter.domain.exchange.CircleLinkParseResult
import com.sza.fastmediasorter.domain.exchange.CircleLocalHandoverUseCase
import com.sza.fastmediasorter.domain.exchange.CircleLocalJoinResult
import com.sza.fastmediasorter.domain.exchange.CreatedCircleLink
import com.sza.fastmediasorter.domain.exchange.PendingSasApproval
import com.sza.fastmediasorter.domain.exchange.SasJoinerProgress
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverContract
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverRequest
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverResponse
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangeEnrollResult
import com.sza.fastmediasorter.domain.model.DeviceExchangeWelcome
import com.sza.fastmediasorter.domain.model.ExchangeEndpoint
import com.sza.fastmediasorter.domain.model.ExchangeLocalFailure
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.model.ExchangeServerCall
import com.sza.fastmediasorter.domain.model.ExchangeStreamHealth
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.usecase.exchange.ManageExchangeAccountsUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.ObserveExchangeServerStatusUseCase
import com.sza.fastmediasorter.testing.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import timber.log.Timber
import java.io.ByteArrayInputStream

@OptIn(ExperimentalCoroutinesApi::class)
class LinkDeviceViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val entries = MutableStateFlow<List<DeviceExchangeAccountEntry>>(emptyList())
    private val pendingSasApproval = MutableStateFlow<PendingSasApproval?>(null)
    private val sasJoinerProgress = MutableStateFlow<SasJoinerProgress>(SasJoinerProgress.Idle)
    private val coordinatorEvents = MutableSharedFlow<CircleLinkEvent>()

    private val accounts = mockk<ManageExchangeAccountsUseCase>(relaxed = true) {
        every { entries } returns this@LinkDeviceViewModelTest.entries
        // A relaxed answer of the generic ExchangeServerCall cannot be cast; tests override this empty default.
        coEvery { directory(any()) } returns ExchangeServerCall.Done(
            DeviceExchangeDirectory(1L, emptyList(), emptyList(), emptyList()),
        )
    }
    private val coordinator = mockk<CircleLinkCoordinator>(relaxed = true) {
        every { pendingSasApproval } returns this@LinkDeviceViewModelTest.pendingSasApproval
        every { sasJoinerProgress } returns this@LinkDeviceViewModelTest.sasJoinerProgress
        every { events } returns this@LinkDeviceViewModelTest.coordinatorEvents
    }
    private val localHandover = mockk<CircleLocalHandoverUseCase>(relaxed = true) {
        coEvery { findJoinerCandidateEntry() } returns null
        every { isEnrollHandoverOnCooldown() } returns false
    }
    private val observeServerStatus = mockk<ObserveExchangeServerStatusUseCase>(relaxed = true) {
        every { currentLiveDirectory(any()) } returns null
        every { currentStreamHealth(any()) } returns null
    }

    private fun TestScope.createViewModel() = LinkDeviceViewModel(
        accounts = accounts,
        coordinator = coordinator,
        localHandover = localHandover,
        observeServerStatus = observeServerStatus,
        ioDispatcher = StandardTestDispatcher(testScheduler),
        probeTimeoutMs = TEST_PROBE_TIMEOUT_MS,
    )

    @Test
    fun `dead first server without circle does not block live second server QR invite`() = runTest {
        val deadFirst = entry("dead.example.org", "alice", "dev-dead", circleFeatures = false)
        val liveSecond = entry("live.example.org", "bob", "dev-live", circleFeatures = true)
        val emptyDir = DeviceExchangeDirectory(1L, emptyList(), emptyList(), emptyList())
        val created = CreatedCircleLink(
            link = mockk(relaxed = true),
            encoded = "FMSLINK1:live-invite",
            expiresAtUnix = 1_760_000_600L,
        )

        coEvery { accounts.directory(deadFirst) } returns ExchangeServerCall.Unreachable(
            ExchangeLocalFailure(ExchangeMessage.UNREACHABLE_SERVER),
        )
        coEvery { accounts.directory(liveSecond) } returns ExchangeServerCall.Done(emptyDir)
        coEvery { coordinator.createInviteLink(liveSecond) } returns created

        val vm = createViewModel()
        entries.value = listOf(deadFirst, liveSecond)
        advanceUntilIdle()

        val state = vm.uiState.value
        assertTrue(state.hasCircleAccount)
        assertFalse(state.serverNeedsUpdate)
        assertTrue(state.serverUpdateNames.isEmpty())
        assertFalse(state.needsServerSelection)
        assertEquals(liveSecond.serverLabel(), state.selectedServerLabel)
        assertEquals("FMSLINK1:live-invite", state.inviteEncoded)
        coVerify(exactly = 1) { coordinator.createInviteLink(liveSecond) }
        coVerify(exactly = 0) { coordinator.createInviteLink(deadFirst) }
    }

    @Test
    fun `two working circle servers prompt selection before generating invite QR`() = runTest {
        val firstLive = entry("one.example.org", "alice", "dev-one", circleFeatures = true)
        val secondLive = entry("two.example.org", "bob", "dev-two", circleFeatures = true)
        val emptyDir = DeviceExchangeDirectory(1L, emptyList(), emptyList(), emptyList())
        val secondCreated = CreatedCircleLink(
            link = mockk(relaxed = true),
            encoded = "FMSLINK1:second-invite",
            expiresAtUnix = 1_760_000_600L,
        )

        coEvery { accounts.directory(firstLive) } returns ExchangeServerCall.Done(emptyDir)
        coEvery { accounts.directory(secondLive) } returns ExchangeServerCall.Done(emptyDir)
        coEvery { coordinator.createInviteLink(secondLive) } returns secondCreated

        val vm = createViewModel()
        entries.value = listOf(firstLive, secondLive)
        advanceUntilIdle()

        val waitingState = vm.uiState.value
        assertTrue(waitingState.needsServerSelection)
        assertEquals(2, waitingState.availableWorkingServers.size)
        assertNull(waitingState.inviteEncoded)
        coVerify(exactly = 0) { coordinator.createInviteLink(any()) }

        vm.selectServer(secondLive.identity)
        advanceUntilIdle()

        val selectedState = vm.uiState.value
        assertFalse(selectedState.needsServerSelection)
        assertEquals(secondLive.serverLabel(), selectedState.selectedServerLabel)
        assertEquals("FMSLINK1:second-invite", selectedState.inviteEncoded)
        coVerify(exactly = 1) { coordinator.createInviteLink(secondLive) }
    }

    @Test
    fun `only dead circle server names itself as unreachable and generates no invite`() = runTest {
        val deadCircle = entry("dead.example.org", "alice", "dev-dead", circleFeatures = true)
        every { observeServerStatus.currentStreamHealth(deadCircle.identity) } returns
            ExchangeStreamHealth.Unreachable()

        val vm = createViewModel()
        entries.value = listOf(deadCircle)
        advanceUntilIdle()

        val state = vm.uiState.value
        assertFalse(state.hasCircleAccount)
        assertNull(state.inviteEncoded)
        assertEquals(listOf(deadCircle.serverLabel()), state.unreachableServerNames)
        coVerify(exactly = 0) { coordinator.createInviteLink(any()) }
    }

    @Test
    fun `qr join with dead first server enrolls and joins strictly on live second server`() = runTest {
        val deadFirst = entry("dead.example.org", "alice", "dev-dead", circleFeatures = true)
        val liveSecond = entry("live.example.org", "bob", "dev-live", circleFeatures = true)
        val liveEndpoint = ExchangeEndpoint("live.example.org", 8443)
        val link = mockk<CircleLink>(relaxed = true) {
            every { endpoint } returns "live.example.org:8443"
            every { login } returns "bob"
            every { pairingCode } returns "123456"
            every { certificateFingerprint } returns null
        }
        val welcome = DeviceExchangeWelcome(
            account = "bob",
            publicEndpoint = "live.example.org:8443",
            keepaliveSeconds = 30,
            features = CIRCLE_FEATURES,
            serverVersion = "26.12.29.0022",
            accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
        )

        every { observeServerStatus.currentStreamHealth(deadFirst.identity) } returns
            ExchangeStreamHealth.Unreachable()
        every { coordinator.parseLinkText("FMSLINK1:payload") } returns CircleLinkParseResult.Valid(link)
        coEvery {
            accounts.signIn(
                endpoint = liveEndpoint,
                login = "bob",
                secret = "123456",
                pairingCode = true,
                acceptedPin = null,
                pinFromString = false,
            )
        } answers {
            entries.value = listOf(deadFirst, liveSecond)
            DeviceExchangeEnrollResult.Enrolled(welcome)
        }
        coEvery { coordinator.completeLinkJoin(liveSecond, link) } returns true

        val vm = createViewModel()
        entries.value = listOf(deadFirst)
        advanceUntilIdle()

        vm.onQrScanned("FMSLINK1:payload")
        vm.confirmPendingLink()
        advanceUntilIdle()

        val state = vm.uiState.value
        assertTrue(state.linkedDone)
        assertNull(state.pendingLink)
        coVerify(exactly = 1) { coordinator.completeLinkJoin(liveSecond, link) }
        coVerify(exactly = 0) { coordinator.completeLinkJoin(deadFirst, any()) }
    }

    @Test
    fun `incoming link file suppresses auto invite and confirms join in one action`() = runTest {
        val liveEntry = entry("live.example.org", "alice", "dev-live", circleFeatures = true)
        val liveEndpoint = ExchangeEndpoint("live.example.org", 8443)
        val payload = "FMSLINK1:x=live.example.org%3A8443&u=alice&c=ABCDEFGH&lid=link123456789012345678"
        val payloadBytes = payload.toByteArray(Charsets.UTF_8)
        val link = validLink("link123456789012345678", "live.example.org:8443", "alice", "ABCDEFGH")
        val uri = fakeUri("content://com.example.files/download/invite.fmslink")
        val resolver = mockk<ContentResolver> {
            every { openInputStream(uri) } returns ByteArrayInputStream(payloadBytes)
        }
        val welcome = DeviceExchangeWelcome(
            account = "alice",
            publicEndpoint = "live.example.org:8443",
            keepaliveSeconds = 30,
            features = CIRCLE_FEATURES,
            serverVersion = "26.12.29.0022",
            accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
        )

        coEvery { accounts.directory(liveEntry) } returns ExchangeServerCall.Done(
            DeviceExchangeDirectory(1L, emptyList(), emptyList(), emptyList()),
        )
        every { coordinator.parseLinkFile(any()) } returns CircleLinkParseResult.Valid(link)
        every { coordinator.isLinkConsumed(link.linkId) } returns false
        every { coordinator.isLinkExpired(link) } returns false
        coEvery {
            accounts.signIn(
                endpoint = liveEndpoint,
                login = "alice",
                secret = "ABCDEFGH",
                pairingCode = true,
                acceptedPin = null,
                pinFromString = false,
            )
        } returns DeviceExchangeEnrollResult.Enrolled(welcome)
        coEvery { coordinator.completeLinkJoin(liveEntry, link) } returns true

        val vm = createViewModel()
        vm.onIncomingLinkFile(resolver, uri)
        entries.value = listOf(liveEntry)
        advanceUntilIdle()

        assertEquals(link, vm.uiState.value.pendingLink)
        assertFalse(vm.uiState.value.isBusy)
        coVerify(exactly = 0) { coordinator.createInviteLink(any()) }

        vm.confirmPendingLink()
        advanceUntilIdle()

        assertTrue(vm.uiState.value.linkedDone)
        assertNull(vm.uiState.value.pendingLink)
        coVerify(exactly = 1) { coordinator.completeLinkJoin(liveEntry, link) }
    }

    @Test
    fun `incoming link file deduplicates same uri unless forced`() = runTest {
        val uri = fakeUri("content://com.example.files/download/invite.fmslink")
        val resolver = mockk<ContentResolver> {
            every { openInputStream(uri) } answers {
                ByteArrayInputStream("FMSLINK1:sample".toByteArray(Charsets.UTF_8))
            }
        }
        val link = validLink("link-dedup", "live.example.org:8443", "alice", "ABCDEFGH")
        every { coordinator.parseLinkFile(any()) } returns CircleLinkParseResult.Valid(link)

        val vm = createViewModel()
        vm.onIncomingLinkFile(resolver, uri, force = false)
        advanceUntilIdle()
        vm.onIncomingLinkFile(resolver, uri, force = false)
        advanceUntilIdle()
        verify(exactly = 1) { coordinator.parseLinkFile(any()) }

        vm.onIncomingLinkFile(resolver, uri, force = true)
        advanceUntilIdle()
        verify(exactly = 2) { coordinator.parseLinkFile(any()) }
    }

    @Test
    fun `bad credentials refusal on confirm maps to used or expired message and clears pending`() = runTest {
        val liveEntry = entry("live.example.org", "alice", "dev-live", circleFeatures = true)
        val link = validLink("link-used", "live.example.org:8443", "alice", "USED2345")
        val uri = fakeUri("content://com.example.files/download/used.fmslink")
        val resolver = mockk<ContentResolver> {
            every { openInputStream(uri) } returns ByteArrayInputStream("FMSLINK1:used".toByteArray(Charsets.UTF_8))
        }
        every { coordinator.parseLinkFile(any()) } returns CircleLinkParseResult.Valid(link)
        every { coordinator.isLinkConsumed(link.linkId) } returns false
        every { coordinator.isLinkExpired(link) } returns false
        coEvery {
            accounts.signIn(
                endpoint = ExchangeEndpoint("live.example.org", 8443),
                login = "alice",
                secret = "USED2345",
                pairingCode = true,
                acceptedPin = null,
                pinFromString = false,
            )
        } returns DeviceExchangeEnrollResult.Refused(DeviceExchangeEnvelope.REASON_BAD_CREDENTIALS)

        val vm = createViewModel()
        entries.value = listOf(liveEntry)
        vm.onIncomingLinkFile(resolver, uri)
        advanceUntilIdle()
        vm.confirmPendingLink()
        advanceUntilIdle()

        assertEquals(R.string.link_error_used_or_expired, vm.uiState.value.errorMessageRes)
        assertNull(vm.uiState.value.pendingLink)
        assertFalse(vm.uiState.value.isBusy)
    }

    @Test
    fun `already used and expired parse results show actionable messages`() = runTest {
        val uri = fakeUri("content://com.example.files/download/check.fmslink")
        val resolver = mockk<ContentResolver> {
            every { openInputStream(uri) } answers {
                ByteArrayInputStream("FMSLINK1:check".toByteArray(Charsets.UTF_8))
            }
        }
        val vm = createViewModel()

        every { coordinator.parseLinkFile(any()) } returns CircleLinkParseResult.AlreadyUsed
        vm.onIncomingLinkFile(resolver, uri, force = true)
        advanceUntilIdle()
        assertEquals(R.string.link_error_used_or_expired, vm.uiState.value.errorMessageRes)
        assertNull(vm.uiState.value.pendingLink)

        every { coordinator.parseLinkFile(any()) } returns CircleLinkParseResult.Expired
        vm.onIncomingLinkFile(resolver, uri, force = true)
        advanceUntilIdle()
        assertEquals(R.string.link_error_expired, vm.uiState.value.errorMessageRes)
        assertNull(vm.uiState.value.pendingLink)
    }

    @Test
    fun `incoming link file processing never writes payload secrets to logs`() = runTest {
        val captured = mutableListOf<String>()
        val tree = object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                captured += message
            }
        }
        Timber.plant(tree)
        try {
            val secretToken = "SENTINEL_LINK_SECRET_9911"
            val pairingToken = "SENTINELCODE"
            val rawText = "FMSLINK1:x=live.example.org%3A8443&u=alice&c=$pairingToken&ls=$secretToken"
            val uri = fakeUri("content://com.example.files/download/secret.fmslink")
            val resolver = mockk<ContentResolver> {
                every { openInputStream(uri) } answers {
                    ByteArrayInputStream(rawText.toByteArray(Charsets.UTF_8))
                }
            }
            val vm = createViewModel()

            every { coordinator.parseLinkFile(any()) } returns CircleLinkParseResult.Valid(
                validLink("link-secret", "live.example.org:8443", "alice", pairingToken),
            )
            vm.onIncomingLinkFile(resolver, uri, force = true)
            advanceUntilIdle()

            every { coordinator.parseLinkFile(any()) } returns CircleLinkParseResult.Expired
            vm.onIncomingLinkFile(resolver, uri, force = true)
            advanceUntilIdle()

            every { coordinator.parseLinkFile(any()) } returns CircleLinkParseResult.Invalid
            vm.onIncomingLinkFile(resolver, uri, force = true)
            advanceUntilIdle()

            assertTrue(
                "logs must not contain link payload or secrets",
                captured.none {
                    it.contains("FMSLINK1:") || it.contains(secretToken) || it.contains(pairingToken)
                },
            )
        } finally {
            Timber.uproot(tree)
        }
    }

    @Test
    fun `completing pending link clears unreachable server names and error`() = runTest {
        val deadFirst = entry("dead.example.org", "alice", "dev-dead", circleFeatures = true)
        val liveSecond = entry("live.example.org", "bob", "dev-live", circleFeatures = true)
        val link = validLink("link-clear-err", "live.example.org:8443", "bob", "654321")
        val welcome = DeviceExchangeWelcome(
            account = "bob",
            publicEndpoint = "live.example.org:8443",
            keepaliveSeconds = 30,
            features = CIRCLE_FEATURES,
            serverVersion = "26.12.29.0022",
            accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
        )
        every { observeServerStatus.currentStreamHealth(deadFirst.identity) } returns
            ExchangeStreamHealth.Unreachable()
        every { coordinator.parseLinkText("FMSLINK1:clear") } returns CircleLinkParseResult.Valid(link)
        coEvery {
            accounts.signIn(
                endpoint = ExchangeEndpoint("live.example.org", 8443),
                login = "bob",
                secret = "654321",
                pairingCode = true,
                acceptedPin = null,
                pinFromString = false,
            )
        } answers {
            entries.value = listOf(deadFirst, liveSecond)
            DeviceExchangeEnrollResult.Enrolled(welcome)
        }
        coEvery { coordinator.completeLinkJoin(liveSecond, link) } returns true

        val vm = createViewModel()
        entries.value = listOf(deadFirst)
        advanceUntilIdle()
        assertEquals(listOf(deadFirst.serverLabel()), vm.uiState.value.unreachableServerNames)

        vm.onQrScanned("FMSLINK1:clear")
        vm.confirmPendingLink()
        advanceUntilIdle()

        val state = vm.uiState.value
        assertTrue(state.linkedDone)
        assertNull(state.errorMessageRes)
        assertTrue(state.unreachableServerNames.isEmpty())
    }

    @Test
    fun `revoked entries are ignored during server resolution`() = runTest {
        val revoked = entry("dead.example.org", "lab-main", "dev-dead", circleFeatures = false).copy(revoked = true)
        val vm = createViewModel()

        entries.value = listOf(revoked)
        advanceUntilIdle()

        val state = vm.uiState.value
        assertFalse(state.hasCircleAccount)
        assertFalse(state.serverNeedsUpdate)
        assertTrue(state.unreachableServerNames.isEmpty())
        coVerify(exactly = 0) { accounts.directory(revoked) }
    }

    private fun fakeUri(value: String): Uri = mockk {
        every { this@mockk.toString() } returns value
    }

    private fun validLink(
        id: String,
        hostPort: String,
        user: String,
        code: String,
    ): CircleLink = mockk(relaxed = true) {
        every { linkId } returns id
        every { endpoint } returns hostPort
        every { login } returns user
        every { pairingCode } returns code
        every { certificateFingerprint } returns null
    }

    @Test
    fun `extractLinkedPeerNames deduplicates computers excludes self and stale records and sorts alphabetically`() {
        val nowMs = 1_760_000_000_000L
        val tenDaysMs = 10L * 24L * 60L * 60L * 1_000L
        val devices = listOf(
            peerDevice("dev-self", "MyPhone", online = true, lastSeenMs = nowMs),
            peerDevice("dev-w25-f", "W25 (FileDO)", online = true, lastSeenMs = nowMs),
            peerDevice("dev-w25", "W25", online = true, lastSeenMs = nowMs),
            peerDevice("dev-sza", "SZAMEDIA (Fast Media Sorter)", online = true, lastSeenMs = nowMs),
            peerDevice("dev-hw11", "HW11", online = false, lastSeenMs = nowMs - 60_000L),
            peerDevice("dev-mark", "MARK", online = true, lastSeenMs = nowMs),
            peerDevice("dev-old", "OLDPC", online = false, lastSeenMs = nowMs - tenDaysMs),
        )

        val names = extractLinkedPeerNames(
            devices = devices,
            selfDeviceId = "dev-self",
            nowMs = nowMs,
        )

        assertEquals(listOf("HW11", "MARK", "SZAMEDIA", "W25"), names)
    }

    @Test
    fun `confirmPendingLink populates linkedPeerNames collapses add-more and suppresses auto invite`() = runTest {
        val liveEntry = entry("live.example.org", "alice", "dev-self", circleFeatures = true)
        val link = validLink("link-peers", "live.example.org:8443", "alice", "ABCDEFGH")
        val nowMs = System.currentTimeMillis()
        val directory = DeviceExchangeDirectory(
            revision = 2L,
            devices = listOf(
                peerDevice("dev-self", "MyPhone", online = true, lastSeenMs = nowMs),
                peerDevice("dev-w25", "W25 (FileDO)", online = true, lastSeenMs = nowMs),
                peerDevice("dev-hw11", "HW11", online = true, lastSeenMs = nowMs),
                peerDevice("dev-mark", "MARK", online = true, lastSeenMs = nowMs),
                peerDevice("dev-sza", "SZAMEDIA", online = true, lastSeenMs = nowMs),
            ),
            resources = emptyList(),
            broadcasts = emptyList(),
        )
        val welcome = DeviceExchangeWelcome(
            account = "alice",
            publicEndpoint = "live.example.org:8443",
            keepaliveSeconds = 30,
            features = CIRCLE_FEATURES,
            serverVersion = "26.12.29.0022",
            accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
        )
        coEvery { accounts.directory(liveEntry) } returns ExchangeServerCall.Done(directory)
        every { coordinator.parseLinkText("FMSLINK1:peers") } returns CircleLinkParseResult.Valid(link)
        every { coordinator.isLinkConsumed(link.linkId) } returns false
        every { coordinator.isLinkExpired(link) } returns false
        coEvery {
            accounts.signIn(
                endpoint = ExchangeEndpoint("live.example.org", 8443),
                login = "alice",
                secret = "ABCDEFGH",
                pairingCode = true,
                acceptedPin = null,
                pinFromString = false,
            )
        } returns DeviceExchangeEnrollResult.Enrolled(welcome)
        coEvery { coordinator.completeLinkJoin(liveEntry, link) } returns true

        val vm = createViewModel()
        entries.value = listOf(liveEntry)
        advanceUntilIdle()
        vm.onQrScanned("FMSLINK1:peers")
        vm.setAddMoreExpanded(true)
        vm.confirmPendingLink()
        advanceUntilIdle()

        val state = vm.uiState.value
        assertTrue(state.linkedDone)
        assertFalse(state.addMoreExpanded)
        assertNull(state.inviteEncoded)
        assertEquals(listOf("HW11", "MARK", "SZAMEDIA", "W25"), state.linkedPeerNames)

        io.mockk.clearMocks(coordinator, answers = false, recordedCalls = true)
        entries.value = listOf(liveEntry)
        advanceUntilIdle()
        coVerify(exactly = 0) { coordinator.createInviteLink(any()) }
    }

    @Test
    fun `setAddMoreExpanded toggles addMoreExpanded state`() = runTest {
        val vm = createViewModel()
        assertFalse(vm.uiState.value.addMoreExpanded)

        vm.setAddMoreExpanded(true)
        assertTrue(vm.uiState.value.addMoreExpanded)

        vm.setAddMoreExpanded(false)
        assertFalse(vm.uiState.value.addMoreExpanded)
    }

    @Test
    fun `confirmIncomingSas success marks linkedDone and loads peer names`() = runTest {
        val liveEntry = entry("live.example.org", "alice", "dev-self", circleFeatures = true)
        val nowMs = System.currentTimeMillis()
        val directory = DeviceExchangeDirectory(
            revision = 3L,
            devices = listOf(
                peerDevice("dev-self", "MyPhone", online = true, lastSeenMs = nowMs),
                peerDevice("dev-hw11", "HW11", online = true, lastSeenMs = nowMs),
            ),
            resources = emptyList(),
            broadcasts = emptyList(),
        )
        coEvery { accounts.directory(liveEntry) } returns ExchangeServerCall.Done(directory)
        coEvery { coordinator.confirmSasApproval("sas-1") } returns true

        val vm = createViewModel()
        entries.value = listOf(liveEntry)
        advanceUntilIdle()
        pendingSasApproval.value = PendingSasApproval(
            entryIdentity = liveEntry.identity,
            sessionId = "sas-1",
            joinerDeviceId = "dev-hw11",
            joinerDeviceName = "HW11",
            joinerKem = "x25519",
            code = "123456",
        )
        advanceUntilIdle()

        vm.confirmIncomingSas()
        advanceUntilIdle()

        val state = vm.uiState.value
        assertTrue(state.linkedDone)
        assertEquals(listOf("HW11"), state.linkedPeerNames)
    }

    @Test
    fun `account-less local handover v2 enrolls joins and handles cancel cleanup`() = runTest {
        val preGenId = "pre-gen-dev-1"
        val enrolled = entry("live.example.org", "alice", preGenId, circleFeatures = true)
        val request = CircleLocalHandoverRequest(
            formatVersion = CircleLocalHandoverContract.FORMAT_VERSION_V2,
            needsEnroll = true,
            joinerDeviceId = preGenId,
            joinerE2eKey = "kem",
            joinerDisplayName = "FMS",
            joinerCapabilities = listOf("e2e-v1", "circle-v1"),
            serverScope = null,
        )
        val response = CircleLocalHandoverResponse(
            formatVersion = CircleLocalHandoverContract.FORMAT_VERSION_V2,
            linkId = "AAAAAAAAAAAAAAAAAAAAAA",
            inviterDeviceId = "inviter-1",
            inviterE2eKey = "kem-inviter",
            joinBoxJson = """{"v":1}""",
            endpoint = "live.example.org:8443",
            login = "alice",
            pairingCode = "7KQ2M9XA",
        )
        coEvery { localHandover.buildAccountlessRequest("FMS") } returns request
        coEvery {
            localHandover.completeAccountlessHandover(preGenId, response, "StreamsPlayer")
        } answers {
            entries.value = listOf(enrolled)
            CircleLocalJoinResult.Joined(enrolled.identity, "inviter-1")
        }

        val vm = createViewModel()
        entries.value = emptyList()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.canEnrollViaLocalHandover)

        val prepared = vm.prepareLocalHandoverRequest("FMS")
        assertEquals(request, prepared)

        vm.onLocalHandoverCanceled()
        advanceUntilIdle()
        assertFalse(vm.uiState.value.canEnrollViaLocalHandover)
        coVerify(exactly = 1) { localHandover.cancelAccountlessHandover(preGenId) }

        val preparedAgain = vm.prepareLocalHandoverRequest("FMS")
        assertEquals(request, preparedAgain)
        vm.onLocalHandoverResult(response, "StreamsPlayer")
        advanceUntilIdle()

        assertTrue(vm.uiState.value.linkedDone)
        assertFalse(vm.uiState.value.canEnrollViaLocalHandover)
        coVerify(exactly = 1) {
            localHandover.completeAccountlessHandover(preGenId, response, "StreamsPlayer")
        }
    }

    private fun peerDevice(
        deviceId: String,
        deviceName: String,
        online: Boolean,
        lastSeenMs: Long,
    ) = SftpRendezvousDevice(
        deviceId = deviceId,
        deviceName = deviceName,
        product = "filedo",
        productVersion = null,
        platform = "windows",
        roles = emptyList(),
        presence = if (online) {
            SftpRendezvousDevice.PRESENCE_ONLINE
        } else {
            SftpRendezvousDevice.PRESENCE_OFFLINE
        },
        updatedAtMs = lastSeenMs,
        writtenAtMs = lastSeenMs,
        ttlSeconds = 60L,
        lastSeenMs = lastSeenMs,
    )

    private fun entry(
        host: String,
        login: String,
        deviceId: String,
        circleFeatures: Boolean,
    ) = DeviceExchangeAccountEntry(
        host = host,
        port = 8443,
        login = login,
        deviceId = deviceId,
        pinnedCertificate = null,
        features = if (circleFeatures) CIRCLE_FEATURES else listOf(DeviceExchangeAccountEntry.FEATURE_SEALED),
        accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
    )

    private companion object {
        val CIRCLE_FEATURES = listOf(
            DeviceExchangeAccountEntry.FEATURE_SEALED,
            DeviceExchangeAccountEntry.FEATURE_CIRCLE,
        )
        const val TEST_PROBE_TIMEOUT_MS = 1_000L
    }
}
