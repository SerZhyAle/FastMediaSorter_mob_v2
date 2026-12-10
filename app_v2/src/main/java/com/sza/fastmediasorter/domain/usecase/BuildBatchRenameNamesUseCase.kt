package com.sza.fastmediasorter.domain.usecase

/**
 * Builds the new names of a batch rename from one pattern.
 *
 * `{name}` stands for the original name without its extension, `{n}` for the 1-based position in the list;
 * repeating the letter (`{nnn}`) pads the number with zeros. A file always keeps its extension.
 */
class BuildBatchRenameNamesUseCase {

    data class Source(val name: String, val isDirectory: Boolean)

    operator fun invoke(pattern: String, sources: List<Source>): List<String> {
        val trimmed = pattern.trim()
        if (trimmed.isEmpty()) return sources.map { it.name }
        // A pattern without a token would give every file the same name.
        val template = if (TOKEN.containsMatchIn(trimmed)) trimmed else "${trimmed}_{n}"
        return sources.mapIndexed { index, source -> buildName(template, source, index + 1) }
    }

    private fun buildName(template: String, source: Source, number: Int): String {
        // A leading dot marks a hidden file, not an extension.
        val dot = if (source.isDirectory) -1 else source.name.lastIndexOf('.')
        val base = if (dot > 0) source.name.substring(0, dot) else source.name
        val extension = if (dot > 0) source.name.substring(dot) else ""
        val stem = TOKEN.replace(template) { match ->
            val token = match.groupValues[1]
            if (token == NAME_TOKEN) base else number.toString().padStart(token.length, '0')
        }
        return stem + extension
    }

    private companion object {
        const val NAME_TOKEN = "name"
        val TOKEN = Regex("\\{(name|n+)\\}")
    }
}
