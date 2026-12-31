package com.sza.fastmediasorter.ui.exchange

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.documentfile.provider.DocumentFile
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.core.exchange.offered.DeviceStorage
import com.sza.core.exchange.offered.OfferedEntry
import com.sza.core.exchange.offered.OfferedMutation
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.ui.BaseActivity
import com.sza.fastmediasorter.core.util.StoragePermissionRule
import com.sza.fastmediasorter.databinding.ActivityOfferedStoragesBinding
import com.sza.fastmediasorter.databinding.DialogOfferedRenameBinding
import com.sza.fastmediasorter.databinding.ItemOfferedNewDriveBinding
import com.sza.fastmediasorter.domain.usecase.exchange.OfferedStoragePermissionRequirement
import com.sza.fastmediasorter.ui.exchange.helpers.OfferedStorageAdapter
import com.sza.fastmediasorter.ui.remotecontrol.helpers.setContractElementId
import com.sza.fastmediasorter.ui.remotecontrol.helpers.setTitleElementId
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint
import timber.log.Timber

/**
 * Local-only P10a screen: "What is open to my devices" (`REMOTE-CONTROL` 0.29 rule 33, `WINDOW.md` 0.29 section 4b).
 *
 * Opening this screen changes nothing. Every local action applies immediately with no Save, OK, or Refresh button,
 * and Android storage permissions are requested strictly on demand when the user taps the permission or add action.
 */
@AndroidEntryPoint
class OfferedStoragesActivity : BaseActivity<ActivityOfferedStoragesBinding>() {

    private val viewModel: OfferedStoragesViewModel by viewModels()

    private val adapter: OfferedStorageAdapter by lazy {
        OfferedStorageAdapter(
            onReadOnlyChanged = { entry, isReadOnly ->
                handleMutationResult(viewModel.setEntryReadOnly(entry.id, isReadOnly))
            },
            onRenameClicked = ::showRenameDialog,
            onRemoveClicked = ::showRemoveDialog,
        )
    }

    private val folderPickerLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            onFolderPicked(uri)
        }
    }

    private val runtimePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        viewModel.onStoragesMayHaveChanged()
    }

    override fun getViewBinding(): ActivityOfferedStoragesBinding =
        ActivityOfferedStoragesBinding.inflate(layoutInflater)

    override fun getMouseScrollTargetView(): View = binding.scrollOfferedStorages

    override fun getInitialFocusView(): View =
        binding.btnOfferedGrantPermission.takeIf { it.isVisible }
            ?: binding.btnOfferedAddDrive

    override fun onResume() {
        super.onResume()
        viewModel.onStoragesMayHaveChanged()
    }

    override fun setupViews() {
        setSupportActionBar(binding.toolbar)
        binding.toolbar.wrapTitle(TITLE_MAX_LINES)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setUpNavigation(this)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)
        bindElementIds()
        binding.rvOfferedList.layoutManager = LinearLayoutManager(this)
        binding.rvOfferedList.adapter = adapter
        binding.btnOfferedGrantPermission.setOnClickListener {
            requestStoragePermission(viewModel.uiState.value.permissionRequirement)
        }
        binding.btnOfferedAddDrive.setOnClickListener { onAddDriveClicked() }
        binding.btnOfferedAddFolder.setOnClickListener { launchFolderPicker() }
        binding.btnOfferedAddAllDrives.setOnClickListener {
            handleMutationResult(viewModel.addAllStorages())
        }
        binding.btnOfferedShowAllStorages.setOnClickListener {
            handleMutationResult(viewModel.showAllStorages())
        }
    }

    override fun observeData() {
        collectOnLifecycle(viewModel.storageChanges) {
            viewModel.refresh()
        }
        collectOnLifecycle(viewModel.uiState) { state ->
            render(state)
        }
    }

    private fun bindElementIds() {
        binding.toolbar.setTitleElementId(OfferedStorageElementIds.SCREEN)
        binding.rvOfferedList.setContractElementId(OfferedStorageElementIds.LIST)
        binding.btnOfferedAddDrive.setContractElementId(OfferedStorageElementIds.ADD_DRIVE)
        binding.btnOfferedAddFolder.setContractElementId(OfferedStorageElementIds.ADD_FOLDER)
        binding.btnOfferedAddAllDrives.setContractElementId(OfferedStorageElementIds.ADD_ALL_DRIVES)
        binding.btnOfferedShowAllStorages.setContractElementId(OfferedStorageElementIds.SHOW_ALL_STORAGES)
        binding.cardOfferedNewDriveOffer.setContractElementId(OfferedStorageElementIds.NEW_DRIVE_OFFER)
        binding.textOfferedEmpty.setContractElementId(OfferedStorageElementIds.EMPTY)
    }

    private fun render(state: OfferedStoragesUiState) {
        binding.textOfferedUnavailable.isVisible = !state.isAvailable
        binding.textOfferedStateNote.isVisible = state.isAvailable
        binding.btnOfferedAddDrive.isEnabled = state.isAvailable
        binding.btnOfferedAddFolder.isEnabled = state.isAvailable
        if (!state.isAvailable) {
            binding.cardOfferedPermission.isVisible = false
            binding.btnOfferedAddAllDrives.isVisible = false
            binding.btnOfferedShowAllStorages.isVisible = false
            binding.cardOfferedNewDriveOffer.isVisible = false
            binding.textOfferedEmpty.isVisible = false
            binding.rvOfferedList.isVisible = false
            return
        }
        val needsPermission =
            state.permissionRequirement == OfferedStoragePermissionRequirement.NEEDS_ALL_FILES_ACCESS ||
                state.permissionRequirement == OfferedStoragePermissionRequirement.NEEDS_RUNTIME_STORAGE
        binding.cardOfferedPermission.isVisible = needsPermission
        binding.textOfferedStateNote.setText(
            if (state.isCustom) R.string.offered_state_custom_note else R.string.offered_state_untouched_note,
        )
        binding.btnOfferedAddAllDrives.isVisible = state.showAddAllDrives
        binding.btnOfferedShowAllStorages.isVisible = state.isCustom
        renderNewDriveOffers(state.pendingOffers.takeIf { state.isCustom }.orEmpty())
        binding.textOfferedEmpty.isVisible = state.isEmpty
        binding.rvOfferedList.isVisible = !state.isEmpty
        adapter.submitList(state.rows)
    }

    private fun renderNewDriveOffers(pending: List<DeviceStorage>) {
        binding.cardOfferedNewDriveOffer.isVisible = pending.isNotEmpty()
        binding.containerOfferedNewDriveOffers.removeAllViews()
        val inflater = LayoutInflater.from(this)
        pending.forEach { storage ->
            val rowBinding = ItemOfferedNewDriveBinding.inflate(
                inflater,
                binding.containerOfferedNewDriveOffers,
                false,
            )
            rowBinding.textOfferedNewDrivePrompt.text = getString(R.string.offered_new_drive_offer, storage.name)
            rowBinding.btnOfferedNewDriveAdd.contentDescription =
                "${getString(R.string.add)}: ${storage.name}"
            rowBinding.btnOfferedNewDriveAdd.setOnClickListener {
                handleMutationResult(viewModel.addStorage(storage))
            }
            binding.containerOfferedNewDriveOffers.addView(rowBinding.root)
        }
    }

    private fun onAddDriveClicked() {
        val state = viewModel.uiState.value
        if (state.pendingOffers.isNotEmpty()) {
            showAddDrivePicker(state.pendingOffers)
            return
        }
        if (state.permissionRequirement == OfferedStoragePermissionRequirement.NEEDS_ALL_FILES_ACCESS ||
            state.permissionRequirement == OfferedStoragePermissionRequirement.NEEDS_RUNTIME_STORAGE
        ) {
            requestStoragePermission(state.permissionRequirement)
            return
        }
        Toast.makeText(this, R.string.offered_no_drives_to_add, Toast.LENGTH_SHORT).show()
    }

    private fun showAddDrivePicker(options: List<DeviceStorage>) {
        val labels = options.map { it.name }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.offered_add_drive)
            .setItems(labels) { _, which ->
                options.getOrNull(which)?.let { storage ->
                    handleMutationResult(viewModel.addStorage(storage))
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(this)
    }

    private fun launchFolderPicker() {
        try {
            folderPickerLauncher.launch(null)
        } catch (e: ActivityNotFoundException) {
            Timber.w(e, "OfferedStoragesActivity: no document tree picker available")
            Toast.makeText(this, R.string.offered_mutation_invalid, Toast.LENGTH_SHORT).show()
        }
    }

    private fun onFolderPicked(uri: Uri) {
        val rwFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try {
            contentResolver.takePersistableUriPermission(uri, rwFlags)
        } catch (e: SecurityException) {
            Timber.d(e, "OfferedStoragesActivity: write persist denied, falling back to read-only grant")
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (readError: SecurityException) {
                Timber.w(readError, "OfferedStoragesActivity: unable to persist SAF grant")
                Toast.makeText(this, R.string.offered_mutation_invalid, Toast.LENGTH_SHORT).show()
                return
            }
        }
        val uriText = uri.toString()
        val displayName = try {
            DocumentFile.fromTreeUri(this, uri)?.name?.trim()?.takeIf(String::isNotBlank)
        } catch (e: IllegalArgumentException) {
            Timber.d(e, "OfferedStoragesActivity: non-tree SAF URI name fallback")
            null
        } ?: viewModel.fallbackFolderName(uriText) ?: getString(R.string.offered_add_folder)
        handleMutationResult(viewModel.addFolder(uriText, displayName))
    }

    private fun requestStoragePermission(requirement: OfferedStoragePermissionRequirement) {
        when (requirement) {
            OfferedStoragePermissionRequirement.NEEDS_ALL_FILES_ACCESS -> openAllFilesAccessSettings()
            OfferedStoragePermissionRequirement.NEEDS_RUNTIME_STORAGE -> {
                runtimePermissionLauncher.launch(StoragePermissionRule.requiredPermissions())
            }
            OfferedStoragePermissionRequirement.GRANTED,
            OfferedStoragePermissionRequirement.SAF_ONLY,
            -> Unit
        }
    }

    private fun openAllFilesAccessSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val packageIntent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
            data = Uri.parse("package:$packageName")
        }
        try {
            startActivity(packageIntent)
        } catch (e: ActivityNotFoundException) {
            Timber.d(e, "OfferedStoragesActivity: app-specific all-files settings absent, trying generic")
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            } catch (fallbackError: ActivityNotFoundException) {
                Timber.w(fallbackError, "OfferedStoragesActivity: no all-files access settings screen")
            }
        }
    }

    private fun showRenameDialog(entry: OfferedEntry) {
        val dialogBinding = DialogOfferedRenameBinding.inflate(layoutInflater)
        dialogBinding.editOfferedRename.setText(entry.name)
        dialogBinding.editOfferedRename.setSelection(entry.name.length)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.offered_rename)
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.save) { _, _ ->
                val newName = dialogBinding.editOfferedRename.text?.toString()?.trim().orEmpty()
                if (newName.isNotBlank()) {
                    handleMutationResult(viewModel.renameEntry(entry.id, newName))
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(this)
    }

    private fun showRemoveDialog(entry: OfferedEntry) {
        MaterialAlertDialogBuilder(
            this,
            R.style.ThemeOverlay_FastMediaSorter_MaterialAlertDialog_Destructive,
        )
            .setTitle(getString(R.string.offered_remove_confirm_title, entry.name))
            .setMessage(R.string.offered_remove_confirm_body)
            .setPositiveButton(R.string.offered_remove) { _, _ ->
                handleMutationResult(viewModel.removeEntry(entry.id))
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(this)
    }

    private fun handleMutationResult(result: OfferedMutation) {
        if (result == OfferedMutation.INVALID || result == OfferedMutation.REFUSED_REMOTE) {
            Toast.makeText(this, R.string.offered_mutation_invalid, Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val TITLE_MAX_LINES = 2

        fun createIntent(context: Context): Intent = Intent(context, OfferedStoragesActivity::class.java)
    }
}
