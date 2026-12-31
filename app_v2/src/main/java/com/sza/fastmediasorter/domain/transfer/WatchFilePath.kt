package com.sza.fastmediasorter.domain.transfer

import kotlin.io.encoding.Base64

/**
 * The address of a file that is still on the watch, shaped like every other path the phone carries:
 * `wear://watch/<token>/<file name>`.
 *
 * The name closes the path so that `File(path).name` is the name the user knows. The token is encoded
 * because the watch may put any character into it, a slash included.
 */
object WatchFilePath {

    private const val ROOT = "wear://watch/"

    // java.io.File collapses the double slash and may prepend one of its own, so both forms must be read.
    private val fileForm = Regex("^/?wear:/+watch/([A-Za-z0-9_-]+)/[^/]+$")

    private val codec = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

    fun build(token: String, name: String): String =
        ROOT + codec.encode(token.encodeToByteArray()) + "/" + name

    fun isWatchFile(path: String): Boolean = fileForm.matches(path)

    /** The token the watch listed the file under, or null when [path] names no watch file. */
    fun tokenOf(path: String): String? = fileForm.find(path)?.let { match ->
        runCatching { codec.decode(match.groupValues[1]).decodeToString() }.getOrNull()
    }
}
