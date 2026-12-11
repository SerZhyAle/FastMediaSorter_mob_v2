package com.sza.fastmediasorter.ui.settings.ticket.helpers

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Build
import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.util.getPackageInfoCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import javax.inject.Inject

/**
 * S4554: records the ticket's voice note as AAC in MPEG-4 (`.m4a`, role `voice`) into the cache.
 *
 * The file is copied into the outbox when the ticket is sent, so the cache copy is disposable;
 * [release] discards an unfinished recording off the main thread when the host goes away.
 */
class TicketVoiceRecordManager internal constructor(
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

    val isRecording: Boolean
        get() = synchronized(stateLock) { recorder != null }

    /** Whether this build declares the microphone permission at all - `photos` does not. */
    fun isAvailable(): Boolean = runCatching {
        context.packageManager.getPackageInfoCompat(context.packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions.orEmpty().contains(Manifest.permission.RECORD_AUDIO)
    }.getOrDefault(false)

    /** Start a new recording on IO; returns false when the recorder could not start or was released. */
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
        val file = File(dir, "voice-note-${System.currentTimeMillis()}.m4a")
        val created = recorderFactory(context)
        try {
            created.setAudioSource(MediaRecorder.AudioSource.MIC)
            created.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            created.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            created.setOutputFile(file.absolutePath)
            created.prepare()
            created.start()
        } catch (error: IOException) {
            Timber.w(error, "Ticket voice note could not start")
            synchronized(stateLock) { starting = false }
            created.release()
            file.delete()
            return@withContext false
        } catch (error: IllegalStateException) {
            Timber.w(error, "Ticket voice note could not start")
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

    /** Stop on IO and return the finished file, or null when nothing usable was recorded. */
    suspend fun stop(): File? = withContext(ioDispatcher) {
        val (active, file) = synchronized(stateLock) {
            val current = recorder ?: return@withContext null
            val currentFile = output
            recorder = null
            output = null
            current to currentFile
        }
        val finished = runCatching { active.stop() }
            .onFailure { error ->
                error.rethrowIfCancellation()
                Timber.w(error, "Ticket voice note stopped before any audio")
            }
            .isSuccess
        active.release()
        val usable = file?.takeIf { finished && it.length() > 0L }
        if (usable == null) file?.delete()
        usable
    }

    /** Detach active state immediately and release/delete on [cleanupScope] so onDestroy never blocks Main. */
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
            .onFailure { Timber.w(it, "Ticket voice note stopped before any audio") }
        active.release()
    }

    private companion object {
        const val CACHE_DIR = "ticket_voice"

        @Suppress("DEPRECATION")
        fun createMediaRecorder(context: Context): MediaRecorder =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else MediaRecorder()
    }
}
