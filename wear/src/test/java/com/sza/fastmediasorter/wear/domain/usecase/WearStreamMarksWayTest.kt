package com.sza.fastmediasorter.wear.domain.usecase

import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.NodeClient
import com.google.android.gms.wearable.Wearable
import com.google.gson.Gson
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeEntry
import com.sza.fastmediasorter.wear.data.network.FakeWearExchangeEntryStore
import com.sza.fastmediasorter.wear.data.repository.WearPhonePinsRepository
import com.sza.fastmediasorter.wear.data.repository.WearStreamPinsRepository
import com.sza.fastmediasorter.wear.domain.model.WearStreamPinDeltaItem
import com.sza.fastmediasorter.wear.domain.model.WearStreamPinsPayload
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test

/** STREAM-MARKS-SYNC rule 28: the phone hears and is heard only while no server entry is switched on. */
class WearStreamMarksWayTest {

    private val context: Context = mockk(relaxed = true)
    private val nodeClient: NodeClient = mockk(relaxed = true)
    private val messageClient: MessageClient = mockk(relaxed = true)
    private val pins: WearStreamPinsRepository = mockk(relaxed = true)
    private val phonePins: WearPhonePinsRepository = mockk(relaxed = true)

    private val entry = WearExchangeEntry("home.example", 8443, "owner", "DEV1", null)
    private val store = FakeWearExchangeEntryStore(entry)
    private val way = WearStreamMarksWayUseCase(store)

    @Before
    fun setUp() {
        mockkStatic(Wearable::class)
        every { Wearable.getNodeClient(any<Context>()) } returns nodeClient
        every { Wearable.getMessageClient(any<Context>()) } returns messageClient
        val node = mockk<Node> { every { id } returns "phone" }
        every { nodeClient.connectedNodes } returns Tasks.forResult(listOf(node))
        every { messageClient.sendMessage(any(), any(), any()) } returns Tasks.forResult(1)
        every { phonePins.observe() } returns MutableStateFlow(emptySet())
        coEvery { pins.getPendingDelta() } returns
            listOf(WearStreamPinDeltaItem(urlOrIdentity = "https://example.com/s1", isPinned = true, changedAt = 1L))
    }

    @After
    fun tearDown() {
        unmockkStatic(Wearable::class)
    }

    @Test
    fun `changes reach the phone and its sets are applied only while the switch is off`() = runBlocking {
        val send = SendStreamPinsDeltaUseCase(pins, way, context, Gson())
        val apply = ApplyPhoneStreamMarksUseCase(phonePins, pins, mockk(relaxed = true), mockk(relaxed = true), way)
        val payload = WearStreamPinsPayload(listOf("a"), null)

        store.put(entry.copy(marksSync = true))
        send()
        apply(payload)

        verify(exactly = 0) { messageClient.sendMessage(any(), any(), any()) }
        coVerify(exactly = 0) { phonePins.replaceAll(any()) }

        store.put(entry.copy(marksSync = false))
        send()
        apply(payload)

        verify(exactly = 1) { messageClient.sendMessage(any(), any(), any()) }
        coVerify(exactly = 1) { phonePins.replaceAll(any()) }
    }
}
