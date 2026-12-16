package com.sza.fastmediasorter.ui.launcher.helpers

import android.graphics.drawable.Drawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.widget.TooltipCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePaddingRelative
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ItemLauncherTaskbarAddBinding
import com.sza.fastmediasorter.databinding.ItemLauncherTaskbarIconBinding

/** One icon in a taskbar strip. [id] is what makes two entries the same item across updates. */
data class LauncherTaskbarIcon(
    val id: String,
    val label: String,
    val iconRes: Int?,
    val iconDrawable: Drawable?,
    /** Identity of [iconDrawable], since the drawable itself compares by reference. */
    val iconKey: String? = null,
    /** The pin slot this icon occupies; -1 for a recents entry, which cannot be unpinned. */
    val position: Int = -1,
)

/** A row in a taskbar strip: a real icon, or the edit-mode trailing "+" that pins one more app. */
sealed interface LauncherTaskbarRow {
    data class Icon(val icon: LauncherTaskbarIcon, val editing: Boolean) : LauncherTaskbarRow
    data object Add : LauncherTaskbarRow
}

/**
 * S0404: renders a taskbar strip (recents or pinned) - a row, or since S3523 a side-edge column. Visuals
 * arrive pre-resolved.
 *
 * Only the pinned strip turns editing on ([setEditMode]); recents instead open a context menu on long
 * press. In edit mode each pinned icon shows an unpin "X" and a trailing "+" is appended.
 */
class LauncherTaskbarIconAdapter(
    private val onIconClick: (LauncherTaskbarIcon) -> Unit,
    private val onIconLongClick: (View, LauncherTaskbarIcon) -> Boolean = { _, _ -> false },
    private val onRemoveClick: (LauncherTaskbarIcon) -> Unit = {},
    private val onAddClick: () -> Unit = {},
) : ListAdapter<LauncherTaskbarRow, RecyclerView.ViewHolder>(DIFF) {

    private var icons: List<LauncherTaskbarIcon> = emptyList()
    private var editMode: Boolean = false

    /** S3523: true while the strip runs down a side-edge column instead of across a row. */
    private var vertical: Boolean = false

    /** FMSAND-5684: dynamic icon size and spacing scaled from desktop square size; 0 uses XML dimens. */
    private var iconSizePx: Int = 0
    private var itemSpacingPx: Int = 0
    private var strongFocusFrame: Boolean = false

    /** FMSAND-5684: updates taskbar icon size and spacing and rebinds visible slots when changed. */
    fun setItemMetrics(iconSizePx: Int, itemSpacingPx: Int) {
        if (iconSizePx <= 0 || itemSpacingPx <= 0) return
        if (this.iconSizePx == iconSizePx && this.itemSpacingPx == itemSpacingPx) return
        this.iconSizePx = iconSizePx
        this.itemSpacingPx = itemSpacingPx
        if (itemCount > 0) notifyItemRangeChanged(0, itemCount)
    }

    /** FMSAND-5684: toggles high-contrast TV focus frame on taskbar slots and rebinds visible items. */
    fun setStrongFocusFrame(enabled: Boolean) {
        if (strongFocusFrame == enabled) return
        strongFocusFrame = enabled
        if (itemCount > 0) notifyItemRangeChanged(0, itemCount)
    }

    /**
     * S3523: flips the frame of every cell bound from now on. The caller replaces the layout manager right
     * after, which rebinds every visible cell, so no notify is issued here.
     */
    fun setVertical(on: Boolean) {
        vertical = on
    }

    /**
     * Replaces the strip's icons, preserving the current edit state.
     *
     * S2393: [onCommitted] runs once the new rows are on screen. A caller that has to act on the
     * strip's new length - scrolling to its last cell, say - cannot do it on return from here,
     * because ListAdapter diffs on a background thread and the adapter still reports the old count.
     */
    fun submitIcons(list: List<LauncherTaskbarIcon>, onCommitted: (() -> Unit)? = null) {
        icons = list
        rebuild(onCommitted)
    }

    /** Toggles the unpin badges and the trailing "+"; a no-op change is skipped. */
    fun setEditMode(on: Boolean) {
        if (editMode == on) return
        editMode = on
        rebuild()
    }

    private fun rebuild(onCommitted: (() -> Unit)? = null) {
        val rows = icons.map { LauncherTaskbarRow.Icon(it, editMode) }
        submitList(if (editMode) rows + LauncherTaskbarRow.Add else rows) { onCommitted?.invoke() }
    }

    override fun getItemViewType(position: Int): Int =
        if (getItem(position) is LauncherTaskbarRow.Add) VIEW_ADD else VIEW_ICON

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_ADD) {
            AddViewHolder(ItemLauncherTaskbarAddBinding.inflate(inflater, parent, false))
        } else {
            IconViewHolder(ItemLauncherTaskbarIconBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        orientFrame(holder.itemView)
        when (val row = getItem(position)) {
            is LauncherTaskbarRow.Icon -> (holder as IconViewHolder).bind(row)
            LauncherTaskbarRow.Add -> (holder as AddViewHolder).bind()
        }
    }

    /**
     * S3523: both item layouts are drawn for a row - full height, wrapped width, spacing on the sides. A
     * recycled frame may come from the other orientation, so every bind sets the frame for the current one;
     * a column cell kept at full height would fill the whole strip.
     */
    private fun orientFrame(frame: View) {
        val spacing = if (itemSpacingPx > 0) {
            itemSpacingPx
        } else {
            frame.resources.getDimensionPixelSize(R.dimen.launcher_taskbar_item_spacing)
        }
        val fgRes = if (strongFocusFrame) {
            R.drawable.focus_frame_strong_background
        } else {
            R.drawable.focus_button_background
        }
        frame.foreground = androidx.core.content.ContextCompat.getDrawable(frame.context, fgRes)
        frame.updateLayoutParams<ViewGroup.LayoutParams> {
            width = if (vertical) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
            height = if (vertical) ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT
        }
        if (vertical) {
            frame.updatePaddingRelative(start = 0, top = spacing, end = 0, bottom = spacing)
        } else {
            frame.updatePaddingRelative(start = spacing, top = 0, end = spacing, bottom = 0)
        }
    }

    private fun applyIconSize(iconView: View) {
        if (iconSizePx <= 0) return
        val params = iconView.layoutParams ?: return
        if (params.width != iconSizePx || params.height != iconSizePx) {
            params.width = iconSizePx
            params.height = iconSizePx
            iconView.layoutParams = params
        }
    }

    inner class IconViewHolder(
        private val binding: ItemLauncherTaskbarIconBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(row: LauncherTaskbarRow.Icon) {
            applyIconSize(binding.taskbarIcon)
            val item = row.icon
            if (item.iconDrawable != null) {
                binding.taskbarIcon.setImageDrawable(item.iconDrawable)
            } else if (item.iconRes != null) {
                binding.taskbarIcon.setImageResource(item.iconRes)
            }
            bindEditControls(row)
        }

        private fun bindEditControls(row: LauncherTaskbarRow.Icon) {
            val item = row.icon
            binding.taskbarUnpinBadge.isVisible = row.editing
            if (row.editing) {
                // The pinned strip has no drag or reorder gesture in edit mode, so unpinning is the
                // icon's sole action. Routing it to the whole slot (52x56 dp / 56x52 dp) keeps hit
                // bounds and focus aligned above the 48 dp touch floor (UI-SIZING rules 4 and 5).
                binding.root.setOnLongClickListener(null)
                binding.root.isLongClickable = false
                val unpinLabel = binding.root.context.getString(R.string.launcher_edit_unpin_named, item.label)
                binding.root.contentDescription = unpinLabel
                TooltipCompat.setTooltipText(binding.root, unpinLabel)
                binding.root.isClickable = true
                binding.root.setOnClickListener { onRemoveClick(item) }
            } else {
                // The strip draws no text, so the label has to reach both a screen reader and a
                // long-press tooltip or the icon is unidentifiable.
                binding.root.contentDescription = item.label
                TooltipCompat.setTooltipText(binding.root, item.label)
                binding.root.isClickable = true
                binding.root.setOnClickListener { onIconClick(item) }
                binding.root.setOnLongClickListener { onIconLongClick(it, item) }
            }
        }
    }

    inner class AddViewHolder(
        private val binding: ItemLauncherTaskbarAddBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind() {
            applyIconSize(binding.taskbarAddIcon)
            binding.root.contentDescription =
                binding.root.context.getString(R.string.launcher_edit_pin_add)
            binding.root.setOnClickListener { onAddClick() }
        }
    }

    private companion object {
        const val VIEW_ICON = 0
        const val VIEW_ADD = 1

        val DIFF = object : DiffUtil.ItemCallback<LauncherTaskbarRow>() {
            override fun areItemsTheSame(oldItem: LauncherTaskbarRow, newItem: LauncherTaskbarRow): Boolean =
                when {
                    oldItem is LauncherTaskbarRow.Icon && newItem is LauncherTaskbarRow.Icon ->
                        oldItem.icon.id == newItem.icon.id
                    oldItem is LauncherTaskbarRow.Add && newItem is LauncherTaskbarRow.Add -> true
                    else -> false
                }

            // iconDrawable is excluded: PackageManager returns a fresh instance per call and
            // Drawable uses identity equality, so comparing it would rebind the strip every time.
            // iconKey stands in for it - S1289 made resource rows drawable-backed too, so iconRes
            // alone is null on both sides and would report two different logos as the same row.
            override fun areContentsTheSame(oldItem: LauncherTaskbarRow, newItem: LauncherTaskbarRow): Boolean =
                when {
                    oldItem is LauncherTaskbarRow.Icon && newItem is LauncherTaskbarRow.Icon ->
                        oldItem.editing == newItem.editing &&
                            oldItem.icon.id == newItem.icon.id &&
                            oldItem.icon.label == newItem.icon.label &&
                            oldItem.icon.iconRes == newItem.icon.iconRes &&
                            oldItem.icon.iconKey == newItem.icon.iconKey &&
                            oldItem.icon.position == newItem.icon.position
                    else -> true
                }
        }
    }
}
