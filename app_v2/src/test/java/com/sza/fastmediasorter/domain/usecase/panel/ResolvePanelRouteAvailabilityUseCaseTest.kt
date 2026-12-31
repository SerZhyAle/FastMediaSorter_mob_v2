package com.sza.fastmediasorter.domain.usecase.panel

import android.content.Context
import com.sza.fastmediasorter.core.capability.CapabilityAvailability
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.core.panel.InternalRouteCatalog
import com.sza.fastmediasorter.domain.filler.FillerPendingCleanup
import com.sza.fastmediasorter.domain.launcher.LauncherModeContract
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.programs.ProgramsSettings
import com.sza.fastmediasorter.domain.networkmonitor.NetworkMonitorContract
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * S1856: the availability chain is the single source of truth every launch surface reads, so a route
 * that declares itself always-enabled silently defeats its own settings toggle. These tests pin the
 * calculator's two halves - it reads its toggle, and it names the setting a disabled route opens.
 */
class ResolvePanelRouteAvailabilityUseCaseTest {

    private fun useCaseFor(
        settings: AppSettings,
        wearBridge: Boolean = false,
        launcherAvailable: Boolean = false,
        pendingCleanup: Boolean = false,
        cloudAvailable: Boolean = false,
    ): ResolvePanelRouteAvailabilityUseCase =
        ResolvePanelRouteAvailabilityUseCase(
            context = mockk<Context>(relaxed = true),
            capability = CapabilityAvailability(
                if (cloudAvailable) setOf(CapabilityAvailability.CAP_CLOUD) else emptySet(),
            ),
            settingsRepository = mockk<SettingsRepository> {
                every { getSettings() } returns flowOf(settings)
            },
            mediaCapabilities = mockk<MediaCapabilities>(relaxed = true) {
                every { supportsWearCompanion } returns wearBridge
            },
            networkMonitorContract = mockk<NetworkMonitorContract>(relaxed = true),
            launcherModeContract = mockk<LauncherModeContract> {
                every { isAvailableInBuild } returns launcherAvailable
            },
            screenVideoRecordingControllers = emptySet(),
            fillerPendingCleanup = object : FillerPendingCleanup {
                override val hasPending: StateFlow<Boolean> = MutableStateFlow(pendingCleanup)
            },
        )

    @Test
    fun `filler is launchable with the default settings`() = runBlocking {
        assertTrue(useCaseFor(AppSettings()).invoke(InternalRouteCatalog.KEY_FILLER).isLaunchable)
    }

    @Test
    fun `switched-off filler with no leftovers is not launchable but stays in the build`() = runBlocking {
        val availability = useCaseFor(AppSettings(programs = ProgramsSettings(enableFiller = false)))
            .invoke(InternalRouteCatalog.KEY_FILLER)
        assertFalse(availability.isLaunchable)
        assertTrue(availability.availableInBuild)
    }

    @Test
    fun `switched-off filler stays launchable while leftovers await cleanup`() = runBlocking {
        val availability =
            useCaseFor(AppSettings(programs = ProgramsSettings(enableFiller = false)), pendingCleanup = true)
                .invoke(InternalRouteCatalog.KEY_FILLER)
        assertTrue(availability.isLaunchable)
    }

    @Test
    fun `filler route names a settings intent for a switched-off tile`() {
        assertNotNull(InternalRouteCatalog.byKey(InternalRouteCatalog.KEY_FILLER)?.settingsIntent)
    }

    @Test
    fun `all apps is offered only when the launcher is available`() = runBlocking {
        val enabled = useCaseFor(AppSettings(), launcherAvailable = true)
            .invoke(InternalRouteCatalog.KEY_ALL_APPS)
        val disabled = useCaseFor(AppSettings(), launcherAvailable = false)
            .invoke(InternalRouteCatalog.KEY_ALL_APPS)
        assertTrue(enabled.isLaunchable)
        assertFalse(disabled.availableInBuild)
    }

    @Test
    fun `calculator is launchable only while its own toggle is on`() = runBlocking {
        val enabled = useCaseFor(AppSettings(programs = ProgramsSettings(enableCalculator = true)))
            .invoke(InternalRouteCatalog.KEY_CALCULATOR)
        assertTrue("an enabled calculator launches", enabled.isLaunchable)

        val disabled = useCaseFor(AppSettings(programs = ProgramsSettings(enableCalculator = false)))
            .invoke(InternalRouteCatalog.KEY_CALCULATOR)
        assertFalse("a disabled calculator must not launch", disabled.isLaunchable)
    }

    @Test
    fun `a disabled calculator stays compiled in rather than vanishing`() = runBlocking {
        val disabled = useCaseFor(AppSettings(programs = ProgramsSettings(enableCalculator = false)))
            .invoke(InternalRouteCatalog.KEY_CALCULATOR)
        // The picker hides what is absent from the build and only flags what the user switched off,
        // so collapsing "off" into "not built" would remove the route from the picker entirely.
        assertTrue("the calculator ships in every flavor", disabled.availableInBuild)
    }

    @Test
    fun `the wear companion needs both the watch bridge and its own switch`() = runBlocking {
        val both = useCaseFor(AppSettings(programs = ProgramsSettings(enableWearCompanion = true)), wearBridge = true)
            .invoke(InternalRouteCatalog.KEY_WEAR_COMPANION)
        assertTrue("bridge plus switch launches", both.isLaunchable)

        val switchOff =
            useCaseFor(AppSettings(programs = ProgramsSettings(enableWearCompanion = false)), wearBridge = true)
                .invoke(InternalRouteCatalog.KEY_WEAR_COMPANION)
        assertFalse("a switched-off companion must not launch", switchOff.isLaunchable)
        assertTrue("the build still carries it, so the picker may offer it", switchOff.availableInBuild)
    }

    @Test
    fun `a build without the watch bridge does not carry the companion at all`() = runBlocking {
        val noBridge =
            useCaseFor(AppSettings(programs = ProgramsSettings(enableWearCompanion = true)), wearBridge = false)
                .invoke(InternalRouteCatalog.KEY_WEAR_COMPANION)
        // A stored switch survives a move to lite, photos or vr, so reading it alone would offer a tile
        // that nothing in the build can open.
        assertFalse("no bridge means the route is absent from the build", noBridge.availableInBuild)
        assertFalse("and it must not launch whatever the stored switch says", noBridge.isLaunchable)
    }

    /**
     * FMSAND-5692 (revising S3337): raw [AppSettings] defaults keep `enableBroadcasting = false` for
     * non-phone profiles and explicit opt-out, while phone and tablet profiles enable it via
     * `device_profile_presets.csv`. This pins that the declared default reaches the menu gate untouched
     * and that `enableBroadcasting` remains the route's sole runtime axis.
     */
    @Test
    fun `broadcasting follows its runtime switch on declared defaults`() = runBlocking {
        val disabled = useCaseFor(AppSettings()).invoke(InternalRouteCatalog.KEY_BROADCAST)
        assertFalse("raw AppSettings defaults keep broadcasting off until preset or enabled", disabled.isLaunchable)

        val switchedOn = useCaseFor(AppSettings(enableBroadcasting = true))
            .invoke(InternalRouteCatalog.KEY_BROADCAST)
        // Compared against the build axis rather than asserted true: a flavor without streams carries no
        // broadcast route at all, and this test runs in whichever variant the suite was launched for.
        assertEquals(
            "the stored switch is the route's only runtime axis",
            switchedOn.availableInBuild,
            switchedOn.isLaunchable,
        )
    }

    @Test
    fun `the wear companion route names the setting a disabled tile opens`() {
        val route = InternalRouteCatalog.byKey(InternalRouteCatalog.KEY_WEAR_COMPANION)
        assertNotNull("the wear companion route is missing from the catalog", route)
        assertNotNull("a disabled route dead-ends unless it names its setting", route?.settingsIntent)
    }

    @Test
    fun `the calculator route names the setting a disabled tile opens`() {
        val route = InternalRouteCatalog.byKey(InternalRouteCatalog.KEY_CALCULATOR)
        assertNotNull("the calculator route is missing from the catalog", route)
        // Both launch paths fall through to a refusal when a compiled-but-disabled route declares no
        // settings intent, which would turn the tile from wrongly-launching into silently inert.
        assertNotNull("a disabled route dead-ends unless it names its setting", route?.settingsIntent)
    }

    @Test
    fun `ticket composer is launchable only when cloud capability is compiled in`() = runBlocking {
        val enabled = useCaseFor(AppSettings(), cloudAvailable = true)
            .invoke(InternalRouteCatalog.KEY_TICKET_COMPOSER)
        val disabled = useCaseFor(AppSettings(), cloudAvailable = false)
            .invoke(InternalRouteCatalog.KEY_TICKET_COMPOSER)

        assertTrue("cloud-enabled builds must offer the ticket composer route", enabled.availableInBuild)
        assertTrue("ticket composer has no off-switch so it launches whenever compiled in", enabled.isLaunchable)
        assertFalse("non-cloud builds must not offer the ticket composer route", disabled.availableInBuild)
        assertFalse("non-cloud builds must not launch the ticket composer route", disabled.isLaunchable)
        assertNotNull(
            "ticket composer route must be registered in InternalRouteCatalog",
            InternalRouteCatalog.byKey(InternalRouteCatalog.KEY_TICKET_COMPOSER),
        )
    }
}
