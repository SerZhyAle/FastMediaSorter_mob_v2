package com.sza.fastmediasorter.domain.remotecontrol

import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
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
        val d1Key = RemoteControllerKey("d1", RemoteTransport.SERVER)
        val d2Key = RemoteControllerKey("d2", RemoteTransport.SERVER)
        val devices = listOf(
            RemoteControllerTargetRef(d1Key, "Laptop"),
            RemoteControllerTargetRef(d2Key, "Desktop"),
        )
        val initialGrants = mapOf(
            d1Key to RemoteControllerGrant.defaultFor("d1", "Laptop", allSpecs),
        )

        val plan = RemoteCommandGrantTable.planBulkAction(
            action = RemoteBulkAction.ALWAYS,
            groups = groups,
            selectedKey = null,
            allControllers = devices,
            grantsByKey = initialGrants,
            allSpecs = allSpecs,
        )

        assertTrue(plan.undoable)
        // share add is confirm: device, capped at ask: it never runs unasked, so it is not named (WINDOW T3).
        assertEquals(listOf(RemoteRiskClass.READS_USER_DATA), plan.raisedNonSafeClasses)
        val d1Update = plan.updates.first { it.key == d1Key }
        assertEquals(RemoteAccessLevel.ASK, d1Update.changes["share add"])
        assertEquals(RemoteAccessLevel.ALWAYS, d1Update.changes["device screenshot"])
        assertEquals(initialGrants[d1Key], plan.beforeSnapshots[d1Key])
        assertNull(plan.beforeSnapshots[d2Key])

        val d2AllAlways = RemoteCommandGrantTable.applyVerbUpdates(
            current = null,
            deviceId = "d2",
            deviceName = "Desktop",
            changes = plan.updates.first { it.key == d2Key }.changes,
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
            selectedKey = d2Key,
            allControllers = devices,
            grantsByKey = mapOf(d2Key to requireNotNull(d2AllAlways)),
            allSpecs = allSpecs,
        )
        assertEquals(0, noop.changedCellCount)
    }

    @Test
    fun `initialPickerKey selects all-devices when none allowed else first allowed controller`() {
        val d1Key = RemoteControllerKey("d1", RemoteTransport.SERVER)
        val d2Key = RemoteControllerKey("d2", RemoteTransport.VIA_GD)
        assertNull(RemoteCommandGrantTable.initialPickerKey(listOf(d1Key, d2Key), emptyMap(), allSpecs))

        val grants = mapOf(d2Key to RemoteControllerGrant.defaultFor("d2", "Desktop", allSpecs, RemoteTransport.VIA_GD))
        assertEquals(d2Key, RemoteCommandGrantTable.initialPickerKey(listOf(d1Key, d2Key), grants, allSpecs))
    }

    @Test
    fun `same deviceId across server and drive plans updates and snapshots independently`() {
        val groups = RemoteCommandGrantTable.buildGroups(allSpecs)
        val serverKey = RemoteControllerKey("d1", RemoteTransport.SERVER)
        val driveKey = RemoteControllerKey("d1", RemoteTransport.VIA_GD)
        val refs = listOf(
            RemoteControllerTargetRef(serverKey, "Laptop"),
            RemoteControllerTargetRef(driveKey, "Laptop"),
        )
        val grantsByKey = mapOf(
            serverKey to RemoteControllerGrant.defaultFor("d1", "Laptop", allSpecs, RemoteTransport.SERVER),
        )

        val plan = RemoteCommandGrantTable.planBulkAction(
            action = RemoteBulkAction.ASK,
            groups = groups,
            selectedKey = driveKey,
            allControllers = refs,
            grantsByKey = grantsByKey,
            allSpecs = allSpecs,
        )

        assertEquals(listOf(driveKey), plan.affectedKeys)
        assertEquals(RemoteTransport.VIA_GD, plan.updates.single().transport)
        assertTrue(driveKey in plan.beforeSnapshots)
        assertFalse(serverKey in plan.beforeSnapshots)
    }

    @Test
    fun `R23 new-devices template defaults to no-access caps confirm-device and syncs row-basics`() {
        val groups = RemoteCommandGrantTable.buildGroups(allSpecs)
        assertEquals(
            RemoteControllerSummary.NONE,
            RemoteCommandGrantTable.summarizeTemplates(listOf(RemoteTransport.SERVER), emptyMap(), groups, allSpecs),
        )
        assertTrue(RemoteCommandGrantTable.resolveTemplateForNewDevice(emptyMap(), allSpecs).isEmpty())

        val updated = RemoteCommandGrantTable.applyTemplateUpdates(
            currentVerbs = emptyMap(),
            changes = mapOf("status" to RemoteAccessLevel.ASK, "share add" to RemoteAccessLevel.ALWAYS),
            allSpecs = allSpecs,
        )
        assertEquals(RemoteAccessLevel.ASK, updated["commands"])
        assertEquals(RemoteAccessLevel.ASK, updated["version"])
        assertEquals(RemoteAccessLevel.ASK, updated["status"])
        assertEquals(RemoteAccessLevel.ASK, updated["exchange status"])
        assertEquals(RemoteAccessLevel.ASK, updated["share add"])
        assertEquals(
            RemoteControllerSummary.CUSTOM,
            RemoteCommandGrantTable.summarizeTemplates(
                listOf(RemoteTransport.SERVER),
                mapOf(RemoteTransport.SERVER to updated),
                groups,
                allSpecs,
            ),
        )
    }

    @Test
    fun `W22 planAllToAll updates listed devices and new-devices captures snapshots and disables when maxed`() {
        val powerSpec = spec("device restart", RemoteRiskClass.DEVICE_POWER)
        val execSpec = spec("device exec", RemoteRiskClass.RUNS_CODE)
        val specsWithHighRisk = allSpecs + powerSpec + execSpec
        val groups = RemoteCommandGrantTable.buildGroups(specsWithHighRisk)
        val d1Key = RemoteControllerKey("d1", RemoteTransport.SERVER)
        val refs = listOf(RemoteControllerTargetRef(d1Key, "Laptop"))
        val initialGrants = mapOf(
            d1Key to RemoteControllerGrant.defaultFor("d1", "Laptop", specsWithHighRisk, RemoteTransport.SERVER),
        )
        val plan = RemoteCommandGrantTable.planAllToAll(
            groups = groups,
            allControllers = refs,
            grantsByKey = initialGrants,
            activeTransports = listOf(RemoteTransport.SERVER, RemoteTransport.VIA_GD),
            templatesByTransport = emptyMap(),
            allSpecs = specsWithHighRisk,
        )

        assertTrue(plan.isAllToAll)
        assertTrue(plan.undoable)
        assertTrue(RemoteRiskClass.DEVICE_POWER in plan.raisedNonSafeClasses)
        assertTrue(RemoteRiskClass.RUNS_CODE in plan.raisedNonSafeClasses)
        assertEquals(1, plan.updates.size)
        assertEquals(2, plan.templateUpdates.size)
        assertEquals(RemoteAccessLevel.ASK, plan.updates.single().changes["share add"])
        assertEquals(RemoteAccessLevel.ALWAYS, plan.updates.single().changes["device restart"])
        assertEquals(initialGrants[d1Key], plan.beforeSnapshots[d1Key])
        assertTrue(RemoteTransport.SERVER in plan.beforeTemplates)

        val maxedDevice = RemoteCommandGrantTable.applyVerbUpdates(
            current = initialGrants[d1Key],
            deviceId = "d1",
            deviceName = "Laptop",
            changes = plan.updates.single().changes,
            allSpecs = specsWithHighRisk,
            transport = RemoteTransport.SERVER,
        )!!
        val maxedTemplates = plan.templateUpdates.associate { upd ->
            upd.transport to RemoteCommandGrantTable.applyTemplateUpdates(emptyMap(), upd.changes, specsWithHighRisk)
        }
        val noop = RemoteCommandGrantTable.planAllToAll(
            groups = groups,
            allControllers = refs,
            grantsByKey = mapOf(d1Key to maxedDevice),
            activeTransports = listOf(RemoteTransport.SERVER, RemoteTransport.VIA_GD),
            templatesByTransport = maxedTemplates,
            allSpecs = specsWithHighRisk,
        )
        assertEquals(0, noop.changedCellCount)
        assertFalse(noop.undoable)
    }

    @Test
    fun `R23 reconcileCarrierState auto-copies template only to first-seen trusted devices`() {
        val safeTemplate = RemoteCommandGrantTable.applyTemplateUpdates(
            currentVerbs = emptyMap(),
            changes = mapOf("status" to RemoteAccessLevel.ALWAYS, "share add" to RemoteAccessLevel.ALWAYS),
            allSpecs = allSpecs,
        )
        val templates = mapOf(RemoteTransport.SERVER to safeTemplate)
        val newDev = RemoteTrustedController("new-1", "Tablet", "kem-new", RemoteTransport.SERVER)

        val offTemplate = RemoteCommandGrantTable.reconcileCarrierState(
            reconcileInput(listOf(newDev), emptyList(), emptyMap()),
        )
        assertTrue(offTemplate.grants.isEmpty())
        assertTrue(offTemplate.inheritedGrants.isEmpty())

        val firstSeen = RemoteCommandGrantTable.reconcileCarrierState(
            reconcileInput(listOf(newDev), emptyList(), templates),
        )
        assertEquals(1, firstSeen.inheritedGrants.size)
        val granted = firstSeen.grants.single()
        assertEquals(RemoteAccessLevel.ALWAYS, granted.levelFor(statusSpec, allSpecs))
        assertEquals(RemoteAccessLevel.ASK, granted.levelFor(shareAddSpec, allSpecs))
    }

    @Test
    fun `R23 reconcileCarrierState blocks revoked and key-changed controllers from auto-inherit`() {
        val safeTemplate = RemoteCommandGrantTable.applyTemplateUpdates(
            currentVerbs = emptyMap(),
            changes = mapOf("status" to RemoteAccessLevel.ALWAYS, "share add" to RemoteAccessLevel.ALWAYS),
            allSpecs = allSpecs,
        )
        val templates = mapOf(RemoteTransport.SERVER to safeTemplate)
        val newDev = RemoteTrustedController("new-1", "Tablet", "kem-new", RemoteTransport.SERVER)
        val firstSeen = RemoteCommandGrantTable.reconcileCarrierState(
            reconcileInput(listOf(newDev), emptyList(), templates),
        )
        val driveGrant = RemoteControllerGrant.defaultFor("drive-1", "Drive PC", allSpecs, RemoteTransport.VIA_GD)

        val revoked = RemoteCommandGrantTable.reconcileCarrierState(
            reconcileInput(emptyList(), firstSeen.grants + driveGrant, templates, firstSeen.seen, firstSeen.blocked),
        )
        assertEquals(listOf(driveGrant), revoked.grants)
        assertTrue(newDev.key in revoked.blocked)

        val returned = RemoteCommandGrantTable.reconcileCarrierState(
            reconcileInput(listOf(newDev), revoked.grants, templates, revoked.seen, revoked.blocked),
        )
        assertEquals(listOf(driveGrant), returned.grants)
        assertTrue(returned.inheritedGrants.isEmpty())

        val keyChanged = RemoteCommandGrantTable.reconcileCarrierState(
            reconcileInput(listOf(newDev.copy(e2eKey = "kem-changed")), firstSeen.grants, templates, firstSeen.seen),
        )
        assertTrue(keyChanged.grants.isEmpty())
        assertTrue(newDev.key in keyChanged.blocked)
        assertTrue(keyChanged.inheritedGrants.isEmpty())
    }

    private fun reconcileInput(
        trusted: List<RemoteTrustedController>,
        grants: List<RemoteControllerGrant>,
        templates: Map<RemoteTransport, Map<String, RemoteAccessLevel>>,
        seen: Map<RemoteControllerKey, String> = emptyMap(),
        blocked: Set<RemoteControllerKey> = emptySet(),
    ) = RemoteCarrierReconcileInput(
        transport = RemoteTransport.SERVER,
        listening = true,
        trustedControllers = trusted,
        changedKeyDeviceIds = emptySet(),
        complete = true,
        currentGrants = grants,
        templatesByTransport = templates,
        seenControllers = seen,
        blockedAutoInherit = blocked,
        offeredDeviceIds = emptySet(),
        allSpecs = allSpecs,
    )

    private fun spec(
        name: String,
        risk: RemoteRiskClass,
        confirm: RemoteConfirm = RemoteConfirm.GRANT,
    ) = RemoteVerbSpec(name, name, risk, confirm)
}
