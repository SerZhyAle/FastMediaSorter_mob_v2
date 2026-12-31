package com.sza.fastmediasorter.ui.browse.helpers

import com.sza.fastmediasorter.domain.model.FileAttributes
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowseItemOperationPolicyTest {

    private val folder = MediaFile(
        name = "Holiday",
        path = "/storage/emulated/0/DCIM/Holiday",
        type = MediaType.IMAGE,
        size = 0L,
        createdDate = 0L,
        isDirectory = true,
    )

    private val file = MediaFile(
        name = "clip.mp4",
        path = "/storage/emulated/0/DCIM/clip.mp4",
        type = MediaType.VIDEO,
        size = 1024L,
        createdDate = 0L,
    )

    @Test
    fun `folder is selectable`() {
        assertTrue(BrowseItemOperationPolicy.isSelectable(folder))
    }

    @Test
    fun `file is selectable`() {
        assertTrue(BrowseItemOperationPolicy.isSelectable(file))
    }

    @Test
    fun `folder supports transfer and naming operations`() {
        val supported = listOf(
            BrowseItemOperation.SELECT,
            BrowseItemOperation.COPY,
            BrowseItemOperation.MOVE,
            BrowseItemOperation.RENAME,
            BrowseItemOperation.DELETE,
            BrowseItemOperation.REORDER,
        )
        supported.forEach { operation ->
            assertTrue(
                "folder should support $operation",
                BrowseItemOperationPolicy.supports(operation, folder),
            )
        }
    }

    @Test
    fun `folder refuses single-file operations`() {
        val refused = listOf(
            BrowseItemOperation.FAVORITE,
            BrowseItemOperation.OPEN_IN_PLAYER,
            BrowseItemOperation.SEND_TO,
            BrowseItemOperation.INFO,
            BrowseItemOperation.EXTRACT_ARCHIVE,
        )
        refused.forEach { operation ->
            assertFalse(
                "folder should refuse $operation",
                BrowseItemOperationPolicy.supports(operation, folder),
            )
        }
    }

    @Test
    fun `file supports every operation`() {
        BrowseItemOperation.entries.forEach { operation ->
            assertTrue(
                "file should support $operation",
                BrowseItemOperationPolicy.supports(operation, file),
            )
        }
    }

    @Test
    fun `system folder refuses move, rename, and delete while keeping select, copy, and reorder`() {
        val byName = folder.copy(name = "\$Recycle.Bin", path = "smb://host/c/\$Recycle.Bin")
        val byAttr = folder.copy(
            name = "HiddenDir",
            path = "smb://host/c/HiddenDir",
            attributes = FileAttributes(system = true, hidden = true),
        )
        val allowed = listOf(BrowseItemOperation.SELECT, BrowseItemOperation.COPY, BrowseItemOperation.REORDER)
        val refused = listOf(
            BrowseItemOperation.MOVE,
            BrowseItemOperation.RENAME,
            BrowseItemOperation.DELETE,
            BrowseItemOperation.FAVORITE,
            BrowseItemOperation.OPEN_IN_PLAYER,
            BrowseItemOperation.SEND_TO,
            BrowseItemOperation.INFO,
            BrowseItemOperation.EXTRACT_ARCHIVE,
        )

        listOf(byName, byAttr).forEach { systemDir ->
            allowed.forEach { op ->
                assertTrue(
                    "system folder ${systemDir.name} should support $op",
                    BrowseItemOperationPolicy.supports(op, systemDir),
                )
            }
            refused.forEach { op ->
                assertFalse(
                    "system folder ${systemDir.name} should refuse $op",
                    BrowseItemOperationPolicy.supports(op, systemDir),
                )
            }
        }
    }
}
