package com.sza.fastmediasorter.domain.lyrics

/**
 * Maps a track address to the address of its sidecar `.lrc` - same folder, same base name - or null
 * when the storage kind gives no addressable, readable sibling (opaque content ids, id-based clouds,
 * streams). Pure Kotlin so it unit-tests without Robolectric.
 */
object SidecarLyricsPath {

    private const val EXTENSION = "lrc"
    private const val EXTERNAL_STORAGE_DOCUMENTS = "content://com.android.externalstorage.documents/"
    private const val DOCUMENT_MARKER = "/document/"
    private const val HEX_RADIX = 16
    private const val BYTE_MASK = 0xFF
    private const val ASCII_LIMIT = 0x80
    private const val ESCAPE_LENGTH = 3
    private const val UNRESERVED = "-_.~"
    private val PATH_LIKE_PREFIXES = listOf("/", "smb://", "sftp://", "ftp://")

    fun resolve(trackPath: String): String? = when {
        PATH_LIKE_PREFIXES.any { trackPath.startsWith(it) } -> replaceExtension(trackPath)
        trackPath.startsWith(EXTERNAL_STORAGE_DOCUMENTS) -> resolveDocument(trackPath)
        else -> null
    }

    private fun resolveDocument(uri: String): String? {
        val marker = uri.lastIndexOf(DOCUMENT_MARKER)
        if (marker < 0) return null
        val prefix = uri.substring(0, marker + DOCUMENT_MARKER.length)
        val documentId = percentDecode(uri.substring(marker + DOCUMENT_MARKER.length))
        return prefix + percentEncode(replaceExtension(documentId))
    }

    private fun replaceExtension(path: String): String {
        val segmentStart = path.lastIndexOf('/') + 1
        val dot = path.lastIndexOf('.')
        val base = if (dot > segmentStart) path.substring(0, dot) else path
        return "$base.$EXTENSION"
    }

    private fun percentDecode(value: String): String {
        val bytes = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '%' && i + ESCAPE_LENGTH <= value.length) {
                bytes.write(value.substring(i + 1, i + ESCAPE_LENGTH).toInt(HEX_RADIX))
                i += ESCAPE_LENGTH
            } else {
                bytes.write(c.toString().toByteArray(Charsets.UTF_8))
                i++
            }
        }
        return bytes.toString(Charsets.UTF_8.name())
    }

    private fun percentEncode(value: String): String = buildString {
        value.toByteArray(Charsets.UTF_8).forEach { byte ->
            val code = byte.toInt() and BYTE_MASK
            val ch = code.toChar()
            if (code < ASCII_LIMIT && (ch.isLetterOrDigit() || ch in UNRESERVED)) {
                append(ch)
            } else {
                append('%').append(code.toString(HEX_RADIX).uppercase().padStart(2, '0'))
            }
        }
    }
}
