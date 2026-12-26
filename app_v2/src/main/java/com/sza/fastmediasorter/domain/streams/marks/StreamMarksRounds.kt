package com.sza.fastmediasorter.domain.streams.marks

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.cancellation.CancellationException

/** The shared directory cannot reach either app's own helper of this name. */
fun Throwable.rethrowIfCancellation() {
    if (this is CancellationException) throw this
}

/**
 * STREAM-MARKS-SYNC rule 20 for a device with several accounts: one after the other on one state, and again from the
 * first while a later one still brought something. One account that fails does not stop the others.
 */
class StreamMarksRounds(private val run: StreamMarksSyncRun) {

    private val mutex = Mutex()

    /** The answer of every account by its key. */
    suspend fun sync(carriers: List<StreamMarksCarrier>): Map<String, Result<MarksSyncResult>> =
        mutex.withLock {
            val answers = LinkedHashMap<String, Result<MarksSyncResult>>()
            var round = 0
            do {
                val hasNews = syncAll(carriers.filter { answers[it.accountKey]?.isFailure != true }, answers)
                round++
            } while (hasNews && round < MAX_ROUNDS)
            answers
        }

    /** Rule 25: deletes the own document, and only once no sync is running that would publish it again. */
    suspend fun withdraw(carrier: StreamMarksCarrier): Unit = mutex.withLock { run.withdraw(carrier) }

    /** True when an account after the first one changed the state, so the ones before it have something to hear. */
    private suspend fun syncAll(
        carriers: List<StreamMarksCarrier>,
        answers: MutableMap<String, Result<MarksSyncResult>>,
    ): Boolean {
        var hasNews = false
        carriers.forEachIndexed { index, carrier ->
            val answer = runCatching { run.sync(carrier) }.onFailure { it.rethrowIfCancellation() }
            if (index > 0 && answer.getOrNull()?.stateChanged == true) hasNews = true
            val earlier = answers[carrier.accountKey]?.getOrNull()
            answers[carrier.accountKey] = answer.map { later -> earlier?.plus(later) ?: later }
        }
        return hasNews
    }

    private companion object {
        // Two accounts are at rest after the second round; more only happens when the person keeps tapping.
        const val MAX_ROUNDS = 4
    }
}
