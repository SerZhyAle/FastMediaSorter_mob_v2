package com.sza.fastmediasorter.ui.remotecontrol

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.JsonObject
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.controller.DriveCommandSendManager
import com.sza.fastmediasorter.domain.remotecontrol.controller.ObserveSentCommandsUseCase
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteCommandOrder
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteCommandRequestCodec
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteManifestParser
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteSendOutcome
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteSentCommand
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTargetVerb
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import com.sza.fastmediasorter.domain.remotecontrol.controller.SendRemoteCommandUseCase
import com.sza.fastmediasorter.ui.remotecontrol.helpers.ExternalControlDirectory
import com.sza.fastmediasorter.ui.remotecontrol.helpers.ExternalControlDirectoryManager
import com.sza.fastmediasorter.ui.remotecontrol.helpers.RemoteControlTarget
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** The verbs of one target as its `commands` answer listed them; [failure] is why the last asking gave none. */
internal data class TargetVerbList(
    val loading: Boolean = false,
    val verbs: List<RemoteTargetVerb> = emptyList(),
    val failure: RemoteSendOutcome? = null,
)

internal data class TargetVerbKey(val deviceId: String, val verb: String)

/** One verb of one target: waiting over [transport], or how its last request ended. */
internal data class TargetVerbRun(
    val waiting: Boolean = false,
    val outcome: RemoteSendOutcome? = null,
    val transport: RemoteTransport = RemoteTransport.SERVER,
    val driveWaitMinutes: Long = DriveCommandSendManager.WAIT_MINUTES,
)

internal data class ControllerSession(
    val pickedId: String? = null,
    val lists: Map<String, TargetVerbList> = emptyMap(),
    val runs: Map<TargetVerbKey, TargetVerbRun> = emptyMap(),
    /** The last `status` answer per device, shown in its row (WINDOW.md C1). */
    val statusAnswers: Map<String, RemoteSendOutcome.Answered> = emptyMap(),
)

internal data class ExternalControlTargetsState(
    val directory: ExternalControlDirectory = ExternalControlDirectory(),
    val sent: List<RemoteSentCommand> = emptyList(),
    val session: ControllerSession = ControllerSession(),
)

/** The controller sections C1 to C3 of the External control window (REMOTE-CONTROL rule 14). */
@HiltViewModel
internal class ExternalControlTargetsViewModel @Inject constructor(
    directoryManager: ExternalControlDirectoryManager,
    observeSent: ObserveSentCommandsUseCase,
    private val sendCommand: SendRemoteCommandUseCase,
) : ViewModel() {
    private val session = MutableStateFlow(ControllerSession())
    private val typed = HashMap<Pair<TargetVerbKey, String>, String>()

    val state = combine(directoryManager.observeTargets(), observeSent(), session, ::ExternalControlTargetsState)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), ExternalControlTargetsState())

    /** The list is asked once per device while the window lives; a failed asking is asked again on the next pick. */
    fun pick(target: RemoteControlTarget) {
        val id = target.device.deviceId
        session.update { it.copy(pickedId = id) }
        val held = session.value.lists[id]
        if (held == null || held.failure != null) askVerbs(target)
    }

    fun typedValue(key: TargetVerbKey, arg: String): String? = typed[key to arg]

    fun type(key: TargetVerbKey, arg: String, value: String) {
        typed[key to arg] = value
    }

    fun send(target: RemoteControlTarget, verb: RemoteTargetVerb, args: JsonObject) {
        val key = TargetVerbKey(target.device.deviceId, verb.name)
        if (session.value.runs[key]?.waiting == true) return
        val extraWait = if (verb.riskClass == RemoteRiskClass.DEVICE_POWER) {
            RemoteCommandRequestCodec.powerEffectiveWaitSeconds(args)
        } else {
            0L
        }
        val waitMinutes = DriveCommandSendManager.waitMinutes(extraWait)
        setRun(key, TargetVerbRun(waiting = true, transport = target.transport, driveWaitMinutes = waitMinutes))
        viewModelScope.launch {
            val outcome = sendCommand(order(target, verb, args)).await()
            setRun(key, TargetVerbRun(outcome = outcome, transport = target.transport, driveWaitMinutes = waitMinutes))
            keep(key, outcome)
        }
    }

    private fun askVerbs(target: RemoteControlTarget) {
        val id = target.device.deviceId
        setList(id, TargetVerbList(loading = true))
        viewModelScope.launch {
            val asking = commandsOrder(target)
            setList(id, listFrom(sendCommand(asking).await()))
        }
    }

    private fun keep(key: TargetVerbKey, outcome: RemoteSendOutcome) {
        val answered = outcome as? RemoteSendOutcome.Answered ?: return
        when (key.verb) {
            VERB_STATUS -> session.update { it.copy(statusAnswers = it.statusAnswers + (key.deviceId to answered)) }
            VERB_COMMANDS -> if (answered.status == RemoteCommandAnswer.STATUS_DONE) {
                // The list is the answer of `commands`: it refreshes the rows instead of being printed under one.
                setRun(key, TargetVerbRun(outcome = answered.copy(data = null)))
                setList(key.deviceId, listFrom(answered))
            }
        }
    }

    private fun listFrom(outcome: RemoteSendOutcome): TargetVerbList {
        val answered = outcome as? RemoteSendOutcome.Answered
        return if (answered?.status == RemoteCommandAnswer.STATUS_DONE) {
            TargetVerbList(verbs = RemoteManifestParser.parse(answered.data))
        } else {
            TargetVerbList(failure = outcome)
        }
    }

    private fun order(target: RemoteControlTarget, verb: RemoteTargetVerb, args: JsonObject) =
        RemoteCommandOrder(
            entryIdentity = target.entryIdentity,
            targetDeviceId = target.device.deviceId,
            targetKem = target.device.e2eKem,
            targetName = target.device.deviceName,
            verb = verb.name,
            summary = verb.summary,
            args = args,
            verbTimeoutMs = verb.timeoutMs,
            transport = target.transport,
            riskClass = verb.riskClass,
        )

    private fun commandsOrder(target: RemoteControlTarget) =
        RemoteCommandOrder(
            entryIdentity = target.entryIdentity,
            targetDeviceId = target.device.deviceId,
            targetKem = target.device.e2eKem,
            targetName = target.device.deviceName,
            verb = VERB_COMMANDS,
            summary = "",
            args = JsonObject(),
            verbTimeoutMs = RemoteManifestParser.DEFAULT_TIMEOUT_MS,
            transport = target.transport,
            riskClass = RemoteRiskClass.SAFE,
        )

    private fun setList(deviceId: String, list: TargetVerbList) =
        session.update { it.copy(lists = it.lists + (deviceId to list)) }

    private fun setRun(key: TargetVerbKey, run: TargetVerbRun) {
        session.update { it.copy(runs = it.runs + (key to run)) }
    }

    companion object {
        const val VERB_COMMANDS = "commands"
        private const val VERB_STATUS = "status"
    }
}
