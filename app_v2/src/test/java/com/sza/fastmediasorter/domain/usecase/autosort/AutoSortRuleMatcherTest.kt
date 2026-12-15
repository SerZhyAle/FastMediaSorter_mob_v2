package com.sza.fastmediasorter.domain.usecase.autosort

import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.autosort.AutoSortAction
import com.sza.fastmediasorter.domain.model.autosort.AutoSortMediaFlags
import com.sza.fastmediasorter.domain.model.autosort.AutoSortNameMatchMode
import com.sza.fastmediasorter.domain.model.autosort.AutoSortRule
import com.sza.fastmediasorter.domain.model.autosort.AutoSortSubfolderMode
import com.sza.fastmediasorter.testing.createMediaFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

private const val NOW_MS = 1_700_000_000_000L
private const val FIVE_DAYS = 5
private const val TWO_DAYS = 2
private const val MIN_SIZE_BYTES = 1_000L
private const val MAX_SIZE_BYTES = 5_000L
private const val SMALL_SIZE_BYTES = 2_000L
private const val OVERSIZED_BYTES = 8_000L

class AutoSortRuleMatcherTest {

    @Test
    fun `matches filters by media type, name pattern, size range, and age`() {
        val rule = AutoSortRule(
            id = 1L,
            name = "Screenshots",
            sourceResourceId = 10L,
            mediaTypesMask = AutoSortMediaFlags.PHOTOS,
            namePattern = "Screenshot",
            nameMatchMode = AutoSortNameMatchMode.STARTS_WITH,
            minSizeBytes = MIN_SIZE_BYTES,
            maxSizeBytes = MAX_SIZE_BYTES,
            minAgeDays = TWO_DAYS,
            maxAgeDays = null,
            action = AutoSortAction.MOVE,
            targetResourceId = 20L,
        )
        val matchingFile = createMediaFile(
            name = "screenshot_2026.png",
            type = MediaType.IMAGE,
            size = SMALL_SIZE_BYTES,
            createdDate = NOW_MS - TimeUnit.DAYS.toMillis(FIVE_DAYS.toLong()),
        )
        val tooRecentFile = matchingFile.copy(createdDate = NOW_MS)
        val tooLargeFile = matchingFile.copy(size = OVERSIZED_BYTES)
        val wrongNameFile = matchingFile.copy(name = "IMG_screenshot.png")
        val wrongTypeFile = matchingFile.copy(type = MediaType.VIDEO)

        assertTrue(AutoSortRuleMatcher.matches(rule, matchingFile, NOW_MS))
        assertFalse(AutoSortRuleMatcher.matches(rule, tooRecentFile, NOW_MS))
        assertFalse(AutoSortRuleMatcher.matches(rule, tooLargeFile, NOW_MS))
        assertFalse(AutoSortRuleMatcher.matches(rule, wrongNameFile, NOW_MS))
        assertFalse(AutoSortRuleMatcher.matches(rule, wrongTypeFile, NOW_MS))
        assertFalse(AutoSortRuleMatcher.matches(rule.copy(isEnabled = false), matchingFile, NOW_MS))
    }

    @Test
    fun `resolveRelativeSubfolders combines explicit subfolder and date segments`() {
        val rule = AutoSortRule(
            id = 2L,
            name = "By month",
            sourceResourceId = 10L,
            action = AutoSortAction.COPY,
            targetResourceId = 20L,
            targetSubfolder = "Camera/Trips",
            subfolderMode = AutoSortSubfolderMode.YEAR_MONTH,
        )
        val file = createMediaFile(exifDateTime = NOW_MS)
        val segments = AutoSortRuleMatcher.resolveRelativeSubfolders(rule, file)

        assertEquals(listOf("Camera", "Trips", "2023", "11"), segments)
    }

    @Test
    fun `resolveTargetFileName appends counter suffix on conflict`() {
        val existing = setOf("photo.jpg", "photo (2).jpg")
        val reserved = mutableSetOf<String>()

        val (firstResolved, firstRenamed) = AutoSortRuleMatcher.resolveTargetFileName(
            desiredName = "photo.jpg",
            existingNames = existing,
            reservedNamesLower = reserved,
        )
        val (secondResolved, secondRenamed) = AutoSortRuleMatcher.resolveTargetFileName(
            desiredName = "photo.jpg",
            existingNames = existing,
            reservedNamesLower = reserved,
        )

        assertEquals("photo (3).jpg", firstResolved)
        assertTrue(firstRenamed)
        assertEquals("photo (4).jpg", secondResolved)
        assertTrue(secondRenamed)
    }
}
