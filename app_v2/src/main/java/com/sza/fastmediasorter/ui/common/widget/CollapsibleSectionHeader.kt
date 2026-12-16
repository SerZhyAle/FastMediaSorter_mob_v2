package com.sza.fastmediasorter.ui.common.widget

import android.content.Context
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.AttributeSet
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.content.res.use
import androidx.core.view.ViewCompat
import androidx.core.view.updateLayoutParams
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.AnimationPolicy

/**
 * Reusable header for collapsible settings groups and similar UI sections.
 *
 * The view owns only its visual expanded state and emits changes to the caller.
 * Persistence and content-container visibility stay outside this component.
 *
 * S5179: the toggle surface ([headerRow]) is an empty view under the header content, not its parent,
 * so the help button and the trailing control are its siblings with targets of their own.
 */
class CollapsibleSectionHeader @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr), HelpableRow {

    private val headerRow: View
    private val contentRow: LinearLayout
    private val helpIcon: ImageButton
    private val help: HelpRowDelegate
    private val chevronView: ImageView
    private val iconView: ImageView
    private val prefixView: TextView
    internal val titleView: TextView
    private val summaryView: TextView
    private val trailingSlot: FrameLayout

    private var expanded = false
    private var titleText: CharSequence = ""
    private var summaryText: CharSequence? = null
    private var expandContentDescriptionText: CharSequence? = null
    private var collapseContentDescriptionText: CharSequence? = null
    private var virtual = false
    private var expandedChangeListener: ((Boolean) -> Unit)? = null
    private var defaultHeaderBackground = background

    /**
     * `true` when the optional help icon is visible.
     */
    override val isHelpVisible: Boolean
        get() = help.isHelpVisible

    init {
        orientation = VERTICAL
        LayoutInflater.from(context).inflate(R.layout.view_collapsible_section_header, this, true)

        headerRow = findViewById(R.id.csh_headerRow)
        contentRow = findViewById(R.id.csh_content)
        helpIcon = findViewById(R.id.csh_iconHelp)
        help = HelpRowDelegate(helpIcon, "CollapsibleSectionHeader")
        chevronView = findViewById(R.id.csh_chevron)
        iconView = findViewById(R.id.csh_icon)
        prefixView = findViewById(R.id.csh_prefix)
        titleView = findViewById(R.id.csh_title)
        summaryView = findViewById(R.id.csh_summary)
        trailingSlot = findViewById(R.id.csh_trailingSlot)
        defaultHeaderBackground = headerRow.background
        // The row, not the widget root, is the node a screen reader lands on, so heading navigation needs it there.
        ViewCompat.setAccessibilityHeading(headerRow, true)
        forwardNextFocusIds()

        applyAttributes(attrs, defStyleAttr)
        renderTitle()
        applyVirtualState()
        updateChevron(animate = false)
        help.syncVisibility()
    }

    /**
     * Updates the header title using a direct text value.
     */
    fun setTitle(text: CharSequence) {
        titleText = text
        renderTitle()
    }

    /**
     * Updates the header title from a string resource.
     */
    fun setTitle(@StringRes resId: Int) {
        setTitle(context.getText(resId))
    }

    /**
     * Sets the optional collapsed-state summary shown under the title, or hides it when null/blank.
     *
     * Summary visibility is independent of the expanded state - the caller decides when to populate it.
     */
    fun setSummary(text: CharSequence?) {
        summaryText = text
        if (text.isNullOrBlank()) {
            summaryView.text = ""
            summaryView.visibility = View.GONE
        } else {
            summaryView.text = text
            summaryView.visibility = View.VISIBLE
        }
        updateHeaderContentDescription()
    }

    /**
     * Resource-backed overload for [setSummary].
     */
    fun setSummary(@StringRes resId: Int) {
        setSummary(context.getText(resId))
    }

    /**
     * Sets an optional leading category icon. Passing `null` hides the icon slot (S0776).
     */
    fun setIcon(icon: Drawable?) {
        iconView.setImageDrawable(icon)
        iconView.visibility = if (icon == null) View.GONE else View.VISIBLE
    }

    /**
     * Sets an optional leading category icon from a drawable resource (S0776).
     */
    fun setIcon(@DrawableRes resId: Int) {
        iconView.setImageResource(resId)
        iconView.visibility = View.VISIBLE
    }

    /**
     * Updates the expanded state.
     *
     * In virtual mode the header is a static label, so expand/collapse is ignored.
     */
    fun setExpanded(expanded: Boolean, notify: Boolean = true) {
        if (virtual || this.expanded == expanded) return
        this.expanded = expanded
        renderTitle()
        updateChevron(animate = notify)
        if (notify) {
            expandedChangeListener?.invoke(expanded)
        }
    }

    /**
     * Returns the current expanded state.
     */
    fun isExpanded(): Boolean = expanded

    /**
     * Registers a listener invoked when the expanded state changes from user interaction
     * or from [setExpanded] with `notify = true`.
     */
    fun setOnExpandedChangeListener(listener: ((Boolean) -> Unit)?) {
        expandedChangeListener = listener
    }

    /**
     * Configures the help tooltip payload and makes the help button available.
     */
    override fun setHelp(@StringRes titleRes: Int, @StringRes messageRes: Int) {
        help.setHelp(titleRes, messageRes)
    }

    /**
     * Overrides the interactive header content descriptions used for collapsed/expanded states.
     */
    fun setExpandCollapseContentDescriptions(
        expandDescription: CharSequence?,
        collapseDescription: CharSequence?,
    ) {
        expandContentDescriptionText = expandDescription
        collapseContentDescriptionText = collapseDescription
        updateHeaderContentDescription()
    }

    /**
     * Resource-backed overload for [setExpandCollapseContentDescriptions].
     */
    fun setExpandCollapseContentDescriptions(
        @StringRes expandResId: Int,
        @StringRes collapseResId: Int,
    ) {
        setExpandCollapseContentDescriptions(
            context.getText(expandResId),
            context.getText(collapseResId),
        )
    }

    /**
     * Shows or hides the help button without dropping the stored help payload.
     */
    override fun setHelpVisible(visible: Boolean) {
        help.setHelpVisible(visible)
    }

    /**
     * Switches between interactive collapsible mode and static virtual-label mode.
     */
    fun setVirtual(virtual: Boolean) {
        if (this.virtual == virtual) return
        this.virtual = virtual
        applyVirtualState()
        renderTitle()
    }

    /**
     * Sets the padding around the header row, in pixels, for hosts that build the header in code and
     * need a tighter row than the default. A trailing control keeps its own size, so the row never
     * becomes lower than that control plus this padding.
     */
    fun setHeaderPadding(horizontalPx: Int, verticalPx: Int) {
        contentRow.setPadding(horizontalPx, verticalPx, horizontalPx, verticalPx)
    }

    /**
     * Sets where D-pad up leaves the header. The focusable row is an inner view, so a next-focus id set on
     * the widget itself would never be read by the focus search.
     */
    fun setHeaderNextFocusUpId(id: Int) {
        headerRow.nextFocusUpId = id
    }

    /** Sets where D-pad down leaves the header; see [setHeaderNextFocusUpId]. */
    fun setHeaderNextFocusDownId(id: Int) {
        headerRow.nextFocusDownId = id
    }

    /**
     * Sets where D-pad right leaves the header. A trailing control lies inside the header row's own bounds, so
     * the geometric focus search never counts it as lying to the right and only an explicit id reaches it.
     */
    fun setHeaderNextFocusRightId(id: Int) {
        headerRow.nextFocusRightId = id
    }

    private fun forwardNextFocusIds() {
        if (nextFocusUpId != NO_ID) headerRow.nextFocusUpId = nextFocusUpId
        if (nextFocusDownId != NO_ID) headerRow.nextFocusDownId = nextFocusDownId
        if (nextFocusLeftId != NO_ID) headerRow.nextFocusLeftId = nextFocusLeftId
        if (nextFocusRightId != NO_ID) headerRow.nextFocusRightId = nextFocusRightId
        if (nextFocusForwardId != NO_ID) headerRow.nextFocusForwardId = nextFocusForwardId
    }

    /**
     * Sets the gap after the chevron and after the leading icon, in pixels, for hosts whose tiles are
     * too narrow for the default gap to leave the title a readable column.
     */
    fun setLeadingSpacing(px: Int) {
        chevronView.updateLayoutParams<ViewGroup.MarginLayoutParams> { marginEnd = px }
        iconView.updateLayoutParams<ViewGroup.MarginLayoutParams> { marginEnd = px }
    }

    /**
     * Sets how the title wraps (a [android.text.Layout] BREAK_STRATEGY_* constant). The default balances lines,
     * which in a narrow tile splits a long word and its count over three short lines; a simple strategy
     * fills the first line and leaves the remainder below.
     */
    fun setTitleBreakStrategy(strategy: Int) {
        titleView.breakStrategy = strategy
    }

    /**
     * Sets how the title hyphenates words wider than the caption column (a [android.text.Layout]
     * HYPHENATION_FREQUENCY_* constant).
     */
    fun setTitleHyphenationFrequency(frequency: Int) {
        titleView.hyphenationFrequency = frequency
    }

    /**
     * Lifts the default three-line cap and its ellipsis, for hosts whose layout must show the whole caption.
     */
    fun setTitleUnbounded() {
        titleView.maxLines = Int.MAX_VALUE
        titleView.ellipsize = null
    }

    /**
     * Overrides the title size, in pixels, for hosts that tile headers in narrow columns.
     */
    fun setTitleTextSizePx(px: Float) {
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_PX, px)
        prefixView.setTextSize(TypedValue.COMPLEX_UNIT_PX, px)
    }

    /**
     * Injects or removes an optional trailing control hosted by this header.
     */
    fun setTrailingControl(view: View?) {
        trailingSlot.removeAllViews()
        if (view == null) {
            trailingSlot.visibility = View.GONE
            return
        }
        (view.parent as? ViewGroup)?.removeView(view)
        trailingSlot.addView(view)
        trailingSlot.visibility = View.VISIBLE
    }

    private fun applyAttributes(attrs: AttributeSet?, defStyleAttr: Int) {
        if (attrs == null) return
        context.obtainStyledAttributes(attrs, R.styleable.CollapsibleSectionHeader, defStyleAttr, 0).use { typedArray ->
            titleText = typedArray.getText(R.styleable.CollapsibleSectionHeader_csh_title) ?: ""
            expanded = typedArray.getBoolean(R.styleable.CollapsibleSectionHeader_csh_expanded, false)
            help.setPayload(
                typedArray.getText(R.styleable.CollapsibleSectionHeader_csh_helpTitle),
                typedArray.getText(R.styleable.CollapsibleSectionHeader_csh_helpMessage),
            )
            virtual = typedArray.getBoolean(R.styleable.CollapsibleSectionHeader_csh_virtual, false)
            setSummary(typedArray.getText(R.styleable.CollapsibleSectionHeader_csh_summary))
            val showHelp = typedArray.getBoolean(R.styleable.CollapsibleSectionHeader_csh_showHelp, false)
            help.applyInitialVisibility(showHelp)

            val iconRes = typedArray.getResourceId(R.styleable.CollapsibleSectionHeader_csh_icon, 0)
            if (iconRes != 0) setIcon(iconRes)

            typedArray.getColorStateList(R.styleable.CollapsibleSectionHeader_csh_titleTextColor)?.let {
                titleView.setTextColor(it)
            }
            typedArray.getColorStateList(R.styleable.CollapsibleSectionHeader_csh_chevronTint)?.let {
                chevronView.imageTintList = it
            }
            typedArray.getColorStateList(R.styleable.CollapsibleSectionHeader_csh_prefixTextColor)?.let {
                prefixView.setTextColor(it)
            }
            if (typedArray.hasValue(R.styleable.CollapsibleSectionHeader_csh_titleTextSize)) {
                val textSizePx = typedArray.getDimension(R.styleable.CollapsibleSectionHeader_csh_titleTextSize, titleView.textSize)
                titleView.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx)
                prefixView.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx)
            }
            if (typedArray.hasValue(R.styleable.CollapsibleSectionHeader_csh_titleBold)) {
                titleView.setTypeface(titleView.typeface, if (typedArray.getBoolean(R.styleable.CollapsibleSectionHeader_csh_titleBold, true)) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            }
            typedArray.getDrawable(R.styleable.CollapsibleSectionHeader_csh_headerBackground)?.let {
                headerRow.background = it
                defaultHeaderBackground = it
            }
            if (typedArray.hasValue(R.styleable.CollapsibleSectionHeader_csh_headerPaddingHorizontal) ||
                typedArray.hasValue(R.styleable.CollapsibleSectionHeader_csh_headerPaddingVertical)
            ) {
                val horizontal = typedArray.getDimensionPixelSize(
                    R.styleable.CollapsibleSectionHeader_csh_headerPaddingHorizontal,
                    contentRow.paddingLeft,
                )
                val vertical = typedArray.getDimensionPixelSize(
                    R.styleable.CollapsibleSectionHeader_csh_headerPaddingVertical,
                    contentRow.paddingTop,
                )
                setHeaderPadding(horizontal, vertical)
            }
            if (typedArray.hasValue(R.styleable.CollapsibleSectionHeader_csh_prefixPaddingEnd)) {
                prefixView.setPaddingRelative(
                    prefixView.paddingStart,
                    prefixView.paddingTop,
                    typedArray.getDimensionPixelSize(
                        R.styleable.CollapsibleSectionHeader_csh_prefixPaddingEnd,
                        prefixView.paddingEnd,
                    ),
                    prefixView.paddingBottom,
                )
            }
        }
    }

    private fun renderTitle() {
        titleView.text = titleText
        updateHeaderContentDescription()
    }

    /**
     * The layout direction is not resolved while the constructor runs [updateChevron], so the chevron
     * is re-applied here once the real direction is known - without animation, it is not a user toggle.
     */
    override fun onRtlPropertiesChanged(layoutDirection: Int) {
        super.onRtlPropertiesChanged(layoutDirection)
        updateChevron(animate = false)
    }

    private fun updateChevron(animate: Boolean) {
        val target = CollapsibleMarker.rotation(expanded, layoutDirection)
        if (animate && AnimationPolicy.isAnimationAllowed) {
            chevronView.animate()
                .rotation(target)
                .setDuration(ROTATION_ANIMATION_DURATION_MS)
                .start()
        } else {
            chevronView.animate().cancel()
            chevronView.rotation = target
        }
    }

    private fun updateHeaderContentDescription() {
        if (virtual) {
            headerRow.contentDescription = withSummary(titleView.text)
            return
        }
        val baseDescription = if (expanded) {
            collapseContentDescriptionText ?: titleView.text
        } else {
            expandContentDescriptionText ?: titleView.text
        }
        val stateText = context.getText(
            if (expanded) R.string.collapsible_section_state_expanded
            else R.string.collapsible_section_state_collapsed,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            headerRow.contentDescription = withSummary(baseDescription)
            ViewCompat.setStateDescription(headerRow, stateText)
        } else {
            // setStateDescription is not announced by TalkBack below API 30, so fold the state into contentDescription.
            headerRow.contentDescription = withSummary("$baseDescription, $stateText")
        }
    }

    /**
     * S2865: the summary text view carries `importantForAccessibility=no`, so folding it into the
     * header description here is the only way a screen reader announces it - beside the title,
     * never as an orphan node of its own.
     */
    private fun withSummary(base: CharSequence): CharSequence =
        if (summaryText.isNullOrBlank()) base else "$base, $summaryText"

    private fun applyVirtualState() {
        headerRow.background = if (virtual) null else defaultHeaderBackground
        chevronView.visibility = if (virtual) View.GONE else View.VISIBLE
        if (virtual) {
            headerRow.setOnClickListener(null)
            headerRow.isClickable = false
            headerRow.isFocusable = false
        } else {
            headerRow.setOnClickListener {
                setExpanded(!expanded)
            }
            headerRow.isClickable = true
            headerRow.isFocusable = true
        }
        helpIcon.nextFocusForwardId = headerRow.id
    }

    companion object {
        private const val ROTATION_ANIMATION_DURATION_MS = 150L
    }
}
