package com.sza.fastmediasorter.domain.usecase

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.documentfile.provider.DocumentFile
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.util.image.MediaStoreWriteConsent
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.util.UUID

internal class LocalRenameFileOperation(
    private val context: Context,
    private val scanNewFile: (String) -> Unit
) {

    fun execute(operation: FileOperation.Rename): FileOperationResult {
        try {
            val filePath = operation.file.path

            if (filePath.startsWith("content:/")) {
                val normalizedUri = if (filePath.startsWith("content://")) filePath
                                   else filePath.replaceFirst("content:/", "content://")
                val uri = Uri.parse(normalizedUri)

                return try {
                    renameDocument(uri, operation)
                } catch (e: LeftUnderTemporaryName) {
                    leftUnderTemporaryName(e)
                } catch (e: Exception) {
                    Timber.e(e, "SAF rename failed")
                    FileOperationResult.Failure("SAF rename error: ${e.message}")
                }
            }

            if (!operation.file.exists()) {
                return FileOperationResult.Failure("File not found: ${operation.file.name}")
            }

            val newFile = if (filePath.startsWith("smb://") || filePath.startsWith("sftp://") || filePath.startsWith("ftp://")) {
                val lastSlashIndex = filePath.lastIndexOf('/')
                val parentPath = filePath.substring(0, lastSlashIndex)
                val newPath = "$parentPath/${operation.newName}"
                object : File(newPath) {
                    override fun getPath(): String = newPath
                    override fun getAbsolutePath(): String = newPath
                }
            } else {
                File(operation.file.parent, operation.newName)
            }

            val caseOnly = isCaseChangeOnly(operation.file.name, operation.newName)
            // Shared storage ignores letter case, so for such a change the target "exists" because it is the
            // source itself; only an entry spelled exactly so is another file.
            if (newFile.exists() && (!caseOnly || newFile.parentFile?.list()?.contains(operation.newName) == true)) {
                return nameTaken(operation.newName)
            }

            val renamed = if (caseOnly) {
                renameThroughTemporaryFile(operation.file, newFile)
            } else {
                operation.file.renameTo(newFile)
            }
            if (renamed) {
                scanNewFile(newFile.absolutePath)
                return FileOperationResult.Success(1, operation, listOf(newFile.absolutePath))
            }
            val throughMediaStore = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                renameThroughMediaStore(operation, newFile)
            } else {
                null
            }
            return throughMediaStore ?: FileOperationResult.Failure("Failed to rename ${operation.file.name}")

        } catch (e: LeftUnderTemporaryName) {
            return leftUnderTemporaryName(e)
        } catch (e: Exception) {
            return FileOperationResult.Failure("Rename error: ${e.message}")
        }
    }

    // The second step and the way back both failed: the user finds the file only if told its name.
    private class LeftUnderTemporaryName(val temporaryName: String) : IOException(temporaryName)

    private fun leftUnderTemporaryName(failure: LeftUnderTemporaryName): FileOperationResult {
        Timber.w(failure, "Rename left a temporary name behind")
        return FileOperationResult.Failure(
            error = context.getString(R.string.rename_left_temporary_name, failure.temporaryName),
            errorRes = R.string.rename_left_temporary_name,
            formatArgs = listOf(failure.temporaryName),
        )
    }

    private fun nameTaken(newName: String) = FileOperationResult.Failure(
        error = context.getString(R.string.file_already_exists, newName),
        errorRes = R.string.file_already_exists,
        formatArgs = listOf(newName),
    )

    // A provider never refuses a taken name: it stores "photo (1).jpg" and reports success, while the
    // screens show the name that was typed. The name is therefore checked first.
    private fun renameDocument(uri: Uri, operation: FileOperation.Rename): FileOperationResult {
        if (siblingExists(uri, operation.newName)) return nameTaken(operation.newName)
        val currentName = DocumentFile.fromSingleUri(context, uri)?.name
        val newUri = if (currentName != null && isCaseChangeOnly(currentName, operation.newName)) {
            renameThroughTemporaryName(uri, currentName, operation.newName)
        } else {
            DocumentsContract.renameDocument(context.contentResolver, uri, operation.newName)
        }
        return if (newUri != null) {
            FileOperationResult.Success(1, operation, listOf(newUri.toString()))
        } else {
            FileOperationResult.Failure("Failed to rename SAF document: ${operation.file.name}")
        }
    }

    private fun isCaseChangeOnly(oldName: String, newName: String): Boolean =
        oldName != newName && oldName.equals(newName, ignoreCase = true)

    // Keeps the extension, so the file stays the same kind of media while it wears the name.
    private fun temporaryName(newName: String): String {
        val extension = newName.substringAfterLast('.', "")
        val suffix = if (extension.isEmpty()) "" else ".$extension"
        return "rename-${UUID.randomUUID()}$suffix"
    }

    // A rename that only changes letter case may report success and change nothing on shared storage.
    private fun renameThroughTemporaryFile(source: File, target: File): Boolean {
        val temporary = File(source.parentFile, temporaryName(target.name))
        var renamed = false
        if (source.renameTo(temporary)) {
            renamed = temporary.renameTo(target)
            if (!renamed && !temporary.renameTo(source)) throw LeftUnderTemporaryName(temporary.name)
        }
        return renamed
    }

    // Shared storage compares names without letter case, so the provider takes "A.jpg" for the file "a.jpg"
    // itself and stores "A (1).jpg". The file therefore leaves its name first.
    private fun renameThroughTemporaryName(uri: Uri, oldName: String, newName: String): Uri? {
        val resolver = context.contentResolver
        val temporaryName = temporaryName(newName)
        val temporary = DocumentsContract.renameDocument(resolver, uri, temporaryName) ?: return null
        val renamed = runCatching { DocumentsContract.renameDocument(resolver, temporary, newName) }
        if (renamed.getOrNull() == null) {
            val back = runCatching { DocumentsContract.renameDocument(resolver, temporary, oldName) }
            if (back.getOrNull() == null) throw LeftUnderTemporaryName(temporaryName)
        }
        return renamed.getOrThrow()
    }

    // Only the storage provider builds document ids from the path, so only there the sibling has a known
    // address; elsewhere the answer is "unknown" and the provider decides. A change of letter case alone finds
    // the document itself and is no clash.
    private fun siblingExists(document: Uri, name: String): Boolean {
        if (document.authority != EXTERNAL_STORAGE_AUTHORITY) return false
        val id = DocumentsContract.getDocumentId(document)
        val siblingId = id.substring(0, maxOf(id.lastIndexOf('/'), id.indexOf(':')) + 1) + name
        val sibling = if (document.pathSegments.firstOrNull() == TREE_SEGMENT) {
            DocumentsContract.buildDocumentUriUsingTree(document, siblingId)
        } else {
            DocumentsContract.buildDocumentUri(document.authority, siblingId)
        }
        return !siblingId.equals(id, ignoreCase = true) &&
            DocumentFile.fromSingleUri(context, sibling)?.exists() == true
    }

    /**
     * Android 11+ without all-files access refuses `renameTo` on a media file another app wrote. MediaStore
     * renames it once the user has agreed, so the first pass asks and the caller runs the operation again.
     */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun renameThroughMediaStore(operation: FileOperation.Rename, newFile: File): FileOperationResult? {
        val uri = MediaStoreWriteConsent.findMediaUri(context, operation.file.absolutePath) ?: return null
        return try {
            val renamed = if (isCaseChangeOnly(operation.file.name, operation.newName)) {
                updateThroughTemporaryName(uri, operation.file.name, operation.newName)
            } else {
                updateDisplayName(uri, operation.newName)
            }
            // MediaStore appends the old extension when the new one does not fit the content, so the row is
            // asked what the file is called now.
            val realPath = if (renamed) {
                MediaStoreWriteConsent.findPath(context.contentResolver, uri)
                    ?: newFile.takeIf { it.exists() }?.absolutePath
            } else {
                null
            }
            realPath?.let { FileOperationResult.Success(1, operation, listOf(it)) }
        } catch (e: SecurityException) {
            Timber.i("Rename needs the user's consent (%s)", e.javaClass.simpleName)
            // A second refusal after the consent must end the operation, not ask for ever.
            if (MediaStoreWriteConsent.isWriteGranted(context, uri)) {
                null
            } else {
                FileOperationResult.PermissionRequired(
                    pendingIntent = MediaStoreWriteConsent.createWriteRequest(context.contentResolver, uri),
                    fileUris = listOf(uri),
                    grantOnly = true,
                )
            }
        }
    }

    private fun updateDisplayName(uri: Uri, name: String): Boolean {
        val values = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name) }
        return context.contentResolver.update(uri, values, null, null) > 0
    }

    // MediaStore numbers a name that differs from the file's own only by letter case, as a provider does.
    private fun updateThroughTemporaryName(uri: Uri, oldName: String, newName: String): Boolean {
        val temporaryName = temporaryName(newName)
        if (!updateDisplayName(uri, temporaryName)) return false
        val renamed = runCatching { updateDisplayName(uri, newName) }
        if (renamed.getOrDefault(false) == false) {
            val back = runCatching { updateDisplayName(uri, oldName) }
            if (back.getOrDefault(false) == false) throw LeftUnderTemporaryName(temporaryName)
        }
        return renamed.getOrThrow()
    }

    private companion object {
        const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
        const val TREE_SEGMENT = "tree"
    }
}
