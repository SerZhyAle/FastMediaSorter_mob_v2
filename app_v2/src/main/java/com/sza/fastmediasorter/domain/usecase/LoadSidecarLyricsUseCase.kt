package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.lyrics.LrcParser
import com.sza.fastmediasorter.domain.lyrics.SidecarLyricsPath
import com.sza.fastmediasorter.domain.lyrics.SyncedLyrics
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.utils.CharsetDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import javax.inject.Inject

/**
 * Reads the `.lrc` lying next to [MediaFile] through the caller's own file route, so the sidecar is
 * reached the way the track itself was opened. Null means "no usable sidecar" and the caller keeps its
 * previous lyrics path.
 */
class LoadSidecarLyricsUseCase @Inject constructor() {

    suspend fun execute(track: MediaFile, readFile: suspend (MediaFile) -> File): SyncedLyrics? {
        val sidecarPath = SidecarLyricsPath.resolve(track.path) ?: return null
        val sidecarName = track.name.substringBeforeLast('.') + ".lrc"
        // contentUri must not survive the copy: the reader falls back to it and would return the track.
        val sidecar = track.copy(path = sidecarPath, name = sidecarName, contentUri = null, size = 0L)
        return withContext(Dispatchers.IO) {
            // Any read failure (missing file, no grant, network error) means "no sidecar": the caller
            // then runs its unchanged network search.
            runCatching {
                val file = readFile(sidecar)
                LrcParser.parse(file.readText(CharsetDetector.detect(file)))
            }.getOrElse { error ->
                error.rethrowIfCancellation()
                Timber.d("LoadSidecarLyricsUseCase: no sidecar lyrics for ${track.name}: ${error.javaClass.simpleName}")
                null
            }
        }
    }
}
