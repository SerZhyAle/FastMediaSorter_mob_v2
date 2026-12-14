package com.sza.fastmediasorter.domain.ocr

import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * S1712: the discard verdict, which is the whole point of the ticket - a rejected fragment has to say
 * which of the four thresholds it failed, not just that it failed (strategic §11 criterion 2).
 *
 * These are the only place the thresholds are asserted. A second copy of any of them elsewhere in the
 * tree would pass its own tests and diverge from this one at the first edit, which is the failure
 * ADR-1 exists to prevent.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OcrBlockFilterTest {

    @Test
    fun `a good fragment is accepted`() {
        val verdict = OcrBlockFilter.evaluate(block(text = "Hello world", confidence = 90f))

        assertEquals(OcrBlockFilter.Verdict.ACCEPTED, verdict)
        assertTrue(OcrBlockFilter.isAccepted(block(text = "Hello world", confidence = 90f)))
    }

    @Test
    fun `confidence below the threshold names the confidence condition`() {
        val verdict = OcrBlockFilter.evaluate(block(text = "Hello world", confidence = 44f))

        assertEquals(OcrBlockFilter.Verdict.LOW_CONFIDENCE, verdict)
    }

    @Test
    fun `confidence exactly at the threshold passes`() {
        val verdict = OcrBlockFilter.evaluate(block(text = "Hello world", confidence = 45f))

        assertEquals(OcrBlockFilter.Verdict.ACCEPTED, verdict)
    }

    @Test
    fun `text shorter than the minimum names the length condition`() {
        val verdict = OcrBlockFilter.evaluate(block(text = "  ab  ", confidence = 90f))

        assertEquals(OcrBlockFilter.Verdict.TEXT_TOO_SHORT, verdict)
    }

    @Test
    fun `punctuation-heavy text names the special-character condition`() {
        val verdict = OcrBlockFilter.evaluate(block(text = "a!!!!", confidence = 90f))

        assertEquals(OcrBlockFilter.Verdict.TOO_MANY_SPECIAL_CHARS, verdict)
    }

    @Test
    fun `text with no letters at all fails the ratio rather than dividing by zero`() {
        val verdict = OcrBlockFilter.evaluate(block(text = "1234", confidence = 90f))

        assertEquals(OcrBlockFilter.Verdict.TOO_MANY_SPECIAL_CHARS, verdict)
    }

    @Test
    fun `a narrow box names the box condition`() {
        val verdict = OcrBlockFilter.evaluate(
            block(text = "Hello world", confidence = 90f, right = 5, bottom = 40),
        )

        assertEquals(OcrBlockFilter.Verdict.BOX_TOO_SMALL, verdict)
    }

    @Test
    fun `a short box names the box condition`() {
        val verdict = OcrBlockFilter.evaluate(
            block(text = "Hello world", confidence = 90f, right = 200, bottom = 5),
        )

        assertEquals(OcrBlockFilter.Verdict.BOX_TOO_SMALL, verdict)
    }

    @Test
    fun `a fragment failing several conditions reports the first one applied`() {
        // Low confidence AND too short: the pipeline used to stop at confidence, and the recorded
        // reason must match what the pipeline actually decided on.
        val verdict = OcrBlockFilter.evaluate(block(text = "a", confidence = 1f))

        assertEquals(OcrBlockFilter.Verdict.LOW_CONFIDENCE, verdict)
    }

    @Test
    fun `cjk short text is accepted`() {
        val singleCharVerdict = OcrBlockFilter.evaluate(block(text = "止", confidence = 90f))
        val doubleCharVerdict = OcrBlockFilter.evaluate(block(text = "出口", confidence = 90f))

        assertEquals(OcrBlockFilter.Verdict.ACCEPTED, singleCharVerdict)
        assertEquals(OcrBlockFilter.Verdict.ACCEPTED, doubleCharVerdict)
    }

    @Test
    fun `abjad script text without vowels is accepted`() {
        val arabicVerdict = OcrBlockFilter.evaluate(block(text = "مرحبا", confidence = 90f))
        val hebrewVerdict = OcrBlockFilter.evaluate(block(text = "שלום", confidence = 90f))

        assertEquals(OcrBlockFilter.Verdict.ACCEPTED, arabicVerdict)
        assertEquals(OcrBlockFilter.Verdict.ACCEPTED, hebrewVerdict)
    }

    @Test
    fun `vowel-less alphabetic text fails translatability`() {
        val latinVerdict = OcrBlockFilter.evaluate(block(text = "bcdfgh", confidence = 90f))
        val cyrillicVerdict = OcrBlockFilter.evaluate(block(text = "бвгджз", confidence = 90f))

        assertEquals(OcrBlockFilter.Verdict.TOO_MANY_SPECIAL_CHARS, latinVerdict)
        assertEquals(OcrBlockFilter.Verdict.TOO_MANY_SPECIAL_CHARS, cyrillicVerdict)
    }

    @Test
    fun `isAccepted agrees with evaluate on every rejection`() {
        val rejected = listOf(
            block(text = "Hello world", confidence = 10f),
            block(text = "ab", confidence = 90f),
            block(text = "a!!!!", confidence = 90f),
            block(text = "Hello world", confidence = 90f, right = 5, bottom = 5),
            block(text = "bcdfgh", confidence = 90f),
        )

        rejected.forEach { block ->
            assertFalse(OcrBlockFilter.isAccepted(block))
            assertTrue(OcrBlockFilter.evaluate(block) != OcrBlockFilter.Verdict.ACCEPTED)
        }
    }

    @Test
    fun `desktop 9px real line is accepted at 12px scene median`() {
        val verdict = OcrBlockFilter.evaluate(
            block(text = "Product site", confidence = 92f, right = 62, bottom = 9),
            sceneMedianHeightPx = 12f,
        )

        assertEquals(OcrBlockFilter.Verdict.ACCEPTED, verdict)
    }

    @Test
    fun `single cjk glyph 9x9 is accepted at 12px scene median`() {
        val verdict = OcrBlockFilter.evaluate(
            block(text = "止", confidence = 90f, right = 9, bottom = 9),
            sceneMedianHeightPx = 12f,
        )

        assertEquals(OcrBlockFilter.Verdict.ACCEPTED, verdict)
    }

    @Test
    fun `high-res artwork noise speck is rejected at 38px scene median`() {
        val verdict = OcrBlockFilter.evaluate(
            block(text = "Rae iad", confidence = 60f, right = 100, bottom = 18),
            sceneMedianHeightPx = 38f,
        )

        assertEquals(OcrBlockFilter.Verdict.BOX_TOO_SMALL, verdict)
    }

    @Test
    fun `artwork noise in the 30 to 44 confidence band is rejected as low confidence`() {
        val verdict = OcrBlockFilter.evaluate(
            block(text = "SSS eee", confidence = 43.7f, right = 225, bottom = 33),
            sceneMedianHeightPx = 19f,
        )

        assertEquals(OcrBlockFilter.Verdict.LOW_CONFIDENCE, verdict)
    }

    @Test
    fun `clean desktop ui line at 50 confidence is accepted`() {
        val verdict = OcrBlockFilter.evaluate(
            block(text = "Download", confidence = 50f, right = 131, bottom = 34),
            sceneMedianHeightPx = 11f,
        )

        assertEquals(OcrBlockFilter.Verdict.ACCEPTED, verdict)
    }

    @Test
    fun `narrow vertical sliver is rejected by relative width floor`() {
        val verdict = OcrBlockFilter.evaluate(
            block(text = "Hello", confidence = 90f, right = 18, bottom = 40),
            sceneMedianHeightPx = 40f,
        )

        assertEquals(OcrBlockFilter.Verdict.BOX_TOO_SMALL, verdict)
    }

    @Test
    fun `sceneMedianHeightPx ignores low-confidence short and non-translatable noise`() {
        val blocks = listOf(
            block(text = "noise low", confidence = 10f, bottom = 100),
            block(text = "ab", confidence = 90f, bottom = 100),
            block(text = "bcdfgh", confidence = 90f, bottom = 100),
            block(text = "First line", confidence = 95f, bottom = 12),
            block(text = "Second line", confidence = 95f, bottom = 14),
            block(text = "Third line", confidence = 95f, bottom = 16),
        )

        assertEquals(14f, OcrBlockFilter.sceneMedianHeightPx(blocks))
    }

    @Test
    fun `sceneMedianHeightPx uses word typeSizePx rather than inflated line box height`() {
        val inflated = OcrTextBlock(
            text = "O Settings",
            boundingBox = Rect(0, 0, 200, 48),
            confidence = 90f,
            words = listOf(
                OcrWord("O", Rect(0, 0, 48, 48), 80f),
                OcrWord("Settings", Rect(56, 18, 150, 30), 95f),
                OcrWord("tab", Rect(156, 18, 190, 30), 95f),
            ),
        )
        val blocks = listOf(
            inflated,
            block(text = "First line", confidence = 95f, bottom = 12),
            block(text = "Second line", confidence = 95f, bottom = 14),
        )

        assertEquals(12f, OcrBlockFilter.sceneMedianHeightPx(blocks))
    }

    @Test
    fun `sceneMedianHeightPx falls back to boundingBox height when words is null`() {
        val blocks = listOf(
            block(text = "First line", confidence = 95f, bottom = 10),
            block(text = "Second line", confidence = 95f, bottom = 20),
            block(text = "Third line", confidence = 95f, bottom = 30),
            block(text = "Fourth line", confidence = 95f, bottom = 40),
        )

        assertEquals(25f, OcrBlockFilter.sceneMedianHeightPx(blocks))
    }

    @Test
    fun `sceneMedianHeightPx returns null when fewer than three valid lines exist`() {
        assertEquals(null, OcrBlockFilter.sceneMedianHeightPx(emptyList()))
        assertEquals(
            null,
            OcrBlockFilter.sceneMedianHeightPx(listOf(block(text = "One", confidence = 90f, bottom = 20))),
        )
        assertEquals(
            null,
            OcrBlockFilter.sceneMedianHeightPx(
                listOf(
                    block(text = "One", confidence = 90f, bottom = 20),
                    block(text = "Two", confidence = 90f, bottom = 24),
                ),
            ),
        )
    }

    @Test
    fun `absolute 6x6 floor still rejects 5px specks when scene median is small`() {
        val verdict = OcrBlockFilter.evaluate(
            block(text = "Hello", confidence = 90f, right = 40, bottom = 5),
            sceneMedianHeightPx = 8f,
        )

        assertEquals(OcrBlockFilter.Verdict.BOX_TOO_SMALL, verdict)
    }

    @Test
    fun `effectiveMin bounds clamp non-positive and null medians to absolute floor`() {
        assertEquals(OcrBlockFilter.MIN_ABSOLUTE_BOX_WIDTH.toFloat(), OcrBlockFilter.effectiveMinWidthPx(null))
        assertEquals(OcrBlockFilter.MIN_ABSOLUTE_BOX_HEIGHT.toFloat(), OcrBlockFilter.effectiveMinHeightPx(null))
        assertEquals(OcrBlockFilter.MIN_ABSOLUTE_BOX_WIDTH.toFloat(), OcrBlockFilter.effectiveMinWidthPx(0f))
        assertEquals(OcrBlockFilter.MIN_ABSOLUTE_BOX_HEIGHT.toFloat(), OcrBlockFilter.effectiveMinHeightPx(-10f))
        assertEquals(19f, OcrBlockFilter.effectiveMinHeightPx(38f))
        assertEquals(19f, OcrBlockFilter.effectiveMinWidthPx(38f))
    }

    private fun block(
        text: String,
        confidence: Float,
        right: Int = 200,
        bottom: Int = 40,
    ) = OcrTextBlock(
        text = text,
        boundingBox = Rect(0, 0, right, bottom),
        confidence = confidence,
    )
}
