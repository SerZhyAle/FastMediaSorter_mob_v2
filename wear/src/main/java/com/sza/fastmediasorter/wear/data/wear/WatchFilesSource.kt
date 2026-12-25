package com.sza.fastmediasorter.wear.data.wear

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.ContextCompat
import com.sza.fastmediasorter.wear.data.repository.incomingFilesDirectory
import com.sza.fastmediasorter.wear.domain.model.WearMediaFile
import com.sza.fastmediasorter.wear.domain.repository.WearMediaRepository
import com.sza.fastmediasorter.wear.util.MediaMimeTypes
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/** One file this watch offers the phone, with the [uri] its bytes are read from. */
internal data class WatchSharedFile(
    val token: String,
    val name: String,
    val mimeType: String?,
    val sizeBytes: Long,
    val modifiedAtMillis: Long,
    val uri: Uri
)

/**
 * The files this watch shows to the phone: what the phone sent here, plus the watch's own library under
 * the type switches its wearer chose.
 *
 * Two sources because neither covers the other - a received file lives in the app's own directory and
 * MediaStore does not index it, while the library is reachable through MediaStore alone.
 */
class WatchFilesSource @Inject constructor(
    @ApplicationContext private val context: Context,
    private val mediaRepository: WearMediaRepository
) {

    internal suspend fun list(): List<WatchSharedFile> = withContext(Dispatchers.IO) {
        val library = mediaRepository.getAllMediaFiles().first().getOrElse { error ->
            // Without the permission a refusal is expected and the received files are still worth listing;
            // with it the store has failed, and a silently shortened list would pass for the whole one.
            if (hasMediaAccess()) throw error
            emptyList()
        }
        mergeSharedFiles(receivedFiles(), library.map { it.toSharedFile() })
    }

    /**
     * The file behind [token], or null when the current listing does not hold it. The listing is the only
     * authority: a token is compared and never parsed, so it cannot address anything the watch hides.
     */
    internal suspend fun resolve(token: String): WatchSharedFile? = list().firstOrNull { it.token == token }

    fun hasMediaAccess(): Boolean = MEDIA_PERMISSIONS.any { permission ->
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun receivedFiles(): List<WatchSharedFile> {
        // The directory falls back to the app's private one when shared storage is absent, and that one
        // holds the app's own state next to the received files.
        val directory = incomingFilesDirectory(context).takeIf { it != context.filesDir }
        return directory?.listFiles().orEmpty().filter { it.isReceivedContent() }.map { file ->
            WatchSharedFile(
                token = RECEIVED_TOKEN_PREFIX + file.name,
                name = file.name,
                mimeType = MediaMimeTypes.fromFileName(file.name),
                sizeBytes = file.length(),
                modifiedAtMillis = file.lastModified(),
                uri = Uri.fromFile(file)
            )
        }
    }

    // A dot name is a copy still being written, and the background frame is a setting, not a file.
    private fun File.isReceivedContent(): Boolean =
        isFile && !name.startsWith('.') && name != WearDataLayerPaths.BACKGROUND_IMAGE_FILE_NAME

    private fun WearMediaFile.toSharedFile() = WatchSharedFile(
        token = LIBRARY_TOKEN_PREFIX + id,
        name = name,
        mimeType = mimeType,
        sizeBytes = size,
        modifiedAtMillis = TimeUnit.SECONDS.toMillis(dateModified),
        uri = uri
    )

    private companion object {
        const val RECEIVED_TOKEN_PREFIX = "r:"
        const val LIBRARY_TOKEN_PREFIX = "m:"

        val MEDIA_PERMISSIONS = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            listOf(
                Manifest.permission.READ_MEDIA_AUDIO,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_IMAGES
            )
        } else {
            listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }
}

/**
 * Both sources newest first. The token breaks a tie so that consecutive pages of one browse cut the
 * same order, and a received file that an older platform also indexed is listed once.
 */
internal fun mergeSharedFiles(
    received: List<WatchSharedFile>,
    library: List<WatchSharedFile>
): List<WatchSharedFile> {
    val receivedContent = received.mapTo(HashSet()) { it.name to it.sizeBytes }
    return (received + library.filterNot { (it.name to it.sizeBytes) in receivedContent })
        .distinctBy { it.token }
        .sortedWith(compareByDescending<WatchSharedFile> { it.modifiedAtMillis }.thenBy { it.token })
}
