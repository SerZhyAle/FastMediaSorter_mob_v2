package com.sza.fastmediasorter.wear.domain.usecase

import com.sza.fastmediasorter.wear.domain.model.LastUsedKind
import com.sza.fastmediasorter.wear.domain.model.LastUsedResource
import com.sza.fastmediasorter.wear.domain.model.NetworkSource
import com.sza.fastmediasorter.wear.domain.model.NetworkSourceType
import com.sza.fastmediasorter.wear.domain.model.SOURCE_ID_LOCAL
import com.sza.fastmediasorter.wear.domain.model.WearComplicationContent
import com.sza.fastmediasorter.wear.domain.model.WearComplicationKind
import com.sza.fastmediasorter.wear.domain.model.WearDestinationId
import com.sza.fastmediasorter.wear.domain.model.WearFavoriteRecord
import com.sza.fastmediasorter.wear.domain.model.WearLaunchTarget
import com.sza.fastmediasorter.wear.domain.model.WearNowPlaying
import com.sza.fastmediasorter.wear.domain.model.WearNowPlayingFileTarget
import com.sza.fastmediasorter.wear.domain.model.WearStreamChannel
import com.sza.fastmediasorter.wear.domain.model.WearTileTargetRef
import com.sza.fastmediasorter.wear.domain.repository.NetworkSourceRepository
import com.sza.fastmediasorter.wear.domain.repository.WearFavoritesRepository
import com.sza.fastmediasorter.wear.domain.repository.WearNowPlayingRepository
import com.sza.fastmediasorter.wear.domain.repository.WearPreferencesRepository
import com.sza.fastmediasorter.wear.domain.repository.WearStreamChannelRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LoadWearComplicationContentUseCaseTest {

    private val mockPrefsRepository: WearPreferencesRepository = mockk()
    private val mockNetworkSourceRepository: NetworkSourceRepository = mockk()
    private val mockFavoritesRepository: WearFavoritesRepository = mockk()
    private val mockNowPlayingRepository: WearNowPlayingRepository = mockk()
    private val mockStreamChannelRepository: WearStreamChannelRepository = mockk()

    private lateinit var resolveLastUsedResourceUseCase: ResolveLastUsedResourceUseCase
    private lateinit var useCase: LoadWearComplicationContentUseCase

    @Before
    fun setUp() {
        // S2499: the resolver reads the channel store too. Empty here, so every case in this file keeps
        // describing a watch with no channels rather than one whose channel store was never asked.
        every { mockStreamChannelRepository.observeChannels() } returns flowOf(emptyList())
        every { mockPrefsRepository.lastUsedResources } returns flowOf(emptyList())
        every { mockNetworkSourceRepository.observeSources() } returns flowOf(emptyList())
        coEvery { mockStreamChannelRepository.getAllChannels() } returns emptyList()

        resolveLastUsedResourceUseCase = ResolveLastUsedResourceUseCase(
            mockPrefsRepository,
            mockNetworkSourceRepository,
            mockStreamChannelRepository
        )

        useCase = LoadWearComplicationContentUseCase(
            resolveLastUsedResourceUseCase,
            dagger.Lazy { mockNetworkSourceRepository },
            mockFavoritesRepository,
            mockNowPlayingRepository,
            dagger.Lazy { mockStreamChannelRepository }
        )
    }

    @Test
    fun emptyFavoritesYieldsEmptyContent() = runTest {
        coEvery { mockFavoritesRepository.getFavorites() } returns emptyList()

        val result = useCase(WearComplicationKind.FAVOURITES_COUNT)
        assertEquals(WearComplicationContent.Empty, result)
    }

    @Test
    fun nonEmptyFavoritesYieldsCount() = runTest {
        coEvery { mockFavoritesRepository.getFavorites() } returns listOf(
            WearFavoriteRecord("src1", "/path/one", "Item 1"),
            WearFavoriteRecord("src1", "/path/two", "Item 2")
        )

        val result = useCase(WearComplicationKind.FAVOURITES_COUNT)
        assertTrue(result is WearComplicationContent.FavoritesCount)
        val value = result as WearComplicationContent.FavoritesCount
        assertEquals(2, value.count)
        assertEquals(WearLaunchTarget.Open(WearTileTargetRef.Favourites), value.launchTarget)
    }

    @Test
    fun nowPlayingRecordWithIsPlayingFalseStillYieldsContent() = runTest {
        every { mockNowPlayingRepository.nowPlaying } returns flowOf(
            WearNowPlaying(
                title = "Track A",
                subtitle = "Artist B",
                isPlaying = false,
                updatedAtEpochMs = 5000L
            )
        )

        val result = useCase(WearComplicationKind.NOW_PLAYING)
        assertEquals(
            WearComplicationContent.NowPlaying(
                title = "Track A",
                subtitle = "Artist B",
                isPlaying = false,
                launchTarget = WearLaunchTarget.Destination(WearDestinationId.HOME)
            ),
            result
        )
    }

    @Test
    fun lastUsedFilteredOutByResolverYieldsEmpty() = runTest {
        every { mockPrefsRepository.lastUsedResources } returns flowOf(
            listOf(LastUsedResource("deleted_id", "Deleted Resource"))
        )
        every { mockNetworkSourceRepository.observeSources() } returns flowOf(
            listOf(createNetworkSource("active_id", "Active Resource"))
        )
        coEvery { mockNetworkSourceRepository.getAllSources() } returns listOf(
            createNetworkSource("active_id", "Active Resource")
        )

        val result = useCase(WearComplicationKind.LAST_RESOURCE)
        assertEquals(WearComplicationContent.Empty, result)
    }

    @Test
    fun nowPlayingWithStreamUrlEmitsNormalizedStreamLaunchTarget() = runTest {
        every { mockNowPlayingRepository.nowPlaying } returns flowOf(
            WearNowPlaying(
                title = "Jazz FM",
                subtitle = null,
                isPlaying = false,
                updatedAtEpochMs = 6000L,
                streamUrl = "HTTPS://Radio.Example:443/live/"
            )
        )

        val result = useCase(WearComplicationKind.NOW_PLAYING)
        assertEquals(
            WearComplicationContent.NowPlaying(
                title = "Jazz FM",
                subtitle = null,
                isPlaying = false,
                launchTarget = WearLaunchTarget.Open(WearTileTargetRef.Stream("https://radio.example/live"))
            ),
            result
        )
    }

    @Test
    fun nowPlayingWithBlankStreamUrlFallsBackToHome() = runTest {
        every { mockNowPlayingRepository.nowPlaying } returns flowOf(
            WearNowPlaying(
                title = "Track A",
                subtitle = "Artist B",
                isPlaying = true,
                updatedAtEpochMs = 7000L,
                streamUrl = "   "
            )
        )

        val result = useCase(WearComplicationKind.NOW_PLAYING)
        assertEquals(
            WearComplicationContent.NowPlaying(
                title = "Track A",
                subtitle = "Artist B",
                isPlaying = true,
                launchTarget = WearLaunchTarget.Destination(WearDestinationId.HOME)
            ),
            result
        )
    }

    @Test
    fun nowPlayingWithNetworkFileTargetEmitsNetworkFileLaunchTarget() = runTest {
        val fileTarget = WearNowPlayingFileTarget(
            uri = "smb://192.168.0.1/Music/track.mp3",
            name = "track.mp3",
            mimeType = "audio/mpeg",
            sourceId = "src1"
        )
        every { mockNowPlayingRepository.nowPlaying } returns flowOf(
            WearNowPlaying(
                title = "Track A",
                subtitle = "Artist B",
                isPlaying = false,
                updatedAtEpochMs = 8000L,
                fileTarget = fileTarget
            )
        )

        val result = useCase(WearComplicationKind.NOW_PLAYING)
        assertEquals(
            WearComplicationContent.NowPlaying(
                title = "Track A",
                subtitle = "Artist B",
                isPlaying = false,
                launchTarget = WearLaunchTarget.NetworkFile(
                    sourceId = "src1",
                    uri = "smb://192.168.0.1/Music/track.mp3",
                    name = "track.mp3",
                    mimeType = "audio/mpeg"
                )
            ),
            result
        )
    }

    @Test
    fun nowPlayingWithLocalFileTargetEmitsLocalFileLaunchTarget() = runTest {
        val fileTarget = WearNowPlayingFileTarget(
            uri = "content://media/external/video/media/15",
            name = "clip.mp4",
            mimeType = "video/mp4",
            sourceId = SOURCE_ID_LOCAL
        )
        every { mockNowPlayingRepository.nowPlaying } returns flowOf(
            WearNowPlaying(
                title = "clip.mp4",
                subtitle = null,
                isPlaying = false,
                updatedAtEpochMs = 8500L,
                fileTarget = fileTarget
            )
        )

        val result = useCase(WearComplicationKind.NOW_PLAYING)
        assertEquals(
            WearComplicationContent.NowPlaying(
                title = "clip.mp4",
                subtitle = null,
                isPlaying = false,
                launchTarget = WearLaunchTarget.LocalFile(
                    uri = "content://media/external/video/media/15",
                    name = "clip.mp4",
                    mimeType = "video/mp4"
                )
            ),
            result
        )
    }

    @Test
    fun nowPlayingStreamUrlTakesPrecedenceOverFileTarget() = runTest {
        every { mockNowPlayingRepository.nowPlaying } returns flowOf(
            WearNowPlaying(
                title = "Jazz FM",
                subtitle = null,
                isPlaying = true,
                updatedAtEpochMs = 9000L,
                streamUrl = "https://radio.example/live",
                fileTarget = WearNowPlayingFileTarget(
                    uri = "content://media/external/audio/media/9",
                    name = "song.mp3",
                    mimeType = "audio/mpeg"
                )
            )
        )

        val result = useCase(WearComplicationKind.NOW_PLAYING)
        assertEquals(
            WearComplicationContent.NowPlaying(
                title = "Jazz FM",
                subtitle = null,
                isPlaying = true,
                launchTarget = WearLaunchTarget.Open(WearTileTargetRef.Stream("https://radio.example/live"))
            ),
            result
        )
    }

    @Test
    fun nowPlayingWithIncompleteFileTargetFallsBackToHome() = runTest {
        every { mockNowPlayingRepository.nowPlaying } returns flowOf(
            WearNowPlaying(
                title = "Song",
                subtitle = null,
                isPlaying = false,
                updatedAtEpochMs = 9500L,
                fileTarget = WearNowPlayingFileTarget(
                    uri = "   ",
                    name = "song.mp3",
                    mimeType = "audio/mpeg"
                )
            )
        )

        val result = useCase(WearComplicationKind.NOW_PLAYING)
        assertEquals(
            WearComplicationContent.NowPlaying(
                title = "Song",
                subtitle = null,
                isPlaying = false,
                launchTarget = WearLaunchTarget.Destination(WearDestinationId.HOME)
            ),
            result
        )
    }

    @Test
    fun nowPlayingWithoutStreamUrlRecoversStreamFromLastUsedResources() = runTest {
        every { mockNowPlayingRepository.nowPlaying } returns flowOf(
            WearNowPlaying(
                title = "Kiss FM",
                subtitle = null,
                isPlaying = false,
                updatedAtEpochMs = 10000L
            )
        )
        every { mockPrefsRepository.lastUsedResources } returns flowOf(
            listOf(LastUsedResource("https://radio.example/kiss", "Kiss FM", LastUsedKind.STREAM))
        )
        every { mockStreamChannelRepository.observeChannels() } returns flowOf(
            listOf(WearStreamChannel("ch1", "Kiss FM", "https://radio.example/kiss", "AUDIO"))
        )

        val result = useCase(WearComplicationKind.NOW_PLAYING)
        assertEquals(
            WearComplicationContent.NowPlaying(
                title = "Kiss FM",
                subtitle = null,
                isPlaying = false,
                launchTarget = WearLaunchTarget.Open(WearTileTargetRef.Stream("https://radio.example/kiss"))
            ),
            result
        )
    }

    @Test
    fun nowPlayingWithoutStreamUrlRecoversStreamFromChannelCatalog() = runTest {
        every { mockNowPlayingRepository.nowPlaying } returns flowOf(
            WearNowPlaying(
                title = "Kiss FM",
                subtitle = null,
                isPlaying = false,
                updatedAtEpochMs = 10100L
            )
        )
        coEvery { mockStreamChannelRepository.getAllChannels() } returns listOf(
            WearStreamChannel("ch1", "kiss fm", "HTTPS://Radio.Example:443/kiss/", "AUDIO")
        )

        val result = useCase(WearComplicationKind.NOW_PLAYING)
        assertEquals(
            WearComplicationContent.NowPlaying(
                title = "Kiss FM",
                subtitle = null,
                isPlaying = false,
                launchTarget = WearLaunchTarget.Open(WearTileTargetRef.Stream("https://radio.example/kiss"))
            ),
            result
        )
    }

    @Test
    fun nowPlayingWithoutStreamUrlMatchesSubtitleAgainstStreamCatalog() = runTest {
        every { mockNowPlayingRepository.nowPlaying } returns flowOf(
            WearNowPlaying(
                title = "Morning Show",
                subtitle = "Kiss FM",
                isPlaying = true,
                updatedAtEpochMs = 10200L
            )
        )
        coEvery { mockStreamChannelRepository.getAllChannels() } returns listOf(
            WearStreamChannel("ch1", "Kiss FM", "https://radio.example/kiss", "AUDIO")
        )

        val result = useCase(WearComplicationKind.NOW_PLAYING)
        assertEquals(
            WearComplicationContent.NowPlaying(
                title = "Morning Show",
                subtitle = "Kiss FM",
                isPlaying = true,
                launchTarget = WearLaunchTarget.Open(WearTileTargetRef.Stream("https://radio.example/kiss"))
            ),
            result
        )
    }

    @Test
    fun lastResourceWithAvailableStreamEmitsStreamLaunchTarget() = runTest {
        val streamUrl = "https://radio.example/live"
        every { mockPrefsRepository.lastUsedResources } returns flowOf(
            listOf(LastUsedResource(streamUrl, "Old Name", LastUsedKind.STREAM))
        )
        every { mockNetworkSourceRepository.observeSources() } returns flowOf(emptyList())
        every { mockStreamChannelRepository.observeChannels() } returns flowOf(
            listOf(WearStreamChannel("ch1", "Jazz FM", streamUrl, "AUDIO"))
        )

        val result = useCase(WearComplicationKind.LAST_RESOURCE)
        assertEquals(
            WearComplicationContent.LastResource(
                caption = "Jazz FM",
                launchTarget = WearLaunchTarget.Open(WearTileTargetRef.Stream(streamUrl))
            ),
            result
        )
    }

    @Test
    fun lastResourceWithUnavailableStreamYieldsEmpty() = runTest {
        every { mockPrefsRepository.lastUsedResources } returns flowOf(
            listOf(LastUsedResource("https://deleted.example/live", "Deleted FM", LastUsedKind.STREAM))
        )
        every { mockNetworkSourceRepository.observeSources() } returns flowOf(emptyList())
        every { mockStreamChannelRepository.observeChannels() } returns flowOf(
            listOf(WearStreamChannel("ch2", "Other FM", "https://other.example/live", "AUDIO"))
        )

        val result = useCase(WearComplicationKind.LAST_RESOURCE)
        assertEquals(WearComplicationContent.Empty, result)
    }

    private fun createNetworkSource(id: String, name: String) = NetworkSource(
        id = id,
        type = NetworkSourceType.SMB,
        name = name,
        server = "192.168.0.1",
        username = "user",
        password = "pass"
    )
}
