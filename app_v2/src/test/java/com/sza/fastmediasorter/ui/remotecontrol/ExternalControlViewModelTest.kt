package com.sza.fastmediasorter.ui.remotecontrol

import android.content.Context
import com.google.gson.JsonObject
import com.sza.fastmediasorter.core.notification.RemoteCommandConsentNotifier
import com.sza.fastmediasorter.domain.remotecontrol.DeviceQuestionRepository
import com.sza.fastmediasorter.domain.remotecontrol.ManageRemoteControlUseCase
import com.sza.fastmediasorter.domain.remotecontrol.RemoteAccessLevel
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandGrantTable
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandLogEntry
import com.sza.fastmediasorter.domain.remotecontrol.RemoteConfirm
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerGrant
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerKey
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerTargetRef
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbHandler
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import com.sza.fastmediasorter.testing.createSftpRendezvousDevice
import com.sza.fastmediasorter.ui.remotecontrol.helpers.ExternalControlDirectory
import com.sza.fastmediasorter.ui.remotecontrol.helpers.ExternalControlDirectoryManager
import com.sza.fastmediasorter.ui.remotecontrol.helpers.RemoteControlController
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ExternalControlViewModelTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private val questions = mockk<DeviceQuestionRepository>(relaxed = true) {
        every { allowLockScreen } returns flowOf(false)
        every { history } returns flowOf(emptyList())
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `state commands exclude unavailable handlers and refresh when permissions change`() = runTest(testDispatcher) {
        var permissionGranted = false
        val alwaysAvailable = fakeHandler("device status") { true }
        val permissionGated = fakeHandler("device brightness-set") { permissionGranted }

        val manage = mockk<ManageRemoteControlUseCase>(relaxed = true) {
            every { listening } returns flowOf(false)
            every { grants } returns flowOf(emptyList())
            every { newDeviceTemplates } returns flowOf(emptyMap())
            every { recentLog } returns flowOf(emptyList())
            every { refusalReofferDismissed } returns flowOf(false)
            every { optedInViaPrompt } returns flowOf(false)
            every { offeredDeviceIds } returns flowOf(emptySet())
        }
        val directoryManager = mockk<ExternalControlDirectoryManager> {
            every { observe() } returns flowOf(ExternalControlDirectory())
        }
        val consent = mockk<RemoteCommandConsentNotifier> {
            every { prompt } returns MutableStateFlow(null)
        }

        val viewModel = ExternalControlViewModel(
            manage = manage,
            directoryManager = directoryManager,
            consent = consent,
            handlers = setOf(alwaysAvailable, permissionGated),
            questions = questions,
        )

        val collector = backgroundScope.launch(testDispatcher) { viewModel.state.collect {} }
        assertEquals(listOf("device status"), viewModel.state.value.commands.map { it.name })

        permissionGranted = true
        viewModel.refreshCommands()

        assertEquals(
            listOf("device brightness-set", "device status"),
            viewModel.state.value.commands.map { it.name },
        )
        collector.cancel()
    }

    @Test
    fun `refusal offer shows when listening is off with not-permitted log until dismissed`() =
        runTest(testDispatcher) {
            val dismissed = MutableStateFlow(false)
            val entry = RemoteCommandLogEntry(
                timeMillis = 1_000L,
                controllerName = "Home PC",
                deviceId = "pc-1",
                verified = true,
                verb = "status",
                riskClass = RemoteRiskClass.SAFE,
                status = RemoteCommandAnswer.STATUS_REFUSED,
                reason = RemoteCommandAnswer.REASON_NOT_PERMITTED,
            )
            val manage = mockk<ManageRemoteControlUseCase>(relaxed = true) {
                every { listening } returns flowOf(false)
                every { grants } returns flowOf(emptyList())
                every { newDeviceTemplates } returns flowOf(emptyMap())
                every { recentLog } returns flowOf(listOf(entry))
                every { refusalReofferDismissed } returns dismissed
                every { optedInViaPrompt } returns flowOf(false)
                every { offeredDeviceIds } returns flowOf(emptySet())
            }
            val directoryManager = mockk<ExternalControlDirectoryManager> {
                every { observe() } returns flowOf(ExternalControlDirectory())
            }
            val consent = mockk<RemoteCommandConsentNotifier> {
                every { prompt } returns MutableStateFlow(null)
            }
            val viewModel = ExternalControlViewModel(manage, directoryManager, consent, emptySet(), questions)
            val collector = backgroundScope.launch(testDispatcher) { viewModel.state.collect {} }

            assertTrue(viewModel.state.value.showRefusalOffer)
            dismissed.value = true
            assertFalse(viewModel.state.value.showRefusalOffer)
            collector.cancel()
        }

    @Test
    fun `new device offer shows unoffered device while opted in and hides after offered`() =
        runTest(testDispatcher) {
            val device = createSftpRendezvousDevice(
                deviceId = "pc-2",
                deviceName = "Work PC",
                product = "fms-windows",
                e2eKem = "kem",
            )
            val offered = MutableStateFlow<Set<String>>(emptySet())
            val manage = mockk<ManageRemoteControlUseCase>(relaxed = true) {
                every { listening } returns flowOf(true)
                every { grants } returns flowOf(emptyList())
                every { newDeviceTemplates } returns flowOf(emptyMap())
                every { recentLog } returns flowOf(emptyList())
                every { refusalReofferDismissed } returns flowOf(true)
                every { optedInViaPrompt } returns flowOf(true)
                every { offeredDeviceIds } returns offered
            }
            val directoryManager = mockk<ExternalControlDirectoryManager> {
                every { observe() } returns flowOf(ExternalControlDirectory(devices = listOf(device)))
            }
            val consent = mockk<RemoteCommandConsentNotifier> {
                every { prompt } returns MutableStateFlow(null)
            }
            val viewModel = ExternalControlViewModel(manage, directoryManager, consent, emptySet(), questions)
            val collector = backgroundScope.launch(testDispatcher) { viewModel.state.collect {} }

            assertEquals("pc-2", viewModel.state.value.newDeviceOffer?.device?.deviceId)
            offered.value = setOf("pc-2")
            assertNull(viewModel.state.value.newDeviceOffer)
            collector.cancel()
        }

    @Test
    fun `initial picker selects all-devices when none allowed else first allowed and undo restores snapshots`() =
        runTest(testDispatcher) {
            val dev1 = createSftpRendezvousDevice("d1", "Home PC", "fms-windows", e2eKem = "k1")
            val dev2 = createSftpRendezvousDevice("d2", "Work PC", "fms-windows", e2eKem = "k2")
            val d1Key = RemoteControllerKey("d1", RemoteTransport.SERVER)
            val d2Key = RemoteControllerKey("d2", RemoteTransport.SERVER)
            val handler = fakeHandler("status") { true }
            val grantsFlow = MutableStateFlow(
                listOf(RemoteControllerGrant.defaultFor("d2", "Work PC", listOf(handler.spec))),
            )
            val manage = mockk<ManageRemoteControlUseCase>(relaxed = true) {
                every { listening } returns flowOf(true)
                every { grants } returns grantsFlow
                every { newDeviceTemplates } returns flowOf(emptyMap())
                every { recentLog } returns flowOf(emptyList())
                every { refusalReofferDismissed } returns flowOf(true)
                every { optedInViaPrompt } returns flowOf(false)
                every { offeredDeviceIds } returns flowOf(emptySet())
            }
            val directoryManager = mockk<ExternalControlDirectoryManager> {
                every { observe() } returns flowOf(
                    ExternalControlDirectory(devices = listOf(dev1, dev2), checked = true, reachable = true),
                )
            }
            val consent = mockk<RemoteCommandConsentNotifier> {
                every { prompt } returns MutableStateFlow(null)
            }
            val viewModel = ExternalControlViewModel(manage, directoryManager, consent, setOf(handler), questions)
            val collector = backgroundScope.launch(testDispatcher) { viewModel.state.collect {} }

            assertEquals(d2Key, viewModel.state.value.selectedControllerKey)
            viewModel.selectController(null)
            assertNull(viewModel.state.value.selectedControllerKey)

            val groups = RemoteCommandGrantTable.buildGroups(listOf(handler.spec))
            val plan = RemoteCommandGrantTable.planGroupChange(
                group = groups.single(),
                targetLevel = RemoteAccessLevel.ASK,
                targetControllers = listOf(
                    RemoteControllerTargetRef(d1Key, "Home PC"),
                    RemoteControllerTargetRef(d2Key, "Work PC"),
                ),
                grantsByKey = grantsFlow.value.associateBy(RemoteControllerGrant::key),
                allSpecs = listOf(handler.spec),
            )
            viewModel.applyGrantPlan(plan)

            assertEquals(2, viewModel.state.value.undoState?.changedCount)
            coVerify(exactly = 1) { manage.applyCommandLevels(plan.updates) }

            viewModel.undoLastChange()
            assertNull(viewModel.state.value.undoState)
            coVerify(exactly = 1) { manage.restoreGrants(plan.beforeSnapshots) }
            collector.cancel()
        }

    @Test
    fun `save failure sets tableSaveFailed and keeps undo state unchanged`() = runTest(testDispatcher) {
        val dev1 = createSftpRendezvousDevice("d1", "Home PC", "fms-windows", e2eKem = "k1")
        val d1Key = RemoteControllerKey("d1", RemoteTransport.SERVER)
        val handler = fakeHandler("status") { true }
        val manage = mockk<ManageRemoteControlUseCase>(relaxed = true) {
            every { listening } returns flowOf(true)
            every { grants } returns flowOf(emptyList())
            every { newDeviceTemplates } returns flowOf(emptyMap())
            every { recentLog } returns flowOf(emptyList())
            every { refusalReofferDismissed } returns flowOf(true)
            every { optedInViaPrompt } returns flowOf(false)
            every { offeredDeviceIds } returns flowOf(emptySet())
            coEvery { applyCommandLevels(any()) } throws IOException("disk full")
        }
        val directoryManager = mockk<ExternalControlDirectoryManager> {
            every { observe() } returns flowOf(ExternalControlDirectory(devices = listOf(dev1)))
        }
        val consent = mockk<RemoteCommandConsentNotifier> {
            every { prompt } returns MutableStateFlow(null)
        }
        val viewModel = ExternalControlViewModel(manage, directoryManager, consent, setOf(handler), questions)
        val collector = backgroundScope.launch(testDispatcher) { viewModel.state.collect {} }

        val row = RemoteCommandGrantTable.buildGroups(listOf(handler.spec)).single().rows.single()
        val plan = RemoteCommandGrantTable.planRowChange(
            row = row,
            targetLevel = RemoteAccessLevel.ALWAYS,
            targetControllers = listOf(RemoteControllerTargetRef(d1Key, "Home PC")),
            grantsByKey = emptyMap(),
            allSpecs = listOf(handler.spec),
            isAllDevicesMode = true,
        )
        viewModel.applyGrantPlan(plan)

        assertTrue(viewModel.state.value.tableSaveFailed)
        assertNull(viewModel.state.value.undoState)
        collector.cancel()
    }

    @Test
    fun `drive-only controller stays selectable and grant removal judges each carrier independently`() =
        runTest(testDispatcher) {
            val sharedId = "shared-1"
            val driveOnlyId = "drive-only"
            val sharedDev = createSftpRendezvousDevice(sharedId, "Laptop", "fms-windows", e2eKem = "k1")
            val driveDev = createSftpRendezvousDevice(driveOnlyId, "Phone", "fms-android", e2eKem = "k2")
            val handler = fakeHandler("status") { true }
            val grantsFlow = MutableStateFlow(
                listOf(
                    RemoteControllerGrant.defaultFor(sharedId, "Laptop", listOf(handler.spec), RemoteTransport.SERVER),
                    RemoteControllerGrant.defaultFor(sharedId, "Laptop", listOf(handler.spec), RemoteTransport.VIA_GD),
                    RemoteControllerGrant.defaultFor(
                        driveOnlyId,
                        "Phone",
                        listOf(handler.spec),
                        RemoteTransport.VIA_GD,
                    ),
                ),
            )
            val directoryFlow = MutableStateFlow(
                ExternalControlDirectory(
                    devices = listOf(sharedDev),
                    controllers = listOf(
                        RemoteControlController(sharedDev, RemoteTransport.SERVER),
                        RemoteControlController(driveDev, RemoteTransport.VIA_GD),
                    ),
                    checked = true,
                    reachable = true,
                    complete = true,
                    driveChecked = true,
                    driveComplete = true,
                    driveChangedKeys = setOf(sharedId),
                ),
            )
            val manage = mockk<ManageRemoteControlUseCase>(relaxed = true) {
                every { listening } returns flowOf(true)
                every { grants } returns grantsFlow
                every { newDeviceTemplates } returns flowOf(emptyMap())
                every { recentLog } returns flowOf(emptyList())
                every { refusalReofferDismissed } returns flowOf(true)
                every { optedInViaPrompt } returns flowOf(false)
                every { offeredDeviceIds } returns flowOf(emptySet())
                // As in the repository, a revoke drops the grant, so the next state emission no longer judges it.
                coEvery { revoke(any(), any()) } answers {
                    val key = RemoteControllerKey(firstArg(), secondArg())
                    grantsFlow.update { held -> held.filterNot { it.key == key } }
                }
            }
            val directoryManager = mockk<ExternalControlDirectoryManager> {
                every { observe() } returns directoryFlow
            }
            val consent = mockk<RemoteCommandConsentNotifier> {
                every { prompt } returns MutableStateFlow(null)
            }
            val viewModel = ExternalControlViewModel(manage, directoryManager, consent, setOf(handler), questions)
            val collector = backgroundScope.launch(testDispatcher) { viewModel.state.collect {} }

            assertEquals(
                listOf(
                    RemoteControllerKey(sharedId, RemoteTransport.SERVER),
                    RemoteControllerKey(driveOnlyId, RemoteTransport.VIA_GD),
                ),
                viewModel.state.value.directory.controllers.map { it.key },
            )
            coVerify(exactly = 1) { manage.revoke(sharedId, RemoteTransport.VIA_GD) }
            coVerify(exactly = 0) { manage.revoke(sharedId, RemoteTransport.SERVER) }
            coVerify(exactly = 0) { manage.revoke(driveOnlyId, RemoteTransport.VIA_GD) }
            collector.cancel()
        }

    @Test
    fun `W22 new-devices picker persists bulk-all-to-all applies and undoes atomically and suppresses manual offer`() =
        runTest(testDispatcher) {
            val dev1 = createSftpRendezvousDevice("d1", "Home PC", "fms-windows", e2eKem = "k1")
            val d1Key = RemoteControllerKey("d1", RemoteTransport.SERVER)
            val handler = fakeHandler("status") { true }
            val templatesFlow = MutableStateFlow<Map<RemoteTransport, Map<String, RemoteAccessLevel>>>(
                mapOf(RemoteTransport.SERVER to mapOf("status" to RemoteAccessLevel.ALWAYS)),
            )
            val manage = mockk<ManageRemoteControlUseCase>(relaxed = true) {
                every { listening } returns flowOf(true)
                every { grants } returns flowOf(emptyList())
                every { newDeviceTemplates } returns templatesFlow
                every { recentLog } returns flowOf(emptyList())
                every { refusalReofferDismissed } returns flowOf(true)
                every { optedInViaPrompt } returns flowOf(true)
                every { offeredDeviceIds } returns flowOf(emptySet())
            }
            val directoryManager = mockk<ExternalControlDirectoryManager> {
                every { observe() } returns flowOf(
                    ExternalControlDirectory(devices = listOf(dev1), checked = true, reachable = true),
                )
            }
            val consent = mockk<RemoteCommandConsentNotifier> {
                every { prompt } returns MutableStateFlow(null)
            }
            val viewModel = ExternalControlViewModel(manage, directoryManager, consent, setOf(handler), questions)
            val collector = backgroundScope.launch(testDispatcher) { viewModel.state.collect {} }

            assertNull(viewModel.state.value.newDeviceOffer)
            viewModel.selectPickerTarget(ExternalControlPickerTarget.NewDevices)
            assertEquals(ExternalControlPickerTarget.NewDevices, viewModel.state.value.pickerTarget)

            val groups = RemoteCommandGrantTable.buildGroups(listOf(handler.spec))
            val plan = RemoteCommandGrantTable.planAllToAll(
                groups = groups,
                allControllers = listOf(RemoteControllerTargetRef(d1Key, "Home PC")),
                grantsByKey = emptyMap(),
                activeTransports = listOf(RemoteTransport.SERVER),
                templatesByTransport = emptyMap(),
                allSpecs = listOf(handler.spec),
            )
            viewModel.applyGrantPlan(plan)
            assertEquals(plan.changedCellCount, viewModel.state.value.undoState?.changedCount)
            coVerify(exactly = 1) { manage.applyGrantChanges(plan.updates, plan.templateUpdates) }

            viewModel.undoLastChange()
            assertNull(viewModel.state.value.undoState)
            coVerify(exactly = 1) { manage.restoreGrantSnapshots(plan.beforeSnapshots, plan.beforeTemplates) }
            collector.cancel()
        }

    private fun fakeHandler(name: String, isAvailable: () -> Boolean) = object : RemoteVerbHandler {
        override val spec = RemoteVerbSpec(
            name = name,
            summary = "Summary for $name",
            riskClass = RemoteRiskClass.SAFE,
            confirm = RemoteConfirm.GRANT,
        )

        override fun available(): Boolean = isAvailable()

        override fun describe(context: Context, args: JsonObject): String = spec.summary

        override suspend fun run(args: JsonObject): RemoteCommandAnswer = RemoteCommandAnswer.done()
    }
}
