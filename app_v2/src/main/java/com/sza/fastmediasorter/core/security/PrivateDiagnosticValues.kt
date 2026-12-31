package com.sza.fastmediasorter.core.security

import com.sza.core.diagnostics.DiagnosticPrivateValues

/**
 * Process-wide registry of live private diagnostic values (DIAGNOSTIC-REPORT 0.17 section 10).
 *
 * Delegates to [DiagnosticPrivateValues] so registration uses an API 23-safe compareAndSet loop
 * and stays compatible with `core-diagnostics` streaming redaction.
 */
object PrivateDiagnosticValues {

    private val delegate = DiagnosticPrivateValues()

    /** True while no value is held; callers can still run pattern redaction. */
    val isEmpty: Boolean
        get() = delegate.isEmpty

    /** Adds every non-blank value of at least three characters; shorter ones would match too much. */
    fun register(vararg values: String?) {
        delegate.register(*values)
    }

    /** Replaces every whole-token occurrence of a held value with [SecretMasker.REDACTED]. */
    fun redact(text: String): String = delegate.redact(text)

    /** Test seam: a unit test that registers values must not leak them into the next test's expectations. */
    internal fun clear() {
        delegate.clear()
    }

    internal fun asCoreValues(): DiagnosticPrivateValues = delegate
}
