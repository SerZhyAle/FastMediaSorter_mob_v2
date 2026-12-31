package com.sza.fastmediasorter.ui.browse.managers

import android.content.Context
import android.media.AudioManager
import android.media.MediaPlayer
import com.sza.fastmediasorter.data.local.db.NetworkCredentialsEntity
import com.sza.fastmediasorter.data.network.SmbClient
import com.sza.fastmediasorter.data.remote.sftp.SftpClient
import com.sza.fastmediasorter.data.remote.sftp.SftpEndpointResolver
import com.sza.fastmediasorter.domain.model.HostPort
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.SftpTunnelAddress
import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import com.sza.fastmediasorter.domain.usecase.PrepareInlineAudioUseCase
import com.sza.fastmediasorter.domain.usecase.SaveResumeStateUseCase
import com.sza.fastmediasorter.domain.usecase.SmbOperationsUseCase
import com.sza.fastmediasorter.ui.browse.BrowseState
import com.sza.fastmediasorter.ui.browse.PlaybackStatus
import dagger.Lazy
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.ConnectException
import java.net.SocketTimeoutException

/**
 * Regression tests for remote SFTP/Exchange inline audio route parsing, endpoint resolution with
 * failover, atomic cache handling, error reporting, and generation safety in [BrowseInlineAudioManager].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BrowseInlineAudioManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val shareId = "AAAAAAAAAAAAAAAAAAAAAA"
    private val exchangeHost = "w25.sza.od.ua"
    private val tunnelHost = SftpTunnelAddress.host(shareId, exchangeHost)
    private val customPort = 7443
    private val fallbackPort = 2222
    private val credentialsId = "cred-exchange-1"
    private val hostPin = "SHA256:testpin"
    private val sampleBytes = "ID3-sample-audio".toByteArray()

    @Test
    fun `parseSftpPath retains exchange tunnel share id, non-default port, and remote path`() {
        val path = "sftp://$tunnelHost:$customPort/mp3/lab-tone-2.mp3"

        val parsed = PrepareInlineAudioUseCase.parseSftpPath(path)

        assertEquals(
            PrepareInlineAudioUseCase.ParsedSftpAudioPath(
                host = tunnelHost,
                explicitPort = customPort,
                remotePath = "/mp3/lab-tone-2.mp3",
            ),
            parsed,
        )
    }

    @Test
    fun `parseSftpPath retains exchange tunnel share id when port is omitted`() {
        val path = "sftp://$tunnelHost/mp3/lab-tone-2.mp3"

        val parsed = PrepareInlineAudioUseCase.parseSftpPath(path)

        assertEquals(
            PrepareInlineAudioUseCase.ParsedSftpAudioPath(
                host = tunnelHost,
                explicitPort = null,
                remotePath = "/mp3/lab-tone-2.mp3",
            ),
            parsed,
        )
    }

    @Test
    fun `parseSftpPath preserves special characters in remote filename and strips plain username`() {
        val path = "sftp://alice@192.168.1.50:$fallbackPort/music/track #1 %20 demo.mp3"

        val parsed = PrepareInlineAudioUseCase.parseSftpPath(path)

        assertEquals(
            PrepareInlineAudioUseCase.ParsedSftpAudioPath(
                host = "192.168.1.50",
                explicitPort = fallbackPort,
                remotePath = "/music/track #1 %20 demo.mp3",
            ),
            parsed,
        )
    }

    @Test
    fun `parseSftpPath rejects invalid port and missing file path`() {
        assertNull(PrepareInlineAudioUseCase.parseSftpPath("sftp://$tunnelHost:99999/mp3/a.mp3"))
        assertNull(PrepareInlineAudioUseCase.parseSftpPath("sftp://$tunnelHost:0/mp3/a.mp3"))
        assertNull(PrepareInlineAudioUseCase.parseSftpPath("sftp://$tunnelHost:$customPort/"))
        assertNull(PrepareInlineAudioUseCase.parseSftpPath("sftp://$tunnelHost:$customPort"))
    }

    @Test
    fun `downloadToCache resolves exchange endpoint by credentialsId and writes cache atomically`() = runTest {
        val sftpClient = mockk<SftpClient>()
        val credentialsRepo = mockk<NetworkCredentialsRepository>()
        val endpointResolver = mockk<SftpEndpointResolver>()
        val credentials = mockCredentials(port = customPort)
        val infoSlot = slot<SftpClient.SftpConnectionInfo>()
        val targetFile = File(tempFolder.root, "cached.mp3")

        coEvery { credentialsRepo.getByCredentialId(credentialsId) } returns credentials
        coEvery { endpointResolver.resolve(tunnelHost, customPort) } returns HostPort(tunnelHost, customPort)
        coEvery {
            sftpClient.downloadFile(
                connectionInfo = capture(infoSlot),
                remotePath = "/mp3/lab-tone-2.mp3",
                outputStream = any(),
                fileSize = sampleBytes.size.toLong(),
                progressCallback = any(),
            )
        } coAnswers {
            thirdArg<OutputStream>().write(sampleBytes)
            Result.success(Unit)
        }

        val useCase = createUseCase(sftpClient, credentialsRepo, endpointResolver)
        val result = useCase.downloadToCache(
            filePath = "sftp://$tunnelHost:$customPort/mp3/lab-tone-2.mp3",
            fileSize = sampleBytes.size.toLong(),
            credentialsId = credentialsId,
            hostKeyFingerprint = hostPin,
            targetFile = targetFile,
        )

        assertTrue(result.isSuccess)
        assertArrayEquals(sampleBytes, targetFile.readBytes())
        assertTrue(tempFolder.root.listFiles().orEmpty().none { it.name.endsWith(".part") })
        assertEquals(tunnelHost, infoSlot.captured.host)
        assertEquals(customPort, infoSlot.captured.port)
        assertEquals("exchange-user", infoSlot.captured.username)
        assertEquals("secret", infoSlot.captured.password)
        assertEquals(hostPin, infoSlot.captured.expectedFingerprint)
        coVerify(exactly = 1) { endpointResolver.resolve(tunnelHost, customPort) }
    }

    @Test
    fun `downloadToCache falls back to exchange tunnel when primary endpoint times out`() = runTest {
        val sftpClient = mockk<SftpClient>()
        val credentialsRepo = mockk<NetworkCredentialsRepository>()
        val endpointResolver = mockk<SftpEndpointResolver>()
        val credentials = mockCredentials(port = fallbackPort)
        val primaryHost = "192.168.1.10"
        val attemptedInfos = mutableListOf<SftpClient.SftpConnectionInfo>()
        val targetFile = File(tempFolder.root, "fallback.mp3")

        coEvery { credentialsRepo.getByCredentialId(credentialsId) } returns credentials
        coEvery { endpointResolver.resolve(primaryHost, fallbackPort) } returns HostPort(primaryHost, fallbackPort)
        coEvery {
            endpointResolver.resolveAfterFailure(
                primaryHost,
                fallbackPort,
                HostPort(primaryHost, fallbackPort),
            )
        } returns HostPort(tunnelHost, customPort)
        coEvery {
            sftpClient.downloadFile(
                connectionInfo = capture(attemptedInfos),
                remotePath = "/mp3/lab-tone-2.mp3",
                outputStream = any(),
                fileSize = any(),
                progressCallback = any(),
            )
        } coAnswers {
            if (attemptedInfos.size == 1) {
                thirdArg<OutputStream>().write("partial".toByteArray())
                Result.failure(SocketTimeoutException("timeout"))
            } else {
                thirdArg<OutputStream>().write(sampleBytes)
                Result.success(Unit)
            }
        }

        val useCase = createUseCase(sftpClient, credentialsRepo, endpointResolver)
        val result = useCase.downloadToCache(
            filePath = "sftp://$primaryHost:$fallbackPort/mp3/lab-tone-2.mp3",
            fileSize = sampleBytes.size.toLong(),
            credentialsId = credentialsId,
            hostKeyFingerprint = hostPin,
            targetFile = targetFile,
        )

        assertTrue(result.isSuccess)
        assertEquals(2, attemptedInfos.size)
        assertEquals(primaryHost, attemptedInfos[0].host)
        assertEquals(tunnelHost, attemptedInfos[1].host)
        assertEquals(customPort, attemptedInfos[1].port)
        assertArrayEquals(sampleBytes, targetFile.readBytes())
        assertTrue(tempFolder.root.listFiles().orEmpty().none { it.name.endsWith(".part") })
    }

    @Test
    fun `downloadToCache cleans partial file and returns annotated failure when all endpoints fail`() = runTest {
        val sftpClient = mockk<SftpClient>()
        val credentialsRepo = mockk<NetworkCredentialsRepository>()
        val endpointResolver = mockk<SftpEndpointResolver>()
        val credentials = mockCredentials(port = customPort)
        val originalError = ConnectException("Connection refused")
        val annotatedError = IOException("annotated unreachable", originalError)
        val targetFile = File(tempFolder.root, "failed.mp3")

        coEvery { credentialsRepo.getByCredentialId(credentialsId) } returns credentials
        coEvery { endpointResolver.resolve(tunnelHost, customPort) } returns HostPort(tunnelHost, customPort)
        coEvery {
            endpointResolver.resolveAfterFailure(tunnelHost, customPort, HostPort(tunnelHost, customPort))
        } returns null
        every { endpointResolver.annotateFailure(tunnelHost, customPort, originalError) } returns annotatedError
        coEvery {
            sftpClient.downloadFile(any(), any(), any(), any(), any())
        } coAnswers {
            thirdArg<OutputStream>().write("partial".toByteArray())
            Result.failure(originalError)
        }

        val useCase = createUseCase(sftpClient, credentialsRepo, endpointResolver)
        val result = useCase.downloadToCache(
            filePath = "sftp://$tunnelHost:$customPort/mp3/lab-tone-2.mp3",
            fileSize = sampleBytes.size.toLong(),
            credentialsId = credentialsId,
            hostKeyFingerprint = hostPin,
            targetFile = targetFile,
        )

        assertTrue(result.isFailure)
        assertEquals(annotatedError, result.exceptionOrNull())
        assertFalse(targetFile.exists())
        assertTrue(tempFolder.root.listFiles().orEmpty().none { it.name.endsWith(".part") })
    }

    @Test
    fun `inlinePlayToggle plays remote exchange track, pauses, and resumes`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val audioManager = mockAudioManager()
        val prepareUseCase = mockk<PrepareInlineAudioUseCase>()
        val player = mockk<MediaPlayer>(relaxed = true)
        val errors = mutableListOf<Throwable>()
        val track = remoteAudioFile("lab-tone-2.mp3")
        val cacheFile = File(tempFolder.root, "inline_audio/track.mp3")

        every { prepareUseCase.isRemoteCacheable(track.path) } returns true
        coEvery {
            prepareUseCase.downloadToCache(track.path, track.size, credentialsId, hostPin, any(), any())
        } coAnswers {
            cacheFile.parentFile?.mkdirs()
            cacheFile.writeBytes(sampleBytes)
            Result.success(cacheFile)
        }

        val manager = createManager(
            dispatcher = dispatcher,
            scope = this,
            audioManager = audioManager,
            prepareUseCase = prepareUseCase,
            state = MutableStateFlow(browseState(listOf(track))),
            errors = errors,
            mediaPlayerFactory = { _, _ -> player },
        )

        manager.inlinePlayToggle(track)
        runCurrent()
        assertEquals(PlaybackStatus.PLAYING, manager.inlinePlayerState.value.status)
        assertEquals(track.path, manager.inlinePlayerState.value.playingPath)
        assertTrue(errors.isEmpty())

        manager.inlinePlayToggle(track)
        assertEquals(PlaybackStatus.PAUSED, manager.inlinePlayerState.value.status)
        verify(exactly = 1) { player.pause() }

        manager.inlinePlayToggle(track)
        assertEquals(PlaybackStatus.PLAYING, manager.inlinePlayerState.value.status)
        verify(exactly = 2) { player.start() }
    }

    @Test
    fun `inlinePlayToggle reports error, resets state, releases focus, and allows retry after recovery`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val audioManager = mockAudioManager()
        val prepareUseCase = mockk<PrepareInlineAudioUseCase>()
        val player = mockk<MediaPlayer>(relaxed = true)
        val errors = mutableListOf<Throwable>()
        val track = remoteAudioFile("lab-tone-2.mp3")
        val failure = ConnectException("Connection refused")
        var attempt = 0

        every { prepareUseCase.isRemoteCacheable(track.path) } returns true
        coEvery {
            prepareUseCase.downloadToCache(track.path, track.size, credentialsId, hostPin, any(), any())
        } coAnswers {
            attempt++
            if (attempt == 1) {
                Result.failure(failure)
            } else {
                val target = arg<File>(4)
                target.parentFile?.mkdirs()
                target.writeBytes(sampleBytes)
                Result.success(target)
            }
        }

        val manager = createManager(
            dispatcher = dispatcher,
            scope = this,
            audioManager = audioManager,
            prepareUseCase = prepareUseCase,
            state = MutableStateFlow(browseState(listOf(track))),
            errors = errors,
            mediaPlayerFactory = { _, _ -> player },
        )

        manager.inlinePlayToggle(track)
        runCurrent()
        assertEquals(listOf<Throwable>(failure), errors)
        assertEquals(PlaybackStatus.IDLE, manager.inlinePlayerState.value.status)
        assertNull(manager.inlinePlayerState.value.playingPath)
        verify(atLeast = 1) { audioManager.abandonAudioFocus(any()) }

        manager.inlinePlayToggle(track)
        runCurrent()
        assertEquals(PlaybackStatus.PLAYING, manager.inlinePlayerState.value.status)
        assertEquals(track.path, manager.inlinePlayerState.value.playingPath)
        assertEquals(1, errors.size)
    }

    @Test
    fun `late failure from superseded track does not disturb replacement track`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val audioManager = mockAudioManager()
        val prepareUseCase = mockk<PrepareInlineAudioUseCase>()
        val player = mockk<MediaPlayer>(relaxed = true)
        val errors = mutableListOf<Throwable>()
        val trackA = remoteAudioFile("track-a.mp3")
        val trackB = remoteAudioFile("track-b.mp3")
        val deferredA = CompletableDeferred<Result<File>>()

        every { prepareUseCase.isRemoteCacheable(any()) } returns true
        coEvery {
            prepareUseCase.downloadToCache(trackA.path, trackA.size, credentialsId, hostPin, any(), any())
        } coAnswers { deferredA.await() }
        coEvery {
            prepareUseCase.downloadToCache(trackB.path, trackB.size, credentialsId, hostPin, any(), any())
        } coAnswers {
            val target = arg<File>(4)
            target.parentFile?.mkdirs()
            target.writeBytes(sampleBytes)
            Result.success(target)
        }

        val manager = createManager(
            dispatcher = dispatcher,
            scope = this,
            audioManager = audioManager,
            prepareUseCase = prepareUseCase,
            state = MutableStateFlow(browseState(listOf(trackA, trackB))),
            errors = errors,
            mediaPlayerFactory = { _, _ -> player },
        )

        manager.inlinePlayToggle(trackA)
        runCurrent()
        manager.inlinePlayToggle(trackB)
        runCurrent()
        assertEquals(PlaybackStatus.PLAYING, manager.inlinePlayerState.value.status)
        assertEquals(trackB.path, manager.inlinePlayerState.value.playingPath)

        clearMocks(audioManager, answers = false)
        deferredA.complete(Result.failure(IOException("stale track A failed")))
        runCurrent()

        assertEquals(PlaybackStatus.PLAYING, manager.inlinePlayerState.value.status)
        assertEquals(trackB.path, manager.inlinePlayerState.value.playingPath)
        assertTrue(errors.isEmpty())
        @Suppress("DEPRECATION")
        verify(exactly = 0) { audioManager.abandonAudioFocus(any()) }
    }

    @Test
    fun `inlinePlayToggle reports error for unsupported scheme and keeps local playback working`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val audioManager = mockAudioManager()
        val prepareUseCase = mockk<PrepareInlineAudioUseCase>()
        val player = mockk<MediaPlayer>(relaxed = true)
        val errors = mutableListOf<Throwable>()
        val ftpTrack = MediaFile(
            name = "song.mp3",
            path = "ftp://192.168.1.50/song.mp3",
            type = MediaType.AUDIO,
            size = 100L,
            createdDate = 1L,
        )
        val localTrack = MediaFile(
            name = "local.mp3",
            path = File(tempFolder.root, "local.mp3").absolutePath,
            type = MediaType.AUDIO,
            size = 100L,
            createdDate = 1L,
        )

        every { prepareUseCase.isRemoteCacheable(any()) } returns false
        every { prepareUseCase.isDirectPlayable(ftpTrack.path) } returns false
        every { prepareUseCase.isDirectPlayable(localTrack.path) } returns true

        val manager = createManager(
            dispatcher = dispatcher,
            scope = this,
            audioManager = audioManager,
            prepareUseCase = prepareUseCase,
            state = MutableStateFlow(browseState(listOf(ftpTrack, localTrack))),
            errors = errors,
            mediaPlayerFactory = { _, _ -> player },
        )

        manager.inlinePlayToggle(ftpTrack)
        runCurrent()
        assertEquals(1, errors.size)
        assertTrue(errors.first() is PrepareInlineAudioUseCase.InlineAudioException.UnsupportedScheme)
        assertEquals(PlaybackStatus.IDLE, manager.inlinePlayerState.value.status)

        manager.inlinePlayToggle(localTrack)
        runCurrent()
        assertEquals(PlaybackStatus.PLAYING, manager.inlinePlayerState.value.status)
        assertEquals(localTrack.path, manager.inlinePlayerState.value.playingPath)
    }

    private fun createUseCase(
        sftpClient: SftpClient,
        credentialsRepository: NetworkCredentialsRepository,
        endpointResolver: SftpEndpointResolver,
    ): PrepareInlineAudioUseCase = PrepareInlineAudioUseCase(
        smbClient = Lazy { mockk<SmbClient>(relaxed = true) },
        smbOperationsUseCase = mockk<SmbOperationsUseCase>(relaxed = true),
        sftpClient = Lazy { sftpClient },
        credentialsRepository = credentialsRepository,
        endpointResolver = endpointResolver,
    )

    private fun createManager(
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        scope: TestScope,
        audioManager: AudioManager,
        prepareUseCase: PrepareInlineAudioUseCase,
        state: MutableStateFlow<BrowseState>,
        errors: MutableList<Throwable>,
        mediaPlayerFactory: (MediaFile, String) -> MediaPlayer,
    ): BrowseInlineAudioManager {
        val context = mockk<Context>(relaxed = true)
        every { context.getSystemService(Context.AUDIO_SERVICE) } returns audioManager
        every { context.cacheDir } returns tempFolder.root
        return BrowseInlineAudioManager(
            context = context,
            prepareInlineAudioUseCase = prepareUseCase,
            saveResumeStateUseCase = mockk<SaveResumeStateUseCase>(relaxed = true),
            windowIdProvider = { "main" },
            scope = scope,
            stateFlow = state,
            onNavigateToFolder = {},
            onPlaybackError = { errors += it },
            ioDispatcher = dispatcher,
        ).also { it.mediaPlayerFactory = mediaPlayerFactory }
    }

    private fun mockAudioManager(): AudioManager = mockk<AudioManager>(relaxed = true).also {
        @Suppress("DEPRECATION")
        every { it.requestAudioFocus(any(), any(), any()) } returns AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun mockCredentials(port: Int): NetworkCredentialsEntity = mockk(relaxed = true) {
        every { username } returns "exchange-user"
        every { password } returns "secret"
        every { decryptedSshPrivateKey } returns null
        every { this@mockk.port } returns port
    }

    private fun remoteAudioFile(name: String): MediaFile = MediaFile(
        name = name,
        path = "sftp://$tunnelHost:$customPort/mp3/$name",
        type = MediaType.AUDIO,
        size = sampleBytes.size.toLong(),
        createdDate = 1L,
    )

    private fun browseState(files: List<MediaFile>): BrowseState = BrowseState(
        resource = MediaResource(
            id = 1L,
            name = "SZAMEDIA/mp3",
            path = "sftp://$tunnelHost:$customPort/mp3",
            type = ResourceType.SFTP,
            credentialsId = credentialsId,
            hostKeyFingerprint = hostPin,
        ),
        mediaFiles = files,
    )
}
