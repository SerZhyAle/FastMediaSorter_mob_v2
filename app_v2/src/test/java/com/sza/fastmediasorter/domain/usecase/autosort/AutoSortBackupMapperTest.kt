package com.sza.fastmediasorter.domain.usecase.autosort

import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.ScheduledOpType
import com.sza.fastmediasorter.domain.model.autosort.AutoSortAction
import com.sza.fastmediasorter.domain.model.autosort.AutoSortMediaFlags
import com.sza.fastmediasorter.domain.model.autosort.AutoSortNameMatchMode
import com.sza.fastmediasorter.domain.model.autosort.AutoSortRule
import com.sza.fastmediasorter.domain.model.autosort.AutoSortSubfolderMode
import com.sza.fastmediasorter.domain.usecase.BackupMapper
import com.sza.fastmediasorter.testing.createMediaResource
import com.sza.fastmediasorter.testing.createScheduledOperation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

private const val MIN_SIZE = 10_000L
private const val MAX_SIZE = 500_000L

class AutoSortBackupMapperTest {

    private val source = createMediaResource(
        id = 1L,
        name = "Downloads",
        path = "/storage/emulated/0/Download",
        type = ResourceType.LOCAL,
    )
    private val target = createMediaResource(
        id = 2L,
        name = "Pictures",
        path = "/storage/emulated/0/Pictures",
        type = ResourceType.LOCAL,
    )

    @Test
    fun `auto sort rule round-trips through backup and entity mappers`() {
        val rule = AutoSortRule(
            id = 5L,
            name = "Screenshots",
            sourceResourceId = 1L,
            priorityOrder = 2,
            isEnabled = true,
            mediaTypesMask = AutoSortMediaFlags.PHOTOS,
            namePattern = "Screenshot",
            nameMatchMode = AutoSortNameMatchMode.STARTS_WITH,
            minSizeBytes = MIN_SIZE,
            maxSizeBytes = MAX_SIZE,
            minAgeDays = 1,
            maxAgeDays = 30,
            action = AutoSortAction.MOVE,
            targetResourceId = 2L,
            targetSubfolder = "Screenshots",
            subfolderMode = AutoSortSubfolderMode.YEAR_MONTH,
            createdAt = 1_000L,
            updatedAt = 2_000L,
        )

        val backup = BackupMapper.toBackupAutoSortRule(rule, mapOf(1L to source, 2L to target))
        assertNotNull(backup)

        val restored = BackupMapper.toAutoSortRule(
            backup!!,
            mapOf(source.path to source, target.path to target),
        )
        assertNotNull(restored)
        assertEquals(rule.name, restored!!.name)
        assertEquals(1L, restored.sourceResourceId)
        assertEquals(2L, restored.targetResourceId)
        assertEquals(AutoSortNameMatchMode.STARTS_WITH, restored.nameMatchMode)
        assertEquals(AutoSortSubfolderMode.YEAR_MONTH, restored.subfolderMode)
        assertEquals(AutoSortAction.MOVE, restored.action)
        assertEquals("Screenshots", restored.targetSubfolder)

        val entity = BackupMapper.toAutoSortRuleEntity(restored)
        assertEquals(rule.name, entity.name)
        assertEquals(rule.mediaTypesMask, entity.mediaTypesMask)
    }

    @Test
    fun `scheduled auto sort operation round-trips without targetResourceId`() {
        val op = createScheduledOperation(
            id = 7L,
            sourceResourceId = 1L,
            operationType = ScheduledOpType.AUTO_SORT_RULES,
            targetResourceId = null,
        )
        val backup = BackupMapper.toBackupScheduledOperation(op, mapOf(1L to source))
        assertNotNull(backup)

        val restored = BackupMapper.toScheduledOperation(backup!!, mapOf(source.path to source))
        assertNotNull(restored)
        assertEquals(ScheduledOpType.AUTO_SORT_RULES, restored!!.operationType)
        assertEquals(1L, restored.sourceResourceId)
        assertNull(restored.targetResourceId)
    }
}
