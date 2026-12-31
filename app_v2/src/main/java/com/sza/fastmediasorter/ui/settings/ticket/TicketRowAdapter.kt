package com.sza.fastmediasorter.ui.settings.ticket

import android.content.Context
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.appcompat.widget.TooltipCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ItemTicketRowBinding
import com.sza.fastmediasorter.domain.model.ticket.TicketAttachmentRole
import com.sza.fastmediasorter.domain.ticket.TicketAttachmentSource

/** S4554/S5090: one composer row - an attachment or an outbox packet; [removeLabel] is its TalkBack action. */
data class TicketRow(
    val id: String,
    val title: String,
    val subtitle: String?,
    val removeLabel: String,
    val retryLabel: String? = null,
    val restoreLabel: String? = null
)

/** S5361: what the diagnostic archive holds and its size; null for every other attachment. */
fun TicketAttachmentSource.logArchiveSubtitle(context: Context): String? =
    sizeBytes?.takeIf { role == TicketAttachmentRole.LOG }?.let { size ->
        context.getString(R.string.feedback_logs_contents, Formatter.formatShortFileSize(context, size))
    }

/** S4554/S5090: the attachment list and the outbox list of the ticket composer. */
class TicketRowAdapter(
    private val onRetry: ((TicketRow) -> Unit)? = null,
    private val onOpen: ((TicketRow) -> Unit)? = null,
    private val onRemove: (TicketRow) -> Unit
) : ListAdapter<TicketRow, TicketRowAdapter.Holder>(Diff) {

    class Holder(val binding: ItemTicketRowBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemTicketRowBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val row = getItem(position)
        holder.binding.tvTicketRowTitle.text = row.title
        holder.binding.tvTicketRowSubtitle.text = row.subtitle
        holder.binding.tvTicketRowSubtitle.isVisible = !row.subtitle.isNullOrEmpty()
        holder.binding.btnTicketRowRemove.contentDescription = row.removeLabel
        holder.binding.btnTicketRowRemove.setOnClickListener { onRemove(row) }
        val retryAction = onRetry
        val canRetry = row.retryLabel != null && retryAction != null
        holder.binding.btnTicketRowRetry.isVisible = canRetry
        if (canRetry) {
            holder.binding.btnTicketRowRetry.text = row.retryLabel
            holder.binding.btnTicketRowRetry.contentDescription = row.retryLabel
            TooltipCompat.setTooltipText(holder.binding.btnTicketRowRetry, row.retryLabel)
            holder.binding.btnTicketRowRetry.setOnClickListener { retryAction?.invoke(row) }
        } else {
            holder.binding.btnTicketRowRetry.setOnClickListener(null)
        }
        val openAction = onOpen
        val canRestore = row.restoreLabel != null && openAction != null
        holder.binding.ticketRowContent.apply {
            isClickable = canRestore
            isFocusable = canRestore
            TooltipCompat.setTooltipText(this, if (canRestore) row.restoreLabel else null)
            contentDescription = if (canRestore) {
                listOfNotNull(row.title, row.subtitle, row.restoreLabel).joinToString(", ")
            } else {
                null
            }
            if (canRestore) setOnClickListener { openAction?.invoke(row) } else setOnClickListener(null)
        }
    }

    private object Diff : DiffUtil.ItemCallback<TicketRow>() {
        override fun areItemsTheSame(oldItem: TicketRow, newItem: TicketRow) = oldItem.id == newItem.id
        override fun areContentsTheSame(oldItem: TicketRow, newItem: TicketRow) = oldItem == newItem
    }
}
