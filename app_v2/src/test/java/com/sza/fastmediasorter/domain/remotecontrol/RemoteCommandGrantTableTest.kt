package com.sza.fastmediasorter.domain.remotecontrol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit coverage for REMOTE-CONTROL 0.19 rules 9-10 and WINDOW.md 0.19 cases R20, W5, and W11. */
class RemoteCommandGrantTableTest {

    private val commandsSpec = spec("commands", RemoteRiskClass.SAFE)
    private val versionSpec = spec("version", RemoteRiskClass.SAFE)
    private val statusSpec = spec("status", RemoteRiskClass.SAFE)
    private val exchangeStatusSpec = spec("exchange status", RemoteRiskClass.SAFE)
    private val pauseSpec = spec("playback-play-pause", RemoteRiskClass.SAFE)
    private val screenshotSpec = spec("device screenshot", RemoteRiskClass.READS_USER_DATA)
    private val resourceListSpec = spec("resource list", RemoteRiskClass.READS_USER_DATA)
    private val shareAddSpec = spec("share add", RemoteRiskClass.LEAVES_MACHINE, RemoteConfirm.DEVICE)
    private val broadcastStopSpec = spec("broadcast stop", RemoteRiskClass.SAFE)

    private val allSpecs = listOf(
        commandsSpec,
        versionSpec,
        statusSpec,
        exchangeStatusSpec,
        pauseSpec,
        screenshotSpec,
        resourceListSpec,
        shareAddSpec,
    )

    @Test
    fun `R20 per-command split inside one class resolves each verb independently`() {
        val grant = RemoteControllerGrant(
            deviceId = "d1",
            deviceName = "Laptop",
            verbs = mapOf(
                "device screenshot" to RemoteAccessLevel.ALWAYS,
                "resource list" to RemoteAccessLevel.NO_ACCESS,
            ),
        )

        assertEquals(RemoteAccessLevel.ALWAYS, grant.levelFor(screenshotSpec, allSpecs))
        assertEquals(RemoteAccessLevel.NO_ACCESS, grant.levelFor(resourceListSpec, allSpecs))
    }

    @Test
    fun `R20 v1 upgrade migration inherits class level caps confirm-device and widens nothing`() {
        val legacy = RemoteControllerGrant(
            deviceId = "d1",
            deviceName = "Laptop",
            classes = mapOf(
                RemoteRiskClass.SAFE to RemoteConsentMode.ALWAYS,
                RemoteRiskClass.READS_USER_DATA to RemoteConsentMode.ASK,
                RemoteRiskClass.LEAVES_MACHINE to RemoteConsentMode.ALWAYS,
            ),
        )

        val migrated = RemoteCommandGrantTable.migrateLegacyGrant(legacy, allSpecs)

        assertEquals(RemoteAccessLevel.ALWAYS, migrated.levelFor(statusSpec, allSpecs))
        assertEquals(RemoteAccessLevel.ALWAYS, migrated.levelFor(pauseSpec, allSpecs))
        assertEquals(RemoteAccessLevel.ASK, migrated.levelFor(screenshotSpec, allSpecs))
        assertEquals(RemoteAccessLevel.ASK, migrated.levelFor(resourceListSpec, allSpecs))
        // confirm: device verb cannot hold always even when legacy class held always.
        assertEquals(RemoteAccessLevel.ASK, migrated.levelFor(shareAddSpec, allSpecs))
        assertEquals(RemoteConsentMode.ASK, migrated.classes[RemoteRiskClass.LEAVES_MACHINE])
    }

    @Test
    fun `legacy class summary writes lowest level per class and omits class when any verb is no-access`() {
        val verbs = mapOf(
            "commands" to RemoteAccessLevel.ALWAYS,
            "version" to RemoteAccessLevel.ALWAYS,
            "status" to RemoteAccessLevel.ALWAYS,
            "exchange status" to RemoteAccessLevel.ALWAYS,
            "playback-play-pause" to RemoteAccessLevel.ALWAYS,
            "device screenshot" to RemoteAccessLevel.ALWAYS,
            "resource list" to RemoteAccessLevel.NO_ACCESS,
            "share add" to RemoteAccessLevel.ASK,
        )

        val summary = RemoteCommandGrantTable.legacyClassSummary(verbs, allSpecs)

        assertEquals(RemoteConsentMode.ALWAYS, summary[RemoteRiskClass.SAFE])
        assertFalse(RemoteRiskClass.READS_USER_DATA in summary)
        assertEquals(RemoteConsentMode.ASK, summary[RemoteRiskClass.LEAVES_MACHINE])
    }

    @Test
    fun `R20 newly added command starts always in safe only if all existing safe are always and no-access outside`() {
        val allSafeAlways = RemoteControllerGrant(
            deviceId = "d1",
            deviceName = "Laptop",
            verbs = allSpecs.associate {
                val lv = if (it.riskClass == RemoteRiskClass.SAFE) {
                    RemoteAccessLevel.ALWAYS
                } else {
                    RemoteAccessLevel.ALWAYS
                }
                it.name to RemoteCommandGrantTable.capLevel(it.confirm, lv)
            },
        )
        val widenedSpecs = allSpecs + broadcastStopSpec + spec("device exec", RemoteRiskClass.RUNS_CODE)

        assertEquals(RemoteAccessLevel.ALWAYS, allSafeAlways.levelFor(broadcastStopSpec, widenedSpecs))
        assertEquals(
            RemoteAccessLevel.NO_ACCESS,
            allSafeAlways.levelFor(spec("device exec", RemoteRiskClass.RUNS_CODE), widenedSpecs),
        )

        val partialSafe = allSafeAlways.copy(
            verbs = allSafeAlways.verbs + ("playback-play-pause" to RemoteAccessLevel.ASK),
        )
        assertEquals(RemoteAccessLevel.NO_ACCESS, partialSafe.levelFor(broadcastStopSpec, widenedSpecs))
    }

    @Test
    fun `row-basics collapses the four base verbs and updates all four together`() {
        val groups = RemoteCommandGrantTable.buildGroups(allSpecs)
        val safeGroup = groups.first { it.riskClass == RemoteRiskClass.SAFE }

        assertEquals(RemoteCommandGrantTable.ROW_ID_BASICS, safeGroup.rows.first().id)
        assertTrue(safeGroup.rows.first().isBasics)
        assertEquals(RemoteCommandGrantTable.BASE_VERBS.toSet(), safeGroup.rows.first().verbNames.toSet())
        assertEquals(
            listOf(RemoteRiskClass.SAFE, RemoteRiskClass.READS_USER_DATA, RemoteRiskClass.LEAVES_MACHINE),
            groups.map { it.riskClass },
        )

        val updated = RemoteCommandGrantTable.applyVerbUpdates(
            current = null,
            deviceId = "d1",
            deviceName = "Laptop",
            changes = mapOf("status" to RemoteAccessLevel.ASK),
            allSpecs = allSpecs,
        )
        requireNotNull(updated)
        assertEquals(RemoteAccessLevel.ASK, updated.levelFor(commandsSpec, allSpecs))
        assertEquals(RemoteAccessLevel.ASK, updated.levelFor(versionSpec, allSpecs))
        assertEquals(RemoteAccessLevel.ASK, updated.levelFor(statusSpec, allSpecs))
        assertEquals(RemoteAccessLevel.ASK, updated.levelFor(exchangeStatusSpec, allSpecs))
    }

    @Test
    fun `W5 and W11 bulk-always caps confirm-device at ask names non-safe classes and provides undo snapshots`() {
        val groups = RemoteCommandGrantTable.buildGroups(allSpecs)
        val devices = listOf("d1" to "Laptop", "d2" to "Desktop")
        val initialGrants = mapOf(
            "d1" to RemoteControllerGrant.defaultFor("d1", "Laptop", allSpecs),
        )

        val plan = RemoteCommandGrantTable.planBulkAction(
            action = RemoteBulkAction.ALWAYS,
            groups = groups,
            selectedDeviceId = null,
            allDevices = devices,
            grantsById = initialGrants,
            allSpecs = allSpecs,
        )

        assertTrue(plan.undoable)
        assertEquals(listOf(RemoteRiskClass.READS_USER_DATA, RemoteRiskClass.LEAVES_MACHINE), plan.raisedNonSafeClasses)
        val d1Update = plan.updates.first { it.deviceId == "d1" }
        assertEquals(RemoteAccessLevel.ASK, d1Update.changes["share add"])
        assertEquals(RemoteAccessLevel.ALWAYS, d1Update.changes["device screenshot"])
        assertEquals(initialGrants["d1"], plan.beforeSnapshots["d1"])
        assertNull(plan.beforeSnapshots["d2"])

        val d2AllAlways = RemoteCommandGrantTable.applyVerbUpdates(
            current = null,
            deviceId = "d2",
            deviceName = "Desktop",
            changes = plan.updates.first { it.deviceId == "d2" }.changes,
            allSpecs = allSpecs,
        )
        assertEquals(
            RemoteControllerSummary.ALL,
            RemoteCommandGrantTable.summarizeDevice(d2AllAlways, groups, allSpecs),
        )
        // A second bulk-always over an already maxed device changes zero cells (button disabled).
        val noop = RemoteCommandGrantTable.planBulkAction(
            action = RemoteBulkAction.ALWAYS,
            groups = groups,
            selectedDeviceId = "d2",
            allDevices = devices,
            grantsById = mapOf("d2" to requireNotNull(d2AllAlways)),
            allSpecs = allSpecs,
        )
        assertEquals(0, noop.changedCellCount)
    }

    @Test
    fun `initialPickerDeviceId selects all-devices when none allowed else first allowed device`() {
        assertNull(RemoteCommandGrantTable.initialPickerDeviceId(listOf("d1", "d2"), emptyMap(), allSpecs))

        val grants = mapOf("d2" to RemoteControllerGrant.defaultFor("d2", "Desktop", allSpecs))
        assertEquals("d2", RemoteCommandGrantTable.initialPickerDeviceId(listOf("d1", "d2"), grants, allSpecs))
    }

    private fun spec(
        name: String,
        risk: RemoteRiskClass,
        confirm: RemoteConfirm = RemoteConfirm.GRANT,
    ) = RemoteVerbSpec(name, name, risk, confirm)
}
