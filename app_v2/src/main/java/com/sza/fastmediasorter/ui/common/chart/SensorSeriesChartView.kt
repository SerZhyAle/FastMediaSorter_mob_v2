package com.sza.fastmediasorter.ui.common.chart

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.sensors.SensorSeriesPoint
import java.util.Locale
import com.google.android.material.R as MaterialR

/** Which way the primary series moved on its last step. */
enum class SensorSeriesTrend { RISING, FALLING, FLAT }

/**
 * S1446: the primary series reduced to the four numbers a full-screen consumer shows beside the chart.
 *
 * Numbers only, no units and no phrasing: the consumer owns its strings and its locale, so a summary
 * that carried wording would have to be re-translated for every host that reused the chart.
 */
data class SensorSeriesSummary(
    val last: Double,
    val min: Double,
    val max: Double,
    val trend: SensorSeriesTrend,
)

/**
 * Top-level and `internal` so the computation is testable without inflating a [View], which would drag a
 * `Context` and a theme into a test of pure arithmetic.
 *
 * `min` and `max` span the whole series while `trend` looks only at the final step - the two answer
 * different questions, and folding them together would report a long climb as flat after one dip.
 */
internal fun summarizeSensorSeries(points: List<SensorSeriesPoint>): SensorSeriesSummary? {
    val present = points.map { it.primaryValue }
    if (present.size < MIN_SUMMARY_POINTS) {
        return null
    }
    val last = present.last()
    val previous = present[present.size - 2]
    return SensorSeriesSummary(
        last = last,
        min = present.min(),
        max = present.max(),
        trend = when {
            last > previous -> SensorSeriesTrend.RISING
            last < previous -> SensorSeriesTrend.FALLING
            else -> SensorSeriesTrend.FLAT
        },
    )
}

/** A trend needs a step to measure, so a single reading summarises to nothing rather than to flat. */
private const val MIN_SUMMARY_POINTS = 2

/**
 * S1179: draws one or two accumulated sensor series on a Canvas.
 *
 * The two lines differ in stroke width and in dash pattern, not only in colour - strategic §3.2
 * forbids colour as the only differentiator.
 *
 * The horizontal axis is scaled to the first and last timestamp rather than to the point count,
 * because the series decimates as it grows (Phase 02): the gap between neighbouring points doubles
 * at every thinning, so a view that assumed a fixed interval would compress the older half of every
 * long trip.
 *
 * Feature-neutral on purpose - it lives in `ui/common/chart/` so a second consumer adds no copy.
 */
class SensorSeriesChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var points: List<SensorSeriesPoint> = emptyList()

    /**
     * Bounds of each series, fixed when the points arrive: `onDraw` runs every frame and the series
     * grows through a whole trip, so scanning it there allocated lists sized to the trip on every frame.
     * NaN marks a series with too few present values to draw.
     */
    private var primaryLowest = Double.NaN
    private var primaryHighest = Double.NaN
    private var secondaryLowest = Double.NaN
    private var secondaryHighest = Double.NaN

    /** Whether the second value of each point is drawn at all - off for a single-line series. */
    var showSecondary: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /**
     * S1446: off by default so a gadget tile keeps drawing exactly what it drew before this ticket -
     * only a full-screen consumer, which has the room for labels, asks for the axis.
     */
    var showValueAxis: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /** False while there is too little to draw; the host shows its empty state instead. */
    val hasData: Boolean get() = points.size >= MIN_POINTS

    private val density = resources.displayMetrics.density

    private val primaryPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = PRIMARY_STROKE_DP * density
    }

    private val secondaryPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
        strokeJoin = Paint.Join.ROUND
        strokeWidth = SECONDARY_STROKE_DP * density
        pathEffect = DashPathEffect(
            floatArrayOf(DASH_ON_DP * density, DASH_OFF_DP * density),
            0f,
        )
    }

    private val axisGuidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = AXIS_STROKE_DP * density
    }

    private val axisLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = AXIS_LABEL_SP * density
    }

    private val path = Path()

    init {
        val typed = context.obtainStyledAttributes(attrs, R.styleable.SensorSeriesChartView)
        primaryPaint.color = typed.getColor(
            R.styleable.SensorSeriesChartView_sensorSeriesPrimaryColor,
            themeColor(MaterialR.attr.colorOnSurface),
        )
        secondaryPaint.color = typed.getColor(
            R.styleable.SensorSeriesChartView_sensorSeriesSecondaryColor,
            themeColor(MaterialR.attr.colorOnSurfaceVariant),
        )
        val axisColor = typed.getColor(
            R.styleable.SensorSeriesChartView_sensorSeriesAxisLabelColor,
            themeColor(MaterialR.attr.colorOnSurfaceVariant),
        )
        axisGuidePaint.color = axisColor
        axisLabelPaint.color = axisColor
        typed.recycle()
    }

    fun setPoints(value: List<SensorSeriesPoint>) {
        points = value
        primaryLowest = seriesBound(value, highest = false) { it.primaryValue }
        primaryHighest = seriesBound(value, highest = true) { it.primaryValue }
        secondaryLowest = seriesBound(value, highest = false) { it.secondaryValue }
        secondaryHighest = seriesBound(value, highest = true) { it.secondaryValue }
        invalidate()
    }

    /** Null while [hasData] is false - there is nothing to summarise before the second reading. */
    fun summary(): SensorSeriesSummary? = summarizeSensorSeries(points)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (hasData) {
            if (showValueAxis) {
                drawValueAxis(canvas)
            }
            drawSeries(canvas, primaryPaint, primaryLowest, primaryHighest) { it.primaryValue }
            if (showSecondary) {
                drawSeries(canvas, secondaryPaint, secondaryLowest, secondaryHighest) { it.secondaryValue }
            }
        }
    }

    /**
     * Labels the primary series only: it is the one the axis is scaled to, and a second scale on the
     * same edge would read as one range that neither line actually uses.
     */
    private fun drawValueAxis(canvas: Canvas) {
        if (primaryLowest.isNaN()) {
            return
        }
        val guideX = paddingLeft.toFloat()
        val top = paddingTop.toFloat()
        val bottom = (height - paddingBottom).toFloat()
        canvas.drawLine(guideX, top, guideX, bottom, axisGuidePaint)
        val labelX = guideX + AXIS_LABEL_GAP_DP * density
        if (primaryHighest > primaryLowest) {
            canvas.drawText(formatLabel(primaryHighest), labelX, top + axisLabelPaint.textSize, axisLabelPaint)
            canvas.drawText(formatLabel(primaryLowest), labelX, bottom, axisLabelPaint)
        } else {
            // A steady series has no range to bound: one label sits just above the line it names.
            val lineY = top + (bottom - top) * FLAT_LINE_POSITION
            canvas.drawText(formatLabel(primaryLowest), labelX, lineY - AXIS_LABEL_GAP_DP * density, axisLabelPaint)
        }
    }

    /**
     * The decimal separator follows the device locale, which is as far as this view goes with text -
     * a unit or a caption would be wording, and wording belongs to the consumer.
     */
    private fun formatLabel(value: Double): String =
        String.format(Locale.getDefault(), AXIS_LABEL_FORMAT, value)

    /**
     * Each series is scaled to its own minimum and maximum: speed and cumulative distance share a
     * tile but not a unit, and a shared vertical scale would flatten one of them into the axis.
     */
    private fun drawSeries(
        canvas: Canvas,
        paint: Paint,
        lowest: Double,
        highest: Double,
        value: (SensorSeriesPoint) -> Double?,
    ) {
        if (lowest.isNaN()) {
            return
        }
        val range = highest - lowest
        val startedAt = points.first().takenAtMillis
        val span = (points.last().takenAtMillis - startedAt).takeIf { it > 0L } ?: FLAT_SPAN_MS
        val usableWidth = (width - paddingLeft - paddingRight).toFloat()
        val usableHeight = (height - paddingTop - paddingBottom).toFloat()

        path.rewind()
        var started = false
        for (point in points) {
            val current = value(point)
            if (current != null) {
                val x = paddingLeft + usableWidth * (point.takenAtMillis - startedAt) / span
                val depth = if (range > 0.0) ((highest - current) / range).toFloat() else FLAT_LINE_POSITION
                val y = paddingTop + usableHeight * depth
                if (started) path.lineTo(x, y) else path.moveTo(x, y)
                started = true
            }
        }
        canvas.drawPath(path, paint)
    }

    /** NaN when fewer than [MIN_POINTS] values are present, which is what the draw path checks for. */
    private fun seriesBound(
        series: List<SensorSeriesPoint>,
        highest: Boolean,
        value: (SensorSeriesPoint) -> Double?,
    ): Double {
        var present = 0
        var bound = Double.NaN
        for (point in series) {
            val current = value(point) ?: continue
            present++
            bound = when {
                bound.isNaN() -> current
                highest -> maxOf(bound, current)
                else -> minOf(bound, current)
            }
        }
        return if (present < MIN_POINTS) Double.NaN else bound
    }

    private fun themeColor(attr: Int): Int {
        val resolved = TypedValue()
        context.theme.resolveAttribute(attr, resolved, true)
        return resolved.data
    }

    private companion object {
        /** One point is a dot, not a line - and a chart of one sample says nothing. */
        const val MIN_POINTS = 2

        /** A series that has not moved is drawn across the middle, not along the top edge. */
        const val FLAT_LINE_POSITION = 0.5f

        /** Stand-in for a series whose readings share one timestamp, so the x axis divides by something. */
        const val FLAT_SPAN_MS = 1L

        const val PRIMARY_STROKE_DP = 2f
        const val SECONDARY_STROKE_DP = 1f
        const val DASH_ON_DP = 4f
        const val DASH_OFF_DP = 3f

        const val AXIS_STROKE_DP = 1f
        const val AXIS_LABEL_SP = 10f
        const val AXIS_LABEL_GAP_DP = 4f

        /** One decimal: speed and distance both read wrong at zero, and the tile has no room for more. */
        const val AXIS_LABEL_FORMAT = "%.1f"
    }
}
