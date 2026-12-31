package com.sza.fastmediasorter.ui.common

import android.text.InputFilter
import android.text.Spanned
import com.sza.fastmediasorter.domain.model.HostPort

/**
 * InputFilter for IP address and hostname input fields.
 * Allows only digits, dots, letters, dash, underscore and the colon of a "host:port" entry.
 * Automatically replaces comma, space with dot for convenience.
 *
 * Example: "192,168,1,1" -> "192.168.1.1"
 */
class IpAddressInputFilter : InputFilter {

    companion object {
        private const val MAX_PORT = 65535

        /** The two halves of a "host:port" entry, or null when [text] is anything else. */
        fun splitHostPort(text: String): HostPort? {
            val parts = text.trim().split(':')
            val port = parts.getOrNull(1)?.toIntOrNull()?.takeIf { it in 1..MAX_PORT }
            return if (parts.size == 2 && parts[0].isNotBlank() && port != null) HostPort(parts[0], port) else null
        }
    }

    override fun filter(
        source: CharSequence?,
        start: Int,
        end: Int,
        dest: Spanned?,
        dstart: Int,
        dend: Int
    ): CharSequence? {
        if (source == null || source.isEmpty()) {
            return null // Accept deletion
        }
        
        val filtered = StringBuilder()
        
        for (i in start until end) {
            val char = source[i]
            when {
                // A dropped colon would silently glue the port onto the address.
                char.isDigit() || char == '.' || char.isLetter() || char == '-' || char == '_' || char == ':' -> {
                    filtered.append(char)
                }
                // Replace comma and space with dot
                char == ',' || char == ' ' -> {
                    filtered.append('.')
                }
                // Ignore all other characters
                else -> {
                    // Skip this character
                }
            }
        }
        
        // Return filtered string if different from source, null if no changes needed
        return if (filtered.toString() != source.substring(start, end)) {
            filtered.toString()
        } else {
            null
        }
    }
}
