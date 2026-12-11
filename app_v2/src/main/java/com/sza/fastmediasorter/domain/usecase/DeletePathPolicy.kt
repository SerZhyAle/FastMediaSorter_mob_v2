package com.sza.fastmediasorter.domain.usecase

object DeletePathPolicy {
    private const val CONTENT_SCHEME = "content://"
    private const val MEDIA_AUTHORITY = "media"

    fun canUseSoftDelete(path: String): Boolean {
        val normalizedPath = path.replace('\\', '/')
        val isContentUri = normalizedPath.startsWith("content:/", ignoreCase = true) ||
            normalizedPath.startsWith(CONTENT_SCHEME, ignoreCase = true)
        val isNetworkOrCloud = normalizedPath.startsWith("smb://", ignoreCase = true) ||
            normalizedPath.startsWith("sftp://", ignoreCase = true) ||
            normalizedPath.startsWith("ftp://", ignoreCase = true) ||
            normalizedPath.startsWith("cloud://", ignoreCase = true)
        val isProtectedAndroidMediaPath = normalizedPath.contains("/Android/media/", ignoreCase = true)
        // A folder added through the system picker is the user's own folder, trashed by its provider inside
        // the tree; MediaStore and other content URIs have no folder of their own to hold a trash.
        val isRefusedContentUri = isContentUri && !isDocumentTreeUri(normalizedPath)

        return !isRefusedContentUri && !isNetworkOrCloud && !isProtectedAndroidMediaPath
    }

    fun canUseSoftDelete(paths: List<String>): Boolean {
        return paths.all(::canUseSoftDelete)
    }

    /** True for a document inside a picker-granted tree: `content://<authority>/tree/<id>/document/<id>`. */
    fun isDocumentTreeUri(path: String): Boolean {
        if (!path.startsWith(CONTENT_SCHEME, ignoreCase = true)) return false
        val segments = path.substring(CONTENT_SCHEME.length).split('/')
        val authority = segments.first()
        return authority.isNotEmpty() &&
            !authority.equals(MEDIA_AUTHORITY, ignoreCase = true) &&
            segments.getOrNull(1) == "tree" &&
            "/document/" in path
    }
}
