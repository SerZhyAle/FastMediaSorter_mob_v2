package com.sza.fastmediasorter.domain.remotecontrol

import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport

/**
 * Pure policy helpers for local per-carrier `new-devices` templates and first-seen auto-inheritance
 * (REMOTE-CONTROL 0.26 rules 8 and 9). Kept beside [RemoteCommandGrantTable] so each class stays small.
 */
internal object RemoteNewDeviceTemplatePolicy {

    fun templateAsGrant(
        transport: RemoteTransport,
        verbs: Map<String, RemoteAccessLevel>,
    ): RemoteControllerGrant? = if (verbs.isEmpty()) {
        null
    } else {
        RemoteControllerGrant(
            deviceId = RemoteCommandGrantTable.NEW_DEVICES_TEMPLATE_ID,
            deviceName = "",
            classes = emptyMap(),
            verbs = verbs,
            transport = transport,
        )
    }

    fun applyTemplateUpdates(
        currentVerbs: Map<String, RemoteAccessLevel>,
        changes: Map<String, RemoteAccessLevel>,
        allSpecs: Collection<RemoteVerbSpec>,
    ): Map<String, RemoteAccessLevel> = RemoteCommandGrantTable.applyVerbUpdates(
        current = templateAsGrant(RemoteTransport.SERVER, currentVerbs),
        deviceId = RemoteCommandGrantTable.NEW_DEVICES_TEMPLATE_ID,
        deviceName = "",
        changes = changes,
        allSpecs = allSpecs,
        transport = RemoteTransport.SERVER,
    )?.verbs.orEmpty()

    fun resolveTemplateForNewDevice(
        templateVerbs: Map<String, RemoteAccessLevel>,
        allSpecs: Collection<RemoteVerbSpec>,
    ): Map<String, RemoteAccessLevel> {
        val templateGrant = templateAsGrant(RemoteTransport.SERVER, templateVerbs) ?: return emptyMap()
        val resolved = allSpecs.associate { spec ->
            spec.name to RemoteCommandGrantTable.effectiveLevel(templateGrant, spec, allSpecs)
        }
        return if (resolved.values.any { it != RemoteAccessLevel.NO_ACCESS }) resolved else emptyMap()
    }

    fun summarizeTemplates(
        transports: List<RemoteTransport>,
        templatesByTransport: Map<RemoteTransport, Map<String, RemoteAccessLevel>>,
        groups: List<RemoteCommandTableGroup>,
        allSpecs: Collection<RemoteVerbSpec>,
    ): RemoteControllerSummary {
        if (transports.isEmpty()) return RemoteControllerSummary.NONE
        val summaries = transports.map { transport ->
            val grant = templateAsGrant(transport, templatesByTransport[transport].orEmpty())
            RemoteCommandGrantTable.summarizeDevice(grant, groups, allSpecs)
        }
        return if (summaries.distinct().size == 1) summaries.first() else RemoteControllerSummary.CUSTOM
    }

    fun commonTemplateRowLevel(
        row: RemoteCommandTableRow,
        transports: List<RemoteTransport>,
        templatesByTransport: Map<RemoteTransport, Map<String, RemoteAccessLevel>>,
        allSpecs: Collection<RemoteVerbSpec>,
    ): RemoteAccessLevel? {
        if (transports.isEmpty()) return null
        val firstTransport = transports.first()
        val firstGrant = templateAsGrant(firstTransport, templatesByTransport[firstTransport].orEmpty())
        val first = RemoteCommandGrantTable.rowLevel(row, firstGrant, allSpecs)
        val allMatch = transports.all { transport ->
            val grant = templateAsGrant(transport, templatesByTransport[transport].orEmpty())
            RemoteCommandGrantTable.rowLevel(row, grant, allSpecs) == first
        }
        return if (allMatch) first else null
    }

    fun commonTemplateGroupLevel(
        group: RemoteCommandTableGroup,
        transports: List<RemoteTransport>,
        templatesByTransport: Map<RemoteTransport, Map<String, RemoteAccessLevel>>,
        allSpecs: Collection<RemoteVerbSpec>,
    ): RemoteAccessLevel? {
        if (transports.isEmpty() || group.rows.isEmpty()) return null
        val keys = transports.map { RemoteControllerKey(RemoteCommandGrantTable.NEW_DEVICES_TEMPLATE_ID, it) }
        val grantsByKey = transports.mapNotNull { transport ->
            templateAsGrant(transport, templatesByTransport[transport].orEmpty())?.let { grant ->
                RemoteControllerKey(RemoteCommandGrantTable.NEW_DEVICES_TEMPLATE_ID, transport) to grant
            }
        }.toMap()
        return RemoteCommandGrantTable.commonGroupLevel(group, keys, grantsByKey, allSpecs)
    }

    fun planTemplateRowChange(
        row: RemoteCommandTableRow,
        targetLevel: RemoteAccessLevel,
        transports: List<RemoteTransport>,
        templatesByTransport: Map<RemoteTransport, Map<String, RemoteAccessLevel>>,
        allSpecs: Collection<RemoteVerbSpec>,
    ): RemoteGrantChangePlan = planTemplates(
        rows = listOf(row),
        levelForRow = { targetLevel },
        transports = transports,
        templatesByTransport = templatesByTransport,
        allSpecs = allSpecs,
    )

    fun planTemplateGroupChange(
        group: RemoteCommandTableGroup,
        targetLevel: RemoteAccessLevel,
        transports: List<RemoteTransport>,
        templatesByTransport: Map<RemoteTransport, Map<String, RemoteAccessLevel>>,
        allSpecs: Collection<RemoteVerbSpec>,
    ): RemoteGrantChangePlan = planTemplates(
        rows = group.rows,
        levelForRow = { targetLevel },
        transports = transports,
        templatesByTransport = templatesByTransport,
        allSpecs = allSpecs,
    )

    fun planTemplateBulkAction(
        action: RemoteBulkAction,
        groups: List<RemoteCommandTableGroup>,
        transports: List<RemoteTransport>,
        templatesByTransport: Map<RemoteTransport, Map<String, RemoteAccessLevel>>,
        allSpecs: Collection<RemoteVerbSpec>,
    ): RemoteGrantChangePlan {
        if (action == RemoteBulkAction.COPY_TO_ALL) return emptyPlan()
        val levelForRow: (RemoteCommandTableRow) -> RemoteAccessLevel = when (action) {
            RemoteBulkAction.NONE -> { _ -> RemoteAccessLevel.NO_ACCESS }
            RemoteBulkAction.SAFE -> { row ->
                if (row.riskClass == RemoteRiskClass.SAFE) RemoteAccessLevel.ALWAYS else RemoteAccessLevel.NO_ACCESS
            }
            RemoteBulkAction.ASK -> { _ -> RemoteAccessLevel.ASK }
            RemoteBulkAction.ALWAYS, RemoteBulkAction.ALL_TO_ALL -> { _ -> RemoteAccessLevel.ALWAYS }
            RemoteBulkAction.COPY_TO_ALL -> { _ -> RemoteAccessLevel.NO_ACCESS }
        }
        return planTemplates(
            rows = groups.flatMap(RemoteCommandTableGroup::rows),
            levelForRow = levelForRow,
            transports = transports,
            templatesByTransport = templatesByTransport,
            allSpecs = allSpecs,
        )
    }

    fun planTemplates(
        rows: List<RemoteCommandTableRow>,
        levelForRow: (RemoteCommandTableRow) -> RemoteAccessLevel,
        transports: List<RemoteTransport>,
        templatesByTransport: Map<RemoteTransport, Map<String, RemoteAccessLevel>>,
        allSpecs: Collection<RemoteVerbSpec>,
    ): RemoteGrantChangePlan {
        val templateUpdates = mutableListOf<RemoteNewDeviceTemplateUpdate>()
        val beforeTemplates = LinkedHashMap<RemoteTransport, Map<String, RemoteAccessLevel>>()
        val raisedClasses = LinkedHashSet<RemoteRiskClass>()
        var changedCells = 0

        for (transport in transports) {
            val existing = templatesByTransport[transport].orEmpty()
            val existingGrant = templateAsGrant(transport, existing)
            val changes = LinkedHashMap<String, RemoteAccessLevel>()
            for (row in rows) {
                val current = RemoteCommandGrantTable.rowLevel(row, existingGrant, allSpecs)
                val target = if (row.confirmDevice && levelForRow(row) == RemoteAccessLevel.ALWAYS) {
                    RemoteAccessLevel.ASK
                } else {
                    levelForRow(row)
                }
                if (current != target) {
                    changedCells++
                    row.verbNames.forEach { changes[it] = target }
                    if (row.riskClass != RemoteRiskClass.SAFE &&
                        target == RemoteAccessLevel.ALWAYS &&
                        current != RemoteAccessLevel.ALWAYS
                    ) {
                        raisedClasses += row.riskClass
                    }
                }
            }
            if (changes.isNotEmpty()) {
                templateUpdates += RemoteNewDeviceTemplateUpdate(transport, changes)
                beforeTemplates[transport] = existing
            }
        }
        return RemoteGrantChangePlan(
            updates = emptyList(),
            changedCellCount = changedCells,
            raisedNonSafeClasses = RemoteRiskClass.entries.filter { it in raisedClasses },
            undoable = changedCells > 0,
            beforeSnapshots = emptyMap(),
            affectedKeys = emptyList(),
            templateUpdates = templateUpdates,
            beforeTemplates = beforeTemplates,
        )
    }

    fun reconcileCarrierState(input: RemoteCarrierReconcileInput): RemoteCarrierReconcileResult {
        val state = MutableReconcileState(input)
        val trustedById = input.trustedControllers
            .filter { it.transport == input.transport }
            .associateBy(RemoteTrustedController::deviceId)

        revokeChangedKeys(state, input.transport, input.changedKeyDeviceIds, trustedById)
        if (input.complete) revokeAbsentControllers(state, input.transport, trustedById.keys)

        val templateLevels = resolveTemplateForNewDevice(
            input.templatesByTransport[input.transport].orEmpty(),
            input.allSpecs,
        )
        applyFirstSeenInheritance(state, input, trustedById.values, templateLevels)

        return RemoteCarrierReconcileResult(
            grants = state.grantsByKey.values.toList(),
            seen = state.seen,
            blocked = state.blocked,
            offered = state.offered,
            inheritedGrants = state.inherited,
            changed = state.changed,
        )
    }

    private fun revokeChangedKeys(
        state: MutableReconcileState,
        transport: RemoteTransport,
        changedKeyDeviceIds: Set<String>,
        trustedById: Map<String, RemoteTrustedController>,
    ) {
        changedKeyDeviceIds.forEach { deviceId -> state.blockAndDrop(RemoteControllerKey(deviceId, transport)) }
        trustedById.values.forEach { controller ->
            val priorKey = state.seen[controller.key]
            if (priorKey != null && priorKey != controller.e2eKey) {
                state.blockAndDrop(controller.key)
            }
        }
    }

    private fun revokeAbsentControllers(
        state: MutableReconcileState,
        transport: RemoteTransport,
        presentIds: Set<String>,
    ) {
        val absentGrantKeys = state.grantsByKey.keys.filter { it.transport == transport && it.deviceId !in presentIds }
        absentGrantKeys.forEach(state::blockAndDrop)
        val absentSeenKeys = state.seen.keys.filter { it.transport == transport && it.deviceId !in presentIds }
        absentSeenKeys.forEach(state::blockAndDrop)
    }

    private fun applyFirstSeenInheritance(
        state: MutableReconcileState,
        input: RemoteCarrierReconcileInput,
        trusted: Collection<RemoteTrustedController>,
        templateLevels: Map<String, RemoteAccessLevel>,
    ) {
        trusted
            .filter { it.key !in state.blocked && it.key !in state.seen }
            .forEach { controller ->
                val alreadyGranted = controller.key in state.grantsByKey
                state.seen[controller.key] = controller.e2eKey
                state.changed = true
                if (!alreadyGranted && input.listening && templateLevels.isNotEmpty()) {
                    val created = RemoteCommandGrantTable.applyVerbUpdates(
                        current = null,
                        deviceId = controller.deviceId,
                        deviceName = controller.deviceName,
                        changes = templateLevels,
                        allSpecs = input.allSpecs,
                        transport = input.transport,
                    )
                    if (created != null) {
                        state.grantsByKey[controller.key] = created
                        state.offered.add(controller.key.offerToken())
                        state.inherited += created
                    }
                }
            }
    }

    private fun emptyPlan() = RemoteGrantChangePlan(
        updates = emptyList(),
        changedCellCount = 0,
        raisedNonSafeClasses = emptyList(),
        undoable = false,
        beforeSnapshots = emptyMap(),
        affectedKeys = emptyList(),
    )

    private class MutableReconcileState(input: RemoteCarrierReconcileInput) {
        val grantsByKey = input.currentGrants.associateBy(RemoteControllerGrant::key).toMutableMap()
        val seen = input.seenControllers.toMutableMap()
        val blocked = input.blockedAutoInherit.toMutableSet()
        val offered = input.offeredDeviceIds.toMutableSet()
        val inherited = mutableListOf<RemoteControllerGrant>()
        var changed = false

        fun blockAndDrop(key: RemoteControllerKey) {
            if (grantsByKey.remove(key) != null) changed = true
            if (seen.remove(key) != null) changed = true
            if (blocked.add(key)) changed = true
        }
    }
}
