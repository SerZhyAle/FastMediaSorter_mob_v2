package com.sza.fastmediasorter.ui.addresource.helpers

import com.sza.fastmediasorter.domain.model.StorageVolumeInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SafFolderPickerInitialUriResolverTest {

    private val sdCard = StorageVolumeInfo(
        id = "1A2B-3C4D",
        displayName = "SDCARD",
        isRemovable = true,
        isMounted = true,
        mountPath = "/storage/1A2B-3C4D",
        totalBytes = 1_000_000L,
        availableBytes = 500_000L,
    )

    @Test
    fun `documentIdForPath maps primary root with or without trailing slash`() {
        assertEquals("primary:", SafFolderPickerInitialUriResolver.documentIdForPath("/storage/emulated/0"))
        assertEquals("primary:", SafFolderPickerInitialUriResolver.documentIdForPath("/storage/emulated/0/"))
    }

    @Test
    fun `documentIdForPath maps primary subfolder and secondary user storage`() {
        assertEquals(
            "primary:Download",
            SafFolderPickerInitialUriResolver.documentIdForPath("/storage/emulated/0/Download"),
        )
        assertEquals(
            "primary:Download/FastMediaSorter_Walk",
            SafFolderPickerInitialUriResolver.documentIdForPath("/storage/emulated/0/Download/FastMediaSorter_Walk/"),
        )
        assertEquals(
            "primary:Pictures",
            SafFolderPickerInitialUriResolver.documentIdForPath("/storage/emulated/10/Pictures"),
        )
    }

    @Test
    fun `documentIdForPath maps removable volume root and subfolder`() {
        assertEquals(
            "1A2B-3C4D:",
            SafFolderPickerInitialUriResolver.documentIdForPath("/storage/1A2B-3C4D", listOf(sdCard)),
        )
        assertEquals(
            "1A2B-3C4D:DCIM/Camera",
            SafFolderPickerInitialUriResolver.documentIdForPath("/storage/1A2B-3C4D/DCIM/Camera/", listOf(sdCard)),
        )
    }

    @Test
    fun `documentIdForPath returns null for blank or unknown paths`() {
        assertNull(SafFolderPickerInitialUriResolver.documentIdForPath(""))
        assertNull(SafFolderPickerInitialUriResolver.documentIdForPath("   "))
        assertNull(SafFolderPickerInitialUriResolver.documentIdForPath("/data/local/tmp", listOf(sdCard)))
    }

    @Test
    fun `resolveExplicitDocumentId prefers targetVolume over targetPath`() {
        assertEquals(
            "1A2B-3C4D:",
            SafFolderPickerInitialUriResolver.resolveExplicitDocumentId(
                targetPath = "/storage/emulated/0/Download",
                targetVolume = sdCard,
                removableVolumes = listOf(sdCard),
            ),
        )
        assertEquals(
            "primary:DCIM",
            SafFolderPickerInitialUriResolver.resolveExplicitDocumentId(
                targetPath = "/storage/emulated/0/DCIM",
                targetVolume = null,
                removableVolumes = listOf(sdCard),
            ),
        )
        assertNull(SafFolderPickerInitialUriResolver.resolveExplicitDocumentId())
    }
}
