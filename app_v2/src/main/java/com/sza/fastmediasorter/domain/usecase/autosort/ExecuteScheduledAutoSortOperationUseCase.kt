package com.sza.fastmediasorter.domain.usecase.autosort

import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ScheduledRunReason
import com.sza.fastmediasorter.domain.model.autosort.AutoSortIssueCode
import com.sza.fastmediasorter.domain.model.autosort.AutoSortValidationIssue
import com.sza.fastmediasorter.domain.stats.StatsEvent
import com.sza.fastmediasorter.domain.stats.StatsSink
import com.sza.fastmediasorter.domain.usecase.ScheduledExecutionResult
import kotlinx.coroutines.CancellationException
import javax.inject.Inject

/**
 * Helper use case executing [ScheduledOpType.AUTO_SORT_RULES] for [ExecuteScheduledOperationUseCase],
 * keeping scheduled auto-sort mapping and logging isolated without bloating the main executor class.
 */
class ExecuteScheduledAutoSortOperationUseCase @Inject constructor(
    private val executeAutoSortRulesUseCase: ExecuteAutoSortRulesUseCase,
    private val statsSink: StatsSink,
) {
    @Suppress("TooGenericExceptionCaught")
    suspend operator fun invoke(
        operationId: Long,
        source: MediaResource,
        pinRefusedMessage: String,
        logMessage: (String) -> Unit,
    ): ScheduledExecutionResult = try {
        val result = executeAutoSortRulesUseCase.executeAllForSource(source.id)
        val blocking = result.blockingIssue
        if (blocking != null) {
            mapBlockingIssue(operationId, blocking, pinRefusedMessage, logMessage)
        } else {
            val renamedNote = if (result.renamedItems.isEmpty()) {
                ""
            } else {
                val sample = result.renamedItems.take(MAX_RENAMED_IN_LOG).joinToString(", ") { it.finalName }
                "; renamed ${result.renamedItems.size}: $sample"
            }
            val summary = if (result.errors.isEmpty()) {
                "OK (${result.totalProcessed} files$renamedNote)"
            } else {
                "ERROR: ${result.errors.first()}"
            }
            logMessage(summary)
            statsSink.record(StatsEvent.ScheduledRun(filesProcessed = result.totalProcessed.toLong()))
            ScheduledExecutionResult(
                operationId,
                result.totalProcessed,
                result.errors,
                permissionRequired = result.permissionRequired,
            )
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val msg = e.message ?: "Auto-sort failed"
        logMessage("ERROR: $msg")
        ScheduledExecutionResult(operationId, 0, listOf(msg))
    }

    private fun mapBlockingIssue(
        operationId: Long,
        issue: AutoSortValidationIssue,
        pinRefusedMessage: String,
        logMessage: (String) -> Unit,
    ): ScheduledExecutionResult {
        val text = "${issue.code.name}: ${issue.resourceName}".trimEnd(' ', ':')
        val skippedResult: (ScheduledRunReason) -> ScheduledExecutionResult = { reason ->
            logMessage("SKIPPED: $text")
            ScheduledExecutionResult(operationId, 0, emptyList(), skippedReason = text, reason = reason)
        }
        return when (issue.code) {
            AutoSortIssueCode.NO_ENABLED_RULES -> {
                logMessage("OK (0 files - no enabled rules)")
                ScheduledExecutionResult(operationId, 0, emptyList())
            }
            AutoSortIssueCode.SOURCE_OFFLINE -> skippedResult(ScheduledRunReason.SOURCE_UNREACHABLE)
            AutoSortIssueCode.TARGET_OFFLINE -> skippedResult(ScheduledRunReason.TARGET_UNREACHABLE)
            AutoSortIssueCode.SOURCE_READ_ONLY -> skippedResult(ScheduledRunReason.SOURCE_READ_ONLY)
            AutoSortIssueCode.TARGET_READ_ONLY -> skippedResult(ScheduledRunReason.TARGET_READ_ONLY)
            AutoSortIssueCode.SOURCE_MISSING -> skippedResult(ScheduledRunReason.SOURCE_MISSING)
            AutoSortIssueCode.TARGET_MISSING -> {
                logMessage("ERROR: $text")
                ScheduledExecutionResult(operationId, 0, listOf(text), reason = ScheduledRunReason.TARGET_UNAVAILABLE)
            }
            AutoSortIssueCode.SOURCE_PIN_LOCKED,
            AutoSortIssueCode.TARGET_PIN_LOCKED -> {
                logMessage("ERROR: $pinRefusedMessage")
                ScheduledExecutionResult(
                    operationId,
                    0,
                    listOf(pinRefusedMessage),
                    reason = ScheduledRunReason.PIN_REFUSED,
                )
            }
        }
    }

    private companion object {
        const val MAX_RENAMED_IN_LOG = 3
    }
}
