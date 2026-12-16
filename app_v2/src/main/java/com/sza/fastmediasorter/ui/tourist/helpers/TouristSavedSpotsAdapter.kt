package com.sza.fastmediasorter.ui.tourist.helpers

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.databinding.ItemTouristSavedSpotBinding
import com.sza.fastmediasorter.domain.model.tourist.SavedSpot

/** FMSAND-5665: one list row as the sheet shows it; [detail] is already formatted. */
data class SavedSpotRow(val spot: SavedSpot, val detail: String, val active: Boolean)

/** FMSAND-5665: the actions a saved-spot row offers. */
interface SavedSpotRowActions {
    fun onSelect(spot: SavedSpot)
    fun onOpenMap(spot: SavedSpot)
    fun onShare(spot: SavedSpot)
    fun onRename(spot: SavedSpot)
    fun onDelete(spot: SavedSpot)
}

/** FMSAND-5665: the saved-spot list, keyed by spot id so a rename animates in place. */
class TouristSavedSpotsAdapter(
    private val actions: SavedSpotRowActions,
) : ListAdapter<SavedSpotRow, TouristSavedSpotsAdapter.Holder>(Diff) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemTouristSavedSpotBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class Holder(private val binding: ItemTouristSavedSpotBinding) : RecyclerView.ViewHolder(binding.root) {

        fun bind(row: SavedSpotRow) {
            val spot = row.spot
            binding.tvSpotLabel.text = spot.label
            binding.tvSpotDetail.text = row.detail
            binding.ivSpotActive.isVisible = row.active
            binding.root.isSelected = row.active
            binding.root.setOnClickListener { actions.onSelect(spot) }
            binding.btnSpotOpenMap.setOnClickListener { actions.onOpenMap(spot) }
            binding.btnSpotShare.setOnClickListener { actions.onShare(spot) }
            binding.btnSpotRename.setOnClickListener { actions.onRename(spot) }
            binding.btnSpotDelete.setOnClickListener { actions.onDelete(spot) }
        }
    }

    private object Diff : DiffUtil.ItemCallback<SavedSpotRow>() {
        override fun areItemsTheSame(oldItem: SavedSpotRow, newItem: SavedSpotRow): Boolean =
            oldItem.spot.id == newItem.spot.id

        override fun areContentsTheSame(oldItem: SavedSpotRow, newItem: SavedSpotRow): Boolean = oldItem == newItem
    }
}
