package com.sza.fastmediasorter.ui.cloudfolders

import android.content.Intent
import android.view.KeyEvent
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.view.children
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.ui.BaseActivity
import com.sza.fastmediasorter.databinding.ActivityGoogleDriveFolderPickerBinding
import com.sza.fastmediasorter.databinding.ItemCloudFolderBinding
import com.sza.fastmediasorter.ui.addresource.helpers.CreatedResourcePinManager
import com.sza.fastmediasorter.ui.addresource.helpers.CreatedResourcePlacementManager
import com.sza.fastmediasorter.ui.common.dialog.showFolderNameDialog
import com.sza.fastmediasorter.ui.common.help.HelpOpenManager
import com.sza.fastmediasorter.ui.common.input.UiSurface
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

@AndroidEntryPoint
class GoogleDriveFolderPickerActivity : BaseActivity<ActivityGoogleDriveFolderPickerBinding>() {

    companion object {
        const val EXTRA_ACCOUNT_EMAIL = "extra_account_email"
        const val EXTRA_FOLDER_ID = "folder_id"
        const val EXTRA_FOLDER_NAME = "folder_name"
    }

    private val viewModel: GoogleDriveFolderPickerViewModel by viewModels()

    // S0391: compile-tier cloud support (Rule 14 - injected capability, not a BuildConfig read).
    @Inject lateinit var mediaCapabilities: com.sza.fastmediasorter.core.capability.MediaCapabilities

    @Inject lateinit var createdResourcePlacementManager: CreatedResourcePlacementManager

    @Inject lateinit var createdResourcePinManager: CreatedResourcePinManager

    private lateinit var folderAdapter: CloudFolderAdapter
    private var closingAfterSelection = false

    // S0196 Phase 04: one-shot tag on the first non-empty folder list bind.
    private var firstListBoundLogged = false
    private var initialFolderFocusTransferred = false
    private val keyboardDelegate =
        CloudFolderPickerKeyboardDelegate(object : CloudFolderPickerKeyboardDelegate.Callback {
            override fun activateFocused(): Boolean {
                // Keyboard OpenCurrent must target the focused row/button, not always the first folder.
                return activateFocusedViewOrAncestor()
            }
            override fun navigateUp() { handleBackNavigation() }
            override fun refresh() { viewModel.loadFolders() }
            override fun cancel() { finish() }
            override fun showHelp() {
                HelpOpenManager.open(
                    this@GoogleDriveFolderPickerActivity,
                    GoogleDriveFolderPickerActivity::class.java.simpleName,
                    UiSurface.CLOUD_PICKER,
                )
            }
        })

    private val reAuthLauncher: ActivityResultLauncher<Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                Timber.i("Re-authorization successful, reloading folders")
                viewModel.loadFolders()
            } else {
                Timber.w("Re-authorization cancelled or failed")
                Toast.makeText(this, getString(R.string.google_drive_authentication_failed), Toast.LENGTH_SHORT).show()
                finish()
            }
        }

    override fun getViewBinding(): ActivityGoogleDriveFolderPickerBinding {
        return ActivityGoogleDriveFolderPickerBinding.inflate(layoutInflater)
    }

    // S0230 Phase 02 - TV initial focus on the folder list.
    override fun getInitialFocusView(): View? {
        val firstFolderItem = binding.rvFolders.findViewHolderForAdapterPosition(0)?.itemView
        return firstFolderItem
            ?: binding.driveAppFolderBanner.btnCreateAppFolder.takeIf { it.isShown }
            ?: binding.toolbar.children.firstOrNull { it.isClickable }
            ?: binding.cbAddAsDestination
    }

    /** S0289 Phase 09: route mouse wheel onto the cloud-folders RecyclerView. */
    override fun getMouseScrollTargetView(): View? = binding.rvFolders

    override fun setupViews() {
        // Guard: Cloud storage is not supported by this flavor
        if (!mediaCapabilities.supportsCloud) {
            Timber.d("GoogleDriveFolderPickerActivity: Cloud not supported")
            finish()
            return
        }

        // Apply edge-to-edge insets for CoordinatorLayout + AppBarLayout
        applyEdgeToEdgeInsets()

        binding.toolbar.setNavigationOnClickListener {
            handleBackNavigation()
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    handleBackNavigation()
                }
            }
        )

        folderAdapter = CloudFolderAdapter(
            inflate = { inflater, parent, attach ->
                ItemCloudFolderBinding.inflate(inflater, parent, attach)
            },
            onFolderSelect = { folder -> viewModel.selectFolder(folder) },
            onFolderNavigate = { folder -> viewModel.navigateIntoFolder(folder) },
            onNavigateBack = { viewModel.navigateBack() },
            isRootLevel = { viewModel.state.value.currentPath.size == 1 }
        )

        binding.rvFolders.adapter = folderAdapter

        binding.cbAddAsDestination.setOnClickListener {
            viewModel.toggleDestinationFlag()
        }

        binding.cbScanSubdirectories.setOnClickListener {
            viewModel.toggleScanSubdirectoriesFlag()
        }

        binding.swipeRefresh.setOnRefreshListener {
            viewModel.loadFolders()
        }

        setupAppFolderBanner()

        // Initial load
        viewModel.loadFolders()
    }

    private fun setupAppFolderBanner() {
        if (!viewModel.appFoldersOnly) return
        val banner = binding.driveAppFolderBanner
        banner.root.isVisible = true
        banner.btnCreateAppFolder.setOnClickListener {
            showFolderNameDialog(this, getString(R.string.drive_app_folder_default_name)) { name ->
                viewModel.createAppFolder(name)
            }
        }
        // Set here rather than in the layout: a static id would send the focus into a hidden banner.
        binding.cbAddAsDestination.nextFocusDownId = R.id.btnCreateAppFolder
        binding.cbScanSubdirectories.nextFocusDownId = R.id.btnCreateAppFolder
        binding.rvFolders.nextFocusUpId = R.id.btnCreateAppFolder
    }

    private fun applyEdgeToEdgeInsets() {
        // RecyclerView needs bottom padding so last item isn't behind nav bar
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.rvFolders) { view, insets ->
            val navBar = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars())
            view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, navBar.bottom)
            (view as? android.view.ViewGroup)?.clipToPadding = false
            insets
        }
        // setupViews() runs inside post{} - initial insets dispatch was already missed.
        androidx.core.view.ViewCompat.requestApplyInsets(binding.rvFolders)
    }

    override fun observeData() {
        collectOnLifecycle(viewModel.state) { state ->
            folderAdapter.submitList(state.folders)
            requestFirstFolderFocusIfNeeded(state.folders.isNotEmpty())

            binding.progressBar.isVisible = state.isLoading && !binding.swipeRefresh.isRefreshing
            binding.swipeRefresh.isRefreshing = state.isLoading && binding.swipeRefresh.isRefreshing

            binding.tvEmptyState.isVisible = state.folders.isEmpty() && !state.isLoading
            binding.rvFolders.isVisible = state.folders.isNotEmpty()

            binding.tvEmptyState.setText(
                if (state.isOffline) R.string.error_network_phone_offline else R.string.no_folders_found
            )

            val pathString = state.currentPath.joinToString(" / ") {
                if (it.id == DRIVE_ROOT_ID) getString(R.string.google_drive_root_title) else it.name
            }
            binding.toolbar.title = pathString

            binding.cbAddAsDestination.isChecked = state.addAsDestination
            binding.cbScanSubdirectories.isChecked = state.scanSubdirectories

            // S0196 Phase 04: emit once after the first non-empty folder list is committed.
            if (!firstListBoundLogged && state.folders.isNotEmpty()) {
                firstListBoundLogged = true
                Timber.d("GoogleDriveFolderPickerActivity: primaryContentBound itemCount=${state.folders.size}")
            }
        }

        collectOnLifecycle(viewModel.events) { event ->
            when (event) {
                is GoogleDriveFolderPickerEvent.ShowError -> {
                    Toast.makeText(this@GoogleDriveFolderPickerActivity, event.message, Toast.LENGTH_SHORT).show()
                }
                is GoogleDriveFolderPickerEvent.FolderSelected -> {
                    handleFolderSelected(event.createdResourceIds)
                }
                is GoogleDriveFolderPickerEvent.RequiresReAuth -> {
                    Timber.i("Launching re-authorization flow")
                    reAuthLauncher.launch(event.intent)
                }
            }
        }
    }

    private fun requestFirstFolderFocusIfNeeded(hasFolders: Boolean) {
        if (!hasFolders || initialFolderFocusTransferred || !shouldRequestInitialFocus()) return
        binding.rvFolders.post {
            val firstFolderItem = binding.rvFolders.findViewHolderForAdapterPosition(0)?.itemView
            if (firstFolderItem?.requestFocus() == true) {
                initialFolderFocusTransferred = true
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyboardDelegate.handleKeyDown(keyCode, event)) return true
        return super.onKeyDown(keyCode, event)
    }

    private fun handleFolderSelected(createdResourceIds: List<Long>) {
        if (closingAfterSelection) return
        closingAfterSelection = true
        val pinShortcutOnCreate = intent.getBooleanExtra(
            CreatedResourcePlacementManager.EXTRA_PIN_SHORTCUT_ON_CREATE,
            false,
        )
        lifecycleScope.launch {
            val pinMessage = createdResourcePlacementManager.completeResourceCreation(
                context = this@GoogleDriveFolderPickerActivity,
                resourceIds = createdResourceIds,
                pinShortcutOnCreate = pinShortcutOnCreate,
                pinManager = createdResourcePinManager,
            )
            Toast.makeText(
                this@GoogleDriveFolderPickerActivity,
                getString(R.string.resource_added),
                Toast.LENGTH_SHORT,
            ).show()
            if (pinMessage != null) {
                Toast.makeText(this@GoogleDriveFolderPickerActivity, pinMessage, Toast.LENGTH_LONG).show()
            }
            setResult(RESULT_OK)
            // When launched via AddResourceActivity (callingActivity != null) or from the launcher desktop,
            // finishing with RESULT_OK returns control to the caller instead of hijacking to MainActivity.
            if (!pinShortcutOnCreate && callingActivity == null) {
                val mainIntent = Intent(
                    this@GoogleDriveFolderPickerActivity,
                    com.sza.fastmediasorter.ui.main.MainActivity::class.java,
                ).apply {
                    flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
                }
                startActivity(mainIntent)
            }
            finish()
        }
    }

    private fun handleBackNavigation() {
        if (!viewModel.navigateBack()) {
            finish()
        }
    }
}
