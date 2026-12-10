package com.sza.fastmediasorter.util

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Reference implementation of the CAPTURE-OUTPUT contract name grammar (rules 1, 3 and 5):
 * `<prefix>_<yyMMdd>_<HHmmss>[ (<n>)].<ext>`, formatted with an invariant locale so the digits stay
 * ASCII in every interface language. [allocate] keeps the ordinal for same-second captures inside
 * this process; [freeNameIn] / [nextFreeName] extend it to what already exists in the destination.
 */
class CaptureFileNamer {

    enum class CaptureKind(val prefix: String) {
        PHOTO("photo"),
        SCREENSHOT("screenshot"),
        AUDIO("audio"),
        VIDEO("video"),
        SCREEN_VIDEO("screen_video"),
        VIDEO_FRAME("video_frame"),
        DRAWING("drawing"),
        TEXT("text"),
        LIST("list"),
        OCR_TEXT("ocr_text"),
        TRANSLATION("translation"),
        BROADCAST("broadcast"),
    }

    private data class AllocationState(val timestamp: String, val ordinal: Int)

    private val allocationStates = mutableMapOf<CaptureKind, AllocationState>()

    @Synchronized
    fun allocate(
        kind: CaptureKind,
        extension: String,
        timestampMillis: Long = System.currentTimeMillis(),
    ): String {
        val timestamp = stampOf(timestampMillis)
        val previousState = allocationStates[kind]
        val ordinal = if (previousState?.timestamp == timestamp) {
            previousState.ordinal + FIRST_ORDINAL
        } else {
            FIRST_ORDINAL
        }
        allocationStates[kind] = AllocationState(timestamp, ordinal)
        val suffix = if (ordinal == FIRST_ORDINAL) "" else " ($ordinal)"
        return compose(kind, timestamp + suffix, extension)
    }

    companion object {
        const val DATE_TIME_PATTERN = "yyMMdd_HHmmss"

        @PublishedApi
        internal const val EXTENSION_SEPARATOR = "."

        @PublishedApi
        internal const val FIRST_ORDINAL = 1

        @PublishedApi
        internal const val SECOND_ORDINAL = 2

        @PublishedApi
        internal val ORDINAL_SUFFIX = Regex(""" \((\d+)\)$""")

        private val AUTO_TIMESTAMP_BODY = Regex("""^\d{6}_\d{6}(?:[_. ].*)?$""")

        val shared = CaptureFileNamer()

        /**
         * Replaces the auto-generated [from] prefix with [to] when [fileName] matches
         * `<from.prefix>_<yyMMdd>_<HHmmss>...`; user-chosen names and other prefixes stay intact.
         */
        fun replaceAutoPrefix(fileName: String, from: CaptureKind, to: CaptureKind): String {
            val expectedPrefix = "${from.prefix}_"
            if (!fileName.startsWith(expectedPrefix)) return fileName
            val remainder = fileName.removePrefix(expectedPrefix)
            return if (AUTO_TIMESTAMP_BODY.matches(remainder)) {
                "${to.prefix}_$remainder"
            } else {
                fileName
            }
        }

        /**
         * The rule 3 name for [timestampMillis] that leaves [allocate]'s ordinals untouched: for a name
         * formed from a past instant, whose caller frees it against the destination itself. [label]
         * names the source after the stamp, so the destination's ordinal still lands at the end.
         */
        fun nameAt(kind: CaptureKind, extension: String, timestampMillis: Long, label: String? = null): String =
            compose(kind, listOfNotNull(stampOf(timestampMillis), label).joinToString("_"), extension)

        private fun stampOf(timestampMillis: Long): String =
            SimpleDateFormat(DATE_TIME_PATTERN, Locale.US).format(Date(timestampMillis))

        private fun compose(kind: CaptureKind, stamp: String, extension: String): String {
            val normalizedExtension = extension.takeIf { it.startsWith(EXTENSION_SEPARATOR) }
                ?: "$EXTENSION_SEPARATOR$extension"
            return "${kind.prefix}_$stamp$normalizedExtension"
        }

        /**
         * Returns [fileName] when [isTaken] says it is free, otherwise `<stem> (n)<ext>` with the
         * smallest free n from 2 upwards. A stem ending in ` (k)` whose un-suffixed sibling is also
         * taken is an ordinal already (from [allocate]) and continues from k + 1; a typed name such as
         * `Report (2019)` with no such sibling keeps its parenthesis and gets its own ordinal.
         * Inline so that a probe which has to ask a remote folder may suspend.
         */
        inline fun nextFreeName(fileName: String, isTaken: (String) -> Boolean): String {
            if (!isTaken(fileName)) return fileName
            val dotIndex = fileName.lastIndexOf(EXTENSION_SEPARATOR)
            val stem = if (dotIndex > 0) fileName.substring(0, dotIndex) else fileName
            val extension = if (dotIndex > 0) fileName.substring(dotIndex) else ""
            val existingOrdinal = ORDINAL_SUFFIX.find(stem)
                ?.takeIf { isTaken(stem.substring(0, it.range.first) + extension) }
            val baseStem = existingOrdinal?.let { stem.substring(0, it.range.first) } ?: stem
            var ordinal = existingOrdinal?.groupValues?.get(1)?.toIntOrNull()
                ?.let { it + FIRST_ORDINAL }
                ?: SECOND_ORDINAL
            var candidate = "$baseStem ($ordinal)$extension"
            while (isTaken(candidate)) {
                ordinal++
                candidate = "$baseStem ($ordinal)$extension"
            }
            return candidate
        }

        /** [nextFreeName] against the files already present in [dir]. */
        fun freeNameIn(dir: File, fileName: String): String =
            nextFreeName(fileName) { File(dir, it).exists() }
    }
}
