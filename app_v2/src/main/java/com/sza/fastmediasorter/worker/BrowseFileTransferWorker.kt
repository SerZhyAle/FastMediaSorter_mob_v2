package com.sza.fastmediasorter.worker

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.notification.NotificationIcons
import com.sza.fastmediasorter.core.notification.NotificationIds
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.network.exceptions.PinRefusedFinder
import com.sza.fastmediasorter.data.transfer.CloudFileHandle
import com.sza.fastmediasorter.data.transfer.DirectoryOperationRefusal
import com.sza.fastmediasorter.data.transfer.UnifiedFileOperationHandler
import com.sza.fastmediasorter.domain.model.FileOperationType
import com.sza.fastmediasorter.domain.model.UndoOperation
import com.sza.fastmediasorter.domain.transfer.DateNotPreservedReason
import com.sza.fastmediasorter.domain.transfer.TransferDateCaveatCollector
import com.sza.fastmediasorter.domain.transfer.TransferProgressReporter
import com.sza.fastmediasorter.domain.transfer.WatchFilePath
import com.sza.fastmediasorter.domain.usecase.FileOperation
import com.sza.fastmediasorter.domain.usecase.FileOperationProgress
import com.sza.fastmediasorter.domain.usecase.FileOperationResult
import com.sza.fastmediasorter.domain.usecase.FileOperationUseCase
import com.sza.fastmediasorter.domain.usecase.RefreshResourceFileCountsUseCase
import com.sza.fastmediasorter.domain.usecase.hostKeyMismatch
import com.sza.fastmediasorter.domain.usecase.isPinRefused
import com.sza.fastmediasorter.ui.browse.BrowseActivity
import com.sza.fastmediasorter.ui.browse.helpers.refusalMessage
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferCoordinator
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferProgressCodec
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferProgressSnapshot
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferRequest
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferRequestStore
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferSource
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferTerminalEvent
import com.sza.fastmediasorter.ui.browse.transfer.TransferDoneMessage
import com.sza.fastmediasorter.ui.browse.transfer.TransferFailureToast
import com.sza.fastmediasorter.ui.browse.transfer.TransferSkipSummary
import com.sza.fastmediasorter.ui.browse.transfer.toPayload
import com.sza.fastmediasorter.ui.browse.transfer.transferBytePercentOrNull
import com.sza.fastmediasorter.ui.main.MainActivity
import com.sza.fastmediasorter.util.directoryLandingPath
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

@HiltWorker
class BrowseFileTransferWorker @AssistedInject constructor(
    @Assisted private val context: Context,
    @Assisted workerParams: WorkerParameters,
    private val fileOperationUseCase: FileOperationUseCase,
    private val directoryOperationHandler: UnifiedFileOperationHandler,
    private val requestStore: BrowseFileTransferRequestStore,
    private val coordinator: BrowseFileTransferCoordinator,
    private val transferProgressReporter: TransferProgressReporter,
    private val refreshResourceFileCountsUseCase: RefreshResourceFileCountsUseCase,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : CoroutineWorker(context, workerParams) {

    /** S1325: folder-walk outcome of the request being run, read when its result notification is built. */
    private var directoryOutcome = DirectoryOutcome()

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val request = requestStore.readActiveRequest()
        ensureChannel()
        return buildForegroundInfo(
            request = request,
            contentText = context.getString(R.string.browse_transfer_notif_text_preparing),
            progressPercent = null,
        )
    }

    // S3155: RestrictedApi fires on the `stepResult is Result.Failure` test below. WorkManager marks
    // the Failure subclass @RestrictTo(LIBRARY_GROUP) but exposes no public predicate for "is this
    // result a failure", so the type test is the only way to ask - Result.failure() constructs one
    // and nothing reads one back. Reported rather than fixed because the fix belongs upstream.
    @SuppressLint("RestrictedApi")
    override suspend fun doWork(): Result {
        ensureChannel()
        var overallResult = Result.success()

        while (true) {
            val request = requestStore.pollNextRequest() ?: break
            val stepResult = try {
                runTransfer(request)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                withContext(NonCancellable) {
                    val event = BrowseFileTransferTerminalEvent.Cancelled(
                        workId = id.toString(),
                        operationType = request.operationType,
                    )
                    persistAndPublish(event)
                }
                throw cancelled
            } catch (@Suppress("TooGenericExceptionCaught") t: Throwable) {
                // S1021: backstop - a Throwable that escapes runTransfer/executeInternal despite
                // their own catches would otherwise vanish into WorkManager's internal (non-Timber)
                // failure logging, invisible to the app's own log file.
                Timber.e(t, "BrowseFileTransferWorker.doWork caught unexpected Throwable")
                Result.failure()
            } finally {
                transferProgressReporter.clear(id.toString())
                requestStore.clearActiveRequest()
                withContext(NonCancellable) { purgeStagedSources(request) }
            }

            if (stepResult is Result.Failure) {
                overallResult = stepResult
            }
        }

        return overallResult
    }

    /**
     * S1370: delete sources the requester staged for this operation alone. Runs on every terminal
     * outcome - a purge limited to success would let a failed or cancelled share grow the cache
     * without an owner, because the requester has already finished by then.
     */
    private suspend fun purgeStagedSources(request: BrowseFileTransferRequest) {
        if (!request.sourcesOwnedByOperation) return
        val stagingPath = request.stagingDirectoryPath
        if (stagingPath.isNullOrBlank()) {
            Timber.w("BrowseFileTransferWorker: staged purge refused - no staging dir in request")
            return
        }
        withContext(ioDispatcher) {
            val stagingDir = File(stagingPath)
            val stagingPrefix = runCatching { stagingDir.canonicalPath }.getOrElse { stagingDir.absolutePath }
            // Containment guard: a request that names live user files as sources must never be purged,
            // whatever the flag says - that would turn a copy into a destructive operation.
            val contained = request.sources.all { source ->
                val file = File(source.path)
                val resolved = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
                resolved.startsWith(stagingPrefix + File.separator)
            }
            if (!contained) {
                Timber.w(
                    "BrowseFileTransferWorker: staged purge refused - sources outside staging dir %s",
                    stagingPrefix,
                )
                return@withContext
            }
            var deleted = 0
            request.sources.forEach { source ->
                if (File(source.path).delete()) deleted++
            }
            stagingDir.delete()
            Timber.i("BrowseFileTransferWorker: purged %d staged source(s) from %s", deleted, stagingPrefix)
        }
    }

    private suspend fun runTransfer(request: BrowseFileTransferRequest): Result {
        // One run drains several queued requests; a stale outcome would credit this request with
        // the previous one's folders in its result notification.
        directoryOutcome = DirectoryOutcome()
        var latestTotalOperationBytes = 0L
        var terminalResult: FileOperationResult? = null
        var lastPublishedFile: String? = null

        if (request.sources.any { !it.isDirectory }) {
            fileOperationUseCase.executeWithProgress(request.toFileOperation()).collect { progress ->
                currentCoroutineContext().ensureActive()
                when (progress) {
                    is FileOperationProgress.Starting -> {
                        latestTotalOperationBytes = progress.totalOperationBytes
                    }
                    is FileOperationProgress.Processing -> {
                        // S1226: the copy layer reports every buffer chunk (~128 KB), which on a
                        // 44 GB SFTP transfer measured ~50 events/s. Each one used to rebuild and
                        // re-post the foreground notification AND write WorkManager's progress row
                        // to Room - two binder/DB round-trips per chunk, competing with the copy
                        // itself for the same thread pool. Publishing is now rate-limited; a file
                        // change still publishes immediately so the notification never names the
                        // wrong file.
                        val fileChanged = progress.currentFile != lastPublishedFile
                        val publishReport = transferProgressReporter.report(
                            operationId = id.toString(),
                            bytesTransferred = progress.completedOperationBytes,
                            totalBytes = latestTotalOperationBytes,
                            consumerKey = WORKER_CONSUMER,
                            minimumPublishIntervalMs = PROGRESS_MIN_INTERVAL_MS,
                            forcePublish = fileChanged,
                        )
                        if (!publishReport.shouldPublish) return@collect
                        lastPublishedFile = progress.currentFile

                        val snapshot = BrowseFileTransferProgressSnapshot(
                            operationType = request.operationType,
                            totalFiles = progress.totalFiles,
                            currentIndex = progress.currentIndex,
                            currentFile = progress.currentFile,
                            bytesTransferred = progress.bytesTransferred,
                            totalBytes = progress.totalBytes,
                            speedBytesPerSecond = progress.speedBytesPerSecond,
                            completedOperationBytes = progress.completedOperationBytes,
                            totalOperationBytes = latestTotalOperationBytes,
                        )
                        runCatching {
                            setDataSyncForegroundIfAllowed(
                                buildForegroundInfo(
                                    request,
                                    buildProgressText(snapshot),
                                    snapshot.percentOrNull(),
                                ),
                            )
                        }.onFailure {
                            it.rethrowIfCancellation()
                            Timber.w(it, "BrowseFileTransferWorker: setForeground failed")
                        }
                        runCatching {
                            setProgressAsync(BrowseFileTransferProgressCodec.encodeProgress(id.toString(), snapshot))
                        }
                    }
                    is FileOperationProgress.Completed -> {
                        terminalResult = progress.result
                    }
                }
            }
        } else {
            terminalResult = FileOperationResult.Success(
                processedCount = 0,
                operation = request.toFileOperation(),
            )
        }

        return completeTransfer(
            request = request,
            fileResult = terminalResult ?: FileOperationResult.Failure("Unknown result"),
        )
    }

    private suspend fun completeTransfer(
        request: BrowseFileTransferRequest,
        fileResult: FileOperationResult,
    ): Result {
        val event = buildTerminalEvent(request, fileResult)
        persistAndPublish(event)
        refreshResourceCounts(request, event)
        postResultNotification(request, event)
        TransferFailureToast.showIfNotificationsBlocked(context, request, event, ioDispatcher)
        return when (event) {
            is BrowseFileTransferTerminalEvent.Success,
            is BrowseFileTransferTerminalEvent.PartialSuccess,
            is BrowseFileTransferTerminalEvent.AuthenticationRequired,
            is BrowseFileTransferTerminalEvent.PermissionRequired -> {
                Result.success(BrowseFileTransferProgressCodec.encodeTerminalFallback(event))
            }
            is BrowseFileTransferTerminalEvent.Failure -> {
                Result.failure(BrowseFileTransferProgressCodec.encodeTerminalFallback(event))
            }
            is BrowseFileTransferTerminalEvent.Cancelled -> {
                Result.failure(BrowseFileTransferProgressCodec.encodeTerminalFallback(event))
            }
        }
    }

    private suspend fun refreshResourceCounts(
        request: BrowseFileTransferRequest,
        event: BrowseFileTransferTerminalEvent,
    ) {
        val processedCount = when (event) {
            is BrowseFileTransferTerminalEvent.Success -> event.processedCount
            is BrowseFileTransferTerminalEvent.PartialSuccess -> event.processedCount
            else -> return
        }
        if (processedCount > 0) {
            refreshResourceFileCountsUseCase(
                listOfNotNull(request.sourceResourceId, request.destinationResourceId),
            )
        }
    }

    private suspend fun buildTerminalEvent(
        request: BrowseFileTransferRequest,
        fileResult: FileOperationResult,
    ): BrowseFileTransferTerminalEvent {
        return when (fileResult) {
            is FileOperationResult.Success -> buildSuccessTerminalEvent(
                id.toString(),
                request,
                fileResult,
                runDirectoryOperations(request)
            )
            is FileOperationResult.PartialSuccess -> {
                val filePinRefused = fileResult.isPinRefused()
                val dirOutcome = if (filePinRefused) {
                    DirectoryOutcome(pinRefused = true)
                } else {
                    runDirectoryOperations(request)
                }
                buildPartialTerminalEvent(id.toString(), request, fileResult, dirOutcome, filePinRefused)
            }
            is FileOperationResult.Failure -> buildFailureTerminalEvent(id.toString(), request, fileResult)
            is FileOperationResult.AuthenticationRequired -> BrowseFileTransferTerminalEvent.AuthenticationRequired(
                workId = id.toString(),
                operationType = request.operationType,
                provider = fileResult.provider,
                message = fileResult.message,
            )
            is FileOperationResult.PermissionRequired -> BrowseFileTransferTerminalEvent.PermissionRequired(
                workId = id.toString(),
                operationType = request.operationType,
                pendingIntent = fileResult.pendingIntent,
                grantOnly = fileResult.grantOnly,
                pendingCopies = fileResult.copies,
            )
        }
    }

    /**
     * S1325: folders report progress and honour cancellation per entry, like files.
     *
     * Granularity limit: the per-entry check rides the progress callback, so a protocol whose
     * recursive implementation reports per file stops at the current entry, while one that reports
     * nothing keeps the coarser per-folder granularity of the loop below.
     */
    private suspend fun runDirectoryOperations(request: BrowseFileTransferRequest): DirectoryOutcome {
        val directorySources = request.sources.filter { it.isDirectory }
        if (directorySources.isEmpty()) return DirectoryOutcome().also { directoryOutcome = it }

        var succeeded = 0
        var entriesProcessed = 0
        val errors = mutableListOf<String>()
        val succeededSources = mutableListOf<String>()
        var pinRefused = false
        val dateCaveats = TransferDateCaveatCollector()
        val job = currentCoroutineContext()[Job]
        withContext(dateCaveats) {
            for (source in directorySources) {
                currentCoroutineContext().ensureActive()
                val onEntry: (Int, Int, String) -> Unit = { processed, total, entryName ->
                    // The walk is not a suspending caller, so cancellation is surfaced by throwing from
                    // here; the worker's own catch turns it into the Cancelled terminal event.
                    job?.ensureActive()
                    entriesProcessed = processed
                    publishDirectoryProgress(request, total, entryName)
                }
                val result = when (request.operationType) {
                    FileOperationType.COPY ->
                        directoryOperationHandler.executeCopyDirectory(source.path, request.destinationPath, onEntry)
                    FileOperationType.MOVE ->
                        directoryOperationHandler.executeMoveDirectory(source.path, request.destinationPath, onEntry)
                    FileOperationType.DELETE ->
                        directoryOperationHandler.executeDeleteDirectory(source.path, onEntry)
                    else -> kotlin.Result.failure(IllegalArgumentException("Unsupported op=${request.operationType}"))
                }
                val failure = result.exceptionOrNull()
                if (failure == null) {
                    val count = result.getOrDefault(0)
                    succeeded += if (request.operationType == FileOperationType.DELETE) count else 1
                    succeededSources += source.path
                } else {
                    errors += directoryFailureText(failure, source.displayName)
                    if (PinRefusedFinder.isPinRefused(failure)) {
                        pinRefused = true
                        break
                    }
                }
            }
        }
        return DirectoryOutcome(
            succeededCount = succeeded,
            failedCount = errors.size,
            entriesProcessed = entriesProcessed,
            errors = errors,
            succeededSources = succeededSources,
            pinRefused = pinRefused,
            dateNotPreservedReasons = dateCaveats.snapshot(),
        ).also { directoryOutcome = it }
    }

    /**
     * S1325: a refusal carries a reason the user can act on, so it is translated here instead of
     * reaching the notification as the technical exception text.
     */
    private fun directoryFailureText(error: Throwable, fallbackName: String): String =
        when (error) {
            is DirectoryOperationRefusal -> refusalMessage(context, error)
            else -> error.message ?: fallbackName
        }

    /**
     * Publishes one directory-walk step. [totalEntries] is 0 when the walk streams and cannot know
     * the total in advance - the notification then shows an indeterminate bar but still names the
     * entry being written.
     *
     * A tree of many small files emits entries far faster than a byte copy emits chunks, so this
     * path shares the byte path's publish gate rather than forcing every entry through - the same
     * notification/Room cost S1226 removed from the file loop.
     */
    private fun publishDirectoryProgress(
        request: BrowseFileTransferRequest,
        totalEntries: Int,
        entryName: String,
    ) {
        val publishReport = transferProgressReporter.report(
            operationId = id.toString(),
            bytesTransferred = 0L,
            totalBytes = 0L,
            consumerKey = WORKER_CONSUMER,
            minimumPublishIntervalMs = PROGRESS_MIN_INTERVAL_MS,
        )
        if (!publishReport.shouldPublish) return

        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(
            NOTIF_ID_PROGRESS,
            buildProgressNotification(
                request = request,
                contentText = entryName,
                progressPercent = null,
            ),
        )
        runCatching {
            setProgressAsync(
                BrowseFileTransferProgressCodec.encodeProgress(
                    id.toString(),
                    BrowseFileTransferProgressSnapshot(
                        operationType = request.operationType,
                        totalFiles = totalEntries,
                        currentIndex = 0,
                        currentFile = entryName,
                        bytesTransferred = 0L,
                        totalBytes = 0L,
                        speedBytesPerSecond = 0L,
                        completedOperationBytes = 0L,
                        totalOperationBytes = 0L,
                    ),
                ),
            )
        }
    }

    private suspend fun persistAndPublish(event: BrowseFileTransferTerminalEvent) {
        requestStore.writeTerminalEvent(event.toPayload())
        coordinator.publishTerminalEvent(event)
    }

    private fun BrowseFileTransferRequest.toFileOperation(): FileOperation {
        val sources = sources.filterNot { it.isDirectory }.map { it.toFile() }
        val destination = if (REMOTE_OR_CONTENT_PREFIXES.any { destinationPath.startsWith(it) }) {
            object : File(destinationPath) {
                override fun getAbsolutePath(): String = destinationPath
                override fun getPath(): String = destinationPath
            }
        } else {
            File(destinationPath)
        }
        return when (operationType) {
            FileOperationType.COPY -> FileOperation.Copy(
                sources = sources,
                destination = destination,
                overwrite = overwriteFiles,
                sourceCredentialsId = sourceCredentialsId,
            )
            FileOperationType.MOVE -> FileOperation.Move(
                sources = sources,
                destination = destination,
                overwrite = overwriteFiles,
                sourceCredentialsId = sourceCredentialsId,
            )
            FileOperationType.DELETE -> FileOperation.Delete(
                files = sources,
                softDelete = softDelete,
            )
            else -> throw IllegalArgumentException("Unsupported browse background op: $operationType")
        }
    }

    private fun BrowseFileTransferSource.toFile(): File = when {
        path.startsWith("cloud://") -> CloudFileHandle(
            cloudPath = path,
            displayName = displayName,
            size = size,
        )
        path.startsWith("smb://") || path.startsWith("sftp://") || path.startsWith("ftp://") ||
            WatchFilePath.isWatchFile(path) -> {
            // Capture the source fields into locals first: inside `object : File(..)` the bare name
            // `path` resolves to the File.getPath() member being overridden - not this receiver's
            // property - so returning `path` from getPath()/getAbsolutePath() recurses forever
            // (StackOverflowError, silent until it hit executeInternal's later catch). S1021.
            val sourcePath = path
            val sourceName = displayName
            val sourceSize = size
            object : File(sourcePath) {
                override fun getAbsolutePath(): String = sourcePath
                override fun getPath(): String = sourcePath
                override fun getName(): String = sourceName
                override fun length(): Long = sourceSize
            }
        }
        path.startsWith("content:/") -> {
            // A SAF document id keeps its own `/` percent-encoded, so File(path).name is the whole
            // `primary%3A..%2FIMG.jpg` id and the progress text would show it. Only the name is
            // replaced: path and length stay as File(path) reports them, which the SAF branches rely on.
            val sourcePath = path
            val sourceName = displayName
            object : File(sourcePath) {
                override fun getName(): String = sourceName
            }
        }
        else -> File(path)
    }

    private fun buildForegroundInfo(
        request: BrowseFileTransferRequest?,
        contentText: String,
        progressPercent: Int?,
    ): ForegroundInfo {
        val notification = buildProgressNotification(request, contentText, progressPercent)
        return DataSyncForeground.workerForegroundInfo(applicationContext, NOTIF_ID_PROGRESS, notification)
    }

    private fun buildProgressNotification(
        request: BrowseFileTransferRequest?,
        contentText: String,
        progressPercent: Int?,
    ): Notification {
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(NotificationIcons.STATUS_BAR)
            .setContentTitle(notificationTitle(request?.operationType))
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(buildBrowsePendingIntent(request))
            .addAction(buildCancelAction())

        if (progressPercent != null) {
            builder.setProgress(PROGRESS_PERCENT_MAX, progressPercent.coerceIn(0, PROGRESS_PERCENT_MAX), false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    /**
     * S1325: a mixed selection reports both halves. The file count alone read as if the folders had
     * been skipped, which is the state the user could not distinguish from a silent failure.
     *
     * S2586: the PartialSuccess notification also carries the merged error details (file names and
     * reasons) so the user learns which entry failed without reopening the app - matching the Failure
     * branch, which already puts its reason in BigTextStyle.
     */
    private fun applyResultText(
        builder: NotificationCompat.Builder,
        fileText: String,
        errorDetails: String? = null,
        skipText: String? = null,
    ) {
        val folders = directoryOutcome.succeededCount
        val parts = mutableListOf(fileText)
        if (folders > 0) {
            parts += context.getString(R.string.browse_transfer_notif_text_folders_done, folders)
        }
        if (skipText != null) {
            parts += skipText
        }
        if (!errorDetails.isNullOrBlank()) {
            parts += errorDetails
        }
        val combined = parts.joinToString("\n")
        builder.setContentText(combined)
        if (parts.size > 1) {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(combined))
        }
    }

    private fun postResultNotification(
        request: BrowseFileTransferRequest,
        event: BrowseFileTransferTerminalEvent,
    ) {
        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(NotificationIcons.STATUS_BAR)
            .setAutoCancel(true)
            .setContentIntent(buildBrowsePendingIntent(request))
            .setTimeoutAfter(RESULT_TIMEOUT_MS)

        when (event) {
            is BrowseFileTransferTerminalEvent.Success -> {
                builder.setContentTitle(context.getString(R.string.browse_transfer_notif_title_done))
                applyResultText(
                    builder,
                    TransferDoneMessage.format(context, event.operationType, event.processedCount),
                    skipText = TransferSkipSummary.format(context, event.skippedCount, event.skippedNames),
                )
            }
            is BrowseFileTransferTerminalEvent.PartialSuccess -> {
                builder.setContentTitle(context.getString(R.string.browse_transfer_notif_title_done))
                val partialSummary = if (event.pinRefused) {
                    context.getString(R.string.error_network_pin_refused)
                } else {
                    context.getString(
                        R.string.error_some_operations_failed,
                        event.failedCount,
                        event.processedCount + event.failedCount,
                    )
                }
                applyResultText(
                    builder,
                    partialSummary,
                    event.details,
                    TransferSkipSummary.format(context, event.skippedCount, event.skippedNames),
                )
            }
            is BrowseFileTransferTerminalEvent.AuthenticationRequired -> {
                builder.setContentTitle(context.getString(R.string.browse_transfer_notif_title_auth_required))
                builder.setContentText(context.getString(R.string.browse_transfer_notif_text_auth_required))
            }
            is BrowseFileTransferTerminalEvent.PermissionRequired -> {
                builder.setContentTitle(context.getString(R.string.browse_transfer_notif_title_permission_required))
                builder.setContentText(context.getString(R.string.browse_transfer_notif_text_permission_required))
            }
            is BrowseFileTransferTerminalEvent.Failure -> {
                builder.setContentTitle(context.getString(R.string.browse_transfer_notif_title_failed))
                // S1321: the event already carries a localized reason ("destination server is
                // unreachable", ..) and the in-app error surface shows it. The notification used a
                // fixed string instead, so a user who had left the app - the case the background
                // worker exists for - learned only that something failed, not what to fix.
                val reason = when {
                    event.pinRefused -> context.getString(R.string.error_network_pin_refused)
                    event.message.isNotBlank() -> event.message
                    else -> context.getString(R.string.browse_transfer_notif_text_failed)
                }
                builder.setContentText(reason)
                // A reason can exceed one collapsed line; without BigTextStyle it is truncated
                // exactly where the actionable part usually sits.
                builder.setStyle(NotificationCompat.BigTextStyle().bigText(reason))
            }
            is BrowseFileTransferTerminalEvent.Cancelled -> {
                return
            }
        }

        // S5241: only the last success stays in the shade; a failure keeps its own slot, since it asks
        // for something and a later success must not remove it.
        val notificationId = if (event is BrowseFileTransferTerminalEvent.Success) {
            NotificationIds.BROWSE_TRANSFER_DONE
        } else {
            NotificationIds.slotIn(NotificationIds.BROWSE_TRANSFER_RESULTS, id.hashCode())
        }
        notificationManager.notify(notificationId, builder.build())
    }

    private fun buildBrowsePendingIntent(request: BrowseFileTransferRequest?): PendingIntent? {
        request ?: return null
        val intent = if (request.sourceResourceId <= 0L) {
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        } else {
            BrowseActivity.createIntent(
                context = context,
                resourceId = request.sourceResourceId,
                skipAvailabilityCheck = false,
            ).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(BrowseActivity.EXTRA_REATTACH_TRANSFER, true)
            }
        }
        val requestCode = if (request.sourceResourceId <= 0L) {
            0
        } else {
            Math.floorMod(request.sourceResourceId.toInt(), REQUEST_CODE_MODULO)
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildCancelAction(): NotificationCompat.Action {
        val cancelIntent = WorkManager.getInstance(context).createCancelPendingIntent(id)
        return NotificationCompat.Action(
            R.drawable.ic_delete,
            context.getString(R.string.browse_transfer_notif_action_cancel),
            cancelIntent,
        )
    }

    private fun notificationTitle(operationType: FileOperationType?): String = when (operationType) {
        FileOperationType.MOVE -> context.getString(R.string.browse_transfer_notif_title_move)
        FileOperationType.DELETE -> context.getString(R.string.deleting_files)
        else -> context.getString(R.string.browse_transfer_notif_title_copy)
    }

    private fun buildProgressText(snapshot: BrowseFileTransferProgressSnapshot): String {
        val percent = snapshot.percentOrNull()
        return if (percent != null) {
            context.getString(R.string.browse_transfer_notif_text_progress, percent, snapshot.currentFile)
        } else {
            context.getString(R.string.browse_transfer_notif_text_preparing)
        }
    }

    private fun BrowseFileTransferProgressSnapshot.percentOrNull(): Int? {
        return transferBytePercentOrNull(completedOperationBytes, totalOperationBytes)
    }

    private fun ensureChannel() {
        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.browse_transfer_notif_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.browse_transfer_notif_channel_description)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private companion object {
        private const val CHANNEL_ID = "browse_file_transfer_channel"
        private const val NOTIF_ID_PROGRESS = NotificationIds.BROWSE_TRANSFER_PROGRESS
        private const val RESULT_TIMEOUT_MS = 20 * 60 * 1000L
        private const val PROGRESS_PERCENT_MAX = 100

        // S1226: minimum gap between published progress updates. The copy layer emits per buffer
        // chunk (~50/s measured); at 1 s the bar still moves visibly while ~98% of the notification
        // rebuilds and WorkManager Room writes disappear. Raise it if the transfer thread is still
        // starved - the cost is only how often the number on screen changes.
        private const val PROGRESS_MIN_INTERVAL_MS = 1_000L
        private const val WORKER_CONSUMER = "browse-worker"
        private const val REQUEST_CODE_MODULO = 10_000
        private val REMOTE_OR_CONTENT_PREFIXES =
            // S1861: wear:// joins the list so the paired-watch destination reaches the transport
            // branch with its scheme intact instead of being resolved as a relative directory.
            listOf("smb://", "sftp://", "ftp://", "cloud://", "content://", "wear://")
    }
}

private const val MAX_ERROR_DETAILS = 5

private fun buildSuccessTerminalEvent(
    workId: String,
    request: BrowseFileTransferRequest,
    fileResult: FileOperationResult.Success,
    dirOutcome: DirectoryOutcome,
): BrowseFileTransferTerminalEvent {
    val fallbackPaths = fileResult.softDeleteFallbackPaths
    val dateReasons = fileResult.dateNotPreservedReasons + dirOutcome.dateNotPreservedReasons
    val dateRemote = DateNotPreservedReason.REMOTE_SERVER_IGNORED in dateReasons
    val dateLocal = DateNotPreservedReason.LOCAL_STORAGE_FORBADE in dateReasons
    // Neither a permanent delete nor Android's trash can be undone from our .trash.
    val beyondUndo = (fallbackPaths + fileResult.systemTrashPaths).toSet()
    val undo = buildUndoOperation(request, fileResult.copiedFilePaths, dirOutcome, beyondUndo)
    return if (dirOutcome.failedCount > 0) {
        BrowseFileTransferTerminalEvent.PartialSuccess(
            workId = workId,
            operationType = request.operationType,
            processedCount = fileResult.processedCount + dirOutcome.succeededCount,
            failedCount = dirOutcome.failedCount,
            details = dirOutcome.errors.take(MAX_ERROR_DETAILS)
                .joinToString("\n")
                .ifBlank { null },
            undoOperation = undo,
            skippedCount = fileResult.skippedCount,
            skippedNames = TransferSkipSummary.displayNames(fileResult.skippedPaths),
            destinationName = request.destinationName,
            destinationResourceId = request.destinationResourceId,
            softDeleteFallbackCount = fallbackPaths.size,
            systemTrashCount = fileResult.systemTrashPaths.size,
            pinRefused = dirOutcome.pinRefused,
            pinRefusedResourceId = if (dirOutcome.pinRefused) pinRefusedResourceId(request) else null,
            dateNotPreservedRemote = dateRemote,
            dateNotPreservedLocal = dateLocal,
        )
    } else {
        BrowseFileTransferTerminalEvent.Success(
            workId = workId,
            operationType = request.operationType,
            processedCount = fileResult.processedCount + dirOutcome.succeededCount,
            undoOperation = undo,
            skippedCount = fileResult.skippedCount,
            skippedNames = TransferSkipSummary.displayNames(fileResult.skippedPaths),
            destinationName = request.destinationName,
            destinationResourceId = request.destinationResourceId,
            softDeleteFallbackCount = fallbackPaths.size,
            systemTrashCount = fileResult.systemTrashPaths.size,
            dateNotPreservedRemote = dateRemote,
            dateNotPreservedLocal = dateLocal,
        )
    }
}

private fun buildPartialTerminalEvent(
    workId: String,
    request: BrowseFileTransferRequest,
    fileResult: FileOperationResult.PartialSuccess,
    dirOutcome: DirectoryOutcome,
    filePinRefused: Boolean,
): BrowseFileTransferTerminalEvent.PartialSuccess {
    val anyPinRefused = filePinRefused || dirOutcome.pinRefused
    val dateReasons = fileResult.dateNotPreservedReasons + dirOutcome.dateNotPreservedReasons
    val mergedDetails = (fileResult.errors.asSequence() + dirOutcome.errors.asSequence())
        .take(MAX_ERROR_DETAILS)
        .joinToString("\n")
        .ifBlank { null }
    return BrowseFileTransferTerminalEvent.PartialSuccess(
        workId = workId,
        operationType = request.operationType,
        processedCount = fileResult.processedCount + dirOutcome.succeededCount,
        failedCount = fileResult.failedCount + dirOutcome.failedCount,
        details = mergedDetails,
        undoOperation = null,
        skippedCount = fileResult.skippedCount,
        skippedNames = TransferSkipSummary.displayNames(fileResult.skippedPaths),
        hostKeyExpected = fileResult.hostKeyMismatch()?.first,
        hostKeyActual = fileResult.hostKeyMismatch()?.second,
        destinationName = request.destinationName,
        softDeleteFallbackCount = fileResult.softDeleteFallbackPaths.size,
        systemTrashCount = fileResult.systemTrashPaths.size,
        pinRefused = anyPinRefused,
        pinRefusedResourceId = if (anyPinRefused) pinRefusedResourceId(request) else null,
        dateNotPreservedRemote = DateNotPreservedReason.REMOTE_SERVER_IGNORED in dateReasons,
        dateNotPreservedLocal = DateNotPreservedReason.LOCAL_STORAGE_FORBADE in dateReasons,
    )
}

private fun buildFailureTerminalEvent(
    workId: String,
    request: BrowseFileTransferRequest,
    fileResult: FileOperationResult.Failure,
): BrowseFileTransferTerminalEvent.Failure {
    val pinRefused = fileResult.isPinRefused()
    return BrowseFileTransferTerminalEvent.Failure(
        workId = workId,
        operationType = request.operationType,
        message = fileResult.error,
        details = fileResult.formatArgs.firstOrNull()?.toString(),
        hostKeyExpected = fileResult.hostKeyMismatch()?.first,
        hostKeyActual = fileResult.hostKeyMismatch()?.second,
        destinationName = request.destinationName,
        pinRefused = pinRefused,
        pinRefusedResourceId = if (pinRefused) pinRefusedResourceId(request) else null,
    )
}

private fun pinRefusedResourceId(request: BrowseFileTransferRequest): Long? {
    val sourceIsSftp = request.sources.any { it.path.startsWith("sftp:", ignoreCase = true) }
    val destIsSftp = request.destinationPath.startsWith("sftp:", ignoreCase = true)
    return when {
        sourceIsSftp && !destIsSftp -> request.sourceResourceId
        !sourceIsSftp && destIsSftp -> request.destinationResourceId ?: request.sourceResourceId
        else -> request.sourceResourceId
    }
}

// Top level rather than nested: the worker sits at detekt's LargeClass ceiling.
private data class DirectoryOutcome(
    val succeededCount: Int = 0,
    val failedCount: Int = 0,
    /** Entries written inside the folders - reported so a cancelled walk can say how far it got. */
    val entriesProcessed: Int = 0,
    /**
     * S2586: kept as the raw list, not as joined text - the PartialSuccess branch merges the file
     * half's errors with these, and two texts each already capped at the worker's error-detail limit
     * cannot be merged without either exceeding the cap or dropping one half.
     */
    val errors: List<String> = emptyList(),
    /** S1326: source paths of the folders that fully succeeded, for the undo record. */
    val succeededSources: List<String> = emptyList(),
    val pinRefused: Boolean = false,
    val dateNotPreservedReasons: Set<DateNotPreservedReason> = emptySet(),
)

/**
 * S1326: a reverse transfer registers no record of its own - otherwise undoing an undo would bounce
 * the tree indefinitely - and a batch in which any folder failed offers no folder undo at all,
 * because a half-moved tree cannot be put back by reversing the whole request.
 *
 * [hardDeletedPaths] are files our own trash does not hold, deleted for good or moved into Android's, so
 * an Undo record naming them would promise a restore that finds nothing.
 */
private fun buildUndoOperation(
    request: BrowseFileTransferRequest,
    copiedFilePaths: List<String>,
    outcome: DirectoryOutcome,
    hardDeletedPaths: Set<String> = emptySet(),
): UndoOperation? {
    if (request.isUndo) return null
    val fileSources = request.sources.filter { !it.isDirectory && it.path !in hardDeletedPaths }
    val undoableCopies = copiedFilePaths.filterNot { it in hardDeletedPaths }
    val hasFiles = fileSources.isNotEmpty() && undoableCopies.isNotEmpty()
    val undoableDirectories = when {
        outcome.failedCount > 0 -> emptyList()
        request.operationType != FileOperationType.COPY &&
            request.operationType != FileOperationType.MOVE -> emptyList()
        else -> outcome.succeededSources
    }
    return if (hasFiles || undoableDirectories.isNotEmpty()) {
        UndoOperation(
            type = request.operationType,
            sourceFiles = if (hasFiles) fileSources.map { it.path } else emptyList(),
            destinationFolder = request.destinationPath,
            copiedFiles = if (hasFiles) undoableCopies else null,
            oldNames = null,
            timestamp = System.currentTimeMillis(),
            sourceDirectories = undoableDirectories,
            copiedDirectories = undoableDirectories.map {
                directoryLandingPath(it, request.destinationPath)
            },
        )
    } else {
        null
    }
}
