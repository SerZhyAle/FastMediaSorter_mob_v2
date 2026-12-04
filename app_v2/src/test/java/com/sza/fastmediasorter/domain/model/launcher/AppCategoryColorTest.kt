package com.sza.fastmediasorter.domain.model.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class AppCategoryColorTest {

    @Test
    fun `every publisher category has its own colour and social is green`() {
        val colours = (0..8).map { AppCategoryColor.forSystemCategory(it) }

        assertTrue(colours.all { it != null })
        assertEquals(colours.size, colours.toSet().size)
        assertEquals(AppCategoryColor.GREEN, AppCategoryColor.forSystemCategory(4))
        assertNull(AppCategoryColor.forSystemCategory(-1))
        assertNull(AppCategoryColor.forSystemCategory(null))
    }

    @Test
    fun `keys are unique and resolve back`() {
        val keys = AppCategoryColor.entries.map { it.key }

        assertEquals(keys.size, keys.toSet().size)
        AppCategoryColor.entries.forEach { assertEquals(it, AppCategoryColor.fromKey(it.key)) }
        assertNull(AppCategoryColor.fromKey("mauve"))
        assertNull(AppCategoryColor.fromKey(null))
    }

    @Test
    fun `a random pick prefers a colour nobody uses`() {
        val free = AppCategoryColor.BROWN
        val used = AppCategoryColor.entries - free

        repeat(20) { seed -> assertEquals(free, AppCategoryColor.pickRandom(used, Random(seed))) }
    }

    @Test
    fun `a random pick still answers when every colour is used`() {
        val picked = AppCategoryColor.pickRandom(AppCategoryColor.entries, Random(1))

        assertTrue(picked in AppCategoryColor.entries)
    }
}
