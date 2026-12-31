package com.sza.fastmediasorter.ui.scheduledops

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.Menu
import android.view.MenuItem
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.core.ui.BaseActivity
import com.sza.fastmediasorter.databinding.ActivityScheduledOperationsBinding
import com.sza.fastmediasorter.ui.common.help.HelpOpenManager
import com.sza.fastmediasorter.ui.common.input.UiSurface
import com.sza.fastmediasorter.ui.common.support.MediaExchangePortalLinks
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/** Host for the scheduled-operations program. Screen behavior lives in [ScheduledOperationsScreenManager]. */
@AndroidEntryPoint
class ScheduledOperationsActivity : BaseActivity<ActivityScheduledOperationsBinding>() {

    companion object {
        const val EXTRA_SOURCE_RESOURCE_ID = "extra_source_resource_id"
        const val EXTRA_PRESELECT_AUTO_SORT = "extra_preselect_auto_sort"
        const val EXTRA_REMOTE_ENTRY_IDENTITY = "extra_remote_entry_identity"
        const val EXTRA_REMOTE_DEVICE_ID = "extra_remote_device_id"

        fun createRemoteIntent(context: Context, entryIdentity: String, deviceId: String): Intent =
            Intent(context, ScheduledOperationsActivity::class.java)
                .putExtra(EXTRA_REMOTE_ENTRY_IDENTITY, entryIdentity)
                .putExtra(EXTRA_REMOTE_DEVICE_ID, deviceId)
    }

    @Inject
    lateinit var mediaCapabilities: MediaCapabilities

    private val scheduledViewModel: ScheduledOperationsViewModel by viewModels()
    private val remoteScheduledViewModel: RemoteScheduledOperationsViewModel by viewModels()
    private lateinit var screenManager: ScheduledOperationsScreenManager

    // A recreated activity gets its pending result at ON_START, before the deferred setupViews()
    // builds screenManager. A permission result can be dropped - onResumeWithViews() refreshes the
    // button - but a folder pick waits in the ViewModel for the dialog the screen reopens.
    private val notificationsPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            if (::screenManager.isInitialized) screenManager.updateNotificationPermissionButton()
        }

    private val folderPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
            if (::screenManager.isInitialized) {
                screenManager.onFolderPicked(uri)
            } else {
                scheduledViewModel.deferFolderPick(uri)
            }
        }

    // S4248: the picture a "Show on watch" schedule sends; held in the ViewModel for the same reason as a folder pick.
    private val imagePickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (::screenManager.isInitialized) {
                screenManager.onWatchImagePicked(uri)
            } else {
                scheduledViewModel.deferWatchImagePick(uri)
            }
        }

    override fun getViewBinding(): ActivityScheduledOperationsBinding =
        ActivityScheduledOperationsBinding.inflate(layoutInflater)

    override fun getInputHelpSurface(): UiSurface = UiSurface.SCHEDULED_OPS

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_scheduled_ops, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_help -> {
                HelpOpenManager.open(this, ScheduledOperationsActivity::class.java.simpleName, UiSurface.SCHEDULED_OPS)
                true
            }
            R.id.action_portal -> {
                MediaExchangePortalLinks.open(this, MediaExchangePortalLinks.Page.SCHEDULE_REMOTE_FOLDERS)
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    override fun setupViews() {
        screenManager = ScheduledOperationsScreenManager(
            activity = this,
            binding = binding,
            mediaCapabilities = mediaCapabilities,
            scheduledViewModel = scheduledViewModel,
            remoteScheduledViewModel = remoteScheduledViewModel,
            notificationsPermissionLauncher = notificationsPermissionLauncher,
            folderPickerLauncher = folderPickerLauncher,
            imagePickerLauncher = imagePickerLauncher,
        )
        screenManager.setupViews()
    }

    override fun observeData() {
        screenManager.observeData()
    }

    // BaseActivity defers setupViews() to binding.root.post{}, so onResume() fires before
    // screenManager exists; onResumeWithViews() is the contract for post-setup resume work.
    override fun onResumeWithViews() {
        super.onResumeWithViews()
        screenManager.updateNotificationPermissionButton()
    }
}
