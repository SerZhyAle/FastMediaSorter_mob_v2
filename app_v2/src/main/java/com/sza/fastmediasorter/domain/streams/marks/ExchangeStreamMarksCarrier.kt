package com.sza.fastmediasorter.domain.streams.marks

import com.google.gson.JsonObject
import java.io.IOException

/** What one device put under one part (STREAM-MARKS-SYNC rule 31); the server never opens [sealed]. */
class MarksRecord(val deviceId: String, val part: Int, val revision: Long, val sealed: JsonObject?)

/** The members of one `marks_changes`; [now] is the server's clock in milliseconds. */
class MarksChanges(val marksRevision: Long, val now: Long?, val records: List<MarksRecord>, val more: Boolean)

/**
 * The members of the frames of the marks store (STREAM-MARKS-SYNC rule 32), apart from the envelope type that
 * carries them: the phone and the watch each have their own envelope class.
 */
object ExchangeMarksWire {

    const val TYPE_MARKS_LIST = "marks_list"
    const val TYPE_MARKS_CHANGES = "marks_changes"
    const val TYPE_MARKS_PUT = "marks_put"
    const val TYPE_MARKS_STORED = "marks_stored"
    const val TYPE_MARKS_CHANGED = "marks_changed"

    private const val KEY_SINCE = "since"
    private const val KEY_PART = "part"
    private const val KEY_SEALED = "sealed"
    private const val KEY_DELETED = "deleted"
    private const val KEY_REVISION = "revision"
    private const val KEY_DEVICE_ID = "deviceId"
    private const val KEY_MARKS_REVISION = "marksRevision"
    private const val KEY_NOW = "now"
    private const val KEY_RECORDS = "records"
    private const val KEY_MORE = "more"

    fun addListMembers(members: JsonObject, since: Long) {
        members.addProperty(KEY_SINCE, since.coerceAtLeast(0L))
    }

    /** Stores [sealed] under [part], or deletes what this device has there when it is null. */
    fun addPutMembers(members: JsonObject, part: Int, sealed: JsonObject?) {
        members.addProperty(KEY_PART, part)
        if (sealed == null) members.addProperty(KEY_DELETED, true) else members.add(KEY_SEALED, sealed)
    }

    /** Null when the answer misses what the listing cannot go on without. */
    fun changesOf(members: JsonObject): MarksChanges? {
        val revision = members.longAt(KEY_MARKS_REVISION)
        val records = members.arrayAt(KEY_RECORDS)
        return if (revision == null || records == null) {
            null
        } else {
            MarksChanges(
                marksRevision = revision,
                now = members.longAt(KEY_NOW),
                records = records.filter { it.isJsonObject }.mapNotNull { recordOf(it.asJsonObject) },
                more = members.booleanAt(KEY_MORE) == true,
            )
        }
    }

    /** The revision a `marks_stored` reports. */
    fun storedOf(members: JsonObject): Long? = members.longAt(KEY_REVISION)

    /** The revision a `marks_changed` reports. */
    fun changedOf(members: JsonObject): Long? = members.longAt(KEY_MARKS_REVISION)

    private fun recordOf(json: JsonObject): MarksRecord? {
        val deviceId = json.stringAt(KEY_DEVICE_ID)
        val part = json.longAt(KEY_PART)?.takeIf { it in 0L until StreamMarksUpkeep.MAX_PARTS }
        val revision = json.longAt(KEY_REVISION)
        return if (deviceId == null || part == null || revision == null) {
            null
        } else {
            MarksRecord(deviceId, part.toInt(), revision, json.objectAt(KEY_SEALED))
        }
    }
}

/** One authenticated stream of one entry, as the marks need it (rules 32 to 36). */
interface ExchangeMarksSession {

    /** This device on the account. */
    val deviceId: String

    /** Changes with the devices a box is sealed for (rule 35). */
    val recipients: String

    /** Every record above [since], all pages joined. */
    suspend fun list(since: Long): MarksChanges

    /** The revision the record took. A refusal is an error [ExchangeMarksSessions.refusalReason] names. */
    suspend fun put(part: Int, document: ByteArray): Long

    suspend fun delete(part: Int): Long

    /** The document in a record; null when its box is not for this device or not from who the record says. */
    fun open(record: MarksRecord): ByteArray?
}

/** The session port of one account entry: how to open its stream and how to read what its errors mean. */
interface ExchangeMarksSessions {

    /** Opens one stream; throws [MarksSyncException] when that account carries no marks. */
    suspend fun <T : Any> use(block: suspend (ExchangeMarksSession) -> T): T

    /** The server's `refused` reason behind [error]; null when it is not a refusal. */
    fun refusalReason(error: Throwable): String?

    fun isNotEnrolled(error: Throwable): Boolean
}

/** Section 8 of STREAM-MARKS-SYNC: the sealed records of one account on an exchange server. */
class ExchangeStreamMarksCarrier(
    private val sessions: ExchangeMarksSessions,
    override val accountKey: String,
) : StreamMarksCarrier {

    override suspend fun read(record: StreamMarksSyncRecord, isPublished: (String) -> Boolean): MarksInbox {
        val cursor = record.accounts[accountKey]
        return mapped {
            sessions.use { session ->
                val since = cursor?.revision ?: 0L
                val news = session.list(since)
                // Rule 32: the server came back from an older copy, so what it was told may be gone.
                val isRestored = since > news.marksRevision
                val changes = if (isRestored) session.list(0L) else news
                val documents = changes.records.associateWith { stored ->
                    session.open(stored)?.let { StreamMarksReader.read(it, isPublished) }
                }
                val foreign = documents.filterKeys { it.deviceId != session.deviceId }
                Inbox(
                    cursor = cursor.takeUnless { isRestored },
                    changes = changes,
                    documents = documents.values.filterNotNull(),
                    partsThere = changes.records.filter { it.deviceId == session.deviceId }
                        .maxOfOrNull { it.part + 1 } ?: 0,
                    recipients = session.recipients,
                    awaitsOthers = cursor == null && foreign.isNotEmpty() && foreign.values.all { it == null },
                )
            }
        }
    }

    override suspend fun withdraw(record: StreamMarksSyncRecord) = mapped {
        val parts = record.accounts[accountKey]?.parts ?: 0
        // Deleting an absent part succeeds, so part 0 is asked for even when the record knows of none.
        sessions.use { session -> repeat(maxOf(parts, 1)) { session.delete(it) } }
    }

    private inner class Inbox(
        private val cursor: MarksAccountCursor?,
        private val changes: MarksChanges,
        documents: List<StreamMarksRead>,
        private val partsThere: Int,
        private val recipients: String,
        override val awaitsOthers: Boolean,
    ) : MarksInbox {

        override val states: List<StreamMarksState> =
            documents.mapNotNull { (it as? StreamMarksRead.Accepted)?.state }
        override val hasNewer: Boolean = documents.any { it == StreamMarksRead.Newer }
        override val now: Long? = changes.now

        override suspend fun publish(state: StreamMarksState, writer: StreamMarksWriter): MarksPublication {
            val content = StreamMarkAddress.idOf(StreamMarksStateJson.write(state).toString())
            val known = cursor ?: MarksAccountCursor()
            return if (known.published == content && known.recipients == recipients) {
                MarksPublication(known.copy(revision = changes.marksRevision))
            } else {
                val parts = StreamMarksUpkeep.parts(state, writer) ?: throw MarksSyncException(MarksFailure.TOO_LONG)
                put(parts.map(writer::write), known, content)
            }
        }

        private suspend fun put(
            documents: List<ByteArray>,
            known: MarksAccountCursor,
            content: String,
        ): MarksPublication = try {
            val revision = mapped {
                sessions.use { session ->
                    val taken = documents.mapIndexed { part, document -> session.put(part, document) } +
                        (documents.size until maxOf(known.parts, partsThere)).map { session.delete(it) }
                    // The own records need no reading back as long as no other device wrote in between.
                    taken.fold(changes.marksRevision) { last, next -> if (next == last + 1) next else last }
                }
            }
            MarksPublication(MarksAccountCursor(revision, content, recipients, documents.size))
        } catch (refused: MarksSyncException) {
            // Rule 36: the earlier record stays, and the device goes on reading.
            if (refused.cause?.let(sessions::refusalReason) == null) throw refused
            MarksPublication(known.copy(revision = changes.marksRevision), refused.failure)
        }
    }

    private suspend fun <T> mapped(call: suspend () -> T): T = runCatching { call() }
        .onFailure { it.rethrowIfCancellation() }
        .getOrElse { error -> throw error as? MarksSyncException ?: MarksSyncException(failureOf(error), error) }

    private fun failureOf(error: Throwable): MarksFailure {
        val reason = sessions.refusalReason(error)
        return when {
            reason != null -> when (reason) {
                REASON_NOT_PERMITTED -> MarksFailure.NOT_PERMITTED
                REASON_LIMIT_REACHED, REASON_CAPACITY -> MarksFailure.STORAGE_FULL
                else -> MarksFailure.OTHER
            }
            sessions.isNotEnrolled(error) -> MarksFailure.SIGN_IN_REQUIRED
            error is IOException -> MarksFailure.OFFLINE
            else -> MarksFailure.OTHER
        }
    }

    private companion object {
        const val REASON_NOT_PERMITTED = "not-permitted"
        const val REASON_LIMIT_REACHED = "limit-reached"
        const val REASON_CAPACITY = "capacity"
    }
}
