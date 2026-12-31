package com.sza.fastmediasorter.domain.usecase

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import com.sza.fastmediasorter.utils.queryDisplayName
import timber.log.Timber

/**
 * The name the file behind a content URI goes by. A media URI ends in a row id, so only its provider knows
 * it; the tail of the URI is the answer for a provider that declares none.
 */
internal suspend fun Context.contentSourceName(sourcePath: String): String {
    val address = if (sourcePath.startsWith("content://")) {
        sourcePath
    } else {
        sourcePath.replaceFirst("content:/", "content://")
    }
    val uri = Uri.parse(address)
    // The name is another app's text and becomes a file name here, so no path may come with it.
    val declared = contentResolver.queryDisplayName(uri)
        ?.substringAfterLast('/')
        ?.takeIf { it.isNotBlank() && it != "." && it != ".." }
    val name = declared ?: Uri.decode(sourcePath).substringAfterLast('/').substringAfterLast("%2F")
    val extension = if ('.' in name) null else extensionByType(uri)
    return if (extension == null) name else "$name.$extension"
}

private fun Context.extensionByType(uri: Uri): String? = runCatching {
    contentResolver.getType(uri)?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
}.onFailure { Timber.w(it, "contentSourceName: the provider declares no type") }.getOrNull()
