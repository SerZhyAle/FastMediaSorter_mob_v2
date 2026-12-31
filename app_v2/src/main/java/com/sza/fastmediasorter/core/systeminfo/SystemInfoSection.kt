package com.sza.fastmediasorter.core.systeminfo

/**
 * One labelled group of the System info summary: a [title] header and a list of
 * `label to value` [fields]. Pure data, no Android dependencies.
 *
 * [group] is the locale-independent identity of the section; a section built without one is
 * identified by its title instead.
 */
data class SystemInfoSection(
    val title: String,
    val fields: List<Pair<String, String>>,
    val group: SystemInfoGroup? = null,
) {
    /** Key for state that must survive a locale change; falls back to the localized title. */
    val stateKey: String
        get() = group?.key ?: title
}

/** What a collector writes when it read nothing; masking one would claim a value that is not there. */
private val UNREAD_VALUES = setOf("unknown", "none", "offline", "unavailable")

/**
 * Replace the values of the fields labelled in [sensitiveLabels] with [REDACTED]. A placeholder such
 * as "unknown" stays readable, so the masked report never claims a value that was not read. Collectors
 * write localized placeholders, which the caller passes in [localizedPlaceholders].
 */
fun SystemInfoSection.redacted(
    sensitiveLabels: Collection<String>,
    localizedPlaceholders: Collection<String> = emptyList(),
): SystemInfoSection = copy(
    fields = fields.map { (label, value) ->
        val unread = value in UNREAD_VALUES || value in localizedPlaceholders
        label to if (label in sensitiveLabels && !unread) REDACTED else value
    },
)

/**
 * Render a list of [SystemInfoSection] into the grouped text format used by the
 * System info dialog: a title line, then `  label: value` per field, with a blank
 * line between sections. Empty sections (no fields) are skipped.
 */
fun List<SystemInfoSection>.renderSystemInfo(): String =
    filter { it.fields.isNotEmpty() }.joinToString(separator = "\n\n") { section ->
        buildString {
            append(section.title)
            section.fields.forEach { (label, value) ->
                append("\n  ").append(label).append(": ").append(value)
            }
        }
    }
