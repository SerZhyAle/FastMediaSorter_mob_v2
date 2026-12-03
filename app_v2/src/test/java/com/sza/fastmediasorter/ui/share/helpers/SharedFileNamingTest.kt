package com.sza.fastmediasorter.ui.share.helpers

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** S5123: the untrusted-name and bounded-copy guards of the share receiver. */
class SharedFileNamingTest {

    @Test
    fun `path parts never survive`() {
        assertEquals("x.jpg", SharedFileNaming.sanitize("../../x.jpg", FALLBACK))
        assertEquals("y.png", SharedFileNaming.sanitize("a\\..\\y.png", FALLBACK))
    }

    @Test
    fun `a name with nothing usable falls back`() {
        listOf(null, "", "  ", ".", "..", "dir/").forEach {
            assertEquals(FALLBACK, SharedFileNaming.sanitize(it, FALLBACK))
        }
    }

    @Test
    fun `control, direction and reserved characters are removed or replaced`() {
        assertEquals("ab_c.txt", SharedFileNaming.sanitize("a\u0000‮b:c.txt", FALLBACK))
        assertEquals("nomedia", SharedFileNaming.sanitize(".nomedia", FALLBACK))
    }

    @Test
    fun `non latin names are kept`() {
        assertEquals("Отпуск ёлка.jpg", SharedFileNaming.sanitize("Отпуск ёлка.jpg", FALLBACK))
    }

    @Test
    fun `a long name is cut by bytes and keeps its extension`() {
        val name = SharedFileNaming.sanitize("ж".repeat(300) + ".jpeg", FALLBACK)
        assertTrue(name.endsWith(".jpeg"))
        assertTrue(name.toByteArray(Charsets.UTF_8).size <= 200)
    }

    @Test
    fun `a taken name gets a number before the extension`() {
        val taken = setOf("a.jpg", "a (1).jpg")
        assertEquals("a (2).jpg", SharedFileNaming.unique("a.jpg") { it in taken })
        assertEquals("b.jpg", SharedFileNaming.unique("b.jpg") { it in taken })
    }

    @Test
    fun `a stream longer than the bound is refused`() = runBlocking {
        val bytes = ByteArray(10)
        assertTrue(copyWithinBound(ByteArrayInputStream(bytes), ByteArrayOutputStream(), 10L))
        assertFalse(copyWithinBound(ByteArrayInputStream(bytes), ByteArrayOutputStream(), 9L))
    }

    private companion object {
        const val FALLBACK = "shared_file"
    }
}
