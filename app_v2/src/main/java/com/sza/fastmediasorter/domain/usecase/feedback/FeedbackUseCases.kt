package com.sza.fastmediasorter.domain.usecase.feedback

import android.content.Context
import android.net.Uri
import com.sza.fastmediasorter.core.capability.RemoteSourceAvailabilityGate
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.logging.LogExportHelper
import com.sza.fastmediasorter.core.logging.LoggingHelper
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.feedback.FeedbackFolder
import com.sza.fastmediasorter.domain.model.feedback.FeedbackFolderChoice
import com.sza.fastmediasorter.domain.model.feedback.FeedbackSendResult
import com.sza.fastmediasorter.domain.model.ticket.TicketAttachmentRole
import com.sza.fastmediasorter.domain.model.ticket.TicketDestination
import com.sza.fastmediasorter.domain.model.ticket.TicketOrigin
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.repository.TicketChannelRemote
import com.sza.fastmediasorter.domain.repository.TicketDirectChannelStatus
import com.sza.fastmediasorter.domain.ticket.TicketAttachmentSource
import com.sza.fastmediasorter.domain.ticket.TicketDraft
import com.sza.fastmediasorter.domain.ticket.TicketInboxRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/** S4573: writable network folders, the exchange-reached ones first, plus direct channel and saved choice. */
class ObserveFeedbackFoldersUseCase @Inject constructor(
    private val resources: ResourceRepository,
    private val settings: SettingsRepository,
    private val inbox: TicketInboxRepository,
    private val remoteSources: RemoteSourceAvailabilityGate,
    private val ticketChannel: TicketChannelRemote,
) {
    operator fun invoke(): Flow<FeedbackFolderChoice> {
        val networkSupported = remoteSources.isNetworkGroupSupported()
        val allResources = if (networkSupported) resources.getAllResources() else flowOf(emptyList())
        val selected = settings.getSettings()
            .map { it.feedbackInboxResourceId to it.feedbackDirectChannel }
            .distinctUntilChanged()
        return combine(allResources, selected, inbox.outbox, ticketChannel.status) {
                all, selection, outbox, directStatus ->
            val directAvailable = directStatus is TicketDirectChannelStatus.Ready
            val folders = if (networkSupported) {
                all.filter(::isWritableFolder)
                    .sortedWith(compareBy<MediaResource>({ it.exchangeAccount == null }, { it.name.lowercase() }))
                    .map { FeedbackFolder(it.id, it.name, it.exchangeAccount != null) }
            } else {
                emptyList()
            }
            val directSelected = selection.second && directAvailable
            val chosen = if (directSelected) {
                null
            } else {
                selection.first?.takeIf { id -> folders.any { it.resourceId == id } }
            }
            val lastPacket = when {
                directSelected -> outbox.filter {
                    it.destination == TicketDestination.ExchangeDirect && it.origin == TicketOrigin.FEEDBACK
                }.maxByOrNull { it.createdAtEpochMs }
                chosen != null -> outbox.filter {
                    it.inboxResourceId == chosen && it.origin == TicketOrigin.FEEDBACK
                }.maxByOrNull { it.createdAtEpochMs }
                else -> null
            }
            FeedbackFolderChoice(
                available = networkSupported || directAvailable,
                folders = folders,
                selectedId = chosen,
                directAvailable = directAvailable,
                directSelected = directSelected,
                lastPacket = lastPacket,
                directStatus = directStatus,
            )
        }
    }

    /** Re-queries the exchange directory so an open form reflects newly enabled receivers. */
    suspend fun refreshDirectStatus() {
        ticketChannel.refreshStatus()
    }

    private fun isWritableFolder(resource: MediaResource): Boolean =
        resource.type in NETWORK_TYPES && !resource.isReadOnly && !resource.isHidden

    private companion object {
        val NETWORK_TYPES = setOf(ResourceType.SMB, ResourceType.SFTP, ResourceType.FTP)
    }
}

/** S4573: remember the destination the feedback goes to; null = Send to.. only. */
class SelectFeedbackFolderUseCase @Inject constructor(private val settings: SettingsRepository) {
    suspend operator fun invoke(destination: TicketDestination?) {
        settings.updateSettings { current ->
            when (destination) {
                is TicketDestination.Folder -> current.withPrograms {
                    copy(feedbackInboxResourceId = destination.resourceId, feedbackDirectChannel = false)
                }
                TicketDestination.ExchangeDirect -> current.withPrograms {
                    copy(feedbackInboxResourceId = null, feedbackDirectChannel = true)
                }
                TicketDestination.Drive,
                null -> current.withPrograms {
                    copy(feedbackInboxResourceId = null, feedbackDirectChannel = false)
                }
            }
        }
    }
}

/**
 * S4573: the feedback channel. With a folder or direct exchange destination chosen the feedback is staged
 * as a TICKET packet and its delivery scheduled; the Send to.. handoff that follows is the caller's.
 * The draft's origin marks the packet as this form's own (S4663).
 */
class SendFeedbackUseCase @Inject constructor(
    private val inbox: TicketInboxRepository,
    private val settings: SettingsRepository,
    private val ticketChannel: TicketChannelRemote,
) {
    suspend operator fun invoke(text: String, attachments: List<TicketAttachmentSource>): Result<FeedbackSendResult> {
        val current = settings.getSettings().first()
        val folderId = current.feedbackInboxResourceId
        val destination: TicketDestination? = when {
            current.feedbackDirectChannel ->
                if (ticketChannel.available.first()) TicketDestination.ExchangeDirect else null
            folderId != null -> TicketDestination.Folder(folderId)
            else -> null
        }
        val target = destination ?: return Result.success(FeedbackSendResult(packetId = null, settings = current))
        // The listener files a packet without a project into its own triage project (INBOX-PACKET item FC).
        val draft = TicketDraft(
            text = text,
            project = null,
            attachments = attachments,
            destination = target,
            origin = TicketOrigin.FEEDBACK,
        )
        return inbox.stage(draft).map { packetId -> FeedbackSendResult(packetId, current) }
    }
}

/**
 * S4685: the diagnostic archive as a LOG-role attachment, built by the same packaging the log export
 * ships - its redaction, size bound and environment summary are inherited, not reimplemented (ADR-1).
 * Null means the log set is empty, so the form reports that instead of attaching nothing; a build
 * failure throws and is reported as its own notice, keeping the two cases apart.
 */
class AttachFeedbackLogsUseCase @Inject constructor(
    @param:ApplicationContext private val context: Context,
    @IoDispatcher private val io: CoroutineDispatcher,
) {
    suspend operator fun invoke(): TicketAttachmentSource? = withContext(io) {
        if (LoggingHelper.getExportableLogFiles(context).isEmpty()) return@withContext null
        val uri = LogExportHelper.buildLogsZipUri(context) ?: throw ArchiveBuildFailed()
        val name = uri.lastPathSegment?.substringAfterLast('/').orEmpty().ifEmpty { FALLBACK_NAME }
        TicketAttachmentSource(uri.toString(), name, ARCHIVE_MIME, TicketAttachmentRole.LOG, archiveSize(uri))
    }

    private fun archiveSize(uri: Uri): Long? =
        runCatching { context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } }
            .onFailure { Timber.w(it, "Diagnostic archive size is not readable") }
            .getOrNull()
            ?.takeIf { it > 0 }

    /** The builder failed or produced no archive for a non-empty log set; never carries user data. */
    class ArchiveBuildFailed : IllegalStateException("diagnostic archive build failed")

    private companion object {
        const val ARCHIVE_MIME = "application/zip"
        const val FALLBACK_NAME = "logs.zip"
    }
}
