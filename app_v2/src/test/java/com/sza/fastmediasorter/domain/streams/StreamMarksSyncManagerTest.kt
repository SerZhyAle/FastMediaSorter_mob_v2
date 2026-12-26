package com.sza.fastmediasorter.domain.streams

import com.sza.fastmediasorter.data.local.db.StreamSourceEntity
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.ExchangeControlEvent
import com.sza.fastmediasorter.data.remote.exchange.ExchangeMarksEnvelopes
import com.sza.fastmediasorter.data.remote.exchange.ExchangeReceiverControlStreams
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager
import com.sza.fastmediasorter.data.streams.StreamMarksAccountSources
import com.sza.fastmediasorter.data.streams.StreamMarksAccountStore
import com.sza.fastmediasorter.data.util.StreamChannelIdentity
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.streams.marks.MarksAccountCursor
import com.sza.fastmediasorter.domain.streams.marks.MarksFailure
import com.sza.fastmediasorter.domain.streams.marks.MarksInbox
import com.sza.fastmediasorter.domain.streams.marks.MarksSyncException
import com.sza.fastmediasorter.domain.streams.marks.MarksSyncResult
import com.sza.fastmediasorter.domain.streams.marks.ShownMarks
import com.sza.fastmediasorter.domain.streams.marks.StreamMarkAddress
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksCarrier
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksRecordStore
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksSyncRecord
import com.sza.fastmediasorter.domain.usecase.FavoritesUseCase
import com.sza.fastmediasorter.domain.usecase.streams.ObservePinnedStreamSourcesUseCase
import com.sza.fastmediasorter.domain.usecase.streams.SyncStreamMarksUseCase
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class StreamMarksSyncManagerTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val enabledEntry = exchangeEntry(login = "alice", deviceId = "dev-1")
    private val otherEntry = exchangeEntry(login = "bob", deviceId = "dev-2")
    private val enabledKey = StreamMarksAccountStore.EXCHANGE_KEY_PREFIX +
        StreamMarkAddress.idOf(enabledEntry.identity)
    private val otherKey = StreamMarksAccountStore.EXCHANGE_KEY_PREFIX + StreamMarkAddress.idOf(otherEntry.identity)
    private val driveKey = StreamMarksAccountStore.driveKeyOf(DRIVE_EMAIL)

    private val pinnedFlow = MutableStateFlow<List<StreamSourceEntity>>(emptyList())
    private val favoritesFlow = MutableStateFlow<Set<String>>(emptySet())
    private val tunnelEvents = MutableSharedFlow<DeviceExchangeEnvelope>(extraBufferCapacity = BUFFER)
    private val receiverEvents = MutableSharedFlow<ExchangeControlEvent>(extraBufferCapacity = BUFFER)

    private val pinnedCollections = AtomicInteger()
    private val favoritesCollections = AtomicInteger()
    private val tunnelCollections = AtomicInteger()
    private val receiverCollections = AtomicInteger()
    private val syncRuns = AtomicInteger()

    private val records = FakeRecordStore()
    private val sources = FakeAccountSources()
    private lateinit var accountStore: StreamMarksAccountStore

    private val observePinnedStreams = mockk<ObservePinnedStreamSourcesUseCase>()
    private val favoritesUseCase = mockk<FavoritesUseCase>()
    private val tunnel = mockk<SftpServerTunnelManager>()
    private val receivers = mockk<ExchangeReceiverControlStreams>()
    private val syncUseCase = mockk<SyncStreamMarksUseCase>()

    // Unconfined, so collectors are subscribed when start() returns and test emits are not lost.
    private val managerScope = CoroutineScope(Dispatchers.Unconfined)

    @Before
    fun setUp() {
        accountStore = StreamMarksAccountStore(
            location = { File(folder.root, "stream-marks-accounts.json") },
            io = Dispatchers.Unconfined,
            records = records,
            sources = sources,
        )
        every { observePinnedStreams.invoke() } returns pinnedFlow.onStart { pinnedCollections.incrementAndGet() }
        every { favoritesUseCase.observeFavoriteStreamIdentities() } returns
            favoritesFlow.onStart { favoritesCollections.incrementAndGet() }
        every { tunnel.controlEvents } returns CountingSharedFlow(tunnelEvents, tunnelCollections)
        every { tunnel.liveEntry } returns enabledEntry
        every { receivers.events } returns CountingSharedFlow(receiverEvents, receiverCollections)
        coEvery { syncUseCase.invoke(any()) } coAnswers {
            syncRuns.incrementAndGet()
            val carriers = firstArg<List<StreamMarksCarrier>>()
            carriers.associate { it.accountKey to Result.success(MarksSyncResult(pinsAdded = 1)) }
        }
    }

    @After
    fun tearDown() {
        runBlocking { managerScope.coroutineContext.job.cancelAndJoin() }
    }

    @Test
    fun `no account on gives no carrier call and no collection`() = runBlocking {
        sources.entries.value = listOf(enabledEntry)
        val manager = newManager()

        manager.start()
        manager.onStreamsListOpened()
        manager.syncNow()
        pinnedFlow.value = listOf(source(URL_ONE))
        favoritesFlow.value = setOf(StreamChannelIdentity.of(URL_ONE))
        tunnelEvents.emit(DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_WELCOME))
        receiverEvents.emit(ExchangeControlEvent(enabledEntry, marksChanged(REVISION_NEW)))
        delay(SETTLE_MS)

        assertEquals(0, syncRuns.get())
        assertEquals(0, pinnedCollections.get())
        assertEquals(0, favoritesCollections.get())
        assertEquals(0, tunnelCollections.get())
        assertEquals(0, receiverCollections.get())
        assertEquals(StreamMarksAccountSyncState.Off, manager.accountStates.value[enabledKey])
    }

    @Test
    fun `burst of local pin and star changes triggers one sync`() = runBlocking {
        sources.entries.value = listOf(enabledEntry)
        accountStore.setEnabled(enabledKey, true)
        val manager = newManager(debounceMs = DEBOUNCE_MS)

        manager.start()
        pinnedFlow.value = listOf(source(URL_ONE))
        favoritesFlow.value = setOf(StreamChannelIdentity.of(URL_ONE))
        pinnedFlow.value = listOf(source(URL_ONE), source(URL_TWO))
        favoritesFlow.value = setOf(StreamChannelIdentity.of(URL_ONE), StreamChannelIdentity.of(URL_TWO))

        awaitRuns(1)
        delay(SETTLE_MS)
        assertEquals(1, syncRuns.get())
    }

    @Test
    fun `change matching record shown starts no sync`() = runBlocking {
        sources.entries.value = listOf(enabledEntry)
        accountStore.setEnabled(enabledKey, true)
        val manager = newManager(debounceMs = SHORT_DEBOUNCE_MS)

        manager.start()
        records.current = records.current.copy(
            shown = ShownMarks(pins = listOf(URL_ONE), favorites = listOf(URL_TWO)),
        )
        pinnedFlow.value = listOf(source(URL_ONE))
        favoritesFlow.value = setOf(StreamChannelIdentity.of(URL_TWO))
        delay(SETTLE_MS)

        assertEquals(0, syncRuns.get())
    }

    @Test
    fun `turning last account off during a sync cancels it`() = runBlocking {
        sources.entries.value = listOf(enabledEntry)
        accountStore.setEnabled(enabledKey, true)
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        coEvery { syncUseCase.invoke(any()) } coAnswers {
            syncRuns.incrementAndGet()
            entered.complete(Unit)
            try {
                CompletableDeferred<Unit>().await()
                emptyMap()
            } catch (e: CancellationException) {
                cancelled.complete(Unit)
                throw e
            }
        }
        val manager = newManager()

        manager.start()
        manager.syncNow()
        withTimeout(TIMEOUT_MS) { entered.await() }
        assertEquals(StreamMarksAccountSyncState.Syncing, manager.accountStates.value[enabledKey])

        accountStore.setEnabled(enabledKey, false)
        withTimeout(TIMEOUT_MS) { cancelled.await() }
        assertEquals(StreamMarksAccountSyncState.Off, manager.accountStates.value[enabledKey])
    }

    @Test
    fun `turning one of two accounts off stops the running sync and starts one without it`() = runBlocking {
        sources.entries.value = listOf(enabledEntry, otherEntry)
        accountStore.setEnabled(enabledKey, true)
        accountStore.setEnabled(otherKey, true)
        val entered = CompletableDeferred<Unit>()
        val runs = CopyOnWriteArrayList<Set<String>>()
        coEvery { syncUseCase.invoke(any()) } coAnswers {
            runs.add(firstArg<List<StreamMarksCarrier>>().map { it.accountKey }.toSet())
            if (syncRuns.incrementAndGet() == 1) {
                entered.complete(Unit)
                awaitCancellation()
            }
            emptyMap()
        }
        val manager = newManager()

        manager.start()
        manager.syncNow()
        withTimeout(TIMEOUT_MS) { entered.await() }
        accountStore.setEnabled(otherKey, false)

        awaitRuns(2)
        assertEquals(listOf(setOf(enabledKey, otherKey), setOf(enabledKey)), runs)
        assertEquals(StreamMarksAccountSyncState.Off, manager.accountStates.value[otherKey])
    }

    @Test
    fun `control event of another entry triggers no sync`() = runBlocking {
        sources.entries.value = listOf(enabledEntry, otherEntry)
        accountStore.setEnabled(enabledKey, true)
        val manager = newManager()

        manager.start()
        receiverEvents.emit(ExchangeControlEvent(otherEntry, marksChanged(REVISION_NEW)))
        receiverEvents.emit(
            ExchangeControlEvent(otherEntry, DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_WELCOME)),
        )
        delay(SETTLE_MS)

        assertEquals(0, syncRuns.get())
    }

    @Test
    fun `old marks_changed revision triggers no sync while newer revision syncs`() = runBlocking {
        sources.entries.value = listOf(enabledEntry)
        accountStore.setEnabled(enabledKey, true)
        records.current = records.current.copy(
            accounts = mapOf(enabledKey to MarksAccountCursor(revision = REVISION_STORED)),
        )
        val manager = newManager()

        manager.start()
        receiverEvents.emit(ExchangeControlEvent(enabledEntry, marksChanged(REVISION_OLD)))
        receiverEvents.emit(ExchangeControlEvent(enabledEntry, marksChanged(REVISION_STORED)))
        delay(SETTLE_MS)
        assertEquals(0, syncRuns.get())

        receiverEvents.emit(ExchangeControlEvent(enabledEntry, marksChanged(REVISION_NEW)))
        awaitRuns(1)
        assertEquals(1, syncRuns.get())
    }

    @Test
    fun `welcome on enabled entry always syncs even with stored cursor`() = runBlocking {
        sources.entries.value = listOf(enabledEntry)
        accountStore.setEnabled(enabledKey, true)
        records.current = records.current.copy(
            accounts = mapOf(enabledKey to MarksAccountCursor(revision = REVISION_STORED)),
        )
        val manager = newManager()

        manager.start()
        tunnelEvents.emit(DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_WELCOME))

        awaitRuns(1)
        assertEquals(1, syncRuns.get())
    }

    @Test
    fun `sync records per-account success and failure into store and state flow`() = runBlocking {
        sources.driveEmail = DRIVE_EMAIL
        sources.entries.value = listOf(enabledEntry)
        accountStore.setEnabled(driveKey, true)
        accountStore.setEnabled(enabledKey, true)
        coEvery { syncUseCase.invoke(any()) } coAnswers {
            syncRuns.incrementAndGet()
            mapOf(
                driveKey to Result.success(MarksSyncResult(pinsAdded = 2, favoritesAdded = 1, staying = 3)),
                enabledKey to Result.failure(MarksSyncException(MarksFailure.NOT_PERMITTED)),
            )
        }
        val manager = newManager(clock = { FIXED_TIME_MS })

        manager.start()
        manager.onStreamsListOpened()
        awaitRuns(1)

        val driveState = manager.accountStates.value[driveKey]
        assertTrue(driveState is StreamMarksAccountSyncState.Synced)
        val synced = driveState as StreamMarksAccountSyncState.Synced
        assertEquals(FIXED_TIME_MS, synced.syncedAtMs)
        assertEquals(2, synced.outcome.pinsAdded)
        assertEquals(1, synced.outcome.favoritesAdded)
        assertEquals(3, synced.outcome.staying)

        val exchangeState = manager.accountStates.value[enabledKey]
        assertTrue(exchangeState is StreamMarksAccountSyncState.Failed)
        val failed = exchangeState as StreamMarksAccountSyncState.Failed
        assertEquals(MarksFailure.NOT_PERMITTED, failed.failure)
        assertEquals(FIXED_TIME_MS, failed.failedAtMs)

        val stored = accountStore.accounts().associateBy { it.key }
        assertEquals(FIXED_TIME_MS, stored.getValue(driveKey).lastSyncAtMs)
        assertEquals(MarksFailure.NOT_PERMITTED, stored.getValue(enabledKey).lastOutcome?.failure)
    }

    private fun newManager(
        debounceMs: Long = SHORT_DEBOUNCE_MS,
        clock: () -> Long = { FIXED_TIME_MS },
    ): StreamMarksSyncManager = StreamMarksSyncManager(
        accountStore = accountStore,
        records = records,
        sync = syncUseCase,
        observePinnedStreams = observePinnedStreams,
        favoritesUseCase = favoritesUseCase,
        tunnel = tunnel,
        receivers = receivers,
        scope = managerScope,
        ioDispatcher = Dispatchers.Unconfined,
    ).apply {
        config = StreamMarksSyncConfig(debounceMs = debounceMs, clock = clock)
    }

    private suspend fun awaitRuns(count: Int) = withTimeout(TIMEOUT_MS) {
        while (syncRuns.get() < count) delay(POLL_MS)
    }

    private fun marksChanged(revision: Long): DeviceExchangeEnvelope =
        DeviceExchangeEnvelope.of(ExchangeMarksEnvelopes.TYPE_MARKS_CHANGED) {
            addProperty("marksRevision", revision)
        }

    private fun source(url: String) = StreamSourceEntity(
        id = url,
        url = url,
        title = "Channel",
        mediaKind = "AUDIO",
        sourceOrigin = "CATALOG",
        sortIndex = 0,
        pinned = true,
        addedAt = 0L,
        identityKey = StreamChannelIdentity.of(url),
    )

    private fun exchangeEntry(login: String, deviceId: String) = DeviceExchangeAccountEntry(
        host = "exchange.example",
        port = PORT,
        login = login,
        deviceId = deviceId,
        pinnedCertificate = null,
        accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
        features = listOf(
            DeviceExchangeAccountEntry.FEATURE_SEALED,
            DeviceExchangeAccountEntry.FEATURE_STREAM_MARKS,
        ),
    )

    private class FakeRecordStore : StreamMarksRecordStore {
        @Volatile
        var current: StreamMarksSyncRecord = StreamMarksSyncRecord(installId = "inst-1")

        override suspend fun read(): StreamMarksSyncRecord = current

        override suspend fun commit(record: StreamMarksSyncRecord): Boolean {
            current = record
            return true
        }

        override suspend fun forget() {
            current = StreamMarksSyncRecord(installId = current.installId, epoch = current.epoch + 1L)
        }
    }

    private class FakeAccountSources : StreamMarksAccountSources {
        val entries = MutableStateFlow<List<DeviceExchangeAccountEntry>>(emptyList())
        var driveEmail: String? = null

        override val exchangeEntries: Flow<List<DeviceExchangeAccountEntry>> = entries

        override fun driveAccountEmail(): String? = driveEmail

        override fun driveCarrier(accountKey: String): StreamMarksCarrier = StubCarrier(accountKey)

        override fun exchangeKeyOf(entry: DeviceExchangeAccountEntry): String =
            StreamMarksAccountStore.EXCHANGE_KEY_PREFIX + StreamMarkAddress.idOf(entry.identity)

        override fun exchangeCarrierOf(entry: DeviceExchangeAccountEntry): StreamMarksCarrier =
            StubCarrier(exchangeKeyOf(entry))
    }

    private class StubCarrier(override val accountKey: String) : StreamMarksCarrier {
        override suspend fun read(record: StreamMarksSyncRecord, isPublished: (String) -> Boolean): MarksInbox =
            error("stub")

        override suspend fun withdraw(record: StreamMarksSyncRecord) = Unit
    }

    private class CountingSharedFlow<T>(
        private val delegate: MutableSharedFlow<T>,
        private val starts: AtomicInteger,
    ) : SharedFlow<T> by delegate {
        override suspend fun collect(collector: FlowCollector<T>): Nothing {
            starts.incrementAndGet()
            delegate.collect(collector)
        }
    }

    private companion object {
        const val DRIVE_EMAIL = "person@example.com"
        const val URL_ONE = "https://radio.example/one.mp3"
        const val URL_TWO = "https://radio.example/two.mp3"
        const val BUFFER = 16
        const val PORT = 8443
        const val DEBOUNCE_MS = 80L
        const val SHORT_DEBOUNCE_MS = 20L
        const val SETTLE_MS = 160L
        const val POLL_MS = 10L
        const val TIMEOUT_MS = 5_000L
        const val FIXED_TIME_MS = 1_760_000_000_000L
        const val REVISION_OLD = 4L
        const val REVISION_STORED = 5L
        const val REVISION_NEW = 6L
    }
}
