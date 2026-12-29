package com.sza.fastmediasorter.data.remote.exchange

import com.google.gson.JsonParser
import com.sza.fastmediasorter.data.security.e2e.E2eBytes
import com.sza.fastmediasorter.data.security.e2e.E2eOpenResult
import com.sza.fastmediasorter.data.security.e2e.E2eRecipient
import com.sza.fastmediasorter.data.security.e2e.E2eSealedBox
import com.sza.fastmediasorter.data.security.e2e.E2eSelf
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangeEnrollment
import com.sza.fastmediasorter.domain.streams.marks.ExchangeMarksSession
import com.sza.fastmediasorter.domain.streams.marks.MarksChanges
import com.sza.fastmediasorter.domain.streams.marks.MarksRecord
import com.sza.fastmediasorter.domain.streams.marks.StreamMarkAddress
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

private class SealedMarksSession(
    private val stream: LiveControlStream,
    private val keys: ExchangeClipboardKeys,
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
            val answer = ask(ExchangeMarksEnvelopes.listEnvelope(cursor), ExchangeMarksEnvelopes.TYPE_MARKS_CHANGES)
            page = ExchangeMarksEnvelopes.parseChanges(answer)
                ?: throw DeviceExchangeWireException("marks_changes misses a member")
            val last = page.records.maxOfOrNull { it.revision }
            if (page.more && (last == null || last <= cursor)) {
                throw DeviceExchangeWireException("marks_changes did not continue the listing")
            }
            records += page.records
            cursor = last ?: cursor
        } while (page.more)
        return MarksChanges(page.marksRevision, page.now, records, more = false)
    }

    override suspend fun put(part: Int, document: ByteArray): Long {
        val payload = JsonParser.parseString(document.toString(Charsets.UTF_8)).asJsonObject
        val context = E2eSealedBox.streamMarksContext(deviceId, part)
        return store(ExchangeMarksEnvelopes.putEnvelope(part, E2eSealedBox.seal(payload, context, self, addressees)))
    }

    override suspend fun delete(part: Int): Long = store(ExchangeMarksEnvelopes.putEnvelope(part, sealed = null))

    override fun open(record: MarksRecord): ByteArray? {
        val context = E2eSealedBox.streamMarksContext(record.deviceId, record.part)
        val opened = record.sealed?.let { E2eSealedBox.open(it, context, self, ::trusts) }
        val payload = (opened as? E2eOpenResult.Opened)?.takeIf { it.from == record.deviceId }?.payload
        if (payload == null) Timber.w("Exchange marks: a record did not open")
        return payload?.toString()?.toByteArray(Charsets.UTF_8)
    }

    private suspend fun store(envelope: DeviceExchangeEnvelope): Long =
        ExchangeMarksEnvelopes.parseStored(ask(envelope, ExchangeMarksEnvelopes.TYPE_MARKS_STORED))
            ?: throw DeviceExchangeWireException("marks_stored misses its revision")

    private suspend fun ask(envelope: DeviceExchangeEnvelope, expected: String): DeviceExchangeEnvelope {
        val answers = setOf(expected, DeviceExchangeEnvelope.TYPE_REFUSED)
        val answer = try {
            stream.request(envelope, answers)
        } catch (e: DeviceExchangeWireException) {
            unexpectedAnswer(envelope, expected, e)
        }
        val refusal = answer.takeIf { it.type == DeviceExchangeEnvelope.TYPE_REFUSED }
            ?.let { it.string(DeviceExchangeEnvelope.KEY_REASON) ?: DeviceExchangeAccountClient.REASON_UNKNOWN }
        if (refusal != null) throw DeviceExchangeRefusedException(refusal)
        return answer.takeIf { it.type == expected } ?: unexpectedAnswer(envelope, expected)
    }

    private fun unexpectedAnswer(
        envelope: DeviceExchangeEnvelope,
        expected: String,
        cause: Throwable? = null,
    ): Nothing = throw DeviceExchangeWireException("${envelope.type} was not answered with $expected", cause)

    // This device is a recipient of its own boxes, and its own key is never in the peer trust map.
    private fun trusts(from: String, fromKey: ByteArray): Boolean = if (from == self.deviceId) {
        E2eBytes.constantTimeEquals(fromKey, self.key.pair.publicKey)
    } else {
        keys.trusts(from, fromKey)
    }
}

/**
 * The client side of the marks store, in the shape of [DeviceExchangeNotesClient]: reuses an existing live
 * control stream when available and opens its own authenticated stream otherwise. It blocks on the network and
 * belongs on an IO dispatcher.
 */
@Singleton
class DeviceExchangeMarksClient internal constructor(
    private val accounts: DeviceExchangeAccountClient,
    private val liveControl: ExchangeLiveControlAccess = ExchangeLiveControlAccess.NONE,
) {

    @Inject
    constructor(
        accounts: DeviceExchangeAccountClient,
        liveControl: ExchangeLiveControlRouter,
    ) : this(
        accounts = accounts,
        liveControl = liveControl as ExchangeLiveControlAccess,
    )

    /**
     * Runs [block] on the live control stream of [entry] when one is active, or on a standalone stream otherwise;
     * the result is null, with no marks frame sent, when the server does not carry the marks, the account is a
     * guest's or this device has no key on it (rules 30 and 36).
     */
    suspend fun <T : Any> withSession(
        entry: DeviceExchangeAccountEntry,
        keySource: ExchangeClipboardKeySource,
        block: suspend (ExchangeMarksSession) -> T,
    ): ExchangeClipboardAnswer<T?> = when (val control = liveControl.lookup(entry.identity)) {
        is LiveControlLookup.Live -> runWithStream(control.stream, keySource, block)
        LiveControlLookup.Connecting ->
            throw IOException("exchange control stream is connecting; deferring marks sync")
        LiveControlLookup.None -> {
            val session = accounts.openAuthenticated(entry)
            session.use {
                coroutineScope {
                    val closeOnCancel = launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            session.close()
                        }
                    }
                    val answer = runWithStream(StandaloneLiveControlStream(session), keySource, block)
                    closeOnCancel.cancel()
                    answer
                }
            }
        }
    }

    private suspend fun <T : Any> runWithStream(
        stream: LiveControlStream,
        keySource: ExchangeClipboardKeySource,
        block: suspend (ExchangeMarksSession) -> T,
    ): ExchangeClipboardAnswer<T?> {
        val welcome = stream.welcome
        val isOffered = DeviceExchangeAccountEntry.FEATURE_STREAM_MARKS in welcome.features &&
            DeviceExchangeAccountEntry.FEATURE_SEALED in welcome.features &&
            welcome.accountKind != DeviceExchangeAccountEntry.ACCOUNT_KIND_GUEST
        val result = if (isOffered) marksSession(stream, keySource)?.let { block(it) } else null
        return ExchangeClipboardAnswer(welcome, result)
    }

    // Every listed device goes to the key source, so its trust bookkeeping sees the whole account; only the devices
    // holding the role become recipients (rule 33), with this device itself first.
    private suspend fun marksSession(
        stream: LiveControlStream,
        source: ExchangeClipboardKeySource,
    ): ExchangeMarksSession? {
        val directory = stream.request(DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_LIST), DIRECTORY_ANSWERS)
            .takeIf { it.type == DeviceExchangeEnvelope.TYPE_DIRECTORY }
            ?.let(DeviceExchangeDirectory::from)
        val keys = directory?.let { source.keysFor(it.devices) }
        val holders = directory?.devices.orEmpty()
            .filter { DeviceExchangeEnrollment.ROLE_STREAM_MARKS in it.roles }
            .mapTo(HashSet()) { it.deviceId }
        return keys?.self?.let { self ->
            val peers = keys.recipients.filter { it.deviceId in holders && it.deviceId != self.deviceId }
            val addressees = listOf(E2eRecipient(self.deviceId, self.key.pair.publicKey)) +
                peers.take(E2eSealedBox.MAX_RECIPIENTS - 1)
            SealedMarksSession(stream, keys, self, addressees)
        }
    }

    private companion object {
        val DIRECTORY_ANSWERS = setOf(DeviceExchangeEnvelope.TYPE_DIRECTORY, DeviceExchangeEnvelope.TYPE_REFUSED)
    }
}
