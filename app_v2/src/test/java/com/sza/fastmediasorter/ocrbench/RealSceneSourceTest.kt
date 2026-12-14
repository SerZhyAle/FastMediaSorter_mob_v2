package com.sza.fastmediasorter.ocrbench

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * S2036: the annotation reader across format versions.
 *
 * Version 1 predates word geometry. It has to keep loading, because the alternative - re-annotating every
 * scene before the word axes work at all - is what pushes an author toward filling the words from a
 * recogniser's own output, and scoring a recogniser against itself measures nothing.
 *
 * The fixtures are ordinary annotation resources and reach the corpus through nothing:
 * [RealSceneSource.annotations] walks the manifest, never the annotation directory.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RealSceneSourceTest {

    @Test
    fun `a version one annotation loads and carries no word`() {
        val annotation = RealSceneSource.annotationFor("fixture-version-one")

        assertEquals(1, annotation.version)
        assertTrue(annotation.isScorable())
        assertTrue(
            "a version-1 annotation cannot carry word geometry",
            annotation.textAreas.all { it.words.isEmpty() }
        )
    }

    @Test
    fun `a version two annotation loads its words`() {
        val area = RealSceneSource.annotationFor("fixture-version-two").textAreas.single()

        assertEquals(listOf("Big", "xx"), area.words.map { it.text })
        assertEquals(listOf(30, 18), area.words.map { it.box.height() })
        assertTrue("every word must sit inside its line", area.words.all { area.box.contains(it.box) })
    }

    @Test
    fun `a version outside the supported set is refused, and the message names the set`() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            RealSceneSource.annotationFor("fixture-unsupported-version")
        }

        val message = failure.message.orEmpty()
        assertTrue("the refusal must name the version found: $message", message.contains("99"))
        assertTrue("the refusal must name the supported set: $message", message.contains("1, 2"))
    }

    @Test
    fun `an absent annotation names the script that cannot fix it`() {
        val failure = assertThrows(IllegalStateException::class.java) {
            RealSceneSource.annotationFor("no-such-scene")
        }

        assertTrue(failure.message.orEmpty().contains(RealSceneSource.FETCH_SCRIPT))
    }

    @Test
    fun `every registered scene scores from its committed annotation alone`() {
        val annotations = RealSceneSource.annotations()

        assertEquals(RealSceneSource.manifest().map { it.sceneId }, annotations.map { it.sceneId })
        for (annotation in annotations) {
            assertTrue("${annotation.sceneId} must be scorable", annotation.isScorable())
            for (area in annotation.textAreas) {
                val line = "${annotation.sceneId}: '${area.text}'"
                assertEquals("$line must be spelled by its words", area.text, area.words.joinToString(" ") { it.text })
                assertTrue("$line must contain its words", area.words.all { area.box.contains(it.box) })
            }
        }
    }

    @Test
    fun `the registered scenes differ in resolution, so the threshold fraction has a spread`() {
        val fractions = RealSceneSource.annotations().map(ThresholdFraction::of)

        assertNotNull(
            "an absolute threshold can only be judged on scenes of different scale",
            ThresholdFraction.heightFractionSpread(fractions)
        )
    }
}
