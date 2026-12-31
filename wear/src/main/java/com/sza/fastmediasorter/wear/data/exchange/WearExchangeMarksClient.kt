package com.sza.fastmediasorter.wear.data.exchange

import com.google.gson.JsonParser
import com.sza.fastmediasorter.data.security.e2e.E2eBytes
import com.sza.fastmediasorter.data.security.e2e.E2eOpenResult
import com.sza.fastmediasorter.data.security.e2e.E2eRecipient
import com.sza.fastmediasorter.data.security.e2e.E2eSealedBox
import com.sza.fastmediasorter.data.security.e2e.E2eSelf
import com.sza.fastmediasorter.domain.streams.marks.ExchangeMarksSession
import com.sza.fastmediasorter.domain.streams.marks.ExchangeMarksWire
import com.sza.fastmediasorter.domain.streams.marks.MarksChanges
import com.sza.fastmediasorter.domain.streams.marks.MarksRecord
import com.sza.fastmediasorter.domain.streams.marks.StreamMarkAddress
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/** One use of an entry's stream: its `welcome`, and the result, null when the account takes no part. */
class WearMarksAnswer<T>(val welcome: WearExchangeWelcome, val result: T?)

/** Sends one envelope and returns its answer: the frame of [expected] type, or a `refused`. */
private fun interface MarksAsk {
    suspend fun ask(envelope: WearExchangeEnvelope, expected: String): WearExchangeEnvelope
}

/**
 * The watch's side of the marks store (STREAM-MARKS-SYNC rules 32 to 36). It asks on the control stream the watch
 * already holds for the entry, because a second authenticated stream of one device replaces it (DEVICE-EXCHANGE
 * 7.3); only without one does it open a stream of its own.
 */
@Singleton
class WearExchangeMarksClient @Inject constructor(
    private val opener: WearExchangeSessionOpener,
    private val e2e: WearExchangeE2e,
    private val streams: WearExchangeControlStreams,
) {

    /**
     * Runs [block] on one stream of [entry]; the result is null, with no marks frame sent, when the server does not
     * carry the marks, the account is a guest's or the watch has no key on it (rules 30 and 36).
     */
    suspend fun <T : Any> withSession(
        entry: WearExchangeEntry,
        block: suspend (ExchangeMarksSession) -> T,
    ): WearMarksAnswer<T> = withContext(Dispatchers.IO) {
        val live = streams.live.value[entry.identity]?.welcome
        if (live != null) {
            answer(entry, live, liveAsk(entry.identity), block)
        } else {
            opener.open(entry, null, READ_TIMEOUT_MS).use { session ->
                coroutineScope {
                    // A blocked read ignores cancellation; closing the socket is what ends it.
                    val closer = launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            session.close()
                        }
                    }
                    try {
                        answer(entry, session.welcome, streamAsk(session), block)
                    } finally {
                        closer.cancel()
                    }
                }
            }
        }
    }

    private suspend fun <T : Any> answer(
        entry: WearExchangeEntry,
        welcome: WearExchangeWelcome,
        ask: MarksAsk,
        block: suspend (ExchangeMarksSession) -> T,
    ): WearMarksAnswer<T> {
        val isOffered = WearExchangeEntry.FEATURE_STREAM_MARKS in welcome.features &&
            WearExchangeEntry.FEATURE_SEALED in welcome.features &&
            welcome.accountKind != WearExchangeEntry.ACCOUNT_KIND_GUEST
        val session = if (isOffered) marksSession(entry, ask) else null
        return WearMarksAnswer(welcome, session?.let { block(it) })
    }

    // Only the devices holding the role become recipients (rule 33), with the watch itself first.
    private suspend fun marksSession(entry: WearExchangeEntry, ask: MarksAsk): ExchangeMarksSession? {
        val directory = ask.ask(LIST, WearExchangeEnvelope.TYPE_DIRECTORY).orRefused()
        val devices = WearExchangeDirectoryState.of(directory).devices.values
        val sealing = e2e.sealing(entry, devices)
        val holders = directory.array(KEY_DEVICES)?.toList().orEmpty()
            .mapNotNull { element -> element.takeIf { it.isJsonObject }?.asJsonObject }
            .filter { device ->
                device.get(KEY_ROLES)?.takeIf { it.isJsonArray }?.asJsonArray
                    ?.any { it.isJsonPrimitive && it.asString == WearExchangeAccountClient.ROLE_STREAM_MARKS } == true
            }
            .mapNotNullTo(HashSet()) { it.get(KEY_DEVICE_ID)?.takeIf { id -> id.isJsonPrimitive }?.asString }
        return sealing.self?.let { self ->
            val peers = sealing.recipients.filter { it.deviceId in holders && it.deviceId != self.deviceId }
            val addressees = listOf(E2eRecipient(self.deviceId, self.key.pair.publicKey)) +
                peers.take(E2eSealedBox.MAX_RECIPIENTS - 1)
            SealedWearMarksSession(ask, sealing, self, addressees)
        }
    }

    // Subscribes before sending so the answer cannot race ahead of the waiter.
    private fun liveAsk(identity: String) = MarksAsk { envelope, expected ->
        val answer = withTimeoutOrNull(ANSWER_TIMEOUT_MS) {
            coroutineScope {
                val reply = async(start = CoroutineStart.UNDISPATCHED) {
                    streams.events.first {
                        it.identity == identity &&
                            (it.envelope.type == expected || it.envelope.type == WearExchangeEnvelope.TYPE_REFUSED)
                    }.envelope
                }
                if (streams.send(identity, envelope)) {
                    reply.await()
                } else {
                    reply.cancel()
                    null
                }
            }
        }
        answer ?: throw WearExchangeWireException("${envelope.type} was not answered with $expected")
    }

    private fun streamAsk(session: WearExchangeSession) = MarksAsk { envelope, expected ->
        session.send(envelope)
        var answer: WearExchangeEnvelope?
        do {
            answer = session.receive()
        } while (answer != null && answer.type != expected && answer.type != WearExchangeEnvelope.TYPE_REFUSED)
        answer ?: throw WearExchangeWireException("stream closed before $expected")
    }

    private companion object {
        const val READ_TIMEOUT_MS = 30_000
        const val ANSWER_TIMEOUT_MS = 30_000L
        const val KEY_DEVICES = "devices"
        const val KEY_ROLES = "roles"
        const val KEY_DEVICE_ID = "deviceId"
        val LIST = WearExchangeEnvelope.of(WearExchangeEnvelope.TYPE_LIST)
    }
}

private fun WearExchangeEnvelope.orRefused(): WearExchangeEnvelope {
    if (type == WearExchangeEnvelope.TYPE_REFUSED) {
        throw WearExchangeRefusedException(
            string(WearExchangeEnvelope.KEY_REASON) ?: WearExchangeEnrollResult.REASON_UNKNOWN
        )
    }
    return this
}

private class SealedWearMarksSession(
    private val transport: MarksAsk,
    private val sealing: WearSealing,
    private val self: E2eSelf,
    private val addressees: List<E2eRecipient>,
) : ExchangeMarksSession {

    override val deviceId: String = self.deviceId

    override val recipients: String = StreamMarkAddress.idOf(
        addressees.map { it.deviceId + it.publicKey.joinToString(prefix = "=") }.sorted().joinToString("\n")
    )

    override suspend fun list(since: Long): MarksChanges {
        val records = mutableListOf<MarksRecord>()
        var cursor = since
        var page: MarksChanges
        do {
            val envelope = WearExchangeEnvelope.of(ExchangeMarksWire.TYPE_MARKS_LIST) {
                ExchangeMarksWire.addListMembers(this, cursor)
            }
            val answer = transport.ask(envelope, ExchangeMarksWire.TYPE_MARKS_CHANGES).orRefused()
            page = ExchangeMarksWire.changesOf(answer.members)
                ?: throw WearExchangeWireException("marks_changes misses a member")
            val last = page.records.maxOfOrNull { it.revision }
            if (page.more && (last == null || last <= cursor)) {
                throw WearExchangeWireException("marks_changes did not continue the listing")
            }
            records += page.records
            cursor = last ?: cursor
        } while (page.more)
        return MarksChanges(page.marksRevision, page.now, records, more = false)
    }

    override suspend fun put(part: Int, document: ByteArray): Long {
        val payload = JsonParser.parseString(document.toString(Charsets.UTF_8)).asJsonObject
        val context = E2eSealedBox.streamMarksContext(deviceId, part)
        return store(part, E2eSealedBox.seal(payload, context, self, addressees))
    }

    override suspend fun delete(part: Int): Long = store(part, sealed = null)

    override fun open(record: MarksRecord): ByteArray? {
        val context = E2eSealedBox.streamMarksContext(record.deviceId, record.part)
        val opened = record.sealed?.let { E2eSealedBox.open(it, context, self, ::trusts) }
        val payload = (opened as? E2eOpenResult.Opened)?.takeIf { it.from == record.deviceId }?.payload
        if (payload == null) Timber.w("Watch marks: a record did not open")
        return payload?.toString()?.toByteArray(Charsets.UTF_8)
    }

    private suspend fun store(part: Int, sealed: com.google.gson.JsonObject?): Long {
        val envelope = WearExchangeEnvelope.of(ExchangeMarksWire.TYPE_MARKS_PUT) {
            ExchangeMarksWire.addPutMembers(this, part, sealed)
        }
        val answer = transport.ask(envelope, ExchangeMarksWire.TYPE_MARKS_STORED).orRefused()
        return ExchangeMarksWire.storedOf(answer.members)
            ?: throw WearExchangeWireException("marks_stored misses its revision")
    }

    // The watch is a recipient of its own boxes, and its own key is never in the peer trust map.
    private fun trusts(from: String, fromKey: ByteArray): Boolean = if (from == self.deviceId) {
        E2eBytes.constantTimeEquals(fromKey, self.key.pair.publicKey)
    } else {
        sealing.trusts(from, fromKey)
    }
}
