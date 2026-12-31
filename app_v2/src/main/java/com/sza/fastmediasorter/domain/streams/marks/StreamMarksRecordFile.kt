package com.sza.fastmediasorter.domain.streams.marks

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * The record of one installation in one file. The file must be out of reach of a system backup: a restored copy would
 * make two installations of one (rule 2).
 */
class StreamMarksRecordFile(
    location: () -> File,
    private val io: CoroutineDispatcher,
) : StreamMarksRecordStore {

    // The directory is looked up on disk, so the lookup waits for the first call on the io dispatcher.
    private val file by lazy(location)
    private val mutex = Mutex()
    private var epoch = 0L

    override suspend fun read(): StreamMarksSyncRecord = locked { load() }

    override suspend fun commit(record: StreamMarksSyncRecord): Boolean = locked {
        val isCurrent = record.epoch == epoch
        if (isCurrent) save(record)
        isCurrent
    }

    override suspend fun forget(): Unit = locked {
        epoch++
        if (file.exists()) save(StreamMarksSyncRecord(installId = load().installId))
    }

    private suspend fun <T> locked(block: () -> T): T = mutex.withLock { withContext(io) { block() } }

    // A new id is written at once: a sync that fails later must not publish under another id next time.
    private fun load(): StreamMarksSyncRecord {
        val record = stored() ?: StreamMarksSyncRecord(installId = UUID.randomUUID().toString()).also(::save)
        return record.copy(epoch = epoch)
    }

    private fun stored(): StreamMarksSyncRecord? {
        val text = if (file.exists()) file.readText() else return null
        return runCatching { recordOf(JsonParser.parseString(text).asJsonObject) }.getOrNull()
    }

    private fun recordOf(json: JsonObject): StreamMarksSyncRecord? =
        json.stringAt(KEY_INSTALL_ID)?.takeIf(StreamMarksWire.INSTALL_ID::matches)?.let { installId ->
            StreamMarksSyncRecord(
                installId = installId,
                state = json.objectAt(KEY_STATE)?.let(StreamMarksStateJson::read) ?: StreamMarksState.EMPTY,
                shown = json.objectAt(KEY_SHOWN)?.let { ShownMarks(it.textsAt(KEY_PINS), it.textsAt(KEY_FAVORITES)) },
                accounts = json.objectAt(KEY_ACCOUNTS)?.let(::accountsOf).orEmpty(),
            )
        }

    private fun accountsOf(json: JsonObject): Map<String, MarksAccountCursor> =
        json.keySet().associateWith { key ->
            val cursor = json.objectAt(key) ?: JsonObject()
            MarksAccountCursor(
                revision = cursor.longAt(KEY_REVISION) ?: 0L,
                published = cursor.stringAt(KEY_PUBLISHED),
                recipients = cursor.stringAt(KEY_RECIPIENTS),
                parts = cursor.longAt(KEY_PARTS)?.toInt() ?: 0,
            )
        }

    private fun save(record: StreamMarksSyncRecord) {
        val json = JsonObject()
        json.addProperty(KEY_INSTALL_ID, record.installId)
        json.add(KEY_STATE, StreamMarksStateJson.write(record.state))
        record.shown?.let { shown ->
            val marks = JsonObject()
            marks.add(KEY_PINS, textsOf(shown.pins))
            marks.add(KEY_FAVORITES, textsOf(shown.favorites))
            json.add(KEY_SHOWN, marks)
        }
        val accounts = JsonObject()
        record.accounts.forEach { (key, cursor) -> accounts.add(key, jsonOf(cursor)) }
        json.add(KEY_ACCOUNTS, accounts)
        replace(json.toString())
    }

    private fun jsonOf(cursor: MarksAccountCursor): JsonObject = JsonObject().apply {
        addProperty(KEY_REVISION, cursor.revision)
        cursor.published?.let { addProperty(KEY_PUBLISHED, it) }
        cursor.recipients?.let { addProperty(KEY_RECIPIENTS, it) }
        addProperty(KEY_PARTS, cursor.parts)
    }

    // A process that dies while it writes leaves the previous record whole.
    private fun replace(text: String) {
        val draft = File(file.path + DRAFT_SUFFIX)
        draft.writeText(text)
        val moved = draft.renameTo(file) || (file.delete() && draft.renameTo(file))
        if (!moved) throw IOException("the record of the marks was not replaced")
    }

    private fun textsOf(texts: List<String>): JsonArray = JsonArray().also { array -> texts.forEach { array.add(it) } }

    private fun JsonObject.textsAt(key: String): List<String> =
        arrayAt(key).orEmpty().filter { it.isText() }.map { it.asString }

    private fun JsonArray?.orEmpty(): JsonArray = this ?: JsonArray()

    private companion object {
        const val DRAFT_SUFFIX = ".new"
        const val KEY_INSTALL_ID = "installId"
        const val KEY_STATE = "state"
        const val KEY_SHOWN = "shown"
        const val KEY_PINS = "pins"
        const val KEY_FAVORITES = "favorites"
        const val KEY_ACCOUNTS = "accounts"
        const val KEY_REVISION = "revision"
        const val KEY_PUBLISHED = "published"
        const val KEY_RECIPIENTS = "recipients"
        const val KEY_PARTS = "parts"
    }
}
