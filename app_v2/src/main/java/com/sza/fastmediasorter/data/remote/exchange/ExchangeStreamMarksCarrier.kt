package com.sza.fastmediasorter.data.remote.exchange

import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.data.repository.DeviceExchangeAccountRepository
import com.sza.fastmediasorter.data.repository.ExchangeE2eRepository
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.streams.marks.ExchangeMarksSession
import com.sza.fastmediasorter.domain.streams.marks.ExchangeMarksSessions
import com.sza.fastmediasorter.domain.streams.marks.ExchangeStreamMarksCarrier
import com.sza.fastmediasorter.domain.streams.marks.MarksFailure
import com.sza.fastmediasorter.domain.streams.marks.MarksSyncException
import com.sza.fastmediasorter.domain.streams.marks.StreamMarkAddress
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksCarrier
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** The phone's reading of the errors of one of its streams. */
interface DeviceExchangeMarksSessions : ExchangeMarksSessions {

    override fun refusalReason(error: Throwable): String? = (error as? DeviceExchangeRefusedException)?.reason

    override fun isNotEnrolled(error: Throwable): Boolean = error is DeviceExchangeNotEnrolledException
}

/** Makes the carrier of an account entry out of the exchange client and the keys of this device. */
@Singleton
class ExchangeStreamMarksCarriers @Inject constructor(
    private val client: DeviceExchangeMarksClient,
    private val accounts: DeviceExchangeAccountRepository,
    private val e2e: ExchangeE2eRepository,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    fun keyOf(entry: DeviceExchangeAccountEntry): String = KEY_PREFIX + StreamMarkAddress.idOf(entry.identity)

    fun carrierOf(entry: DeviceExchangeAccountEntry): StreamMarksCarrier =
        ExchangeStreamMarksCarrier(EntrySessions(entry), keyOf(entry))

    private inner class EntrySessions(private val entry: DeviceExchangeAccountEntry) : DeviceExchangeMarksSessions {

        override suspend fun <T : Any> use(block: suspend (ExchangeMarksSession) -> T): T {
            val answer = withContext(ioDispatcher) { client.withSession(entry, keysOf(entry), block) }
            // The welcome tells whether the server still carries the marks, which the settings show.
            accounts.rememberWelcome(entry, answer.welcome)
            val isGuest = answer.welcome.accountKind == DeviceExchangeAccountEntry.ACCOUNT_KIND_GUEST
            return answer.result
                ?: throw MarksSyncException(if (isGuest) MarksFailure.NOT_PERMITTED else MarksFailure.NOT_SUPPORTED)
        }
    }

    private fun keysOf(entry: DeviceExchangeAccountEntry) = ExchangeClipboardKeySource { devices ->
        val sealing = e2e.sealing(entry, devices)
        sealing.self?.let { self -> ExchangeClipboardKeys(self, sealing.recipients, sealing::trusts) }
    }

    private companion object {
        const val KEY_PREFIX = "exchange:"
    }
}
