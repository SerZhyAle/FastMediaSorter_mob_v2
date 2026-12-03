package com.sza.fastmediasorter.ui.common.widget.dimclock

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextClock
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.color.MaterialColors
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.SystemElapsedClock
import com.sza.fastmediasorter.databinding.DimClockOverlayBinding
import com.sza.fastmediasorter.databinding.ItemDimStatusChipBinding
import com.sza.fastmediasorter.domain.model.UnitScale
import com.sza.fastmediasorter.domain.model.UnitSystem
import com.sza.fastmediasorter.domain.unit.UnitSystemProvider
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * S3256: Reusable clock and status overlay for dimmed screens on phone (top-left aligned).
 *
 * Displays:
 * 1) Top notification chip row (from DimStatusContentProvider chips)
 * 2) Clock with weekday and short date (styled to match ClockGadget)
 * 3) Status row with battery rectangle (fill and color by level, charging bolt) + network/status chips
 *
 * Inert by construction: touches fall through to DimOverlayView (isClickable = false, isFocusable = false).
 * Window insets safe bounds are applied as padding.
 * Burn-in position shift and alpha auto-fade are supported.
 */
class DimClockOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    private val binding = DimClockOverlayBinding.inflate(LayoutInflater.from(context), this, true)

    private var styleProvider: DimClockStyleProvider? = null
    private var statusProvider: DimStatusContentProvider? = null
    private var unitSystemProvider: UnitSystemProvider? = null
    private var iconLoader: DimChipIconLoader? = null
    private var actionRouter: DimChipActionRouter? = null
    private var interactionHandler: DimClockInteractionHandler? = null

    private var observationJob: Job? = null
    private val iconLoadJobs = mutableMapOf<LinearLayout, MutableList<Job>>()
    private var currentUnitSystem: UnitSystem = UnitSystem.METRIC
    private val ticker = DimClockTicker()
    private var currentStyle: DimClockStyle? = null
    private var lastNotificationChips: List<DimStatusChip>? = null
    private var lastStatusChips: List<DimStatusChip>? = null

    /**
     * S3366: invoked by a chip or battery tap before its intent starts - ADR-2's ordering, so the
     * target activity is never drawn above a lit dim overlay at minimum brightness. The host wires
     * this to the same dismissal path its dim overlay's exit gesture uses.
     */
    var onDimExitRequested: (() -> Unit)? = null

    var onUnhandledMotionEvent: ((MotionEvent) -> Unit)? = null

    init {
        isClickable = false
        isFocusable = false
        contentDescription = context.getString(R.string.dim_clock_status_cd)

        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            applySafePadding(insets)
            insets
        }
    }

    /**
     * Rule 17 safe bounds. The dim screen hides the system bars, and a hidden bar reports a zero inset,
     * so the bars are read ignoring visibility: the status bar's height is what clears the camera cutout.
     */
    private fun applySafePadding(insets: WindowInsetsCompat) {
        val padding = contentPaddingFor(
            barsIgnoringVisibility = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars()),
            cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout()),
            basePadding = resources.getDimensionPixelSize(R.dimen.dim_clock_padding),
            minimumShift = resources.getDimensionPixelSize(R.dimen.dim_clock_edge_offset),
            isRtl = layoutDirection == LAYOUT_DIRECTION_RTL,
        )
        binding.dimClockContentBlock.setPaddingRelative(padding.left, padding.top, padding.right, padding.bottom)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) onHostInteraction()
        if (super.dispatchTouchEvent(event)) return true
        onUnhandledMotionEvent?.invoke(event)
        return true
    }

    /**
     * Injects dependencies and starts observing style and status.
     *
     * S3366: [iconLoader], [actionRouter] and [interactionHandler] are null in the non-launcher
     * flavor - there a chip keeps its static fallback icon, stays inert, and the clock block keeps
     * no gestures, which is that flavor's frozen behavior.
     */
    fun bind(
        styleProvider: DimClockStyleProvider,
        statusProvider: DimStatusContentProvider,
        unitSystemProvider: UnitSystemProvider? = null,
        iconLoader: DimChipIconLoader? = null,
        actionRouter: DimChipActionRouter? = null,
        interactionHandler: DimClockInteractionHandler? = null,
    ) {
        this.styleProvider = styleProvider
        this.statusProvider = statusProvider
        this.unitSystemProvider = unitSystemProvider
        this.iconLoader = iconLoader
        this.actionRouter = actionRouter
        this.interactionHandler = interactionHandler
        applyStyle(styleProvider.getStyle())
        setupBatteryBox()
        setupClockBlock()
        startObserving()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // This view joins the decor after the window's inset pass, which never re-runs for a late child
        // on its own - the S3369 padding stayed at its XML default until the root insets were read here.
        ViewCompat.getRootWindowInsets(this)?.let(::applySafePadding)
        ViewCompat.requestApplyInsets(this)
        startObserving()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        observationJob?.cancel()
        observationJob = null
        iconLoadJobs.values.forEach { jobs -> jobs.forEach { it.cancel() } }
        iconLoadJobs.clear()
    }

    private fun startObserving() {
        val lifecycleOwner = findViewTreeLifecycleOwner() ?: return
        observationJob?.cancel()
        // A backgrounded host keeps this view attached, so the detach cancel alone would leave the
        // ticker, the collectors and the provider's battery poll running while nothing is visible.
        observationJob = lifecycleOwner.lifecycleScope.launch {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                styleProvider?.let { applyStyle(it.getStyle()) }

                unitSystemProvider?.let { provider ->
                    launch {
                        provider.current.collectLatest { system ->
                            currentUnitSystem = system
                            styleProvider?.let { applyStyle(it.getStyle()) }
                        }
                    }
                }

                statusProvider?.let { provider ->
                    launch {
                        provider.observeStatus().collectLatest { snapshot ->
                            renderStatus(snapshot)
                        }
                    }
                }

                launch {
                    while (isActive) {
                        delay(applyTickerEffects())
                    }
                }
            }
        }
    }

    /**
     * Applies visual styling from DimClockStyle (typeface, dial color, seconds visibility).
     */
    fun applyStyle(style: DimClockStyle) {
        currentStyle = style
        val timePattern = UnitScale.timePattern(currentUnitSystem, style.secondsVisible)
        val datePattern = WEEKDAY_FIELD + UnitScale.shortDatePattern(currentUnitSystem)

        applyPattern(binding.dimClockTime, timePattern)
        applyPattern(binding.dimClockDate, datePattern)

        val dialColor = style.dialColor ?: Color.WHITE
        binding.dimClockTime.setTextColor(dialColor)
        binding.dimClockDate.setTextColor(dialColor)

        // S4562: the bundled time font holds digits and AM/PM only, so the date keeps the system family.
        binding.dimClockTime.typeface = style.timeTypeface ?: resolveTypeface(style.dialTypeface)
        binding.dimClockDate.typeface = resolveTypeface(style.dialTypeface)
    }

    private fun applyPattern(clock: TextClock, pattern: String) {
        val imperial = currentUnitSystem == UnitSystem.IMPERIAL
        clock.format12Hour = pattern.takeIf { imperial }
        clock.format24Hour = pattern.takeIf { !imperial }
    }

    private fun resolveTypeface(persistedName: String): Typeface = when (persistedName) {
        "condensed" -> Typeface.create("sans-serif-condensed", Typeface.BOLD)
        "serif" -> Typeface.create("serif", Typeface.BOLD)
        "monospace" -> Typeface.create("monospace", Typeface.BOLD)
        "casual" -> Typeface.create("casual", Typeface.BOLD)
        else -> Typeface.DEFAULT_BOLD
    }

    /**
     * Renders status snapshot: battery percent in rounded rectangle + chips.
     */
    private fun renderStatus(snapshot: DimStatusSnapshot) {
        renderBattery(snapshot.batteryPercent, snapshot.isCharging)
        renderChips(snapshot.chips)
    }

    private fun renderBattery(percent: Int?, isCharging: Boolean) {
        binding.dimBatteryBox.isVisible = percent != null
        if (percent == null) return
        binding.dimBatteryLevelText.text = batteryTextFor(percent, isCharging)

        val color = ContextCompat.getColor(context, batteryColorResFor(percent, isCharging))
        binding.dimBatteryLevelText.setTextColor(color)
        binding.dimBatteryBox.backgroundTintList = ColorStateList.valueOf(color)
    }

    /**
     * S3475: each row re-renders only when its own chips changed. The status row may tick every second
     * (transfer speed), and rebuilding the notification row on that tick would restart every
     * application-icon load, flashing the fallback glyph once a second.
     */
    private fun renderChips(chips: List<DimStatusChip>) {
        val notifChips = chips.filter { it.isNotification }
        val statusChips = chips.filter { !it.isNotification }

        if (notifChips != lastNotificationChips) {
            lastNotificationChips = notifChips
            renderNotificationRow(notifChips)
        }
        if (statusChips != lastStatusChips) {
            lastStatusChips = statusChips
            populateChipContainer(binding.dimNetworkChipsContainer, statusChips)
        }
    }

    /**
     * S3475: the row holds as many chips as fit before the end safe edge; the rest fold into one
     * "N+" cell, because a row that runs off the screen hides exactly the count the glance is for.
     * The width is unknown before the first layout, so the fit waits for it.
     */
    private fun renderNotificationRow(chips: List<DimStatusChip>) {
        val row = binding.dimNotificationsRow
        row.isVisible = chips.isNotEmpty()
        if (chips.isEmpty()) {
            cancelIconLoads(row)
            row.removeAllViews()
            return
        }
        if (!isLaidOut) {
            doOnLayout { if (lastNotificationChips == chips) renderNotificationRow(chips) }
            return
        }
        val chipSize = resources.getDimensionPixelSize(R.dimen.dim_clock_chip_size)
        val spacing = resources.getDimensionPixelSize(R.dimen.dim_clock_chip_spacing)
        val block = binding.dimClockContentBlock
        val burnIn = (DimClockTicker.BURN_IN_AMPLITUDE_DP * resources.displayMetrics.density).toInt()
        val available = width - block.paddingStart - block.paddingEnd - burnIn
        val shown = visibleNotificationCount(chips.size, notificationSlotsFor(available, chipSize, spacing))
        populateChipContainer(row, chips.take(shown))
        val hidden = chips.size - shown
        if (hidden > 0) {
            row.addView(
                textCell(
                    context.getString(R.string.dim_clock_notifications_overflow, hidden),
                    context.getString(R.string.dim_clock_notifications_overflow_cd, hidden),
                ),
            )
        }
    }

    private fun populateChipContainer(container: LinearLayout, chips: List<DimStatusChip>) {
        cancelIconLoads(container)
        container.removeAllViews()
        val inflater = LayoutInflater.from(context)
        chips.forEach { chip ->
            val text = chip.text
            val chipView = if (text != null) {
                textCell(text, chip.contentDescription)
            } else {
                iconCell(inflater, container, chip)
            }
            wireChipTap(chipView, chip)
            container.addView(chipView)
        }
    }

    private fun iconCell(inflater: LayoutInflater, container: LinearLayout, chip: DimStatusChip): View {
        val chipBinding = ItemDimStatusChipBinding.inflate(inflater, container, false)
        val iconView = chipBinding.dimChipIcon
        if (chip.iconResId != 0) {
            iconView.setImageResource(chip.iconResId)
            iconView.imageTintList = ColorStateList.valueOf(glyphColor(chip.highlighted))
        }
        chip.iconLevel?.let(iconView::setImageLevel)
        loadApplicationIcon(chip, iconView, container)
        val badge = chip.badgeText ?: chip.count.takeIf { it > 1 }?.toString()
        chipBinding.dimChipBadge.isVisible = badge != null
        chipBinding.dimChipBadge.text = badge
        chipBinding.dimChipCornerMarker.isVisible = chip.cornerMarkResId != 0
        if (chip.cornerMarkResId != 0) chipBinding.dimChipCornerMarker.setBackgroundResource(chip.cornerMarkResId)
        chipBinding.root.contentDescription = chip.contentDescription
        return chipBinding.root
    }

    /** A highlighted glyph takes the theme's primary colour, as the tray paints a connected device. */
    private fun glyphColor(highlighted: Boolean): Int = if (highlighted) {
        MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary, Color.WHITE)
    } else {
        Color.WHITE
    }

    private fun textCell(text: String, description: String?): TextView {
        val chipSize = resources.getDimensionPixelSize(R.dimen.dim_clock_chip_size)
        return TextView(context).apply {
            this.text = text
            contentDescription = description
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.dim_clock_battery_text_size))
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            includeFontPadding = false
            minWidth = chipSize
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, chipSize).apply {
                marginEnd = resources.getDimensionPixelSize(R.dimen.dim_clock_chip_spacing)
            }
        }
    }

    private fun wireChipTap(chipView: View, chip: DimStatusChip) {
        val router = actionRouter ?: return
        chipView.isClickable = true
        chipView.isFocusable = true
        chipView.setOnClickListener {
            onDimExitRequested?.invoke()
            router.openChip(chip)
        }
    }

    /**
     * S3366: swaps the static fallback for the application's own icon once the loader resolves it.
     * The fallback stays visible until then, so a slow lookup never blanks the chip; the tint and
     * padding are cleared with the real icon because a coloured application glyph needs the chip's
     * full square, exactly as on the launcher strip.
     */
    private fun loadApplicationIcon(chip: DimStatusChip, iconView: ImageView, container: LinearLayout) {
        val packageName = chip.packageName
        val loader = iconLoader
        val scope = findViewTreeLifecycleOwner()?.lifecycleScope
        if (packageName == null || loader == null || scope == null) return
        val job = scope.launch {
            loader.load(packageName)?.let { drawable ->
                iconView.setImageDrawable(drawable)
                iconView.imageTintList = null
                iconView.setPadding(0, 0, 0, 0)
            }
        }
        iconLoadJobs.getOrPut(container) { mutableListOf() }.add(job)
    }

    // A row rebuild drops the old chip views, so their pending loads would only finish into detached views.
    private fun cancelIconLoads(container: LinearLayout) {
        iconLoadJobs.remove(container)?.forEach { it.cancel() }
    }

    /**
     * S3366: the clock block becomes a gesture surface only when a handler owns its semantics.
     * The detector decides direction through the handler (which shares the widget's resolver) and
     * re-applies the style after a handled swipe, so a dial change is visible immediately; the
     * double tap stays the wake-exit over the block, the exit gesture the owner kept as a guard.
     */
    private fun setupClockBlock() {
        val handler = interactionHandler ?: return
        val configuration = ViewConfiguration.get(context)
        binding.dimClockBlock.isClickable = true
        binding.dimClockBlock.isFocusable = true
        binding.dimClockBlock.setOnClickListener {
            handler.onClockTap { onDimExitRequested?.invoke() }
        }
        binding.dimClockBlock.setOnLongClickListener {
            handler.onClockLongPress { onDimExitRequested?.invoke() }
        }
        val detector = GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean =
                    handler.onClockTap { onDimExitRequested?.invoke() }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    onDimExitRequested?.invoke()
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    handler.onClockLongPress { onDimExitRequested?.invoke() }
                }

                override fun onFling(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    velocityX: Float,
                    velocityY: Float,
                ): Boolean {
                    val handled = handler.onFling(
                        distanceX = e2.x - (e1?.x ?: e2.x),
                        distanceY = e2.y - (e1?.y ?: e2.y),
                        velocityX = velocityX,
                        velocityY = velocityY,
                        touchSlop = configuration.scaledPagingTouchSlop.toFloat(),
                        minimumFlingVelocity = configuration.scaledMinimumFlingVelocity.toFloat(),
                    )
                    if (handled) styleProvider?.let { applyStyle(it.getStyle()) }
                    return handled
                }
            },
        )
        binding.dimClockBlock.setOnTouchListener { _, event -> detector.onTouchEvent(event) }
    }

    /**
     * S3366: the battery box becomes a tap target only when a router can open the system
     * battery-usage screen behind it - the same flavor gate the notification chips take.
     */
    private fun setupBatteryBox() {
        val router = actionRouter ?: return
        binding.dimBatteryBox.isClickable = true
        binding.dimBatteryBox.isFocusable = true
        binding.dimBatteryBox.contentDescription =
            context.getString(R.string.app_launch_panel_os_battery)
        binding.dimBatteryBox.setOnClickListener {
            onDimExitRequested?.invoke()
            router.openBatteryUsage()
        }
    }

    /**
     * Applies burn-in translation offset to prevent OLED burn-in.
     */
    fun applyBurnInShift(offsetX: Float, offsetY: Float) {
        binding.dimClockContentBlock.translationX = offsetX
        binding.dimClockContentBlock.translationY = offsetY
    }

    /**
     * Applies auto-fade opacity to the content block.
     */
    fun applyAutoFadeAlpha(alpha: Float) {
        binding.dimClockContentBlock.alpha = alpha
    }

    /**
     * One tick of the accepted extras: fade with idle time and drift the burn-in offset, the shift
     * advancing at its own period even when the cadence tick is faster. Returns the delay until the
     * next tick, computed from the same reading so a deadline cannot slip between the two.
     */
    private fun applyTickerEffects(): Long {
        val now = SystemElapsedClock.nowMillis()
        applyAutoFadeAlpha(ticker.computeAutoFadeAlpha(now))
        val (offsetXDp, offsetYDp) = ticker.updateBurnInOffset(now)
        val density = resources.displayMetrics.density
        applyBurnInShift(offsetXDp * density, offsetYDp * density)
        return ticker.nextDelayMs(currentStyle?.secondsVisible == true, now)
    }

    /**
     * The host DimOverlayView owns every touch while dimmed, so it forwards them here; this view is
     * not clickable and would never see a tap otherwise.
     */
    fun onHostInteraction() {
        ticker.onUserActivity()
        applyAutoFadeAlpha(DimClockTicker.FULL_ALPHA)
    }

    companion object {
        private const val WEEKDAY_FIELD = "EEE "
        private const val BATTERY_WARNING_PERCENT = 30
        private const val BATTERY_CRITICAL_PERCENT = 15

        /**
         * Content padding as start, top, end, bottom (the [Insets] fields read relative). The top shift
         * clears the taller of the status bar and the cutout; the start edge takes the same shift on top
         * of its own safe inset, so the block sits as far in from the side as it sits down from the top.
         */
        internal fun contentPaddingFor(
            barsIgnoringVisibility: Insets,
            cutout: Insets,
            basePadding: Int,
            minimumShift: Int,
            isRtl: Boolean,
        ): Insets {
            val safe = Insets.max(barsIgnoringVisibility, cutout)
            val shift = maxOf(safe.top, minimumShift)
            val startSafe = if (isRtl) safe.right else safe.left
            val endSafe = if (isRtl) safe.left else safe.right
            return Insets.of(
                basePadding + startSafe + shift,
                basePadding + shift,
                basePadding + endSafe,
                basePadding + safe.bottom,
            )
        }

        /** S3475: how many chip slots fit in [availablePx]; the last chip needs no trailing spacing. */
        internal fun notificationSlotsFor(availablePx: Int, chipPx: Int, spacingPx: Int): Int =
            if (availablePx <= 0) 0 else (availablePx + spacingPx) / (chipPx + spacingPx)

        /** S3475: chips drawn out of [total] when [slots] fit; an overflow gives one slot to "N+". */
        internal fun visibleNotificationCount(total: Int, slots: Int): Int = when {
            total <= slots -> total
            slots <= 1 -> 0
            else -> slots - 1
        }

        /** Bolt plus the percent value while charging, the bare number otherwise. */
        internal fun batteryTextFor(percent: Int, isCharging: Boolean): String =
            if (isCharging) "⚡ $percent%" else "$percent%"

        /** The ladder: critical below 15, warning below 30, green while charging, white otherwise. */
        internal fun batteryColorResFor(percent: Int, isCharging: Boolean): Int = when {
            percent < BATTERY_CRITICAL_PERCENT -> R.color.error_color
            percent < BATTERY_WARNING_PERCENT -> R.color.warning_color
            isCharging -> R.color.success_color
            else -> R.color.white
        }
    }
}
