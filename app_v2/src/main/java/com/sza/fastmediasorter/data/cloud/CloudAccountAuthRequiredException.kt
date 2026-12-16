package com.sza.fastmediasorter.data.cloud

import java.io.IOException

/**
 * Thrown when a cloud operation needs a session of a specific account that is not available.
 *
 * The message carries the "sign-in required" marker the auth-error detection of
 * [CloudAuthenticationHelper] and the file operation handlers already recognise, so the operation
 * ends in the existing sign-in request instead of a generic failure. [accountKey] is null when the
 * account could not be determined (an account-less location that more than one account could own).
 */
class CloudAccountAuthRequiredException(
    val provider: CloudProvider,
    val accountKey: String?
) : IOException("Sign-in required for ${provider.name}")
