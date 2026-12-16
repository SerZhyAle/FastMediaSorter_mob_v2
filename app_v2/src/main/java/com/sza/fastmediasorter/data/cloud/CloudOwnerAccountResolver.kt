package com.sza.fastmediasorter.data.cloud

import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import javax.inject.Inject
import javax.inject.Singleton

/** The account an account-less cloud location belongs to, as far as the stored resources can tell. */
sealed interface OwnerAccount {
    data class Account(val key: String) : OwnerAccount

    /** No cloud resource of the provider names an account: the provider's default account applies. */
    data object None : OwnerAccount

    /** More than one account could own the location, so none may be chosen silently. */
    data object Ambiguous : OwnerAccount
}

/** Two owners are the same account only when both are known and equal, or both are the default account. */
fun OwnerAccount.isSameAccountAs(other: OwnerAccount): Boolean = when {
    this is OwnerAccount.Account && other is OwnerAccount.Account -> key.equals(other.key, ignoreCase = true)
    this is OwnerAccount.None && other is OwnerAccount.None -> true
    else -> false
}

/**
 * Resolves the owner of an account-less cloud location from the stored cloud resources.
 *
 * Locations written before account-form locations existed carry no account. For a user with one
 * account per provider the owner is that account; with two it is decided by the resource whose folder
 * contains a Dropbox path, and otherwise it is ambiguous - which the caller must treat as "sign in",
 * never as a pick. A Drive or OneDrive file id carries no folder prefix, so only the number of
 * accounts can decide there.
 */
@Singleton
class CloudOwnerAccountResolver @Inject constructor(
    private val resourceRepository: ResourceRepository
) {

    suspend fun accountFor(provider: CloudProvider, rest: String): OwnerAccount {
        val ofProvider = resourceRepository.getAllResourcesSync()
            .filter { it.type == ResourceType.CLOUD && it.cloudProvider == provider }
        val scoped = if (provider == CloudProvider.DROPBOX) {
            ofProvider.filter { folderCovers(it, rest) }.ifEmpty { ofProvider }
        } else {
            ofProvider
        }
        val accounts = scoped
            .mapNotNull { it.credentialsId?.takeIf(String::isNotBlank) }
            .distinctBy { it.lowercase() }
        return when (accounts.size) {
            0 -> OwnerAccount.None
            1 -> OwnerAccount.Account(accounts.first())
            else -> OwnerAccount.Ambiguous
        }
    }

    private fun folderCovers(resource: MediaResource, rest: String): Boolean {
        val folder = (resource.cloudFolderId ?: CloudLocations.parse(resource.path)?.rest.orEmpty()).trim('/')
        val target = rest.trim('/')
        return folder.isEmpty() || target == folder || target.startsWith("$folder/")
    }
}
