package com.sza.fastmediasorter.wear.domain.model

import com.sza.fastmediasorter.wear.R
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeCertificateChangedException
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeCertificateUntrustedException
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeFailureClassifier
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeNotEnrolledException
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeRefusedException
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeWireException
import com.sza.fastmediasorter.wear.ui.common.messageRes
import com.sza.fastmediasorter.wear.ui.exchange.WearAccountBroadcastsUiState
import com.sza.fastmediasorter.wear.ui.exchange.sectionBroadcastStatusRes
import com.sza.fastmediasorter.wear.ui.exchange.topLevelBroadcastStatusRes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException

class WearExchangeMessageTest {

    @Test
    fun `every wire reason the watch can meet maps to its own row`() {
        val expected = mapOf(
            "bad-credentials" to WearExchangeMessage.BAD_CREDENTIALS,
            "device-revoked" to WearExchangeMessage.DEVICE_REVOKED,
            "signed-out" to WearExchangeMessage.SIGNED_OUT,
            "version-unsupported" to WearExchangeMessage.VERSION_UNSUPPORTED,
            "tls-required" to WearExchangeMessage.TLS_REQUIRED,
            "id-collision" to WearExchangeMessage.ID_COLLISION,
            "capacity" to WearExchangeMessage.CAPACITY,
            "port-unavailable" to WearExchangeMessage.PORT_UNAVAILABLE,
            "unavailable" to WearExchangeMessage.UNAVAILABLE,
            "rate-limited" to WearExchangeMessage.RATE_LIMITED,
            "protection-unsupported" to WearExchangeMessage.PROTECTION_UNSUPPORTED,
            "limit-reached" to WearExchangeMessage.LIMIT_REACHED,
            "not-permitted" to WearExchangeMessage.NOT_PERMITTED,
        )
        expected.forEach { (reason, message) -> assertEquals(reason, message, WearExchangeMessage.fromWire(reason)) }
    }

    @Test
    fun `the clipboard flag and the unknown cases`() {
        assertEquals(
            WearExchangeMessage.LIMIT_REACHED_CLIPBOARD,
            WearExchangeMessage.fromWire("limit-reached", clipboardSend = true),
        )
        assertEquals(WearExchangeMessage.DEVICE_REVOKED, WearExchangeMessage.fromWire("not-enrolled"))
        assertEquals(WearExchangeMessage.REFUSED, WearExchangeMessage.fromWire("something-new"))
        assertEquals(WearExchangeMessage.REFUSED, WearExchangeMessage.fromWire(null))
        assertEquals(WearExchangeMessage.REFUSED, WearExchangeMessage.fromWire(""))
    }

    @Test
    fun `every row has words and no two rows share them`() {
        val resources = WearExchangeMessage.entries.map { it.messageRes() }
        assertEquals(WearExchangeMessage.entries.size, resources.toSet().size)
        resources.forEach { assertNotEquals(0, it) }
    }

    @Test
    fun `format unsupported code and message resource`() {
        assertEquals("format-unsupported", WearExchangeMessage.FORMAT_UNSUPPORTED.code)
        assertEquals(
            R.string.wear_exchange_reason_format_unsupported,
            WearExchangeMessage.FORMAT_UNSUPPORTED.messageRes(),
        )
    }

    @Test
    fun `a failure reads as the row of item CZ`() {
        assertEquals(
            WearExchangeMessage.RATE_LIMITED,
            WearExchangeFailureClassifier.of(WearExchangeRefusedException("rate-limited")),
        )
        assertEquals(
            WearExchangeMessage.DEVICE_REVOKED,
            WearExchangeFailureClassifier.of(WearExchangeNotEnrolledException()),
        )
        assertEquals(
            WearExchangeMessage.CERTIFICATE_CHANGED,
            WearExchangeFailureClassifier.of(WearExchangeCertificateChangedException()),
        )
        assertEquals(
            WearExchangeMessage.CERTIFICATE_CHANGED,
            WearExchangeFailureClassifier.of(WearExchangeCertificateUntrustedException()),
        )
        assertEquals(
            WearExchangeMessage.UNANSWERED,
            WearExchangeFailureClassifier.of(WearExchangeWireException("enroll was not answered")),
        )
        assertEquals(
            WearExchangeMessage.TLS_FAILED,
            WearExchangeFailureClassifier.of(SSLHandshakeException("handshake")),
        )
        assertEquals(
            WearExchangeMessage.UNREACHABLE_SERVER,
            WearExchangeFailureClassifier.of(ConnectException("refused")),
        )
        assertEquals(WearExchangeMessage.UNREACHABLE_SERVER, WearExchangeFailureClassifier.of(IOException("x")))
        assertEquals(WearExchangeMessage.UNREACHABLE_SERVER, WearExchangeFailureClassifier.of(null))
    }

    @Test
    fun `a dropped or reset tls handshake without alert is unanswered`() {
        val peerClosed = SSLHandshakeException("Connection closed by peer")
        val eofCause = SSLHandshakeException("Remote host terminated the handshake").apply {
            initCause(EOFException("SSL peer shut down incorrectly"))
        }
        val resetCause = SSLException("Read error: Connection reset by peer", SocketException("Connection reset"))
        listOf(peerClosed, eofCause, resetCause).forEach { failure ->
            assertEquals(failure.message, WearExchangeMessage.UNANSWERED, WearExchangeFailureClassifier.of(failure))
        }
        assertEquals(
            WearExchangeMessage.TLS_FAILED,
            WearExchangeFailureClassifier.of(SSLHandshakeException("Received fatal alert: handshake_failure")),
        )
    }

    @Test
    fun `hq messages map to their own string resources`() {
        assertEquals("certificate-not-named", WearExchangeMessage.CERTIFICATE_NOT_NAMED.code)
        assertEquals("no-other-device", WearExchangeMessage.NO_OTHER_DEVICE.code)
        assertEquals(
            R.string.wear_exchange_reason_certificate_not_named,
            WearExchangeMessage.CERTIFICATE_NOT_NAMED.messageRes(),
        )
        assertEquals(
            R.string.wear_exchange_reason_no_other_device,
            WearExchangeMessage.NO_OTHER_DEVICE.messageRes(),
        )
    }

    @Test
    fun `a wrapped refusal is still found in the cause chain`() {
        val wrapped = IOException("outer", WearExchangeRefusedException("signed-out"))
        assertEquals(WearExchangeMessage.SIGNED_OUT, WearExchangeFailureClassifier.of(wrapped))
    }

    @Test
    fun `topLevelBroadcastStatusRes maps unanswered and empty states to loading, failed, and empty`() {
        assertEquals(
            R.string.wear_exchange_broadcasts_loading,
            topLevelBroadcastStatusRes(
                WearAccountBroadcastsUiState(sections = emptyList(), hasAnswered = false, isGraceOver = false),
            ),
        )
        assertEquals(
            R.string.wear_exchange_broadcasts_failed,
            topLevelBroadcastStatusRes(
                WearAccountBroadcastsUiState(sections = emptyList(), hasAnswered = false, isGraceOver = true),
            ),
        )
        assertEquals(
            R.string.wear_exchange_broadcasts_empty,
            topLevelBroadcastStatusRes(
                WearAccountBroadcastsUiState(sections = emptyList(), hasAnswered = true, isGraceOver = false),
            ),
        )
        assertEquals(
            R.string.wear_exchange_broadcasts_empty,
            topLevelBroadcastStatusRes(
                WearAccountBroadcastsUiState(sections = emptyList(), hasAnswered = true, isGraceOver = true),
            ),
        )
    }

    @Test
    fun `sectionBroadcastStatusRes maps pending, failed, and loaded section states`() {
        val pending = WearAccountBroadcastSection(
            entryIdentity = "e1",
            entryLabel = "ex.example:7443",
            groups = emptyList(),
            isReachable = false,
            isLoaded = false,
        )
        assertNull(
            topLevelBroadcastStatusRes(
                WearAccountBroadcastsUiState(sections = listOf(pending), hasAnswered = true, isGraceOver = false),
            ),
        )
        assertEquals(R.string.wear_exchange_broadcasts_loading, sectionBroadcastStatusRes(pending, isGraceOver = false))
        assertEquals(R.string.wear_exchange_broadcasts_failed, sectionBroadcastStatusRes(pending, isGraceOver = true))
        val unreachablePending = pending.copy(failure = WearExchangeMessage.UNREACHABLE_SERVER)
        assertNull(sectionBroadcastStatusRes(unreachablePending, isGraceOver = false))

        val emptyLoaded = pending.copy(isReachable = true, isLoaded = true)
        assertEquals(
            R.string.wear_exchange_broadcasts_empty,
            sectionBroadcastStatusRes(emptyLoaded, isGraceOver = false),
        )

        val populatedGroup = WearBroadcasterGroup(
            deviceName = "Phone",
            isOnline = true,
            broadcasts = listOf(
                WearAccountBroadcast("e1", "b1", "Desk", "AUDIO_ONLY", isProtected = false, isPlayable = true),
            ),
        )
        assertNull(sectionBroadcastStatusRes(emptyLoaded.copy(groups = listOf(populatedGroup)), isGraceOver = true))
    }
}
