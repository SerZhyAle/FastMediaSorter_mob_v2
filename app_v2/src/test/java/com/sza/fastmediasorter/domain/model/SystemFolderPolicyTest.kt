package com.sza.fastmediasorter.domain.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemFolderPolicyTest {

    @Test
    fun `known Windows system folder names match case-insensitively for directories`() {
        val names = listOf(
            "\$Recycle.Bin",
            "\$winreagent",
            "System Volume Information",
            "msdownld.tmp",
            "found.000",
            "FOUND.123",
            "Config.Msi",
            "Recovery",
        )
        names.forEach { name ->
            assertTrue("expected '$name' to be system folder", SystemFolderPolicy.isSystemFolder(dir(name)))
            assertFalse("expected file '$name' not to be system folder", SystemFolderPolicy.isSystemFolder(file(name)))
        }
    }

    @Test
    fun `normal folders are not treated as system folders`() {
        listOf("Photos", "AdwCleaner", "ExchangeLab", "found.12", "found.abc").forEach { name ->
            assertFalse("expected '$name' not to be system folder", SystemFolderPolicy.isSystemFolder(dir(name)))
        }
    }

    @Test
    fun `system or hidden attributes flag a directory as system folder`() {
        assertTrue(SystemFolderPolicy.isSystemFolder(dir("Custom", FileAttributes(system = true))))
        assertTrue(SystemFolderPolicy.isSystemFolder(dir("Custom", FileAttributes(hidden = true))))
        assertFalse(SystemFolderPolicy.isSystemFolder(dir("Custom", FileAttributes(readOnly = true))))
        assertFalse(SystemFolderPolicy.isSystemFolder(file("Custom", FileAttributes(system = true, hidden = true))))
    }

    private fun dir(name: String, attributes: FileAttributes? = null) = MediaFile(
        name = name,
        path = "smb://host/share/$name",
        type = MediaType.IMAGE,
        size = 0L,
        createdDate = 0L,
        isDirectory = true,
        attributes = attributes,
    )

    private fun file(name: String, attributes: FileAttributes? = null) = MediaFile(
        name = name,
        path = "smb://host/share/$name",
        type = MediaType.IMAGE,
        size = 10L,
        createdDate = 0L,
        isDirectory = false,
        attributes = attributes,
    )
}
