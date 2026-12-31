package com.sza.fastmediasorter.ui.common.widget

import android.content.Context
import android.content.res.TypedArray
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Parcelable
import android.util.AttributeSet
import android.util.SparseArray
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
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.google.android.material.materialswitch.MaterialSwitch
import com.sza.fastmediasorter.R

/**
 * Canonical reusable switch/toggle row for settings fragments and forms.
 *
 * Layout: switch (leftmost), text group (title + helper inline, subtitle below),
 * optional trailing action slot for the rare row that needs a secondary action.
 *
 * The view owns visual state only - checked persistence stays outside the component.
 * Tapping anywhere on the row toggles the switch. The helper icon chrome is the shared
 * [HelpRowDelegate]; it is hidden without a payload, without breaking the layout.
 *
 * Public XML attributes use the `str_` prefix (see `attrs.xml`).
 *
 * @see docs/ARCHITECTURE.md § "UI Patterns - Trigger Row" (Pattern A).
 */
class SettingsToggleRow @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr), HelpableRow {

    private val switchView: MaterialSwitch
    private val iconView: ImageView
    private val titleView: TextView
    internal val subtitleView: TextView
    private val help: HelpRowDelegate
    private val trailingSlot: FrameLayout
    private val textGroup: LinearLayout
    private val titleLineSpacer: View
    private val helpTarget: HelpTargetPlacer

    private var checkedChangeListener: ((Boolean) -> Unit)? = null

    /**
     * Current checked state of the embedded switch.
     */
    var isChecked: Boolean
        get() = switchView.isChecked
        set(value) {
            switchView.isChecked = value
        }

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
        LayoutInflater.from(context).inflate(R.layout.view_settings_toggle_row, this, true)

        switchView = findViewById(R.id.str_switch)
        iconView = findViewById(R.id.str_icon)
        titleView = findViewById(R.id.str_title)
        subtitleView = findViewById(R.id.str_subtitle)
        val helpButton = findViewById<ImageButton>(R.id.str_iconHelp)
        val helpSlot = findViewById<View>(R.id.str_helpSlot)
        help = HelpRowDelegate(helpButton, "SettingsToggleRow", helpSlot)
        trailingSlot = findViewById(R.id.str_trailingSlot)
        helpTarget = HelpTargetPlacer(this, helpButton, helpSlot) { listOf(trailingSlot) }
        textGroup = findViewById(R.id.str_textGroup)
        titleLineSpacer = findViewById(R.id.str_titleLineSpacer)

        bindRowClicks()
        bindAccessibility()
        applyAttributes(attrs, defStyleAttr)
        help.syncVisibility()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val floor = helpTarget.heightFloor()
        if (measuredHeight < floor) {
            setMeasuredDimension(measuredWidth, resolveSize(floor, heightMeasureSpec))
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        helpTarget.place()
    }

    override fun dispatchSaveInstanceState(container: SparseArray<Parcelable>) = dispatchFreezeSelfOnly(container)

    override fun dispatchRestoreInstanceState(container: SparseArray<Parcelable>) = dispatchThawSelfOnly(container)

    override fun onSaveInstanceState(): Parcelable =
        RowSavedState.wrap(super.onSaveInstanceState()) { putBoolean(STATE_CHECKED, isChecked) }

    // Silent: the listener stands for the user's own tap, and most hosts write the value to the settings.
    override fun onRestoreInstanceState(state: Parcelable?) {
        super.onRestoreInstanceState(RowSavedState.superStateOf(state))
        if (state is Bundle) setCheckedSilently(state.getBoolean(STATE_CHECKED, isChecked))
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
    }

    /**
     * Sets the subtitle from a string resource.
     */
    fun setSubtitle(@StringRes resId: Int) {
        setSubtitle(context.getText(resId))
    }

    /**
     * Sets an optional leading feature icon. Passing `null` hides the icon slot (S0776).
     * S2390: clears the theme tint so full-color Drawables (e.g. launcher icons)
     * display in their natural colors rather than being converted into monochrome white silhouettes.
     */
    fun setIcon(icon: Drawable?) {
        iconView.imageTintList = null
        iconView.clearColorFilter()
        iconView.setImageDrawable(icon)
        iconView.visibility = if (icon == null) View.GONE else View.VISIBLE
    }

    /**
     * Sets an optional leading feature icon from a drawable resource (S0776).
     * S2390: applies the standard themed color for vector glyphs.
     */
    fun setIcon(@DrawableRes resId: Int) {
        val typedValue = android.util.TypedValue()
        context.theme.resolveAttribute(com.google.android.material.R.attr.colorOnSurfaceVariant, typedValue, true)
        iconView.imageTintList = android.content.res.ColorStateList.valueOf(typedValue.data)
        iconView.setImageResource(resId)
        iconView.visibility = View.VISIBLE
    }

    /**
     * Stores the help payload and makes the help icon available.
     * Call [setHelpVisible] (false) to hide without dropping the payload.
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
     * Registers a listener invoked when the embedded switch changes state.
     * Replaces any previously registered listener.
     */
    fun setOnCheckedChangeListener(listener: ((Boolean) -> Unit)?) {
        checkedChangeListener = listener
    }

    /**
     * Sets the checked state without invoking the change listener.
     */
    fun setCheckedSilently(value: Boolean) {
        val listener = checkedChangeListener
        checkedChangeListener = null
        switchView.isChecked = value
        checkedChangeListener = listener
    }

    /**
     * Forwards enabled state to all interactive children so the row reads as one control.
     */
    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        switchView.isEnabled = enabled
        iconView.isEnabled = enabled
        help.setEnabled(enabled)
        titleView.isEnabled = enabled
        subtitleView.isEnabled = enabled
        alpha = if (enabled) 1f else 0.5f
    }

    /**
     * Switches the row between the default "stretch-to-parent" layout and a compact layout
     * that hugs the title/subtitle so a trailing sibling (placed outside this row) sits
     * immediately next to the label rather than at the far right edge of the container.
     *
     * Default (`false`) keeps the canonical Trigger Row look: the text group has `weight=1`
     * and the title-line spacer pushes the helper icon next to the title. Setting `true`
     * collapses both weights, forces text to `wrap_content`, and lets the host LinearLayout
     * arrange this row plus a sibling button on a single tight line.
     *
     * Used by VR settings (S0249) where the "Test Immersive" button must sit next to the
     * master toggle row, not at the right edge in landscape.
     */
    fun setHugsTextContent(hug: Boolean) {
        val textGroupParams = textGroup.layoutParams as LayoutParams
        textGroupParams.width = if (hug) LayoutParams.WRAP_CONTENT else 0
        textGroupParams.weight = if (hug) 0f else 1f
        textGroup.layoutParams = textGroupParams

        val spacerParams = titleLineSpacer.layoutParams as LayoutParams
        spacerParams.weight = if (hug) 0f else 1f
        titleLineSpacer.layoutParams = spacerParams

        val subtitleParams = subtitleView.layoutParams as LayoutParams
        subtitleParams.width = if (hug) LayoutParams.WRAP_CONTENT else LayoutParams.MATCH_PARENT
        subtitleView.layoutParams = subtitleParams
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

    private fun bindRowClicks() {
        setOnClickListener {
            if (!isEnabled) return@setOnClickListener
            switchView.isChecked = !switchView.isChecked
        }
        // The native CheckedChangeListener fires for both programmatic and user-driven changes;
        // setCheckedSilently temporarily detaches it to suppress programmatic notifications.
        switchView.setOnCheckedChangeListener { _, value ->
            checkedChangeListener?.invoke(value)
        }
    }

    // The row, not the inner control, is the focus stop, so the row must carry the control's role and state.
    private fun bindAccessibility() {
        ViewCompat.setAccessibilityDelegate(
            this,
            object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = android.widget.Switch::class.java.name
                    info.isCheckable = true
                    info.isChecked = switchView.isChecked
                }
            },
        )
    }

    private fun applyAttributes(attrs: AttributeSet?, defStyleAttr: Int) {
        if (attrs == null) return
        context.obtainStyledAttributes(attrs, R.styleable.SettingsToggleRow, defStyleAttr, 0).use { typedArray ->
            val title = typedArray.getText(R.styleable.SettingsToggleRow_str_title) ?: ""
            setTitle(title)
            setSubtitle(typedArray.getText(R.styleable.SettingsToggleRow_str_subtitle))
            help.setPayload(
                typedArray.getText(R.styleable.SettingsToggleRow_str_helpTitle),
                typedArray.getText(R.styleable.SettingsToggleRow_str_helpMessage)
            )
            help.applyInitialVisibility(typedArray.getBoolean(R.styleable.SettingsToggleRow_str_showHelp, false))
            val initiallyChecked = typedArray.getBoolean(R.styleable.SettingsToggleRow_str_checked, false)
            switchView.isChecked = initiallyChecked
            val iconRes = typedArray.getResourceId(R.styleable.SettingsToggleRow_str_icon, 0)
            if (iconRes != 0) setIcon(iconRes)
            applyTextSize(titleView, typedArray, R.styleable.SettingsToggleRow_str_titleTextSize)
            applyTextSize(subtitleView, typedArray, R.styleable.SettingsToggleRow_str_subtitleTextSize)
            if (typedArray.getBoolean(R.styleable.SettingsToggleRow_str_switchEnd, false)) {
                placeSwitchAtEnd()
            }
        }
    }

    private fun placeSwitchAtEnd() {
        removeView(switchView)
        addView(switchView)
        val params = switchView.layoutParams as LayoutParams
        params.marginStart = resources.getDimensionPixelSize(R.dimen.settings_switch_margin_end)
        params.marginEnd = 0
        switchView.layoutParams = params
    }

    private fun applyTextSize(view: TextView, typedArray: TypedArray, index: Int) {
        if (typedArray.hasValue(index)) {
            view.setTextSize(TypedValue.COMPLEX_UNIT_PX, typedArray.getDimension(index, view.textSize))
        }
    }

    private companion object {
        const val STATE_CHECKED = "rowChecked"
    }
}
