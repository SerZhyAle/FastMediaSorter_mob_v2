package com.sza.fastmediasorter.ui.remotecontrol.helpers

import android.content.Context
import androidx.annotation.StringRes
import androidx.core.text.BidiFormatter
import com.google.gson.JsonObject
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.remotecontrol.RemoteAccessLevel
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTargetArg
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTargetVerb
import com.sza.fastmediasorter.ui.settings.helpers.RemoteCommandLogText

/** Fixed intent group order of WINDOW.md 0.20 section 4 C2. */
internal enum class ControlPanelGroupId {
    SOUND,
    SCREEN,
    POWER,
    FIND,
    PROGRAM,
    BROADCASTS,
    SHARES,
    SCHEDULE,
    TERMINAL,
}

internal data class ControlPanelGroupSpec(
    val id: ControlPanelGroupId,
    val verbs: List<RemoteTargetVerb>,
)

/** One line of the question before a send; [elementId] is null for a line that names what the person typed. */
internal data class ConfirmLine(val text: String, val elementId: String? = null)

internal data class ControlPanelSpec(
    val groups: List<ControlPanelGroupSpec>,
    val notAllowed: List<RemoteTargetVerb>,
    val allByName: Map<String, RemoteTargetVerb>,
)

/**
 * Pure intent-grouping, caption, and control-shape rules for C2 (REMOTE-CONTROL 0.20 rule 14 & WINDOW.md section 4).
 */
internal object ExternalControlPanelCatalog {

    private const val ELLIPSIS = ".."
    private const val FLAG_PREFIX = "--"

    val OMITTED_VERBS: Set<String> = setOf(
        "commands",
        "version",
        "status",
        "exchange status",
        "device status",
        "device volume-get",
    )

    val ROW_ACTION_VERBS: Set<String> = setOf(
        "broadcast stop",
        "share remove",
        "schedule run",
        "schedule remove",
    )

    private val GROUP_BY_VERB: Map<String, ControlPanelGroupId> = mapOf(
        "device media-control" to ControlPanelGroupId.SOUND,
        "device volume-set" to ControlPanelGroupId.SOUND,
        "device brightness-set" to ControlPanelGroupId.SCREEN,
        "device screen-off" to ControlPanelGroupId.SCREEN,
        "device keep-awake" to ControlPanelGroupId.SCREEN,
        "device flashlight" to ControlPanelGroupId.SCREEN,
        "device power-cancel" to ControlPanelGroupId.POWER,
        "device lock" to ControlPanelGroupId.POWER,
        "device sleep" to ControlPanelGroupId.POWER,
        "device hibernate" to ControlPanelGroupId.POWER,
        "device restart" to ControlPanelGroupId.POWER,
        "device shutdown" to ControlPanelGroupId.POWER,
        "device ring" to ControlPanelGroupId.FIND,
        "device notify" to ControlPanelGroupId.FIND,
        "device screenshot" to ControlPanelGroupId.FIND,
        "device dnd-set" to ControlPanelGroupId.FIND,
        "show" to ControlPanelGroupId.PROGRAM,
        "quit" to ControlPanelGroupId.PROGRAM,
        "resource list" to ControlPanelGroupId.PROGRAM,
        "broadcast list" to ControlPanelGroupId.BROADCASTS,
        "share list" to ControlPanelGroupId.SHARES,
        "share add" to ControlPanelGroupId.SHARES,
        "schedule list" to ControlPanelGroupId.SCHEDULE,
        "schedule history" to ControlPanelGroupId.SCHEDULE,
        "schedule add" to ControlPanelGroupId.SCHEDULE,
        "device exec" to ControlPanelGroupId.TERMINAL,
    )

    private val STANDARD_VERB_CAPTION_RES: Map<String, Int> = mapOf(
        "device volume-set" to R.string.external_control_verb_volume,
        "device brightness-set" to R.string.external_control_verb_brightness,
        "device screen-off" to R.string.external_control_verb_screen_off,
        "device keep-awake" to R.string.external_control_verb_keep_awake,
        "device flashlight" to R.string.external_control_verb_flashlight,
        "device power-cancel" to R.string.external_control_verb_power_cancel,
        "device lock" to R.string.external_control_verb_lock,
        "device sleep" to R.string.external_control_verb_sleep,
        "device hibernate" to R.string.external_control_verb_hibernate,
        "device restart" to R.string.external_control_verb_restart,
        "device shutdown" to R.string.external_control_verb_shutdown,
        "device ring" to R.string.external_control_verb_ring,
        "device notify" to R.string.external_control_verb_notify,
        "device screenshot" to R.string.external_control_verb_screenshot,
        "device dnd-set" to R.string.external_control_verb_dnd,
        "show" to R.string.external_control_verb_show,
        "quit" to R.string.external_control_verb_quit,
        "resource list" to R.string.external_control_verb_resource_list,
        "broadcast list" to R.string.external_control_verb_list_show,
        "broadcast stop" to R.string.external_control_verb_broadcast_stop,
        "share list" to R.string.external_control_verb_list_show,
        "share add" to R.string.external_control_verb_share_add,
        "share remove" to R.string.external_control_verb_share_remove,
        "schedule list" to R.string.external_control_verb_list_show,
        "schedule history" to R.string.external_control_verb_schedule_history,
        "schedule add" to R.string.external_control_verb_schedule_add,
        "schedule run" to R.string.external_control_verb_schedule_run,
        "schedule remove" to R.string.external_control_verb_schedule_remove,
        "device exec" to R.string.external_control_verb_device_exec,
    )

    private val STANDARD_FIELD_RES: Map<String, Int> = mapOf(
        "title" to R.string.external_control_field_title,
        "text" to R.string.external_control_field_text,
        "minutes" to R.string.external_control_field_minutes,
        "seconds" to R.string.external_control_field_seconds,
        "delay-seconds" to R.string.external_control_field_delay_seconds,
        "delaySeconds" to R.string.external_control_field_delay_seconds,
        "folder" to R.string.external_control_field_folder,
        "for" to R.string.external_control_field_for,
        "command" to R.string.external_control_field_command,
    )

    private val MEDIA_BUTTON_ORDER = listOf("previous", "play-pause", "next", "stop")

    fun groupFor(verbName: String): ControlPanelGroupId =
        GROUP_BY_VERB[verbName] ?: ControlPanelGroupId.PROGRAM

    fun buildPanel(
        verbs: List<RemoteTargetVerb>,
        powerCountdownActive: Boolean,
    ): ControlPanelSpec {
        val visible = verbs.filterNot { it.name in OMITTED_VERBS }
        val (denied, allowed) = visible.partition { it.access == RemoteAccessLevel.NO_ACCESS }
        val activeControls = allowed.filterNot { verb ->
            verb.name in ROW_ACTION_VERBS || (verb.name == "device power-cancel" && !powerCountdownActive)
        }
        val byGroup = activeControls.groupBy { groupFor(it.name) }
        val groups = ControlPanelGroupId.entries.mapNotNull { groupId ->
            val items = byGroup[groupId].orEmpty()
            if (items.isEmpty()) {
                null
            } else {
                ControlPanelGroupSpec(groupId, sortGroupVerbs(groupId, items))
            }
        }
        return ControlPanelSpec(
            groups = groups,
            notAllowed = denied,
            allByName = verbs.associateBy(RemoteTargetVerb::name),
        )
    }

    private fun sortGroupVerbs(
        groupId: ControlPanelGroupId,
        items: List<RemoteTargetVerb>,
    ): List<RemoteTargetVerb> = when (groupId) {
        ControlPanelGroupId.POWER -> items.sortedBy { if (it.name == "device power-cancel") 0 else 1 }
        // WINDOW.md section 4 C2: verbs with neither section 6 caption nor remote.title go last in program group.
        ControlPanelGroupId.PROGRAM -> items.sortedBy {
            if (STANDARD_VERB_CAPTION_RES.containsKey(it.name) || !it.remoteTitle.isNullOrBlank()) 0 else 1
        }
        else -> items
    }

    fun groupHeading(context: Context, groupId: ControlPanelGroupId, targetProgramName: String): String =
        when (groupId) {
            ControlPanelGroupId.SOUND -> context.getString(R.string.external_control_g_sound)
            ControlPanelGroupId.SCREEN -> context.getString(R.string.external_control_g_screen)
            ControlPanelGroupId.POWER -> context.getString(R.string.external_control_g_power)
            ControlPanelGroupId.FIND -> context.getString(R.string.external_control_g_find)
            ControlPanelGroupId.PROGRAM -> targetProgramName
            ControlPanelGroupId.BROADCASTS -> context.getString(R.string.external_control_g_broadcasts)
            ControlPanelGroupId.SHARES -> context.getString(R.string.external_control_g_shares)
            ControlPanelGroupId.SCHEDULE -> context.getString(R.string.external_control_g_schedule)
            ControlPanelGroupId.TERMINAL -> context.getString(R.string.external_control_g_terminal)
        }

    fun usesInlineForm(verb: RemoteTargetVerb): Boolean =
        verb.name !in SPECIAL_NO_FORM_VERBS && verb.args.any { it.required }

    fun buttonCaption(context: Context, verb: RemoteTargetVerb): String {
        val base = captionText(context, verb)
        return if (usesInlineForm(verb) && !base.endsWith(ELLIPSIS)) "$base$ELLIPSIS" else base
    }

    fun captionText(context: Context, verb: RemoteTargetVerb): String {
        val standard = STANDARD_VERB_CAPTION_RES[verb.name]?.let(context::getString)
        val remote = verb.remoteTitle?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith(FLAG_PREFIX) }
        return standard ?: remote ?: firstSentence(verb.summary).ifEmpty { verb.name }
    }

    fun fieldLabel(context: Context, arg: RemoteTargetArg): String {
        val standard = STANDARD_FIELD_RES[arg.name]?.let(context::getString)
        val fromTitle = arg.title?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith(FLAG_PREFIX) }
        val fallback = RemoteCommandLogText.argLabel(context, arg)
        val plainFallback = if (fallback != arg.name) {
            fallback
        } else {
            arg.name.replace('-', ' ').replaceFirstChar { it.uppercaseChar() }
        }
        return standard ?: fromTitle ?: plainFallback
    }

    fun mediaActions(verb: RemoteTargetVerb): List<String> {
        val values = verb.args.firstOrNull { it.name == "action" }?.values.orEmpty()
        val ordered = MEDIA_BUTTON_ORDER.filter { it in values }
        return if (ordered.isNotEmpty()) ordered else MEDIA_BUTTON_ORDER
    }

    @StringRes
    fun mediaActionLabelRes(action: String): Int = when (action) {
        "previous" -> R.string.external_control_verb_media_previous
        "play-pause" -> R.string.external_control_verb_media_pause
        "next" -> R.string.external_control_verb_media_next
        else -> R.string.external_control_verb_media_stop
    }

    fun firstSentence(summary: String): String {
        val trimmed = summary.trim().lineSequence().firstOrNull().orEmpty().trim()
        val dot = trimmed.indexOf('.')
        val candidate = if (dot > 0) trimmed.substring(0, dot) else trimmed
        return candidate.trim().trimEnd('.')
    }

    /** Builds the pre-send confirmation body, naming the target folder when the command acts on one. */
    fun confirmLines(context: Context, verb: RemoteTargetVerb, args: JsonObject): List<ConfirmLine> {
        val folderKey = when {
            args.has(ARG_FOLDER) -> ARG_FOLDER
            args.has(ARG_PATH) -> ARG_PATH
            verb.name == VERB_SHARE_REMOVE && args.has(ARG_NAME) -> ARG_NAME
            else -> null
        }
        val folder = folderKey
            ?.let(args::get)
            ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
            ?.asString
            ?.trim()
            ?.takeIf(String::isNotEmpty)
        return buildList {
            if (folder != null) {
                val wrapped = BidiFormatter.getInstance().unicodeWrap(folder)
                add(ConfirmLine(context.getString(R.string.external_control_send_folder, wrapped)))
            }
            verb.riskClass?.let {
                val label = context.getString(RemoteDeviceWords.controllerClassLabel(it))
                add(ConfirmLine(label, ExternalControlElementIds.sendClass(it)))
            }
            if (verb.returns == RemoteTargetVerb.RETURNS_AFTER_SIGN_IN) {
                add(
                    ConfirmLine(
                        context.getString(R.string.external_control_restart_returns_after_sign_in),
                        ExternalControlElementIds.SEND_RESTART_AFTER_SIGN_IN,
                    ),
                )
            }
        }
    }

    private const val ARG_FOLDER = "folder"
    private const val ARG_PATH = "path"
    private const val ARG_NAME = "name"
    private const val VERB_SHARE_REMOVE = "share remove"

    private val SPECIAL_NO_FORM_VERBS = ROW_ACTION_VERBS + setOf(
        "device volume-set",
        "device brightness-set",
        "device media-control",
    )
}
