package com.sza.fastmediasorter.wear.data.exchange

import com.sza.fastmediasorter.domain.streams.marks.ExchangeMarksSession
import com.sza.fastmediasorter.domain.streams.marks.ExchangeMarksSessions
import com.sza.fastmediasorter.domain.streams.marks.ExchangeStreamMarksCarrier
import com.sza.fastmediasorter.domain.streams.marks.MarksFailure
import com.sza.fastmediasorter.domain.streams.marks.MarksSyncException
import com.sza.fastmediasorter.domain.streams.marks.StreamMarkAddress
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksCarrier
import javax.inject.Inject
import javax.inject.Singleton

/** Makes the carrier of an account entry out of the watch's marks client. */
@Singleton
class WearStreamMarksCarriers @Inject constructor(private val client: WearExchangeMarksClient) {

    fun keyOf(entry: WearExchangeEntry): String = KEY_PREFIX + StreamMarkAddress.idOf(entry.identity)

    fun carrierOf(entry: WearExchangeEntry): StreamMarksCarrier =
        ExchangeStreamMarksCarrier(EntrySessions(entry), keyOf(entry))

    private inner class EntrySessions(private val entry: WearExchangeEntry) : ExchangeMarksSessions {

        override suspend fun <T : Any> use(block: suspend (ExchangeMarksSession) -> T): T {
            val answer = client.withSession(entry, block)
            val isGuest = answer.welcome.accountKind == WearExchangeEntry.ACCOUNT_KIND_GUEST
            return answer.result
                ?: throw MarksSyncException(if (isGuest) MarksFailure.NOT_PERMITTED else MarksFailure.NOT_SUPPORTED)
        }

        override fun refusalReason(error: Throwable): String? = (error as? WearExchangeRefusedException)?.reason

        override fun isNotEnrolled(error: Throwable): Boolean = error is WearExchangeNotEnrolledException
    }

    private companion object {
        const val KEY_PREFIX = "exchange:"
    }
}
