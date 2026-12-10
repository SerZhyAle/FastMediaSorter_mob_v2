package com.sza.fastmediasorter.domain.streams.facets

import java.util.Locale

/**
 * Resolves the effective language tokens of a stream row for filtering and facet discovery.
 *
 * Explicit catalog language tokens always win verbatim so a row tagged `country=UA, language=english`
 * is never misclassified. When a row leaves `language` blank (common on curated IPTV Live TV rows and
 * `.ua` radio rows), falls back to the primary language(s) of its `country` code or unambiguous
 * national ccTLD so language filters such as Ukrainian do not drop unlabeled national broadcasts.
 */
object StreamLanguageInference {

    private val PRIMARY_LANGUAGES_BY_COUNTRY: Map<String, List<String>> = mapOf(
        "AE" to listOf("arabic"),
        "AR" to listOf("spanish"),
        "AT" to listOf("german"),
        "AU" to listOf("english"),
        "AZ" to listOf("azerbaijani"),
        "BE" to listOf("dutch", "french"),
        "BG" to listOf("bulgarian"),
        "BO" to listOf("spanish"),
        "BR" to listOf("portuguese"),
        "BY" to listOf("belarusian", "russian"),
        "CA" to listOf("english", "french"),
        "CH" to listOf("german", "french", "italian"),
        "CL" to listOf("spanish"),
        "CN" to listOf("chinese"),
        "CO" to listOf("spanish"),
        "CZ" to listOf("czech"),
        "DE" to listOf("german"),
        "DK" to listOf("danish"),
        "DO" to listOf("spanish"),
        "EE" to listOf("estonian"),
        "EG" to listOf("arabic"),
        "ES" to listOf("spanish"),
        "FI" to listOf("finnish"),
        "FR" to listOf("french"),
        "GB" to listOf("english"),
        "GE" to listOf("georgian"),
        "GR" to listOf("greek"),
        "HK" to listOf("chinese"),
        "HR" to listOf("croatian"),
        "HU" to listOf("hungarian"),
        "ID" to listOf("indonesian"),
        "IE" to listOf("english"),
        "IL" to listOf("hebrew"),
        "IN" to listOf("hindi", "english"),
        "IQ" to listOf("arabic"),
        "IT" to listOf("italian"),
        "JP" to listOf("japanese"),
        "KR" to listOf("korean"),
        "KZ" to listOf("kazakh", "russian"),
        "LT" to listOf("lithuanian"),
        "LV" to listOf("latvian"),
        "MA" to listOf("arabic"),
        "MD" to listOf("romanian"),
        "MX" to listOf("spanish"),
        "NG" to listOf("english"),
        "NL" to listOf("dutch"),
        "NO" to listOf("norwegian"),
        "NZ" to listOf("english"),
        "PE" to listOf("spanish"),
        "PL" to listOf("polish"),
        "PT" to listOf("portuguese"),
        "QA" to listOf("arabic"),
        "RO" to listOf("romanian"),
        "RS" to listOf("serbian"),
        "RU" to listOf("russian"),
        "SA" to listOf("arabic"),
        "SE" to listOf("swedish"),
        "SI" to listOf("slovenian"),
        "SK" to listOf("slovak"),
        "TH" to listOf("thai"),
        "TR" to listOf("turkish"),
        "TW" to listOf("chinese"),
        "UA" to listOf("ukrainian"),
        "US" to listOf("english"),
        "VN" to listOf("vietnamese"),
        "ZA" to listOf("english"),
    )

    /**
     * Returns explicit trimmed language tokens when [language] is non-blank, otherwise falls back to
     * canonical language name(s) inferred from [country] or an unambiguous national ccTLD in [url].
     */
    fun effectiveLanguages(language: String?, country: String?, url: String): List<String> {
        val explicit = explicitTokens(language)
        val resolvedCountry = if (explicit.isEmpty()) {
            country?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
                ?: StreamDomainExtractor.inferredCountryCode(url)
        } else {
            null
        }
        return explicit.ifEmpty { resolvedCountry?.let { PRIMARY_LANGUAGES_BY_COUNTRY[it] }.orEmpty() }
    }

    private fun explicitTokens(language: String?): List<String> {
        if (language.isNullOrBlank()) return emptyList()
        return language.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }
}
