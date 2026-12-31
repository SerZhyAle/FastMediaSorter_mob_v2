package com.sza.fastmediasorter.wear.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.sza.fastmediasorter.wear.domain.model.WearNowPlaying
import com.sza.fastmediasorter.wear.domain.model.WearNowPlayingFileTarget
import com.sza.fastmediasorter.wear.domain.model.normalizeWearStreamUrl
import com.sza.fastmediasorter.wear.domain.repository.WearNowPlayingRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

private val Context.nowPlayingDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "wear_now_playing",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * S2044 / S2047: DataStore implementation storing now-playing state in its own isolated file.
 */
@Singleton
class WearNowPlayingRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context
) : WearNowPlayingRepository {

    private object PreferencesKeys {
        val TITLE = stringPreferencesKey("title")
        val SUBTITLE = stringPreferencesKey("subtitle")
        val IS_PLAYING = booleanPreferencesKey("is_playing")
        val UPDATED_AT = longPreferencesKey("updated_at")
        val STREAM_URL = stringPreferencesKey("stream_url")
        val FILE_URI = stringPreferencesKey("file_uri")
        val FILE_NAME = stringPreferencesKey("file_name")
        val FILE_MIME_TYPE = stringPreferencesKey("file_mime_type")
        val FILE_SOURCE_ID = stringPreferencesKey("file_source_id")
    }

    // Clear any is_playing flag left by a killed process once before the first read or write.
    private val staleFlagMutex = Mutex()

    @Volatile
    private var staleFlagCleared = false

    private suspend fun ensureStaleFlagCleared() {
        if (staleFlagCleared) return
        staleFlagMutex.withLock {
            if (staleFlagCleared) return
            context.nowPlayingDataStore.edit { prefs ->
                if (prefs[PreferencesKeys.IS_PLAYING] == true) {
                    prefs[PreferencesKeys.IS_PLAYING] = false
                    prefs[PreferencesKeys.UPDATED_AT] = System.currentTimeMillis()
                }
            }
            staleFlagCleared = true
        }
    }

    override val nowPlaying: Flow<WearNowPlaying> = context.nowPlayingDataStore.data
        .onStart { ensureStaleFlagCleared() }
        .map { prefs ->
            val title = prefs[PreferencesKeys.TITLE].orEmpty()
            if (title.isBlank()) {
                WearNowPlaying.EMPTY
            } else {
                val fileUri = prefs[PreferencesKeys.FILE_URI]?.takeIf { it.isNotBlank() }
                val fileName = prefs[PreferencesKeys.FILE_NAME]?.takeIf { it.isNotBlank() }
                val fileMimeType = prefs[PreferencesKeys.FILE_MIME_TYPE]?.takeIf { it.isNotBlank() }
                val fileTarget = if (fileUri != null && fileName != null && fileMimeType != null) {
                    WearNowPlayingFileTarget(
                        uri = fileUri,
                        name = fileName,
                        mimeType = fileMimeType,
                        sourceId = prefs[PreferencesKeys.FILE_SOURCE_ID]?.takeIf { it.isNotBlank() }
                    )
                } else {
                    null
                }
                WearNowPlaying(
                    title = title,
                    subtitle = prefs[PreferencesKeys.SUBTITLE],
                    isPlaying = prefs[PreferencesKeys.IS_PLAYING] ?: false,
                    updatedAtEpochMs = prefs[PreferencesKeys.UPDATED_AT] ?: 0L,
                    streamUrl = prefs[PreferencesKeys.STREAM_URL]?.takeIf { it.isNotBlank() },
                    fileTarget = fileTarget
                )
            }
        }

    override suspend fun setNowPlaying(
        title: String,
        subtitle: String?,
        streamUrl: String?,
        fileTarget: WearNowPlayingFileTarget?
    ) {
        ensureStaleFlagCleared()
        context.nowPlayingDataStore.edit { prefs ->
            prefs[PreferencesKeys.TITLE] = title
            if (subtitle != null) {
                prefs[PreferencesKeys.SUBTITLE] = subtitle
            } else {
                prefs.remove(PreferencesKeys.SUBTITLE)
            }
            val normalizedStreamUrl = streamUrl?.takeIf { it.isNotBlank() }?.let(::normalizeWearStreamUrl)
            val validFileTarget = fileTarget?.takeIf {
                it.uri.isNotBlank() && it.name.isNotBlank() && it.mimeType.isNotBlank()
            }
            if (normalizedStreamUrl != null) {
                prefs[PreferencesKeys.STREAM_URL] = normalizedStreamUrl
                clearFileTargetKeys(prefs)
            } else if (validFileTarget != null) {
                prefs.remove(PreferencesKeys.STREAM_URL)
                prefs[PreferencesKeys.FILE_URI] = validFileTarget.uri
                prefs[PreferencesKeys.FILE_NAME] = validFileTarget.name
                prefs[PreferencesKeys.FILE_MIME_TYPE] = validFileTarget.mimeType
                val sourceId = validFileTarget.sourceId?.takeIf { it.isNotBlank() }
                if (sourceId != null) {
                    prefs[PreferencesKeys.FILE_SOURCE_ID] = sourceId
                } else {
                    prefs.remove(PreferencesKeys.FILE_SOURCE_ID)
                }
            } else {
                prefs.remove(PreferencesKeys.STREAM_URL)
                clearFileTargetKeys(prefs)
            }
            prefs[PreferencesKeys.IS_PLAYING] = true
            prefs[PreferencesKeys.UPDATED_AT] = System.currentTimeMillis()
        }
    }

    private fun clearFileTargetKeys(prefs: androidx.datastore.preferences.core.MutablePreferences) {
        prefs.remove(PreferencesKeys.FILE_URI)
        prefs.remove(PreferencesKeys.FILE_NAME)
        prefs.remove(PreferencesKeys.FILE_MIME_TYPE)
        prefs.remove(PreferencesKeys.FILE_SOURCE_ID)
    }

    override suspend fun setPlaying(isPlaying: Boolean) {
        ensureStaleFlagCleared()
        context.nowPlayingDataStore.edit { prefs ->
            prefs[PreferencesKeys.IS_PLAYING] = isPlaying
            prefs[PreferencesKeys.UPDATED_AT] = System.currentTimeMillis()
        }
    }

    override suspend fun clearPlayingFlag() {
        staleFlagMutex.withLock {
            context.nowPlayingDataStore.edit { prefs ->
                prefs[PreferencesKeys.IS_PLAYING] = false
                prefs[PreferencesKeys.UPDATED_AT] = System.currentTimeMillis()
            }
            staleFlagCleared = true
        }
    }
}
