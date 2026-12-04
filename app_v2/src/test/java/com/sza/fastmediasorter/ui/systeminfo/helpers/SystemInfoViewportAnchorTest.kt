package com.sza.fastmediasorter.ui.systeminfo.helpers

import com.sza.fastmediasorter.ui.systeminfo.model.SystemInfoListItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SystemInfoViewportAnchorTest {

    private val items = listOf(
        header("device"),
        field("device", "Model"),
        field("device", "Brand"),
        header("display/main"),
        field("display/main", "Size"),
        header("battery"),
    )

    @Test
    fun `header key is the group key, never the title`() {
        assertEquals("h:device", header("device").anchorKey())
    }

    @Test
    fun `empty state has no anchor`() {
        assertNull(SystemInfoListItem.EmptyState("nothing").anchorKey())
    }

    @Test
    fun `exact header is found`() {
        assertEquals(5, items.indexOfAnchor("h:battery"))
    }

    @Test
    fun `exact field is found`() {
        assertEquals(2, items.indexOfAnchor("f:device/Brand"))
    }

    @Test
    fun `missing field falls back to its group header even when the group key holds a slash`() {
        assertEquals(3, items.indexOfAnchor("f:display/main/Refresh rate"))
    }

    @Test
    fun `unknown anchor restores nothing`() {
        assertEquals(-1, items.indexOfAnchor("h:retired"))
        assertEquals(-1, items.indexOfAnchor("f:retired/Value"))
    }

    private fun header(key: String) = SystemInfoListItem.SectionHeader(
        title = key.uppercase(),
        stateKey = key,
        count = 1,
        isExpanded = true,
        iconRes = null,
    )

    private fun field(key: String, label: String) = SystemInfoListItem.Field(
        sectionKey = key,
        label = label,
        value = "v",
        isShaded = false,
    )
}
