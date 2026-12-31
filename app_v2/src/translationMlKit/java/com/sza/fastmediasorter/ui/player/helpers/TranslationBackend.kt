package com.sza.fastmediasorter.ui.player.helpers

import android.content.Context
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.common.sdkinternal.MlKitContext
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.data.delivery.DeliveredNativeLibraryIncompatibleException
import com.sza.fastmediasorter.data.delivery.DeliveredNativeLibraryLoader
import com.sza.fastmediasorter.domain.delivery.DeliverableCapabilityRepository
import com.sza.fastmediasorter.domain.delivery.DeliverableSet
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.translation.TranslationLanguageCodeMapper
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.tasks.await
import timber.log.Timber
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume

/**
 * ML Kit translation + language-identification backend split out of [TranslationManager]
 * (S0386 Phase 01). Instance-scoped: carries the per-call [TranslationManager.TranslationCallback]
 * for the model-download prompt. Behavior is identical to the pre-split monolith.
 */
class TranslationBackend(
    private val context: Context,
    private val callback: TranslationManager.TranslationCallback,
    private val settingsRepository: SettingsRepository,
    private val capabilityRepository: DeliverableCapabilityRepository,
    private val libraryLoader: DeliveredNativeLibraryLoader
) : TextTranslationFacade {

    private var translator: Translator? = null

    private val languageIdentifier by lazy {
        LanguageIdentification.getClient(
            LanguageIdentificationOptions.Builder()
                .setConfidenceThreshold(0.5f)
                .build()
        )
    }
    // Lazy so getInstance() runs on first use behind ensureNativeLibrariesLoaded(), not at
    // construction (S0423: ML Kit is bundled, but keep the gated ordering to fail soft).
    private val modelManager by lazy { RemoteModelManager.getInstance() }

    private var currentSourceLang = TranslateLanguage.ENGLISH
    private var currentTargetLang = TranslateLanguage.RUSSIAN

    private fun ensureNativeLibrariesLoaded(): Boolean {
        if (!capabilityRepository.isInstalledBlocking(DeliverableSet.TRANSLATION)) {
            Timber.i("Translation engine not installed - native libraries unavailable")
            return false
        }
        try {
            libraryLoader.load(DeliverableSet.TRANSLATION)
        } catch (e: DeliveredNativeLibraryIncompatibleException) {
            Timber.i("Translation engine not loadable on this device - native libraries unavailable")
            return false
        } catch (e: Exception) {
            Timber.e(e, "Failed to load translation native libraries")
            return false
        }
        return ensureMlKitInitialized()
    }

    // S0423: ML Kit is bundled, so MlKitInitProvider runs at launch. Still initialize MlKitContext
    // explicitly (idempotent) before the first Translation/LanguageIdentification/RemoteModelManager
    // client is created, as a defensive net against provider-init ordering; otherwise getClient()/
    // getInstance() could throw "MlKitContext has not been initialized". Failure degrades to "no
    // translation" instead of a crash.
    private fun ensureMlKitInitialized(): Boolean = try {
        MlKitContext.initializeIfNeeded(context.applicationContext)
        true
    } catch (e: Exception) {
        Timber.e(e, "ML Kit context initialization failed - translation unavailable")
        false
    }

    override suspend fun getTargetLanguageCode(): String? {
        val settings = settingsRepository.getSettings().first()
        return TranslationManager.languageCodeToMLKit(settings.translationTargetLanguage)
    }

    override suspend fun detectLanguage(text: String): String {
        if (text.isBlank()) return TranslateLanguage.ENGLISH
        if (!ensureNativeLibrariesLoaded()) return TranslateLanguage.ENGLISH

        return try {
            val detectedLang = languageIdentifier.identifyLanguage(text).await()
            if (detectedLang == "und") { // Undetermined
                Timber.d("Language detection failed, using English as fallback")
                TranslateLanguage.ENGLISH
            } else {
                // ML Kit Language Identification may return BCP-47 tags with script subtags
                // (e.g. "ru-Latn", "hi-Latn") that ML Kit Translate rejects - its model names
                // expect bare [a-z]{2,3} codes. Strip the subtag and validate against the
                // supported set so a romanized tag degrades to its base language instead
                // of crashing inside model loading.
                val baseCode = detectedLang.substringBefore('-').lowercase(Locale.ROOT)
                if (baseCode in TranslationLanguageCodeMapper.supportedCodes) {
                    Timber.d("Detected language: $detectedLang -> $baseCode")
                    baseCode
                } else {
                    Timber.d("Detected language $detectedLang unsupported by Translate, using English fallback")
                    TranslateLanguage.ENGLISH
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Error detecting language")
            TranslateLanguage.ENGLISH
        }
    }

    /**
     * Check if a direct translation path exists between two languages in ML Kit.
     * ML Kit only supports translations to/from English, not between other language pairs.
     */
    private fun isDirectTranslationSupported(sourceLang: String, targetLang: String): Boolean {
        return sourceLang == TranslateLanguage.ENGLISH ||
               targetLang == TranslateLanguage.ENGLISH ||
               sourceLang == targetLang
    }

    override suspend fun translate(
        text: String,
        sourceLang: String,
        targetLang: String
    ): String? {
        if (text.isBlank()) return null

        // Capability gate: the translation engine must be bundled or downloaded (S0386 Pillar A).
        // The enable-point UX (Phase 06) prompts for download before reaching here; this is the
        // defensive fallback so a missing engine degrades to "no translation" instead of crashing.
        if (!ensureNativeLibrariesLoaded()) {
            return null
        }

        Timber.d("translate() called: sourceLang='$sourceLang', targetLang='$targetLang', textLength=${text.length}")

        // Auto-detect source language if requested
        val actualSourceLang = if (sourceLang == "auto") {
            val detected = detectLanguage(text)
            Timber.d("Auto-detection: sourceLang='auto' → detected='$detected'")
            detected
        } else {
            Timber.d("Using provided source language: '$sourceLang'")
            sourceLang
        }

        // If source and target are the same, return original text
        if (actualSourceLang == targetLang) {
            Timber.d("Source and target languages are identical, skipping translation")
            return text
        }

        try {
            if (!confirmPairModels(actualSourceLang, targetLang)) {
                Timber.d("Translation model download declined by user")
                return null
            }
            // Check if direct translation is supported
            if (!isDirectTranslationSupported(actualSourceLang, targetLang)) {
                Timber.d("Direct translation $actualSourceLang→$targetLang not supported. Using two-step via English.")

                // Step 1: source → English
                val intermediateText = translateDirect(text, actualSourceLang, TranslateLanguage.ENGLISH)
                if (intermediateText == null) {
                    Timber.e("Intermediate translation ($actualSourceLang→en) failed")
                    return null
                }

                Timber.d("Intermediate translation successful: ${text.take(50)}... → ${intermediateText.take(50)}...")

                // Step 2: English → target
                val finalText = translateDirect(intermediateText, TranslateLanguage.ENGLISH, targetLang)
                if (finalText == null) {
                    Timber.e("Final translation (en→$targetLang) failed")
                    return null
                }

                Timber.d("Two-step translation completed: $actualSourceLang→en→$targetLang")
                return finalText
            } else {
                // Direct translation supported
                return translateDirect(text, actualSourceLang, targetLang)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Translation error")
            callback.showError(context.getString(R.string.translation_error))
            return null
        }
    }

    private suspend fun translateDirect(
        text: String,
        sourceLang: String,
        targetLang: String
    ): String? {
        if (text.isBlank()) return null

        try {
            // Reinitialize translator if language pair changed
            Timber.d("translateDirect: translator=${translator != null}, current=($currentSourceLang→$currentTargetLang), requested=($sourceLang→$targetLang)")

            if (translator == null || sourceLang != currentSourceLang || targetLang != currentTargetLang) {
                translator?.close()

                Timber.d("Reinitializing translator (was: $currentSourceLang→$currentTargetLang, now: $sourceLang→$targetLang)")

                currentSourceLang = sourceLang
                currentTargetLang = targetLang

                val options = TranslatorOptions.Builder()
                    .setSourceLanguage(sourceLang)
                    .setTargetLanguage(targetLang)
                    .build()

                translator = Translation.getClient(options)

                // translate() already had the user confirm every missing model of the pair; this fetches
                // the source and target of this step and waits for a model that may still be loading.
                Timber.d("Ensuring translation model is ready: $targetLang")
                val ensureConditions = DownloadConditions.Builder().build()
                translator?.downloadModelIfNeeded(ensureConditions)?.await()
                Timber.d("Translation model ready for use: $targetLang")
            }

            return translator?.translate(text)?.await()
        } catch (e: CancellationException) {
            // The pair is recorded before its model is ready; keeping the translator would let the
            // next call of the same pair skip the download prompt and hit a missing model.
            resetTranslator()
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Direct translation error: $sourceLang→$targetLang")

            // Check if model is corrupted - delete and redownload automatically
            if (e.message?.contains("model files not found", ignoreCase = true) == true ||
                e.message?.contains("downloadModelIfNeeded", ignoreCase = true) == true) {
                Timber.w("Translation model appears corrupted, deleting and re-downloading: $targetLang")
                recoverCorruptedModel(text, targetLang).onSuccess { return it }
            }

            throw e
        }
    }

    /**
     * Delete the corrupted model, re-download it after the user's consent and retry once.
     *
     * @return success(null) when the user declined, success(text) after the retry, failure when
     * recovery itself failed so the caller rethrows its original error.
     */
    private suspend fun recoverCorruptedModel(text: String, targetLang: String): Result<String?> {
        return try {
            val targetModel = TranslateRemoteModel.Builder(targetLang).build()
            modelManager.deleteDownloadedModel(targetModel).await()
            Timber.i("Deleted corrupted translation model: $targetLang")

            // Prompt for re-download and wait (race-free) for the user's decision.
            if (!awaitModelDownloadConfirmation(languageName(targetLang))) {
                Timber.d("Translation model re-download declined by user")
                resetTranslator()
                return Result.success(null)
            }

            // Re-download model (no WiFi-only restriction)
            Timber.d("Starting translation model re-download: $targetLang")
            val conditions = DownloadConditions.Builder().build()
            translator?.downloadModelIfNeeded(conditions)?.await()
            Timber.i("Translation model re-download completed: $targetLang")

            Result.success(translator?.translate(text)?.await())
        } catch (e: CancellationException) {
            resetTranslator()
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Failed to recover corrupted translation model")
            Result.failure(e)
        }
    }

    /**
     * OCR-OVERLAY rule 3: one prompt names every model the pair still lacks - target, source and, for a pair
     * that goes through English, the English pivot - instead of the target alone.
     *
     * @return true when nothing is missing or the user confirmed the download.
     */
    private suspend fun confirmPairModels(sourceLang: String, targetLang: String): Boolean {
        val needed = linkedSetOf(targetLang, sourceLang)
        if (!isDirectTranslationSupported(sourceLang, targetLang)) needed.add(TranslateLanguage.ENGLISH)
        val missing = needed.filterNot { code ->
            modelManager.isModelDownloaded(TranslateRemoteModel.Builder(code).build()).await()
        }
        if (missing.isEmpty()) return true
        val targetName = languageName(targetLang)
        val others = missing.filter { it != targetLang }.map { languageName(it) }
        val label = if (others.isEmpty()) {
            targetName
        } else {
            context.getString(R.string.translation_models_download_list, targetName, others.joinToString(", "))
        }
        return awaitModelDownloadConfirmation(label)
    }

    /** The prompt is a sentence in the app's language, so the languages in it are named in that language. */
    private fun languageName(code: String): String =
        TranslationTextUtils.getLanguageName(code, Locale.forLanguageTag(LocaleHelper.getLanguage(context)))

    /**
     * Suspend until the user confirms or declines downloading a translation model.
     *
     * A continuation resumes reliably from any thread, and cancelling the enclosing scope
     * (e.g. activity destroyed) cancels it cleanly instead of leaking a poll loop.
     *
     * @return true if the user confirmed the download, false if declined/cancelled.
     */
    private suspend fun awaitModelDownloadConfirmation(modelsLabel: String): Boolean =
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            callback.showModelDownloadPrompt(
                modelsLabel,
                onConfirm = { if (cont.isActive) cont.resume(true) },
                onCancel = { if (cont.isActive) cont.resume(false) }
            )
        }

    override fun release() {
        resetTranslator()
    }

    private fun resetTranslator() {
        translator?.close()
        translator = null
    }
}
