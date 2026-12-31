package com.sza.fastmediasorter.core.security

import com.sza.core.diagnostics.DiagnosticRedactor

/**
 * Utility for masking sensitive data before logging.
 *
 * Delegates to `com.sza.core.diagnostics.DiagnosticRedactor` (DIAGNOSTIC-REPORT 0.17 rule 3,
 * sections 7, 8 C, and 10) while injecting the host [PrivateDiagnosticValues] registry.
 * The wear module restates the key and shape rules in `WearSecretMasker`; keep both aligned.
 */
object SecretMasker {

    const val REDACTED = DiagnosticRedactor.REDACTED
    const val APP_DATA = DiagnosticRedactor.APP_DATA

    /** Replace a value whole: `"mySecret123"` -> `"[REDACTED]"`. */
    fun maskFull(value: String?): String = DiagnosticRedactor.maskFull(value)

    /**
     * Partial mask for a non-secret identifier such as a user name: first 2 and last 1 characters stay.
     * `"admin"` -> `"ad**n"`, `"ab"` -> `"[REDACTED]"`
     */
    fun mask(value: String?): String = DiagnosticRedactor.mask(value)

    /**
     * Mask credentials and personal paths inside a path or URI.
     * `"smb://user:pass@host/share"` -> `"smb://[REDACTED]@host/share"`
     */
    fun maskPath(path: String?): String = DiagnosticRedactor.maskPath(path)

    /** Redact every secret shape in free text; a key name and an HTTP auth scheme stay visible. */
    fun sanitize(text: String): String =
        DiagnosticRedactor.sanitize(text, PrivateDiagnosticValues.asCoreValues())

    /**
     * Stateful line-by-line [sanitize] so DIAGNOSTIC-REPORT section 8 C (redaction before any head
     * or tail cut) holds without buffering the whole stream. One instance serves one stream.
     */
    class LineSanitizer {
        private val delegate = DiagnosticRedactor.LineSanitizer(
            privateValues = PrivateDiagnosticValues.asCoreValues(),
        )

        /** The redacted [line], or null when nothing of it lies outside an open private-key block. */
        fun sanitizeLine(line: String): String? = delegate.sanitizeLine(line)
    }
}
