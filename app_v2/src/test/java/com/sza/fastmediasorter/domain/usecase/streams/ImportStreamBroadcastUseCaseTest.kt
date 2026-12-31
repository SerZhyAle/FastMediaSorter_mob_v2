package com.sza.fastmediasorter.domain.usecase.streams

import com.sza.fastmediasorter.data.broadcast.BroadcastAuthDto
import com.sza.fastmediasorter.data.broadcast.BroadcastCredentialsDto
import com.sza.fastmediasorter.data.broadcast.BroadcastDescriptorDto
import com.sza.fastmediasorter.data.broadcast.BroadcastDescriptorParser
import com.sza.fastmediasorter.data.broadcast.BroadcastDescriptorSerializer
import com.sza.fastmediasorter.data.broadcast.BroadcastEndpointCodec
import com.sza.fastmediasorter.data.broadcast.BroadcastEndpointDto
import com.sza.fastmediasorter.data.broadcast.BroadcastPendingDto
import com.sza.fastmediasorter.data.broadcast.BroadcastSealDto
import com.sza.fastmediasorter.data.broadcast.KeystoreBroadcastSecretBox
import com.sza.fastmediasorter.data.broadcast.exchange.BroadcastExchangeEndpoint
import com.sza.fastmediasorter.data.broadcast.exchange.BroadcastExchangeEndpoints
import com.sza.fastmediasorter.data.local.db.StreamSourceEntity
import com.sza.fastmediasorter.data.repository.BroadcastEndpointSecretsRepository
import com.sza.fastmediasorter.data.repository.StreamSourceRepository
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.repository.BroadcastPasswordStore
import com.sza.fastmediasorter.domain.repository.BroadcastPendingStore
import com.sza.fastmediasorter.domain.stats.StatsEvent
import com.sza.fastmediasorter.domain.stats.StatsSink
import com.sza.fastmediasorter.testing.InMemoryRoomRule
import com.sza.fastmediasorter.testing.fakes.FakeBroadcastSecretBox
import com.sza.fastmediasorter.ui.exchange.helpers.ExchangeMessageText
import com.sza.streams.catalog.StreamMediaKindClassifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImportStreamBroadcastUseCaseTest {

    @get:Rule
    val dbRule = InMemoryRoomRule { RuntimeEnvironment.getApplication() }

    private val dao get() = dbRule.db.streamSourceDao()
    private val repo get() = StreamSourceRepository(
        dbRule.db,
        dao,
        dbRule.db.streamQualityMemoryDao(),
        dbRule.db.streamUserStateDao(),
        CoroutineScope(Dispatchers.Unconfined),
    )
    private val stats = object : StatsSink {
        override fun record(event: StatsEvent) = Unit
        override suspend fun flushNow() = Unit
    }
    private val parser = BroadcastDescriptorParser()
    private val serializer = BroadcastDescriptorSerializer()
    private val addStreamUseCase get() = AddStreamSourceUseCase(repo, StreamMediaKindClassifier(), stats)
    private val passwords = FakeBroadcastPasswordStore()
    private val pending = FakeBroadcastPendingStore()
    private val importUseCase get() = ImportStreamBroadcastUseCase(
        parser,
        addStreamUseCase,
        repo,
        passwords,
        pending,
        secrets
    )
    private val sealBox = FakeBroadcastSecretBox()
    private val secrets get() = BroadcastEndpointSecretsRepository(dbRule.db, dao)

    @Before
    fun installSealBox() {
        BroadcastEndpointCodec.secretBox = sealBox
    }

    @After
    fun restoreSealBox() {
        BroadcastEndpointCodec.secretBox = KeystoreBroadcastSecretBox
    }

    private class FakeBroadcastPasswordStore : BroadcastPasswordStore {
        val pairs = mutableMapOf<String, BroadcastPasswordStore.StoredPair>()
        override suspend fun get(streamId: String) = pairs[streamId]
        override suspend fun put(streamId: String, user: String, password: String?): Boolean {
            pairs[streamId] = BroadcastPasswordStore.StoredPair(user, password)
            return true
        }
        override suspend fun remove(streamId: String) {
            pairs.remove(streamId)
        }
    }

    private class FakeBroadcastPendingStore : BroadcastPendingStore {
        val rows = mutableMapOf<String, Long>()
        override suspend fun untilMs(streamId: String) = rows[streamId]
        override suspend fun put(streamId: String, untilMs: Long) {
            rows[streamId] = untilMs
        }
        override suspend fun clear(streamId: String) {
            rows.remove(streamId)
        }
    }

    @Test
    fun importPendingDescriptor_keepsAWaitingRowWithItsExpiry() = runTest {
        val result = importUseCase(serializer.serialize(pendingDescriptor(FUTURE)))

        val id = requireNotNull(dao.getByUrl(RELAY_URL)).id
        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Waiting(id, FUTURE_MS), result)
        assertEquals(FUTURE_MS, pending.rows[id])
    }

    @Test
    fun importLiveDescriptorOfAWaitingRow_endsTheWait() = runTest {
        importUseCase(serializer.serialize(pendingDescriptor(FUTURE)))

        val result = importUseCase(serializer.serialize(pendingDescriptor(FUTURE).copy(pending = null)))

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Duplicate, result)
        assertEquals(emptyMap<String, Long>(), pending.rows)
    }

    @Test
    fun importPendingDescriptorPastItsExpiry_storesNothing() = runTest {
        val result = importUseCase(serializer.serialize(pendingDescriptor(PAST)))

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Expired, result)
        assertNull(dao.getByUrl(RELAY_URL))
        assertEquals(emptyMap<String, Long>(), pending.rows)
    }

    private fun pendingDescriptor(until: String) = BroadcastDescriptorDto(
        schemaVersion = 1,
        url = RELAY_URL,
        title = "Tonight",
        mode = "AUDIO_ONLY",
        pending = BroadcastPendingDto(until),
    )

    private fun protectedDescriptor() = BroadcastDescriptorDto(
        schemaVersion = 1,
        url = "http://192.168.1.50:8768/live-audio.aac",
        title = "Protected",
        mode = "AUDIO_ONLY",
        auth = BroadcastAuthDto(user = "listener"),
    )

    @Test
    fun importProtectedDescriptor_keepsTypedPasswordForTheNewRow() = runTest {
        val result = importUseCase(serializer.serialize(protectedDescriptor()), password = "s3cret")

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Success, result)
        val id = requireNotNull(dao.getByUrl("http://192.168.1.50:8768/live-audio.aac")).id
        assertEquals(BroadcastPasswordStore.StoredPair("listener", "s3cret"), passwords.pairs[id])
    }

    @Test
    fun importProtectedDescriptorAgain_keepsThePasswordAlreadyTyped() = runTest {
        importUseCase(serializer.serialize(protectedDescriptor()), password = "s3cret")
        importUseCase(serializer.serialize(protectedDescriptor()))

        val id = requireNotNull(dao.getByUrl("http://192.168.1.50:8768/live-audio.aac")).id
        assertEquals("s3cret", passwords.pairs[id]?.password)
    }

    @Test
    fun importProtectedDescriptorWithoutPassword_recordsTheUserOnly() = runTest {
        importUseCase(serializer.serialize(protectedDescriptor()))

        val id = requireNotNull(dao.getByUrl("http://192.168.1.50:8768/live-audio.aac")).id
        assertEquals(BroadcastPasswordStore.StoredPair("listener", null), passwords.pairs[id])
    }

    @Test
    fun importOwnProtectedDescriptor_keepsTheAccountPairFromTheBox() = runTest {
        val own = protectedDescriptor().copy(credentials = BroadcastCredentialsDto("account", "own-secret"))

        importUseCase(serializer.serialize(own))

        val id = requireNotNull(dao.getByUrl("http://192.168.1.50:8768/live-audio.aac")).id
        assertEquals(BroadcastPasswordStore.StoredPair("account", "own-secret"), passwords.pairs[id])
    }

    @Test
    fun importUnprotectedDescriptor_storesNoPair() = runTest {
        importUseCase(serializer.serialize(protectedDescriptor().copy(auth = null)), password = "ignored")

        assertEquals(emptyMap<String, BroadcastPasswordStore.StoredPair>(), passwords.pairs)
    }

    @Test
    fun needsPassword_asksOnlyForAProtectedDescriptorWithNoPairOnThisDevice() = runTest {
        val protected = serializer.serialize(protectedDescriptor())
        val own = serializer.serialize(
            protectedDescriptor().copy(credentials = BroadcastCredentialsDto("account", "own-secret")),
        )

        assertEquals(true, importUseCase.needsPassword(protected))
        assertEquals(false, importUseCase.needsPassword(own))
        assertEquals(false, importUseCase.needsPassword(serializer.serialize(protectedDescriptor().copy(auth = null))))
        importUseCase(protected, password = "s3cret")
        assertEquals(false, importUseCase.needsPassword(protected))
    }

    @Test
    fun replacePassword_keepsTheRecordedUserAndTheNewPassword() = runTest {
        importUseCase(serializer.serialize(protectedDescriptor()), password = "old")
        val id = requireNotNull(dao.getByUrl("http://192.168.1.50:8768/live-audio.aac")).id

        assertEquals(true, importUseCase.replacePassword(id, "new"))
        assertEquals(BroadcastPasswordStore.StoredPair("listener", "new"), passwords.pairs[id])
        assertEquals(false, importUseCase.replacePassword("unknown-row", "new"))
    }

    @Test
    fun importFromValidCompressedPayload_addsOrdinaryStreamSourceEntity() = runTest {
        val dto = BroadcastDescriptorDto(
            schemaVersion = 1,
            url = "http://192.168.1.50:8768/live-audio.aac",
            title = "My Phone Broadcast",
            mode = "AUDIO_ONLY"
        )
        val compressed = serializer.serializeCompressed(dto)

        val result = importUseCase(compressed)
        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Success, result)

        val entity: StreamSourceEntity? = dao.getByUrl("http://192.168.1.50:8768/live-audio.aac")
        assertNotNull(entity)
        assertEquals("My Phone Broadcast", entity?.title)
        assertEquals("AUDIO", entity?.mediaKind)
        assertEquals("MANUAL", entity?.sourceOrigin)
    }

    @Test
    fun importDuplicateUrl_returnsDuplicateResult() = runTest {
        val dto = BroadcastDescriptorDto(
            schemaVersion = 1,
            url = "http://192.168.1.50:8768/live-audio.aac",
            title = "My Phone Broadcast",
            mode = "AUDIO_ONLY"
        )
        val rawJson = serializer.serialize(dto)

        val result1 = importUseCase(rawJson)
        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Success, result1)

        val result2 = importUseCase(rawJson)
        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Duplicate, result2)
    }

    @Test
    fun importInvalidPayload_returnsInvalidDescriptor() = runTest {
        val result = importUseCase("NOT_A_VALID_DESCRIPTOR")
        assertEquals(ImportStreamBroadcastUseCase.ImportResult.InvalidDescriptor, result)
    }

    @Test
    fun importNewerSchemaVersion_isDistinguishedFromGarbage() = runTest {
        val dto = BroadcastDescriptorDto(
            schemaVersion = BroadcastDescriptorParser.SUPPORTED_SCHEMA_VERSION + 1,
            url = "http://192.168.1.50:8768/live-audio.aac",
            title = "Future Broadcast",
            mode = "AUDIO_ONLY"
        )

        val result = importUseCase(serializer.serialize(dto))

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.UnsupportedVersion, result)
    }

    // LIVE-BROADCAST 1.1: a schemaVersion 2 descriptor is refused before any field is used, nothing is imported,
    // and the refusal shown is the canonical format-unsupported text.
    @Test
    fun importSchemaVersionTwo_importsNothingAndMapsToFormatUnsupported() = runTest {
        val dto = watchDto(FIRST_URL, endpoints = exchangeEndpoints("a"))
            .copy(schemaVersion = 2, auth = BroadcastAuthDto(user = "listener"))

        val result = importUseCase(serializer.serializeCompressed(dto), password = "s3cret")

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.UnsupportedVersion, result)
        assertEquals(0, dao.observeAll().first().size)
        assertEquals(emptyMap<String, BroadcastPasswordStore.StoredPair>(), passwords.pairs)
        val shown = RuntimeEnvironment.getApplication().getString(
            ExchangeMessageText.what(ExchangeMessage.FORMAT_UNSUPPORTED),
        )
        assertEquals(
            "This format is newer than this program supports. Nothing was imported. Use a compatible program.",
            shown,
        )
    }

    // S2813: the four ways a scanned descriptor can meet the catalog. They differ only in stored
    // state, which is exactly what a device walk cannot tell apart.

    @Test
    fun importFromUnknownDevice_recordsTheDeviceOnTheNewRow() = runTest {
        val result = importUseCase(serializer.serialize(watchDto(FIRST_URL)))

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Success, result)
        assertEquals(WATCH_ID, dao.getByUrl(FIRST_URL)?.sourceDeviceId)
    }

    @Test
    fun importFromKnownDeviceOnANewAddress_refreshesTheRowInsteadOfAddingOne() = runTest {
        importUseCase(serializer.serialize(watchDto(FIRST_URL)))
        val before = dao.getByUrl(FIRST_URL)
        repo.pinToTop(requireNotNull(before).id)

        val result = importUseCase(serializer.serialize(watchDto(SECOND_URL)))

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Updated, result)
        assertEquals("the watch must still own exactly one row", 1, dao.observeAll().first().size)
        val after = dao.getByUrl(SECOND_URL)
        assertEquals(before.id, after?.id)
        assertEquals("the pin must survive the address change", true, after?.pinned)
    }

    @Test
    fun importFromKnownDeviceOnTheSameAddress_isADuplicate() = runTest {
        importUseCase(serializer.serialize(watchDto(FIRST_URL)))

        val result = importUseCase(serializer.serialize(watchDto(FIRST_URL)))

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Duplicate, result)
    }

    @Test
    fun importWithoutASourceId_behavesExactlyAsBefore() = runTest {
        val first = importUseCase(serializer.serialize(watchDto(FIRST_URL, sourceId = null)))
        val second = importUseCase(serializer.serialize(watchDto(SECOND_URL, sourceId = null)))

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Success, first)
        assertEquals("a nameless source still adds a second row", 2, dao.observeAll().first().size)
        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Success, second)
    }

    // S2868: a row created while the watch titled itself with its model code takes the node name on
    // the next visit; a row the user renamed keeps the user's name.

    @Test
    fun importFromKnownDevice_replacesAStoredModelCodeWithTheOfferedName() = runTest {
        importUseCase(serializer.serialize(watchDto(FIRST_URL, title = "SM-L310")))

        val result = importUseCase(serializer.serialize(watchDto(SECOND_URL, title = "Galaxy Watch7")))

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Updated, result)
        assertEquals("Galaxy Watch7", dao.getByUrl(SECOND_URL)?.title)
    }

    @Test
    fun importFromKnownDeviceOnTheSameAddress_stillReplacesAModelCode() = runTest {
        importUseCase(serializer.serialize(watchDto(FIRST_URL, title = "SM-L310")))

        val result = importUseCase(serializer.serialize(watchDto(FIRST_URL, title = "Galaxy Watch7")))

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Updated, result)
        assertEquals("Galaxy Watch7", dao.getByUrl(FIRST_URL)?.title)
    }

    @Test
    fun importFromKnownDevice_neverOverwritesAUserRename() = runTest {
        importUseCase(serializer.serialize(watchDto(FIRST_URL, title = "SM-L310")))
        dao.updateTitle(requireNotNull(dao.getByUrl(FIRST_URL)).id, "Kitchen watch")

        val result = importUseCase(serializer.serialize(watchDto(FIRST_URL, title = "Galaxy Watch7")))

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Duplicate, result)
        assertEquals("Kitchen watch", dao.getByUrl(FIRST_URL)?.title)
    }

    // S4160: the descriptor's endpoint list is the channel's way in from any network.

    @Test
    fun importWithExchangeEndpoints_keepsTheWholeListInOrder() = runTest {
        val payload = serializer.serializeCompressed(watchDto(FIRST_URL, endpoints = exchangeEndpoints("a")))
        val result = importUseCase(payload)

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Success, result)
        val stored = BroadcastEndpointCodec.decode(dao.getByUrl(FIRST_URL)?.broadcastEndpoints)
        assertEquals(listOf("HTTP", "RELAY", "TUNNEL"), stored?.map { it.transport })
        assertEquals(FINGERPRINT, stored?.get(1)?.certFingerprint)
        assertEquals(FIRST_URL, stored?.get(2)?.inner)
    }

    @Test
    fun importOfTheSourcesNextBroadcast_replacesTheStoredEndpoints() = runTest {
        importUseCase(serializer.serialize(watchDto(FIRST_URL, endpoints = exchangeEndpoints("a"))))

        val result = importUseCase(serializer.serialize(watchDto(FIRST_URL, endpoints = exchangeEndpoints("b"))))

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Updated, result)
        assertEquals(1, dao.observeAll().first().size)
        val stored = BroadcastEndpointCodec.decode(dao.getByUrl(FIRST_URL)?.broadcastEndpoints)
        assertEquals(true, stored?.get(1)?.url?.contains("/v2/b/b/"))
    }

    @Test
    fun importWithoutAnEndpointList_leavesTheColumnNull() = runTest {
        importUseCase(serializer.serialize(watchDto(FIRST_URL)))

        assertNull(dao.getByUrl(FIRST_URL)?.broadcastEndpoints)
    }

    @Test
    fun importWithEndpointsAndNoSourceId_refreshesTheRowOfTheSameAddress() = runTest {
        importUseCase(serializer.serialize(watchDto(FIRST_URL, sourceId = null, endpoints = exchangeEndpoints("a"))))

        val result = importUseCase(
            serializer.serialize(watchDto(FIRST_URL, sourceId = null, endpoints = exchangeEndpoints("b")))
        )

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Updated, result)
        assertEquals(1, dao.observeAll().first().size)
    }

    // S4289: the descriptor's mode decides the row's kind on import and on every refresh.

    @Test
    fun importVideoBroadcast_storesAVideoKindEvenWhenTheUrlHasNoExtension() = runTest {
        importUseCase(serializer.serialize(watchDto(LIVE_URL, mode = "VIDEO_AUDIO")))

        assertEquals("VIDEO", dao.getByUrl(LIVE_URL)?.mediaKind)
    }

    @Test
    fun importVideoOnlyBroadcastOverRtsp_keepsTheRtspKind() = runTest {
        importUseCase(serializer.serialize(watchDto(RTSP_URL, mode = "VIDEO_ONLY")))

        assertEquals("RTSP", dao.getByUrl(RTSP_URL)?.mediaKind)
    }

    @Test
    fun importOfABroadcastThatSwitchedFromAudioToVideo_refreshesTheKindAndKeepsTheRest() = runTest {
        importUseCase(serializer.serialize(watchDto(LIVE_URL, title = "Kitchen watch", mode = "AUDIO_ONLY")))
        val before = requireNotNull(dao.getByUrl(LIVE_URL))
        repo.pinToTop(before.id)

        val video = watchDto(LIVE_URL, title = "Kitchen watch", mode = "VIDEO_AUDIO")
        val result = importUseCase(serializer.serialize(video))

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Updated, result)
        assertEquals(1, dao.observeAll().first().size)
        val after = requireNotNull(dao.getByUrl(LIVE_URL))
        assertEquals(before.id, after.id)
        assertEquals("VIDEO", after.mediaKind)
        assertEquals("Kitchen watch", after.title)
        assertEquals("the pin must survive the kind refresh", true, after.pinned)
    }

    @Test
    fun importOfABroadcastThatSwitchedFromVideoToAudio_refreshesTheKindBack() = runTest {
        importUseCase(serializer.serialize(watchDto(LIVE_URL, mode = "VIDEO_AUDIO")))

        val result = importUseCase(serializer.serialize(watchDto(LIVE_URL, mode = "AUDIO_ONLY")))

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Updated, result)
        assertEquals("AUDIO", dao.getByUrl(LIVE_URL)?.mediaKind)
    }

    @Test
    fun importOfABroadcastWhoseKindDidNotChange_isADuplicate() = runTest {
        importUseCase(serializer.serialize(watchDto(LIVE_URL, mode = "VIDEO_AUDIO")))

        val result = importUseCase(serializer.serialize(watchDto(LIVE_URL, mode = "VIDEO_AUDIO")))

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Duplicate, result)
    }

    @Test
    fun importOverwritesATypeTheUserChoseInTheEditDialog() = runTest {
        importUseCase(serializer.serialize(watchDto(LIVE_URL, mode = "AUDIO_ONLY")))
        val typed = requireNotNull(dao.getByUrl(LIVE_URL))
        repo.updateUserFields(typed.id, typed.url, typed.title, "VIDEO", typed.category)

        val result = importUseCase(serializer.serialize(watchDto(LIVE_URL, mode = "AUDIO_ONLY")))

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Updated, result)
        assertEquals("AUDIO", dao.getByUrl(LIVE_URL)?.mediaKind)
    }

    @Test
    fun importThatRefreshesTheKind_keepsTheCategoryTheUserTyped() = runTest {
        importUseCase(serializer.serialize(watchDto(LIVE_URL, mode = "AUDIO_ONLY")))
        val typed = requireNotNull(dao.getByUrl(LIVE_URL))
        repo.updateUserFields(typed.id, typed.url, typed.title, "VIDEO", "Cameras")

        importUseCase(serializer.serialize(watchDto(LIVE_URL, mode = "AUDIO_ONLY")))

        val after = requireNotNull(dao.getByUrl(LIVE_URL))
        assertEquals("AUDIO", after.mediaKind)
        assertEquals("Cameras", after.category)
    }

    @Test
    fun importOfAKnownDeviceOnANewAddressAndANewMode_movesTheRowAndRefreshesTheKind() = runTest {
        importUseCase(serializer.serialize(watchDto(FIRST_URL, mode = "AUDIO_ONLY")))
        val before = requireNotNull(dao.getByUrl(FIRST_URL))
        repo.pinToTop(before.id)

        val result = importUseCase(serializer.serialize(watchDto(LIVE_URL, mode = "VIDEO_AUDIO")))

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Updated, result)
        val after = requireNotNull(dao.getByUrl(LIVE_URL))
        assertEquals(before.id, after.id)
        assertEquals("VIDEO", after.mediaKind)
        assertEquals("the pin must survive the move", true, after.pinned)
    }

    @Test
    fun importWithAModeThisAppDoesNotKnow_keepsTheStoredKindAndClassifiesANewRowByUrl() = runTest {
        importUseCase(serializer.serialize(watchDto(LIVE_URL, mode = "FUTURE_MODE")))
        assertEquals("AUDIO", dao.getByUrl(LIVE_URL)?.mediaKind)
        importUseCase(serializer.serialize(watchDto(LIVE_URL, mode = "VIDEO_AUDIO")))

        val result = importUseCase(serializer.serialize(watchDto(LIVE_URL, mode = "FUTURE_MODE")))

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Duplicate, result)
        assertEquals("VIDEO", dao.getByUrl(LIVE_URL)?.mediaKind)
    }

    @Test
    fun listingImport_bindsTheRowToItsEntry() = runTest {
        val dto = watchDto(FIRST_URL, endpoints = exchangeEndpoints(FIRST_BROADCAST))

        val result = importUseCase(serializer.serialize(dto), listing = binding(FIRST_BROADCAST))

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Success, result)
        val row = requireNotNull(dao.getByUrl(FIRST_URL))
        assertEquals(ENTRY_A, row.exchangeEntryId)
        assertEquals(FIRST_BROADCAST, row.exchangeBroadcastId)
    }

    @Test
    fun restartedSource_rebindsItsOneRowToTheNewBroadcast() = runTest {
        importUseCase(
            serializer.serialize(watchDto(FIRST_URL, endpoints = exchangeEndpoints(FIRST_BROADCAST))),
            listing = binding(FIRST_BROADCAST),
        )
        val before = requireNotNull(dao.getByUrl(FIRST_URL))

        val result = importUseCase(
            serializer.serialize(watchDto(SECOND_URL, endpoints = exchangeEndpoints(SECOND_BROADCAST))),
            listing = binding(SECOND_BROADCAST),
        )

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Updated, result)
        val after = requireNotNull(dao.getBySourceDeviceId(WATCH_ID))
        assertEquals(before.id, after.id)
        assertEquals(SECOND_BROADCAST, after.exchangeBroadcastId)
        assertEquals(ENTRY_A, after.exchangeEntryId)
    }

    @Test
    fun handImport_keepsTheBindingAlreadyStored() = runTest {
        val dto = watchDto(FIRST_URL, endpoints = exchangeEndpoints(FIRST_BROADCAST))
        importUseCase(serializer.serialize(dto), listing = binding(FIRST_BROADCAST))

        importUseCase(serializer.serialize(dto))

        val row = requireNotNull(dao.getByUrl(FIRST_URL))
        assertEquals(ENTRY_A, row.exchangeEntryId)
        assertEquals(FIRST_BROADCAST, row.exchangeBroadcastId)
    }

    @Test
    fun handImport_bindsNothing() = runTest {
        importUseCase(serializer.serialize(watchDto(FIRST_URL, endpoints = exchangeEndpoints(FIRST_BROADCAST))))

        val row = requireNotNull(dao.getByUrl(FIRST_URL))
        assertNull(row.exchangeEntryId)
        assertNull(row.exchangeBroadcastId)
    }

    @Test
    fun addressHeldByAnotherSource_isNeverMerged() = runTest {
        importUseCase(serializer.serialize(watchDto(FIRST_URL, endpoints = exchangeEndpoints(FIRST_BROADCAST))))
        val held = requireNotNull(dao.getByUrl(FIRST_URL))
        val other = watchDto(
            FIRST_URL,
            sourceId = OTHER_SOURCE_ID,
            title = "Other phone",
            endpoints = exchangeEndpoints(SECOND_BROADCAST),
        )

        val result = importUseCase(serializer.serialize(other), listing = binding(SECOND_BROADCAST))

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Duplicate, result)
        val after = requireNotNull(dao.getByUrl(FIRST_URL))
        assertEquals(held, after)
        assertNull(dao.getBySourceDeviceId(OTHER_SOURCE_ID))
    }

    // S4675: an opened relay key or tunnel pin is saved behind the device's box and nowhere else.

    @Test
    fun importWithSealedEndpoints_savesNoClearSecretAndTheRowPlaysAfterARestart() = runTest {
        val payload = serializer.serializeCompressed(watchDto(FIRST_URL, endpoints = sealedEndpoints(GROUP_KEY)))

        val result = importUseCase(payload)

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Success, result)
        val stored = requireNotNull(dao.getByUrl(FIRST_URL)?.broadcastEndpoints)
        assertFalse(stored.contains(GROUP_KEY))
        assertFalse(stored.contains(FINGERPRINT.removePrefix("SHA256:").take(PIN_FRAGMENT)))
        val relay = BroadcastExchangeEndpoints.playOrder(stored, FIRST_URL)
            .filterIsInstance<BroadcastExchangeEndpoint.Relay>().single()
        assertEquals(GROUP_KEY, relay.groupKey)
    }

    @Test
    fun importThatCannotSealTheKeys_savesNothingAndLeavesTheKnownRowAsItWas() = runTest {
        importUseCase(serializer.serialize(watchDto(FIRST_URL, endpoints = exchangeEndpoints("a"))))
        val before = requireNotNull(dao.getByUrl(FIRST_URL))
        sealBox.sealOk = false

        val result = importUseCase(serializer.serialize(watchDto(SECOND_URL, endpoints = sealedEndpoints(GROUP_KEY))))

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.SecretStorageUnavailable, result)
        assertEquals(before, dao.getByUrl(FIRST_URL))
        assertNull(dao.getByUrl(SECOND_URL))
        assertEquals(1, dao.observeAll().first().size)
    }

    @Test
    fun importThatCannotSealTheKeys_doesNotMoveOrRenameTheRowItWouldHaveRefreshed() = runTest {
        importUseCase(serializer.serialize(watchDto(FIRST_URL, title = "Kitchen", endpoints = exchangeEndpoints("a"))))
        val before = requireNotNull(dao.getByUrl(FIRST_URL))
        sealBox.sealOk = false

        val result = importUseCase(
            serializer.serialize(watchDto(SECOND_URL, title = "Moved", endpoints = sealedEndpoints(GROUP_KEY)))
        )

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.SecretStorageUnavailable, result)
        assertEquals(before, dao.getBySourceDeviceId(WATCH_ID))
    }

    @Test
    fun importOfTheSameSealedBroadcastAgain_isADuplicateNotAnUpdate() = runTest {
        importUseCase(serializer.serialize(watchDto(FIRST_URL, endpoints = sealedEndpoints(GROUP_KEY))))
        val stored = dao.getByUrl(FIRST_URL)?.broadcastEndpoints

        val again = importUseCase(serializer.serialize(watchDto(FIRST_URL, endpoints = sealedEndpoints(GROUP_KEY))))

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Duplicate, again)
        assertEquals(stored, dao.getByUrl(FIRST_URL)?.broadcastEndpoints)
    }

    @Test
    fun importOfABroadcastWhoseSavedKeyWasLost_restoresItFromTheDescriptor() = runTest {
        importUseCase(serializer.serialize(watchDto(FIRST_URL, endpoints = sealedEndpoints(GROUP_KEY))))
        sealBox.loseKey()

        val result = importUseCase(serializer.serialize(watchDto(FIRST_URL, endpoints = sealedEndpoints(GROUP_KEY))))

        assertEquals(ImportStreamBroadcastUseCase.ImportResult.Updated, result)
        val relay = BroadcastExchangeEndpoints.playOrder(dao.getByUrl(FIRST_URL)?.broadcastEndpoints, FIRST_URL)
            .filterIsInstance<BroadcastExchangeEndpoint.Relay>().single()
        assertEquals(GROUP_KEY, relay.groupKey)
    }

    private fun sealedEndpoints(key: String) = listOf(
        BroadcastEndpointDto(url = FIRST_URL, transport = "HTTP"),
        BroadcastEndpointDto(
            url = "https://exchange.example.org:8443/v2/b/$FIRST_BROADCAST/stream",
            transport = "RELAY",
            seal = BroadcastSealDto(key = key),
        ),
        BroadcastEndpointDto(
            url = "fmsx://exchange.example.org:8443/b/$FIRST_BROADCAST/http",
            transport = "TUNNEL",
            inner = FIRST_URL,
            seal = BroadcastSealDto(pin = FINGERPRINT),
        ),
    )

    private fun binding(broadcastId: String) = ImportStreamBroadcastUseCase.ListingBinding(ENTRY_A, broadcastId)

    private fun exchangeEndpoints(broadcastId: String) = listOf(
        BroadcastEndpointDto(url = FIRST_URL, transport = "HTTP"),
        BroadcastEndpointDto(
            url = "https://exchange.example.org:8443/v2/b/$broadcastId/stream",
            transport = "RELAY",
            targetLatencyMs = 2000,
            certFingerprint = FINGERPRINT,
        ),
        BroadcastEndpointDto(
            url = "fmsx://exchange.example.org:8443/b/$broadcastId/http",
            transport = "TUNNEL",
            inner = FIRST_URL,
            certFingerprint = FINGERPRINT,
        ),
    )

    private fun watchDto(
        url: String,
        sourceId: String? = WATCH_ID,
        title: String = "Galaxy Watch",
        endpoints: List<BroadcastEndpointDto>? = null,
        mode: String = "AUDIO_ONLY",
    ) = BroadcastDescriptorDto(
        schemaVersion = 1,
        url = url,
        title = title,
        mode = mode,
        sourceId = sourceId,
        endpoints = endpoints,
    )

    private companion object {
        const val RELAY_URL = "https://exchange.example.org:8443/v2/b/AbCdEfGh12/stream"
        const val FUTURE = "2099-01-01T00:00:00Z"
        const val FUTURE_MS = 4_070_908_800_000L
        const val PAST = "2001-01-01T00:00:00Z"
        const val WATCH_ID = "6f1a8f0e-0f4e-4a2b-9d1c-2b7f1a8f0e00"
        const val FIRST_URL = "http://192.168.1.77:41000/live-audio.aac"
        const val SECOND_URL = "http://192.168.1.77:52311/live-audio.aac"
        const val LIVE_URL = "http://192.168.1.77:41000/live"
        const val RTSP_URL = "rtsp://192.168.1.77:8554/live"
        const val FINGERPRINT = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
        const val GROUP_KEY = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        const val PIN_FRAGMENT = 16
        const val ENTRY_A = "exchange.example.org:8443|alice"
        const val FIRST_BROADCAST = "AbCdEfGh12"
        const val SECOND_BROADCAST = "ZyXwVuTs98"
        const val OTHER_SOURCE_ID = "0b2c4d6e-8f10-4a2b-9d1c-3c4d5e6f7a80"
    }
}
