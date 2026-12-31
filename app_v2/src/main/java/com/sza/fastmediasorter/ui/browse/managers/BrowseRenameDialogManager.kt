package com.sza.fastmediasorter.ui.browse.managers

import android.content.Context
import android.text.InputType
import android.view.LayoutInflater
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.DialogRenameMultipleBinding
import com.sza.fastmediasorter.domain.model.FileOperationType
import com.sza.fastmediasorter.domain.model.MediaExtensions
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.UndoOperation
import com.sza.fastmediasorter.domain.usecase.BuildBatchRenameNamesUseCase
import com.sza.fastmediasorter.domain.usecase.FileOperation
import com.sza.fastmediasorter.domain.usecase.FileOperationResult
import com.sza.fastmediasorter.ui.common.dialog.yieldTitleToFieldsWhileTyping
import com.sza.fastmediasorter.ui.common.executeAskingForAccess
import com.sza.fastmediasorter.ui.common.help.DialogHelpEntryManager
import com.sza.fastmediasorter.ui.common.showSoftInputImplicitly
import com.sza.fastmediasorter.ui.dialog.RenameDialog
import com.sza.fastmediasorter.util.showBoundToHost
import com.sza.fastmediasorter.utils.SafHelper
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File

internal class BrowseRenameDialogManager(
    private val activity: AppCompatActivity,
    private val callbacks: BrowseDialogHelper.DialogCallbacks
) {
    private val buildBatchRenameNames = BuildBatchRenameNamesUseCase()
    private val restoreManager = BrowseRenameRestoreManager(activity.savedStateRegistry)

    /** Reopens the dialog that was on screen when the process was killed, once its files are listed again. */
    fun restoreRenameDialog(listedFiles: List<MediaFile>) {
        restoreManager.restorableTargets(listedFiles)?.let(::showRenameDialog)
    }

    fun showRenameDialog(selectedFiles: List<MediaFile>) {
        if (selectedFiles.isEmpty()) {
            Toast.makeText(activity, R.string.no_files_selected, Toast.LENGTH_SHORT).show()
            return
        }

        when {
            selectedFiles.size == 1 && selectedFiles.first().isDirectory -> {
                showRenameDirectoryDialog(selectedFiles.first())
            }

            selectedFiles.size == 1 -> {
                showRenameSingleDialog(selectedFiles.first())
            }

            else -> {
                showRenameMultipleDialog(selectedFiles)
            }
        }
    }

    private fun showRenameDirectoryDialog(file: MediaFile) {
        val currentName = file.name.ifBlank { file.path.trimEnd('/').substringAfterLast('/') }
        val editText = android.widget.EditText(activity).apply {
            setText(currentName)
            selectAll()
            inputType = InputType.TYPE_CLASS_TEXT
        }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.rename)
            .setView(editText)
            .setPositiveButton(R.string.ok) { _, _ ->
                val newName = editText.text.toString().trim()
                if (newName.isNotEmpty() && newName != currentName) {
                    callbacks.onDirectoryRenameConfirmed(file.path, newName)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundToHost(activity)
        restoreManager.attach(
            dialog = dialog,
            read = { BrowseRenameDraft(listOf(file.path), listOf(editText.text.toString())) },
            write = { draft ->
                editText.setText(draft.names.first())
                editText.setSelection(editText.length())
            }
        )
    }

    private fun showRenameSingleDialog(mediaFile: MediaFile) {
        val file = createDisplayFile(mediaFile.path, mediaFile.name)
        val renameDialog = RenameDialog(
            context = activity,
            lifecycleOwner = callbacks.getLifecycleOwner(),
            files = listOf(file),
            sourceFolderName = callbacks.getResourceName() ?: "",
            fileOperationUseCase = callbacks.getFileOperationUseCase(),
            onComplete = { oldPath, newFile ->
                onSingleRenameCompleted(mediaFile, file.name, oldPath, newFile)
            }
        )
        restoreManager.attach(
            dialog = renameDialog.show(),
            read = { BrowseRenameDraft(listOf(mediaFile.path), listOf(renameDialog.typedName())) },
            write = { draft -> renameDialog.restoreTypedName(draft.names.first()) }
        )
    }

    internal fun onSingleRenameCompleted(
        mediaFile: MediaFile,
        originalName: String,
        oldPath: String,
        newFile: File
    ) {
        callbacks.setIgnoringFileChanges(true)
        callbacks.updateFile(oldPath, mediaFile.renamedTo(newFile.absolutePath, newFile.name))
        callbacks.saveUndoOperation(
            UndoOperation(
                type = FileOperationType.RENAME,
                sourceFiles = listOf(newFile.absolutePath),
                destinationFolder = null,
                copiedFiles = null,
                oldNames = listOf(newFile.absolutePath to originalName)
            )
        )
        restoreFileObserverLater()
    }

    private fun showRenameMultipleDialog(mediaFiles: List<MediaFile>) {
        val files = mediaFiles.map { createDisplayFile(it.path, it.name) }
        val dialogBinding = DialogRenameMultipleBinding.inflate(LayoutInflater.from(activity))
        val adapter = BrowseRenameFilesAdapter(files.map { it.name }.toMutableList())
        dialogBinding.rvFileNames.apply {
            layoutManager = LinearLayoutManager(activity)
            this.adapter = adapter
        }

        val sources = files.mapIndexed { index, file ->
            BuildBatchRenameNamesUseCase.Source(file.name, mediaFiles[index].isDirectory)
        }
        dialogBinding.etRenamePattern.doAfterTextChanged { pattern ->
            adapter.replaceFileNames(buildBatchRenameNames(pattern?.toString().orEmpty(), sources))
        }

        // Material keeps 80dp above and below a dialog; with the keyboard up that leaves the list a sliver.
        val inset = activity.resources.getDimensionPixelSize(R.dimen.margin_small)
        val dialog = MaterialAlertDialogBuilder(activity)
            .setBackgroundInsetTop(inset)
            .setBackgroundInsetBottom(inset)
            .setTitle(
                activity.resources.getQuantityString(
                    R.plurals.renaming_n_files_from_folder_plural,
                    files.size,
                    files.size,
                    callbacks.getResourceName() ?: ""
                )
            )
            .setView(dialogBinding.root)
            .create()
        // Without it the keyboard pans the window over the action row instead of shrinking the file list.
        @Suppress("DEPRECATION")
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        dialogBinding.btnCancel.setOnClickListener {
            dialog.dismiss()
        }
        dialogBinding.btnApply.setOnClickListener {
            val newNames = adapter.getFileNames()
            callbacks.getLifecycleOwner().lifecycleScope.launch {
                var renamedCount = 0
                val errors = mutableListOf<String>()
                val undoPairs = mutableListOf<Pair<String, String>>()
                var mayAsk = true

                files.forEachIndexed { index, file ->
                    val newName = newNames.getOrNull(index)?.trim().orEmpty()
                    if (newName.isBlank() || newName == file.name) {
                        return@forEachIndexed
                    }

                    val oldPath = file.absolutePath
                    val originalName = file.name

                    try {
                        when (val result = callbacks.getFileOperationUseCase()
                            .executeAskingForAccess(activity, FileOperation.Rename(file, newName), mayAsk)) {
                            is FileOperationResult.Success -> {
                                renamedCount++
                                val newPath = result.copiedFilePaths.firstOrNull()
                                    ?: resolveRenamedPath(file, newName)
                                undoPairs.add(newPath to originalName)
                                callbacks.setIgnoringFileChanges(true)
                                // MediaStore may have completed the typed name with the old extension.
                                val realName = if (newPath.startsWith("/")) File(newPath).name else newName
                                callbacks.updateFile(oldPath, mediaFiles[index].renamedTo(newPath, realName))
                                restoreFileObserverLater()
                            }

                            is FileOperationResult.Failure -> {
                                errors.add("${file.name}: ${failureText(result, newName)}")
                            }

                            else -> {
                                mayAsk = mayAsk && result !is FileOperationResult.PermissionRequired
                                errors.add("${file.name}: ${activity.getString(R.string.rename_failed_generic)}")
                            }
                        }
                    } catch (e: Exception) {
                        Timber.w(e, "showRenameMultipleDialog: batch rename failed for %s", file.path)
                        errors.add("${file.name}: ${activity.getString(R.string.rename_failed_generic)}")
                    }
                }

                if (undoPairs.isNotEmpty()) {
                    callbacks.saveUndoOperation(
                        UndoOperation(
                            type = FileOperationType.RENAME,
                            sourceFiles = undoPairs.map { it.first },
                            destinationFolder = null,
                            copiedFiles = null,
                            oldNames = undoPairs
                        )
                    )
                }

                showBatchRenameOutcome(renamedCount, errors)
                dialog.dismiss()
            }
        }

        dialog.showBoundToHost(activity)?.let {
            DialogHelpEntryManager.attach(it, "dialog_rename_multiple")
            it.yieldTitleToFieldsWhileTyping(dialogBinding.root)
        }
        com.sza.fastmediasorter.core.ui.DialogAccessibilityHelper.applyInitialFocus(dialog)
        restoreManager.attach(
            dialog = dialog,
            read = {
                BrowseRenameDraft(
                    paths = mediaFiles.map(MediaFile::path),
                    names = adapter.getFileNames(),
                    pattern = dialogBinding.etRenamePattern.text?.toString().orEmpty()
                )
            },
            write = { draft ->
                // The pattern goes first: its watcher rewrites every row, and the saved rows hold later hand edits.
                dialogBinding.etRenamePattern.setText(draft.pattern)
                adapter.replaceFileNames(draft.names)
            }
        )
        dialogBinding.rvFileNames.postDelayed({
            val firstViewHolder = dialogBinding.rvFileNames.findViewHolderForAdapterPosition(0)
            if (firstViewHolder is BrowseRenameFilesAdapter.ViewHolder) {
                firstViewHolder.binding.etFileName.requestFocus()
                val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInputImplicitly(firstViewHolder.binding.etFileName)
            }
        }, FILE_OBSERVER_RESUME_DELAY_MS)
    }

    private fun failureText(result: FileOperationResult.Failure, newName: String): String {
        val localized = result.errorRes?.let { activity.getString(it, *result.formatArgs.toTypedArray()) }
        return when {
            localized != null -> localized
            result.error.contains("already exists", ignoreCase = true) ->
                activity.getString(R.string.file_already_exists, newName)
            else -> activity.getString(R.string.rename_failed_generic)
        }
    }

    private fun showBatchRenameOutcome(renamedCount: Int, errors: List<String>) {
        if (renamedCount > 0) {
            val text = activity.resources
                .getQuantityString(R.plurals.renamed_n_files_plural, renamedCount, renamedCount)
            Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()
        }
        if (errors.isNotEmpty()) {
            Toast.makeText(activity, errors.joinToString("\n"), Toast.LENGTH_LONG).show()
        }
    }

    // A rename changes the name and the address, never the bytes. Re-reading the row through java.io.File
    // reports size 0 for a SAF or network address, and a row of size 0 gets no thumbnail.
    private fun MediaFile.renamedTo(newPath: String, newName: String): MediaFile {
        val newExtension = newName.substringAfterLast('.', "").lowercase()
        val keepsExtension = newExtension == name.substringAfterLast('.', "").lowercase()
        return copy(
            name = newName,
            path = newPath,
            type = if (keepsExtension) type else MediaExtensions.getMediaType(newExtension),
            // Both of these still name the old file.
            contentUri = null,
            cloudDisplayPath = null
        )
    }

    private fun createDisplayFile(path: String, displayName: String): File {
        // A SAF document uri keeps its `/` percent-encoded, so File(path).name would be the whole
        // encoded document id instead of the file name.
        if (!isVirtualPath(path) && !SafHelper.isContentUri(path)) {
            return File(path)
        }
        return object : File(path) {
            override fun getAbsolutePath(): String = path
            override fun getPath(): String = path
            override fun getName(): String = displayName
        }
    }

    private fun resolveRenamedPath(file: File, newName: String): String {
        val path = file.path
        return if (isVirtualPath(path)) {
            "${path.substring(0, path.lastIndexOf('/'))}/$newName"
        } else {
            File(file.parent, newName).absolutePath
        }
    }

    private fun restoreFileObserverLater() {
        callbacks.getLifecycleOwner().lifecycleScope.launch {
            delay(FILE_OBSERVER_RESUME_DELAY_MS)
            callbacks.setIgnoringFileChanges(false)
        }
    }

    private fun isVirtualPath(path: String): Boolean {
        return path.startsWith("smb://") ||
            path.startsWith("sftp://") ||
            path.startsWith("ftp://") ||
            path.startsWith("cloud://")
    }

    private companion object {
        const val FILE_OBSERVER_RESUME_DELAY_MS = 200L
    }
}
