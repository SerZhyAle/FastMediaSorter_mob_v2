package com.sza.fastmediasorter.domain.remotecontrol.verbs

import android.content.Context
import com.google.gson.JsonObject
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.broadcast.BroadcastSourceController
import com.sza.fastmediasorter.broadcast.BroadcastState
import com.sza.fastmediasorter.data.remote.exchange.ExchangeReceiverControlStreams
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager
import com.sza.fastmediasorter.data.repository.DeviceExchangeAccountRepository
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.ScheduledOpType
import com.sza.fastmediasorter.domain.model.ScheduledOperation
import com.sza.fastmediasorter.domain.model.SftpExchangeConfig
import com.sza.fastmediasorter.domain.model.SftpServerState
import com.sza.fastmediasorter.domain.model.TimeFilter
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteConfirm
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControlRepository
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.ScheduledOperationRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.repository.SftpServerRepository
import com.sza.fastmediasorter.domain.usecase.DeleteScheduledOperationUseCase
import com.sza.fastmediasorter.domain.usecase.UpsertScheduledOperationUseCase
import com.sza.fastmediasorter.worker.WorkManagerScheduler
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExchangeRemoteVerbsTest {

    @Test
    fun `exchange status reports live tunnel connection and active functions`() = runTest {
        val entry = DeviceExchangeAccountEntry("ex.local", 9443, "alice", "dev-1", null, outgoing = true)
        val accounts = mockk<DeviceExchangeAccountRepository> {
            every { entries } returns flowOf(listOf(entry))
        }
        val tunnel = mockk<SftpServerTunnelManager> {
            every { liveEntry } returns entry
            every { liveConnectedSinceMillis } returns 1_700_000_000_000L
        }
        val receivers = mockk<ExchangeReceiverControlStreams>()
        val remoteControl = mockk<RemoteControlRepository> {
            every { listening } returns flowOf(true)
        }
        val sftpServer = mockk<SftpServerRepository> {
            every { state } returns MutableStateFlow(SftpServerState.Running(2222, listOf("127.0.0.1")))
            every { exchangeConfig } returns flowOf(SftpExchangeConfig(enabled = true, shareId = SHARE_ID))
        }
        val broadcast = mockk<BroadcastSourceController> {
            every { state } returns MutableStateFlow(BroadcastState.Idle)
        }
        val settings = mockk<SettingsRepository> {
            every { getSettings() } returns flowOf(AppSettings(enableScheduledOperations = true))
        }

        val verb = ExchangeStatusRemoteVerb(accounts, tunnel, receivers, remoteControl, sftpServer, broadcast, settings)
        val answer = verb.run(JsonObject())

        assertEquals(RemoteCommandAnswer.STATUS_DONE, answer.status)
        val data = requireNotNull(answer.data)
        assertTrue(data.get("connected").asBoolean)
        assertEquals("ex.local:9443", data.get("server").asString)
        assertTrue(data.get("since").asString.isNotBlank())
        assertTrue(data.get("functions").asString.contains("commands"))
        assertTrue(data.get("functions").asString.contains("share"))
        assertTrue(data.get("functions").asString.contains("schedules"))
    }

    @Test
    fun `exchange status reports disconnected when no stream is live`() = runTest {
        val accounts = mockk<DeviceExchangeAccountRepository> {
            every { entries } returns flowOf(emptyList())
        }
        val tunnel = mockk<SftpServerTunnelManager> {
            every { liveEntry } returns null
            every { liveConnectedSinceMillis } returns null
        }
        val receivers = mockk<ExchangeReceiverControlStreams> {
            every { liveConnection() } returns null
        }
        val remoteControl = mockk<RemoteControlRepository> {
            every { listening } returns flowOf(false)
            coEvery { isPersonalMode() } returns false
        }
        val sftpServer = mockk<SftpServerRepository> {
            every { state } returns MutableStateFlow(SftpServerState.Stopped)
            every { exchangeConfig } returns flowOf(SftpExchangeConfig(enabled = false, shareId = SHARE_ID))
        }
        val broadcast = mockk<BroadcastSourceController> {
            every { state } returns MutableStateFlow(BroadcastState.Idle)
        }
        val settings = mockk<SettingsRepository> {
            every { getSettings() } returns flowOf(AppSettings(enableScheduledOperations = false))
        }

        val verb = ExchangeStatusRemoteVerb(accounts, tunnel, receivers, remoteControl, sftpServer, broadcast, settings)
        val answer = verb.run(JsonObject())

        assertFalse(requireNotNull(answer.data).get("connected").asBoolean)
        assertEquals("", answer.data?.get("since")?.asString)
    }

    @Test
    fun `exchange status brackets ipv6 host before port`() = runTest {
        val entry = DeviceExchangeAccountEntry("2001:db8::1", 9443, "alice", "dev-1", null, outgoing = true)
        val accounts = mockk<DeviceExchangeAccountRepository> {
            every { entries } returns flowOf(listOf(entry))
        }
        val tunnel = mockk<SftpServerTunnelManager> {
            every { liveEntry } returns entry
            every { liveConnectedSinceMillis } returns 1_700_000_000_000L
        }
        val receivers = mockk<ExchangeReceiverControlStreams>()
        val remoteControl = mockk<RemoteControlRepository> {
            every { listening } returns flowOf(false)
            coEvery { isPersonalMode() } returns false
        }
        val sftpServer = mockk<SftpServerRepository> {
            every { state } returns MutableStateFlow(SftpServerState.Stopped)
            every { exchangeConfig } returns flowOf(SftpExchangeConfig(enabled = false, shareId = SHARE_ID))
        }
        val broadcast = mockk<BroadcastSourceController> {
            every { state } returns MutableStateFlow(BroadcastState.Idle)
        }
        val settings = mockk<SettingsRepository> {
            every { getSettings() } returns flowOf(AppSettings(enableScheduledOperations = false))
        }

        val verb = ExchangeStatusRemoteVerb(accounts, tunnel, receivers, remoteControl, sftpServer, broadcast, settings)
        val answer = verb.run(JsonObject())

        assertEquals("[2001:db8::1]:9443", requireNotNull(answer.data).get("server").asString)
    }

    @Test
    fun `resource list omits hidden resources and never emits credentials or pins`() = runTest {
        val visible = MediaResource(
            id = 1L,
            name = "Camera",
            path = "/sdcard/DCIM",
            type = ResourceType.LOCAL,
            accessPin = "1234",
            credentialsId = "cred-1",
            isHidden = false,
        )
        val hidden = MediaResource(
            id = 2L,
            name = "Secret",
            path = "/sdcard/Secret",
            type = ResourceType.LOCAL,
            isHidden = true,
        )
        val resources = mockk<ResourceRepository> {
            coEvery { getAllResourcesSync() } returns listOf(visible, hidden)
        }

        val answer = ResourceListRemoteVerb(resources).run(JsonObject())
        val data = requireNotNull(answer.data)

        assertEquals(1, data.get("count").asInt)
        val item = data.getAsJsonArray("resources").single().asJsonObject
        assertEquals("Camera", item.get("name").asString)
        assertFalse(item.has("accessPin"))
        assertFalse(item.has("credentialsId"))
    }

    @Test
    fun `schedule run queues existing schedule and rejects missing id`() = runTest {
        val op = ScheduledOperation(
            id = 7L,
            sourceResourceId = 1L,
            operationType = ScheduledOpType.DELETE,
            targetResourceId = null,
            timeFilter = TimeFilter.ALL,
            startTimeHour = 1,
            startTimeMinute = 0,
            intervalHours = 1,
            intervalMinutes = 0,
        )
        val ops = mockk<ScheduledOperationRepository> {
            coEvery { getById(7L) } returns op
            coEvery { getById(99L) } returns null
        }
        val resources = mockk<ResourceRepository>()
        val scheduler = mockk<WorkManagerScheduler>(relaxed = true)
        val verb = ScheduleRunRemoteVerb(ops, resources, scheduler)

        val missing = verb.run(JsonObject().apply { addProperty("id", 99L) })
        assertEquals(RemoteCommandAnswer.REASON_TARGET_MISSING, missing.reason)

        val accepted = verb.run(JsonObject().apply { addProperty("id", 7L) })
        assertEquals(RemoteCommandAnswer.STATUS_ACCEPTED, accepted.status)
        verify(exactly = 1) { scheduler.runNow(7L) }
    }

    @Test
    fun `schedule list, add and remove require device confirm on mutations and invoke repositories`() = runTest {
        val src = MediaResource(id = 10L, name = "Inbox", path = "/sdcard/Inbox", type = ResourceType.LOCAL)
        val dst = MediaResource(id = 20L, name = "Archive", path = "/sdcard/Archive", type = ResourceType.LOCAL)
        val resources = mockk<ResourceRepository> {
            coEvery { getAllResourcesSync() } returns listOf(src, dst)
            coEvery { getResourceById(10L) } returns src
            coEvery { getResourceById(20L) } returns dst
        }
        val op = ScheduledOperation(
            id = 5L,
            sourceResourceId = 10L,
            operationType = ScheduledOpType.COPY,
            targetResourceId = 20L,
            timeFilter = TimeFilter.ALL,
            startTimeHour = 2,
            startTimeMinute = 30,
            intervalHours = 1,
            intervalMinutes = 0,
        )
        val opsRepo = mockk<ScheduledOperationRepository> {
            every { getAll() } returns flowOf(listOf(op))
            coEvery { getById(5L) } returns op
        }
        val upsert = mockk<UpsertScheduledOperationUseCase> {
            coEvery { this@mockk.invoke(any()) } returns 5L
        }
        val delete = mockk<DeleteScheduledOperationUseCase>(relaxed = true)
        val scheduler = mockk<WorkManagerScheduler>(relaxed = true)

        val listed = ScheduleListRemoteVerb(opsRepo, resources).run(JsonObject())
        assertEquals(1, listed.data?.get("count")?.asInt)

        val addVerb = ScheduleAddRemoteVerb(upsert, resources, scheduler)
        assertEquals(RemoteConfirm.DEVICE, addVerb.spec.confirm)
        val added = addVerb.run(
            JsonObject().apply {
                addProperty("type", "copy")
                addProperty("sourceId", 10L)
                addProperty("targetId", 20L)
            },
        )
        assertEquals(5L, added.data?.get("id")?.asLong)

        val removeVerb = ScheduleRemoveRemoteVerb(opsRepo, resources, delete, scheduler)
        assertEquals(RemoteConfirm.DEVICE, removeVerb.spec.confirm)
        val removed = removeVerb.run(JsonObject().apply { addProperty("id", 5L) })
        assertEquals(5L, removed.data?.get("removedId")?.asLong)
        coVerify(exactly = 1) { delete(5L) }
    }

    @Test
    fun `schedule remove and run describeForPrompt format task in words and fall back when missing`() = runTest {
        val context = mockk<Context>()
        every { context.getString(R.string.scheduled_ops_op_copy) } returns "Copy"
        every { context.getString(R.string.scheduled_op_interval_h, 24) } returns "24h"
        every { context.getString(R.string.scheduled_op_schedule_summary, "00:30", "24h") } returns
            "At 00:30 - Every 24h"
        every {
            context.getString(
                R.string.remote_command_verb_schedule_remove_task,
                "Copy: src -> Downloads, At 00:30 - Every 24h",
            )
        } returns "Remove scheduled task: Copy: src -> Downloads, At 00:30 - Every 24h"
        every {
            context.getString(
                R.string.remote_command_verb_schedule_run_task,
                "Copy: src -> Downloads, At 00:30 - Every 24h",
            )
        } returns "Run scheduled task now: Copy: src -> Downloads, At 00:30 - Every 24h"
        every { context.getString(R.string.remote_command_verb_schedule_remove_id, 99L) } returns
            "Remove scheduled task #99"
        every { context.getString(R.string.remote_command_verb_schedule_run_id, 99L) } returns
            "Run scheduled task #99 now"

        val src = MediaResource(id = 10L, name = "src", path = "/sdcard/src", type = ResourceType.LOCAL)
        val dst = MediaResource(id = 20L, name = "Downloads", path = "/sdcard/Downloads", type = ResourceType.LOCAL)
        val resources = mockk<ResourceRepository> {
            coEvery { getResourceById(10L) } returns src
            coEvery { getResourceById(20L) } returns dst
        }
        val op = ScheduledOperation(
            id = 3L,
            sourceResourceId = 10L,
            operationType = ScheduledOpType.COPY,
            targetResourceId = 20L,
            timeFilter = TimeFilter.ALL,
            startTimeHour = 0,
            startTimeMinute = 30,
            intervalHours = 24,
            intervalMinutes = 0,
        )
        val ops = mockk<ScheduledOperationRepository> {
            coEvery { getById(3L) } returns op
            coEvery { getById(99L) } returns null
        }
        val delete = mockk<DeleteScheduledOperationUseCase>(relaxed = true)
        val scheduler = mockk<WorkManagerScheduler>(relaxed = true)
        val removeVerb = ScheduleRemoveRemoteVerb(ops, resources, delete, scheduler)
        val runVerb = ScheduleRunRemoteVerb(ops, resources, scheduler)

        val presentArgs = JsonObject().apply { addProperty("id", 3L) }
        val missingArgs = JsonObject().apply { addProperty("id", 99L) }

        assertEquals(
            "Remove scheduled task: Copy: src -> Downloads, At 00:30 - Every 24h",
            removeVerb.describeForPrompt(context, presentArgs),
        )
        assertEquals(
            "Run scheduled task now: Copy: src -> Downloads, At 00:30 - Every 24h",
            runVerb.describeForPrompt(context, presentArgs),
        )
        assertEquals("Remove scheduled task #99", removeVerb.describeForPrompt(context, missingArgs))
        assertEquals("Run scheduled task #99 now", runVerb.describeForPrompt(context, missingArgs))
    }

    private companion object {
        const val SHARE_ID = "q3Vb7YtK0xP2mN9sLfR4wA"
    }
}
