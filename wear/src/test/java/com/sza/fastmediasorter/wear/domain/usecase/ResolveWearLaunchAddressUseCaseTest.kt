package com.sza.fastmediasorter.wear.domain.usecase

import android.net.Uri
import com.sza.fastmediasorter.wear.domain.capability.WearDebugToolsGate
import com.sza.fastmediasorter.wear.domain.capability.WearRestrictedCapabilities
import com.sza.fastmediasorter.wear.domain.model.MediaType
import com.sza.fastmediasorter.wear.domain.model.NetworkSource
import com.sza.fastmediasorter.wear.domain.model.NetworkSourceType
import com.sza.fastmediasorter.wear.domain.model.WearDestinationId
import com.sza.fastmediasorter.wear.domain.model.WearFaceSlotOption
import com.sza.fastmediasorter.wear.domain.model.WearFaceSlots
import com.sza.fastmediasorter.wear.domain.model.WearFileOpenRequest
import com.sza.fastmediasorter.wear.domain.model.WearFilePlaybackTarget
import com.sza.fastmediasorter.wear.domain.model.WearLaunchAddress
import com.sza.fastmediasorter.wear.domain.model.WearLaunchTarget
import com.sza.fastmediasorter.wear.domain.model.WearMediaFile
import com.sza.fastmediasorter.wear.domain.model.WearStreamChannel
import com.sza.fastmediasorter.wear.domain.model.WearStreamPlaybackTarget
import com.sza.fastmediasorter.wear.domain.model.WearTileKind
import com.sza.fastmediasorter.wear.domain.model.WearTileTargetRef
import com.sza.fastmediasorter.wear.domain.repository.NetworkSourceRepository
import com.sza.fastmediasorter.wear.domain.repository.SelectedMediaManager
import com.sza.fastmediasorter.wear.domain.repository.WearMediaRepository
import com.sza.fastmediasorter.wear.domain.repository.WearStreamChannelRepository
import com.sza.fastmediasorter.wear.domain.tourist.TouristMetricType
import com.sza.fastmediasorter.wear.domain.tourist.WearTouristFocusRequests
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

private data class FakeCapabilities(
    override val offersCredentialEntry: Boolean = true,
    override val offersBodySensorDiagnostics: Boolean = true,
    override val locksSystemShade: Boolean = true,
    override val offersHealthFeatures: Boolean = true,
    // S3178: the eight store-boundary answers. Defaulted to the offering build so every test written
    // before the boundary keeps asserting the full product; a test about the store variant pins them.
    override val offersMediaAccess: Boolean = true,
    override val offersVoiceRecording: Boolean = true,
    override val startsListeningAutomatically: Boolean = true,
    override val offersRemoteSources: Boolean = true,
    override val offersDeviceDiagnostics: Boolean = true,
    override val offersNearbyDeviceState: Boolean = true,
    override val offersScreenCapture: Boolean = true,
    override val offersContentTransfer: Boolean = true,
    override val offersExternalEntryPoints: Boolean = true,
    // S3362: the ninth answer, defaulted the same way - the offering build keeps the two programs
    // whose screens swallow the dismiss gesture.
    override val offersScreenTakeoverPrograms: Boolean = true,
    override val faceSlotDefaults: List<WearFaceSlotOption> = WearFaceSlots.DEFAULT_OPTIONS,
) : WearRestrictedCapabilities

/**
 * S3362: the three repository collaborators answer nothing on a destination target, so one builder
 * serves every case and a new withholding case is one line instead of a six-line copy.
 */
private fun useCaseWith(
    capabilities: WearRestrictedCapabilities,
    debugToolsGate: WearDebugToolsGate = WearDebugToolsGate.Enabled,
    networkSourceRepository: NetworkSourceRepository = mockk(),
    prepareWearNetworkFilePlayback: PrepareWearNetworkFilePlaybackUseCase = mockk(),
    prepareWearFilePlayback: PrepareWearFilePlaybackUseCase = mockk(),
    wearMediaRepository: WearMediaRepository = mockk(),
    selectedMediaManager: SelectedMediaManager = mockk(relaxed = true)
) = ResolveWearLaunchAddressUseCase(
    // S3368: the deferred dependency is satisfied with a SAM Lazy over the mock; none of these cases
    // reads the sources, so the mock inside is never even created.
    networkSourceRepository = dagger.Lazy { networkSourceRepository },
    streamChannelRepository = mockk<WearStreamChannelRepository>(),
    prepareWearStreamPlayback = mockk<PrepareWearStreamPlaybackUseCase>(),
    prepareWearFilePlayback = prepareWearFilePlayback,
    capabilities = capabilities,
    debugToolsGate = debugToolsGate,
    prepareWearNetworkFilePlayback = prepareWearNetworkFilePlayback,
    wearMediaRepository = dagger.Lazy { wearMediaRepository },
    selectedMediaManager = selectedMediaManager,
    focusRequests = WearTouristFocusRequests(),
)

/** FMSAND-5669: a resolver whose focus holder the test reads back; no other collaborator is reached. */
private fun touristResolver(
    capabilities: WearRestrictedCapabilities,
    focusRequests: WearTouristFocusRequests,
) = ResolveWearLaunchAddressUseCase(
    networkSourceRepository = dagger.Lazy { mockk<NetworkSourceRepository>() },
    streamChannelRepository = mockk<WearStreamChannelRepository>(),
    prepareWearStreamPlayback = mockk<PrepareWearStreamPlaybackUseCase>(),
    prepareWearFilePlayback = mockk<PrepareWearFilePlaybackUseCase>(),
    capabilities = capabilities,
    prepareWearNetworkFilePlayback = mockk<PrepareWearNetworkFilePlaybackUseCase>(),
    wearMediaRepository = dagger.Lazy { mockk<WearMediaRepository>() },
    selectedMediaManager = mockk<SelectedMediaManager>(relaxed = true),
    focusRequests = focusRequests,
)

class ResolveWearLaunchAddressUseCaseTest {

    private val useCase = useCaseWith(FakeCapabilities())

    @Test
    fun `every destination resolves to its own screen when offered`() = runTest {
        WearDestinationId.entries.forEach { id ->
            assertEquals(
                "$id is offered on a tile, so it must have somewhere to go",
                WearLaunchAddress.Screen(id),
                useCase(WearLaunchTarget.Destination(id))
            )
        }
    }

    @Test
    fun `a tourist focus opens Tourist and records the metric`() = runTest {
        val focusRequests = WearTouristFocusRequests()
        val resolver = touristResolver(FakeCapabilities(), focusRequests)

        val resolved = resolver(WearLaunchTarget.TouristFocus(TouristMetricType.SUN_TIME))

        assertEquals(WearLaunchAddress.Screen(WearDestinationId.TOURIST), resolved)
        assertEquals(TouristMetricType.SUN_TIME, focusRequests.requests.value)
    }

    @Test
    fun `a tourist focus in the store edition resolves to nothing and records nothing`() = runTest {
        val focusRequests = WearTouristFocusRequests()
        val resolver = touristResolver(FakeCapabilities(offersHealthFeatures = false), focusRequests)

        val resolved = resolver(WearLaunchTarget.TouristFocus(TouristMetricType.SUN_TIME))

        assertNull(resolved)
        assertNull(focusRequests.requests.value)
    }

    @Test
    fun `restricted health destinations return null when withheld in capabilities`() = runTest {
        val withholdingUseCase = useCaseWith(
            FakeCapabilities(offersBodySensorDiagnostics = false, offersHealthFeatures = false)
        )

        assertNull(withholdingUseCase(WearLaunchTarget.Destination(WearDestinationId.BODY_SENSOR)))
        assertNull(withholdingUseCase(WearLaunchTarget.Destination(WearDestinationId.BLOOD_PRESSURE)))
        assertNull(withholdingUseCase(WearLaunchTarget.Destination(WearDestinationId.MOTION_MONITOR)))
        assertNull(withholdingUseCase(WearLaunchTarget.Destination(WearDestinationId.TOURIST)))
    }

    /** S4147: the catalog hides Tourist unless both answers allow it, so an outside caller must not reach it. */
    @Test
    fun `the tourist destination returns null when device diagnostics are withheld`() = runTest {
        val withholdingUseCase = useCaseWith(FakeCapabilities(offersDeviceDiagnostics = false))

        assertNull(withholdingUseCase(WearLaunchTarget.Destination(WearDestinationId.TOURIST)))
    }

    /**
     * S3362: the three programs the store build gave up, refused at the one place an OUTSIDE caller
     * reaches - a tile cell, a shortcut or a launch intent never passes through a drawn screen.
     */
    @Test
    fun `the screen takeover destinations return null when that capability is withheld`() = runTest {
        val withholdingUseCase = useCaseWith(FakeCapabilities(offersScreenTakeoverPrograms = false))

        assertNull(withholdingUseCase(WearLaunchTarget.Destination(WearDestinationId.WATER_FLASHLIGHT)))
        assertNull(withholdingUseCase(WearLaunchTarget.Destination(WearDestinationId.SOS)))
    }

    @Test
    fun `the clipboard destination returns null when content transfer is withheld`() = runTest {
        val withholdingUseCase = useCaseWith(FakeCapabilities(offersContentTransfer = false))

        assertNull(withholdingUseCase(WearLaunchTarget.Destination(WearDestinationId.CLIPBOARD)))
    }

    @Test
    fun `the ticket composer destination returns null when debug tools are disabled`() = runTest {
        val releaseUseCase = useCaseWith(FakeCapabilities(), debugToolsGate = WearDebugToolsGate.Disabled)

        assertNull(releaseUseCase(WearLaunchTarget.Destination(WearDestinationId.TICKET_COMPOSER)))
    }

    @Test
    fun `a pick target names the tile it is picking for`() = runTest {
        val kind = WearTileKind.STREAM

        assertEquals(
            WearLaunchAddress.TileTargetPicker(kind),
            useCase(WearLaunchTarget.Pick(kind))
        )
    }

    @Test
    fun `an available stream target resolves to stream playback`() = runTest {
        val channel = WearStreamChannel("ch1", "Jazz FM", "https://radio.example/live/", "AUDIO")
        val streamRepo = mockk<WearStreamChannelRepository> {
            coEvery { getAllChannels() } returns listOf(channel)
        }
        val prepareStream = mockk<PrepareWearStreamPlaybackUseCase> {
            coEvery { this@mockk.invoke(channel) } returns WearStreamPlaybackTarget(fileId = 42L, isVideo = false)
        }
        val resolver = ResolveWearLaunchAddressUseCase(
            networkSourceRepository = dagger.Lazy { mockk<NetworkSourceRepository>() },
            streamChannelRepository = streamRepo,
            prepareWearStreamPlayback = prepareStream,
            prepareWearFilePlayback = mockk<PrepareWearFilePlaybackUseCase>(),
            capabilities = FakeCapabilities(),
            debugToolsGate = WearDebugToolsGate.Enabled,
            prepareWearNetworkFilePlayback = mockk<PrepareWearNetworkFilePlaybackUseCase>(),
            wearMediaRepository = dagger.Lazy { mockk<WearMediaRepository>() },
            selectedMediaManager = mockk<SelectedMediaManager>(relaxed = true),
            focusRequests = WearTouristFocusRequests(),
        )

        val resolved = resolver(WearLaunchTarget.Open(WearTileTargetRef.Stream("https://radio.example/live")))

        assertEquals(WearLaunchAddress.StreamPlayback(fileId = 42L, isVideo = false), resolved)
        coVerify(exactly = 1) { prepareStream(channel) }
    }

    @Test
    fun `an unavailable stream target returns null without opening another stream`() = runTest {
        val otherChannel = WearStreamChannel("ch2", "Other FM", "https://other.example/live", "AUDIO")
        val streamRepo = mockk<WearStreamChannelRepository> {
            coEvery { getAllChannels() } returns listOf(otherChannel)
        }
        val prepareStream = mockk<PrepareWearStreamPlaybackUseCase>(relaxed = true)
        val resolver = ResolveWearLaunchAddressUseCase(
            networkSourceRepository = dagger.Lazy { mockk<NetworkSourceRepository>() },
            streamChannelRepository = streamRepo,
            prepareWearStreamPlayback = prepareStream,
            prepareWearFilePlayback = mockk<PrepareWearFilePlaybackUseCase>(),
            capabilities = FakeCapabilities(),
            debugToolsGate = WearDebugToolsGate.Enabled,
            prepareWearNetworkFilePlayback = mockk<PrepareWearNetworkFilePlaybackUseCase>(),
            wearMediaRepository = dagger.Lazy { mockk<WearMediaRepository>() },
            selectedMediaManager = mockk<SelectedMediaManager>(relaxed = true),
            focusRequests = WearTouristFocusRequests(),
        )

        val resolved = resolver(WearLaunchTarget.Open(WearTileTargetRef.Stream("https://deleted.example/live")))

        assertNull(resolved)
        coVerify(exactly = 0) { prepareStream(any(), any()) }
    }

    @Test
    fun `a stream target with folded http scheme resolves to https channel`() = runTest {
        val channel = WearStreamChannel("ch1", "Kiss FM", "https://radio.example/kiss", "AUDIO")
        val streamRepo = mockk<WearStreamChannelRepository> {
            coEvery { getAllChannels() } returns listOf(channel)
        }
        val prepareStream = mockk<PrepareWearStreamPlaybackUseCase> {
            coEvery { this@mockk.invoke(channel) } returns WearStreamPlaybackTarget(fileId = 77L, isVideo = false)
        }
        val resolver = ResolveWearLaunchAddressUseCase(
            networkSourceRepository = dagger.Lazy { mockk<NetworkSourceRepository>() },
            streamChannelRepository = streamRepo,
            prepareWearStreamPlayback = prepareStream,
            prepareWearFilePlayback = mockk<PrepareWearFilePlaybackUseCase>(),
            capabilities = FakeCapabilities(),
            debugToolsGate = WearDebugToolsGate.Enabled,
            prepareWearNetworkFilePlayback = mockk<PrepareWearNetworkFilePlaybackUseCase>(),
            wearMediaRepository = dagger.Lazy { mockk<WearMediaRepository>() },
            selectedMediaManager = mockk<SelectedMediaManager>(relaxed = true),
            focusRequests = WearTouristFocusRequests(),
        )

        val resolved = resolver(WearLaunchTarget.Open(WearTileTargetRef.Stream("http://radio.example/kiss/")))

        assertEquals(WearLaunchAddress.StreamPlayback(fileId = 77L, isVideo = false), resolved)
        coVerify(exactly = 1) { prepareStream(channel) }
    }

    @Test
    fun `an available network file target resolves to media file`() = runTest {
        val source = NetworkSource(
            id = "src-1",
            type = NetworkSourceType.SMB,
            name = "Home NAS",
            server = "192.168.1.10",
            username = "u",
            password = "p"
        )
        val sourceRepo = mockk<NetworkSourceRepository> {
            coEvery { getSourceById("src-1") } returns source
        }
        val prepareNetwork = mockk<PrepareWearNetworkFilePlaybackUseCase> {
            every {
                prepareByUri("src-1", "smb://192.168.1.10/Music/song.mp3", "song.mp3", "audio/mpeg")
            } returns WearFilePlaybackTarget(fileId = 77L, mimeType = "audio/mpeg")
        }
        val resolver = useCaseWith(
            capabilities = FakeCapabilities(),
            networkSourceRepository = sourceRepo,
            prepareWearNetworkFilePlayback = prepareNetwork
        )

        val resolved = resolver(
            WearLaunchTarget.NetworkFile(
                sourceId = "src-1",
                uri = "smb://192.168.1.10/Music/song.mp3",
                name = "song.mp3",
                mimeType = "audio/mpeg"
            )
        )

        assertEquals(WearLaunchAddress.MediaFile(77L, "audio/mpeg", "song.mp3"), resolved)
        verify(exactly = 1) {
            prepareNetwork.prepareByUri("src-1", "smb://192.168.1.10/Music/song.mp3", "song.mp3", "audio/mpeg")
        }
    }

    @Test
    fun `a network file from a deleted source returns null without preparing playback`() = runTest {
        val sourceRepo = mockk<NetworkSourceRepository> {
            coEvery { getSourceById("deleted-src") } returns null
        }
        val prepareNetwork = mockk<PrepareWearNetworkFilePlaybackUseCase>(relaxed = true)
        val resolver = useCaseWith(
            capabilities = FakeCapabilities(),
            networkSourceRepository = sourceRepo,
            prepareWearNetworkFilePlayback = prepareNetwork
        )

        val resolved = resolver(
            WearLaunchTarget.NetworkFile(
                sourceId = "deleted-src",
                uri = "smb://192.168.1.10/Music/song.mp3",
                name = "song.mp3",
                mimeType = "audio/mpeg"
            )
        )

        assertNull(resolved)
        verify(exactly = 0) { prepareNetwork.prepareByUri(any(), any(), any(), any()) }
    }

    @Test
    fun `a network file target returns null when remote sources are withheld`() = runTest {
        val resolver = useCaseWith(FakeCapabilities(offersRemoteSources = false))

        val resolved = resolver(
            WearLaunchTarget.NetworkFile("src-1", "smb://host/a.mp3", "a.mp3", "audio/mpeg")
        )

        assertNull(resolved)
    }

    @Test
    fun `an available local content uri audio file resolves and populates selected media`() = runTest {
        val uri = mockk<Uri>(relaxed = true) { every { this@mockk.toString() } returns "content://audio/12" }
        val mediaFile = WearMediaFile(
            id = 12L,
            name = "song.mp3",
            uri = uri,
            mimeType = "audio/mpeg",
            size = 100L,
            dateModified = 10L
        )
        val mediaRepo = mockk<WearMediaRepository> {
            coEvery { getMediaFileById(12L, MediaType.MUSIC) } returns mediaFile
        }
        val selectedManager = SelectedMediaManager()
        val resolver = useCaseWith(
            capabilities = FakeCapabilities(),
            wearMediaRepository = mediaRepo,
            selectedMediaManager = selectedManager
        )

        val resolved = resolver(
            WearLaunchTarget.LocalFile(
                uri = "content://media/external/audio/media/12",
                name = "song.mp3",
                mimeType = "audio/mpeg"
            )
        )

        assertEquals(WearLaunchAddress.MediaFile(12L, "audio/mpeg", "song.mp3"), resolved)
        assertNotNull(selectedManager.getSelectedFileById(12L))
    }

    @Test
    fun `an available local content uri video file queries video media store`() = runTest {
        val uri = mockk<Uri>(relaxed = true) { every { this@mockk.toString() } returns "content://video/99" }
        val mediaFile = WearMediaFile(
            id = 99L,
            name = "clip.mp4",
            uri = uri,
            mimeType = "video/mp4",
            size = 200L,
            dateModified = 20L
        )
        val mediaRepo = mockk<WearMediaRepository> {
            coEvery { getMediaFileById(99L, MediaType.VIDEO) } returns mediaFile
        }
        val resolver = useCaseWith(capabilities = FakeCapabilities(), wearMediaRepository = mediaRepo)

        val resolved = resolver(
            WearLaunchTarget.LocalFile(
                uri = "content://media/external/video/media/99",
                name = "clip.mp4",
                mimeType = "video/mp4"
            )
        )

        assertEquals(WearLaunchAddress.MediaFile(99L, "video/mp4", "clip.mp4"), resolved)
    }

    @Test
    fun `a deleted local content uri file returns null`() = runTest {
        val mediaRepo = mockk<WearMediaRepository> {
            coEvery { getMediaFileById(12L, MediaType.MUSIC) } returns null
        }
        val resolver = useCaseWith(capabilities = FakeCapabilities(), wearMediaRepository = mediaRepo)

        val resolved = resolver(
            WearLaunchTarget.LocalFile(
                uri = "content://media/external/audio/media/12",
                name = "song.mp3",
                mimeType = "audio/mpeg"
            )
        )

        assertNull(resolved)
    }

    @Test
    fun `an existing local file uri resolves via file playback preparation`() = runTest {
        val tempFile = File.createTempFile("wear_now_playing", ".mp3")
        try {
            val prepareFile = mockk<PrepareWearFilePlaybackUseCase> {
                coEvery {
                    this@mockk.invoke(WearFileOpenRequest(path = tempFile.path, mimeType = "audio/mpeg"))
                } returns WearFilePlaybackTarget(fileId = 55L, mimeType = "audio/mpeg")
            }
            val resolver = useCaseWith(capabilities = FakeCapabilities(), prepareWearFilePlayback = prepareFile)

            val resolved = resolver(
                WearLaunchTarget.LocalFile(
                    uri = tempFile.toURI().toString(),
                    name = tempFile.name,
                    mimeType = "audio/mpeg"
                )
            )

            assertEquals(WearLaunchAddress.MediaFile(55L, "audio/mpeg", tempFile.name), resolved)
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun `a missing local file uri returns null without preparing playback`() = runTest {
        val missing = File(System.getProperty("java.io.tmpdir"), "wear_missing_${System.nanoTime()}.mp3")
        val prepareFile = mockk<PrepareWearFilePlaybackUseCase>(relaxed = true)
        val resolver = useCaseWith(capabilities = FakeCapabilities(), prepareWearFilePlayback = prepareFile)

        val resolved = resolver(
            WearLaunchTarget.LocalFile(
                uri = missing.toURI().toString(),
                name = missing.name,
                mimeType = "audio/mpeg"
            )
        )

        assertNull(resolved)
        coVerify(exactly = 0) { prepareFile(any()) }
    }

    @Test
    fun `a local file target returns null when media access is withheld`() = runTest {
        val resolver = useCaseWith(FakeCapabilities(offersMediaAccess = false))

        val resolved = resolver(
            WearLaunchTarget.LocalFile("content://media/external/audio/media/12", "song.mp3", "audio/mpeg")
        )

        assertNull(resolved)
    }
}
