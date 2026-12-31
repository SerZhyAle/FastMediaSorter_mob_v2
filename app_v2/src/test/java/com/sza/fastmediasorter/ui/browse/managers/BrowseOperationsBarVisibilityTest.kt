package com.sza.fastmediasorter.ui.browse.managers

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.FileOperationType
import com.sza.fastmediasorter.domain.model.UndoOperation
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The bottom bar's Copy/Move must obey the same two switches as the player panel and the per-file menu. */
class BrowseOperationsBarVisibilityTest {

    @Test
    fun `operations bar stays hidden when no files are selected`() {
        assertFalse(BrowseStateUiUpdater.isOperationsBarVisible(hasSelection = false))
        assertTrue(BrowseStateUiUpdater.isOperationsBarVisible(hasSelection = true))
    }

    @Test
    fun `extractDisplayName handles local, network, and SAF paths`() {
        assertEquals("lab-tone-2.mp3", BrowseErrorDisplayManager.extractDisplayName("/Download/lab-tone-2.mp3"))
        assertEquals("clip.mp4", BrowseErrorDisplayManager.extractDisplayName("smb://host/share/dir/clip.mp4/"))
        assertEquals(
            "track.mp3",
            BrowseErrorDisplayManager.extractDisplayName(
                "content://com.android.externalstorage.documents/document/primary%3ADownload%2Ftrack.mp3",
            ),
        )
    }

    @Test
    fun `formatUndoDescription names single copied file and returns null for archive`() {
        val context = mockk<Context>(relaxed = true) {
            every {
                getString(R.string.undo_snackbar_copied_single, "lab-tone-2.mp3")
            } returns "Copied: lab-tone-2.mp3."
        }
        val copyOp = UndoOperation(
            type = FileOperationType.COPY,
            sourceFiles = listOf("/remote/lab-tone-2.mp3"),
            destinationFolder = "/storage/emulated/0/Download",
        )
        assertEquals("Copied: lab-tone-2.mp3.", BrowseErrorDisplayManager.formatUndoDescription(context, copyOp))

        val archiveOp = UndoOperation(
            type = FileOperationType.ARCHIVE,
            sourceFiles = listOf("/storage/emulated/0/a.jpg"),
        )
        assertNull(BrowseErrorDisplayManager.formatUndoDescription(context, archiveOp))
    }

    @Test
    fun `copy shows for a selection when copying is allowed`() {
        assertTrue(BrowseStateUiUpdater.isCopyActionVisible(hasSelection = true, settings = AppSettings()))
    }

    @Test
    fun `copy is hidden when copying is disabled`() {
        val settings = AppSettings(enableCopying = false)
        assertFalse(BrowseStateUiUpdater.isCopyActionVisible(hasSelection = true, settings = settings))
    }

    @Test
    fun `copy is hidden without a selection`() {
        assertFalse(BrowseStateUiUpdater.isCopyActionVisible(hasSelection = false, settings = AppSettings()))
    }

    @Test
    fun `move shows for a writable selection when moving is allowed`() {
        assertTrue(
            BrowseStateUiUpdater.isMoveActionVisible(hasSelection = true, canWrite = true, settings = AppSettings())
        )
    }

    @Test
    fun `move is hidden when moving is disabled`() {
        val settings = AppSettings(enableMoving = false)
        assertFalse(BrowseStateUiUpdater.isMoveActionVisible(hasSelection = true, canWrite = true, settings = settings))
    }

    @Test
    fun `move is hidden on a read-only resource`() {
        assertFalse(
            BrowseStateUiUpdater.isMoveActionVisible(hasSelection = true, canWrite = false, settings = AppSettings())
        )
    }

    @Test
    fun `disabling copying leaves move untouched`() {
        val settings = AppSettings(enableCopying = false)
        assertTrue(BrowseStateUiUpdater.isMoveActionVisible(hasSelection = true, canWrite = true, settings = settings))
    }
}
