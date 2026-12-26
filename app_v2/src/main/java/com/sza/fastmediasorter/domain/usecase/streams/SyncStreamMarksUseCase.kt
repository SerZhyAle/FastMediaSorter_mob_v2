package com.sza.fastmediasorter.domain.usecase.streams

import com.sza.fastmediasorter.domain.streams.marks.MarksSyncResult
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksCarrier
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksRounds
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksSyncRun
import javax.inject.Inject
import javax.inject.Singleton

/** STREAM-MARKS-SYNC rule 20: every account of this device, one at a time (see [StreamMarksRounds]). */
@Singleton
class SyncStreamMarksUseCase @Inject constructor(run: StreamMarksSyncRun) {

    private val rounds = StreamMarksRounds(run)

    /** The answer of every account by its key. */
    suspend operator fun invoke(carriers: List<StreamMarksCarrier>): Map<String, Result<MarksSyncResult>> =
        rounds.sync(carriers)

    /** Deletes this device's list from the account behind [carrier], after the sync that may be running. */
    suspend fun withdraw(carrier: StreamMarksCarrier) = rounds.withdraw(carrier)
}
