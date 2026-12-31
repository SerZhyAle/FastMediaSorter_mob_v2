package com.sza.fastmediasorter.domain.streams.marks

import java.io.IOException

/** Why a sync with one account did not do all of its work. */
enum class MarksFailure {
    SIGN_IN_REQUIRED,
    CONSENT_REQUIRED,
    OFFLINE,
    BUSY,
    STORAGE_FULL,

    /** The account does not let this device take part (rule 36). */
    NOT_PERMITTED,

    /** The exchange server cannot carry the lists (rule 30). */
    NOT_SUPPORTED,

    /** The marks that are on do not fit one document (rule 10). */
    TOO_LONG,
    OTHER,
}

/** Says why and nothing else: no address, title or account may reach a report (rule 29). */
class MarksSyncException(val failure: MarksFailure, cause: Throwable? = null) : IOException(failure.name, cause)

/** One account on one carrier. It carries documents and never merges them. */
interface StreamMarksCarrier {

    /** Names the account in [StreamMarksSyncRecord.accounts]. */
    val accountKey: String

    /** Step 1 of rule 20; throws [MarksSyncException] and then nothing has changed anywhere. */
    suspend fun read(record: StreamMarksSyncRecord, isPublished: (String) -> Boolean): MarksInbox

    /** Deletes what this installation published there, only on the person's word (rule 25). */
    suspend fun withdraw(record: StreamMarksSyncRecord)
}

/** What one sync read, and the way back to the same account. */
interface MarksInbox {

    /** The documents that could be read, the own one among them. */
    val states: List<StreamMarksState>

    /** A newer program wrote one of the documents (rule 22). */
    val hasNewer: Boolean

    /** The clock of the carrier in milliseconds; null when it told none (rule 17). */
    val now: Long?

    /** Documents are there, but none is sealed for this device yet: another device has to be connected (rule 35). */
    val awaitsOthers: Boolean

    /** Step 4 of rule 20: writes only what would differ from what is there. */
    suspend fun publish(state: StreamMarksState, writer: StreamMarksWriter): MarksPublication
}

/** A [refusal] leaves the earlier document in place, and the device goes on reading (rule 36). */
data class MarksPublication(val cursor: MarksAccountCursor, val refusal: MarksFailure? = null)
