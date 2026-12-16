package com.sza.fastmediasorter.ui.exchange.helpers

import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class ExchangeTimeFormatterTest {

    @Test
    fun `parseIsoInstantMs accepts UTC Z, fractional seconds, and explicit offsets`() {
        assertEquals(
            Instant.parse("2026-12-12T00:03:00Z").toEpochMilli(),
            ExchangeTimeFormatter.parseIsoInstantMs("2026-12-12T00:03:00Z"),
        )
        assertEquals(
            Instant.parse("2026-12-12T00:03:00.500Z").toEpochMilli(),
            ExchangeTimeFormatter.parseIsoInstantMs("2026-12-12T00:03:00.500Z"),
        )
        assertEquals(
            Instant.parse("2026-12-12T00:03:00Z").toEpochMilli(),
            ExchangeTimeFormatter.parseIsoInstantMs("2026-12-12T02:03:00+02:00"),
        )
        assertNull(ExchangeTimeFormatter.parseIsoInstantMs(null))
        assertNull(ExchangeTimeFormatter.parseIsoInstantMs("   "))
        assertNull(ExchangeTimeFormatter.parseIsoInstantMs("not-a-date"))
    }

    @Test
    fun `classifyPairingExpiry distinguishes minutes left, under minute, and expired`() {
        val expiresAt = Instant.parse("2026-12-12T00:03:00Z").toEpochMilli()

        assertEquals(
            PairingCodeExpiry.ActiveMinutes(NINE_MINUTES, expiresAt),
            ExchangeTimeFormatter.classifyPairingExpiry(expiresAt, expiresAt - NINE_MIN_HALF_MS),
        )
        assertEquals(
            PairingCodeExpiry.ActiveMinutes(ONE_MINUTE, expiresAt),
            ExchangeTimeFormatter.classifyPairingExpiry(expiresAt, expiresAt - ONE_MINUTE_MS),
        )
        assertEquals(
            PairingCodeExpiry.UnderMinute(expiresAt),
            ExchangeTimeFormatter.classifyPairingExpiry(expiresAt, expiresAt - THIRTY_SECONDS_MS),
        )
        assertEquals(
            PairingCodeExpiry.Expired(expiresAt),
            ExchangeTimeFormatter.classifyPairingExpiry(expiresAt, expiresAt),
        )
        assertEquals(
            PairingCodeExpiry.Expired(expiresAt),
            ExchangeTimeFormatter.classifyPairingExpiry(expiresAt, expiresAt + ONE_MINUTE_MS),
        )
    }

    @Test
    fun `nextPairingTickDelayMs lands just past the next minute drop or expiry`() {
        val expiresAt = Instant.parse("2026-12-12T00:03:00Z").toEpochMilli()

        assertEquals(
            TWENTY_SECONDS_MS + CUSHION_MS,
            ExchangeTimeFormatter.nextPairingTickDelayMs(expiresAt, expiresAt - NINE_MIN_TWENTY_MS),
        )
        assertEquals(
            THIRTY_SECONDS_MS + CUSHION_MS,
            ExchangeTimeFormatter.nextPairingTickDelayMs(expiresAt, expiresAt - THIRTY_SECONDS_MS),
        )
        assertNull(ExchangeTimeFormatter.nextPairingTickDelayMs(expiresAt, expiresAt))
    }

    @Test
    fun `classifyLastSeen respects the phone local time zone across midnight`() {
        val zone = ZoneId.of("Europe/Kyiv")
        val now = Instant.parse("2026-12-12T00:10:00Z").toEpochMilli()
        val sameLocalDay = Instant.parse("2026-12-11T22:30:00Z").toEpochMilli()
        val previousLocalDay = Instant.parse("2026-12-11T21:40:00Z").toEpochMilli()
        val earlierDate = Instant.parse("2026-12-09T12:00:00Z").toEpochMilli()

        assertEquals(LastSeenBucket.TODAY, ExchangeTimeFormatter.classifyLastSeen(sameLocalDay, now, zone))
        assertEquals(LastSeenBucket.YESTERDAY, ExchangeTimeFormatter.classifyLastSeen(previousLocalDay, now, zone))
        assertEquals(LastSeenBucket.OTHER_DATE, ExchangeTimeFormatter.classifyLastSeen(earlierDate, now, zone))
    }

    @Test
    fun `disambiguateDevices shows lastSeen for duplicate offline devices without redundant id tag`() {
        val firstSeen = Instant.parse("2026-12-11T21:40:00Z").toEpochMilli()
        val secondSeen = Instant.parse("2026-12-10T10:15:00Z").toEpochMilli()
        val first = device(id = "pc-alpha-1", name = "lab sister pc", online = false, lastSeenMs = firstSeen)
        val second = device(id = "pc-beta-2", name = "lab sister pc", online = false, lastSeenMs = secondSeen)
        val own = device(id = "self-phone", name = "Pixel", online = true, lastSeenMs = firstSeen)

        val result = ExchangeTimeFormatter.disambiguateDevices(listOf(own, first, second), own.deviceId) { ms ->
            if (ms == firstSeen) "last seen yesterday 23:40" else "last seen Dec 10 12:15"
        }

        val firstCue = result.getValue(first.deviceId)
        val secondCue = result.getValue(second.deviceId)
        assertTrue(firstCue.isDuplicateName)
        assertTrue(secondCue.isDuplicateName)
        assertEquals("last seen yesterday 23:40", firstCue.lastSeenLabel)
        assertEquals("last seen Dec 10 12:15", secondCue.lastSeenLabel)
        assertNull(firstCue.shortIdTag)
        assertNull(secondCue.shortIdTag)
        assertNotEquals(firstCue.detailSuffix, secondCue.detailSuffix)
        assertFalse(result.getValue(own.deviceId).isDuplicateName)
        assertNull(result.getValue(own.deviceId).lastSeenLabel)
    }

    @Test
    fun `disambiguateDevices adds unique short id tags when duplicate names share identical lastSeen`() {
        val sameSeen = Instant.parse("2026-12-11T21:40:00Z").toEpochMilli()
        val first = device(id = "sharedPrefixA", name = "lab sister pc", online = false, lastSeenMs = sameSeen)
        val second = device(id = "sharedPrefixB", name = "lab sister pc", online = false, lastSeenMs = sameSeen)

        val result = ExchangeTimeFormatter.disambiguateDevices(listOf(first, second), "own") {
            "last seen yesterday 23:40"
        }

        val firstCue = result.getValue(first.deviceId)
        val secondCue = result.getValue(second.deviceId)
        assertEquals("#sharedPrefixA", firstCue.shortIdTag)
        assertEquals("#sharedPrefixB", secondCue.shortIdTag)
        assertNotEquals(firstCue.detailSuffix, secondCue.detailSuffix)
    }

    @Test
    fun `disambiguateDevices ignores updatedAtMs when offline device has null lastSeenMs`() {
        val offlineWithUpdatedAtOnly = device(
            id = "offline-1",
            name = "lab sister pc",
            online = false,
            lastSeenMs = null,
            updatedAtMs = NON_ZERO_UPDATED_AT_MS,
        )
        val duplicate = device(
            id = "offline-2",
            name = "lab sister pc",
            online = false,
            lastSeenMs = null,
            updatedAtMs = NON_ZERO_UPDATED_AT_MS,
        )

        val formatted = mutableListOf<Long>()
        val result = ExchangeTimeFormatter.disambiguateDevices(
            listOf(offlineWithUpdatedAtOnly, duplicate),
            "own",
        ) { ms ->
            formatted.add(ms)
            "seen $ms"
        }

        assertTrue(formatted.isEmpty())
        assertNull(result.getValue(offlineWithUpdatedAtOnly.deviceId).lastSeenLabel)
        assertNull(result.getValue(duplicate.deviceId).lastSeenLabel)
    }

    @Test
    fun `shortHashMark formats eight-character prefix with leading hash and skips blank values`() {
        assertEquals(
            "#a95241fb",
            ExchangeTimeFormatter.shortHashMark("a95241fb1e098c0de4d0fb7979efeff43c355fe67e329d574333bd6b96182588"),
        )
        assertEquals("#ab12", ExchangeTimeFormatter.shortHashMark("  ab12  "))
        assertNull(ExchangeTimeFormatter.shortHashMark(null))
        assertNull(ExchangeTimeFormatter.shortHashMark("   "))
    }

    private fun device(
        id: String,
        name: String,
        online: Boolean,
        lastSeenMs: Long?,
        updatedAtMs: Long = 0L,
    ) = SftpRendezvousDevice(
        deviceId = id,
        deviceName = name,
        product = "fms-windows",
        productVersion = "1.0.0",
        platform = "windows",
        roles = emptyList(),
        presence = if (online) SftpRendezvousDevice.PRESENCE_ONLINE else SftpRendezvousDevice.PRESENCE_OFFLINE,
        updatedAtMs = updatedAtMs,
        writtenAtMs = 0L,
        ttlSeconds = 0L,
        lastSeenMs = lastSeenMs,
    )

    private companion object {
        const val ONE_MINUTE = 1
        const val NINE_MINUTES = 9
        const val ONE_MINUTE_MS = 60_000L
        const val THIRTY_SECONDS_MS = 30_000L
        const val TWENTY_SECONDS_MS = 20_000L
        const val CUSHION_MS = 50L
        const val NINE_MIN_HALF_MS = 9L * ONE_MINUTE_MS + THIRTY_SECONDS_MS
        const val NINE_MIN_TWENTY_MS = 9L * ONE_MINUTE_MS + TWENTY_SECONDS_MS
        const val NON_ZERO_UPDATED_AT_MS = 1_700_000_000_000L
    }
}
