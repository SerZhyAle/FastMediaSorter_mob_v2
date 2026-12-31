package com.sza.fastmediasorter.data.repository

import com.sza.fastmediasorter.data.cloud.GoogleDriveSftpRendezvousDataSource
import com.sza.fastmediasorter.data.cloud.helpers.DriveAppDataFailure
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectoryWatcher
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeNotEnrolledException
import com.sza.fastmediasorter.data.remote.exchange.ExchangeSealedContentOpener
import com.sza.fastmediasorter.data.repository.settings.SftpRendezvousIdentityStore
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeDirectoryListing
import com.sza.fastmediasorter.domain.model.SftpRendezvousBroadcast
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class ExchangeDirectoryRepositoryTest {

    @Test
    fun `observe and observeAllBroadcasts share one server watch and agree on listed broadcasts`() = runTest {
        val watchCount = AtomicInteger(0)
        val entry = sampleEntry()
        val accounts = mockk<DeviceExchangeAccountRepository> {
            every { entries } returns MutableStateFlow(listOf(entry))
            coEvery { recordAnswered(any()) } just Runs
        }
        val directory = sampleDirectory("b1", "LAB CLOCK")
        val watcher = mockk<DeviceExchangeDirectoryWatcher> {
            every { watch(entry) } returns flow {
                watchCount.incrementAndGet()
                emit(directory)
                awaitCancellation()
            }
        }
        val drive = mockk<GoogleDriveSftpRendezvousDataSource> {
            coEvery { snapshot(any()) } returns Result.failure(IOException("no drive"))
        }
        val driveIds = mockk<SftpRendezvousIdentityStore> {
            coEvery { deviceId() } returns "phone-drive"
        }
        val sealed = mockk<ExchangeSealedContentOpener> {
            coEvery { open(entry, directory) } returns directory
        }
        val repo = ExchangeDirectoryRepository(
            accounts = accounts,
            watcher = watcher,
            drive = drive,
            driveIds = driveIds,
            sealed = sealed,
            scope = backgroundScope,
        )

        val sectionListings = mutableListOf<ExchangeDirectoryListing>()
        val allListings = mutableListOf<ExchangeDirectoryListing>()
        val job1 = launch { repo.observe(MODES).collect(sectionListings::add) }
        val job2 = launch { repo.observeAllBroadcasts(MODES).collect(allListings::add) }
        // The shared upstream runs in backgroundScope, whose tasks advanceUntilIdle never runs.
        testScheduler.runCurrent()

        assertEquals(1, watchCount.get())
        assertEquals(listOf("b1"), broadcastIds(sectionListings.last()))
        assertEquals(listOf("b1"), broadcastIds(allListings.last()))

        job1.cancel()
        job2.cancel()
    }

    @Test
    fun `network reconnect signal restarts a failed directory watch so section and live tiles recover together`() =
        runTest {
            val attempts = AtomicInteger(0)
            val entry = sampleEntry()
            val accounts = mockk<DeviceExchangeAccountRepository> {
                every { entries } returns MutableStateFlow(listOf(entry))
                coEvery { recordAnswered(any()) } just Runs
            }
            val directory = sampleDirectory("b2", "LAB CLOCK")
            val watcher = mockk<DeviceExchangeDirectoryWatcher> {
                every { watch(entry) } answers {
                    flow {
                        if (attempts.incrementAndGet() == 1) throw IOException("network changed")
                        emit(directory)
                        awaitCancellation()
                    }
                }
            }
            val drive = mockk<GoogleDriveSftpRendezvousDataSource> {
                coEvery { snapshot(any()) } returns Result.failure(IOException("no drive"))
            }
            val driveIds = mockk<SftpRendezvousIdentityStore> {
                coEvery { deviceId() } returns "phone-drive"
            }
            val sealed = mockk<ExchangeSealedContentOpener> {
                coEvery { open(entry, directory) } returns directory
            }
            val reconnectSignal = MutableStateFlow(0L)
            val repo = ExchangeDirectoryRepository(
                accounts = accounts,
                watcher = watcher,
                drive = drive,
                driveIds = driveIds,
                sealed = sealed,
                scope = backgroundScope,
                reconnect = ExchangeDirectoryRepository.DirectoryReconnectTrigger(reconnectSignal),
            )

            val sectionListings = mutableListOf<ExchangeDirectoryListing>()
            val allListings = mutableListOf<ExchangeDirectoryListing>()
            val job1 = launch { repo.observe(MODES).collect(sectionListings::add) }
            val job2 = launch { repo.observeAllBroadcasts(MODES).collect(allListings::add) }
            testScheduler.runCurrent()

            assertTrue(entry.identity in sectionListings.last().unreachableSources)
            assertTrue(sectionListings.last().devices.isEmpty())
            assertTrue(allListings.last().devices.isEmpty())

            reconnectSignal.value = 1L
            testScheduler.runCurrent()

            assertEquals(listOf("b2"), broadcastIds(sectionListings.last()))
            assertEquals(listOf("b2"), broadcastIds(allListings.last()))

            job1.cancel()
            job2.cancel()
        }

    @Test
    fun `zero configured servers with unauthenticated Drive emits no unreachable sources and clears pending`() =
        runTest {
            val accounts = mockk<DeviceExchangeAccountRepository> {
                every { entries } returns MutableStateFlow(emptyList())
            }
            val watcher = mockk<DeviceExchangeDirectoryWatcher>()
            val drive = mockk<GoogleDriveSftpRendezvousDataSource> {
                coEvery { snapshot(any()) } returns Result.failure(
                    IOException("sign-in required", DriveAppDataFailure.AuthRequired()),
                )
            }
            val driveIds = mockk<SftpRendezvousIdentityStore> {
                coEvery { deviceId() } returns "phone-drive"
            }
            val sealed = mockk<ExchangeSealedContentOpener>()
            val repo = ExchangeDirectoryRepository(
                accounts = accounts,
                watcher = watcher,
                drive = drive,
                driveIds = driveIds,
                sealed = sealed,
                scope = backgroundScope,
            )

            val listings = mutableListOf<ExchangeDirectoryListing>()
            val job = launch { repo.observe(MODES).collect(listings::add) }
            testScheduler.runCurrent()

            assertFalse(listings.last().pending)
            assertTrue(listings.last().unreachableSources.isEmpty())
            assertTrue(listings.last().listedSources.isEmpty())

            job.cancel()
        }

    @Test
    fun `unenrolled server entry emits no unreachable sources`() = runTest {
        val entry = sampleEntry()
        val accounts = mockk<DeviceExchangeAccountRepository> {
            every { entries } returns MutableStateFlow(listOf(entry))
            coEvery { recordAnswered(any()) } just Runs
        }
        val watcher = mockk<DeviceExchangeDirectoryWatcher> {
            every { watch(entry) } returns flow { throw DeviceExchangeNotEnrolledException() }
        }
        val drive = mockk<GoogleDriveSftpRendezvousDataSource> {
            coEvery { snapshot(any()) } returns Result.failure(
                IOException("sign-in required", DriveAppDataFailure.AuthRequired()),
            )
        }
        val driveIds = mockk<SftpRendezvousIdentityStore> {
            coEvery { deviceId() } returns "phone-drive"
        }
        val sealed = mockk<ExchangeSealedContentOpener>()
        val repo = ExchangeDirectoryRepository(
            accounts = accounts,
            watcher = watcher,
            drive = drive,
            driveIds = driveIds,
            sealed = sealed,
            scope = backgroundScope,
        )

        val listings = mutableListOf<ExchangeDirectoryListing>()
        val job = launch { repo.observe(MODES).collect(listings::add) }
        testScheduler.runCurrent()

        assertFalse(listings.last().pending)
        assertTrue(listings.last().unreachableSources.isEmpty())

        job.cancel()
    }

    @Test
    fun `circle state change re-opens latest directory snapshot without re-subscribing watcher`() = runTest {
        val watchCount = AtomicInteger(0)
        val openCount = AtomicInteger(0)
        val entry = sampleEntry()
        val accounts = mockk<DeviceExchangeAccountRepository> {
            every { entries } returns MutableStateFlow(listOf(entry))
            coEvery { recordAnswered(any()) } just Runs
        }
        val directory = sampleDirectory("b1", "LAB CLOCK")
        val watcher = mockk<DeviceExchangeDirectoryWatcher> {
            every { watch(entry) } returns flow {
                watchCount.incrementAndGet()
                emit(directory)
                awaitCancellation()
            }
        }
        val drive = mockk<GoogleDriveSftpRendezvousDataSource> {
            coEvery { snapshot(any()) } returns Result.failure(
                IOException("sign-in required", DriveAppDataFailure.AuthRequired()),
            )
        }
        val driveIds = mockk<SftpRendezvousIdentityStore> {
            coEvery { deviceId() } returns "phone-drive"
        }
        val sealed = mockk<ExchangeSealedContentOpener> {
            coEvery { open(entry, directory) } answers {
                openCount.incrementAndGet()
                directory
            }
        }
        val circleChanges = MutableSharedFlow<String>(extraBufferCapacity = 4)
        val repo = ExchangeDirectoryRepository(
            accounts = accounts,
            watcher = watcher,
            drive = drive,
            driveIds = driveIds,
            sealed = sealed,
            scope = backgroundScope,
            circleChanges = circleChanges,
        )

        val listings = mutableListOf<ExchangeDirectoryListing>()
        val job = launch { repo.observe(MODES).collect(listings::add) }
        testScheduler.runCurrent()

        assertEquals(1, watchCount.get())
        assertEquals(1, openCount.get())

        // Unrelated device id does not trigger re-open.
        circleChanges.tryEmit("other-device")
        testScheduler.runCurrent()
        assertEquals(1, openCount.get())

        // Matching device id immediately re-opens latest snapshot without restarting the stream.
        circleChanges.tryEmit(entry.deviceId)
        testScheduler.runCurrent()
        assertEquals(1, watchCount.get())
        assertEquals(2, openCount.get())

        job.cancel()
    }

    private fun sampleEntry() = DeviceExchangeAccountEntry(
        host = "home.local",
        port = 8443,
        login = "user",
        deviceId = "phone-self",
        pinnedCertificate = null,
    )

    private fun sampleDirectory(broadcastId: String, title: String) = DeviceExchangeDirectory(
        revision = 1L,
        devices = listOf(
            SftpRendezvousDevice(
                deviceId = "pc-mark",
                deviceName = "LAB-MARK",
                product = "fms-windows",
                productVersion = null,
                platform = "windows",
                roles = emptyList(),
                presence = SftpRendezvousDevice.PRESENCE_ONLINE,
                updatedAtMs = 0L,
                writtenAtMs = 0L,
                ttlSeconds = 0L,
            ),
        ),
        resources = emptyList(),
        broadcasts = listOf(
            SftpRendezvousBroadcast(
                broadcastId = broadcastId,
                deviceId = "pc-mark",
                title = title,
                mode = "VIDEO_ONLY",
                startedAtMs = null,
                updatedAtMs = 0L,
                descriptorJson =
                """{"schemaVersion":1,"url":"http://10.0.0.2:8080","title":"$title","mode":"VIDEO_ONLY"}""",
                writtenAtMs = 0L,
                ttlSeconds = 0L,
            ),
        ),
    )

    private fun broadcastIds(listing: ExchangeDirectoryListing): List<String> =
        listing.devices.flatMap { it.broadcasts }.map { it.record.broadcastId }

    private companion object {
        val MODES = setOf("AUDIO_ONLY", "VIDEO_AUDIO", "VIDEO_ONLY")
    }
}
