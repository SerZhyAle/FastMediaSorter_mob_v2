package com.sza.fastmediasorter.wear.data.wear

import android.content.Context
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import com.sza.fastmediasorter.wear.util.rethrowIfCancellation
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.tasks.await
import timber.log.Timber
import javax.inject.Inject

/**
 * Tells the phone whether this watch syncs its marks itself (STREAM-MARKS-SYNC rule 28). A data item, not a
 * message: it reaches a phone that was out of reach at the moment of the switch. An older phone ignores it.
 */
class WearMarksWayPublisher @Inject constructor(@ApplicationContext private val context: Context) {

    suspend fun publish(isOwnEntryOn: Boolean) {
        runCatching {
            val request = PutDataMapRequest.create(WearDataLayerPaths.STREAM_MARKS_WAY).apply {
                dataMap.putByteArray("payload", byteArrayOf(if (isOwnEntryOn) 1 else 0))
                setUrgent()
            }.asPutDataRequest()
            Wearable.getDataClient(context).putDataItem(request).await()
        }.onFailure { error ->
            error.rethrowIfCancellation()
            Timber.i("Watch marks: the way was not told to the phone (%s)", error.javaClass.simpleName)
        }
    }
}
