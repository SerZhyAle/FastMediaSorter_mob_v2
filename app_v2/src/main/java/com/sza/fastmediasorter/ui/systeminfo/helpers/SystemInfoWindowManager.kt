package com.sza.fastmediasorter.ui.systeminfo.helpers

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.text.TextPaint
import android.view.KeyEvent
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SearchView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.clipboard.copyTextToClipboard
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.systeminfo.SystemInfoGroup
import com.sza.fastmediasorter.core.systeminfo.SystemInfoReport
import com.sza.fastmediasorter.core.systeminfo.SystemInfoSection
import com.sza.fastmediasorter.core.systeminfo.renderSystemInfo
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.databinding.ActivitySystemInfoBinding
import com.sza.fastmediasorter.domain.repository.SystemInfoGroupStateRepository
import com.sza.fastmediasorter.ui.battery.BatteryRuntimeDialogFragment
import com.sza.fastmediasorter.ui.common.help.HelpOpenManager
import com.sza.fastmediasorter.ui.systeminfo.adapter.SystemInfoAdapter
import com.sza.fastmediasorter.ui.systeminfo.model.SystemInfoListItem
import com.sza.fastmediasorter.util.queryIntentActivitiesCompat
import com.sza.fastmediasorter.utils.applySystemBarInsetPadding
import com.sza.fastmediasorter.utils.dimenIgnoringFontScale
import com.sza.fastmediasorter.utils.keepHintOnOneLine
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import kotlin.math.ceil

/** Keeps report gathering, rendering and export behaviour out of the screen host. */
class SystemInfoWindowManager @Inject constructor(
    private val systemInfoDialogManager: SystemInfoDialogManager,
    @ApplicationContext private val appContext: Context,
    groupStateRepository: SystemInfoGroupStateRepository,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val viewportStore: SystemInfoViewportStore,
) {
    private var currentReport: SystemInfoReport? = null
    private var systemInfoAdapter: SystemInfoAdapter? = null
    private val expansionState = SystemInfoExpansionState(groupStateRepository)
    private var currentQuery: String = ""

    /** Groups the user closed during the current search; a new search text or Expand/Collapse all forgets them. */
    private val searchCollapsed = mutableSetOf<String>()
    private var searchedText: String = ""

    /** The saved viewport is applied once per screen instance, after the first non-search list is on screen. */
    private var viewportPending = true
    private var gridLayoutManager: GridLayoutManager? = null
    private var recyclerView: RecyclerView? = null

    suspend fun gather(context: Context): SystemInfoReport = systemInfoDialogManager.gather(context)

    fun bind(activity: AppCompatActivity, binding: ActivitySystemInfoBinding) {
        binding.root.applySystemBarInsetPadding()
        binding.systemInfoToolbar.setUpNavigation(activity)
        binding.systemInfoToolbar.setOnMenuItemClickListener { item -> onAction(activity, binding, item.itemId) }
        // A standalone toolbar's menu starts in numeric shortcut mode, which hides the Ctrl+S hint.
        binding.systemInfoToolbar.menu.setQwertyMode(true)

        // S5045: at a large font scale the title wraps and the search hint shrinks, so neither is cut.
        val fitFloorPx = activity.resources.dimenIgnoringFontScale(R.dimen.text_size_small)
        binding.systemInfoToolbar.wrapTitle(maxLines = 2)
        binding.systemInfoSearchView.findViewById<TextView>(androidx.appcompat.R.id.search_src_text)
            ?.keepHintOnOneLine(fitFloorPx)

        systemInfoAdapter = SystemInfoAdapter(
            onToggleSection = { stateKey -> onToggleSection(binding, stateKey) },
            onCopySection = { stateKey -> onCopySection(stateKey) },
            onCopyField = { label, value -> onCopyField(label, value) },
            onOpenBatteryRuntime = { BatteryRuntimeDialogFragment.show(activity.supportFragmentManager) },
        )

        // Titles are unknown until the report is rendered; render() lowers the count once they are measured.
        val grid = GridLayoutManager(activity, resolveSpanCount(activity.resources, longestWordPx = 0))
        grid.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int {
                val fullWidth = grid.spanCount
                val item = systemInfoAdapter?.currentList?.getOrNull(position) ?: return fullWidth
                return when (item) {
                    is SystemInfoListItem.SectionHeader -> if (item.isExpanded) fullWidth else 1
                    is SystemInfoListItem.Field -> fullWidth
                    is SystemInfoListItem.EmptyState -> fullWidth
                }
            }
        }
        gridLayoutManager = grid

        recyclerView = binding.systemInfoRecyclerView.apply {
            layoutManager = grid
            adapter = systemInfoAdapter
        }

        binding.systemInfoSearchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean {
                currentQuery = query.orEmpty()
                filterAndSubmit(currentQuery)
                return true
            }

            override fun onQueryTextChange(newText: String?): Boolean {
                currentQuery = newText.orEmpty()
                filterAndSubmit(currentQuery)
                return true
            }
        })
    }

    /** Hardware-keyboard routes to the search field and to the same Save command the menu entry runs. */
    fun handleShortcut(activity: AppCompatActivity, binding: ActivitySystemInfoBinding, event: KeyEvent): Boolean {
        if (!event.hasModifiers(KeyEvent.META_CTRL_ON)) return false
        return when (event.keyCode) {
            KeyEvent.KEYCODE_F -> {
                binding.systemInfoSearchView.requestFocus()
                true
            }
            KeyEvent.KEYCODE_S -> {
                // A held key auto-repeats, and every repeat would write one more file to Downloads.
                if (event.repeatCount == 0) onAction(activity, binding, R.id.action_system_info_save)
                true
            }
            else -> false
        }
    }

    private fun onAction(activity: AppCompatActivity, binding: ActivitySystemInfoBinding, itemId: Int): Boolean {
        val report = currentReport
        when (itemId) {
            R.id.action_system_info_copy -> report?.let(::copyReport)
            R.id.action_system_info_copy_full ->
                report?.takeIf { it.hasSensitive }?.let {
                    systemInfoDialogManager.confirmAndCopyFullReport(activity, it.fullText)
                }
            R.id.action_system_info_save -> report?.let { activity.lifecycleScope.launch { saveReport(it) } }
            R.id.action_system_info_share -> report?.let { share(activity, it.maskedText) }
            R.id.action_system_info_expand_collapse -> toggleExpandCollapseAll(binding)
            R.id.action_system_info_battery_runtime ->
                BatteryRuntimeDialogFragment.show(activity.supportFragmentManager)
            // S4328: the "?" of the screen's own toolbar menu; the map decides through the host's id.
            R.id.action_help -> HelpOpenManager.open(activity, activity::class.java.simpleName, null)
            else -> return false
        }
        return true
    }

    fun render(binding: ActivitySystemInfoBinding, report: SystemInfoReport) {
        currentReport = report
        applySpanCount(binding.root.resources, report)
        binding.systemInfoToolbar.menu.findItem(R.id.action_system_info_copy_full)?.isVisible = report.hasSensitive
        updateExpandCollapseIcon(binding)
        filterAndSubmit(currentQuery)
    }

    private fun toggleExpandCollapseAll(binding: ActivitySystemInfoBinding) {
        val sections = nonEmptySections() ?: return
        expansionState.setAll(sections, expanded = !expansionState.allExpanded(sections))
        searchCollapsed.clear()
        updateExpandCollapseIcon(binding)
        filterAndSubmit(currentQuery)
    }

    /**
     * While a search shows, every group holding matches is open, so a header activation only closes or reopens
     * that group for this search and leaves the remembered state alone. Either way the activated header keeps its
     * place on screen.
     */
    private fun onToggleSection(binding: ActivitySystemInfoBinding, stateKey: String) {
        val anchorTop = headerTop(stateKey)
        if (currentQuery.isSearching()) {
            if (!searchCollapsed.add(stateKey)) searchCollapsed.remove(stateKey)
        } else {
            expansionState.toggle(stateKey)
        }
        updateExpandCollapseIcon(binding)
        filterAndSubmit(currentQuery) { restoreHeaderAnchor(stateKey, anchorTop) }
    }

    private fun String.isSearching(): Boolean = trim().isNotEmpty()

    /**
     * Remembers the first visible item and its offset. A search is only a view of the report, so its scroll
     * position is not remembered, and nothing is saved before a list is shown.
     */
    fun saveViewport() {
        if (currentQuery.isSearching()) return
        currentViewportAnchor()?.let(viewportStore::save)
    }

    private fun currentViewportAnchor(): SystemInfoViewportAnchor? {
        val list = recyclerView
        val manager = gridLayoutManager
        val position = manager?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION
        val key = systemInfoAdapter?.currentList?.getOrNull(position)?.anchorKey()
        val view = manager?.findViewByPosition(position)
        return if (list != null && key != null && view != null) {
            SystemInfoViewportAnchor(key, manager.getDecoratedTop(view) - list.paddingTop)
        } else {
            null
        }
    }

    /**
     * The layout manager clamps the offset at a scroll boundary instead of retrying, so a restore never
     * oscillates; an anchor the list no longer holds restores nothing. A screen that opens onto a restored search
     * spends its one restore there, so clearing the search later does not jump the list.
     */
    private fun restoreSavedViewportOnce(items: List<SystemInfoListItem>, isSearch: Boolean) {
        val pending = viewportPending
        viewportPending = false
        if (!pending || isSearch) return
        val position = viewportStore.load()?.let { anchor -> items.indexOfAnchor(anchor.key) to anchor.offsetPx }
        if (position != null && position.first >= 0) {
            gridLayoutManager?.scrollToPositionWithOffset(position.first, position.second)
        }
    }

    private fun nonEmptySections(): List<SystemInfoSection>? =
        currentReport?.sections?.filter { it.fields.isNotEmpty() }

    private fun updateExpandCollapseIcon(binding: ActivitySystemInfoBinding) {
        val sections = nonEmptySections() ?: return
        val item = binding.systemInfoToolbar.menu.findItem(R.id.action_system_info_expand_collapse) ?: return
        if (expansionState.allExpanded(sections)) {
            item.setIcon(R.drawable.ic_expand_less)
            item.setTitle(R.string.sysinfo_action_collapse_all)
        } else {
            item.setIcon(R.drawable.ic_expand_more)
            item.setTitle(R.string.sysinfo_action_expand_all)
        }
    }

    private fun filterAndSubmit(query: String, onCommitted: (() -> Unit)? = null) {
        val report = currentReport ?: return
        val items = mutableListOf<SystemInfoListItem>()
        val trimmedQuery = query.trim()
        val isSearch = trimmedQuery.isNotEmpty()
        if (trimmedQuery != searchedText) {
            searchedText = trimmedQuery
            searchCollapsed.clear()
        }

        report.sections.filter { it.fields.isNotEmpty() }.forEach { section ->
            val matchingFields = if (isSearch) {
                section.fields.filter { (label, value) ->
                    SystemInfoSearchMatcher.matches(trimmedQuery, label, value, section.title)
                }
            } else {
                section.fields
            }

            if (matchingFields.isNotEmpty()) {
                // A search expands every matching group for the view only; it must not overwrite what the
                // user left remembered.
                val isExpanded = if (isSearch) {
                    section.stateKey !in searchCollapsed
                } else {
                    expansionState.isExpanded(section.stateKey)
                }
                items.add(
                    SystemInfoListItem.SectionHeader(
                        title = section.title,
                        stateKey = section.stateKey,
                        count = matchingFields.size,
                        isExpanded = isExpanded,
                        iconRes = SystemInfoGroupIcons.iconFor(section.group),
                    )
                )
                if (isExpanded) {
                    matchingFields.forEachIndexed { index, (label, value) ->
                        items.add(
                            SystemInfoListItem.Field(
                                sectionKey = section.stateKey,
                                label = label,
                                value = value,
                                isShaded = index % 2 == 1,
                                opensBatteryRuntime = opensBatteryRuntime(section, label),
                            )
                        )
                    }
                }
            }
        }

        if (items.isEmpty() && isSearch) {
            items.add(
                SystemInfoListItem.EmptyState(
                    message = appContext.getString(R.string.sysinfo_search_empty),
                )
            )
        }

        systemInfoAdapter?.submitList(items) {
            if (onCommitted != null) onCommitted() else restoreSavedViewportOnce(items, isSearch)
        }
    }

    /** The report carries no field ids, so a battery time row is recognised by the label it was built with. */
    private fun opensBatteryRuntime(section: SystemInfoSection, label: String): Boolean =
        section.group == SystemInfoGroup.BATTERY &&
            BATTERY_TIME_LABELS.any { appContext.getString(it) == label }

    private fun headerPosition(stateKey: String): Int =
        systemInfoAdapter?.currentList
            ?.indexOfFirst { it is SystemInfoListItem.SectionHeader && it.stateKey == stateKey }
            ?: -1

    /** The decorated top is the coordinate [GridLayoutManager.scrollToPositionWithOffset] measures from. */
    private fun headerTop(stateKey: String): Int? {
        val position = headerPosition(stateKey).takeIf { it >= 0 } ?: return null
        val view = recyclerView?.findViewHolderForAdapterPosition(position)?.itemView
        return view?.let { gridLayoutManager?.getDecoratedTop(it) }
    }

    /**
     * An expanded group takes a full grid line, so a tile in the last column or near the bottom edge would
     * jump below the viewport; re-pinning the header at its old offset keeps it and its fields in sight.
     * The layout manager clamps the offset when the list is too short to honour it.
     */
    private fun restoreHeaderAnchor(stateKey: String, top: Int?) {
        val position = headerPosition(stateKey)
        if (top == null || position < 0) return
        gridLayoutManager?.scrollToPositionWithOffset(position, top)
    }

    private fun onCopySection(stateKey: String) {
        val section = currentReport?.sections?.firstOrNull { it.stateKey == stateKey } ?: return
        val text = listOf(section).renderSystemInfo()
        appContext.copyTextToClipboard("System info ${section.title}", text)
        val message = appContext.getString(R.string.sysinfo_toast_section_copied, section.title)
        Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
    }

    private fun onCopyField(label: String, value: String) {
        val textToCopy = "$label: $value"
        appContext.copyTextToClipboard(label, textToCopy)
        Toast.makeText(appContext, textToCopy, Toast.LENGTH_SHORT).show()
    }

    private fun copyReport(report: SystemInfoReport) =
        appContext.copyTextToClipboard("System info", report.maskedText)

    private fun share(activity: AppCompatActivity, text: String) {
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        if (activity.packageManager.queryIntentActivitiesCompat(shareIntent, 0).isEmpty()) {
            currentReport?.let(::copyReport)
            Toast.makeText(activity, R.string.export_logs_no_share_target, Toast.LENGTH_LONG).show()
        } else {
            activity.startActivity(
                Intent.createChooser(
                    shareIntent,
                    activity.getString(R.string.share)
                )
            )
        }
    }

    private suspend fun saveReport(report: SystemInfoReport) {
        val name = "fms_system_info_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.txt"
        try {
            withContext(ioDispatcher) { writeReport(name, report.maskedText) }
            val message = appContext.getString(R.string.s0116_toast_saved_to_downloads, name)
            Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            e.rethrowIfCancellation()
            Timber.w(e, "SystemInfoWindowManager: saving the report to Downloads failed")
            Toast.makeText(appContext, R.string.system_info_save_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun writeReport(name: String, text: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            }
            val resolver = appContext.contentResolver
            val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)) {
                "MediaStore refused the Downloads entry"
            }
            checkNotNull(resolver.openOutputStream(uri)) { "No output stream for $uri" }
                .use { it.write(text.toByteArray()) }
        } else {
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), name)
                .writeText(text)
        }
    }

    private fun applySpanCount(resources: Resources, report: SystemInfoReport) {
        val grid = gridLayoutManager ?: return
        val spanCount = resolveSpanCount(resources, longestCaptionWordPx(resources, report))
        if (grid.spanCount != spanCount) grid.spanCount = spanCount
    }

    /**
     * The caption column cannot be a fixed width: the system text scale is non-linear above the default, so
     * a dimension in sp stops tracking the 14 sp caption and words broke mid-word at the largest scale. The
     * longest word of the real titles, measured at the caption's own size and weight, feeds
     * [systemInfoCaptionFloorPx] (two thirds of that word, hyphenated when needed).
     */
    private fun longestCaptionWordPx(resources: Resources, report: SystemInfoReport): Int {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = resources.getDimension(R.dimen.system_info_group_title_text_size)
            typeface = Typeface.DEFAULT_BOLD
        }
        val longest = report.sections
            .filter { it.fields.isNotEmpty() }
            .flatMap { it.title.split(WHITESPACE) }
            .maxOfOrNull { paint.measureText(it) } ?: 0f
        return ceil(longest).toInt()
    }

    /**
     * Orientation sets the ceiling; the window width and the measured caption floor can only lower it, so a
     * tile always fits the chevron, the icon, the 48 dp copy target and at least two thirds of the longest
     * title word (hyphenated when narrower than the full word).
     */
    private fun resolveSpanCount(resources: Resources, longestWordPx: Int): Int {
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val leadingSlot = resources.getDimensionPixelSize(R.dimen.settings_help_icon_size) +
            resources.getDimensionPixelSize(R.dimen.system_info_group_leading_spacing)
        val fixedParts = 2 * resources.getDimensionPixelSize(R.dimen.margin_tiny) +
            2 * resources.getDimensionPixelSize(R.dimen.system_info_group_padding_horizontal) +
            2 * leadingSlot +
            resources.getDimensionPixelSize(R.dimen.touch_target_min_height)
        val captionMinPx = resources.getDimensionPixelSize(R.dimen.system_info_group_caption_min_width)
        val windowWidthPx = (resources.configuration.screenWidthDp * resources.displayMetrics.density).toInt()
        return resolveSystemInfoSpanCount(
            usableWidthPx = windowWidthPx,
            fixedPartsPx = fixedParts,
            captionMinPx = captionMinPx,
            longestWordPx = longestWordPx,
            isLandscape = isLandscape,
        )
    }

    private companion object {
        val WHITESPACE = Regex("\\s+")
        val BATTERY_TIME_LABELS = listOf(
            R.string.sysinfo_field_battery_charge_time,
            R.string.sysinfo_field_battery_discharge_time,
        )
    }
}

private const val SPAN_COUNT_PORTRAIT = 2
private const val SPAN_COUNT_LANDSCAPE = 4
private const val CAPTION_WORD_NUMERATOR = 2
private const val CAPTION_WORD_ROUNDING = 2
private const val CAPTION_WORD_DENOMINATOR = 3

/**
 * Narrowest caption column for a collapsed System Info tile. Taking two thirds of the longest title word
 * (never below [captionMinPx]) lets a long word break once with a hyphen instead of collapsing a portrait
 * phone to one column.
 */
internal fun systemInfoCaptionFloorPx(captionMinPx: Int, longestWordPx: Int): Int {
    val twoThirdsWordPx =
        (longestWordPx * CAPTION_WORD_NUMERATOR + CAPTION_WORD_ROUNDING) / CAPTION_WORD_DENOMINATOR
    return maxOf(captionMinPx, twoThirdsWordPx)
}

/**
 * Orientation sets the column ceiling; usable width and the measured tile floor can only lower it.
 */
internal fun resolveSystemInfoSpanCount(
    usableWidthPx: Int,
    fixedPartsPx: Int,
    captionMinPx: Int,
    longestWordPx: Int,
    isLandscape: Boolean,
): Int {
    val maxColumns = if (isLandscape) SPAN_COUNT_LANDSCAPE else SPAN_COUNT_PORTRAIT
    val minTileWidthPx = fixedPartsPx + systemInfoCaptionFloorPx(captionMinPx, longestWordPx)
    if (usableWidthPx <= 0 || minTileWidthPx <= 0) return 1
    return (usableWidthPx / minTileWidthPx).coerceIn(1, maxColumns)
}
