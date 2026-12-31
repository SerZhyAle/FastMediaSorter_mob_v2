package com.sza.fastmediasorter.ui.player.helpers

import android.content.Context
import android.graphics.Typeface
import android.view.inputmethod.InputMethodManager
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.notes.NoteChecklistCodec
import com.sza.fastmediasorter.domain.notes.NoteChecklistDocument
import com.sza.fastmediasorter.domain.notes.NoteChecklistItem
import com.sza.fastmediasorter.domain.notes.NoteChecklistItemState
import com.sza.fastmediasorter.ui.common.showSoftInputImplicitly

/**
 * Manages the interactive checklist surface inside [TextViewerManager]'s editor (S5285).
 * Keeps [safeViews.etTextContent] synchronized with every list mutation so dirty-tracking,
 * auto-save, save dialogs, and rotation rebinds work identically in text and list modes.
 */
internal class TextEditorChecklistManager(
    private val context: Context,
    private val safeViews: PlayerBindingSafeViews,
    private val closeFindPanel: () -> Unit,
    private val refreshTextCursorPos: () -> Unit,
) {

    var isChecklistMode: Boolean = false
        private set

    private var currentDocument = NoteChecklistDocument(items = emptyList())

    /** Buffer the current list mode was opened from; null outside list mode. */
    private var listSource: String? = null
    private var editingItemId: Long? = null
    private var nextItemId: Long = 1L
    private var fontSizeSp: Float = DEFAULT_FONT_SIZE_SP
    private var typefaceStyle: Int = NoteChecklistAdapter.STYLE_SANS

    private val adapter = NoteChecklistAdapter(
        onCycleState = ::cycleItemState,
        onStartEdit = ::startEdit,
        onCommitEdit = ::commitEdit,
        onCancelEdit = ::cancelEdit,
        onDeleteItem = ::deleteItem,
    )

    fun setupControls() {
        ensureRecyclerAttached()
        safeViews.btnEditorListMode.setOnClickListener { toggleMode() }
        safeViews.btnChecklistAddItem.setOnClickListener { addItem() }
        updateModeToggleUi()
    }

    fun onEnterEditMode(initialText: String, forceChecklistMode: Boolean? = null) {
        val active = forceChecklistMode ?: NoteChecklistCodec.isChecklistDocument(initialText)
        isChecklistMode = active
        editingItemId = null
        adapter.clearActiveEditor()
        // A re-inflate re-enters with the buffer this list mode produced; the original source must survive it.
        val keptSource = listSource?.takeIf {
            initialText == it || initialText == NoteChecklistCodec.serialize(currentDocument)
        }
        listSource = if (active) keptSource ?: initialText else null
        if (active) {
            currentDocument = NoteChecklistCodec.fromText(initialText) { allocateId() }
            renderListSurface()
        } else {
            currentDocument = NoteChecklistDocument(items = emptyList())
            adapter.submitList(emptyList())
            renderTextSurface(focusEditor = false)
        }
    }

    fun toggleMode() {
        commitPendingInlineEdit()
        if (isChecklistMode) {
            val plainText = NoteChecklistCodec.restoreText(listSource.orEmpty(), currentDocument)
            listSource = null
            isChecklistMode = false
            editingItemId = null
            adapter.clearActiveEditor()
            currentDocument = NoteChecklistDocument(items = emptyList())
            adapter.submitList(emptyList())
            syncCanonicalBuffer(plainText)
            renderTextSurface(focusEditor = true)
            refreshTextCursorPos()
        } else {
            val rawText = safeViews.etTextContent.text?.toString().orEmpty()
            listSource = rawText
            currentDocument = NoteChecklistCodec.fromText(rawText) { allocateId() }
            isChecklistMode = true
            editingItemId = null
            adapter.clearActiveEditor()
            syncCanonicalBuffer(NoteChecklistCodec.serialize(currentDocument))
            renderListSurface()
        }
    }

    fun commitPendingInlineEdit() {
        val active = if (isChecklistMode) adapter.readActiveEditText() else null
        if (active == null || editingItemId != active.first) return
        val (itemId, pendingText) = active
        editingItemId = null
        val updatedItems = currentDocument.items.map { item ->
            if (item.id == itemId) item.copy(text = pendingText.trim()) else item
        }
        currentDocument = currentDocument.copy(items = updatedItems)
        syncCanonicalBuffer(NoteChecklistCodec.serialize(currentDocument))
        submitListAndCounter()
    }

    /**
     * Read-only snapshot of the checklist text including any in-progress inline item edit,
     * without closing the inline editor or hiding the keyboard (safe during onPause).
     */
    fun captureCurrentSerializedText(): String? {
        if (!isChecklistMode) return null
        val active = adapter.readActiveEditText()
        val snapshotDoc = if (active != null && editingItemId == active.first) {
            val (itemId, pendingText) = active
            currentDocument.copy(
                items = currentDocument.items.map { item ->
                    if (item.id == itemId) item.copy(text = pendingText.trim()) else item
                },
            )
        } else {
            currentDocument
        }
        return NoteChecklistCodec.serialize(snapshotDoc)
    }

    fun applyTextAppearance(newFontSizeSp: Float, newTypeface: Typeface) {
        fontSizeSp = newFontSizeSp
        typefaceStyle = NoteChecklistAdapter.styleCodeFor(newTypeface)
        if (isChecklistMode) {
            adapter.submitList(buildRowModels())
        }
    }

    fun detachFromViews() {
        commitPendingInlineEdit()
        adapter.clearActiveEditor()
        safeViews.rvChecklistItems.adapter = null
    }

    fun onExitEditMode() {
        isChecklistMode = false
        listSource = null
        editingItemId = null
        adapter.clearActiveEditor()
        currentDocument = NoteChecklistDocument(items = emptyList())
        adapter.submitList(emptyList())
        safeViews.textChecklistContainer.isVisible = false
        updateModeToggleUi()
    }

    private fun cycleItemState(id: Long) {
        commitPendingInlineEdit()
        var nextState: NoteChecklistItemState? = null
        val updatedItems = currentDocument.items.map { item ->
            if (item.id == id) {
                item.state.next().let { next ->
                    nextState = next
                    item.copy(state = next)
                }
            } else {
                item
            }
        }
        if (nextState == null) return
        currentDocument = currentDocument.copy(items = updatedItems)
        syncCanonicalBuffer(NoteChecklistCodec.serialize(currentDocument))
        submitListAndCounter()
    }

    private fun startEdit(id: Long) {
        if (editingItemId != null && editingItemId != id) {
            commitPendingInlineEdit()
        }
        editingItemId = id
        submitListAndCounter()
    }

    private fun commitEdit(id: Long, rawText: String) {
        val updatedItems = currentDocument.items.map { item ->
            if (item.id == id) item.copy(text = rawText.trim()) else item
        }
        editingItemId = null
        adapter.clearActiveEditor()
        hideKeyboard()
        currentDocument = currentDocument.copy(items = updatedItems)
        syncCanonicalBuffer(NoteChecklistCodec.serialize(currentDocument))
        submitListAndCounter()
    }

    private fun cancelEdit() {
        editingItemId = null
        adapter.clearActiveEditor()
        hideKeyboard()
        submitListAndCounter()
    }

    private fun addItem() {
        commitPendingInlineEdit()
        val newItem = NoteChecklistItem(
            id = allocateId(),
            text = "",
            state = NoteChecklistItemState.PLAIN,
        )
        currentDocument = currentDocument.copy(items = currentDocument.items + newItem)
        editingItemId = newItem.id
        syncCanonicalBuffer(NoteChecklistCodec.serialize(currentDocument))
        submitListAndCounter()
        val targetIndex = (currentDocument.items.size - 1).coerceAtLeast(0)
        safeViews.rvChecklistItems.post {
            safeViews.rvChecklistItems.scrollToPosition(targetIndex)
        }
    }

    private fun deleteItem(id: Long) {
        if (editingItemId == id) {
            editingItemId = null
            adapter.clearActiveEditor()
            hideKeyboard()
        }
        val remaining = currentDocument.items.filterNot { it.id == id }
        val nextItems = remaining.ifEmpty {
            listOf(NoteChecklistItem(id = allocateId(), text = "", state = NoteChecklistItemState.PLAIN))
        }
        currentDocument = currentDocument.copy(items = nextItems)
        syncCanonicalBuffer(NoteChecklistCodec.serialize(currentDocument))
        submitListAndCounter()
    }

    private fun renderListSurface() {
        // detachFromViews() clears rvChecklistItems.adapter on exitEditMode(), so re-entry must reattach it.
        ensureRecyclerAttached()
        closeFindPanel()
        hideKeyboard()
        safeViews.textEditScrollView.isVisible = false
        safeViews.textChecklistContainer.isVisible = true
        updateModeToggleUi()
        submitListAndCounter()
    }

    private fun ensureRecyclerAttached() {
        val recycler = safeViews.rvChecklistItems
        if (recycler.layoutManager == null) {
            recycler.layoutManager = LinearLayoutManager(context)
        }
        if (recycler.adapter !== adapter) {
            recycler.adapter = adapter
        }
    }

    private fun renderTextSurface(focusEditor: Boolean) {
        safeViews.textChecklistContainer.isVisible = false
        safeViews.textEditScrollView.isVisible = true
        updateModeToggleUi()
        if (focusEditor) {
            safeViews.etTextContent.requestFocus()
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInputImplicitly(safeViews.etTextContent)
        }
    }

    private fun updateModeToggleUi() {
        val button = safeViews.btnEditorListMode
        button.isSelected = isChecklistMode
        if (isChecklistMode) {
            button.setIconResource(R.drawable.ic_draw_text)
            button.contentDescription = context.getString(R.string.text_editor_mode_switch_to_text)
            button.alpha = ALPHA_ACTIVE
        } else {
            button.setIconResource(R.drawable.ic_view_list)
            button.contentDescription = context.getString(R.string.text_editor_mode_switch_to_list)
            button.alpha = ALPHA_INACTIVE
        }
    }

    private fun submitListAndCounter() {
        adapter.submitList(buildRowModels())
        updateCounterLabel()
    }

    private fun updateCounterLabel() {
        if (!isChecklistMode) return
        val total = currentDocument.items.size
        val done = currentDocument.items.count { it.state == NoteChecklistItemState.DONE }
        safeViews.tvEditorCursorPos.text = context.getString(
            R.string.text_editor_checklist_counter,
            done,
            total,
        )
    }

    private fun syncCanonicalBuffer(serialized: String) {
        if (safeViews.etTextContent.text?.toString() != serialized) {
            safeViews.etTextContent.setText(serialized)
        }
    }

    private fun buildRowModels(): List<NoteChecklistRowModel> =
        currentDocument.items.map { item ->
            NoteChecklistRowModel(
                id = item.id,
                text = item.text,
                state = item.state,
                isEditing = editingItemId == item.id,
                fontSizeSp = fontSizeSp,
                typefaceStyle = typefaceStyle,
            )
        }

    private fun hideKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(safeViews.textEditContainer.windowToken, 0)
    }

    private fun allocateId(): Long {
        val id = nextItemId
        nextItemId += 1L
        return id
    }

    private companion object {
        const val DEFAULT_FONT_SIZE_SP = 14f
        const val ALPHA_ACTIVE = 1.0f
        const val ALPHA_INACTIVE = 0.75f
    }
}
