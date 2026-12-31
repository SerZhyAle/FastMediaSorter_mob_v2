package com.sza.fastmediasorter.ui.browse.managers

import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.mutation.Mutation
import org.junit.Assert.assertEquals
import org.junit.Test

class BrowseRewrittenRowTest {

    @Test
    fun `a file rewritten in place shows the new size and the new time`() {
        val row = MediaFile(
            name = "list.md",
            path = "smb://host/share/list.md",
            type = MediaType.TEXT,
            size = 10L,
            createdDate = 1_000L,
        )
        val mutation = Mutation.Modify(
            resourceId = 1L,
            canonicalPath = row.path,
            size = 71L,
            width = 0,
            height = 0,
            opId = "op",
            timestampMs = 2_000L,
        )

        val updated = row.rewrittenBy(mutation)

        assertEquals(71L, updated.size)
        assertEquals(2_000L, updated.createdDate)
        assertEquals(2_000L, updated.lastModified)
    }
}
