package com.sza.fastmediasorter.data.repository

import android.content.Context
import com.sza.fastmediasorter.core.util.StoragePermissionRule
import com.sza.fastmediasorter.data.metadata.RemoteMetadataTransport
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MetadataReadOnlyReason
import java.io.File

internal object MediaMetadataReadOnlyClassifier {

    fun classifyItem(
        context: Context,
        remoteTransport: RemoteMetadataTransport,
        file: MediaFile,
        isResourceReadOnly: Boolean,
    ): MetadataReadOnlyReason {
        val path = file.path
        return when {
            isResourceReadOnly || file.attributes?.readOnly == true -> MetadataReadOnlyReason.READ_ONLY_SOURCE
            remoteTransport.isCloudPath(path) -> MetadataReadOnlyReason.READ_ONLY_SOURCE
            remoteTransport.isNetworkPath(path) || remoteTransport.isContentUri(path) -> MetadataReadOnlyReason.NONE
            else -> {
                val local = File(path)
                classifyLocal(
                    exists = local.exists(),
                    canWrite = local.canWrite(),
                    requiresAllFilesAccess = StoragePermissionRule.requiresAllFilesAccess(context),
                    isAllFilesAccessHeld = StoragePermissionRule.isAllFilesAccessHeld(context),
                    isDirectFileAccessUnobtainable = StoragePermissionRule.isDirectFileAccessUnobtainable(context),
                    isStoragePermissionGranted = StoragePermissionRule.isGranted(context),
                )
            }
        }
    }

    fun classifyLocal(
        exists: Boolean,
        canWrite: Boolean,
        requiresAllFilesAccess: Boolean,
        isAllFilesAccessHeld: Boolean,
        isDirectFileAccessUnobtainable: Boolean,
        isStoragePermissionGranted: Boolean,
    ): MetadataReadOnlyReason = when {
        exists && canWrite -> MetadataReadOnlyReason.NONE
        !exists -> MetadataReadOnlyReason.READ_ONLY_SOURCE
        requiresAllFilesAccess && !isAllFilesAccessHeld -> MetadataReadOnlyReason.PERMISSION_MISSING
        isDirectFileAccessUnobtainable -> MetadataReadOnlyReason.SCOPED_STORAGE_RESTRICTED
        !isStoragePermissionGranted -> MetadataReadOnlyReason.PERMISSION_MISSING
        else -> MetadataReadOnlyReason.READ_ONLY_SOURCE
    }

    fun summarizeBatch(
        isResourceReadOnly: Boolean,
        eligibleCount: Int,
        itemReasons: List<MetadataReadOnlyReason>,
    ): MetadataReadOnlyReason = when {
        isResourceReadOnly -> MetadataReadOnlyReason.READ_ONLY_SOURCE
        eligibleCount == 0 || itemReasons.size < eligibleCount -> MetadataReadOnlyReason.NONE
        itemReasons.any { it == MetadataReadOnlyReason.NONE } -> MetadataReadOnlyReason.NONE
        itemReasons.all { it == MetadataReadOnlyReason.PERMISSION_MISSING } ->
            MetadataReadOnlyReason.PERMISSION_MISSING
        itemReasons.all { it == MetadataReadOnlyReason.SCOPED_STORAGE_RESTRICTED } ->
            MetadataReadOnlyReason.SCOPED_STORAGE_RESTRICTED
        else -> MetadataReadOnlyReason.READ_ONLY_SOURCE
    }
}
