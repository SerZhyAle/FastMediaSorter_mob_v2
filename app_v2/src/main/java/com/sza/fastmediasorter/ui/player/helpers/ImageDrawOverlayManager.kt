package com.sza.fastmediasorter.ui.player.helpers

import android.app.Activity
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.drawable.LayerDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.TooltipCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.util.image.ImageSaveBlock
import com.sza.fastmediasorter.util.showBoundToHost
import com.sza.fastmediasorter.utils.applySystemBarInsetPadding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/** Manages image-player Draw Mode, including canvas overlay, toolbar binding, orientation lock, back handling, and save callbacks. */
class ImageDrawOverlayManager(
    private val activity: Activity,
    // S1549: var - the container belongs to the host layout, so a host that re-inflates re-points it
    // (see [rebindLayoutRoot]) instead of recreating this manager, which holds the unsaved drawing.
    private var imageContainer: ViewGroup,
    // S0162 ADR-4: restore rotation manager state on draw-mode exit (not unconditional UNSPECIFIED)
    private val screenRotationManager: ScreenRotationManager? = null,
    private val hasAccelerometer: Boolean = false,
    // S0192 Phase 05 - Keep export dependency, used by the overflow menu.
    private val keepExportHelper: DrawKeepExportHelper
) {

    enum class DrawTool { BRUSH, RECTANGLE, OVAL, ERASER, TEXT, CROP }

    // S0192 Phase 05 - DrawColor enum dropped (old toolbar bindings removed).
    // Live state is the ARGB Int `selectedColorArgb`.

    /**
     * S0192 Phase 01 - per-action drawing primitives.
     *
     * Replay model: the canvas is rebuilt on every onDraw by iterating this list.
     * Eraser is encoded as a Stroke whose color == Color.TRANSPARENT; the replay
     * step recognises this and applies PorterDuff.Mode.CLEAR.
     *
     * cachedPath (Stroke only) is compiled lazily on first replay and reused to
     * avoid GC churn during long sessions (Antigravity §9.1). ACTION_MOVE and
     * ACTION_UP extend it in place with each new point instead of invalidating it.
     */
    sealed class DrawAction {
        data class Stroke(
            val points: MutableList<android.graphics.PointF>,
            val color: Int,
            val width: Float,
            var cachedPath: android.graphics.Path? = null
        ) : DrawAction()

        data class ShapeRect(
            val left: Float,
            val top: Float,
            val right: Float,
            val bottom: Float,
            val color: Int,
            val width: Float
        ) : DrawAction()

        // S0192 Phase 03 - Oval and Text variants.
        data class ShapeOval(
            val left: Float,
            val top: Float,
            val right: Float,
            val bottom: Float,
            val color: Int,
            val width: Float
        ) : DrawAction()

        data class TextEntry(
            val x: Float,
            val y: Float,
            val text: String,
            val color: Int,
            val textSizePx: Float
        ) : DrawAction()
    }

    interface DrawOverlaySaveCallback {
        fun onSaveRequested(overlayBitmap: Bitmap, filename: String)
    }

    interface DrawOverlayActionCallback {
        fun onSaveRequested(overlayBitmap: Bitmap)
        fun onSaveAndCloseRequested(overlayBitmap: Bitmap)
        fun onSaveAndShareRequested(overlayBitmap: Bitmap)
        fun onShareRequested(overlayBitmap: Bitmap)
        fun onCancelRequested()
        fun onDeleteRequested()

        /** True when cancelling this session removes the file itself, as for a staged new drawing. */
        fun discardDeletesFile(): Boolean = false

        /** False, once the host has told the user why, when it no longer shows the session's file. */
        fun isSessionFileShown(): Boolean = true
    }

    var isDrawModeActive: Boolean = false
        private set

    var selectedTool: DrawTool = DrawTool.BRUSH

    // S0192 Phase 02 - live state is an ARGB Int sourced from prefs at enterDrawMode.
    var selectedColorArgb: Int = 0xFFE53935.toInt() // Red default

    var saveCallback: DrawOverlaySaveCallback? = null
    var actionCallback: DrawOverlayActionCallback? = null

    // S0679 - draw-editor crop apply seam; the host (player / standalone) wires this to the compositor.
    var cropApplyCallback: ((normalizedRect: android.graphics.RectF, viewW: Int, viewH: Int) -> Unit)? = null
    var editModeCallback: ((com.sza.fastmediasorter.ui.player.state.PlayerImageEditMode) -> Unit)? = null

    /**
     * S0192 Phase 05 - supplied by the host activity. Returns the bitmap of the
     * currently displayed image (used by the Keep export pipeline and, in
     * Phase 06, by the in-place save flow).
     */
    var baseBitmapProvider: () -> Bitmap? = { null }

    private var drawCanvasView: DrawCanvasView? = null
    private var drawCropOverlayController: DrawCropOverlayController? = null
    private var toolbarRoot: View? = null
    private var toolbarLayoutListener: View.OnLayoutChangeListener? = null
    private var saveBlockBanner: TextView? = null
    private var currentSaveBlock: ImageSaveBlock? = null
    private var saveBlockJob: Job? = null
    private val cleanToolbarColor = 0xCC000000.toInt()
    private val dirtyToolbarColor = 0xCC6B2C00.toInt()

    // Reference to current file for filename templating (set before enterDrawMode)
    var currentFile: MediaFile? = null

    /**
     * Resolves up front why overwriting [MediaFile] in place is blocked, or null when allowed
     * (contract IMAGE-EDITOR 0.1 rule 4). Hosts may override for staged drawings or standalone saves.
     */
    var saveBlockResolver: (suspend (MediaFile) -> ImageSaveBlock?) = { file ->
        DrawSaveReplaceability.blockFor(file.path, file.name)
    }

    // ── State machine ──────────────────────────────────────────────────────

    /** Grows with every entry into the editor; what is cached for one session is stale in the next. */
    var sessionId = 0
        private set

    fun enterDrawMode() {
        sessionId++
        if (isDrawModeActive) return
        isDrawModeActive = true
        // S0192 Phase 02 - restore last used color from persistent prefs
        selectedColorArgb = DrawEditorPrefs.getLastColor(activity)
        editModeCallback?.invoke(com.sza.fastmediasorter.ui.player.state.PlayerImageEditMode.DRAW)

        val canvas = DrawCanvasView(activity)
        drawCanvasView = canvas
        imageContainer.addView(
            canvas,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        imageContainer.requestDisallowInterceptTouchEvent(true)

        drawCropOverlayController = DrawCropOverlayController(activity, imageContainer)

        // ADR-4: no rotation inside Draw Mode.
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED

        toolbarRoot?.visibility = View.VISIBLE
        // S1648: deferred from bindToolbar - by this point the same preferences file has already been
        // read for the last colour above, so the swatch costs nothing extra, and the overlay is only
        // now becoming visible.
        toolbarRoot?.findViewById<View>(com.sza.fastmediasorter.R.id.color_custom)
            ?.applySwatchTint(DrawEditorPrefs.getCustomColor(activity))
        canvas.markClean()
        updateToolbarDirtyState()
        applySaveBlock(null)
        refreshSaveBlock()
    }

    /** Re-evaluates up-front overwrite replaceability for [currentFile] on IO while draw mode is active. */
    fun refreshSaveBlock() {
        saveBlockJob?.cancel()
        saveBlockJob = null
        if (!isDrawModeActive) return
        val file = currentFile
        if (file == null) {
            applySaveBlock(null)
        } else {
            val checkSession = sessionId
            val owner = activity as? LifecycleOwner ?: return
            saveBlockJob = owner.lifecycleScope.launch {
                val block = withContext(Dispatchers.IO) { saveBlockResolver(file) }
                if (isDrawModeActive && sessionId == checkSession && currentFile?.path == file.path) {
                    applySaveBlock(block)
                }
            }
        }
    }

    /** Applies [block] to Save controls and the reason banner; null re-enables Save and hides the banner. */
    fun applySaveBlock(block: ImageSaveBlock?) {
        currentSaveBlock = block
        applySaveBlockToToolbar()
        applySaveBlockBanner()
    }

    fun exitDrawMode(save: Boolean) {
        if (!isDrawModeActive && save) return

        if (save) {
            val overlay = drawCanvasView?.getBitmap() ?: run {
                isDrawModeActive = false
                cleanupCanvas()
                return
            }
            handleSaveRequest(overlay)
            // Draw Mode stays active until the save dialog is dismissed or confirmed
            return
        }

        isDrawModeActive = false
        cleanupCanvas()
    }

    private fun handleSaveRequest(overlayBitmap: Bitmap) {
        promptSaveAs { filename -> saveCallback?.onSaveRequested(overlayBitmap, filename) }
    }

    /** Asks for the name of a new copy, offering the derived draw name in a format the editor can write. */
    fun promptSaveAs(onNamed: (String) -> Unit) {
        val originalName = currentFile?.name ?: "image.jpg"
        val dotIndex = originalName.lastIndexOf('.')
        val baseName = if (dotIndex > 0) originalName.substring(0, dotIndex) else originalName
        val extension = DrawImageFormat.targetFor(originalName).fileName.substringAfterLast('.')
        val defaultFilename = ImageEditorFileNamer.buildName(baseName, extension, ImageEditorFileNamer.DRAW)

        val editText = EditText(activity).apply {
            setText(defaultFilename)
            hint = activity.getString(R.string.draw_overlay_filename_hint)
            setSingleLine(true)
        }
        // setView() adds no insets of its own, so the field would sit flush against the dialog edge.
        val padding = activity.resources.getDimensionPixelSize(R.dimen.dialog_padding_large)
        val content = FrameLayout(activity).apply {
            setPadding(padding, padding / 2, padding, 0)
            addView(editText)
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.draw_overflow_save_new)
            .setView(content)
            .setPositiveButton(R.string.ok) { _, _ ->
                val confirmedFilename = editText.text?.toString()?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: defaultFilename
                onNamed(confirmedFilename)
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundToHost(activity)
    }

    private fun cleanupCanvas() {
        saveBlockJob?.cancel()
        saveBlockJob = null
        currentSaveBlock = null
        saveBlockBanner?.let { (it.parent as? ViewGroup)?.removeView(it) }
        saveBlockBanner = null
        drawCropOverlayController?.hide()
        drawCropOverlayController = null
        drawCanvasView?.let { imageContainer.removeView(it) }
        drawCanvasView = null
        imageContainer.requestDisallowInterceptTouchEvent(false)
        // S0162 ADR-4: restore rotation manager state instead of unconditional UNSPECIFIED
        if (screenRotationManager != null) {
            screenRotationManager.reapply(activity, hasAccelerometer)
        } else {
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        applySaveBlockToToolbar()
        toolbarRoot?.visibility = View.GONE
        editModeCallback?.invoke(com.sza.fastmediasorter.ui.player.state.PlayerImageEditMode.NONE)
    }

    fun getOverlayBitmap(): Bitmap? = drawCanvasView?.getBitmap()

    // S0679 - host calls this after swapping to the cropped base so the crop stays undoable (ADR-4)
    // until the next annotation. [restoreBase] reverts the host's displayed image on undo,
    // [reapplyBase] swaps the cropped one back in on redo.
    fun beginCropUndo(restoreBase: () -> Unit, reapplyBase: () -> Unit) {
        drawCanvasView?.beginCropUndo(restoreBase, reapplyBase)
    }

    // ── Back press ─────────────────────────────────────────────────────────

    /**
     * Returns true if Draw Mode was active and took the press (cancelled, or asked about unsaved
     * changes); false otherwise. Caller must check this before its own back-navigation logic.
     */
    fun handleBackPress(): Boolean {
        if (!isDrawModeActive) return false
        if (drawCropOverlayController?.isShown == true) {
            drawCropOverlayController?.hide()
            if (selectedTool == DrawTool.CROP) {
                selectedTool = DrawTool.BRUSH
                toolbarRoot?.let { updateToolbarSelection(it) }
            }
            return true
        }
        requestClose()
        return true
    }

    // IMAGE-EDITOR rule 3: a session that differs from its last save closes only through an explicit choice.
    private fun requestClose() {
        val canvas = drawCanvasView
        if (canvas == null || !canvas.hasUnsavedChanges()) {
            cancelSession()
            return
        }
        val saveBlocked = currentSaveBlock != null
        DrawUnsavedCloseDialog.show(
            activity = activity,
            deletesFile = actionCallback?.discardDeletesFile() == true,
            saveBlocked = saveBlocked,
            onSave = {
                val overlay = canvas.getBitmap()
                if (saveBlocked) {
                    handleSaveRequest(overlay)
                } else {
                    actionCallback?.onSaveAndCloseRequested(overlay)
                }
            },
            onDiscard = ::cancelSession,
        )
    }

    private fun cancelSession() {
        actionCallback?.onCancelRequested() ?: exitDrawMode(save = false)
    }

    // ── Toolbar binding (Phase 05) ─────────────────────────────────────────

    /**
     * S0192 Phase 05 - toolbar v2 wiring.
     *
     * Layout contract (portrait + landscape mirror each other):
     *   btn_draw_tool_selector - opens R.menu.menu_draw_tool_selector
     *   color_black / color_white / color_red / color_custom - 4 swatches
     *   btn_draw_save / btn_draw_save_close / btn_draw_close - direct session
     *       actions from S0191; "Save & send" and "Share" moved to the overflow
     *       menu so the strip stays narrow on phones (see menu_draw_overflow).
     *   btn_draw_overflow - opens R.menu.menu_draw_overflow (Save as.. / Undo last /
     *       Undo all / Settings / Send to Google Keep)
     */
    /**
     * S1549: move an active draw session into a re-inflated hierarchy. The [DrawCanvasView] holds
     * every unsaved stroke, so it is detached and re-attached rather than re-created; the crop
     * overlay is transient and is dismissed instead. [bindToolbar] re-registers the toolbar.
     */
    fun rebindLayoutRoot(newImageContainer: ViewGroup, newToolbarRoot: View) {
        drawCropOverlayController?.hide()
        val canvas = drawCanvasView
        if (canvas != null) {
            imageContainer.removeView(canvas)
        }
        val banner = saveBlockBanner
        if (banner != null) {
            (banner.parent as? ViewGroup)?.removeView(banner)
        }
        imageContainer = newImageContainer
        if (canvas != null) {
            imageContainer.addView(
                canvas,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            imageContainer.requestDisallowInterceptTouchEvent(true)
            drawCropOverlayController = DrawCropOverlayController(activity, imageContainer)
        }
        bindToolbar(newToolbarRoot)
        toolbarRoot?.visibility = if (isDrawModeActive) View.VISIBLE else View.GONE
        if (isDrawModeActive) {
            applySaveBlockToToolbar()
            applySaveBlockBanner()
        }
    }

    fun bindToolbar(root: View) {
        toolbarLayoutListener?.let { oldListener ->
            toolbarRoot?.removeOnLayoutChangeListener(oldListener)
        }
        toolbarRoot = root
        val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            syncBannerRailMargin()
        }
        toolbarLayoutListener = layoutListener
        root.addOnLayoutChangeListener(layoutListener)

        // S0368: keep the draw toolbar inside the system-bar / display-cutout safe area.
        // Adds maxOf(systemBars, cutout) on top of the existing 8dp base padding; bottom
        // matters in portrait (nav bar), left/right in landscape (cutout / gesture rail).
        root.applySystemBarInsetPadding()

        // ── Tool selector ────────────────────────────────────────────────
        val selectorBtn = root.findViewById<android.widget.ImageButton>(
            com.sza.fastmediasorter.R.id.btn_draw_tool_selector
        )
        selectorBtn?.setImageResource(iconForTool(selectedTool))
        selectorBtn?.setOnClickListener { anchor ->
            android.widget.PopupMenu(activity, anchor).apply {
                menuInflater.inflate(com.sza.fastmediasorter.R.menu.menu_draw_tool_selector, menu)
                setOnMenuItemClickListener { item ->
                    val tool = when (item.itemId) {
                        com.sza.fastmediasorter.R.id.draw_tool_brush -> DrawTool.BRUSH
                        com.sza.fastmediasorter.R.id.draw_tool_rect -> DrawTool.RECTANGLE
                        com.sza.fastmediasorter.R.id.draw_tool_oval -> DrawTool.OVAL
                        com.sza.fastmediasorter.R.id.draw_tool_eraser -> DrawTool.ERASER
                        com.sza.fastmediasorter.R.id.draw_tool_text -> DrawTool.TEXT
                        com.sza.fastmediasorter.R.id.draw_tool_crop -> DrawTool.CROP
                        else -> return@setOnMenuItemClickListener false
                    }
                    val previousTool = selectedTool
                    selectedTool = tool
                    selectorBtn.setImageResource(iconForTool(tool))
                    if (tool == DrawTool.CROP) {
                        drawCropOverlayController?.show(
                            onConfirm = { rect, viewW, viewH ->
                                cropApplyCallback?.invoke(rect, viewW, viewH)
                                // Resume drawing on the cropped result with the prior tool.
                                selectedTool = if (previousTool == DrawTool.CROP) DrawTool.BRUSH else previousTool
                                selectorBtn.setImageResource(iconForTool(selectedTool))
                            },
                            onCancel = {
                                // Cancelled crop restores the tool active before crop was picked.
                                selectedTool = if (previousTool == DrawTool.CROP) DrawTool.BRUSH else previousTool
                                selectorBtn.setImageResource(iconForTool(selectedTool))
                            }
                        )
                    } else {
                        drawCropOverlayController?.hide()
                    }
                    true
                }
                show()
            }
        }

        // ── 4 colour swatches ────────────────────────────────────────────
        val fixedSwatches = mapOf(
            com.sza.fastmediasorter.R.id.color_black to 0xFF000000.toInt(),
            com.sza.fastmediasorter.R.id.color_white to 0xFFFFFFFF.toInt(),
            com.sza.fastmediasorter.R.id.color_red to 0xFFE53935.toInt()
        )
        fixedSwatches.forEach { (id, argb) ->
            root.findViewById<View>(id)?.apply {
                applySwatchTint(argb)
                setOnClickListener { setActiveColor(argb) }
            }
        }
        val customSwatch = root.findViewById<View>(com.sza.fastmediasorter.R.id.color_custom)
        customSwatch?.apply {
            // S1648: the tint is applied in enterDrawMode instead of here. bindToolbar runs
            // unconditionally from PlayerActivity.onCreate, including when a video is opened and the
            // draw overlay is never shown, and reading the custom colour there was the first touch of
            // this preferences file - a blocking disk read of ~73 ms on the player's hot open path.
            setOnClickListener {
                DrawColorGridDialog(
                    activity = activity,
                    initialColor = DrawEditorPrefs.getCustomColor(activity)
                ) { picked ->
                    DrawEditorPrefs.setCustomColor(activity, picked)
                    applySwatchTint(picked)
                    setActiveColor(picked)
                }.show()
            }
        }

        root.findViewById<ImageButton>(R.id.btn_draw_save)
            ?.setOnClickListener {
                if (currentSaveBlock != null) return@setOnClickListener
                val overlay = drawCanvasView?.getBitmap() ?: return@setOnClickListener
                actionCallback?.onSaveRequested(overlay)
            }
        root.findViewById<ImageButton>(R.id.btn_draw_save_close)
            ?.setOnClickListener {
                if (currentSaveBlock != null) return@setOnClickListener
                val overlay = drawCanvasView?.getBitmap() ?: return@setOnClickListener
                actionCallback?.onSaveAndCloseRequested(overlay)
            }

        // ── Close button (X) ─────────────────────────────────────────────
        root.findViewById<android.widget.ImageButton>(com.sza.fastmediasorter.R.id.btn_draw_close)
            ?.setOnClickListener { requestClose() }

        // ── Overflow menu (⋮) ────────────────────────────────────────────
        val overflowBtn = root.findViewById<android.widget.ImageButton>(
            com.sza.fastmediasorter.R.id.btn_draw_overflow
        )
        overflowBtn?.setOnClickListener { anchor ->
            android.widget.PopupMenu(activity, anchor).apply {
                menuInflater.inflate(com.sza.fastmediasorter.R.menu.menu_draw_overflow, menu)
                val canUndo = drawCanvasView?.canUndo() == true
                menu.findItem(com.sza.fastmediasorter.R.id.draw_overflow_undo_last)
                    ?.isEnabled = canUndo
                menu.findItem(com.sza.fastmediasorter.R.id.draw_overflow_redo)
                    ?.isEnabled = drawCanvasView?.canRedo() == true
                menu.findItem(com.sza.fastmediasorter.R.id.draw_overflow_undo_all)
                    ?.isEnabled = canUndo
                // S0360: "Delete file" only when a source file is open.
                menu.findItem(com.sza.fastmediasorter.R.id.draw_overflow_delete_file)
                    ?.isVisible = currentFile != null
                setOnMenuItemClickListener { item ->
                    when (item.itemId) {
                        com.sza.fastmediasorter.R.id.draw_overflow_save_new -> {
                            val overlay = drawCanvasView?.getBitmap()
                                ?: return@setOnMenuItemClickListener true
                            handleSaveRequest(overlay)
                            true
                        }
                        com.sza.fastmediasorter.R.id.draw_overflow_undo_last -> {
                            drawCanvasView?.undoLast()
                            true
                        }
                        com.sza.fastmediasorter.R.id.draw_overflow_redo -> {
                            drawCanvasView?.redo()
                            true
                        }
                        com.sza.fastmediasorter.R.id.draw_overflow_undo_all -> {
                            drawCanvasView?.undoAll()
                            true
                        }
                        com.sza.fastmediasorter.R.id.draw_overflow_settings -> {
                            DrawSettingsDialog(activity).show()
                            true
                        }
                        com.sza.fastmediasorter.R.id.draw_overflow_send_to -> {
                            // Send to composes here, past the host's save path, so it asks the host itself.
                            if (actionCallback?.isSessionFileShown() != false) launchSendTo()
                            true
                        }
                        com.sza.fastmediasorter.R.id.draw_overflow_delete_file -> {
                            actionCallback?.onDeleteRequested()
                            true
                        }
                        else -> false
                    }
                }
                show()
            }
        }

        updateToolbarSelection(root)
        updateToolbarDirtyState()
        applySaveBlockToToolbar()
    }

    /**
     * S0192 Phase 05 - retained for binary compatibility with older PlayerDrawingSaveHelper
     * call sites. The Save & send / Share buttons no longer live on the toolbar (moved to
     * the overflow menu), so toggling visibility on the toolbar is a no-op now. Kept as a
     * no-op so removing the helper call can happen in a separate change.
     */
    @Suppress("UNUSED_PARAMETER")
    fun setShareActionsVisible(visible: Boolean) {
        // no-op: share actions live in R.menu.menu_draw_overflow now.
    }

    fun markCurrentStateSaved() {
        drawCanvasView?.markClean()
    }

    /**
     * S0459: route the composited drawing into the unified «Send to..» menu. Merges base + overlay
     * via [keepExportHelper], then hands the resulting image Uri to [SendToMenuManager], which gates
     * and dispatches the receivers (Keep/Lens/messengers/..). Failures show the save-failed toast.
     */
    private fun launchSendTo() {
        val baseBitmap = baseBitmapProvider() ?: run {
            android.widget.Toast.makeText(
                activity,
                R.string.draw_overlay_save_failed,
                android.widget.Toast.LENGTH_SHORT
            ).show()
            return
        }
        val overlay = drawCanvasView?.getBitmap() ?: return
        val host = activity as? androidx.fragment.app.FragmentActivity ?: return
        val owner = activity as? LifecycleOwner ?: return
        owner.lifecycleScope.launch {
            val uri = keepExportHelper.prepareMergedImageUri(activity, baseBitmap, overlay)
                .getOrElse { error ->
                    Timber.e(error, "Draw send-to: merge failed")
                    withContext(Dispatchers.Main) {
                        android.widget.Toast.makeText(
                            activity,
                            R.string.draw_overlay_save_failed,
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                    return@launch
                }
            val entryPoint = dagger.hilt.android.EntryPointAccessors.fromApplication(
                activity.applicationContext,
                SendToEntryPoint::class.java
            )
            val settings = entryPoint.settingsRepository().getSettings().first()
            val content = com.sza.fastmediasorter.core.share.ShareableContent(
                uris = listOf(uri),
                mime = "image/jpeg",
                mediaType = com.sza.fastmediasorter.domain.model.MediaType.IMAGE,
                displayName = currentFile?.name ?: "drawing.jpg",
            )
            entryPoint.sendToMenuManager().show(host, content, settings)
        }
    }

    // S0459: app-scoped accessors for the unified send-to menu + settings, reached from this
    // manually-built (non-Hilt) manager via the application's SingletonComponent.
    @dagger.hilt.EntryPoint
    @dagger.hilt.InstallIn(dagger.hilt.components.SingletonComponent::class)
    internal interface SendToEntryPoint {
        fun sendToMenuManager(): com.sza.fastmediasorter.ui.share.SendToMenuManager
        fun settingsRepository(): com.sza.fastmediasorter.domain.repository.SettingsRepository
    }

    private fun iconForTool(tool: DrawTool): Int = when (tool) {
        DrawTool.BRUSH -> com.sza.fastmediasorter.R.drawable.ic_send_note_brush
        DrawTool.RECTANGLE -> com.sza.fastmediasorter.R.drawable.ic_draw_rect
        DrawTool.OVAL -> com.sza.fastmediasorter.R.drawable.ic_draw_oval
        DrawTool.ERASER -> com.sza.fastmediasorter.R.drawable.ic_eraser
        DrawTool.TEXT -> com.sza.fastmediasorter.R.drawable.ic_draw_text
        DrawTool.CROP -> com.sza.fastmediasorter.R.drawable.ic_crop
    }

    /**
     * S4961 - colour the swatch's fill layer only. The swatch drawable is a
     * layer-list with a white selection ring and disc outline; a whole-background
     * tint recolours those with the swatch colour too, which is how the
     * black swatch vanished into the grey toolbar. mutate() first: the four
     * swatches share the drawable's ConstantState, so an unmutated tint would
     * leak the last colour onto every swatch.
     */
    private fun View.applySwatchTint(argb: Int) {
        backgroundTintList = null
        (background?.mutate() as? LayerDrawable)
            ?.findDrawableByLayerId(R.id.draw_swatch_fill)
            ?.setTint(argb)
    }

    private fun updateToolbarSelection(root: View) {
        // Update tool selector icon to match active tool
        root.findViewById<android.widget.ImageButton>(com.sza.fastmediasorter.R.id.btn_draw_tool_selector)
            ?.setImageResource(iconForTool(selectedTool))

        // Mark active swatch via state_selected (the selector drawable renders the ring)
        val swatchPairs = listOf(
            com.sza.fastmediasorter.R.id.color_black to 0xFF000000.toInt(),
            com.sza.fastmediasorter.R.id.color_white to 0xFFFFFFFF.toInt(),
            com.sza.fastmediasorter.R.id.color_red to 0xFFE53935.toInt()
        )
        var matched = false
        swatchPairs.forEach { (id, argb) ->
            val isActive = (argb == selectedColorArgb)
            if (isActive) matched = true
            root.findViewById<View>(id)?.isSelected = isActive
        }
        // The custom swatch is selected when no fixed swatch matches the active colour
        root.findViewById<View>(com.sza.fastmediasorter.R.id.color_custom)?.isSelected = !matched
    }

    /**
     * S0192 Phase 02 - single entry point for any "user picked a color" event.
     * Persists the choice and refreshes the toolbar selection ring.
     */
    private fun setActiveColor(argb: Int) {
        selectedColorArgb = argb
        DrawEditorPrefs.setLastColor(activity, argb)
        toolbarRoot?.let { updateToolbarSelection(it) }
    }

    private fun updateToolbarDirtyState() {
        toolbarRoot?.setBackgroundColor(
            if (drawCanvasView?.hasUnsavedChanges() == true) dirtyToolbarColor else cleanToolbarColor
        )
    }

    private fun applySaveBlockToToolbar() {
        val root = toolbarRoot ?: return
        val block = currentSaveBlock
        val enabled = block == null
        val reasonText = block?.let { activity.getString(it.reason) }
        val buttons = listOf(
            R.id.btn_draw_save to R.string.text_editor_action_save,
            R.id.btn_draw_save_close to R.string.text_editor_action_save_close,
        )
        buttons.forEach { (buttonId, labelRes) ->
            val button = root.findViewById<ImageButton>(buttonId) ?: return@forEach
            button.isEnabled = enabled
            button.alpha = if (enabled) ENABLED_BUTTON_ALPHA else DISABLED_BUTTON_ALPHA
            val baseLabel = activity.getString(labelRes)
            button.contentDescription = if (reasonText != null) "$baseLabel: $reasonText" else baseLabel
            TooltipCompat.setTooltipText(button, reasonText ?: baseLabel)
        }
    }

    private fun applySaveBlockBanner() {
        val block = currentSaveBlock
        if (block == null || !isDrawModeActive) {
            saveBlockBanner?.visibility = View.GONE
            return
        }
        val banner = saveBlockBanner ?: createSaveBlockBanner().also { saveBlockBanner = it }
        if (banner.parent !== imageContainer) {
            (banner.parent as? ViewGroup)?.removeView(banner)
            imageContainer.addView(banner, buildBannerLayoutParams())
        }
        banner.setText(block.reason)
        banner.visibility = View.VISIBLE
        syncBannerRailMargin()
    }

    private fun createSaveBlockBanner(): TextView {
        val density = activity.resources.displayMetrics.density
        val hPad = (BANNER_HORIZONTAL_PADDING_DP * density).toInt()
        val vPad = (BANNER_VERTICAL_PADDING_DP * density).toInt()
        return TextView(activity).apply {
            id = R.id.tv_draw_save_block
            setBackgroundColor(ContextCompat.getColor(activity, R.color.draw_overlay_toolbar_background))
            setTextColor(ContextCompat.getColor(activity, R.color.white))
            setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                activity.resources.getDimension(R.dimen.layout_text_size_small),
            )
            maxLines = SAVE_BLOCK_BANNER_MAX_LINES
            ellipsize = TextUtils.TruncateAt.END
            setPadding(hPad, vPad, hPad, vPad)
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            applySystemBarInsetPadding(applyBottom = false)
        }
    }

    private fun buildBannerLayoutParams(): ViewGroup.LayoutParams =
        FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP,
        )

    private fun syncBannerRailMargin() {
        val banner = saveBlockBanner ?: return
        val params = banner.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val isVerticalRail = (toolbarRoot as? LinearLayout)?.orientation == LinearLayout.VERTICAL
        val endMargin = if (isVerticalRail) toolbarRoot?.width ?: 0 else 0
        if (params.marginEnd != endMargin) {
            params.marginEnd = endMargin
            banner.layoutParams = params
        }
    }

    private companion object {
        const val DISABLED_BUTTON_ALPHA = 0.38f
        const val ENABLED_BUTTON_ALPHA = 1.0f
        const val SAVE_BLOCK_BANNER_MAX_LINES = 2
        const val BANNER_HORIZONTAL_PADDING_DP = 12
        const val BANNER_VERTICAL_PADDING_DP = 6
    }

    // ── Inner canvas view ──────────────────────────────────────────────────

    private inner class DrawCanvasView(context: android.content.Context) :
        View(context) {

        // S0192 Phase 01 - action-list replay model. The single accumulator bitmap
        // is gone: every stroke/shape lives in `history` and is replayed on each
        // onDraw. Off-screen rendering is needed only at export time (getBitmap).
        private val history = DrawHistory<DrawAction>()

        // Tracking for rectangle preview during drag
        private var startX: Float = 0f
        private var startY: Float = 0f
        private var currentX: Float = 0f
        private var currentY: Float = 0f

        private var isPointerDown = false

        // Read once per gesture: onDraw runs on every frame of a shape drag.
        private var previewBrushWidth = 0f

        // Reference to the currently in-progress brush/eraser stroke so MOVE
        // events can append points to the same DrawAction.Stroke entry.
        private var currentStroke: DrawAction.Stroke? = null

        private val paint = android.graphics.Paint().apply {
            isAntiAlias = true
            style = android.graphics.Paint.Style.STROKE
            strokeCap = android.graphics.Paint.Cap.ROUND
            strokeJoin = android.graphics.Paint.Join.ROUND
        }

        private val clearXfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.CLEAR)

        private val previewPaint = android.graphics.Paint().apply {
            isAntiAlias = true
            style = android.graphics.Paint.Style.STROKE
            strokeCap = android.graphics.Paint.Cap.ROUND
        }

        init {
            // On a hardware-accelerated canvas PorterDuff.Mode.CLEAR paints opaque
            // black instead of clearing to transparent, so the eraser would "draw
            // black" on screen. A software layer gives the view a real alpha buffer
            // where CLEAR truly removes the stroke pixels; the transparent result
            // then composites over the base image, matching getBitmap() export.
            setLayerType(LAYER_TYPE_SOFTWARE, null)
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            // The view background is transparent and the view runs on a software
            // layer (see init), so PorterDuff.Mode.CLEAR strokes clear replayed
            // pixels to transparent rather than punching opaque black through the
            // base image beneath (Antigravity §9.1).
            replay(canvas)

            // Live preview during RECTANGLE / OVAL drag (commit happens on ACTION_UP)
            if (selectedTool == DrawTool.RECTANGLE && isPointerDown) {
                previewPaint.color = selectedColorArgb
                previewPaint.strokeWidth = previewBrushWidth
                canvas.drawRect(startX, startY, currentX, currentY, previewPaint)
            }
            if (selectedTool == DrawTool.OVAL && isPointerDown) {
                previewPaint.color = selectedColorArgb
                previewPaint.strokeWidth = previewBrushWidth
                canvas.drawOval(startX, startY, currentX, currentY, previewPaint)
            }
        }

        /**
         * Iterates the action list in order and renders each entry onto [canvas].
         * Shared by onDraw (per-frame paint) and getBitmap (export rendering).
         */
        private fun replay(canvas: android.graphics.Canvas) {
            for (action in history.items) {
                when (action) {
                    is DrawAction.Stroke -> {
                        paint.style = android.graphics.Paint.Style.STROKE
                        paint.strokeCap = android.graphics.Paint.Cap.ROUND
                        paint.strokeJoin = android.graphics.Paint.Join.ROUND
                        paint.strokeWidth = action.width
                        if (action.color == android.graphics.Color.TRANSPARENT) {
                            paint.xfermode = clearXfermode
                            paint.color = android.graphics.Color.TRANSPARENT
                        } else {
                            paint.xfermode = null
                            paint.color = action.color
                        }
                        val path = action.cachedPath
                            ?: buildPath(action.points).also { action.cachedPath = it }
                        canvas.drawPath(path, paint)
                    }
                    is DrawAction.ShapeRect -> {
                        paint.style = android.graphics.Paint.Style.STROKE
                        paint.xfermode = null
                        paint.color = action.color
                        paint.strokeWidth = action.width
                        canvas.drawRect(action.left, action.top, action.right, action.bottom, paint)
                    }
                    is DrawAction.ShapeOval -> {
                        paint.style = android.graphics.Paint.Style.STROKE
                        paint.xfermode = null
                        paint.color = action.color
                        paint.strokeWidth = action.width
                        canvas.drawOval(action.left, action.top, action.right, action.bottom, paint)
                    }
                    is DrawAction.TextEntry -> {
                        paint.style = android.graphics.Paint.Style.FILL
                        paint.xfermode = null
                        paint.color = action.color
                        paint.textSize = action.textSizePx
                        canvas.drawText(action.text, action.x, action.y, paint)
                        // Restore STROKE so subsequent stroke/shape entries replay correctly
                        paint.style = android.graphics.Paint.Style.STROKE
                    }
                }
            }
            // Restore paint to a clean state for any callers (preview/replay reuse)
            paint.xfermode = null
        }

        private fun buildPath(points: List<android.graphics.PointF>): android.graphics.Path {
            val path = android.graphics.Path()
            if (points.isEmpty()) return path
            path.moveTo(points[0].x, points[0].y)
            for (i in 1 until points.size) {
                path.lineTo(points[i].x, points[i].y)
            }
            return path
        }

        override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
            val x = event.x
            val y = event.y

            when (event.action) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    isPointerDown = true
                    previewBrushWidth = DrawEditorPrefs.getBrushSize(context).toFloat()
                    startX = x
                    startY = y
                    currentX = x
                    currentY = y
                    if (selectedTool == DrawTool.BRUSH || selectedTool == DrawTool.ERASER) {
                        val color = if (selectedTool == DrawTool.ERASER) {
                            android.graphics.Color.TRANSPARENT
                        } else {
                            // S0192 Phase 02 - bake opacity into ARGB at action creation (ADR-6)
                            (selectedColorArgb and 0x00FFFFFF) or (DrawEditorPrefs.opacityAlpha(context) shl 24)
                        }
                        val width = if (selectedTool == DrawTool.ERASER) {
                            DrawEditorPrefs.getBrushSize(context).toFloat() * 2f
                        } else {
                            DrawEditorPrefs.getBrushSize(context).toFloat()
                        }
                        val stroke = DrawAction.Stroke(
                            points = mutableListOf(android.graphics.PointF(x, y)),
                            color = color,
                            width = width
                        )
                        currentStroke = stroke
                        commit(stroke)
                    }
                    invalidate()
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    currentX = x
                    currentY = y
                    if (selectedTool == DrawTool.BRUSH || selectedTool == DrawTool.ERASER) {
                        currentStroke?.let {
                            it.points.add(android.graphics.PointF(x, y))
                            // Extending the cached path keeps a long stroke linear; rebuilding it
                            // from every point on each frame was quadratic over the stroke.
                            it.cachedPath?.lineTo(x, y)
                        }
                    }
                    invalidate()
                }
                android.view.MotionEvent.ACTION_UP -> {
                    isPointerDown = false
                    currentX = x
                    currentY = y
                    when (selectedTool) {
                        DrawTool.RECTANGLE -> {
                            commit(
                                DrawAction.ShapeRect(
                                    left = minOf(startX, x),
                                    top = minOf(startY, y),
                                    right = maxOf(startX, x),
                                    bottom = maxOf(startY, y),
                                    color = (selectedColorArgb and 0x00FFFFFF) or
                                        (DrawEditorPrefs.opacityAlpha(context) shl 24),
                                    width = DrawEditorPrefs.getBrushSize(context).toFloat()
                                )
                            )
                        }
                        DrawTool.OVAL -> {
                            commit(
                                DrawAction.ShapeOval(
                                    left = minOf(startX, x),
                                    top = minOf(startY, y),
                                    right = maxOf(startX, x),
                                    bottom = maxOf(startY, y),
                                    color = (selectedColorArgb and 0x00FFFFFF) or
                                        (DrawEditorPrefs.opacityAlpha(context) shl 24),
                                    width = DrawEditorPrefs.getBrushSize(context).toFloat()
                                )
                            )
                        }
                        DrawTool.BRUSH, DrawTool.ERASER -> {
                            currentStroke?.let {
                                it.points.add(android.graphics.PointF(x, y))
                                it.cachedPath?.lineTo(x, y)
                            }
                            currentStroke = null
                        }
                        DrawTool.TEXT -> {
                            promptTextEntry(x, y)
                        }
                        // CROP is inert on the canvas - the crop selection overlay drives it.
                        DrawTool.CROP -> Unit
                    }
                    invalidate()
                }
            }
            return true
        }

        fun undoLast() {
            if (history.undo()) onHistoryChanged()
        }

        fun undoAll() {
            if (history.undoAll()) onHistoryChanged()
        }

        fun redo() {
            if (history.redo()) onHistoryChanged()
        }

        // S0679 ADR-4: the annotations are baked into the new crop; the host swaps the base image.
        fun beginCropUndo(restoreBase: () -> Unit, reapplyBase: () -> Unit) {
            history.crop(restoreBase, reapplyBase)
            onHistoryChanged()
        }

        fun canUndo(): Boolean = history.canUndo

        fun canRedo(): Boolean = history.canRedo

        fun hasUnsavedChanges(): Boolean = history.isDirty

        fun markClean() {
            history.markSaved()
            this@ImageDrawOverlayManager.updateToolbarDirtyState()
        }

        /**
         * S0192 Phase 03 - Text tool entry point. Opens a MaterialAlertDialogBuilder dialog with a
         * single-line EditText (Antigravity §9.3 - multiline deferred). Empty
         * input is silently ignored; non-empty input becomes a TextEntry action
         * at the tap coordinates with current color + opacity-baked alpha + the
         * paint-ready text size from prefs.
         */
        private fun promptTextEntry(tapX: Float, tapY: Float) {
            val editText = android.widget.EditText(activity).apply {
                setSingleLine(true)
                hint = activity.getString(R.string.draw_text_input_hint)
            }
            MaterialAlertDialogBuilder(activity)
                .setView(editText)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.ok) { _, _ ->
                    val text = editText.text?.toString()?.trim().orEmpty()
                    if (text.isEmpty()) return@setPositiveButton
                    val argb = (selectedColorArgb and 0x00FFFFFF) or
                        (DrawEditorPrefs.opacityAlpha(context) shl 24)
                    val textSizePx = DrawEditorPrefs.textSizePx(context)
                    commit(
                        DrawAction.TextEntry(
                            x = tapX,
                            y = tapY,
                            text = text,
                            color = argb,
                            textSizePx = textSizePx
                        )
                    )
                }
                .showBoundToHost(activity)
        }

        private fun commit(action: DrawAction) {
            history.add(action)
            onHistoryChanged()
        }

        private fun onHistoryChanged() {
            this@ImageDrawOverlayManager.updateToolbarDirtyState()
            invalidate()
        }

        fun getBitmap(): Bitmap {
            if (width <= 0 || height <= 0) {
                return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).also {
                    it.eraseColor(android.graphics.Color.TRANSPARENT)
                }
            }
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            // Ensure the off-screen surface starts transparent so PorterDuff.Mode.CLEAR
            // strokes do not punch through the base image during export (Antigravity §9.1).
            bitmap.eraseColor(android.graphics.Color.TRANSPARENT)
            val canvas = android.graphics.Canvas(bitmap)
            replay(canvas)
            return bitmap
        }
    }
}
