package com.sza.fastmediasorter.ui.player.helpers

import android.content.res.Configuration
import android.graphics.Paint
import android.graphics.Typeface
import android.util.TypedValue
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ItemNoteChecklistRowBinding
import com.sza.fastmediasorter.domain.notes.NoteChecklistItemState
import com.sza.fastmediasorter.ui.common.showSoftInputImplicitly

internal data class NoteChecklistRowModel(
    val id: Long,
    val text: String,
    val state: NoteChecklistItemState,
    val isEditing: Boolean,
    val fontSizeSp: Float,
    val typefaceStyle: Int,
)

/**
 * ListAdapter for interactive three-state checklist items inside the notes editor (S5285).
 * Row clicks cycle PLAIN -> READY -> DONE -> PLAIN, while explicit Edit/long-press opens inline editing.
 */
internal class NoteChecklistAdapter(
    private val onCycleState: (Long) -> Unit,
    private val onStartEdit: (Long) -> Unit,
    private val onCommitEdit: (Long, String) -> Unit,
    private val onCancelEdit: () -> Unit,
    private val onDeleteItem: (Long) -> Unit,
) : ListAdapter<NoteChecklistRowModel, NoteChecklistAdapter.ViewHolder>(DIFF_CALLBACK) {

    private var activeEditor: Pair<Long, android.widget.EditText>? = null
    private var lastFocusedEditId: Long = NO_EDITING_ID

    fun readActiveEditText(): Pair<Long, String>? {
        val (id, editText) = activeEditor ?: return null
        return id to editText.text?.toString().orEmpty()
    }

    fun clearActiveEditor() {
        activeEditor = null
        lastFocusedEditId = NO_EDITING_ID
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemNoteChecklistRowBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    override fun onViewRecycled(holder: ViewHolder) {
        super.onViewRecycled(holder)
        if (activeEditor?.second === holder.binding.etChecklistItemText) {
            activeEditor = null
        }
    }

    inner class ViewHolder(
        val binding: ItemNoteChecklistRowBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        private var boundItem: NoteChecklistRowModel? = null

        init {
            binding.root.setOnClickListener {
                val item = boundItem ?: return@setOnClickListener
                if (!item.isEditing) onCycleState(item.id)
            }
            binding.root.setOnLongClickListener {
                val item = boundItem ?: return@setOnLongClickListener false
                if (!item.isEditing) {
                    onStartEdit(item.id)
                    true
                } else {
                    false
                }
            }
            binding.btnChecklistEdit.setOnClickListener {
                val item = boundItem ?: return@setOnClickListener
                if (item.isEditing) {
                    onCommitEdit(item.id, binding.etChecklistItemText.text?.toString().orEmpty())
                } else {
                    onStartEdit(item.id)
                }
            }
            binding.btnChecklistDelete.setOnClickListener {
                val item = boundItem ?: return@setOnClickListener
                onDeleteItem(item.id)
            }
            binding.etChecklistItemText.setOnEditorActionListener { _, actionId, _ ->
                val item = boundItem ?: return@setOnEditorActionListener false
                if (actionId == EditorInfo.IME_ACTION_DONE && item.isEditing) {
                    onCommitEdit(item.id, binding.etChecklistItemText.text?.toString().orEmpty())
                    true
                } else {
                    false
                }
            }
            binding.etChecklistItemText.setOnKeyListener { _, keyCode, event ->
                val item = boundItem ?: return@setOnKeyListener false
                if (event.action == KeyEvent.ACTION_DOWN && item.isEditing) {
                    handleEditKey(item.id, keyCode)
                } else {
                    false
                }
            }
        }

        private fun handleEditKey(itemId: Long, keyCode: Int): Boolean = when (keyCode) {
            KeyEvent.KEYCODE_ENTER -> {
                onCommitEdit(itemId, binding.etChecklistItemText.text?.toString().orEmpty())
                true
            }
            KeyEvent.KEYCODE_ESCAPE -> {
                onCancelEdit()
                true
            }
            else -> false
        }

        fun bind(item: NoteChecklistRowModel) {
            boundItem = item
            val context = binding.root.context
            val baseTypeface = typefaceForStyle(item.typefaceStyle)
            applyTypography(item.fontSizeSp, baseTypeface)
            bindStateAppearance(item, baseTypeface)
            bindEditState(item, context)
            binding.root.contentDescription = buildAccessibilityDescription(item)
        }

        private fun applyTypography(fontSizeSp: Float, baseTypeface: Typeface) {
            binding.tvChecklistMarker.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSizeSp)
            binding.tvChecklistItemText.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSizeSp)
            binding.etChecklistItemText.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSizeSp)
            binding.etChecklistItemText.typeface = baseTypeface
        }

        private fun bindStateAppearance(item: NoteChecklistRowModel, baseTypeface: Typeface) {
            val context = binding.root.context
            val primaryColor = resolveAttrColor(context, android.R.attr.textColorPrimary)
            val secondaryColor = resolveAttrColor(context, android.R.attr.textColorSecondary)
            val readyColor = resolveReadyAccentColor(context)

            binding.tvChecklistItemText.text = item.text
            when (item.state) {
                NoteChecklistItemState.PLAIN -> {
                    binding.tvChecklistMarker.text = MARKER_PLAIN
                    binding.tvChecklistMarker.setTextColor(primaryColor)
                    binding.tvChecklistItemText.setTextColor(primaryColor)
                    binding.tvChecklistItemText.typeface = baseTypeface
                    binding.tvChecklistItemText.paintFlags =
                        binding.tvChecklistItemText.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv()
                    binding.tvChecklistItemText.alpha = ALPHA_NORMAL
                }
                NoteChecklistItemState.READY -> {
                    binding.tvChecklistMarker.text = MARKER_READY
                    binding.tvChecklistMarker.setTextColor(readyColor)
                    binding.tvChecklistItemText.setTextColor(readyColor)
                    binding.tvChecklistItemText.typeface = Typeface.create(baseTypeface, Typeface.BOLD)
                    binding.tvChecklistItemText.paintFlags =
                        binding.tvChecklistItemText.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv()
                    binding.tvChecklistItemText.alpha = ALPHA_NORMAL
                }
                NoteChecklistItemState.DONE -> {
                    binding.tvChecklistMarker.text = MARKER_DONE
                    binding.tvChecklistMarker.setTextColor(secondaryColor)
                    binding.tvChecklistItemText.setTextColor(secondaryColor)
                    binding.tvChecklistItemText.typeface = baseTypeface
                    binding.tvChecklistItemText.paintFlags =
                        binding.tvChecklistItemText.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
                    binding.tvChecklistItemText.alpha = ALPHA_DONE
                }
            }
        }

        private fun bindEditState(item: NoteChecklistRowModel, context: android.content.Context) {
            binding.tvChecklistItemText.isVisible = !item.isEditing
            binding.etChecklistItemText.isVisible = item.isEditing
            binding.btnChecklistDelete.isVisible = item.isEditing

            if (item.isEditing) {
                activeEditor = item.id to binding.etChecklistItemText
                binding.btnChecklistEdit.setIconResource(R.drawable.ic_check)
                binding.btnChecklistEdit.contentDescription =
                    context.getString(R.string.text_editor_checklist_done_editing)
                if (binding.etChecklistItemText.text?.toString() != item.text) {
                    binding.etChecklistItemText.setText(item.text)
                    binding.etChecklistItemText.setSelection(item.text.length)
                }
                if (lastFocusedEditId != item.id) {
                    lastFocusedEditId = item.id
                    binding.etChecklistItemText.post {
                        binding.etChecklistItemText.requestFocus()
                        val imm = context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                            as? InputMethodManager
                        imm?.showSoftInputImplicitly(binding.etChecklistItemText)
                    }
                }
            } else {
                if (activeEditor?.first == item.id) activeEditor = null
                if (lastFocusedEditId == item.id) lastFocusedEditId = NO_EDITING_ID
                binding.btnChecklistEdit.setIconResource(R.drawable.ic_edit)
                binding.btnChecklistEdit.contentDescription =
                    context.getString(R.string.text_editor_checklist_edit_item)
            }
        }

        private fun buildAccessibilityDescription(item: NoteChecklistRowModel): String {
            val context = binding.root.context
            val label = item.text.ifBlank { context.getString(R.string.text_editor_checklist_item_hint) }
            val resId = when (item.state) {
                NoteChecklistItemState.PLAIN -> R.string.text_editor_checklist_state_plain
                NoteChecklistItemState.READY -> R.string.text_editor_checklist_state_ready
                NoteChecklistItemState.DONE -> R.string.text_editor_checklist_state_done
            }
            return context.getString(resId, label)
        }
    }

    private fun resolveAttrColor(context: android.content.Context, attr: Int): Int {
        val typedValue = TypedValue()
        return if (context.theme.resolveAttribute(attr, typedValue, true)) {
            if (typedValue.resourceId != 0) {
                ContextCompat.getColor(context, typedValue.resourceId)
            } else {
                typedValue.data
            }
        } else {
            ContextCompat.getColor(context, R.color.text_color_primary)
        }
    }

    private fun resolveReadyAccentColor(context: android.content.Context): Int {
        val isNight = (
            context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            ) == Configuration.UI_MODE_NIGHT_YES
        val colorRes = if (isNight) {
            R.color.color_program_accent_green_on_dark
        } else {
            R.color.color_program_accent_green
        }
        return ContextCompat.getColor(context, colorRes)
    }

    private fun typefaceForStyle(style: Int): Typeface = when (style) {
        STYLE_SERIF -> Typeface.SERIF
        STYLE_MONOSPACE -> Typeface.MONOSPACE
        else -> Typeface.SANS_SERIF
    }

    companion object {
        const val STYLE_SANS = 0
        const val STYLE_SERIF = 1
        const val STYLE_MONOSPACE = 2

        private const val NO_EDITING_ID = -1L
        private const val MARKER_PLAIN = "-"
        private const val MARKER_READY = "+"
        private const val MARKER_DONE = "\u2713"
        private const val ALPHA_NORMAL = 1.0f
        private const val ALPHA_DONE = 0.6f

        fun styleCodeFor(typeface: Typeface): Int = when (typeface) {
            Typeface.SERIF -> STYLE_SERIF
            Typeface.MONOSPACE -> STYLE_MONOSPACE
            else -> STYLE_SANS
        }

        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<NoteChecklistRowModel>() {
            override fun areItemsTheSame(
                oldItem: NoteChecklistRowModel,
                newItem: NoteChecklistRowModel,
            ): Boolean = oldItem.id == newItem.id

            override fun areContentsTheSame(
                oldItem: NoteChecklistRowModel,
                newItem: NoteChecklistRowModel,
            ): Boolean = oldItem == newItem
        }
    }
}
