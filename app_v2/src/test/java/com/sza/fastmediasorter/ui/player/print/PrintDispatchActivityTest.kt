package com.sza.fastmediasorter.ui.player.print

import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test

class PrintDispatchActivityTest {

    @Before
    fun setUp() {
        PrintDispatchActivity.clearPendingAdapters()
    }

    @After
    fun tearDown() {
        PrintDispatchActivity.clearPendingAdapters()
    }

    @Test
    fun `enqueuePendingAdapter retains strong reference and takePendingAdapter consumes it once`() {
        val token = enqueueTransientAdapter(nowMs = BASE_TIME_MS)

        assertEquals(1, PrintDispatchActivity.pendingAdapterCount())
        val taken = PrintDispatchActivity.takePendingAdapter(token, nowMs = BASE_TIME_MS + SHORT_DELAY_MS)
        assertNotNull(taken)
        assertEquals(0, PrintDispatchActivity.pendingAdapterCount())
        assertNull(PrintDispatchActivity.takePendingAdapter(token, nowMs = BASE_TIME_MS + SHORT_DELAY_MS))
    }

    @Test
    fun `takePendingAdapter returns null when entry exceeded TTL`() {
        val adapter = createNoOpAdapter()
        val token = PrintDispatchActivity.enqueuePendingAdapter(adapter, nowMs = BASE_TIME_MS)

        val taken = PrintDispatchActivity.takePendingAdapter(token, nowMs = BASE_TIME_MS + EXPIRED_OFFSET_MS)

        assertNull(taken)
        assertEquals(0, PrintDispatchActivity.pendingAdapterCount())
    }

    @Test
    fun `enqueuePendingAdapter evicts expired entries before adding new one`() {
        val expiredToken = PrintDispatchActivity.enqueuePendingAdapter(createNoOpAdapter(), nowMs = BASE_TIME_MS)
        val freshAdapter = createNoOpAdapter()

        val freshToken = PrintDispatchActivity.enqueuePendingAdapter(
            freshAdapter,
            nowMs = BASE_TIME_MS + EXPIRED_OFFSET_MS,
        )

        assertEquals(1, PrintDispatchActivity.pendingAdapterCount())
        assertNull(PrintDispatchActivity.takePendingAdapter(expiredToken, nowMs = BASE_TIME_MS + EXPIRED_OFFSET_MS))
        assertSame(
            freshAdapter,
            PrintDispatchActivity.takePendingAdapter(freshToken, nowMs = BASE_TIME_MS + EXPIRED_OFFSET_MS),
        )
    }

    @Test
    fun `enqueuePendingAdapter evicts oldest entry when capacity cap is reached`() {
        val tokens = (0 until MAX_CAPACITY).map { index ->
            PrintDispatchActivity.enqueuePendingAdapter(
                createNoOpAdapter(),
                nowMs = BASE_TIME_MS + index.toLong(),
            )
        }
        val newestAdapter = createNoOpAdapter()
        val newestToken = PrintDispatchActivity.enqueuePendingAdapter(
            newestAdapter,
            nowMs = BASE_TIME_MS + MAX_CAPACITY.toLong(),
        )

        assertEquals(MAX_CAPACITY, PrintDispatchActivity.pendingAdapterCount())
        assertNull(PrintDispatchActivity.takePendingAdapter(tokens.first(), nowMs = BASE_TIME_MS + MAX_CAPACITY))
        assertSame(
            newestAdapter,
            PrintDispatchActivity.takePendingAdapter(newestToken, nowMs = BASE_TIME_MS + MAX_CAPACITY),
        )
    }

    @Test
    fun `releasePendingAdapter removes entry immediately`() {
        val token = PrintDispatchActivity.enqueuePendingAdapter(createNoOpAdapter(), nowMs = BASE_TIME_MS)

        PrintDispatchActivity.releasePendingAdapter(token)

        assertEquals(0, PrintDispatchActivity.pendingAdapterCount())
        assertNull(PrintDispatchActivity.takePendingAdapter(token, nowMs = BASE_TIME_MS + SHORT_DELAY_MS))
    }

    private fun enqueueTransientAdapter(nowMs: Long): String =
        PrintDispatchActivity.enqueuePendingAdapter(createNoOpAdapter(), nowMs = nowMs)

    private fun createNoOpAdapter(): PrintDocumentAdapter = object : PrintDocumentAdapter() {
        override fun onLayout(
            oldAttributes: PrintAttributes?,
            newAttributes: PrintAttributes,
            cancellationSignal: CancellationSignal,
            callback: LayoutResultCallback,
            extras: Bundle?,
        ) = Unit

        override fun onWrite(
            pages: Array<out PageRange>,
            destination: ParcelFileDescriptor,
            cancellationSignal: CancellationSignal,
            callback: WriteResultCallback,
        ) = Unit
    }

    companion object {
        private const val BASE_TIME_MS = 1_000L
        private const val SHORT_DELAY_MS = 500L
        private const val EXPIRED_OFFSET_MS = 30_000L
        private const val MAX_CAPACITY = 8
    }
}
