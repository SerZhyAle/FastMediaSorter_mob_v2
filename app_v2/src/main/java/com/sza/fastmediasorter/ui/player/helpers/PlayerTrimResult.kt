package com.sza.fastmediasorter.ui.player.helpers

import android.content.Intent
import com.sza.fastmediasorter.core.cache.MediaFilesCacheManager
import com.sza.fastmediasorter.ui.player.PlayerActivity
import com.sza.fastmediasorter.ui.trim.ClipTrimActivity

/** Shows the saved clip in place of an original the trim moved away, which would be reported as not found. */
internal fun PlayerActivity.showTrimmedClip(data: Intent?) {
    val original = data?.getStringExtra(ClipTrimActivity.EXTRA_RESULT_ORIGINAL_PATH) ?: return
    val saved = data.getStringExtra(ClipTrimActivity.EXTRA_RESULT_REPLACEMENT_PATH) ?: return
    viewModel.state.value.resource?.let { MediaFilesCacheManager.removeFile(it.id, original) }
    // The list now says what the disk says; a reload from the cache would bring the original back.
    lifecycleManager.skipNextResumeReload()
    if (viewModel.updateRenamedFilePath(original, saved)) {
        viewModel.refreshCurrentFileInfo()
    } else {
        viewModel.reloadAfterRename()
    }
}
