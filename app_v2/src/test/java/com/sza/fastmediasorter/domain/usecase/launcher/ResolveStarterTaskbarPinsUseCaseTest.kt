package com.sza.fastmediasorter.domain.usecase.launcher

import com.sza.fastmediasorter.domain.model.launcher.LauncherCellCommand
import com.sza.fastmediasorter.domain.repository.LaunchStats
import com.sza.fastmediasorter.domain.usecase.launcher.ResolveStarterTaskbarPinsUseCase.MessengerCandidate
import com.sza.fastmediasorter.domain.usecase.launcher.ResolveStarterTaskbarPinsUseCase.StarterAppSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@Suppress("FunctionNaming")
class ResolveStarterTaskbarPinsUseCaseTest {

    @Test
    fun `phone snapshot pins default apps, up to 3 messengers by recency, and gallery in order`() {
        val snapshot = phoneSnapshot(
            messengers = listOf(
                MessengerCandidate(PKG_SIGNAL, UPDATE_OLD),
                MessengerCandidate(PKG_VIBER, UPDATE_MID),
                MessengerCandidate(PKG_WHATSAPP, UPDATE_RECENT),
                MessengerCandidate(PKG_TELEGRAM, UPDATE_OLDEST),
            ),
        )
        val stats = mapOf(
            LauncherCellCommand.App(PKG_TELEGRAM).encode() to LaunchStats(COUNT_LOW, LAUNCH_LATEST),
            LauncherCellCommand.App(PKG_VIBER).encode() to LaunchStats(COUNT_HIGH, LAUNCH_OLDER),
        )

        val selected = ResolveStarterTaskbarPinsUseCase.selectStarterPackages(
            snapshot = snapshot,
            launchStats = stats,
        )

        assertEquals(
            listOf(
                PKG_DIALER,
                PKG_MESSAGES,
                PKG_BROWSER,
                PKG_CAMERA,
                PKG_TELEGRAM,
                PKG_VIBER,
                PKG_WHATSAPP,
                PKG_GALLERY,
            ),
            selected,
        )
    }

    @Test
    fun `device without telephony skips dialer and messages`() {
        val snapshot = phoneSnapshot(
            hasTelephony = false,
            messengers = listOf(MessengerCandidate(PKG_TELEGRAM, UPDATE_RECENT)),
        )

        val selected = ResolveStarterTaskbarPinsUseCase.selectStarterPackages(snapshot)

        assertEquals(
            listOf(PKG_BROWSER, PKG_CAMERA, PKG_TELEGRAM, PKG_GALLERY),
            selected,
        )
    }

    @Test
    fun `unusable, own, and android resolver packages are skipped without duplicates`() {
        val snapshot = StarterAppSnapshot(
            hasTelephony = true,
            dialerPackage = ANDROID_RESOLVER,
            messagesPackage = OWN_PKG,
            browserPackage = PKG_BROWSER,
            cameraPackage = PKG_BROWSER,
            galleryPackage = UNLAUNCHABLE_PKG,
            messengers = listOf(MessengerCandidate(PKG_BROWSER, UPDATE_RECENT)),
            launchablePackages = setOf(PKG_BROWSER),
            ownPackage = OWN_PKG,
        )

        val selected = ResolveStarterTaskbarPinsUseCase.selectStarterPackages(snapshot)

        assertEquals(listOf(PKG_BROWSER), selected)
    }

    @Test
    fun `empty snapshot yields empty list`() {
        val snapshot = StarterAppSnapshot(
            hasTelephony = false,
            dialerPackage = null,
            messagesPackage = null,
            browserPackage = null,
            cameraPackage = null,
            galleryPackage = null,
            messengers = emptyList(),
            launchablePackages = emptySet(),
            ownPackage = OWN_PKG,
        )

        val selected = ResolveStarterTaskbarPinsUseCase.selectStarterPackages(snapshot)

        assertTrue(selected.isEmpty())
    }

    @Test
    fun `includeFrequentApps completes empty reset with recent-weeks top apps`() {
        val snapshot = phoneSnapshot(
            hasTelephony = false,
            messengers = emptyList(),
            extraLaunchable = setOf(PKG_MAPS, PKG_MAIL, PKG_NOTES, PKG_STALE),
        )
        val now = NOW_MILLIS
        val stats = mapOf(
            LauncherCellCommand.App(PKG_BROWSER).encode() to LaunchStats(COUNT_HIGH, now - ONE_DAY_MS),
            LauncherCellCommand.App(PKG_MAIL).encode() to LaunchStats(COUNT_HIGH, now - TWO_DAYS_MS),
            LauncherCellCommand.App(PKG_MAPS).encode() to LaunchStats(COUNT_MID, now - ONE_DAY_MS),
            LauncherCellCommand.App(PKG_NOTES).encode() to LaunchStats(COUNT_LOW, now - TWO_DAYS_MS),
            LauncherCellCommand.App(PKG_STALE).encode() to LaunchStats(COUNT_MAX, now - STALE_AGE_MS),
        )

        val selected = ResolveStarterTaskbarPinsUseCase.selectStarterPackages(
            snapshot = snapshot,
            launchStats = stats,
            includeFrequentApps = true,
            nowMillis = now,
        )

        assertEquals(
            listOf(PKG_BROWSER, PKG_CAMERA, PKG_GALLERY, PKG_MAIL, PKG_MAPS, PKG_NOTES),
            selected,
        )
    }

    private fun phoneSnapshot(
        hasTelephony: Boolean = true,
        messengers: List<MessengerCandidate> = emptyList(),
        extraLaunchable: Set<String> = emptySet(),
    ): StarterAppSnapshot {
        val base = setOf(PKG_DIALER, PKG_MESSAGES, PKG_BROWSER, PKG_CAMERA, PKG_GALLERY) +
            messengers.map { it.packageName } +
            extraLaunchable
        return StarterAppSnapshot(
            hasTelephony = hasTelephony,
            dialerPackage = PKG_DIALER,
            messagesPackage = PKG_MESSAGES,
            browserPackage = PKG_BROWSER,
            cameraPackage = PKG_CAMERA,
            galleryPackage = PKG_GALLERY,
            messengers = messengers,
            launchablePackages = base,
            ownPackage = OWN_PKG,
        )
    }

    private companion object {
        const val OWN_PKG = "com.sza.fastmediasorter"
        const val ANDROID_RESOLVER = "android"
        const val UNLAUNCHABLE_PKG = "com.vendor.hidden"
        const val PKG_DIALER = "com.samsung.android.dialer"
        const val PKG_MESSAGES = "com.samsung.android.messaging"
        const val PKG_BROWSER = "com.android.chrome"
        const val PKG_CAMERA = "com.sec.android.app.camera"
        const val PKG_GALLERY = "com.sec.android.gallery3d"
        const val PKG_TELEGRAM = "org.telegram.messenger"
        const val PKG_VIBER = "com.viber.voip"
        const val PKG_WHATSAPP = "com.whatsapp"
        const val PKG_SIGNAL = "org.thoughtcrime.securesms"
        const val PKG_MAPS = "com.google.android.apps.maps"
        const val PKG_MAIL = "com.google.android.gm"
        const val PKG_NOTES = "com.google.android.keep"
        const val PKG_STALE = "com.example.stale"

        const val UPDATE_OLDEST = 100L
        const val UPDATE_OLD = 200L
        const val UPDATE_MID = 300L
        const val UPDATE_RECENT = 400L

        const val NOW_MILLIS = 10_000_000_000L
        const val ONE_DAY_MS = 86_400_000L
        const val TWO_DAYS_MS = 172_800_000L
        const val STALE_AGE_MS = 35L * 86_400_000L
        const val LAUNCH_OLDER = 9_500_000_000L
        const val LAUNCH_LATEST = 9_900_000_000L

        const val COUNT_LOW = 2
        const val COUNT_MID = 5
        const val COUNT_HIGH = 10
        const val COUNT_MAX = 99
    }
}
