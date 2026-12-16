package com.sza.fastmediasorter.testing

import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * Runs [block] with the shared IO and Default pools answering [dispatcher], for a class under test that hard-codes
 * a pool instead of taking an injected dispatcher (S3785 debt). Such a hop leaves the test scheduler, so
 * advanceUntilIdle returns before the work resumes and the test reads a half-finished state. Both pools are
 * restored afterwards, whatever [block] throws.
 */
inline fun <T> withPinnedPoolDispatchers(dispatcher: CoroutineDispatcher, block: () -> T): T {
    mockkStatic(Dispatchers::class)
    every { Dispatchers.IO } returns dispatcher
    every { Dispatchers.Default } returns dispatcher
    try {
        return block()
    } finally {
        unmockkStatic(Dispatchers::class)
    }
}
