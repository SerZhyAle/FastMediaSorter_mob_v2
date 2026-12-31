package com.sza.fastmediasorter.domain.remotecontrol

import com.google.gson.JsonArray
import com.google.gson.JsonObject

/**
 * The APP-COMMANDS manifest (rule 18) of this product's remote verbs. The phone has no command line, so the
 * manifest holds the remote verbs alone and carries no `exe` (REMOTE-CONTROL rule 6). Every entry is `remote`:
 * `commands` asked from outside lists only those, and the handler set holds nothing else.
 */
object RemoteVerbManifest {
    const val SCHEMA_VERSION = 1
    const val PRODUCT = "FastMediaSorter"
    const val CLI_VERSION = "1.3"
    const val SINCE_EXCHANGE_VERBS = "1.1"
    val LOCAL_ONLY_OPTIONS: Set<String> = setOf("json", "result", "developer", "output", "output-file")

    fun render(
        specs: List<RemoteVerbSpec>,
        lang: String? = null,
        accessFor: ((RemoteVerbSpec) -> RemoteAccessLevel)? = null,
        omitLocalOnlyOptions: Boolean = false,
    ): JsonObject = JsonObject().apply {
        addProperty("schemaVersion", SCHEMA_VERSION)
        addProperty("product", PRODUCT)
        addProperty("cliVersion", CLI_VERSION)
        add(
            "commands",
            JsonArray().apply {
                specs.sortedBy { it.name }.forEach { add(entry(it, lang, accessFor, omitLocalOnlyOptions)) }
            },
        )
    }

    private fun entry(
        spec: RemoteVerbSpec,
        lang: String?,
        accessFor: ((RemoteVerbSpec) -> RemoteAccessLevel)?,
        omitLocalOnlyOptions: Boolean,
    ): JsonObject = JsonObject().apply {
        val visibleArgs = if (omitLocalOnlyOptions) {
            spec.args.filterNot { it.name in LOCAL_ONLY_OPTIONS }
        } else {
            spec.args
        }
        addProperty("name", spec.name)
        add("aliases", JsonArray())
        addProperty("summary", spec.summary)
        addProperty("synopsis", synopsis(spec, visibleArgs))
        add("args", JsonArray().apply { visibleArgs.forEach { add(arg(it, lang)) } })
        add("returns", JsonArray().apply { spec.returns.forEach { add(returned(it)) } })
        addProperty("risk", spec.riskClass.wire)
        addProperty("coldStart", spec.coldStart)
        addProperty("wait", "done")
        addProperty("timeoutMs", spec.timeoutMs)
        addProperty("interactive", false)
        addProperty("idempotent", spec.idempotent)
        add("exitCodes", JsonArray().apply { spec.exitCodes.forEach { add(exit(it)) } })
        add("examples", JsonArray())
        addProperty("since", spec.since)
        add(
            "remote",
            JsonObject().apply {
                addProperty("confirm", spec.confirm.wire)
                addProperty("since", spec.since)
                RemoteVerbLocalization.verbTitle(spec, lang)?.let { addProperty("title", it) }
                accessFor?.invoke(spec)?.let { addProperty("access", it.wire) }
            },
        )
    }

    private fun synopsis(spec: RemoteVerbSpec, args: List<RemoteVerbArg>): String =
        (listOf(spec.name) + args.map { if (it.required) "--${it.name} <${it.kind.wire}>" else "[--${it.name}]" })
            .joinToString(" ")

    private fun arg(arg: RemoteVerbArg, lang: String?): JsonObject = JsonObject().apply {
        addProperty("name", arg.name)
        addProperty("kind", arg.kind.wire)
        arg.items?.let { item -> add("items", JsonObject().apply { addProperty("kind", item.wire) }) }
        addProperty("required", arg.required)
        if (arg.values.isNotEmpty()) add("values", JsonArray().apply { arg.values.forEach { add(it) } })
        addProperty("description", arg.description)
        RemoteVerbLocalization.argTitle(arg, lang)?.let { addProperty("title", it) }
    }

    private fun returned(value: RemoteVerbReturn): JsonObject = JsonObject().apply {
        addProperty("name", value.name)
        addProperty("kind", value.kind.wire)
        addProperty("description", value.description)
    }

    private fun exit(exit: RemoteVerbExit): JsonObject = JsonObject().apply {
        addProperty("code", exit.code)
        addProperty("meaning", exit.meaning)
    }
}
