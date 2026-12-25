package com.sza.fastmediasorter.data.repository

import com.sza.fastmediasorter.domain.model.MetadataReadOnlyReason
import org.junit.Assert.assertEquals
import org.junit.Test

class MediaMetadataReadOnlyReasonTest {

    @Test
    fun `writable local file returns NONE`() {
        val reason = MediaMetadataReadOnlyClassifier.classifyLocal(
            exists = true,
            canWrite = true,
            requiresAllFilesAccess = true,
            isAllFilesAccessHeld = true,
            isDirectFileAccessUnobtainable = false,
            isStoragePermissionGranted = true,
        )
        assertEquals(MetadataReadOnlyReason.NONE, reason)
    }

    @Test
    fun `missing local file returns READ_ONLY_SOURCE`() {
        val reason = MediaMetadataReadOnlyClassifier.classifyLocal(
            exists = false,
            canWrite = false,
            requiresAllFilesAccess = true,
            isAllFilesAccessHeld = false,
            isDirectFileAccessUnobtainable = false,
            isStoragePermissionGranted = false,
        )
        assertEquals(MetadataReadOnlyReason.READ_ONLY_SOURCE, reason)
    }

    @Test
    fun `non-writable local file without all files access returns PERMISSION_MISSING`() {
        val reason = MediaMetadataReadOnlyClassifier.classifyLocal(
            exists = true,
            canWrite = false,
            requiresAllFilesAccess = true,
            isAllFilesAccessHeld = false,
            isDirectFileAccessUnobtainable = false,
            isStoragePermissionGranted = false,
        )
        assertEquals(MetadataReadOnlyReason.PERMISSION_MISSING, reason)
    }

    @Test
    fun `non-writable local file on scoped-storage build returns SCOPED_STORAGE_RESTRICTED`() {
        val reason = MediaMetadataReadOnlyClassifier.classifyLocal(
            exists = true,
            canWrite = false,
            requiresAllFilesAccess = false,
            isAllFilesAccessHeld = false,
            isDirectFileAccessUnobtainable = true,
            isStoragePermissionGranted = true,
        )
        assertEquals(MetadataReadOnlyReason.SCOPED_STORAGE_RESTRICTED, reason)
    }

    @Test
    fun `non-writable local file on legacy api without runtime permission returns PERMISSION_MISSING`() {
        val reason = MediaMetadataReadOnlyClassifier.classifyLocal(
            exists = true,
            canWrite = false,
            requiresAllFilesAccess = false,
            isAllFilesAccessHeld = true,
            isDirectFileAccessUnobtainable = false,
            isStoragePermissionGranted = false,
        )
        assertEquals(MetadataReadOnlyReason.PERMISSION_MISSING, reason)
    }

    @Test
    fun `non-writable local file with all permissions held returns READ_ONLY_SOURCE`() {
        val reason = MediaMetadataReadOnlyClassifier.classifyLocal(
            exists = true,
            canWrite = false,
            requiresAllFilesAccess = true,
            isAllFilesAccessHeld = true,
            isDirectFileAccessUnobtainable = false,
            isStoragePermissionGranted = true,
        )
        assertEquals(MetadataReadOnlyReason.READ_ONLY_SOURCE, reason)
    }

    @Test
    fun `batch summary preserves explicit read-only resource over item permission reason`() {
        val reason = MediaMetadataReadOnlyClassifier.summarizeBatch(
            isResourceReadOnly = true,
            eligibleCount = 1,
            itemReasons = listOf(MetadataReadOnlyReason.PERMISSION_MISSING),
        )
        assertEquals(MetadataReadOnlyReason.READ_ONLY_SOURCE, reason)
    }

    @Test
    fun `batch summary returns PERMISSION_MISSING when every item is permission-blocked`() {
        val reason = MediaMetadataReadOnlyClassifier.summarizeBatch(
            isResourceReadOnly = false,
            eligibleCount = 2,
            itemReasons = listOf(
                MetadataReadOnlyReason.PERMISSION_MISSING,
                MetadataReadOnlyReason.PERMISSION_MISSING,
            ),
        )
        assertEquals(MetadataReadOnlyReason.PERMISSION_MISSING, reason)
    }

    @Test
    fun `batch summary returns SCOPED_STORAGE_RESTRICTED when every item is scoped-storage blocked`() {
        val reason = MediaMetadataReadOnlyClassifier.summarizeBatch(
            isResourceReadOnly = false,
            eligibleCount = 1,
            itemReasons = listOf(MetadataReadOnlyReason.SCOPED_STORAGE_RESTRICTED),
        )
        assertEquals(MetadataReadOnlyReason.SCOPED_STORAGE_RESTRICTED, reason)
    }

    @Test
    fun `batch summary returns NONE when at least one item is writable`() {
        val reason = MediaMetadataReadOnlyClassifier.summarizeBatch(
            isResourceReadOnly = false,
            eligibleCount = 2,
            itemReasons = listOf(
                MetadataReadOnlyReason.PERMISSION_MISSING,
                MetadataReadOnlyReason.NONE,
            ),
        )
        assertEquals(MetadataReadOnlyReason.NONE, reason)
    }
}
