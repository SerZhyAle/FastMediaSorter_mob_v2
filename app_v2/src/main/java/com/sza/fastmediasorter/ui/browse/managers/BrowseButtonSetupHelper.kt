package com.sza.fastmediasorter.ui.browse.managers

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.ImageView
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.ImageViewCompat
import androidx.core.widget.doOnTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.button.MaterialButton
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.orientation.isWideLayout
import com.sza.fastmediasorter.databinding.ActivityBrowseBinding
import com.sza.fastmediasorter.ui.browse.MediaFileAdapter
import com.sza.fastmediasorter.ui.common.showSoftInputImplicitly
import com.sza.fastmediasorter.ui.common.widget.ActionBarView
import com.sza.fastmediasorter.utils.UserActionLogger
import timber.log.Timber

/**
 * Sets up button click listeners and scroll FAB handlers for BrowseActivity.
 *
 * Extracted from BrowseActivity.setupViews() (Wave 1.5 decomposition - IV.1).
 */
class BrowseButtonSetupHelper(
    private val binding: ActivityBrowseBinding,
    private val adapter: MediaFileAdapter,
    private val scrollButtonManager: BrowseScrollButtonManager
) {

    interface ButtonCallbacks {
        fun onFilterClicked()
        fun onSearchQueryChanged(query: String)
        fun onRefreshClicked()
        fun onToggleViewClicked()
        fun onSelectAllClicked()
        fun onDeselectAllClicked()
        fun onCopyClicked()
        fun onMoveClicked()
        fun onRenameClicked()
        fun onDeleteClicked()
        fun onUndoClicked()
        fun onShareClicked()
        fun onArchiveClicked()
        fun onCompareClicked()
        fun onPlayClicked()
        fun onPlayRandomClicked()
        fun onResourceOpsClicked(anchor: android.view.View)
        fun onRetryClicked()
        fun onStopScanClicked()
        fun onCreateFolderClicked()
        fun onCreateTextNoteClicked()
        fun onCreateDrawingClicked()
        fun isAudioOnlyResource(): Boolean
        fun onMicRecordTouchDown()
        fun onMicRecordTouchUp()
        fun onMicRecordSingleTap()
    }

    fun setupAllButtons(callbacks: ButtonCallbacks) {
        binding.btnFilter.setOnClickListener {
            UserActionLogger.logButtonClick("Filter", "BrowseActivity")
            callbacks.onFilterClicked()
        }

        binding.btnSearch.setOnClickListener {
            UserActionLogger.logButtonClick("Search", "BrowseActivity")
            showSearchContainer()
        }

        binding.btnSearchClose.setOnClickListener {
            UserActionLogger.logButtonClick("SearchClose", "BrowseActivity")
            hideSearchContainer()
        }

        binding.etSearchQuery.doOnTextChanged { text, _, _, _ ->
            callbacks.onSearchQueryChanged(text?.toString().orEmpty())
        }

        binding.btnRefresh.setOnClickListener {
            UserActionLogger.logButtonClick("Refresh", "BrowseActivity")
            callbacks.onRefreshClicked()
        }

        binding.swipeRefreshLayout.setOnRefreshListener {
            UserActionLogger.logButtonClick("PullToRefresh", "BrowseActivity")
            callbacks.onRefreshClicked()
        }

        binding.swipeRefreshLayout.setColorSchemeResources(
            R.color.blue_500,
            R.color.teal_700
        )

        binding.btnStopScan.setOnClickListener {
            UserActionLogger.logButtonClick("StopScan", "BrowseActivity")
            callbacks.onStopScanClicked()
        }

        binding.btnToggleView.setOnClickListener {
            if (callbacks.isAudioOnlyResource()) return@setOnClickListener
            UserActionLogger.logButtonClick("ToggleView", "BrowseActivity")
            callbacks.onToggleViewClicked()
        }

        binding.btnSelectAll.setOnClickListener {
            UserActionLogger.logButtonClick("SelectAll", "BrowseActivity")
            callbacks.onSelectAllClicked()
        }

        binding.btnDeselectAll.setOnClickListener {
            UserActionLogger.logButtonClick("DeselectAll", "BrowseActivity")
            callbacks.onDeselectAllClicked()
        }

        setupOperationActions(callbacks)

        binding.btnPlayRandom?.setOnClickListener {
            UserActionLogger.logButtonClick("PlayRandom", "BrowseActivity - Toolbar")
            callbacks.onPlayRandomClicked()
        }

        binding.btnPlay.setOnClickListener {
            UserActionLogger.logButtonClick("Play", "BrowseActivity - Toolbar")
            callbacks.onPlayClicked()
        }

        binding.btnResourceOps?.setOnClickListener {
            UserActionLogger.logButtonClick("ResourceOps", "BrowseActivity - Toolbar")
            callbacks.onResourceOpsClicked(it)
        }

        binding.btnRetry.setOnClickListener {
            UserActionLogger.logButtonClick("Retry", "BrowseActivity")
            callbacks.onRetryClicked()
        }

        binding.btnCreateFolder?.setOnClickListener {
            UserActionLogger.logButtonClick("CreateFolder", "BrowseActivity")
            callbacks.onCreateFolderClicked()
        }

        binding.btnCreateTextFile?.setOnClickListener {
            UserActionLogger.logButtonClick("CreateTextNote", "BrowseActivity")
            callbacks.onCreateTextNoteClicked()
        }

        binding.btnCreateDrawing?.setOnClickListener {
            UserActionLogger.logButtonClick("CreateDrawing", "BrowseActivity")
            callbacks.onCreateDrawingClicked()
        }

        var micTouchDownTime = 0L
        binding.btnMicRecord?.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    micTouchDownTime = System.currentTimeMillis()
                    callbacks.onMicRecordTouchDown()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val duration = System.currentTimeMillis() - micTouchDownTime
                    callbacks.onMicRecordTouchUp()
                    if (duration < 300) callbacks.onMicRecordSingleTap()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    callbacks.onMicRecordTouchUp()
                    true
                }
                else -> false
            }
        }

        setupScrollButtons()
    }

    /**
     * S2171 ADR-1: the search row is an elevated overlay sharing layoutControls' bar position,
     * not a replacement screen - layoutSearch carries its own elevation so it draws and receives
     * touch above layoutControls. layoutControls goes INVISIBLE rather than GONE so
     * layoutResourceInfo's constraintTop_toBottomOf anchor keeps its measured height, and so the
     * covered command buttons drop out of D-pad/keyboard focus search (only VISIBLE views are
     * focus targets on Android).
     */
    private fun showSearchContainer() {
        binding.layoutControls.visibility = View.INVISIBLE
        binding.layoutSearch.visibility = View.VISIBLE
        binding.etSearchQuery.requestFocus()
        val imm = binding.root.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInputImplicitly(binding.etSearchQuery)
    }

    private fun hideSearchContainer() {
        // Clearing the text fires the doOnTextChanged listener above, which resets nameContains.
        binding.etSearchQuery.text?.clear()
        binding.layoutSearch.visibility = View.GONE
        binding.layoutControls.visibility = View.VISIBLE
        val imm = binding.root.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(binding.etSearchQuery.windowToken, 0)
    }

    /** True while the live search overlay is open. */
    fun isSearchActive(): Boolean = binding.layoutSearch.visibility == View.VISIBLE

    /**
     * Hides the soft keyboard and clears search field focus without closing the search bar or
     * clearing the query, so returning from Player keeps results visible instead of covered by IME.
     */
    fun dismissSearchKeyboard() {
        if (!isSearchActive()) return
        val context = binding.root.context
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(binding.etSearchQuery.windowToken, 0)
        (context as? Activity)?.window?.let { window ->
            WindowCompat.getInsetsController(window, binding.etSearchQuery).hide(WindowInsetsCompat.Type.ime())
        }
        if (binding.etSearchQuery.hasFocus()) {
            binding.etSearchQuery.clearFocus()
        }
    }

    /**
     * Closes the search overlay if it is open, clearing its query (S2171 §3.3: search does not
     * survive closing). Returns whether it consumed the close, so a Back/Escape handler can close
     * search first instead of navigating up.
     */
    fun closeSearchIfActive(): Boolean {
        if (!isSearchActive()) return false
        hideSearchContainer()
        return true
    }

    /**
     * S3249: the seven file operations as [ActionBarView.Action] records. The bar owns the touch
     * target, the ripple and the disabled tint, so only the callback mapping lives here.
     */
    private fun setupOperationActions(callbacks: ButtonCallbacks) {
        binding.layoutOperations.setActions(OPERATION_ACTIONS) { id ->
            when (id) {
                R.id.actionBrowseCopy -> dispatchOperation("Copy", callbacks::onCopyClicked)
                R.id.actionBrowseMove -> dispatchOperation("Move", callbacks::onMoveClicked)
                R.id.actionBrowseRename -> dispatchOperation("Rename", callbacks::onRenameClicked)
                R.id.actionBrowseDelete -> dispatchOperation("Delete", callbacks::onDeleteClicked)
                R.id.actionBrowseUndo -> dispatchOperation("Undo", callbacks::onUndoClicked)
                R.id.actionBrowseShare -> dispatchOperation("Share", callbacks::onShareClicked)
                R.id.actionBrowseArchive -> dispatchOperation("Archive", callbacks::onArchiveClicked)
                R.id.actionBrowseCompare -> dispatchOperation("Compare", callbacks::onCompareClicked)
                else -> Timber.w("Unmapped operations-bar action id=$id")
            }
        }
    }

    private fun dispatchOperation(name: String, callback: () -> Unit) {
        UserActionLogger.logButtonClick(name, "BrowseActivity - Toolbar")
        callback()
    }

    private fun setupScrollButtons() {
        binding.barScrollTop.setActions(SCROLL_TOP_ACTIONS, ::onScrollAction)
        binding.barScrollBottom.setActions(SCROLL_BOTTOM_ACTIONS, ::onScrollAction)
    }

    private fun onScrollAction(id: Int) {
        when (id) {
            R.id.actionBrowseScrollToTop -> scrollToEdge(first = true)
            R.id.actionBrowseScrollToBottom -> scrollToEdge(first = false)
            R.id.actionBrowsePageUp -> scrollByPage(forward = false)
            R.id.actionBrowsePageDown -> scrollByPage(forward = true)
            else -> Timber.w("Unmapped scroll-bar action id=$id")
        }
        scrollButtonManager.onScrollButtonClicked(adapter.itemCount)
    }

    /** GridLayoutManager is a LinearLayoutManager, so one branch covers both list and grid modes. */
    private fun scrollToEdge(first: Boolean) {
        UserActionLogger.logButtonClick(if (first) "ScrollToTop" else "ScrollToBottom", "BrowseActivity")
        val itemCount = adapter.itemCount
        if (!first && itemCount == 0) return
        val target = if (first) 0 else itemCount - 1
        when (val layoutManager = binding.rvMediaFiles.layoutManager) {
            is LinearLayoutManager -> layoutManager.scrollToPositionWithOffset(target, 0)
            else -> binding.rvMediaFiles.scrollToPosition(target)
        }
        Timber.d("Scrolled to position $target")
        scrollButtonManager.scheduleVisibilityUpdate(adapter.itemCount)
    }

    private fun scrollByPage(forward: Boolean) {
        UserActionLogger.logButtonClick(if (forward) "PageDown" else "PageUp", "BrowseActivity")
        val viewportHeight = binding.rvMediaFiles.height
        val distance = if (forward) viewportHeight else -viewportHeight
        binding.rvMediaFiles.smoothScrollBy(0, distance)
        Timber.d("Paged by $distance")
    }

    /**
     * Show or hide text labels on toolbar buttons depending on orientation, and re-apply the rest of
     * the landscape command-bar delta.
     *
     * S1549: BrowseActivity declares android:configChanges, so layout-land/activity_browse.xml is
     * inflated on a landscape cold start but never on a rotation - the wide bar has to be produced
     * here as well. Labels alone left the icon-only metrics, the bar elevation, the scroll-button
     * tints and the empty-state colours frozen at whatever the first inflation resolved.
     */
    fun updateToolbarButtonLabels(config: Configuration) {
        val isWide = config.isWideLayout()
        Timber.d("updateToolbarButtonLabels: isWide=$isWide")
        val ctx = binding.root.context
        applyCommandBarMetrics(isWide)

        if (isWide) {
            binding.btnBack.text = ctx.getString(R.string.back)
            binding.btnFilter.text = ctx.getString(R.string.filter)
            binding.btnSearch.text = ctx.getString(R.string.search)
            binding.btnRefresh.text = ctx.getString(R.string.refresh)
            binding.btnToggleView.text = ctx.getString(R.string.toggle_view_short)
            binding.btnSelectAll.text = ctx.getString(R.string.select_all_short)
            binding.btnPlay.text = ctx.getString(R.string.slideshow)
            binding.btnPlayRandom?.text = ctx.getString(R.string.play_random_short)
            binding.btnCreateFolder?.text = ctx.getString(R.string.action_create_folder)
            binding.btnCreateTextFile?.text = ctx.getString(R.string.action_create_text_file)
            binding.btnCreateDrawing?.text = ctx.getString(R.string.action_create_drawing)
        } else {
            binding.btnBack.text = null
            binding.btnFilter.text = null
            binding.btnSearch.text = null
            binding.btnRefresh.text = null
            binding.btnToggleView.text = null
            binding.btnSelectAll.text = null
            binding.btnPlay.text = null
            binding.btnPlayRandom?.text = null
            binding.btnResourceOps?.text = null
            binding.btnCreateFolder?.text = null
            binding.btnCreateTextFile?.text = null
            binding.btnCreateDrawing?.text = null
        }
    }

    /**
     * Commands that carry a label in the wide bar. btnPath stays icon-only in every variant (S1316)
     * and btnDeselectAll keeps the icon style with its own width, so both are handled apart.
     */
    private val labelledCommandButtons: List<MaterialButton>
        get() = listOfNotNull(
            binding.btnBack, binding.btnFilter, binding.btnSearch, binding.btnRefresh, binding.btnToggleView,
            binding.btnSelectAll, binding.btnCreateFolder, binding.btnCreateTextFile,
            binding.btnCreateDrawing, binding.btnResourceOps, binding.btnMicRecord,
            binding.btnPlayRandom, binding.btnPlay
        )

    /**
     * The individual attributes are written rather than the style swapped, because a View's style is
     * read once at inflation and cannot be replaced afterwards. Metric values come from qualified
     * dimens, so the resource bucket - not this code - decides which variant they belong to; only the
     * two enum-valued attributes below branch on [isWide], the same predicate that picks the bucket.
     */
    private fun applyCommandBarMetrics(isWide: Boolean) {
        val res = binding.root.resources
        val paddingStart = res.getDimensionPixelSize(R.dimen.browse_cmd_button_padding_start)
        val paddingEnd = res.getDimensionPixelSize(R.dimen.browse_cmd_button_padding_end)
        val insetVertical = res.getDimensionPixelSize(R.dimen.browse_cmd_button_inset_vertical)
        val iconPadding = res.getDimensionPixelSize(R.dimen.browse_cmd_button_icon_padding)
        val textColor = AppCompatResources.getColorStateList(binding.root.context, R.color.command_button_text)
        // A capped width breaks a long label inside a word. The wide bar needs no cap: a command that
        // does not fit moves to the overflow menu. A rotated portrait tree still carries one.
        val labelMaxWidth = if (isWide) {
            Int.MAX_VALUE
        } else {
            res.getDimensionPixelSize(R.dimen.browse_cmd_button_max_width)
        }
        labelledCommandButtons.forEach { button ->
            button.maxWidth = labelMaxWidth
            button.setPaddingRelative(paddingStart, button.paddingTop, paddingEnd, button.paddingBottom)
            button.insetTop = insetVertical
            button.insetBottom = insetVertical
            button.iconPadding = iconPadding
            button.iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            button.gravity = commandGravity(isWide)
            textColor?.let(button::setTextColor)
        }
        applyDeselectAllMetrics(isWide, paddingStart, paddingEnd)
        binding.layoutControls.elevation = res.getDimension(R.dimen.browse_controls_elevation)
        applyEmptyStateColors()
    }

    /** Labels are left-aligned in the wide bar; the icon-only bar centres its single glyph. */
    private fun commandGravity(isWide: Boolean): Int =
        if (isWide) Gravity.START or Gravity.CENTER_VERTICAL else Gravity.CENTER

    /** The only command whose declared width differs: a square cell in the wide bar, wrapped otherwise. */
    private fun applyDeselectAllMetrics(isWide: Boolean, paddingStart: Int, paddingEnd: Int) {
        val button = binding.btnDeselectAll
        button.setPaddingRelative(paddingStart, button.paddingTop, paddingEnd, button.paddingBottom)
        button.gravity = commandGravity(isWide)
        val target = if (isWide) {
            binding.root.resources.getDimensionPixelSize(R.dimen.browse_cmd_button_size)
        } else {
            ViewGroup.LayoutParams.WRAP_CONTENT
        }
        val params = button.layoutParams
        if (params.width != target) {
            params.width = target
            button.layoutParams = params
        }
    }

    private fun applyEmptyStateColors() {
        val tint = AppCompatResources.getColorStateList(binding.root.context, R.color.browse_empty_state_tint)
            ?: return
        // The empty-state icon carries no id in any layout variant, so it is reached by position.
        (binding.emptyStateView.getChildAt(0) as? ImageView)?.let { ImageViewCompat.setImageTintList(it, tint) }
        binding.tvEmptyStateMessage.setTextColor(tint)
        binding.tvEmptyStateHint.setTextColor(tint)
    }

    private companion object {
        /** Order is the bar's child order, which is also the D-pad traversal order (Rule 16). */
        val OPERATION_ACTIONS = listOf(
            ActionBarView.Action(R.id.actionBrowseCopy, R.drawable.ic_copy, R.string.copy),
            ActionBarView.Action(R.id.actionBrowseMove, R.drawable.ic_move, R.string.move),
            ActionBarView.Action(R.id.actionBrowseRename, R.drawable.ic_rename, R.string.rename),
            ActionBarView.Action(R.id.actionBrowseDelete, R.drawable.ic_delete, R.string.delete, destructive = true),
            ActionBarView.Action(R.id.actionBrowseUndo, R.drawable.ic_undo, R.string.undo),
            ActionBarView.Action(R.id.actionBrowseShare, R.drawable.ic_share, R.string.share),
            ActionBarView.Action(R.id.actionBrowseArchive, R.drawable.ic_archive, R.string.archive_files),
            ActionBarView.Action(R.id.actionBrowseCompare, R.drawable.ic_compare_photos, R.string.compare_photos),
        )

        val SCROLL_TOP_ACTIONS = listOf(
            ActionBarView.Action(
                R.id.actionBrowseScrollToTop,
                R.drawable.ic_vertical_align_top,
                R.string.scroll_to_top,
            ),
            ActionBarView.Action(R.id.actionBrowsePageUp, R.drawable.ic_double_arrow_up, R.string.scroll_page_up),
        )

        val SCROLL_BOTTOM_ACTIONS = listOf(
            ActionBarView.Action(
                R.id.actionBrowsePageDown,
                R.drawable.ic_double_arrow_down,
                R.string.scroll_page_down,
            ),
            ActionBarView.Action(
                R.id.actionBrowseScrollToBottom,
                R.drawable.ic_vertical_align_bottom,
                R.string.scroll_to_bottom,
            ),
        )
    }
}
