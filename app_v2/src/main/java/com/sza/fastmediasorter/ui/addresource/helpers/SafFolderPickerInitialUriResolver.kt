package com.sza.fastmediasorter.ui.addresource.helpers

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.sza.fastmediasorter.core.debug.StrictModeHelper
import com.sza.fastmediasorter.domain.model.StorageVolumeInfo

/**
 * Resolves and persists the `DocumentsContract.EXTRA_INITIAL_URI` passed to
 * `ActivityResultContracts.OpenDocumentTree` from Add Resource so the system picker opens at
 * the tapped target, the last picked folder, or internal storage root instead of an unrelated
 * last-used folder from another app.
 */
internal object SafFolderPickerInitialUriResolver {

    const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
    const val PRIMARY_DOCUMENT_ID = "${StorageVolumeInfo.PRIMARY_VOLUME_ID}:"
    private const val PREFS_NAME = "add_resource_saf_picker_prefs"
    private const val KEY_LAST_INITIAL_URI = "last_initial_uri"
    private val EMULATED_PRIMARY_REGEX = Regex("^/storage/emulated/\\d+(?:/(.*))?$")

    /**
     * Maps a local filesystem path on primary storage or a mounted removable volume to an
     * external-storage document id (`primary:...` or `<volumeId>:...`). Returns null when
     * the path does not belong to a known external storage volume.
     */
    fun documentIdForPath(
        path: String,
        removableVolumes: List<StorageVolumeInfo> = emptyList(),
    ): String? {
        val normalized = normalizePath(path)
        val primaryMatch = if (normalized.isEmpty()) null else EMULATED_PRIMARY_REGEX.matchEntire(normalized)
        return when {
            normalized.isEmpty() -> null
            primaryMatch != null -> {
                val relative = primaryMatch.groupValues[1].trim('/')
                "${StorageVolumeInfo.PRIMARY_VOLUME_ID}:$relative"
            }
            else -> matchRemovableVolume(normalized, removableVolumes)
        }
    }

    fun documentIdForVolume(volume: StorageVolumeInfo): String = "${volume.id}:"

    /**
     * Picks the explicit initial document id from [targetVolume] or [targetPath] when known,
     * or returns null so the caller can fall back to the remembered folder or primary root.
     */
    fun resolveExplicitDocumentId(
        targetPath: String? = null,
        targetVolume: StorageVolumeInfo? = null,
        removableVolumes: List<StorageVolumeInfo> = emptyList(),
    ): String? = when {
        targetVolume != null -> documentIdForVolume(targetVolume)
        !targetPath.isNullOrBlank() -> documentIdForPath(targetPath, removableVolumes)
        else -> null
    }

    /**
     * Returns the initial URI for `OpenDocumentTree`:
     * 1. explicit [targetVolume] root,
     * 2. explicit [targetPath] document URI,
     * 3. last folder remembered by [rememberSelectedFolder],
     * 4. primary external storage root (`primary:`).
     */
    fun resolveInitialUri(
        context: Context,
        targetPath: String? = null,
        targetVolume: StorageVolumeInfo? = null,
        removableVolumes: List<StorageVolumeInfo> = emptyList(),
    ): Uri {
        val explicitDocId = resolveExplicitDocumentId(targetPath, targetVolume, removableVolumes)
        return when {
            explicitDocId != null -> DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_AUTHORITY, explicitDocId)
            else -> readRememberedInitialUri(context)
                ?: DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_AUTHORITY, PRIMARY_DOCUMENT_ID)
        }
    }

    /**
     * Persists the selected folder as a SAF initial-location URI so subsequent picker openings
     * start in the last chosen folder rather than the system's unrelated history.
     */
    fun rememberSelectedFolder(
        context: Context,
        uri: Uri,
        displayPath: String? = null,
        removableVolumes: List<StorageVolumeInfo> = emptyList(),
    ) {
        val initialUri = toRememberedInitialUri(uri, displayPath, removableVolumes) ?: return
        StrictModeHelper.allowDiskIO {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LAST_INITIAL_URI, initialUri.toString())
                .apply()
        }
    }

    internal fun toRememberedInitialUri(
        uri: Uri,
        displayPath: String? = null,
        removableVolumes: List<StorageVolumeInfo> = emptyList(),
    ): Uri? = when (uri.scheme) {
        "content" -> normalizeContentUri(uri)
        "file" -> {
            val rawPath = displayPath?.takeIf { it.isNotBlank() } ?: uri.path.orEmpty()
            documentIdForPath(rawPath, removableVolumes)?.let { docId ->
                DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_AUTHORITY, docId)
            }
        }
        else -> null
    }

    private fun matchRemovableVolume(
        normalizedPath: String,
        removableVolumes: List<StorageVolumeInfo>,
    ): String? {
        val matched = removableVolumes
            .asSequence()
            .filter { it.mountPath != null }
            .mapNotNull { volume ->
                val mount = normalizePath(volume.mountPath.orEmpty())
                if (mount.isEmpty()) null else volume to mount
            }
            .sortedByDescending { (_, mount) -> mount.length }
            .firstOrNull { (_, mount) ->
                normalizedPath == mount || normalizedPath.startsWith("$mount/")
            }
        return matched?.let { (volume, mount) ->
            val relative = if (normalizedPath == mount) {
                ""
            } else {
                normalizedPath.removePrefix("$mount/").trim('/')
            }
            "${volume.id}:$relative"
        }
    }

    private fun normalizeContentUri(uri: Uri): Uri? {
        val treeDocId = try {
            DocumentsContract.getTreeDocumentId(uri)
        } catch (_: IllegalArgumentException) {
            null
        }

        return when {
            uri.authority == EXTERNAL_STORAGE_AUTHORITY -> {
                val docId = treeDocId ?: try {
                    DocumentsContract.getDocumentId(uri)
                } catch (_: IllegalArgumentException) {
                    null
                }
                docId?.takeIf { it.isNotBlank() }?.let {
                    DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_AUTHORITY, it)
                }
            }
            // Non-external SAF providers expect a tree-scoped document URI for EXTRA_INITIAL_URI.
            !treeDocId.isNullOrBlank() -> DocumentsContract.buildDocumentUriUsingTree(uri, treeDocId)
            else -> uri
        }
    }

    private fun readRememberedInitialUri(context: Context): Uri? {
        val stored = StrictModeHelper.allowDiskReads {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LAST_INITIAL_URI, null)
        }
        return stored?.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
    }

    private fun normalizePath(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.length > 1) trimmed.trimEnd('/') else trimmed
    }
}
