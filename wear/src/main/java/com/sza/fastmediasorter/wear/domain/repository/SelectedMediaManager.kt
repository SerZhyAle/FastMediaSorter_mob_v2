package com.sza.fastmediasorter.wear.domain.repository

import com.sza.fastmediasorter.wear.domain.model.WearBroadcastRoute
import com.sza.fastmediasorter.wear.domain.model.WearMediaFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages the currently selected media file for playback.
 * 
 * This singleton provides a way to pass selected file information between 
 * the browse screen and player screens, especially for network sources 
 * where file data is not available through MediaStore.
 * 
 * For local files, the player can still query MediaStore by ID,
 * but for SMB files, this manager provides the necessary file information.
 */
@Singleton
class SelectedMediaManager @Inject constructor() {
    
    private val _selectedFile = MutableStateFlow<SelectedMedia?>(null)
    val selectedFile: StateFlow<SelectedMedia?> = _selectedFile.asStateFlow()
    
    /**
     * Set the selected file for playback.
     *
     * @param file The media file selected for playback
     * @param isNetworkSource True if the file is from a network source
     * @param streamUri The full URI for streaming (for network files)
     * @param sourceId Id of the network source the file was browsed from
     * @param phoneToken Browse token of the phone's original, for a copy fetched from the paired phone
     * @param broadcastRoute The broadcast and endpoint a direct stream was resolved from, or null
     */
    fun selectFile(
        file: WearMediaFile,
        isNetworkSource: Boolean,
        streamUri: String? = null,
        sourceId: String? = null,
        isDirectStream: Boolean = false,
        phoneToken: String? = null,
        broadcastRoute: WearBroadcastRoute? = null
    ) {
        select(
            SelectedMedia(
                file = file,
                isNetworkSource = isNetworkSource,
                streamUri = streamUri ?: file.uri.toString(),
                sourceId = sourceId,
                isDirectStream = isDirectStream,
                phoneToken = phoneToken,
                broadcastRoute = broadcastRoute
            )
        )
    }

    /** Selects a prebuilt [SelectedMedia] without expanding the parameter list of [selectFile]. */
    fun select(media: SelectedMedia) {
        // S3383: by id, never by name or uri. A file recovered from a FileDO container is published
        // here under the true name the format hides, and its uri ends in that name.
        Timber.d(
            "SelectedMediaManager: Selected file id=${media.file.id}, isNetwork=${media.isNetworkSource}, " +
                "sourceId=${media.sourceId}, isDirectStream=${media.isDirectStream}"
        )
        _selectedFile.value = media
    }
    
    /**
     * Get the selected file by ID.
     * Returns the file only if the ID matches the currently selected file.
     */
    fun getSelectedFileById(id: Long): SelectedMedia? {
        val current = _selectedFile.value
        return if (current?.file?.id == id) {
            Timber.d("SelectedMediaManager: Found file by id=$id")
            current
        } else {
            Timber.d("SelectedMediaManager: No file found for id=$id (current=${current?.file?.id})")
            null
        }
    }
    
    /**
     * Clear the selection.
     */
    fun clearSelection() {
        Timber.d("SelectedMediaManager: Selection cleared")
        _selectedFile.value = null
    }
}

/**
 * Represents a selected media file with streaming information.
 *
 * S1687: [sourceId] is what lets a player read the file over the protocol it actually came from.
 * Without it the handover carried only "is this network", every player assumed SMB, and nothing but
 * SMB ever played. The protocol enum is deliberately not duplicated here - the id resolves to the
 * whole [com.sza.fastmediasorter.wear.domain.model.NetworkSource], credentials included.
 *
 * S1708: [isDirectStream] indicates a live network stream (e.g. radio/video) played directly by URL
 * without downloading to a temporary file.
 *
 * S3359: [phoneToken] is the browse token of the phone's own original, carried for a copy fetched from
 * the paired phone. The cached copy is named after that token's hash, so nothing on this watch can
 * recover it from the file, and a move that asks the phone to delete the original has no other address.
 *
 * S4610: [broadcastRoute] is the broadcast a direct stream was resolved from, so a failure walks its endpoints.
 */
data class SelectedMedia(
    val file: WearMediaFile,
    val isNetworkSource: Boolean,
    val streamUri: String,
    val sourceId: String? = null,
    val isDirectStream: Boolean = false,
    val phoneToken: String? = null,
    val broadcastRoute: WearBroadcastRoute? = null,
    val streamChannelUrl: String? = null
)
