package com.sza.fastmediasorter.data.remote.sftp.server

import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.documentfile.provider.DocumentFile
import com.sza.core.exchange.offered.OfferedEntry
import com.sza.fastmediasorter.utils.queryTreeDisplayName
import java.io.File
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * The SAF trees and local P10a offered storages the embedded server serves, as nodes. Shared by the
 * live server and the Drive channel responder (S4231) so both paths resolve exactly the same roots.
 */
internal object SftpServedRoots {

    private const val DISPLAY_NAME_SEPARATOR = ", "

    /** One resolved root: its stable identifier (SAF tree URI or canonical path) and its server node. */
    data class ResolvedRoot(val key: String, val node: SftpServerNode, val readOnly: Boolean = false)

    /** A picked folder whose access grant is gone no longer resolves to a directory and is skipped. */
    @RequiresApi(Build.VERSION_CODES.O)
    fun resolve(context: Context, uris: List<String>): List<Pair<String, SftpServerNode>> = uris
        .mapNotNull { uri -> DocumentFile.fromTreeUri(context, Uri.parse(uri))?.let { uri to it.uri } }
        .map { (uri, rootUri) -> uri to SafTreeServerNode(SafDocumentTree(context, rootUri)) }
        .filter { (_, node) -> node.isDirectory }

    /**
     * Resolves P10a [entries] (both local filesystem volumes/folders and granted SAF roots) into confined
     * [SftpServerNode] instances with narrowest-rule `readOnly` applied.
     */
    @RequiresApi(Build.VERSION_CODES.O)
    fun resolveOffered(
        context: Context,
        entries: List<OfferedEntry>,
        confinement: SftpPathConfinement,
    ): List<ResolvedRoot> {
        val readOnlyRules = entries
            .filterNot { OfferedStorageManager.isSafUri(it.path) }
            .mapNotNull { entry ->
                val canonical = confinement.canonicalOrNull(File(entry.path)) ?: return@mapNotNull null
                if (confinement.isExcluded(canonical)) return@mapNotNull null
                SftpPathConfinement.ReadOnlyRule(canonicalRoot = canonical, readOnly = entry.readOnly)
            }
        return entries.mapNotNull { entry ->
            if (OfferedStorageManager.isSafUri(entry.path)) {
                val treeUri = runCatching { Uri.parse(entry.path) }.getOrNull() ?: return@mapNotNull null
                val doc = DocumentFile.fromTreeUri(context, treeUri) ?: return@mapNotNull null
                val rawNode = SafTreeServerNode(SafDocumentTree(context, doc.uri))
                if (!rawNode.isDirectory) return@mapNotNull null
                val wrapped = if (entry.readOnly || entry.name != rawNode.name) {
                    ReadOnlySftpServerNode(
                        delegate = rawNode,
                        forceReadOnly = entry.readOnly,
                        displayNameOverride = entry.name.takeIf(String::isNotBlank),
                    )
                } else {
                    rawNode
                }
                ResolvedRoot(key = entry.path, node = wrapped, readOnly = entry.readOnly)
            } else {
                val node = LocalFileServerNode.createRoot(
                    rootDir = File(entry.path),
                    confinement = confinement,
                    readOnly = entry.readOnly,
                    displayName = entry.name,
                    readOnlyRules = readOnlyRules,
                ) ?: return@mapNotNull null
                val key = node.canonicalPath ?: entry.path
                ResolvedRoot(key = key, node = node, readOnly = node.readOnly)
            }
        }
    }

    /** Human-readable label for P10a offered entries, or null when empty. */
    fun displayNameForOffered(entries: List<OfferedEntry>): String? =
        entries.mapNotNull { it.name.trim().takeIf(String::isNotEmpty) }
            .distinct()
            .takeIf { it.isNotEmpty() }
            ?.joinToString(DISPLAY_NAME_SEPARATOR)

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
