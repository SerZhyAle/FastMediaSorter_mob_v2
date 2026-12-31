package com.sza.fastmediasorter.ui.browse.managers

import android.content.Context
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ActivityBrowseBinding
import com.sza.fastmediasorter.databinding.ViewBrowseUnreachableBannerBinding
import com.sza.fastmediasorter.ui.browse.BrowseUnreachableState

/**
 * Renders the persistent unreachable-folder banner above the Browse file list via a lazy [ViewStub]:
 * - Expanded red alert stays on screen until the user closes it or refreshes again.
 * - Optional Google Drive recovery advice renders in a separate block only when Drive can help.
 * - Closing the alert collapses it into a quiet stale-list strip with a Retry button.
 */
class BrowseUnreachableBannerManager(
    private val context: Context,
    private val binding: ActivityBrowseBinding,
    private val onRetry: () -> Unit,
    private val onDismissAlert: () -> Unit,
    private val onExpandAlert: () -> Unit,
    private val onDriveSignIn: () -> Unit,
) {

    private var banner: ViewBrowseUnreachableBannerBinding? = null

    fun render(unreachableState: BrowseUnreachableState?, hasVisibleList: Boolean) {
        val shouldShow = unreachableState != null && hasVisibleList
        binding.containerUnreachableBanner.isVisible = shouldShow
        if (!shouldShow) {
            banner?.root?.isVisible = false
            return
        }

        val shown = banner ?: inflateBanner().also { banner = it }
        shown.root.isVisible = true

        val showAlert = !unreachableState.alertDismissed
        shown.layoutUnreachableAlert.isVisible = showAlert
        shown.layoutStaleListStrip.isVisible = !showAlert

        if (showAlert) {
            shown.tvUnreachableAlertMessage.text = unreachableState.message
            val driveAdvice = unreachableState.driveRecoveryAdvice
            shown.layoutUnreachableDriveAdvice.isVisible = !driveAdvice.isNullOrBlank()
            if (!driveAdvice.isNullOrBlank()) {
                shown.tvUnreachableDriveAdvice.text = driveAdvice
            }
        } else {
            val staleRes = if (unreachableState.isPcCompanion) {
                R.string.browse_unreachable_stale_pc
            } else {
                R.string.browse_unreachable_stale_folder
            }
            shown.tvStaleListNotice.text = context.getString(staleRes)
        }
    }

    private fun inflateBanner(): ViewBrowseUnreachableBannerBinding =
        ViewBrowseUnreachableBannerBinding.bind(binding.stubUnreachableBanner.inflate()).apply {
            btnUnreachableAlertRetry.setOnClickListener { onRetry() }
            btnUnreachableAlertClose.setOnClickListener { onDismissAlert() }
            btnUnreachableDriveSignIn.setOnClickListener { onDriveSignIn() }
            tvStaleListNotice.setOnClickListener { onExpandAlert() }
            btnStaleListRetry.setOnClickListener { onRetry() }
        }
}
