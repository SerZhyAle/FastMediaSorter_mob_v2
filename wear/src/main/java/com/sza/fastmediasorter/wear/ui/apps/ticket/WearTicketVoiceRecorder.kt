package com.sza.fastmediasorter.wear.ui.apps.ticket

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import com.sza.fastmediasorter.wear.di.ApplicationScope
import com.sza.fastmediasorter.wear.di.IoDispatcher
import com.sza.fastmediasorter.wear.util.rethrowIfCancellation
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import javax.inject.Inject

private const val AUDIO_CHANNELS_MONO = 1
private const val AUDIO_SAMPLING_RATE_HZ = 44_100
private const val AUDIO_BIT_RATE = 64_000
private const val CACHE_DIR = "ticket_voice"

/**
 * FMSAND-5642: records a temporary AAC `.m4a` voice note for the watch debug ticket composer.
 * Modeled on `TicketVoiceRecordManager`: all MediaRecorder calls run off Main, and [release]
 * cleans up any active recorder or temp file on [cleanupScope].
 */
class WearTicketVoiceRecorder internal constructor(
    private val context: Context,
    private val cleanupScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val recorderFactory: (Context) -> MediaRecorder,
    private val cacheDirProvider: () -> File,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        @ApplicationScope cleanupScope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        context = context,
        cleanupScope = cleanupScope,
        ioDispatcher = ioDispatcher,
        recorderFactory = ::createMediaRecorder,
        cacheDirProvider = { File(context.cacheDir, CACHE_DIR) },
    )

    private val stateLock = Any()
    private var recorder: MediaRecorder? = null
    private var output: File? = null
    private var starting = false
    private var released = false

    suspend fun start(): Boolean = withContext(ioDispatcher) {
        val allowed = synchronized(stateLock) {
            if (released || recorder != null || starting) {
                false
            } else {
                starting = true
                true
            }
        }
        if (!allowed) return@withContext false

        val dir = cacheDirProvider().apply { mkdirs() }
        val file = File(dir, "watch_voice_${System.currentTimeMillis()}.m4a")
        val created = recorderFactory(context)
        val started = configureAndStart(created, file)
        if (!started) {
            synchronized(stateLock) { starting = false }
            created.release()
            file.delete()
            return@withContext false
        }

        val aborted = synchronized(stateLock) {
            starting = false
            if (released) {
                true
            } else {
                recorder = created
                output = file
                false
            }
        }
        if (aborted) {
            stopAndReleaseQuietly(created)
            file.delete()
            return@withContext false
        }
        true
    }

    private fun configureAndStart(created: MediaRecorder, file: File): Boolean = try {
        created.setAudioSource(MediaRecorder.AudioSource.MIC)
        created.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        created.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        created.setAudioChannels(AUDIO_CHANNELS_MONO)
        created.setAudioSamplingRate(AUDIO_SAMPLING_RATE_HZ)
        created.setAudioEncodingBitRate(AUDIO_BIT_RATE)
        created.setOutputFile(file.absolutePath)
        created.prepare()
        created.start()
        true
    } catch (error: IOException) {
        Timber.w(error, "Watch ticket voice note could not start")
        false
    } catch (error: IllegalStateException) {
        Timber.w(error, "Watch ticket voice note could not start")
        false
    }

    suspend fun stop(): File? = withContext(ioDispatcher) {
        val pair = synchronized(stateLock) {
            val current = recorder
            val currentFile = output
            recorder = null
            output = null
            if (current == null) null else current to currentFile
        } ?: return@withContext null

        val (active, file) = pair
        val finished = runCatching { active.stop() }
            .onFailure { error ->
                error.rethrowIfCancellation()
                Timber.w(error, "Watch ticket voice note stopped before any audio")
            }
            .isSuccess
        active.release()
        val usable = file?.takeIf { finished && it.length() > 0L }
        if (usable == null) file?.delete()
        usable
    }

    fun discardFile(file: File?) {
        if (file == null) return
        cleanupScope.launch(ioDispatcher) {
            file.delete()
        }
    }

    fun release() {
        val (active, file) = synchronized(stateLock) {
            released = true
            val current = recorder
            val currentFile = output
            recorder = null
            output = null
            current to currentFile
        }
        if (active == null && file == null) return
        cleanupScope.launch(ioDispatcher) {
            if (active != null) stopAndReleaseQuietly(active)
            file?.delete()
        }
    }

    private fun stopAndReleaseQuietly(active: MediaRecorder) {
        runCatching { active.stop() }
            .onFailure { Timber.w(it, "Watch ticket voice note stopped before any audio") }
        active.release()
    }

    private companion object {
        @Suppress("DEPRECATION")
        fun createMediaRecorder(context: Context): MediaRecorder =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else MediaRecorder()
    }
}
