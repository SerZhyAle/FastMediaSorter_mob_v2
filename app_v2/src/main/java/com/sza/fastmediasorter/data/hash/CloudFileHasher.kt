package com.sza.fastmediasorter.data.hash

import com.sza.fastmediasorter.data.cloud.CloudAccountAuthRequiredException
import com.sza.fastmediasorter.data.cloud.CloudAccountClient
import com.sza.fastmediasorter.data.cloud.CloudAccountClients
import com.sza.fastmediasorter.data.cloud.CloudResult
import com.sza.fastmediasorter.data.cloud.CloudStorageClient
import com.sza.fastmediasorter.domain.hash.FileHasher
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

class CloudFileHasher @Inject constructor(
    private val accountClients: CloudAccountClients
) : FileHasher {

    override suspend fun computeHash(
        file: MediaFile,
        resource: MediaResource,
        maxBytes: Long
    ): String = withContext(Dispatchers.IO) {
        val fileId = file.cloudItemId
            ?: throw IllegalArgumentException("CloudFileHasher: cloudItemId is null for ${file.path}")

        val client = clientOf(resource)

        val length = if (maxBytes < 0) -1L else maxBytes
        val result = client.getFileInputStream(fileId = fileId, position = 0L, length = length)
        when (result) {
            is CloudResult.Success -> result.data.use { stream ->
                md5Hex(stream, maxBytes)
            }
            is CloudResult.Error -> {
                Timber.w("CloudFileHasher: getFileInputStream failed for ${file.path}: ${result.message}")
                throw Exception(result.message)
            }
        }
    }

    /** FMSAND-5674: the client of the resource's own account - hashing another account's file by id would be wrong. */
    private suspend fun clientOf(resource: MediaResource): CloudStorageClient {
        val provider = resource.cloudProvider
            ?: throw IllegalArgumentException("CloudFileHasher: unknown cloud provider ${resource.cloudProvider}")
        return when (val acquired = accountClients.acquire(provider, resource.credentialsId)) {
            is CloudAccountClient.Ready -> acquired.client
            is CloudAccountClient.AuthRequired ->
                throw CloudAccountAuthRequiredException(provider, resource.credentialsId)
        }
    }
}
