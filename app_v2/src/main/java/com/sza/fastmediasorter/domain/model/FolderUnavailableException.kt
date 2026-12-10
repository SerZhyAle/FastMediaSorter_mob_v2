package com.sza.fastmediasorter.domain.model

import java.io.IOException

/**
 * The folder a local source points at does not answer: it was renamed or removed, access to it was
 * withdrawn, or its card is not mounted. Distinct from a folder that answers and holds nothing.
 */
class FolderUnavailableException(val path: String) : IOException("Folder is unavailable: $path")
