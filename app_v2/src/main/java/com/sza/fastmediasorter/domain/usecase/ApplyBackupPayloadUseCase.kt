package com.sza.fastmediasorter.domain.usecase

import android.content.Context
import androidx.room.withTransaction
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.local.db.AppDatabase
import com.sza.fastmediasorter.data.local.db.LauncherCellEntity
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.SettingsBackupDocument
import com.sza.fastmediasorter.domain.model.SettingsRestoreMode
import com.sza.fastmediasorter.domain.model.SettingsRestorePreview
import com.sza.fastmediasorter.domain.model.SharedSettingsEnvelope
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellCommand
import com.sza.fastmediasorter.domain.repository.LauncherJournalRepository
import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import com.sza.fastmediasorter.domain.repository.RawSettingsRepository
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.ScheduledOperationRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.util.getPackageInfoCompat
import com.sza.fastmediasorter.worker.WorkManagerScheduler
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/**
 * S0406: single applier that restores a [BackupPayload] into app state - settings, resources,
 * network credentials (without passwords, S5117), favorites, scheduled operations, launcher desktop items
 * and saved site authorizations. Shared by the local-file import and Google Drive restore paths.
 * Tolerant of null sections so older (v4) backups apply without throwing. Merge keys per research/03.
 */
// One collaborator per restored section plus the dispatcher the whole apply is pinned to; a holder object
// would hide the Hilt wiring without reducing what this applier genuinely depends on.
@Suppress("LongParameterList")
class ApplyBackupPayloadUseCase @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val db: AppDatabase,
    private val settingsRepository: SettingsRepository,
    private val setStatisticsCollectionEnabled: SetStatisticsCollectionEnabledUseCase,
    private val rawSettingsRepository: RawSettingsRepository,
    private val resourceRepository: ResourceRepository,
    private val scheduledOperationRepository: ScheduledOperationRepository,
    private val credentialsRepository: NetworkCredentialsRepository,
    private val workManagerScheduler: WorkManagerScheduler,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher
) {
    data class RestoreSummary(
        val settingsRestored: Boolean,
        val resourcesAdded: Int,
        val resourcesUpdated: Int,
        val resourcesNeedingAuth: Int,
        val credentialsRestored: Int,
        val favoritesAdded: Int,
        val favoritesSkipped: Int,
        val scheduledOpsAdded: Int,
        val launcherCellsRestored: Int = 0,
        val launcherRecentsRestored: Int = 0
    )

    /** What [document] holds and what this device would skip. Changes nothing. */
    suspend fun preview(document: SettingsBackupDocument): SettingsRestorePreview = when (document) {
        is SettingsBackupDocument.SharedEnvelope -> preview(document.envelope)
        is SettingsBackupDocument.LegacyNative -> preview(document.payload)
    }

    /** What [envelope] holds and what this device would skip. Changes nothing. */
    fun preview(envelope: SharedSettingsEnvelope): SettingsRestorePreview {
        val applied = (envelope.settings.size - envelope.unknownEnumKeys.size).coerceAtLeast(0)
        return SettingsRestorePreview(
            createdAt = envelope.exportedAt,
            deviceModel = envelope.producer,
            appVersionName = "${envelope.versionMajor}.${envelope.versionMinor}",
            resourceCount = 0,
            favoritesCount = 0,
            skippedSettings = envelope.totalSkippedCount,
            canMerge = true,
            producer = envelope.producer,
            appliedSettingsCount = applied,
            skippedOtherProductExtensions = envelope.skippedOtherProductExtensions,
            degradedKeysCount = envelope.degradedOrClampedKeys.size
        )
    }

    /** What [payload] holds and what this device would skip. Changes nothing. */
    suspend fun preview(payload: BackupPayload): SettingsRestorePreview {
        val rawSettings = payload.rawSettings.orEmpty()
        return SettingsRestorePreview(
            createdAt = payload.createdAt.orEmpty(),
            deviceModel = payload.deviceModel.orEmpty(),
            appVersionName = payload.appVersionName.orEmpty(),
            resourceCount = payload.resources?.size ?: 0,
            favoritesCount = payload.favorites?.size ?: 0,
            skippedSettings = if (rawSettings.isEmpty()) 0 else rawSettingsRepository.countSkipped(rawSettings),
            // The typed section names every setting, so only the stored entries can be merged.
            canMerge = rawSettings.isNotEmpty()
        )
    }

    /** Applies either a shared `sza-settings-backup` envelope or a legacy native `BackupPayload`. */
    suspend operator fun invoke(
        document: SettingsBackupDocument,
        mode: SettingsRestoreMode = SettingsRestoreMode.REPLACE
    ): RestoreSummary = when (document) {
        is SettingsBackupDocument.SharedEnvelope -> applySharedEnvelope(document.envelope, mode)
        is SettingsBackupDocument.LegacyNative -> invoke(document.payload, mode)
    }

    /**
     * Applies a validated `sza-settings-backup` 1.x [envelope] under a verified snapshot and rollback
     * guard (SETTINGS-BACKUP 0.2 rules 3-4).
     */
    suspend fun applySharedEnvelope(
        envelope: SharedSettingsEnvelope,
        mode: SettingsRestoreMode = SettingsRestoreMode.REPLACE
    ): RestoreSummary = withContext(ioDispatcher + NonCancellable) {
        var appliedLanguage: String? = null
        rawSettingsRepository.withSettingsRollback {
            val currentLanguage = LocaleHelper.getLanguage(context)
            val allowedExtensions = envelope.ownExtensionPreferences
                .filter { SharedSettingsKeyRegistry.isAllowedInFmsAExtension(it.key) }
            if (allowedExtensions.isNotEmpty()) {
                rawSettingsRepository.importAll(allowedExtensions)
            }
            settingsRepository.updateSettings { current ->
                val result = SharedSettingsMapper.applySharedSettings(
                    settingsMap = envelope.settings,
                    currentSettings = current,
                    currentLanguage = currentLanguage,
                    mode = mode
                )
                appliedLanguage = result.language
                result.settings
            }
            if (!settingsRepository.getSettings().first().enableStatistics) {
                setStatisticsCollectionEnabled(false)
            }
        }
        appliedLanguage?.takeIf { it != LocaleHelper.getLanguage(context) }?.let { lang ->
            Timber.d("ApplySharedEnvelope: applying interface language %s", lang)
            LocaleHelper.applyLanguageLive(context, lang)
        }
        Timber.i(
            "ApplySharedEnvelope done: producer=%s mode=%s applied=%d skipped=%d",
            envelope.producer,
            mode,
            envelope.settings.size,
            envelope.totalSkippedCount
        )
        RestoreSummary(
            settingsRestored = true,
            resourcesAdded = 0,
            resourcesUpdated = 0,
            resourcesNeedingAuth = 0,
            credentialsRestored = 0,
            favoritesAdded = 0,
            favoritesSkipped = 0,
            scheduledOpsAdded = 0
        )
    }

    /**
     * Applies [payload] whole or not at all: the Room commit is the last step that can fail, and the settings
     * and site sessions written before it are returned when it does.
     */
    suspend operator fun invoke(
        payload: BackupPayload,
        mode: SettingsRestoreMode = SettingsRestoreMode.REPLACE
    ): RestoreSummary = withContext(ioDispatcher + NonCancellable) {
        // S0727: restores via Room/DataStore are main-safe, but the Google Drive restore path may call
        // this off a Main coroutine; pin the whole apply to IO so no caller blocks the UI thread.
        // Not cancellable: see withSettingsRollback, whose reason also covers the steps after it.
        BackupPayloadReader.requireApplicable(payload)
        val enabledScheduledOpIds = mutableListOf<Long>()
        val summary = rawSettingsRepository.withSettingsRollback {
            applySections(payload, mode, enabledScheduledOpIds)
        }

        // Reschedule enabled operations after the transaction commits (WorkManager runs outside the tx).
        // The restored settings (and so a paused scheduler) are already written, so a pause keeps these
        // rows stored without queueing a run that would fire under "Pause all".
        enabledScheduledOpIds.forEach { id ->
            scheduledOperationRepository.getById(id)?.let { workManagerScheduler.scheduleOperationUnlessPaused(it) }
        }

        // S2571: last action of the restore, after the transaction and after the summary is built -
        // applyLanguageLive re-creates the activity stack, and anything sequenced behind it can be lost
        // with the cancelled coroutine. Skipped when the backup names the language already in effect, so
        // an ordinary restore re-creates nothing.
        // `as? String` rather than a plain read: Gson bypasses Kotlin's non-null guarantee and leaves
        // this field null for a backup written before it existed, which a safe call on a non-null type
        // would not catch - the same hazard BackupMapper.gsonSafe exists for.
        (payload.settings?.language as? String)?.trim()?.takeIf {
            it.isNotEmpty() && it != LocaleHelper.getLanguage(context)
        }?.let { language ->
            Timber.d("ApplyBackup: applying interface language %s", language)
            LocaleHelper.applyLanguageLive(context, language)
        }

        summary
    }

    // One block per backup section, in restore order; the length tracks the number of sections.
    // S5117: site sign-ins of an older copy are not a section - their cookies are secrets and stay unread.
    @Suppress("LongMethod", "CyclomaticComplexMethod")
    private suspend fun applySections(
        payload: BackupPayload,
        mode: SettingsRestoreMode,
        enabledScheduledOpIds: MutableList<Long>
    ): RestoreSummary {
        val merge = mode == SettingsRestoreMode.MERGE && !payload.rawSettings.isNullOrEmpty()
        if (payload.version < BackupPayload.CURRENT_VERSION) {
            Timber.w(
                "ApplyBackup: restoring older backup v%d (current v%d)",
                payload.version,
                BackupPayload.CURRENT_VERSION
            )
        }

        // 1. Settings (full replace, merged onto current to preserve unknown/local-only fields).
        var settingsRestored = false
        payload.settings?.takeUnless { merge }?.let { backupSettings ->
            settingsRepository.updateSettings { current ->
                BackupMapper.toAppSettings(backupSettings, current, payload.version)
            }
            settingsRestored = true
        }

        // S3130: the raw section goes on top of the typed one. The typed pass runs first because it
        // carries the trust rules for older payloads; the raw section exists only in payloads this
        // build's own format produced, where it is an exact superset of the typed fields.
        payload.rawSettings?.takeIf { it.isNotEmpty() }?.let { rawSettings ->
            rawSettingsRepository.importAll(rawSettings)
            settingsRestored = true
        }

        // Read after both passes: the raw section can write enable_statistics after the typed one.
        if (settingsRestored && !settingsRepository.getSettings().first().enableStatistics) {
            setStatisticsCollectionEnabled(false)
        }

        // S4238: entries return without a token and with a fresh device id, so the account asks for its
        // password once; resources bound to the same identity find the entry again by that identity.
        payload.exchangeAccounts?.takeIf { it.isNotEmpty() }?.let { accounts ->
            val restored = rawSettingsRepository.importExchangeAccounts(accounts)
            Timber.i("ApplyBackup: %d exchange account entries restored, each waits for sign-in", restored)
        }

        // 2-6. S0732: the Room sections commit all-or-nothing in one transaction;
        // a kill mid-restore no longer leaves a partial DB. Counts are hoisted out so
        // RestoreSummary can read them; WorkManager scheduling is deferred to after commit.
        var credentialsRestored = 0
        var resourcesAdded = 0
        var resourcesUpdated = 0
        var resourcesNeedingAuth = 0
        var favoritesAdded = 0
        var favoritesSkipped = 0
        var scheduledOpsAdded = 0
        var launcherCellsRestored = 0
        var launcherRecentsRestored = 0
        val favoritesDao = db.favoritesDao()
        val launcherCellDao = db.launcherCellDao()

        db.withTransaction {
            // 2. Network credentials (merge by credentialId). S5117: the copy brings no password or key, so a
            // matched row keeps the ones stored here and a new row waits for them to be entered.
            payload.networkCredentials?.let { creds ->
                val existing = credentialsRepository.getAllCredentials().first().associateBy { it.credentialId }
                creds.forEach { backupCred ->
                    try {
                        val entity = BackupMapper.toNetworkCredentialsEntity(backupCred)
                        val prior = existing[entity.credentialId]
                        if (prior != null) {
                            credentialsRepository.update(
                                entity.copy(
                                    id = prior.id,
                                    encryptedPassword = prior.encryptedPassword,
                                    sshPrivateKey = prior.sshPrivateKey
                                )
                            )
                        } else {
                            credentialsRepository.insert(entity)
                        }
                        credentialsRestored++
                    } catch (e: Exception) {
                        // Cancellation must abort the whole transaction, not be logged as one skipped
                        // row: swallowing it here would let the loop run on and commit a partial
                        // restore, defeating the all-or-nothing guarantee this block exists for.
                        e.rethrowIfCancellation()
                        Timber.w(e, "ApplyBackup: skip credential %s", backupCred.credentialId)
                    }
                }
            }

            // 3. Resources (merge by path+type / cloud key; keep id on update).
            payload.resources?.let { backupResources ->
                val existingResources = resourceRepository.getAllResourcesSync()
                backupResources.forEach { backupRes ->
                    try {
                        val candidate = BackupMapper.toMediaResource(backupRes)
                        val existing = existingResources.firstOrNull { isSameResource(it, candidate) }
                        if (existing != null) {
                            resourceRepository.updateResource(keepKnownExchangeState(candidate, existing))
                            resourcesUpdated++
                        } else {
                            resourceRepository.addResource(candidate)
                            resourcesAdded++
                            if (candidate.type == ResourceType.CLOUD) resourcesNeedingAuth++
                        }
                    } catch (e: Exception) {
                        e.rethrowIfCancellation()
                        Timber.w(e, "ApplyBackup: skip resource %s", backupRes.name)
                    }
                }
            }

            // 4. Favorites (dedup by uri, resolve resource by path).
            payload.favorites?.let { favorites ->
                val resourcesByPath = resourceRepository.getAllResourcesSync().associateBy { it.path }
                favorites.forEach { backupFav ->
                    if (favoritesDao.isFavoriteSync(backupFav.uri)) {
                        favoritesSkipped++
                        return@forEach
                    }
                    val localResource = resourcesByPath[backupFav.resourcePath]
                    if (localResource == null) {
                        favoritesSkipped++
                        return@forEach
                    }
                    try {
                        favoritesDao.insert(BackupMapper.toFavoritesEntity(backupFav, localResource.id))
                        favoritesAdded++
                    } catch (e: Exception) {
                        e.rethrowIfCancellation()
                        Timber.w(e, "ApplyBackup: skip favorite %s", backupFav.displayName)
                        favoritesSkipped++
                    }
                }
            }

            // 5. Scheduled operations (upsert rows here; reschedule enabled ops after commit).
            payload.scheduledOperations?.let { ops ->
                val resourcesByPath = resourceRepository.getAllResourcesSync().associateBy { it.path }
                ops.forEach { backupOp ->
                    try {
                        val op = BackupMapper.toScheduledOperation(backupOp, resourcesByPath) ?: return@forEach
                        val newId = scheduledOperationRepository.upsert(op)
                        if (op.isEnabled) enabledScheduledOpIds.add(newId)
                        scheduledOpsAdded++
                    } catch (e: Exception) {
                        e.rethrowIfCancellation()
                        Timber.w(e, "ApplyBackup: skip scheduled op")
                    }
                }
            }

            // 5b. FMSAND-5615: Folder auto-sorting rules (replace all or deduplicate on merge).
            restoreAutoSortRules(payload, merge)

            // 6. Launcher desktop cells (shortcuts, gadgets, sections).
            val keepDesktop = merge && launcherCellDao.getAllCellsSync().isNotEmpty()
            payload.launcherCells?.takeUnless { keepDesktop }?.let { cells ->
                launcherCellDao.deleteAll()
                val entitiesToInsert = mutableListOf<LauncherCellEntity>()
                val packageManager = context.packageManager
                cells.forEach { backupCell ->
                    try {
                        val target = backupCell.target
                        val isApp = backupCell.kind == "SHORTCUT" &&
                            target.startsWith(LauncherCellCommand.PREFIX_APP)
                        val isPin = backupCell.kind == "SHORTCUT" &&
                            target.startsWith(LauncherCellCommand.PREFIX_PIN)
                        if (isApp || isPin) {
                            val pkg = if (isApp) {
                                target.removePrefix(LauncherCellCommand.PREFIX_APP)
                            } else {
                                target.removePrefix(LauncherCellCommand.PREFIX_PIN).substringBefore(":")
                            }
                            val isInstalled = try {
                                packageManager.getPackageInfoCompat(pkg, 0)
                                true
                            } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
                                false
                            } catch (e: Exception) {
                                e.rethrowIfCancellation()
                                false
                            }
                            if (!isInstalled) {
                                Timber.i("ApplyBackup: skip launcher shortcut for uninstalled %s", pkg)
                                return@forEach
                            }
                        }
                        entitiesToInsert.add(BackupMapper.toLauncherCellEntity(backupCell))
                        launcherCellsRestored++
                    } catch (e: Exception) {
                        e.rethrowIfCancellation()
                        Timber.w(e, "ApplyBackup: skip launcher cell %s", backupCell.target)
                    }
                }
                if (entitiesToInsert.isNotEmpty()) {
                    launcherCellDao.insertAll(entitiesToInsert)
                }
            }

            // 6b. S3836: launcher recents merge onto what is here; nothing local is deleted.
            payload.launcherRecents?.let { recents ->
                val journalDao = db.launcherJournalDao()
                val statsDao = db.launcherLaunchStatsDao()
                val recentsMerge = BackupMapper.mergeLauncherRecents(
                    recents,
                    journalDao.getAllSync(),
                    statsDao.getAllSync()
                )
                recentsMerge.journal.forEach { journalDao.insert(it) }
                if (recentsMerge.stats.isNotEmpty()) {
                    statsDao.upsertAll(recentsMerge.stats)
                }
                journalDao.trim(LauncherJournalRepository.MAX_RECENT_PROGRAMS)
                launcherRecentsRestored = recentsMerge.journal.size
            }
        }

        Timber.i(
            "ApplyBackup done: res +%d ~%d, creds %d, favs +%d, ops %d, launcher %d",
            resourcesAdded,
            resourcesUpdated,
            credentialsRestored,
            favoritesAdded,
            scheduledOpsAdded,
            launcherCellsRestored
        )

        return RestoreSummary(
            settingsRestored = settingsRestored,
            resourcesAdded = resourcesAdded,
            resourcesUpdated = resourcesUpdated,
            resourcesNeedingAuth = resourcesNeedingAuth,
            credentialsRestored = credentialsRestored,
            favoritesAdded = favoritesAdded,
            favoritesSkipped = favoritesSkipped,
            scheduledOpsAdded = scheduledOpsAdded,
            launcherCellsRestored = launcherCellsRestored,
            launcherRecentsRestored = launcherRecentsRestored
        )
    }

    private suspend fun restoreAutoSortRules(payload: BackupPayload, merge: Boolean) {
        val rules = payload.autoSortRules ?: return
        val dao = db.autoSortRuleDao()
        if (!merge) dao.deleteAll()
        val existingKeys = if (merge) {
            dao.getAllSync().map { rule ->
                Triple(
                    rule.sourceResourceId,
                    rule.name.lowercase(),
                    Pair(rule.targetResourceId, rule.targetSubfolder.orEmpty()),
                )
            }.toMutableSet()
        } else {
            mutableSetOf()
        }
        val resourcesByPath = resourceRepository.getAllResourcesSync().associateBy { it.path }
        val toInsert = mutableListOf<com.sza.fastmediasorter.data.local.db.AutoSortRuleEntity>()
        rules.forEach { backupRule ->
            runCatching {
                val mapped = BackupMapper.toAutoSortRule(backupRule, resourcesByPath) ?: return@forEach
                val dedupKey = Triple(
                    mapped.sourceResourceId,
                    mapped.name.lowercase(),
                    Pair(mapped.targetResourceId, mapped.targetSubfolder.orEmpty()),
                )
                if (existingKeys.add(dedupKey)) {
                    toInsert.add(BackupMapper.toAutoSortRuleEntity(mapped))
                }
            }.onFailure { throwable ->
                throwable.rethrowIfCancellation()
                Timber.w(throwable, "ApplyBackup: skip auto-sort rule %s", backupRule.name)
            }
        }
        if (toInsert.isNotEmpty()) dao.upsertAll(toInsert)
    }

    private fun isSameResource(existing: MediaResource, candidate: MediaResource): Boolean {
        val exchangeIdentity = candidate.exchangeAccount != null && candidate.exchangeResourceId != null
        return when {
            // S4238: the directory's own identity outlives a changed path, so it decides before the path does.
            exchangeIdentity && existing.exchangeAccount == candidate.exchangeAccount &&
                existing.exchangeResourceId == candidate.exchangeResourceId -> true
            existing.type == ResourceType.CLOUD && candidate.type == ResourceType.CLOUD ->
                existing.cloudProvider == candidate.cloudProvider &&
                    existing.cloudFolderId == candidate.cloudFolderId &&
                    existing.accountId == candidate.accountId
            else -> existing.type == candidate.type && existing.path == candidate.path
        }
    }

    /**
     * S4238: a copy that does not know the exchange binding, the pinned server key or the extra access
     * paths (taken before they were carried, or from a resource that never had them) must not clear what
     * the matched row already holds - clearing the key would leave the host unpinned. S5115: nor may it
     * change or clear the PIN of a protected row, whatever it carries.
     */
    private fun keepKnownExchangeState(candidate: MediaResource, existing: MediaResource): MediaResource =
        candidate.withPinKeptFrom(existing).copy(
            id = existing.id,
            hostKeyFingerprint = candidate.hostKeyFingerprint ?: existing.hostKeyFingerprint,
            altAccessPaths = candidate.altAccessPaths.ifEmpty { existing.altAccessPaths },
            exchangeAccount = candidate.exchangeAccount ?: existing.exchangeAccount,
            exchangeResourceId = candidate.exchangeResourceId ?: existing.exchangeResourceId,
            exchangeDeviceName = candidate.exchangeDeviceName ?: existing.exchangeDeviceName
        )
}
