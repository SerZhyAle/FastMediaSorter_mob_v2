package com.sza.fastmediasorter.core.security

import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SourcePinSessionTest {

    private fun resource(pin: String?) =
        MediaResource(id = SOURCE_ID, name = "Source", path = "/source", type = ResourceType.LOCAL, accessPin = pin)

    @Test
    fun `an unprotected source opens without a prompt`() = runTest {
        val session = SourcePinSession(SOURCE_ID, launchProof = null)

        session.awaitAccess(resource(pin = null))

        assertNull(session.awaitingPin.value)
    }

    @Test
    fun `a protected source waits until it is unlocked`() = runTest {
        val session = SourcePinSession(SOURCE_ID, launchProof = null)
        val protectedSource = resource(pin = "0042")
        var opened = false

        val load = launch {
            session.awaitAccess(protectedSource)
            opened = true
        }
        runCurrent()
        assertFalse(opened)
        assertEquals(protectedSource, session.awaitingPin.value)
        assertNull(session.sourcePinProofFor(SOURCE_ID))

        session.unlock()
        load.join()
        assertTrue(opened)
        assertNull(session.awaitingPin.value)
        assertNotNull(session.sourcePinProofFor(SOURCE_ID))
    }

    @Test
    fun `a proof opens its own source once`() {
        val proof = SourcePinProofs.issue(SOURCE_ID)

        assertTrue(SourcePinProofs.redeem(proof, SOURCE_ID))
        assertFalse(SourcePinProofs.redeem(proof, SOURCE_ID))
    }

    @Test
    fun `a proof never opens another source`() {
        assertFalse(SourcePinProofs.redeem(SourcePinProofs.issue(OTHER_ID), SOURCE_ID))
        assertFalse(SourcePinProofs.redeem("forged", SOURCE_ID))
        assertFalse(SourcePinProofs.redeem(null, SOURCE_ID))
    }

    private companion object {
        const val SOURCE_ID = 7L
        const val OTHER_ID = 8L
    }
}
