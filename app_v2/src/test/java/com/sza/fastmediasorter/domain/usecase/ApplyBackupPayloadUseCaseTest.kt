package com.sza.fastmediasorter.domain.usecase

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import androidx.room.withTransaction
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.data.local.db.AppDatabase
import com.sza.fastmediasorter.data.local.db.CryptoHelper
import com.sza.fastmediasorter.data.local.db.FavoritesDao
import com.sza.fastmediasorter.data.local.db.LauncherCellDao
import com.sza.fastmediasorter.data.local.db.LauncherCellEntity
import com.sza.fastmediasorter.data.local.db.LauncherJournalDao
import com.sza.fastmediasorter.data.local.db.LauncherJournalEntity
import com.sza.fastmediasorter.data.local.db.LauncherLaunchStatsDao
import com.sza.fastmediasorter.data.local.db.LauncherLaunchStatsEntity
import com.sza.fastmediasorter.data.local.db.NetworkCredentialsEntity
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.BackupExchangeAccount
import com.sza.fastmediasorter.domain.model.BackupHostPort
import com.sza.fastmediasorter.domain.model.BackupLauncherRecent
import com.sza.fastmediasorter.domain.model.BackupPreference
import com.sza.fastmediasorter.domain.model.HostPort
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.SettingsBackupDocument
import com.sza.fastmediasorter.domain.model.SettingsRestoreMode
import com.sza.fastmediasorter.domain.model.SettingsSnapshot
import com.sza.fastmediasorter.domain.model.SharedSettingValue
import com.sza.fastmediasorter.domain.model.SharedSettingsEnvelope
import com.sza.fastmediasorter.domain.repository.LauncherJournalRepository
import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import com.sza.fastmediasorter.domain.repository.RawSettingsRepository
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.ScheduledOperationRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.repository.StatisticsRepository
import com.sza.fastmediasorter.testing.createAppSettings
import com.sza.fastmediasorter.testing.createMediaResource
import com.sza.fastmediasorter.testing.createScheduledOperation
import com.sza.fastmediasorter.util.getPackageInfoCompat
import com.sza.fastmediasorter.worker.WorkManagerScheduler
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ApplyBackupPayloadUseCaseTest {

    private val context = mockk<Context>(relaxed = true)
    private val packageManager = mockk<PackageManager>(relaxed = true)
    private val db = mockk<AppDatabase>()
    private val settingsRepository = mockk<SettingsRepository>()
    private val statisticsRepository = mockk<StatisticsRepository>(relaxed = true)
    private val rawSettingsRepository = mockk<RawSettingsRepository>(relaxed = true)
    private val resourceRepository = mockk<ResourceRepository>(relaxed = true)
    private val favoritesDao = mockk<FavoritesDao>(relaxed = true)
    private val scheduledRepo = mockk<ScheduledOperationRepository>(relaxed = true)
    private val credentialsRepository = mockk<NetworkCredentialsRepository>(relaxed = true)
    private val launcherCellDao = mockk<LauncherCellDao>(relaxed = true)
    private val launcherJournalDao = mockk<LauncherJournalDao>(relaxed = true)
    private val launcherLaunchStatsDao = mockk<LauncherLaunchStatsDao>(relaxed = true)
    private val workManagerScheduler = mockk<WorkManagerScheduler>(relaxed = true)

    private lateinit var useCase: ApplyBackupPayloadUseCase

    @Before
    fun setup() {
        mockkStatic("androidx.room.RoomDatabaseKt")
        mockkStatic("com.sza.fastmediasorter.util.PackageManagerCompatKt")
        // The shared-envelope apply reads the interface language through StrictModeHelper, whose
        // android.jar StrictMode builders return null on the JVM; "en" is also what a REPLACE without a
        // language key resolves to, so no test here re-creates an activity stack.
        mockkObject(LocaleHelper)
        every { LocaleHelper.getLanguage(any()) } returns "en"
        every { LocaleHelper.applyLanguageLive(any(), any()) } just Runs

        coEvery { db.withTransaction(any<suspend () -> Any?>()) } answers {
            runBlocking { secondArg<suspend () -> Any?>().invoke() }
        }

        every { context.packageManager } returns packageManager
        every { db.favoritesDao() } returns favoritesDao
        every { db.launcherCellDao() } returns launcherCellDao
        every { settingsRepository.getSettings() } returns flowOf(createAppSettings())
        coEvery { settingsRepository.setStatisticsEnabled(any()) } just Runs
        coEvery { settingsRepository.updateSettings(any<AppSettings>()) } just Runs
        coEvery { settingsRepository.updateSettings(any<suspend (AppSettings) -> AppSettings>()) } coAnswers {
            firstArg<suspend (AppSettings) -> AppSettings>().invoke(createAppSettings())
        }

        useCase = ApplyBackupPayloadUseCase(
            context = context,
            db = db,
            settingsRepository = settingsRepository,
            setStatisticsCollectionEnabled = SetStatisticsCollectionEnabledUseCase(
                settings = settingsRepository,
                statistics = statisticsRepository,
            ),
            rawSettingsRepository = rawSettingsRepository,
            resourceRepository = resourceRepository,
            scheduledOperationRepository = scheduledRepo,
            credentialsRepository = credentialsRepository,
            workManagerScheduler = workManagerScheduler,
            ioDispatcher = Dispatchers.Unconfined
        )
    }

    @After
    fun tearDown() {
        unmockkObject(LocaleHelper)
    }

    @Test
    fun `apply launcher cells restores valid shortcuts and filters uninstalled apps`() = runTest {
        val installedApp = BackupLauncherCell(
            orientation = "PORTRAIT",
            rowIndex = 0,
            colIndex = 0,
            spanW = 1,
            spanH = 1,
            kind = "SHORTCUT",
            target = "app:com.installed.app"
        )
        val missingApp = BackupLauncherCell(
            orientation = "PORTRAIT",
            rowIndex = 0,
            colIndex = 1,
            spanW = 1,
            spanH = 1,
            kind = "SHORTCUT",
            target = "app:com.missing.app"
        )
        val sectionHeader = BackupLauncherCell(
            orientation = "PORTRAIT",
            rowIndex = 1,
            colIndex = 0,
            spanW = 4,
            spanH = 1,
            kind = "SECTION",
            target = "sec:app_functions"
        )

        every { packageManager.getPackageInfoCompat("com.installed.app", 0) } returns PackageInfo()
        every {
            packageManager.getPackageInfoCompat("com.missing.app", 0)
        } throws PackageManager.NameNotFoundException()

        val payload = BackupPayload(
            version = BackupPayload.CURRENT_VERSION,
            launcherCells = listOf(installedApp, missingApp, sectionHeader)
        )

        val insertedSlot = slot<List<LauncherCellEntity>>()
        coEvery { launcherCellDao.insertAll(capture(insertedSlot)) } just Runs

        val summary = useCase(payload)

        coVerify { launcherCellDao.deleteAll() }
        assertEquals(2, summary.launcherCellsRestored)
        assertEquals(2, insertedSlot.captured.size)
        assertEquals("app:com.installed.app", insertedSlot.captured[0].target)
        assertEquals("sec:app_functions", insertedSlot.captured[1].target)
    }

    @Test
    fun `apply launcher recents keeps newer local launches and takes the larger count`() = runTest {
        every { db.launcherJournalDao() } returns launcherJournalDao
        every { db.launcherLaunchStatsDao() } returns launcherLaunchStatsDao
        coEvery { launcherJournalDao.getAllSync() } returns listOf(
            LauncherJournalEntity(id = 1, target = TARGET_LOCAL_NEWER, launchedAt = 5_000L)
        )
        coEvery { launcherLaunchStatsDao.getAllSync() } returns listOf(
            LauncherLaunchStatsEntity(TARGET_LOCAL_NEWER, launchCount = 2, lastLaunchedAt = 5_000L)
        )
        val inserted = mutableListOf<LauncherJournalEntity>()
        coEvery { launcherJournalDao.insert(capture(inserted)) } just Runs
        val stats = slot<List<LauncherLaunchStatsEntity>>()
        coEvery { launcherLaunchStatsDao.upsertAll(capture(stats)) } just Runs

        val payload = BackupPayload(
            launcherRecents = listOf(
                BackupLauncherRecent(TARGET_LOCAL_NEWER, lastLaunchedAt = 1_000L, launchCount = 9),
                BackupLauncherRecent(TARGET_ONLY_IN_BACKUP, lastLaunchedAt = 2_000L, launchCount = 4),
            )
        )

        val summary = useCase(payload)

        assertEquals(1, summary.launcherRecentsRestored)
        assertEquals(listOf(TARGET_ONLY_IN_BACKUP), inserted.map { it.target })
        val merged = stats.captured.associateBy { it.target }
        assertEquals(9, merged.getValue(TARGET_LOCAL_NEWER).launchCount)
        assertEquals(5_000L, merged.getValue(TARGET_LOCAL_NEWER).lastLaunchedAt)
        assertEquals(4, merged.getValue(TARGET_ONLY_IN_BACKUP).launchCount)
        coVerify(exactly = 0) { launcherJournalDao.deleteAll() }
        coVerify { launcherJournalDao.trim(LauncherJournalRepository.MAX_RECENT_PROGRAMS) }
    }

    @Test
    fun `apply launcher recents into an empty database recreates rows and counters`() = runTest {
        every { db.launcherJournalDao() } returns launcherJournalDao
        every { db.launcherLaunchStatsDao() } returns launcherLaunchStatsDao
        coEvery { launcherJournalDao.getAllSync() } returns emptyList()
        coEvery { launcherLaunchStatsDao.getAllSync() } returns emptyList()
        val inserted = mutableListOf<LauncherJournalEntity>()
        coEvery { launcherJournalDao.insert(capture(inserted)) } just Runs
        val stats = slot<List<LauncherLaunchStatsEntity>>()
        coEvery { launcherLaunchStatsDao.upsertAll(capture(stats)) } just Runs

        val summary = useCase(
            BackupPayload(
                launcherRecents = listOf(
                    BackupLauncherRecent(TARGET_LOCAL_NEWER, lastLaunchedAt = 1_000L, launchCount = 3),
                    BackupLauncherRecent(TARGET_ONLY_IN_BACKUP, lastLaunchedAt = 2_000L, launchCount = 1),
                )
            )
        )

        assertEquals(2, summary.launcherRecentsRestored)
        assertEquals(2, inserted.size)
        assertEquals(2, stats.captured.size)
    }

    @Test
    fun `S4238 exchange accounts reach the repository and a missing section is tolerated`() = runTest {
        val accounts = listOf(BackupExchangeAccount("exchange.example.org", 8443, "alice"))
        coEvery { rawSettingsRepository.importExchangeAccounts(accounts) } returns 1

        useCase(BackupPayload(exchangeAccounts = accounts))
        useCase(BackupPayload(exchangeAccounts = null))
        useCase(BackupPayload(exchangeAccounts = emptyList()))

        coVerify(exactly = 1) { rawSettingsRepository.importExchangeAccounts(any()) }
    }

    @Test
    fun `S4238 update from a copy without exchange fields keeps the binding the pin and the paths`() = runTest {
        val existing = createMediaResource(id = 11L, path = "sftp://h:2222/Photos", type = ResourceType.SFTP).copy(
            hostKeyFingerprint = "SHA256:held",
            altAccessPaths = listOf(HostPort("tunnel.example", 8443)),
            exchangeAccount = "acc",
            exchangeResourceId = "res-1"
        )
        coEvery { resourceRepository.getAllResourcesSync() } returns listOf(existing)
        val updated = slot<MediaResource>()
        coEvery { resourceRepository.updateResource(capture(updated)) } just Runs

        useCase(
            BackupPayload(resources = listOf(BackupResource(name = "Photos", path = existing.path, type = "SFTP")))
        )

        assertEquals(11L, updated.captured.id)
        assertEquals("SHA256:held", updated.captured.hostKeyFingerprint)
        assertEquals(existing.altAccessPaths, updated.captured.altAccessPaths)
        assertEquals("acc", updated.captured.exchangeAccount)
        assertEquals("res-1", updated.captured.exchangeResourceId)
    }

    @Test
    fun `S5115 a restore neither changes nor clears the PIN of a protected resource`() = runTest {
        val existing = createMediaResource(id = 13L, path = "/dcim", type = ResourceType.LOCAL).copy(accessPin = "0420")
        coEvery { resourceRepository.getAllResourcesSync() } returns listOf(existing)
        val updated = mutableListOf<MediaResource>()
        coEvery { resourceRepository.updateResource(capture(updated)) } just Runs

        listOf(null, "9999").forEach { incoming ->
            useCase(
                BackupPayload(
                    resources = listOf(
                        BackupResource(name = "Camera", path = existing.path, type = "LOCAL", accessPin = incoming)
                    )
                )
            )
        }

        assertEquals(listOf("0420", "0420"), updated.map { it.accessPin })
        assertTrue(updated.all { it.pinRequired })
    }

    @Test
    fun `S4238 a copy that carries the exchange identity matches the row by it when the path changed`() = runTest {
        val existing = createMediaResource(id = 12L, path = "sftp://old:2222/Photos", type = ResourceType.SFTP).copy(
            exchangeAccount = "acc",
            exchangeResourceId = "res-1"
        )
        coEvery { resourceRepository.getAllResourcesSync() } returns listOf(existing)
        val updated = slot<MediaResource>()
        coEvery { resourceRepository.updateResource(capture(updated)) } just Runs

        val summary = useCase(
            BackupPayload(
                resources = listOf(
                    BackupResource(
                        name = "Photos",
                        path = "sftp://new:2222/Photos",
                        type = "SFTP",
                        hostKeyFingerprint = "SHA256:fresh",
                        altAccessPaths = listOf(BackupHostPort("tunnel.example", 8443)),
                        exchangeAccount = "acc",
                        exchangeResourceId = "res-1"
                    )
                )
            )
        )

        assertEquals(1, summary.resourcesUpdated)
        assertEquals(0, summary.resourcesAdded)
        assertEquals(12L, updated.captured.id)
        assertEquals("sftp://new:2222/Photos", updated.captured.path)
        assertEquals("SHA256:fresh", updated.captured.hostKeyFingerprint)
        assertEquals(listOf(HostPort("tunnel.example", 8443)), updated.captured.altAccessPaths)
    }

    @Test
    fun `S4350 restored enabled operations are queued through the paused-aware call only`() = runTest {
        val src = createMediaResource(id = 5L, path = "/src", type = ResourceType.LOCAL)
        val dst = createMediaResource(id = 6L, path = "/dst", type = ResourceType.LOCAL)
        coEvery { resourceRepository.getAllResourcesSync() } returns listOf(src, dst)
        val stored = createScheduledOperation(id = 7L, sourceResourceId = 5L, targetResourceId = 6L)
        coEvery { scheduledRepo.upsert(any()) } returns stored.id
        coEvery { scheduledRepo.getById(stored.id) } returns stored

        useCase(
            BackupPayload(
                scheduledOperations = listOf(
                    BackupScheduledOperation(
                        sourceResourcePath = "/src",
                        sourceResourceType = "LOCAL",
                        operationType = "COPY",
                        targetResourcePath = "/dst",
                        targetResourceType = "LOCAL"
                    )
                )
            )
        )

        coVerify(exactly = 1) { workManagerScheduler.scheduleOperationUnlessPaused(stored) }
        coVerify(exactly = 0) { workManagerScheduler.scheduleOperation(any()) }
    }

    @Test
    fun `S5118 a failed database step returns the previous settings`() = runTest {
        val snapshot = SettingsSnapshot(listOf(BackupPreference("theme", "S", "dark")), emptySet())
        coEvery { rawSettingsRepository.saveSnapshot() } returns snapshot
        coEvery { resourceRepository.getAllResourcesSync() } throws IllegalStateException("database is full")

        val result = runCatching { useCase(BackupPayload(resources = emptyList())) }

        assertTrue(result.isFailure)
        coVerify(exactly = 1) { rawSettingsRepository.restoreSnapshot(snapshot) }
    }

    @Test
    fun `S5118 nothing is written when the snapshot fails`() = runTest {
        coEvery { rawSettingsRepository.saveSnapshot() } throws IllegalStateException("full")
        val entries = listOf(BackupPreference("theme", "S", "dark"))

        val result = runCatching { useCase(BackupPayload(rawSettings = entries, resources = emptyList())) }

        assertTrue(result.isFailure)
        coVerify(exactly = 0) { rawSettingsRepository.importAll(any()) }
        coVerify(exactly = 0) { resourceRepository.getAllResourcesSync() }
    }

    @Test
    fun `S5118 merge writes stored entries only and keeps a filled desktop`() = runTest {
        val entries = listOf(BackupPreference("theme", "S", "dark"))
        coEvery { launcherCellDao.getAllCellsSync() } returns listOf(mockk(relaxed = true))

        useCase(BackupPayload(rawSettings = entries, launcherCells = emptyList()), SettingsRestoreMode.MERGE)

        coVerify(exactly = 1) { rawSettingsRepository.importAll(entries) }
        coVerify(exactly = 0) { settingsRepository.updateSettings(any<suspend (AppSettings) -> AppSettings>()) }
        coVerify(exactly = 0) { launcherCellDao.deleteAll() }
    }

    @Test
    fun `S5136 restore that ends with collection off erases detailed counters`() = runTest {
        every { settingsRepository.getSettings() } returns flowOf(createAppSettings().copy(enableStatistics = false))
        val entries = listOf(BackupPreference("enable_statistics", "B", "false"))

        useCase(BackupPayload(rawSettings = entries, resources = emptyList()))

        coVerify(exactly = 1) { statisticsRepository.wipeDetailed() }
    }

    @Test
    fun `S5136 restore that ends with collection on keeps detailed counters`() = runTest {
        val entries = listOf(BackupPreference("enable_statistics", "B", "true"))

        useCase(BackupPayload(rawSettings = entries, resources = emptyList()))

        coVerify(exactly = 0) { statisticsRepository.wipeDetailed() }
    }

    @Test
    fun `S5117 a new resource from an old copy with a PIN is added locked and without the PIN`() = runTest {
        coEvery { resourceRepository.getAllResourcesSync() } returns emptyList()
        val added = slot<MediaResource>()
        coEvery { resourceRepository.addResource(capture(added)) } returns 1L

        useCase(
            BackupPayload(
                version = 8,
                resources = listOf(BackupResource(name = "Vault", path = "/vault", type = "LOCAL", accessPin = "1234")),
            )
        )

        assertNull(added.captured.accessPin)
        assertTrue(added.captured.pinRequired)
    }

    @Test
    fun `S5117 a matched credential keeps its stored password and key over an old copy`() = runTest {
        mockkObject(CryptoHelper)
        try {
            every { CryptoHelper.encrypt(any()) } returns "enc-empty"
            val prior = NetworkCredentialsEntity(
                id = 7L,
                credentialId = "cred-1",
                type = "SFTP",
                server = "nas.local",
                port = 22,
                username = "old-login",
                encryptedPassword = "stored-password",
                sshPrivateKey = "stored-key",
            )
            every { credentialsRepository.getAllCredentials() } returns flowOf(listOf(prior))
            val updated = slot<NetworkCredentialsEntity>()
            coEvery { credentialsRepository.update(capture(updated)) } just Runs

            useCase(
                BackupPayload(
                    version = 8,
                    networkCredentials = listOf(
                        BackupNetworkCredential(
                            credentialId = "cred-1",
                            type = "SFTP",
                            server = "nas.local",
                            port = 22,
                            username = "new-login",
                            password = "from-old-copy",
                            sshPrivateKey = "key-from-old-copy",
                        )
                    ),
                )
            )

            assertEquals(7L, updated.captured.id)
            assertEquals("new-login", updated.captured.username)
            assertEquals("stored-password", updated.captured.encryptedPassword)
            assertEquals("stored-key", updated.captured.sshPrivateKey)
        } finally {
            unmockkObject(CryptoHelper)
        }
    }

    @Test
    fun `S5207 shared envelope snapshot failure leaves settings untouched`() = runTest {
        coEvery { rawSettingsRepository.saveSnapshot() } throws IllegalStateException("disk full")
        val envelope = sharedEnvelope(
            settings = mapOf("ui.theme" to SharedSettingValue.StringVal("dark"))
        )

        val result = runCatching {
            useCase(SettingsBackupDocument.SharedEnvelope(envelope), SettingsRestoreMode.MERGE)
        }

        assertTrue(result.isFailure)
        coVerify(exactly = 0) { settingsRepository.updateSettings(any<suspend (AppSettings) -> AppSettings>()) }
        coVerify(exactly = 0) { rawSettingsRepository.importAll(any()) }
    }

    @Test
    fun `S5207 shared envelope apply failure restores verified snapshot`() = runTest {
        val snapshot = SettingsSnapshot(listOf(BackupPreference("color_theme", "S", "LIGHT")), emptySet())
        coEvery { rawSettingsRepository.saveSnapshot() } returns snapshot
        coEvery {
            settingsRepository.updateSettings(any<suspend (AppSettings) -> AppSettings>())
        } throws IllegalStateException("write error")
        val envelope = sharedEnvelope(
            settings = mapOf("ui.theme" to SharedSettingValue.StringVal("dark")),
            ownExtensionPreferences = listOf(BackupPreference("enable_calculator", "B", "true"))
        )

        val result = runCatching {
            useCase(SettingsBackupDocument.SharedEnvelope(envelope), SettingsRestoreMode.REPLACE)
        }

        assertTrue(result.isFailure)
        coVerify(exactly = 1) { rawSettingsRepository.restoreSnapshot(snapshot) }
    }

    @Test
    fun `S5207 shared envelope merge applies explicit defaults while replace keeps local-only fields`() = runTest {
        val current = createAppSettings().copy(
            colorTheme = "DARK",
            goToNextAfterCopy = false,
            showHiddenFiles = true,
            lastUsedResourceId = 42L,
            lastSelectedLocalFolder = "content://tree/local",
            screenRecordingDisclosureAccepted = true
        )
        val written = mutableListOf<AppSettings>()
        coEvery { settingsRepository.updateSettings(any<suspend (AppSettings) -> AppSettings>()) } coAnswers {
            val next = firstArg<suspend (AppSettings) -> AppSettings>().invoke(current)
            written.add(next)
        }

        val mergeEnvelope = sharedEnvelope(
            settings = mapOf(
                "ui.theme" to SharedSettingValue.StringVal("system"),
                "sorting.advanceAfterCopy" to SharedSettingValue.BoolVal(true)
            )
        )
        useCase(SettingsBackupDocument.SharedEnvelope(mergeEnvelope), SettingsRestoreMode.MERGE)
        assertEquals("AUTO", written[0].colorTheme)
        assertTrue(written[0].goToNextAfterCopy)
        assertTrue(written[0].showHiddenFiles)

        val replaceEnvelope = sharedEnvelope(
            settings = mapOf("ui.theme" to SharedSettingValue.StringVal("light"))
        )
        useCase(SettingsBackupDocument.SharedEnvelope(replaceEnvelope), SettingsRestoreMode.REPLACE)
        assertEquals("LIGHT", written[1].colorTheme)
        assertFalse(written[1].showHiddenFiles)
        assertEquals(42L, written[1].lastUsedResourceId)
        assertEquals("content://tree/local", written[1].lastSelectedLocalFolder)
        assertTrue(written[1].screenRecordingDisclosureAccepted)
    }

    @Test
    fun `S5207 shared envelope preview discloses producer skipped keys and foreign extensions`() = runTest {
        val envelope = sharedEnvelope(
            producer = "fms-web",
            settings = mapOf("ui.theme" to SharedSettingValue.StringVal("dark")),
            unknownSettingsKeys = listOf("future.flag"),
            unsupportedSettingsKeys = listOf("playback.endAction"),
            skippedOtherProductExtensions = listOf("fms-web")
        )

        val preview = useCase.preview(SettingsBackupDocument.SharedEnvelope(envelope))

        assertEquals("fms-web", preview.producer)
        assertEquals(3, preview.skippedSettings)
        assertEquals(listOf("fms-web"), preview.skippedOtherProductExtensions)
        assertTrue(preview.canMerge)
    }

    private fun sharedEnvelope(
        producer: String = "fms-a",
        settings: Map<String, SharedSettingValue> = emptyMap(),
        ownExtensionPreferences: List<BackupPreference> = emptyList(),
        unknownSettingsKeys: List<String> = emptyList(),
        unsupportedSettingsKeys: List<String> = emptyList(),
        skippedOtherProductExtensions: List<String> = emptyList()
    ): SharedSettingsEnvelope = SharedSettingsEnvelope(
        format = SharedSettingsKeyRegistry.FORMAT_ID,
        versionMajor = 1,
        versionMinor = 0,
        producer = producer,
        exportedAt = "2026-12-03T12:00:00Z",
        excludedCategories = emptyList(),
        settings = settings,
        ownExtensionPreferences = ownExtensionPreferences,
        unknownTopLevelKeys = emptyList(),
        unknownSettingsKeys = unknownSettingsKeys,
        unsupportedSettingsKeys = unsupportedSettingsKeys,
        unknownEnumKeys = emptyList(),
        degradedOrClampedKeys = emptyList(),
        skippedOtherProductExtensions = skippedOtherProductExtensions,
        skippedOwnExtensionKeys = emptyList()
    )

    private companion object {
        const val TARGET_LOCAL_NEWER = "app:com.example.local"
        const val TARGET_ONLY_IN_BACKUP = "app:com.example.backup"
    }
}
