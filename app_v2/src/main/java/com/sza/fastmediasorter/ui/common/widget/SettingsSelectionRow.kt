package com.sza.fastmediasorter.ui.common.widget

import android.content.Context
import android.graphics.drawable.Drawable
import android.text.TextUtils
import android.util.AttributeSet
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
import androidx.core.view.updateLayoutParams
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ViewSettingsSelectionRowBinding
import com.sza.fastmediasorter.utils.widestUnbreakableRunPx
import kotlin.math.ceil

/**
 * Canonical reusable clickable selection row for settings fragments and forms.
 *
 * Layout: optional leading icon, text group (title + helper inline, subtitle below),
 * trailing value text, optional trailing control slot, and a trailing chevron.
 *
 * The whole row is one focus/click target. The help-icon chrome is the shared
 * [HelpRowDelegate]; it is hidden without a payload, without breaking the layout. Hosts
 * supply a row-click listener instead of wiring nested click handlers.
 *
 * Navigation mode (`ssr_navMode`) swaps the trailing chevron for a real forward arrow pinned to the
 * row's end edge, for rows that open another screen/activity/dialog; value rows keep the chevron.
 *
 * Inside a [SettingsValueRowGroup] the row shares one label column with its siblings, so their values
 * line up while each value still sits right beside its own caption - see [applyLabelColumnWidth].
 *
 * Outside a label column a value that would split a word beside its caption moves under the caption
 * instead, the form [SettingsDropdownRow] already has - see [setValueStacked] and
 * [SettingsValueStackPolicy] (S4788).
 *
 * Public XML attributes use the `ssr_` prefix (see `attrs.xml`).
 *
 * @see docs/ARCHITECTURE.md § "UI Patterns - Trigger Row".
 */
class SettingsSelectionRow @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr), LabelColumnRow, HelpableRow {

    // S1693: the row reads its own children through the generated binding, like SettingsDropdownRow.
    private val binding = ViewSettingsSelectionRowBinding.inflate(LayoutInflater.from(context), this)

    private val iconView: ImageView = binding.ssrIcon
    private val titleView: TextView = binding.ssrTitle
    private val subtitleView: TextView = binding.ssrSubtitle
    private val valueView: TextView = binding.ssrValue
    private val helpIcon: ImageButton = binding.ssrIconHelp
    private val helpSlot: View = binding.ssrHelpSlot
    private val help = HelpRowDelegate(helpIcon, "SettingsSelectionRow", helpSlot)
    private val chevronView: ImageView = binding.ssrChevron
    private val trailingSlot: FrameLayout = binding.ssrTrailingSlot
    private val helpTarget = HelpTargetPlacer(this, helpIcon, helpSlot) { listOf(trailingSlot) }

    private var rowClickListener: ((View) -> Unit)? = null

    /** Whether this row asked to hug its content to the left; honoured only while it has no subtitle. */
    private var hugContentRequested = false

    /** Whether the trailing chevron stays pinned to the row's end edge regardless of value width. */
    private var pinChevronEnd = false

    /** Last form [applyTextGroupWidth] applied; null until the first call. */
    private var textGroupHugged: Boolean? = null

    /** Width of the shared label column [applyLabelColumnWidth] applied; zero while the row sizes itself. */
    private var labelColumnWidthPx = 0

    /** Whether the value sits under the caption instead of beside it. */
    private var valueStacked = false

    /**
     * `true` when the optional help icon is visible.
     */
    override val isHelpVisible: Boolean
        get() = help.isHelpVisible

    init {
        orientation = HORIZONTAL
        gravity = android.view.Gravity.CENTER_VERTICAL
        minimumHeight = resources.getDimensionPixelSize(R.dimen.button_height)
        isClickable = true
        isFocusable = true
        if (background == null) {
            // Provide the standard ripple feedback on row taps so the whole row reads as one control.
            val outValue = android.util.TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
            setBackgroundResource(outValue.resourceId)
        }
        bindRowClick()
        applyAttributes(attrs, defStyleAttr)
        help.syncVisibility()
    }

    /**
     * Sets the row title from a raw text value.
     */
    fun setTitle(text: CharSequence) {
        titleView.text = text
        contentDescription = text
    }

    /**
     * Sets the row title from a string resource.
     */
    fun setTitle(@StringRes resId: Int) {
        setTitle(context.getText(resId))
    }

    /**
     * Sets the trailing value text. Empty/null hides it without breaking row layout.
     */
    fun setValue(text: CharSequence?) {
        if (text.isNullOrEmpty()) {
            valueView.text = ""
            valueView.visibility = View.GONE
        } else {
            valueView.text = text
            valueView.visibility = View.VISIBLE
        }
    }

    /**
     * Sets the subtitle text. Empty/null hides the subtitle without breaking row layout.
     */
    fun setSubtitle(text: CharSequence?) {
        if (text.isNullOrEmpty()) {
            subtitleView.text = ""
            subtitleView.visibility = View.GONE
        } else {
            subtitleView.text = text
            subtitleView.visibility = View.VISIBLE
        }
        applyTextGroupWidth()
    }

    /**
     * Sets the subtitle from a string resource.
     */
    fun setSubtitle(@StringRes resId: Int) {
        setSubtitle(context.getText(resId))
    }

    /**
     * Sets an optional leading icon. Passing `null` hides the icon slot.
     */
    fun setIcon(icon: Drawable?) {
        iconView.setImageDrawable(icon)
        iconView.visibility = if (icon == null) View.GONE else View.VISIBLE
    }

    /**
     * Sets an optional leading icon from a drawable resource.
     */
    fun setIcon(@DrawableRes resId: Int) {
        iconView.setImageResource(resId)
        iconView.visibility = View.VISIBLE
    }

    /**
     * Stores the help payload and makes the help icon available.
     */
    override fun setHelp(@StringRes titleRes: Int, @StringRes messageRes: Int) {
        help.setHelp(titleRes, messageRes)
    }

    /**
     * Shows or hides the help icon without dropping the stored help payload.
     * Hidden when no payload is configured regardless of the requested value.
     */
    override fun setHelpVisible(visible: Boolean) {
        help.setHelpVisible(visible)
    }

    /**
     * Shows or hides the trailing chevron.
     */
    fun setChevronVisible(visible: Boolean) {
        chevronView.visibility = if (visible) View.VISIBLE else View.GONE
    }

    /**
     * Pins the trailing chevron to the end edge regardless of value text width while keeping
     * caption and value adjacent on the left.
     */
    fun setPinChevronEnd(enabled: Boolean) {
        pinChevronEnd = enabled
        applyTextGroupWidth()
    }

    /**
     * Switches the trailing glyph between value mode (default chevron) and navigation mode
     * (real forward arrow). Navigation arrows line up at the row's end edge, so rows with and without
     * a subtitle read as one column; the row keeps the compact inline height. Intended for
     * inflate-time configuration of rows that open another screen/activity/dialog.
     */
    fun setNavigationMode(enabled: Boolean) {
        if (enabled) {
            chevronView.setImageResource(R.drawable.ic_arrow_forward)
            chevronView.visibility = View.VISIBLE
            minimumHeight = resources.getDimensionPixelSize(R.dimen.touch_target_min_height)
            setPinChevronEnd(true)
        } else {
            chevronView.setImageResource(R.drawable.ic_chevron_right)
        }
    }

    /**
     * Registers the listener invoked when the row is clicked. Replaces any previous listener.
     */
    fun setOnRowClickListener(listener: ((View) -> Unit)?) {
        rowClickListener = listener
    }

    /**
     * Injects or removes an optional trailing control hosted by this row.
     * Passing `null` clears the slot and hides it.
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

    /**
     * Forwards enabled state to children so the row reads as one control.
     */
    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        help.setEnabled(enabled)
        titleView.isEnabled = enabled
        subtitleView.isEnabled = enabled
        valueView.isEnabled = enabled
        alpha = if (enabled) 1f else 0.5f
    }

    /**
     * S4711: in the hug form the text group is `wrap_content` and measured before the fixed-size
     * chevron, so a long value used to take the whole row and lay the chevron out past its end. The
     * group is capped to what the leading icon, trailing slot and chevron leave, so the value wraps
     * inside the row instead. The cap goes into the `LayoutParams.width` field, never through
     * `setLayoutParams`, which would request another pass from inside this one.
     */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            setValueStacked(shouldStackValue(widthMeasureSpec))
        }
        if (textGroupHugged == true) capHuggedTextGroup(widthMeasureSpec)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        // The help target needs the full 48 dp inside the row bounds (S5185 ADR-5).
        val floor = helpTarget.heightFloor()
        if (measuredHeight < floor) {
            setMeasuredDimension(measuredWidth, resolveSize(floor, heightMeasureSpec))
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        helpTarget.place()
    }

    private fun capHuggedTextGroup(widthMeasureSpec: Int) {
        val group = binding.ssrTextGroup
        val params = group.layoutParams as LayoutParams
        if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            params.width = LayoutParams.WRAP_CONTENT
            return
        }
        val unbounded = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        val available = MeasureSpec.getSize(widthMeasureSpec) - paddingStart - paddingEnd -
            params.marginStart - params.marginEnd - widthBesideTextGroup()
        params.width = LayoutParams.WRAP_CONTENT
        group.measure(unbounded, unbounded)
        if (group.measuredWidth > available) {
            params.width = available.coerceAtLeast(0)
        }
    }

    /** What the leading icon, trailing slot and chevron take of the row, margins included. */
    private fun widthBesideTextGroup(): Int {
        val group = binding.ssrTextGroup
        val unbounded = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        var used = 0
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            if (child === group || child.visibility == View.GONE) continue
            val childParams = child.layoutParams as LayoutParams
            val width = if (childParams.width >= 0) {
                childParams.width
            } else {
                child.measure(unbounded, unbounded)
                child.measuredWidth
            }
            used += width + childParams.marginStart + childParams.marginEnd
        }
        return used
    }

    /**
     * S4788: whether the value must leave the caption's line. The caption cluster is measured first and
     * keeps what its caption needs, so at a large font scale the value was left a column narrower than
     * its own longest word and the line breaker split the word. A row in a label column is never asked:
     * the group applied that column because every value fits at full length.
     *
     * Every input is an unbounded natural width or the row width, never the width this method's own
     * result produces, so the answer cannot flip back and forth between two passes.
     */
    private fun shouldStackValue(widthMeasureSpec: Int): Boolean {
        if (valueView.visibility == View.GONE || labelColumnWidthPx > 0) return false
        val gap = resources.getDimensionPixelSize(R.dimen.settings_value_gap)
        val content = MeasureSpec.getSize(widthMeasureSpec) - paddingStart - paddingEnd
        val besideRoom = content - widthBesideTextGroup() - measureTitleClusterNaturalWidth() - gap
        val text = valueView.text ?: ""
        val natural = ceil(valueView.paint.measureText(text, 0, text.length)).toInt() +
            valueView.compoundPaddingLeft + valueView.compoundPaddingRight
        return SettingsValueStackPolicy.shouldStack(content, besideRoom, natural, valueView.widestUnbreakableRunPx())
    }

    /**
     * Moves the value under the caption or back beside it. Called from [onMeasure], so it touches the
     * layout only when the form flips - the pass that flips it measures the new form directly. A stacked
     * value needs the whole row width below the caption, so the text group stops hugging then and the
     * chevron stays at the row's end.
     */
    private fun setValueStacked(stacked: Boolean) {
        if (stacked == valueStacked) return
        valueStacked = stacked
        binding.ssrTitleLine.orientation = if (stacked) VERTICAL else HORIZONTAL
        valueView.updateLayoutParams<LinearLayout.LayoutParams> {
            marginStart = if (stacked) 0 else resources.getDimensionPixelSize(R.dimen.settings_value_gap)
        }
        applyTextGroupWidth()
        binding.ssrTitleLineSpacer.visibility = if (textGroupHugged == true || stacked) View.GONE else View.VISIBLE
    }

    private fun bindRowClick() {
        setOnClickListener { view ->
            if (!isEnabled) return@setOnClickListener
            rowClickListener?.invoke(view)
        }
    }

    private fun applyAttributes(attrs: AttributeSet?, defStyleAttr: Int) {
        if (attrs == null) return
        context.obtainStyledAttributes(attrs, R.styleable.SettingsSelectionRow, defStyleAttr, 0).use { typedArray ->
            setTitle(typedArray.getText(R.styleable.SettingsSelectionRow_ssr_title) ?: "")
            setValue(typedArray.getText(R.styleable.SettingsSelectionRow_ssr_value))
            setSubtitle(typedArray.getText(R.styleable.SettingsSelectionRow_ssr_subtitle))
            val iconRes = typedArray.getResourceId(R.styleable.SettingsSelectionRow_ssr_icon, 0)
            if (iconRes != 0) setIcon(iconRes)
            help.setPayload(
                typedArray.getText(R.styleable.SettingsSelectionRow_ssr_helpTitle),
                typedArray.getText(R.styleable.SettingsSelectionRow_ssr_helpMessage),
            )
            val showHelp = typedArray.getBoolean(R.styleable.SettingsSelectionRow_ssr_showHelp, false)
            help.applyInitialVisibility(showHelp)
            val showChevron = typedArray.getBoolean(R.styleable.SettingsSelectionRow_ssr_showChevron, true)
            chevronView.visibility = if (showChevron) View.VISIBLE else View.GONE
            pinChevronEnd = typedArray.getBoolean(R.styleable.SettingsSelectionRow_ssr_pinChevronEnd, false)
            // S0644: value-row etalon - the trailing chevron sits right after the text instead of being
            // pushed to the screen edge. Applied by default to single-line rows (no subtitle); a row with a
            // subtitle keeps the full-width text group so the subtitle is not truncated - which
            // applyTextGroupWidth now also enforces for the navigation and inline modes below, the two
            // paths that used to reach the collapse regardless (S1565).
            if (subtitleView.visibility == View.GONE) {
                collapseContentToLeft()
            }
            if (typedArray.getBoolean(R.styleable.SettingsSelectionRow_ssr_inline, false)) {
                applyInlineLayout()
            }
            if (typedArray.getBoolean(R.styleable.SettingsSelectionRow_ssr_navMode, false)) {
                setNavigationMode(true)
            }
        }
    }

    /**
     * Collapses the row to hug its content: the text group stops stretching so the chevron sits
     * right after the value. Used for dense landscape rows (S0618 follow-up), which still keep a
     * full touch target instead of the taller wide-screen band (S5359).
     */
    private fun applyInlineLayout() {
        minimumHeight = resources.getDimensionPixelSize(R.dimen.touch_target_min_height)
        collapseContentToLeft()
    }

    private fun iconSlotWidth(): Int = if (iconView.visibility == View.VISIBLE) {
        resources.getDimensionPixelSize(R.dimen.settings_help_icon_size) +
            resources.getDimensionPixelSize(R.dimen.settings_help_icon_margin)
    } else {
        0
    }

    private fun measureTitleClusterNaturalWidth(): Int {
        val unbounded = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        titleView.measure(unbounded, unbounded)
        var width = titleView.measuredWidth
        if (helpSlot.visibility == View.VISIBLE) {
            width += resources.getDimensionPixelSize(R.dimen.settings_help_icon_size) +
                resources.getDimensionPixelSize(R.dimen.settings_help_icon_margin)
        }
        return width
    }

    /**
     * Natural width of the leading icon, title and help icon, measured unconstrained so an already
     * applied column width is never fed back to [SettingsValueRowGroup]. Including the icon slot
     * keeps values aligned with [SettingsDropdownRow], whose icon lives inside its title cluster.
     */
    override fun measureLabelNaturalWidth(): Int = iconSlotWidth() + measureTitleClusterNaturalWidth()

    /**
     * Width of the value plus the trailing chevron and their gaps - what the row needs to the right
     * of its label column.
     */
    override fun measureTrailingNaturalWidth(): Int {
        val unbounded = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        var width = resources.getDimensionPixelSize(R.dimen.margin_medium)
        if (valueView.visibility != View.GONE) {
            valueView.measure(unbounded, unbounded)
            width += resources.getDimensionPixelSize(R.dimen.settings_value_gap) +
                valueView.measuredWidth
        }
        if (chevronView.visibility != View.GONE) {
            width += resources.getDimensionPixelSize(R.dimen.settings_help_icon_size) +
                resources.getDimensionPixelSize(R.dimen.settings_help_icon_margin)
        }
        return width
    }

    /**
     * Pins the label column so the value starts where its siblings' values start. The value still
     * follows the label immediately - the column is sized by the longest caption, not by the row -
     * and carries a readable gap, because on the longest row the column ends exactly where the
     * caption does and the two texts would otherwise touch.
     * Zero restores the row's own hug layout, for when the group decided a column does not fit.
     */
    override fun applyLabelColumnWidth(widthPx: Int) {
        val column = widthPx > 0
        labelColumnWidthPx = widthPx
        titleView.maxLines = if (column) 1 else Int.MAX_VALUE
        titleView.ellipsize = if (column) TextUtils.TruncateAt.END else null
        // The leading icon sits outside ssr_titleCluster, so subtract its slot from the shared width.
        val clusterWidth = (widthPx - iconSlotWidth()).coerceAtLeast(0)
        binding.ssrTitleCluster.updateLayoutParams<LinearLayout.LayoutParams> {
            width = if (column) clusterWidth else LayoutParams.WRAP_CONTENT
            weight = 0f
            marginEnd = if (column) resources.getDimensionPixelSize(R.dimen.margin_medium) else 0
        }
    }

    /**
     * S0644: pins the trailing chevron right after the text by collapsing the text group so it stops
     * stretching to the full row width. Kept separate from [applyInlineLayout] so the value-row
     * etalon can hug content to the left without also shrinking its touch-target band to the
     * minimum that [applyInlineLayout] sets for dense landscape rows.
     */
    private fun collapseContentToLeft() {
        hugContentRequested = true
        applyTextGroupWidth()
    }

    /**
     * Resolves the hug-left request against the subtitle, which cannot both hold.
     *
     * S1565: the collapse makes the text group `wrap_content`, and a `wrap_content` `LinearLayout`
     * sizes itself from its non-`MATCH_PARENT` children alone - here the title line - then
     * re-measures the `MATCH_PARENT` subtitle at that narrower width while forcing the height it had
     * at the wider one, so the subtitle is cut mid-sentence with no ellipsis instead of wrapping.
     * [applyAttributes] already skipped the collapse for a subtitle row, but navigation mode, which
     * then hugged too, reached it through [applyInlineLayout] - which is what shipped a row whose
     * second half no user ever saw, in both orientations. Resolving it here rather than at each caller also makes the
     * order independent: a host that sets the subtitle after inline mode gets the same layout.
     *
     * S4788: a stacked value ([setValueStacked]) also ends the hug, because the value below the caption
     * needs the row's whole width and the chevron belongs at the row's end then.
     */
    private fun applyTextGroupWidth() {
        val hug = hugContentRequested && !pinChevronEnd && subtitleView.visibility == View.GONE && !valueStacked
        // The subtitle is rewritten on every settings emission, and updateLayoutParams always requests
        // a layout pass - so re-apply only when the form actually changes.
        if (hug == textGroupHugged) return
        textGroupHugged = hug
        binding.ssrTextGroup.updateLayoutParams<LayoutParams> {
            width = if (hug) LayoutParams.WRAP_CONTENT else 0
            weight = if (hug) 0f else 1f
        }
        binding.ssrTitleLine.updateLayoutParams<ViewGroup.LayoutParams> {
            width = if (hug) ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT
        }
        binding.ssrTitleLineSpacer.visibility = if (hug || valueStacked) View.GONE else View.VISIBLE
    }
}
