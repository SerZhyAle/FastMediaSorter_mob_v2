package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.domain.model.ClipMediaKind
import com.sza.fastmediasorter.domain.model.ClipSaveDestination
import com.sza.fastmediasorter.domain.model.ClipTrimDefaults
import com.sza.fastmediasorter.domain.model.ClipTrimMetadata
import com.sza.fastmediasorter.domain.model.ClipTrimMode
import com.sza.fastmediasorter.domain.model.ClipTrimOutcome
import com.sza.fastmediasorter.domain.model.ClipTrimProgress
import com.sza.fastmediasorter.domain.model.ClipTrimSource
import com.sza.fastmediasorter.domain.model.ClipUnavailableReason
import com.sza.fastmediasorter.domain.model.ResolvedClipSource
import com.sza.fastmediasorter.domain.trim.ClipSourceResolver
import com.sza.fastmediasorter.domain.trim.LocalResolvedFile
import com.sza.fastmediasorter.domain.trim.MediaClipTrimmer
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ClipTrimUseCasesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var sourceResolver: ClipSourceResolver
    private lateinit var trimmer: MediaClipTrimmer
    private lateinit var fileOperationUseCase: FileOperationUseCase

    @Before
    fun setUp() {
        sourceResolver = mockk(relaxed = true)
        trimmer = mockk(relaxed = true)
        fileOperationUseCase = mockk(relaxed = true)
    }

    @Test
    fun `buildDefaultTrimName appends _trim suffix without duplicating`() {
        assertEquals(
            "vacation_trim.mp4",
            ClipTrimDefaults.buildDefaultTrimName("vacation.mov", "mp4"),
        )
        assertEquals(
            "voice_note_trim.m4a",
            ClipTrimDefaults.buildDefaultTrimName("voice_note_trim.m4a", "m4a"),
        )
    }

    @Test
    fun `prepare rejects live stream without staging file`() = runTest {
        val useCase = PrepareClipTrimSourceUseCase(sourceResolver, trimmer)
        val source = ClipTrimSource(
            sourcePath = "https://example.com/live.m3u8",
            displayName = "Live",
            mediaKind = ClipMediaKind.VIDEO,
            isLiveStream = true,
        )

        val result = useCase(source) {}

        assertEquals(
            PrepareClipTrimSourceUseCase.Result.Unavailable(ClipUnavailableReason.LIVE_STREAM),
            result,
        )
        coVerify(exactly = 0) { sourceResolver.resolveToLocalFile(any(), any(), any(), any()) }
    }

    @Test
    fun `prepare rejects clips shorter than 1 second and cleans temp copy`() = runTest {
        val stagedFile = tempFolder.newFile("short.mp4")
        coEvery {
            sourceResolver.resolveToLocalFile(any(), any(), any(), any())
        } returns Result.success(LocalResolvedFile(stagedFile, isTempCopy = true))
        coEvery {
            trimmer.inspect(stagedFile, ClipMediaKind.VIDEO)
        } returns Result.success(
            ClipTrimMetadata(
                durationMs = 850L,
                supportsLosslessContainer = true,
                keyframePositionsMs = listOf(0L),
                outputExtension = "mp4",
            )
        )

        val useCase = PrepareClipTrimSourceUseCase(sourceResolver, trimmer)
        val result = useCase(
            ClipTrimSource("smb://nas/short.mp4", "short.mp4", ClipMediaKind.VIDEO)
        ) {}

        assertEquals(
            PrepareClipTrimSourceUseCase.Result.Unavailable(ClipUnavailableReason.TOO_SHORT),
            result,
        )
        verify(exactly = 1) { sourceResolver.cleanupTempFile(stagedFile) }
    }

    @Test
    fun `trim falls back to re-encode when lossless cut fails`() = runTest {
        val src = tempFolder.newFile("src.mp4")
        val out = tempFolder.newFile("out.mp4")
        val metadata = ClipTrimMetadata(
            durationMs = 15_000L,
            supportsLosslessContainer = true,
            keyframePositionsMs = listOf(0L, 5000L),
            outputExtension = "mp4",
        )
        val resolved = ResolvedClipSource(src, isTempCopy = false, metadata = metadata)
        every { trimmer.decideMode(metadata, 1000L, ClipMediaKind.VIDEO) } returns ClipTrimMode.LOSSLESS
        every { sourceResolver.createTempOutputFile("mp4") } returns out
        coEvery { trimmer.trim(any(), ClipMediaKind.VIDEO.let { ClipTrimMode.LOSSLESS }, any()) } returns
            Result.failure(IllegalStateException("keyframe mismatch"))
        coEvery { trimmer.trim(any(), ClipTrimMode.RE_ENCODE, any()) } returns
            Result.success(ClipTrimMode.RE_ENCODE)

        val progressEvents = mutableListOf<ClipTrimProgress>()
        val useCase = TrimMediaClipUseCase(sourceResolver, trimmer)
        val result = useCase(resolved, 1000L, 6000L, ClipMediaKind.VIDEO) { progressEvents += it }

        assertTrue(result.isSuccess)
        assertEquals(ClipTrimMode.RE_ENCODE, result.getOrThrow().usedMode)
        assertTrue(
            progressEvents.any {
                it is ClipTrimProgress.Trimming &&
                    it.mode == ClipTrimMode.RE_ENCODE &&
                    it.fallbackNotice
            }
        )
    }

    @Test
    fun `save local clip leaves original untouched when trash flag is false`() = runTest {
        val tempOut = tempFolder.newFile("clip_trim.mp4")
        coEvery {
            sourceResolver.saveToLocalFolder(tempOut, "/storage/Movies", "clip_trim.mp4")
        } returns Result.success("clip_trim.mp4")

        val useCase = SaveTrimmedClipUseCase(sourceResolver, fileOperationUseCase)
        val outcome = useCase(
            tempOutputFile = tempOut,
            requestedFileName = "clip_trim.mp4",
            destination = ClipSaveDestination("/storage/Movies", "Movies", isRemoteOrCloud = false),
            moveOriginalToTrash = false,
            originalPath = "/storage/Movies/clip.mp4",
        )

        assertEquals(ClipTrimOutcome.Saved("clip_trim.mp4", "Movies"), outcome)
        coVerify(exactly = 0) { fileOperationUseCase.execute(any()) }
        verify(exactly = 1) { sourceResolver.cleanupTempFile(tempOut) }
    }

    @Test
    fun `save remote clip reports SavedOriginalTrashFailed if trash delete fails`() = runTest {
        val tempOut = tempFolder.newFile("clip_trim.mp4")
        coEvery {
            fileOperationUseCase.execute(match { it is FileOperation.Copy })
        } returns FileOperationResult.Success(
            processedCount = 1,
            operation = FileOperation.Copy(listOf(tempOut), File("smb://nas/Sorted"), overwrite = false),
        )
        coEvery {
            fileOperationUseCase.execute(match { it is FileOperation.Delete })
        } returns FileOperationResult.Failure("read-only")

        val useCase = SaveTrimmedClipUseCase(sourceResolver, fileOperationUseCase)
        val outcome = useCase(
            tempOutputFile = tempOut,
            requestedFileName = "clip_trim.mp4",
            destination = ClipSaveDestination("smb://nas/Sorted", "NAS Sorted", isRemoteOrCloud = true),
            moveOriginalToTrash = true,
            originalPath = "smb://nas/clip.mp4",
        )

        assertEquals(ClipTrimOutcome.SavedOriginalTrashFailed("clip_trim.mp4", "NAS Sorted"), outcome)
        verify(exactly = 1) { sourceResolver.cleanupTempFile(tempOut) }
    }
}
