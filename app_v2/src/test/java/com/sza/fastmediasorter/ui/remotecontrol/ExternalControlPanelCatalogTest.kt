package com.sza.fastmediasorter.ui.remotecontrol

import android.content.Context
import com.google.gson.JsonObject
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.remotecontrol.RemoteAccessLevel
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTargetArg
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTargetVerb
import com.sza.fastmediasorter.ui.remotecontrol.helpers.ControlPanelGroupId
import com.sza.fastmediasorter.ui.remotecontrol.helpers.ExternalControlPanelCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExternalControlPanelCatalogTest {

    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    @Test
    fun `buildPanel orders groups canonically, omits meta verbs, and hides row actions`() {
        val verbs = listOf(
            verb("commands"),
            verb("status"),
            verb("exchange status"),
            verb("device status"),
            verb("device volume-get"),
            verb("device exec", access = RemoteAccessLevel.NO_ACCESS),
            verb("schedule remove", access = RemoteAccessLevel.NO_ACCESS),
            verb("broadcast stop"),
            verb("broadcast list"),
            verb("device shutdown"),
            verb("device ring"),
            verb("device volume-set"),
            verb("device brightness-set"),
            verb("show"),
            verb("custom-legacy", summary = "Open gallery. Extra note."),
        )

        val panel = ExternalControlPanelCatalog.buildPanel(verbs, powerCountdownActive = false)

        assertEquals(
            listOf(
                ControlPanelGroupId.SOUND,
                ControlPanelGroupId.SCREEN,
                ControlPanelGroupId.POWER,
                ControlPanelGroupId.FIND,
                ControlPanelGroupId.PROGRAM,
                ControlPanelGroupId.BROADCASTS,
            ),
            panel.groups.map { it.id },
        )
        assertEquals(listOf("device exec", "schedule remove"), panel.notAllowed.map { it.name })
        val programNames = panel.groups.first { it.id == ControlPanelGroupId.PROGRAM }.verbs.map { it.name }
        assertEquals(listOf("show", "custom-legacy"), programNames)
    }

    @Test
    fun `power cancel appears first in g-power only while countdown is active`() {
        val verbs = listOf(verb("device lock"), verb("device power-cancel"))

        val inactive = ExternalControlPanelCatalog.buildPanel(verbs, powerCountdownActive = false)
        assertEquals(listOf("device lock"), inactive.groups.single().verbs.map { it.name })

        val active = ExternalControlPanelCatalog.buildPanel(verbs, powerCountdownActive = true)
        assertEquals(listOf("device power-cancel", "device lock"), active.groups.single().verbs.map { it.name })
    }

    @Test
    fun `captions prefer standardized words, then remoteTitle, then one-line summary without flag names`() {
        val standard = verb("device lock")
        val titled = verb(
            name = "playback-start",
            summary = "Open the stream.",
            remoteTitle = "Play stream or file",
            args = listOf(RemoteTargetArg("url", "string", required = true, null, emptyList(), "")),
        )
        val legacy = verb(name = "legacy-verb", summary = "First sentence here. Second sentence.")

        assertEquals("Lock", ExternalControlPanelCatalog.buttonCaption(context, standard))
        assertEquals("Play stream or file..", ExternalControlPanelCatalog.buttonCaption(context, titled))
        assertEquals("First sentence here", ExternalControlPanelCatalog.buttonCaption(context, legacy))
        assertFalse(ExternalControlPanelCatalog.buttonCaption(context, titled).contains("--"))
        assertTrue(
            ExternalControlPanelCatalog.groupHeading(context, ControlPanelGroupId.PROGRAM, "CyrFlip") == "CyrFlip",
        )
    }

    @Test
    fun `confirmLines names the target folder before the risk class for share add`() {
        val shareAdd = verb(
            name = "share add",
            risk = "leaves-machine",
        )
        val folder = """D:\ExchangeLab\share"""
        val args = JsonObject().apply { addProperty("folder", folder) }

        val lines = ExternalControlPanelCatalog.confirmLines(context, shareAdd, args)

        assertEquals(listOf(null, "send-class-leaves-machine"), lines.map { it.elementId })
        val text = lines.joinToString("\n") { it.text }
        val classLabel = context.getString(R.string.external_control_controller_class_leaves_machine)
        assertTrue("expected folder path in '$text'", text.contains(folder))
        assertTrue("expected class label in '$text'", text.contains(classLabel))
        assertTrue(
            "expected folder before risk class in '$text'",
            text.indexOf(folder) < text.indexOf(classLabel),
        )
    }

    @Test
    fun `confirmLines omits the folder line when the command has no folder argument`() {
        val restart = verb(
            name = "device restart",
            risk = "device-power",
            returns = RemoteTargetVerb.RETURNS_AFTER_SIGN_IN,
        )

        val lines = ExternalControlPanelCatalog.confirmLines(context, restart, JsonObject())
        val message = lines.joinToString("\n") { it.text }

        assertTrue(message.contains(context.getString(R.string.external_control_controller_class_device_power)))
        assertTrue(message.contains(context.getString(R.string.external_control_restart_returns_after_sign_in)))
        assertFalse(message.contains("Folder:"))
        assertEquals(
            listOf("send-class-device-power", "send-restart-after-sign-in"),
            lines.map { it.elementId },
        )
    }

    private fun verb(
        name: String,
        summary: String = name,
        risk: String = "safe",
        remoteTitle: String? = null,
        access: RemoteAccessLevel? = RemoteAccessLevel.ALWAYS,
        args: List<RemoteTargetArg> = emptyList(),
        returns: String? = null,
    ) = RemoteTargetVerb(
        name = name,
        summary = summary,
        risk = risk,
        args = args,
        timeoutMs = 5_000L,
        remoteTitle = remoteTitle,
        access = access,
        returns = returns,
    )
}
