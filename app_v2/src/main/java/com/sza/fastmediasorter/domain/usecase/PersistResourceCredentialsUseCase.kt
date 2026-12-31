package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.data.local.db.CryptoHelper
import com.sza.fastmediasorter.data.local.db.NetworkCredentialsEntity
import com.sza.fastmediasorter.domain.model.ResourceEditorMode
import com.sza.fastmediasorter.domain.model.ResourceFormData
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import java.util.UUID
import javax.inject.Inject

/**
 * S2086: owns everything the resource editor used to know about network credentials - password
 * encryption, the UUID of a stored record, each protocol's default port, and the rule that turns
 * an SMB "share/subfolder" path into a bare share name. None of that is used by the form editor,
 * the persistence-model builder or the post-save verification it used to share a class with.
 */
class PersistResourceCredentialsUseCase @Inject constructor(
    private val smbOperationsUseCase: SmbOperationsUseCase,
    private val credentialsRepository: NetworkCredentialsRepository,
    private val resourceRepository: ResourceRepository
) {

    /**
     * Persists network credentials (SMB/SFTP/FTP) and returns a copy with credentialsId set.
     * COPY: always inserts a row of its own, see [insertOwnRow].
     * EDIT (credentialsId present): updates in-place by UUID, because the server+share lookup
     * an insert would do can miss after the user edits the very fields it keys on. An edit that
     * would move a row other resources reference gets a row of its own, see [movesSharedRow].
     * CREATE: delegates to SmbOperationsUseCase, which inserts or updates by that server key.
     */
    suspend operator fun invoke(formData: ResourceFormData): ResourceFormData {
        if (formData.type !in NETWORK_TYPES) return formData
        val existingCredentialId = formData.credentialsId
        return when {
            formData.mode == ResourceEditorMode.COPY -> insertOwnRow(formData)
            existingCredentialId == null -> insert(formData)
            movesSharedRow(formData, existingCredentialId) -> insertOwnRow(formData)
            else -> updateInPlace(formData, existingCredentialId)
        }
    }

    /**
     * S5190: true when an in-place update would change the server, port, user or share of a row that
     * another resource also references. A new password alone is not such a change: the account is the
     * same, so every resource on the row takes it. A failure is not swallowed, because an update made
     * without the answer could rewrite those resources.
     */
    private suspend fun movesSharedRow(formData: ResourceFormData, credentialId: String): Boolean {
        val row = credentialsRepository.getByCredentialId(credentialId)
        if (row == null || !changesAccount(formData, row)) return false
        return resourceRepository.getAllResourcesSync()
            .any { it.credentialsId == credentialId && it.id != formData.id }
    }

    private fun changesAccount(formData: ResourceFormData, row: NetworkCredentialsEntity): Boolean {
        // Older rows can carry the port inside the server field.
        val sameServer = formData.host.equals(row.server.removeSuffix(":${row.port}"), ignoreCase = true)
        val samePort = (formData.port ?: defaultPortFor(formData.type, row.port)) == row.port
        // SMB accounts are case-insensitive, SFTP and FTP ones are not.
        val sameUser = formData.username.equals(row.username, ignoreCase = formData.type == ResourceType.SMB)
        val writtenShare = shareNameFor(formData, row.shareName).orEmpty()
        val sameShare = writtenShare.equals(row.shareName.orEmpty(), ignoreCase = true)
        return !(sameServer && samePort && sameUser && sameShare)
    }

    /**
     * S5181: a copy writes no stored row. Its form carries the source's credentialsId, so an in-place
     * update would hand the source the copy's address and user, and the lookup by server key behind
     * [insert] can return the source's row or an unrelated resource's. A failure is not swallowed:
     * the save has to fail rather than leave the copy on the source's row. An edit that leaves a
     * shared row takes the same path for the same reasons.
     */
    private suspend fun insertOwnRow(formData: ResourceFormData): ResourceFormData {
        val source = formData.credentialsId
            ?.let { credentialsRepository.getByCredentialId(it) }
            ?.takeIf { it.type.equals(formData.type.name, ignoreCase = true) }
        val credentialId = UUID.randomUUID().toString()
        credentialsRepository.insert(ownRow(formData, source, credentialId))
        Timber.d(
            "persistCredentials: ${formData.mode} ${formData.type} own row id=$credentialId cloned=${source != null}"
        )
        return formData.copy(credentialsId = credentialId)
    }

    /** The source row carries what the form has no field for: the SSH key and the SMB domain. */
    private fun ownRow(
        formData: ResourceFormData,
        source: NetworkCredentialsEntity?,
        credentialId: String
    ): NetworkCredentialsEntity {
        val base = source ?: NetworkCredentialsEntity(
            credentialId = credentialId,
            type = formData.type.name,
            server = formData.host,
            port = 0,
            username = "",
            encryptedPassword = ""
        )
        // A key wins over the password at connect, so a row that keeps it would ignore a newly typed one.
        val typedNewPassword = formData.password.isNotEmpty() && formData.password != source?.password
        return base.copy(
            // The insert replaces on conflict: only an unassigned id leaves the source row in place.
            id = 0,
            credentialId = credentialId,
            server = formData.host,
            port = formData.port ?: defaultPortFor(formData.type, base.port),
            username = formData.username,
            encryptedPassword = reEncryptedPassword(formData, base.encryptedPassword),
            shareName = shareNameFor(formData, base.shareName),
            sshPrivateKey = NetworkCredentialsEntity.encryptSshPrivateKeyIfPlaintext(
                base.sshPrivateKey.takeUnless { typedNewPassword }
            ),
            // The typed share history describes one server.
            manualShareNames = base.manualShareNames.takeIf { base.server == formData.host }.orEmpty(),
            createdDate = System.currentTimeMillis(),
            orphanedSince = null
        )
    }

    private suspend fun insert(formData: ResourceFormData): ResourceFormData {
        val credentialId: String? = when (formData.type) {
            ResourceType.SMB -> {
                Timber.d("persistCredentials: CREATE SMB for host=${formData.host}")
                smbOperationsUseCase.saveCredentials(
                    server = formData.host,
                    shareName = formData.path,
                    username = formData.username,
                    password = formData.password,
                    // ResourceFormData has no domain field; SMB domain is not exposed in the editor.
                    domain = "",
                    port = formData.port ?: SMB_DEFAULT_PORT
                ).onFailure { e -> Timber.e(e, "persistCredentials: SMB insert failed") }
                    .getOrNull()
            }

            ResourceType.SFTP -> {
                Timber.d("persistCredentials: CREATE SFTP for host=${formData.host}")
                smbOperationsUseCase.saveSftpCredentials(
                    host = formData.host,
                    port = formData.port ?: SFTP_DEFAULT_PORT,
                    username = formData.username,
                    password = formData.password
                ).onFailure { e -> Timber.e(e, "persistCredentials: SFTP insert failed") }
                    .getOrNull()
            }

            ResourceType.FTP -> {
                Timber.d("persistCredentials: CREATE FTP for host=${formData.host}")
                smbOperationsUseCase.saveFtpCredentials(
                    host = formData.host,
                    port = formData.port ?: FTP_DEFAULT_PORT,
                    username = formData.username,
                    password = formData.password
                ).onFailure { e -> Timber.e(e, "persistCredentials: FTP insert failed") }
                    .getOrNull()
            }

            else -> null
        }
        return if (credentialId == null) formData else formData.copy(credentialsId = credentialId)
    }

    /** Updates an existing credential in-place by UUID; falls back to insert if not found. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun updateInPlace(formData: ResourceFormData, credentialId: String): ResourceFormData {
        return try {
            val existing = credentialsRepository.getByCredentialId(credentialId)
            if (existing == null) {
                Timber.w("updateInPlace: $credentialId not found, falling back to insert")
                return insert(formData.copy(credentialsId = null))
            }
            credentialsRepository.update(
                existing.copy(
                    server = formData.host,
                    port = formData.port ?: defaultPortFor(formData.type, existing.port),
                    username = formData.username,
                    encryptedPassword = reEncryptedPassword(formData, existing.encryptedPassword),
                    shareName = shareNameFor(formData, existing.shareName),
                    sshPrivateKey = NetworkCredentialsEntity.encryptSshPrivateKeyIfPlaintext(
                        existing.sshPrivateKey
                    ),
                    // ResourceFormData has no domain field; preserve whatever was stored.
                    domain = existing.domain
                )
            )
            val pwdChanged = formData.password.isNotEmpty()
            Timber.d("updateInPlace: OK id=$credentialId type=${formData.type} pwd=$pwdChanged")
            formData // credentialsId is already correct
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "updateInPlace: failed for $credentialId")
            formData
        }
    }

    private fun defaultPortFor(type: ResourceType, fallback: Int): Int = when (type) {
        ResourceType.SMB -> SMB_DEFAULT_PORT
        ResourceType.SFTP -> SFTP_DEFAULT_PORT
        ResourceType.FTP -> FTP_DEFAULT_PORT
        else -> fallback
    }

    /** Re-encrypts only when the user actually typed a password; otherwise keeps the stored hash. */
    private fun reEncryptedPassword(formData: ResourceFormData, stored: String): String =
        if (formData.password.isEmpty()) {
            stored
        } else {
            CryptoHelper.encrypt(formData.password) ?: stored
        }

    /**
     * SMB stores the bare share, so "share/subfolder" contributes only its first segment.
     * SFTP and FTP have no share concept at all, so the stored value is preserved as-is.
     */
    private fun shareNameFor(formData: ResourceFormData, stored: String?): String? =
        if (formData.type == ResourceType.SMB) {
            formData.path.replace('\\', '/').split('/').firstOrNull()?.takeIf { it.isNotEmpty() } ?: stored
        } else {
            stored
        }

    private companion object {
        val NETWORK_TYPES = setOf(ResourceType.SMB, ResourceType.SFTP, ResourceType.FTP)
        const val SMB_DEFAULT_PORT = 445
        const val SFTP_DEFAULT_PORT = 22
        const val FTP_DEFAULT_PORT = 21
    }
}
