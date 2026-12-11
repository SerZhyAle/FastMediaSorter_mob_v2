package com.sza.fastmediasorter.domain.ocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class OcrPackFailureTest {

    @Test
    fun `offline network exceptions classify as OFFLINE`() {
        assertEquals(OcrPackFailure.OFFLINE, OcrPackFailure.classify(UnknownHostException("offline")))
        assertEquals(OcrPackFailure.OFFLINE, OcrPackFailure.classify(ConnectException("refused")))
        assertEquals(OcrPackFailure.OFFLINE, OcrPackFailure.classify(NoRouteToHostException("no route")))
    }

    @Test
    fun `socket timeout and generic IO errors classify as INTERRUPTED`() {
        assertEquals(OcrPackFailure.INTERRUPTED, OcrPackFailure.classify(SocketTimeoutException("timeout")))
        assertEquals(OcrPackFailure.INTERRUPTED, OcrPackFailure.classify(IOException("stream reset")))
        assertEquals(OcrPackFailure.INTERRUPTED, OcrPackFailure.classify(IllegalStateException("unexpected")))
    }

    @Test
    fun `storage and permission errors classify as NO_SPACE`() {
        assertEquals(OcrPackFailure.NO_SPACE, OcrPackFailure.classify(SecurityException("denied")))
        assertEquals(OcrPackFailure.NO_SPACE, OcrPackFailure.classify(IOException("write failed: ENOSPC")))
    }

    @Test
    fun `SOURCE_UNREACHABLE is distinct from INTERRUPTED and OFFLINE`() {
        assertTrue(OcrPackFailure.SOURCE_UNREACHABLE != OcrPackFailure.INTERRUPTED)
        assertTrue(OcrPackFailure.SOURCE_UNREACHABLE != OcrPackFailure.OFFLINE)
    }
}
