package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.domain.model.HostPort
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceProfile
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.SortMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM coverage for [mergeLegacyXmlResource] (S5149): a legacy XML re-import keeps every field the XML does
 * not carry, takes the ones it does carry, and keeps the PIN state of a protected row (S5115).
 */
class ImportSettingsLegacyXmlMergeTest {

    @Test
    fun keepsDeviceOwnedFieldsOfMatchedRow() {
        val existing = row().copy(
            id = 7,
            accountId = "drive-account",
            fileCount = 42,
            subfolderCount = 3,
            lastViewedFile = "a.jpg",
            lastScrollPosition = 15,
            lastAccessedDate = 1_000L,
            createdDate = 2_000L,
            lastBrowseDate = 3_000L,
            lastSyncDate = 4_000L,
            slideshowInterval = 25,
            showSubfoldersAsItems = true,
            rememberFileList = true,
            profile = ResourceProfile.VIDEO_LIBRARY,
            isWritable = true,
            isAvailable = false,
            iconId = "ico-01-002",
            hostKeyFingerprint = "SHA256:abc",
            needsSignIn = true,
            altAccessPaths = listOf(HostPort("lan.example", 22)),
            accessNote = "reachable over LAN",
            isHidden = true,
            storageVolumeId = "volume-1",
            exchangeAccount = "entry-1",
            exchangeResourceId = "res-9",
        )

        val merged = mergeLegacyXmlResource(existing, row(name = "Photos renamed"))

        assertEquals(deviceOwned(existing), deviceOwned(merged))
    }

    @Test
    fun takesXmlCarriedFieldsFromImport() {
        val existing = row().copy(id = 7, comment = "old", sortMode = SortMode.NAME_ASC, readSpeedMbps = 1.0)
        val imported = row(name = "Photos renamed").copy(
            comment = "from xml",
            sortMode = SortMode.DATE_DESC,
            readSpeedMbps = 88.5,
        )

        val merged = mergeLegacyXmlResource(existing, imported)

        assertEquals("Photos renamed", merged.name)
        assertEquals("from xml", merged.comment)
        assertEquals(SortMode.DATE_DESC, merged.sortMode)
        assertEquals(88.5, merged.readSpeedMbps)
    }

    @Test
    fun keepsPinOfProtectedRow() {
        val existing = row().copy(id = 7, accessPin = "1234", pinRequired = true)

        val merged = mergeLegacyXmlResource(existing, row())

        assertEquals("1234", merged.accessPin)
        assertTrue(merged.pinRequired)
    }

    @Test
    fun keepsExistingId() {
        val merged = mergeLegacyXmlResource(row().copy(id = 7), row())

        assertEquals(7L, merged.id)
    }

    private fun row(
        name: String = "Photos",
        path: String = "/storage/photos",
        type: ResourceType = ResourceType.LOCAL,
    ): MediaResource = MediaResource(name = name, path = path, type = type)

    /** The 24 fields [mergeLegacyXmlResource] keeps from the matched row, in a fixed order. */
    private fun deviceOwned(resource: MediaResource): List<Any?> = listOf(
        resource.accountId,
        resource.fileCount,
        resource.subfolderCount,
        resource.lastViewedFile,
        resource.lastScrollPosition,
        resource.lastAccessedDate,
        resource.createdDate,
        resource.lastBrowseDate,
        resource.lastSyncDate,
        resource.slideshowInterval,
        resource.showSubfoldersAsItems,
        resource.rememberFileList,
        resource.profile,
        resource.isWritable,
        resource.isAvailable,
        resource.iconId,
        resource.hostKeyFingerprint,
        resource.needsSignIn,
        resource.altAccessPaths,
        resource.accessNote,
        resource.isHidden,
        resource.storageVolumeId,
        resource.exchangeAccount,
        resource.exchangeResourceId,
    )
}
