package com.sza.fastmediasorter.domain.model.sos

import com.sza.sos.signal.SosMorseCadence
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * S5141: the phase lookup both halves of the signal step by, and the cycle total contract SOS-SIGNAL 0.2
 * rule 2 states.
 */
class SosMorseCadencePhaseTest {

    @Test
    fun `cycle is the 5100 ms the contract states`() {
        assertEquals(CYCLE_MS, SosMorseCadence.cycleMs)
    }

    @Test
    fun `position zero is the whole first dot`() {
        assertEquals(SosMorseCadence.Phase(engaged = true, remainingMs = 150L), SosMorseCadence.phaseAt(0L))
    }

    @Test
    fun `a span boundary opens the next span`() {
        assertEquals(SosMorseCadence.Phase(engaged = false, remainingMs = 150L), SosMorseCadence.phaseAt(150L))
    }

    @Test
    fun `the last millisecond belongs to the cycle gap`() {
        assertEquals(SosMorseCadence.Phase(engaged = false, remainingMs = 1L), SosMorseCadence.phaseAt(CYCLE_MS - 1))
    }

    @Test
    fun `positions fold into one cycle`() {
        assertEquals(SosMorseCadence.phaseAt(100L), SosMorseCadence.phaseAt(CYCLE_MS * 3 + 100L))
        assertEquals(SosMorseCadence.phaseAt(CYCLE_MS - 50L), SosMorseCadence.phaseAt(-50L))
    }

    private companion object {
        const val CYCLE_MS = 5_100L
    }
}
