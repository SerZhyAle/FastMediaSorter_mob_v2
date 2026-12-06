package com.sza.fastmediasorter.data.ticket

import com.sza.fastmediasorter.domain.model.ticket.TicketDirectFailureCodes
import com.sza.fastmediasorter.domain.model.ticket.TicketPacketManifest
import com.sza.fastmediasorter.domain.model.ticket.TicketProject
import com.sza.fastmediasorter.domain.repository.TicketChannelPutOutcome
import com.sza.fastmediasorter.domain.repository.TicketChannelRemote
import com.sza.fastmediasorter.domain.repository.TicketChannelResultOutcome
import timber.log.Timber
import java.io.File
import java.io.IOException

/**
 * S4806: data source for the direct sealed ticket channel on the exchange server, matching the three
 * operations of its Drive and folder siblings so [TicketInboxRepositoryImpl] keeps one mutex and failure path.
 */
class ExchangeTicketInboxDataSource(
    private val remote: TicketChannelRemote,
) {

    /** Verifies staged files locally and uploads the packet through [remote]. */
    suspend fun upload(folder: File, manifest: TicketPacketManifest) {
        verifyLocalPayloads(folder, manifest)
        val manifestBytes = File(folder, TicketPacketManifest.MANIFEST_FILE_NAME).readBytes()
        val failureReason = when (remote.put(folder, manifestBytes)) {
            is TicketChannelPutOutcome.Stored,
            TicketChannelPutOutcome.Duplicate -> null
            TicketChannelPutOutcome.NoReceiver -> TicketDirectFailureCodes.NO_RECEIVER
            TicketChannelPutOutcome.LimitReached -> TicketDirectFailureCodes.LIMIT_REACHED
            TicketChannelPutOutcome.Capacity -> TicketDirectFailureCodes.CAPACITY
            TicketChannelPutOutcome.NotOffered,
            TicketChannelPutOutcome.NotSealed -> TicketDirectFailureCodes.NOT_SUPPORTED
            TicketChannelPutOutcome.Guest -> TicketDirectFailureCodes.GUEST
            is TicketChannelPutOutcome.Unavailable,
            is TicketChannelPutOutcome.Refused -> TicketDirectFailureCodes.UNAVAILABLE
        }
        if (failureReason != null) throw IOException(failureReason)
    }

    /** Reads the server stage and opened verdict for [packetId] as a [TicketInboxVerdict]. */
    suspend fun readVerdict(packetId: String): TicketInboxVerdict {
        Timber.d("S4806: direct readVerdict packetId=%s", packetId)
        return when (val outcome = remote.readResult(packetId)) {
            is TicketChannelResultOutcome.Answered -> TicketInboxVerdict.Done(outcome.result)
            is TicketChannelResultOutcome.Refused -> TicketInboxVerdict.Failed(outcome.refusal)
            TicketChannelResultOutcome.Received -> TicketInboxVerdict.Received
            TicketChannelResultOutcome.Stored,
            TicketChannelResultOutcome.NotFound,
            TicketChannelResultOutcome.Unavailable -> TicketInboxVerdict.Pending
        }
    }

    /** Reads the project list published by the receiving computer, or null when unavailable. */
    suspend fun readProjects(): List<TicketProject>? = remote.readProjects()

    private fun verifyLocalPayloads(folder: File, manifest: TicketPacketManifest) {
        manifest.files.forEach { entry ->
            val file = File(folder, entry.name)
            if (!file.isFile || file.length() != entry.size) {
                throw IOException("staged payload file ${entry.name} is missing or incomplete")
            }
        }
        val manifestFile = File(folder, TicketPacketManifest.MANIFEST_FILE_NAME)
        if (!manifestFile.isFile) throw IOException("staged manifest.json is missing")
    }
}
