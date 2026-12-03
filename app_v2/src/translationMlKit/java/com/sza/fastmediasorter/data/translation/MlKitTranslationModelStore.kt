package com.sza.fastmediasorter.data.translation

import android.content.Context
import com.google.mlkit.common.MlKitException
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.common.sdkinternal.MlKitContext
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.sza.fastmediasorter.domain.delivery.DeliverableCapabilityRepository
import com.sza.fastmediasorter.domain.delivery.DeliverableSet
import com.sza.fastmediasorter.domain.translation.TranslationModelStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.tasks.await
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MlKitTranslationModelStore @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val capabilityRepository: DeliverableCapabilityRepository
) : TranslationModelStore {

    override suspend fun downloadedLanguages(): List<String> {
        val manager = modelManager() ?: return emptyList()
        return try {
            manager.getDownloadedModels(TranslateRemoteModel::class.java).await()
                .map { it.language }
                // ML Kit keeps English built in and refuses to delete it, so it is not a removable row.
                .filter { it != TranslateLanguage.ENGLISH }
                .sorted()
        } catch (e: MlKitException) {
            Timber.w(e, "Translation model list unavailable")
            emptyList()
        }
    }

    override suspend fun delete(language: String): Boolean {
        val manager = modelManager()
        if (manager == null || language == TranslateLanguage.ENGLISH) return false
        return try {
            manager.deleteDownloadedModel(TranslateRemoteModel.Builder(language).build()).await()
            true
        } catch (e: MlKitException) {
            Timber.w(e, "Translation model delete failed: %s", language)
            false
        }
    }

    /**
     * Null while the translation engine is not installed: no model can exist then, and the same
     * MlKitContext guard as TranslationBackend keeps getInstance() from throwing on an uninitialised context.
     */
    private suspend fun modelManager(): RemoteModelManager? {
        if (!capabilityRepository.isInstalled(DeliverableSet.TRANSLATION)) return null
        return try {
            MlKitContext.initializeIfNeeded(context.applicationContext)
            RemoteModelManager.getInstance()
        } catch (e: IllegalStateException) {
            Timber.w(e, "ML Kit context unavailable - no translation models listed")
            null
        }
    }
}
