package com.sza.fastmediasorter.wear.domain.model

import com.sza.fastmediasorter.domain.streams.marks.MarksSyncResult

/** The last sync of one entry that came through, at [atMillis] on the watch clock. */
data class WearMarksReport(val atMillis: Long, val result: MarksSyncResult)
