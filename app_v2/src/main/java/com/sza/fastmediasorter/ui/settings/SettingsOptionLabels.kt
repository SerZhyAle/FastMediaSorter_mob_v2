package com.sza.fastmediasorter.ui.settings

import androidx.annotation.StringRes
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.PrefetchCacheMultiplier
import com.sza.fastmediasorter.domain.model.ResourceGridCellSize
import com.sza.fastmediasorter.domain.model.SortMode
import com.sza.fastmediasorter.domain.model.StreamingCacheCleanupMode

/**
 * Label resources of the settings choice rows whose options are filled from code.
 *
 * The owning fragment and the settings search index read the same list, so an option added to a row
 * becomes searchable with it. Every list is in the row's visible order: the rows map a picked position
 * back to the persisted value, so reordering a list changes what a pick stores.
 */
object SettingsOptionLabels {

    private const val TTL_OFF = 0
    private const val TTL_ONE_DAY = 1
    private const val TTL_THREE_DAYS = 3
    private const val TTL_ONE_WEEK = 7
    private const val TTL_ONE_MONTH = 30

    /**
     * S0594: only the media-type-agnostic modes are offered as the playback default. The explicit list
     * keeps the `SortMode` declaration order free for persistence concerns.
     */
    val playbackSortModes: List<SortMode> = listOf(
        SortMode.RANDOM,
        SortMode.NAME_ASC,
        SortMode.NAME_DESC,
        SortMode.DATE_ASC,
        SortMode.DATE_DESC,
        SortMode.SIZE_ASC,
        SortMode.SIZE_DESC,
        SortMode.MANUAL
    )

    /** Index-aligned with `StreamDefaultSort.entries`. */
    val streamsSort: List<Int> = listOf(
        R.string.streams_sort_name,
        R.string.streams_sort_topic,
        R.string.streams_sort_language,
        R.string.streams_sort_country,
        R.string.streams_sort_recent
    )

    /** Index-aligned with `StreamMediaTypeFilter.entries`. */
    val streamsMediaFilter: List<Int> = listOf(
        R.string.streams_filter_all,
        R.string.streams_filter_media_audio,
        R.string.streams_filter_media_video
    )

    /** Index-aligned with `StreamsCatalogRefreshPolicy.entries`. */
    val streamsCatalogRefresh: List<Int> = listOf(
        R.string.settings_streams_catalog_refresh_manual,
        R.string.settings_streams_catalog_refresh_on_open,
        R.string.settings_streams_catalog_refresh_wifi
    )

    /** Index-aligned with `StreamTrackLanguage.entries`; shared by the audio and subtitle rows. */
    val streamsTrackLanguage: List<Int> = listOf(
        R.string.language_default,
        R.string.language_english,
        R.string.language_russian,
        R.string.language_ukrainian
    )

    /** Index-aligned with the halo speeds of the Images tab. */
    val letterboxHaloSpeed: List<Int> = listOf(
        R.string.pref_letterbox_halo_speed_slow,
        R.string.pref_letterbox_halo_speed_medium,
        R.string.pref_letterbox_halo_speed_fast
    )

    /** Index-aligned with the empty-state mode keys of the Audio tab. */
    val audioEmptyState: List<Int> = listOf(
        R.string.audio_empty_state_none,
        R.string.audio_empty_state_avd_pulse,
        R.string.audio_empty_state_canvas_bars,
        R.string.audio_empty_state_canvas_waves,
        R.string.audio_empty_state_visualization
    )

    /** Persisted key to label. */
    val ocrFontSizes: List<Pair<String, Int>> = listOf(
        "AUTO" to R.string.font_size_auto,
        "MINIMUM" to R.string.font_size_minimum,
        "SMALL" to R.string.font_size_small,
        "MEDIUM" to R.string.font_size_medium,
        "LARGE" to R.string.font_size_large,
        "HUGE" to R.string.font_size_huge
    )

    /** Persisted key to label. */
    val ocrFontFamilies: List<Pair<String, Int>> = listOf(
        "DEFAULT" to R.string.font_family_default,
        "SERIF" to R.string.font_family_serif,
        "MONOSPACE" to R.string.font_family_monospace
    )

    /** Retention in days to label. */
    val streamingTtl: List<Pair<Int, Int>> = listOf(
        TTL_OFF to R.string.pref_streaming_ttl_off,
        TTL_ONE_DAY to R.string.pref_streaming_ttl_1d,
        TTL_THREE_DAYS to R.string.pref_streaming_ttl_3d,
        TTL_ONE_WEEK to R.string.pref_streaming_ttl_7d,
        TTL_ONE_MONTH to R.string.pref_streaming_ttl_30d
    )

    @StringRes
    fun sortModeLabel(mode: SortMode): Int = when (mode) {
        SortMode.MANUAL -> R.string.sort_mode_manual
        SortMode.NAME_ASC -> R.string.sort_mode_name_asc
        SortMode.NAME_DESC -> R.string.sort_mode_name_desc
        SortMode.DATE_ASC -> R.string.sort_mode_date_asc
        SortMode.DATE_DESC -> R.string.sort_mode_date_desc
        SortMode.SIZE_ASC -> R.string.sort_mode_size_asc
        SortMode.SIZE_DESC -> R.string.sort_mode_size_desc
        SortMode.TYPE_ASC -> R.string.sort_mode_type_asc
        SortMode.TYPE_DESC -> R.string.sort_mode_type_desc
        SortMode.ARTIST_ASC -> R.string.sort_mode_artist_asc
        SortMode.ARTIST_DESC -> R.string.sort_mode_artist_desc
        SortMode.TITLE_ASC -> R.string.sort_mode_title_asc
        SortMode.TITLE_DESC -> R.string.sort_mode_title_desc
        SortMode.DURATION_ASC -> R.string.sort_mode_duration_asc
        SortMode.DURATION_DESC -> R.string.sort_mode_duration_desc
        SortMode.DATE_TAKEN_ASC -> R.string.sort_mode_date_taken_asc
        SortMode.DATE_TAKEN_DESC -> R.string.sort_mode_date_taken_desc
        SortMode.RANDOM -> R.string.sort_mode_random
    }

    @StringRes
    fun gridCellSizeLabel(size: ResourceGridCellSize): Int = when (size) {
        ResourceGridCellSize.SMALL -> R.string.pref_resource_grid_cell_size_small
        ResourceGridCellSize.MEDIUM -> R.string.pref_resource_grid_cell_size_medium
        ResourceGridCellSize.LARGE -> R.string.pref_resource_grid_cell_size_large
    }

    @StringRes
    fun prefetchCacheLabel(multiplier: PrefetchCacheMultiplier): Int = when (multiplier) {
        PrefetchCacheMultiplier.LESS -> R.string.pref_prefetch_cache_less
        PrefetchCacheMultiplier.AUTO -> R.string.pref_prefetch_cache_auto
        PrefetchCacheMultiplier.MORE -> R.string.pref_prefetch_cache_more
    }

    @StringRes
    fun streamingCleanupLabel(mode: StreamingCacheCleanupMode): Int = when (mode) {
        StreamingCacheCleanupMode.ASK -> R.string.pref_streaming_cleanup_ask
        StreamingCacheCleanupMode.AUTO_DELETE -> R.string.pref_streaming_cleanup_auto_delete
        StreamingCacheCleanupMode.AUTO_KEEP -> R.string.pref_streaming_cleanup_auto_keep
    }
}
