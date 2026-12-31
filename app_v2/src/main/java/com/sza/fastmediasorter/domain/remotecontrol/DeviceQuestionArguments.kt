package com.sza.fastmediasorter.domain.remotecontrol

import com.google.gson.JsonObject
import kotlin.math.floor

/** The `args` of `device ask` within the bounds of REMOTE-CONTROL rule 30. */
data class DeviceQuestionArguments(
    val questionId: String,
    val question: String,
    val options: List<String>,
    val timeoutSeconds: Int,
) {
    companion object {
        const val ARG_QUESTION_ID = "question-id"
        const val ARG_QUESTION = "question"
        const val ARG_OPTIONS = "options"
        const val ARG_TIMEOUT_SECONDS = "timeout-seconds"
        const val MIN_OPTIONS = 2
        const val MAX_OPTIONS = 4
        const val MAX_QUESTION_LENGTH = 200
        const val MAX_OPTION_LENGTH = 40
        const val MIN_TIMEOUT_SECONDS = 10
        const val MAX_TIMEOUT_SECONDS = 3_600
        const val DEFAULT_TIMEOUT_SECONDS = 300
        private val QUESTION_ID = Regex("[A-Za-z0-9_-]{1,64}")

        fun questionId(args: JsonObject): String? = args.text(ARG_QUESTION_ID)?.takeIf(QUESTION_ID::matches)

        /** Null when any bound of rule 30 is broken; the caller answers `bad-argument`. */
        fun parse(args: JsonObject): DeviceQuestionArguments? {
            val id = questionId(args)
            val question = args.text(ARG_QUESTION)?.takeIf { fits(it, MAX_QUESTION_LENGTH) }
            val options = options(args)
            val timeout = timeout(args)
            val readable = id != null && question != null
            return if (readable && options != null && timeout != null) {
                DeviceQuestionArguments(requireNotNull(id), requireNotNull(question), options, timeout)
            } else {
                null
            }
        }

        private fun options(args: JsonObject): List<String>? {
            val array = args.get(ARG_OPTIONS)?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
            val texts = array.mapNotNull { element ->
                element.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                    ?.takeIf { fits(it, MAX_OPTION_LENGTH) }
            }
            val valid = texts.size == array.size() && texts.size in MIN_OPTIONS..MAX_OPTIONS &&
                texts.toSet().size == texts.size
            return texts.takeIf { valid }
        }

        private fun timeout(args: JsonObject): Int? {
            val value = args.get(ARG_TIMEOUT_SECONDS) ?: return DEFAULT_TIMEOUT_SECONDS
            val number = value.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble
            val range = MIN_TIMEOUT_SECONDS.toDouble()..MAX_TIMEOUT_SECONDS.toDouble()
            return number?.takeIf { it == floor(it) && it in range }?.toInt()
        }

        // Rule 30 counts characters, so a surrogate pair is one.
        private fun fits(text: String, max: Int): Boolean =
            text.isNotBlank() && text.codePointCount(0, text.length) <= max

        private fun JsonObject.text(name: String): String? =
            get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
    }
}
