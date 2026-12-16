package com.sza.fastmediasorter.util.audio

import com.sza.fastmediasorter.domain.model.AudioTagEditSpec
import com.sza.fastmediasorter.domain.model.AudioTagValues
import com.sza.fastmediasorter.util.InPlaceFileReplacer
import timber.log.Timber
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID

/**
 * Facade for reading and safely writing Artist, Title, and Album tags across supported audio
 * containers (MP3, FLAC, M4A/MP4). Unsupported formats fail cleanly without modifying the file.
 */
object AudioTagEditor {

    private enum class AudioContainer {
        MP3,
        FLAC,
        MP4,
    }

    private val WRITABLE_EXTENSIONS = mapOf(
        "mp3" to AudioContainer.MP3,
        "flac" to AudioContainer.FLAC,
        "m4a" to AudioContainer.MP4,
        "mp4" to AudioContainer.MP4,
    )

    fun isWritableFormat(fileName: String): Boolean = containerFor(fileName) != null

    fun read(file: File): AudioTagValues {
        val container = containerFor(file.name)
        return when {
            container == null -> AudioTagValues(isWritableFormat = false)
            !file.exists() || !file.isFile || file.length() <= 0L -> AudioTagValues(isWritableFormat = true)
            else -> try {
                readByContainer(file, container)
            } catch (e: IOException) {
                Timber.w(e, "AudioTagEditor: failed to read tags from %s", file.name)
                AudioTagValues(isWritableFormat = true)
            } catch (e: IllegalArgumentException) {
                Timber.w(e, "AudioTagEditor: malformed tags in %s", file.name)
                AudioTagValues(isWritableFormat = true)
            }
        }
    }

    fun write(
        sourceFile: File,
        targetFile: File,
        spec: AudioTagEditSpec,
        stageDir: File,
    ): Result<Unit> {
        val container = containerFor(sourceFile.name)
        val inputFailure = validateWriteInputs(sourceFile, container)
        if (inputFailure != null || container == null) {
            return Result.failure(inputFailure ?: UnsupportedAudioTagFormatException(sourceFile.name))
        }
        if (!stageDir.exists()) stageDir.mkdirs()
        val ext = sourceFile.extension.lowercase()
        val workFile = File(stageDir, "audiotag_${UUID.randomUUID()}.$ext")
        return try {
            writeToStagedFile(sourceFile, workFile, container, spec)
            verifyWrittenTags(workFile, container, spec)
            commitResult(workFile, sourceFile, targetFile)
            Result.success(Unit)
        } catch (e: IOException) {
            Timber.w(e, "AudioTagEditor: I/O error writing tags to %s", sourceFile.name)
            Result.failure(e)
        } catch (e: SecurityException) {
            Timber.w(e, "AudioTagEditor: permission error writing tags to %s", sourceFile.name)
            Result.failure(e)
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "AudioTagEditor: invalid audio container in %s", sourceFile.name)
            Result.failure(e)
        } finally {
            if (workFile.exists() && !workFile.delete()) {
                Timber.w("AudioTagEditor: failed to delete staged file %s", workFile.path)
            }
        }
    }

    private fun validateWriteInputs(sourceFile: File, container: AudioContainer?): Throwable? = when {
        container == null -> UnsupportedAudioTagFormatException(sourceFile.name)
        !sourceFile.exists() || !sourceFile.isFile || sourceFile.length() == 0L ->
            IOException("Missing audio source: ${sourceFile.name}")
        else -> null
    }

    private fun readByContainer(file: File, container: AudioContainer): AudioTagValues = when (container) {
        AudioContainer.MP3 -> Mp3Id3TagCodec.read(file)
        AudioContainer.FLAC -> FlacVorbisTagCodec.read(file)
        AudioContainer.MP4 -> Mp4IlstTagCodec.read(file)
    }

    private fun writeToStagedFile(
        sourceFile: File,
        workFile: File,
        container: AudioContainer,
        spec: AudioTagEditSpec,
    ) {
        FileOutputStream(workFile).use { out ->
            when (container) {
                AudioContainer.MP3 -> Mp3Id3TagCodec.write(sourceFile, out, spec)
                AudioContainer.FLAC -> FlacVorbisTagCodec.write(sourceFile, out, spec)
                AudioContainer.MP4 -> Mp4IlstTagCodec.write(sourceFile, out, spec)
            }
            out.flush()
            out.fd.sync()
        }
    }

    private fun verifyWrittenTags(workFile: File, container: AudioContainer, spec: AudioTagEditSpec) {
        if (!workFile.exists() || workFile.length() == 0L) {
            throw IOException("Audio tag write produced empty file")
        }
        val readBack = readByContainer(workFile, container)
        val artistMismatch = spec.updateArtist && readBack.artist != spec.artist?.trim()?.ifEmpty { null }
        val titleMismatch = spec.updateTitle && readBack.title != spec.title?.trim()?.ifEmpty { null }
        val albumMismatch = spec.updateAlbum && readBack.album != spec.album?.trim()?.ifEmpty { null }
        if (artistMismatch || titleMismatch || albumMismatch) {
            throw IOException("Audio tag verification mismatch")
        }
    }

    private fun commitResult(workFile: File, sourceFile: File, targetFile: File) {
        if (targetFile.absolutePath == sourceFile.absolutePath) {
            InPlaceFileReplacer.replace(targetFile, "audiotag") { out ->
                FileInputStream(workFile).use { it.copyTo(out) }
                true
            }
            return
        }
        targetFile.parentFile?.mkdirs()
        val tmpSibling = File(
            targetFile.absoluteFile.parentFile,
            "${targetFile.nameWithoutExtension}.fms-tmp-audiotag.${targetFile.extension}",
        )
        try {
            FileOutputStream(tmpSibling).use { out ->
                FileInputStream(workFile).use { it.copyTo(out) }
                out.flush()
                out.fd.sync()
            }
            if (!tmpSibling.renameTo(targetFile)) {
                workFile.copyTo(targetFile, overwrite = true)
            }
        } finally {
            if (tmpSibling.exists() && !tmpSibling.delete()) {
                Timber.w("AudioTagEditor: failed to clean temp copy %s", tmpSibling.path)
            }
        }
    }

    private fun containerFor(fileName: String): AudioContainer? {
        val ext = fileName.substringAfterLast('/', fileName)
            .substringAfterLast('.', "")
            .lowercase()
        return WRITABLE_EXTENSIONS[ext]
    }
}

class UnsupportedAudioTagFormatException(fileName: String) :
    IllegalArgumentException("Unsupported audio tag format: $fileName")
