package com.sza.fastmediasorter.domain.usecase.metadata

import android.net.Uri
import com.sza.fastmediasorter.core.share.ShareableContent
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.AudioTagEditSpec
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.MetadataEditBatchOutcome
import com.sza.fastmediasorter.domain.model.MetadataSaveOptions
import com.sza.fastmediasorter.domain.model.PhotoMetadataEditSpec
import com.sza.fastmediasorter.domain.repository.MediaMetadataRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.stats.EditKind
import com.sza.fastmediasorter.domain.stats.StatsEvent
import com.sza.fastmediasorter.domain.stats.StatsSink
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaMetadataEditUseCaseTest {

    private val repository: MediaMetadataRepository = mockk()
    private val settingsRepository: SettingsRepository = mockk()
    private val statsSink: StatsSink = mockk(relaxed = true)

    @Test
    fun `ApplyPhotoMetadataEditUseCase reads useTrash and records edit stats when succeeded`() = runTest {
        every { settingsRepository.getSettings() } returns flowOf(AppSettings(useTrash = true))
        val file = MediaFile("photo.jpg", "/tmp/photo.jpg", MediaType.IMAGE, 100L, 1L)
        val spec = PhotoMetadataEditSpec.CLEAN_SHARE
        coEvery {
            repository.applyPhotoEdit(listOf(file), spec, MetadataSaveOptions(useTrash = true))
        } returns MetadataEditBatchOutcome(succeeded = 1, failed = 0, skipped = 0, trashedCount = 1)

        val useCase = ApplyPhotoMetadataEditUseCase(repository, settingsRepository, statsSink)
        val outcome = useCase(listOf(file), spec, MetadataSaveOptions())

        assertEquals(1, outcome.succeeded)
        verify(exactly = 1) { statsSink.record(StatsEvent.Edit(EditKind.IMAGE_EDIT)) }
    }

    @Test
    fun `ApplyAudioTagsEditUseCase forwards useTrash from SettingsRepository`() = runTest {
        every { settingsRepository.getSettings() } returns flowOf(AppSettings(useTrash = true))
        val file = MediaFile("song.mp3", "/tmp/song.mp3", MediaType.AUDIO, 200L, 1L)
        val spec = AudioTagEditSpec(artist = "Artist", updateArtist = true)
        coEvery {
            repository.applyAudioTags(listOf(file), spec, MetadataSaveOptions(useTrash = true))
        } returns MetadataEditBatchOutcome(succeeded = 1, failed = 0, skipped = 0, trashedCount = 1)

        val useCase = ApplyAudioTagsEditUseCase(repository, settingsRepository)
        val outcome = useCase(listOf(file), spec, MetadataSaveOptions())

        assertEquals(1, outcome.succeeded)
        coVerify(exactly = 1) {
            repository.applyAudioTags(listOf(file), spec, MetadataSaveOptions(useTrash = true))
        }
    }

    @Test
    fun `PrepareCleanShareCopyUseCase delegates to repository`() = runTest {
        val uri = mockk<Uri>()
        val content = ShareableContent(uris = listOf(uri), mime = "image/jpeg", mediaType = MediaType.IMAGE)
        val cleaned = ShareableContent(uris = listOf(uri), mime = "image/jpeg", mediaType = MediaType.IMAGE)
        coEvery { repository.prepareCleanShareCopy(content) } returns Result.success(cleaned)

        val useCase = PrepareCleanShareCopyUseCase(repository)
        val res = useCase(content)

        assertTrue(res.isSuccess)
    }
}
