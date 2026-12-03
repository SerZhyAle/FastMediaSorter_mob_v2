package com.sza.fastmediasorter.domain.ocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrLanguageCatalogTest {

    @Test
    fun `every artifact is pinned to a tag and carries a full digest`() {
        val hex = Regex("^[0-9a-f]{64}$")
        OcrLanguageCatalog.languages.flatMap { it.artifacts }.forEach { artifact ->
            assertFalse(artifact.url, artifact.url.contains("/main/"))
            assertTrue(artifact.url, artifact.url.contains("/4.1.0/"))
            assertTrue(artifact.sha256, hex.matches(artifact.sha256))
            assertTrue(artifact.sizeBytes > 0)
        }
    }

    @Test
    fun `every language has a fast tier`() {
        OcrLanguageCatalog.languages.forEach { language ->
            assertTrue(language.tag, language.artifact(OcrModelTier.FAST) != null)
        }
    }

    @Test
    fun `lookups round-trip`() {
        OcrLanguageCatalog.languages.forEach { language ->
            assertEquals(language, OcrLanguageCatalog.byTag(language.tag))
            assertEquals(language, OcrLanguageCatalog.byMlKitCode(language.mlKitCode))
            assertEquals(language, OcrLanguageCatalog.byTesseractCode(language.tesseractCode))
        }
    }

    @Test
    fun `unknown codes are unsupported, never English`() {
        assertNull(OcrLanguageCatalog.byMlKitCode("ja"))
        assertNull(OcrLanguageCatalog.byTesseractCode("jpn"))
        assertNull(OcrLanguageCatalog.byTag("zh-Hans"))
    }
}
