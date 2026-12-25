package com.sza.fastmediasorter.ui.player.helpers

import com.sza.fastmediasorter.util.image.ImageSaveBlock
import com.sza.fastmediasorter.util.image.ImageSavePlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImageWriteConsentManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `pending write consent round-trips through bundle for every kind`() {
        WriteConsentKind.entries.forEach { kind ->
            val original = PendingWriteConsent(
                kind = kind,
                sourcePath = "/storage/emulated/0/Pictures/photo_${kind.name}.jpg",
                sourceName = "photo_${kind.name}.jpg",
                targetUri = "content://media/external/images/media/${kind.ordinal + 1}",
                stagedFilePath = "/cache/write_consent_stage/${kind.name}.jpg",
                drawMode = DrawSaveMode.SAVE_AND_SHARE,
                closeAfterSave = kind == WriteConsentKind.STANDALONE_DRAW,
                width = 1080,
                height = 1920,
                isReadOnlyResource = kind == WriteConsentKind.IMAGE_EDIT,
                pendingShareAfterCrop = kind == WriteConsentKind.CROP,
            )

            val restored = original.toBundle().toPendingWriteConsent()

            assertNotNull(restored)
            assertEquals(original, restored)
        }
    }

    @Test
    fun `image save plan allows read-only local file when write consent is available`() {
        val file = File(tempFolder.root, "photo.jpg").apply { writeBytes(STATIC_BYTES) }
        file.setReadOnly()
        try {
            assertEquals(
                ImageSaveBlock.READ_ONLY,
                ImageSavePlan.blockFor(file.path) { false },
            )
            assertNull(
                ImageSavePlan.blockFor(file.path) { true },
            )
        } finally {
            file.setWritable(true)
        }
    }

    private companion object {
        val STATIC_BYTES = byteArrayOf(0x01, 0x02, 0x03, 0x04)
    }
}
