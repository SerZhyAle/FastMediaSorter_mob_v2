package com.sza.fastmediasorter.domain.usecase.autosort

import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.SortMode
import com.sza.fastmediasorter.domain.model.allowsWriteOperations
import com.sza.fastmediasorter.domain.model.autosort.AutoSortAction
import com.sza.fastmediasorter.domain.model.autosort.AutoSortIssueCode
import com.sza.fastmediasorter.domain.model.autosort.AutoSortPreview
import com.sza.fastmediasorter.domain.model.autosort.AutoSortPreviewItem
import com.sza.fastmediasorter.domain.model.autosort.AutoSortRule
import com.sza.fastmediasorter.domain.model.autosort.AutoSortValidationIssue
import com.sza.fastmediasorter.domain.repository.AutoSortRuleRepository
import com.sza.fastmediasorter.domain.repository.AutoSortTransferGateway
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.usecase.GetMediaFilesUseCase
import kotlinx.coroutines.flow.first
import timber.log.Timber
import javax.inject.Inject

/**
 * Evaluates saved rules for a source folder without modifying disk state, validating
 * reachability/PIN/writability and computing exact destination paths and conflict renames.
 */
class PreviewAutoSortRulesUseCase @Inject constructor(
    private val ruleRepository: AutoSortRuleRepository,
    private val resourceRepository: ResourceRepository,
    private val getMediaFilesUseCase: GetMediaFilesUseCase,
    private val transferGateway: AutoSortTransferGateway,
) {
    suspend operator fun invoke(
        sourceResourceId: Long,
        singleRuleId: Long? = null,
        sourcePinUnlocked: Boolean = false,
    ): AutoSortPreview {
        val source = resourceRepository.getResourceById(sourceResourceId)
        val rules = if (source != null) loadActiveRules(sourceResourceId, singleRuleId) else emptyList()
        val preflightIssue = when {
            source == null -> AutoSortValidationIssue(AutoSortIssueCode.SOURCE_MISSING, "")
            rules.isEmpty() -> AutoSortValidationIssue(AutoSortIssueCode.NO_ENABLED_RULES, source.name)
            else -> validateSource(source, rules, sourcePinUnlocked)
        }
        if (preflightIssue != null) {
            return AutoSortPreview(source, emptyList(), 0, preflightIssue)
        }

        val targetResolution = loadAndValidateTargets(rules)
        val listedSource = requireNotNull(source)
        val files = if (targetResolution.issue == null) scanSourceFiles(listedSource) else null
        return if (files == null) {
            val issue = targetResolution.issue
                ?: AutoSortValidationIssue(AutoSortIssueCode.SOURCE_OFFLINE, listedSource.name)
            AutoSortPreview(source, emptyList(), 0, issue)
        } else {
            val previewItems = buildPreviewItems(files, rules, targetResolution.targets)
            val targetFolderCount = previewItems.map { it.targetDirectoryPath }.distinct().size
            AutoSortPreview(source, previewItems, targetFolderCount, blockingIssue = null)
        }
    }

    private suspend fun loadActiveRules(sourceResourceId: Long, singleRuleId: Long?): List<AutoSortRule> {
        return if (singleRuleId != null) {
            val single = ruleRepository.getById(singleRuleId)
            if (single != null && single.sourceResourceId == sourceResourceId) listOf(single) else emptyList()
        } else {
            ruleRepository.getEnabledBySourceResourceSync(sourceResourceId)
        }
    }

    private suspend fun validateSource(
        source: MediaResource,
        rules: List<AutoSortRule>,
        sourcePinUnlocked: Boolean,
    ): AutoSortValidationIssue? {
        val needsSourceWrite = rules.any { it.action == AutoSortAction.MOVE }
        val code = when {
            source.isPinMissing || (source.isPinProtected && !sourcePinUnlocked) ->
                AutoSortIssueCode.SOURCE_PIN_LOCKED
            needsSourceWrite && (!source.allowsWriteOperations() || !transferGateway.isResourceWritable(source)) ->
                AutoSortIssueCode.SOURCE_READ_ONLY
            !transferGateway.isResourceReachable(source) ->
                AutoSortIssueCode.SOURCE_OFFLINE
            else -> null
        }
        return code?.let { AutoSortValidationIssue(it, source.name) }
    }

    private suspend fun loadAndValidateTargets(rules: List<AutoSortRule>): TargetResolutionResult {
        val targets = mutableMapOf<Long, MediaResource>()
        var blockingIssue: AutoSortValidationIssue? = null
        val targetIds = rules.map { it.targetResourceId }.distinct()
        var index = 0
        while (index < targetIds.size && blockingIssue == null) {
            val targetId = targetIds[index++]
            val target = resourceRepository.getResourceById(targetId)
            val issue = if (target == null) {
                AutoSortValidationIssue(AutoSortIssueCode.TARGET_MISSING, "")
            } else {
                validateSingleTarget(target)
            }
            if (issue != null) {
                blockingIssue = issue
            } else if (target != null) {
                targets[targetId] = target
            }
        }
        return TargetResolutionResult(targets = targets, issue = blockingIssue)
    }

    private suspend fun validateSingleTarget(target: MediaResource): AutoSortValidationIssue? {
        val issueCode = when {
            target.isPinProtected -> AutoSortIssueCode.TARGET_PIN_LOCKED
            !target.allowsWriteOperations() || !transferGateway.isResourceWritable(target) ->
                AutoSortIssueCode.TARGET_READ_ONLY
            !transferGateway.isResourceReachable(target) -> AutoSortIssueCode.TARGET_OFFLINE
            else -> null
        }
        return issueCode?.let { AutoSortValidationIssue(it, target.name) }
    }

    /** Null when the source cannot be listed; each transport throws its own type for that. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun scanSourceFiles(source: MediaResource): List<MediaFile>? = try {
        getMediaFilesUseCase(
            resource = source.copy(allFiles = true),
            sortMode = SortMode.NAME_ASC,
            forceFullScan = true,
        ).first().filter { !it.isDirectory }
    } catch (e: Exception) {
        e.rethrowIfCancellation()
        Timber.w(e, "AutoSort preview: listing the source failed")
        null
    }

    private suspend fun buildPreviewItems(
        files: List<MediaFile>,
        rules: List<AutoSortRule>,
        targets: Map<Long, MediaResource>,
    ): List<AutoSortPreviewItem> {
        val nowMs = System.currentTimeMillis()
        val existingCache = mutableMapOf<String, Set<String>>()
        val reservedCache = mutableMapOf<String, MutableSet<String>>()
        val result = mutableListOf<AutoSortPreviewItem>()

        for (file in files) {
            val matchedRule = rules.firstOrNull { AutoSortRuleMatcher.matches(it, file, nowMs) }
            val target = matchedRule?.let { targets[it.targetResourceId] }
            if (matchedRule != null && target != null) {
                val item = createPreviewItem(
                    file = file,
                    rule = matchedRule,
                    target = target,
                    existingCache = existingCache,
                    reservedCache = reservedCache,
                )
                item?.let { result.add(it) }
            }
        }
        return result
    }

    /** Null for a file its rule has sorted already: a target inside the source is listed with the source. */
    private suspend fun createPreviewItem(
        file: MediaFile,
        rule: AutoSortRule,
        target: MediaResource,
        existingCache: MutableMap<String, Set<String>>,
        reservedCache: MutableMap<String, MutableSet<String>>,
    ): AutoSortPreviewItem? {
        val subfolders = AutoSortRuleMatcher.resolveRelativeSubfolders(rule, file)
        val baseDir = target.path.trimEnd('/')
        val targetDirPath = if (subfolders.isEmpty()) baseDir else "$baseDir/${subfolders.joinToString("/")}"
        if (file.path.substringBeforeLast('/') == targetDirPath) return null
        val displayFolder = if (subfolders.isEmpty()) {
            target.name
        } else {
            "${target.name}/${subfolders.joinToString("/")}"
        }
        val existingNames = existingCache.getOrPut(targetDirPath) {
            transferGateway.listExistingNames(targetDirPath).getOrDefault(emptySet())
        }
        val reservedNames = reservedCache.getOrPut(targetDirPath) { mutableSetOf() }
        val (plannedName, isRenamed) = AutoSortRuleMatcher.resolveTargetFileName(
            desiredName = file.name,
            existingNames = existingNames,
            reservedNamesLower = reservedNames,
        )
        return AutoSortPreviewItem(
            file = file,
            ruleId = rule.id,
            ruleName = rule.name,
            action = rule.action,
            targetResourceId = target.id,
            targetResourceName = target.name,
            targetDirectoryPath = targetDirPath,
            displayDestinationFolder = displayFolder,
            plannedFileName = plannedName,
            isRenamedOnConflict = isRenamed,
            selected = true,
        )
    }

    private data class TargetResolutionResult(
        val targets: Map<Long, MediaResource>,
        val issue: AutoSortValidationIssue?,
    )
}
