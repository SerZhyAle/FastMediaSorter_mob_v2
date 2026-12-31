package com.sza.fastmediasorter.domain.usecase.autosort

import java.net.URLDecoder

private const val TREE_MARKER = "/tree/"
private const val DOCUMENT_MARKER = "/document/"

/**
 * The folder an auto-sorted file came from. A document URI carries its whole location percent-encoded
 * in one segment, so cutting the string at the last `/` does not yield a folder. The folder is
 * rebuilt as the tree URI plus display names, the appended form the SAF route resolves.
 *
 * A provider whose document ids are not paths under the tree id (Downloads, cloud providers) cannot
 * be decomposed; such a file returns to [sourceRootPath].
 */
internal fun restoreDirectoryOf(sourcePath: String, sourceRootPath: String?): String {
    val isDocumentUri = sourcePath.startsWith("content:") && sourcePath.contains(DOCUMENT_MARKER)
    if (!isDocumentUri) return sourcePath.substringBeforeLast('/')

    val beforeDocument = sourcePath.substringBefore(DOCUMENT_MARKER)
    val documentId = decodeSegment(sourcePath.substringAfter(DOCUMENT_MARKER).substringBefore('/'))
    val treeId = decodeSegment(beforeDocument.substringAfter(TREE_MARKER, ""))
    val isUnderTree = treeId.isNotEmpty() &&
        documentId.startsWith(treeId) &&
        (treeId.endsWith(':') || documentId.getOrNull(treeId.length) == '/')

    return if (isUnderTree) {
        val folders = documentId.substring(treeId.length).trim('/').substringBeforeLast('/', "")
        if (folders.isEmpty()) beforeDocument else "$beforeDocument/$folders"
    } else {
        requireNotNull(sourceRootPath) { "Original folder is unknown" }
    }
}

// URLDecoder reads '+' as a space; in a URI path segment it is a literal plus.
private fun decodeSegment(segment: String): String =
    URLDecoder.decode(segment.replace("+", "%2B"), "UTF-8")
