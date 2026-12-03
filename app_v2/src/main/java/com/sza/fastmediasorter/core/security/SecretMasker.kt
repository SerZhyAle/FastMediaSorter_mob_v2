package com.sza.fastmediasorter.core.security

/**
 * Utility for masking sensitive data before logging.
 *
 * Usage:
 * ```
 * Timber.d("Connecting: user=${SecretMasker.mask(username)}, pwd=${SecretMasker.maskFull(password)}")
 * Timber.d("Path: ${SecretMasker.maskPath("smb://user:pass@host/share")}")
 * ```
 *
 * [sanitize] follows DIAGNOSTIC-REPORT rule 3 as section 7 (0.11) and section 8 C (0.12) spell it: a secret is
 * recognised by the shape of the text around it, not only by a bare key name, so a JSON blob, a query string or a
 * connection string under a harmless-looking key is still redacted field by field. Section 10 (0.13) adds the
 * exchange account values: a pairing code and a certificate fingerprint by key name and by the `SHA256:` shape, a
 * login and a server address through [PrivateDiagnosticValues], since neither has a shape a pattern could find.
 * Version 0.14 adds a whole PEM private-key block, redacted before every other rule.
 * The wear module restates the key and shape rules in `WearSecretMasker`; a change here belongs there too.
 */
object SecretMasker {

    const val REDACTED = "[REDACTED]"
    const val APP_DATA = "<APP_DATA>"
    private const val EMPTY = "(empty)"
    private const val PARTIAL_MIN_LENGTH = 5
    private const val PARTIAL_HEAD = 2
    private const val GROUP_QUOTED_VALUE = 3
    private const val GROUP_AUTH_SCHEME = 4

    // Matched as a key-name SUFFIX, so `accessPin`, `X-Amz-Signature`, `client_secret` and `refresh_token` count.
    private const val SECRET_SUFFIXES = "password|passwd|pwd|secret|token|apikey|api_key|authorization" +
        "|signature|credential|pin|wmsauthsign|hdnts|hdnea|fingerprint|pairingcode"

    // Too generic for a suffix (`bypass`, `cachePolicy`): only a key that is exactly one of these counts.
    private const val SECRET_EXACT = "pass|auth|policy|key-pair-id|login|pinnedcertificate"
    private const val AUTH_SCHEMES = "bearer|basic|digest|negotiate"
    private const val KEY_CHAR = """[A-Za-z0-9_.\-]"""

    // The lookbehind anchors every attempt at the start of a key, which keeps a long token-like run linear.
    private const val SECRET_KEY =
        """(?<!$KEY_CHAR)((?:$KEY_CHAR*?(?:$SECRET_SUFFIXES))|(?:$SECRET_EXACT))(?!$KEY_CHAR)"""

    // An optional quote before the separator is the JSON shape `"password":"x"`.
    private const val SECRET_SEPARATOR = """("?\s*[=:]\s*)"""

    // A bare value stops at the next query, connection-string or JSON delimiter instead of swallowing the URL tail.
    private const val SECRET_VALUE_BODY =
        """(?:"((?:\\.|[^"\\])*)"|((?:$AUTH_SCHEMES)\s+)?([^\s&;,"'<>(){}\[\]]+))"""

    private val SECRET_VALUE = Regex(SECRET_KEY + SECRET_SEPARATOR + SECRET_VALUE_BODY, RegexOption.IGNORE_CASE)

    // The password may hold `/`, `?`, `#` or `@`, so the userinfo runs to the LAST `@` of the address; an
    // over-wide match redacts too much, never too little.
    private val URI_USERINFO =
        Regex("""(?<![A-Za-z0-9+.\-])([A-Za-z][A-Za-z0-9+.\-]*://)[^\s/@:"'<>]+:[^\s"'<>]*@""")

    // Xtream-style panels put the account in the path: `/live|movie|series/<user>/<pass>/<id>`.
    private val PATH_CREDENTIALS =
        Regex("""(://[^/\s]+(?:/[^/\s?#]+)*?/(?:live|movie|series)/)[^/\s?#]+/[^/\s?#]+(?=/)""")

    // The package directory names the app; contract rule 3 substitutes the personal directory of a path.
    private val APP_DATA_PATH = Regex("""/data/(?:user(?:_de)?/\d+|data)/[A-Za-z0-9_.]+""")

    // The exchange pin form: `SHA256:` and the unpadded base64 of a 32-byte digest, found under any key or none.
    private val CERT_FINGERPRINT = Regex("""(?<![A-Za-z0-9+/])(SHA256:)[A-Za-z0-9+/]{43}(?![A-Za-z0-9+/=])""")

    // DIAGNOSTIC-REPORT 0.14: a private key goes whole, armour included. Without its own END line the block runs to
    // the end of the message, so no surviving text can begin inside it.
    private val PRIVATE_KEY_BLOCK = Regex(
        """-----BEGIN ([A-Z0-9 ]*)PRIVATE KEY-----.*?(?:-----END \1PRIVATE KEY-----|\z)""",
        RegexOption.DOT_MATCHES_ALL
    )

    private val PRIVATE_KEY_BEGIN = Regex("""-----BEGIN ([A-Z0-9 ]*)PRIVATE KEY-----""")

    /** Replace a value whole: `"mySecret123"` -> `"[REDACTED]"`. */
    fun maskFull(value: String?): String {
        if (value.isNullOrEmpty()) return EMPTY
        return REDACTED
    }

    /**
     * Partial mask for a non-secret identifier such as a user name: first 2 and last 1 characters stay.
     * `"admin"` -> `"ad**n"`, `"ab"` -> `"[REDACTED]"`
     */
    fun mask(value: String?): String {
        if (value.isNullOrEmpty()) return EMPTY
        if (value.length < PARTIAL_MIN_LENGTH) return REDACTED
        return "${value.take(PARTIAL_HEAD)}${"*".repeat(value.length - PARTIAL_HEAD - 1)}${value.last()}"
    }

    /**
     * Mask the credentials a path or URI can carry: userinfo, Xtream path segments and the app data directory.
     * `"smb://user:pass@host/share"` -> `"smb://[REDACTED]@host/share"`
     */
    fun maskPath(path: String?): String {
        if (path.isNullOrEmpty()) return EMPTY
        return maskAppData(maskPathCredentials(maskUserinfo(path)))
    }

    /** Redact every secret shape in free text; a key name and an HTTP auth scheme stay visible. */
    fun sanitize(text: String): String {
        val withoutKnownValues = PrivateDiagnosticValues.redact(text.replace(PRIVATE_KEY_BLOCK, REDACTED))
        return maskAppData(maskFingerprints(maskPathCredentials(maskSecretValues(maskUserinfo(withoutKnownValues)))))
    }

    private fun maskFingerprints(text: String): String =
        text.replace(CERT_FINGERPRINT) { match -> "${match.groupValues[1]}$REDACTED" }

    private fun maskUserinfo(text: String): String =
        text.replace(URI_USERINFO) { match -> "${match.groupValues[1]}$REDACTED@" }

    private fun maskSecretValues(text: String): String =
        text.replace(SECRET_VALUE) { match ->
            val head = match.groupValues[1] + match.groupValues[2]
            if (match.groups[GROUP_QUOTED_VALUE] != null) {
                "$head\"$REDACTED\""
            } else {
                "$head${match.groupValues[GROUP_AUTH_SCHEME]}$REDACTED"
            }
        }

    private fun maskPathCredentials(text: String): String =
        text.replace(PATH_CREDENTIALS) { match -> "${match.groupValues[1]}$REDACTED/$REDACTED" }

    private fun maskAppData(text: String): String = text.replace(APP_DATA_PATH, APP_DATA)

    /**
     * [sanitize] for text taken one line at a time, so DIAGNOSTIC-REPORT section 8 C (redaction before any head or
     * tail cut) holds without keeping the whole text. A private-key block spans lines, so an open one is carried
     * forward; without its END line it swallows the rest of the stream, the bound [sanitize] applies to the rest of
     * a message. One instance serves one stream.
     */
    class LineSanitizer {
        private var openKeyEnd: String? = null

        /** The redacted [line], or null when nothing of it lies outside an open private-key block. */
        fun sanitizeLine(line: String): String? {
            val end = openKeyEnd
            return if (end == null) outsideKey(line) else insideKey(line, end)
        }

        private fun outsideKey(line: String): String {
            openKeyEnd = unclosedKeyEnd(line)
            return SecretMasker.sanitize(line)
        }

        private fun insideKey(line: String, end: String): String? {
            val at = line.indexOf(end)
            if (at < 0) return null
            openKeyEnd = null
            val rest = line.substring(at + end.length)
            return if (rest.isBlank()) null else sanitizeLine(rest)
        }

        private fun unclosedKeyEnd(line: String): String? {
            val begin = PRIVATE_KEY_BEGIN.findAll(line).lastOrNull() ?: return null
            val end = "-----END ${begin.groupValues[1]}PRIVATE KEY-----"
            return end.takeIf { line.indexOf(it, begin.range.last + 1) < 0 }
        }
    }
}
