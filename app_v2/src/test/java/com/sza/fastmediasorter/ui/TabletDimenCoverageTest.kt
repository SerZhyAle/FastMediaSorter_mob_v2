package com.sza.fastmediasorter.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * A tablet matches the compact smallest-width buckets too, so a dimen declared there and omitted at
 * sw600dp silently resolves to the compact value on every tablet.
 */
class TabletDimenCoverageTest {

    @Test
    fun `every compact bucket dimen is declared at the tablet threshold`() {
        val folders = resDir().listFiles { file -> file.isDirectory }.orEmpty()
        val compact = folders.filter { COMPACT_FOLDER.matches(it.name) }
        assertTrue("no compact dimen folders found", compact.isNotEmpty())
        val tablet = dimenNames(File(resDir(), TABLET_FOLDER))
        assertTrue("no dimens found in $TABLET_FOLDER", tablet.isNotEmpty())

        val missing = compact.flatMap { folder -> (dimenNames(folder) - tablet).map { "${folder.name}: $it" } }

        assertEquals("declare these in $TABLET_FOLDER", emptyList<String>(), missing.sorted())
    }

    private fun dimenNames(folder: File): Set<String> {
        val builder = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        return folder.listFiles { file -> file.extension == "xml" }.orEmpty().flatMap { file ->
            val nodes = builder.parse(file).getElementsByTagName("dimen")
            (0 until nodes.length).map { nodes.item(it).attributes.getNamedItem("name").nodeValue }
        }.toSet()
    }

    private fun resDir(): File =
        listOf(File("src/main/res"), File("app_v2/src/main/res")).first { it.isDirectory }

    private companion object {
        const val TABLET_FOLDER = "values-sw600dp"
        val COMPACT_FOLDER = Regex("values-sw(320|480)dp(-land)?")
    }
}
