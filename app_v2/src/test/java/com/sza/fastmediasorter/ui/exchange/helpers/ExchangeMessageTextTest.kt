package com.sza.fastmediasorter.ui.exchange.helpers

import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.ExchangeAdminReplyCode
import com.sza.fastmediasorter.domain.model.ExchangeCheckStep
import com.sza.fastmediasorter.domain.model.ExchangeConnectionString
import com.sza.fastmediasorter.domain.model.ExchangeConnectionStringCodec
import com.sza.fastmediasorter.domain.model.ExchangeConnectionStringResult
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExchangeMessageTextTest {

    @Test
    fun `every row and every step has words`() {
        ExchangeMessage.entries.forEach { assertNotEquals(it.name, 0, ExchangeMessageText.what(it)) }
        ExchangeCheckStep.entries.forEach { assertNotEquals(it.name, 0, ExchangeMessageText.advice(it)) }
    }

    @Test
    fun `no two rows and no two steps share a string`() {
        val rows = ExchangeMessage.entries.map { ExchangeMessageText.what(it) }
        val steps = ExchangeCheckStep.entries.map { ExchangeMessageText.advice(it) }
        assertEquals(rows.size, rows.toSet().size)
        assertEquals(steps.size, steps.toSet().size)
    }

    @Test
    fun `every administration reply code has its own words`() {
        val words = ExchangeAdminReplyCode.entries.map { ExchangeMessageText.adminReply(it) }
        words.forEach { assertNotEquals(0, it) }
        assertEquals(words.size, words.toSet().size)
    }

    @Test
    fun `admin-disabled carries its own advice and no step`() {
        assertNotEquals(0, ExchangeMessageText.what(ExchangeMessage.ADMIN_DISABLED))
        assertNull(ExchangeMessage.ADMIN_DISABLED.step)
        assertEquals(ExchangeMessage.ADMIN_DISABLED, ExchangeMessage.ofWire("admin-disabled"))
    }

    @Test
    fun `a watch answer maps to the row of its own failure`() {
        assertEquals(ExchangeMessage.UNREACHABLE_SERVER, ExchangeMessageText.ofHandoverReason("unreachable"))
        assertEquals(ExchangeMessage.UNANSWERED, ExchangeMessageText.ofHandoverReason("unanswered"))
        assertEquals(ExchangeMessage.TLS_FAILED, ExchangeMessageText.ofHandoverReason("tls-failed"))
        assertEquals(ExchangeMessage.CERTIFICATE_CHANGED, ExchangeMessageText.ofHandoverReason("certificate_changed"))
        assertEquals(
            ExchangeMessage.CERTIFICATE_CHANGED,
            ExchangeMessageText.ofHandoverReason("certificate_untrusted"),
        )
    }

    @Test
    fun `a server refusal passes through and an unknown answer is the generic refusal`() {
        assertEquals(ExchangeMessage.BAD_CREDENTIALS, ExchangeMessageText.ofHandoverReason("bad-credentials"))
        assertEquals(ExchangeMessage.TOKEN_NOT_STORED, ExchangeMessageText.ofHandoverReason("token-not-stored"))
        assertEquals(ExchangeMessage.REFUSED, ExchangeMessageText.ofHandoverReason("malformed"))
    }

    @Test
    fun `connection failures carry the connection title`() {
        val connectionFailures = listOf(
            ExchangeMessage.UNREACHABLE_SERVER,
            ExchangeMessage.UNREACHABLE_DEVICE,
            ExchangeMessage.UNANSWERED,
            ExchangeMessage.TLS_FAILED,
            ExchangeMessage.CERTIFICATE_CHANGED,
            ExchangeMessage.CERTIFICATE_NOT_NAMED,
            ExchangeMessage.SERVER_OFFLINE,
            ExchangeMessage.TLS_REQUIRED,
            ExchangeMessage.UNAVAILABLE,
            ExchangeMessage.PORT_UNAVAILABLE,
            ExchangeMessage.TIMEOUT,
            ExchangeMessage.COMMAND_UNAVAILABLE,
            ExchangeMessage.COMMAND_TIMEOUT,
            ExchangeMessage.SCHEDULE_UNAVAILABLE,
            ExchangeMessage.SCHEDULE_TIMEOUT,
            ExchangeMessage.VERSION_UNSUPPORTED,
        )
        connectionFailures.forEach { message ->
            assertEquals(message.name, R.string.exchange_failure_dialog_title, ExchangeMessageText.title(message))
        }
    }

    @Test
    fun `password login and invitation refusals carry the input title and never the connection title`() {
        val inputRefusals = listOf(
            ExchangeMessage.BAD_CREDENTIALS,
            ExchangeMessage.BAD_CREDENTIALS_ONE_TIME_CODE,
            ExchangeMessage.BAD_CREDENTIALS_ADMIN,
            ExchangeMessage.EMPTY_CREDENTIAL,
            ExchangeMessage.PASSWORD_POLICY,
            ExchangeMessage.LOGIN_TAKEN,
            ExchangeMessage.INVITATION_INVALID,
        )
        inputRefusals.forEach { message ->
            assertEquals(message.name, R.string.exchange_failure_input_title, ExchangeMessageText.title(message))
        }
    }

    @Test
    fun `format unsupported and non-connection state refusals carry no header`() {
        val noHeaderRows = listOf(
            ExchangeMessage.FORMAT_UNSUPPORTED,
            ExchangeMessage.RATE_LIMITED,
            ExchangeMessage.DEVICE_REVOKED,
            ExchangeMessage.SIGNED_OUT,
            ExchangeMessage.ADMIN_DISABLED,
            ExchangeMessage.ADMIN_SESSION_ENDED,
            ExchangeMessage.NO_OTHER_DEVICE,
            ExchangeMessage.REFUSED,
        )
        noHeaderRows.forEach { message ->
            assertNull(message.name, ExchangeMessageText.title(message))
        }
    }

    @Test
    fun `intake refusal title uses input title for invalid string and none for unsupported format`() {
        assertEquals(
            R.string.exchange_failure_input_title,
            ExchangeSignInIntakeManager.refuseTitle(R.string.exchange_signin_refused),
        )
        assertNull(ExchangeSignInIntakeManager.refuseTitle(R.string.exchange_format_unsupported))
    }

    @Test
    fun `intake typed one character at a time never fills a cut port, the same string pasted whole fills`() {
        val text = LAB_STRING
        val prefixes = text.indices.map { text.take(it + 1) }
        val firstValidPrefix = prefixes.firstNotNullOf(::decoded)
        assertEquals(2, firstValidPrefix.endpoint.port)

        assertEquals(emptyList<ExchangeConnectionString>(), prefixes.mapNotNull { intakeFill(it, 0, 1) })
        assertEquals(
            emptyList<ExchangeConnectionString>(),
            prefixes.mapNotNull { intakeFill(it, before = it.length - 1, count = it.length) },
        )

        val pasted = intakeFill(text, before = 0, count = text.length)
        assertEquals(24_443, pasted?.endpoint?.port)
        assertEquals("SHA256:++++////NA+xR01JbXXB5CJm2pgMG7SRVTB8msjcGFw", pasted?.fingerprint)
        assertEquals(pasted, intakeFill(text, before = 5, count = text.length))
    }

    @Test
    fun `intake deletions and clearing the field are not insertions`() {
        assertFalse(ExchangeSignInIntakeManager.isBulkInsertion(before = 1, count = 0))
        assertFalse(ExchangeSignInIntakeManager.isBulkInsertion(before = LAB_STRING.length, count = 0))
        assertFalse(ExchangeSignInIntakeManager.isBulkInsertion(before = 7, count = 6))
    }

    @Test
    fun `outside touch guard detects any non-empty form field`() {
        assertFalse(MyDevicesDialogManager.hasTypedText(listOf(null, "", "")))
        assertTrue(MyDevicesDialogManager.hasTypedText(listOf("", "secret", null)))
        assertTrue(MyDevicesDialogManager.hasTypedText(listOf(" ")))
    }

    @Test
    fun `failure panel formatDetails shows both fingerprints, presented only, or code only`() {
        assertEquals(
            "Code: certificate-changed\nAccepted: SHA256:old\nNow: SHA256:new",
            ExchangeFailurePanel.formatDetails(
                codeLine = "Code: certificate-changed",
                fingerprintsLine = "Accepted: SHA256:old\nNow: SHA256:new",
                presentedOnly = null,
            ),
        )
        assertEquals(
            "Code: certificate-changed\nSHA256:new",
            ExchangeFailurePanel.formatDetails(
                codeLine = "Code: certificate-changed",
                fingerprintsLine = null,
                presentedOnly = "SHA256:new",
            ),
        )
        assertEquals(
            "Code: unreachable-server",
            ExchangeFailurePanel.formatDetails(
                codeLine = "Code: unreachable-server",
                fingerprintsLine = null,
                presentedOnly = null,
            ),
        )
    }

    @Test
    fun `devicesSignInActionLabel picks reverify for CERTIFICATE_CHANGED and sign-in-again for auth refusals`() {
        assertEquals(
            R.string.exchange_failure_reverify_sign_in,
            MyDevicesDialogManager.devicesSignInActionLabel(ExchangeMessage.CERTIFICATE_CHANGED),
        )
        assertEquals(
            R.string.exchange_devices_menu_sign_in_again,
            MyDevicesDialogManager.devicesSignInActionLabel(ExchangeMessage.SIGNED_OUT),
        )
        assertEquals(
            R.string.exchange_devices_menu_sign_in_again,
            MyDevicesDialogManager.devicesSignInActionLabel(ExchangeMessage.DEVICE_REVOKED),
        )
        assertEquals(
            R.string.exchange_devices_menu_sign_in_again,
            MyDevicesDialogManager.devicesSignInActionLabel(ExchangeMessage.BAD_CREDENTIALS),
        )
        assertNull(MyDevicesDialogManager.devicesSignInActionLabel(ExchangeMessage.UNAVAILABLE))
        assertNull(MyDevicesDialogManager.devicesSignInActionLabel(ExchangeMessage.UNREACHABLE_SERVER))
    }

    private fun decoded(text: String): ExchangeConnectionString? =
        (ExchangeConnectionStringCodec.decode(text) as? ExchangeConnectionStringResult.Read)?.value

    // What the intake watcher fills after an edit that replaced `before` characters with `count` new ones.
    private fun intakeFill(text: String, before: Int, count: Int): ExchangeConnectionString? =
        if (ExchangeSignInIntakeManager.isBulkInsertion(before, count)) decoded(text) else null

    private companion object {
        const val LAB_STRING = "FMSEXCH1:x=lab-spare.localtest.me%3A24443" +
            "&fp=SHA256%3A%2B%2B%2B%2B%2F%2F%2F%2FNA%2BxR01JbXXB5CJm2pgMG7SRVTB8msjcGFw"
    }
}
