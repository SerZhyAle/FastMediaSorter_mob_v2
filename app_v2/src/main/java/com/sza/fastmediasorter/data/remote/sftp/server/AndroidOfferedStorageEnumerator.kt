package com.sza.fastmediasorter.data.remote.sftp.server

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import com.sza.core.exchange.e2e.E2eBytes
import com.sza.core.exchange.offered.DeviceStorage
import com.sza.fastmediasorter.core.util.StoragePermissionRule
import com.sza.fastmediasorter.data.repository.StorageVolumeSource
import com.sza.fastmediasorter.domain.model.StorageVolumeInfo
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** Storage permission posture for on-demand P10a storage enumeration (`minSdk` 23..29, `targetSdk` 37). */
enum class StoragePermissionRequirement {
    /** Direct volume enumeration is currently granted. */
    GRANTED,

    /** API 30+ build declaring `MANAGE_EXTERNAL_STORAGE` that does not hold it yet; ask strictly on demand. */
    NEEDS_ALL_FILES_ACCESS,

    /** API 23..29 build without `READ_EXTERNAL_STORAGE`; ask strictly on demand. */
    NEEDS_RUNTIME_STORAGE,

    /** API 30+ store build that does not declare `MANAGE_EXTERNAL_STORAGE`; uses granted SAF roots. */
    SAF_ONLY,
}

/** Enumerates granted Android storages (internal storage, removable SD cards, and persisted SAF roots). */
interface OfferedStorageEnumerator {
    fun enumerateGrantedStorages(): List<DeviceStorage>
    fun hasDirectVolumeAccess(): Boolean
    fun storagePermissionRequirement(): StoragePermissionRequirement
}

/**
 * Platform [OfferedStorageEnumerator] combining [StorageVolumeSource] (internal + removable SD volumes when
 * direct storage permission is held) with persisted SAF tree roots (`contentResolver.persistedUriPermissions`).
 *
 * Strictly passive: checks permissions without prompting or launching system settings; permission requests are
 * triggered only on demand by the UI. Uses [AllFilesAccessDeclaration] rather than `BuildConfig.IS_*` (Rule 14).
 */
@Singleton
class PlatformOfferedStorageEnumerator @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val volumeSource: StorageVolumeSource,
) : OfferedStorageEnumerator {

    private val confinement: SftpPathConfinement by lazy { SftpPathConfinement.forContext(context) }

    override fun hasDirectVolumeAccess(): Boolean = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> StoragePermissionRule.isAllFilesAccessHeld(context)
        else -> ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_EXTERNAL_STORAGE,
        ) == PackageManager.PERMISSION_GRANTED
    }

    override fun storagePermissionRequirement(): StoragePermissionRequirement = when {
        hasDirectVolumeAccess() -> StoragePermissionRequirement.GRANTED
        StoragePermissionRule.requiresAllFilesAccess(context) -> StoragePermissionRequirement.NEEDS_ALL_FILES_ACCESS
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> StoragePermissionRequirement.SAF_ONLY
        else -> StoragePermissionRequirement.NEEDS_RUNTIME_STORAGE
    }

    override fun enumerateGrantedStorages(): List<DeviceStorage> {
        val result = mutableListOf<DeviceStorage>()
        val seenPaths = mutableSetOf<String>()

        if (hasDirectVolumeAccess()) {
            enumerateMountedVolumes().forEach { storage ->
                if (seenPaths.add(storage.path)) {
                    result += storage
                }
            }
        }

        enumeratePersistedSafRoots().forEach { storage ->
            if (seenPaths.add(storage.path)) {
                result += storage
            }
        }
        return result
    }

    private fun enumerateMountedVolumes(): List<DeviceStorage> {
        val mounted = volumeSource.listVolumes().filter { it.isMounted && !it.mountPath.isNullOrBlank() }
        return if (mounted.isNotEmpty()) {
            mounted.mapNotNull(::volumeToStorage)
        } else {
            api23PrimaryStorageFallback()
        }
    }

    private fun api23PrimaryStorageFallback(): List<DeviceStorage> {
        // API 23 fallback: StorageManager.storageVolumes requires API 24.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N ||
            Environment.getExternalStorageState() != Environment.MEDIA_MOUNTED
        ) {
            return emptyList()
        }
        @Suppress("DEPRECATION")
        val primary = Environment.getExternalStorageDirectory()
        val canonical = confinement.canonicalOrNull(primary)
        val usable = canonical != null &&
            canonical.isDirectory &&
            canonical.canRead() &&
            !confinement.isExcluded(canonical)
        return if (usable) {
            listOf(
                DeviceStorage(
                    id = StorageVolumeInfo.PRIMARY_VOLUME_ID,
                    path = requireNotNull(canonical).path,
                    name = DEFAULT_PRIMARY_NAME,
                ),
            )
        } else {
            emptyList()
        }
    }

    private fun volumeToStorage(volume: StorageVolumeInfo): DeviceStorage? {
        val file = volume.mountPath?.takeIf(String::isNotBlank)?.let(::File)
        val canonical = file?.let(confinement::canonicalOrNull)
        val usable = file != null &&
            canonical != null &&
            canonical.isDirectory &&
            canonical.canRead() &&
            !confinement.isExcluded(file) &&
            !confinement.isExcluded(canonical)
        return if (usable) {
            val resolved = requireNotNull(canonical)
            val id = volume.id.ifBlank { hashId(resolved.path) }
            val label = volume.displayName.trim().ifBlank {
                if (volume.isPrimary) DEFAULT_PRIMARY_NAME else resolved.name.ifBlank { DEFAULT_VOLUME_NAME }
            }
            DeviceStorage(id = id, path = resolved.path, name = label)
        } else {
            null
        }
    }

    private fun enumeratePersistedSafRoots(): List<DeviceStorage> {
        val permissions = try {
            context.contentResolver.persistedUriPermissions
        } catch (e: SecurityException) {
            Timber.w(e, "OfferedStorageEnumerator: unable to inspect persisted SAF permissions")
            return emptyList()
        }
        return permissions
            .asSequence()
            .filter { it.isReadPermission }
            .mapNotNull { permission -> safUriToStorage(permission.uri) }
            .toList()
    }

    private fun safUriToStorage(uri: Uri): DeviceStorage? {
        val tree = if (DocumentsContract.isTreeUri(uri)) {
            resolveTreeDocument(uri)
        } else {
            null
        }
        return if (tree != null && tree.isDirectory) {
            val uriText = uri.toString()
            val label = tree.name?.trim()?.takeIf(String::isNotBlank)
                ?: SftpServedRoots.fallbackFolderName(uriText)
                ?: DEFAULT_SAF_NAME
            DeviceStorage(
                id = SAF_ID_PREFIX + hashId(uriText),
                path = uriText,
                name = label,
            )
        } else {
            null
        }
    }

    private fun resolveTreeDocument(uri: Uri): DocumentFile? = try {
        DocumentFile.fromTreeUri(context, uri)
    } catch (e: IllegalArgumentException) {
        Timber.d(e, "OfferedStorageEnumerator: skipping non-tree SAF URI")
        null
    } catch (e: SecurityException) {
        Timber.d(e, "OfferedStorageEnumerator: skipping revoked SAF URI")
        null
    }

    private fun hashId(value: String): String =
        E2eBytes.hex(E2eBytes.sha256(E2eBytes.utf8(value)).copyOf(ID_HASH_BYTES))

    private companion object {
        const val DEFAULT_PRIMARY_NAME = "Internal storage"
        const val DEFAULT_VOLUME_NAME = "Storage"
        const val DEFAULT_SAF_NAME = "Folder"
        const val SAF_ID_PREFIX = "saf-"
        const val ID_HASH_BYTES = 6
    }
}

/**
 * Watches Android removable-media mount/unmount broadcasts while the SFTP server is running so P10a
 * Untouched roots follow newly attached/detached SD cards and USB storage automatically.
 */
internal class StorageVolumeChangeWatcher(
    private val context: Context,
    private val onVolumeChanged: () -> Unit,
) {
    private var receiver: BroadcastReceiver? = null

    fun start() {
        if (receiver != null) return
        val listener = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                Timber.i("StorageVolumeChangeWatcher: volume event %s", intent?.action)
                onVolumeChanged()
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addDataScheme(SCHEME_FILE)
        }
        ContextCompat.registerReceiver(context, listener, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiver = listener
    }

    fun stop() {
        val listener = receiver ?: return
        receiver = null
        try {
            context.unregisterReceiver(listener)
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "StorageVolumeChangeWatcher: receiver was already unregistered")
        }
    }

    private companion object {
        const val SCHEME_FILE = "file"
    }
}
