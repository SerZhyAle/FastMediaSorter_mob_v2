package com.sza.fastmediasorter.data.remote.sftp.server

import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.documentfile.provider.DocumentFile
import com.sza.fastmediasorter.utils.queryTreeDisplayName
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * The SAF trees the embedded server serves, as nodes. Shared by the live server and the Drive channel
 * responder (S4231) so both paths resolve exactly the same roots.
 */
internal object SftpServedRoots {

    private const val DISPLAY_NAME_SEPARATOR = ", "

    /** A picked folder whose access grant is gone no longer resolves to a directory and is skipped. */
    @RequiresApi(Build.VERSION_CODES.O)
    fun resolve(context: Context, uris: List<String>): List<Pair<String, SftpServerNode>> = uris
        .mapNotNull { uri -> DocumentFile.fromTreeUri(context, Uri.parse(uri))?.let { uri to it.uri } }
        .map { (uri, rootUri) -> uri to SafTreeServerNode(SafDocumentTree(context, rootUri)) }
        .filter { (_, node) -> node.isDirectory }

    /** Human-readable label for the shared folders, or null when no folder name can be resolved. */
    suspend fun displayName(context: Context, rootUris: List<String>): String? {
        val names = rootUris.mapNotNull { uri ->
            val parsed = runCatching { Uri.parse(uri) }.getOrNull()
            val queried = parsed?.let { context.queryTreeDisplayName(it) }?.trim()?.takeIf(String::isNotEmpty)
            queried ?: fallbackFolderName(uri)
        }.distinct()
        return names.takeIf { it.isNotEmpty() }?.joinToString(DISPLAY_NAME_SEPARATOR)
    }

    /** Pure URI fallback when SAF display-name lookup returns null or no ContentProvider is present. */
    internal fun fallbackFolderName(uri: String): String? {
        val raw = uri.trim().trimEnd('/')
        if (raw.isEmpty()) return null
        val tail = raw.substringAfterLast('/')
        val decoded = runCatching { URLDecoder.decode(tail, StandardCharsets.UTF_8.name()) }.getOrDefault(tail)
        val afterPath = decoded.trimEnd('/').substringAfterLast('/')
        val afterColon = afterPath.substringAfterLast(':')
        return afterColon.ifBlank { afterPath.trimEnd(':') }.ifBlank { null }
    }
}
