package com.sza.fastmediasorter.data.ticket

import android.content.Context
import android.net.Uri
import com.sza.fastmediasorter.domain.model.ticket.TicketAttachmentRole
import com.sza.fastmediasorter.domain.model.ticket.TicketDestination
import com.sza.fastmediasorter.domain.model.ticket.TicketOrigin
import com.sza.fastmediasorter.domain.model.ticket.TicketOutboxEntry
import com.sza.fastmediasorter.domain.model.ticket.TicketOutboxState
import com.sza.fastmediasorter.domain.model.ticket.TicketPacketCodec
import com.sza.fastmediasorter.domain.model.ticket.TicketPacketFile
import com.sza.fastmediasorter.domain.model.ticket.TicketPacketManifest
import com.sza.fastmediasorter.domain.port.LocalDeviceIdentitySource
import com.sza.fastmediasorter.domain.ticket.RestoredTicketDraft
import com.sza.fastmediasorter.domain.ticket.TicketAttachmentSource
import com.sza.fastmediasorter.domain.ticket.TicketDraft
import dagger.hilt.android.qualifiers.ApplicationContext
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** S4554: one staged packet - its folder, its manifest and where it stands. */
data class StagedTicketPacket(val folder: File, val manifest: TicketPacketManifest, val entry: TicketOutboxEntry)

/**
 * S4554: the phone outbox, `filesDir/ticket_outbox/<packetId>/`.
 *
 * A packet folder holds exactly the payload files and `manifest.json` that will be uploaded, plus
 * `state.json`, which never leaves the phone. The manifest is written last, as on Drive, so a folder
 * without one is a staging that died midway and is removed rather than sent half-built.
 */
@Singleton
class TicketOutboxStore @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val identity: LocalDeviceIdentitySource
) {

    private val root: File get() = File(context.filesDir, ROOT_DIR)

    /** Copy [draft] into a new packet folder; every attachment is streamed through SHA-256. */
    suspend fun stage(draft: TicketDraft): StagedTicketPacket {
        val packetId = UUID.randomUUID().toString().replace("-", "")
        val folder = File(root, packetId).apply { mkdirs() }
        try {
            val files = mutableListOf<TicketPacketFile>()
            val text = draft.text.trim()
            if (text.isNotEmpty()) {
                files += writeEntry(folder, TicketPacketManifest.TEXT_FILE_NAME, TEXT_MIME, TicketAttachmentRole.TEXT) {
                    "$text\n".byteInputStream(Charsets.UTF_8)
                }
            }
            draft.attachments.forEach { attachment ->
                val name = uniqueName(safeName(attachment.displayName), files.map { it.name })
                files += writeEntry(folder, name, attachment.mimeType, attachment.role) {
                    openAttachmentStream(attachment.uri, attachment.displayName)
                }
            }
            val sender = identity.current()
            val manifest = TicketPacketManifest(
                packetId = packetId,
                createdAtEpochMs = System.currentTimeMillis(),
                senderDeviceName = sender.displayName,
                senderDeviceId = sender.deviceId,
                targetDeviceName = null,
                files = files,
                project = draft.project,
                text = text.ifEmpty { null }
            )
            val entry = TicketOutboxEntry(
                packetId = packetId,
                createdAtEpochMs = manifest.createdAtEpochMs,
                title = titleOf(text, files),
                project = draft.project,
                state = TicketOutboxState.QUEUED,
                destination = draft.destination,
                origin = draft.origin
            )
            writeState(folder, entry, files)
            File(folder, TicketPacketManifest.MANIFEST_FILE_NAME)
                .writeText(TicketPacketCodec.manifestToJson(manifest), Charsets.UTF_8)
            return StagedTicketPacket(folder, manifest, entry)
        } catch (error: IOException) {
            folder.deleteRecursively()
            throw error
        }
    }

    /** Every complete packet, newest first; a folder without a manifest is removed. */
    fun list(): List<StagedTicketPacket> {
        val folders = root.listFiles { file -> file.isDirectory }.orEmpty()
        return folders.mapNotNull(::read).sortedByDescending { it.entry.createdAtEpochMs }
    }

    fun update(packet: StagedTicketPacket, entry: TicketOutboxEntry) = writeState(packet.folder, entry)

    fun delete(packetId: String) {
        if (TicketPacketManifest.isValidPacketId(packetId)) File(root, packetId).deleteRecursively()
    }

    /**
     * S5090: recover text, routing and attachment copies from an existing outbox folder.
     * Attachments are copied into app cache so discarding the outbox row keeps the form runnable.
     */
    fun readDraft(packetId: String): RestoredTicketDraft? {
        val folder = File(root, packetId)
        val manifestFile = File(folder, TicketPacketManifest.MANIFEST_FILE_NAME)
        if (!TicketPacketManifest.isValidPacketId(packetId) || !manifestFile.isFile) return null
        return runCatching {
            val manifestJson = JSONObject(manifestFile.readText(Charsets.UTF_8))
            val stateJson = runCatching { JSONObject(File(folder, STATE_FILE).readText(Charsets.UTF_8)) }.getOrNull()
            val textFile = File(folder, TicketPacketManifest.TEXT_FILE_NAME)
            val text = when {
                textFile.isFile -> textFile.readText(Charsets.UTF_8).trimEnd('\n', '\r')
                manifestJson.isNull(KEY_TEXT) -> ""
                else -> manifestJson.optString(KEY_TEXT)
            }
            val project = readOptionalProject(manifestJson)
            val destination = stateJson?.let(::destinationOf) ?: TicketDestination.Drive
            val attachments = restoreAttachments(folder, packetId, manifestJson.optJSONArray(KEY_FILES))
            RestoredTicketDraft(packetId, text, project, destination, attachments)
        }.onFailure { Timber.w(it, "Ticket outbox draft unreadable: $packetId") }.getOrNull()
    }

    /**
     * S5090: clone a staged packet under a new packetId so the PC watcher treats it as a new arrival
     * instead of skipping it against `failed/` or `done/`. Old files remain untouched until the new
     * manifest is completely committed.
     */
    suspend fun restage(packetId: String): StagedTicketPacket {
        val oldFolder = resolveValidPacketFolder(packetId)
        val manifestJson = JSONObject(File(oldFolder, TicketPacketManifest.MANIFEST_FILE_NAME).readText(Charsets.UTF_8))
        val oldState = JSONObject(File(oldFolder, STATE_FILE).readText(Charsets.UTF_8))
        val oldEntry = entryOf(packetId, oldState)
        val fileSpecs = readManifestFileSpecs(manifestJson)
        verifyOldPayloadsPresent(oldFolder, fileSpecs)
        val newPacketId = UUID.randomUUID().toString().replace("-", "")
        val newFolder = File(root, newPacketId).apply { mkdirs() }
        try {
            val files = fileSpecs.map { spec ->
                val source = File(oldFolder, spec.name)
                writeEntry(newFolder, spec.name, spec.mimeType, spec.role) { source.inputStream() }
            }
            val sender = identity.current()
            val newManifest = TicketPacketManifest(
                packetId = newPacketId,
                createdAtEpochMs = System.currentTimeMillis(),
                senderDeviceName = sender.displayName,
                senderDeviceId = sender.deviceId,
                targetDeviceName = null,
                files = files,
                project = readOptionalProject(manifestJson),
                projects = readOptionalProjects(manifestJson),
                text = readOptionalText(manifestJson)
            )
            val newEntry = oldEntry.copy(
                packetId = newPacketId,
                createdAtEpochMs = newManifest.createdAtEpochMs,
                state = TicketOutboxState.QUEUED,
                tickets = emptyList(),
                failure = null
            )
            writeState(newFolder, newEntry, files)
            File(newFolder, TicketPacketManifest.MANIFEST_FILE_NAME)
                .writeText(TicketPacketCodec.manifestToJson(newManifest), Charsets.UTF_8)
            oldFolder.deleteRecursively()
            return StagedTicketPacket(newFolder, newManifest, newEntry)
        } catch (error: IOException) {
            newFolder.deleteRecursively()
            throw error
        }
    }

    private fun resolveValidPacketFolder(packetId: String): File {
        val oldFolder = File(root, packetId)
        val valid = TicketPacketManifest.isValidPacketId(packetId) &&
            File(oldFolder, TicketPacketManifest.MANIFEST_FILE_NAME).isFile &&
            File(oldFolder, STATE_FILE).isFile
        if (!valid) throw IOException("ticket packet is no longer on this device")
        return oldFolder
    }

    private fun verifyOldPayloadsPresent(oldFolder: File, fileSpecs: List<RestageFileSpec>) {
        fileSpecs.forEach { spec ->
            if (!File(oldFolder, spec.name).isFile) {
                throw IOException("staged file ${spec.name} is no longer on this device")
            }
        }
    }

    private fun openAttachmentStream(uriString: String, displayName: String): InputStream {
        val uri = Uri.parse(uriString)
        val stream = if (uri.scheme == FILE_SCHEME) {
            uri.path?.let(::File)?.takeIf(File::isFile)?.inputStream()
        } else {
            context.contentResolver.openInputStream(uri)
        }
        return stream ?: throw IOException("cannot open $displayName")
    }

    private fun restoreAttachments(
        folder: File,
        packetId: String,
        filesArray: JSONArray?
    ): List<TicketAttachmentSource> {
        if (filesArray == null || filesArray.length() == 0) return emptyList()
        val restoreDir = File(File(context.cacheDir, RESTORED_CACHE_DIR), packetId).apply { mkdirs() }
        return (0 until filesArray.length()).mapNotNull { index ->
            restoreOneAttachment(folder, restoreDir, filesArray.optJSONObject(index))
        }
    }

    private fun restoreOneAttachment(
        folder: File,
        restoreDir: File,
        item: JSONObject?
    ): TicketAttachmentSource? {
        val name = item?.optString(KEY_NAME).orEmpty()
        val roleWire = if (item == null || item.isNull(KEY_ROLE)) "" else item.optString(KEY_ROLE)
        val isText = name == TicketPacketManifest.TEXT_FILE_NAME || roleWire == TicketAttachmentRole.TEXT.wire
        val source = File(folder, name)
        val missingOrText = item == null || isText
        val unsafeOrAbsent = !TicketPacketManifest.isSafeFileName(name) || !source.isFile
        if (missingOrText || unsafeOrAbsent) {
            return null
        }
        val mimeType = item.optString(KEY_MIME_TYPE).ifBlank { DEFAULT_MIME }
        val role = TicketAttachmentRole.entries.firstOrNull { it.wire == roleWire }
            ?: TicketAttachmentRole.fromMimeType(mimeType, name)
        val copied = File(restoreDir, name)
        source.inputStream().use { input -> copied.outputStream().use { output -> input.copyTo(output) } }
        return TicketAttachmentSource(Uri.fromFile(copied).toString(), name, mimeType, role)
    }

    private fun readManifestFileSpecs(manifestJson: JSONObject): List<RestageFileSpec> {
        val array = manifestJson.optJSONArray(KEY_FILES) ?: JSONArray()
        return (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            val name = item.getString(KEY_NAME)
            if (!TicketPacketManifest.isSafeFileName(name)) {
                throw IOException("unsafe file name in packet: $name")
            }
            val mimeType = item.optString(KEY_MIME_TYPE).ifBlank { DEFAULT_MIME }
            val roleWire = if (item.isNull(KEY_ROLE)) "" else item.optString(KEY_ROLE)
            val role = TicketAttachmentRole.entries.firstOrNull { it.wire == roleWire }
                ?: if (name == TicketPacketManifest.TEXT_FILE_NAME) {
                    TicketAttachmentRole.TEXT
                } else {
                    TicketAttachmentRole.fromMimeType(mimeType, name)
                }
            RestageFileSpec(name, mimeType, role)
        }
    }

    private fun readOptionalProject(manifestJson: JSONObject): String? =
        if (manifestJson.isNull(KEY_PROJECT)) null else manifestJson.optString(KEY_PROJECT).ifBlank { null }

    private fun readOptionalProjects(manifestJson: JSONObject): List<String> {
        val array = manifestJson.optJSONArray(KEY_PROJECTS) ?: return emptyList()
        return (0 until array.length()).mapNotNull { index -> array.optString(index).ifBlank { null } }
    }

    private fun readOptionalText(manifestJson: JSONObject): String? =
        if (manifestJson.isNull(KEY_TEXT)) null else manifestJson.optString(KEY_TEXT).ifBlank { null }

    private data class RestageFileSpec(val name: String, val mimeType: String, val role: TicketAttachmentRole)

    private fun read(folder: File): StagedTicketPacket? {
        if (!File(folder, TicketPacketManifest.MANIFEST_FILE_NAME).isFile) {
            folder.deleteRecursively()
            return null
        }
        return runCatching {
            val state = JSONObject(File(folder, STATE_FILE).readText())
            StagedTicketPacket(folder, manifestOf(folder, state), entryOf(folder.name, state))
        }.onFailure { Timber.w(it, "Ticket outbox state unreadable: ${folder.name}") }.getOrNull()
    }

    // The manifest bytes on disk are what gets uploaded; this model only drives the upload order.
    private fun manifestOf(folder: File, state: JSONObject): TicketPacketManifest {
        val names = state.getJSONArray(KEY_FILES)
        val files = (0 until names.length()).map { index ->
            val file = names.getJSONObject(index)
            TicketPacketFile(
                name = file.getString("name"),
                size = file.getLong("size"),
                sha256 = file.getString("sha256"),
                mimeType = file.getString("mimeType"),
                role = null
            )
        }
        return TicketPacketManifest(
            packetId = folder.name,
            createdAtEpochMs = state.optLong(KEY_CREATED),
            senderDeviceName = "",
            senderDeviceId = null,
            targetDeviceName = null,
            files = files,
            project = state.optString(KEY_PROJECT).ifEmpty { null },
            text = null
        )
    }

    private fun entryOf(packetId: String, state: JSONObject): TicketOutboxEntry {
        val tickets = state.optJSONArray(KEY_TICKETS) ?: JSONArray()
        return TicketOutboxEntry(
            packetId = packetId,
            createdAtEpochMs = state.optLong(KEY_CREATED),
            title = state.optString(KEY_TITLE),
            project = state.optString(KEY_PROJECT).ifEmpty { null },
            state = stateOf(state.optString(KEY_STATE)),
            tickets = (0 until tickets.length()).map(tickets::getString),
            failure = state.optString(KEY_FAILURE).ifEmpty { null },
            destination = destinationOf(state),
            origin = runCatching { TicketOrigin.valueOf(state.optString(KEY_ORIGIN)) }
                .getOrDefault(TicketOrigin.FEEDBACK)
        )
    }

    // S4808: the waiting state was stored as WAITING_ON_DRIVE before the rename; read as unknown it would
    // fall back to QUEUED and lose the failure line of a packet staged by an earlier version.
    private fun stateOf(stored: String): TicketOutboxState =
        if (stored == LEGACY_STATE_WAITING) {
            TicketOutboxState.WAITING
        } else {
            runCatching { TicketOutboxState.valueOf(stored) }.getOrDefault(TicketOutboxState.QUEUED)
        }

    // The destination key is newer than the resource key, so it is read first and every older file falls through.
    private fun destinationOf(state: JSONObject): TicketDestination = when {
        state.optString(KEY_DESTINATION) == DESTINATION_EXCHANGE_DIRECT -> TicketDestination.ExchangeDirect
        state.has(KEY_INBOX_RESOURCE) -> TicketDestination.Folder(state.getLong(KEY_INBOX_RESOURCE))
        else -> TicketDestination.Drive
    }

    private fun writeState(folder: File, entry: TicketOutboxEntry, files: List<TicketPacketFile>? = null) {
        val previous = runCatching { JSONObject(File(folder, STATE_FILE).readText()) }.getOrNull()
        val json = JSONObject()
            .put(KEY_CREATED, entry.createdAtEpochMs)
            .put(KEY_TITLE, entry.title)
            .put(KEY_PROJECT, entry.project ?: "")
            .put(KEY_STATE, entry.state.name)
            .put(KEY_TICKETS, JSONArray(entry.tickets))
            .put(KEY_FAILURE, entry.failure ?: "")
        // A Drive packet carries no destination key at all, as an S4554 packet never did, and reads back as Drive.
        when (val destination = entry.destination) {
            is TicketDestination.Folder -> json.put(KEY_INBOX_RESOURCE, destination.resourceId)
            TicketDestination.ExchangeDirect -> json.put(KEY_DESTINATION, DESTINATION_EXCHANGE_DIRECT)
            TicketDestination.Drive -> Unit
        }
        // Only the composer's packets carry the key, so a feedback packet's state stays byte-identical.
        if (entry.origin != TicketOrigin.FEEDBACK) json.put(KEY_ORIGIN, entry.origin.name)
        val fileArray = files?.let { list -> JSONArray(list.map(::fileJson)) }
            ?: previous?.optJSONArray(KEY_FILES)
            ?: JSONArray()
        json.put(KEY_FILES, fileArray)
        val temp = File(folder, "$STATE_FILE.tmp")
        temp.writeText(json.toString())
        val target = File(folder, STATE_FILE)
        if (target.exists()) target.delete()
        if (!temp.renameTo(target)) throw IOException("cannot write ticket outbox state")
    }

    private fun fileJson(file: TicketPacketFile): JSONObject = JSONObject()
        .put("name", file.name)
        .put("size", file.size)
        .put("sha256", file.sha256)
        .put("mimeType", file.mimeType)

    private fun writeEntry(
        folder: File,
        name: String,
        mimeType: String,
        role: TicketAttachmentRole,
        open: () -> InputStream
    ): TicketPacketFile {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        val target = File(folder, name)
        open().use { input ->
            target.outputStream().use { output ->
                val buffer = ByteArray(COPY_BUFFER_BYTES)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                    output.write(buffer, 0, read)
                    size += read
                }
            }
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        return TicketPacketFile(name, size, sha, mimeType.ifBlank { DEFAULT_MIME }, role)
    }

    private fun safeName(displayName: String): String {
        val cleaned = displayName.map { ch ->
            if (ch.isISOControl() || ch in UNSAFE_CHARS) '_' else ch
        }.joinToString("").trim().take(MAX_NAME_CHARS)
        return cleaned.takeIf(TicketPacketManifest::isSafeFileName) ?: "attachment"
    }

    private fun uniqueName(name: String, taken: List<String>): String {
        if (name !in taken && name != TicketPacketManifest.TEXT_FILE_NAME) return name
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        return generateSequence(2) { it + 1 }.map { "$base-$it$ext" }.first { it !in taken }
    }

    private fun titleOf(text: String, files: List<TicketPacketFile>): String =
        text.lineSequence().firstOrNull { it.isNotBlank() }?.take(MAX_TITLE_CHARS)
            ?: files.firstOrNull()?.name.orEmpty()

    companion object {
        const val ROOT_DIR = "ticket_outbox"
        private const val STATE_FILE = "state.json"
        private const val KEY_CREATED = "createdAtEpochMs"
        private const val KEY_TITLE = "title"
        private const val KEY_PROJECT = "project"
        private const val KEY_STATE = "state"
        private const val LEGACY_STATE_WAITING = "WAITING_ON_DRIVE"
        private const val KEY_TICKETS = "tickets"
        private const val KEY_FAILURE = "failure"
        private const val KEY_FILES = "files"
        private const val KEY_INBOX_RESOURCE = "inboxResourceId"
        private const val KEY_DESTINATION = "destination"
        private const val DESTINATION_EXCHANGE_DIRECT = "exchange-direct"
        private const val KEY_ORIGIN = "origin"
        private const val KEY_NAME = "name"
        private const val KEY_MIME_TYPE = "mimeType"
        private const val KEY_ROLE = "role"
        private const val KEY_PROJECTS = "projects"
        private const val KEY_TEXT = "text"
        private const val FILE_SCHEME = "file"
        private const val RESTORED_CACHE_DIR = "ticket_restored"
        private const val DEFAULT_MIME = "application/octet-stream"
        private const val TEXT_MIME = "text/markdown"
        private const val COPY_BUFFER_BYTES = 65_536
        private const val MAX_NAME_CHARS = 120
        private const val MAX_TITLE_CHARS = 80
        private const val UNSAFE_CHARS = "/\\:*?\"<>|"
    }
}
