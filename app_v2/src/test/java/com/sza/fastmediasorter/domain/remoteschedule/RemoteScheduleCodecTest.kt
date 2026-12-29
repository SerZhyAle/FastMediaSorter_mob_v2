package com.sza.fastmediasorter.domain.remoteschedule

import com.google.gson.JsonParser
import com.sza.fastmediasorter.ui.scheduledops.RemoteScheduleReasonText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteScheduleCodecTest {

    @Test
    fun `simple verbs encode version 1 and exact verb name`() {
        val places = RemoteScheduleCodec.encodePlacesRequest()
        assertEquals(1, places.get("v").asInt)
        assertEquals("places", places.get("verb").asString)

        val list = RemoteScheduleCodec.encodeListRequest()
        assertEquals("list", list.get("verb").asString)

        val del = RemoteScheduleCodec.encodeDeleteRequest(OP_ID)
        assertEquals("delete", del.get("verb").asString)
        assertEquals(OP_ID, del.get("operationId").asString)

        val run = RemoteScheduleCodec.encodeRunRequest(OP_ID)
        assertEquals("run", run.get("verb").asString)
        assertEquals(OP_ID, run.get("operationId").asString)

        val hist = RemoteScheduleCodec.encodeHistoryRequest(OP_ID, HISTORY_LIMIT)
        assertEquals("history", hist.get("verb").asString)
        assertEquals(OP_ID, hist.get("operationId").asString)
        assertEquals(HISTORY_LIMIT, hist.get("limit").asInt)
    }

    @Test
    fun `create request encodes required fields and never emits sealed`() {
        val req = RemoteScheduleCodec.encodeCreateRequest(sampleCopyDefinition())
        assertEquals("save", req.get("verb").asString)
        val def = req.getAsJsonObject("definition")
        assertFalse(def.has("sealed"))
        assertEquals("copy", def.get("action").asString)
        assertEquals(START_HOUR, def.getAsJsonObject("at").get("hour").asInt)
        assertEquals(INTERVAL_DAY, def.get("intervalMinutes").asInt)
        assertEquals("skip", def.get("conflict").asString)
    }

    @Test
    fun `update request emits only changed members and replaces source whole`() {
        val original = sampleCopyDefinition()
        val edited = original.copy(
            source = RemoteScheduleLocation.Resource(DEV_PC, RES_SRC, "2026"),
            intervalMinutes = INTERVAL_30,
        )
        val req = RemoteScheduleCodec.encodeUpdateRequest(OP_ID, original, edited)
        assertEquals(OP_ID, req.get("operationId").asString)
        val patch = req.getAsJsonObject("definition")
        assertFalse(patch.has("sealed"))
        assertFalse(patch.has("action"))
        assertFalse(patch.has("destination"))
        assertFalse(patch.has("at"))
        assertTrue(patch.has("source"))
        assertEquals("2026", patch.getAsJsonObject("source").get("path").asString)
        assertEquals(INTERVAL_30, patch.get("intervalMinutes").asInt)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `update rejects definition edits on sealed backup`() {
        val sealedBackup = sampleCopyDefinition().copy(
            action = RemoteScheduleAction.BACKUP,
            keepCount = KEEP_FIVE,
            sealed = true,
        )
        RemoteScheduleCodec.encodeUpdateRequest(
            OP_ID,
            sealedBackup,
            sealedBackup.copy(intervalMinutes = INTERVAL_30),
        )
    }

    @Test
    fun `toggle enabled request works for sealed backup`() {
        val sealedBackup = sampleCopyDefinition().copy(
            action = RemoteScheduleAction.BACKUP,
            keepCount = KEEP_FIVE,
            sealed = true,
        )
        val req = RemoteScheduleCodec.encodeUpdateRequest(OP_ID, sealedBackup, sealedBackup.copy(enabled = false))
        val patch = req.getAsJsonObject("definition")
        assertEquals(1, patch.size())
        assertFalse(patch.get("enabled").asBoolean)
        assertFalse(patch.has("sealed"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `interval under 15 minutes is rejected`() {
        RemoteScheduleCodec.encodeCreateRequest(sampleCopyDefinition().copy(intervalMinutes = INVALID_INTERVAL))
    }

    @Test
    fun `relative path validator rejects leading slash and traversal`() {
        assertTrue(RemoteScheduleCodec.isValidRelativePath(""))
        assertTrue(RemoteScheduleCodec.isValidRelativePath("Photos/2026"))
        assertFalse(RemoteScheduleCodec.isValidRelativePath("/Photos"))
        assertFalse(RemoteScheduleCodec.isValidRelativePath("Photos/"))
        assertFalse(RemoteScheduleCodec.isValidRelativePath("../Secret"))
        assertFalse(RemoteScheduleCodec.isValidRelativePath("Photos/./2026"))
    }

    @Test
    fun `fitsSizeLimit enforces 65536 byte utf8 ceiling`() {
        val small = RemoteScheduleCodec.encodeListRequest()
        assertTrue(RemoteScheduleCodec.fitsSizeLimit(small))

        val huge = RemoteScheduleCodec.encodeListRequest().apply {
            addProperty("pad", "x".repeat(RemoteScheduleCodec.MAX_CLEAR_PAYLOAD_BYTES))
        }
        assertFalse(RemoteScheduleCodec.fitsSizeLimit(huge))
    }

    @Test
    fun `decodes places list history and refused responses`() {
        val placesJson = JsonParser.parseString(
            """{"v":1,"outcome":"ok","places":[
                {"deviceId":"pc-1","resourceId":"r1","name":"Camera","readOnly":true}
            ],"truncated":false}""",
        ).asJsonObject
        val places = RemoteScheduleCodec.decodePlacesResponse(placesJson) as RemoteScheduleOutcome.Ok
        assertEquals(1, places.value.places.size)
        assertTrue(places.value.places.first().readOnly)

        val listJson = JsonParser.parseString(
            """{"v":1,"outcome":"ok","truncated":true,"operations":[{
                "operationId":"op-9",
                "definition":{
                    "action":"backup","enabled":true,
                    "source":{"kind":"local","label":"C:\\Photos"},
                    "destination":{"deviceId":"pc-1","resourceId":"r2","path":"Backups"},
                    "at":{"hour":2,"minute":0},"intervalMinutes":1440,"keepCount":5,"sealed":true
                },
                "state":{"lastOutcome":"ok","lastFileCount":12,"lastFailedCount":0,"running":false,"halt":"none"}
            }]}""",
        ).asJsonObject
        val list = RemoteScheduleCodec.decodeListResponse(listJson) as RemoteScheduleOutcome.Ok
        assertTrue(list.value.truncated)
        val op = list.value.operations.single()
        assertTrue(op.definition.sealed)
        assertTrue(op.definition.source is RemoteScheduleLocation.LocalDisplay)
        assertEquals(KEEP_FIVE, op.definition.keepCount)

        val historyJson = JsonParser.parseString(
            """{"v":1,"outcome":"ok","truncated":true,"runs":[
                {"startedAt":"2026-12-16T02:00:00Z","finishedAt":"2026-12-16T02:01:00Z",
                 "trigger":"run-now","outcome":"ok","files":42,"failed":1}
            ]}""",
        ).asJsonObject
        val history = RemoteScheduleCodec.decodeHistoryResponse(historyJson) as RemoteScheduleOutcome.Ok
        assertTrue(history.value.truncated)
        assertEquals(RemoteScheduleTrigger.RUN_NOW, history.value.runs.single().trigger)
        assertEquals(FILES_COUNT, history.value.runs.single().files)

        val refusedJson = JsonParser.parseString(
            """{"v":1,"outcome":"refused","reason":"invalid-payload","member":"definition.destination"}""",
        ).asJsonObject
        val refused = RemoteScheduleCodec.decodeSaveResponse(refusedJson) as RemoteScheduleOutcome.DeviceRefused
        assertEquals("invalid-payload", refused.reason)
        assertEquals("definition.destination", refused.member)
        assertNull(RemoteScheduleCodec.parseIsoEpochMillis("not-a-date"))
    }

    @Test
    fun `decodes haltReason and run reason and degrades unknown tokens to null`() {
        val listJson = JsonParser.parseString(
            """{"v":1,"outcome":"ok","truncated":false,"operations":[
                {"operationId":"op-1","definition":{"action":"delete","enabled":false,
                  "source":{"deviceId":"pc-1","resourceId":"r1","path":""},
                  "at":{"hour":1,"minute":0},"intervalMinutes":60},
                 "state":{"lastOutcome":"refused","halt":"stopped","haltReason":"source-unreachable"}},
                {"operationId":"op-2","definition":{"action":"delete","enabled":false,
                  "source":{"deviceId":"pc-1","resourceId":"r1","path":""},
                  "at":{"hour":1,"minute":0},"intervalMinutes":60},
                 "state":{"lastOutcome":"refused","halt":"stopped","haltReason":"future-token"}},
                {"operationId":"op-3","definition":{"action":"delete","enabled":true,
                  "source":{"deviceId":"pc-1","resourceId":"r1","path":""},
                  "at":{"hour":1,"minute":0},"intervalMinutes":60},
                 "state":{"lastOutcome":"ok","halt":"none"}}
            ]}""",
        ).asJsonObject
        val ops = (RemoteScheduleCodec.decodeListResponse(listJson) as RemoteScheduleOutcome.Ok).value.operations
        assertEquals(RemoteScheduleReason.SOURCE_UNREACHABLE, ops[0].state.haltReason)
        assertNull(ops[1].state.haltReason)
        assertNull(ops[2].state.haltReason)

        val historyJson = JsonParser.parseString(
            """{"v":1,"outcome":"ok","truncated":false,"runs":[
                {"startedAt":"2026-12-28T02:00:00Z","finishedAt":"2026-12-28T02:00:05Z",
                 "trigger":"run-now","outcome":"refused","files":0,"failed":0,"reason":"source-missing"},
                {"startedAt":"2026-12-28T01:00:00Z","finishedAt":"2026-12-28T01:00:05Z",
                 "trigger":"schedule","outcome":"failed","files":0,"failed":1,"reason":"future-unknown"},
                {"startedAt":"2026-12-28T00:00:00Z","finishedAt":"2026-12-28T00:00:05Z",
                 "trigger":"schedule","outcome":"ok","files":3,"failed":0}
            ]}""",
        ).asJsonObject
        val runs = (RemoteScheduleCodec.decodeHistoryResponse(historyJson) as RemoteScheduleOutcome.Ok).value.runs
        assertEquals(RemoteScheduleReason.SOURCE_MISSING, runs[0].reason)
        assertNull(runs[1].reason)
        assertNull(runs[2].reason)

        val mappedIds = RemoteScheduleReason.entries.map { reason ->
            assertEquals(reason, RemoteScheduleReason.fromWire(reason.wire))
            RemoteScheduleReasonText.of(reason)
        }
        assertEquals(RemoteScheduleReason.entries.size, mappedIds.toSet().size)
        assertTrue(mappedIds.all { it != 0 })
    }

    private fun sampleCopyDefinition() = RemoteScheduleDefinition(
        name = "Nightly",
        enabled = true,
        action = RemoteScheduleAction.COPY,
        source = RemoteScheduleLocation.Resource(DEV_PC, RES_SRC, ""),
        destination = RemoteScheduleLocation.Resource(DEV_PC, RES_DST, "Archive"),
        at = RemoteScheduleTimeOfDay(START_HOUR, 0),
        intervalMinutes = INTERVAL_DAY,
        conflict = RemoteScheduleConflict.SKIP,
    )

    private companion object {
        const val OP_ID = "op-1"
        const val DEV_PC = "dev-pc"
        const val RES_SRC = "res-src"
        const val RES_DST = "res-dst"
        const val START_HOUR = 2
        const val INTERVAL_DAY = 1_440
        const val INTERVAL_30 = 30
        const val INVALID_INTERVAL = 10
        const val HISTORY_LIMIT = 50
        const val KEEP_FIVE = 5
        const val FILES_COUNT = 42
    }
}
