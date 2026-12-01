package com.sza.fastmediasorter.ui.systeminfo.helpers

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SearchView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.clipboard.copyTextToClipboard
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.systeminfo.SystemInfoReport
import com.sza.fastmediasorter.core.systeminfo.SystemInfoSection
import com.sza.fastmediasorter.core.systeminfo.renderSystemInfo
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.databinding.ActivitySystemInfoBinding
import com.sza.fastmediasorter.domain.repository.SystemInfoGroupStateRepository
import com.sza.fastmediasorter.ui.common.help.HelpOpenManager
import com.sza.fastmediasorter.ui.systeminfo.adapter.SystemInfoAdapter
import com.sza.fastmediasorter.ui.systeminfo.model.SystemInfoListItem
import com.sza.fastmediasorter.util.queryIntentActivitiesCompat
import com.sza.fastmediasorter.utils.applySystemBarInsetPadding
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

/** Keeps report gathering, rendering and export behaviour out of the screen host. */
class SystemInfoWindowManager @Inject constructor(
    private val systemInfoDialogManager: SystemInfoDialogManager,
    @ApplicationContext private val appContext: Context,
    groupStateRepository: SystemInfoGroupStateRepository,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    private var currentReport: SystemInfoReport? = null
    private var systemInfoAdapter: SystemInfoAdapter? = null
    private val expansionState = SystemInfoExpansionState(groupStateRepository)
    private var currentQuery: String = ""

    suspend fun gather(context: Context): SystemInfoReport = systemInfoDialogManager.gather(context)

    fun bind(activity: AppCompatActivity, binding: ActivitySystemInfoBinding) {
        binding.root.applySystemBarInsetPadding()
        binding.systemInfoToolbar.setUpNavigation(activity)
        binding.systemInfoToolbar.setOnMenuItemClickListener { item -> onAction(activity, binding, item.itemId) }

        systemInfoAdapter = SystemInfoAdapter(
            onToggleSection = { stateKey ->
                expansionState.toggle(stateKey)
                updateExpandCollapseIcon(binding)
                filterAndSubmit(currentQuery)
            },
            onCopySection = { stateKey -> onCopySection(stateKey) },
            onCopyField = { label, value -> onCopyField(label, value) },
        )

        val spanCount = resolveSpanCount(activity.resources)
        val gridLayoutManager = GridLayoutManager(activity, spanCount).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int {
                    val item = systemInfoAdapter?.currentList?.getOrNull(position) ?: return spanCount
                    return when (item) {
                        is SystemInfoListItem.SectionHeader -> if (item.isExpanded) spanCount else 1
                        is SystemInfoListItem.Field -> spanCount
                        is SystemInfoListItem.EmptyState -> spanCount
                    }
                }
            }
        }

        binding.systemInfoRecyclerView.apply {
            layoutManager = gridLayoutManager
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
            // S4328: the "?" of the screen's own toolbar menu; the map decides through the host's id.
            R.id.action_help -> HelpOpenManager.open(activity, activity::class.java.simpleName, null)
            else -> return false
        }
        return true
    }

    fun render(binding: ActivitySystemInfoBinding, report: SystemInfoReport) {
        currentReport = report
        binding.systemInfoToolbar.menu.findItem(R.id.action_system_info_copy_full)?.isVisible = report.hasSensitive
        updateExpandCollapseIcon(binding)
        filterAndSubmit(currentQuery)
    }

    private fun toggleExpandCollapseAll(binding: ActivitySystemInfoBinding) {
        val sections = nonEmptySections() ?: return
        expansionState.setAll(sections, expanded = !expansionState.allExpanded(sections))
        updateExpandCollapseIcon(binding)
        filterAndSubmit(currentQuery)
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

    private fun filterAndSubmit(query: String) {
        val report = currentReport ?: return
        val items = mutableListOf<SystemInfoListItem>()
        val trimmedQuery = query.trim()
        val isSearch = trimmedQuery.isNotEmpty()

        report.sections.filter { it.fields.isNotEmpty() }.forEach { section ->
            val matchingFields = if (isSearch) {
                section.fields.filter { (label, value) ->
                    label.contains(trimmedQuery, ignoreCase = true) ||
                        value.contains(trimmedQuery, ignoreCase = true) ||
                        section.title.contains(trimmedQuery, ignoreCase = true)
                }
            } else {
                section.fields
            }

            if (matchingFields.isNotEmpty()) {
                // A search expands every matching group for the view only; it must not overwrite what the
                // user left remembered.
                val isExpanded = isSearch || expansionState.isExpanded(section.stateKey)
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

        systemInfoAdapter?.submitList(items)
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

    /**
     * Orientation sets the ceiling; the window width and the text scale (through the sp caption minimum) can
     * only lower it, so a tile always fits its caption, the chevron, the icon and the 48 dp copy target.
     */
    private fun resolveSpanCount(resources: Resources): Int {
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val maxColumns = if (isLandscape) SPAN_COUNT_LANDSCAPE else SPAN_COUNT_PORTRAIT
        val leadingSlot = resources.getDimensionPixelSize(R.dimen.settings_help_icon_size) +
            resources.getDimensionPixelSize(R.dimen.system_info_group_leading_spacing)
        val fixedParts = 2 * resources.getDimensionPixelSize(R.dimen.margin_tiny) +
            2 * resources.getDimensionPixelSize(R.dimen.system_info_group_padding_horizontal) +
            2 * leadingSlot +
            resources.getDimensionPixelSize(R.dimen.touch_target_min_height)
        val minTileWidth = fixedParts + resources.getDimensionPixelSize(R.dimen.system_info_group_caption_min_width)
        val windowWidth = resources.configuration.screenWidthDp * resources.displayMetrics.density
        return (windowWidth / minTileWidth).toInt().coerceIn(1, maxColumns)
    }

    private companion object {
        const val SPAN_COUNT_PORTRAIT = 2
        const val SPAN_COUNT_LANDSCAPE = 4
    }
}
