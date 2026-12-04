package com.sza.fastmediasorter.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.system.ErrnoException
import android.system.OsConstants
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/**
 * S3967: the replacer stands between every in-place edit and the user's only copy, so each case
 * judges the directory afterwards - the target's bytes and the absence of any temporary sibling.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34]) // Robolectric maxSdkVersion=34; targetSdkVersion=36 needs an explicit pin.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class InPlaceFileReplacerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val original = "original bytes".toByteArray()

    @Test
    fun `a successful write replaces the target and leaves no temporary file`() {
        val target = existingFile("photo.jpg")

        InPlaceFileReplacer.replace(target, "test") { out ->
            out.write("new".toByteArray())
            true
        }

        assertEquals("new", target.readText())
        assertEquals(listOf("photo.jpg"), target.parentFile!!.list()!!.toList())
    }

    @Test
    fun `a write reporting failure keeps the original bytes`() {
        val target = existingFile("photo.jpg")

        assertThrows(IOException::class.java) {
            InPlaceFileReplacer.replace(target, "test") { out ->
                out.write("partial".toByteArray())
                false
            }
        }

        assertArrayEquals(original, target.readBytes())
        assertEquals(listOf("photo.jpg"), target.parentFile!!.list()!!.toList())
    }

    @Test
    fun `a write that throws keeps the original bytes`() {
        val target = existingFile("anim.gif")

        assertThrows(IllegalStateException::class.java) {
            InPlaceFileReplacer.replace(target, "test") { out ->
                out.write("partial".toByteArray())
                error("encoder crashed")
            }
        }

        assertArrayEquals(original, target.readBytes())
        assertEquals(listOf("anim.gif"), target.parentFile!!.list()!!.toList())
    }

    @Test
    fun `a missing target is created`() {
        val target = File(tempFolder.newFolder("downloads"), "anim_speed_2_0x.gif")

        InPlaceFileReplacer.replace(target, "test") { out ->
            out.write("gif".toByteArray())
            true
        }

        assertEquals("gif", target.readText())
        assertEquals(listOf("anim_speed_2_0x.gif"), target.parentFile!!.list()!!.toList())
    }

    @Test
    fun `a bitmap is encoded in the format the extension names`() {
        val target = existingFile("pixel.png")
        val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply { setPixel(0, 0, Color.GREEN) }

        InPlaceFileReplacer.replaceWithBitmap(target, bitmap, "test")
        bitmap.recycle()

        assertEquals(Color.GREEN, BitmapFactory.decodeFile(target.path).getPixel(0, 0))
        assertEquals(listOf("pixel.png"), target.parentFile!!.list()!!.toList())
    }

    @Test
    fun `when sibling creation fails with EPERM the fallback stages and overwrites target cleanly`() {
        val target = existingFile("camera_photo.jpg")
        val stageDir = tempFolder.newFolder("stage_eperm")

        InPlaceFileReplacer.replaceInternal(
            target = target,
            tag = "rotate",
            openSibling = { throw permissionDenied("EPERM", OsConstants.EPERM) },
            fallbackStageDir = stageDir
        ) { out ->
            out.write("rotated".toByteArray())
            true
        }

        assertEquals("rotated", target.readText())
        assertEquals(listOf("camera_photo.jpg"), target.parentFile!!.list()!!.toList())
        assertEquals(emptyList<String>(), stageDir.list()!!.toList())
    }

    @Test
    fun `when sibling creation fails with EACCES the fallback stages and overwrites target cleanly`() {
        val target = existingFile("camera_photo.jpg")
        val stageDir = tempFolder.newFolder("stage_eacces")

        InPlaceFileReplacer.replaceInternal(
            target = target,
            tag = "rotate",
            openSibling = { throw permissionDenied("EACCES", OsConstants.EACCES) },
            fallbackStageDir = stageDir
        ) { out ->
            out.write("cropped".toByteArray())
            true
        }

        assertEquals("cropped", target.readText())
        assertEquals(listOf("camera_photo.jpg"), target.parentFile!!.list()!!.toList())
        assertEquals(emptyList<String>(), stageDir.list()!!.toList())
    }

    @Test
    fun `when fallback write returns false target keeps original bytes and stage file is removed`() {
        val target = existingFile("camera_photo.jpg")
        val stageDir = tempFolder.newFolder("stage_false")

        assertThrows(IOException::class.java) {
            InPlaceFileReplacer.replaceInternal(
                target = target,
                tag = "rotate",
                openSibling = { throw permissionDenied("EPERM", OsConstants.EPERM) },
                fallbackStageDir = stageDir
            ) { out ->
                out.write("partial".toByteArray())
                false
            }
        }

        assertArrayEquals(original, target.readBytes())
        assertEquals(listOf("camera_photo.jpg"), target.parentFile!!.list()!!.toList())
        assertEquals(emptyList<String>(), stageDir.list()!!.toList())
    }

    @Test
    fun `when fallback write throws target keeps original bytes and stage file is removed`() {
        val target = existingFile("camera_photo.jpg")
        val stageDir = tempFolder.newFolder("stage_throw")

        assertThrows(IllegalStateException::class.java) {
            InPlaceFileReplacer.replaceInternal(
                target = target,
                tag = "rotate",
                openSibling = { throw permissionDenied("EPERM", OsConstants.EPERM) },
                fallbackStageDir = stageDir
            ) { out ->
                out.write("partial".toByteArray())
                error("encoder crashed")
            }
        }

        assertArrayEquals(original, target.readBytes())
        assertEquals(listOf("camera_photo.jpg"), target.parentFile!!.list()!!.toList())
        assertEquals(emptyList<String>(), stageDir.list()!!.toList())
    }

    @Test
    fun `when sibling creation fails with a non-permission IOException it is rethrown without falling back`() {
        val target = existingFile("camera_photo.jpg")
        val stageDir = tempFolder.newFolder("stage_enospc")
        var writeCalled = false

        assertThrows(IOException::class.java) {
            InPlaceFileReplacer.replaceInternal(
                target = target,
                tag = "rotate",
                openSibling = { throw IOException("ENOSPC: No space left on device") },
                fallbackStageDir = stageDir
            ) { _ ->
                writeCalled = true
                true
            }
        }

        assertFalse(writeCalled)
        assertArrayEquals(original, target.readBytes())
        assertEquals(listOf("camera_photo.jpg"), target.parentFile!!.list()!!.toList())
        assertEquals(emptyList<String>(), stageDir.list()!!.toList())
    }

    private fun permissionDenied(token: String, errno: Int): FileNotFoundException =
        FileNotFoundException("open failed: $token").apply {
            initCause(ErrnoException("open", errno))
        }

    private fun existingFile(name: String): File =
        File(tempFolder.newFolder("dir"), name).apply { writeBytes(original) }
}
