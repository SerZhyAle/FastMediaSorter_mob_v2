package com.sza.fastmediasorter.ui.player.helpers

import com.sza.fastmediasorter.ui.player.helpers.DrawSaveReplaceability.ContentHeaderProbe
import com.sza.fastmediasorter.util.image.ImageSaveBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Unit tests for up-front draw-editor replaceability checks (IMAGE-EDITOR 0.1 rule 4). */
class DrawSaveReplaceabilityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `local writable jpg png and webp are permitted`() {
        listOf("photo.jpg", "sketch.png", "still.webp").forEach { name ->
            val file = writeFile(name, STATIC_BYTES)
            assertNull(name, DrawSaveReplaceability.blockFor(file.path, name))
        }
    }

    @Test
    fun `file uri prefix is normalized for local checks`() {
        val file = writeFile("photo.jpg", STATIC_BYTES)
        assertNull(DrawSaveReplaceability.blockFor("file://${file.path}", file.name))
    }

    @Test
    fun `missing local file returns MISSING`() {
        val missing = File(tempFolder.root, "gone.jpg")
        assertEquals(ImageSaveBlock.MISSING, DrawSaveReplaceability.blockFor(missing.path, missing.name))
    }

    @Test
    fun `non-writable local formats return FORMAT_NOT_WRITABLE`() {
        listOf("anim.gif", "camera.heic", "bitmap.bmp", "icon.ico").forEach { name ->
            val file = writeFile(name, STATIC_BYTES)
            assertEquals(name, ImageSaveBlock.FORMAT_NOT_WRITABLE, DrawSaveReplaceability.blockFor(file.path, name))
        }
    }

    @Test
    fun `read-only local file returns READ_ONLY`() {
        val file = writeFile("locked.png", STATIC_BYTES)
        file.setReadOnly()
        try {
            assertEquals(ImageSaveBlock.READ_ONLY, DrawSaveReplaceability.blockFor(file.path, file.name))
        } finally {
            file.setWritable(true)
        }
    }

    @Test
    fun `writable local file in read-only resource returns READ_ONLY`() {
        val file = writeFile("photo.jpg", STATIC_BYTES)
        assertEquals(
            ImageSaveBlock.READ_ONLY,
            DrawSaveReplaceability.blockFor(file.path, file.name, isResourceReadOnly = true),
        )
    }

    @Test
    fun `animated webp local file returns MULTI_FRAME`() {
        val file = writeFile("anim.webp", ANIMATED_WEBP_HEADER)
        assertEquals(ImageSaveBlock.MULTI_FRAME, DrawSaveReplaceability.blockFor(file.path, file.name))
    }

    @Test
    fun `apng local file returns MULTI_FRAME`() {
        val file = writeFile("anim.png", APNG_HEADER)
        assertEquals(ImageSaveBlock.MULTI_FRAME, DrawSaveReplaceability.blockFor(file.path, file.name))
    }

    @Test
    fun `content uri without extension uses display name for format and header for animation`() {
        val uri = "content://media/external/images/media/42"
        assertNull(
            DrawSaveReplaceability.blockFor(
                path = uri,
                displayName = "photo.jpg",
                openContentHeader = { ContentHeaderProbe.Bytes(STATIC_BYTES, STATIC_BYTES.size) },
            ),
        )
        assertEquals(
            ImageSaveBlock.FORMAT_NOT_WRITABLE,
            DrawSaveReplaceability.blockFor(
                path = uri,
                displayName = "photo.heic",
                openContentHeader = { ContentHeaderProbe.Bytes(STATIC_BYTES, STATIC_BYTES.size) },
            ),
        )
        assertEquals(
            ImageSaveBlock.MULTI_FRAME,
            DrawSaveReplaceability.blockFor(
                path = uri,
                displayName = "anim.webp",
                openContentHeader = { ContentHeaderProbe.Bytes(ANIMATED_WEBP_HEADER, ANIMATED_WEBP_HEADER.size) },
            ),
        )
        assertEquals(
            ImageSaveBlock.MISSING,
            DrawSaveReplaceability.blockFor(
                path = uri,
                displayName = "photo.jpg",
                openContentHeader = { ContentHeaderProbe.Missing },
            ),
        )
        assertEquals(
            ImageSaveBlock.READ_ONLY,
            DrawSaveReplaceability.blockFor(
                path = uri,
                displayName = "photo.jpg",
                isResourceReadOnly = true,
                openContentHeader = { ContentHeaderProbe.Bytes(STATIC_BYTES, STATIC_BYTES.size) },
            ),
        )
    }

    @Test
    fun `remote path reports format block first and read-only otherwise`() {
        assertEquals(
            ImageSaveBlock.FORMAT_NOT_WRITABLE,
            DrawSaveReplaceability.blockFor("smb://server/share/anim.gif", "anim.gif"),
        )
        assertEquals(
            ImageSaveBlock.READ_ONLY,
            DrawSaveReplaceability.blockFor("smb://server/share/photo.jpg", "photo.jpg"),
        )
    }

    @Test
    fun `staged new drawing is never blocked`() {
        val missing = File(tempFolder.root, "staged.heic")
        assertNull(
            DrawSaveReplaceability.blockFor(
                path = missing.path,
                displayName = missing.name,
                isResourceReadOnly = true,
                isStagedNewDrawing = true,
            ),
        )
    }

    @Test
    fun `read-only local file is allowed when write consent can be requested`() {
        val file = writeFile("locked_photo.jpg", STATIC_BYTES)
        file.setReadOnly()
        try {
            assertNull(
                DrawSaveReplaceability.blockFor(
                    path = file.path,
                    displayName = file.name,
                    canRequestWriteConsent = { true },
                ),
            )
        } finally {
            file.setWritable(true)
        }
    }

    @Test
    fun `read-only resource still blocks even when write consent can be requested`() {
        val file = writeFile("locked_ro_resource.jpg", STATIC_BYTES)
        file.setReadOnly()
        try {
            assertEquals(
                ImageSaveBlock.READ_ONLY,
                DrawSaveReplaceability.blockFor(
                    path = file.path,
                    displayName = file.name,
                    isResourceReadOnly = true,
                    canRequestWriteConsent = { true },
                ),
            )
        } finally {
            file.setWritable(true)
        }
    }

    @Test
    fun `animated and unwritable formats stay blocked even when write consent can be requested`() {
        val animatedWebp = writeFile("locked_anim.webp", ANIMATED_WEBP_HEADER)
        val apng = writeFile("locked_apng.png", APNG_HEADER)
        val heic = writeFile("locked_photo.heic", STATIC_BYTES)
        val gif = writeFile("locked_anim.gif", STATIC_BYTES)
        listOf(animatedWebp, apng, heic, gif).forEach { it.setReadOnly() }
        try {
            assertEquals(
                ImageSaveBlock.MULTI_FRAME,
                DrawSaveReplaceability.blockFor(
                    path = animatedWebp.path,
                    displayName = animatedWebp.name,
                    canRequestWriteConsent = { true },
                ),
            )
            assertEquals(
                ImageSaveBlock.MULTI_FRAME,
                DrawSaveReplaceability.blockFor(
                    path = apng.path,
                    displayName = apng.name,
                    canRequestWriteConsent = { true },
                ),
            )
            assertEquals(
                ImageSaveBlock.FORMAT_NOT_WRITABLE,
                DrawSaveReplaceability.blockFor(
                    path = heic.path,
                    displayName = heic.name,
                    canRequestWriteConsent = { true },
                ),
            )
            assertEquals(
                ImageSaveBlock.FORMAT_NOT_WRITABLE,
                DrawSaveReplaceability.blockFor(
                    path = gif.path,
                    displayName = gif.name,
                    canRequestWriteConsent = { true },
                ),
            )
        } finally {
            listOf(animatedWebp, apng, heic, gif).forEach { it.setWritable(true) }
        }
    }

    private fun writeFile(name: String, bytes: ByteArray): File =
        File(tempFolder.root, name).apply { writeBytes(bytes) }

    private companion object {
        val STATIC_BYTES = byteArrayOf(0x01, 0x02, 0x03, 0x04)

        // Minimal RIFF/WEBP header with VP8X chunk and animation flag (bit 1 = 0x02 at byte 20).
        val ANIMATED_WEBP_HEADER = byteArrayOf(
            'R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte(),
            0x20, 0x00, 0x00, 0x00,
            'W'.code.toByte(), 'E'.code.toByte(), 'B'.code.toByte(), 'P'.code.toByte(),
            'V'.code.toByte(), 'P'.code.toByte(), '8'.code.toByte(), 'X'.code.toByte(),
            0x0A, 0x00, 0x00, 0x00,
            0x02, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        )

        // Minimal PNG signature + 13-byte IHDR chunk + acTL chunk header indicating APNG.
        val APNG_HEADER = byteArrayOf(
            0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(),
            0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D,
            'I'.code.toByte(), 'H'.code.toByte(), 'D'.code.toByte(), 'R'.code.toByte(),
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x08, 0x02, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x08,
            'a'.code.toByte(), 'c'.code.toByte(), 'T'.code.toByte(), 'L'.code.toByte(),
            0x00, 0x00, 0x00, 0x02, 0x00, 0x00, 0x00, 0x00,
        )
    }
}
