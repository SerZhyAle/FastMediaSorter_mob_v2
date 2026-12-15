package com.sza.fastmediasorter.domain.tourist

import com.sza.fastmediasorter.domain.model.tourist.SavedSpot
import com.sza.fastmediasorter.domain.model.tourist.SavedSpotsSnapshot
import com.sza.fastmediasorter.domain.model.tourist.SpotOrigin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SavedSpotMergerTest {

    private val now = 100L * 24 * 60 * 60 * 1000

    private fun spot(id: String, modified: Long = 10L, label: String = id, deleted: Boolean = false) = SavedSpot(
        id = id,
        label = label,
        latitude = 46.0,
        longitude = 30.0,
        accuracyMeters = null,
        altitudeMeters = null,
        altitudeSource = null,
        altitudeReference = null,
        origin = SpotOrigin.PHONE,
        savedAtMillis = 1L,
        modifiedAtMillis = modified,
        deleted = deleted,
    )

    @Test
    fun `later modification wins`() {
        val merged = SavedSpotMerger.merge(
            local = listOf(spot("a", modified = now - 10, label = "old")),
            remote = listOf(spot("a", modified = now - 5, label = "new")),
            nowMillis = now,
        )

        assertEquals("new", merged.single().label)
    }

    @Test
    fun `local wins when it is newer`() {
        val merged = SavedSpotMerger.merge(
            local = listOf(spot("a", modified = now - 1, label = "mine")),
            remote = listOf(spot("a", modified = now - 5, label = "theirs")),
            nowMillis = now,
        )

        assertEquals("mine", merged.single().label)
    }

    @Test
    fun `equal time prefers the deletion`() {
        val merged = SavedSpotMerger.merge(
            local = listOf(spot("a", modified = now - 5)),
            remote = listOf(spot("a", modified = now - 5, deleted = true)),
            nowMillis = now,
        )

        assertTrue(merged.single().deleted)
    }

    @Test
    fun `tombstone past retention is dropped`() {
        val old = now - SavedSpotsSnapshot.TOMBSTONE_RETENTION_MS - 1
        val merged = SavedSpotMerger.merge(
            local = listOf(spot("a", modified = old, deleted = true), spot("b", modified = now - 1)),
            remote = emptyList(),
            nowMillis = now,
        )

        assertEquals(listOf("b"), merged.map { it.id })
    }

    @Test
    fun `recent tombstone is kept`() {
        val merged = SavedSpotMerger.merge(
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

        val merged = SavedSpotMerger.merge(local, remote, now)

        assertEquals(51, merged.count { !it.deleted })
    }

    @Test
    fun `sameContent ignores order`() {
        val a = listOf(spot("a"), spot("b"))

        assertTrue(SavedSpotMerger.sameContent(a, a.reversed()))
        assertFalse(SavedSpotMerger.sameContent(a, listOf(spot("a"), spot("b", label = "x"))))
    }

    @Test
    fun `offline rename and delete converge in either order`() {
        val base = listOf(spot("a", modified = now - 100), spot("b", modified = now - 100))
        val renamedHere = listOf(spot("a", modified = now - 10, label = "car"), base[1])
        val deletedThere = listOf(base[0], spot("b", modified = now - 20, deleted = true))

        val hereFirst = SavedSpotMerger.merge(renamedHere, deletedThere, now)
        val thereFirst = SavedSpotMerger.merge(deletedThere, renamedHere, now)

        assertTrue(SavedSpotMerger.sameContent(hereFirst, thereFirst))
        assertEquals("car", hereFirst.single { it.id == "a" }.label)
        assertTrue(hereFirst.single { it.id == "b" }.deleted)
        assertTrue(SavedSpotMerger.sameContent(SavedSpotMerger.merge(hereFirst, hereFirst, now), hereFirst))
    }
}
