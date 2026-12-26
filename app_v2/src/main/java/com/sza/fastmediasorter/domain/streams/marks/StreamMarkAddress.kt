package com.sza.fastmediasorter.domain.streams.marks

import java.security.MessageDigest
import java.util.Locale
import kotlin.io.encoding.Base64

/**
 * Rules 7 and 8 of STREAM-MARKS-SYNC: the identity and the id of an address, and whether it may leave the device.
 *
 * Not the key the database files a channel under: that one comes from the product's own normalizer. The two agree on
 * ordinary addresses, but only this one is the same text in every program of the family.
 */
object StreamMarkAddress {

    enum class Verdict {
        OK,

        /** Holds a login, a secret parameter or a credential, or names an exchange broadcast; its marks stay here. */
        PRIVATE,

        /** No host, a scheme no program of the family plays, or longer than the contract allows. */
        FOREIGN,
    }

    const val MAX_ADDRESS_LENGTH = 8_192

    private const val ID_BYTES = 16
    private const val SCHEME_HTTPS = "https"
    private const val WEB_TOKEN = "web"
    private const val EXCHANGE_BROADCAST_PATH = "/v2/b/"
    private const val ESCAPED_AMPERSAND = "amp;"

    // The path may hold a line break and the tail may not, exactly as in the contract's reference reader.
    private val ADDRESS = Regex("([A-Za-z][A-Za-z0-9+.\\-]*)://([^/?#]*)([^?#]*[^\\n]*)")
    private val HOST_AND_PORT = Regex("(.*):(\\d*)")
    private val CREDENTIAL_PATH = Regex("/(live|movie|series)/[^/]+/[^/]+/[^/]+")
    private val WEB_SCHEMES = setOf("http", SCHEME_HTTPS)
    private val PLAYED_SCHEMES = WEB_SCHEMES + "rtsp"
    private val DEFAULT_PORTS = mapOf("http" to "80", SCHEME_HTTPS to "443", "rtsp" to "554")

    /** Rule 12 of STREAM-LIBRARY-BACKUP, whose private test rule 8 takes over. */
    private val SECRET_PARAMETERS = setOf(
        "token", "auth", "authorization", "password", "pass", "pwd", "key", "secret", "sig", "signature", "apikey",
        "access_token", "api_key", "client_secret", "refresh_token", "x-amz-signature", "x-amz-credential",
        "x-amz-security-token", "wmsauthsign", "hdnts", "hdnea", "policy", "key-pair-id",
    )

    private class Parts(
        val scheme: String,
        val userInfo: String?,
        val host: String,
        val port: String,
        val path: String,
        val tail: String,
    )

    /** The identity of rule 7; a text that is no address is its own identity. */
    fun identityOf(address: String): String = partsOf(address)?.let(::identityText) ?: address.trim()

    /** The 22-character id `order` names a channel by. */
    fun idOf(identity: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
        return Base64.UrlSafe.encode(digest, 0, ID_BYTES).trimEnd('=')
    }

    fun hostOf(address: String): String = partsOf(address)?.host.orEmpty()

    /**
     * [isPublished] answers for an identity whether the published bank lists it: such an address is public whatever it
     * looks like. Without an answer the address is private in doubt.
     */
    fun verdictOf(address: String, isPublished: (String) -> Boolean = { false }): Verdict {
        val parts = if (address.length > MAX_ADDRESS_LENGTH) null else partsOf(address)
        return when {
            parts == null || parts.host.isEmpty() || parts.scheme !in PLAYED_SCHEMES -> Verdict.FOREIGN
            isPrivate(parts) && !isPublished(identityText(parts)) -> Verdict.PRIVATE
            else -> Verdict.OK
        }
    }

    private fun partsOf(address: String): Parts? {
        val (scheme, authority, rest) = ADDRESS.matchEntire(address.trim())?.destructured ?: return null
        val path = rest.takeWhile { it != '?' && it != '#' }
        val at = authority.lastIndexOf('@')
        val hostAndPort = authority.substring(at + 1).lowercase(Locale.ROOT)
        val split = HOST_AND_PORT.matchEntire(hostAndPort)?.destructured
        return Parts(
            scheme = scheme.lowercase(Locale.ROOT),
            userInfo = if (at >= 0) authority.substring(0, at) else null,
            host = split?.component1() ?: hostAndPort,
            port = split?.component2().orEmpty(),
            path = path,
            tail = rest.substring(path.length),
        )
    }

    private fun identityText(parts: Parts): String = buildString {
        append(if (parts.scheme in WEB_SCHEMES) WEB_TOKEN else parts.scheme).append("://")
        parts.userInfo?.let { append(it).append('@') }
        append(parts.host)
        if (parts.port.isNotEmpty() && parts.port != DEFAULT_PORTS[parts.scheme]) append(':').append(parts.port)
        append(parts.path.removeSuffix("/")).append(parts.tail)
    }

    private fun isPrivate(parts: Parts): Boolean {
        val exchangeBroadcast = parts.scheme == SCHEME_HTTPS && parts.path.startsWith(EXCHANGE_BROADCAST_PATH)
        // A "/" inside a password cuts the authority early and leaves "name:pa" as the host.
        val cutLogin = ':' in parts.host && !parts.host.startsWith('[')
        val credential = parts.userInfo != null || cutLogin || CREDENTIAL_PATH.matches(parts.path)
        return exchangeBroadcast || credential || hasSecretParameter(parts.tail)
    }

    private fun hasSecretParameter(tail: String): Boolean =
        tail.startsWith('?') && tail.drop(1).substringBefore('#').split('&').any { parameter ->
            val name = parameter.substringBefore('=').lowercase(Locale.ROOT).removePrefix(ESCAPED_AMPERSAND)
            name in SECRET_PARAMETERS && parameter.substringAfter('=', missingDelimiterValue = "").isNotEmpty()
        }
}
