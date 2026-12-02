package com.sza.fastmediasorter.ui.main.helpers

import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceProfile
import com.sza.fastmediasorter.domain.model.ResourceType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MainFirstRunHintsPolicyTest {

    private val downloadsPath = "/storage/emulated/0/Download"

    private fun userAdded(resources: List<MediaResource>): Boolean =
        MainFirstRunHintsPolicy.hasUserAddedResource(resources, downloadsPath) { null }

    private fun allFilesRow() = MediaResource(
        name = "All files",
        path = "/storage/emulated/0",
        type = ResourceType.LOCAL,
        allFiles = true,
        profile = ResourceProfile.ALL_FILES,
    )

    @Test
    fun `predefined All files row is not a user-added resource`() {
        assertFalse(userAdded(listOf(allFilesRow())))
    }

    @Test
    fun `a local folder at the storage root without the All files profile is user-added`() {
        val folder = allFilesRow().copy(allFiles = false, profile = ResourceProfile.NONE)
        assertTrue(userAdded(listOf(folder)))
    }

    @Test
    fun `a folder the user added next to the All files row is user-added`() {
        val folder = MediaResource(
            name = "Pictures",
            path = "/storage/emulated/0/Pictures",
            type = ResourceType.LOCAL,
        )
        assertTrue(userAdded(listOf(allFilesRow(), folder)))
    }
}
