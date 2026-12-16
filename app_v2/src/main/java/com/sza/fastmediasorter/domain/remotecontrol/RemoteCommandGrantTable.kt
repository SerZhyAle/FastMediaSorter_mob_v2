package com.sza.fastmediasorter.domain.remotecontrol

import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport

/** Table row in External control section T3; [isBasics] collapses the four base verbs into one row. */
data class RemoteCommandTableRow(
    val id: String,
    val riskClass: RemoteRiskClass,
    val verbNames: List<String>,
    val confirmDevice: Boolean,
    val isBasics: Boolean,
    val primarySpec: RemoteVerbSpec,
)

/** Risk-class group in External control section T3. */
data class RemoteCommandTableGroup(
    val riskClass: RemoteRiskClass,
    val rows: List<RemoteCommandTableRow>,
)

/** Per-device summary badge in the T3 device picker (WINDOW.md 0.19 section 4 T3). */
enum class RemoteControllerSummary {
    NONE,
    SAFE,
    ALL,
    CUSTOM,
}

/** Whole-table actions in T3 (WINDOW.md 0.19 section 4 T3). */
enum class RemoteBulkAction {
    NONE,
    SAFE,
    ASK,
    ALWAYS,
    COPY_TO_ALL,
}

/** Target controller reference passed into grant table planning, scoped by carrier key. */
data class RemoteControllerTargetRef(
    val key: RemoteControllerKey,
    val deviceName: String,
) {
    val deviceId: String get() = key.deviceId
    val transport: RemoteTransport get() = key.transport
}

/** Atomic multi-device grant change computed before any confirmation dialog or write. */
data class RemoteGrantChangePlan(
    val updates: List<RemoteControllerVerbUpdate>,
    val changedCellCount: Int,
    val raisedNonSafeClasses: List<RemoteRiskClass>,
    val undoable: Boolean,
    val beforeSnapshots: Map<RemoteControllerKey, RemoteControllerGrant?>,
    val affectedKeys: List<RemoteControllerKey>,
)

/**
 * Pure policy, migration, grouping, summary, and change-planning rules for per-command remote grants
 * (REMOTE-CONTROL 0.19 rules 9-10 and WINDOW.md 0.19 section 4 T3).
 */
object RemoteCommandGrantTable {

    const val ROW_ID_BASICS = "__basics__"
    val BASE_VERBS: Set<String> = setOf("commands", "version", "status", "exchange status")

    fun capLevel(confirm: RemoteConfirm, level: RemoteAccessLevel): RemoteAccessLevel =
        if (confirm == RemoteConfirm.DEVICE && level == RemoteAccessLevel.ALWAYS) {
            RemoteAccessLevel.ASK
        } else {
            level
        }

    fun effectiveLevel(
        grant: RemoteControllerGrant?,
        spec: RemoteVerbSpec,
        allSpecs: Collection<RemoteVerbSpec>,
    ): RemoteAccessLevel {
        val raw = when {
            grant == null -> RemoteAccessLevel.NO_ACCESS
            grant.verbs.isEmpty() -> {
                val legacyClass = if (spec.name in BASE_VERBS) RemoteRiskClass.SAFE else spec.riskClass
                RemoteAccessLevel.fromConsentMode(grant.classes[legacyClass])
            }
            else -> {
                val stored = grant.verbs[spec.name] ?: if (spec.name in BASE_VERBS) {
                    BASE_VERBS.firstNotNullOfOrNull { grant.verbs[it] }
                } else {
                    null
                }
                stored ?: newCommandDefault(grant.verbs, spec, allSpecs)
            }
        }
        return capLevel(spec.confirm, raw)
    }

    private fun newCommandDefault(
        verbs: Map<String, RemoteAccessLevel>,
        spec: RemoteVerbSpec,
        allSpecs: Collection<RemoteVerbSpec>,
    ): RemoteAccessLevel {
        if (spec.riskClass != RemoteRiskClass.SAFE) return RemoteAccessLevel.NO_ACCESS
        val existingSafe = allSpecs.filter {
            it.riskClass == RemoteRiskClass.SAFE && it.name != spec.name && it.name in verbs
        }
        return if (existingSafe.isNotEmpty() && existingSafe.all { verbs[it.name] == RemoteAccessLevel.ALWAYS }) {
            RemoteAccessLevel.ALWAYS
        } else {
            RemoteAccessLevel.NO_ACCESS
        }
    }

    fun defaultVerbsFor(allSpecs: Collection<RemoteVerbSpec>): Map<String, RemoteAccessLevel> =
        allSpecs.associate { spec ->
            val level = if (spec.riskClass == RemoteRiskClass.SAFE) {
                capLevel(spec.confirm, RemoteAccessLevel.ALWAYS)
            } else {
                RemoteAccessLevel.NO_ACCESS
            }
            spec.name to level
        }

    fun migrateLegacyGrant(
        grant: RemoteControllerGrant,
        allSpecs: Collection<RemoteVerbSpec>,
    ): RemoteControllerGrant {
        if (grant.verbs.isNotEmpty()) {
            return grant.copy(classes = legacyClassSummary(grant.verbs, allSpecs))
        }
        val expanded = allSpecs.associate { spec ->
            val legacyClass = if (spec.name in BASE_VERBS) RemoteRiskClass.SAFE else spec.riskClass
            val mode = grant.classes[legacyClass]
            spec.name to capLevel(spec.confirm, RemoteAccessLevel.fromConsentMode(mode))
        }
        return RemoteControllerGrant(
            deviceId = grant.deviceId,
            deviceName = grant.deviceName,
            classes = legacyClassSummary(expanded, allSpecs),
            verbs = expanded,
            transport = grant.transport,
        )
    }

    /** Writes the lowest level held by any command in each class for older builds reading v1 grants. */
    fun legacyClassSummary(
        verbs: Map<String, RemoteAccessLevel>,
        allSpecs: Collection<RemoteVerbSpec>,
    ): Map<RemoteRiskClass, RemoteConsentMode> {
        val result = LinkedHashMap<RemoteRiskClass, RemoteConsentMode>()
        for (risk in RemoteRiskClass.entries) {
            val classSpecs = allSpecs.filter { it.riskClass == risk }
            if (classSpecs.isEmpty()) continue
            val minLevel = classSpecs.minOf { verbs[it.name] ?: RemoteAccessLevel.NO_ACCESS }
            minLevel.toConsentMode()?.let { result[risk] = it }
        }
        return result
    }

    fun applyVerbUpdates(
        current: RemoteControllerGrant?,
        deviceId: String,
        deviceName: String,
        changes: Map<String, RemoteAccessLevel>,
        allSpecs: Collection<RemoteVerbSpec>,
        transport: RemoteTransport = current?.transport ?: RemoteTransport.SERVER,
    ): RemoteControllerGrant? {
        val specsByName = allSpecs.associateBy(RemoteVerbSpec::name)
        val merged = LinkedHashMap<String, RemoteAccessLevel>()
        current?.verbs?.forEach { (name, level) -> merged[name] = level }
        allSpecs.forEach { spec ->
            merged.putIfAbsent(spec.name, effectiveLevel(current, spec, allSpecs))
        }
        val baseOverride = BASE_VERBS.firstNotNullOfOrNull { changes[it] }
        changes.forEach { (name, level) ->
            val confirm = specsByName[name]?.confirm ?: RemoteConfirm.GRANT
            merged[name] = capLevel(confirm, level)
        }
        if (baseOverride != null) {
            BASE_VERBS.forEach { base ->
                val confirm = specsByName[base]?.confirm ?: RemoteConfirm.GRANT
                merged[base] = capLevel(confirm, baseOverride)
            }
        }
        val hasAnyAccess = allSpecs.any {
            (merged[it.name] ?: RemoteAccessLevel.NO_ACCESS) != RemoteAccessLevel.NO_ACCESS
        }
        if (!hasAnyAccess && merged.values.none { it != RemoteAccessLevel.NO_ACCESS }) {
            return null
        }
        return RemoteControllerGrant(
            deviceId = deviceId,
            deviceName = deviceName,
            classes = legacyClassSummary(merged, allSpecs),
            verbs = merged,
            transport = transport,
        )
    }

    fun buildGroups(commands: List<RemoteVerbSpec>): List<RemoteCommandTableGroup> {
        val byClass = commands.groupBy(RemoteVerbSpec::riskClass)
        return RemoteRiskClass.entries.mapNotNull { risk ->
            val classVerbs = byClass[risk].orEmpty()
            if (classVerbs.isEmpty()) {
                null
            } else {
                RemoteCommandTableGroup(risk, buildRowsForClass(risk, classVerbs))
            }
        }
    }

    private fun buildRowsForClass(
        risk: RemoteRiskClass,
        classVerbs: List<RemoteVerbSpec>,
    ): List<RemoteCommandTableRow> {
        if (risk != RemoteRiskClass.SAFE) {
            return classVerbs.sortedBy(RemoteVerbSpec::name).map(::singleVerbRow)
        }
        val basics = classVerbs.filter { it.name in BASE_VERBS }.sortedBy(RemoteVerbSpec::name)
        val others = classVerbs.filterNot { it.name in BASE_VERBS }.sortedBy(RemoteVerbSpec::name)
        val rows = mutableListOf<RemoteCommandTableRow>()
        if (basics.isNotEmpty()) {
            val primary = basics.firstOrNull { it.name == "status" } ?: basics.first()
            rows += RemoteCommandTableRow(
                id = ROW_ID_BASICS,
                riskClass = RemoteRiskClass.SAFE,
                verbNames = BASE_VERBS.toList(),
                confirmDevice = basics.any { it.confirm == RemoteConfirm.DEVICE },
                isBasics = true,
                primarySpec = primary,
            )
        }
        others.forEach { rows += singleVerbRow(it) }
        return rows
    }

    private fun singleVerbRow(spec: RemoteVerbSpec) = RemoteCommandTableRow(
        id = spec.name,
        riskClass = spec.riskClass,
        verbNames = listOf(spec.name),
        confirmDevice = spec.confirm == RemoteConfirm.DEVICE,
        isBasics = false,
        primarySpec = spec,
    )

    fun rowLevel(
        row: RemoteCommandTableRow,
        grant: RemoteControllerGrant?,
        allSpecs: Collection<RemoteVerbSpec>,
    ): RemoteAccessLevel {
        val raw = effectiveLevel(grant, row.primarySpec, allSpecs)
        return if (row.confirmDevice && raw == RemoteAccessLevel.ALWAYS) RemoteAccessLevel.ASK else raw
    }

    fun commonRowLevel(
        row: RemoteCommandTableRow,
        targetKeys: List<RemoteControllerKey>,
        grantsByKey: Map<RemoteControllerKey, RemoteControllerGrant>,
        allSpecs: Collection<RemoteVerbSpec>,
    ): RemoteAccessLevel? {
        if (targetKeys.isEmpty()) return null
        val first = rowLevel(row, grantsByKey[targetKeys.first()], allSpecs)
        return if (targetKeys.all { rowLevel(row, grantsByKey[it], allSpecs) == first }) first else null
    }

    fun commonGroupLevel(
        group: RemoteCommandTableGroup,
        targetKeys: List<RemoteControllerKey>,
        grantsByKey: Map<RemoteControllerKey, RemoteControllerGrant>,
        allSpecs: Collection<RemoteVerbSpec>,
    ): RemoteAccessLevel? {
        if (targetKeys.isEmpty() || group.rows.isEmpty()) return null
        val candidates = if (group.rows.all { it.confirmDevice }) {
            listOf(RemoteAccessLevel.NO_ACCESS, RemoteAccessLevel.ASK)
        } else {
            RemoteAccessLevel.entries
        }
        return candidates.firstOrNull { targetLevel ->
            targetKeys.all { key ->
                val grant = grantsByKey[key]
                group.rows.all { row ->
                    val expected = if (row.confirmDevice && targetLevel == RemoteAccessLevel.ALWAYS) {
                        RemoteAccessLevel.ASK
                    } else {
                        targetLevel
                    }
                    rowLevel(row, grant, allSpecs) == expected
                }
            }
        }
    }

    fun summarizeDevice(
        grant: RemoteControllerGrant?,
        groups: List<RemoteCommandTableGroup>,
        allSpecs: Collection<RemoteVerbSpec>,
    ): RemoteControllerSummary {
        val rows = groups.flatMap(RemoteCommandTableGroup::rows)
        if (rows.isEmpty() || grant == null) return RemoteControllerSummary.NONE
        val levels = rows.map { it to rowLevel(it, grant, allSpecs) }
        return when {
            levels.all { (_, lv) -> lv == RemoteAccessLevel.NO_ACCESS } -> RemoteControllerSummary.NONE
            levels.all { (row, lv) ->
                val max = if (row.confirmDevice) RemoteAccessLevel.ASK else RemoteAccessLevel.ALWAYS
                lv == max
            } -> RemoteControllerSummary.ALL
            levels.all { (row, lv) ->
                val expected = if (row.riskClass == RemoteRiskClass.SAFE) {
                    if (row.confirmDevice) RemoteAccessLevel.ASK else RemoteAccessLevel.ALWAYS
                } else {
                    RemoteAccessLevel.NO_ACCESS
                }
                lv == expected
            } -> RemoteControllerSummary.SAFE
            else -> RemoteControllerSummary.CUSTOM
        }
    }

    fun initialPickerKey(
        orderedKeys: List<RemoteControllerKey>,
        grantsByKey: Map<RemoteControllerKey, RemoteControllerGrant>,
        allSpecs: Collection<RemoteVerbSpec>,
    ): RemoteControllerKey? = orderedKeys.firstOrNull { grantsByKey[it]?.isAllowed(allSpecs) == true }

    fun planRowChange(
        row: RemoteCommandTableRow,
        targetLevel: RemoteAccessLevel,
        targetControllers: List<RemoteControllerTargetRef>,
        grantsByKey: Map<RemoteControllerKey, RemoteControllerGrant>,
        allSpecs: Collection<RemoteVerbSpec>,
        isAllDevicesMode: Boolean,
    ): RemoteGrantChangePlan = planRows(
        rows = listOf(row),
        levelForRow = { targetLevel },
        targetControllers = targetControllers,
        grantsByKey = grantsByKey,
        allSpecs = allSpecs,
        undoable = isAllDevicesMode,
    )

    fun planGroupChange(
        group: RemoteCommandTableGroup,
        targetLevel: RemoteAccessLevel,
        targetControllers: List<RemoteControllerTargetRef>,
        grantsByKey: Map<RemoteControllerKey, RemoteControllerGrant>,
        allSpecs: Collection<RemoteVerbSpec>,
    ): RemoteGrantChangePlan = planRows(
        rows = group.rows,
        levelForRow = { targetLevel },
        targetControllers = targetControllers,
        grantsByKey = grantsByKey,
        allSpecs = allSpecs,
        undoable = true,
    )

    fun planBulkAction(
        action: RemoteBulkAction,
        groups: List<RemoteCommandTableGroup>,
        selectedKey: RemoteControllerKey?,
        allControllers: List<RemoteControllerTargetRef>,
        grantsByKey: Map<RemoteControllerKey, RemoteControllerGrant>,
        allSpecs: Collection<RemoteVerbSpec>,
    ): RemoteGrantChangePlan {
        val rows = groups.flatMap(RemoteCommandTableGroup::rows)
        val targetControllers = when {
            action == RemoteBulkAction.COPY_TO_ALL -> allControllers.filterNot { it.key == selectedKey }
            selectedKey == null -> allControllers
            else -> allControllers.filter { it.key == selectedKey }
        }
        val sourceGrant = selectedKey?.let { grantsByKey[it] }
        val levelForRow: (RemoteCommandTableRow) -> RemoteAccessLevel = when (action) {
            RemoteBulkAction.NONE -> { _ -> RemoteAccessLevel.NO_ACCESS }
            RemoteBulkAction.SAFE -> { row ->
                if (row.riskClass == RemoteRiskClass.SAFE) RemoteAccessLevel.ALWAYS else RemoteAccessLevel.NO_ACCESS
            }
            RemoteBulkAction.ASK -> { _ -> RemoteAccessLevel.ASK }
            RemoteBulkAction.ALWAYS -> { _ -> RemoteAccessLevel.ALWAYS }
            RemoteBulkAction.COPY_TO_ALL -> { row -> rowLevel(row, sourceGrant, allSpecs) }
        }
        return planRows(
            rows = rows,
            levelForRow = levelForRow,
            targetControllers = targetControllers,
            grantsByKey = grantsByKey,
            allSpecs = allSpecs,
            undoable = true,
        )
    }

    private fun planRows(
        rows: List<RemoteCommandTableRow>,
        levelForRow: (RemoteCommandTableRow) -> RemoteAccessLevel,
        targetControllers: List<RemoteControllerTargetRef>,
        grantsByKey: Map<RemoteControllerKey, RemoteControllerGrant>,
        allSpecs: Collection<RemoteVerbSpec>,
        undoable: Boolean,
    ): RemoteGrantChangePlan {
        val updates = mutableListOf<RemoteControllerVerbUpdate>()
        val snapshots = LinkedHashMap<RemoteControllerKey, RemoteControllerGrant?>()
        val affectedKeys = mutableListOf<RemoteControllerKey>()
        val raisedClasses = LinkedHashSet<RemoteRiskClass>()
        var changedCells = 0

        for (ref in targetControllers) {
            val grant = grantsByKey[ref.key]
            val deviceChanges = LinkedHashMap<String, RemoteAccessLevel>()
            for (row in rows) {
                val current = rowLevel(row, grant, allSpecs)
                val target = if (row.confirmDevice && levelForRow(row) == RemoteAccessLevel.ALWAYS) {
                    RemoteAccessLevel.ASK
                } else {
                    levelForRow(row)
                }
                if (current != target) {
                    changedCells++
                    row.verbNames.forEach { deviceChanges[it] = target }
                    if (row.riskClass != RemoteRiskClass.SAFE &&
                        target == RemoteAccessLevel.ALWAYS &&
                        current != RemoteAccessLevel.ALWAYS
                    ) {
                        raisedClasses += row.riskClass
                    }
                }
            }
            if (deviceChanges.isNotEmpty()) {
                updates += RemoteControllerVerbUpdate(ref.deviceId, ref.deviceName, deviceChanges, ref.transport)
                snapshots[ref.key] = grant
                affectedKeys += ref.key
            }
        }
        val orderedRaised = RemoteRiskClass.entries.filter { it in raisedClasses }
        return RemoteGrantChangePlan(
            updates = updates,
            changedCellCount = changedCells,
            raisedNonSafeClasses = orderedRaised,
            undoable = undoable && changedCells > 0,
            beforeSnapshots = snapshots,
            affectedKeys = affectedKeys,
        )
    }
}
