package com.sza.fastmediasorter.ui.xr.helpers

import android.content.Context
import android.net.Uri
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.data.local.db.StereoFormatOverrideDao
import com.sza.fastmediasorter.domain.model.StereoMode
import com.sza.fastmediasorter.ui.player.StereoDetector
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.FileInputStream
import java.io.IOException
import javax.inject.Inject

/**
 * The format both immersive hosts open a file in, in the flat player's order: the manual per-file
 * choice, then the filename, then the container's own spatial boxes.
 */
class VrStereoFormatLookup @Inject constructor(
    @ApplicationContext private val context: Context,
    private val overrideDao: StereoFormatOverrideDao,
    stereoDetector: StereoDetector,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    private val resolver = VrStereoConfigResolver(stereoDetector)

    /**
     * @param keys paths the manual choice may be stored under, most specific first.
     * @param videoUri the `file://` or `content://` video to read boxes from; null skips the read.
     * @return the config that replaces [named], or null when the filename verdict stands.
     */
    suspend fun refine(
        keys: List<String>,
        videoUri: Uri?,
        displayName: String,
        named: RenderConfig,
    ): RenderConfig? = withContext(ioDispatcher) {
        manualChoice(keys) ?: videoUri?.let { fromContainer(it, displayName, named) }
    }

    private suspend fun manualChoice(keys: List<String>): RenderConfig? {
        for (key in keys) {
            val entry = overrideDao.getEntry(key) ?: continue
            return resolver.resolveMode(StereoMode.fromKey(entry.stereoModeKey))
        }
        return null
    }

    /**
     * A name that says nothing (flat mono) accepts any verdict; a name that declared a projection is
     * only ever upgraded from mono to stereo, because box sets are often less complete than names.
     */
    private fun fromContainer(uri: Uri, displayName: String, named: RenderConfig): RenderConfig? {
        val boxes = if (named.layout == StereoLayout.MONO) readBoxes(uri, displayName) else null
        return boxes?.takeIf { named.projection == ProjectionType.FLAT || it.layout != StereoLayout.MONO }
    }

    private fun readBoxes(uri: Uri, displayName: String): RenderConfig? = when {
        uri.scheme != SCHEME_CONTENT -> uri.path?.let { resolver.resolveFromMetadata(it) }
        displayName.endsWith(".mp4", ignoreCase = true) -> readContentBoxes(uri, displayName)
        else -> null
    }

    private fun readContentBoxes(uri: Uri, displayName: String): RenderConfig? = try {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { descriptor ->
            FileInputStream(descriptor.fileDescriptor).channel.use {
                resolver.resolveFromMetadata(it, displayName)
            }
        }
    } catch (e: IOException) {
        Timber.w(e, "VrStereoFormatLookup: cannot open %s", displayName)
        null
    } catch (e: SecurityException) {
        Timber.w(e, "VrStereoFormatLookup: permission denied for %s", displayName)
        null
    }

    private companion object {
        const val SCHEME_CONTENT = "content"
    }
}
