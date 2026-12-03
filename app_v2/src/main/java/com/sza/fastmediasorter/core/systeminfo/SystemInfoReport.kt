package com.sza.fastmediasorter.core.systeminfo

/**
 * Aggregated System info output.
 *
 * [sections] and [maskedText] keep sensitive values - base network addresses and owner names, plus
 * flagged extended-diagnostics fields - masked by default for on-screen display and normal copy,
 * save and share actions. [fullText] holds the unmasked text used only after an explicit reveal
 * confirmation when [hasSensitive] is true.
 */
data class SystemInfoReport(
    val sections: List<SystemInfoSection>,
    val maskedText: String,
    val fullText: String,
    val hasSensitive: Boolean,
)
