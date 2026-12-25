package com.sza.fastmediasorter.ui.tourist.customization

import android.annotation.SuppressLint
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.ViewGroup
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ItemTouristTileConfigBinding
import com.sza.fastmediasorter.domain.model.tourist.TouristTileType

/**
 * FMSAND-5668: descriptor for rendering one tile row in the customization list.
 */
data class TileMeta(
    @DrawableRes val iconRes: Int,
    @StringRes val labelRes: Int,
)

/**
 * FMSAND-5668: RecyclerView adapter supporting drag-handle reordering, explicit move up/down
 * buttons for keyboard/D-pad/TalkBack accessibility, and visibility switches.
 */
class TouristTileConfigAdapter(
    private val tileMetaProvider: (TouristTileType) -> TileMeta,
    private val onToggleVisible: (TouristTileType, Boolean) -> Unit,
    private val onMoveTile: (TouristTileType, Int) -> Unit,
    private val onStartDrag: (RecyclerView.ViewHolder) -> Unit,
    private val onOrderCommitted: (List<TouristTileType>) -> Unit,
) : RecyclerView.Adapter<TouristTileConfigAdapter.TileRowViewHolder>() {

    private val items = mutableListOf<TouristTileConfigRow>()
    private var isDragging = false

    fun submitRows(newRows: List<TouristTileConfigRow>) {
        if (isDragging) return
        val oldItems = items.toList()
        val diff = DiffUtil.calculateDiff(RowDiffCallback(oldItems, newRows))
        items.clear()
        items.addAll(newRows)
        diff.dispatchUpdatesTo(this)
        // Rebind adjacent rows whose move-up / move-down boundary states may have changed.
        if (items.isNotEmpty()) {
            notifyItemRangeChanged(0, items.size, PAYLOAD_BOUNDARY)
        }
    }

    fun onItemMove(fromPosition: Int, toPosition: Int): Boolean {
        if (fromPosition !in items.indices || toPosition !in items.indices) return false
        isDragging = true
        val moved = items.removeAt(fromPosition)
        items.add(toPosition, moved)
        notifyItemMoved(fromPosition, toPosition)
        return true
    }

    fun onDragFinished() {
        if (!isDragging) return
        isDragging = false
        onOrderCommitted(items.map { it.tile })
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TileRowViewHolder {
        val binding = ItemTouristTileConfigBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        // Collapse SettingsToggleRow's weighted text group so sibling tvTileLabel keeps its width.
        binding.switchTileVisible.setHugsTextContent(true)
        return TileRowViewHolder(binding)
    }

    override fun onBindViewHolder(holder: TileRowViewHolder, position: Int) {
        val row = items[position]
        holder.bind(
            row = row,
            meta = tileMetaProvider(row.tile),
            canMoveUp = position > 0,
            canMoveDown = position < items.lastIndex,
        )
    }

    override fun onBindViewHolder(
        holder: TileRowViewHolder,
        position: Int,
        payloads: MutableList<Any>,
    ) {
        if (payloads.contains(PAYLOAD_BOUNDARY)) {
            holder.bindBoundary(canMoveUp = position > 0, canMoveDown = position < items.lastIndex)
        } else {
            super.onBindViewHolder(holder, position, payloads)
        }
    }

    override fun getItemCount(): Int = items.size

    inner class TileRowViewHolder(
        private val binding: ItemTouristTileConfigBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        @SuppressLint("ClickableViewAccessibility")
        fun bind(
            row: TouristTileConfigRow,
            meta: TileMeta,
            canMoveUp: Boolean,
            canMoveDown: Boolean,
        ) {
            val context = binding.root.context
            val labelText = context.getString(meta.labelRes)
            binding.ivTileIcon.setImageResource(meta.iconRes)
            binding.tvTileLabel.text = labelText
            binding.tvTileLabel.alpha = if (row.visible) ALPHA_ENABLED else ALPHA_MUTED

            binding.switchTileVisible.setOnCheckedChangeListener(null)
            binding.switchTileVisible.isChecked = row.visible
            binding.switchTileVisible.contentDescription =
                context.getString(R.string.tourist_customize_tile_visible, labelText)
            binding.switchTileVisible.setOnCheckedChangeListener { checked ->
                if (checked != row.visible) {
                    onToggleVisible(row.tile, checked)
                }
            }

            bindBoundary(canMoveUp, canMoveDown)
            binding.btnMoveUp.setOnClickListener { onMoveTile(row.tile, MOVE_UP) }
            binding.btnMoveDown.setOnClickListener { onMoveTile(row.tile, MOVE_DOWN) }
            binding.dragHandleContainer.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    onStartDrag(this)
                }
                false
            }
        }

        fun bindBoundary(canMoveUp: Boolean, canMoveDown: Boolean) {
            binding.btnMoveUp.isEnabled = canMoveUp
            binding.btnMoveUp.alpha = if (canMoveUp) ALPHA_ENABLED else ALPHA_DISABLED
            binding.btnMoveDown.isEnabled = canMoveDown
            binding.btnMoveDown.alpha = if (canMoveDown) ALPHA_ENABLED else ALPHA_DISABLED
        }
    }

    fun createTouchHelperCallback(): ItemTouchHelper.SimpleCallback =
        object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN,
            0,
        ) {
            override fun isLongPressDragEnabled(): Boolean = false

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder,
            ): Boolean = onItemMove(viewHolder.bindingAdapterPosition, target.bindingAdapterPosition)

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                onDragFinished()
            }
        }

    private class RowDiffCallback(
        private val oldList: List<TouristTileConfigRow>,
        private val newList: List<TouristTileConfigRow>,
    ) : DiffUtil.Callback() {
        override fun getOldListSize(): Int = oldList.size
        override fun getNewListSize(): Int = newList.size
        override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
            oldList[oldPos].tile == newList[newPos].tile

        override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
            oldList[oldPos] == newList[newPos]
    }

    private companion object {
        const val PAYLOAD_BOUNDARY = "boundary"
        const val MOVE_UP = -1
        const val MOVE_DOWN = 1
        const val ALPHA_ENABLED = 1.0f
        const val ALPHA_MUTED = 0.6f
        const val ALPHA_DISABLED = 0.38f
    }
}
