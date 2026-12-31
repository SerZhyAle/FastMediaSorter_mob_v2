package com.sza.fastmediasorter.ui.player.helpers

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class TranslationTextUtilsTest {

    @Test
    fun `a language is named in the language of the sentence around it`() {
        val names = listOf("en", "ru", "uk").map { ui ->
            TranslationTextUtils.getLanguageName("ru", Locale.forLanguageTag(ui))
        }

        assertEquals(listOf("Russian", "русский", "російська"), names)
    }
}
