package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.data.local.db.NetworkCredentialsEntity
import com.sza.fastmediasorter.data.network.SmbClient
import com.sza.fastmediasorter.data.network.exceptions.NetworkConnectionLostException
import com.sza.fastmediasorter.data.network.exceptions.NetworkErrorClassifier
import com.sza.fastmediasorter.data.network.exceptions.NetworkTimeoutException
import com.sza.fastmediasorter.data.network.exceptions.WifiRequiredException
import com.sza.fastmediasorter.data.network.model.SmbResult
import com.sza.fastmediasorter.data.remote.sftp.SftpClient
import com.sza.fastmediasorter.data.remote.sftp.SftpEndpointResolver
import com.sza.fastmediasorter.domain.model.HostPort
import com.sza.fastmediasorter.domain.model.SftpTunnelAddress
import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import dagger.Lazy
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import javax.inject.Inject

/**
 * Downloads remote SMB, SFTP, and Exchange tunnel audio tracks into a local cache file so
 * Browse inline playback uses the same credentialed endpoint selection as the full player.
 */
class PrepareInlineAudioUseCase @Inject constructor(
    private val smbClient: Lazy<SmbClient>,
    private val smbOperationsUseCase: SmbOperationsUseCase,
    private val sftpClient: Lazy<SftpClient>,
    private val credentialsRepository: NetworkCredentialsRepository,
    private val endpointResolver: SftpEndpointResolver,
) {

    /**
     * Typed failures surfaced by inline audio preparation and playback so the UI layer can map
     * them to localized copy without inspecting raw exception messages or exposing tunnel addresses.
     */
    sealed class InlineAudioException(message: String, cause: Throwable? = null) : IOException(message, cause) {
        class MissingCredentials : InlineAudioException("Missing inline audio credentials")
        class InvalidPath : InlineAudioException("Invalid inline audio path")
        class UnsupportedScheme : InlineAudioException("Unsupported inline audio scheme")
        class UnsupportedFormat : InlineAudioException("Unsupported inline audio format")
        class PlaybackFailed(cause: Throwable? = null) : InlineAudioException("Inline audio playback failed", cause)
    }

    /** Parsed SFTP/Exchange inline audio route preserving tunnel `<shareId>@<exchangeHost>` identity. */
    data class ParsedSftpAudioPath(
        val host: String,
        val explicitPort: Int?,
        val remotePath: String,
    )

    /** Parsed SMB inline audio route holding share name and path relative to the share root. */
    data class ParsedSmbAudioPath(
        val shareName: String,
        val filePathInShare: String,
    )

    fun isRemoteCacheable(path: String): Boolean = isSmbPath(path) || isSftpPath(path)

    fun isDirectPlayable(path: String): Boolean =
        "://" !in path || path.startsWith(CONTENT_SCHEME, ignoreCase = true)

    suspend fun downloadToCache(
        filePath: String,
        fileSize: Long,
        credentialsId: String?,
        hostKeyFingerprint: String?,
        targetFile: File,
        progressCallback: ByteProgressCallback? = null,
    ): Result<File> = when {
        isSmbPath(filePath) -> downloadSmbToCache(filePath, fileSize, credentialsId, targetFile, progressCallback)
        isSftpPath(filePath) -> downloadSftpToCache(
            filePath = filePath,
            fileSize = fileSize,
            credentialsId = credentialsId,
            hostKeyFingerprint = hostKeyFingerprint,
            targetFile = targetFile,
            progressCallback = progressCallback,
        )
        else -> Result.failure(InlineAudioException.UnsupportedScheme())
    }

    private suspend fun downloadSmbToCache(
        filePath: String,
        fileSize: Long,
        credentialsId: String?,
        targetFile: File,
        progressCallback: ByteProgressCallback?,
    ): Result<File> {
        val parsed = parseSmbPath(filePath)
        return when {
            credentialsId == null -> {
                Timber.e("InlinePlayer: no SMB credentialsId for resource")
                Result.failure(InlineAudioException.MissingCredentials())
            }
            parsed == null -> {
                Timber.e("InlinePlayer: invalid SMB audio path")
                Result.failure(InlineAudioException.InvalidPath())
            }
            else -> smbOperationsUseCase.getConnectionInfo(credentialsId).fold(
                onSuccess = { baseInfo ->
                    val effectiveInfo = if (baseInfo.shareName != parsed.shareName) {
                        baseInfo.copy(shareName = parsed.shareName)
                    } else {
                        baseInfo
                    }
                    executeSmbDownload(effectiveInfo, parsed.filePathInShare, fileSize, targetFile, progressCallback)
                },
                onFailure = { error ->
                    Timber.e(error, "InlinePlayer: failed to get SMB connection info")
                    Result.failure(error)
                },
            )
        }
    }

    private suspend fun executeSmbDownload(
        connectionInfo: com.sza.fastmediasorter.data.network.model.SmbConnectionInfo,
        remotePath: String,
        fileSize: Long,
        targetFile: File,
        progressCallback: ByteProgressCallback?,
    ): Result<File> {
        val partFile = createPartFile(targetFile)
        return try {
            val result = FileOutputStream(partFile).use { output ->
                smbClient.get().downloadFile(
                    connectionInfo = connectionInfo,
                    remotePath = remotePath,
                    localOutputStream = output,
                    fileSize = fileSize,
                    progressCallback = progressCallback,
                )
            }
            when (result) {
                is SmbResult.Success -> commitPartFile(partFile, targetFile)
                is SmbResult.Error -> {
                    Timber.e("InlinePlayer: SMB download failed: %s", result.message)
                    Result.failure(result.exception ?: IOException(result.message))
                }
            }
        } catch (e: IOException) {
            Timber.e(e, "InlinePlayer: SMB download IO error")
            Result.failure(e)
        } catch (e: SecurityException) {
            Timber.e(e, "InlinePlayer: SMB download permission error")
            Result.failure(e)
        } finally {
            deleteIfExists(partFile)
        }
    }

    private suspend fun downloadSftpToCache(
        filePath: String,
        fileSize: Long,
        credentialsId: String?,
        hostKeyFingerprint: String?,
        targetFile: File,
        progressCallback: ByteProgressCallback?,
    ): Result<File> {
        val parsed = parseSftpPath(filePath)
        val credentials = parsed?.let { resolveSftpCredentials(filePath, it, credentialsId) }
        return when {
            parsed == null -> {
                Timber.e("InlinePlayer: invalid SFTP audio path")
                Result.failure(InlineAudioException.InvalidPath())
            }
            credentials == null -> {
                Timber.e("InlinePlayer: missing SFTP credentials for %s", SftpTunnelAddress.forLog(parsed.host))
                Result.failure(InlineAudioException.MissingCredentials())
            }
            else -> executeSftpDownload(parsed, credentials, hostKeyFingerprint, fileSize, targetFile, progressCallback)
        }
    }

    private suspend fun executeSftpDownload(
        parsed: ParsedSftpAudioPath,
        credentials: NetworkCredentialsEntity,
        hostKeyFingerprint: String?,
        fileSize: Long,
        targetFile: File,
        progressCallback: ByteProgressCallback?,
    ): Result<File> {
        val rawHost = parsed.host
        val rawPort = parsed.explicitPort ?: credentials.port.takeIf { it > 0 } ?: DEFAULT_SFTP_PORT
        val resolved = endpointResolver.resolve(rawHost, rawPort)
        val baseInfo = buildSftpConnectionInfo(resolved, credentials, hostKeyFingerprint)
        val partFile = createPartFile(targetFile)
        return try {
            val firstResult = downloadSftpAttempt(baseInfo, parsed.remotePath, partFile, fileSize, progressCallback)
            if (firstResult.isSuccess) {
                commitPartFile(partFile, targetFile)
            } else {
                val firstFailure = firstResult.exceptionOrNull() ?: IOException("SFTP inline audio download failed")
                retrySftpIfEligible(
                    rawHost = rawHost,
                    rawPort = rawPort,
                    baseInfo = baseInfo,
                    remotePath = parsed.remotePath,
                    partFile = partFile,
                    targetFile = targetFile,
                    fileSize = fileSize,
                    progressCallback = progressCallback,
                    firstFailure = firstFailure,
                )
            }
        } catch (e: IOException) {
            Timber.e(e, "InlinePlayer: SFTP download IO error for %s", SftpTunnelAddress.forLog(resolved.host))
            Result.failure(e)
        } catch (e: SecurityException) {
            Timber.e(e, "InlinePlayer: SFTP download permission error for %s", SftpTunnelAddress.forLog(resolved.host))
            Result.failure(e)
        } finally {
            deleteIfExists(partFile)
        }
    }

    @Suppress("LongParameterList")
    private suspend fun retrySftpIfEligible(
        rawHost: String,
        rawPort: Int,
        baseInfo: SftpClient.SftpConnectionInfo,
        remotePath: String,
        partFile: File,
        targetFile: File,
        fileSize: Long,
        progressCallback: ByteProgressCallback?,
        firstFailure: Throwable,
    ): Result<File> {
        if (!isRetryableEndpointFailure(firstFailure)) {
            return Result.failure(firstFailure)
        }
        val failed = HostPort(baseInfo.host, baseInfo.port)
        val fallback = endpointResolver.resolveAfterFailure(rawHost, rawPort, failed)
        return if (fallback == null || fallback == failed) {
            Result.failure(endpointResolver.annotateFailure(failed.host, failed.port, firstFailure))
        } else {
            // Discard any partial bytes from the dead endpoint before streaming from the fallback path.
            deleteIfExists(partFile)
            val retryInfo = baseInfo.copy(host = fallback.host, port = fallback.port)
            Timber.d(
                "InlinePlayer: retrying SFTP download via fallback %s:%d",
                SftpTunnelAddress.forLog(fallback.host),
                fallback.port,
            )
            val retryResult = downloadSftpAttempt(retryInfo, remotePath, partFile, fileSize, progressCallback)
            if (retryResult.isSuccess) {
                commitPartFile(partFile, targetFile)
            } else {
                val retryFailure = retryResult.exceptionOrNull() ?: firstFailure
                Result.failure(endpointResolver.annotateFailure(fallback.host, fallback.port, retryFailure))
            }
        }
    }

    private suspend fun resolveSftpCredentials(
        filePath: String,
        parsed: ParsedSftpAudioPath,
        credentialsId: String?,
    ): NetworkCredentialsEntity? = if (credentialsId != null) {
        credentialsRepository.getByCredentialId(credentialsId)
    } else {
        credentialsRepository.getByResourcePath(filePath)
            ?: credentialsRepository.getByTypeServerAndPort(
                TYPE_SFTP,
                parsed.host,
                parsed.explicitPort ?: DEFAULT_SFTP_PORT,
            )
    }

    private fun buildSftpConnectionInfo(
        endpoint: HostPort,
        credentials: NetworkCredentialsEntity,
        hostKeyFingerprint: String?,
    ): SftpClient.SftpConnectionInfo = SftpClient.SftpConnectionInfo(
        host = endpoint.host,
        port = endpoint.port,
        username = credentials.username,
        password = credentials.password,
        privateKey = credentials.decryptedSshPrivateKey,
        passphrase = credentials.password.ifEmpty { null },
        expectedFingerprint = hostKeyFingerprint,
    )

    private suspend fun downloadSftpAttempt(
        connectionInfo: SftpClient.SftpConnectionInfo,
        remotePath: String,
        partFile: File,
        fileSize: Long,
        progressCallback: ByteProgressCallback?,
    ): Result<Unit> {
        Timber.d(
            "InlinePlayer: downloading SFTP audio from %s:%d",
            SftpTunnelAddress.forLog(connectionInfo.host),
            connectionInfo.port,
        )
        return FileOutputStream(partFile).use { output ->
            sftpClient.get().downloadFile(
                connectionInfo = connectionInfo,
                remotePath = remotePath,
                outputStream = output,
                fileSize = fileSize,
                progressCallback = progressCallback,
            )
        }
    }

    private fun createPartFile(targetFile: File): File {
        targetFile.parentFile?.mkdirs()
        return File(targetFile.parentFile, "${targetFile.name}.${System.nanoTime()}.part")
    }

    private fun commitPartFile(partFile: File, targetFile: File): Result<File> {
        if (!partFile.exists() || partFile.length() <= 0L) {
            return Result.failure(IOException("Downloaded audio cache file is empty"))
        }
        if (targetFile.exists()) {
            targetFile.delete()
        }
        return if (partFile.renameTo(targetFile)) {
            Result.success(targetFile)
        } else {
            try {
                partFile.copyTo(targetFile, overwrite = true)
                Result.success(targetFile)
            } catch (e: IOException) {
                Result.failure(e)
            }
        }
    }

    private fun deleteIfExists(file: File) {
        if (file.exists()) {
            file.delete()
        }
    }

    private fun isRetryableEndpointFailure(failure: Throwable): Boolean {
        val classified = NetworkErrorClassifier.classifySilently(failure)
        return classified is NetworkTimeoutException ||
            (classified is NetworkConnectionLostException && classified !is WifiRequiredException)
    }

    companion object {
        private const val DEFAULT_SFTP_PORT = 22
        private const val MAX_PORT = 65535
        private const val TYPE_SFTP = "SFTP"
        private const val SMB_SCHEME = "smb://"
        private const val SMB_ALT_SCHEME = "smb:/"
        private const val SFTP_SCHEME = "sftp://"
        private const val SFTP_ALT_SCHEME = "sftp:/"
        private const val CONTENT_SCHEME = "content://"
        private val MULTIPLE_SLASHES = Regex("/+")

        fun isSmbPath(path: String): Boolean =
            path.startsWith(SMB_SCHEME, ignoreCase = true) || path.startsWith(SMB_ALT_SCHEME, ignoreCase = true)

        fun isSftpPath(path: String): Boolean =
            path.startsWith(SFTP_SCHEME, ignoreCase = true) || path.startsWith(SFTP_ALT_SCHEME, ignoreCase = true)

        /**
         * Parses `sftp://[shareId@]host[:port]/path` without `android.net.Uri.parse` so `#`, `%`,
         * spaces, and Exchange `<shareId>@<exchangeHost>` tunnel identities survive intact.
         */
        fun parseSftpPath(path: String): ParsedSftpAudioPath? {
            val rest = stripScheme(path, SFTP_SCHEME, SFTP_ALT_SCHEME) ?: return null
            val firstSlash = rest.indexOf('/')
            val remotePath = if (firstSlash > 0) {
                rest.substring(firstSlash).replace(MULTIPLE_SLASHES, "/")
            } else {
                ""
            }
            val authority = if (firstSlash > 0) rest.substring(0, firstSlash) else ""
            val hostAndPort = if (remotePath.length > 1) parseAuthority(authority) else null
            return hostAndPort
                ?.takeIf { it.first.isNotBlank() }
                ?.let { (host, explicitPort) ->
                    ParsedSftpAudioPath(host = host, explicitPort = explicitPort, remotePath = remotePath)
                }
        }

        /** Parses `smb://server/share/path/to/file` into share name and relative path inside the share. */
        fun parseSmbPath(path: String): ParsedSmbAudioPath? {
            val rest = stripScheme(path, SMB_SCHEME, SMB_ALT_SCHEME) ?: return null
            val afterServer = rest.indexOf('/')
            val shareAndPath = if (afterServer > 0) rest.substring(afterServer + 1).trimStart('/') else ""
            val afterShare = shareAndPath.indexOf('/')
            return if (afterShare > 0) {
                val shareName = shareAndPath.substring(0, afterShare)
                val filePathInShare = shareAndPath.substring(afterShare + 1).replace(MULTIPLE_SLASHES, "/")
                if (shareName.isNotBlank() && filePathInShare.isNotBlank()) {
                    ParsedSmbAudioPath(shareName = shareName, filePathInShare = filePathInShare)
                } else {
                    null
                }
            } else {
                null
            }
        }

        private fun stripScheme(path: String, scheme: String, altScheme: String): String? {
            val normalized = path.replace('\\', '/')
            return when {
                normalized.startsWith(scheme, ignoreCase = true) -> normalized.substring(scheme.length)
                normalized.startsWith(altScheme, ignoreCase = true) ->
                    normalized.substring(altScheme.length).trimStart('/')
                else -> null
            }
        }

        private fun parseAuthority(authority: String): Pair<String, Int?>? {
            if (authority.startsWith('[')) {
                return parseBracketedIpv6Authority(authority)
            }
            val lastColon = authority.lastIndexOf(':')
            val lastAt = authority.lastIndexOf('@')
            val hasPort = lastColon > lastAt && lastColon > 0
            val rawHostPart = if (hasPort) authority.substring(0, lastColon) else authority
            val explicitPort = if (hasPort) parseValidPort(authority.substring(lastColon + 1)) else null
            // Keep `<shareId>@<exchangeHost>` intact; generic userinfo stripping loses tunnel identity.
            val host = when {
                SftpTunnelAddress.isTunnel(rawHostPart) -> rawHostPart
                '@' in rawHostPart -> rawHostPart.substringAfterLast('@')
                else -> rawHostPart
            }
            return if (hasPort && explicitPort == null) null else host to explicitPort
        }

        private fun parseBracketedIpv6Authority(authority: String): Pair<String, Int?>? {
            val closingBracket = authority.indexOf(']')
            if (closingBracket <= 1) return null
            val host = authority.substring(1, closingBracket)
            val remainder = authority.substring(closingBracket + 1)
            return when {
                remainder.isEmpty() -> host to null
                remainder.startsWith(':') -> parseValidPort(remainder.substring(1))?.let { host to it }
                else -> null
            }
        }

        private fun parseValidPort(raw: String): Int? =
            raw.toIntOrNull()?.takeIf { it in 1..MAX_PORT }
    }
}
