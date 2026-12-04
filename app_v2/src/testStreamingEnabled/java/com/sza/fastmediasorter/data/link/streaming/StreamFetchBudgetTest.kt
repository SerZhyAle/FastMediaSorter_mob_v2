package com.sza.fastmediasorter.data.link.streaming

import com.sza.fastmediasorter.domain.usecase.link.streaming.PipelineOutcome
import com.sza.fastmediasorter.domain.usecase.link.streaming.StreamRefusal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.IOException

class StreamFetchBudgetTest {

    private var space = Long.MAX_VALUE
    private var now = 0L
    private val budget = StreamFetchBudget({ space }, { now })

    private fun refusalOf(block: () -> Unit): PipelineOutcome? =
        runCatching(block).exceptionOrNull()?.findStreamRefusal()?.outcome

    @Test
    fun `accepts input at the limits`() {
        val refusal = refusalOf {
            budget.checkManifestBytes(StreamFetchBudget.MAX_MANIFEST_BYTES)
            budget.checkSegmentCount(StreamFetchBudget.MAX_SEGMENTS_PER_STREAM)
            budget.checkMediaBytes(1L)
        }
        assertEquals(null, refusal)
    }

    @Test
    fun `refuses an oversized manifest and an endless segment list`() {
        val expected = PipelineOutcome.Refused(StreamRefusal.TOO_LONG)
        assertEquals(expected, refusalOf { budget.checkManifestBytes(StreamFetchBudget.MAX_MANIFEST_BYTES + 1) })
        assertEquals(expected, refusalOf { budget.checkSegmentCount(StreamFetchBudget.MAX_SEGMENTS_PER_STREAM + 1) })
    }

    @Test
    fun `refuses when the remaining copies no longer fit`() {
        space = StreamFetchBudget.RESERVE_BYTES + 199L
        assertEquals(PipelineOutcome.Refused(StreamRefusal.NO_SPACE), refusalOf { budget.checkMediaBytes(100L) })
    }

    @Test
    fun `refuses after the time limit`() {
        now = StreamFetchBudget.MAX_FETCH_MS + 1
        assertEquals(PipelineOutcome.Refused(StreamRefusal.TIME_LIMIT), refusalOf { budget.checkMediaBytes(1L) })
    }

    @Test
    fun `finds a wrapped refusal and describes a failure without its message`() {
        val refused = StreamRefusedException(StreamRefusal.LIVE)
        assertSame(refused, IllegalStateException(refused).findStreamRefusal())

        val text = IOException("https://cdn/master.m3u8?token=secret").describeWithoutUrls()
        assertFalse(text.contains("secret"))
    }
}
