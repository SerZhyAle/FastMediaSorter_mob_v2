package com.sza.fastmediasorter.domain.streams.marks

import kotlinx.coroutines.Dispatchers
import java.io.File
import java.io.IOException

private const val STEP = 1_000L

/** The time the accounts answer with; every read of an account moves it on. */
internal class MarksTestClock {
    var now = 1_000L
}

/** The documents of one account by their writer, as the bytes that would lie there. */
internal class MarksTestAccount(val key: String) {
    val documents = sortedMapOf<String, ByteArray>()
    var writes = 0
}

internal class MarksTestDevice(file: File, private val clock: MarksTestClock) : StreamMarksLibrary {
    val pins = mutableListOf<String>()
    val stars = mutableSetOf<String>()
    val hidden = mutableSetOf<String>()
    var isEmpty = false
    var failsToApply = false
    val run = StreamMarksSyncRun(
        StreamMarksRecordFile({ file }, Dispatchers.Unconfined),
        library = this,
        producer = "fms-android",
    )

    suspend fun sync(account: MarksTestAccount): MarksSyncResult = run.sync(carrier(account))

    fun carrier(account: MarksTestAccount) = object : StreamMarksCarrier {
        override val accountKey = account.key

        override suspend fun read(record: StreamMarksSyncRecord, isPublished: (String) -> Boolean): MarksInbox {
            clock.now += STEP
            return InMemoryInbox(account, record.installId, clock.now)
        }

        override suspend fun withdraw(record: StreamMarksSyncRecord) {
            account.documents.remove(record.installId)
        }
    }

    override suspend fun read() = DeviceMarks(
        screen = StreamMarksScreen(pins.map(::details), stars.sorted().map(::details)),
        holds = { mark, address -> mark == StreamMark.PIN && address in hidden.map(::addressOf) },
        isPublished = { false },
        staying = 0,
        isEmpty = isEmpty,
    )

    override suspend fun apply(state: StreamMarksState, seen: DeviceMarks): MarksApplied {
        if (failsToApply) throw IOException("disk")
        val before = pins.toSet()
        val names = { mark: StreamMark ->
            StreamMarksLists.of(mark, state).map { state.channels.getValue(it).details.title }
        }
        pins.clear()
        pins += names(StreamMark.PIN) - hidden
        stars.clear()
        stars += names(StreamMark.FAVORITE)
        val shown = ShownMarks((pins + hidden).map(::addressOf), stars.map(::addressOf))
        return MarksApplied(shown, (pins - before).size, (before - pins.toSet()).size, 0, 0, 0)
    }

    private fun details(name: String) = ChannelDetails(addressOf(name), name, "audio")

    private fun addressOf(name: String) = "https://$name.example/live"
}

private class InMemoryInbox(
    private val account: MarksTestAccount,
    private val installId: String,
    override val now: Long,
) : MarksInbox {
    private val read = account.documents.mapValues { StreamMarksReader.read(it.value) as StreamMarksRead.Accepted }
    override val states = read.values.map { it.state }
    override val hasNewer = false
    override val awaitsOthers = false

    override suspend fun publish(state: StreamMarksState, writer: StreamMarksWriter): MarksPublication {
        if (read[installId]?.state != state) {
            account.documents[installId] = writer.write(state)
            account.writes++
        }
        return MarksPublication(MarksAccountCursor())
    }
}
