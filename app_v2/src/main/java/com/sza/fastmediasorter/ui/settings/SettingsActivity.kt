package com.sza.fastmediasorter.ui.settings

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.tabs.TabLayout
import com.google.android.material.tabs.TabLayoutMediator
import com.sza.fastmediasorter.BuildConfig
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.debug.StrictModeHelper
import com.sza.fastmediasorter.core.orientation.isWideLayout
import com.sza.fastmediasorter.core.ui.BaseActivity
import com.sza.fastmediasorter.core.util.AnimationPolicy
import com.sza.fastmediasorter.databinding.ActivitySettingsBinding
import com.sza.fastmediasorter.ui.common.help.HelpOpenManager
import com.sza.fastmediasorter.ui.common.help.HelpTooltipManager
import com.sza.fastmediasorter.ui.common.input.FocusDirection
import com.sza.fastmediasorter.ui.common.input.UiSurface
import com.sza.fastmediasorter.ui.delivery.ExtensionsManagerFragment
import com.sza.fastmediasorter.ui.exchange.MyDevicesActivity
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlActivity
import com.sza.fastmediasorter.ui.scheduledops.ScheduledOperationsActivity
import com.sza.fastmediasorter.ui.settings.fragments.BaseSettingsFragment
import com.sza.fastmediasorter.ui.settings.fragments.MediaSettingsFragment
import com.sza.fastmediasorter.ui.settings.fragments.PermissionsManagementFragment
import com.sza.fastmediasorter.utils.collectOnLifecycle
import com.sza.fastmediasorter.utils.dimenIgnoringFontScale
import com.sza.fastmediasorter.utils.getStatusBarHeightSafe
import com.sza.fastmediasorter.utils.isShortWindowSearchTyping
import com.sza.fastmediasorter.utils.keepLongestWordOnOneLine
import com.sza.fastmediasorter.utils.matchStatusBarIconsToHeader
import com.sza.fastmediasorter.utils.matchSystemBarIconsToBackground
import com.sza.fastmediasorter.utils.setStatusBarHidden
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import kotlin.math.max

@AndroidEntryPoint
class SettingsActivity : BaseActivity<ActivitySettingsBinding>() {

    // S1784: deliberately NOT a sensitive screen, reversing S1045.
    //
    // S1045 secured the whole window because the Authorization tab shows the default user and password in
    // plaintext. The owner overruled that on 2026-08-17: "ничего тут сенситив нет, а пароль по умолчанию
    // личная проблема пользователя". The cost was concrete and one-sided - FLAG_SECURE blanks every
    // screenshot of the settings screen, so neither a bug report nor a device-test artefact could ever
    // show it, which is why the UI evidence gate has a black-frame branch at all.
    //
    // The two screens that hold a resource's own credentials - adding a resource and editing one - keep
    // the flag, so `secureSensitiveScreens` still means what it says.

    // S0245: flavor-supplied extra Settings tabs (currently only the VR flavor adds an entry).
    @Inject lateinit var settingsTabExtensions: Set<@JvmSuppressWildcards SettingsTabExtension>

    // S0284: auto-indexed settings search registry (replaces the static SettingsSearchRegistry object).
    @Inject lateinit var settingsSearchRegistry: com.sza.fastmediasorter.ui.settings.search.SettingsSearchRegistry

    private val viewModel: SettingsViewModel by viewModels()
    private val searchAdapter = SettingsSearchAdapter(::onSearchResultSelected)
    private var searchDebounceJob: Job? = null

    // Captured in onCreate because setupViews() runs deferred, after the first frame, with no bundle.
    private var searchStateToRestore: Bundle? = null
    private val keyboardManager =
        SettingsKeyboardNavigationManager(object : SettingsKeyboardNavigationManager.Callback {
            override fun switchTab(delta: Int) {
                binding.viewPager.currentItem = (binding.viewPager.currentItem + delta)
                    .coerceIn(0, (binding.viewPager.adapter?.itemCount ?: 1) - 1)
            }
            override fun tabCount(): Int = binding.viewPager.adapter?.itemCount ?: 0
            override fun currentTab(): Int = binding.viewPager.currentItem
            override fun openSearchOverlay() = this@SettingsActivity.openSearchOverlay()
            override fun closeSearchOverlay() = this@SettingsActivity.closeSearchOverlay()
            override fun isSearchVisible(): Boolean = binding.searchOverlay.isVisible
            override fun isTextEditorFocused(): Boolean =
                (currentFocus as? android.widget.TextView)?.onCheckIsTextEditor() == true
            override fun clearFocusedTextEditor(): Boolean {
                val focusedView = currentFocus ?: return false
                if ((focusedView as? android.widget.TextView)?.onCheckIsTextEditor() != true) return false

                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.hideSoftInputFromWindow(focusedView.windowToken, 0)
                focusedView.clearFocus()
                return true
            }
            override fun navigateBack() { onBackPressedDispatcher.onBackPressed() }
            override fun showHelp() { openTabHelp() }
            override fun activateFocused(): Boolean = activateFocusedViewOrAncestor()
            override fun moveFocus(direction: FocusDirection) {
                val focusDir = when (direction) {
                    FocusDirection.UP, FocusDirection.PREVIOUS -> View.FOCUS_UP
                    FocusDirection.DOWN, FocusDirection.NEXT -> View.FOCUS_DOWN
                    FocusDirection.LEFT -> View.FOCUS_LEFT
                    FocusDirection.RIGHT -> View.FOCUS_RIGHT
                    FocusDirection.FIRST -> View.FOCUS_UP
                    FocusDirection.LAST -> View.FOCUS_DOWN
                }
                currentFocus?.focusSearch(focusDir)?.requestFocus()
            }
            override fun sendToTextEditor(event: KeyEvent): Boolean = currentFocus?.dispatchKeyEvent(event) == true
            override fun moveFocusWithinPage(direction: Int) {
                currentFocus?.let { focusNeighbourWithinPage(it, direction, binding.viewPager) }
            }
        })
    private var setupStartUptimeMs: Long = 0L
    private var actionBarSizePx = 0
    private var statusBarInsetPx = 0

    /** S5336: the status bar and the toolbar are hidden for a search typed on a short window. */
    private var searchChromeHidden = false

    // S0196 Phase 04: one-shot tag emitted after the first preferences page is laid out.
    private var firstPageRenderedLogged = false

    companion object {
        /** Intent extra: Int - open Settings on this tab index (0=General, 1=Media, 2=Playback, 3=Destinations). */
        const val EXTRA_INITIAL_TAB = "extra_initial_tab"

        /**
         * Intent extra: Boolean - legacy deep-link that used to open the Operations tab with the
         * Scheduled section expanded. Since S3365 [onCreate] redirects it to the program screen;
         * the constant stays because pre-update widgets hold the wire value in their intents.
         */
        const val EXTRA_OPEN_SCHEDULED = "extra_open_scheduled"

        /** S0780: Intent extra - String section id; the owning tab fragment expands that group after opening. */
        const val EXTRA_EXPAND_SECTION = "extra_expand_section"

        /** Intent extra: Boolean - open Downloadable Extensions overlay immediately after opening Settings. */
        const val EXTRA_OPEN_EXTENSIONS = "extra_open_extensions"

        const val TAB_GENERAL = 0
        const val TAB_MEDIA = 1
        const val TAB_PLAYBACK = 2
        const val TAB_OPERATIONS = 3

        /** S0780: deep-link section ids consumed by the tab fragments' checkAndExpandSectionFromIntent. */
        const val SECTION_STREAMS = "streams"
        const val SECTION_ADDITIONAL_PROGRAMS = "additional_programs"

        /** S1883: the Wear OS group on the Operations tab - the settings target of the companion route. */
        const val SECTION_WEAR = "wear"

        /** The incoming-links rows inside the System apps group on the Operations tab. */
        const val SECTION_INCOMING_LINKS = "incoming_links"

        /** The "Access from anywhere" group on the General tab, which holds the exchange connection. */
        const val SECTION_EXCHANGE = "exchange"
        private const val PREFS_NAME = "settings_state"
        private const val KEY_LAST_TAB_POSITION = "last_tab_position"
        private const val KEY_SEARCH_OPEN = "search_open"
        private const val KEY_SEARCH_QUERY = "search_query"

        internal fun resolveInitialTabPosition(
            adapterItemCount: Int,
            lastTabPosition: Int,
            initialTab: Int,
        ): Int {
            return when {
                initialTab in 0 until adapterItemCount -> initialTab
                lastTabPosition in 0 until adapterItemCount -> lastTabPosition
                else -> 0
            }
        }

        internal fun resolveTopInset(statusBarTop: Int, systemAndCutoutTop: Int): Int =
            max(statusBarTop, systemAndCutoutTop)

        internal fun resolveBottomInset(
            sdkInt: Int,
            navBarBottom: Int,
            systemAndCutoutBottom: Int,
            imeBottom: Int,
        ): Int {
            val baseBottom = max(navBarBottom, systemAndCutoutBottom)
            val effectiveImeBottom = if (sdkInt >= android.os.Build.VERSION_CODES.R) imeBottom else 0
            return max(baseBottom, effectiveImeBottom)
        }

        /** S0780: open Settings on the Media tab and expand the Streams group (streams-panel "Configure"). */
        fun openStreamsSectionIntent(context: Context): Intent =
            Intent(context, SettingsActivity::class.java).apply {
                putExtra(EXTRA_INITIAL_TAB, TAB_MEDIA)
                putExtra(EXTRA_EXPAND_SECTION, SECTION_STREAMS)
            }

        /** S0780: open Settings on the Management tab and expand the Additional Programs group. */
        fun openProgramsSectionIntent(context: Context): Intent =
            Intent(context, SettingsActivity::class.java).apply {
                putExtra(EXTRA_INITIAL_TAB, TAB_OPERATIONS)
                putExtra(EXTRA_EXPAND_SECTION, SECTION_ADDITIONAL_PROGRAMS)
            }

        /**
         * Opens the incoming-link toggles. The share destination dialog offers it when a shared link was
         * not downloaded because downloading incoming links is off.
         */
        fun openIncomingLinksSectionIntent(context: Context): Intent =
            Intent(context, SettingsActivity::class.java).apply {
                putExtra(EXTRA_INITIAL_TAB, TAB_OPERATIONS)
                putExtra(EXTRA_EXPAND_SECTION, SECTION_INCOMING_LINKS)
            }

        /** Opens the exchange group; the External control window offers it while no exchange is connected. */
        fun openExchangeSectionIntent(context: Context): Intent =
            Intent(context, SettingsActivity::class.java).apply {
                putExtra(EXTRA_INITIAL_TAB, TAB_GENERAL)
                putExtra(EXTRA_EXPAND_SECTION, SECTION_EXCHANGE)
            }

        /**
         * S1088: open Settings on the General tab, where the System-launcher enable toggle + launcher-settings
         * entry now live (the Operations "System launcher" group was removed).
         * S1107: onboarding sends the user here to complete the HOME-role request. The request itself no
         * longer travels in this intent - it is a durable flag on LauncherRoleManager, because an extra
         * consumed by one of the first-run screen's short-lived instances lost the user's opt-in.
         */
        fun openLauncherSectionIntent(context: Context): Intent =
            Intent(context, SettingsActivity::class.java).apply {
                putExtra(EXTRA_INITIAL_TAB, TAB_GENERAL)
            }

        /** Open Settings on the Media tab (e.g. from size-filter hints or the Browse filter dialog). */
        fun openMediaSectionIntent(context: Context): Intent =
            Intent(context, SettingsActivity::class.java).apply {
                putExtra(EXTRA_INITIAL_TAB, TAB_MEDIA)
            }

        /** Open Settings directly on the Downloadable Extensions overlay (missing OCR/translation pack CTA). */
        fun openExtensionsIntent(context: Context): Intent =
            Intent(context, SettingsActivity::class.java).apply {
                putExtra(EXTRA_INITIAL_TAB, TAB_GENERAL)
                putExtra(EXTRA_OPEN_EXTENSIONS, true)
            }

        fun openKeybindingRemap(context: Context) {
            context.startActivity(
                android.content.Intent(
                    context,
                    com.sza.fastmediasorter.ui.keybinding.KeybindingRemapActivity::class.java
                )
            )
        }

        internal fun opensDirectlyFromSearch(viewId: Int): Boolean =
            viewId == R.id.row_my_devices || viewId == R.id.btnOpenExternalControl
    }

    override fun shouldEnableEdgeToEdge(): Boolean = false

    // Bind ViewPager2 and connected tabs before the first frame to prevent a blank white flash on open.
    override fun shouldDeferSetupViews(): Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        // S3365: deep-links held by pre-update widgets and shortcuts carried EXTRA_OPEN_SCHEDULED at
        // the settings activity; the scheduled section is gone, so forward them to the program screen
        // and finish. The extra is removed so a re-delivered intent does not loop the redirect.
        if (intent.getBooleanExtra(EXTRA_OPEN_SCHEDULED, false)) {
            intent.removeExtra(EXTRA_OPEN_SCHEDULED)
            startActivity(android.content.Intent(this, ScheduledOperationsActivity::class.java))
            finish()
            super.onCreate(savedInstanceState)
            return
        }
        super.onCreate(savedInstanceState)
        searchStateToRestore = savedInstanceState
        // Measure actionBarSize and register insets listener before the first frame
        // to prevent toolbarContainer height from jumping on activity open.
        val tv = TypedValue()
        theme.resolveAttribute(android.R.attr.actionBarSize, tv, true)
        actionBarSizePx = TypedValue.complexToDimensionPixelSize(tv.data, resources.displayMetrics)
        // Apply insets handling whenever the system draws content edge-to-edge:
        // either we opted in explicitly, or Android 15+ (API 35) forces it for
        // targetSdk 35 regardless of shared edge-to-edge setup. Without this, the toolbar
        // title slides under the status bar on Android 15+ (observed on Samsung S25FE).
        if (shouldEnableEdgeToEdge() ||
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.VANILLA_ICE_CREAM
        ) {
            applyEdgeToEdgeInsets()
            // The toolbar container paints colorPrimary behind the status bar, so the icons follow it (S5025).
            matchStatusBarIconsToHeader()
        } else {
            // Below API 35 this screen opts out of edge-to-edge, so the bars show the window background
            // and the default light icons are invisible on it (S4703).
            matchSystemBarIconsToBackground()
        }
    }

    override fun getViewBinding(): ActivitySettingsBinding {
        return ActivitySettingsBinding.inflate(layoutInflater)
    }

    override fun setupViews() {
        if (BuildConfig.DEBUG) setupStartUptimeMs = SystemClock.uptimeMillis()
        fun elapsed() = if (BuildConfig.DEBUG) SystemClock.uptimeMillis() - setupStartUptimeMs else 0L

        binding.backButton.setOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }

        if (BuildConfig.DEBUG) Timber.d("SettingsActivity: [0ms] start setupViews")
        val adapter = SettingsPagerAdapter(this, settingsTabExtensions)
        if (BuildConfig.DEBUG) {
            Timber.d(
                "SettingsActivity: [${elapsed()}ms] SettingsPagerAdapter created (tabCount=${adapter.itemCount})"
            )
        }

        binding.viewPager.adapter = adapter
        if (BuildConfig.DEBUG) Timber.d("SettingsActivity: [${elapsed()}ms] viewPager.adapter set")

        if (AnimationPolicy.isAnimationAllowed) {
            binding.viewPager.setPageTransformer { page, position ->
                page.translationX = 0f
                page.alpha = if (position == 0f) 1f else 0f
            }
        } else {
            binding.viewPager.setPageTransformer(null)
        }
        if (BuildConfig.DEBUG) Timber.d("SettingsActivity: [${elapsed()}ms] viewPager configured (transformer)")

        TabLayoutMediator(binding.tabLayout, binding.viewPager) { tab, position ->
            tab.text = getString(adapter.getTabTitleResId(position))
        }.attach()
        if (BuildConfig.DEBUG) Timber.d("SettingsActivity: [${elapsed()}ms] TabLayoutMediator attached")

        val initialTab = intent.getIntExtra(EXTRA_INITIAL_TAB, -1)
        val lastTabPosition = StrictModeHelper.allowDiskReads {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getInt(KEY_LAST_TAB_POSITION, 0) // Default to first tab (General)
        }
        val initialPosition = resolveInitialTabPosition(
            adapterItemCount = adapter.itemCount,
            lastTabPosition = lastTabPosition,
            initialTab = initialTab,
        )

        if (BuildConfig.DEBUG) {
            Timber.d(
                "SettingsActivity: [${elapsed()}ms] initialPosition=$initialPosition lastTabPosition=$lastTabPosition"
            )
        }

        binding.viewPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                super.onPageSelected(position)
                saveLastTabPosition(position)
                // S4394: posted - the newly selected page's view may not exist yet, and the
                // refresh resolves that page's fragment by tag.
                binding.viewPager.post { refreshCollapseAllButton() }
            }
        })

        binding.viewPager.setCurrentItem(initialPosition, false)
        setupConnectedTabs(adapter)
        saveLastTabPosition(initialPosition)

        if (intent.getBooleanExtra(EXTRA_OPEN_EXTENSIONS, false)) {
            intent.removeExtra(EXTRA_OPEN_EXTENSIONS)
            if (supportFragmentManager.findFragmentByTag(ExtensionsManagerFragment.TAG) == null) {
                supportFragmentManager
                    .beginTransaction()
                    .add(android.R.id.content, ExtensionsManagerFragment(), ExtensionsManagerFragment.TAG)
                    .addToBackStack(null)
                    .commit()
            }
        }

        setupGlobalSearch()
        // Visibility is not part of the framework's view state, so the overlay is reopened here;
        // setting the query fires the input's TextWatcher, which re-runs the debounced search.
        searchStateToRestore?.takeIf { it.getBoolean(KEY_SEARCH_OPEN) }?.let { state ->
            binding.searchOverlay.isVisible = true
            binding.searchInput.setText(state.getString(KEY_SEARCH_QUERY).orEmpty())
        }
        searchStateToRestore = null
        setupCollapseAllButton()
        if (BuildConfig.DEBUG) Timber.d("SettingsActivity: [${elapsed()}ms] setupGlobalSearch done")
        // Warm the lazy search index off the main thread so the first overlay open is instant;
        // the index is no longer built synchronously on the Settings open path.
        lifecycleScope.launch(Dispatchers.IO) { runCatching { settingsSearchRegistry.entries } }

        // S0196 Phase 04 measurement hook: posted AFTER the conditional setCurrentItem posts
        // above, so it fires once the initial tab fragment is laid out - "primary content
        // rendered" for the settings surface.
        binding.viewPager.post {
            if (!firstPageRenderedLogged) {
                firstPageRenderedLogged = true
                Timber.d("SettingsActivity: primaryContentBound tab=${binding.viewPager.currentItem}")
            }
        }

        if (BuildConfig.DEBUG) {
            binding.root.post {
                val startupDurationMs = SystemClock.uptimeMillis() - setupStartUptimeMs
                Timber.d("SettingsActivity ready in ${startupDurationMs}ms")
            }
        }
    }

    override fun observeData() {
        collectOnLifecycle(viewModel.settings) { settings ->
            applyCompactToolbar(settings.useCompactElements)
        }
    }

    private val connectedTabListener = object : TabLayout.OnTabSelectedListener {
        override fun onTabSelected(tab: TabLayout.Tab) = syncConnectedTabState(tab, true)
        override fun onTabUnselected(tab: TabLayout.Tab) = syncConnectedTabState(tab, false)
        override fun onTabReselected(tab: TabLayout.Tab) = syncConnectedTabState(tab, true)
    }

    // Held apart from binding: the EXTRA_OPEN_SCHEDULED redirect finishes before setupViews binds anything.
    private var connectedTabLayout: TabLayout? = null

    private val wideTabFitListener = View.OnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
        // Posted: switching the tab mode requests a layout, which must not start inside this one.
        val tabs = connectedTabLayout
        if (tabs != null && right - left != oldRight - oldLeft) tabs.post { fitWideTabs(tabs) }
    }

    override fun onDestroy() {
        connectedTabLayout?.removeOnTabSelectedListener(connectedTabListener)
        connectedTabLayout?.removeOnLayoutChangeListener(wideTabFitListener)
        connectedTabLayout = null
        super.onDestroy()
    }

    private fun setupConnectedTabs(adapter: SettingsPagerAdapter) {
        val useFixedTabs = binding.tabLayout.tabCount <= 4
        binding.tabLayout.tabMode = if (useFixedTabs) TabLayout.MODE_FIXED else TabLayout.MODE_SCROLLABLE
        binding.tabLayout.tabGravity = if (useFixedTabs) TabLayout.GRAVITY_FILL else TabLayout.GRAVITY_START
        binding.tabLayout.isHorizontalFadingEdgeEnabled = !useFixedTabs

        for (position in 0 until binding.tabLayout.tabCount) {
            val tab = binding.tabLayout.getTabAt(position) ?: continue
            val title = getString(adapter.getTabTitleResId(position))
            tab.icon = null
            tab.contentDescription = title
            tab.customView = createConnectedTabView(title, position, binding.tabLayout.tabCount)
            tab.view.minimumWidth = 0
            tab.view.setPadding(0, 0, 0, 0)
        }

        if (useFixedTabs) {
            forceEqualTabWidths(binding.tabLayout)
            watchWideTabFit(binding.tabLayout)
        }

        binding.tabLayout.addOnTabSelectedListener(connectedTabListener)
        connectedTabLayout = binding.tabLayout
        for (position in 0 until binding.tabLayout.tabCount) {
            binding.tabLayout.getTabAt(position)?.let { tab ->
                syncConnectedTabState(tab, position == binding.tabLayout.selectedTabPosition)
            }
        }
    }

    private fun createConnectedTabView(
        title: String,
        position: Int,
        tabCount: Int,
    ): TextView {
        val horizontalPadding = resources.getDimensionPixelSize(R.dimen.settings_tab_horizontal_padding)
        val verticalPadding = resources.getDimensionPixelSize(R.dimen.settings_tab_vertical_padding)
        return AppCompatTextView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            gravity = Gravity.CENTER
            text = title
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            minHeight = resources.getDimensionPixelSize(R.dimen.settings_tab_min_touch_height)
            setPadding(horizontalPadding, verticalPadding, horizontalPadding, verticalPadding)
            setTextAppearance(R.style.TextAppearance_FastMediaSorter_SettingsTabConnected)
            setTextColor(ResourcesCompat.getColorStateList(resources, R.color.settings_tab_text, theme))
            background = ResourcesCompat.getDrawable(resources, resolveConnectedTabBackground(position, tabCount), theme)
            isDuplicateParentStateEnabled = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            // A tab owns a quarter of the strip whatever the font scale, so the label shrinks to its widest
            // word. The floor ignores the scale: a scaled one stops above the width the word needs (S4788).
            val floorPx = resources.dimenIgnoringFontScale(R.dimen.text_size_tiny)
            keepLongestWordOnOneLine(floorPx)
        }
    }

    private fun resolveConnectedTabBackground(position: Int, tabCount: Int): Int = when {
        tabCount <= 1 -> R.drawable.bg_settings_tab_single
        position == 0 -> R.drawable.bg_settings_tab_start
        position == tabCount - 1 -> R.drawable.bg_settings_tab_end
        else -> R.drawable.bg_settings_tab_middle
    }

    private fun forceEqualTabWidths(tabLayout: TabLayout) {
        val tabStrip = tabLayout.getChildAt(0) as? LinearLayout ?: return
        val isWide = resources.configuration.isWideLayout()
        val landscapeTabWidth = resources.getDimensionPixelSize(R.dimen.settings_tab_land_width)
        for (index in 0 until tabStrip.childCount) {
            val child = tabStrip.getChildAt(index)
            val params = child.layoutParams as? LinearLayout.LayoutParams ?: continue
            if (isWide) {
                params.width = landscapeTabWidth
                params.weight = 0f
            } else {
                params.width = 0
                params.weight = 1f
            }
            child.layoutParams = params
        }
        tabStrip.requestLayout()
    }

    /**
     * The wide-layout tab width is a fixed 140dp per tab, which fits only when the toolbar leaves the row
     * that much room. A small landscape phone leaves a fraction of it, and a fixed-mode TabLayout then clips
     * the surplus tabs - the selected one included - without ever scrolling. The row's measured width decides,
     * and it is re-read on every change because the side insets arrive after the first layout.
     */
    private fun watchWideTabFit(tabLayout: TabLayout) {
        if (!resources.configuration.isWideLayout()) return
        tabLayout.addOnLayoutChangeListener(wideTabFitListener)
        fitWideTabs(tabLayout)
    }

    private fun fitWideTabs(tabLayout: TabLayout) {
        val width = tabLayout.width
        if (isDestroyed || width <= 0) return
        val needed = tabLayout.tabCount * resources.getDimensionPixelSize(R.dimen.settings_tab_land_width)
        val scrollable = width < needed
        if (scrollable == (tabLayout.tabMode == TabLayout.MODE_SCROLLABLE)) return
        tabLayout.isHorizontalFadingEdgeEnabled = scrollable
        if (scrollable) {
            tabLayout.tabMode = TabLayout.MODE_SCROLLABLE
            tabLayout.tabGravity = TabLayout.GRAVITY_START
            // Switching the mode resets the scroll offset; the selected tab must stay in view afterwards.
            tabLayout.post {
                if (!isDestroyed) tabLayout.setScrollPosition(tabLayout.selectedTabPosition, 0f, false)
            }
        } else {
            tabLayout.tabMode = TabLayout.MODE_FIXED
            tabLayout.tabGravity = TabLayout.GRAVITY_FILL
            forceEqualTabWidths(tabLayout)
        }
    }

    private fun applyEdgeToEdgeInsets() {
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            applyWindowInsets(insets)
            insets
        }
        // setupViews() runs inside post{} - the first insets dispatch has already happened.
        // Use getRootWindowInsets() to apply them immediately; fall back to requestApplyInsets
        // for the rare case where insets aren't cached yet.
        val current = androidx.core.view.ViewCompat.getRootWindowInsets(binding.root)
        if (current != null) {
            applyWindowInsets(current)
        } else {
            androidx.core.view.ViewCompat.requestApplyInsets(binding.root)
        }
    }

    private fun applyWindowInsets(insets: androidx.core.view.WindowInsetsCompat) {
        val navBar = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars())
        // S1619: in landscape the navigation bar - and on some devices the cutout - sits on a SIDE.
        // The toolbar spans the full width with the search button flush against the trailing edge, so
        // without a side inset the system owns those pixels and a tap on the button reaches its Back
        // instead. Padding the containers rather than the root keeps their backgrounds edge to edge.
        val sideBars = insets.getInsets(
            androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                androidx.core.view.WindowInsetsCompat.Type.displayCutout()
        )
        val imeBottom = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime()).bottom
        } else {
            0
        }
        applySearchChrome(resources.isShortWindowSearchTyping(binding.searchOverlay.isVisible, imeBottom))
        // The safe lookup falls back to the platform dimen, which would keep a hidden bar's band.
        statusBarInsetPx = if (searchChromeHidden) {
            sideBars.top
        } else {
            resolveTopInset(
                statusBarTop = insets.getStatusBarHeightSafe(resources),
                systemAndCutoutTop = sideBars.top,
            )
        }
        val bottomInset = resolveBottomInset(
            sdkInt = android.os.Build.VERSION.SDK_INT,
            navBarBottom = navBar.bottom,
            systemAndCutoutBottom = sideBars.bottom,
            imeBottom = imeBottom,
        )

        // Toolbar container below status bar and display cutout, clear of the side bars
        binding.toolbarContainer.setPadding(
            sideBars.left,
            statusBarInsetPx,
            sideBars.right,
            binding.toolbarContainer.paddingBottom
        )

        // With adjustResize on edge-to-edge (API 35+), reserve the IME band on the scrollable
        // containers instead of panning the window, so toolbarContainer never slides under the
        // status bar. Below API 30 the platform resizes the window itself (resolveBottomInset).
        val previousPagerBottom = binding.viewPager.paddingBottom
        binding.viewPager.setPadding(
            sideBars.left,
            binding.viewPager.paddingTop,
            sideBars.right,
            bottomInset
        )

        // The search overlay covers the pager, so it needs the same clearance - its own XML padding
        // plus the insets, or the close button lands under the side bar the same way.
        val overlayPadding = resources.getDimensionPixelSize(R.dimen.settings_padding)
        binding.searchOverlay.setPadding(
            overlayPadding + sideBars.left,
            // With the toolbar gone the overlay starts at the window top and owns any cutout there.
            overlayPadding + if (searchChromeHidden) statusBarInsetPx else 0,
            overlayPadding + sideBars.right,
            overlayPadding + bottomInset
        )

        if (imeBottom > 0 && bottomInset > previousPagerBottom && !binding.searchOverlay.isVisible) {
            revealFocusedPagerInput()
        }

        // Re-apply compact toolbar height now that the inset is known
        if (resources.configuration.isWideLayout()) {
            updateLandscapeToolbarHeight()
        }
    }

    /** Only a status bar hidden here is shown again, so the call is a no-op until the state flips. */
    private fun applySearchChrome(hidden: Boolean) {
        if (hidden == searchChromeHidden) return
        searchChromeHidden = hidden
        window.setStatusBarHidden(hidden)
        binding.toolbarContainer.isVisible = !hidden
    }

    /**
     * Keeps the focused field above the IME after edge-to-edge padding shrinks the pager, in case
     * the enclosing scroll container kept its pre-IME scroll offset.
     */
    private fun revealFocusedPagerInput() {
        val focused = currentFocus ?: return
        focused.post {
            if (isFinishing || isDestroyed || !focused.isAttachedToWindow) return@post
            val rect = Rect()
            focused.getDrawingRect(rect)
            focused.requestRectangleOnScreen(rect, false)
        }
    }

    /** Last requested compact state, so inset updates can re-apply correctly. */
    private var toolbarCompact = false

    private fun applyCompactToolbar(compact: Boolean) {
        toolbarCompact = compact
        val isWide = resources.configuration.isWideLayout()

        if (isWide) {
            updateLandscapeToolbarHeight()
        } else {
            // The title row keeps the full touch target in compact mode; only the tab strip shrinks.
            val titleH = resources.getDimensionPixelSize(R.dimen.settings_title_row_height)
            val tabH = if (compact) {
                resources.getDimensionPixelSize(R.dimen.settings_tabs_height_compact)
            } else {
                resources.getDimensionPixelSize(R.dimen.settings_tabs_height)
            }
            // S1693: titleRow exists only in the portrait layout, so the generated field is nullable.
            binding.titleRow?.let { titleRow ->
                // The dp height is a floor: the title is sp, so a large font scale outgrows a fixed
                // row and the tabs below clip it.
                titleRow.layoutParams.height = max(titleH, binding.titleText.lineHeight)
                titleRow.requestLayout()
            }
            binding.tabLayout.layoutParams.height = tabH
            binding.tabLayout.requestLayout()
        }
    }

    /**
     * In landscape the single toolbarContainer covers both the status-bar inset area (applied as
     * top padding in applyWindowInsets) and the visible toolbar content below it. The content row
     * must be a full action-bar height regardless of inset size - the previous formula derived it
     * as (actionBarSize - statusBarInset), which collapsed to ~0 on devices whose top inset is
     * close to the action-bar height (e.g. Pixel Fold unfolded), clipping the title/tabs row.
     * Compact mode reduces the CONTENT portion by 35%, never below the ordinary touch target.
     * Called from both applyCompactToolbar and applyWindowInsets to keep heights in sync.
     */
    private fun updateLandscapeToolbarHeight() {
        val compactMinHeight = resources.getDimensionPixelSize(R.dimen.touch_target_min_height)
        val contentH = if (toolbarCompact) max((actionBarSizePx * 0.65f).toInt(), compactMinHeight) else actionBarSizePx
        val totalH = contentH + statusBarInsetPx
        val lp = binding.toolbarContainer.layoutParams ?: return
        if (lp.height != totalH) {
            lp.height = totalH
            binding.toolbarContainer.layoutParams = lp
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        keyboardManager.dispatchTextEditorKey(event) || super.dispatchKeyEvent(event)

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        // A full-screen tool on the back stack hides the tabs; tab keys would switch the page beneath it.
        val handled = if (supportFragmentManager.backStackEntryCount > 0) {
            handleToolKeyDown(keyCode)
        } else {
            keyboardManager.handleKeyDown(keyCode, event)
        }
        return handled || super.onKeyDown(keyCode, event)
    }

    private fun handleToolKeyDown(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_ESCAPE -> {
            onBackPressedDispatcher.onBackPressed()
            true
        }
        KeyEvent.KEYCODE_F1 -> {
            openTabHelp()
            true
        }
        else -> false
    }

    /**
     * On TV/keyboard-only devices, hand initial focus to the active tab content rather than the
     * toolbar. ViewPager2 forwards the focus request to the currently-bound fragment's first
     * focusable child via native focus search (S0230 §11.3 - Settings per-screen audit).
     */
    override fun getInitialFocusView(): View? {
        return binding.viewPager
    }

    /** S0289 Phase 09: route mouse wheel onto the settings pager so each tab fragment scrolls naturally. */
    override fun getMouseScrollTargetView(): View? = binding.viewPager

    /** The button and F1 both land here, so each tab gives one answer (CONTEXT-HELP rule 3). */
    private fun openTabHelp() {
        val toolSurfaceId = when (supportFragmentManager.findFragmentById(android.R.id.content)) {
            is PermissionsManagementFragment -> "fragment_permissions_management"
            is ExtensionsManagerFragment -> "fragment_extensions_manager"
            else -> null
        }
        if (toolSurfaceId != null) {
            HelpOpenManager.open(this, toolSurfaceId, UiSurface.SETTINGS)
            return
        }
        val surfaceId = when (binding.viewPager.currentItem) {
            TAB_GENERAL -> "settings.general"
            TAB_MEDIA -> "settings.media"
            TAB_PLAYBACK -> "settings.playback"
            TAB_OPERATIONS -> "settings.operations"
            // A flavor extension tab has no page of its own yet; the screen-level entry answers for it.
            else -> "SettingsActivity"
        }
        HelpOpenManager.open(this, surfaceId, UiSurface.SETTINGS)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // The overlay is gone from the view tree after process death, so its visibility is saved
        // explicitly; the query is saved too because restoring it re-runs the search.
        outState.putBoolean(KEY_SEARCH_OPEN, binding.searchOverlay.isVisible)
        outState.putString(KEY_SEARCH_QUERY, binding.searchInput.text?.toString().orEmpty())
    }

    private fun setupGlobalSearch() {
        binding.searchResultsRecycler.layoutManager = LinearLayoutManager(this)
        binding.searchResultsRecycler.adapter = searchAdapter

        HelpTooltipManager.apply(binding.btnSettingsHelp)
        binding.btnSettingsHelp.setOnClickListener { openTabHelp() }

        binding.searchButton.setOnClickListener {
            openSearchOverlay()
        }

        binding.searchCloseButton.setOnClickListener {
            closeSearchOverlay()
        }

        binding.searchInput.doAfterTextChanged { editable ->
            val query = editable?.toString().orEmpty()
            searchDebounceJob?.cancel()
            searchDebounceJob = lifecycleScope.launch {
                delay(250)
                updateSearchResults(settingsSearchRegistry.search(query, viewModel.settings.value))
            }
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    when {
                        binding.searchOverlay.isVisible -> closeSearchOverlay()
                        // Pop a full-screen tool ourselves: disabling this callback below is permanent.
                        supportFragmentManager.backStackEntryCount > 0 -> supportFragmentManager.popBackStack()
                        else -> handleRootBack()
                    }
                }
            }
        )
    }

    private fun OnBackPressedCallback.handleRootBack() {
        // If the back stack is empty (e.g. process was restarted while Settings was open),
        // navigate up to MainActivity explicitly instead of going to home screen.
        if (isTaskRoot) {
            startActivity(
                android.content.Intent(
                    this@SettingsActivity,
                    com.sza.fastmediasorter.ui.main.MainActivity::class.java
                )
                    .addFlags(
                        android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
            )
            finish()
        } else {
            isEnabled = false
            onBackPressedDispatcher.onBackPressed()
        }
    }

    private fun openSearchOverlay() {
        binding.searchOverlay.isVisible = true
        if (binding.searchInput.text?.isNotEmpty() == true) {
            binding.searchInput.setText("")
        }
        updateSearchResults(settingsSearchRegistry.search("", viewModel.settings.value))
        binding.searchInput.requestFocus()
    }

    private fun closeSearchOverlay() {
        searchDebounceJob?.cancel()
        binding.searchOverlay.isVisible = false
        // Clearing focus leaves the IME up, and on a short screen it covers the row a result jumps to.
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(binding.searchInput.windowToken, 0)
        binding.searchInput.clearFocus()
    }

    private fun updateSearchResults(results: List<SettingsSearchIndex>) {
        searchAdapter.submitList(results)
        binding.searchEmptyText.isVisible = results.isEmpty()
    }

    private fun onSearchResultSelected(item: SettingsSearchIndex) {
        closeSearchOverlay()
        if (opensDirectlyFromSearch(item.viewId)) {
            when (item.viewId) {
                R.id.row_my_devices -> MyDevicesActivity.start(this)
                R.id.btnOpenExternalControl -> startActivity(ExternalControlActivity.intent(this))
            }
            return
        }
        binding.viewPager.currentItem = item.destination.tabIndex

        binding.viewPager.post { navigateToTarget(item, retryCount = 0) }
    }

    /**
     * S1967: opens the collapsible section holding the row a search result points at.
     *
     * Called on every attempt of [navigateToTarget] rather than once before it, because only the
     * initially created tab has its fragment ready at the moment the tab is selected. Aimed at a
     * fragment that does not exist yet, the expansion does nothing and no one notices - which is
     * exactly how the first version of this fix passed on General and failed on Playback.
     */
    private fun expandSectionForTarget(item: SettingsSearchIndex) {
        val fragment = getSettingsFragment(item.destination.tabIndex)
        // Media's sections build their child fragment on first expand, so opening the container is
        // necessary but not sufficient there; this path attaches the child and is left as it was.
        if (fragment is MediaSettingsFragment) {
            fragment.ensureSectionExpanded(item.sectionId)
        }
        // Every destination, not only Media. The row's ancestors name the section that encloses it,
        // which a section name cannot do where one layout carries eight sections under one name.
        (fragment as? BaseSettingsFragment)?.expandSectionForSearchTarget(item.ancestorIds)
    }

    private fun navigateToTarget(item: SettingsSearchIndex, retryCount: Int) {
        // The retry chain outlives the screen otherwise, and expandSectionForTarget can commitNow() a
        // child fragment, which throws once the activity has saved its state.
        if (isFinishing || isDestroyed || supportFragmentManager.isStateSaved) return
        expandSectionForTarget(item)
        val targetView = findViewById<View>(item.viewId)
        if (targetView == null) {
            if (retryCount < 25) {
                binding.viewPager.postDelayed(
                    { navigateToTarget(item, retryCount + 1) },
                    80L
                )
            }
            return
        }

        targetView.post {
            if (isFinishing || isDestroyed || !targetView.isAttachedToWindow) return@post
            targetView.requestFocus()
            // Wait for the post-expansion layout pass before reading descendant coordinates so a
            // newly expanded section has its final height and scroll range.
            targetView.doOnPreDraw {
                if (isFinishing || isDestroyed || !targetView.isAttachedToWindow) return@doOnPreDraw
                scrollTargetIntoView(targetView)
                highlightView(targetView)
            }
            targetView.invalidate()
        }
    }

    /** S4394: a page's view exists - sync the toolbar collapse-all affordance to its state. */
    fun onSettingsPageViewReady() {
        refreshCollapseAllButton()
    }

    private fun setupCollapseAllButton() {
        binding.btnCollapseAllGroups.setOnClickListener {
            (getSettingsFragment(binding.viewPager.currentItem) as? BaseSettingsFragment)?.collapseAllSections()
        }
        binding.btnExpandAllGroups.setOnClickListener {
            (getSettingsFragment(binding.viewPager.currentItem) as? BaseSettingsFragment)?.expandAllSections()
        }
        binding.viewPager.post { refreshCollapseAllButton() }
    }

    /**
     * S4394/S5255: shows the toolbar collapse-all button while the current page has an expanded
     * group, and the expand-all button while it has a collapsed one - so a page with sections
     * always shows at least one of the pair. The observers stay attached for the page's view
     * lifetime; the position guard keeps a background page's state from moving the buttons of the
     * page the user is on.
     */
    private fun refreshCollapseAllButton() {
        // Reached from viewPager.post, which can run after a theme recreate has already nulled the binding.
        if (isDestroyed) return
        val position = binding.viewPager.currentItem
        val fragment = getSettingsFragment(position) as? BaseSettingsFragment
        if (fragment == null) {
            binding.btnCollapseAllGroups.isVisible = false
            binding.btnExpandAllGroups.isVisible = false
            return
        }
        fragment.observeCollapseState { anyExpanded ->
            if (binding.viewPager.currentItem == position) {
                binding.btnCollapseAllGroups.isVisible = anyExpanded
            }
        }
        fragment.observeExpandState { anyCollapsed ->
            if (binding.viewPager.currentItem == position) {
                binding.btnExpandAllGroups.isVisible = anyCollapsed
            }
        }
    }

    private fun getSettingsFragment(position: Int): androidx.fragment.app.Fragment? {
        return supportFragmentManager.findFragmentByTag("f$position")
    }

    /**
     * Save current tab position to SharedPreferences.
     * Wrapped in StrictModeHelper to avoid violations.
     */
    private fun saveLastTabPosition(position: Int) {
        StrictModeHelper.allowDiskWrites {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_LAST_TAB_POSITION, position)
                .apply()
        }
    }
}

private fun syncConnectedTabState(tab: TabLayout.Tab, selected: Boolean) {
    tab.customView?.isSelected = selected
    tab.customView?.refreshDrawableState()
}

private const val HIGHLIGHT_LOW_ALPHA = 0.4f
private const val HIGHLIGHT_DURATION_MS = 700L

private fun highlightView(view: View) {
    ValueAnimator.ofFloat(1f, HIGHLIGHT_LOW_ALPHA, 1f).apply {
        duration = HIGHLIGHT_DURATION_MS
        repeatCount = 1
        addUpdateListener { animator ->
            view.alpha = animator.animatedValue as Float
        }
        start()
    }
}

private const val VIEWPORT_CENTER_DIVISOR = 2

private fun scrollTargetIntoView(targetView: View) {
    var current = targetView.parent
    var scrollView: ViewGroup? = null
    while (current is ViewGroup) {
        if (current is NestedScrollView || current is ScrollView) {
            scrollView = current
            break
        }
        current = current.parent
    }
    val contentChild = scrollView?.getChildAt(0) as? ViewGroup
    val viewportHeight = scrollView?.let {
        (it.height - it.paddingTop - it.paddingBottom).coerceAtLeast(0)
    } ?: 0
    if (scrollView == null || contentChild == null || viewportHeight == 0) {
        val rect = Rect()
        targetView.getDrawingRect(rect)
        targetView.requestRectangleOnScreen(rect, true)
        return
    }
    val rect = Rect(0, 0, targetView.width, targetView.height)
    contentChild.offsetDescendantRectToMyCoords(targetView, rect)
    val maxScrollY = (contentChild.height - viewportHeight).coerceAtLeast(0)
    val centerOffset = ((viewportHeight - targetView.height) / VIEWPORT_CENTER_DIVISOR).coerceAtLeast(0)
    val desiredY = (rect.top - centerOffset).coerceIn(0, maxScrollY)
    scrollView.scrollTo(0, desiredY)
}
