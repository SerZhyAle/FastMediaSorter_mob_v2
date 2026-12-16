package com.sza.fastmediasorter.wear.domain.tourist

// FMSAND-5665: mirror of app_v2 test domain/tourist/SavedSpotMergerTest.kt; change both together.

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WearSavedSpotMergerTest {

    private val now = 100L * 24 * 60 * 60 * 1000

    private fun spot(id: String, modified: Long = 10L, label: String = id, deleted: Boolean = false) = WearSavedSpot(
        id = id,
        label = label,
        latitude = 46.0,
        longitude = 30.0,
        accuracyMeters = null,
        altitudeMeters = null,
        altitudeSource = null,
        altitudeReference = null,
        origin = WearSpotOrigin.PHONE,
        savedAtMillis = 1L,
        modifiedAtMillis = modified,
        deleted = deleted,
    )

    @Test
    fun `later modification wins`() {
        val merged = WearSavedSpotMerger.merge(
            local = listOf(spot("a", modified = now - 10, label = "old")),
            remote = listOf(spot("a", modified = now - 5, label = "new")),
            nowMillis = now,
        )

        assertEquals("new", merged.single().label)
    }

    @Test
    fun `local wins when it is newer`() {
        val merged = WearSavedSpotMerger.merge(
            local = listOf(spot("a", modified = now - 1, label = "mine")),
            remote = listOf(spot("a", modified = now - 5, label = "theirs")),
            nowMillis = now,
        )

        assertEquals("mine", merged.single().label)
    }

    @Test
    fun `equal time prefers the deletion`() {
        val merged = WearSavedSpotMerger.merge(
            local = listOf(spot("a", modified = now - 5)),
            remote = listOf(spot("a", modified = now - 5, deleted = true)),
            nowMillis = now,
        )

        assertTrue(merged.single().deleted)
    }

    @Test
    fun `tombstone past retention is dropped`() {
        val old = now - WearSavedSpotsSnapshot.TOMBSTONE_RETENTION_MS - 1
        val merged = WearSavedSpotMerger.merge(
            local = listOf(spot("a", modified = old, deleted = true), spot("b", modified = now - 1)),
            remote = emptyList(),
            nowMillis = now,
        )

        assertEquals(listOf("b"), merged.map { it.id })
    }

    @Test
    fun `recent tombstone is kept`() {
        val merged = WearSavedSpotMerger.merge(
            local = listOf(spot("a", modified = now - 1, deleted = true)),
            remote = emptyList(),
            nowMillis = now,
        )

        assertEquals(1, merged.size)
    }

    @Test
    fun `live entries above the cap are all kept`() {
        val local = (1..30).map { spot("l$it", modified = now - it) }
        val remote = (1..21).map { spot("r$it", modified = now - it) }

        val merged = WearSavedSpotMerger.merge(local, remote, now)

        assertEquals(51, merged.count { !it.deleted })
    }

    @Test
    fun `sameContent ignores order`() {
        val a = listOf(spot("a"), spot("b"))

        assertTrue(WearSavedSpotMerger.sameContent(a, a.reversed()))
        assertFalse(WearSavedSpotMerger.sameContent(a, listOf(spot("a"), spot("b", label = "x"))))
    }

    @Test
    fun `offline rename and delete converge in either order`() {
        val base = listOf(spot("a", modified = now - 100), spot("b", modified = now - 100))
        val renamedThere = listOf(spot("a", modified = now - 10, label = "car"), base[1])
        val deletedHere = listOf(base[0], spot("b", modified = now - 20, deleted = true))

        val hereFirst = WearSavedSpotMerger.merge(deletedHere, renamedThere, now)
        val thereFirst = WearSavedSpotMerger.merge(renamedThere, deletedHere, now)

        assertTrue(WearSavedSpotMerger.sameContent(hereFirst, thereFirst))
        assertEquals("car", hereFirst.single { it.id == "a" }.label)
        assertTrue(hereFirst.single { it.id == "b" }.deleted)
        assertTrue(WearSavedSpotMerger.sameContent(WearSavedSpotMerger.merge(hereFirst, hereFirst, now), hereFirst))
    }
}
