package com.sza.fastmediasorter.core.notification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CircleJoinNoticeCoalescerTest {

    @Test
    fun singleJoinProducesSingleNotice() {
        val coalescer = CircleJoinNoticeCoalescer()
        val notice = coalescer.record("srv:8443/u", "dev-1", "Office PC")

        assertTrue(notice is CoalescedJoinNotice.Single)
        val single = notice as CoalescedJoinNotice.Single
        assertEquals("dev-1", single.device.deviceId)
        assertEquals("Office PC", single.device.deviceName)
        assertEquals(1, coalescer.pendingCount())
    }

    @Test
    fun multipleDistinctJoinsCoalesceIntoCountNotice() {
        val coalescer = CircleJoinNoticeCoalescer()
        coalescer.record("srv:8443/u", "dev-1", "Office PC")
        val second = coalescer.record("srv:8443/u", "dev-2", "Tablet")
        val third = coalescer.record("srv:8443/u", "dev-3", "Watch")

        assertTrue(second is CoalescedJoinNotice.Multiple)
        assertEquals(2, (second as CoalescedJoinNotice.Multiple).count)
        assertTrue(third is CoalescedJoinNotice.Multiple)
        assertEquals(3, (third as CoalescedJoinNotice.Multiple).count)
    }

    @Test
    fun duplicateDeviceUpdatesNameWithoutInflatingCount() {
        val coalescer = CircleJoinNoticeCoalescer()
        coalescer.record("srv:8443/u", "dev-1", "Old Name")
        val updated = coalescer.record("srv:8443/u", "dev-1", "Renamed PC")

        assertTrue(updated is CoalescedJoinNotice.Single)
        assertEquals("Renamed PC", (updated as CoalescedJoinNotice.Single).device.deviceName)
        assertEquals(1, coalescer.pendingCount())
    }

    @Test
    fun removeDowngradesMultipleToSingleAndThenNull() {
        val coalescer = CircleJoinNoticeCoalescer()
        coalescer.record("srv:8443/u", "dev-1", "Office PC")
        coalescer.record("srv:8443/u", "dev-2", "Tablet")

        val afterFirstRemove = coalescer.remove("srv:8443/u", "dev-1")
        assertTrue(afterFirstRemove is CoalescedJoinNotice.Single)
        assertEquals("dev-2", (afterFirstRemove as CoalescedJoinNotice.Single).device.deviceId)

        val afterSecondRemove = coalescer.remove("srv:8443/u", "dev-2")
        assertNull(afterSecondRemove)
        assertEquals(0, coalescer.pendingCount())
    }

    @Test
    fun clearResetsPendingNotices() {
        val coalescer = CircleJoinNoticeCoalescer()
        coalescer.record("srv:8443/u", "dev-1", "Office PC")
        coalescer.record("srv:8443/u", "dev-2", "Tablet")
        coalescer.clear()
        assertEquals(0, coalescer.pendingCount())
    }

    @Test
    fun singleDeviceUsesComputerNameInTextAndPreservesFullDeviceName() {
        val coalescer = CircleJoinNoticeCoalescer()
        val notice = coalescer.record("srv:8443/u", "dev-1", "Office PC (FileDO)")

        assertTrue(notice is CoalescedJoinNotice.Single)
        val single = notice as CoalescedJoinNotice.Single
        assertEquals("Office PC (FileDO)", single.device.deviceName)
        assertEquals("Office PC", single.computerName)
        assertEquals(listOf("Office PC"), single.computerNames)
        val body = formatJoinNoticeBody(
            notice = single,
            singleTemplate = { name -> "$name was added to your devices." },
            multipleTemplate = { count -> "Added to your devices: $count." },
        )
        assertEquals("Office PC was added to your devices.", body)
    }

    @Test
    fun twoProgramsOnSameComputerProduceMultipleNoticeWithOneComputerName() {
        val coalescer = CircleJoinNoticeCoalescer()
        val notice = coalescer.recordAll(
            listOf(
                JoinedCircleDeviceNotice("srv:8443/u", "dev-1", "Office PC (FileDO)"),
                JoinedCircleDeviceNotice("srv:8443/u", "dev-2", "office pc (Streams)"),
            ),
        )

        assertTrue(notice is CoalescedJoinNotice.Multiple)
        val multiple = notice as CoalescedJoinNotice.Multiple
        assertEquals(2, multiple.count)
        assertEquals(listOf("Office PC"), multiple.computerNames)
        val body = formatJoinNoticeBody(
            notice = multiple,
            singleTemplate = { name -> "$name was added to your devices." },
            multipleTemplate = { count -> "Added to your devices: $count." },
        )
        assertEquals("Office PC was added to your devices.", body)
    }

    @Test
    fun multipleComputersListDistinctComputerNamesInBody() {
        val coalescer = CircleJoinNoticeCoalescer()
        val notice = coalescer.recordAll(
            listOf(
                JoinedCircleDeviceNotice("srv:8443/u", "dev-1", "Office PC (FileDO)"),
                JoinedCircleDeviceNotice("srv:8443/u", "dev-2", "Laptop (FMS)"),
            ),
        )

        assertTrue(notice is CoalescedJoinNotice.Multiple)
        val multiple = notice as CoalescedJoinNotice.Multiple
        assertEquals(2, multiple.count)
        assertEquals(listOf("Office PC", "Laptop"), multiple.computerNames)
        val body = formatJoinNoticeBody(
            notice = multiple,
            singleTemplate = { name -> "$name was added to your devices." },
            multipleTemplate = { count -> "Added to your devices: $count." },
        )
        assertEquals("Added to your devices: 2.\nOffice PC, Laptop", body)
    }
}
