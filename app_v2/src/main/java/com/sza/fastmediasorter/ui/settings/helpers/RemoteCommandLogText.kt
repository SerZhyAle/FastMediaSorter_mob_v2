package com.sza.fastmediasorter.ui.settings.helpers

import android.content.Context
import androidx.annotation.StringRes
import androidx.core.text.BidiFormatter
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.remotecontrol.DeviceQuestionManager
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandLogEntry
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteSentCommand
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTargetArg
import com.sza.fastmediasorter.ui.browse.AdapterFileInfoFormatter
import com.sza.fastmediasorter.ui.remotecontrol.helpers.RemoteDeviceWords

internal object RemoteCommandLogText {

    private const val VERB_COMMANDS = "commands"
    private const val REASON_POWER_CANCELLED = "power-cancelled"

    private val VERB_SUMMARY_RES: Map<String, Int> = mapOf(
        VERB_COMMANDS to R.string.remote_command_verb_commands,
        "version" to R.string.remote_command_verb_version,
        "status" to R.string.remote_command_verb_status,
        "quit" to R.string.remote_command_verb_quit,
        "playback-stop" to R.string.remote_command_verb_playback_stop,
        "playback-play-pause" to R.string.remote_command_verb_playback_play_pause,
        "playback-next" to R.string.remote_command_verb_playback_next,
        "playback-previous" to R.string.remote_command_verb_playback_previous,
        "playback-start" to R.string.remote_command_verb_playback_start_summary,
        "cast-stop" to R.string.remote_command_verb_cast_stop,
        "broadcast-stop" to R.string.remote_command_verb_broadcast_stop,
        "broadcast-start" to R.string.remote_control_log_verb_broadcast_start,
        "device status" to R.string.remote_command_verb_device_status,
        "device volume-get" to R.string.remote_command_verb_device_volume_get,
        "device volume-set" to R.string.remote_command_verb_device_volume_set,
        "device media-control" to R.string.remote_command_verb_device_media_control,
        "device keep-awake" to R.string.remote_command_verb_device_keep_awake,
        "device brightness-set" to R.string.remote_command_verb_device_brightness_set,
        "device dnd-set" to R.string.remote_command_verb_device_dnd_set,
        "device flashlight" to R.string.remote_command_verb_device_flashlight,
        "device ring" to R.string.remote_command_verb_device_ring,
        "device notify" to R.string.remote_command_verb_device_notify,
        "device power-cancel" to R.string.remote_command_verb_device_power_cancel,
        "device ask" to R.string.remote_command_verb_device_ask,
        "device ask-cancel" to R.string.remote_command_verb_device_ask_cancel,
        "device screenshot" to R.string.remote_command_verb_device_screenshot,
        "device lock" to R.string.remote_command_verb_device_lock,
        "device screen-off" to R.string.remote_command_verb_device_screen_off,
        "device sleep" to R.string.remote_command_verb_device_sleep,
        "device hibernate" to R.string.remote_command_verb_device_hibernate,
        "device restart" to R.string.remote_command_verb_device_restart,
        "device shutdown" to R.string.remote_command_verb_device_shutdown,
        "device exec" to R.string.remote_command_verb_device_exec,
        "show" to R.string.remote_command_verb_show,
        "schedule" to R.string.remote_command_verb_schedule,
        "schedule open" to R.string.remote_command_verb_schedule,
        "broadcast" to R.string.remote_command_verb_broadcast,
        "broadcast open" to R.string.remote_command_verb_broadcast,
        "exchange status" to R.string.remote_command_verb_exchange_status,
        "resource list" to R.string.remote_command_verb_resource_list,
        "share list" to R.string.remote_command_verb_share_list,
        "share add" to R.string.remote_command_verb_share_add,
        "share remove" to R.string.remote_command_verb_share_remove,
        "broadcast list" to R.string.remote_command_verb_broadcast_list,
        "broadcast stop" to R.string.remote_command_verb_broadcast_stop_id,
        "schedule list" to R.string.remote_command_verb_schedule_list,
        "schedule history" to R.string.remote_command_verb_schedule_history,
        "schedule run" to R.string.remote_command_verb_schedule_run,
        "schedule add" to R.string.remote_command_verb_schedule_add,
        "schedule remove" to R.string.remote_command_verb_schedule_remove,
        RemoteCommandLogEntry.VERB_NEW_DEVICE_INHERITED to R.string.external_control_new_devices,
    )

    private val ARG_LABEL_RES: Map<String, Int> = mapOf(
        "delay-seconds" to R.string.remote_command_arg_delay_seconds,
        "delaySeconds" to R.string.remote_command_arg_delay_seconds,
        "command" to R.string.remote_command_arg_command,
        "timeout" to R.string.remote_command_arg_timeout,
        "stream" to R.string.remote_command_arg_stream,
        "level" to R.string.remote_command_arg_level,
        "delta" to R.string.remote_command_arg_delta,
        "mute" to R.string.remote_command_arg_mute,
        "action" to R.string.remote_command_arg_action,
        "enabled" to R.string.remote_command_arg_enabled,
        "minutes" to R.string.remote_command_arg_minutes,
        "title" to R.string.remote_command_arg_title,
        "text" to R.string.remote_command_arg_text,
        "sound" to R.string.remote_command_arg_sound,
        "seconds" to R.string.remote_command_arg_seconds,
        "stop" to R.string.remote_command_arg_stop,
        "folder" to R.string.remote_command_arg_folder,
        "path" to R.string.remote_command_arg_path,
        "for" to R.string.remote_command_arg_for,
        "target" to R.string.remote_command_arg_target,
        "name" to R.string.remote_command_arg_name,
        "id" to R.string.remote_command_arg_id,
        "url" to R.string.remote_command_arg_url,
        "mode" to R.string.remote_command_arg_mode,
        "page" to R.string.remote_command_arg_page,
        "all" to R.string.remote_command_arg_all,
        "wait" to R.string.remote_command_arg_wait,
        "stop-jobs" to R.string.remote_command_arg_stop_jobs,
        "json" to R.string.remote_command_arg_json,
        "result" to R.string.remote_command_arg_result,
    )

    fun line(
        context: Context,
        entry: RemoteCommandLogEntry,
        knownNames: Map<String, String> = emptyMap(),
        unknownDeviceFallback: String? = null,
    ): String {
        val time = AdapterFileInfoFormatter.formatTimestamp(context, entry.timeMillis)
        val outcome = context.getString(outcomeRes(entry.status, entry.reason))
        val rawName = resolveDeviceName(entry, knownNames, unknownDeviceFallback)
        val deviceName = BidiFormatter.getInstance().unicodeWrap(rawName)
        if (!entry.verified) {
            return context.getString(R.string.external_control_log_sealed_line, time, deviceName, outcome)
        }
        val verb = summary(context, entry.verb, context.getString(R.string.remote_control_log_verb_unknown))
        return context.getString(R.string.external_control_log_line, time, deviceName, verb, outcome)
    }

    private fun resolveDeviceName(
        entry: RemoteCommandLogEntry,
        knownNames: Map<String, String>,
        unknownDeviceFallback: String?,
    ): String {
        val fallback = unknownDeviceFallback?.takeIf { it.isNotBlank() }
        val explicit = entry.controllerName?.trim()?.takeIf { name ->
            name.isNotEmpty() && (fallback == null || name != entry.deviceId)
        }
        val mapped = knownNames[entry.deviceId]?.trim()?.takeIf { name ->
            name.isNotEmpty() && (fallback == null || name != entry.deviceId)
        }
        return explicit ?: mapped ?: fallback ?: entry.deviceId
    }

    fun summary(context: Context, verb: String?, fallback: String): String =
        (VERB_SUMMARY_RES[verb]?.let(context::getString) ?: fallback).trimEnd('.')

    /** Short localized label for a remote verb argument; avoids overflowing single-line hints with manifest prose. */
    fun argLabel(context: Context, arg: RemoteTargetArg): String =
        ARG_LABEL_RES[arg.name]?.let(context::getString)
            ?: arg.title?.takeIf { it.isNotBlank() }
            ?: arg.description.takeIf { it.isNotBlank() && it.length <= MAX_FALLBACK_ARG_LEN }
            ?: arg.name

    private const val MAX_FALLBACK_ARG_LEN = 48

    /** One line of the controller's sent record: the T5 line shape with the target's name (WINDOW.md C3). */
    fun sentLine(context: Context, command: RemoteSentCommand): String {
        val time = AdapterFileInfoFormatter.formatTimestamp(context, command.timeMillis)
        val verb = if (command.verb == VERB_COMMANDS) {
            context.getString(R.string.external_control_c2)
        } else {
            summary(context, command.verb, command.summary.ifEmpty { command.verb })
        }
        val outcome = if (command.status == RemoteSentCommand.STATUS_PENDING) {
            RemoteDeviceWords.waiting(context, command.transport)
        } else {
            context.getString(outcomeRes(command.status, command.reason))
        }
        return context.getString(
            R.string.external_control_log_line,
            time,
            BidiFormatter.getInstance().unicodeWrap(command.targetName),
            verb,
            outcome,
        )
    }

    /** The outcome word of a log line; the controller's own pending and `timeout` and a cancelled countdown first. */
    @StringRes
    fun outcomeRes(status: String, reason: String?): Int = when {
        status == RemoteSentCommand.STATUS_PENDING -> R.string.external_control_waiting
        reason == RemoteSentCommand.REASON_TIMEOUT -> R.string.external_control_outcome_timeout
        reason == REASON_POWER_CANCELLED -> R.string.external_control_outcome_power_cancelled
        reason == DeviceQuestionManager.REASON_NO_REPLY -> R.string.external_control_outcome_no_reply
        reason == DeviceQuestionManager.REASON_ASK_WITHDRAWN -> R.string.external_control_outcome_ask_withdrawn
        reason == RemoteCommandLogEntry.REASON_PROMPT_NOT_SHOWN -> R.string.external_control_outcome_prompt_not_shown
        reason == RemoteSentCommand.REASON_PROPOSAL_QUEUED -> R.string.external_control_outcome_proposal_queued
        reason == RemoteSentCommand.REASON_PROPOSAL_DUPLICATE -> R.string.external_control_outcome_proposal_duplicate
        reason == RemoteSentCommand.REASON_PROPOSAL_ALREADY_SHARED ->
            R.string.external_control_outcome_proposal_already_shared
        reason == RemoteSentCommand.REASON_PROPOSAL_FULL -> R.string.external_control_outcome_proposal_full
        reason == RemoteCommandLogEntry.REASON_INHERITED_SAFE -> R.string.external_control_sum_safe
        reason == RemoteCommandLogEntry.REASON_INHERITED_ALL -> R.string.external_control_sum_all
        reason == RemoteCommandLogEntry.REASON_INHERITED_CUSTOM -> R.string.external_control_sum_custom
        else -> statusRes(status, reason)
    }

    @StringRes
    private fun statusRes(status: String, reason: String?): Int = when (status) {
        RemoteCommandLogEntry.STATUS_SEALED_FAILED -> R.string.external_control_outcome_sealed_failed
        RemoteCommandAnswer.STATUS_DONE -> R.string.external_control_outcome_done
        RemoteCommandAnswer.STATUS_ACCEPTED -> R.string.external_control_outcome_accepted
        RemoteCommandAnswer.STATUS_BUSY -> R.string.external_control_outcome_busy
        RemoteCommandAnswer.STATUS_FAILED -> R.string.external_control_outcome_failed
        else -> when (reason) {
            RemoteCommandAnswer.REASON_NOT_PERMITTED -> R.string.external_control_outcome_not_permitted
            RemoteCommandAnswer.REASON_DECLINED -> R.string.external_control_outcome_declined
            RemoteCommandAnswer.REASON_EXPIRED -> R.string.external_control_outcome_expired
            RemoteCommandAnswer.REASON_UNKNOWN_VERB -> R.string.external_control_outcome_unknown_verb
            RemoteCommandAnswer.REASON_BAD_ARGUMENT -> R.string.external_control_outcome_bad_argument
            else -> R.string.remote_control_outcome_refused
        }
    }
}
