package com.sza.fastmediasorter.data.remote.exchange

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every frame of the catalog suite `server.json` is written, and every answer read, as section 8 says. */
class ExchangeMarksVectorsTest {

    private val steps = requireNotNull(javaClass.getResource("/stream-marks/sza-stream-marks-v1/server.json"))
        .readText().let { JsonParser.parseString(it).asJsonObject.getAsJsonArray("steps") }
        .map { it.asJsonObject }

    @Test
    fun theFramesOfADeviceAreWrittenAsTheSuiteSendsThem() {
        val answered = steps.filter { !it.get("closed").asBoolean }.map { it.getAsJsonObject("send") }

        answered.forEach { sent ->
            val written = if (sent.get("type").asString == ExchangeMarksEnvelopes.TYPE_MARKS_LIST) {
                ExchangeMarksEnvelopes.listEnvelope(sent.get("since").asLong)
            } else {
                ExchangeMarksEnvelopes.putEnvelope(sent.get("part").asInt, sent.getAsJsonObject("sealed"))
            }
            assertEquals(sent.get("type").asString, written.type)
            assertEquals(ownMembers(sent), ownMembers(written.members))
        }
        assertTrue(answered.isNotEmpty())
    }

    @Test
    fun theAnswersAndTheUnaskedFrameAreRead() {
        val answers = steps.mapNotNull { it.get("answer")?.takeIf { answer -> answer.isJsonObject }?.asJsonObject }
        answers.forEach { answer ->
            val envelope = envelopeOf(answer)
            when (envelope.type) {
                ExchangeMarksEnvelopes.TYPE_MARKS_CHANGES -> {
                    val changes = requireNotNull(ExchangeMarksEnvelopes.parseChanges(envelope))
                    val records = answer.getAsJsonArray("records").map { it.asJsonObject }
                    assertEquals(answer.get("marksRevision").asLong, changes.marksRevision)
                    assertEquals(answer.get("now").asLong, changes.now)
                    assertEquals(answer.get("more").asBoolean, changes.more)
                    assertEquals(records.map { it.get("revision").asLong }, changes.records.map { it.revision })
                    assertEquals(records.map { it.get("deviceId").asString }, changes.records.map { it.deviceId })
                    assertEquals(records.map { it.getAsJsonObject("sealed") }, changes.records.map { it.sealed })
                }
                ExchangeMarksEnvelopes.TYPE_MARKS_STORED ->
                    assertEquals(answer.get("revision").asLong, ExchangeMarksEnvelopes.parseStored(envelope))
                else -> assertEquals(DeviceExchangeEnvelope.TYPE_REFUSED, envelope.type)
            }
        }
        val told = steps.map { it.getAsJsonObject("told").get("frame") }.filter { it.isJsonObject }
        told.forEach { assertNotNull(ExchangeMarksEnvelopes.parseChanged(envelopeOf(it.asJsonObject))) }
        assertTrue(told.isNotEmpty())
    }

    private fun envelopeOf(json: JsonObject) = DeviceExchangeEnvelope.of(json.get("type").asString) {
        json.entrySet().forEach { (name, value) -> add(name, value) }
    }

    private fun ownMembers(json: JsonObject) =
        json.entrySet().filter { it.key != "type" && it.key != "schemaVersion" }.associate { it.key to it.value }
}
