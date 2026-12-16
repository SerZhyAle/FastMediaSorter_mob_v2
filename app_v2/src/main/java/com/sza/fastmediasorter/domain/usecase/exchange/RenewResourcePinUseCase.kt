package com.sza.fastmediasorter.domain.usecase.exchange

import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.data.network.exceptions.PinRefusedFinder
import com.sza.fastmediasorter.data.remote.exchange.ExchangeResourcePinStore
import com.sza.fastmediasorter.data.remote.sftp.SftpClient
import com.sza.fastmediasorter.data.remote.sftp.SftpEndpointResolver
import com.sza.fastmediasorter.data.remote.sftp.SftpRootProof
import com.sza.fastmediasorter.data.remote.sftp.SftpRootProofRegistry
import com.sza.fastmediasorter.domain.model.ExchangeBinding
import com.sza.fastmediasorter.domain.model.ExchangePinAttempt
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.utils.SftpPathUtils
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * Verifies a new PIN directly against a protected SFTP resource's owner and persists it on
 * [ExchangePinAttempt.ACCEPTED] so Browse and transfers can resume without visiting My devices.
 */
class RenewResourcePinUseCase @Inject constructor(
    private val resourceRepository: ResourceRepository,
    private val credentialsRepository: NetworkCredentialsRepository,
    private val endpointResolver: SftpEndpointResolver,
    private val sftpClient: SftpClient,
    private val pinStore: ExchangeResourcePinStore,
    private val proofRegistry: SftpRootProofRegistry,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    /** Display target for an in-place resource PIN renewal prompt. */
    data class ResourcePinTarget(val resourceId: Long, val name: String)

    /**
     * Resolves which SFTP resource should receive the renewed PIN, preferring [preferredResourceId]
     * when it is SFTP and falling back to any exchange resource currently marked refused.
     */
    suspend fun targetFor(preferredResourceId: Long?): ResourcePinTarget? = withContext(ioDispatcher) {
        val preferred = preferredResourceId?.let { resourceRepository.getResourceById(it) }
        val refusedBindings = proofRegistry.refusals.value
        val preferredBinding = preferred?.bindingOrNull()
        val matched = when {
            preferred != null && preferred.type == ResourceType.SFTP &&
                (refusedBindings.isEmpty() || preferredBinding in refusedBindings) -> preferred
            refusedBindings.isNotEmpty() -> resourceRepository.getAllResourcesSync().firstOrNull { candidate ->
                candidate.type == ResourceType.SFTP && candidate.bindingOrNull() in refusedBindings
            } ?: preferred?.takeIf { it.type == ResourceType.SFTP }
            else -> preferred?.takeIf { it.type == ResourceType.SFTP }
        }
        matched?.let { ResourcePinTarget(it.id, it.name) }
    }

    suspend operator fun invoke(resourceId: Long, pin: String): ExchangePinAttempt = withContext(ioDispatcher) {
        val resource = resourceRepository.getResourceById(resourceId) ?: return@withContext ExchangePinAttempt.FAILED
        val parsed = SftpPathUtils.parseSftpPath(resource.path) ?: return@withContext ExchangePinAttempt.FAILED
        val root = parsed.remotePath.trim('/')
        if (root.isEmpty()) return@withContext ExchangePinAttempt.FAILED

        val credentials = resource.credentialsId?.let { credentialsRepository.getByCredentialId(it) }
            ?: credentialsRepository.getByResourcePath(resource.path)
            ?: credentialsRepository.getByTypeServerAndPort("SFTP", parsed.host, parsed.port)
            ?: credentialsRepository.getCredentialsByHost(parsed.host)
            ?: return@withContext ExchangePinAttempt.FAILED

        val username = credentials.username
        val password = credentials.password
        val privateKey = credentials.decryptedSshPrivateKey
        val passphrase = credentials.password.ifEmpty { null }
        val hosts = endpointResolver.orderedEndpoints(parsed.host, parsed.port)

        var outcome = ExchangePinAttempt.UNREACHABLE
        var acceptedInfo: SftpClient.SftpConnectionInfo? = null
        val iterator = hosts.iterator()
        while (iterator.hasNext() && outcome == ExchangePinAttempt.UNREACHABLE) {
            val host = iterator.next()
            val info = SftpClient.SftpConnectionInfo(
                host = host.host,
                port = host.port,
                username = username,
                password = password,
                privateKey = privateKey,
                passphrase = passphrase,
                expectedFingerprint = resource.hostKeyFingerprint,
            )
            val failure = sftpClient.verifyRootProof(info, root, pin).exceptionOrNull()
            outcome = when {
                failure == null -> {
                    acceptedInfo = info
                    ExchangePinAttempt.ACCEPTED
                }
                PinRefusedFinder.isPinRefused(failure) -> ExchangePinAttempt.REFUSED
                else -> ExchangePinAttempt.UNREACHABLE
            }
        }

        if (outcome == ExchangePinAttempt.ACCEPTED) {
            val binding = resource.bindingOrNull()
            if (binding != null) {
                if (!pinStore.save(binding, pin)) return@withContext ExchangePinAttempt.FAILED
                proofRegistry.clearRefusal(binding)
            } else {
                resourceRepository.updateResource(resource.copy(accessPin = pin))
                acceptedInfo?.let { proofRegistry.rememberLocal(it, SftpRootProof(root, pin)) }
            }
        }
        outcome
    }

    private fun MediaResource.bindingOrNull(): ExchangeBinding? {
        val account = exchangeAccount
        val resourceId = exchangeResourceId
        return if (account != null && resourceId != null) ExchangeBinding(account, resourceId) else null
    }
}
