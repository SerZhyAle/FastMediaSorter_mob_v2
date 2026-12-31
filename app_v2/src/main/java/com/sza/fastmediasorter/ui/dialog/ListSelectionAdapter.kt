package com.sza.fastmediasorter.ui.dialog

import android.graphics.drawable.Drawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.databinding.ItemListSelectionBinding

/**
 * RecyclerView adapter rendering a selectable list of items via `item_list_selection.xml`.
 *
 * S0787: each item is a readable full-width row (not an outlined "oval" button). The selected item is
 * highlighted by activating the row background AND a trailing check icon - both, so the current value
 * is obvious with or without colour. An optional leading icon comes from the formatter. No hardcoded
 * colors - theme attributes only.
 *
 * @see ListSelectionDialog
 */
class ListSelectionAdapter<T>(
    private val items: List<T>,
    private val formatter: ItemFormatter<T>,
    private val isSelected: (T) -> Boolean,
    private val onClick: (T) -> Unit,
) : RecyclerView.Adapter<ListSelectionAdapter<T>.ViewHolder>() {

    /**
     * Maps a domain item to its display name, optional secondary subtitle, and optional leading icon.
     */
    interface ItemFormatter<T> {
        fun getDisplayName(item: T): String
        fun getSubtitle(item: T): String? = null
        fun getIcon(item: T): Drawable? = null
    }

    inner class ViewHolder(val binding: ItemListSelectionBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemListSelectionBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        val binding = holder.binding
        binding.itemLabel.text = formatter.getDisplayName(item)
        val subtitleText = formatter.getSubtitle(item)
        if (subtitleText.isNullOrBlank()) {
            binding.itemSubtitle.visibility = View.GONE
        } else {
            binding.itemSubtitle.text = subtitleText
            binding.itemSubtitle.visibility = View.VISIBLE
        }
        val selected = isSelected(item)
        // isActivated drives both the highlighted row background and the on-highlight label colour.
        binding.root.isActivated = selected
        binding.itemCheck.visibility = if (selected) View.VISIBLE else View.GONE
        val leadingIcon = formatter.getIcon(item)
        binding.itemIcon.setImageDrawable(leadingIcon)
        binding.itemIcon.visibility = if (leadingIcon != null) View.VISIBLE else View.GONE
        binding.root.setOnClickListener { onClick(item) }
    }

    override fun getItemCount(): Int = items.size
}
