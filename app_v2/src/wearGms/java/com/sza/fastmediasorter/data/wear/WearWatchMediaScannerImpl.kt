package com.sza.fastmediasorter.data.wear

import android.content.Context
import com.google.android.gms.wearable.Wearable
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.WatchFilesException
import com.sza.fastmediasorter.domain.model.WearWatchFilesItem
import com.sza.fastmediasorter.domain.scanner.WearWatchMediaScanner
import com.sza.fastmediasorter.domain.usecase.MediaFilePage
import com.sza.fastmediasorter.domain.usecase.ScanProgressCallback
import com.sza.fastmediasorter.domain.usecase.SizeFilter
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * S1861: GMS-backed scanner for the paired-watch resource (`wearGms` source set).
 *
 * The watch answers with one flat list, newest first, page by page over [WatchFilesClient]. A watch
 * that does not answer is an error and never an empty list: an empty screen would tell the user that
 * the watch holds nothing.
 */
@Singleton
class WearWatchMediaScannerImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val watchFilesClient: WatchFilesClient
) : WearWatchMediaScanner {

    override val isCompanionAvailable: Boolean = true

    // GMS answers a reachability query with anything from ApiException to SecurityException, and the
    // reply is the same for all of them: no watch. Naming the subtypes would only invite the next one.
    @Suppress("TooGenericExceptionCaught")
    override suspend fun isWatchReachable(): Boolean = try {
        Wearable.getNodeClient(context).connectedNodes.await().isNotEmpty()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // Expected whenever Play Services Wearable is absent or the pairing was removed - a watch we
        // cannot ask about is a watch that is not there, which is a state the resource already draws.
        Timber.i(e, "Watch reachability probe failed, treating the watch as disconnected")
        false
    }

    override suspend fun scanFolder(
        path: String,
        supportedTypes: Set<MediaType>,
        sizeFilter: SizeFilter?,
        credentialsId: String?,
        scanSubdirectories: Boolean,
        showHiddenFiles: Boolean,
        onProgress: ScanProgressCallback?
    ): List<MediaFile> = listWatchFiles(onProgress)
        .mapNotNull { it.toMediaFile(supportedTypes, sizeFilter, showHiddenFiles) }

    private suspend fun listWatchFiles(onProgress: ScanProgressCallback?): Collection<WearWatchFilesItem> {
        // Keyed by token: a file added on the watch between two pages shifts the rest by one row, and the
        // row that moved across the page border arrives twice.
        val items = LinkedHashMap<String, WearWatchFilesItem>()
        var offset: Int? = 0
        while (offset != null) {
            val asked: Int = offset
            val page = watchFilesClient.page(asked)
            page.items.orEmpty().forEach { items[it.token] = it }
            onProgress?.onProgress(items.size)
            // An answer that does not advance would otherwise be asked for again without end.
            offset = page.nextOffset?.takeIf { it > asked }
        }
        return items.values
    }

    override suspend fun scanFolderPaged(
        path: String,
        supportedTypes: Set<MediaType>,
        sizeFilter: SizeFilter?,
        offset: Int,
        limit: Int,
        credentialsId: String?,
        scanSubdirectories: Boolean,
        showHiddenFiles: Boolean
    ): MediaFilePage {
        val files = scanFolder(
            path = path,
            supportedTypes = supportedTypes,
            sizeFilter = sizeFilter,
            credentialsId = credentialsId,
            scanSubdirectories = scanSubdirectories,
            showHiddenFiles = showHiddenFiles,
            onProgress = null
        )
        return MediaFilePage(files = files.drop(offset).take(limit), hasMore = files.size > offset + limit)
    }

    override suspend fun getFileCount(
        path: String,
        supportedTypes: Set<MediaType>,
        sizeFilter: SizeFilter?,
        credentialsId: String?,
        scanSubdirectories: Boolean,
        showHiddenFiles: Boolean
    ): Int = try {
        listWatchFiles(onProgress = null).count { it.toMediaFile(supportedTypes, sizeFilter, showHiddenFiles) != null }
    } catch (e: WatchFilesException) {
        // The counter is refreshed in the background, where an absent watch is an ordinary state.
        Timber.i(e, "The watch files could not be counted")
        0
    }

    /**
     * Writability is reachability: the watch's own storage imposes no per-folder permission the phone
     * could probe, so what decides whether a send can be attempted is whether the bridge is up.
     */
    override suspend fun isWritable(path: String, credentialsId: String?): Boolean = isWatchReachable()
}
