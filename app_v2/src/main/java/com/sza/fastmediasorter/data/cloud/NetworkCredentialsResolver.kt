package com.sza.fastmediasorter.data.cloud

import com.sza.fastmediasorter.data.local.db.NetworkCredentialsEntity
import com.sza.fastmediasorter.data.network.SmbClient
import com.sza.fastmediasorter.data.network.model.SmbConnectionInfo
import com.sza.fastmediasorter.data.remote.sftp.SftpClient
import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import com.sza.fastmediasorter.utils.SmbPathUtils
import kotlinx.coroutines.flow.first
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Helper class for resolving network credentials from paths.
 * 
 * Handles:
 * - Extracting server/port/share from SMB/SFTP/FTP URLs
 * - Looking up credentials from NetworkCredentialsRepository
 * - Converting to protocol-specific connection info
 */
@Singleton
class NetworkCredentialsResolver @Inject constructor(
    private val credentialsRepository: NetworkCredentialsRepository
) {

    /**
     * Universal network credentials container
     * @property server Server IP address
     * @property port Server port
     * @property username Username for authentication
     * @property password Password for authentication
     * @property shareName Share name (SMB only)
     * @property domain Domain name (SMB only)
     * @property privateKey SSH private key (SFTP only)
     */
    data class NetworkCredentials(
        val server: String,
        val port: Int,
        val username: String,
        val password: String,
        val shareName: String? = null,  // For SMB
        val domain: String? = null,      // For SMB
        val privateKey: String? = null   // For SFTP
    )

    /**
     * Get network credentials for resource by path
     * @param path Network resource path (smb://, sftp://, or ftp://)
     * @return NetworkCredentials if found, null otherwise
     */
    suspend fun getCredentials(path: String): NetworkCredentials? {
        val credentials = when {
            path.startsWith("smb://") -> resolveSmb(path)
            path.startsWith("sftp://") -> resolveSftp(path)
            path.startsWith("ftp://") -> resolveFtp(path)
            else -> {
                Timber.w("getCredentials: Unsupported path format: $path")
                return null
            }
        }
        
        if (credentials == null) {
            Timber.e("getCredentials: No credentials found for path $path")
        }
        
        return credentials
    }

    /**
     * Like [getCredentials], but the resource's own credentials row wins: server-key lookups can
     * pick another row when the resource was added by IP and browsed by host name.
     */
    suspend fun getCredentials(path: String, credentialsId: String?): NetworkCredentials? {
        val byId = credentialsId?.takeIf { it.isNotBlank() }
            ?.let { credentialsRepository.getByCredentialId(it) }
            ?: return getCredentials(path)
        return NetworkCredentials(
            server = byId.server,
            port = byId.port,
            username = byId.username,
            password = byId.password,
            shareName = byId.shareName,
            domain = byId.domain,
            privateKey = byId.decryptedSshPrivateKey
        )
    }

    /**
     * SMB connection for downloading [path]. Server, port and share come from the path; only
     * the authentication is looked up, in the same order as playback (credentials id, resource
     * path, server + share, server + share/first-subfolder). Anonymous when nothing matches.
     */
    suspend fun resolveSmbConnectionInfo(path: String, credentialsId: String?): SmbPathUtils.SmbPathInfo? {
        val parsed = SmbPathUtils.parseSmbPath(path) ?: return null
        val server = parsed.connectionInfo.server
        val share = parsed.connectionInfo.shareName
        val firstSubdir = parsed.remotePath.trimStart('/').substringBefore('/')
        val creds = credentialsId?.takeIf { it.isNotBlank() }?.let { credentialsRepository.getByCredentialId(it) }
            ?: credentialsRepository.getByResourcePath(path)
            ?: credentialsRepository.getByServerAndShare(server, share)
            ?: firstSubdir.takeIf { it.isNotEmpty() && parsed.remotePath.contains('/') }
                ?.let { credentialsRepository.getByServerAndShare(server, "$share/$it") }
        if (creds == null) {
            Timber.w("resolveSmbConnectionInfo: no credentials for $server/$share, connecting anonymously")
        }
        return creds?.let {
            parsed.copy(
                connectionInfo = parsed.connectionInfo.copy(
                    username = it.username,
                    password = it.password,
                    domain = it.domain
                )
            )
        } ?: parsed
    }

    /**
     * Resolve SMB credentials from path
     * @param path SMB path (smb://server:port/share/path)
     * @return NetworkCredentials if found
     */
    private suspend fun resolveSmb(path: String): NetworkCredentials? {
        val parts = path.removePrefix("smb://").split("/", limit = 3)
        if (parts.size < 2) return null
        
        val serverWithPort = parts[0]
        val server = if (serverWithPort.contains(':')) {
            serverWithPort.substringBefore(':')
        } else {
            serverWithPort
        }
        val port = if (serverWithPort.contains(':')) {
            serverWithPort.substringAfter(':').toIntOrNull() ?: 445
        } else {
            445
        }
        val shareName = parts[1]
        
        // Try multiple lookup strategies for better matching
        val creds = resourceRow(path) ?: pickBestValidCandidate(
            resolveBestCredential(type = "SMB", host = server, port = port),
            credentialsRepository.getByServerAndShare(server, shareName),
            credentialsRepository.getByTypeServerAndPort("SMB", server, port),
            credentialsRepository.getCredentialsByHost(server)
        )
        
        return creds?.let {
            NetworkCredentials(
                server = it.server,
                port = it.port,
                username = it.username,
                password = it.password,
                shareName = it.shareName,
                domain = it.domain,
                privateKey = null
            )
        }
    }

    /**
     * Resolve SFTP credentials from path
     * @param path SFTP path (sftp://server:port/path)
     * @return NetworkCredentials if found
     */
    private suspend fun resolveSftp(path: String): NetworkCredentials? {
        val parts = path.removePrefix("sftp://").split("/", limit = 2)
        if (parts.isEmpty()) return null
        
        val hostPort = parts[0].split(":", limit = 2)
        val host = hostPort[0]
        val port = if (hostPort.size > 1) hostPort[1].toIntOrNull() ?: 22 else 22
        
        val creds = resourceRow(path) ?: pickBestValidCandidate(
            resolveBestCredential(type = "SFTP", host = host, port = port),
            credentialsRepository.getByTypeServerAndPort("SFTP", host, port),
            credentialsRepository.getCredentialsByHost(host)
        )
        
        return creds?.let {
            NetworkCredentials(
                server = it.server,
                port = it.port,
                username = it.username,
                password = it.password,
                shareName = null,
                domain = null,
                privateKey = it.decryptedSshPrivateKey
            )
        }
    }

    /**
     * Resolve FTP credentials from path
     * @param path FTP path (ftp://server:port/path)
     * @return NetworkCredentials if found
     */
    private suspend fun resolveFtp(path: String): NetworkCredentials? {
        val parts = path.removePrefix("ftp://").split("/", limit = 2)
        if (parts.isEmpty()) return null
        
        val hostPort = parts[0].split(":", limit = 2)
        val host = hostPort[0]
        val port = if (hostPort.size > 1) hostPort[1].toIntOrNull() ?: 21 else 21
        
        val creds = resourceRow(path) ?: pickBestValidCandidate(
            resolveBestCredential(type = "FTP", host = host, port = port),
            credentialsRepository.getByTypeServerAndPort("FTP", host, port),
            credentialsRepository.getCredentialsByHost(host)
        )
        
        return creds?.let {
            NetworkCredentials(
                server = it.server,
                port = it.port,
                username = it.username,
                password = it.password,
                shareName = null,
                domain = null,
                privateKey = null
            )
        }
    }

    /**
     * Extract remote file path from SMB URL.
     * Handles both with and without port: smb://server/share/path and smb://server:port/share/path
     * 
     * @param smbPath Full SMB path like smb://192.168.1.100:445/common/file.jpg
     * @return Remote path within share like "file.jpg" or "folder/file.jpg"
     */
    fun extractSmbRemotePath(path: String): String {
        if (!path.startsWith("smb://")) return path
        
        val pathWithoutProtocol = path.substringAfter("smb://")
        val parts = pathWithoutProtocol.split("/", limit = 3)
        
        // parts[0] = server or server:port
        // parts[1] = share name
        // parts[2] = remote path (may be empty)
        return if (parts.size > 2) parts[2] else ""
    }

    /**
     * Convert NetworkCredentials to SmbConnectionInfo
     */
    fun NetworkCredentials.toSmbConnectionInfo(): SmbConnectionInfo {
        return SmbConnectionInfo(
            server = server,
            shareName = shareName ?: "",
            username = username,
            password = password,
            domain = domain ?: "",
            port = port
        )
    }

    /**
     * Convert NetworkCredentials to SftpConnectionInfo
     */
    fun NetworkCredentials.toSftpConnectionInfo(): SftpClient.SftpConnectionInfo {
        return SftpClient.SftpConnectionInfo(
            host = server,
            port = port,
            username = username,
            password = password,
            privateKey = privateKey
        )
    }

    private suspend fun resolveBestCredential(
        type: String,
        host: String,
        port: Int
    ): NetworkCredentialsEntity? {
        val allCredentials = credentialsRepository.getAllCredentials().first()

        val strictMatches = allCredentials.filter {
            it.type.equals(type, ignoreCase = true) &&
                it.server.equals(host, ignoreCase = true) &&
                it.port == port
        }

        val hostMatches = if (strictMatches.isEmpty()) {
            allCredentials.filter {
                it.type.equals(type, ignoreCase = true) &&
                    it.server.equals(host, ignoreCase = true)
            }
        } else {
            emptyList()
        }

        val candidates = if (strictMatches.isNotEmpty()) strictMatches else hostMatches
        if (candidates.isEmpty()) return null

        val validCandidates = candidates.filter(::isCredentialUsable)
        if (validCandidates.isEmpty()) {
            Timber.w("resolveBestCredential: no valid credentials for type=$type host=$host port=$port (all candidates have empty username/password)")
            return null
        }

        return validCandidates.maxWithOrNull(
            compareBy<NetworkCredentialsEntity> {
                if (it.password.isNotBlank()) 1 else 0
            }.thenBy {
                if (it.username.isNotBlank()) 1 else 0
            }.thenBy {
                if (it.shareName?.isNotBlank() == true) 1 else 0
            }.thenBy { it.id }
        )
    }

    /** The owning resource's row wins over server-key guesses; an unusable one falls back to them. */
    private suspend fun resourceRow(path: String): NetworkCredentialsEntity? =
        credentialsRepository.getByResourcePath(path)?.takeIf(::isCredentialUsable)

    private fun pickBestValidCandidate(vararg candidates: NetworkCredentialsEntity?): NetworkCredentialsEntity? {
        val validCandidates = candidates
            .filterNotNull()
            .filter(::isCredentialUsable)

        return validCandidates.maxWithOrNull(
            compareBy<NetworkCredentialsEntity> {
                if (it.password.isNotBlank()) 1 else 0
            }.thenBy {
                if (it.username.isNotBlank()) 1 else 0
            }.thenBy {
                if (it.shareName?.isNotBlank() == true) 1 else 0
            }.thenBy { it.id }
        )
    }

    private fun isCredentialUsable(entity: NetworkCredentialsEntity): Boolean {
        val hasUsername = entity.username.isNotBlank()
        val hasPassword = entity.password.isNotBlank()
        if (!hasUsername || !hasPassword) {
            Timber.w(
                "Skipping invalid credential id=${entity.id} type=${entity.type} server=${entity.server}:${entity.port} " +
                    "(usernameBlank=${!hasUsername}, passwordBlank=${!hasPassword})"
            )
        }
        return hasUsername && hasPassword
    }
}
