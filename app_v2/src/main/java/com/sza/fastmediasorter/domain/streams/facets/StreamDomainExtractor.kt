package com.sza.fastmediasorter.domain.streams.facets

import java.util.Locale

/**
 * Pure-Kotlin URL host and top-level domain extraction for stream filtering and conservative
 * ccTLD-to-country fallback. Kept free of Android framework types so JVM unit tests and the
 * shared `domain/streams/facets` package stay platform-independent.
 */
object StreamDomainExtractor {

    private const val SCHEME_SEPARATOR = "://"
    private const val PUNYCODE_PREFIX = "xn--"
    private const val MIN_TLD_LENGTH = 2
    private const val IPV4_PART_COUNT = 4

    /**
     * Unambiguous national ccTLDs mapped to their ISO 3166-1 alpha-2 country code.
     * Generic or widely repurposed 2-letter TLDs (`.tv`, `.fm`, `.co`, `.io`, `.ai`, `.me`, `.cc`,
     * `.gg`, `.to`, `.ly`, `.st`, `.dj`, `.am`, `.ws`, `.nu`, `.la`, `.ms`, `.so`, `.tk`, `.sh`,
     * `.sc`, `.im`) are deliberately omitted so commercial stream hosts are never misattributed.
     */
    private val NATIONAL_CCTLD_TO_COUNTRY: Map<String, String> = mapOf(
        ".ae" to "AE",
        ".ar" to "AR",
        ".at" to "AT",
        ".au" to "AU",
        ".az" to "AZ",
        ".be" to "BE",
        ".bg" to "BG",
        ".bo" to "BO",
        ".br" to "BR",
        ".by" to "BY",
        ".ca" to "CA",
        ".ch" to "CH",
        ".cl" to "CL",
        ".cn" to "CN",
        ".cz" to "CZ",
        ".de" to "DE",
        ".dk" to "DK",
        ".do" to "DO",
        ".ee" to "EE",
        ".eg" to "EG",
        ".es" to "ES",
        ".fi" to "FI",
        ".fr" to "FR",
        ".gb" to "GB",
        ".ge" to "GE",
        ".gr" to "GR",
        ".hk" to "HK",
        ".hr" to "HR",
        ".hu" to "HU",
        ".id" to "ID",
        ".ie" to "IE",
        ".il" to "IL",
        ".in" to "IN",
        ".iq" to "IQ",
        ".it" to "IT",
        ".jp" to "JP",
        ".kr" to "KR",
        ".kz" to "KZ",
        ".lt" to "LT",
        ".lv" to "LV",
        ".ma" to "MA",
        ".md" to "MD",
        ".mx" to "MX",
        ".ng" to "NG",
        ".nl" to "NL",
        ".no" to "NO",
        ".nz" to "NZ",
        ".pe" to "PE",
        ".pl" to "PL",
        ".pt" to "PT",
        ".qa" to "QA",
        ".ro" to "RO",
        ".rs" to "RS",
        ".ru" to "RU",
        ".sa" to "SA",
        ".se" to "SE",
        ".si" to "SI",
        ".sk" to "SK",
        ".th" to "TH",
        ".tr" to "TR",
        ".tw" to "TW",
        ".ua" to "UA",
        ".uk" to "GB",
        ".us" to "US",
        ".vn" to "VN",
        ".za" to "ZA",
    )

    /**
     * Returns the normalized lowercase top-level domain with leading dot (e.g. `.ua`, `.com`),
     * or null for IP literals, single-label hosts, or malformed URLs.
     */
    fun extractTld(url: String): String? =
        extractHost(url)
            ?.substringAfterLast('.', missingDelimiterValue = "")
            ?.takeIf(::isValidTldLabel)
            ?.let { ".$it" }

    /**
     * Returns an ISO 3166-1 alpha-2 country code only when [url]'s TLD is an unambiguous national
     * ccTLD (e.g. `.ua` -> `UA`), or null otherwise.
     */
    fun inferredCountryCode(url: String): String? =
        extractTld(url)?.let { NATIONAL_CCTLD_TO_COUNTRY[it] }

    internal fun extractHost(url: String): String? {
        val trimmed = url.trim()
        val schemeEnd = trimmed.indexOf(SCHEME_SEPARATOR)
        val authorityStart = if (schemeEnd > 0) schemeEnd + SCHEME_SEPARATOR.length else -1
        val authority = if (authorityStart in 1 until trimmed.length) {
            trimmed.substring(authorityStart, findAuthorityEnd(trimmed, authorityStart))
        } else {
            ""
        }
        val hostPort = authority.substringAfterLast('@')
        val host = if (hostPort.isNotEmpty() && !hostPort.startsWith('[')) {
            hostPort.substringBefore(':').trimEnd('.').lowercase(Locale.ROOT)
        } else {
            ""
        }
        return host.takeIf { it.isNotEmpty() && it.indexOf('.') > 0 && !isIpv4Literal(it) }
    }

    private fun findAuthorityEnd(url: String, start: Int): Int {
        var index = start
        while (index < url.length) {
            val ch = url[index]
            if (ch == '/' || ch == '?' || ch == '#') break
            index++
        }
        return index
    }

    private fun isIpv4Literal(host: String): Boolean {
        val parts = host.split('.')
        return parts.size == IPV4_PART_COUNT &&
            parts.all { part -> part.isNotEmpty() && part.all { it in '0'..'9' } }
    }

    private fun isValidTldLabel(label: String): Boolean = when {
        label.length < MIN_TLD_LENGTH -> false
        label.startsWith(PUNYCODE_PREFIX) ->
            label.length > PUNYCODE_PREFIX.length &&
                label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
        else -> label.all { it in 'a'..'z' }
    }
}
