package com.sza.fastmediasorter.data.streams

import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.streams.marks.MarksAccountCursor
import com.sza.fastmediasorter.domain.streams.marks.MarksFailure
import com.sza.fastmediasorter.domain.streams.marks.MarksInbox
import com.sza.fastmediasorter.domain.streams.marks.MarksSyncResult
import com.sza.fastmediasorter.domain.streams.marks.ShownMarks
import com.sza.fastmediasorter.domain.streams.marks.StreamMarkAddress
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksCarrier
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksRecordFile
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksSyncRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StreamMarksAccountStoreTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val choiceFile by lazy { File(folder.root, "stream-marks-accounts.json") }
    private val recordFile by lazy { File(folder.root, "stream-marks.json") }
    private val records by lazy { StreamMarksRecordFile({ recordFile }, Dispatchers.Unconfined) }
    private val sources = FakeSources()

    private fun newStore(): StreamMarksAccountStore = StreamMarksAccountStore(
        location = { choiceFile },
        io = Dispatchers.Unconfined,
        records = records,
        sources = sources,
    )

    @Test
    fun accountsListDriveFirstAndMarkEligibilityFromTakesPartInStreamMarks() = runTest {
        sources.driveEmail = DRIVE_EMAIL_ONE
        val supported = exchangeEntry(host = HOST_ONE, login = LOGIN_ONE, deviceId = "dev-1")
        val unsupported = exchangeEntry(
            host = "old.example.net",
            login = "bob",
            deviceId = "dev-2",
            features = listOf(DeviceExchangeAccountEntry.FEATURE_SEALED),
        )
        val guest = exchangeEntry(
            host = "guest.example.net",
            login = "guestuser",
            deviceId = "dev-3",
            accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_GUEST,
        )
        sources.entries.value = listOf(supported, unsupported, guest)

        val store = newStore()
        val list = store.accounts()

        assertEquals(4, list.size)
        assertEquals(StreamMarksAccountKind.GOOGLE_DRIVE, list[0].kind)
        assertTrue(list[0].canTakePart)
        assertFalse(list[0].enabled)

        assertEquals(StreamMarksAccountKind.EXCHANGE_SERVER, list[1].kind)
        assertTrue(list[1].canTakePart)
        assertFalse(list[1].isGuest)

        assertEquals(StreamMarksAccountKind.EXCHANGE_SERVER, list[2].kind)
        assertFalse(list[2].canTakePart)
        assertFalse(list[2].isGuest)

        assertEquals(StreamMarksAccountKind.EXCHANGE_SERVER, list[3].kind)
        assertFalse(list[3].canTakePart)
        assertTrue(list[3].isGuest)
    }

    @Test
    fun anotherGoogleAccountReadsAsOffByItself() = runTest {
        sources.driveEmail = DRIVE_EMAIL_ONE
        val store = newStore()
        val keyOne = StreamMarksAccountStore.driveKeyOf(DRIVE_EMAIL_ONE)

        store.setEnabled(keyOne, true)
        assertTrue(store.accounts().single().enabled)
        assertEquals(listOf(keyOne), store.enabledCarriers().map { it.accountKey })

        sources.driveEmail = DRIVE_EMAIL_TWO
        val switched = store.accounts().single()
        assertFalse(switched.enabled)
        assertTrue(store.enabledCarriers().isEmpty())
    }

    @Test
    fun turningAccountOffAndOnAgainIsNoNewJoin() = runTest {
        sources.driveEmail = DRIVE_EMAIL_ONE
        val store = newStore()
        val driveKey = StreamMarksAccountStore.driveKeyOf(DRIVE_EMAIL_ONE)
        records.commit(
            records.read().copy(
                shown = ShownMarks(pins = listOf(CHANNEL_URL), favorites = emptyList()),
                accounts = mapOf(driveKey to MarksAccountCursor(revision = 3L, published = "p1")),
            ),
        )
        val joined = records.read()

        store.setEnabled(driveKey, true)
        store.setEnabled(driveKey, false)
        assertFalse(store.accounts().single().enabled)
        store.setEnabled(driveKey, true)

        assertTrue(store.accounts().single().enabled)
        assertEquals(joined, records.read())
    }

    @Test
    fun carrierIsFoundForAnAccountThatIsOff() = runTest {
        val entry = exchangeEntry(host = HOST_ONE, login = LOGIN_ONE, deviceId = "dev-original")
        sources.driveEmail = DRIVE_EMAIL_ONE
        sources.entries.value = listOf(entry)
        val store = newStore()
        val keys = listOf(StreamMarksAccountStore.driveKeyOf(DRIVE_EMAIL_ONE), sources.exchangeKeyOf(entry))

        assertEquals(keys, keys.map { store.carrierOf(it)?.accountKey })
        assertNull(store.carrierOf("exchange:gone"))
        assertTrue(store.enabledCarriers().isEmpty())
    }

    @Test
    fun removedAndReconnectedExchangeEntryReadsAsOff() = runTest {
        val entry = exchangeEntry(host = HOST_ONE, login = LOGIN_ONE, deviceId = "dev-original")
        val key = sources.exchangeKeyOf(entry)
        sources.entries.value = listOf(entry)
        val store = newStore()

        store.setEnabled(key, true)
        val base = records.read()
        records.commit(base.copy(accounts = mapOf(key to MarksAccountCursor(revision = 4L))))
        assertTrue(store.accounts().single().enabled)

        // Entry removed from repository, then observed.
        sources.entries.value = emptyList()
        assertTrue(store.accounts().isEmpty())
        assertFalse(key in records.read().accounts)

        // Same login connected again later must read as off (rule 24).
        sources.entries.value = listOf(entry)
        assertFalse(store.accounts().single().enabled)
        assertTrue(store.enabledCarriers().isEmpty())
    }

    @Test
    fun reEnrolledExchangeEntryWithNewDeviceIdReadsAsOffEvenWithoutIntermediateRead() = runTest {
        val first = exchangeEntry(host = HOST_ONE, login = LOGIN_ONE, deviceId = "dev-first")
        val key = sources.exchangeKeyOf(first)
        sources.entries.value = listOf(first)
        val store = newStore()
        store.setEnabled(key, true)
        assertTrue(store.accounts().single().enabled)

        // Removed and re-enrolled directly with a new deviceId without reading in between.
        val reconnected = first.copy(deviceId = "dev-second")
        sources.entries.value = listOf(reconnected)

        assertFalse(store.accounts().single().enabled)
        assertTrue(store.enabledCarriers().isEmpty())
    }

    @Test
    fun damagedFileReadsAsEverythingOff() = runTest {
        sources.driveEmail = DRIVE_EMAIL_ONE
        val entry = exchangeEntry(host = HOST_ONE, login = LOGIN_ONE, deviceId = "dev-1")
        sources.entries.value = listOf(entry)
        val store = newStore()
        store.setEnabled(StreamMarksAccountStore.driveKeyOf(DRIVE_EMAIL_ONE), true)
        store.setEnabled(sources.exchangeKeyOf(entry), true)

        choiceFile.writeText("{not-valid-json")

        val accounts = store.accounts()
        assertTrue(accounts.none { it.enabled })
        assertTrue(store.enabledCarriers().isEmpty())
    }

    @Test
    fun persistedFileHoldsNoEmailLoginOrServerAddress() = runTest {
        sources.driveEmail = DRIVE_EMAIL_ONE
        val entry = exchangeEntry(host = HOST_ONE, login = LOGIN_ONE, deviceId = "dev-1")
        sources.entries.value = listOf(entry)
        val store = newStore()

        val driveKey = StreamMarksAccountStore.driveKeyOf(DRIVE_EMAIL_ONE)
        val exchangeKey = sources.exchangeKeyOf(entry)
        store.setEnabled(driveKey, true)
        store.setEnabled(exchangeKey, true)
        store.recordOutcome(
            accountKey = driveKey,
            syncedAtMs = SYNC_TIME_MS,
            outcome = StreamMarksLastOutcome.fromResult(
                MarksSyncResult(pinsAdded = 2, favoritesAdded = 1, channelsAdded = 1, isJoin = true),
            ),
        )
        store.recordOutcome(
            accountKey = exchangeKey,
            syncedAtMs = SYNC_TIME_MS,
            outcome = StreamMarksLastOutcome.fromFailure(MarksFailure.OFFLINE),
        )

        val raw = choiceFile.readText()
        assertFalse(raw.contains(DRIVE_EMAIL_ONE, ignoreCase = true))
        assertFalse(raw.contains(LOGIN_ONE, ignoreCase = true))
        assertFalse(raw.contains(HOST_ONE, ignoreCase = true))

        val reloaded = newStore().accounts()
        val driveItem = reloaded.first { it.key == driveKey }
        assertEquals(SYNC_TIME_MS, driveItem.lastSyncAtMs)
        assertNotNull(driveItem.lastOutcome)
        assertEquals(2, driveItem.lastOutcome?.pinsAdded)
        assertTrue(driveItem.lastOutcome?.isJoin == true)

        val exchangeItem = reloaded.first { it.key == exchangeKey }
        assertEquals(MarksFailure.OFFLINE, exchangeItem.lastOutcome?.failure)
    }

    private fun exchangeEntry(
        host: String,
        login: String,
        deviceId: String,
        features: List<String> = listOf(
            DeviceExchangeAccountEntry.FEATURE_STREAM_MARKS,
            DeviceExchangeAccountEntry.FEATURE_SEALED,
        ),
        accountKind: String = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
    ): DeviceExchangeAccountEntry = DeviceExchangeAccountEntry(
        host = host,
        port = 8443,
        login = login,
        deviceId = deviceId,
        pinnedCertificate = null,
        features = features,
        accountKind = accountKind,
    )

    private class FakeSources : StreamMarksAccountSources {
        val entries = MutableStateFlow<List<DeviceExchangeAccountEntry>>(emptyList())
        var driveEmail: String? = null

        override val exchangeEntries: Flow<List<DeviceExchangeAccountEntry>> get() = entries

        override fun driveAccountEmail(): String? = driveEmail

        override fun driveCarrier(accountKey: String): StreamMarksCarrier = StubCarrier(accountKey)

        override fun exchangeKeyOf(entry: DeviceExchangeAccountEntry): String =
            StreamMarksAccountStore.EXCHANGE_KEY_PREFIX + StreamMarkAddress.idOf(entry.identity)

        override fun exchangeCarrierOf(entry: DeviceExchangeAccountEntry): StreamMarksCarrier =
            StubCarrier(exchangeKeyOf(entry))
    }

    private class StubCarrier(override val accountKey: String) : StreamMarksCarrier {
        override suspend fun read(record: StreamMarksSyncRecord, isPublished: (String) -> Boolean): MarksInbox {
            error("read not expected in StreamMarksAccountStoreTest")
        }

        override suspend fun withdraw(record: StreamMarksSyncRecord) {
            error("withdraw not expected in StreamMarksAccountStoreTest")
        }
    }

    private companion object {
        const val DRIVE_EMAIL_ONE = "Alice.Example@gmail.com"
        const val DRIVE_EMAIL_TWO = "bob.other@gmail.com"
        const val HOST_ONE = "exchange.alpha.example"
        const val LOGIN_ONE = "alice_member"
        const val CHANNEL_URL = "https://one.example/live"
        const val SYNC_TIME_MS = 1_735_000_000_000L
    }
}
