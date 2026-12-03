package com.sza.fastmediasorter.ui.settings.search

import android.content.Context
import com.sza.fastmediasorter.core.util.UiLanguageCatalog

/** Locale tag sets of the settings search pipeline. */
object SupportedSearchLocales {

    /**
     * The authored languages the settings manifest and reference are published in. The order MUST match
     * the project's `values/`, `values-ru/`, `values-uk/` directories.
     */
    val authoredTags: List<String> = listOf("en", "ru", "uk")

    /**
     * Every language the interface ships: the ones search matches a query in. Read from
     * `locales_config.xml`, so a new interface language becomes searchable without a change here.
     */
    fun interfaceTags(context: Context): List<String> {
        UiLanguageCatalog.ensureInitialized(context)
        return UiLanguageCatalog.supportedTags
    }
}
