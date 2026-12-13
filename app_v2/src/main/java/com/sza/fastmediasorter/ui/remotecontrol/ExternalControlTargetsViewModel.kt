package com.sza.fastmediasorter.ui.remotecontrol

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.JsonObject
import com.sza.fastmediasorter.domain.remotecontrol.ManageRemoteControlUseCase
import com.sza.fastmediasorter.domain.remotecontrol.RemoteAccessLevel
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbLocalization
import com.sza.fastmediasorter.domain.remotecontrol.controller.DriveCommandSendManager
import com.sza.fastmediasorter.domain.remotecontrol.controller.ObserveSentCommandsUseCase
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteCommandOrder
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteCommandRequestCodec
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteManifestParser
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteSendOutcome
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteSentCommand
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTargetManifest
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTargetVerb
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import com.sza.fastmediasorter.domain.remotecontrol.controller.SendRemoteCommandUseCase
import com.sza.fastmediasorter.ui.remotecontrol.helpers.ControlPanelGroupId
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
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject

/** The verbs of one target as its `commands` answer listed them; [failure] is why the last asking gave none. */
internal data class TargetVerbList(
    val loading: Boolean = false,
    val verbs: List<RemoteTargetVerb> = emptyList(),
    val failure: RemoteSendOutcome? = null,
    val cliVersion: String? = null,
    val langTag: String? = null,
    val supportsLang: Boolean = false,
)

internal data class TargetVerbKey(val deviceId: String, val verb: String)

internal data class GroupRunKey(val deviceId: String, val groupId: ControlPanelGroupId)

/** One command or group run on a target: waiting over [transport], or how its last request ended. */
internal data class TargetVerbRun(
    val verbName: String = "",
    val waiting: Boolean = false,
    val outcome: RemoteSendOutcome? = null,
    val transport: RemoteTransport = RemoteTransport.SERVER,
    val driveWaitMinutes: Long = DriveCommandSendManager.WAIT_MINUTES,
)

internal data class ControllerSession(
    val pickedId: String? = null,
    val lists: Map<String, TargetVerbList> = emptyMap(),
    val groupRuns: Map<GroupRunKey, TargetVerbRun> = emptyMap(),
    val listAnswers: Map<GroupRunKey, RemoteSendOutcome.Answered> = emptyMap(),
    val statusAnswers: Map<String, RemoteSendOutcome.Answered> = emptyMap(),
    val exchangeStatusAnswers: Map<String, RemoteSendOutcome.Answered> = emptyMap(),
    val deviceStatusAnswers: Map<String, RemoteSendOutcome.Answered> = emptyMap(),
    val volumeAnswers: Map<String, RemoteSendOutcome.Answered> = emptyMap(),
    val activePowerTargets: Set<String> = emptySet(),
)

internal data class ExternalControlTargetsState(
    val directory: ExternalControlDirectory = ExternalControlDirectory(),
    val sent: List<RemoteSentCommand> = emptyList(),
    val session: ControllerSession = ControllerSession(),
    val lastPickedTargetId: String? = null,
)

/** The controller sections C1 to C3 of the External control window (REMOTE-CONTROL rule 14). */
@HiltViewModel
internal class ExternalControlTargetsViewModel @Inject constructor(
    directoryManager: ExternalControlDirectoryManager,
    observeSent: ObserveSentCommandsUseCase,
    private val sendCommand: SendRemoteCommandUseCase,
    private val manage: ManageRemoteControlUseCase,
) : ViewModel() {
    private data class ManifestCacheKey(val deviceId: String, val cliVersion: String?, val lang: String)

    private val session = MutableStateFlow(ControllerSession())
    private val typed = HashMap<Pair<TargetVerbKey, String>, String>()
    private val manifestCache = HashMap<ManifestCacheKey, RemoteTargetManifest>()
    private val refreshingTargets = HashSet<String>()

    val state = combine(
        directoryManager.observeTargets(),
        observeSent(),
        session,
        manage.lastPickedTargetId,
        ::ExternalControlTargetsState,
    ).stateIn(viewModelScope, SharingStarted.WhileSubscribed(), ExternalControlTargetsState())

    /** Picks [target], persists the pick, and loads or refreshes its manifest in [langTag]. */
    fun pick(target: RemoteControlTarget, langTag: String, persistPick: Boolean = true) {
        val id = target.device.deviceId
        val normalizedLang = RemoteVerbLocalization.normalizeLang(langTag)
        val switched = session.value.pickedId != id
        session.update { it.copy(pickedId = id) }
        if (persistPick) savePickedTarget(id)
        val held = session.value.lists[id]
        if (shouldReloadManifest(held, switched, normalizedLang)) {
            askVerbs(target, normalizedLang, silent = held != null && held.verbs.isNotEmpty())
        }
    }

    private fun shouldReloadManifest(
        held: TargetVerbList?,
        switched: Boolean,
        lang: String,
    ): Boolean = held == null || held.failure != null || switched || held.langTag != lang

    /** Silently refreshes `commands` for [target] so `remote.access` updates without clearing current buttons. */
    fun refreshTarget(target: RemoteControlTarget, langTag: String) {
        val id = target.device.deviceId
        val normalizedLang = RemoteVerbLocalization.normalizeLang(langTag)
        val held = session.value.lists[id]
        askVerbs(target, normalizedLang, silent = held != null && held.verbs.isNotEmpty())
    }

    fun typedValue(key: TargetVerbKey, arg: String): String? = typed[key to arg]

    fun type(key: TargetVerbKey, arg: String, value: String) {
        typed[key to arg] = value
    }

    fun send(
        target: RemoteControlTarget,
        verb: RemoteTargetVerb,
        args: JsonObject,
        groupId: ControlPanelGroupId,
        langTag: String,
    ) {
        val deviceId = target.device.deviceId
        val groupKey = GroupRunKey(deviceId, groupId)
        if (session.value.groupRuns[groupKey]?.waiting == true) return
        val extraWait = if (verb.riskClass == RemoteRiskClass.DEVICE_POWER) {
            RemoteCommandRequestCodec.powerEffectiveWaitSeconds(args)
        } else {
            0L
        }
        val waitMinutes = DriveCommandSendManager.waitMinutes(extraWait)
        setGroupRun(
            groupKey,
            TargetVerbRun(
                verbName = verb.name,
                waiting = true,
                transport = target.transport,
                driveWaitMinutes = waitMinutes,
            ),
        )
        if (verb.riskClass == RemoteRiskClass.DEVICE_POWER) {
            session.update { it.copy(activePowerTargets = it.activePowerTargets + deviceId) }
        }
        viewModelScope.launch {
            val outcome = sendCommand(order(target, verb, args, recordInSentLog = true)).await()
            if (verb.riskClass == RemoteRiskClass.DEVICE_POWER) {
                session.update { it.copy(activePowerTargets = it.activePowerTargets - deviceId) }
            }
            setGroupRun(
                groupKey,
                TargetVerbRun(
                    verbName = verb.name,
                    outcome = outcome,
                    transport = target.transport,
                    driveWaitMinutes = waitMinutes,
                ),
            )
            handleCommandOutcome(target, verb, groupKey, outcome, langTag)
        }
    }

    private fun savePickedTarget(deviceId: String) {
        viewModelScope.launch {
            try {
                manage.setLastPickedTargetId(deviceId)
            } catch (error: IOException) {
                Timber.w(error, "Could not save last picked target")
            }
        }
    }

    private fun askVerbs(target: RemoteControlTarget, lang: String, silent: Boolean) {
        val id = target.device.deviceId
        if (!refreshingTargets.add(id)) return
        if (!silent) setList(id, TargetVerbList(loading = true))
        viewModelScope.launch {
            try {
                val baseOutcome = sendCommand(commandsOrder(target, lang = null)).await()
                val baseAnswered = baseOutcome as? RemoteSendOutcome.Answered
                if (baseAnswered?.status != RemoteCommandAnswer.STATUS_DONE) {
                    if (!silent || session.value.lists[id]?.verbs.isNullOrEmpty()) {
                        setList(id, TargetVerbList(failure = baseOutcome))
                    }
                    return@launch
                }
                val baseManifest = RemoteManifestParser.parseManifest(baseAnswered.data)
                manifestCache[ManifestCacheKey(id, baseManifest.cliVersion, RemoteVerbLocalization.LANG_EN)] =
                    baseManifest
                val effectiveManifest = resolveLocalizedManifest(target, baseManifest, lang)
                setList(
                    id,
                    TargetVerbList(
                        verbs = effectiveManifest.verbs,
                        cliVersion = effectiveManifest.cliVersion,
                        langTag = lang,
                        supportsLang = effectiveManifest.supportsLang,
                    ),
                )
                probeStateVerbs(target, effectiveManifest.verbs)
            } finally {
                refreshingTargets.remove(id)
            }
        }
    }

    private suspend fun resolveLocalizedManifest(
        target: RemoteControlTarget,
        baseManifest: RemoteTargetManifest,
        lang: String,
    ): RemoteTargetManifest {
        if (!baseManifest.supportsLang || lang == RemoteVerbLocalization.LANG_EN) return baseManifest
        val id = target.device.deviceId
        val cacheKey = ManifestCacheKey(id, baseManifest.cliVersion, lang)
        val outcome = sendCommand(commandsOrder(target, lang = lang)).await()
        val answered = outcome as? RemoteSendOutcome.Answered
        val localized = if (answered?.status == RemoteCommandAnswer.STATUS_DONE) {
            RemoteManifestParser.parseManifest(answered.data).also { manifestCache[cacheKey] = it }
        } else {
            null
        }
        return localized ?: manifestCache[cacheKey] ?: baseManifest
    }

    private fun probeStateVerbs(target: RemoteControlTarget, verbs: List<RemoteTargetVerb>) {
        if (target.transport != RemoteTransport.SERVER) return
        val byName = verbs.associateBy(RemoteTargetVerb::name)
        STATE_PROBE_VERBS.forEach { verbName ->
            val verb = byName[verbName] ?: return@forEach
            if (verb.access == RemoteAccessLevel.NO_ACCESS) return@forEach
            probeSingleVerb(target, verb)
        }
    }

    private fun probeSingleVerb(target: RemoteControlTarget, verb: RemoteTargetVerb) {
        val deviceId = target.device.deviceId
        viewModelScope.launch {
            val outcome = sendCommand(order(target, verb, JsonObject(), recordInSentLog = false)).await()
            val answered = outcome as? RemoteSendOutcome.Answered ?: return@launch
            if (answered.status != RemoteCommandAnswer.STATUS_DONE) return@launch
            session.update { current ->
                when (verb.name) {
                    VERB_STATUS -> current.copy(statusAnswers = current.statusAnswers + (deviceId to answered))
                    VERB_EXCHANGE_STATUS -> current.copy(
                        exchangeStatusAnswers = current.exchangeStatusAnswers + (deviceId to answered),
                    )
                    VERB_DEVICE_STATUS -> current.copy(
                        deviceStatusAnswers = current.deviceStatusAnswers + (deviceId to answered),
                    )
                    VERB_DEVICE_VOLUME_GET -> current.copy(
                        volumeAnswers = current.volumeAnswers + (deviceId to answered),
                    )
                    else -> current
                }
            }
        }
    }

    private fun handleCommandOutcome(
        target: RemoteControlTarget,
        verb: RemoteTargetVerb,
        groupKey: GroupRunKey,
        outcome: RemoteSendOutcome,
        langTag: String,
    ) {
        val answered = outcome as? RemoteSendOutcome.Answered ?: return
        val deviceId = target.device.deviceId
        if (answered.reason == RemoteCommandAnswer.REASON_NOT_PERMITTED) {
            refreshTarget(target, langTag)
        } else if (answered.status == RemoteCommandAnswer.STATUS_DONE ||
            answered.status == RemoteCommandAnswer.STATUS_ACCEPTED
        ) {
            applySuccessOutcome(target, verb, groupKey, answered, deviceId)
        }
    }

    private fun applySuccessOutcome(
        target: RemoteControlTarget,
        verb: RemoteTargetVerb,
        groupKey: GroupRunKey,
        answered: RemoteSendOutcome.Answered,
        deviceId: String,
    ) {
        when (verb.name) {
            VERB_DEVICE_POWER_CANCEL -> if (answered.data?.get(KEY_CANCELLED)?.asBoolean == true) {
                session.update { it.copy(activePowerTargets = it.activePowerTargets - deviceId) }
            }
            VERB_DEVICE_VOLUME_SET -> session.update {
                it.copy(volumeAnswers = it.volumeAnswers + (deviceId to answered))
            }
            VERB_BROADCAST_LIST, VERB_SHARE_LIST, VERB_SCHEDULE_LIST -> session.update {
                it.copy(listAnswers = it.listAnswers + (groupKey to answered))
            }
            VERB_BROADCAST_STOP -> refreshListAfterMutation(target, groupKey, VERB_BROADCAST_LIST)
            VERB_SHARE_REMOVE -> refreshListAfterMutation(target, groupKey, VERB_SHARE_LIST)
            VERB_SCHEDULE_REMOVE -> refreshListAfterMutation(target, groupKey, VERB_SCHEDULE_LIST)
        }
    }

    private fun refreshListAfterMutation(
        target: RemoteControlTarget,
        groupKey: GroupRunKey,
        listVerbName: String,
    ) {
        val listVerb = session.value.lists[target.device.deviceId]?.verbs
            ?.firstOrNull { it.name == listVerbName } ?: return
        if (listVerb.access == RemoteAccessLevel.NO_ACCESS) return
        viewModelScope.launch {
            val outcome = sendCommand(order(target, listVerb, JsonObject(), recordInSentLog = false)).await()
            val answered = outcome as? RemoteSendOutcome.Answered ?: return@launch
            if (answered.status == RemoteCommandAnswer.STATUS_DONE) {
                session.update { it.copy(listAnswers = it.listAnswers + (groupKey to answered)) }
            }
        }
    }

    private fun order(
        target: RemoteControlTarget,
        verb: RemoteTargetVerb,
        args: JsonObject,
        recordInSentLog: Boolean,
    ) = RemoteCommandOrder(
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
        recordInSentLog = recordInSentLog,
    )

    private fun commandsOrder(target: RemoteControlTarget, lang: String?) = RemoteCommandOrder(
        entryIdentity = target.entryIdentity,
        targetDeviceId = target.device.deviceId,
        targetKem = target.device.e2eKem,
        targetName = target.device.deviceName,
        verb = VERB_COMMANDS,
        summary = "",
        args = JsonObject().apply { if (!lang.isNullOrBlank()) addProperty(ARG_LANG, lang) },
        verbTimeoutMs = RemoteManifestParser.DEFAULT_TIMEOUT_MS,
        transport = target.transport,
        riskClass = RemoteRiskClass.SAFE,
        recordInSentLog = false,
    )

    private fun setList(deviceId: String, list: TargetVerbList) =
        session.update { it.copy(lists = it.lists + (deviceId to list)) }

    private fun setGroupRun(key: GroupRunKey, run: TargetVerbRun) {
        session.update { it.copy(groupRuns = it.groupRuns + (key to run)) }
    }

    companion object {
        const val VERB_COMMANDS = "commands"
        private const val ARG_LANG = "lang"
        private const val VERB_STATUS = "status"
        private const val VERB_EXCHANGE_STATUS = "exchange status"
        private const val VERB_DEVICE_STATUS = "device status"
        private const val VERB_DEVICE_VOLUME_GET = "device volume-get"
        private const val VERB_DEVICE_VOLUME_SET = "device volume-set"
        private const val VERB_DEVICE_POWER_CANCEL = "device power-cancel"
        private const val VERB_BROADCAST_LIST = "broadcast list"
        private const val VERB_BROADCAST_STOP = "broadcast stop"
        private const val VERB_SHARE_LIST = "share list"
        private const val VERB_SHARE_REMOVE = "share remove"
        private const val VERB_SCHEDULE_LIST = "schedule list"
        private const val VERB_SCHEDULE_REMOVE = "schedule remove"
        private const val KEY_CANCELLED = "cancelled"

        private val STATE_PROBE_VERBS = listOf(
            VERB_STATUS,
            VERB_EXCHANGE_STATUS,
            VERB_DEVICE_STATUS,
            VERB_DEVICE_VOLUME_GET,
        )
    }
}
