package com.sza.fastmediasorter.util.image

import androidx.exifinterface.media.ExifInterface
import com.sza.fastmediasorter.domain.model.PhotoMetadataEditSpec
import com.sza.fastmediasorter.domain.model.PhotoMetadataSummary
import com.sza.fastmediasorter.util.ExifTimeWriter
import com.sza.fastmediasorter.util.InPlaceFileReplacer
import com.sza.fastmediasorter.util.PngTimeChunk
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * Inspects and safely updates or strips EXIF and auxiliary (XMP, IPTC, COM, PNG text) metadata
 * in JPEG, PNG, and WebP files without re-encoding pixels or dropping orientation.
 */
object PhotoMetadataEditor {

    private const val HEADER_PROBE_MIN_BYTES = 12
    private const val JPEG_SOI = 0xFFD8
    private const val JPEG_MARKER_PREFIX = 0xFF
    private const val JPEG_APP1 = 0xFFE1
    private const val JPEG_APP13 = 0xFFED
    private const val JPEG_COM = 0xFFFE
    private const val JPEG_SOS = 0xFFDA
    private const val JPEG_EOI = 0xFFD9
    private const val JPEG_TEM = 0xFF01
    private const val JPEG_LENGTH_SIZE = 2
    private const val JPEG_STANDALONE_START = 0xFFD0
    private const val JPEG_STANDALONE_END = 0xFFD9
    private const val BITS_PER_BYTE = 8
    private const val UNSIGNED_SHORT_MASK = 0xFFFF
    private const val UNSIGNED_BYTE_MASK = 0xFF

    private const val PNG_SIG_0 = 0x89.toByte()
    private const val PNG_SIG_1 = 0x50.toByte()
    private const val PNG_SIG_2 = 0x4E.toByte()
    private const val PNG_SIG_3 = 0x47.toByte()
    private const val PNG_SIG_4 = 0x0D.toByte()
    private const val PNG_SIG_5 = 0x0A.toByte()
    private const val PNG_SIG_6 = 0x1A.toByte()
    private const val PNG_SIG_7 = 0x0A.toByte()
    private const val PNG_SIGNATURE_SIZE = 8
    private const val PNG_CRC_SIZE = 4
    private const val PNG_LENGTH_SIZE = 4
    private const val PNG_FOURCC_SIZE = 4
    private const val PNG_MIN_HEADER = 33
    private val PNG_SIGNATURE = byteArrayOf(
        PNG_SIG_0,
        PNG_SIG_1,
        PNG_SIG_2,
        PNG_SIG_3,
        PNG_SIG_4,
        PNG_SIG_5,
        PNG_SIG_6,
        PNG_SIG_7,
    )

    private const val WEBP_RIFF_HEADER_SIZE = 12
    private const val WEBP_TAG_OFFSET = 8
    private const val RIFF_CHUNK_HEADER_SIZE = 8
    private const val RIFF_SIZE_OFFSET = 4
    private const val VP8X_XMP_FLAG = 0x04

    private val WRITABLE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")
    private val STRIP_PNG_TEXT_CHUNKS = setOf("iTXt", "tEXt", "zTXt")

    private val GPS_TAGS = listOf(
        ExifInterface.TAG_GPS_VERSION_ID,
        ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LATITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_ALTITUDE,
        ExifInterface.TAG_GPS_TIMESTAMP,
        ExifInterface.TAG_GPS_SATELLITES,
        ExifInterface.TAG_GPS_STATUS,
        ExifInterface.TAG_GPS_MEASURE_MODE,
        ExifInterface.TAG_GPS_DOP,
        ExifInterface.TAG_GPS_SPEED_REF,
        ExifInterface.TAG_GPS_SPEED,
        ExifInterface.TAG_GPS_TRACK_REF,
        ExifInterface.TAG_GPS_TRACK,
        ExifInterface.TAG_GPS_IMG_DIRECTION_REF,
        ExifInterface.TAG_GPS_IMG_DIRECTION,
        ExifInterface.TAG_GPS_MAP_DATUM,
        ExifInterface.TAG_GPS_DEST_LATITUDE_REF,
        ExifInterface.TAG_GPS_DEST_LATITUDE,
        ExifInterface.TAG_GPS_DEST_LONGITUDE_REF,
        ExifInterface.TAG_GPS_DEST_LONGITUDE,
        ExifInterface.TAG_GPS_DEST_BEARING_REF,
        ExifInterface.TAG_GPS_DEST_BEARING,
        ExifInterface.TAG_GPS_DEST_DISTANCE_REF,
        ExifInterface.TAG_GPS_DEST_DISTANCE,
        ExifInterface.TAG_GPS_PROCESSING_METHOD,
        ExifInterface.TAG_GPS_AREA_INFORMATION,
        ExifInterface.TAG_GPS_DATESTAMP,
        ExifInterface.TAG_GPS_DIFFERENTIAL,
        ExifInterface.TAG_GPS_H_POSITIONING_ERROR,
    )

    private val CAMERA_TAGS = listOf(
        ExifInterface.TAG_MAKE,
        ExifInterface.TAG_MODEL,
        ExifInterface.TAG_LENS_MAKE,
        ExifInterface.TAG_LENS_MODEL,
        ExifInterface.TAG_LENS_SPECIFICATION,
        ExifInterface.TAG_BODY_SERIAL_NUMBER,
        ExifInterface.TAG_LENS_SERIAL_NUMBER,
        ExifInterface.TAG_CAMERA_OWNER_NAME,
        ExifInterface.TAG_ARTIST,
        ExifInterface.TAG_MAKER_NOTE,
        ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_F_NUMBER,
        ExifInterface.TAG_EXPOSURE_PROGRAM,
        ExifInterface.TAG_ISO_SPEED_RATINGS,
        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
        ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
        ExifInterface.TAG_FOCAL_LENGTH,
        ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
    )

    private val SOFTWARE_TAGS = listOf(
        ExifInterface.TAG_SOFTWARE,
        ExifInterface.TAG_COPYRIGHT,
        "ProcessingSoftware",
        "HostComputer",
    )

    private val DATE_TIME_TAGS = listOf(
        ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
        ExifInterface.TAG_OFFSET_TIME,
        ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
        ExifInterface.TAG_SUBSEC_TIME,
        ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
        ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
    )

    private val DESCRIPTION_TAGS = listOf(
        ExifInterface.TAG_IMAGE_DESCRIPTION,
        ExifInterface.TAG_USER_COMMENT,
    )

    fun isWritableFormat(fileName: String): Boolean =
        fileName.substringAfterLast('/', fileName)
            .substringAfterLast('.', "")
            .lowercase() in WRITABLE_EXTENSIONS

    fun inspect(file: File): PhotoMetadataSummary {
        val writable = isWritableFormat(file.name)
        if (!file.exists() || !file.isFile || file.length() == 0L) {
            return PhotoMetadataSummary(isWritableFormat = writable)
        }
        val aux = ImageMetadataReader.read(file)
        return try {
            readExifSummary(file, writable, aux)
        } catch (e: IOException) {
            Timber.w(e, "PhotoMetadataEditor: failed to inspect EXIF for %s", file.name)
            PhotoMetadataSummary(
                hasCameraInfo = aux.xmp != null || aux.iptc != null,
                isWritableFormat = writable,
            )
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "PhotoMetadataEditor: malformed EXIF for %s", file.name)
            PhotoMetadataSummary(
                hasCameraInfo = aux.xmp != null || aux.iptc != null,
                isWritableFormat = writable,
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun readExifSummary(
        file: File,
        writable: Boolean,
        aux: ImageMetadata,
    ): PhotoMetadataSummary {
        val exif = ExifInterface(file.absolutePath)
        val hasGps = GPS_TAGS.any { !exif.getAttribute(it).isNullOrBlank() } ||
            exif.getLatLong(FloatArray(2))
        val hasCamera = CAMERA_TAGS.any { !exif.getAttribute(it).isNullOrBlank() } ||
            aux.xmp != null || aux.iptc != null
        val hasSoftware = SOFTWARE_TAGS.any { !exif.getAttribute(it).isNullOrBlank() }
        val hasDateTime = DATE_TIME_TAGS.any { !exif.getAttribute(it).isNullOrBlank() }
        val description = exif.getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION)?.takeIf { it.isNotBlank() }
            ?: exif.getAttribute(ExifInterface.TAG_USER_COMMENT)?.takeIf { it.isNotBlank() }
        val capturedMs = ExifTimeWriter.readCaptureTimeMillis(file)
        return PhotoMetadataSummary(
            hasLocation = hasGps,
            hasCameraInfo = hasCamera,
            hasSoftwareInfo = hasSoftware,
            hasDateTime = hasDateTime,
            hasDescription = description != null,
            dateTimeOriginalMillis = capturedMs,
            description = description,
            isWritableFormat = writable,
        )
    }

    fun apply(
        sourceFile: File,
        targetFile: File,
        spec: PhotoMetadataEditSpec,
        stageDir: File,
        verifyContainer: (File) -> Boolean = ::hasValidImageContainer,
    ): Result<Unit> {
        val invalidReason = validateApplyInputs(sourceFile, targetFile, verifyContainer)
        if (invalidReason != null) {
            return Result.failure(invalidReason)
        }
        if (!stageDir.exists()) stageDir.mkdirs()
        val ext = sourceFile.extension.lowercase()
        val workFile = File(stageDir, "meta_${UUID.randomUUID()}.$ext")
        return try {
            sourceFile.copyTo(workFile, overwrite = true)
            applyToStagedFile(workFile, sourceFile, spec)
            if (!verifyContainer(workFile)) {
                throw IOException("Metadata write produced invalid image container for ${sourceFile.name}")
            }
            commitResult(workFile, sourceFile, targetFile)
            Result.success(Unit)
        } catch (e: IOException) {
            Timber.w(e, "PhotoMetadataEditor: I/O error editing %s", sourceFile.name)
            Result.failure(e)
        } catch (e: SecurityException) {
            Timber.w(e, "PhotoMetadataEditor: permission error editing %s", sourceFile.name)
            Result.failure(e)
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "PhotoMetadataEditor: invalid metadata in %s", sourceFile.name)
            Result.failure(e)
        } finally {
            if (workFile.exists() && !workFile.delete()) {
                Timber.w("PhotoMetadataEditor: failed to delete staged file %s", workFile.path)
            }
        }
    }

    private fun validateApplyInputs(
        sourceFile: File,
        targetFile: File,
        verifyContainer: (File) -> Boolean,
    ): Throwable? = when {
        !isWritableFormat(sourceFile.name) || !isWritableFormat(targetFile.name) ->
            UnsupportedPhotoMetadataFormatException(sourceFile.name)
        !sourceFile.exists() || !sourceFile.isFile || !verifyContainer(sourceFile) ->
            IOException("Malformed or missing image container: ${sourceFile.name}")
        else -> null
    }

    private fun applyToStagedFile(workFile: File, sourceFile: File, spec: PhotoMetadataEditSpec) {
        val exif = ExifInterface(workFile.absolutePath)
        clearRequestedTags(exif, spec)
        applyDateAndDescription(exif, workFile, sourceFile, spec)
        exif.saveAttributes()

        val shouldStripAux = spec.stripAllRemovable || (spec.stripLocation && spec.stripCameraInfo)
        if (shouldStripAux) {
            stripAuxiliaryMetadata(workFile, stripPngTime = spec.stripDateTime || spec.stripAllRemovable)
        }
    }

    private fun clearRequestedTags(exif: ExifInterface, spec: PhotoMetadataEditSpec) {
        val clearCamera = spec.stripCameraInfo || spec.stripAllRemovable
        val clearSoftware = spec.stripSoftware || clearCamera
        if (spec.stripLocation || spec.stripAllRemovable) {
            GPS_TAGS.forEach { exif.setAttribute(it, null) }
        }
        if (clearCamera) {
            CAMERA_TAGS.forEach { exif.setAttribute(it, null) }
        }
        if (clearSoftware) {
            SOFTWARE_TAGS.forEach { exif.setAttribute(it, null) }
        }
        if (spec.stripDateTime || spec.stripAllRemovable) {
            DATE_TIME_TAGS.forEach { exif.setAttribute(it, null) }
        }
        if (spec.stripAllRemovable) {
            DESCRIPTION_TAGS.forEach { exif.setAttribute(it, null) }
        }
    }

    private fun applyDateAndDescription(
        exif: ExifInterface,
        workFile: File,
        sourceFile: File,
        spec: PhotoMetadataEditSpec,
    ) {
        if (!spec.stripDateTime && !spec.stripAllRemovable) {
            applyDateEdit(exif, workFile, sourceFile, spec)
        }
        if (!spec.stripAllRemovable && spec.setDescription != null) {
            val normalized = spec.setDescription.trim().ifEmpty { null }
            exif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, normalized)
            exif.setAttribute(ExifInterface.TAG_USER_COMMENT, normalized)
        }
    }

    private fun applyDateEdit(
        exif: ExifInterface,
        workFile: File,
        sourceFile: File,
        spec: PhotoMetadataEditSpec,
    ) {
        val targetMillis = when {
            spec.setDateTimeMillis != null -> spec.setDateTimeMillis
            spec.shiftDateTimeMillis != null && spec.shiftDateTimeMillis != 0L -> {
                val baseMillis = ExifTimeWriter.readCaptureTimeMillis(workFile)
                    ?: sourceFile.lastModified().takeIf { it > 0L }
                    ?: System.currentTimeMillis()
                baseMillis + spec.shiftDateTimeMillis
            }
            else -> return
        }
        val dateStr = ExifTimeWriter.formatExifDateTime(targetMillis)
        val offsetStr = ExifTimeWriter.formatExifOffset(targetMillis)
        exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, dateStr)
        exif.setAttribute(ExifInterface.TAG_DATETIME, dateStr)
        exif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, dateStr)
        exif.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, offsetStr)
        exif.setAttribute(ExifInterface.TAG_OFFSET_TIME, offsetStr)
    }

    private fun commitResult(workFile: File, sourceFile: File, targetFile: File) {
        if (targetFile.absolutePath == sourceFile.absolutePath) {
            InPlaceFileReplacer.replace(targetFile, "meta") { out ->
                FileInputStream(workFile).use { it.copyTo(out) }
                true
            }
            return
        }
        targetFile.parentFile?.mkdirs()
        val tmpSibling = File(
            targetFile.absoluteFile.parentFile,
            "${targetFile.nameWithoutExtension}.fms-tmp-meta.${targetFile.extension}",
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
                Timber.w("PhotoMetadataEditor: failed to clean temp copy %s", tmpSibling.path)
            }
        }
    }

    private fun stripAuxiliaryMetadata(file: File, stripPngTime: Boolean) {
        val head = readSignature(file) ?: return
        val stripped = when {
            isJpegHeader(head) -> stripJpegAuxiliary(file)
            isPngHeader(head) -> stripPngAuxiliary(file, stripPngTime)
            isWebpHeader(head) -> stripWebpAuxiliary(file)
            else -> null
        } ?: return
        InPlaceFileReplacer.replace(file, "aux") { out ->
            out.write(stripped)
            true
        }
    }

    private fun stripJpegAuxiliary(file: File): ByteArray? {
        val bytes = file.readBytes()
        if (bytes.size < JPEG_LENGTH_SIZE) return null
        val out = ByteArrayOutputStream(bytes.size)
        out.write(bytes, 0, JPEG_LENGTH_SIZE)
        var pos = JPEG_LENGTH_SIZE
        var valid = true
        var finished = false
        while (valid && !finished && pos + 1 < bytes.size) {
            if ((bytes[pos].toInt() and UNSIGNED_BYTE_MASK) != JPEG_MARKER_PREFIX) {
                valid = false
            } else {
                while (pos + 1 < bytes.size &&
                    (bytes[pos + 1].toInt() and UNSIGNED_BYTE_MASK) == JPEG_MARKER_PREFIX
                ) {
                    pos++
                }
                val marker = readUint16(bytes, pos)
                pos += JPEG_LENGTH_SIZE
                when {
                    marker == JPEG_SOS || marker == JPEG_EOI -> {
                        writeMarker(out, marker)
                        out.write(bytes, pos, bytes.size - pos)
                        finished = true
                    }
                    marker in JPEG_STANDALONE_START..JPEG_STANDALONE_END || marker == JPEG_TEM ->
                        writeMarker(out, marker)
                    else -> {
                        val nextPos = copyOrDropJpegSegment(bytes, pos, marker, out)
                        if (nextPos < 0) valid = false else pos = nextPos
                    }
                }
            }
        }
        return if (valid) out.toByteArray() else null
    }

    private fun copyOrDropJpegSegment(
        bytes: ByteArray,
        pos: Int,
        marker: Int,
        out: ByteArrayOutputStream,
    ): Int {
        if (pos + JPEG_LENGTH_SIZE > bytes.size) return -1
        val segLen = readUint16(bytes, pos)
        val validSegment = segLen >= JPEG_LENGTH_SIZE && pos + segLen <= bytes.size
        if (validSegment) {
            val payloadStart = pos + JPEG_LENGTH_SIZE
            val payloadLen = segLen - JPEG_LENGTH_SIZE
            val shouldDrop = when (marker) {
                JPEG_APP1 -> startsWithAscii(bytes, payloadStart, payloadLen, XMP_JPEG_PREFIX)
                JPEG_APP13, JPEG_COM -> true
                else -> false
            }
            if (!shouldDrop) {
                writeMarker(out, marker)
                out.write(bytes, pos, segLen)
            }
        }
        return if (validSegment) pos + segLen else -1
    }

    private fun writeMarker(out: ByteArrayOutputStream, marker: Int) {
        out.write(marker ushr BITS_PER_BYTE)
        out.write(marker and UNSIGNED_BYTE_MASK)
    }

    private fun readUint16(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and UNSIGNED_BYTE_MASK) shl BITS_PER_BYTE) or
            (bytes[offset + 1].toInt() and UNSIGNED_BYTE_MASK)

    private fun stripPngAuxiliary(file: File, stripPngTime: Boolean): ByteArray? {
        val bytes = file.readBytes()
        if (bytes.size < PNG_MIN_HEADER) return null
        val out = ByteArrayOutputStream(bytes.size)
        out.write(bytes, 0, PNG_SIGNATURE_SIZE)
        var pos = PNG_SIGNATURE_SIZE
        var valid = true
        var reachedEnd = false
        while (valid && !reachedEnd && pos + PNG_LENGTH_SIZE + PNG_FOURCC_SIZE + PNG_CRC_SIZE <= bytes.size) {
            val length = ByteBuffer.wrap(bytes, pos, PNG_LENGTH_SIZE).int
            val totalChunkSize = PNG_LENGTH_SIZE + PNG_FOURCC_SIZE + length + PNG_CRC_SIZE
            if (length < 0 || pos + totalChunkSize > bytes.size) {
                valid = false
            } else {
                val type = String(bytes, pos + PNG_LENGTH_SIZE, PNG_FOURCC_SIZE, Charsets.ISO_8859_1)
                val drop = type in STRIP_PNG_TEXT_CHUNKS || (stripPngTime && type == PngTimeChunk.TYPE)
                if (!drop) out.write(bytes, pos, totalChunkSize)
                pos += totalChunkSize
                reachedEnd = type == "IEND"
            }
        }
        return if (valid) out.toByteArray() else null
    }

    private fun stripWebpAuxiliary(file: File): ByteArray? {
        val bytes = file.readBytes()
        if (bytes.size < WEBP_RIFF_HEADER_SIZE) return null
        val out = ByteArrayOutputStream(bytes.size)
        out.write(bytes, 0, WEBP_RIFF_HEADER_SIZE)
        var pos = WEBP_RIFF_HEADER_SIZE
        var valid = true
        while (valid && pos + RIFF_CHUNK_HEADER_SIZE <= bytes.size) {
            val fourCc = String(bytes, pos, PNG_FOURCC_SIZE, Charsets.ISO_8859_1)
            val chunkLen = ByteBuffer.wrap(bytes, pos + PNG_FOURCC_SIZE, PNG_FOURCC_SIZE)
                .order(ByteOrder.LITTLE_ENDIAN)
                .int
            val totalSize = RIFF_CHUNK_HEADER_SIZE + chunkLen + (chunkLen and 1)
            if (chunkLen < 0 || pos + totalSize > bytes.size) {
                valid = false
            } else {
                if (fourCc != "XMP ") {
                    val slice = bytes.copyOfRange(pos, pos + totalSize)
                    if (fourCc == "VP8X" && chunkLen >= 1) {
                        slice[RIFF_CHUNK_HEADER_SIZE] =
                            (slice[RIFF_CHUNK_HEADER_SIZE].toInt() and VP8X_XMP_FLAG.inv()).toByte()
                    }
                    out.write(slice)
                }
                pos += totalSize
            }
        }
        return if (valid) {
            out.toByteArray().also { result ->
                ByteBuffer.wrap(result, RIFF_SIZE_OFFSET, PNG_FOURCC_SIZE)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(result.size - RIFF_CHUNK_HEADER_SIZE)
            }
        } else {
            null
        }
    }

    private fun startsWithAscii(bytes: ByteArray, offset: Int, len: Int, prefix: String): Boolean =
        len >= prefix.length && prefix.indices.all { bytes[offset + it] == prefix[it].code.toByte() }

    internal fun hasValidImageContainer(file: File): Boolean {
        val head = readSignature(file) ?: return false
        return isJpegHeader(head) || isPngHeader(head) || isWebpHeader(head)
    }

    private fun readSignature(file: File): ByteArray? {
        if (!file.exists() || !file.isFile || file.length() < HEADER_PROBE_MIN_BYTES) return null
        val head = ByteArray(HEADER_PROBE_MIN_BYTES)
        val count = FileInputStream(file).use { input -> DataInputStream(input).read(head) }
        return if (count < HEADER_PROBE_MIN_BYTES) null else head
    }

    private fun isJpegHeader(head: ByteArray): Boolean =
        (
            ((head[0].toInt() and UNSIGNED_BYTE_MASK) shl BITS_PER_BYTE) or
                (head[1].toInt() and UNSIGNED_BYTE_MASK)
            ) and UNSIGNED_SHORT_MASK == JPEG_SOI

    private fun isPngHeader(head: ByteArray): Boolean =
        PNG_SIGNATURE.indices.all { head[it] == PNG_SIGNATURE[it] }

    private fun isWebpHeader(head: ByteArray): Boolean =
        head.startsWithAscii("RIFF", offset = 0) && head.startsWithAscii("WEBP", offset = WEBP_TAG_OFFSET)
}

class UnsupportedPhotoMetadataFormatException(fileName: String) :
    IllegalArgumentException("Unsupported image metadata format: $fileName")
