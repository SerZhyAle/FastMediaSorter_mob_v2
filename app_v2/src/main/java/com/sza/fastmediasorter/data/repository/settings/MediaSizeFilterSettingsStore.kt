package com.sza.fastmediasorter.data.repository.settings

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import com.sza.fastmediasorter.domain.model.AppSettings

/**
 * Owns persistence of the media file-size filter bounds (image and video min/max).
 *
 * Extracted from SettingsRepositoryImpl as a single named responsibility. Public
 * `AppSettings` shape and persisted key strings are unchanged - behaviour-preserving.
 */
object MediaSizeFilterSettingsStore {

    private val KEY_IMAGE_SIZE_MIN = longPreferencesKey("image_size_min")
    private val KEY_IMAGE_SIZE_MAX = longPreferencesKey("image_size_max")
    private val KEY_VIDEO_SIZE_MIN = longPreferencesKey("video_size_min")
    private val KEY_VIDEO_SIZE_MAX = longPreferencesKey("video_size_max")
    private val KEY_VIDEO_SIZE_MAX_LIFTED = booleanPreferencesKey("video_size_max_lifted")

    private const val DEFAULT_VIDEO_SIZE_MAX = 107374182400L
    private const val OLD_LIMIT_HALF_GB = 512000L * 1024L
    private const val OLD_LIMIT_ONE_GB = 1048576L * 1024L
    private const val OLD_LIMIT_TWO_GB = 2000000L * 1024L

    /**
     * Limits the device profiles wrote before 2026-12-30: 0.5, 1 and 2 GB. They hid ordinary films
     * that nobody had asked to hide, so such a stored value is read as the default, once.
     */
    private val OLD_PROFILE_VIDEO_LIMITS = setOf(OLD_LIMIT_HALF_GB, OLD_LIMIT_ONE_GB, OLD_LIMIT_TWO_GB)

    /** Media size-filter fields read from DataStore, ready for [AppSettings]. */
    data class Values(
        val imageSizeMin: Long,
        val imageSizeMax: Long,
        val videoSizeMin: Long,
        val videoSizeMax: Long,
    )

    fun read(preferences: Preferences): Values = Values(
        imageSizeMin = preferences[KEY_IMAGE_SIZE_MIN] ?: 1024L,
        imageSizeMax = preferences[KEY_IMAGE_SIZE_MAX] ?: 10485760L,
        videoSizeMin = preferences[KEY_VIDEO_SIZE_MIN] ?: AppSettings.DEFAULT_VIDEO_SIZE_MIN,
        videoSizeMax = readVideoSizeMax(preferences),
    )

    private fun readVideoSizeMax(preferences: Preferences): Long {
        val stored = preferences[KEY_VIDEO_SIZE_MAX] ?: return DEFAULT_VIDEO_SIZE_MAX
        val lifted = preferences[KEY_VIDEO_SIZE_MAX_LIFTED] == true
        return if (!lifted && stored in OLD_PROFILE_VIDEO_LIMITS) DEFAULT_VIDEO_SIZE_MAX else stored
    }

    fun write(preferences: MutablePreferences, settings: AppSettings) {
        preferences[KEY_IMAGE_SIZE_MIN] = settings.imageSizeMin
        preferences[KEY_IMAGE_SIZE_MAX] = settings.imageSizeMax
        preferences[KEY_VIDEO_SIZE_MIN] = settings.videoSizeMin
        preferences[KEY_VIDEO_SIZE_MAX] = settings.videoSizeMax
        preferences[KEY_VIDEO_SIZE_MAX_LIFTED] = true
    }
}
