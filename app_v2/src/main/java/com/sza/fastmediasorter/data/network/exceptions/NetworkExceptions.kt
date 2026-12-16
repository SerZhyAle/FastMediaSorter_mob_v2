package com.sza.fastmediasorter.data.network.exceptions

import java.io.IOException

/**
 * Base exception for all network-related errors
 */
sealed class NetworkException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Authentication/authorization errors (401, 403, wrong credentials)
 */
open class NetworkAccessDeniedException(message: String = "Access denied", cause: Throwable? = null) :
    NetworkException(message, cause)

/**
 * SHARE-SESSION rule 7: the SSH server rejected the stored credentials (the share was deleted and
 * re-created). A subtype of [NetworkAccessDeniedException] so generic access-denied handling still
 * applies, while the open-resource surface can ask for re-pairing only here and not on an ordinary
 * SFTP "permission denied" status, which is an application result and must surface as one.
 */
class NetworkAuthRejectedException(message: String = "Authentication rejected", cause: Throwable? = null) :
    NetworkAccessDeniedException(message, cause)

/**
 * DEVICE-EXCHANGE 17 item AH: the producer refused the original PIN of a protected root. A subtype of
 * [NetworkAccessDeniedException] so generic access-denied handling and "never retry an authentication verdict"
 * apply, but never of [NetworkAuthRejectedException]: the share is not deleted and no re-pairing helps - the
 * PIN has to be entered again. The refusal carries nothing finer than "locked".
 */
class NetworkPinRefusedException(cause: Throwable? = null) :
    NetworkAccessDeniedException("The PIN of the resource was not accepted", cause)

/**
 * S1055: the pinned server host key no longer matches the one recorded at pairing (possible
 * impersonation / MITM). Security-critical: a direct [NetworkException] subtype (never a
 * [NetworkConnectionLostException]), so it is non-transient by construction and is never auto-retried
 * or auto-accepted. Surfaced to the user as a security warning, not a routine connectivity error.
 *
 * S4037: when the verdict was raised from the typed pool exception, [expectedFingerprint] and
 * [actualFingerprint] carry both canonical fingerprints and the error surface may offer the
 * explicit re-pin confirmation; null means the data was never typed (message-only JSch verdict)
 * and the surface must keep the static safe message - never render a half-informed dialog.
 */
class NetworkHostKeyChangedException(
    message: String = "Server host key changed",
    cause: Throwable? = null,
    val expectedFingerprint: String? = null,
    val actualFingerprint: String? = null
) : NetworkException(message, cause)

/**
 * Connection timeout or unreachable server
 */
class NetworkTimeoutException(message: String = "Connection timeout", cause: Throwable? = null) : 
    NetworkException(message, cause)

/**
 * File not found on remote server (404)
 */
class NetworkFileNotFoundException(message: String = "File not found", cause: Throwable? = null) : 
    NetworkException(message, cause)

/**
 * Connection lost during operation
 */
open class NetworkConnectionLostException(message: String = "Connection lost", cause: Throwable? = null) :
    NetworkException(message, cause)

/**
 * Thrown by [com.sza.fastmediasorter.core.network.NetworkReachabilityGate.requireWifi] when a
 * Wi-Fi (or ethernet) transport is required but not currently active. Distinct from a general
 * [NetworkConnectionLostException]: the Wi-Fi gate fires *before* any socket attempt, meaning
 * the server was never contacted. UI should explain the Wi-Fi requirement, not a generic outage.
 */
class WifiRequiredException(
    message: String = "Wi-Fi required",
    cause: Throwable? = null
) : NetworkConnectionLostException(message, cause)

/**
 * Contract ANYWHERE-ACCESS: the server sharing the folder is not reachable on this path, for a reason the
 * user can act on and that a generic dropped connection would hide. A [NetworkConnectionLostException]
 * subtype so retry and availability handling stay exactly as for any transient outage.
 */
class NetworkPeerUnreachableException(
    val reason: Reason,
    message: String = "Peer unreachable",
    cause: Throwable? = null
) : NetworkConnectionLostException(message, cause) {

    enum class Reason {
        /** The exchange server has no live registration for the share (section 6.4). */
        TUNNEL_NOT_REGISTERED,

        /** The producer announced itself on Drive within its TTL, yet none of its addresses answered (section 7). */
        UNREACHABLE_FROM_THIS_NETWORK,

        /** The producer is online in the exchange server directory, yet none of its paths answered right now. */
        ONLINE_EXCHANGE_UNREACHABLE,
    }
}

/**
 * Unsupported protocol or operation
 */
class NetworkUnsupportedOperationException(message: String = "Unsupported operation", cause: Throwable? = null) :
    NetworkException(message, cause)

/**
 * The stored resource record is malformed (for example, an SFTP/FTP/SMB path with no path separator),
 * so no network call was attempted. Kept outside [NetworkConnectionLostException] so error surfaces
 * never blame the remote device or network for a local record defect.
 */
class NetworkInvalidResourceException(
    message: String = "Invalid resource configuration",
    cause: Throwable? = null
) : NetworkException(message, cause)

/**
 * HTTP 5xx server-side errors
 */
class NetworkServerErrorException(val statusCode: Int = 500, message: String = "Server error", cause: Throwable? = null) :
    NetworkException("HTTP $statusCode: $message", cause)

/**
 * OS blocked the socket because ACCESS_LOCAL_NETWORK permission is not granted (Android 17+).
 * Distinct from [NetworkAccessDeniedException] which covers auth/ACL failures.
 */
class LocalNetworkPermissionDeniedException(
    message: String = "Local network access permission not granted",
    cause: Throwable? = null
) : NetworkException(message, cause)

/**
 * HTTP 429 Rate limit exceeded; may carry Retry-After delay hint (seconds).
 */
class NetworkRateLimitException(
    val retryAfterSeconds: Long? = null,
    message: String = "Rate limit exceeded",
    cause: Throwable? = null
) : NetworkException(message, cause)

/**
 * A media-folder scan exceeded its application-level watchdog budget and was force-aborted
 * (the underlying socket was closed to unblock a parked listing). Distinct from
 * [NetworkTimeoutException] (a per-connection timeout): this is the whole-scan backstop. The
 * "timed out" substring is intentional so message-based error mappers still classify it as a
 * timeout if a typed branch is missed.
 */
class ScanTimeoutException(
    resourceName: String,
    cause: Throwable? = null
) : NetworkException("Scan for '$resourceName' timed out", cause)
