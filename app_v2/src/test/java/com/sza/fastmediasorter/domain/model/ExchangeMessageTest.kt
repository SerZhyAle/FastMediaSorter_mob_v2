package com.sza.fastmediasorter.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExchangeMessageTest {

    @Test
    fun `every table row names the step of item CZ`() {
        val expected = mapOf(
            ExchangeMessage.BAD_CREDENTIALS to "credentials",
            ExchangeMessage.BAD_CREDENTIALS_ONE_TIME_CODE to "credentials",
            ExchangeMessage.BAD_CREDENTIALS_ADMIN to null,
            ExchangeMessage.DEVICE_REVOKED to "device-removed",
            ExchangeMessage.SIGNED_OUT to "credentials",
            ExchangeMessage.VERSION_UNSUPPORTED to "operator",
            ExchangeMessage.TLS_REQUIRED to "operator",
            ExchangeMessage.ID_COLLISION to null,
            ExchangeMessage.CAPACITY to "operator",
            ExchangeMessage.PORT_UNAVAILABLE to "operator",
            ExchangeMessage.UNAVAILABLE to "pc-asleep",
            ExchangeMessage.RATE_LIMITED to "sign-in-rate",
            ExchangeMessage.PROTECTION_UNSUPPORTED to null,
            ExchangeMessage.INVITATION_INVALID to "invitation",
            ExchangeMessage.LOGIN_TAKEN to null,
            ExchangeMessage.PASSWORD_POLICY to null,
            ExchangeMessage.LIMIT_REACHED to "operator",
            ExchangeMessage.LIMIT_REACHED_CLIPBOARD to null,
            ExchangeMessage.NOT_PERMITTED to null,
            ExchangeMessage.DECLINED to null,
            ExchangeMessage.TIMEOUT to null,
            ExchangeMessage.UNSUPPORTED to null,
            ExchangeMessage.UNREACHABLE_SERVER to "pc-asleep",
            ExchangeMessage.UNREACHABLE_DEVICE to "pc-asleep",
            ExchangeMessage.UNANSWERED to "operator",
            ExchangeMessage.TLS_FAILED to "device-clock",
            ExchangeMessage.CERTIFICATE_CHANGED to "certificate",
            ExchangeMessage.CERTIFICATE_NOT_NAMED to "invitation",
            ExchangeMessage.EMPTY_CREDENTIAL to null,
            ExchangeMessage.SERVER_OFFLINE to "pc-asleep",
            ExchangeMessage.SESSION_REPLACED to null,
            ExchangeMessage.RESOURCE_LOCKED to null,
            ExchangeMessage.CLIPBOARD_EMPTY to null,
            ExchangeMessage.E2E_MISSING to null,
            ExchangeMessage.KEY_CHANGED to null,
            ExchangeMessage.SERVER_NO_E2E to "operator",
            ExchangeMessage.SEALED_FAILED to null,
            ExchangeMessage.E2E_MISSING_PEER to null,
            ExchangeMessage.FORMAT_UNSUPPORTED to null,
            ExchangeMessage.REFUSED to "operator",
            ExchangeMessage.ADMIN_DISABLED to null,
            ExchangeMessage.ADMIN_SESSION_ENDED to null,
            ExchangeMessage.SETTINGS_NOT_FOUND to null,
            ExchangeMessage.SETTINGS_INVALID_PAYLOAD to null,
            ExchangeMessage.SETTINGS_APP_ID_MISMATCH to "operator",
            ExchangeMessage.SETTINGS_VERSION_INCOMPATIBLE to "operator",
            ExchangeMessage.SETTINGS_NOT_ADDRESSED to null,
            ExchangeMessage.COMMAND_UNAVAILABLE to "pc-asleep",
            ExchangeMessage.COMMAND_UNSUPPORTED to null,
            ExchangeMessage.COMMAND_NOT_PERMITTED to null,
            ExchangeMessage.COMMAND_DECLINED to null,
            ExchangeMessage.COMMAND_EXPIRED to null,
            ExchangeMessage.COMMAND_TIMEOUT to null,
            ExchangeMessage.SCHEDULE_UNAVAILABLE to "pc-asleep",
            ExchangeMessage.SCHEDULE_NOT_PERMITTED to null,
            ExchangeMessage.SCHEDULE_UNSUPPORTED to null,
            ExchangeMessage.SCHEDULE_DECLINED to null,
            ExchangeMessage.SCHEDULE_INVALID_PAYLOAD to null,
            ExchangeMessage.SCHEDULE_NOT_FOUND to null,
            ExchangeMessage.SCHEDULE_PIN_REQUIRED to null,
            ExchangeMessage.SCHEDULE_TIMEOUT to null,
            ExchangeMessage.NO_RECEIVER_FILE to null,
            ExchangeMessage.LIMIT_REACHED_FILE to null,
            ExchangeMessage.CAPACITY_FILE to null,
            ExchangeMessage.NO_OTHER_DEVICE to null,
            ExchangeMessage.TOKEN_NOT_STORED to null,
        )
        assertEquals(ExchangeMessage.entries.toSet(), expected.keys)
        expected.forEach { (message, stepId) -> assertEquals(message.name, stepId, message.step?.id) }
    }

    @Test
    fun `a wire reason maps to its own row`() {
        assertEquals(ExchangeMessage.BAD_CREDENTIALS, ExchangeMessage.ofWire("bad-credentials"))
        assertEquals(ExchangeMessage.DEVICE_REVOKED, ExchangeMessage.ofWire("device-revoked"))
        assertEquals(ExchangeMessage.SIGNED_OUT, ExchangeMessage.ofWire("signed-out"))
        assertEquals(ExchangeMessage.VERSION_UNSUPPORTED, ExchangeMessage.ofWire("version-unsupported"))
        assertEquals(ExchangeMessage.TLS_REQUIRED, ExchangeMessage.ofWire("tls-required"))
        assertEquals(ExchangeMessage.ID_COLLISION, ExchangeMessage.ofWire("id-collision"))
        assertEquals(ExchangeMessage.CAPACITY, ExchangeMessage.ofWire("capacity"))
        assertEquals(ExchangeMessage.PORT_UNAVAILABLE, ExchangeMessage.ofWire("port-unavailable"))
        assertEquals(ExchangeMessage.UNAVAILABLE, ExchangeMessage.ofWire("unavailable"))
        assertEquals(ExchangeMessage.RATE_LIMITED, ExchangeMessage.ofWire("rate-limited"))
        assertEquals(ExchangeMessage.PROTECTION_UNSUPPORTED, ExchangeMessage.ofWire("protection-unsupported"))
        assertEquals(ExchangeMessage.INVITATION_INVALID, ExchangeMessage.ofWire("invitation-invalid"))
        assertEquals(ExchangeMessage.LOGIN_TAKEN, ExchangeMessage.ofWire("login-taken"))
        assertEquals(ExchangeMessage.PASSWORD_POLICY, ExchangeMessage.ofWire("password-policy"))
        assertEquals(ExchangeMessage.LIMIT_REACHED, ExchangeMessage.ofWire("limit-reached"))
        assertEquals(ExchangeMessage.NOT_PERMITTED, ExchangeMessage.ofWire("not-permitted"))
    }

    @Test
    fun `the two flags pick the variant text`() {
        assertEquals(
            ExchangeMessage.BAD_CREDENTIALS_ONE_TIME_CODE,
            ExchangeMessage.ofWire("bad-credentials", oneTimeCode = true),
        )
        assertEquals(
            ExchangeMessage.LIMIT_REACHED_CLIPBOARD,
            ExchangeMessage.ofWire("limit-reached", clipboardSend = true),
        )
        assertEquals(ExchangeMessage.BAD_CREDENTIALS, ExchangeMessage.ofWire("bad-credentials", clipboardSend = true))
    }

    @Test
    fun `an entry without a token reads as a removed device and the secret store keeps its own row`() {
        assertEquals(ExchangeMessage.DEVICE_REVOKED, ExchangeMessage.ofWire("not-enrolled"))
        assertEquals(ExchangeMessage.TOKEN_NOT_STORED, ExchangeMessage.ofWire("token-not-stored"))
    }

    @Test
    fun `the settings-not-addressed row is local and never read off the wire`() {
        assertEquals(ExchangeMessage.Kind.LOCAL, ExchangeMessage.SETTINGS_NOT_ADDRESSED.kind)
        assertEquals("settings-not-addressed", ExchangeMessage.SETTINGS_NOT_ADDRESSED.code)
        assertEquals(ExchangeMessage.REFUSED, ExchangeMessage.ofWire("settings-not-addressed"))
        assertEquals(ExchangeMessage.REFUSED, ExchangeMessage.ofSettings("settings-not-addressed"))
        assertFalse(ExchangeMessage.SETTINGS_NOT_ADDRESSED.walked)
    }

    @Test
    fun `an unknown or empty reason is the generic refusal`() {
        assertEquals(ExchangeMessage.REFUSED, ExchangeMessage.ofWire("something-new"))
        assertEquals(ExchangeMessage.REFUSED, ExchangeMessage.ofWire(""))
        assertEquals(ExchangeMessage.REFUSED, ExchangeMessage.ofWire("declined"))
    }

    @Test
    fun `a cast reason maps to its row and anything else is the generic refusal`() {
        assertEquals(ExchangeMessage.UNAVAILABLE, ExchangeMessage.ofCast("unavailable"))
        assertEquals(ExchangeMessage.DECLINED, ExchangeMessage.ofCast("declined"))
        assertEquals(ExchangeMessage.TIMEOUT, ExchangeMessage.ofCast("timeout"))
        assertEquals(ExchangeMessage.UNSUPPORTED, ExchangeMessage.ofCast("unsupported"))
        assertEquals(ExchangeMessage.REFUSED, ExchangeMessage.ofCast("something-new"))
        assertEquals(ExchangeMessage.REFUSED, ExchangeMessage.ofCast(null))
    }

    @Test
    fun `a command reason maps to its own row and an unknown one is the generic refusal`() {
        assertEquals(ExchangeMessage.COMMAND_UNAVAILABLE, ExchangeMessage.ofCommand("unavailable"))
        assertEquals(ExchangeMessage.COMMAND_EXPIRED, ExchangeMessage.ofCommand("expired"))
        assertEquals(ExchangeMessage.REFUSED, ExchangeMessage.ofCommand("unknown-verb"))
        assertEquals(ExchangeMessage.REFUSED, ExchangeMessage.ofCommand(null))
        assertEquals(ExchangeMessage.UNAVAILABLE, ExchangeMessage.ofWire("unavailable"))
    }

    @Test
    fun `a schedule reason separates clear guest not-permitted from sealed device refusals`() {
        assertEquals(
            ExchangeMessage.NOT_PERMITTED,
            ExchangeMessage.ofSchedule("not-permitted", clearServerRefusal = true),
        )
        assertEquals(
            ExchangeMessage.SCHEDULE_NOT_PERMITTED,
            ExchangeMessage.ofSchedule("not-permitted", clearServerRefusal = false),
        )
        assertEquals(
            ExchangeMessage.SCHEDULE_UNAVAILABLE,
            ExchangeMessage.ofSchedule("unavailable", clearServerRefusal = true),
        )
        assertEquals(ExchangeMessage.SCHEDULE_UNSUPPORTED, ExchangeMessage.ofSchedule("unsupported"))
        assertEquals(ExchangeMessage.SCHEDULE_DECLINED, ExchangeMessage.ofSchedule("declined"))
        assertEquals(ExchangeMessage.SCHEDULE_INVALID_PAYLOAD, ExchangeMessage.ofSchedule("invalid-payload"))
        assertEquals(ExchangeMessage.SCHEDULE_NOT_FOUND, ExchangeMessage.ofSchedule("not-found"))
        assertEquals(ExchangeMessage.SCHEDULE_PIN_REQUIRED, ExchangeMessage.ofSchedule("pin-required"))
        assertEquals(ExchangeMessage.SCHEDULE_TIMEOUT, ExchangeMessage.ofSchedule("timeout"))
        assertEquals(ExchangeMessage.REFUSED, ExchangeMessage.ofSchedule("something-new"))
        assertEquals(ExchangeMessage.REFUSED, ExchangeMessage.ofSchedule(null))
    }

    @Test
    fun `a file reason maps to its own row and an unknown one falls back to wire`() {
        assertEquals(ExchangeMessage.NO_RECEIVER_FILE, ExchangeMessage.ofFile("no-receiver"))
        assertEquals(ExchangeMessage.LIMIT_REACHED_FILE, ExchangeMessage.ofFile("limit-reached"))
        assertEquals(ExchangeMessage.CAPACITY_FILE, ExchangeMessage.ofFile("capacity"))
        assertEquals(ExchangeMessage.NOT_PERMITTED, ExchangeMessage.ofFile("not-permitted"))
        assertEquals(ExchangeMessage.REFUSED, ExchangeMessage.ofFile("something-new"))
    }

    @Test
    fun `only the three failures with no reason of their own on the wire are walked`() {
        val walked = ExchangeMessage.entries.filter { it.walked }
        assertEquals(
            setOf(
                ExchangeMessage.UNREACHABLE_SERVER,
                ExchangeMessage.UNREACHABLE_DEVICE,
                ExchangeMessage.UNANSWERED,
                ExchangeMessage.TLS_FAILED,
            ),
            walked.toSet(),
        )
        assertEquals(ExchangeMessage.Kind.LOCAL, ExchangeMessage.CERTIFICATE_NOT_NAMED.kind)
        assertEquals(ExchangeMessage.Kind.STATE, ExchangeMessage.NO_OTHER_DEVICE.kind)
        assertTrue(ExchangeMessage.TLS_FAILED.walked)
        assertFalse(ExchangeMessage.SERVER_OFFLINE.walked)
    }
}
