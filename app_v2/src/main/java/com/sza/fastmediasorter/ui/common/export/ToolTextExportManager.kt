package com.sza.fastmediasorter.ui.common.export

import android.content.Context
import android.widget.Toast
import androidx.annotation.StringRes
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.domain.usecase.WriteCaptureFileUseCase
import com.sza.fastmediasorter.util.CaptureDestinationPolicy
import com.sza.fastmediasorter.util.CaptureFileNamer
import com.sza.fastmediasorter.utils.MediaStoreNotifier
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import javax.inject.Inject

/**
 * Saves a built-in tool's text result as a CAPTURE-OUTPUT `text` file: UTF-8 without BOM with LF line
 * ends, into Documents with Downloads as the one fallback, never overwriting. The user is always told
 * the folder and the name the file really got, so a fallback is not silent.
 */
class ToolTextExportManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val writeCaptureFile: WriteCaptureFileUseCase,
    @ApplicationScope private val appScope: CoroutineScope,
) {

    /**
     * Writes [content] under a name ending in [label]. Runs in the application scope so closing the tool
     * cannot cut a half-written export off; the returned job completes once the outcome has been told.
     */
    fun export(content: String, label: String, @StringRes failureMessage: Int): Job = appScope.launch {
        val location = withContext(Dispatchers.IO) {
            runCatching { write(content, label) }
                .onFailure { Timber.e(it, "ToolTextExportManager: export of %s failed", label) }
                .getOrNull()
        }
        val message = location?.let { context.getString(R.string.tool_text_export_saved, it) }
            ?: context.getString(failureMessage)
        withContext(Dispatchers.Main) { Toast.makeText(context, message, Toast.LENGTH_LONG).show() }
    }

    /** Returns `<folder>/<final name>`, or null when neither folder took the file. */
    private suspend fun write(content: String, label: String): String? {
        val name = CaptureFileNamer.nameAt(
            CaptureFileNamer.CaptureKind.TEXT,
            EXTENSION,
            System.currentTimeMillis(),
            label,
        )
        val temp = File(context.cacheDir, name)
        return try {
            temp.writeText(content.replace("\r\n", "\n").trimEnd('\n') + "\n", Charsets.UTF_8)
            writeWithFallback(temp, name)
        } finally {
            temp.delete()
        }
    }

    private suspend fun writeWithFallback(temp: File, name: String): String? {
        val folders = listOf(
            CaptureDestinationPolicy.resolveDocumentsDestination(),
            CaptureDestinationPolicy.downloadsDirectory(),
        ).distinct()
        return folders.firstNotNullOfOrNull { folder ->
            writeCaptureFile(temp, folder.absolutePath, name)
                .onFailure { Timber.w(it, "ToolTextExportManager: write to %s failed", folder) }
                .getOrNull()
                ?.also { MediaStoreNotifier.notifyFile(context, it.location, NOTIFY_TAG) }
                ?.let { "${folder.name}/${it.displayName}" }
        }
    }

    private companion object {
        const val EXTENSION = ".txt"
        const val NOTIFY_TAG = "tool-text-export"
    }
}
