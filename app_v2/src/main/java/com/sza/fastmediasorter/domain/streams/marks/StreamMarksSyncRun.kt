package com.sza.fastmediasorter.domain.streams.marks

import java.time.Instant
import java.time.temporal.ChronoUnit

/** What the syncs with one account did on this device (rules 26, 27 and 36). */
data class MarksSyncResult(
    val pinsAdded: Int = 0,
    val pinsRemoved: Int = 0,
    val favoritesAdded: Int = 0,
    val favoritesRemoved: Int = 0,
    val channelsAdded: Int = 0,
    /** Marked channels that never leave this device. */
    val staying: Int = 0,
    val hasNewer: Boolean = false,
    val isJoin: Boolean = false,
    val awaitsOthers: Boolean = false,
    /** Set when the account did not take the own document; the marks of the others came in all the same. */
    val refusal: MarksFailure? = null,
    /** The device knows more now than before, so an account it synced with earlier has something to hear. */
    val stateChanged: Boolean = false,
) {
    /** One answer for two syncs with one account, a round apart. */
    operator fun plus(later: MarksSyncResult): MarksSyncResult = later.copy(
        pinsAdded = pinsAdded + later.pinsAdded,
        pinsRemoved = pinsRemoved + later.pinsRemoved,
        favoritesAdded = favoritesAdded + later.favoritesAdded,
        favoritesRemoved = favoritesRemoved + later.favoritesRemoved,
        channelsAdded = channelsAdded + later.channelsAdded,
        isJoin = isJoin || later.isJoin,
    )
}

/** One sync of this device with one account: the six steps of rule 20 in their order. */
class StreamMarksSyncRun(
    private val records: StreamMarksRecordStore,
    private val library: StreamMarksLibrary,
    private val producer: String,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /** Throws [MarksSyncException], or `IOException` when the private record cannot be written. */
    suspend fun sync(carrier: StreamMarksCarrier): MarksSyncResult {
        repeat(ATTEMPTS) { attempt(carrier)?.let { return it } }
        throw MarksSyncException(MarksFailure.BUSY)
    }

    /** Deletes the own document from the account and leaves it: a later sync joins it again and removes nothing. */
    suspend fun withdraw(carrier: StreamMarksCarrier) {
        carrier.withdraw(records.read())
        // Read again: the library may have been cleared while the account answered (rule 18).
        val record = records.read()
        records.commit(record.copy(accounts = record.accounts - carrier.accountKey))
    }

    /** Null when the person touched the marks or cleared the library meanwhile: then the sync looks again. */
    private suspend fun attempt(carrier: StreamMarksCarrier): MarksSyncResult? {
        val marks = library.read()
        val record = recordFor(marks)
        val isJoin = carrier.accountKey !in record.accounts
        val inbox = carrier.read(record, marks.isPublished)
        val now = inbox.now ?: clock()
        val known = StreamMarksObservation(
            state = StreamMarksMerge.merge(inbox.states + record.state),
            shown = record.shown,
            screen = marks.screen,
            notShowable = record.shown?.let(marks::heldOf).orEmpty(),
            joining = if (isJoin) StreamMarksMerge.merge(inbox.states) else null,
            now = now,
            installId = record.installId,
        )
        val writer = StreamMarksWriter(record.installId, producer, timeText(now))
        val state = StreamMarksUpkeep.fit(StreamMarksChanges.apply(known), writer)
            ?: throw MarksSyncException(MarksFailure.TOO_LONG)
        val publication = inbox.publish(state, writer)
        val applied = library.apply(state, marks)
        val isKept = applied != null && records.commit(
            record.copy(
                state = state,
                shown = applied.shown,
                accounts = record.accounts + (carrier.accountKey to publication.cursor),
            )
        )
        return applied?.takeIf { isKept }?.let {
            MarksSyncResult(
                pinsAdded = it.pinsAdded,
                pinsRemoved = it.pinsRemoved,
                favoritesAdded = it.favoritesAdded,
                favoritesRemoved = it.favoritesRemoved,
                channelsAdded = it.channelsAdded,
                staying = marks.staying,
                hasNewer = inbox.hasNewer,
                isJoin = isJoin,
                awaitsOthers = inbox.awaitsOthers,
                refusal = publication.refusal,
                stateChanged = state != record.state,
            )
        }
    }

    // Rule 18: several marks and every channel do not go at once by the person's taps, so such a library got lost. One
    // single channel can: somebody who had only that one deleted it.
    private suspend fun recordFor(marks: DeviceMarks): StreamMarksSyncRecord {
        val record = records.read()
        val shown = record.shown?.let { (it.pins + it.favorites).distinct().size } ?: 0
        val isLost = marks.isEmpty && shown > 1
        if (isLost) records.forget()
        return if (isLost) records.read() else record
    }

    private fun timeText(millis: Long): String =
        Instant.ofEpochMilli(millis).truncatedTo(ChronoUnit.SECONDS).toString()

    private companion object {
        const val ATTEMPTS = 3
    }
}
