package com.sza.fastmediasorter.data.cloud

import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.cloud.helpers.DriveAppDataEntry
import com.sza.fastmediasorter.data.cloud.helpers.DriveAppDataFailure
import com.sza.fastmediasorter.data.cloud.helpers.GoogleDriveAppDataApi
import com.sza.fastmediasorter.domain.streams.marks.MarksAccountCursor
import com.sza.fastmediasorter.domain.streams.marks.MarksFailure
import com.sza.fastmediasorter.domain.streams.marks.MarksInbox
import com.sza.fastmediasorter.domain.streams.marks.MarksPublication
import com.sza.fastmediasorter.domain.streams.marks.MarksSyncException
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksCarrier
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksRead
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksReader
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksState
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksSyncRecord
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksUpkeep
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksWire
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream

/** Rules 1 to 4 and 23 of STREAM-MARKS-SYNC: one file per installation in the hidden folder of a Google account. */
class DriveStreamMarksCarrier(
    private val api: GoogleDriveAppDataApi,
    override val accountKey: String,
) : StreamMarksCarrier {

    private class MarksFile(val entry: DriveAppDataEntry, val content: StreamMarksRead)

    override suspend fun read(record: StreamMarksSyncRecord, isPublished: (String) -> Boolean): MarksInbox {
        val listing = api.listChildrenDetailed(FOLDER).orThrow()
        val files = listing.entries
            .filter { !it.isFolder && it.name.startsWith(NAME_PREFIX) && it.name.endsWith(NAME_SUFFIX) }
            .mapNotNull { fileOf(it, isPublished) }
        return Inbox(files, nameOf(record.installId), listing.serverDateMs)
    }

    override suspend fun withdraw(record: StreamMarksSyncRecord) {
        val own = api.listChildrenDetailed(FOLDER).orThrow().entries.filter { it.name == nameOf(record.installId) }
        val isGone = own.map { api.deleteEntry(it.id) }.all { it is CloudResult.Success }
        if (!isGone) throw MarksSyncException(MarksFailure.OTHER)
    }

    /** Null when the file is gone since the listing; one over the bound is known to be there and is not read. */
    private suspend fun fileOf(entry: DriveAppDataEntry, isPublished: (String) -> Boolean): MarksFile? {
        if (entry.size > StreamMarksWire.MAX_DOCUMENT_BYTES) return MarksFile(entry, StreamMarksRead.Skipped)
        val stream = api.openDownload(entry.id)
        return if (stream.exceptionOrNull() is DriveAppDataFailure.NotFound) {
            null
        } else {
            MarksFile(entry, StreamMarksReader.read(bytesOf(stream.orThrow()), isPublished))
        }
    }

    private suspend fun bytesOf(stream: InputStream): ByteArray =
        withContext(Dispatchers.IO) { runCatching { stream.use { it.readBytes() } } }.orThrow()

    private inner class Inbox(
        private val files: List<MarksFile>,
        private val ownName: String,
        override val now: Long,
    ) : MarksInbox {

        override val states: List<StreamMarksState> =
            files.mapNotNull { (it.content as? StreamMarksRead.Accepted)?.state }
        override val hasNewer: Boolean = files.any { it.content == StreamMarksRead.Newer }
        override val awaitsOthers: Boolean = false

        override suspend fun publish(state: StreamMarksState, writer: StreamMarksWriter): MarksPublication {
            val (own, foreign) = files.partition { it.entry.name == ownName }
            val isThere = (own.singleOrNull()?.content as? StreamMarksRead.Accepted)?.state == state
            if (!isThere) {
                val bytes = writer.write(state)
                api.uploadStream(ownName, FOLDER, MIME_JSON, bytes.size.toLong(), bytes.inputStream()).orThrow()
                // Only after the write landed, and a copy that stays behind is merged and deleted by the next sync.
                own.forEach { api.deleteEntry(it.entry.id) }
            }
            foreign.filter { it.entry.modifiedTimeMs > 0 }
                .filter { StreamMarksUpkeep.isDead(now - it.entry.modifiedTimeMs, it.content, state) }
                .forEach { api.deleteEntry(it.entry.id) }
            return MarksPublication(MarksAccountCursor())
        }
    }

    private fun <T> Result<T>.orThrow(): T = getOrElse { error ->
        error.rethrowIfCancellation()
        throw MarksSyncException(failureOf(error), error)
    }

    private fun failureOf(error: Throwable): MarksFailure = when (error) {
        is DriveAppDataFailure.AuthRequired -> MarksFailure.SIGN_IN_REQUIRED
        is DriveAppDataFailure.ConsentRequired -> MarksFailure.CONSENT_REQUIRED
        is DriveAppDataFailure.StorageFull -> MarksFailure.STORAGE_FULL
        is DriveAppDataFailure.Network -> MarksFailure.OFFLINE
        is DriveAppDataFailure -> if (error.isTransient) MarksFailure.BUSY else MarksFailure.OTHER
        is IOException -> MarksFailure.OFFLINE
        else -> MarksFailure.OTHER
    }

    companion object {
        private const val FOLDER = GoogleDriveAppDataApi.APP_DATA_FOLDER_ALIAS
        private const val NAME_PREFIX = "sza-stream-marks-"
        private const val NAME_SUFFIX = ".json"
        private const val MIME_JSON = "application/json"

        private fun nameOf(installId: String) = NAME_PREFIX + installId + NAME_SUFFIX
    }
}
