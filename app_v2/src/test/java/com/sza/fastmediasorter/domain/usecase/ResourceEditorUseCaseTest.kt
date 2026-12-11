package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.data.repository.CachedFileListRepository
import com.sza.fastmediasorter.domain.model.HostPort
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceEditorMode
import com.sza.fastmediasorter.domain.model.ResourceFieldKey
import com.sza.fastmediasorter.domain.model.ResourceFormData
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.SftpTunnelAddress
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.testing.createAppSettings
import com.sza.fastmediasorter.testing.createMediaResource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * JVM coverage for [ResourceEditorUseCase]'s pure logic: validation, persistence-model building,
 * name-suggestion generation, existing-name/path collection, destination metadata, and
 * initialize(). Network testConnection/credential persistence (CryptoHelper) is out of scope.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ResourceEditorUseCaseTest {

    private val streamVisibleKeys = setOf(
        ResourceFieldKey.NAME,
        ResourceFieldKey.PATH,
        ResourceFieldKey.COMMENT,
        ResourceFieldKey.ACCESS_PIN
    )

    private val resourceRepository = mockk<ResourceRepository>(relaxed = true)
    private val settingsRepository = mockk<SettingsRepository>()
    private val cachedFileListRepository = mockk<CachedFileListRepository>(relaxed = true)
    private val addResourceUseCase = mockk<AddResourceUseCase>()
    private val updateResourceUseCase = mockk<UpdateResourceUseCase>()
    private val smbOperationsUseCase = mockk<SmbOperationsUseCase>(relaxed = true)
    private val persistResourceCredentialsUseCase = mockk<PersistResourceCredentialsUseCase>(relaxed = true)
    private val resolveResourceIconUseCase = mockk<ResolveResourceIconUseCase>(relaxed = true)
    private val pauseProtectedSourceSchedulesUseCase = mockk<PauseProtectedSourceSchedulesUseCase>(relaxed = true)
    private lateinit var useCase: ResourceEditorUseCase

    @Before
    fun setup() {
        every { settingsRepository.getSettings() } returns flowOf(createAppSettings())
        useCase = ResourceEditorUseCase(
            resourceRepository, settingsRepository, cachedFileListRepository,
            addResourceUseCase, updateResourceUseCase, smbOperationsUseCase,
            persistResourceCredentialsUseCase, resolveResourceIconUseCase,
            pauseProtectedSourceSchedulesUseCase, UnconfinedTestDispatcher(),
        )
    }

    // S2041: strategyFor is private, so fieldSchema(type) is the only proof from the outside that
    // both stream types reach StreamResourceStrategy rather than the folder schema they once had.
    @Test
    fun `fieldSchema renders only name, path, comment and pin for an http stream`() {
        val visibleKeys = useCase.fieldSchema(ResourceType.HTTP_STREAM)
            .filter { it.visible }
            .map { it.key }
            .toSet()

        assertEquals(streamVisibleKeys, visibleKeys)
    }

    @Test
    fun `fieldSchema renders only name, path, comment and pin for an rtsp stream`() {
        val visibleKeys = useCase.fieldSchema(ResourceType.RTSP_STREAM)
            .filter { it.visible }
            .map { it.key }
            .toSet()

        assertEquals(streamVisibleKeys, visibleKeys)
    }

    @Test
    fun `fieldSchema omits folder scanning and media types for both stream types`() {
        listOf(ResourceType.HTTP_STREAM, ResourceType.RTSP_STREAM).forEach { type ->
            val keys = useCase.fieldSchema(type).map { it.key }
            assertFalse("$type must not offer subfolder scanning", keys.contains(ResourceFieldKey.SCAN_SUBDIRECTORIES))
            assertFalse("$type must not offer a media-type filter", keys.contains(ResourceFieldKey.MEDIA_TYPES))
            assertFalse("$type must not offer a destination flag", keys.contains(ResourceFieldKey.IS_DESTINATION))
        }
    }

    @Test
    fun `validate fails on blank name and path for local`() {
        val form = ResourceFormData(type = ResourceType.LOCAL, name = "", path = "")

        assertFalse(useCase.validate(form).isValid)
    }

    @Test
    fun `validate passes for complete local form`() {
        val form = ResourceFormData(type = ResourceType.LOCAL, name = "Pics", path = "/storage/Pics")

        assertTrue(useCase.validate(form).isValid)
    }

    @Test
    fun `buildPersistenceModel maps local form to resource`() {
        val form = ResourceFormData(type = ResourceType.LOCAL, name = "Pics", path = "/storage/Pics")

        val model = useCase.buildPersistenceModel(form)

        assertEquals("Pics", model.name)
        assertEquals("/storage/Pics", model.path)
        assertEquals(ResourceType.LOCAL, model.type)
    }

    @Test
    fun `buildPersistenceModel clamps slideshow interval to 1-3600 seconds`() {
        fun intervalFor(seconds: Int) = useCase.buildPersistenceModel(
            ResourceFormData(
                type = ResourceType.LOCAL,
                name = "Pics",
                path = "/storage/Pics",
                slideshowInterval = seconds,
            )
        ).slideshowInterval

        assertEquals(1, intervalFor(0))
        assertEquals(3600, intervalFor(5000))
        assertEquals(30, intervalFor(30))
    }

    @Test
    fun `buildNameSuggestions returns base when free else numbered`() {
        assertEquals(listOf("Fresh"), useCase.buildNameSuggestions("Fresh", emptySet()))

        val suggestions = useCase.buildNameSuggestions("Taken", setOf("Taken"), maxCount = 2)
        assertEquals(2, suggestions.size)
        assertEquals("Taken 1", suggestions[0])
        assertEquals("Taken 2", suggestions[1])
    }

    @Test
    fun `getExistingResourceNames trims blanks and excludes target`() = runTest {
        coEvery { resourceRepository.getAllResourcesSync() } returns listOf(
            createMediaResource(id = 1, name = " Alpha "),
            createMediaResource(id = 2, name = "Beta"),
            createMediaResource(id = 3, name = "  "),
        )

        val names = useCase.getExistingResourceNames(excludeResourceId = 2)

        assertEquals(setOf("Alpha"), names)
    }

    @Test
    fun `getExistingPathKeys returns type-path pairs excluding target`() = runTest {
        coEvery { resourceRepository.getAllResourcesSync() } returns listOf(
            createMediaResource(id = 1, type = ResourceType.LOCAL, path = "/a"),
            createMediaResource(id = 2, type = ResourceType.LOCAL, path = "/b"),
        )

        val keys = useCase.getExistingPathKeys(excludeResourceId = 2)

        assertEquals(setOf(ResourceType.LOCAL to "/a"), keys)
    }

    @Test
    fun `initialize CREATE returns form with default rememberFileList`() = runTest {
        every { settingsRepository.getSettings() } returns
            flowOf(createAppSettings().copy(defaultRememberFileList = true))

        val result = useCase.initialize(ResourceEditorMode.CREATE, ResourceType.LOCAL)

        val form = result.getOrThrow()
        assertEquals(ResourceEditorMode.CREATE, form.mode)
        assertTrue(form.rememberFileList)
    }

    @Test
    fun `initialize EDIT without id fails`() = runTest {
        val result = useCase.initialize(ResourceEditorMode.EDIT, ResourceType.LOCAL, resourceId = null)

        assertTrue(result.isFailure)
    }

    @Test
    fun `initialize EDIT with missing resource fails`() = runTest {
        coEvery { resourceRepository.getResourceById(99) } returns null

        val result = useCase.initialize(ResourceEditorMode.EDIT, ResourceType.LOCAL, resourceId = 99)

        assertTrue(result.isFailure)
    }

    @Test
    fun `emptyForm yields CREATE mode for requested type`() {
        val form = useCase.emptyForm(ResourceType.LOCAL)
        assertEquals(ResourceEditorMode.CREATE, form.mode)
        assertEquals(ResourceType.LOCAL, form.type)
    }

    // S5148: whole-object equality, so a field added to MediaResource later is covered without an edit here.
    @Test
    fun `save EDIT keeps every stored field the form does not own`() = runTest {
        val stored = storedSftpResource()

        val saved = editAndSave(stored) { it.copy(name = "Renamed") }

        assertEquals(stored.copy(name = "Renamed"), saved)
    }

    @Test
    fun `save EDIT to another SFTP host drops direct alternates but keeps tunnel and pin`() = runTest {
        val stored = storedSftpResource()

        val saved = editAndSave(stored) { it.copy(host = "10.0.0.9") }

        assertEquals(listOf(tunnel), saved.altAccessPaths)
        assertEquals(stored.hostKeyFingerprint, saved.hostKeyFingerprint)
        assertEquals(stored.exchangeResourceId, saved.exchangeResourceId)
    }

    @Test
    fun `save EDIT of a moved folder releases its volume binding`() = runTest {
        val stored = createMediaResource(path = "/storage/CARD/Pics").copy(storageVolumeId = "volume")

        val saved = editAndSave(stored) { it.copy(path = "/storage/emulated/0/Pics") }

        assertNull(saved.storageVolumeId)
    }

    // S5174: a copy takes what describes access to the same source and nothing of the source record's own.
    @Test
    fun `save COPY of the same SFTP source inherits its access fields but not its identity`() = runTest {
        val stored = storedSftpResource()

        val saved = copyAndSave(stored) { it.copy(name = "Copy") }

        assertEquals(stored.hostKeyFingerprint, saved.hostKeyFingerprint)
        assertEquals(stored.altAccessPaths, saved.altAccessPaths)
        assertEquals(stored.accessNote, saved.accessNote)
        assertTrue(saved.needsSignIn)
        assertTrue(saved.isWritable)
        assertEquals(stored.storageVolumeId, saved.storageVolumeId)
        assertNull(saved.exchangeAccount)
        assertNull(saved.exchangeResourceId)
        assertFalse(saved.isHidden)
        assertNotEquals(stored.createdDate, saved.createdDate)
    }

    @Test
    fun `save COPY to another SFTP host takes nothing learned from the source server`() = runTest {
        val saved = copyAndSave(storedSftpResource()) { it.copy(host = "10.0.0.9") }

        assertNull(saved.hostKeyFingerprint)
        assertEquals(emptyList<HostPort>(), saved.altAccessPaths)
        assertNull(saved.accessNote)
        assertFalse(saved.isWritable)
        assertNull(saved.storageVolumeId)
    }

    @Test
    fun `save COPY of a source whose PIN data is gone stays locked`() = runTest {
        val stored = storedSftpResource().copy(accessPin = null, pinRequired = true)

        val saved = copyAndSave(stored) { it.copy(name = "Copy") }

        assertTrue(saved.isPinMissing)
    }

    @Test
    fun `save EDIT adding a PIN pauses pre-existing schedules for that source`() = runTest {
        val stored = createMediaResource(id = 15L, name = "Docs", path = "/storage/Docs", accessPin = null)

        val saved = editAndSave(stored) { it.copy(accessPin = "0421") }

        assertTrue(saved.isPinProtected)
        coVerify(exactly = 1) { pauseProtectedSourceSchedulesUseCase(stored.id) }
    }

    @Test
    fun `save EDIT keeping the same PIN does not pause schedules`() = runTest {
        val stored = createMediaResource(id = 16L, name = "Docs", path = "/storage/Docs", accessPin = "0421")

        editAndSave(stored) { it.copy(name = "Renamed Docs") }

        coVerify(exactly = 0) { pauseProtectedSourceSchedulesUseCase(any()) }
    }

    @Test
    fun `cancelled post-save verification preserves pending status`() = runTest {
        val resourceId = 42L
        val verificationScope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        coEvery { addResourceUseCase(any()) } returns Result.success(resourceId)
        coEvery { persistResourceCredentialsUseCase(any()) } answers { firstArg() }
        coEvery { resourceRepository.getResourceById(resourceId) } returns createMediaResource(id = resourceId)
        coEvery { resourceRepository.testConnection(any()) } coAnswers {
            kotlinx.coroutines.awaitCancellation()
        }

        val result = useCase.save(
            ResourceFormData(type = ResourceType.LOCAL, name = "Pictures", path = "/storage/Pictures"),
            verificationScope
        )
        verificationScope.cancel()
        yield()

        assertTrue(result.isSuccess)
        assertEquals(
            com.sza.fastmediasorter.domain.model.ResourceVerificationStatus.PENDING_VERIFICATION,
            useCase.verificationStatuses.value[resourceId]
        )
    }

    private val tunnel = HostPort(SftpTunnelAddress.host("A".repeat(SHARE_ID_LENGTH), "exchange.example"), PORT)

    private fun storedSftpResource() = createMediaResource(
        path = "sftp://192.168.1.5/share",
        type = ResourceType.SFTP,
        isWritable = true,
        createdDate = CREATED_AT,
        hostKeyFingerprint = "SHA256:pin",
        needsSignIn = true,
    ).copy(
        altAccessPaths = listOf(HostPort("203.0.113.7", PORT), tunnel),
        accessNote = "note",
        isHidden = true,
        storageVolumeId = "volume",
        exchangeAccount = "account",
        exchangeResourceId = "resource",
    )

    private suspend fun TestScope.editAndSave(
        stored: MediaResource,
        edit: (ResourceFormData) -> ResourceFormData,
    ): MediaResource {
        val saved = slot<MediaResource>()
        coEvery { resourceRepository.getResourceById(stored.id) } returns stored
        coEvery { persistResourceCredentialsUseCase(any()) } answers { firstArg() }
        coEvery { updateResourceUseCase(capture(saved)) } returns Result.success(Unit)

        val form = useCase.initialize(ResourceEditorMode.EDIT, stored.type, stored.id).getOrThrow()
        useCase.save(edit(form), cancelledVerificationScope()).getOrThrow()
        return saved.captured
    }

    private suspend fun TestScope.copyAndSave(
        stored: MediaResource,
        edit: (ResourceFormData) -> ResourceFormData,
    ): MediaResource {
        val saved = slot<MediaResource>()
        coEvery { resourceRepository.getResourceById(stored.id) } returns stored
        coEvery { persistResourceCredentialsUseCase(any()) } answers { firstArg() }
        coEvery { addResourceUseCase(capture(saved)) } returns Result.success(COPY_ID)

        val form = useCase.initialize(ResourceEditorMode.COPY, stored.type, stored.id).getOrThrow()
        useCase.save(edit(form), cancelledVerificationScope()).getOrThrow()
        return saved.captured
    }

    // Already cancelled: the post-save connection check is not under test here. Bound to the test
    // scheduler so even the cancelled launch never reaches a real dispatcher thread.
    private fun TestScope.cancelledVerificationScope(): CoroutineScope =
        CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job().apply { cancel() })

    private companion object {
        const val COPY_ID = 77L
        const val SHARE_ID_LENGTH = 22
        const val PORT = 2222
        const val CREATED_AT = 1_000L
    }
}
