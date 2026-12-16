package com.sza.fastmediasorter.data.cloud

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * A parsed `cloud://<provider>[~<account>]/<rest>` location.
 *
 * [accountKey] is null for an account-less location, which stays valid and means "the account that
 * owns this location through a resource, else the provider's default account". [rest] is everything
 * after the first `/` of the authority, kept verbatim so legacy shapes such as a doubled slash in a
 * Dropbox path survive a parse and format round trip.
 */
data class CloudLocation(
    val provider: CloudProvider,
    val accountKey: String?,
    val rest: String
)

/**
 * The only code allowed to cut the authority of a `cloud://` string.
 *
 * The account is a suffix of the provider label, separated by `~` and percent-encoded. `~` is an
 * unreserved URI character that no provider alias contains, and [URLEncoder] encodes a `~` inside a
 * key, so the first `~` of an authority is always the delimiter. Plain string code on purpose: no
 * `android.net.Uri`, so the parser runs in JVM tests and on Glide and player threads alike.
 */
object CloudLocations {

    private const val SCHEME = "cloud://"
    private const val ACCOUNT_DELIMITER = '~'
    private const val ENCODING = "UTF-8"

    fun parse(raw: String): CloudLocation? {
        val normalized = normalize(raw)
        if (!normalized.startsWith(SCHEME)) return null
        val afterScheme = normalized.substring(SCHEME.length)
        val slash = afterScheme.indexOf('/')
        val authority = if (slash >= 0) afterScheme.substring(0, slash) else afterScheme
        val rest = if (slash >= 0) afterScheme.substring(slash + 1) else ""
        val split = splitAuthorityOrNull(authority)
        val provider = split?.let { providerOf(it.first) }
        return if (split == null || provider == null) null else CloudLocation(provider, split.second, rest)
    }

    /** Canonical form: lower-case provider host, the account suffix only for a non-blank key. */
    fun format(provider: CloudProvider, accountKey: String?, rest: String): String =
        "$SCHEME${authorityOf(hostOf(provider), accountKey)}/$rest"

    /** Provider label plus the optional account suffix, for callers that hold their own host text. */
    fun authorityOf(providerHost: String, accountKey: String?): String =
        if (accountKey.isNullOrBlank()) {
            providerHost
        } else {
            providerHost + ACCOUNT_DELIMITER + URLEncoder.encode(accountKey, ENCODING)
        }

    /** The same location bound to [accountKey]; a blank key removes the account. Non-cloud input is returned as is. */
    fun withAccount(raw: String, accountKey: String?): String {
        val location = parse(raw) ?: return raw
        return format(location.provider, accountKey, location.rest)
    }

    fun stripAccount(raw: String): String = withAccount(raw, null)

    fun accountOf(raw: String): String? = parse(raw)?.accountKey

    /**
     * Splits an authority into its provider token and decoded account key. A malformed percent
     * escape in the account part keeps the whole authority as the provider token with no account,
     * which no provider alias matches, so the location reads as unknown rather than as another
     * account's.
     */
    fun splitAuthority(authority: String): Pair<String, String?> =
        splitAuthorityOrNull(authority) ?: (authority to null)

    @Suppress("SwallowedException")
    private fun splitAuthorityOrNull(authority: String): Pair<String, String?>? {
        val delimiter = authority.indexOf(ACCOUNT_DELIMITER)
        if (delimiter < 0) return authority to null
        val account = try {
            URLDecoder.decode(authority.substring(delimiter + 1), ENCODING)
        } catch (e: IllegalArgumentException) {
            // A broken percent escape is not an account; the caller reads the location as unparseable.
            null
        }
        return account?.let { authority.substring(0, delimiter) to it.takeIf(String::isNotBlank) }
    }

    private fun normalize(raw: String): String =
        if (raw.startsWith("cloud:/") && !raw.startsWith(SCHEME)) raw.replaceFirst("cloud:/", SCHEME) else raw

    private fun providerOf(token: String): CloudProvider? = when (token.lowercase()) {
        "google_drive", "googledrive", "gdrive", "google" -> CloudProvider.GOOGLE_DRIVE
        "dropbox" -> CloudProvider.DROPBOX
        "onedrive", "msdrive" -> CloudProvider.ONEDRIVE
        else -> null
    }

    private fun hostOf(provider: CloudProvider): String = when (provider) {
        CloudProvider.GOOGLE_DRIVE -> "google_drive"
        CloudProvider.DROPBOX -> "dropbox"
        CloudProvider.ONEDRIVE -> "onedrive"
    }
}
