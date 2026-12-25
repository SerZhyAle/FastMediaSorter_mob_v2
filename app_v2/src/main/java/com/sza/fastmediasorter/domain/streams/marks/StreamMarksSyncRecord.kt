package com.sza.fastmediasorter.domain.streams.marks

/** What this installation remembers of one account it has joined. */
data class MarksAccountCursor(
    /** The counter of the exchange server after the last page that was read (rule 32); stays 0 on Drive. */
    val revision: Long = 0,
    /** Digest of the state last published there; null when the account holds nothing of this installation. */
    val published: String? = null,
    /** Digest of the devices the published boxes are sealed for (rule 35); null on Drive. */
    val recipients: String? = null,
    /** How many parts of the exchange server hold it (rule 34). */
    val parts: Int = 0,
)

/** The private data of one installation (rules 2 and 16): one state and one record of what was shown. */
data class StreamMarksSyncRecord(
    val installId: String,
    val state: StreamMarksState = StreamMarksState.EMPTY,
    val shown: ShownMarks? = null,
    /** The joined accounts by the key of their carrier; an account that is not here is joined by the next sync. */
    val accounts: Map<String, MarksAccountCursor> = emptyMap(),
    /** Tells a record read before [StreamMarksRecordStore.forget] from one read after it. */
    val epoch: Long = 0,
) {
    // Rule 29: a key of an account can hold its name.
    override fun toString(): String = "StreamMarksSyncRecord(state=$state, shown=$shown, accounts=${accounts.size})"
}

/** Where the record lives. A failing disk throws `IOException` out of every call. */
interface StreamMarksRecordStore {

    /** Never null: a missing or damaged record is one that knows nothing yet. */
    suspend fun read(): StreamMarksSyncRecord

    /** False, with nothing written, when the marks were forgotten after [record] was read. */
    suspend fun commit(record: StreamMarksSyncRecord): Boolean

    /** Rule 18: the library was cleared or replaced as a whole. The next sync joins again and removes nothing. */
    suspend fun forget()
}
