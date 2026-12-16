package com.sza.fastmediasorter.data.cloud

import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Tells when a row stored under an account-less cloud location still belongs to an account-form one.
 *
 * Playback positions and favorites written before account-form locations existed are keyed by the
 * account-less string. For a user with at most one account of the provider that string can only mean
 * that account, so reads fall back to it. With two accounts it cannot be attributed, and the fallback
 * stays off: reading another account's position or favorite is worse than reading none.
 */
@Singleton
class CloudLegacyLocationPolicy @Inject constructor(
    private val credentialsRepository: NetworkCredentialsRepository
) {

    /** The account-less form of an account-form [location], or null when no fallback is allowed. */
    suspend fun legacyFormOf(location: String): String? {
        val parsed = CloudLocations.parse(location)
        val provider = parsed?.takeIf { it.accountKey != null }?.provider
        return if (provider != null && accountCountOf(provider) <= 1) CloudLocations.stripAccount(location) else null
    }

    private suspend fun accountCountOf(provider: CloudProvider): Int =
        credentialsRepository.getAllCredentials().first()
            .filter { it.type == provider.name }
            .map { it.accountId }
            .filter { it.isNotBlank() }
            .distinct()
            .size
}
