package com.sza.fastmediasorter.domain.usecase.streams

import com.sza.fastmediasorter.domain.streams.marks.MarksTestAccount
import com.sza.fastmediasorter.domain.streams.marks.MarksTestClock
import com.sza.fastmediasorter.domain.streams.marks.MarksTestDevice
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Two accounts over one installation, through the use case that runs them. */
class SyncStreamMarksUseCaseTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val clock = MarksTestClock()

    @Test
    fun twoAccountsBecomeOneListAndThenNobodyWrites() = runTest {
        val drive = MarksTestAccount("drive:1")
        val server = MarksTestAccount("exchange:1")
        val phone = device("phone").apply { pins += "a" }
        val laptop = device("laptop").apply { pins += "b" }
        val tablet = device("tablet").apply { pins += "c" }
        phone.sync(drive)
        laptop.sync(server)

        val answers = SyncStreamMarksUseCase(tablet.run)(listOf(tablet.carrier(drive), tablet.carrier(server)))
        phone.sync(drive)
        laptop.sync(server)
        val writes = drive.writes + server.writes
        SyncStreamMarksUseCase(tablet.run)(listOf(tablet.carrier(drive), tablet.carrier(server)))

        assertTrue(answers.values.all { it.isSuccess })
        assertEquals(setOf("a", "b", "c"), phone.pins.toSet())
        assertEquals(phone.pins, laptop.pins)
        assertEquals(phone.pins, tablet.pins)
        assertEquals(writes, drive.writes + server.writes)
    }

    private fun device(name: String) = MarksTestDevice(File(folder.root, name), clock)
}
