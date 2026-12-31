package com.sza.fastmediasorter.ui.streams.helpers

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.util.showBoundTo
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.InputStream

/**
 * Picks a local playlist file for the streams import dialog, hands it to [onPlaylistPicked], and owns
 * the "not imported" dialog - a toast cuts a failure reason off after two lines.
 *
 * Construct it as an Activity property: `registerForActivityResult` must run before the host is STARTED.
 */
class StreamPlaylistFileImportManager(
    private val activity: AppCompatActivity,
    private val onPlaylistPicked: (name: String, openFile: () -> InputStream?) -> Unit,
) {

    private val picker = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) deliver(uri)
    }

    /** Providers report .m3u under many types, so the picker accepts any document and the parser judges it. */
    fun pick() {
        picker.launch(arrayOf("*/*"))
    }

    /**
     * Imports [uri] handed in from outside the app when it is an M3U list, judged by [declaredType],
     * the provider's type or the file name. Returns false for anything else, which is left to the caller.
     */
    suspend fun importIfPlaylist(uri: Uri, declaredType: String?, ioDispatcher: CoroutineDispatcher): Boolean {
        val isPlaylist = withContext(ioDispatcher) {
            isPlaylistType(declaredType) ||
                isPlaylistType(providerType(uri)) ||
                isPlaylistName(displayName(uri) ?: uri.lastPathSegment)
        }
        if (isPlaylist) deliver(uri)
        return isPlaylist
    }

    // A foreign provider may refuse or fail either lookup; the remaining signals still decide.
    private fun providerType(uri: Uri): String? =
        runCatching { activity.contentResolver.getType(uri) }
            .onFailure { Timber.d(it, "Playlist detection: provider gave no type") }
            .getOrNull()

    private fun displayName(uri: Uri): String? =
        runCatching {
            activity.contentResolver
                .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        }
            .onFailure { Timber.d(it, "Playlist detection: provider gave no name") }
            .getOrNull()

    private fun isPlaylistType(type: String?): Boolean =
        type?.contains(PLAYLIST_TYPE_MARKER, ignoreCase = true) == true

    private fun isPlaylistName(name: String?): Boolean =
        name != null && PLAYLIST_EXTENSIONS.any { name.endsWith(it, ignoreCase = true) }

    fun showFailure(@StringRes messageRes: Int) {
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.streams_import_failed_title)
            .setMessage(messageRes)
            .setPositiveButton(R.string.ok, null)
            .showBoundTo(activity)
    }

    // The application resolver: the opener outlives this Activity if the import is still running.
    private fun deliver(uri: Uri) {
        val resolver = activity.applicationContext.contentResolver
        onPlaylistPicked(uri.toString()) { resolver.openInputStream(uri) }
    }

    private companion object {
        // Covers audio/x-mpegurl, audio/mpegurl and application/vnd.apple.mpegurl.
        const val PLAYLIST_TYPE_MARKER = "mpegurl"
        val PLAYLIST_EXTENSIONS = listOf(".m3u", ".m3u8")
    }
}
