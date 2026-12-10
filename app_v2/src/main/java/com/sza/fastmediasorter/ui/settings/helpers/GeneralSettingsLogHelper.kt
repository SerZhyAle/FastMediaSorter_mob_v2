package com.sza.fastmediasorter.ui.settings.helpers

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.debug.DebugToolsBridge
import com.sza.fastmediasorter.core.logging.DiagnosticArchive
import com.sza.fastmediasorter.core.security.SecretMasker
import com.sza.fastmediasorter.data.debug.ReleasedTicketsDataSource
import com.sza.fastmediasorter.databinding.FragmentSettingsGeneralBinding
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.usecase.GetDestinationsUseCase
import com.sza.fastmediasorter.domain.usecase.SaveTextFileToResourceUseCase
import com.sza.fastmediasorter.ui.common.support.SupportDestination
import com.sza.fastmediasorter.ui.common.support.SupportIntentFactory
import com.sza.fastmediasorter.ui.diagnostics.LogReviewActivity
import com.sza.fastmediasorter.ui.dialog.DestinationPickerDialog
import com.sza.fastmediasorter.ui.dialog.ScrollableTextDialog
import com.sza.fastmediasorter.ui.main.helpers.VersionOverlayManager
import com.sza.fastmediasorter.ui.systeminfo.SystemInfoActivity
import com.sza.fastmediasorter.util.showBoundTo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

class GeneralSettingsLogHelper(
    private val binding: FragmentSettingsGeneralBinding,
    private val fragment: Fragment,
    private val saveLogsLauncher: ActivityResultLauncher<String>,
    private val getDestinationsUseCase: GetDestinationsUseCase,
    private val saveTextFileToResourceUseCase: SaveTextFileToResourceUseCase,
) {
    fun setupVersionInfo() {
        val versionName = VersionOverlayManager.resolveDisplayVersionName(fragment.requireContext())
        val versionCode = com.sza.fastmediasorter.BuildConfig.VERSION_CODE
        val versionInfo = "$versionName | Build $versionCode | ${SupportIntentFactory.SUPPORT_EMAIL}"
        // Keep a compact hardware line under the version so screenshot-only bug reports still identify the device.
        binding.tvVersionInfo.text = "$versionInfo\n${buildDeviceSummary()}"
        binding.tvVersionInfo.setOnClickListener { openEmailClient() }
        binding.tvVersionInfo.setOnLongClickListener {
            val intent = DebugToolsBridge.maybeCreateDebugMenuIntent(fragment.requireContext())
            if (intent != null) fragment.startActivity(intent) else shareLogs()
            true
        }
    }

    fun setupButtons() {
        binding.btnShowLog.setOnClickListener { showLogDialog(fullLog = true) }
        binding.btnShowSessionLog.setOnClickListener { showLogDialog(fullLog = false) }
        binding.btnShareLogs?.setOnClickListener { shareLogs() }
        binding.btnSaveLogs?.setOnClickListener { launchSaveLogs() }
        binding.btnSystemInfo?.setOnClickListener { showSystemInfoDialog() }
        // S1783: the button lives in the debug-tools group, which GeneralSettingsViewSetupHelper
        // already hides outside a debug build - so this only wires the click.
        binding.btnReleasedTickets?.setOnClickListener { showReleasedTicketsDialog() }
    }

    private fun showReleasedTicketsDialog() {
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            val tickets = ReleasedTicketsDataSource.read(fragment.requireContext())
            if (!fragment.isAdded || fragment.view == null) return@launch
            val message = if (tickets.isEmpty()) {
                fragment.getString(R.string.released_tickets_empty)
            } else {
                tickets.joinToString(separator = "\n") { "${it.id}  ${it.slug}  ${it.status}" }
            }
            ScrollableTextDialog.show(
                context = fragment.requireContext(),
                title = fragment.getString(R.string.released_tickets_title),
                message = message,
                monospace = true,
            )
        }
    }

    fun showSystemInfoDialog() {
        val context = fragment.requireContext()
        fragment.startActivity(SystemInfoActivity.createIntent(context, openedFromSettings = true))
    }

    /** S5133: every send of the archive starts on the review screen, which builds it and picks the way out. */
    fun shareLogs() {
        val context = fragment.requireContext()
        fragment.startActivity(
            LogReviewActivity.createIntent(
                context,
                subject = context.getString(R.string.export_logs_subject),
                body = context.getString(R.string.crash_report_email_body_intro),
            )
        )
    }

    fun launchSaveLogs() {
        // Guard: check upfront whether any activity can handle ACTION_CREATE_DOCUMENT on this device.
        // Some custom/minimal AOSP firmware (e.g. SPRD) ships without a document picker, which would
        // cause ActivityNotFoundException if we launch the launcher directly. Using resolveActivity
        // avoids the exception being used as flow-control and keeps the log free of spurious stacks.
        val testIntent = android.content.Intent(android.content.Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(android.content.Intent.CATEGORY_OPENABLE)
            type = "application/zip"
        }
        val canSave = testIntent.resolveActivity(fragment.requireActivity().packageManager) != null
        if (canSave) {
            saveLogsLauncher.launch(DiagnosticArchive.fileName())
        } else {
            Timber.d("LogExport: CREATE_DOCUMENT not supported on this device - using share fallback")
            showSaveLogsNotSupportedDialog()
        }
    }

    fun showLogDialog(fullLog: Boolean) {
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            val logText = withContext(Dispatchers.IO) {
                if (fullLog) getFullLog() else getSessionLog()
            }
            if (!fragment.isAdded || fragment.view == null) return@launch
            ScrollableTextDialog.show(
                context = fragment.requireContext(),
                title = if (fullLog) {
                    fragment.getString(
                        R.string.settings_application_log_title
                    )
                } else {
                    fragment.getString(R.string.show_current_session_log)
                },
                message = logText,
                monospace = true,
                onSaveClick = { showSaveLogToResourceDialog(fullLog = fullLog, logText = logText) }
            )
        }
    }

    private fun showSaveLogToResourceDialog(fullLog: Boolean, logText: String) {
        DestinationPickerDialog(
            context = fragment.requireContext(),
            lifecycleOwner = fragment.viewLifecycleOwner,
            getDestinationsUseCase = getDestinationsUseCase,
            currentSelection = null,
            title = fragment.getString(R.string.settings_log_save_destination_title),
            allowClear = false,
            onResourceSelected = { resource ->
                resource ?: return@DestinationPickerDialog
                saveLogToResource(resource, fullLog, logText)
            }
        ).show()
    }

    private fun saveLogToResource(resource: MediaResource, fullLog: Boolean, logText: String) {
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                saveTextFileToResourceUseCase(
                    resource = resource,
                    fileName = buildLogFileName(fullLog),
                    content = logText,
                )
            }
            if (!fragment.isAdded || fragment.view == null) return@launch
            result.fold(
                onSuccess = {
                    Toast.makeText(
                        fragment.requireContext(),
                        fragment.getString(R.string.settings_log_saved_to_resource, resource.name),
                        Toast.LENGTH_SHORT
                    ).show()
                },
                onFailure = { error ->
                    Timber.e(error, "GeneralSettingsLogHelper: failed to save log to resource")
                    Toast.makeText(
                        fragment.requireContext(),
                        R.string.settings_log_save_failed,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            )
        }
    }

    private fun showSaveLogsNotSupportedDialog() {
        MaterialAlertDialogBuilder(fragment.requireContext())
            .setTitle(R.string.save_debug_logs)
            .setMessage(R.string.save_logs_not_supported)
            .setPositiveButton(R.string.share) { _, _ -> shareLogs() }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(fragment)
    }

    private fun buildDeviceSummary(): String {
        val model = sanitizeBuildField(Build.MODEL)
        val product = sanitizeBuildField(Build.PRODUCT, fallback = sanitizeBuildField(Build.DEVICE))
        val androidRelease = sanitizeBuildField(Build.VERSION.RELEASE, fallback = Build.VERSION.SDK_INT.toString())
        return "$model-$product $androidRelease(${Build.VERSION.SDK_INT}) RAM:${getRoundedTotalRamGb()}G"
    }

    private fun sanitizeBuildField(value: String?, fallback: String = "unknown"): String {
        return value?.takeIf { it.isNotBlank() } ?: fallback
    }

    private fun getRoundedTotalRamGb(): Int {
        val activityManager = fragment.requireContext().getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memoryInfo)
        // Round to the marketed RAM size because this label is for quick human diagnostics, not precise profiling.
        return (memoryInfo.totalMem / (1024.0 * 1024.0 * 1024.0)).roundToInt().coerceAtLeast(1)
    }

    private fun openEmailClient() {
        // S0118: route the bug-report channel through SupportIntentFactory so the
        // mailto target lives in one place. The "About .. (mobile)" prefix stays so support
        // filters keep matching; S3392 corrected the product name to the one that ships.
        val version = com.sza.fastmediasorter.BuildConfig.VERSION_NAME
        val subject = "About FastMediaSorter (mobile) $version"
        val intent = android.content.Intent.createChooser(
            SupportIntentFactory.build(
                context = fragment.requireContext(),
                destination = SupportDestination.REPORT_PROBLEM,
                emailSubject = subject,
            ),
            fragment.getString(R.string.send_email),
        )
        try {
            fragment.startActivity(intent)
        } catch (e: Exception) {
            Timber.e(e, "Failed to open email client")
            Toast.makeText(fragment.requireContext(), R.string.no_email_client, Toast.LENGTH_SHORT).show()
        }
    }

    private fun getFullLog(): String {
        return try {
            val process = Runtime.getRuntime().exec("logcat -d -v time")
            val lines = java.io.BufferedReader(java.io.InputStreamReader(process.inputStream)).use {
                readTailLines(it, FULL_LOG_TAIL_LINES)
            }
            if (lines.isEmpty()) {
                fragment.getString(R.string.settings_log_empty)
            } else {
                val log = lines.joinToString(separator = "\n", postfix = "\n")
                fragment.getString(R.string.settings_log_last_lines, lines.size, log)
            }
        } catch (e: Exception) {
            fragment.getString(R.string.settings_log_read_failed)
        }
    }

    private fun getSessionLog(): String {
        return try {
            val packageName = fragment.requireContext().packageName
            val process = Runtime.getRuntime().exec("logcat -d -v time")
            val log = StringBuilder()
            var lineCount = 0
            java.io.BufferedReader(java.io.InputStreamReader(process.inputStream)).use { reader ->
                forEachRedactedLine(reader, keep = { isAppLogLine(it, packageName) }) { line ->
                    log.append(line).append("\n")
                    lineCount++
                }
            }
            if (log.isEmpty()) {
                fragment.getString(R.string.settings_log_empty_session)
            } else {
                fragment.getString(R.string.settings_log_current_session_body, lineCount, log.toString())
            }
        } catch (e: Exception) {
            fragment.getString(R.string.settings_log_read_failed)
        }
    }

    private fun buildLogFileName(fullLog: Boolean): String {
        val stamp = SimpleDateFormat("yy-MM-dd_HH-mm-ss", Locale.US).format(Date())
        val prefix = if (fullLog) "app_log" else "session_log"
        return "${prefix}_$stamp.txt"
    }
}

private const val FULL_LOG_TAIL_LINES = 512

private fun isAppLogLine(line: String, packageName: String): Boolean =
    line.contains(packageName, ignoreCase = true) || line.contains("FastMediaSorter", ignoreCase = true)

/**
 * Feeds [sink] every line [keep] accepts, redacted: DIAGNOSTIC-REPORT sections 7 and 10, because the dump is shown,
 * copied, shared and saved from here. [keep] judges the raw line, since redaction replaces the app data path that
 * carries the package name. The redactor reads every line, kept or not, so a private-key block that opens on a
 * rejected line is still dropped.
 */
internal fun forEachRedactedLine(
    reader: java.io.BufferedReader,
    keep: (String) -> Boolean,
    sink: (String) -> Unit,
) {
    val sanitizer = SecretMasker.LineSanitizer()
    reader.forEachLine { line ->
        val redacted = sanitizer.sanitizeLine(line)
        if (redacted != null && keep(line)) sink(redacted)
    }
}

/**
 * Keeps only the last [maxLines] lines while streaming, so a large logcat dump is never held whole. Lines are
 * redacted before the cut (DIAGNOSTIC-REPORT section 8 C): a tail can begin inside a private-key block.
 */
internal fun readTailLines(reader: java.io.BufferedReader, maxLines: Int): List<String> {
    val tail = ArrayDeque<String>(maxLines)
    forEachRedactedLine(reader, keep = { true }) { line ->
        if (tail.size == maxLines) tail.removeFirst()
        tail.addLast(line)
    }
    return tail.toList()
}
