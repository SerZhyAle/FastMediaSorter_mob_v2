package com.sza.fastmediasorter.domain.streams.marks

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** Rung 2 of STREAM-MARKS-SYNC: the whole sync of several devices over accounts kept in memory. */
class StreamMarksSyncRunTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val clock = MarksTestClock()

    @Test
    fun aPinAStarARemovalAndANewOrderReachTheOtherDevice() = runTest {
        val account = MarksTestAccount("drive:1")
        val phone = device("phone").apply { pins += listOf("a", "b") }
        phone.stars += "a"
        val tablet = device("tablet").apply { pins += "c" }
        phone.sync(account)
        tablet.sync(account)
        phone.sync(account)
        assertEquals(phone.pins, tablet.pins)
        assertEquals(setOf("a"), tablet.stars)

        tablet.pins.remove("a")
        tablet.stars += "b"
        tablet.pins.remove("c")
        tablet.pins.add("c")
        tablet.sync(account)
        phone.sync(account)

        assertEquals(listOf("b", "c"), phone.pins)
        assertEquals(setOf("a", "b"), phone.stars)
    }

    @Test
    fun aRunStoppedAfterThePublishRepeatsToTheSameResult() = runTest {
        val account = MarksTestAccount("drive:1")
        val phone = device("phone").apply { pins += "a" }
        val tablet = device("tablet").apply { pins += "b" }
        phone.sync(account)
        tablet.failsToApply = true
        assertThrows(IOException::class.java) { runBlocking { tablet.sync(account) } }
        tablet.failsToApply = false

        tablet.sync(account)
        phone.sync(account)

        assertEquals(setOf("a", "b"), phone.pins.toSet())
        assertEquals(phone.pins, tablet.pins)
    }

    @Test
    fun clearingTheLibraryRemovesNoMarkElsewhere() = runTest {
        val account = MarksTestAccount("drive:1")
        val phone = device("phone").apply { pins += listOf("a", "b") }
        val tablet = device("tablet")
        phone.sync(account)
        tablet.sync(account)

        tablet.pins.clear()
        tablet.isEmpty = true
        val result = tablet.sync(account)
        tablet.isEmpty = false
        phone.sync(account)

        assertTrue(result.isJoin)
        assertEquals(listOf("a", "b"), phone.pins)
        assertEquals(listOf("a", "b"), tablet.pins)
    }

    @Test
    fun aHiddenChannelKeepsItsMarkElsewhere() = runTest {
        val account = MarksTestAccount("drive:1")
        val phone = device("phone").apply { pins += listOf("a", "b") }
        val tablet = device("tablet")
        phone.sync(account)
        tablet.sync(account)

        tablet.pins.remove("a")
        tablet.hidden += "a"
        tablet.sync(account)
        phone.sync(account)

        assertEquals(listOf("a", "b"), phone.pins)
    }

    @Test
    fun aDeletedListLeavesTheAccountAndALaterSyncJoinsIt() = runTest {
        val account = MarksTestAccount("drive:1")
        val phone = device("phone").apply { pins += "a" }
        phone.sync(account)

        StreamMarksRounds(phone.run).withdraw(phone.carrier(account))

        assertTrue(account.documents.isEmpty())
        assertTrue(phone.sync(account).isJoin)
        assertEquals(listOf("a"), phone.pins)
    }

    private fun device(name: String) = MarksTestDevice(File(folder.root, name), clock)
}
