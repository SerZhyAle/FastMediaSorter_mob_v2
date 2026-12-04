package com.sza.fastmediasorter.data.transfer

import android.net.Uri
import com.sza.fastmediasorter.domain.usecase.ByteProgressCallback

/**
 * Shared copy signature of the protocol-pair strategies under `strategies/`.
 * Each caller injects the concrete strategy it needs.
 */
interface TransferStrategy {

    /**
     * Executes the copy operation.
     *
     * @param source The source file/resource URI.
     * @param destination The destination directory/resource URI.
     * @param overwrite Whether to overwrite existing files.
     * @param sourceCredentialsId Optional credentials ID for source authentication.
     * @param progressCallback Callback for transfer progress.
     * @return true if successful, false otherwise.
     */
    suspend fun copy(
        source: Uri,
        destination: Uri,
        overwrite: Boolean,
        sourceCredentialsId: String?,
        progressCallback: ByteProgressCallback?
    ): Boolean
}
