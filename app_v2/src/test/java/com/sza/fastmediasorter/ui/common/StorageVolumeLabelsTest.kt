package com.sza.fastmediasorter.ui.common

import com.sza.fastmediasorter.domain.model.StorageVolumeInfo
import com.sza.fastmediasorter.ui.common.StorageVolumeLabels.GenericVolumeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StorageVolumeLabelsTest {

    @Test
    fun `primary volume always classifies as PRIMARY regardless of OS description`() {
        assertEquals(
            GenericVolumeKind.PRIMARY,
            StorageVolumeLabels.classifyGeneric(
                volumeId = StorageVolumeInfo.PRIMARY_VOLUME_ID,
                rawDisplayName = "Internal storage",
            ),
        )
        assertEquals(
            GenericVolumeKind.PRIMARY,
            StorageVolumeLabels.classifyGeneric(
                volumeId = "PRIMARY",
                rawDisplayName = "",
            ),
        )
    }

    @Test
    fun `generic English SD card label classifies as SD_CARD`() {
        assertEquals(
            GenericVolumeKind.SD_CARD,
            StorageVolumeLabels.classifyGeneric(
                volumeId = "1234-5678",
                rawDisplayName = "SD card",
                isRemovable = true,
            ),
        )
    }

    @Test
    fun `OS-localized SD card label matching system string classifies as SD_CARD`() {
        assertEquals(
            GenericVolumeKind.SD_CARD,
            StorageVolumeLabels.classifyGeneric(
                volumeId = "1234-5678",
                rawDisplayName = "SD-Karte",
                isRemovable = true,
                osSdCardLabel = "SD-Karte",
            ),
        )
    }

    @Test
    fun `generic USB drive labels classify as USB_DRIVE`() {
        assertEquals(
            GenericVolumeKind.USB_DRIVE,
            StorageVolumeLabels.classifyGeneric(
                volumeId = "ABCD-1234",
                rawDisplayName = "USB drive",
                isRemovable = true,
            ),
        )
        assertEquals(
            GenericVolumeKind.USB_DRIVE,
            StorageVolumeLabels.classifyGeneric(
                volumeId = "ABCD-1234",
                rawDisplayName = "USB-Laufwerk",
                isRemovable = true,
                osUsbDriveLabels = listOf("USB-Laufwerk"),
            ),
        )
    }

    @Test
    fun `blank removable display name classifies as REMOVABLE_FALLBACK`() {
        assertEquals(
            GenericVolumeKind.REMOVABLE_FALLBACK,
            StorageVolumeLabels.classifyGeneric(
                volumeId = "1234-5678",
                rawDisplayName = "   ",
                isRemovable = true,
            ),
        )
    }

    @Test
    fun `custom filesystem volume label is preserved verbatim`() {
        assertNull(
            StorageVolumeLabels.classifyGeneric(
                volumeId = "1234-5678",
                rawDisplayName = "SANDISK_64G",
                isRemovable = true,
                osSdCardLabel = "SD card",
            ),
        )
        assertNull(
            StorageVolumeLabels.classifyGeneric(
                volumeId = "1234-5678",
                rawDisplayName = "Samsung SD card",
                isRemovable = true,
                osSdCardLabel = "SD card",
            ),
        )
    }
}
