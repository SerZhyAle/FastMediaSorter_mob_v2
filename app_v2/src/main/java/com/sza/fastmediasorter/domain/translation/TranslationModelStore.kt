package com.sza.fastmediasorter.domain.translation

import javax.inject.Inject
import javax.inject.Singleton

/**
 * Downloaded translation language models of the provider (OCR-OVERLAY rule 6: a provider-managed model
 * still needs a removal route). Codes are the provider's language codes.
 */
interface TranslationModelStore {
    /** Removable downloaded languages; the built-in English model is never listed. */
    suspend fun downloadedLanguages(): List<String>

    /** @return true when the model is gone afterwards. */
    suspend fun delete(language: String): Boolean
}

/** Bound in flavors that ship no translation provider. */
@Singleton
class NoOpTranslationModelStore @Inject constructor() : TranslationModelStore {
    override suspend fun downloadedLanguages(): List<String> = emptyList()
    override suspend fun delete(language: String): Boolean = false
}
