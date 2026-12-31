package com.sza.fastmediasorter.ui.remotecontrol.helpers

import com.sza.fastmediasorter.domain.remotecontrol.RemoteAccessLevel
import com.sza.fastmediasorter.domain.remotecontrol.RemoteBulkAction
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandTableRow
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport

/**
 * Element ids of the External control window (REMOTE-CONTROL 0.21, WINDOW.md section 3): the word key of section 6,
 * or a form made from a verb name. An id never holds a device name, an account, an address or a translated word,
 * because every build publishes it.
 */
internal object ExternalControlElementIds {
    const val NAME = "name"
    const val VIEW_CONTROL = "view-control"
    const val VIEW_THIS = "view-this"
    const val VIEW_STATE = "view-state"

    const val T1 = "t1"
    const val T2 = "t2"
    const val T3 = "t3"
    const val T4 = "t4"
    const val T5 = "t5"
    const val C1 = "c1"
    const val C2 = "c2"
    const val C3 = "c3"

    const val SWITCH = "switch"
    const val SWITCH_NOTE = "switch-note"
    const val STATE_OFF = "state-off"
    const val STATE_NO_SERVER = "state-no-server"
    const val STATE_NO_CHANNEL = "state-no-channel"
    const val STATE_SIGN_IN = "state-sign-in"
    const val STATE_OFFLINE = "state-offline"
    const val STATE_OFFLINE_CHANNEL = "state-offline-channel"
    const val STATE_READY = "state-ready"
    const val OPEN_EXCHANGE = "open-exchange"
    const val SIGN_IN = "sign-in"
    const val SAVE_FAILED = "save-failed"

    const val PROMPT_TITLE = "prompt-title"
    const val PROMPT_KIND = "prompt-kind"
    const val PROMPT_COUNTDOWN = "prompt-countdown"
    const val ALLOW = "allow"
    const val DECLINE = "decline"

    const val T3_OFF = "t3-off"
    const val T3_EMPTY = "t3-empty"
    const val T3_EMPTY_CHANNEL = "t3-empty-channel"
    const val T3_FOR = "t3-for"
    const val ALL_DEVICES = "all-devices"
    const val NEW_DEVICES = "new-devices"
    const val COL_COMMAND = "col-command"
    const val COL_NONE = "col-none"
    const val COL_ASK = "col-ask"
    const val COL_ALWAYS = "col-always"
    const val MIXED = "mixed"
    const val ASKS_HERE = "asks-here"
    const val BULK_DONE = "bulk-done"
    const val UNDO = "undo"

    const val ALWAYS_TITLE = "always-title"
    const val ALWAYS_BODY = "always-body"
    const val BULK_ALWAYS_BODY = "bulk-always-body"
    const val BULK_ALL_TO_ALL = "bulk-all-to-all"
    const val BULK_ALL_TO_ALL_BODY = "bulk-all-to-all-body"
    const val ALWAYS = "always"
    const val CANCEL = "cancel"

    const val T5_EMPTY = "t5-empty"
    const val ASK_LOCK_SCREEN = "ask-lock-screen"
    const val ASK_LOCK_SCREEN_NOTE = "ask-lock-screen-note"
    const val T5_ASKS = "t5-asks"
    const val T5_ASKS_EMPTY = "t5-asks-empty"
    const val OPEN_LOG = "open-log"
    const val C1_EMPTY = "c1-empty"
    const val C1_NO_ACCOUNT = "c1-no-account"
    const val C1_NO_ACCOUNT_CHANNEL = "c1-no-account-channel"
    const val C1_OPEN_EXCHANGE = "c1-open-exchange"
    const val C3_EMPTY = "c3-empty"

    const val MORE = "more"
    const val SEND = "send"
    const val SEND_TITLE_NAMED = "send-title-named"
    const val SEND_RESTART_AFTER_SIGN_IN = "send-restart-after-sign-in"
    const val NOT_ALLOWED_THERE = "not-allowed-there"

    /** The second control of `device volume-set`: its own button beside the slider. */
    const val VALUE_MUTE = "mute"

    private const val ROW_BASICS = "row-basics"

    /** A listed device of the T3 picker or of C1, [position] counted from zero in the order shown. */
    fun device(position: Int): String = "device.${position + 1}"

    fun row(row: RemoteCommandTableRow): String = "row.${rowKey(row)}"

    fun cell(row: RemoteCommandTableRow, level: RemoteAccessLevel): String = "cell.${rowKey(row)}.${levelKey(level)}"

    /** The heading of a class group in T4. */
    fun acceptedClass(riskClass: RemoteRiskClass): String = "accepted-class.${riskClass.wire}"

    /** The heading of a class group in T3; its three cells are [classCell]. */
    fun classHeading(riskClass: RemoteRiskClass): String = "class-${riskClass.wire}"

    fun classCell(riskClass: RemoteRiskClass, level: RemoteAccessLevel): String =
        "cell.${classHeading(riskClass)}.${levelKey(level)}"

    /** The one control of a command; a slider is the command that sets its value. */
    fun command(verbName: String): String = "do.${key(verbName)}"

    /** One of several buttons of a command. */
    fun commandValue(verbName: String, value: String): String = "${command(verbName)}.${key(value)}"

    /** A command on a row of a list, [position] counted from zero in the order shown. */
    fun commandRow(verbName: String, position: Int): String = "${command(verbName)}.${position + 1}"

    fun argument(verbName: String, argument: String): String = "arg.${key(verbName)}.${key(argument)}"

    fun answer(verbName: String): String = "answer.${key(verbName)}"

    fun waiting(transport: RemoteTransport): String = when (transport) {
        RemoteTransport.SERVER -> "waiting"
        RemoteTransport.VIA_GD -> "waiting-gd"
    }

    fun bulk(action: RemoteBulkAction): String = when (action) {
        RemoteBulkAction.NONE -> "bulk-none"
        RemoteBulkAction.SAFE -> "bulk-safe"
        RemoteBulkAction.ASK -> "bulk-ask"
        RemoteBulkAction.ALWAYS -> "bulk-always"
        RemoteBulkAction.COPY_TO_ALL -> "bulk-copy"
        RemoteBulkAction.ALL_TO_ALL -> BULK_ALL_TO_ALL
    }

    /** The heading of a C2 group. The target's own program names its group, so that one has no word key. */
    fun group(groupId: ControlPanelGroupId): String? = when (groupId) {
        ControlPanelGroupId.SOUND -> "g-sound"
        ControlPanelGroupId.SCREEN -> "g-screen"
        ControlPanelGroupId.POWER -> "g-power"
        ControlPanelGroupId.FIND -> "g-find"
        ControlPanelGroupId.PROGRAM -> null
        ControlPanelGroupId.BROADCASTS -> "g-broadcasts"
        ControlPanelGroupId.SHARES -> "g-shares"
        ControlPanelGroupId.SCHEDULE -> "g-schedule"
        ControlPanelGroupId.TERMINAL -> "g-terminal"
    }

    /** The class line of the question before a send: three classes have a controller wording of their own. */
    fun sendClass(riskClass: RemoteRiskClass): String = when (riskClass) {
        RemoteRiskClass.SAFE,
        RemoteRiskClass.READS_USER_DATA,
        RemoteRiskClass.WRITES_USER_DATA,
        -> classHeading(riskClass)
        RemoteRiskClass.LEAVES_MACHINE,
        RemoteRiskClass.DEVICE_POWER,
        RemoteRiskClass.RUNS_CODE,
        -> "send-${classHeading(riskClass)}"
    }

    private fun rowKey(row: RemoteCommandTableRow): String =
        if (row.isBasics) ROW_BASICS else key(row.primarySpec.name)

    private fun levelKey(level: RemoteAccessLevel): String = when (level) {
        RemoteAccessLevel.NO_ACCESS -> "none"
        RemoteAccessLevel.ASK -> "ask"
        RemoteAccessLevel.ALWAYS -> "always"
    }

    private fun key(name: String): String = name.trim().replace(' ', '-')
}
