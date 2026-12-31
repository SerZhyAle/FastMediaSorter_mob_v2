package com.sza.fastmediasorter.domain.usecase.streams

import com.sza.fastmediasorter.data.repository.StreamSourceRepository
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksRecordStore
import javax.inject.Inject

/**
 * S1780: removes every channel that arrived by download, keeping the ones the user typed in.
 *
 * "Downloaded" is the stored origin, not a guess: a channel is CATALOG when it came from the curated
 * catalog and IMPORTED when it came from a playlist this app fetched over HTTP. MANUAL is the only origin
 * a person produces by hand, and it is the only one that survives.
 *
 * @return how many channels were removed, so the caller can report the number instead of a bare "done".
 */
class ClearDownloadedStreamsUseCase @Inject constructor(
    private val repository: StreamSourceRepository,
    private val marks: StreamMarksRecordStore,
) {
    suspend operator fun invoke(): Int {
        // Clearing the downloads takes no mark off on the other devices, whichever side of a running sync it falls on.
        marks.forget()
        val removed = repository.deleteAllDownloaded()
        marks.forget()
        return removed
    }
}
