package com.sza.fastmediasorter.ui.feedback.helpers

import android.net.Uri
import android.text.format.Formatter
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.util.showBoundTo
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import java.util.zip.ZipInputStream

/** Lets the sender read the diagnostic archive before it leaves: file list first, then a file's text. */
class FeedbackLogPreviewManager(
    private val activity: AppCompatActivity,
    private val ioDispatcher: CoroutineDispatcher,
) {

    private class Entry(val name: String, val bytes: Long, val head: String)

    fun show(uri: Uri) {
        activity.lifecycleScope.launch {
            val entries = withContext(ioDispatcher) { read(uri) }
            if (entries.isEmpty()) {
                Timber.w("Feedback log preview: the archive has nothing readable")
                return@launch
            }
            showList(entries)
        }
    }

    private fun showList(entries: List<Entry>) {
        val labels = entries.map { "${it.name} - ${Formatter.formatShortFileSize(activity, it.bytes)}" }
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.feedback_logs_preview_title)
            .setItems(labels.toTypedArray()) { _, index -> showText(entries[index]) }
            .setNegativeButton(R.string.close, null)
            .showBoundTo(activity)
    }

    private fun showText(entry: Entry) {
        MaterialAlertDialogBuilder(activity)
            .setTitle(entry.name)
            .setMessage(entry.head)
            .setPositiveButton(R.string.close, null)
            .showBoundTo(activity)
    }

    private fun read(uri: Uri): List<Entry> = try {
        activity.contentResolver.openInputStream(uri)?.use { stream ->
            ZipInputStream(stream).use { zip ->
                generateSequence { zip.nextEntry }.map { entry -> readEntry(zip, entry.name) }.toList()
            }
        }.orEmpty()
    } catch (e: IOException) {
        Timber.w(e, "Feedback log preview: the archive could not be read")
        emptyList()
    }

    /** Keeps only the start of each file: a whole log does not fit a dialog and need not stay in memory. */
    private fun readEntry(zip: ZipInputStream, name: String): Entry {
        val head = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_BYTES)
        var total = 0L
        var count = zip.read(buffer)
        while (count >= 0) {
            val room = PREVIEW_BYTES - head.size()
            if (room > 0) head.write(buffer, 0, minOf(count, room))
            total += count
            count = zip.read(buffer)
        }
        return Entry(name, total, head.toString(Charsets.UTF_8.name()))
    }

    private companion object {
        const val BUFFER_BYTES = 8192
        const val PREVIEW_BYTES = 16_384
    }
}
