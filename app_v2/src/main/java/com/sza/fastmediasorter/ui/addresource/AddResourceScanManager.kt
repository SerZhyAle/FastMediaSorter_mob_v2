package com.sza.fastmediasorter.ui.addresource

import android.Manifest
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.core.compat.ChromeOsCompat
import com.sza.fastmediasorter.core.util.PermissionHelper
import com.sza.fastmediasorter.core.util.StoragePermissionRule
import com.sza.fastmediasorter.core.util.formatFileSize
import com.sza.fastmediasorter.data.local.LocalMediaScanner
import com.sza.fastmediasorter.databinding.DialogFolderSelectionBinding
import com.sza.fastmediasorter.domain.model.PermissionTask
import com.sza.fastmediasorter.domain.model.StorageVolumeInfo
import com.sza.fastmediasorter.ui.addresource.helpers.SafFolderPickerInitialUriResolver
import com.sza.fastmediasorter.ui.common.StorageVolumeLabels
import com.sza.fastmediasorter.ui.common.dialog.DialogWindowSizer
import com.sza.fastmediasorter.ui.common.help.DialogHelpEntryManager
import com.sza.fastmediasorter.ui.common.permissions.permissionRationale
import com.sza.fastmediasorter.ui.common.permissions.permissionRationaleShort
import com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionHeader
import com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionsManager
import com.sza.fastmediasorter.util.showBoundToHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

internal class AddResourceScanManager(
    private val activity: AddResourceActivity,
    private val viewModel: AddResourceViewModel,
    private val folderPickerLauncher: ActivityResultLauncher<Uri?>,
    private val mediaCapabilities: MediaCapabilities
) {

    // S1519: lazy ViewStub-backed form bindings owned by the activity (inflate on first access).
    private val localForm get() = activity.forms.local
    private val sftpForm get() = activity.forms.sftp

    // S0535: folder-picker sections go through the unified orchestrator + consolidated store.
    private val sectionsManager by lazy { CollapsibleSectionsManager(activity) }

    // S1992: the all-files-access screen runs in its own task and returns no activity result, so the
    // outcome of a grant is read on the next resume. Without this flag a resume could not tell "the
    // user just came back from granting" from any other return to the screen.
    private var awaitingAllFilesAccessGrant = false

    private var lastKnownRemovableVolumes: List<StorageVolumeInfo> = emptyList()

    private fun launchFolderPicker(
        targetPath: String? = null,
        targetVolume: StorageVolumeInfo? = null,
    ) {
        val initialUri = SafFolderPickerInitialUriResolver.resolveInitialUri(
            context = activity,
            targetPath = targetPath,
            targetVolume = targetVolume,
            removableVolumes = lastKnownRemovableVolumes,
        )
        try {
            folderPickerLauncher.launch(initialUri)
        } catch (e: ActivityNotFoundException) {
            Timber.w(e, "AddResourceScanManager: system folder picker unavailable")
            Toast.makeText(activity, R.string.folder_picker_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    /**
     * S3735: an `OpenDocument` URI may belong to a cloud provider that downloads inside
     * `openInputStream`, so the read runs on IO in the ViewModel and only the text lands on Main.
     */
    fun loadSshKeyFromFile(uri: Uri) {
        activity.lifecycleScope.launch {
            val keyText = viewModel.readSshKeyText(uri)
            if (keyText == null) {
                Toast.makeText(activity, activity.getString(R.string.sftp_key_load_error), Toast.LENGTH_SHORT).show()
                return@launch
            }
            sftpForm.etSftpPrivateKey.setText(keyText)
            Toast.makeText(activity, activity.getString(R.string.ssh_key_loaded), Toast.LENGTH_SHORT).show()
        }
    }

    fun handleSelectedFolderUri(uri: Uri, displayPath: String? = null) {
        Timber.i("Selected folder URI: $uri")
        if (uri.scheme == "content") {
            try {
                activity.contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
                Timber.d("Persistable permission granted for: $uri")
            } catch (e: SecurityException) {
                Timber.w(e, "Could not take persistable permission")
            }
        }
        SafFolderPickerInitialUriResolver.rememberSelectedFolder(
            context = activity,
            uri = uri,
            displayPath = displayPath,
            removableVolumes = lastKnownRemovableVolumes,
        )
        val folderName = displayPath?.substringAfterLast("/") ?: uri.lastPathSegment ?: "Folder"
        Timber.d("Adding folder to resources list: name=$folderName, uri=$uri")
        viewModel.addManualFolder(
            uri,
            localForm.etLocalPinCode.text?.toString()?.trim().takeUnless { it.isNullOrBlank() }
        )
    }

    // ========== Folder Selection Dialog ==========

    fun showFolderSelectionDialog() {
        val dialogView = activity.layoutInflater.inflate(R.layout.dialog_folder_selection, null)

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.select_folder)
            .setView(dialogView)
            .setNegativeButton(R.string.cancel, null)
            .create()

        // S1693: the path-entry group is read through the generated binding rather than by id - S2012
        // has to toggle the whole group's visibility, and every new findViewById in src/main counts
        // against the gate. The rest of this dialog keeps its by-id reads until a ticket reaches them.
        val folderBinding = DialogFolderSelectionBinding.bind(dialogView)
        val etManualPath = folderBinding.etManualPath

        val virtualButtons = listOf(
            R.id.btnVirtualRecent to LocalMediaScanner.VIRTUAL_PATH_RECENT,
            R.id.btnVirtualAllMusic to LocalMediaScanner.VIRTUAL_PATH_ALL_AUDIO,
            R.id.btnVirtualAllVideo to LocalMediaScanner.VIRTUAL_PATH_ALL_VIDEO,
            R.id.btnVirtualCameraPhotos to LocalMediaScanner.VIRTUAL_PATH_CAMERA_PHOTOS,
            R.id.btnVirtualAllImages to LocalMediaScanner.VIRTUAL_PATH_ALL_IMAGES,
            R.id.btnVirtualAllDocs to LocalMediaScanner.VIRTUAL_PATH_ALL_DOCS
        )

        applyVirtualButtonStates(folderBinding, virtualButtons, emptySet())

        virtualButtons.forEach { (btnId, path) ->
            dialogView.findViewById<com.google.android.material.button.MaterialButton>(btnId)?.setOnClickListener {
                viewModel.addVirtualResource(path)
                dialog.dismiss()
            }
        }

        if (!mediaCapabilities.supportsAudio) dialogView.findViewById<android.view.View>(R.id.btnVirtualAllMusic)?.isVisible = false
        if (!mediaCapabilities.supportsImages) {
            dialogView.findViewById<android.view.View>(R.id.btnVirtualCameraPhotos)?.isVisible = false
            dialogView.findViewById<android.view.View>(R.id.btnVirtualAllImages)?.isVisible = false
        }
        if (!mediaCapabilities.supportsDocuments) dialogView.findViewById<android.view.View>(R.id.btnVirtualAllDocs)?.isVisible = false

        val quickFolders = mapOf(
            R.id.btnRoot to "/storage/emulated/0",
            R.id.btnDCIM to "/storage/emulated/0/DCIM",
            R.id.btnPictures to "/storage/emulated/0/Pictures",
            R.id.btnDownload to "/storage/emulated/0/Download",
            R.id.btnDocuments to "/storage/emulated/0/Documents",
            R.id.btnWhatsApp to "/storage/emulated/0/Android/media/com.whatsapp/WhatsApp/Media",
            R.id.btnTelegram to "/storage/emulated/0/Android/media/org.telegram.messenger/Telegram",
            R.id.btnInstagram to "/storage/emulated/0/Android/media/com.instagram.android/Instagram"
        )

        val useSafOnly = ChromeOsCompat.needsSafFolderPicker(activity)
        // S2012: `useSafOnly` is a state - the grant may still arrive - while this is a property of the
        // build. Where all-files access is not declared no typed path will ever resolve, so the path
        // browser and the manual-path field are withdrawn rather than shown and refused on every tap.
        val canBrowsePaths = !StoragePermissionRule.isDirectFileAccessUnobtainable(activity)

        quickFolders.forEach { (buttonId, path) ->
            dialogView.findViewById<com.google.android.material.button.MaterialButton>(buttonId)?.setOnClickListener {
                Timber.i("Quick select: $path")
                when {
                    buttonId == R.id.btnRoot && canBrowsePaths -> {
                        dialog.dismiss()
                        showFolderBrowserDialog(path)
                    }
                    // S3354: the picker must not open on top of this dialog - the system grant
                    // then returns the user here instead of to the wizard, and the folder that was
                    // accepted behind the dialog reads as a silent failure.
                    useSafOnly -> {
                        dialog.dismiss()
                        launchFolderPicker(targetPath = path)
                    }
                    else -> selectFolderByPath(path, dialog)
                }
            }
        }

        // S3354: the section heading and its divider belong to the same group, so withdrawing the
        // typed-path route leaves no caption standing over an empty stretch of dialog.
        folderBinding.groupManualPath.isVisible = canBrowsePaths
        folderBinding.btnValidatePath.setOnClickListener {
            selectFolderByPath(etManualPath.text?.toString()?.trim() ?: "", dialog)
        }

        dialogView.findViewById<com.google.android.material.button.MaterialButton>(
            R.id.btnBrowseWithSAF
        )?.setOnClickListener {
            Timber.i("Using SAF picker")
            dialog.dismiss()
            launchFolderPicker()
        }

        setupCollapsibleFolderSections(dialogView)
        populateRemovableVolumes(dialogView, dialog, useSafOnly)
        activity.lifecycleScope.launch {
            applyVirtualButtonStates(folderBinding, virtualButtons, viewModel.getExistingVirtualPaths())
        }

        dialog.showBoundToHost(activity)?.let { DialogHelpEntryManager.attach(it, "dialog_folder_selection") }
        sizeFolderSelectionDialog(dialog, folderBinding)
    }

    private fun applyVirtualButtonStates(
        folderBinding: DialogFolderSelectionBinding,
        virtualButtons: List<Pair<Int, String>>,
        existingVirtualPaths: Set<String>,
    ) {
        var hasAvailableChoice = false
        virtualButtons.forEach { (btnId, path) ->
            folderBinding.root.findViewById<com.google.android.material.button.MaterialButton>(btnId)?.apply {
                isEnabled = path !in existingVirtualPaths
                alpha = if (isEnabled) 1f else 0.5f
                hasAvailableChoice = hasAvailableChoice || (isVisible && isEnabled)
            }
        }
        if (!hasAvailableChoice) {
            // Already-added resources must not push the usable folder choices below the fold.
            folderBinding.headerSpecialFolders.setExpanded(false, notify = false)
            folderBinding.headerSpecialFolders.setSummary(R.string.folder_selection_virtual_all_added)
            folderBinding.containerSpecialFolders.isVisible = false
        }
    }

    private fun sizeFolderSelectionDialog(dialog: Dialog, folderBinding: DialogFolderSelectionBinding) {
        val host = activity.window.decorView
        val safeInsets = ViewCompat.getRootWindowInsets(host)?.getInsetsIgnoringVisibility(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        )
        val safeHeight = host.height - (safeInsets?.top ?: 0) - (safeInsets?.bottom ?: 0)
        // The measured host bounds also respect split-screen; display metrics do not.
        val height = safeHeight.takeIf { it > 0 } ?: ViewGroup.LayoutParams.WRAP_CONTENT
        DialogWindowSizer.applyTo(dialog, height, wide = true)
        // Move initial focus off the title-row Help button onto the folder list.
        folderBinding.root.post {
            val target = folderBinding.btnRoot.takeIf { it.isShown } ?: folderBinding.headerQuickFolders
            target.requestFocus()
        }
    }

    /**
     * S1378: one button per connected removable volume, or nothing at all.
     *
     * The whole section - header included - stays gone while the registry reports no removable
     * volume, per the owner's §3.4 decision that an empty block is worse than no block.
     */
    private fun populateRemovableVolumes(dialogView: android.view.View, dialog: Dialog, useSafOnly: Boolean) {
        val header = dialogView.findViewById<CollapsibleSectionHeader>(R.id.headerRemovableVolumes) ?: return
        val container = dialogView.findViewById<android.widget.LinearLayout>(R.id.containerRemovableVolumes) ?: return
        activity.lifecycleScope.launch {
            val volumes = viewModel.getRemovableVolumes()
            lastKnownRemovableVolumes = volumes
            if (volumes.isEmpty()) return@launch
            volumes.forEach { container.addView(removableVolumeButton(it, container, dialog, useSafOnly)) }
            header.isVisible = true
            container.isVisible = true
        }
    }

    private fun removableVolumeButton(
        volume: StorageVolumeInfo,
        container: android.view.ViewGroup,
        dialog: Dialog,
        useSafOnly: Boolean,
    ): com.google.android.material.button.MaterialButton {
        val freeSpace = formatFileSize(activity, volume.availableBytes)
        // Inflated, not constructed: a MaterialButton built in code rendered a solid primary fill with
        // an unreadable primary-colored label, while the XML-styled buttons of this dialog render right.
        val button = activity.layoutInflater.inflate(R.layout.item_removable_volume_button, container, false)
            as com.google.android.material.button.MaterialButton
        val volumeLabel = StorageVolumeLabels.resolve(activity, volume)
        return button.apply {
            text = activity.getString(R.string.removable_volume_button_label, volumeLabel, freeSpace)
            contentDescription = activity.getString(
                R.string.removable_volume_button_description,
                volumeLabel,
                freeSpace
            )
            // Same input contract as the quick-folder buttons next to it: reachable by keyboard and
            // D-pad, not only by touch.
            isFocusable = true
            isClickable = true
            setOnClickListener { onRemovableVolumeSelected(volume, dialog, useSafOnly) }
        }
    }

    /**
     * A volume the app can read directly is opened as a path; anything else goes through the system
     * folder request, and strategic §3.1 requires the user to be told why before that dialog appears.
     */
    private fun onRemovableVolumeSelected(volume: StorageVolumeInfo, dialog: Dialog, useSafOnly: Boolean) {
        val mountPath = volume.mountPath
        if (useSafOnly || mountPath == null) {
            showRemovableVolumeAccessRequest(volume, dialog)
            return
        }
        // S3735: a removable volume can stall on its first access, so the probe never runs on the tap.
        activity.lifecycleScope.launch {
            val readable = withContext(Dispatchers.IO) { java.io.File(mountPath).canRead() }
            if (readable) {
                selectFolderByPath(mountPath, dialog)
            } else {
                showRemovableVolumeAccessRequest(volume, dialog)
            }
        }
    }

    private fun showRemovableVolumeAccessRequest(volume: StorageVolumeInfo, dialog: Dialog) {
        val volumeLabel = StorageVolumeLabels.resolve(activity, volume)
        MaterialAlertDialogBuilder(activity)
            .setMessage(activity.getString(R.string.removable_volume_access_request, volumeLabel))
            .setPositiveButton(R.string.ok) { _, _ ->
                dialog.dismiss()
                launchFolderPicker(targetVolume = volume)
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundToHost(activity)
    }

    /**
     * Wires every group of the folder dialog to the unified collapsible orchestrator.
     *
     * S3355: all five sections register with `persistState = false`, so a collapse lasts only as
     * long as this dialog. Persisted state outlived the dialog and reopened it with every section
     * folded away and no folder on offer, which `defaultExpanded` cannot undo - a saved value wins
     * over it by design.
     */
    private fun setupCollapsibleFolderSections(dialogView: android.view.View) {
        val sections = listOf(
            Triple(R.id.headerSpecialFolders, R.id.containerSpecialFolders, "folder_selection__special"),
            Triple(R.id.headerQuickFolders, R.id.containerQuickFolders, "folder_selection__quick"),
            Triple(R.id.headerRemovableVolumes, R.id.containerRemovableVolumes, "folder_selection__removable"),
            Triple(R.id.headerManualPath, R.id.containerManualPath, "folder_selection__manual"),
            Triple(R.id.headerSystemPicker, R.id.containerSystemPicker, "folder_selection__picker"),
        )
        sections.forEach { (headerId, containerId, key) ->
            val header = dialogView.findViewById<CollapsibleSectionHeader>(headerId) ?: return@forEach
            val container = dialogView.findViewById<android.view.View>(containerId) ?: return@forEach
            sectionsManager.register(header, container, key, defaultExpanded = true, persistState = false)
        }
    }

    /**
     * S3003: strips a doubled /storage/emulated prefix from the manual-path input. When the
     * field carried a persistent default text the user's absolute path could be glued after
     * it, producing e.g. /storage/emulated//storage/emulated/0/Download/...; this drops the
     * first occurrence so the path resolves.
     */
    private fun normalizeStoragePrefix(path: String): String {
        val storagePrefix = "/storage/emulated/"
        if (path.startsWith(storagePrefix) && path.drop(storagePrefix.length).startsWith("/storage/")) {
            return path.drop(storagePrefix.length)
        }
        return path
    }

    fun selectFolderByPath(path: String, dialog: Dialog) {
        if (ChromeOsCompat.needsSafFolderPicker(activity)) {
            Timber.d("AddResourceScanManager: redirecting to SAF picker on Chrome OS")
            // S3354: same reason as the quick-folder branch - the picker owns the screen alone.
            dialog.dismiss()
            launchFolderPicker(targetPath = path)
            return
        }
        // S3003: strip a doubled /storage/emulated prefix that results from the user
        // typing an absolute path on top of the pre-filled default text that used to
        // sit in the manual-path field.
        val path = normalizeStoragePrefix(path)
        Timber.w("FOLDER_PICKER: Attempting to select path: $path")
        if (path.isBlank()) {
            Toast.makeText(activity, R.string.folder_path_hint, Toast.LENGTH_SHORT).show()
            return
        }
        val dir = java.io.File(path)
        // S3735: the stat calls run on IO - this is reached from a click, the same input-thread
        // hazard S3072 removed from the folder enumeration below.
        activity.lifecycleScope.launch {
            val probe = withContext(Dispatchers.IO) { FolderProbe(dir.exists(), dir.isDirectory, dir.canRead()) }
            applyFolderSelection(path, dir, probe, dialog)
        }
    }

    private class FolderProbe(val exists: Boolean, val isDirectory: Boolean, val canRead: Boolean)

    private fun applyFolderSelection(path: String, dir: java.io.File, probe: FolderProbe, dialog: Dialog) {
        val isAndroidMedia = path.contains("/Android/media/")
        val hasAllFilesAccess = PermissionHelper.hasAllFilesAccessPermission(activity)

        when {
            !probe.exists && !isAndroidMedia -> {
                Timber.e("FOLDER_PICKER: Path does not exist: $path")
                Toast.makeText(activity, activity.getString(R.string.folder_not_found), Toast.LENGTH_SHORT).show()
            }
            !probe.exists && isAndroidMedia && !hasAllFilesAccess -> {
                Timber.e("FOLDER_PICKER: Android/media path requires MANAGE_EXTERNAL_STORAGE: $path")
                // S1436: the toast keeps the one short line policy allows it; the dialog that follows
                // carries the paragraph, and both now come from the same registry row.
                val short = activity.permissionRationaleShort(Manifest.permission.MANAGE_EXTERNAL_STORAGE)
                Toast.makeText(activity, short, Toast.LENGTH_LONG).show()
                showAllFilesAccessPermissionDialog()
            }
            !probe.exists && isAndroidMedia && hasAllFilesAccess -> {
                Timber.w("FOLDER_PICKER: Adding Android/media path with permission: $path")
                handleSelectedFolderUri(Uri.fromFile(dir), path)
                Toast.makeText(
                    activity,
                    activity.getString(R.string.android_media_folder_added_warning),
                    Toast.LENGTH_LONG
                ).show()
                dialog.dismiss()
            }
            !probe.isDirectory -> {
                Toast.makeText(activity, activity.getString(R.string.not_a_folder), Toast.LENGTH_SHORT).show()
            }
            !probe.canRead && !isAndroidMedia -> {
                Toast.makeText(activity, activity.getString(R.string.cannot_read_folder), Toast.LENGTH_SHORT).show()
            }
            !probe.canRead && isAndroidMedia && hasAllFilesAccess -> {
                Timber.w("FOLDER_PICKER: Adding non-readable Android/media path with permission: $path")
                handleSelectedFolderUri(Uri.fromFile(dir), path)
                Toast.makeText(
                    activity,
                    activity.getString(R.string.android_media_folder_added_warning),
                    Toast.LENGTH_LONG
                ).show()
                dialog.dismiss()
            }
            else -> {
                Timber.i("FOLDER_PICKER: Path valid, selecting: $path")
                handleSelectedFolderUri(Uri.fromFile(dir), path)
                Toast.makeText(
                    activity,
                    activity.getString(R.string.folder_selected_successfully, dir.name),
                    Toast.LENGTH_SHORT
                ).show()
                dialog.dismiss()
            }
        }
    }

    // ========== Folder Browser ==========

    fun showFolderBrowserDialog(startPath: String = "/storage/emulated/0") {
        val dialogView = activity.layoutInflater.inflate(R.layout.dialog_folder_browser, null)
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.browse_folders)
            .setView(dialogView)
            .create()

        val tvCurrentPath = dialogView.findViewById<android.widget.TextView>(R.id.tvCurrentPath)
        val rvFolders = dialogView.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rvFolders)
        val btnSelectCurrent = dialogView.findViewById<com.google.android.material.button.MaterialButton>(
            R.id.btnSelectCurrent
        )
        val btnCancel = dialogView.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnCancel)

        var currentPath = startPath
        tvCurrentPath?.text = currentPath

        val adapter = FolderAdapter()
        adapter.onFolderClick = { folderName ->
            if (folderName == "..") {
                val parent = java.io.File(currentPath).parent
                if (parent != null && parent.startsWith("/storage/emulated/0")) {
                    currentPath = parent
                    loadFolders(currentPath, adapter)
                    tvCurrentPath?.text = currentPath
                }
            } else {
                currentPath = "$currentPath/$folderName"
                loadFolders(currentPath, adapter)
                tvCurrentPath?.text = currentPath
            }
        }

        rvFolders?.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(activity)
        rvFolders?.adapter = adapter
        loadFolders(currentPath, adapter)

        btnSelectCurrent?.setOnClickListener { selectFolderByPath(currentPath, dialog) }
        btnCancel?.setOnClickListener { dialog.dismiss() }

        dialog.showBoundToHost(activity)?.let { DialogHelpEntryManager.attach(it, "dialog_folder_browser") }
    }

    /**
     * S3072: the enumeration runs on IO, never on the thread that dispatched the tap.
     *
     * This is called straight out of a row's `onClick`, so running `listFiles`/`sortedBy` inline made
     * the input thread wait for the filesystem before the handler returned - a large directory or slow
     * storage (SD, USB OTG, FUSE) is then exactly the "Input dispatching timed out" ANR that Play
     * vitals reported. The list contents, their order and the `/storage/emulated/0` boundary are
     * unchanged; only the waiting moved.
     */
    private fun loadFolders(path: String, adapter: FolderAdapter) {
        activity.lifecycleScope.launch {
            val names = try {
                withContext(Dispatchers.IO) { enumerateFolderNames(path) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Failed to load folders from $path")
                Toast.makeText(activity, activity.getString(R.string.cannot_read_folder), Toast.LENGTH_SHORT).show()
                return@launch
            }
            adapter.submitList(names)
            Timber.d("Loaded ${names.size} folders from $path")
        }
    }

    /** Diff-driven folder list for the folder browser; the click target is wired by the host dialog. */
    private class FolderAdapter : ListAdapter<String, FolderAdapter.FolderViewHolder>(FolderDiffCallback) {
        var onFolderClick: (String) -> Unit = {}

        class FolderViewHolder(view: View) : RecyclerView.ViewHolder(view)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FolderViewHolder {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_folder, parent, false)
            return FolderViewHolder(view)
        }

        override fun onBindViewHolder(holder: FolderViewHolder, position: Int) {
            val folderName = getItem(position)
            holder.itemView.findViewById<TextView>(R.id.tvFolderName)?.text = folderName
            holder.itemView.setOnClickListener { onFolderClick(folderName) }
        }
    }

    private object FolderDiffCallback : DiffUtil.ItemCallback<String>() {
        override fun areItemsTheSame(oldItem: String, newItem: String): Boolean = oldItem == newItem

        override fun areContentsTheSame(oldItem: String, newItem: String): Boolean = oldItem == newItem
    }

    /** The `..` entry plus the visible subdirectory names of [path], in display order. */
    private fun enumerateFolderNames(path: String): List<String> {
        val dir = java.io.File(path)
        val parentEntry = when {
            path != "/storage/emulated/0" && dir.parent != null -> listOf("..")
            else -> emptyList()
        }
        val subDirs = dir.listFiles { file -> file.isDirectory && !file.name.startsWith(".") }
            ?.sortedBy { it.name } ?: emptyList()
        return parentEntry + subDirs.map { it.name }
    }

    // ========== Permission Dialog ==========

    fun showAllFilesAccessPermissionDialog() {
        // S2012: the single choke point for this dialog. A build that declares no all-files access has
        // nothing to explain and nothing to grant, so the system tree picker is the whole flow and
        // opens straight away - no caller can reintroduce a request for the unobtainable.
        if (StoragePermissionRule.isDirectFileAccessUnobtainable(activity)) {
            launchFolderPicker()
            return
        }
        // S1436: the shell is unchanged - the wording is the registry's, with the folder-picking
        // addendum appended, and this file no longer keeps a copy of either.
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.permissions_required_title)
            .setMessage(
                activity.permissionRationale(
                    Manifest.permission.MANAGE_EXTERNAL_STORAGE,
                    PermissionTask.FOLDER_PICKING,
                )
            )
            .setPositiveButton(R.string.grant_permission) { _, _ ->
                awaitingAllFilesAccessGrant = true
                PermissionHelper.requestAllFilesAccessPermission(activity)
            }
            .setNeutralButton(R.string.continue_limited) { _, _ ->
                Toast.makeText(activity, R.string.folder_selection_limitations, Toast.LENGTH_LONG).show()
                launchFolderPicker()
            }
            .setNegativeButton(R.string.cancel, null)
            .setCancelable(true)
            .showBoundToHost(activity)
    }

    /**
     * Must be called from the host activity's resume. S1992: the all-files-access screen returns no
     * activity result, so this is where a grant made on that screen is observed - the branch used to
     * live in `onActivityResult`, where it ran the moment the user was sent to Settings and reported
     * the denial they were on their way to fix.
     */
    fun onHostResumed() {
        if (!awaitingAllFilesAccessGrant) return
        awaitingAllFilesAccessGrant = false
        if (PermissionHelper.hasAllFilesAccessPermission(activity)) {
            Toast.makeText(activity, R.string.storage_permission_granted_continue, Toast.LENGTH_SHORT).show()
            launchFolderPicker()
        } else {
            Toast.makeText(activity, R.string.folder_selection_limitations, Toast.LENGTH_LONG).show()
        }
    }
}
