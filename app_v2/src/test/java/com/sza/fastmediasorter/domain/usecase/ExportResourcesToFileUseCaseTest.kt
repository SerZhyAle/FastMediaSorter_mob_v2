package com.sza.fastmediasorter.domain.usecase

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.sza.fastmediasorter.data.resourceshare.ResourceShareSerializer
import com.sza.fastmediasorter.data.transfer.openSyncedOutputStream
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.testing.createMediaResource
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream

/** S5117: a PIN-protected source never reaches the resource share file. */
class ExportResourcesToFileUseCaseTest {

    private val resolver = mockk<ContentResolver>()
    private val context = mockk<Context>().also { every { it.contentResolver } returns resolver }
    private val resourceRepository = mockk<ResourceRepository>()
    private val credentialsRepository = mockk<NetworkCredentialsRepository>(relaxed = true)
    private val serializer = mockk<ResourceShareSerializer>()
    private val target = mockk<Uri>()

    private val useCase = ExportResourcesToFileUseCase(context, resourceRepository, credentialsRepository, serializer)

    @Test
    fun `a protected source is skipped and counted while an open one is exported`() = runTest {
        val open = createMediaResource(id = 1L, name = "Open", path = "/open", type = ResourceType.LOCAL)
        val locked = createMediaResource(id = 2L, name = "Locked", path = "/locked", type = ResourceType.LOCAL)
            .copy(accessPin = "1234")
        val lockedNoPin = createMediaResource(id = 3L, name = "Restored", path = "/restored", type = ResourceType.LOCAL)
            .copy(pinRequired = true)
        coEvery { resourceRepository.getResourceById(1L) } returns open
        coEvery { resourceRepository.getResourceById(2L) } returns locked
        coEvery { resourceRepository.getResourceById(3L) } returns lockedNoPin
        val serialized = slot<List<MediaResource>>()
        every { serializer.serialize(capture(serialized), any()) } returns "<xml/>"
        mockkStatic(SYNCED_STREAMS_CLASS)
        every { resolver.openSyncedOutputStream(target, "wt") } returns ByteArrayOutputStream()

        val result = useCase(listOf(1L, 2L, 3L), target)

        assertEquals(ExportResourcesToFileUseCase.ExportResult.Success(exported = 1, skipped = 2), result)
        assertEquals(listOf("Open"), serialized.captured.map { it.name })
    }

    @After
    fun tearDown() {
        unmockkStatic(SYNCED_STREAMS_CLASS)
    }

    private companion object {
        const val SYNCED_STREAMS_CLASS = "com.sza.fastmediasorter.data.transfer.SyncedOutputStreamsKt"
    }
}
