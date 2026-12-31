package com.sza.fastmediasorter.domain.remoteschedule

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sza.fastmediasorter.domain.model.FileTypeFlags
import com.sza.fastmediasorter.domain.model.ScheduledOpType
import com.sza.fastmediasorter.domain.model.TimeFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Strict parser and bounded response encoder checks for `DEVICE-EXCHANGE` 1.15 items `FR`, `FS`, `F8-04`. */
class RemoteScheduleResponderCodecTest {

    @Test
    fun `all six valid verbs parse cleanly`() {
        val placesRes = RemoteScheduleResponderCodec.parseRequest(json("""{"v":1,"verb":"places"}"""))
        assertTrue(placesRes is ScheduleParseResult.Valid)
        val listRes = RemoteScheduleResponderCodec.parseRequest(json("""{"v":1,"verb":"list"}"""))
        assertTrue(listRes is ScheduleParseResult.Valid)
        val deleteRes = RemoteScheduleResponderCodec.parseRequest(
            json("""{"v":1,"verb":"delete","operationId":"42"}"""),
        )
        assertTrue(deleteRes is ScheduleParseResult.Valid)
        val runRes = RemoteScheduleResponderCodec.parseRequest(
            json("""{"v":1,"verb":"run","operationId":"42"}"""),
        )
        assertTrue(runRes is ScheduleParseResult.Valid)
        val hist = RemoteScheduleResponderCodec.parseRequest(
            json("""{"v":1,"verb":"history","operationId":"42","limit":10}"""),
        ) as ScheduleParseResult.Valid
        assertEquals(10, (hist.request as ParsedScheduleRequest.History).limit)

        val save = RemoteScheduleResponderCodec.parseRequest(
            json(
                """{
                    "v":1,
                    "verb":"save",
                    "definition":{
                        "action":"copy",
                        "source":{"deviceId":"dev1","resourceId":"res1","path":""},
                        "destination":{"deviceId":"dev2","resourceId":"res2"},
                        "fileTypes":["images","video"],
                        "timeFilter":"since-last-run",
                        "conditions":{"nameMask":"*.jpg"},
                        "at":{"hour":2,"minute":30},
                        "intervalMinutes":60,
                        "conflict":"overwrite"
                    }
                }""",
            ),
        ) as ScheduleParseResult.Valid
        val parsed = (save.request as ParsedScheduleRequest.Save).definition
        assertEquals(ScheduledOpType.COPY, parsed.action)
        assertEquals(FileTypeFlags.IMAGES or FileTypeFlags.VIDEO, parsed.fileTypeMask)
        assertEquals(TimeFilter.SINCE_LAST, parsed.timeFilter)
        assertEquals(true, parsed.overwrite)
    }

    @Test
    fun `F8-04 unsupported features are refused naming exact member`() {
        val cases = listOf(
            "definition.conflict" to """{"conflict":"keep-both"}""",
            "definition.deleteOriginalsAfterVerify" to """{"action":"archive","deleteOriginalsAfterVerify":true}""",
            "definition.action" to """{"action":"backup"}""",
            "definition.conditions.excludeMask" to """{"conditions":{"excludeMask":"*.tmp"}}""",
            "definition.conditions.includeHidden" to """{"conditions":{"includeHidden":true}}""",
            "definition.keepCount" to """{"keepCount":5}""",
            "definition.sealed" to """{"sealed":true}""",
            "definition.mysteryField" to """{"mysteryField":123}""",
            "definition.conditions.mysteryCond" to """{"conditions":{"mysteryCond":"x"}}""",
            "definition.source.mysteryLoc" to
                """{"source":{"deviceId":"d1","resourceId":"r1","mysteryLoc":true}}""",
            "definition.source.path" to
                """{"source":{"deviceId":"d1","resourceId":"r1","path":"Photos/2026"}}""",
        )
        for ((expectedMember, defJson) in cases) {
            val payload = json("""{"v":1,"verb":"save","operationId":"7","definition":$defJson}""")
            val result = RemoteScheduleResponderCodec.parseRequest(payload) as ScheduleParseResult.Refused
            assertEquals("Failed for $expectedMember", RemoteScheduleResponderCodec.REASON_UNSUPPORTED, result.reason)
            assertEquals(expectedMember, result.member)
        }
    }

    @Test
    fun `invalid payloads fail with invalid-payload and member`() {
        val tooShortInterval = RemoteScheduleResponderCodec.parseRequest(
            json("""{"v":1,"verb":"save","operationId":"1","definition":{"intervalMinutes":5}}"""),
        ) as ScheduleParseResult.Refused
        assertEquals(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, tooShortInterval.reason)
        assertEquals("definition.intervalMinutes", tooShortInterval.member)

        val destOnDelete = RemoteScheduleResponderCodec.parseRequest(
            json(
                """{
                    "v":1,"verb":"save",
                    "definition":{
                        "action":"delete",
                        "source":{"deviceId":"d1","resourceId":"r1"},
                        "destination":{"deviceId":"d2","resourceId":"r2"},
                        "at":{"hour":1,"minute":0},
                        "intervalMinutes":60
                    }
                }""",
            ),
        ) as ScheduleParseResult.Refused
        assertEquals(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, destOnDelete.reason)
        assertEquals("definition.destination", destOnDelete.member)

        val localDisplay = RemoteScheduleResponderCodec.parseRequest(
            json("""{"v":1,"verb":"save","operationId":"1","definition":{"source":{"kind":"local","label":"SD"}}}"""),
        ) as ScheduleParseResult.Refused
        assertEquals(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, localDisplay.reason)
        assertEquals("definition.source.kind", localDisplay.member)

        val contradictory = RemoteScheduleResponderCodec.parseRequest(
            json(
                """{"v":1,"verb":"save","operationId":"1",
                    "definition":{"conditions":{"minAgeHours":10,"maxAgeHours":5}}}""",
            ),
        ) as ScheduleParseResult.Refused
        assertEquals(RemoteScheduleResponderCodec.REASON_INVALID_PAYLOAD, contradictory.reason)
        assertEquals("definition.conditions", contradictory.member)
    }

    @Test
    fun `places and list responses cap counts and byte size with truncated flag`() {
        val places = (1..210).map { i -> RemoteSchedulePlace("d$i", "r$i", "Place $i", false) }
        val encodedPlaces = RemoteScheduleResponderCodec.encodePlacesOk(places)
        assertTrue(encodedPlaces.get("truncated").asBoolean)
        assertEquals(RemoteScheduleResponderCodec.MAX_PLACES, encodedPlaces.getAsJsonArray("places").size())
        assertTrue(RemoteScheduleResponderCodec.fitsSizeLimit(encodedPlaces))

        val hugePlaces = (1..20).map { i -> RemoteSchedulePlace("d$i", "r$i", "X".repeat(5_000), false) }
        val trimmedPlaces = RemoteScheduleResponderCodec.encodePlacesOk(hugePlaces)
        assertTrue(trimmedPlaces.get("truncated").asBoolean)
        assertTrue(RemoteScheduleResponderCodec.fitsSizeLimit(trimmedPlaces))
        assertTrue(trimmedPlaces.getAsJsonArray("places").size() < 20)

        val ops = (1..105).map { i ->
            RemoteScheduleOperation(
                operationId = i.toString(),
                definition = RemoteScheduleDefinition(
                    action = RemoteScheduleAction.COPY,
                    source = RemoteScheduleLocation.Resource("d1", "r1"),
                    destination = RemoteScheduleLocation.Resource("d2", "r2"),
                    at = RemoteScheduleTimeOfDay(2, 0),
                    intervalMinutes = 60,
                ),
                state = RemoteScheduleState(),
            )
        }
        val encodedOps = RemoteScheduleResponderCodec.encodeListOk(ops)
        assertTrue(encodedOps.get("truncated").asBoolean)
        assertEquals(RemoteScheduleResponderCodec.MAX_OPERATIONS, encodedOps.getAsJsonArray("operations").size())
        assertFalse(RemoteScheduleResponderCodec.encodePlacesOk(places.take(3)).get("truncated").asBoolean)
    }

    @Test
    fun `encodes haltReason and run reason only when present`() {
        val opWithReason = RemoteScheduleOperation(
            operationId = "1",
            definition = RemoteScheduleDefinition(
                action = RemoteScheduleAction.COPY,
                source = RemoteScheduleLocation.Resource("d1", "r1"),
                destination = RemoteScheduleLocation.Resource("d2", "r2"),
                at = RemoteScheduleTimeOfDay(2, 0),
                intervalMinutes = 60,
            ),
            state = RemoteScheduleState(
                halt = RemoteScheduleHalt.STOPPED,
                haltReason = RemoteScheduleReason.SOURCE_UNREACHABLE,
            ),
        )
        val opWithoutReason = opWithReason.copy(
            operationId = "2",
            state = RemoteScheduleState(halt = RemoteScheduleHalt.NONE, haltReason = null),
        )
        val listJson = RemoteScheduleResponderCodec.encodeListOk(listOf(opWithReason, opWithoutReason))
        val opsArr = listJson.getAsJsonArray("operations")
        val state0 = opsArr[0].asJsonObject.getAsJsonObject("state")
        val state1 = opsArr[1].asJsonObject.getAsJsonObject("state")
        assertEquals("source-unreachable", state0.get("haltReason").asString)
        assertFalse(state1.has("haltReason"))

        val historyJson = RemoteScheduleResponderCodec.encodeHistoryOk(
            runs = listOf(
                RemoteScheduleRun(
                    startedAt = "2026-12-28T02:00:00Z",
                    finishedAt = "2026-12-28T02:00:01Z",
                    trigger = RemoteScheduleTrigger.RUN_NOW,
                    outcome = RemoteScheduleRunOutcome.REFUSED,
                    files = 0,
                    failed = 0,
                    reason = RemoteScheduleReason.PIN_REQUIRED,
                ),
                RemoteScheduleRun(
                    startedAt = "2026-12-28T01:00:00Z",
                    finishedAt = "2026-12-28T01:00:01Z",
                    trigger = RemoteScheduleTrigger.SCHEDULE,
                    outcome = RemoteScheduleRunOutcome.OK,
                    files = 2,
                    failed = 0,
                    reason = null,
                ),
            ),
            hasMore = false,
        )
        val runsArr = historyJson.getAsJsonArray("runs")
        assertEquals("pin-required", runsArr[0].asJsonObject.get("reason").asString)
        assertFalse(runsArr[1].asJsonObject.has("reason"))
    }

    private fun json(raw: String): JsonObject = JsonParser.parseString(raw).asJsonObject
}
