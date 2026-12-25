package com.sza.fastmediasorter.data.remote.exchange

import com.google.gson.JsonObject
import com.sza.fastmediasorter.domain.streams.marks.ExchangeMarksWire
import com.sza.fastmediasorter.domain.streams.marks.MarksChanges

/** The phone's envelopes around the members of [ExchangeMarksWire]. */
object ExchangeMarksEnvelopes {

    const val TYPE_MARKS_LIST = ExchangeMarksWire.TYPE_MARKS_LIST
    const val TYPE_MARKS_CHANGES = ExchangeMarksWire.TYPE_MARKS_CHANGES
    const val TYPE_MARKS_PUT = ExchangeMarksWire.TYPE_MARKS_PUT
    const val TYPE_MARKS_STORED = ExchangeMarksWire.TYPE_MARKS_STORED
    const val TYPE_MARKS_CHANGED = ExchangeMarksWire.TYPE_MARKS_CHANGED

    fun listEnvelope(since: Long): DeviceExchangeEnvelope =
        DeviceExchangeEnvelope.of(TYPE_MARKS_LIST) { ExchangeMarksWire.addListMembers(this, since) }

    /** Stores [sealed] under [part], or deletes what this device has there when it is null. */
    fun putEnvelope(part: Int, sealed: JsonObject?): DeviceExchangeEnvelope =
        DeviceExchangeEnvelope.of(TYPE_MARKS_PUT) { ExchangeMarksWire.addPutMembers(this, part, sealed) }

    /** Null when the answer misses what the listing cannot go on without. */
    fun parseChanges(envelope: DeviceExchangeEnvelope): MarksChanges? =
        envelope.takeIf { it.type == TYPE_MARKS_CHANGES }?.let { ExchangeMarksWire.changesOf(it.members) }

    /** The revision a put or a delete took; null for any other envelope. */
    fun parseStored(envelope: DeviceExchangeEnvelope): Long? =
        envelope.takeIf { it.type == TYPE_MARKS_STORED }?.let { ExchangeMarksWire.storedOf(it.members) }

    /** The revision of an unasked `marks_changed`; null for any other envelope. */
    fun parseChanged(envelope: DeviceExchangeEnvelope): Long? =
        envelope.takeIf { it.type == TYPE_MARKS_CHANGED }?.let { ExchangeMarksWire.changedOf(it.members) }
}
