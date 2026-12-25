package com.sza.fastmediasorter.ui.browse.managers

import android.app.Activity
import android.content.Intent
import androidx.core.view.isVisible
import com.sza.fastmediasorter.databinding.ActivityBrowseBinding
import com.sza.fastmediasorter.databinding.ViewBrowseDriveScopeNoticeBinding
import com.sza.fastmediasorter.ui.browse.BrowseViewModel
import com.sza.fastmediasorter.ui.cloudfolders.GoogleDriveFolderPickerActivity

/** Draws the one-time Google Drive access notice in place of the ordinary Browse empty state. */
class BrowseDriveScopeBannerManager(
    private val activity: Activity,
    private val binding: ActivityBrowseBinding,
    private val viewModel: BrowseViewModel
) {

    private var notice: ViewBrowseDriveScopeNoticeBinding? = null

    /** Returns true when the notice took the empty state over and nothing else may be drawn in it. */
    fun render(isDue: Boolean): Boolean {
        if (!isDue && notice == null) return false
        val shown = notice ?: inflateNotice().also { notice = it }
        shown.root.isVisible = isDue
        binding.ivEmptyStateIcon.isVisible = !isDue
        binding.tvEmptyStateMessage.isVisible = !isDue
        if (isDue) {
            binding.tvEmptyStateHint.isVisible = false
            binding.btnEmptyStateGrantAccess.isVisible = false
            binding.btnEmptyStateEnableSubfolders.isVisible = false
        }
        return isDue
    }

    private fun inflateNotice(): ViewBrowseDriveScopeNoticeBinding =
        ViewBrowseDriveScopeNoticeBinding.bind(binding.stubDriveScopeNotice.inflate()).apply {
            btnDriveScopeCreateFolder.setOnClickListener {
                openFolderPicker()
                viewModel.acknowledgeDriveScopeNotice()
            }
            btnDriveScopeDismiss.setOnClickListener { viewModel.acknowledgeDriveScopeNotice() }
        }

    /** The picker opens in the account of the unreadable resource, so the new folder lands beside its files. */
    private fun openFolderPicker() {
        val intent = Intent(activity, GoogleDriveFolderPickerActivity::class.java)
        viewModel.state.value.resource?.credentialsId?.let { account ->
            intent.putExtra(GoogleDriveFolderPickerActivity.EXTRA_ACCOUNT_EMAIL, account)
        }
        activity.startActivity(intent)
    }
}
