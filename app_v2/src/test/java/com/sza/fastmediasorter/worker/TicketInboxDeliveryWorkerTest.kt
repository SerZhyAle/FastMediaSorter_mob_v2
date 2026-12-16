package com.sza.fastmediasorter.worker

import org.junit.Assert.assertEquals
import org.junit.Test

/** S5555: verifies bounded verdict-refresh and retry delay schedules never grow to multi-hour backoffs. */
class TicketInboxDeliveryWorkerTest {

    @Test
    fun `nextDelaySeconds uses fast verdict cadence and caps at 300 seconds`() {
        assertEquals(EXPECTED_VERDICT_STEP_0, TicketInboxDeliveryWorker.nextDelaySeconds(0, true, false))
        assertEquals(EXPECTED_VERDICT_STEP_1, TicketInboxDeliveryWorker.nextDelaySeconds(1, true, false))
        assertEquals(EXPECTED_VERDICT_STEP_2, TicketInboxDeliveryWorker.nextDelaySeconds(2, true, false))
        assertEquals(EXPECTED_CAP_SECONDS, TicketInboxDeliveryWorker.nextDelaySeconds(HIGH_STEP, true, false))
    }

    @Test
    fun `nextDelaySeconds uses bounded retry cadence and caps at 300 seconds`() {
        assertEquals(EXPECTED_RETRY_STEP_0, TicketInboxDeliveryWorker.nextDelaySeconds(0, false, true))
        assertEquals(EXPECTED_RETRY_STEP_1, TicketInboxDeliveryWorker.nextDelaySeconds(1, false, true))
        assertEquals(EXPECTED_CAP_SECONDS, TicketInboxDeliveryWorker.nextDelaySeconds(HIGH_STEP, false, true))
    }

    private companion object {
        const val EXPECTED_VERDICT_STEP_0 = 10L
        const val EXPECTED_VERDICT_STEP_1 = 15L
        const val EXPECTED_VERDICT_STEP_2 = 20L
        const val EXPECTED_RETRY_STEP_0 = 15L
        const val EXPECTED_RETRY_STEP_1 = 30L
        const val EXPECTED_CAP_SECONDS = 300L
        const val HIGH_STEP = 50
    }
}
