package com.sza.fastmediasorter.ui.browse.managers

import android.Manifest
import android.app.Activity
import androidx.annotation.StringRes
import androidx.core.app.ActivityCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.PermissionHelper
import com.sza.fastmediasorter.core.util.StoragePermissionRule
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.ui.common.permissions.canRequestPermission
import com.sza.fastmediasorter.ui.common.permissions.markPermissionRequested
import timber.log.Timber

/**
 * Answers "is this Browse list empty because the app may not read the media", asks for the access,
 * and reloads once it is back. The reload hangs on resume because both ways of granting - the system
 * dialog and the app settings page - leave the activity and return to it.
 */
class BrowseMediaAccessManager(
    private val activity: Activity,
    private val onAccessRestored: () -> Unit,
) : DefaultLifecycleObserver {

    private var blockedPath: String? = null

    fun isAccessMissing(resource: MediaResource?): Boolean {
        val path = resource?.takeIf { it.type == ResourceType.LOCAL }?.path ?: return false
        val missing = StoragePermissionRule.isMediaReadMissing(activity, path)
        blockedPath = path.takeIf { missing }
        return missing
    }

    /** Title of the empty state for the resource [isAccessMissing] last refused. */
    @StringRes
    fun noAccessTitleRes(): Int =
        noAccessTitleFor(blockedPath?.let { StoragePermissionRule.mediaReadPermissions(it) } ?: emptyArray())

    fun requestAccess() {
        val path = blockedPath ?: return
        val permissions = StoragePermissionRule.mediaReadPermissions(path)
        if (permissions.any { activity.canRequestPermission(it) }) {
            permissions.forEach { activity.markPermissionRequested(it) }
            ActivityCompat.requestPermissions(activity, permissions, REQUEST_CODE_MEDIA_READ)
        } else {
            // The system would return from a request without showing anything.
            Timber.i("Media read permission cannot be asked again, opening settings")
            PermissionHelper.routeToStorageSettings(activity)
        }
    }

    override fun onResume(owner: LifecycleOwner) {
        val path = blockedPath ?: return
        if (!StoragePermissionRule.isMediaReadMissing(activity, path)) {
            blockedPath = null
            onAccessRestored()
        }
    }

    private companion object {
        const val REQUEST_CODE_MEDIA_READ = 106
    }
}

/** Names music when the audio permission alone decides what the resource shows. */
@StringRes
internal fun noAccessTitleFor(permissions: Array<String>): Int =
    if (permissions.singleOrNull() == Manifest.permission.READ_MEDIA_AUDIO) {
        R.string.browse_empty_no_access_audio_title
    } else {
        R.string.browse_empty_no_access_title
    }
