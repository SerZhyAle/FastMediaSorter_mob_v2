package com.sza.fastmediasorter.ui.browse.managers

import androidx.lifecycle.SavedStateHandle
import com.sza.fastmediasorter.data.common.MediaTypeUtils
import com.sza.fastmediasorter.domain.model.FileFilter
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.strategy.WearWatchResourceStrategy
import com.sza.fastmediasorter.ui.browse.BrowseState
import com.sza.fastmediasorter.ui.player.PlayerActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM tests for S5314:
 * - empty-state reason prioritization when search/session filters hide existing scanned files
 * - FileFilter.matches predicate parity
 * - PlayerActivity.readFileFilter SavedStateHandle round-trip
 * - extensionless all-files classification with generic MIME
 */
class BrowseSearchEmptyStateAndFilterTest {

    @Test
    fun `search query with scanned files beats size filter count`() {
        val state = BrowseState(
            totalFileCount = SAMPLE_FILE_COUNT,
            filteredOutCount = SAMPLE_FILE_COUNT,
            filter = FileFilter(nameContains = "without")
        )
        assertEquals(BrowseEmptyStateReason.SEARCH_NO_MATCH, resolveBrowseEmptyStateReason(state))
    }

    @Test
    fun `search query on truly size-emptied folder keeps size filtered reason`() {
        val state = BrowseState(
            totalFileCount = 0,
            filteredOutCount = SAMPLE_FILE_COUNT,
            filter = FileFilter(nameContains = "without")
        )
        assertEquals(BrowseEmptyStateReason.SIZE_FILTERED, resolveBrowseEmptyStateReason(state))
    }

    @Test
    fun `search query on empty folder without size suppression reports search no match`() {
        val state = BrowseState(
            totalFileCount = 0,
            filteredOutCount = 0,
            filter = FileFilter(nameContains = "without")
        )
        assertEquals(BrowseEmptyStateReason.SEARCH_NO_MATCH, resolveBrowseEmptyStateReason(state))
    }

    @Test
    fun `non-search session filter with scanned files reports empty instead of size filtered`() {
        val state = BrowseState(
            totalFileCount = SAMPLE_FILE_COUNT,
            filteredOutCount = SAMPLE_FILE_COUNT,
            filter = FileFilter(mediaTypes = setOf(MediaType.VIDEO))
        )
        assertEquals(BrowseEmptyStateReason.EMPTY, resolveBrowseEmptyStateReason(state))
    }

    @Test
    fun `no filter with type gated files reports type gated`() {
        val state = BrowseState(
            totalFileCount = 0,
            typeGatedOutCount = SAMPLE_GATED_COUNT
        )
        assertEquals(BrowseEmptyStateReason.TYPE_GATED, resolveBrowseEmptyStateReason(state))
    }

    @Test
    fun `empty watch reports an empty watch and a search on it reports no match`() {
        val watch = MediaResource(
            name = "Watch",
            path = WearWatchResourceStrategy.WATCH_RESOURCE_PATH,
            type = ResourceType.WEAR_WATCH
        )
        val searched = BrowseState(
            resource = watch,
            totalFileCount = SAMPLE_FILE_COUNT,
            filter = FileFilter(nameContains = "without")
        )
        assertEquals(BrowseEmptyStateReason.WATCH_EMPTY, resolveBrowseEmptyStateReason(BrowseState(resource = watch)))
        assertEquals(BrowseEmptyStateReason.SEARCH_NO_MATCH, resolveBrowseEmptyStateReason(searched))
    }

    @Test
    fun `fileFilter matches checks name date size and media types`() {
        val match = MediaFile(
            name = "Sample_Movie_HD.MOV",
            path = "/storage/Sample_Movie_HD.MOV",
            size = TWO_MB_BYTES,
            createdDate = MID_TIMESTAMP,
            type = MediaType.VIDEO
        )
        val filter = FileFilter(
            nameContains = "movie",
            minDate = MIN_TIMESTAMP,
            maxDate = MAX_TIMESTAMP,
            minSizeMb = ONE_MB,
            maxSizeMb = THREE_MB,
            mediaTypes = setOf(MediaType.VIDEO, MediaType.IMAGE)
        )

        assertTrue(filter.matches(match))
        assertFalse(filter.matches(match.copy(name = "other.mov")))
        assertFalse(filter.matches(match.copy(createdDate = MIN_TIMESTAMP - 1L)))
        assertFalse(filter.matches(match.copy(createdDate = MAX_TIMESTAMP + 1L)))
        assertFalse(filter.matches(match.copy(size = HALF_MB_BYTES)))
        assertFalse(filter.matches(match.copy(size = FOUR_MB_BYTES)))
        assertFalse(filter.matches(match.copy(type = MediaType.AUDIO)))
        assertTrue(FileFilter(nameContains = "   ").matches(match))
    }

    @Test
    fun `readFileFilter parses valid fields and ignores unknown media types`() {
        val handle = SavedStateHandle(
            mapOf(
                PlayerActivity.EXTRA_FILTER_NAME_CONTAINS to "mov",
                PlayerActivity.EXTRA_FILTER_MIN_DATE to MIN_TIMESTAMP,
                PlayerActivity.EXTRA_FILTER_MAX_DATE to MAX_TIMESTAMP,
                PlayerActivity.EXTRA_FILTER_MIN_SIZE_MB to ONE_MB,
                PlayerActivity.EXTRA_FILTER_MAX_SIZE_MB to THREE_MB,
                PlayerActivity.EXTRA_FILTER_MEDIA_TYPES to arrayListOf("VIDEO", "UNKNOWN_FUTURE_TYPE")
            )
        )

        val parsed = PlayerActivity.readFileFilter(handle)
        assertEquals(
            FileFilter(
                nameContains = "mov",
                minDate = MIN_TIMESTAMP,
                maxDate = MAX_TIMESTAMP,
                minSizeMb = ONE_MB,
                maxSizeMb = THREE_MB,
                mediaTypes = setOf(MediaType.VIDEO)
            ),
            parsed
        )
        assertNull(PlayerActivity.readFileFilter(SavedStateHandle()))
        assertNull(
            PlayerActivity.readFileFilter(
                SavedStateHandle(mapOf(PlayerActivity.EXTRA_FILTER_NAME_CONTAINS to "  "))
            )
        )
    }

    @Test
    fun `browsable allFiles helper includes extensionless file with octet-stream mime only when allFiles is on`() {
        assertEquals(
            MediaType.TEXT,
            MediaTypeUtils.getBrowsableMediaTypeForAllFiles(
                "application/octet-stream",
                "file_without_extension",
                isAllFilesMode = true
            )
        )
        assertNull(
            MediaTypeUtils.getBrowsableMediaTypeForAllFiles(
                "application/octet-stream",
                "file_without_extension",
                isAllFilesMode = false
            )
        )
    }

    private companion object {
        const val SAMPLE_FILE_COUNT = 53
        const val SAMPLE_GATED_COUNT = 7
        const val MIN_TIMESTAMP = 1_000L
        const val MID_TIMESTAMP = 2_000L
        const val MAX_TIMESTAMP = 3_000L
        const val ONE_MB = 1.0f
        const val THREE_MB = 3.0f
        const val HALF_MB_BYTES = 512L * 1024L
        const val TWO_MB_BYTES = 2L * 1024L * 1024L
        const val FOUR_MB_BYTES = 4L * 1024L * 1024L
    }
}
