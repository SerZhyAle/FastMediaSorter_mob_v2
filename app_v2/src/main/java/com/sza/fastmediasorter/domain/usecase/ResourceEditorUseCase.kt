package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.core.cache.MediaFilesCacheManager
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.metrics.OperationMetricsRecorder
import com.sza.fastmediasorter.core.util.DestinationColors
import com.sza.fastmediasorter.data.repository.CachedFileListRepository
import com.sza.fastmediasorter.domain.model.DisplayMode
import com.sza.fastmediasorter.domain.model.HostPort
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceConnectionStatus
import com.sza.fastmediasorter.domain.model.ResourceConnectionTestResult
import com.sza.fastmediasorter.domain.model.ResourceEditorMode
import com.sza.fastmediasorter.domain.model.ResourceErrorCode
import com.sza.fastmediasorter.domain.model.ResourceFormData
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.ResourceValidationResult
import com.sza.fastmediasorter.domain.model.ResourceVerificationStatus
import com.sza.fastmediasorter.domain.model.SftpTunnelAddress
import com.sza.fastmediasorter.domain.model.SortMode
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.strategy.CloudResourceStrategy
import com.sza.fastmediasorter.domain.strategy.FtpResourceStrategy
import com.sza.fastmediasorter.domain.strategy.LocalResourceStrategy
import com.sza.fastmediasorter.domain.strategy.ResourceFieldSchema
import com.sza.fastmediasorter.domain.strategy.ResourceStrategy
import com.sza.fastmediasorter.domain.strategy.SftpResourceStrategy
import com.sza.fastmediasorter.domain.strategy.SmbResourceStrategy
import com.sza.fastmediasorter.domain.strategy.StreamResourceStrategy
import com.sza.fastmediasorter.domain.strategy.WearWatchResourceStrategy
import com.sza.fastmediasorter.utils.FtpPathUtils
import com.sza.fastmediasorter.utils.SftpPathUtils
import com.sza.fastmediasorter.utils.SmbPathUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

data class ResourceEditorSaveResult(
    val resourceId: Long,
    val verificationStatus: ResourceVerificationStatus
)

// Same range the global slideshow interval enforces in Settings > Player.
private const val MIN_SLIDESHOW_INTERVAL_SEC = 1
private const val MAX_SLIDESHOW_INTERVAL_SEC = 3600

// DI use-case facade aggregating resource persistence, credentials, cache, icon, and schedule-pause collaborators.
@Suppress("LongParameterList")
class ResourceEditorUseCase @Inject constructor(
    private val resourceRepository: ResourceRepository,
    private val settingsRepository: SettingsRepository,
    private val cachedFileListRepository: CachedFileListRepository,
    private val addResourceUseCase: AddResourceUseCase,
    private val updateResourceUseCase: UpdateResourceUseCase,
    private val smbOperationsUseCase: SmbOperationsUseCase,
    private val persistResourceCredentialsUseCase: PersistResourceCredentialsUseCase,
    private val resolveResourceIconUseCase: ResolveResourceIconUseCase,
    private val pauseProtectedSourceSchedulesUseCase: PauseProtectedSourceSchedulesUseCase,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher
) {

    private val _verificationStatuses = MutableStateFlow<Map<Long, ResourceVerificationStatus>>(emptyMap())
    val verificationStatuses: StateFlow<Map<Long, ResourceVerificationStatus>> = _verificationStatuses.asStateFlow()

    private val wearWatchStrategy = WearWatchResourceStrategy()

    private val streamStrategy = StreamResourceStrategy()

    private val strategies: Map<ResourceType, ResourceStrategy> = mapOf(
        ResourceType.LOCAL to LocalResourceStrategy(),
        ResourceType.SMB to SmbResourceStrategy { form ->
            probeConnection(ResourceType.SMB, form) {
                smbOperationsUseCase.testConnection(
                    server = it.host, shareName = it.path, username = it.username,
                    password = it.password, port = it.port ?: 445
                )
            }
        },
        ResourceType.SFTP to SftpResourceStrategy { form ->
            probeConnection(ResourceType.SFTP, form) {
                smbOperationsUseCase.testSftpConnection(
                    host = it.host, port = it.port ?: 22,
                    username = it.username, password = it.password
                )
            }
        },
        ResourceType.FTP to FtpResourceStrategy { form ->
            probeConnection(ResourceType.FTP, form) {
                smbOperationsUseCase.testFtpConnection(
                    host = it.host, port = it.port ?: 21,
                    username = it.username, password = it.password
                )
            }
        },
        ResourceType.CLOUD to CloudResourceStrategy { form ->
            probeConnection(ResourceType.CLOUD, form) {
                resourceRepository.testConnection(buildPersistenceModel(it))
            }
        }
    )

    /**
     * Every strategy's connection test does the same three things around one protocol call:
     * normalize the form, record the outcome metric, map the Result. Only the call differs.
     */
    private suspend fun probeConnection(
        type: ResourceType,
        form: ResourceFormData,
        probe: suspend (ResourceFormData) -> Result<*>
    ): ResourceConnectionTestResult {
        val normalized = normalizeForStrategy(form)
        val result = probe(normalized)
        OperationMetricsRecorder.recordConnectionTest(type, result.isSuccess)
        return connectionTestResultFrom(result)
    }

    suspend fun initialize(
        mode: ResourceEditorMode,
        resourceType: ResourceType = ResourceType.LOCAL,
        resourceId: Long? = null
    ): Result<ResourceFormData> = withContext(ioDispatcher) {
        try {
            when (mode) {
                ResourceEditorMode.CREATE -> {
                    val defaultRememberFileList = settingsRepository
                        .getSettings()
                        .first()
                        .defaultRememberFileList
                    Result.success(
                        ResourceFormData(
                            mode = ResourceEditorMode.CREATE,
                            type = resourceType,
                            rememberFileList = defaultRememberFileList
                        )
                    )
                }

                ResourceEditorMode.EDIT,
                ResourceEditorMode.COPY -> {
                    val id = resourceId ?: return@withContext Result.failure(
                        IllegalArgumentException("resourceId is required for mode $mode")
                    )
                    val existing = resourceRepository.getResourceById(id)
                        ?: return@withContext Result.failure(
                            IllegalArgumentException("Resource with id=$id not found")
                        )

                    val form = toFormData(existing, mode)
                    Result.success(form)
                }
            }
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    fun validate(formData: ResourceFormData): ResourceValidationResult = strategyFor(formData.type).validate(formData)

    suspend fun testConnection(formData: ResourceFormData): ResourceConnectionTestResult = strategyFor(
        formData.type
    ).testConnection(formData)

    fun fieldSchema(resourceType: ResourceType): List<ResourceFieldSchema> = strategyFor(resourceType).fieldSchema()

    fun buildPersistenceModel(formData: ResourceFormData): MediaResource {
        val normalized = normalizeForStrategy(formData)
        val resourcePath = buildResourcePath(normalized)

        return MediaResource(
            id = normalized.id ?: 0L,
            name = normalized.name,
            path = resourcePath,
            type = normalized.type,
            credentialsId = normalized.credentialsId,
            cloudProvider = normalized.cloudProvider,
            cloudFolderId = normalized.cloudFolderId,
            supportedMediaTypes = normalized.supportedMediaTypes,
            sortMode = normalized.sortMode,
            displayMode = normalized.displayMode,
            slideshowInterval = normalized.slideshowInterval
                .coerceIn(MIN_SLIDESHOW_INTERVAL_SEC, MAX_SLIDESHOW_INTERVAL_SEC),
            isDestination = normalized.isDestination,
            destinationOrder = normalized.destinationOrder,
            destinationColor = normalized.destinationColor,
            isReadOnly = normalized.isReadOnly,
            showCommandPanel = normalized.showCommandPanel,
            scanSubdirectories = normalized.scanSubdirectories,
            disableThumbnails = normalized.disableThumbnails,
            allFiles = normalized.allFiles,
            showHiddenFiles = normalized.showHiddenFiles,
            showSubfoldersAsItems = normalized.showSubfoldersAsItems,
            rememberFileList = normalized.rememberFileList,
            accessPin = normalized.accessPin.ifBlank { null },
            comment = normalized.comment.ifBlank { null },
            profile = normalized.profile,
            // Preserve user-picked or previously-resolved icon; save() handles null case.
            iconId = normalized.iconId
        )
    }

    /**
     * @param verificationScope lifecycle-owned scope (the caller's viewModelScope) on which the
     * fire-and-forget post-save connection check runs. S0730: previously this UseCase held its own
     * never-cancelled SupervisorJob scope, so the network verification leaked past the editor's
     * teardown; binding it to the caller cancels the in-flight check when the screen closes.
     */
    suspend fun save(
        formData: ResourceFormData,
        verificationScope: CoroutineScope
    ): Result<ResourceEditorSaveResult> = withContext(ioDispatcher) {
        try {
            val validation = validate(formData)
            if (!validation.isValid) {
                return@withContext Result.failure(IllegalStateException("Resource form validation failed"))
            }

            val preparedFormData = ensureDestinationMetadata(formData)
            // Normalize fields before persisting credentials so lookup keys (server, port) are canonical.
            val normalizedFormData = normalizeForStrategy(preparedFormData)
            // Persist credentials before building the model so credentialsId is embedded.
            val formDataWithCredentials = persistResourceCredentialsUseCase(normalizedFormData)
            var model = buildPersistenceModel(formDataWithCredentials)

            val resourceId: Long = when {
                formData.mode == ResourceEditorMode.EDIT -> {
                    val existingId = requireNotNull(preparedFormData.id) {
                        "resourceId is required for EDIT mode"
                    }
                    val existing = resourceRepository.getResourceById(existingId)
                    if (existing != null) {
                        model = overlayEdit(stored = existing, edited = model)
                    }
                    updateResourceUseCase(model).getOrThrow()
                    handlePostEditSideEffects(existing = existing, updated = model, resourceId = existingId)
                    existingId
                }

                else -> {
                    val source = preparedFormData.copySourceId?.let { resourceRepository.getResourceById(it) }
                    if (source != null) {
                        model = inheritFromSource(source = source, copy = model)
                    }
                    // Assign an initial icon for newly added resources if not already set.
                    // The user can override via the icon picker (S0034 Phase 06).
                    if (model.iconId == null) {
                        model = model.copy(
                            iconId = resolveResourceIconUseCase(
                                path = model.path,
                                profile = model.profile,
                                type = model.type
                            )
                        )
                    }
                    addResourceUseCase(model).getOrThrow()
                }
            }

            updateVerificationStatus(resourceId, ResourceVerificationStatus.PENDING_VERIFICATION)
            launchPostSaveVerification(resourceId, verificationScope)

            Result.success(
                ResourceEditorSaveResult(
                    resourceId = resourceId,
                    verificationStatus = ResourceVerificationStatus.PENDING_VERIFICATION
                )
            )
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    /**
     * Invalidate file-list caches when scan-shaping flags or PIN protection changed (S1315),
     * and pause pre-existing scheduled operations when a PIN was added or changed (SOURCE-PIN 0.1 rule 2).
     */
    private suspend fun handlePostEditSideEffects(
        existing: MediaResource?,
        updated: MediaResource,
        resourceId: Long,
    ) {
        if (existing == null) return
        val listShapeChanged = existing.scanSubdirectories != updated.scanSubdirectories ||
            existing.showSubfoldersAsItems != updated.showSubfoldersAsItems ||
            existing.showHiddenFiles != updated.showHiddenFiles
        val pinTightened = updated.isPinProtected &&
            (!existing.isPinProtected || existing.accessPin != updated.accessPin)
        if (listShapeChanged || pinTightened) {
            MediaFilesCacheManager.clearCache(resourceId)
            cachedFileListRepository.deleteCachedFiles(resourceId)
        }
        if (pinTightened) {
            pauseProtectedSourceSchedulesUseCase(resourceId)
        }
    }

    /**
     * S5148: the write replaces the whole row, so the stored one is the base and only what the form owns
     * is laid over it. A field the form does not know survives by default - isWritable among them,
     * without which Move/Rename/Delete disappear after an edit.
     */
    private fun overlayEdit(stored: MediaResource, edited: MediaResource): MediaResource = stored.copy(
        name = edited.name,
        path = edited.path,
        type = edited.type,
        credentialsId = edited.credentialsId,
        cloudProvider = edited.cloudProvider,
        cloudFolderId = edited.cloudFolderId,
        supportedMediaTypes = edited.supportedMediaTypes,
        sortMode = edited.sortMode,
        displayMode = edited.displayMode,
        slideshowInterval = edited.slideshowInterval,
        isDestination = edited.isDestination,
        destinationOrder = edited.destinationOrder,
        destinationColor = edited.destinationColor,
        isReadOnly = edited.isReadOnly,
        showCommandPanel = edited.showCommandPanel,
        scanSubdirectories = edited.scanSubdirectories,
        disableThumbnails = edited.disableThumbnails,
        allFiles = edited.allFiles,
        showHiddenFiles = edited.showHiddenFiles,
        showSubfoldersAsItems = edited.showSubfoldersAsItems,
        rememberFileList = edited.rememberFileList,
        comment = edited.comment,
        profile = edited.profile,
        iconId = edited.iconId,
        // SOURCE-PIN 0.1 rule 3: a save must not open a resource whose PIN data is gone.
        accessPin = edited.accessPin.takeUnless { stored.isPinMissing },
        pinRequired = stored.isPinMissing,
        altAccessPaths = altPathsAfterEdit(stored, edited),
        // A volume binding describes the old address, the same rule updateResourceAddress applies.
        storageVolumeId = stored.storageVolumeId.takeIf { stored.path == edited.path }
    )

    /**
     * S5148: the endpoint resolver races every stored address, so after the user typed another server the
     * old direct ones could win it back. Tunnels belong to the record and stay, as on a config re-import.
     * The pinned host key is never dropped here: a changed key is confirmed by the user, not re-learned.
     */
    private fun altPathsAfterEdit(stored: MediaResource, edited: MediaResource): List<HostPort> =
        if (stored.altAccessPaths.isEmpty() || sftpEndpointOf(stored.path) == sftpEndpointOf(edited.path)) {
            stored.altAccessPaths
        } else {
            stored.altAccessPaths.filter { SftpTunnelAddress.isTunnel(it.host) }
        }

    private fun sftpEndpointOf(path: String): HostPort? =
        SftpPathUtils.parseSftpPath(path)?.let { HostPort(it.host.lowercase(), it.port) }

    /**
     * S5174: a copy is a new record, so it starts from the form and takes from the source only what
     * describes access to the same source. History, statistics, hiding and the exchange binding stay
     * the source record's own.
     */
    private fun inheritFromSource(source: MediaResource, copy: MediaResource): MediaResource {
        // The pinned key, the alternates and the pairing note belong to the server they were learned from.
        val sameEndpoint = sftpEndpointOf(source.path) == sftpEndpointOf(copy.path)
        val samePath = source.path == copy.path
        return copy.copy(
            hostKeyFingerprint = source.hostKeyFingerprint.takeIf { sameEndpoint },
            altAccessPaths = source.altAccessPaths.takeIf { sameEndpoint }.orEmpty(),
            accessNote = source.accessNote.takeIf { sameEndpoint },
            needsSignIn = source.needsSignIn && source.credentialsId == copy.credentialsId,
            // Writability and the volume binding were established for this folder only.
            isWritable = source.isWritable && samePath,
            storageVolumeId = source.storageVolumeId.takeIf { samePath },
            // SOURCE-PIN 0.1 rule 3: a copy of a source whose PIN data is gone stays locked.
            accessPin = copy.accessPin.takeUnless { source.isPinMissing },
            pinRequired = source.isPinMissing
        )
    }

    /**
     * S1976: an exhaustive when, not a map lookup with a fallback. The map covers five of the eight
     * resource types, and the old `?: LocalResourceStrategy()` silenced all three misses - the watch
     * and both stream types drew a local folder's field schema without anyone being told. A when over
     * the enum turns the next added type into a compile error here instead of a wrong screen there.
     */
    private fun strategyFor(type: ResourceType): ResourceStrategy = when (type) {
        ResourceType.LOCAL,
        ResourceType.SMB,
        ResourceType.SFTP,
        ResourceType.FTP,
        ResourceType.CLOUD -> strategies.getValue(type)

        ResourceType.WEAR_WATCH -> wearWatchStrategy

        // S2041: a stream is one address, not a tree, so its schema names only the four fields it
        // has - the folder's scanning switches and destination flag describe operations that a
        // stream's scanner and write capability both refuse.
        ResourceType.HTTP_STREAM,
        ResourceType.RTSP_STREAM -> streamStrategy
    }

    private fun connectionTestResultFrom(result: Result<*>) = if (result.isSuccess) {
        ResourceConnectionTestResult(ResourceConnectionStatus.SUCCESS)
    } else {
        ResourceConnectionTestResult(
            status = ResourceConnectionStatus.FAILED,
            errorCode = ResourceErrorCode.UNREACHABLE
        )
    }

    private suspend fun ensureDestinationMetadata(formData: ResourceFormData): ResourceFormData {
        if (!formData.isDestination) {
            return formData.copy(destinationOrder = null)
        }

        val currentOrder = formData.destinationOrder
        if (currentOrder != null && currentOrder >= 0) {
            return formData
        }

        val maxExistingOrder = resourceRepository.getAllResourcesSync()
            .asSequence()
            .filter { resource ->
                resource.isDestination &&
                    (resource.destinationOrder ?: -1) >= 0 &&
                    (formData.id == null || resource.id != formData.id)
            }
            .map { it.destinationOrder ?: -1 }
            .maxOrNull() ?: -1

        val nextOrder = maxExistingOrder + 1
        return formData.copy(
            destinationOrder = nextOrder,
            destinationColor = DestinationColors.getColorForDestination(nextOrder)
        )
    }

    private fun normalizeForStrategy(formData: ResourceFormData) = strategyFor(
        formData.type
    ).normalizeBeforeSave(formData)

    private fun buildResourcePath(formData: ResourceFormData): String {
        return when (formData.type) {
            ResourceType.LOCAL -> formData.path

            ResourceType.SMB -> {
                val normalized = formData.path.trim().replace('\\', '/').trim('/')
                val parts = normalized.split('/', limit = 2)
                val share = parts.getOrElse(0) { "" }
                val remotePath = parts.getOrElse(1) { "" }
                SmbPathUtils.buildSmbPath(
                    server = formData.host,
                    share = share,
                    path = remotePath,
                    port = formData.port ?: 445
                )
            }

            ResourceType.SFTP -> SftpPathUtils.buildSftpPath(
                host = formData.host,
                path = formData.path,
                port = formData.port ?: 22
            )

            ResourceType.FTP -> FtpPathUtils.buildFtpPath(
                host = formData.host,
                path = formData.path,
                port = formData.port ?: 21
            )

            ResourceType.CLOUD -> formData.path
            ResourceType.HTTP_STREAM, ResourceType.RTSP_STREAM -> formData.path
            // S1861: the path names a folder in the watch's own storage and carries no host or port to
            // compose, so the typed value is already the stored form.
            ResourceType.WEAR_WATCH -> formData.path
        }
    }

    private fun launchPostSaveVerification(resourceId: Long, scope: CoroutineScope) {
        // ioDispatcher keeps the network check off Main even though the caller's scope is Main-bound.
        scope.launch(ioDispatcher) {
            try {
                val resource = resourceRepository.getResourceById(resourceId)
                    ?: run {
                        updateVerificationStatus(resourceId, ResourceVerificationStatus.NEEDS_ATTENTION)
                        return@launch
                    }

                val connectionResult = resourceRepository.testConnection(resource)
                if (connectionResult.isSuccess) {
                    updateVerificationStatus(resourceId, ResourceVerificationStatus.VERIFIED)
                } else {
                    updateVerificationStatus(resourceId, ResourceVerificationStatus.NEEDS_ATTENTION)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Timber.w(error, "Post-save verification failed for resourceId=$resourceId")
                updateVerificationStatus(resourceId, ResourceVerificationStatus.NEEDS_ATTENTION)
            }
        }
    }

    private fun updateVerificationStatus(resourceId: Long, status: ResourceVerificationStatus) {
        _verificationStatuses.update { it + (resourceId to status) }
    }

    private suspend fun toFormData(resource: MediaResource, mode: ResourceEditorMode): ResourceFormData {
        val baseType = resource.type
        val sourcePath = resource.path

        var parsedPort: Int? = null

        val hostAndPath = when (baseType) {
            ResourceType.SMB -> {
                val parsed = SmbPathUtils.parseSmbPath(sourcePath)
                val smbPath = if (parsed != null) {
                    parsedPort = parsed.connectionInfo.port
                    listOf(parsed.connectionInfo.shareName, parsed.remotePath)
                        .filter { it.isNotBlank() }
                        .joinToString("/")
                } else {
                    sourcePath
                }
                parsed?.connectionInfo?.server.orEmpty() to smbPath
            }

            ResourceType.SFTP -> {
                val parsed = SftpPathUtils.parseSftpPath(sourcePath)
                parsedPort = parsed?.port
                parsed?.host.orEmpty() to (parsed?.remotePath ?: sourcePath)
            }

            ResourceType.FTP -> {
                val parsed = FtpPathUtils.parseFtpPath(sourcePath)
                parsedPort = parsed?.port
                parsed?.host.orEmpty() to (parsed?.remotePath ?: sourcePath)
            }

            else -> "" to sourcePath
        }

        var loadedUsername = ""
        var loadedPassword = ""
        val credentialsId = resource.credentialsId
        if (credentialsId != null) {
            try {
                when (baseType) {
                    ResourceType.SMB -> {
                        smbOperationsUseCase.getConnectionInfo(credentialsId).getOrNull()?.let { info ->
                            loadedUsername = info.username
                            loadedPassword = info.password
                        }
                    }
                    ResourceType.SFTP -> {
                        smbOperationsUseCase.getSftpCredentials(credentialsId).getOrNull()?.let { cred ->
                            loadedUsername = cred.username
                            loadedPassword = cred.password
                        }
                    }
                    ResourceType.FTP -> {
                        smbOperationsUseCase.getFtpCredentials(credentialsId).getOrNull()?.let { cred ->
                            loadedUsername = cred.username
                            loadedPassword = cred.password
                        }
                    }
                    else -> { /* no credentials for local/cloud */ }
                }
            } catch (e: Exception) {
                Timber.w(e, "Failed to load credentials for credentialsId=$credentialsId")
            }
        }

        val form = ResourceFormData(
            id = if (mode == ResourceEditorMode.COPY) null else resource.id,
            mode = mode,
            type = baseType,
            copySourceId = resource.id.takeIf { mode == ResourceEditorMode.COPY },
            name = resource.name,
            path = hostAndPath.second,
            comment = resource.comment.orEmpty(),
            accessPin = resource.accessPin.orEmpty(),
            isDestination = resource.isDestination,
            destinationOrder = resource.destinationOrder,
            destinationColor = resource.destinationColor,
            isReadOnly = resource.isReadOnly,
            credentialsId = resource.credentialsId,
            username = loadedUsername,
            password = loadedPassword,
            host = hostAndPath.first,
            port = parsedPort,
            cloudProvider = resource.cloudProvider,
            cloudFolderId = resource.cloudFolderId,
            supportedMediaTypes = resource.supportedMediaTypes,
            sortMode = resource.sortMode,
            displayMode = resource.displayMode,
            slideshowInterval = resource.slideshowInterval,
            showCommandPanel = resource.showCommandPanel,
            scanSubdirectories = resource.scanSubdirectories,
            disableThumbnails = resource.disableThumbnails,
            allFiles = resource.allFiles,
            showHiddenFiles = resource.showHiddenFiles,
            showSubfoldersAsItems = resource.showSubfoldersAsItems,
            rememberFileList = resource.rememberFileList,
            profile = resource.profile,
            iconId = resource.iconId,
            exchangeDeviceName = resource.exchangeDeviceName
        )

        return if (mode == ResourceEditorMode.COPY) {
            form.copy(
                id = null,
                mode = ResourceEditorMode.COPY,
                destinationOrder = null
            )
        } else {
            form
        }
    }

    fun emptyForm(type: ResourceType = ResourceType.LOCAL): ResourceFormData {
        return ResourceFormData(
            mode = ResourceEditorMode.CREATE,
            type = type,
            sortMode = SortMode.NAME_ASC,
            displayMode = DisplayMode.LIST
        )
    }

    suspend fun getExistingResourceNames(excludeResourceId: Long? = null): Set<String> = withContext(ioDispatcher) {
        resourceRepository.getAllResourcesSync()
            .asSequence()
            .filter { excludeResourceId == null || it.id != excludeResourceId }
            .map { it.name.trim() }
            .filter { it.isNotBlank() }
            .toSet()
    }

    fun buildNameSuggestions(desiredName: String, existingNames: Set<String>, maxCount: Int = 3): List<String> {
        val normalized = desiredName.trim().ifBlank { "Resource" }
        if (!existingNames.contains(normalized)) {
            return listOf(normalized)
        }

        val suggestions = mutableListOf<String>()
        var index = 1
        while (suggestions.size < maxCount) {
            val candidate = "$normalized $index"
            if (!existingNames.contains(candidate)) {
                suggestions.add(candidate)
            }
            index++
        }
        return suggestions
    }

    suspend fun getExistingPathKeys(excludeResourceId: Long? = null): Set<Pair<ResourceType, String>> = withContext(
        ioDispatcher
    ) {
        resourceRepository.getAllResourcesSync()
            .asSequence()
            .filter { excludeResourceId == null || it.id != excludeResourceId }
            .map { it.type to it.path.trim() }
            .filter { it.second.isNotBlank() }
            .toSet()
    }

    suspend fun getResourceStatistics(resourceId: Long): com.sza.fastmediasorter.ui.resourceeditor.ResourceStatistics? = withContext(
        ioDispatcher
    ) {
        val resource = resourceRepository.getResourceById(resourceId) ?: return@withContext null
        val cachedFiles = cachedFileListRepository.getCachedFiles(resourceId)
        val inferredSubfolders = cachedFiles?.let { inferSubfolderCount(resource, it) } ?: 0
        val effectiveSubfolderCount = maxOf(resource.subfolderCount, inferredSubfolders)

        com.sza.fastmediasorter.ui.resourceeditor.ResourceStatistics(
            fileCount = resource.fileCount,
            subfolderCount = effectiveSubfolderCount,
            createdDate = resource.createdDate,
            lastBrowseDate = resource.lastBrowseDate,
            lastSyncDate = resource.lastSyncDate,
            readSpeedMbps = resource.readSpeedMbps,
            writeSpeedMbps = resource.writeSpeedMbps
        )
    }

    private fun inferSubfolderCount(resource: MediaResource, files: List<com.sza.fastmediasorter.domain.model.MediaFile>): Int {
        if (files.isEmpty()) return 0

        val rootPath = normalizePath(resource.path)
        val directories = mutableSetOf<String>()

        files.forEach { file ->
            val path = normalizePath(file.path)
            val parent = extractParent(path)

            if (!parent.isNullOrBlank()) {
                val isUnderRoot = rootPath.isNotBlank() && (parent == rootPath || parent.startsWith("$rootPath/"))
                if (rootPath.isBlank() || isUnderRoot) {
                    directories.add(parent)
                }
            }

            if (file.isDirectory) {
                directories.add(path)
            }
        }

        if (rootPath.isNotBlank()) {
            directories.remove(rootPath)
        }
        return directories.size
    }

    private fun normalizePath(path: String) = path.trim().trimEnd('/').replace("\\\\", "/")

    private fun extractParent(path: String): String? {
        val idx = path.lastIndexOf('/')
        return if (idx <= 0) null else path.substring(0, idx).trimEnd('/')
    }
}
