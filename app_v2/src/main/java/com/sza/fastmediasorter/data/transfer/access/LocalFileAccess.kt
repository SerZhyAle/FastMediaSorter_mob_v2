package com.sza.fastmediasorter.data.transfer.access

import android.content.Context
import android.net.Uri
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject

class LocalFileAccess @Inject constructor(
    @param:ApplicationContext private val context: Context
) {

    suspend fun exists(uri: Uri): Boolean {
        if (uri.scheme == "content") {
            // For content URIs, existence is tricky. We assume it exists if we can query it.
            return try {
                context.contentResolver.query(uri, null, null, null, null)?.use {
                    it.moveToFirst()
                } ?: false
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                false
            }
        }
        return uri.path?.let { File(it).exists() } == true
    }
}
