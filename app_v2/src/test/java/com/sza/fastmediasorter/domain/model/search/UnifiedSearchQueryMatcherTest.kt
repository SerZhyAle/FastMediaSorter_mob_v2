package com.sza.fastmediasorter.domain.model.search

import com.sza.fastmediasorter.domain.model.FileAttributes
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnifiedSearchQueryMatcherTest {

    @Test
    fun `matches filename substring and extension case-insensitively`() {
        val pdf = sampleFile(name = "Tax_Report_2026.PDF", type = MediaType.PDF)
        assertTrue(UnifiedSearchQueryMatcher.matches(pdf, false, UnifiedSearchFilter(query = "report .pdf"), NOW_MS))
        assertFalse(UnifiedSearchQueryMatcher.matches(pdf, false, UnifiedSearchFilter(query = ".jpg"), NOW_MS))
    }

    @Test
    fun `media type chips combine as union while attribute chips intersect`() {
        val largeRecentPhoto = sampleFile(
            name = "panorama.jpg",
            type = MediaType.IMAGE,
            size = UnifiedSearchQueryMatcher.LARGE_FILE_MIN_BYTES + 1L,
            lastModified = NOW_MS - ONE_DAY_MS,
        )
        val smallOldVideo = sampleFile(
            name = "clip.mp4",
            type = MediaType.VIDEO,
            size = SMALL_SIZE_BYTES,
            lastModified = NOW_MS - TEN_DAYS_MS,
        )
        val filter = UnifiedSearchFilter(
            quickFilters = setOf(
                UnifiedSearchQuickFilter.PHOTOS,
                UnifiedSearchQuickFilter.VIDEOS,
                UnifiedSearchQuickFilter.LARGE_FILES,
                UnifiedSearchQuickFilter.RECENT,
            )
        )
        assertTrue(UnifiedSearchQueryMatcher.matches(largeRecentPhoto, false, filter, NOW_MS))
        assertFalse(UnifiedSearchQueryMatcher.matches(smallOldVideo, false, filter, NOW_MS))
    }

    @Test
    fun `favorites chip requires favorite flag and excludes directories`() {
        val file = sampleFile(name = "fav.mp3", type = MediaType.AUDIO)
        val dir = file.copy(isDirectory = true)
        val filter = UnifiedSearchFilter(quickFilters = setOf(UnifiedSearchQuickFilter.FAVORITES))

        assertTrue(UnifiedSearchQueryMatcher.matches(file, isFavorite = true, filter, NOW_MS))
        assertFalse(UnifiedSearchQueryMatcher.matches(file, isFavorite = false, filter, NOW_MS))
        assertFalse(UnifiedSearchQueryMatcher.matches(dir, isFavorite = true, filter, NOW_MS))
    }

    @Test
    fun `detects hidden files by leading dot or hidden attribute`() {
        val dotFile = sampleFile(name = ".nomedia", type = MediaType.TEXT)
        val attrHidden = sampleFile(name = "secret.jpg", type = MediaType.IMAGE)
            .copy(attributes = FileAttributes(hidden = true))
        val normal = sampleFile(name = "visible.jpg", type = MediaType.IMAGE)

        assertTrue(UnifiedSearchQueryMatcher.isHiddenFile(dotFile))
        assertTrue(UnifiedSearchQueryMatcher.isHiddenFile(attrHidden))
        assertFalse(UnifiedSearchQueryMatcher.isHiddenFile(normal))
    }

    @Test
    fun `derives parent folder and relative subfolder for local and cloud paths`() {
        val local = UnifiedSearchQueryMatcher.deriveParentAndSubfolder(
            sourceRootPath = "/storage/emulated/0/DCIM",
            filePath = "/storage/emulated/0/DCIM/Trips/2026/img.jpg",
        )
        assertEquals("/storage/emulated/0/DCIM/Trips/2026", local.parentFolderPath)
        assertEquals("Trips/2026", local.subfolderDisplay)

        val cloud = UnifiedSearchQueryMatcher.deriveParentAndSubfolder(
            sourceRootPath = "cloud://gdrive/root",
            filePath = "cloud://gdrive/root/file-id-123",
            cloudDisplayPath = "Work/Invoices/q4.pdf",
        )
        assertEquals("Work/Invoices", cloud.subfolderDisplay)
    }

    @Test
    fun `names the folders of a system picker address instead of its URI segments`() {
        val tree = "content://com.android.externalstorage.documents/tree/primary%3AWalk92%2Fsaf"

        val atRoot = UnifiedSearchQueryMatcher.deriveParentAndSubfolder(
            sourceRootPath = tree,
            filePath = "$tree/document/primary%3AWalk92%2Fsaf%2Fa.jpg",
        )
        assertEquals("", atRoot.subfolderDisplay)
        assertEquals(tree, atRoot.parentFolderPath)

        val nested = UnifiedSearchQueryMatcher.deriveParentAndSubfolder(
            sourceRootPath = tree,
            filePath = "$tree/document/primary%3AWalk92%2Fsaf%2FMy%20trips%2Fa.jpg",
        )
        assertEquals("My trips", nested.subfolderDisplay)
        assertEquals("$tree/document/primary%3AWalk92%2Fsaf%2FMy%20trips", nested.parentFolderPath)
    }

    @Test
    fun `handles a picked volume root and an opaque document id`() {
        val volume = "content://com.android.externalstorage.documents/tree/primary%3A"
        val inVolume = UnifiedSearchQueryMatcher.deriveParentAndSubfolder(
            sourceRootPath = volume,
            filePath = "$volume/document/primary%3ADCIM%2Fa.jpg",
        )
        assertEquals("DCIM", inVolume.subfolderDisplay)

        val downloads = "content://com.android.providers.downloads.documents/tree/downloads"
        val opaque = UnifiedSearchQueryMatcher.deriveParentAndSubfolder(
            sourceRootPath = downloads,
            filePath = "$downloads/document/msf%3A12",
        )
        assertEquals("", opaque.subfolderDisplay)
        assertEquals(downloads, opaque.parentFolderPath)
    }

    private fun sampleFile(
        name: String,
        type: MediaType,
        size: Long = SMALL_SIZE_BYTES,
        lastModified: Long = NOW_MS - ONE_DAY_MS,
    ): MediaFile = MediaFile(
        name = name,
        path = "/storage/emulated/0/Photos/$name",
        type = type,
        size = size,
        createdDate = lastModified,
        lastModified = lastModified,
    )

    private companion object {
        const val NOW_MS = 1_800_000_000_000L
        const val ONE_DAY_MS = 24L * 60L * 60L * 1000L
        const val TEN_DAYS_MS = 10L * ONE_DAY_MS
        const val SMALL_SIZE_BYTES = 2048L
    }
}
