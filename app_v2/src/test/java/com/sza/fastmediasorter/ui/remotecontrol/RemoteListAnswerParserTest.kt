package com.sza.fastmediasorter.ui.remotecontrol

import com.google.gson.JsonParser
import com.sza.fastmediasorter.domain.remotecontrol.RemoteArgKind
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTargetArg
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTargetVerb
import com.sza.fastmediasorter.ui.remotecontrol.helpers.RemoteListAnswerParser
import org.junit.Assert.assertEquals
import org.junit.Test

class RemoteListAnswerParserTest {

    @Test
    fun `parses broadcast, share, and schedule rows and builds typed row action args`() {
        val broadcasts = JsonParser.parseString(
            """{"broadcasts":[{"id":"live-1","title":"Kitchen radio","mode":"audio"}]}""",
        ).asJsonObject
        val bRows = RemoteListAnswerParser.parseRows("broadcast list", broadcasts)
        assertEquals(1, bRows.size)
        assertEquals("Kitchen radio - audio", bRows.single().label)

        val shares = JsonParser.parseString(
            """{"shares":[{"name":"Photos 2026","uri":"content://tree/1"}]}""",
        ).asJsonObject
        val sRows = RemoteListAnswerParser.parseRows("share list", shares)
        assertEquals("Photos 2026", sRows.single().actionTarget)

        val schedules = JsonParser.parseString(
            """{"schedules":[{"id":42,"type":"copy","source":"Phone","target":"NAS","startTime":"02:00"}]}""",
        ).asJsonObject
        val schRows = RemoteListAnswerParser.parseRows("schedule list", schedules)
        assertEquals(42L, schRows.single().numericId)
        assertEquals("copy - Phone -> NAS - 02:00", schRows.single().label)

        val runVerb = RemoteTargetVerb(
            name = "schedule run",
            summary = "Run",
            risk = "writes-user-data",
            args = listOf(RemoteTargetArg("id", RemoteTargetArg.KIND_INT, required = true, null, emptyList(), "")),
            timeoutMs = 5_000L,
        )
        val args = RemoteListAnswerParser.buildRowActionArgs(runVerb, schRows.single())
        assertEquals(42L, args.get("id").asLong)
    }

    @Test
    fun `parses Windows share list with folder, state, and writable fields`() {
        val shares = JsonParser.parseString(
            """{"shares":[{"folder":"D:\\ExchangeLab\\share\\docs","state":"serving","writable":true}]}""",
        ).asJsonObject
        val rows = RemoteListAnswerParser.parseRows("share list", shares)
        assertEquals(1, rows.size)
        val row = rows.single()
        assertEquals("D:\\ExchangeLab\\share\\docs - serving", row.label)
        assertEquals("D:\\ExchangeLab\\share\\docs", row.actionTarget)

        val removeVerb = RemoteTargetVerb(
            name = "share remove",
            summary = "Remove",
            risk = "writes-user-data",
            args = listOf(RemoteTargetArg("name", RemoteArgKind.STRING.wire, required = true, null, emptyList(), "")),
            timeoutMs = 5_000L,
        )
        val args = RemoteListAnswerParser.buildRowActionArgs(removeVerb, row)
        assertEquals("D:\\ExchangeLab\\share\\docs", args.get("name").asString)
    }

    @Test
    fun `share row without name, folder, or uri has blank action target`() {
        val shares = JsonParser.parseString(
            """{"shares":[{"state":"serving","writable":true}]}""",
        ).asJsonObject
        val rows = RemoteListAnswerParser.parseRows("share list", shares)
        assertEquals(1, rows.size)
        assertEquals("", rows.single().actionTarget)
    }
}
