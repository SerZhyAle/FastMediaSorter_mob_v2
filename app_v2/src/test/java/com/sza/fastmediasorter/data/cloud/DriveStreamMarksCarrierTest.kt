package com.sza.fastmediasorter.data.cloud

import com.sza.fastmediasorter.data.cloud.helpers.DriveAppDataEntry
import com.sza.fastmediasorter.data.cloud.helpers.DriveAppDataFailure
import com.sza.fastmediasorter.data.cloud.helpers.DriveAppDataListing
import com.sza.fastmediasorter.data.cloud.helpers.GoogleDriveAppDataApi
import com.sza.fastmediasorter.domain.streams.marks.MarksFailure
import com.sza.fastmediasorter.domain.streams.marks.MarksSyncException
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksState
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksSyncRecord
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksWriter
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** Rules 2 to 4, 20 and 23 of STREAM-MARKS-SYNC on the hidden Drive folder. */
class DriveStreamMarksCarrierTest {

    private val api = mockk<GoogleDriveAppDataApi>()
    private val carrier = DriveStreamMarksCarrier(api, "drive:1")
    private val writer = StreamMarksWriter(OWN, "fms-android")

    @Test
    fun aFileOfAnotherNameIsNeitherReadNorDeleted() = runTest {
        folder(entry("other", "notes.json", OLD), entry("own", nameOf(OWN), NOW))
        file("own", writer.write(StreamMarksState.EMPTY))

        publish()

        coVerify(exactly = 0) { api.openDownload("other") }
        coVerify(exactly = 0) { api.deleteEntry(any()) }
        coVerify(exactly = 0) { api.uploadStream(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun twoOwnFilesBecomeOneAfterTheWrite() = runTest {
        folder(entry("first", nameOf(OWN), NOW), entry("second", nameOf(OWN), NOW))
        file("first", writer.write(StreamMarksState.EMPTY))
        file("second", writer.write(StreamMarksState.EMPTY))

        publish()

        coVerify(exactly = 1) { api.uploadStream(nameOf(OWN), any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { api.deleteEntry("first") }
        coVerify(exactly = 1) { api.deleteEntry("second") }
    }

    @Test
    fun aDeadFileGoesAndAnUnreadableOrAFreshOneStays() = runTest {
        folder(
            entry("own", nameOf(OWN), NOW),
            entry("dead", nameOf(OTHER), OLD),
            entry("damaged", nameOf(THIRD), OLD),
            entry("fresh", nameOf(FOURTH), NOW),
        )
        file("own", writer.write(StreamMarksState.EMPTY))
        file("dead", StreamMarksWriter(OTHER, "streams-win").write(StreamMarksState.EMPTY))
        file("damaged", "{".toByteArray())
        file("fresh", StreamMarksWriter(FOURTH, "streams-win").write(StreamMarksState.EMPTY))

        publish()

        coVerify(exactly = 1) { api.deleteEntry(any()) }
        coVerify(exactly = 1) { api.deleteEntry("dead") }
    }

    @Test
    fun aFileGoneMeanwhileIsSkippedAndAnyOtherFailureEndsTheSync() = runTest {
        folder(entry("gone", nameOf(OTHER), NOW))
        coEvery { api.openDownload("gone") } returns Result.failure(DriveAppDataFailure.NotFound())
        assertEquals(0, carrier.read(RECORD) { false }.states.size)

        coEvery { api.openDownload("gone") } returns Result.failure(DriveAppDataFailure.Network(null))
        val failure = assertThrows(MarksSyncException::class.java) {
            runBlocking { carrier.read(RECORD) { false } }
        }
        assertEquals(MarksFailure.OFFLINE, failure.failure)
    }

    private suspend fun publish() {
        coEvery { api.uploadStream(any(), any(), any(), any(), any(), any()) } returns Result.success(mockk())
        coEvery { api.deleteEntry(any()) } returns CloudResult.Success(true)
        carrier.read(RECORD) { false }.publish(StreamMarksState.EMPTY, writer)
    }

    private fun folder(vararg entries: DriveAppDataEntry) {
        coEvery { api.listChildrenDetailed(any()) } returns Result.success(DriveAppDataListing(entries.toList(), NOW))
    }

    private fun file(id: String, content: ByteArray) {
        coEvery { api.openDownload(id) } returns Result.success(content.inputStream())
    }

    private fun entry(id: String, name: String, modifiedAt: Long) = DriveAppDataEntry(
        id = id,
        name = name,
        isFolder = false,
        size = 1L,
        createdTimeMs = modifiedAt,
        modifiedTimeMs = modifiedAt,
    )

    private fun nameOf(installId: String) = "sza-stream-marks-$installId.json"

    private companion object {
        const val DAY_MILLIS = 86_400_000L
        const val NOW = 1_798_113_600_000L
        const val OLD = NOW - 181 * DAY_MILLIS
        const val OWN = "00000000-0000-4000-8000-000000000001"
        const val OTHER = "00000000-0000-4000-8000-000000000002"
        const val THIRD = "00000000-0000-4000-8000-000000000003"
        const val FOURTH = "00000000-0000-4000-8000-000000000004"
        val RECORD = StreamMarksSyncRecord(OWN)
    }
}
