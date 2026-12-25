package com.sza.fastmediasorter.ui.player.helpers

import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerMediaFilesLoaderReconcileTest {

    @Test
    fun `reconcileFavoriteFlags keeps the failing element untouched and continues with siblings`() {
        val first = mediaFile("sftp://host/library/first.mp3")
        val broken = mediaFile("sftp://host/library/broken.mp3")
        val third = mediaFile("sftp://host/library/third.mp3")
        val failedPaths = mutableListOf<String>()

        val result = reconcileFavoriteFlags(
            files = listOf(first, broken, third),
            favoriteMap = mapOf(
                first.path to true,
                broken.path to true,
                third.path to false
            ),
            copyFavorite = { file, isFavorite ->
                if (file.path == broken.path) {
                    throw IllegalStateException("corrupted MediaFile")
                }
                file.copy(isFavorite = isFavorite)
            },
            onFailure = { file, _ ->
                failedPaths += file.path
            }
        )

        assertEquals(3, result.size)
        assertTrue(result[0].isFavorite)
        assertSame(broken, result[1])
        assertFalse(result[1].isFavorite)
        assertFalse(result[2].isFavorite)
        assertEquals(listOf(broken.path), failedPaths)
    }

    @Test
    fun `resolveInitialShowCommandPanel honors explicit fullscreen launch over default`() {
        assertFalse(
            resolveInitialShowCommandPanel(
                resourceShowCommandPanel = null,
                defaultShowCommandPanel = true,
                enterFullscreenOnLaunch = true,
            )
        )
    }

    @Test
    fun `resolveInitialShowCommandPanel hides command panel for video when openVideoInFullscreen is on`() {
        assertFalse(
            resolveInitialShowCommandPanel(
                resourceShowCommandPanel = null,
                defaultShowCommandPanel = true,
                enterFullscreenOnLaunch = false,
                openVideoInFullscreen = true,
                initialMediaType = MediaType.VIDEO,
            )
        )
    }

    @Test
    fun `resolveInitialShowCommandPanel keeps explicit resource override over openVideoInFullscreen`() {
        assertTrue(
            resolveInitialShowCommandPanel(
                resourceShowCommandPanel = true,
                defaultShowCommandPanel = true,
                enterFullscreenOnLaunch = false,
                openVideoInFullscreen = true,
                initialMediaType = MediaType.VIDEO,
            )
        )
    }

    @Test
    fun `resolveInitialShowCommandPanel keeps default for non-video media`() {
        assertTrue(
            resolveInitialShowCommandPanel(
                resourceShowCommandPanel = null,
                defaultShowCommandPanel = true,
                enterFullscreenOnLaunch = false,
                openVideoInFullscreen = true,
                initialMediaType = MediaType.IMAGE,
            )
        )
    }

    @Test
    fun `classifyEmptyPlayerReason prefers size filtered over type gated`() {
        assertEquals(
            EmptyPlayerReason.SIZE_FILTERED,
            classifyEmptyPlayerReason(sizeSuppressedCount = 50, typeSuppressedCount = 12),
        )
    }

    @Test
    fun `classifyEmptyPlayerReason returns type gated when only global type gate hides files`() {
        assertEquals(
            EmptyPlayerReason.TYPE_GATED,
            classifyEmptyPlayerReason(sizeSuppressedCount = 0, typeSuppressedCount = 5),
        )
    }

    @Test
    fun `classifyEmptyPlayerReason returns empty when no filter hides files`() {
        assertEquals(
            EmptyPlayerReason.EMPTY,
            classifyEmptyPlayerReason(sizeSuppressedCount = 0, typeSuppressedCount = 0),
        )
    }

    private fun mediaFile(path: String): MediaFile = MediaFile(
        name = path.substringAfterLast('/'),
        path = path,
        type = MediaType.AUDIO,
        size = 1024L,
        createdDate = 1L
    )
}