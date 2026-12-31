package com.sza.fastmediasorter.domain.usecase.notes

import com.sza.fastmediasorter.data.notes.ActiveNoteDraftStoreImpl
import com.sza.fastmediasorter.data.notes.NoteDecode
import com.sza.fastmediasorter.data.notes.NoteItem
import com.sza.fastmediasorter.data.notes.NoteKind
import com.sza.fastmediasorter.data.notes.NotePayload
import com.sza.fastmediasorter.data.notes.NotePayloadCodec
import com.sza.fastmediasorter.data.notes.NotesSyncStateStore
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.notes.NotesSyncOutcome
import com.sza.fastmediasorter.domain.notes.ActiveNoteDraft
import com.sza.fastmediasorter.domain.repository.NotesListOutcome
import com.sza.fastmediasorter.domain.repository.NotesPutOutcome
import com.sza.fastmediasorter.domain.repository.NotesSyncRemote
import com.sza.fastmediasorter.domain.repository.RemoteNote
import com.sza.fastmediasorter.domain.repository.RemoteNoteContent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SyncNotesThroughExchangeUseCaseTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val notesDir: File get() = File(temp.root, "Notes").also { it.mkdirs() }
    private val editorTempDir: File get() = File(temp.root, "editor-temp").also { it.mkdirs() }

    private fun draftStore(editorDir: File = editorTempDir) = ActiveNoteDraftStoreImpl(
        file = File(temp.root, "draft/active-draft.json"),
        ioDispatcher = Dispatchers.Unconfined,
        editorDraftDir = editorDir,
    )

    private fun useCase(
        remote: FakeNotesRemote,
        activeDraftStore: ActiveNoteDraftStoreImpl = draftStore(),
    ) =
        SyncNotesThroughExchangeUseCase(
            remote,
            NotesSyncStateStore(File(temp.root, "state/state.json")),
            activeDraftStore,
            Dispatchers.Unconfined,
        )

    private suspend fun SyncNotesThroughExchangeUseCase.sync() = invoke(notesDir, DEVICE)

    private fun noteFiles(): Map<String, String> =
        notesDir.listFiles().orEmpty().filter { it.isFile }.associate { it.name to it.readText() }

    @Test
    fun `option off sends nothing`() = runBlocking {
        val remote = FakeNotesRemote(entry = null)
        File(notesDir, "a.txt").writeText("hello")

        assertEquals(NotesSyncOutcome.Off, useCase(remote).sync())
        assertEquals(0, remote.calls)
    }

    @Test
    fun `a server without sealed gets no put`() = runBlocking {
        val remote = FakeNotesRemote(sealed = false)
        File(notesDir, "a.txt").writeText("hello")

        assertEquals(NotesSyncOutcome.ServerNoE2e, useCase(remote).sync())
        assertEquals(0, remote.puts)
    }

    @Test
    fun `a local note becomes one stored record`() = runBlocking {
        val remote = FakeNotesRemote()
        File(notesDir, "a.txt").writeText("hello")

        useCase(remote).sync()

        assertEquals(listOf("hello"), remote.liveTexts())
    }

    @Test
    fun `a remote record becomes a txt file`() = runBlocking {
        val remote = FakeNotesRemote()
        remote.otherDevicePut(NOTE_ID, "from pc")

        useCase(remote).sync()

        assertEquals(listOf("from pc"), noteFiles().values.toList())
        assertTrue(noteFiles().keys.single().endsWith(".txt"))
    }

    @Test
    fun `an edit on the other side comes back`() = runBlocking {
        val remote = FakeNotesRemote()
        val sync = useCase(remote)
        remote.otherDevicePut(NOTE_ID, "first")
        sync.sync()

        remote.otherDevicePut(NOTE_ID, "second")
        sync.sync()

        assertEquals(listOf("second"), noteFiles().values.toList())
    }

    @Test
    fun `a local edit is sent over its revision`() = runBlocking {
        val remote = FakeNotesRemote()
        val sync = useCase(remote)
        remote.otherDevicePut(NOTE_ID, "first")
        sync.sync()

        File(notesDir, noteFiles().keys.single()).writeText("edited here")
        sync.sync()

        assertEquals("edited here", remote.textOf(NOTE_ID))
        assertEquals(1, remote.records.size)
    }

    @Test
    fun `a remote delete removes an unchanged file`() = runBlocking {
        val remote = FakeNotesRemote()
        val sync = useCase(remote)
        remote.otherDevicePut(NOTE_ID, "bye")
        sync.sync()

        remote.otherDeviceDelete(NOTE_ID)
        sync.sync()

        assertTrue(noteFiles().isEmpty())
    }

    @Test
    fun `a remote delete keeps an edited file as a new note`() = runBlocking {
        val remote = FakeNotesRemote()
        val sync = useCase(remote)
        remote.otherDevicePut(NOTE_ID, "base")
        sync.sync()
        File(notesDir, noteFiles().keys.single()).writeText("my edit")

        remote.otherDeviceDelete(NOTE_ID)
        sync.sync()

        assertEquals(listOf("my edit"), noteFiles().values.toList())
        assertEquals(listOf("my edit"), remote.liveTexts())
        assertTrue(remote.records.getValue(NOTE_ID).payload == null)
    }

    @Test
    fun `a local delete against a remote edit keeps the note`() = runBlocking {
        val remote = FakeNotesRemote()
        val sync = useCase(remote)
        remote.otherDevicePut(NOTE_ID, "base")
        sync.sync()
        File(notesDir, noteFiles().keys.single()).delete()

        remote.otherDevicePut(NOTE_ID, "their edit")
        sync.sync()

        assertEquals(listOf("their edit"), noteFiles().values.toList())
        assertEquals(listOf("their edit"), remote.liveTexts())
    }

    @Test
    fun `a local delete racing a remote edit on put keeps the note`() = runBlocking {
        val remote = FakeNotesRemote()
        val sync = useCase(remote)
        remote.otherDevicePut(NOTE_ID, "base")
        sync.sync()
        File(notesDir, noteFiles().keys.single()).delete()

        remote.beforeNextPut = { remote.otherDevicePut(NOTE_ID, "their edit") }
        sync.sync()

        assertEquals(listOf("their edit"), noteFiles().values.toList())
    }

    @Test
    fun `both edited keeps two files and loses no text`() = runBlocking {
        val remote = FakeNotesRemote()
        val sync = useCase(remote)
        remote.otherDevicePut(NOTE_ID, "base")
        sync.sync()
        File(notesDir, noteFiles().keys.single()).writeText("mine")

        remote.otherDevicePut(NOTE_ID, "theirs")
        sync.sync()

        assertEquals(setOf("mine", "theirs"), noteFiles().values.toSet())
        assertEquals(setOf("mine", "theirs"), remote.liveTexts().toSet())
        assertTrue(noteFiles().keys.any { it.contains(DEVICE) })
    }

    @Test
    fun `a put racing a remote edit keeps both versions`() = runBlocking {
        val remote = FakeNotesRemote()
        val sync = useCase(remote)
        remote.otherDevicePut(NOTE_ID, "base")
        sync.sync()
        File(notesDir, noteFiles().keys.single()).writeText("mine")

        remote.beforeNextPut = { remote.otherDevicePut(NOTE_ID, "theirs") }
        sync.sync()

        assertEquals(setOf("mine", "theirs"), noteFiles().values.toSet())
        assertEquals(setOf("mine", "theirs"), remote.liveTexts().toSet())
    }

    @Test
    fun `a put racing a remote delete resends the text as a new note`() = runBlocking {
        val remote = FakeNotesRemote()
        val sync = useCase(remote)
        remote.otherDevicePut(NOTE_ID, "base")
        sync.sync()
        File(notesDir, noteFiles().keys.single()).writeText("mine")

        remote.beforeNextPut = { remote.otherDeviceDelete(NOTE_ID) }
        sync.sync()

        assertEquals(listOf("mine"), noteFiles().values.toList())
        assertEquals(listOf("mine"), remote.liveTexts())
        assertTrue(remote.records.getValue(NOTE_ID).payload == null)
    }

    @Test
    fun `an older copy is refused and the delete stays`() = runBlocking {
        val remote = FakeNotesRemote()
        val sync = useCase(remote)
        remote.otherDevicePut(NOTE_ID, "base")
        sync.sync()
        val oldRevision = remote.records.getValue(NOTE_ID).revision
        File(notesDir, noteFiles().keys.single()).delete()
        sync.sync()

        val late = remote.put(ENTRY, NOTE_ID, oldRevision, NotePayloadCodec.encode(payloadOf("old copy")))
        sync.sync()

        assertTrue(late is NotesPutOutcome.Conflict)
        assertTrue(remote.records.getValue(NOTE_ID).payload == null)
        assertTrue(noteFiles().isEmpty())
    }

    @Test
    fun `a payload above the limit is reported and not sent`() = runBlocking {
        val remote = FakeNotesRemote()
        File(notesDir, "big.txt").writeText("a".repeat(NotePayloadCodec.MAX_PAYLOAD_BYTES + 1))

        val outcome = useCase(remote).sync() as NotesSyncOutcome.Synced

        assertEquals(listOf("big.txt"), outcome.tooLarge)
        assertEquals(0, remote.puts)
    }

    @Test
    fun `a full answer after a purge deletes the purged note`() = runBlocking {
        val remote = FakeNotesRemote()
        val sync = useCase(remote)
        remote.otherDevicePut(NOTE_ID, "gone soon")
        sync.sync()

        remote.otherDeviceDelete(NOTE_ID)
        remote.purgeTombstones()
        sync.sync()

        assertTrue(noteFiles().isEmpty())
    }

    @Test
    fun `a purged record conflict keeps a local edit as a new note`() = runBlocking {
        val remote = FakeNotesRemote()
        val sync = useCase(remote)
        remote.otherDevicePut(NOTE_ID, "before")
        sync.sync()
        notesDir.listFiles().orEmpty().single().writeText("edited")
        remote.beforeNextPut = { remote.records.remove(NOTE_ID) }

        val result = sync.sync() as NotesSyncOutcome.Synced

        assertEquals(0, result.refused)
        assertFalse(NOTE_ID in remote.records)
        assertEquals(listOf("edited"), remote.liveTexts())
    }

    @Test
    fun `a purged record conflict completes a local delete`() = runBlocking {
        val remote = FakeNotesRemote()
        val sync = useCase(remote)
        remote.otherDevicePut(NOTE_ID, "before")
        sync.sync()
        assertTrue(notesDir.listFiles().orEmpty().single().delete())
        remote.beforeNextPut = { remote.records.remove(NOTE_ID) }

        val result = sync.sync() as NotesSyncOutcome.Synced
        val putsAfterDelete = remote.puts
        sync.sync()

        assertEquals(0, result.refused)
        assertTrue(noteFiles().isEmpty())
        assertEquals(putsAfterDelete, remote.puts)
    }

    @Test
    fun `capacity rejection survives restart and a later edit can sync`() = runBlocking {
        val remote = FakeNotesRemote()
        val note = File(notesDir, "a.txt").apply { writeText("kept locally") }
        remote.refuseCapacity = true

        val first = useCase(remote).sync() as NotesSyncOutcome.Synced
        val second = useCase(remote).sync() as NotesSyncOutcome.Synced

        assertEquals(listOf(note.name), first.tooLarge)
        assertEquals(first.tooLarge, second.tooLarge)
        assertEquals(1, remote.puts)
        assertEquals("kept locally", note.readText())

        remote.refuseCapacity = false
        note.writeText("edited")
        useCase(remote).sync()

        assertEquals(2, remote.puts)
        assertEquals(listOf("edited"), remote.liveTexts())
    }

    @Test
    fun `an unchanged note is not sent again`() = runBlocking {
        val remote = FakeNotesRemote()
        val sync = useCase(remote)
        File(notesDir, "a.txt").writeText("hello")
        sync.sync()
        val putsAfterFirst = remote.puts

        sync.sync()

        assertEquals(putsAfterFirst, remote.puts)
        assertFalse(noteFiles().isEmpty())
    }

    @Test
    fun `remote checklist update clears stale pre-sync drafts and reflects rev 13 on disk`() = runBlocking {
        val remote = FakeNotesRemote()
        val store = draftStore()
        val sync = useCase(remote, store)
        val initialItems = (1..8).map { index ->
            NoteItem("item-$index", "f812-item-$index", checked = index <= 3, position = index - 1)
        }
        remote.otherDevicePutPayload(NOTE_ID, checklistPayload(initialItems))
        sync.sync()

        val noteName = noteFiles().keys.single()
        val noteFile = File(notesDir, noteName)
        val staleText = noteFile.readText()
        val editorDraft = editorDraftFile(noteFile.absolutePath).apply { writeText(staleText) }
        store.save(
            ActiveNoteDraft(
                filePath = noteFile.absolutePath,
                intendedName = noteName,
                targetParentPath = notesDir.absolutePath,
                content = staleText,
                isDeferredNewNote = false,
                isChecklistMode = true,
            ),
        )

        val editedItems = (1..7).map { index ->
            val label = if (index == 7) "f812-item-7-EDITED" else "f812-item-$index"
            NoteItem("item-$index", label, checked = index <= 3, position = index - 1)
        }
        remote.otherDevicePutPayload(NOTE_ID, checklistPayload(editedItems))
        sync.sync()

        val updatedText = noteFile.readText()
        assertTrue(updatedText.contains("f812-item-7-EDITED"))
        assertFalse(updatedText.contains("f812-item-8"))
        assertNull(store.read())
        assertFalse(editorDraft.exists())
    }

    @Test
    fun `remote update preserves diverged unsaved draft and explicit discard clears both stores`() = runBlocking {
        val remote = FakeNotesRemote()
        val store = draftStore()
        val sync = useCase(remote, store)
        remote.otherDevicePut(NOTE_ID, "base")
        sync.sync()

        val noteName = noteFiles().keys.single()
        val noteFile = File(notesDir, noteName)
        val editorDraft = editorDraftFile(noteFile.absolutePath).apply { writeText("unsaved local edit") }
        val activeDraft = ActiveNoteDraft(
            filePath = noteFile.absolutePath,
            intendedName = noteName,
            targetParentPath = notesDir.absolutePath,
            content = "unsaved local edit",
            isDeferredNewNote = false,
        )
        store.save(activeDraft)

        remote.otherDevicePut(NOTE_ID, "remote edit")
        sync.sync()

        assertEquals("remote edit", noteFile.readText())
        assertEquals(activeDraft, store.read())
        assertTrue(editorDraft.exists())

        store.clear(noteFile.absolutePath)
        assertNull(store.read())
        assertFalse(editorDraft.exists())
    }

    @Test
    fun `synced outcome prefers login over raw ipv4 host`() = runBlocking {
        val entry = ENTRY.copy(host = "193.178.50.43", login = "lab-main")
        val remote = FakeNotesRemote(entry = entry)

        val outcome = useCase(remote).sync() as NotesSyncOutcome.Synced

        assertEquals("lab-main", outcome.host)
    }

    @Test
    fun `synced outcome prefers login over raw ipv6 host`() = runBlocking {
        val entry = ENTRY.copy(host = "2001:db8::7", login = "alice")
        val remote = FakeNotesRemote(entry = entry)

        val outcome = useCase(remote).sync() as NotesSyncOutcome.Synced

        assertEquals("alice", outcome.host)
    }

    @Test
    fun `synced outcome falls back to dns host when login is blank`() = runBlocking {
        val entry = ENTRY.copy(host = "exchange.local", login = "   ")
        val remote = FakeNotesRemote(entry = entry)

        val outcome = useCase(remote).sync() as NotesSyncOutcome.Synced

        assertEquals("exchange.local", outcome.host)
    }

    @Test
    fun `synced outcome clears raw ipv4 host when login is blank`() = runBlocking {
        val entry = ENTRY.copy(host = "193.178.50.43", login = "")
        val remote = FakeNotesRemote(entry = entry)

        val outcome = useCase(remote).sync() as NotesSyncOutcome.Synced

        assertEquals("", outcome.host)
    }

    @Test
    fun `late-joining device triggers reseal of pre-join live notes and checklists while keeping tombstones deleted`() =
        runBlocking {
            val remote = FakeNotesRemote(currentRecipients = setOf(PHONE_ID, OLD_PC_ID))
            val sync = useCase(remote)
            File(notesDir, "prejoin.txt").writeText("hello before join")
            val checklistId = "2c9e6679-7425-40de-944b-e07fc1f90ae8"
            val deletedId = "3c9e6679-7425-40de-944b-e07fc1f90ae9"
            remote.otherDevicePutPayload(
                checklistId,
                checklistPayload(listOf(NoteItem("item-1", "buy milk", checked = false, position = 0))),
            )
            remote.otherDeviceDelete(deletedId)
            sync.sync()

            val preJoinNoteId = remote.records.entries.first { it.key != checklistId && it.key != deletedId }.key
            assertEquals(setOf(PHONE_ID, OLD_PC_ID), remote.records[preJoinNoteId]?.recipientIds)
            assertEquals(setOf(PHONE_ID, OLD_PC_ID), remote.records[checklistId]?.recipientIds)
            assertNull(remote.records[deletedId]?.payload)

            // A new PC joins with notes role; no local edits happen.
            remote.currentRecipients = setOf(PHONE_ID, OLD_PC_ID, LATE_PC_ID)
            val putsBefore = remote.puts
            val outcome = sync.sync() as NotesSyncOutcome.Synced

            assertEquals(2, outcome.sent)
            assertEquals(putsBefore + 2, remote.puts)
            assertEquals(setOf(PHONE_ID, OLD_PC_ID, LATE_PC_ID), remote.records[preJoinNoteId]?.recipientIds)
            assertEquals(setOf(PHONE_ID, OLD_PC_ID, LATE_PC_ID), remote.records[checklistId]?.recipientIds)
            assertNull(remote.records[deletedId]?.payload)

            // Next sync with the same recipients does no full list and no extra puts.
            val listsBefore = remote.listCalls
            val putsAfterReseal = remote.puts
            sync.sync()
            assertEquals(listsBefore + 1, remote.listCalls)
            assertEquals(putsAfterReseal, remote.puts)
        }

    @Test
    fun `note-conflict during reseal applies server version without creating a duplicate local file`() = runBlocking {
        val remote = FakeNotesRemote(currentRecipients = setOf(PHONE_ID, OLD_PC_ID))
        val sync = useCase(remote)
        File(notesDir, "shared.txt").writeText("v1")
        sync.sync()
        val noteId = remote.records.keys.single()

        remote.currentRecipients = setOf(PHONE_ID, OLD_PC_ID, LATE_PC_ID)
        remote.beforeNextPut = {
            remote.otherDevicePut(noteId, "v2 from other pc")
        }
        sync.sync()

        assertEquals(mapOf("shared.txt" to "v2 from other pc"), noteFiles())
    }

    private fun editorDraftFile(sourceFilePath: String): File {
        val hash = sourceFilePath.hashCode().toUInt().toString(16)
        return File(editorTempDir, "draft_$hash.txt")
    }

    private class Record(
        val revision: Long,
        val payload: ByteArray?,
        val recipientIds: Set<String> = emptySet(),
    )

    private class FakeNotesRemote(
        private val entry: DeviceExchangeAccountEntry? = ENTRY,
        private val sealed: Boolean = true,
        var currentRecipients: Set<String> = emptySet(),
    ) : NotesSyncRemote {
        val records = linkedMapOf<String, Record>()
        var calls = 0
        var listCalls = 0
        var puts = 0
        var beforeNextPut: (() -> Unit)? = null
        var refuseCapacity = false
        private var counter = 0L
        private var fullNext = false

        override suspend fun entry(): DeviceExchangeAccountEntry? = entry

        override suspend fun list(entry: DeviceExchangeAccountEntry, since: Long): NotesListOutcome {
            calls++
            listCalls++
            if (!sealed) return NotesListOutcome.NotSealed
            val full = fullNext
            fullNext = false
            val notes = records.filter { full || it.value.revision > since }
                .map { (id, record) -> remoteOf(id, record) }
            return NotesListOutcome.Listed(counter, full, notes, currentRecipients)
        }

        override suspend fun put(
            entry: DeviceExchangeAccountEntry,
            noteId: String,
            baseRevision: Long,
            payload: ByteArray?,
        ): NotesPutOutcome {
            calls++
            beforeNextPut?.also { beforeNextPut = null }?.invoke()
            if (sealed) puts++
            val stored = records[noteId]
            val accepted = if (stored == null) baseRevision == 0L else baseRevision == stored.revision
            return when {
                !sealed -> NotesPutOutcome.NotSealed
                !accepted -> NotesPutOutcome.Conflict(stored?.let { remoteOf(noteId, it) })
                refuseCapacity -> NotesPutOutcome.TooLarge
                else -> {
                    records[noteId] = Record(
                        ++counter,
                        payload,
                        if (payload == null) emptySet() else currentRecipients,
                    )
                    NotesPutOutcome.Stored(counter)
                }
            }
        }

        fun otherDevicePut(noteId: String, text: String) {
            records[noteId] = Record(++counter, NotePayloadCodec.encode(payloadOf(text)), currentRecipients)
        }

        fun otherDevicePutPayload(noteId: String, payload: NotePayload) {
            records[noteId] = Record(++counter, NotePayloadCodec.encode(payload), currentRecipients)
        }

        fun otherDeviceDelete(noteId: String) {
            records[noteId] = Record(++counter, null, emptySet())
        }

        fun purgeTombstones() {
            records.entries.removeAll { it.value.payload == null }
            fullNext = true
        }

        fun textOf(noteId: String): String? = records[noteId]?.payload?.let(::textOf)

        fun liveTexts(): List<String> = records.values.mapNotNull { it.payload?.let(::textOf) }

        private fun textOf(bytes: ByteArray): String? =
            (NotePayloadCodec.decode(bytes) as? NoteDecode.Decoded)?.payload?.text

        private fun remoteOf(noteId: String, record: Record) = RemoteNote(
            noteId = noteId,
            revision = record.revision,
            content = record.payload?.let(RemoteNoteContent::Payload) ?: RemoteNoteContent.Deleted,
            recipientIds = record.recipientIds,
        )
    }

    private companion object {
        const val NOTE_ID = "0b9c6f2e-7d41-4a8e-9f3a-1c2d3e4f5a6b"
        const val DEVICE = "Pixel"
        const val PHONE_ID = "device-1"
        const val OLD_PC_ID = "device-2"
        const val LATE_PC_ID = "device-3"
        const val STAMP = "2026-11-14T10:00:00Z"
        val ENTRY = DeviceExchangeAccountEntry(
            host = "exchange.local",
            port = 7777,
            login = "owner",
            deviceId = "device-1",
            pinnedCertificate = null,
        )

        fun payloadOf(text: String) = NotePayload(
            title = null,
            kind = NoteKind.TEXT,
            text = text,
            items = emptyList(),
            createdAt = STAMP,
            updatedAt = STAMP,
        )

        fun checklistPayload(items: List<NoteItem>) = NotePayload(
            title = null,
            kind = NoteKind.CHECKLIST,
            text = null,
            items = items,
            createdAt = STAMP,
            updatedAt = STAMP,
        )
    }
}
