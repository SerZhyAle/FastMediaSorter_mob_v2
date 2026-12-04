package com.sza.fastmediasorter.core

import com.sza.fastmediasorter.ui.exchange.ExchangeClipboardActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * S5143: the template GenerateStaticShortcutsTask emits per variant. A device sees only the emitted copy, so the
 * shape the build relies on - placeholder ids, marker blocks, the clipboard actions - is pinned here instead.
 */
class StaticShortcutsTemplateTest {

    private val template = File("shortcuts/shortcuts.template.xml").readText()

    @Test
    fun `declares the five static shortcuts in menu order`() {
        val ids = Regex("android:shortcutId=\"([a-z_]+)\"").findAll(template).map { it.groupValues[1] }.toList()
        assertEquals(listOf("favorites", "slideshow", "broadcast", "clipboard_send", "clipboard_get"), ids)
    }

    @Test
    fun `every intent targets the variant placeholder`() {
        val packages = Regex("android:targetPackage=\"([^\"]+)\"").findAll(template).map { it.groupValues[1] }.toList()
        assertEquals(5, packages.size)
        assertTrue(packages.all { it == "@APPLICATION_ID@" })
    }

    @Test
    fun `broadcast and clipboard entries sit inside their capability blocks`() {
        assertEquals(listOf("broadcast"), idsInBlock("BROADCAST"))
        assertEquals(listOf("clipboard_send", "clipboard_get"), idsInBlock("CLIPBOARD"))
    }

    @Test
    fun `clipboard intents carry the actions the clipboard window dispatches on`() {
        val clipboard = block("CLIPBOARD")
        assertTrue(clipboard.contains("android:action=\"${ExchangeClipboardActivity.ACTION_SEND_CLIPBOARD}\""))
        assertTrue(clipboard.contains("android:action=\"${ExchangeClipboardActivity.ACTION_GET_CLIPBOARD}\""))
    }

    private fun block(name: String): String =
        Regex("<!-- @IF_$name@ -->(.*?)<!-- @END_$name@ -->", RegexOption.DOT_MATCHES_ALL)
            .findAll(template)
            .single()
            .groupValues[1]

    private fun idsInBlock(name: String): List<String> =
        Regex("android:shortcutId=\"([a-z_]+)\"").findAll(block(name)).map { it.groupValues[1] }.toList()
}
