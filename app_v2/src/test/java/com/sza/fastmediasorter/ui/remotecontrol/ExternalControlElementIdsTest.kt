package com.sza.fastmediasorter.ui.remotecontrol

import com.sza.fastmediasorter.domain.remotecontrol.RemoteAccessLevel
import com.sza.fastmediasorter.domain.remotecontrol.RemoteBulkAction
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandTableRow
import com.sza.fastmediasorter.domain.remotecontrol.RemoteConfirm
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import com.sza.fastmediasorter.ui.remotecontrol.helpers.ControlPanelGroupId
import com.sza.fastmediasorter.ui.remotecontrol.helpers.ExternalControlElementIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** REMOTE-CONTROL WINDOW.md section 3: the examples of the id table, spelled as the contract spells them. */
class ExternalControlElementIdsTest {

    @Test
    fun `access table ids match the contract examples`() {
        val volume = row("device volume-set")
        val basics = row("commands", isBasics = true)

        assertEquals("device.1", ExternalControlElementIds.device(0))
        assertEquals("row.device-volume-set", ExternalControlElementIds.row(volume))
        assertEquals("row.row-basics", ExternalControlElementIds.row(basics))
        assertEquals("cell.device-volume-set.ask", ExternalControlElementIds.cell(volume, RemoteAccessLevel.ASK))
        assertEquals("cell.row-basics.always", ExternalControlElementIds.cell(basics, RemoteAccessLevel.ALWAYS))
        assertEquals(
            "cell.class-device-power.none",
            ExternalControlElementIds.classCell(RemoteRiskClass.DEVICE_POWER, RemoteAccessLevel.NO_ACCESS),
        )
        assertEquals("class-runs-code", ExternalControlElementIds.classHeading(RemoteRiskClass.RUNS_CODE))
    }

    @Test
    fun `command panel ids match the contract examples`() {
        assertEquals("do.device-lock", ExternalControlElementIds.command("device lock"))
        assertEquals("do.device-volume-set", ExternalControlElementIds.command("device volume-set"))
        assertEquals(
            "do.device-media-control.next",
            ExternalControlElementIds.commandValue("device media-control", "next"),
        )
        assertEquals("do.broadcast-stop.1", ExternalControlElementIds.commandRow("broadcast stop", 0))
        assertEquals("arg.device-notify.text", ExternalControlElementIds.argument("device notify", "text"))
        assertEquals("answer.device-notify", ExternalControlElementIds.answer("device notify"))
        assertEquals("waiting", ExternalControlElementIds.waiting(RemoteTransport.SERVER))
        assertEquals("waiting-gd", ExternalControlElementIds.waiting(RemoteTransport.VIA_GD))
    }

    @Test
    fun `bulk, group and send words use the keys of section 6`() {
        assertEquals(
            listOf("bulk-none", "bulk-safe", "bulk-ask", "bulk-always", "bulk-copy", "bulk-all-to-all"),
            RemoteBulkAction.entries.map(ExternalControlElementIds::bulk),
        )
        assertEquals("new-devices", ExternalControlElementIds.NEW_DEVICES)
        assertEquals("bulk-all-to-all", ExternalControlElementIds.BULK_ALL_TO_ALL)
        assertEquals("bulk-all-to-all-body", ExternalControlElementIds.BULK_ALL_TO_ALL_BODY)
        assertEquals("g-sound", ExternalControlElementIds.group(ControlPanelGroupId.SOUND))
        assertNull(
            "the target names its own program group, so no word key fits it",
            ExternalControlElementIds.group(ControlPanelGroupId.PROGRAM),
        )
        assertEquals(
            listOf(
                "class-safe",
                "class-reads-user-data",
                "class-writes-user-data",
                "send-class-leaves-machine",
                "send-class-device-power",
                "send-class-runs-code",
            ),
            RemoteRiskClass.entries.map(ExternalControlElementIds::sendClass),
        )
    }

    @Test
    fun `the window opens by the action the contract pointer names`() {
        assertEquals(
            "com.sza.fastmediasorter.action.OPEN_EXTERNAL_CONTROL",
            ExternalControlActivity.ACTION_OPEN_EXTERNAL_CONTROL,
        )
    }

    private fun row(verb: String, isBasics: Boolean = false): RemoteCommandTableRow {
        val spec = RemoteVerbSpec(
            name = verb,
            summary = verb,
            riskClass = RemoteRiskClass.SAFE,
            confirm = RemoteConfirm.GRANT,
        )
        return RemoteCommandTableRow(
            id = verb,
            riskClass = spec.riskClass,
            verbNames = listOf(verb),
            confirmDevice = false,
            isBasics = isBasics,
            primarySpec = spec,
        )
    }
}
