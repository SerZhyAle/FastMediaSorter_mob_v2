package com.sza.fastmediasorter.data.transfer.local

import android.os.Build
import android.os.Environment
import android.webkit.MimeTypeMap
import com.sza.fastmediasorter.data.transfer.local.LocalDestinationCategory.NonPublic
import com.sza.fastmediasorter.data.transfer.local.LocalDestinationCategory.PublicCollection
import java.io.File
import javax.inject.Inject

/**
 * Classifies an absolute local filesystem path into a [LocalDestinationCategory].
 *
 * The first path segment under the external storage root is inspected against
 * the canonical `Environment.DIRECTORY_*` constants. Anything that matches
 * a media collection becomes a [PublicCollection] (with the appropriate
 * `Kind`); everything else - including paths outside external storage -
 * becomes a [NonPublic].
 *
 * Pure path arithmetic + extension-based MIME resolution. No `Context` injected.
 *
 * See strategic spec S0231 §6.1 (boundary rule) and §6.3 (MIME resolution).
 */
open class LocalDestinationClassifier @Inject constructor() {

    open fun classify(absolutePath: String): LocalDestinationCategory {
        val displayName = File(absolutePath).name
        val mimeType = resolveMimeType(displayName)
        val segments = folderSegments(absolutePath)
        val kind = segments?.let { matchPublicCollectionKind(it.first(), mimeType) }

        return if (segments == null || kind == null) {
            NonPublic(
                absolutePath = absolutePath,
                displayName = displayName,
                mimeType = mimeType
            )
        } else {
            PublicCollection(
                collection = kind,
                relativePath = relativePathOf(segments),
                displayName = displayName,
                mimeType = mimeType
            )
        }
    }

    /**
     * [classify] for a file this app creates under a name it chose. A non-media file under Documents goes
     * through the MediaStore Files collection: scoped storage refuses a raw file stream there to an app
     * without all-files access, while a Files insert with RELATIVE_PATH `Documents/` is the supported route
     * (MediaProvider ensureFileColumns accepts Documents for non-media types). Transfers keep [classify]:
     * their overwrite deletes the file at its raw path, which an index row misses for a never-indexed file.
     */
    open fun classifyNewFile(absolutePath: String): LocalDestinationCategory {
        val category = classify(absolutePath)
        val documentsSegments = folderSegments(absolutePath)
            ?.takeIf { it.first() == Environment.DIRECTORY_DOCUMENTS }
        return if (category is NonPublic && documentsSegments != null && !isMediaMimeType(category.mimeType)) {
            PublicCollection(
                collection = PublicCollection.Kind.FILES,
                relativePath = relativePathOf(documentsSegments),
                displayName = category.displayName,
                mimeType = category.mimeType
            )
        } else {
            category
        }
    }

    /**
     * Path segments below the primary external storage root, file name included, or null when the path
     * is outside it, is the bare root or names a file directly in the root - all of which are non-public.
     */
    private fun folderSegments(absolutePath: String): List<String>? {
        val externalRoot = runCatching { Environment.getExternalStorageDirectory() }.getOrNull()
            ?.absolutePath
            ?.trimEnd('/')
        val normalizedInput = absolutePath.trimEnd('/')
        val segments = if (externalRoot != null && normalizedInput.startsWith("$externalRoot/")) {
            normalizedInput.substring(externalRoot.length + 1).split('/').filter { it.isNotEmpty() }
        } else {
            emptyList()
        }
        return segments.takeIf { it.size >= MIN_PUBLIC_SEGMENTS }
    }

    // RELATIVE_PATH is everything except the last segment (filename), with trailing slash.
    private fun relativePathOf(segments: List<String>): String =
        segments.dropLast(1).joinToString(separator = "/", postfix = "/")

    private fun isMediaMimeType(mimeType: String): Boolean =
        MEDIA_MIME_PREFIXES.any { mimeType.startsWith(it) }

    /**
     * S1924: the folder alone cannot decide the collection. DCIM and Pictures legitimately hold video
     * - every device camera writes its recordings beside its photos - and MediaStore refuses a
     * video insert into the images collection outright ("MIME type video/mp4 cannot be inserted
     * into content://media/external/images/media"), which is how the mirror's video capture failed on
     * a real phone while its photo capture succeeded. So the two picture folders ask the MIME type;
     * every other folder is single-kind and does not.
     */
    private fun matchPublicCollectionKind(segment: String, mimeType: String?): PublicCollection.Kind? = when (segment) {
        Environment.DIRECTORY_MUSIC,
        Environment.DIRECTORY_PODCASTS,
        getAudiobooksDirectoryName(),
        getRecordingsDirectoryName(),
        Environment.DIRECTORY_RINGTONES,
        Environment.DIRECTORY_NOTIFICATIONS,
        Environment.DIRECTORY_ALARMS -> PublicCollection.Kind.AUDIO
        Environment.DIRECTORY_MOVIES -> PublicCollection.Kind.VIDEO
        Environment.DIRECTORY_PICTURES,
        Environment.DIRECTORY_DCIM ->
            if (mimeType?.startsWith("video/") == true) {
                PublicCollection.Kind.VIDEO
            } else {
                PublicCollection.Kind.IMAGES
            }
        Environment.DIRECTORY_DOWNLOADS -> PublicCollection.Kind.DOWNLOADS
        else -> null
    }

    private fun getAudiobooksDirectoryName(): String {
        // DIRECTORY_AUDIOBOOKS was added after the app's minSdk.
        // Keep using the canonical folder name on older devices so plain path
        // classification does not crash during field lookup.
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Environment.DIRECTORY_AUDIOBOOKS
        } else {
            LEGACY_AUDIOBOOKS_DIRECTORY
        }
    }

    private fun getRecordingsDirectoryName(): String {
        // DIRECTORY_RECORDINGS was added in API 31 (after the app's minSdk). Use the canonical folder
        // name on older devices so plain path classification does not crash during field lookup
        // (S0523 quick voice capture writes here on API 31+).
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Environment.DIRECTORY_RECORDINGS
        } else {
            LEGACY_RECORDINGS_DIRECTORY
        }
    }

    private fun resolveMimeType(displayName: String): String {
        val extension = displayName.substringAfterLast('.', missingDelimiterValue = "")
            .lowercase()
        if (extension.isEmpty()) return DEFAULT_MIME
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
            ?: fallbackMimeType(extension)
            ?: DEFAULT_MIME
    }

    private fun fallbackMimeType(extension: String): String? = when (extension) {
        // Common transfer targets still need stable MIME metadata when the
        // platform MIME registry is incomplete in unit tests or stripped runtimes.
        "mp3" -> "audio/mpeg"
        "mp4", "m4v" -> "video/mp4"
        "pdf" -> "application/pdf"
        "txt" -> "text/plain"
        else -> null
    }

    private companion object {
        const val DEFAULT_MIME = "application/octet-stream"

        // A public collection needs a top-level folder and a file name below it.
        const val MIN_PUBLIC_SEGMENTS = 2
        val MEDIA_MIME_PREFIXES = listOf("image/", "video/", "audio/")
        const val LEGACY_AUDIOBOOKS_DIRECTORY = "Audiobooks"
        const val LEGACY_RECORDINGS_DIRECTORY = "Recordings"
    }
}
