package com.sza.fastmediasorter.domain.remotecontrol

import com.google.gson.GsonBuilder
import com.sza.fastmediasorter.domain.remotecontrol.verbs.CommandsRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DeviceAskCancelRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DeviceAskRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DeviceBrightnessRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DeviceDndRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DeviceFlashlightRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DeviceKeepAwakeRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DeviceMediaControlRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DeviceNotifyRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DevicePowerCancelRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DeviceRingRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DeviceScreenshotRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DeviceStatusRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DeviceVolumeGetRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DeviceVolumeSetRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.ExchangeStatusRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.PlaybackNextRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.PlaybackPlayPauseRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.PlaybackPreviousRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.PlaybackStartRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.PlaybackStopRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.QuitRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.ResourceListRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.ScheduleAddRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.ScheduleHistoryRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.ScheduleListRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.ScheduleRemoveRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.ScheduleRunRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.ShareAddRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.ShareListRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.ShareRemoveRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.StatusRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.VersionRemoteVerb

/**
 * Producer of `docs/cli-commands.json` (REMOTE-CONTROL rule 6): the remote verbs of every flavor in one manifest.
 * The verbs bound in flavor source sets are declared here as data, so the file does not depend on the flavor
 * the unit test happens to run under; [RemoteVerbManifestTest] fails when the committed file drifts.
 */
object RemoteVerbManifestGenerator {

    private val castStop = RemoteVerbSpec(
        name = "cast-stop",
        summary = "Stop casting from this phone to a screen; done also when nothing is cast.",
        riskClass = RemoteRiskClass.SAFE,
        confirm = RemoteConfirm.GRANT,
    )

    private val broadcastStop = RemoteVerbSpec(
        name = "broadcast-stop",
        summary = "End the live broadcast of this phone; done also when nothing is on air.",
        riskClass = RemoteRiskClass.SAFE,
        confirm = RemoteConfirm.GRANT,
    )

    private val broadcastStart = RemoteVerbSpec(
        name = "broadcast-start",
        summary = "Start the prepared broadcast of this phone after the person on the phone confirms it.",
        riskClass = RemoteRiskClass.LEAVES_MACHINE,
        confirm = RemoteConfirm.DEVICE,
        args = listOf(
            RemoteVerbArg(
                name = "mode",
                kind = RemoteArgKind.ENUM,
                description = "what the broadcast sends",
                required = true,
                values = listOf("audio", "video-audio", "video"),
            ),
        ),
        idempotent = false,
    )

    private val broadcastList = RemoteVerbSpec(
        name = "broadcast list",
        summary = "List active broadcasts running from this phone.",
        riskClass = RemoteRiskClass.SAFE,
        confirm = RemoteConfirm.GRANT,
        returns = listOf(
            RemoteVerbReturn("count", RemoteArgKind.INT, "number of active broadcasts"),
            RemoteVerbReturn("broadcasts", RemoteArgKind.STRING, "JSON array of active broadcasts"),
        ),
        since = RemoteVerbManifest.SINCE_EXCHANGE_VERBS,
    )

    private val broadcastStopById = RemoteVerbSpec(
        name = "broadcast stop",
        summary = "Stop the live broadcast of this phone, optionally matching a broadcast id.",
        riskClass = RemoteRiskClass.SAFE,
        confirm = RemoteConfirm.GRANT,
        args = listOf(
            RemoteVerbArg(
                name = "id",
                kind = RemoteArgKind.STRING,
                description = "broadcast id to stop; omit to stop the active broadcast",
                required = false,
            ),
        ),
        returns = listOf(
            RemoteVerbReturn("stopped", RemoteArgKind.BOOL, "whether a live broadcast was stopped"),
        ),
        exitCodes = listOf(
            RemoteVerbExit(RemoteCommandAnswer.EXIT_OK, "done"),
            RemoteVerbExit(RemoteCommandAnswer.EXIT_NOT_READY, "no broadcast with that id is live"),
        ),
        since = RemoteVerbManifest.SINCE_EXCHANGE_VERBS,
    )

    val specs: List<RemoteVerbSpec> = listOf(
        CommandsRemoteVerb.SPEC,
        VersionRemoteVerb.SPEC,
        StatusRemoteVerb.SPEC,
        ExchangeStatusRemoteVerb.SPEC,
        QuitRemoteVerb.SPEC,
        PlaybackStopRemoteVerb.SPEC,
        PlaybackPlayPauseRemoteVerb.SPEC,
        PlaybackNextRemoteVerb.SPEC,
        PlaybackPreviousRemoteVerb.SPEC,
        PlaybackStartRemoteVerb.SPEC,
        castStop,
        broadcastStop,
        broadcastStart,
        broadcastList,
        broadcastStopById,
        ResourceListRemoteVerb.SPEC,
        ShareListRemoteVerb.SPEC,
        ShareAddRemoteVerb.SPEC,
        ShareRemoveRemoteVerb.SPEC,
        ScheduleListRemoteVerb.SPEC,
        ScheduleHistoryRemoteVerb.SPEC,
        ScheduleRunRemoteVerb.SPEC,
        ScheduleAddRemoteVerb.SPEC,
        ScheduleRemoveRemoteVerb.SPEC,
        DeviceStatusRemoteVerb.SPEC,
        DeviceVolumeGetRemoteVerb.SPEC,
        DeviceVolumeSetRemoteVerb.SPEC,
        DeviceMediaControlRemoteVerb.SPEC,
        DeviceKeepAwakeRemoteVerb.SPEC,
        DeviceBrightnessRemoteVerb.SPEC,
        DeviceDndRemoteVerb.SPEC,
        DeviceFlashlightRemoteVerb.SPEC,
        DeviceRingRemoteVerb.SPEC,
        DeviceScreenshotRemoteVerb.SPEC,
        DeviceNotifyRemoteVerb.SPEC,
        DevicePowerCancelRemoteVerb.SPEC,
        DeviceAskRemoteVerb.SPEC,
        DeviceAskCancelRemoteVerb.SPEC,
    )

    fun render(): String =
        GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(RemoteVerbManifest.render(specs)) + "\n"
}
