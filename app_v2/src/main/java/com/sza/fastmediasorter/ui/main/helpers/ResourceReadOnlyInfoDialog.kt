package com.sza.fastmediasorter.ui.main.helpers

import androidx.fragment.app.FragmentActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.StoragePermissionRule
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.isAllFilesPredefined
import com.sza.fastmediasorter.util.showBoundToHost

/** Explains why a non-writable resource shows the lock badge and offers the matching next step. */
enum class ReadOnlyReason {
    GRANT_ALL_FILES_ACCESS,
    ALL_FILES_SCOPED_ROOT,
    RECONNECT_FOLDER,
    GENERIC_READ_ONLY,
}

object ResourceReadOnlyInfoDialog {

    internal fun classifyReason(
        resource: MediaResource,
        requiresAllFilesAccess: Boolean,
        isAllFilesAccessHeld: Boolean,
        isDirectFileAccessUnobtainable: Boolean,
        isReconnectCandidate: Boolean,
    ): ReadOnlyReason = when {
        resource.type == ResourceType.LOCAL && requiresAllFilesAccess && !isAllFilesAccessHeld ->
            ReadOnlyReason.GRANT_ALL_FILES_ACCESS
        resource.isAllFilesPredefined && isDirectFileAccessUnobtainable ->
            ReadOnlyReason.ALL_FILES_SCOPED_ROOT
        isReconnectCandidate ->
            ReadOnlyReason.RECONNECT_FOLDER
        else ->
            ReadOnlyReason.GENERIC_READ_ONLY
    }

    fun show(
        activity: FragmentActivity,
        resource: MediaResource,
        isReconnectCandidate: Boolean,
        onRequestAllFilesAccess: () -> Unit,
        onAddFolder: () -> Unit,
        onReconnect: (MediaResource) -> Unit,
        onEdit: (MediaResource) -> Unit,
    ) {
        val reason = classifyReason(
            resource = resource,
            requiresAllFilesAccess = StoragePermissionRule.requiresAllFilesAccess(activity),
            isAllFilesAccessHeld = StoragePermissionRule.isAllFilesAccessHeld(activity),
            isDirectFileAccessUnobtainable = StoragePermissionRule.isDirectFileAccessUnobtainable(activity),
            isReconnectCandidate = isReconnectCandidate,
        )
        val messageRes = when (reason) {
            ReadOnlyReason.GRANT_ALL_FILES_ACCESS -> R.string.read_only_info_grant_all_files
            ReadOnlyReason.ALL_FILES_SCOPED_ROOT -> R.string.read_only_info_all_files_scoped
            ReadOnlyReason.RECONNECT_FOLDER -> R.string.read_only_info_reconnect
            ReadOnlyReason.GENERIC_READ_ONLY -> R.string.read_only_info_generic
        }
        val positiveRes = when (reason) {
            ReadOnlyReason.GRANT_ALL_FILES_ACCESS -> R.string.grant_permissions
            ReadOnlyReason.ALL_FILES_SCOPED_ROOT -> R.string.main_first_step_hint_action
            ReadOnlyReason.RECONNECT_FOLDER -> R.string.resource_menu_reconnect_resource
            ReadOnlyReason.GENERIC_READ_ONLY -> R.string.edit
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.read_only_info_title)
            .setMessage(messageRes)
            .setPositiveButton(positiveRes) { _, _ ->
                when (reason) {
                    ReadOnlyReason.GRANT_ALL_FILES_ACCESS -> onRequestAllFilesAccess()
                    ReadOnlyReason.ALL_FILES_SCOPED_ROOT -> onAddFolder()
                    ReadOnlyReason.RECONNECT_FOLDER -> onReconnect(resource)
                    ReadOnlyReason.GENERIC_READ_ONLY -> onEdit(resource)
                }
            }
            .setNegativeButton(R.string.close, null)
            .showBoundToHost(activity)
    }
}
