package com.sza.fastmediasorter.ui.duplicates

import org.junit.Assert.assertEquals
import org.junit.Test

class DuplicateParentPathFormatterTest {

    @Test
    fun safPrimarySubfolderUri_returnsRelativeFolderWithSubfolder() {
        val raw = "content://com.android.externalstorage.documents/tree/primary%3AFMS_Test" +
            "/document/primary%3AFMS_Test%2Fsub%2Fphoto.jpg"
        assertEquals("FMS_Test/sub", formatDuplicateParentPath(raw, "photo.jpg"))
    }

    @Test
    fun safPrimaryRootFolderUri_returnsFolderName() {
        val raw = "content://com.android.externalstorage.documents/tree/primary%3AFMS_Test" +
            "/document/primary%3AFMS_Test%2Fphoto.jpg"
        assertEquals("FMS_Test", formatDuplicateParentPath(raw, "photo.jpg"))
    }

    @Test
    fun safExternalVolumeUri_returnsVolumeAndSubfolder() {
        val raw = "content://com.android.externalstorage.documents/tree/ABCD-1234%3APhotos" +
            "/document/ABCD-1234%3APhotos%2F2026%2Fshot.jpg"
        assertEquals("ABCD-1234: Photos/2026", formatDuplicateParentPath(raw, "shot.jpg"))
    }

    @Test
    fun localPrimaryStoragePath_stripsPrimaryRootAndFileName() {
        assertEquals(
            "DCIM/Camera",
            formatDuplicateParentPath("/storage/emulated/0/DCIM/Camera/IMG_001.jpg", "IMG_001.jpg"),
        )
    }

    @Test
    fun localRootFile_returnsRootSlash() {
        assertEquals(
            "/",
            formatDuplicateParentPath("/storage/emulated/0/photo.jpg", "photo.jpg"),
        )
    }

    @Test
    fun networkPath_keepsSchemeAndParentFolder() {
        assertEquals(
            "smb://192.168.1.10/media/sub",
            formatDuplicateParentPath("smb://192.168.1.10/media/sub/photo.jpg", "photo.jpg"),
        )
    }
}
