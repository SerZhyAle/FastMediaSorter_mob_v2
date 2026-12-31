package com.sza.fastmediasorter.ui.settings.views

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import com.google.android.material.color.MaterialColors
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellKind
import com.sza.fastmediasorter.domain.model.launcher.LauncherStarterPreview
import com.sza.fastmediasorter.domain.model.launcher.LauncherStarterPreviewTile
import timber.log.Timber
import kotlin.math.min

/**
 * Miniature Screen-0 preview drawn inside the launcher reset and desktop rebuild dialogs.
 *
 * Renders the exact projected grid (top row, folded drawers, open sections, gadgets, and bottom
 * taskbar) inside a device-proportioned frame using theme colors only. Any draw failure triggers
 * [onRenderError] so the host dialog can hide the preview without interrupting the flow.
 */
class LauncherStarterPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var preview: LauncherStarterPreview? = null
    private var onRenderError: (() -> Unit)? = null
    private val drawableCache = mutableMapOf<Int, Drawable?>()

    private val frameFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val frameStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val cardFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val cardStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val drawerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val taskbarFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val sectionPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { isFakeBoldText = true }

    private val frameRect = RectF()
    private val tileRect = RectF()
    private val taskbarRect = RectF()

    private val density = resources.displayMetrics.density
    private val colorPrimary = MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary, Color.BLUE)
    private val colorSurface = MaterialColors.getColor(
        this,
        com.google.android.material.R.attr.colorSurface,
        Color.WHITE,
    )
    private val colorSurfaceContainer = MaterialColors.getColor(
        this,
        com.google.android.material.R.attr.colorSurfaceContainer,
        Color.LTGRAY,
    )
    private val colorSurfaceHigh = MaterialColors.getColor(
        this,
        com.google.android.material.R.attr.colorSurfaceContainerHigh,
        Color.LTGRAY,
    )
    private val colorSecondaryContainer = MaterialColors.getColor(
        this,
        com.google.android.material.R.attr.colorSecondaryContainer,
        Color.LTGRAY,
    )
    private val colorOnSecondaryContainer = MaterialColors.getColor(
        this,
        com.google.android.material.R.attr.colorOnSecondaryContainer,
        Color.BLACK,
    )
    private val colorOnSurface = MaterialColors.getColor(
        this,
        com.google.android.material.R.attr.colorOnSurface,
        Color.BLACK,
    )
    private val colorOnSurfaceVariant = MaterialColors.getColor(
        this,
        com.google.android.material.R.attr.colorOnSurfaceVariant,
        Color.DKGRAY,
    )
    private val colorOutlineVariant = MaterialColors.getColor(
        this,
        com.google.android.material.R.attr.colorOutlineVariant,
        Color.GRAY,
    )

    init {
        frameFillPaint.color = colorSurface
        frameStrokePaint.color = colorOutlineVariant
        frameStrokePaint.strokeWidth = FRAME_STROKE_DP * density
        cardStrokePaint.color = colorOutlineVariant
        cardStrokePaint.strokeWidth = TILE_STROKE_DP * density
        drawerFillPaint.color = colorSecondaryContainer
        taskbarFillPaint.color = colorSurfaceHigh
        labelPaint.color = colorOnSurface
        sectionPaint.color = colorOnSurface
    }

    /** Binds [preview] to the view and registers [onRenderError] if drawing fails. */
    fun setPreview(preview: LauncherStarterPreview?, onRenderError: (() -> Unit)? = null) {
        this.preview = preview
        this.onRenderError = onRenderError
        contentDescription = preview?.let {
            context.getString(R.string.launcher_reset_preview_cd, it.columns, it.visibleRows)
        }
        requestLayout()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val model = preview
        val maxW = MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(1)
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val maxHeightDp = if (isLandscape) MAX_HEIGHT_LANDSCAPE_DP else MAX_HEIGHT_PORTRAIT_DP
        val desiredMaxH = (maxHeightDp * density).toInt()
        if (model == null) {
            setMeasuredDimension(maxW, 0)
            return
        }
        val aspect = model.columns.toFloat() / model.visibleRows.toFloat().coerceAtLeast(1f)
        val rows = safeTaskbarRows(model)
        val isVertical = isVerticalTaskbar(model.taskbarPlacement)
        val taskbarPx = TASKBAR_HEIGHT_DP * rows * density + TASKBAR_GAP_DP * density
        val totalHeight = if (isVertical) {
            val gridWidthBudget = (maxW - taskbarPx - paddingLeft - paddingRight).coerceAtLeast(density)
            val gridHeightBudget = (desiredMaxH - paddingTop - paddingBottom).toFloat().coerceAtLeast(density)
            val fittedGridWidth = min(gridWidthBudget, gridHeightBudget * aspect)
            val fittedGridHeight = fittedGridWidth / aspect
            (fittedGridHeight + paddingTop + paddingBottom).toInt().coerceAtMost(desiredMaxH)
        } else {
            val gridHeightBudget = (desiredMaxH - taskbarPx - paddingTop - paddingBottom).coerceAtLeast(density)
            val availableWidth = (maxW - paddingLeft - paddingRight).coerceAtLeast(1).toFloat()
            val fittedGridWidth = min(availableWidth, gridHeightBudget * aspect)
            val fittedGridHeight = fittedGridWidth / aspect
            (fittedGridHeight + taskbarPx + paddingTop + paddingBottom).toInt().coerceAtMost(desiredMaxH)
        }
        setMeasuredDimension(maxW, resolveSize(totalHeight, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val model = preview ?: return
        runCatching {
            drawPreview(canvas, model)
        }.onFailure { error ->
            Timber.w(error, "Starter preview draw failed")
            onRenderError?.invoke()
        }
    }

    private fun drawPreview(canvas: Canvas, model: LauncherStarterPreview) {
        val contentLeft = paddingLeft.toFloat()
        val contentTop = paddingTop.toFloat()
        val contentW = (width - paddingLeft - paddingRight).toFloat().coerceAtLeast(1f)
        val contentH = (height - paddingTop - paddingBottom).toFloat().coerceAtLeast(1f)
        val rows = safeTaskbarRows(model)
        val placement = model.taskbarPlacement
        val isVertical = isVerticalTaskbar(placement)
        val pad = FRAME_INNER_PADDING_DP * density
        val aspect = model.columns.toFloat() / model.visibleRows.toFloat().coerceAtLeast(1f)

        val taskbarThickness: Float
        val gridW: Float
        val gridH: Float
        val frameW: Float
        val frameH: Float
        if (isVertical) {
            taskbarThickness = (TASKBAR_HEIGHT_DP * rows * density).coerceAtMost(contentW * TASKBAR_MAX_RATIO)
            val gridMaxW = (contentW - taskbarThickness - pad * FRAME_VERTICAL_PADDING_MULTIPLIER).coerceAtLeast(1f)
            val gridMaxH = (contentH - pad * FRAME_HORIZONTAL_PADDING_MULTIPLIER).coerceAtLeast(1f)
            gridW = min(gridMaxW, gridMaxH * aspect)
            gridH = gridW / aspect
            frameW = gridW + taskbarThickness + pad * FRAME_VERTICAL_PADDING_MULTIPLIER
            frameH = gridH + pad * FRAME_HORIZONTAL_PADDING_MULTIPLIER
        } else {
            taskbarThickness = (TASKBAR_HEIGHT_DP * rows * density).coerceAtMost(contentH * TASKBAR_MAX_RATIO)
            val gridMaxH = (contentH - taskbarThickness - pad * FRAME_VERTICAL_PADDING_MULTIPLIER).coerceAtLeast(1f)
            val gridMaxW = (contentW - pad * FRAME_HORIZONTAL_PADDING_MULTIPLIER).coerceAtLeast(1f)
            gridW = min(gridMaxW, gridMaxH * aspect)
            gridH = gridW / aspect
            frameW = gridW + pad * FRAME_HORIZONTAL_PADDING_MULTIPLIER
            frameH = gridH + taskbarThickness + pad * FRAME_VERTICAL_PADDING_MULTIPLIER
        }

        val frameLeft = contentLeft + (contentW - frameW) / HALF_DIVISOR
        val frameTop = contentTop + (contentH - frameH) / HALF_DIVISOR
        frameRect.set(frameLeft, frameTop, frameLeft + frameW, frameTop + frameH)

        val frameRadius = FRAME_RADIUS_DP * density
        canvas.drawRoundRect(frameRect, frameRadius, frameRadius, frameFillPaint)
        canvas.drawRoundRect(frameRect, frameRadius, frameRadius, frameStrokePaint)

        val gap = pad * TASKBAR_TOP_GAP_FACTOR
        val gridLeft = if (placement == AppSettings.LAUNCHER_TASKBAR_PLACEMENT_LEFT) {
            frameLeft + pad + taskbarThickness + gap
        } else {
            frameLeft + pad
        }
        val gridTop = if (placement == AppSettings.LAUNCHER_TASKBAR_PLACEMENT_TOP) {
            frameTop + pad + taskbarThickness + gap
        } else {
            frameTop + pad
        }
        val cellSize = gridW / model.columns.coerceAtLeast(1)

        val compactRows = model.tiles
            .groupBy { it.renderRow }
            .filterValues { rowTiles -> rowTiles.isNotEmpty() && rowTiles.all { it.isFoldedSection } }
            .keys

        canvas.save()
        canvas.clipRect(gridLeft, gridTop, gridLeft + gridW, gridTop + gridH)
        for (tile in model.tiles) {
            drawTile(canvas, tile, gridLeft, gridTop, gridW, cellSize, compactRows)
        }
        canvas.restore()

        when (placement) {
            AppSettings.LAUNCHER_TASKBAR_PLACEMENT_LEFT ->
                drawTaskbar(canvas, frameLeft + pad, gridTop, taskbarThickness, gridH, rows, vertical = true)
            AppSettings.LAUNCHER_TASKBAR_PLACEMENT_RIGHT ->
                drawTaskbar(canvas, gridLeft + gridW + gap, gridTop, taskbarThickness, gridH, rows, vertical = true)
            AppSettings.LAUNCHER_TASKBAR_PLACEMENT_TOP ->
                drawTaskbar(canvas, gridLeft, frameTop + pad, gridW, taskbarThickness, rows, vertical = false)
            else ->
                drawTaskbar(canvas, gridLeft, gridTop + gridH + gap, gridW, taskbarThickness, rows, vertical = false)
        }
    }

    @Suppress("LongParameterList")
    private fun drawTile(
        canvas: Canvas,
        tile: LauncherStarterPreviewTile,
        gridLeft: Float,
        gridTop: Float,
        gridW: Float,
        cellSize: Float,
        compactRows: Set<Int>,
    ) {
        val inset = cellSize * TILE_INSET_RATIO
        val rawLeft = if (tile.packedSlotCount > 0) {
            gridLeft + (gridW * tile.packedSlotIndex) / tile.packedSlotCount
        } else {
            gridLeft + tile.renderCol * cellSize
        }
        val rawRight = if (tile.packedSlotCount > 0) {
            gridLeft + (gridW * (tile.packedSlotIndex + 1)) / tile.packedSlotCount
        } else {
            gridLeft + (tile.renderCol + tile.spanW) * cellSize
        }
        val left = rawLeft + inset
        val right = rawRight - inset
        val top = gridTop + previewRowTop(tile.renderRow, cellSize, compactRows) + inset
        val bottom = gridTop + previewRowTop(tile.renderRow + tile.spanH, cellSize, compactRows) - inset
        if (right <= left || bottom <= top) return
        tileRect.set(left, top, right, bottom)
        when {
            tile.kind == LauncherCellKind.SECTION && tile.isFoldedSection -> drawFoldedDrawer(canvas, tileRect, tile)
            tile.kind == LauncherCellKind.SECTION -> drawOpenSectionHeader(canvas, tileRect, tile)
            tile.kind == LauncherCellKind.GADGET -> drawGadgetCard(canvas, tileRect, tile, cellSize)
            else -> drawShortcutTile(canvas, tileRect, tile)
        }
    }

    private fun previewRowTop(row: Int, cellSize: Float, compactRows: Set<Int>): Float {
        var total = 0f
        for (index in 0 until row.coerceAtLeast(0)) {
            total += if (index in compactRows) cellSize * COMPACT_DRAWER_ROW_HEIGHT_RATIO else cellSize
        }
        return total
    }

    private fun drawFoldedDrawer(canvas: Canvas, rect: RectF, tile: LauncherStarterPreviewTile) {
        val pillH = rect.height().coerceAtMost(SECTION_MAX_HEIGHT_RATIO * rect.height())
        val top = rect.centerY() - pillH / HALF_DIVISOR
        tileRect.set(rect.left, top, rect.right, top + pillH)
        val radius = tileRect.height() / HALF_DIVISOR
        canvas.drawRoundRect(tileRect, radius, radius, drawerFillPaint)
        sectionPaint.color = colorOnSecondaryContainer
        sectionPaint.textSize = (rect.height() * SECTION_TEXT_RATIO).coerceIn(MIN_TEXT_PX, MAX_TEXT_PX)
        val pad = rect.height() * TEXT_PAD_RATIO
        drawEllipsizedText(
            canvas = canvas,
            text = "> ${tile.label}",
            paint = sectionPaint,
            left = tileRect.left + pad,
            maxWidth = tileRect.width() - pad * HALF_DIVISOR,
            bounds = tileRect,
        )
    }

    private fun drawOpenSectionHeader(canvas: Canvas, rect: RectF, tile: LauncherStarterPreviewTile) {
        val headerH = rect.height() * SECTION_OPEN_HEIGHT_RATIO
        val top = rect.centerY() - headerH / HALF_DIVISOR
        tileRect.set(rect.left, top, rect.right, top + headerH)
        cardFillPaint.color = colorSurfaceContainer
        val radius = tileRect.height() / SECTION_RADIUS_DIVISOR
        canvas.drawRoundRect(tileRect, radius, radius, cardFillPaint)
        sectionPaint.color = colorOnSurface
        sectionPaint.textSize = (rect.height() * SECTION_TEXT_RATIO).coerceIn(MIN_TEXT_PX, MAX_TEXT_PX)
        val pad = rect.height() * TEXT_PAD_RATIO
        drawEllipsizedText(
            canvas = canvas,
            text = "v ${tile.label}",
            paint = sectionPaint,
            left = tileRect.left + pad,
            maxWidth = tileRect.width() - pad * HALF_DIVISOR,
            bounds = tileRect,
        )
    }

    private fun drawGadgetCard(
        canvas: Canvas,
        rect: RectF,
        tile: LauncherStarterPreviewTile,
        cellSize: Float,
    ) {
        val radius = (cellSize * GADGET_RADIUS_RATIO).coerceAtLeast(MIN_CORNER_PX)
        cardFillPaint.color = colorSurfaceHigh
        canvas.drawRoundRect(rect, radius, radius, cardFillPaint)
        canvas.drawRoundRect(rect, radius, radius, cardStrokePaint)

        val iconEdge = min(rect.width(), rect.height()) * GADGET_ICON_RATIO
        val padding = (rect.height() * TEXT_PAD_RATIO).coerceAtLeast(MIN_PAD_PX)
        val iconLeft = rect.left + padding
        val iconTop = rect.centerY() - iconEdge / HALF_DIVISOR
        val drawable = resolveDrawable(tile)
        if (drawable != null && iconEdge >= MIN_ICON_PX) {
            drawable.setBounds(
                iconLeft.toInt(),
                iconTop.toInt(),
                (iconLeft + iconEdge).toInt(),
                (iconTop + iconEdge).toInt(),
            )
            drawable.draw(canvas)
        }
        val textLeft = if (drawable != null) iconLeft + iconEdge + padding * HALF_FACTOR else iconLeft
        val textWidth = (rect.right - padding - textLeft).coerceAtLeast(0f)
        if (textWidth > MIN_TEXT_WIDTH_PX) {
            labelPaint.color = colorOnSurface
            labelPaint.textSize = (cellSize * GADGET_TEXT_RATIO).coerceIn(MIN_TEXT_PX, MAX_TEXT_PX)
            drawEllipsizedText(canvas, tile.label, labelPaint, textLeft, textWidth, rect)
        }
    }

    private fun drawShortcutTile(canvas: Canvas, rect: RectF, tile: LauncherStarterPreviewTile) {
        val radius = (min(rect.width(), rect.height()) * SHORTCUT_RADIUS_RATIO).coerceAtLeast(MIN_CORNER_PX)
        cardFillPaint.color = colorSurfaceContainer
        canvas.drawRoundRect(rect, radius, radius, cardFillPaint)

        val iconSize = min(rect.width(), rect.height()) * SHORTCUT_ICON_RATIO
        val left = rect.centerX() - iconSize / HALF_DIVISOR
        val top = rect.centerY() - iconSize / HALF_DIVISOR
        val drawable = resolveDrawable(tile)
        if (drawable != null && iconSize >= MIN_ICON_PX) {
            drawable.setBounds(
                left.toInt(),
                top.toInt(),
                (left + iconSize).toInt(),
                (top + iconSize).toInt(),
            )
            drawable.draw(canvas)
        } else {
            dotPaint.color = colorPrimary
            canvas.drawCircle(rect.centerX(), rect.centerY(), iconSize / DOT_FALLBACK_DIVISOR, dotPaint)
        }
    }

    private fun drawTaskbar(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        rows: Int,
        vertical: Boolean,
    ) {
        taskbarRect.set(left, top, left + width, top + height)
        val minorAxis = min(width, height)
        val radius = minorAxis / TASKBAR_RADIUS_DIVISOR
        canvas.drawRoundRect(taskbarRect, radius, radius, taskbarFillPaint)

        val bandThickness = if (vertical) width / rows else height / rows
        val dotRadius = (bandThickness * TASKBAR_DOT_RATIO).coerceAtLeast(MIN_DOT_PX)
        val alongSpacing = (if (vertical) height else width) / (TASKBAR_PLACEHOLDER_COUNT + 1)
        dotPaint.color = colorOnSurfaceVariant
        for (row in 0 until rows) {
            val bandCenter = (if (vertical) left else top) + bandThickness * (row + HALF_FACTOR)
            for (i in 1..TASKBAR_PLACEHOLDER_COUNT) {
                val along = (if (vertical) top else left) + alongSpacing * i
                if (vertical) {
                    canvas.drawCircle(bandCenter, along, dotRadius, dotPaint)
                } else {
                    canvas.drawCircle(along, bandCenter, dotRadius, dotPaint)
                }
            }
        }
    }

    private fun safeTaskbarRows(model: LauncherStarterPreview): Int =
        model.taskbarRows.coerceIn(AppSettings.MIN_LAUNCHER_TASKBAR_ROWS, AppSettings.MAX_LAUNCHER_TASKBAR_ROWS)

    private fun isVerticalTaskbar(placement: String): Boolean =
        placement == AppSettings.LAUNCHER_TASKBAR_PLACEMENT_LEFT ||
            placement == AppSettings.LAUNCHER_TASKBAR_PLACEMENT_RIGHT

    private fun drawEllipsizedText(
        canvas: Canvas,
        text: String,
        paint: TextPaint,
        left: Float,
        maxWidth: Float,
        bounds: RectF,
    ) {
        if (maxWidth <= 0f || text.isEmpty()) return
        val fitted = TextUtils.ellipsize(text, paint, maxWidth, TextUtils.TruncateAt.END)
        val fm = paint.fontMetrics
        val baseline = bounds.centerY() - (fm.ascent + fm.descent) / HALF_DIVISOR
        canvas.drawText(fitted, 0, fitted.length, left, baseline, paint)
    }

    private fun resolveDrawable(tile: LauncherStarterPreviewTile): Drawable? {
        val raw = tile.iconDrawable ?: tile.iconRes?.let { resId ->
            drawableCache.getOrPut(resId) {
                runCatching { ContextCompat.getDrawable(context, resId) }.getOrNull()
            }
        } ?: return null
        val accentRes = tile.accentRes
        return if (accentRes != null || tile.iconTintable) {
            val wrapped = DrawableCompat.wrap(raw.mutate())
            val tint = accentRes?.let { ContextCompat.getColor(context, it) } ?: colorOnSurfaceVariant
            DrawableCompat.setTint(wrapped, tint)
            wrapped
        } else {
            raw
        }
    }

    private companion object {
        const val MAX_HEIGHT_PORTRAIT_DP = 220f
        const val MAX_HEIGHT_LANDSCAPE_DP = 160f
        const val TASKBAR_HEIGHT_DP = 18f
        const val TASKBAR_GAP_DP = 4f
        const val TASKBAR_MAX_RATIO = 0.14f
        const val TASKBAR_TOP_GAP_FACTOR = 0.5f
        const val FRAME_INNER_PADDING_DP = 6f
        const val FRAME_HORIZONTAL_PADDING_MULTIPLIER = 2f
        const val FRAME_VERTICAL_PADDING_MULTIPLIER = 2.5f
        const val FRAME_RADIUS_DP = 10f
        const val FRAME_STROKE_DP = 1.2f
        const val TILE_STROKE_DP = 0.8f
        const val TILE_INSET_RATIO = 0.07f
        const val COMPACT_DRAWER_ROW_HEIGHT_RATIO = 0.62f
        const val SECTION_MAX_HEIGHT_RATIO = 0.72f
        const val SECTION_OPEN_HEIGHT_RATIO = 0.62f
        const val SECTION_TEXT_RATIO = 0.34f
        const val SECTION_RADIUS_DIVISOR = 3f
        const val TEXT_PAD_RATIO = 0.16f
        const val GADGET_RADIUS_RATIO = 0.18f
        const val GADGET_ICON_RATIO = 0.42f
        const val GADGET_TEXT_RATIO = 0.24f
        const val SHORTCUT_RADIUS_RATIO = 0.22f
        const val SHORTCUT_ICON_RATIO = 0.62f
        const val TASKBAR_RADIUS_DIVISOR = 3f
        const val TASKBAR_DOT_RATIO = 0.18f
        const val TASKBAR_PLACEHOLDER_COUNT = 5
        const val DOT_FALLBACK_DIVISOR = 3f
        const val HALF_DIVISOR = 2f
        const val HALF_FACTOR = 0.5f
        const val MIN_TEXT_PX = 14f
        const val MAX_TEXT_PX = 28f
        const val MIN_TEXT_WIDTH_PX = 12f
        const val MIN_CORNER_PX = 3f
        const val MIN_PAD_PX = 2f
        const val MIN_ICON_PX = 6f
        const val MIN_DOT_PX = 2f
    }
}
