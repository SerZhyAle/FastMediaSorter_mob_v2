package com.sza.fastmediasorter.ui.autosort

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ItemAutoSortRuleBinding
import com.sza.fastmediasorter.domain.model.autosort.AutoSortAction
import com.sza.fastmediasorter.domain.model.autosort.AutoSortMediaFlags
import com.sza.fastmediasorter.domain.model.autosort.AutoSortNameMatchMode
import com.sza.fastmediasorter.domain.model.autosort.AutoSortRule
import com.sza.fastmediasorter.domain.model.autosort.AutoSortSubfolderMode

class AutoSortRulesAdapter(
    private val onToggle: (AutoSortRule, Boolean) -> Unit,
    private val onMoveUp: (AutoSortRule) -> Unit,
    private val onMoveDown: (AutoSortRule) -> Unit,
    private val onPreview: (AutoSortRule) -> Unit,
    private val onEdit: (AutoSortRule) -> Unit,
    private val onDelete: (AutoSortRule) -> Unit,
    private val resourceNameProvider: (Long) -> String?,
) : ListAdapter<AutoSortRule, AutoSortRulesAdapter.ViewHolder>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemAutoSortRuleBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        // Collapse SettingsToggleRow's weighted text group so sibling tvRuleName keeps its width.
        binding.switchRuleEnabled.setHugsTextContent(true)
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position), position, itemCount)
    }

    inner class ViewHolder(private val b: ItemAutoSortRuleBinding) : RecyclerView.ViewHolder(b.root) {

        fun bind(rule: AutoSortRule, position: Int, totalCount: Int) {
            val ctx = b.root.context
            b.switchRuleEnabled.setOnCheckedChangeListener(null)
            b.switchRuleEnabled.isChecked = rule.isEnabled
            // The row is the focus stop, and an untitled row inflates with an empty description.
            b.switchRuleEnabled.contentDescription = ctx.getString(R.string.auto_sort_rule_enabled_cd)
            b.switchRuleEnabled.setOnCheckedChangeListener { isChecked -> onToggle(rule, isChecked) }

            b.tvRuleName.text = rule.name
            b.tvRuleConditions.text = buildConditionsSummary(rule)
            b.tvRuleTarget.text = buildTargetSummary(rule)

            b.btnMoveUp.isVisible = position > 0
            b.btnMoveDown.isVisible = position < totalCount - 1
            b.btnMoveUp.setOnClickListener { onMoveUp(rule) }
            b.btnMoveDown.setOnClickListener { onMoveDown(rule) }
            b.btnPreviewRule.setOnClickListener { onPreview(rule) }
            b.btnEditRule.setOnClickListener { onEdit(rule) }
            b.btnDeleteRule.setOnClickListener { onDelete(rule) }
        }

        private fun buildConditionsSummary(rule: AutoSortRule): String {
            val ctx = b.root.context
            val parts = mutableListOf<String>()
            val typeLabels = mutableListOf<String>()
            if (rule.mediaTypesMask == AutoSortMediaFlags.ALL) {
                typeLabels.add(ctx.getString(R.string.auto_sort_all_media))
            } else {
                if ((rule.mediaTypesMask and AutoSortMediaFlags.PHOTOS) != 0) {
                    typeLabels.add(ctx.getString(R.string.auto_sort_rule_photos))
                }
                if ((rule.mediaTypesMask and AutoSortMediaFlags.VIDEOS) != 0) {
                    typeLabels.add(ctx.getString(R.string.auto_sort_rule_videos))
                }
                if ((rule.mediaTypesMask and AutoSortMediaFlags.AUDIO) != 0) {
                    typeLabels.add(ctx.getString(R.string.auto_sort_rule_audio))
                }
                if ((rule.mediaTypesMask and AutoSortMediaFlags.DOCUMENTS) != 0) {
                    typeLabels.add(ctx.getString(R.string.auto_sort_rule_documents))
                }
                if ((rule.mediaTypesMask and AutoSortMediaFlags.ARCHIVES) != 0) {
                    typeLabels.add(ctx.getString(R.string.auto_sort_rule_archives))
                }
            }
            parts.add(typeLabels.joinToString(", "))
            rule.namePattern?.takeIf { it.isNotBlank() }?.let { pattern ->
                val modePrefix = if (rule.nameMatchMode == AutoSortNameMatchMode.STARTS_WITH) "^" else "*"
                parts.add("$modePrefix$pattern")
            }
            return parts.joinToString(" · ")
        }

        private fun buildTargetSummary(rule: AutoSortRule): String {
            val ctx = b.root.context
            val actionLabel = ctx.getString(
                if (rule.action == AutoSortAction.MOVE) {
                    R.string.auto_sort_action_move
                } else {
                    R.string.auto_sort_action_copy
                }
            )
            val sourceName = resourceNameProvider(rule.sourceResourceId)
                ?: ctx.getString(R.string.scheduled_op_unknown_resource)
            val targetName = resourceNameProvider(rule.targetResourceId)
                ?: ctx.getString(R.string.scheduled_op_unknown_resource)
            val subSuffix = buildString {
                rule.targetSubfolder?.takeIf { it.isNotBlank() }?.let { append("/").append(it) }
                when (rule.subfolderMode) {
                    AutoSortSubfolderMode.NONE -> Unit
                    AutoSortSubfolderMode.YEAR -> append("/YYYY")
                    AutoSortSubfolderMode.YEAR_MONTH -> append("/YYYY/MM")
                }
            }
            return "$actionLabel: $sourceName -> $targetName$subSuffix"
        }
    }

    private companion object DiffCallback : DiffUtil.ItemCallback<AutoSortRule>() {
        override fun areItemsTheSame(oldItem: AutoSortRule, newItem: AutoSortRule): Boolean = oldItem.id == newItem.id
        override fun areContentsTheSame(oldItem: AutoSortRule, newItem: AutoSortRule): Boolean = oldItem == newItem
    }
}
