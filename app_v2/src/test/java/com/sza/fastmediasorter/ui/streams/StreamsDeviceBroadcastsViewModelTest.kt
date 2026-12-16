package com.sza.fastmediasorter.ui.streams

import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.broadcast.BroadcastMode
import com.sza.fastmediasorter.data.broadcast.BroadcastDescriptorParser
import com.sza.fastmediasorter.domain.model.ExchangeDeviceBroadcast
import com.sza.fastmediasorter.domain.model.ExchangeDeviceBroadcasts
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.player.BroadcastPlaybackPairs
import com.sza.fastmediasorter.domain.usecase.exchange.ObserveAccountBroadcastsUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.ObserveDeviceBroadcastsUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.ObserveLiveBroadcastSourcesUseCase
import com.sza.fastmediasorter.domain.usecase.streams.ImportStreamBroadcastUseCase
import com.sza.fastmediasorter.testing.MainDispatcherRule
import com.sza.fastmediasorter.ui.exchange.helpers.ExchangeMessageText
import com.sza.fastmediasorter.ui.streams.helpers.StreamDeviceBroadcastsManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StreamsDeviceBroadcastsViewModelTest {

    @get:Rule
    val dispatcherRule = MainDispatcherRule()

    private fun viewModel(
        importBroadcast: ImportStreamBroadcastUseCase = mockk(relaxed = true),
    ): StreamsDeviceBroadcastsViewModel {
        val observeBroadcasts = mockk<ObserveDeviceBroadcastsUseCase>()
        every { observeBroadcasts.hasAccount() } returns flowOf(true)
        every { observeBroadcasts() } returns flowOf(
            ExchangeDeviceBroadcasts(emptyList(), pending = false, incomplete = false),
        )
        val observeAccount = mockk<ObserveAccountBroadcastsUseCase>(relaxed = true)
        val liveSources = ObserveLiveBroadcastSourcesUseCase(observeAccount, BroadcastDescriptorParser())
        return StreamsDeviceBroadcastsViewModel(observeBroadcasts, liveSources, importBroadcast)
    }

    @Test
    fun `tapping a playable broadcast emits a direct play request with memory credentials and does not import`() =
        runTest {
            val importBroadcast = mockk<ImportStreamBroadcastUseCase>(relaxed = true)
            val vm = viewModel(importBroadcast)
            val descriptor =
                """{"schemaVersion":1,"url":"http://10.0.0.2:8080/live","title":"LAB CLOCK",""" +
                    """"mode":"VIDEO_ONLY","credentials":{"user":"own","password":"secret"}}"""
            val item = ExchangeDeviceBroadcast(
                broadcastId = "b-one-tap",
                deviceName = "LAB-MARK",
                title = "LAB CLOCK",
                mode = BroadcastMode.VIDEO_ONLY.name,
                playable = true,
                descriptorJson = descriptor,
                entryKey = "srv:443/u",
            )

            vm.onBroadcastChosen(item)

            val source = vm.playRequests.first().source
            assertEquals("live:b-one-tap", source.id)
            assertEquals("LAB CLOCK", source.title)
            assertEquals("VIDEO", source.mediaKind)
            assertEquals("own", BroadcastPlaybackPairs.forStream("live:b-one-tap")?.user)
            assertEquals("secret", BroadcastPlaybackPairs.forStream("live:b-one-tap")?.password)
            coVerify(exactly = 0) { importBroadcast(any(), any(), any(), any()) }
            BroadcastPlaybackPairs.bindForStream("live:b-one-tap", null)
        }

    @Test
    fun `keep as channel imports the broadcast with its resolved title as fallback`() = runTest {
        val importBroadcast = mockk<ImportStreamBroadcastUseCase>()
        coEvery {
            importBroadcast(any(), any(), any(), any())
        } returns ImportStreamBroadcastUseCase.ImportResult.Success
        val vm = viewModel(importBroadcast)
        val descriptor = """{"schemaVersion":1,"url":"http://10.0.0.2:8080/live","mode":"VIDEO_ONLY"}"""
        val item = ExchangeDeviceBroadcast(
            broadcastId = "b-keep",
            deviceName = "LAB-MARK",
            title = "LAB CLOCK",
            mode = BroadcastMode.VIDEO_ONLY.name,
            playable = true,
            descriptorJson = descriptor,
            entryKey = "srv:443/u",
        )

        vm.onBroadcastKeepAsChannel(item)
        advanceUntilIdle()

        assertEquals(R.string.broadcast_import_success, vm.messages.first())
        coVerify(exactly = 1) {
            importBroadcast(
                rawPayload = descriptor,
                password = null,
                listing = ImportStreamBroadcastUseCase.ListingBinding("srv:443/u", "b-keep"),
                fallbackTitle = "LAB CLOCK",
            )
        }
    }

    @Test
    fun `tapping an unplayable broadcast surfaces its seal reason without playing`() = runTest {
        val vm = viewModel()
        val item = ExchangeDeviceBroadcast(
            broadcastId = "b-sealed",
            deviceName = "LAB-MARK",
            title = "LAB CLOCK",
            mode = BroadcastMode.VIDEO_ONLY.name,
            playable = false,
            descriptorJson = "{}",
            sealNotice = ExchangeMessage.KEY_CHANGED,
        )

        vm.onBroadcastChosen(item)

        assertEquals(ExchangeMessageText.what(ExchangeMessage.KEY_CHANGED), vm.messages.first())
    }

    @Test
    fun `section status reports unreachable rather than empty when stores could not be read`() {
        val unreachableEmpty = DeviceBroadcastsSectionState(
            expanded = true,
            listed = ExchangeDeviceBroadcasts(emptyList(), pending = false, incomplete = true),
        )
        val cleanEmpty = DeviceBroadcastsSectionState(
            expanded = true,
            listed = ExchangeDeviceBroadcasts(emptyList(), pending = false, incomplete = false),
        )
        val loading = DeviceBroadcastsSectionState(
            expanded = true,
            listed = ExchangeDeviceBroadcasts(emptyList(), pending = true, incomplete = true),
        )

        assertEquals(
            R.string.exchange_directory_some_unreachable,
            StreamDeviceBroadcastsManager.statusTextRes(unreachableEmpty),
        )
        assertEquals(
            R.string.streams_device_broadcasts_empty,
            StreamDeviceBroadcastsManager.statusTextRes(cleanEmpty),
        )
        assertEquals(
            R.string.streams_device_broadcasts_loading,
            StreamDeviceBroadcastsManager.statusTextRes(loading),
        )
        assertNull(StreamDeviceBroadcastsManager.statusTextRes(DeviceBroadcastsSectionState(expanded = false)))
    }

    @Test
    fun `mode labels use neutral video terms instead of camera for other devices`() {
        assertEquals(
            R.string.streams_device_broadcast_mode_video_only,
            StreamDeviceBroadcastsManager.modeLabelRes(BroadcastMode.VIDEO_ONLY.name),
        )
        assertEquals(
            R.string.streams_device_broadcast_mode_video_audio,
            StreamDeviceBroadcastsManager.modeLabelRes(BroadcastMode.VIDEO_AUDIO.name),
        )
        assertEquals(
            R.string.broadcast_entry_mode_audio_only,
            StreamDeviceBroadcastsManager.modeLabelRes(BroadcastMode.AUDIO_ONLY.name),
        )
    }
}
