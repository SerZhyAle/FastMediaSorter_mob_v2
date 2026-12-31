package com.sza.fastmediasorter.ui.browse.managers

import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.StoragePermissionRule
import org.junit.Assert.assertEquals
import org.junit.Test

class BrowseNoAccessTitleTest {

    @Test
    fun `the music collection names audio when its permission is missing`() {
        val permissions = StoragePermissionRule.mediaReadPermissions("virtual://all_audio", SDK_MEDIA_SPLIT)

        assertEquals(R.string.browse_empty_no_access_audio_title, noAccessTitleFor(permissions))
    }

    @Test
    fun `other collections and folders keep the general title`() {
        val paths = listOf("virtual://all_images", "virtual://all_video", "/storage/emulated/0/Music")

        paths.forEach { path ->
            val permissions = StoragePermissionRule.mediaReadPermissions(path, SDK_MEDIA_SPLIT)
            assertEquals(path, R.string.browse_empty_no_access_title, noAccessTitleFor(permissions))
        }
    }

    @Test
    fun `below the split permissions the music collection keeps the general title`() {
        val permissions = StoragePermissionRule.mediaReadPermissions("virtual://all_audio", SDK_SINGLE_PERMISSION)

        assertEquals(R.string.browse_empty_no_access_title, noAccessTitleFor(permissions))
    }

    private companion object {
        const val SDK_SINGLE_PERMISSION = 32
        const val SDK_MEDIA_SPLIT = 33
    }
}
