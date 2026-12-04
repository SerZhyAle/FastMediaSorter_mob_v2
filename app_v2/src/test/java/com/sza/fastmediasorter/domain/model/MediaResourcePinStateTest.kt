package com.sza.fastmediasorter.domain.model

import com.sza.fastmediasorter.domain.usecase.BackupMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** S5115, SOURCE-PIN 0.1 rules 2-3: the protected state outlives the PIN, and an import cannot lift it. */
class MediaResourcePinStateTest {

    private val open = MediaResource(name = "Camera", path = "/dcim", type = ResourceType.LOCAL)
    private val protected = open.copy(accessPin = HELD_PIN)
    private val pinLost = open.copy(pinRequired = true)

    @Test
    fun `a resource is protected by its PIN or by the marker alone`() {
        assertFalse(open.isPinProtected)
        assertTrue(protected.isPinProtected)
        assertFalse(protected.isPinMissing)
        assertTrue(pinLost.isPinProtected)
        assertTrue(pinLost.isPinMissing)
    }

    @Test
    fun `a protected resource keeps its PIN against a copy without one or with another`() {
        assertEquals(HELD_PIN, open.withPinKeptFrom(protected).accessPin)
        assertEquals(HELD_PIN, open.copy(accessPin = OTHER_PIN).withPinKeptFrom(protected).accessPin)
        assertTrue(open.withPinKeptFrom(protected).pinRequired)
    }

    @Test
    fun `a resource that lost its PIN is not unlocked by an incoming one`() {
        assertTrue(open.copy(accessPin = OTHER_PIN).withPinKeptFrom(pinLost).isPinMissing)
    }

    @Test
    fun `an open resource takes an incoming PIN but never a marker without one`() {
        assertEquals(OTHER_PIN, open.copy(accessPin = OTHER_PIN).withPinKeptFrom(open).accessPin)
        assertFalse(pinLost.withPinKeptFrom(open).isPinProtected)
        assertNull(pinLost.withPinKeptFrom(open).accessPin)
    }

    @Test
    fun `a backup entry carries the protection even without the PIN`() {
        val entry = BackupMapper.toBackupResource(pinLost)

        assertEquals(true, entry.pinRequired)
        assertTrue(BackupMapper.toMediaResource(entry).isPinMissing)
        assertNull(BackupMapper.toBackupResource(open).pinRequired)
    }

    private companion object {
        const val HELD_PIN = "0420"
        const val OTHER_PIN = "9999"
    }
}
