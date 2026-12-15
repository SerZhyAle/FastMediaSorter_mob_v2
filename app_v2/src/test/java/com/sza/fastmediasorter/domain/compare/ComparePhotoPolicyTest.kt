package com.sza.fastmediasorter.domain.compare

import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ComparePhotoPolicyTest {

    @Test
    fun `isComparableImage accepts images and gifs only`() {
        assertTrue(ComparePhotoPolicy.isComparableImage(file("a.jpg", MediaType.IMAGE)))
        assertTrue(ComparePhotoPolicy.isComparableImage(file("b.gif", MediaType.GIF)))
        assertFalse(ComparePhotoPolicy.isComparableImage(file("v.mp4", MediaType.VIDEO)))
        assertFalse(ComparePhotoPolicy.isComparableImage(file("d.pdf", MediaType.PDF)))
        assertFalse(ComparePhotoPolicy.isComparableImage(file("dir", MediaType.IMAGE, isDirectory = true)))
    }

    @Test
    fun `selectBrowsePair requires exactly two readable images`() {
        val img1 = file("1.jpg", MediaType.IMAGE)
        val img2 = file("2.png", MediaType.IMAGE)
        val img3 = file("3.jpg", MediaType.IMAGE)
        val video = file("clip.mp4", MediaType.VIDEO)
        val files = listOf(img1, img2, img3, video)

        val valid = ComparePhotoPolicy.selectBrowsePair(files, setOf(img1.path, img2.path))
        assertNotNull(valid)
        assertEquals(img1.path, valid?.first?.path)
        assertEquals(img2.path, valid?.second?.path)

        assertNull(ComparePhotoPolicy.selectBrowsePair(files, setOf(img1.path)))
        assertNull(ComparePhotoPolicy.selectBrowsePair(files, setOf(img1.path, img2.path, img3.path)))
        assertNull(ComparePhotoPolicy.selectBrowsePair(files, setOf(img1.path, video.path)))
    }

    @Test
    fun `findNextComparableImage skips non-images and returns null at end`() {
        val img1 = file("1.jpg", MediaType.IMAGE)
        val video = file("2.mp4", MediaType.VIDEO)
        val doc = file("3.txt", MediaType.TEXT)
        val img2 = file("4.jpg", MediaType.IMAGE)
        val files = listOf(img1, video, doc, img2)

        assertEquals(img2.path, ComparePhotoPolicy.findNextComparableImage(files, 0)?.path)
        assertNull(ComparePhotoPolicy.findNextComparableImage(files, 3))
    }

    @Test
    fun `selectDuplicatePair prefers two selected images else first two`() {
        val img1 = file("1.jpg", MediaType.IMAGE)
        val img2 = file("2.jpg", MediaType.IMAGE)
        val img3 = file("3.jpg", MediaType.IMAGE)
        val group = listOf(img1, img2, img3)

        val defaultPair = ComparePhotoPolicy.selectDuplicatePair(group, emptySet())
        assertEquals(img1.path to img2.path, defaultPair?.let { it.first.path to it.second.path })

        val chosenPair = ComparePhotoPolicy.selectDuplicatePair(group, setOf(img2.path, img3.path))
        assertEquals(img2.path to img3.path, chosenPair?.let { it.first.path to it.second.path })

        assertNull(ComparePhotoPolicy.selectDuplicatePair(listOf(img1), emptySet()))
    }

    private fun file(name: String, type: MediaType, isDirectory: Boolean = false): MediaFile = MediaFile(
        name = name,
        path = "/storage/emulated/0/Pictures/$name",
        type = type,
        size = 1024L,
        createdDate = 1_700_000_000_000L,
        isDirectory = isDirectory,
    )
}
