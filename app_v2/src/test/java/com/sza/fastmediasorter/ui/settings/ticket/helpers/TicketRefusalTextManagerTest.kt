package com.sza.fastmediasorter.ui.settings.ticket.helpers

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.ticket.TicketDestination
import com.sza.fastmediasorter.domain.model.ticket.TicketDirectFailureCodes
import com.sza.fastmediasorter.domain.model.ticket.TicketOutboxEntry
import com.sza.fastmediasorter.domain.model.ticket.TicketOutboxState
import com.sza.fastmediasorter.domain.model.ticket.TicketProject
import com.sza.fastmediasorter.ui.settings.ticket.helpers.TicketRefusalTextManager.Companion.directWaitingRes
import com.sza.fastmediasorter.ui.settings.ticket.helpers.TicketRefusalTextManager.Companion.isAlreadyFiled
import com.sza.fastmediasorter.ui.settings.ticket.helpers.TicketRefusalTextManager.Companion.parseDuplicateTarget
import com.sza.fastmediasorter.ui.settings.ticket.helpers.TicketRefusalTextManager.Companion.projectDisplayName
import com.sza.fastmediasorter.ui.settings.ticket.helpers.TicketRefusalTextManager.Companion.queuedStateRes
import com.sza.fastmediasorter.ui.settings.ticket.helpers.TicketRefusalTextManager.Companion.reasonRes
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TicketRefusalTextManagerTest {

    private val groups = mapOf(
        R.string.ticket_inbox_refusal_damaged to listOf(
            "FolderMissing", "ManifestMissing", "ManifestInvalidJson", "FilesMemberMissing",
            "FileSizeMismatch", "FileHashMismatch", "UnexpectedFile", "TotalSizeMismatch", "FileNamesMismatch"
        ),
        R.string.ticket_inbox_refusal_incomplete to listOf("FileMissing"),
        R.string.ticket_inbox_refusal_too_big to listOf("PacketTooLarge", "TooManyFiles"),
        R.string.ticket_inbox_refusal_empty to listOf("TextInvalid"),
        R.string.ticket_inbox_refusal_file_name to listOf("FileNameUnsafe"),
        R.string.ticket_inbox_refusal_project to listOf("ProjectKeyInvalid"),
        R.string.ticket_inbox_refusal_version to listOf("SchemaVersionUnsupported", "PayloadKindNotTicket"),
        R.string.ticket_inbox_refusal_already_filed to listOf("DedupHit", "DuplicateActiveRecord"),
        R.string.ticket_inbox_refusal_filing to listOf("CaptureFailed", "RetryCeiling"),
        R.string.ticket_inbox_refusal_generic to listOf(
            "PacketIdInvalid", "CreatedAtInvalid", "SenderDeviceNameInvalid", "MemberInvalid", "TtlInvalid",
            "StatusInvalid", "FileEntryInvalid", "RoleInvalid", "AuthInvalid"
        )
    )

    @Test
    fun `every reason name of the contract lands in its group`() {
        groups.forEach { (expected, names) ->
            names.forEach { name ->
                assertEquals(name, expected, reasonRes("$name: detail from the PC"))
            }
        }
    }

    @Test
    fun `all thirty distinct reason names are covered`() {
        assertEquals(30, groups.values.sumOf { it.size })
    }

    @Test
    fun `a doubled FileMissing reason shows the incomplete-transfer line`() {
        val raw = "FileMissing: FileMissing: the payload file 'text.md' is not in the folder"
        assertEquals(R.string.ticket_inbox_refusal_incomplete, reasonRes(raw))
    }

    @Test
    fun `a doubled FileHashMismatch reason shows the damaged-data line`() {
        val raw = "FileHashMismatch: FileHashMismatch: sha256 mismatch"
        assertEquals(R.string.ticket_inbox_refusal_damaged, reasonRes(raw))
    }

    @Test
    fun `a bare reason name without detail is still mapped`() {
        assertEquals(R.string.ticket_inbox_refusal_too_big, reasonRes("PacketTooLarge"))
    }

    @Test
    fun `null blank and unknown text fall back to the generic line`() {
        assertEquals(R.string.ticket_inbox_refusal_generic, reasonRes(null))
        assertEquals(R.string.ticket_inbox_refusal_generic, reasonRes(""))
        assertEquals(R.string.ticket_inbox_refusal_generic, reasonRes("   "))
        assertEquals(R.string.ticket_inbox_refusal_generic, reasonRes("SomethingNew: detail"))
        assertEquals(R.string.ticket_inbox_refusal_generic, reasonRes(": no name"))
    }

    @Test
    fun `PacketExpired and direct waiting failures map to dedicated strings`() {
        assertEquals(R.string.ticket_inbox_refusal_expired, reasonRes("PacketExpired: lifetime ended"))
        assertEquals(
            R.string.ticket_inbox_direct_reason_no_receiver,
            directWaitingRes(TicketDirectFailureCodes.NO_RECEIVER),
        )
        assertEquals(
            R.string.ticket_inbox_direct_reason_limit_reached,
            directWaitingRes(TicketDirectFailureCodes.LIMIT_REACHED),
        )
        assertEquals(
            R.string.ticket_inbox_direct_reason_capacity,
            directWaitingRes(TicketDirectFailureCodes.CAPACITY),
        )
        assertEquals(
            R.string.ticket_inbox_direct_reason_not_supported,
            directWaitingRes(TicketDirectFailureCodes.NOT_SUPPORTED),
        )
        assertEquals(
            R.string.ticket_inbox_direct_reason_guest,
            directWaitingRes(TicketDirectFailureCodes.GUEST),
        )
        assertEquals(
            R.string.ticket_inbox_direct_reason_not_accepted,
            directWaitingRes(TicketDirectFailureCodes.NOT_ACCEPTED),
        )
        assertEquals(
            R.string.ticket_inbox_direct_reason_unavailable,
            directWaitingRes(null),
        )
    }

    @Test
    fun `PacketNotFound, DuplicateActiveRecord target, and projectDisplayName map as expected`() {
        assertEquals(R.string.ticket_inbox_refusal_not_found, reasonRes(TicketDirectFailureCodes.PACKET_NOT_FOUND))
        assertTrue(isAlreadyFiled("DuplicateActiveRecord: already exists"))
        assertTrue(isAlreadyFiled("DedupHit: closed"))
        assertFalse(isAlreadyFiled("CaptureFailed: timeout"))

        val detail = "DuplicateActiveRecord: the capture of fms-a was refused: " +
            "Active record with name 'foo' already exists (id S1234)."
        assertEquals("fms-a" to "S1234", parseDuplicateTarget(detail))
        assertNull(parseDuplicateTarget("DuplicateActiveRecord: unformatted detail"))

        val projects = listOf(TicketProject("fms-a", "FMS Android"), TicketProject("canon", "Canon"))
        assertEquals("FMS Android", projectDisplayName("fms-a", projects))
        assertEquals("unknown-key", projectDisplayName("unknown-key", projects))
    }

    @Test
    fun `queued row shows sending when network is present and waiting for network when offline`() {
        assertEquals(R.string.ticket_inbox_state_sending, queuedStateRes(networkAvailable = true))
        assertEquals(R.string.ticket_inbox_state_queued, queuedStateRes(networkAvailable = false))

        val context = mockk<Context> {
            every { getString(R.string.ticket_inbox_state_sending) } returns "Sending.."
            every {
                getString(R.string.ticket_inbox_state_queued)
            } returns "Queued - goes out as soon as the network is back"
        }
        val queuedEntry = TicketOutboxEntry(
            packetId = "pkt-queued",
            createdAtEpochMs = 0L,
            title = "note",
            project = null,
            state = TicketOutboxState.QUEUED,
            destination = TicketDestination.ExchangeDirect,
        )
        val manager = TicketRefusalTextManager(context)

        assertEquals("Sending..", manager.stateLine(queuedEntry, networkAvailable = true))
        assertEquals(
            "Queued - goes out as soon as the network is back",
            manager.stateLine(queuedEntry, networkAvailable = false),
        )
    }

    @Test
    fun `Drive packets of an earlier edition say what happened instead of waiting`() {
        val context = mockk<Context> {
            every { getString(any()) } answers { firstArg<Int>().toString() }
        }
        val waiting = TicketOutboxEntry(
            packetId = "pkt-drive",
            createdAtEpochMs = 0L,
            title = "note",
            project = null,
            state = TicketOutboxState.WAITING,
            failure = TicketOutboxEntry.DRIVE_ROUTE_UNAVAILABLE_FAILURE,
            destination = TicketDestination.Drive,
        )
        val sent = waiting.copy(state = TicketOutboxState.SENT)
        val manager = TicketRefusalTextManager(context)

        assertEquals(R.string.ticket_inbox_state_drive_unavailable.toString(), manager.stateLine(waiting))
        assertEquals(R.string.ticket_inbox_state_drive_no_answer.toString(), manager.stateLine(sent))
        assertEquals(R.string.ticket_inbox_state_sent.toString(), manager.stateLine(sent.copy(failure = null)))
        assertTrue(waiting.isUserBlocked)
        assertFalse(waiting.isFinished)
        assertTrue(sent.isFinished)
    }

    @Test
    fun `every button named in ticket refusal texts exists as a button string of the same screen`() {
        val resRoot = listOf(File("src/main/res"), File("app_v2/src/main/res")).first { it.isDirectory }
        val screenButtonKeys = setOf(
            "ticket_inbox_send",
            "ticket_inbox_refresh",
            "ticket_inbox_grant_drive",
            "ticket_inbox_resend",
            "ticket_inbox_voice_caption",
            "ticket_inbox_attach_caption",
            "ticket_inbox_logs_caption",
            "ticket_inbox_duplicate_send_anyway",
            "ticket_inbox_restore_confirm_action",
        )
        val locales = listOf(
            "values" to Regex("""[Tt]ap\s+"([^"]+)""""),
            "values-ru" to Regex("""[Нн]ажмите\s+«([^»]+)»"""),
            "values-uk" to Regex("""[Нн]атисніть\s+«([^»]+)»"""),
        )
        val stringTag = Regex("""<string\s+name="([^"]+)">(.*?)</string>""")

        locales.forEach { (dir, buttonRefPattern) ->
            val xml = File(resRoot, "$dir/strings_ticket_inbox.xml").readText()
            val strings = stringTag.findAll(xml).associate { match ->
                val raw = match.groupValues[2]
                    .replace("\\\"", "\"")
                    .replace("\\'", "'")
                match.groupValues[1] to raw
            }
            val screenButtons = screenButtonKeys.mapNotNull(strings::get).toSet()
            var checked = 0
            strings.forEach { (key, value) ->
                buttonRefPattern.findAll(value).forEach { ref ->
                    checked++
                    val buttonName = ref.groupValues[1]
                    assertTrue(
                        "$dir/$key names button '$buttonName' which is not in screen buttons $screenButtons",
                        buttonName in screenButtons,
                    )
                }
            }
            assertTrue("$dir must have at least $MIN_BUTTON_REFS button references checked", checked >= MIN_BUTTON_REFS)
        }
    }

    private companion object {
        const val MIN_BUTTON_REFS = 3
    }
}
