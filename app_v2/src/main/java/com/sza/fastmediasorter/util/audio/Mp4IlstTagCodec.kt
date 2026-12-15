package com.sza.fastmediasorter.util.audio

import com.sza.fastmediasorter.domain.model.AudioTagEditSpec
import com.sza.fastmediasorter.domain.model.AudioTagValues
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer

/**
 * Lossless ISO BMFF (`moov/udta/meta/ilst`) tag reader and writer for M4A and MP4 audio files.
 * Preserves all non-target `ilst` atoms (including `covr` artwork), preserves `mdat` audio frames
 * verbatim, and shifts `stco`/`co64` chunk offsets whenever `moov` precedes `mdat`.
 */
object Mp4IlstTagCodec {

    private const val BOX_HEADER_SIZE = 8
    private const val FOURCC_SIZE = 4
    private const val UINT32_MASK = 0xFFFFFFFFL
    private const val EXTENDED_SIZE_MARKER = 1L
    private const val EXTENDED_HEADER_SIZE = 16
    private const val META_FLAGS_SIZE = 4
    private const val HDLR_PRE_BYTES = 8
    private const val HDLR_POST_BYTES = 9
    private const val DATA_HEADER_SIZE = 8
    private const val DATA_TYPE_UTF8 = 1
    private const val STCO_HEADER_SIZE = 8
    private const val STCO_COUNT_OFFSET = 4
    private const val MANAGED_ATOM_SLOTS = 3
    private const val COPY_BUFFER_SIZE = 16384

    private val ATOM_TITLE = byteArrayOf(0xA9.toByte(), 'n'.code.toByte(), 'a'.code.toByte(), 'm'.code.toByte())
    private val ATOM_ARTIST = byteArrayOf(0xA9.toByte(), 'A'.code.toByte(), 'R'.code.toByte(), 'T'.code.toByte())
    private val ATOM_ALBUM = byteArrayOf(0xA9.toByte(), 'a'.code.toByte(), 'l'.code.toByte(), 'b'.code.toByte())
    private val FOURCC_MOOV = "moov".toByteArray(Charsets.ISO_8859_1)
    private val FOURCC_UDTA = "udta".toByteArray(Charsets.ISO_8859_1)
    private val FOURCC_META = "meta".toByteArray(Charsets.ISO_8859_1)
    private val FOURCC_ILST = "ilst".toByteArray(Charsets.ISO_8859_1)
    private val FOURCC_DATA = "data".toByteArray(Charsets.ISO_8859_1)
    private val FOURCC_HDLR = "hdlr".toByteArray(Charsets.ISO_8859_1)

    private data class TopBox(
        val type: String,
        val offset: Long,
        val totalSize: Long,
        val headerSize: Int,
    )

    private data class ChildAtom(
        val typeBytes: ByteArray,
        val payload: ByteArray,
    )

    fun read(file: File): AudioTagValues {
        val boxes = scanTopLevelBoxes(file)
        val moovBox = boxes.firstOrNull { it.type == "moov" }
        val ilstAtoms = moovBox?.let { extractIlstAtoms(readBoxBytes(file, it)) }.orEmpty()
        var title: String? = null
        var artist: String? = null
        var album: String? = null
        for (atom in ilstAtoms) {
            when {
                atom.typeBytes.contentEquals(ATOM_TITLE) -> title = decodeIlstText(atom.payload)
                atom.typeBytes.contentEquals(ATOM_ARTIST) -> artist = decodeIlstText(atom.payload)
                atom.typeBytes.contentEquals(ATOM_ALBUM) -> album = decodeIlstText(atom.payload)
            }
        }
        return AudioTagValues(artist = artist, title = title, album = album, isWritableFormat = true)
    }

    fun write(sourceFile: File, output: OutputStream, spec: AudioTagEditSpec) {
        val boxes = scanTopLevelBoxes(sourceFile)
        val moovBox = boxes.firstOrNull { it.type == "moov" }
            ?: throw IOException("Missing moov box in ${sourceFile.name}")
        val mdatBox = boxes.firstOrNull { it.type == "mdat" }
            ?: throw IOException("Missing mdat box in ${sourceFile.name}")

        val current = read(sourceFile)
        val newTitle = if (spec.updateTitle) spec.title?.trim()?.ifEmpty { null } else current.title
        val newArtist = if (spec.updateArtist) spec.artist?.trim()?.ifEmpty { null } else current.artist
        val newAlbum = if (spec.updateAlbum) spec.album?.trim()?.ifEmpty { null } else current.album

        val oldMoov = readBoxBytes(sourceFile, moovBox)
        val updatedMoovRaw = rebuildMoovWithTags(oldMoov, newTitle, newArtist, newAlbum)
        val delta = updatedMoovRaw.size.toLong() - moovBox.totalSize
        val finalMoov = if (moovBox.offset < mdatBox.offset && delta != 0L) {
            shiftChunkOffsets(updatedMoovRaw, delta)
        } else {
            updatedMoovRaw
        }

        for (box in boxes) {
            if (box.type == "moov") {
                output.write(finalMoov)
            } else {
                copyFileRange(sourceFile, box.offset, box.totalSize, output)
            }
        }
    }

    private fun scanTopLevelBoxes(file: File): List<TopBox> {
        require(file.exists() && file.length() >= BOX_HEADER_SIZE) {
            "Not a valid MP4/M4A file: ${file.name}"
        }
        val boxes = mutableListOf<TopBox>()
        var offset = 0L
        val fileLen = file.length()
        FileInputStream(file).use { input ->
            while (offset + BOX_HEADER_SIZE <= fileLen) {
                val hdr = ByteArray(BOX_HEADER_SIZE)
                if (input.read(hdr) < BOX_HEADER_SIZE) break
                val size32 = ByteBuffer.wrap(hdr, 0, FOURCC_SIZE).int.toLong() and UINT32_MASK
                val type = String(hdr, FOURCC_SIZE, FOURCC_SIZE, Charsets.ISO_8859_1)
                var headerSize = BOX_HEADER_SIZE
                val totalSize = when (size32) {
                    EXTENDED_SIZE_MARKER -> {
                        val ext = ByteArray(Long.SIZE_BYTES)
                        if (input.read(ext) < Long.SIZE_BYTES) throw IOException("Truncated extended MP4 box")
                        headerSize = EXTENDED_HEADER_SIZE
                        ByteBuffer.wrap(ext).long
                    }
                    0L -> fileLen - offset
                    else -> size32
                }
                if (totalSize < headerSize || offset + totalSize > fileLen) {
                    throw IOException("Invalid MP4 box size for $type in ${file.name}")
                }
                boxes.add(TopBox(type, offset, totalSize, headerSize))
                skipFully(input, totalSize - headerSize)
                offset += totalSize
            }
        }
        require(boxes.any { it.type == "ftyp" }) { "Missing ftyp box in ${file.name}" }
        return boxes
    }

    private fun readBoxBytes(file: File, box: TopBox): ByteArray {
        val size = box.totalSize.toInt()
        val data = ByteArray(size)
        FileInputStream(file).use { input ->
            skipFully(input, box.offset)
            var pos = 0
            while (pos < size) {
                val n = input.read(data, pos, size - pos)
                if (n <= 0) throw IOException("Failed reading box ${box.type}")
                pos += n
            }
        }
        return data
    }

    private fun extractIlstAtoms(moovBytes: ByteArray): List<ChildAtom>? {
        val moovChildren = parseChildAtoms(moovBytes, BOX_HEADER_SIZE, moovBytes.size)
        val udta = moovChildren.firstOrNull { it.typeBytes.contentEquals(FOURCC_UDTA) }
        val meta = udta?.let {
            parseChildAtoms(it.payload, 0, it.payload.size)
                .firstOrNull { child -> child.typeBytes.contentEquals(FOURCC_META) }
        }
        val ilst = meta?.takeIf { it.payload.size >= META_FLAGS_SIZE }?.let {
            parseChildAtoms(it.payload, META_FLAGS_SIZE, it.payload.size)
                .firstOrNull { child -> child.typeBytes.contentEquals(FOURCC_ILST) }
        }
        return ilst?.let { parseChildAtoms(it.payload, 0, it.payload.size) }
    }

    private fun rebuildMoovWithTags(
        moovBytes: ByteArray,
        title: String?,
        artist: String?,
        album: String?,
    ): ByteArray {
        val moovChildren = parseChildAtoms(moovBytes, BOX_HEADER_SIZE, moovBytes.size).toMutableList()
        val udtaIdx = moovChildren.indexOfFirst { it.typeBytes.contentEquals(FOURCC_UDTA) }
        val udtaChildren = if (udtaIdx >= 0) {
            parseChildAtoms(moovChildren[udtaIdx].payload, 0, moovChildren[udtaIdx].payload.size).toMutableList()
        } else {
            mutableListOf()
        }

        val metaIdx = udtaChildren.indexOfFirst { it.typeBytes.contentEquals(FOURCC_META) }
        val metaHeaderFlags = if (metaIdx >= 0 && udtaChildren[metaIdx].payload.size >= META_FLAGS_SIZE) {
            udtaChildren[metaIdx].payload.copyOfRange(0, META_FLAGS_SIZE)
        } else {
            ByteArray(META_FLAGS_SIZE)
        }
        val metaChildren = if (metaIdx >= 0 && udtaChildren[metaIdx].payload.size > META_FLAGS_SIZE) {
            parseChildAtoms(udtaChildren[metaIdx].payload, META_FLAGS_SIZE, udtaChildren[metaIdx].payload.size)
                .toMutableList()
        } else {
            mutableListOf(buildHdlrMetaAtom())
        }

        val ilstIdx = metaChildren.indexOfFirst { it.typeBytes.contentEquals(FOURCC_ILST) }
        val existingIlst = if (ilstIdx >= 0) {
            parseChildAtoms(metaChildren[ilstIdx].payload, 0, metaChildren[ilstIdx].payload.size)
        } else {
            emptyList()
        }

        val preservedIlst = existingIlst.filterNot {
            it.typeBytes.contentEquals(ATOM_TITLE) ||
                it.typeBytes.contentEquals(ATOM_ARTIST) ||
                it.typeBytes.contentEquals(ATOM_ALBUM)
        }
        val newIlstAtoms = ArrayList<ChildAtom>(preservedIlst.size + MANAGED_ATOM_SLOTS)
        newIlstAtoms.addAll(preservedIlst)
        title?.let { newIlstAtoms.add(ChildAtom(ATOM_TITLE, buildDataAtom(it))) }
        artist?.let { newIlstAtoms.add(ChildAtom(ATOM_ARTIST, buildDataAtom(it))) }
        album?.let { newIlstAtoms.add(ChildAtom(ATOM_ALBUM, buildDataAtom(it))) }

        val ilstAtom = ChildAtom(FOURCC_ILST, encodeAtoms(newIlstAtoms))
        if (ilstIdx >= 0) metaChildren[ilstIdx] = ilstAtom else metaChildren.add(ilstAtom)

        val metaPayloadStream = ByteArrayOutputStream()
        metaPayloadStream.write(metaHeaderFlags)
        metaPayloadStream.write(encodeAtoms(metaChildren))
        val metaAtom = ChildAtom(FOURCC_META, metaPayloadStream.toByteArray())
        if (metaIdx >= 0) udtaChildren[metaIdx] = metaAtom else udtaChildren.add(metaAtom)

        val udtaAtom = ChildAtom(FOURCC_UDTA, encodeAtoms(udtaChildren))
        if (udtaIdx >= 0) moovChildren[udtaIdx] = udtaAtom else moovChildren.add(udtaAtom)

        return wrapAtom(FOURCC_MOOV, encodeAtoms(moovChildren))
    }

    private fun buildHdlrMetaAtom(): ChildAtom {
        // Minimal `hdlr` box ("mdir" / "appl") required by ISO BMFF `meta` boxes created from scratch.
        val payload = ByteArrayOutputStream()
        payload.write(ByteArray(HDLR_PRE_BYTES))
        payload.write("mdir".toByteArray(Charsets.ISO_8859_1))
        payload.write("appl".toByteArray(Charsets.ISO_8859_1))
        payload.write(ByteArray(HDLR_POST_BYTES))
        return ChildAtom(FOURCC_HDLR, payload.toByteArray())
    }

    private fun buildDataAtom(text: String): ByteArray {
        val utf8 = text.toByteArray(Charsets.UTF_8)
        val payload = ByteArray(DATA_HEADER_SIZE + utf8.size)
        ByteBuffer.wrap(payload).putInt(DATA_TYPE_UTF8).putInt(0)
        System.arraycopy(utf8, 0, payload, DATA_HEADER_SIZE, utf8.size)
        return wrapAtom(FOURCC_DATA, payload)
    }

    private fun decodeIlstText(payload: ByteArray): String? {
        val children = parseChildAtoms(payload, 0, payload.size)
        val dataAtom = children.firstOrNull { it.typeBytes.contentEquals(FOURCC_DATA) }
        val valid = dataAtom != null && dataAtom.payload.size > DATA_HEADER_SIZE
        return if (valid) {
            String(
                dataAtom!!.payload,
                DATA_HEADER_SIZE,
                dataAtom.payload.size - DATA_HEADER_SIZE,
                Charsets.UTF_8,
            ).trim().ifEmpty { null }
        } else {
            null
        }
    }

    private fun shiftChunkOffsets(moovBytes: ByteArray, delta: Long): ByteArray {
        val copy = moovBytes.copyOf()
        shiftOffsetsInContainer(copy, BOX_HEADER_SIZE, copy.size, delta)
        return copy
    }

    private fun shiftOffsetsInContainer(bytes: ByteArray, start: Int, end: Int, delta: Long) {
        var pos = start
        while (pos + BOX_HEADER_SIZE <= end) {
            val size = ByteBuffer.wrap(bytes, pos, FOURCC_SIZE).int
            if (size < BOX_HEADER_SIZE || pos + size > end) break
            val type = String(bytes, pos + FOURCC_SIZE, FOURCC_SIZE, Charsets.ISO_8859_1)
            when (type) {
                "trak", "mdia", "minf", "stbl" ->
                    shiftOffsetsInContainer(bytes, pos + BOX_HEADER_SIZE, pos + size, delta)
                "stco" -> shiftStco(bytes, pos + BOX_HEADER_SIZE, pos + size, delta)
                "co64" -> shiftCo64(bytes, pos + BOX_HEADER_SIZE, pos + size, delta)
            }
            pos += size
        }
    }

    private fun shiftStco(bytes: ByteArray, payloadStart: Int, payloadEnd: Int, delta: Long) {
        if (payloadStart + STCO_HEADER_SIZE > payloadEnd) return
        val buf = ByteBuffer.wrap(bytes)
        val entryCount = buf.getInt(payloadStart + STCO_COUNT_OFFSET)
        for (i in 0 until entryCount) {
            val entryOffset = payloadStart + STCO_HEADER_SIZE + i * Int.SIZE_BYTES
            if (entryOffset + Int.SIZE_BYTES > payloadEnd) break
            val oldVal = buf.getInt(entryOffset).toLong() and UINT32_MASK
            buf.putInt(entryOffset, (oldVal + delta).toInt())
        }
    }

    private fun shiftCo64(bytes: ByteArray, payloadStart: Int, payloadEnd: Int, delta: Long) {
        if (payloadStart + STCO_HEADER_SIZE > payloadEnd) return
        val buf = ByteBuffer.wrap(bytes)
        val entryCount = buf.getInt(payloadStart + STCO_COUNT_OFFSET)
        for (i in 0 until entryCount) {
            val entryOffset = payloadStart + STCO_HEADER_SIZE + i * Long.SIZE_BYTES
            if (entryOffset + Long.SIZE_BYTES > payloadEnd) break
            val oldVal = buf.getLong(entryOffset)
            buf.putLong(entryOffset, oldVal + delta)
        }
    }

    private fun parseChildAtoms(bytes: ByteArray, start: Int, end: Int): List<ChildAtom> {
        val list = mutableListOf<ChildAtom>()
        var pos = start
        while (pos + BOX_HEADER_SIZE <= end) {
            val size = ByteBuffer.wrap(bytes, pos, FOURCC_SIZE).int
            if (size < BOX_HEADER_SIZE || pos + size > end) break
            val typeBytes = bytes.copyOfRange(pos + FOURCC_SIZE, pos + BOX_HEADER_SIZE)
            val payload = bytes.copyOfRange(pos + BOX_HEADER_SIZE, pos + size)
            list.add(ChildAtom(typeBytes, payload))
            pos += size
        }
        return list
    }

    private fun encodeAtoms(atoms: List<ChildAtom>): ByteArray {
        val out = ByteArrayOutputStream()
        for (atom in atoms) {
            out.write(wrapAtom(atom.typeBytes, atom.payload))
        }
        return out.toByteArray()
    }

    private fun wrapAtom(typeBytes: ByteArray, payload: ByteArray): ByteArray {
        val totalSize = BOX_HEADER_SIZE + payload.size
        val result = ByteArray(totalSize)
        ByteBuffer.wrap(result, 0, FOURCC_SIZE).putInt(totalSize)
        System.arraycopy(typeBytes, 0, result, FOURCC_SIZE, FOURCC_SIZE)
        System.arraycopy(payload, 0, result, BOX_HEADER_SIZE, payload.size)
        return result
    }

    private fun copyFileRange(sourceFile: File, offset: Long, length: Long, output: OutputStream) {
        FileInputStream(sourceFile).use { input ->
            skipFully(input, offset)
            val buffer = ByteArray(COPY_BUFFER_SIZE)
            var remaining = length
            while (remaining > 0L) {
                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                val read = input.read(buffer, 0, toRead)
                if (read <= 0) break
                output.write(buffer, 0, read)
                remaining -= read
            }
        }
    }

    private fun skipFully(input: FileInputStream, count: Long) {
        var skipped = 0L
        while (skipped < count) {
            val n = input.skip(count - skipped)
            if (n > 0) {
                skipped += n
            } else {
                if (input.read() == -1) break
                skipped++
            }
        }
    }
}
