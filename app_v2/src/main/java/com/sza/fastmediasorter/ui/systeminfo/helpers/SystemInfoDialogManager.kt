package com.sza.fastmediasorter.ui.systeminfo.helpers

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.clipboard.copyTextToClipboard
import com.sza.fastmediasorter.core.systeminfo.SystemInfoReport
import com.sza.fastmediasorter.domain.usecase.GatherSystemInfoUseCase
import com.sza.fastmediasorter.ui.cameracapture.helpers.CameraLensSelectionReporter
import com.sza.fastmediasorter.util.showBoundToHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import timber.log.Timber
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/** S1261: bounded wait for CameraX init on the report path - degrade, never hang the dialog. */
private const val CAMERA_APP_VIEW_TIMEOUT_SECONDS = 3L

/**
 * Coordinates gathering the system-information report off the main thread and confirming the
 * unmasked full-report copy when the report holds masked fields.
 */
class SystemInfoDialogManager @Inject constructor(
    private val gatherSystemInfoUseCase: GatherSystemInfoUseCase
) {

    /** Collects the report off the main thread. The use case reads disk and binders and never throws. */
    suspend fun gather(context: Context): SystemInfoReport {
        val appContext = context.applicationContext
        return runInterruptible(Dispatchers.IO) {
            gatherSystemInfoUseCase(buildCameraAppView(appContext))
        }
    }

    /** Confirms with the user before copying unmasked sensitive fields to the clipboard. */
    fun confirmAndCopyFullReport(context: Context, fullText: String) {
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.system_info_reveal_confirm_title)
            .setMessage(R.string.system_info_reveal_confirm_text)
            .setPositiveButton(R.string.system_info_copy_full_report) { _, _ ->
                context.copyTextToClipboard("System info", fullText, sensitive = true)
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundToHost(context)
    }

    /**
     * S1261: what the capture screen derived from the platform camera tree, or why it could not.
     * Values stay technical-English on purpose - the section is pasted back verbatim in reports.
     * Never throws and never hangs: CameraX init gets a bounded wait and degrades to an error line.
     */
    private fun buildCameraAppView(context: Context): List<String> {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) return listOf("camera permission not granted")
        return runCatching {
            val provider = ProcessCameraProvider.getInstance(context)
                .get(CAMERA_APP_VIEW_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            CameraLensSelectionReporter().report(provider)
        }.getOrElse { error ->
            Timber.w(error, "System info: camera app view unavailable")
            listOf("unavailable: ${error.javaClass.simpleName}")
        }
    }
}
