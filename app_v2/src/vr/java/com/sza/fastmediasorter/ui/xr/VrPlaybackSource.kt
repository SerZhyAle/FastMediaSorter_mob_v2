package com.sza.fastmediasorter.ui.xr

import android.net.Uri
import java.io.File

/**
 * S1218 (ADR-1): what the immersive session is playing, as a type rather than as a path the callers
 * agree to interpret the same way.
 *
 * The playlist model around the host was file-typed end to end, so a live channel could not be
 * expressed in it at all. Making the distinction a sealed type is the mitigation strategic §7 names
 * against file assumptions surviving in paths a quick read does not reach - the compiler lists every
 * place that has to decide.
 */
sealed class VrPlaybackSource {

    /** What the HUD's title shows: a file has a name, a channel has a title. */
    abstract val displayName: String

    /** True when the source has no duration, no position and no neighbour - see strategic §6 Q2. */
    abstract val isLive: Boolean

    /** The address as stored settings of this one file name it. */
    abstract val storedKey: String

    /** The address a player opens. */
    abstract val openUri: Uri

    /** Reads the disk for a file; the other kinds are known only once they are opened. */
    open val isPresent: Boolean get() = true

    data class LocalFile(val file: File, val title: String? = null) : VrPlaybackSource() {
        override val displayName: String get() = title?.takeIf { it.isNotBlank() } ?: file.name
        override val isLive: Boolean get() = false
        override val storedKey: String get() = file.absolutePath
        override val openUri: Uri get() = Uri.fromFile(file)
        override val isPresent: Boolean get() = file.isFile
    }

    data class ContentUri(val uri: String, val title: String) : VrPlaybackSource() {
        override val displayName: String get() = title.ifBlank { uri }
        override val isLive: Boolean get() = false
        override val storedKey: String get() = uri
        override val openUri: Uri get() = Uri.parse(uri)
    }

    data class NetworkStream(val uri: String, val title: String) : VrPlaybackSource() {
        // A channel with no title falls back to its address rather than to an empty banner, which
        // would read as a decode failure rather than as a missing name.
        override val displayName: String get() = title.ifBlank { uri }
        override val isLive: Boolean get() = true
        override val storedKey: String get() = uri
        override val openUri: Uri get() = Uri.parse(uri)
    }

    companion object {
        private const val SCHEME_FILE = "file"
        private const val SCHEME_CONTENT = "content"
        private const val SCHEME_HTTP = "http"
        private const val SCHEME_HTTPS = "https"

        /** Null for an address no immersive session can open. Never touches the disk - see [isPresent]. */
        fun fromAddress(address: String, title: String?): VrPlaybackSource? =
            // A plain path is taken as it is: read as a URI, a name with ':', '#' or '?' would break it.
            if (address.startsWith("/")) LocalFile(File(address), title) else fromUri(Uri.parse(address), title)

        private fun fromUri(uri: Uri, title: String?): VrPlaybackSource? = when (uri.scheme?.lowercase()) {
            null -> LocalFile(File(uri.toString()), title)
            SCHEME_FILE -> uri.path?.let { LocalFile(File(it), title) }
            SCHEME_CONTENT -> {
                val name = title?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment.orEmpty()
                ContentUri(uri.toString(), name)
            }
            SCHEME_HTTP, SCHEME_HTTPS -> NetworkStream(uri.toString(), title.orEmpty())
            else -> null
        }
    }
}
