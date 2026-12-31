package com.sza.fastmediasorter.data.link.nolegal

import com.sza.fastmediasorter.domain.usecase.link.OpenResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InstagramPhotoPostRouteTest {

    @Test
    fun matches_photoPostWithAndWithoutQuery_isTrue() {
        assertTrue(InstagramPhotoPostRoute.matches("https://www.instagram.com/p/DhCb_I4iOrD/"))
        assertTrue(InstagramPhotoPostRoute.matches("https://www.instagram.com/p/DhCb_I4iOrD/?img_index=3&dmpr=x"))
        assertTrue(InstagramPhotoPostRoute.matches("https://instagram.com/p/DhCb_I4iOrD"))
    }

    @Test
    fun matches_reelStoryAndProfile_isFalse() {
        assertFalse(InstagramPhotoPostRoute.matches("https://www.instagram.com/reel/Dg-AUDZtao6/"))
        assertFalse(InstagramPhotoPostRoute.matches("https://www.instagram.com/stories/someone/123/"))
        assertFalse(InstagramPhotoPostRoute.matches("https://www.instagram.com/someone/"))
    }

    @Test
    fun matches_lookalikeHostOrNonUrl_isFalse() {
        assertFalse(InstagramPhotoPostRoute.matches("https://instagram.com.evil.example/p/abc/"))
        assertFalse(InstagramPhotoPostRoute.matches("https://www.threads.com/p/abc/"))
        assertFalse(InstagramPhotoPostRoute.matches("not a url"))
    }

    @Test
    fun resultFor_emptyList_isNotFound() {
        assertTrue(InstagramPhotoPostRoute.resultFor(emptyList(), null) is OpenResult.NotFound)
    }

    @Test
    fun resultFor_urls_isBatchInOrder() {
        val result = InstagramPhotoPostRoute.resultFor(listOf("https://x/a.jpg", "https://x/b.jpg"), "Post")
        val batch = result as OpenResult.Batch
        assertEquals(listOf("https://x/a.jpg", "https://x/b.jpg"), batch.items.map { it.url })
        assertEquals("Post", batch.label)
    }

    @Test
    fun resultFor_moreThanCap_isTrimmed() {
        val urls = (1..60).map { "https://x/$it.jpg" }
        val batch = InstagramPhotoPostRoute.resultFor(urls, null) as OpenResult.Batch
        assertEquals(50, batch.items.size)
    }
}
