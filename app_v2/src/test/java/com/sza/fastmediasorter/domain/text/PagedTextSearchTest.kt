package com.sza.fastmediasorter.domain.text

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PagedTextSearchTest {

    private fun search(
        pages: List<String>,
        query: String,
        options: TextSearchOptions = TextSearchOptions(),
        maxMatches: Int = PagedTextSearch.MAX_MATCHES,
    ): PagedTextMatches = runBlocking {
        val pattern = requireNotNull(TextSearchPattern.compile(query, options))
        PagedTextSearch.find(pattern, maxMatches) { pages.getOrNull(it) }
    }

    @Test
    fun `a match cut by a page boundary is found once`() {
        val result = search(listOf("alpha nee", "dle omega needle"), "needle")

        assertEquals(listOf(0, 1), result.matches.map { it.page })
        assertEquals(6, result.matches.first().start)
        assertEquals(12, result.matches.first().end)
    }

    @Test
    fun `matches taken from the next page are not counted again`() {
        val result = search(listOf("a", "aaa"), "aa")

        assertEquals(2, result.matches.size)
    }

    @Test
    fun `whole word skips a longer word, also across pages`() {
        val result = search(listOf("cat con", "cat cat"), "cat", TextSearchOptions(wholeWord = true))

        assertEquals(listOf(0, 1), result.matches.map { it.page })
    }

    @Test
    fun `regex anchors work per line and empty matches are ignored`() {
        val result = search(listOf("ab\nab\n"), "^a|x*", TextSearchOptions(regex = true))

        assertEquals(listOf(0, 3), result.matches.map { it.start })
    }

    @Test
    fun `a match cut by a page boundary has a part on both pages`() {
        val match = search(listOf("alpha nee", "dle omega"), "needle").matches.single()

        assertEquals(6..8, match.rangeOn(0))
        assertEquals(0..2, match.rangeOn(1))
        assertNull(match.rangeOn(2))
    }

    @Test
    fun `an invalid expression compiles to nothing`() {
        assertNull(TextSearchPattern.compile("a)(b", TextSearchOptions(regex = true, wholeWord = true)))
        assertNull(TextSearchPattern.compile("[", TextSearchOptions(regex = true)))
    }

    @Test
    fun `the list is cut at the cap and says so`() {
        val result = search(listOf("aaaa"), "a", maxMatches = 3)

        assertEquals(3, result.matches.size)
        assertTrue(result.truncated)
    }
}
