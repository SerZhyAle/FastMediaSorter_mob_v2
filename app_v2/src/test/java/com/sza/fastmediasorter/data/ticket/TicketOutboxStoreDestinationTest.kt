package com.sza.fastmediasorter.data.ticket

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.sza.fastmediasorter.domain.model.ticket.TicketAttachmentRole
import com.sza.fastmediasorter.domain.model.ticket.TicketDestination
import com.sza.fastmediasorter.domain.model.ticket.TicketOrigin
import com.sza.fastmediasorter.domain.model.ticket.TicketOutboxState
import com.sza.fastmediasorter.domain.model.ticket.TicketPacketLimitException
import com.sza.fastmediasorter.domain.model.ticket.TicketPacketManifest
import com.sza.fastmediasorter.domain.port.LocalDeviceIdentity
import com.sza.fastmediasorter.domain.port.LocalDeviceIdentitySource
import com.sza.fastmediasorter.domain.ticket.TicketAttachmentSource
import com.sza.fastmediasorter.domain.ticket.TicketDraft
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * S4806: the destination of a staged packet is read from `state.json` by an explicit key first and by the
 * older resource key second, so a packet written by any earlier version leaves by the path it was staged for.
 * S4808: the same holds for the waiting state, stored under its pre-rename name by earlier versions.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TicketOutboxStoreDestinationTest {

    @get:Rule val temp = TemporaryFolder()

    private lateinit var filesDir: File
    private lateinit var cacheDir: File
    private lateinit var contentResolver: ContentResolver
    private lateinit var store: TicketOutboxStore

    @Before
    fun setUp() {
        filesDir = temp.newFolder("files")
        cacheDir = temp.newFolder("cache")
        val context = mockk<Context>()
        contentResolver = mockk<ContentResolver>()
        val identity = mockk<LocalDeviceIdentitySource>()
        every { context.filesDir } returns filesDir
        every { context.cacheDir } returns cacheDir
        every { context.contentResolver } returns contentResolver
        coEvery { identity.current() } returns LocalDeviceIdentity("dev-id", "Pixel")
        store = TicketOutboxStore(context, identity)
    }

    private fun writePacket(id: String, extraState: String = "", state: String = "QUEUED"): File {
        val folder = File(File(filesDir, TicketOutboxStore.ROOT_DIR), id).apply { mkdirs() }
        File(folder, "manifest.json").writeText("{}")
        File(folder, "state.json").writeText(
            """{"createdAtEpochMs":1,"title":"t","project":"","state":"$state","tickets":[],"failure":"","files":[]""" +
                "$extraState}"
        )
        return folder
    }

    private fun destinationOf(id: String): TicketDestination =
        store.list().single { it.folder.name == id }.entry.destination

    private fun stateOf(folder: File) = JSONObject(File(folder, "state.json").readText())

    @Test
    fun `a state file with no destination and no resource key reads as Drive`() {
        writePacket("a1")
        assertEquals(TicketDestination.Drive, destinationOf("a1"))
    }

    @Test
    fun `a state file with a resource key reads as that folder`() {
        writePacket("a2", ""","inboxResourceId":7""")
        assertEquals(TicketDestination.Folder(7L), destinationOf("a2"))
    }

    @Test
    fun `a state file with the exchange-direct key reads as the direct channel`() {
        writePacket("a3", ""","destination":"exchange-direct"""")
        assertEquals(TicketDestination.ExchangeDirect, destinationOf("a3"))
    }

    @Test
    fun `a rewritten entry keeps the keys earlier versions read`() {
        val drive = writePacket("a4")
        val folder = writePacket("a5", ""","inboxResourceId":7""")
        val direct = writePacket("a6", ""","destination":"exchange-direct"""")
        store.list().forEach { packet -> store.update(packet, packet.entry) }

        val driveState = stateOf(drive)
        assertFalse(driveState.has("destination"))
        assertFalse(driveState.has("inboxResourceId"))

        val folderState = stateOf(folder)
        assertEquals(7L, folderState.getLong("inboxResourceId"))
        assertFalse(folderState.has("destination"))

        val directState = stateOf(direct)
        assertEquals("exchange-direct", directState.getString("destination"))
        assertFalse(directState.has("inboxResourceId"))
    }

    @Test
    fun `a state file written before the waiting rename reads as waiting and is rewritten with the new name`() {
        val folder = writePacket("a7", ""","inboxResourceId":7""", state = "WAITING_ON_DRIVE")
        val packet = store.list().single { it.folder.name == "a7" }
        assertEquals(TicketOutboxState.WAITING, packet.entry.state)

        store.update(packet, packet.entry)
        assertEquals("WAITING", stateOf(folder).getString("state"))
    }

    @Test
    fun `an unknown state name still reads as queued`() {
        writePacket("a8", state = "NOT_A_STATE")
        assertEquals(TicketOutboxState.QUEUED, store.list().single { it.folder.name == "a8" }.entry.state)
    }

    @Test
    fun `readDraft recovers text project destination and copies attachments so discard keeps them`() = runTest {
        val pic = temp.newFile("shot.png").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val staged = store.stage(
            TicketDraft(
                text = "Fix crash on save",
                project = "fms-a",
                attachments = listOf(
                    TicketAttachmentSource(
                        uri = pic.toURI().toString(),
                        displayName = "shot.png",
                        mimeType = "image/png",
                        role = TicketAttachmentRole.SCREENSHOT
                    )
                ),
                destination = TicketDestination.Folder(11L),
                origin = TicketOrigin.TICKET
            )
        )

        val restored = store.readDraft(staged.manifest.packetId)
        assertNotNull(restored)
        assertEquals("Fix crash on save", restored!!.text)
        assertEquals("fms-a", restored.project)
        assertEquals(TicketDestination.Folder(11L), restored.destination)
        assertEquals(1, restored.attachments.size)
        assertEquals("shot.png", restored.attachments.single().displayName)

        store.delete(staged.manifest.packetId)
        val restaged = store.stage(
            TicketDraft(
                text = restored.text,
                project = restored.project,
                attachments = restored.attachments,
                destination = restored.destination,
                origin = TicketOrigin.TICKET
            )
        )
        assertTrue(File(restaged.folder, "shot.png").isFile)
    }

    @Test
    fun `restage creates a new packetId resets state and preserves content`() = runTest {
        val pic = temp.newFile("note.png").apply { writeBytes(byteArrayOf(9, 8, 7)) }
        val staged = store.stage(
            TicketDraft(
                text = "Resend me",
                project = "fms-a",
                attachments = listOf(
                    TicketAttachmentSource(
                        uri = pic.toURI().toString(),
                        displayName = "note.png",
                        mimeType = "image/png",
                        role = TicketAttachmentRole.SCREENSHOT
                    )
                ),
                destination = TicketDestination.Drive,
                origin = TicketOrigin.TICKET
            )
        )
        store.update(
            staged,
            staged.entry.copy(state = TicketOutboxState.FAILED, failure = "FileMissing: missing")
        )

        val resent = store.restage(staged.manifest.packetId)
        assertNotEquals(staged.manifest.packetId, resent.manifest.packetId)
        assertEquals(TicketOutboxState.QUEUED, resent.entry.state)
        assertNull(resent.entry.failure)
        assertEquals("fms-a", resent.manifest.project)
        assertEquals("Resend me", resent.manifest.text)
        assertFalse(staged.folder.exists())
        assertTrue(File(resent.folder, "manifest.json").isFile)
        assertTrue(File(resent.folder, "note.png").isFile)
    }

    @Test
    fun `restage fails without deleting the old folder when a payload file is missing`() = runTest {
        val pic = temp.newFile("gone.png").apply { writeBytes(byteArrayOf(5, 6)) }
        val staged = store.stage(
            TicketDraft(
                text = "Keep intact",
                project = "fms-a",
                attachments = listOf(
                    TicketAttachmentSource(
                        uri = pic.toURI().toString(),
                        displayName = "gone.png",
                        mimeType = "image/png",
                        role = TicketAttachmentRole.SCREENSHOT
                    )
                ),
                destination = TicketDestination.Drive,
                origin = TicketOrigin.TICKET
            )
        )
        assertTrue(File(staged.folder, "gone.png").delete())

        var threw = false
        try {
            store.restage(staged.manifest.packetId)
        } catch (_: IOException) {
            threw = true
        }
        assertTrue(threw)
        assertTrue(staged.folder.exists())
    }

    @Test
    fun `staging a voice-only draft omits text file and manifest text and restores cleanly`() = runTest {
        val audio = temp.newFile("voice-note-1.m4a").apply { writeBytes(byteArrayOf(1, 2, 3, 4, 5)) }
        val voice = TicketAttachmentSource(
            uri = audio.toURI().toString(),
            displayName = "voice-note-1.m4a",
            mimeType = "audio/mp4",
            role = TicketAttachmentRole.VOICE
        )
        val staged = store.stage(
            TicketDraft(
                text = "   ",
                project = "fms-a",
                attachments = listOf(voice),
                destination = TicketDestination.Drive,
                origin = TicketOrigin.TICKET
            )
        )

        assertFalse(File(staged.folder, "text.md").exists())
        assertNull(staged.manifest.text)
        val manifestJson = JSONObject(File(staged.folder, "manifest.json").readText())
        assertFalse(manifestJson.has("text"))
        assertEquals(1, staged.manifest.files.size)
        assertEquals(TicketAttachmentRole.VOICE, staged.manifest.files.single().role)
        assertEquals("voice-note-1.m4a", staged.entry.title)

        val restored = store.readDraft(staged.manifest.packetId)
        assertNotNull(restored)
        assertEquals("", restored!!.text)
        assertEquals(1, restored.attachments.size)
        assertEquals(TicketAttachmentRole.VOICE, restored.attachments.single().role)
        assertEquals("voice-note-1.m4a", restored.attachments.single().displayName)
    }

    @Test
    fun `staging rejects more than 50 files counting text and leaves outbox empty`() = runTest {
        val sample = temp.newFile("tiny.bin").apply { writeBytes(byteArrayOf(1)) }
        val attachments = (1..TicketPacketManifest.MAX_FILES).map { index ->
            TicketAttachmentSource(
                uri = sample.toURI().toString(),
                displayName = "file-$index.bin",
                mimeType = "application/octet-stream",
                role = TicketAttachmentRole.OTHER,
                sizeBytes = 1L
            )
        }
        val error = runCatching {
            store.stage(
                TicketDraft(
                    text = "Text counts as one file",
                    project = null,
                    attachments = attachments,
                    destination = TicketDestination.Drive,
                    origin = TicketOrigin.TICKET
                )
            )
        }.exceptionOrNull()

        assertTrue(error is TicketPacketLimitException.TooManyFiles)
        val tooMany = error as TicketPacketLimitException.TooManyFiles
        assertEquals(TicketPacketManifest.MAX_FILES + 1, tooMany.fileCount)
        assertEquals(TicketPacketManifest.MAX_FILES, tooMany.maxFiles)
        assertEquals(1, tooMany.excessFiles)
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun `staging rejects a 205 MiB attachment before copying and reports 5 MB excess`() = runTest {
        val oversized = TicketAttachmentSource(
            uri = "content://provider/huge.mp4",
            displayName = "huge.mp4",
            mimeType = "video/mp4",
            role = TicketAttachmentRole.OTHER,
            sizeBytes = OVER_LIMIT_MIB * BYTES_PER_MIB
        )
        val error = runCatching {
            store.stage(
                TicketDraft(
                    text = "",
                    project = null,
                    attachments = listOf(oversized),
                    destination = TicketDestination.ExchangeDirect,
                    origin = TicketOrigin.TICKET
                )
            )
        }.exceptionOrNull()

        assertTrue(error is TicketPacketLimitException.TooLarge)
        val tooLarge = error as TicketPacketLimitException.TooLarge
        assertEquals(MAX_MIB, tooLarge.maxMb)
        assertEquals(EXPECTED_EXCESS_MIB, tooLarge.excessMb)
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun `staging rounds partial megabyte excess upward when text pushes a 205 MiB file over`() = runTest {
        val oversized = TicketAttachmentSource(
            uri = "content://provider/huge-with-text.mp4",
            displayName = "huge-with-text.mp4",
            mimeType = "video/mp4",
            role = TicketAttachmentRole.OTHER,
            sizeBytes = OVER_LIMIT_MIB * BYTES_PER_MIB
        )
        val error = runCatching {
            store.stage(
                TicketDraft(
                    text = "A short note adds a few bytes",
                    project = null,
                    attachments = listOf(oversized),
                    destination = TicketDestination.Drive,
                    origin = TicketOrigin.TICKET
                )
            )
        }.exceptionOrNull()

        assertTrue(error is TicketPacketLimitException.TooLarge)
        val tooLarge = error as TicketPacketLimitException.TooLarge
        assertEquals(EXPECTED_EXCESS_WITH_TEXT_MIB, tooLarge.excessMb)
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun `staging rejects an oversized stream whose upfront size is unknown and cleans up partial folder`() = runTest {
        val uriString = "content://provider/unknown-size.bin"
        val uri = Uri.parse(uriString)
        every { contentResolver.openAssetFileDescriptor(uri, "r") } returns null
        every { contentResolver.openInputStream(uri) } returns ZeroInputStream(STREAM_OVER_LIMIT_MIB * BYTES_PER_MIB)

        val error = runCatching {
            store.stage(
                TicketDraft(
                    text = "",
                    project = null,
                    attachments = listOf(
                        TicketAttachmentSource(
                            uri = uriString,
                            displayName = "unknown-size.bin",
                            mimeType = "application/octet-stream",
                            role = TicketAttachmentRole.OTHER
                        )
                    ),
                    destination = TicketDestination.Folder(1L),
                    origin = TicketOrigin.FEEDBACK
                )
            )
        }.exceptionOrNull()

        assertTrue(error is TicketPacketLimitException.TooLarge)
        assertTrue(store.list().isEmpty())
        assertTrue(File(filesDir, TicketOutboxStore.ROOT_DIR).listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `readLastDestination returns null when absent and round-trips Drive ExchangeDirect and Folder`() {
        assertNull(store.readLastDestination())

        store.writeLastDestination(TicketDestination.ExchangeDirect)
        assertEquals(TicketDestination.ExchangeDirect, store.readLastDestination())

        store.writeLastDestination(TicketDestination.Folder(FOLDER_ID))
        assertEquals(TicketDestination.Folder(FOLDER_ID), store.readLastDestination())

        store.writeLastDestination(TicketDestination.Drive)
        assertEquals(TicketDestination.Drive, store.readLastDestination())
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun `exchangeAccountIdentity persists in state json and carries across restage`() = runTest {
        val staged = store.stage(
            TicketDraft(
                text = "Direct note",
                project = "fms-a",
                attachments = emptyList(),
                destination = TicketDestination.ExchangeDirect,
                origin = TicketOrigin.TICKET,
                exchangeAccountIdentity = ACCOUNT_ID,
            )
        )
        assertEquals(ACCOUNT_ID, staged.entry.exchangeAccountIdentity)
        val reloaded = store.list().single { it.entry.packetId == staged.manifest.packetId }
        assertEquals(ACCOUNT_ID, reloaded.entry.exchangeAccountIdentity)

        store.update(reloaded, reloaded.entry.copy(state = TicketOutboxState.FAILED, failure = "PacketNotFound"))
        val resent = store.restage(staged.manifest.packetId, fallbackAccountIdentity = FALLBACK_ACCOUNT_ID)
        assertEquals(ACCOUNT_ID, resent.entry.exchangeAccountIdentity)
    }

    @Test
    fun `findMatchingActive matches active or processed notes and ignores failed ones`() = runTest {
        val pic = temp.newFile("dup.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val attachment = TicketAttachmentSource(
            uri = pic.toURI().toString(),
            displayName = "dup.png",
            mimeType = "image/png",
            role = TicketAttachmentRole.SCREENSHOT,
        )
        val draft = TicketDraft(
            text = "  Same body  ",
            project = "fms-a",
            attachments = listOf(attachment),
            destination = TicketDestination.ExchangeDirect,
            origin = TicketOrigin.TICKET,
        )
        val staged = store.stage(draft)
        assertEquals(staged.manifest.packetId, store.findMatchingActive(draft)?.packetId)

        val differentProject = draft.copy(project = "canon")
        assertNull(store.findMatchingActive(differentProject))

        store.update(staged, staged.entry.copy(state = TicketOutboxState.PROCESSED, tickets = listOf("fms-a:S0010")))
        assertEquals(staged.manifest.packetId, store.findMatchingActive(draft)?.packetId)

        val current = store.list().single { it.entry.packetId == staged.manifest.packetId }
        store.update(current, current.entry.copy(state = TicketOutboxState.FAILED, failure = "PacketNotFound"))
        assertNull(store.findMatchingActive(draft))
    }

    private class ZeroInputStream(private var remaining: Long) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0L) return -1
            remaining--
            return 0
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            val count = minOf(len.toLong(), remaining).toInt()
            b.fill(0, off, off + count)
            remaining -= count
            return count
        }
    }

    private companion object {
        const val BYTES_PER_MIB = 1024L * 1024L
        const val MAX_MIB = 200
        const val OVER_LIMIT_MIB = 205L
        const val STREAM_OVER_LIMIT_MIB = 201L
        const val EXPECTED_EXCESS_MIB = 5
        const val EXPECTED_EXCESS_WITH_TEXT_MIB = 6
        const val FOLDER_ID = 42L
        const val ACCOUNT_ID = "server-a:443/alice"
        const val FALLBACK_ACCOUNT_ID = "server-b:443/bob"
    }
}
