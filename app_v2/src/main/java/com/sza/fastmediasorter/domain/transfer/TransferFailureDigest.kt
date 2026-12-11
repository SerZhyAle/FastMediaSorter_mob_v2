package com.sza.fastmediasorter.domain.transfer

/**
 * What a user needs to know about a failed transfer, read back out of the technical blocks that
 * [FileOperationError] writes. Handlers flatten failures to strings, so the text is the only carrier.
 */
data class TransferFailureDigest(
    val fileNames: List<String>,
    val firstError: String,
    val destinationUnavailable: Boolean,
) {

    companion object {
        /** Appended to an exception message when the destination folder itself cannot be opened. */
        const val DESTINATION_UNAVAILABLE_MARKER = "DestinationFolderUnavailable"

        private const val ERROR_PREFIX = "  Error: "
        private const val INDENT = "  "

        /** Returns null for text without transfer blocks, which the caller then shows unchanged. */
        fun parse(technicalText: String): TransferFailureDigest? {
            val lines = technicalText.lines()
            val errors = lines.filter { it.startsWith(ERROR_PREFIX) }.map { it.removePrefix(ERROR_PREFIX).trim() }
            if (errors.isEmpty()) return null
            // A block header is the one unindented line directly above its indented fields.
            val fileNames = lines.zipWithNext()
                .filter { (line, next) -> line.isNotBlank() && !line.startsWith(INDENT) && next.startsWith(INDENT) }
                .map { (line, _) -> line.trim() }
            return TransferFailureDigest(
                fileNames = fileNames,
                firstError = errors.first(),
                destinationUnavailable = errors.any { it.contains(DESTINATION_UNAVAILABLE_MARKER) },
            )
        }
    }
}
