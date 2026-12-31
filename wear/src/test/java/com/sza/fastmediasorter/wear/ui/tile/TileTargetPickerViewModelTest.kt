package com.sza.fastmediasorter.wear.ui.tile

import androidx.lifecycle.SavedStateHandle
import com.sza.fastmediasorter.wear.data.repository.WearFaviconAtlasStore
import com.sza.fastmediasorter.wear.data.repository.WearStreamPinsRepository
import com.sza.fastmediasorter.wear.domain.capability.WearRestrictedCapabilities
import com.sza.fastmediasorter.wear.domain.model.NetworkSource
import com.sza.fastmediasorter.wear.domain.model.NetworkSourceType
import com.sza.fastmediasorter.wear.domain.model.WearFaceSlotOption
import com.sza.fastmediasorter.wear.domain.model.WearFaceSlots
import com.sza.fastmediasorter.wear.domain.model.WearSourceTombstonePayload
import com.sza.fastmediasorter.wear.domain.model.WearStreamChannel
import com.sza.fastmediasorter.wear.domain.model.WearTileKind
import com.sza.fastmediasorter.wear.domain.model.WearTileTargetRef
import com.sza.fastmediasorter.wear.domain.model.foldWearStreamIdentity
import com.sza.fastmediasorter.wear.domain.repository.NetworkSourceRepository
import com.sza.fastmediasorter.wear.domain.repository.WearStreamChannelRepository
import com.sza.fastmediasorter.wear.domain.repository.WearTileAssignmentRepository
import com.sza.fastmediasorter.wear.domain.usecase.RequestWearTileRefreshUseCase
import com.sza.fastmediasorter.wear.ui.navigation.WearRoutes
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TileTargetPickerViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var tileAssignmentRepository: PickerFakeTileAssignmentRepository
    private lateinit var networkSourceRepository: PickerFakeNetworkSourceRepository
    private lateinit var wearStreamChannelRepository: PickerFakeWearStreamChannelRepository
    private lateinit var refreshUseCase: RequestWearTileRefreshUseCase
    private lateinit var streamPinsRepository: WearStreamPinsRepository
    private lateinit var faviconAtlasStore: WearFaviconAtlasStore

    private val sampleChannels = listOf(
        WearStreamChannel(id = "ch1", name = "Jazz FM", url = "https://jazz.example/1", mediaKind = "AUDIO"),
        WearStreamChannel(id = "ch2", name = "Rock Radio", url = "https://rock.example/2", mediaKind = "AUDIO"),
        WearStreamChannel(id = "ch3", name = "News TV", url = "https://news.example/3.m3u8", mediaKind = "VIDEO")
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        tileAssignmentRepository = PickerFakeTileAssignmentRepository()
        networkSourceRepository = PickerFakeNetworkSourceRepository()
        wearStreamChannelRepository = PickerFakeWearStreamChannelRepository()
        refreshUseCase = mockk(relaxed = true)
        streamPinsRepository = mockk()
        faviconAtlasStore = mockk()
        every { streamPinsRepository.getWatchPins() } returns emptySet()
        every { streamPinsRepository.observePhonePins() } returns MutableStateFlow(emptySet())
        every { faviconAtlasStore.atlasFile() } returns null
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createViewModel(kind: WearTileKind) = TileTargetPickerViewModel(
        savedStateHandle = SavedStateHandle(mapOf(WearRoutes.ARG_TILE_KIND to kind.name)),
        networkSourceRepository = networkSourceRepository,
        wearStreamChannelRepository = wearStreamChannelRepository,
        wearTileAssignmentRepository = tileAssignmentRepository,
        requestWearTileRefreshUseCase = refreshUseCase,
        capabilities = PickerFakeCapabilities(),
        streamPinsRepository = streamPinsRepository,
        faviconAtlasStore = faviconAtlasStore
    )

    @Test
    fun selectResourceAssignsAndRequestsRefresh() = runTest {
        val source = NetworkSource(
            id = "s1",
            name = "NAS",
            type = NetworkSourceType.SMB,
            server = "192.168.1.1",
            port = 445,
            username = "",
            password = "",
            shareName = "share",
            basePath = "/"
        )
        networkSourceRepository.sourceList = listOf(source)

        val viewModel = createViewModel(WearTileKind.RESOURCE)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, viewModel.uiState.value.rows.size)
        assertFalse(viewModel.uiState.value.hasAnyChannels)
        viewModel.selectResource(source)
        testDispatcher.scheduler.advanceUntilIdle()

        val assigned = tileAssignmentRepository.assignmentFor(WearTileKind.RESOURCE)
        assertTrue(assigned is WearTileTargetRef.Resource)
        val resourceRef = assigned as WearTileTargetRef.Resource
        assertEquals("s1", resourceRef.id)
        assertEquals("192.168.1.1", resourceRef.server)
        verify { refreshUseCase(WearTileKind.RESOURCE) }
    }

    @Test
    fun selectStreamAssignsAndRequestsRefresh() = runTest {
        val channel = WearStreamChannel(
            id = "c1",
            name = "Radio",
            url = "http://stream.test/live",
            mediaKind = "AUDIO"
        )
        wearStreamChannelRepository.channels = listOf(channel)

        val viewModel = createViewModel(WearTileKind.STREAM)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, viewModel.uiState.value.rows.size)
        assertTrue(viewModel.uiState.value.hasAnyChannels)
        viewModel.selectStream(channel)
        testDispatcher.scheduler.advanceUntilIdle()

        val assigned = tileAssignmentRepository.assignmentFor(WearTileKind.STREAM)
        assertTrue(assigned is WearTileTargetRef.Stream)
        val streamRef = assigned as WearTileTargetRef.Stream
        assertEquals("http://stream.test/live", streamRef.normalizedUrl)
        verify { refreshUseCase(WearTileKind.STREAM) }
    }

    @Test
    fun streamPickerFiltersAndClearsQuery() = runTest {
        wearStreamChannelRepository.channels = sampleChannels

        val viewModel = createViewModel(WearTileKind.STREAM)
        testDispatcher.scheduler.advanceUntilIdle()

        assertFalse(viewModel.uiState.value.isLoading)
        assertTrue(viewModel.uiState.value.hasAnyChannels)
        assertEquals(3, viewModel.uiState.value.rows.size)

        viewModel.setQuery("jazz")
        val filtered = viewModel.uiState.value
        assertEquals("jazz", filtered.query)
        assertTrue(filtered.hasAnyChannels)
        assertEquals(1, filtered.rows.size)
        assertEquals("ch1", (filtered.rows.single() as PickerRow.StreamRow).channel.id)

        viewModel.clearQuery()
        val cleared = viewModel.uiState.value
        assertEquals("", cleared.query)
        assertEquals(3, cleared.rows.size)
    }

    @Test
    fun watchPinsComeBeforePhonePinsWithAndWithoutQuery() = runTest {
        wearStreamChannelRepository.channels = sampleChannels
        every { streamPinsRepository.getWatchPins() } returns
            setOf(foldWearStreamIdentity(sampleChannels[2].url))
        every { streamPinsRepository.observePhonePins() } returns
            MutableStateFlow(setOf(foldWearStreamIdentity(sampleChannels[1].url)))

        val viewModel = createViewModel(WearTileKind.STREAM)
        testDispatcher.scheduler.advanceUntilIdle()

        fun ids() = viewModel.uiState.value.rows.map { (it as PickerRow.StreamRow).channel.id }
        assertEquals(listOf("ch3", "ch2", "ch1"), ids())

        viewModel.setQuery("example")
        assertEquals(listOf("ch3", "ch2", "ch1"), ids())
    }

    @Test
    fun channelWithoutCachedAtlasReturnsNullArtwork() = runTest {
        wearStreamChannelRepository.channels = sampleChannels

        val viewModel = createViewModel(WearTileKind.STREAM)
        testDispatcher.scheduler.advanceUntilIdle()

        assertNull(viewModel.getChannelArtwork(sampleChannels.first()))
    }

    @Test
    fun favouritesKindFinishesImmediately() = runTest {
        val viewModel = createViewModel(WearTileKind.FAVOURITES)

        assertEquals(WearTileKind.FAVOURITES, viewModel.kind)
    }
}

private class PickerFakeTileAssignmentRepository : WearTileAssignmentRepository {
    private val assignments = mutableMapOf<WearTileKind, WearTileTargetRef>()
    override suspend fun assignmentFor(kind: WearTileKind): WearTileTargetRef? = assignments[kind]
    override suspend fun assign(kind: WearTileKind, ref: WearTileTargetRef) {
        assignments[kind] = ref
    }
}

@Suppress("EmptyFunctionBlock", "UnusedParameter")
private class PickerFakeNetworkSourceRepository : NetworkSourceRepository {
    var sourceList = listOf<NetworkSource>()
    override suspend fun getAllSources(): List<NetworkSource> = sourceList
    override fun observeSources(): Flow<List<NetworkSource>> = emptyFlow()
    override suspend fun getSourceById(id: String): NetworkSource? = sourceList.find { it.id == id }
    override suspend fun addSource(source: NetworkSource) {}
    override suspend fun updateSource(source: NetworkSource) {}
    override suspend fun upsertSource(source: NetworkSource) {}
    override suspend fun deleteSource(id: String) {}
    override suspend fun deleteSourceWithTombstone(id: String, deletedAt: Long) {}
    override suspend fun getTombstones(): List<WearSourceTombstonePayload> = emptyList()
    override suspend fun recordTombstone(tombstone: WearSourceTombstonePayload) {}
    override suspend fun removeTombstone(id: String) {}
    override suspend fun testConnection(source: NetworkSource): Result<Boolean> = Result.success(true)
}

@Suppress("EmptyFunctionBlock", "UnusedParameter")
private class PickerFakeWearStreamChannelRepository : WearStreamChannelRepository {
    var channels = listOf<WearStreamChannel>()
    override suspend fun getAllChannels(): List<WearStreamChannel> = channels
    override fun observeChannels(): Flow<List<WearStreamChannel>> = emptyFlow()
    override suspend fun saveChannels(channels: List<WearStreamChannel>) {}
    override suspend fun clear() {}
    override suspend fun upsertChannel(channel: WearStreamChannel): Boolean = true
}

/**
 * S3178: the offering build, so these tests keep exercising the picker rather than its new early exit.
 * The store variant's answer is asserted in wear/src/testStandard/, beside the flavor that gives it.
 */
private class PickerFakeCapabilities : WearRestrictedCapabilities {
    override val offersCredentialEntry: Boolean = true
    override val offersBodySensorDiagnostics: Boolean = true
    override val locksSystemShade: Boolean = true
    override val offersHealthFeatures: Boolean = true
    override val offersMediaAccess: Boolean = true
    override val offersVoiceRecording: Boolean = true
    override val startsListeningAutomatically: Boolean = true
    override val offersRemoteSources: Boolean = true
    override val offersDeviceDiagnostics: Boolean = true
    override val offersNearbyDeviceState: Boolean = true
    override val offersScreenCapture: Boolean = true
    override val offersContentTransfer: Boolean = true
    override val offersExternalEntryPoints: Boolean = true

    // S3362: the picker never reads this one; it is answered because the contract has it.
    override val offersScreenTakeoverPrograms: Boolean = true
    override val faceSlotDefaults: List<WearFaceSlotOption> = WearFaceSlots.DEFAULT_OPTIONS
}
