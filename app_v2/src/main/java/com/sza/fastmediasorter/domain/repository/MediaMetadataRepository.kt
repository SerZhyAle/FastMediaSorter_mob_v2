package com.sza.fastmediasorter.domain.repository

import com.sza.fastmediasorter.core.share.ShareableContent
import com.sza.fastmediasorter.domain.model.AudioTagEditSpec
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MetadataBatchInspection
import com.sza.fastmediasorter.domain.model.MetadataEditBatchOutcome
import com.sza.fastmediasorter.domain.model.MetadataSaveOptions
import com.sza.fastmediasorter.domain.model.PhotoMetadataEditSpec
import com.sza.fastmediasorter.domain.model.WritableMetadataDestination

interface MediaMetadataRepository {

    suspend fun inspectBatch(
        files: List<MediaFile>,
        isResourceReadOnly: Boolean,
    ): MetadataBatchInspection

    suspend fun applyPhotoEdit(
        files: List<MediaFile>,
        spec: PhotoMetadataEditSpec,
        options: MetadataSaveOptions,
    ): MetadataEditBatchOutcome

    suspend fun applyAudioTags(
        files: List<MediaFile>,
        spec: AudioTagEditSpec,
        options: MetadataSaveOptions,
    ): MetadataEditBatchOutcome

    suspend fun prepareCleanShareCopy(content: ShareableContent): Result<ShareableContent>

    suspend fun listWritableDestinationFolders(): List<WritableMetadataDestination>
}
