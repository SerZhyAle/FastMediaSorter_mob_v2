package com.sza.fastmediasorter.ui.player.helpers

import android.content.Intent
import com.sza.fastmediasorter.core.cache.MediaFilesCacheManager
import com.sza.fastmediasorter.ui.compare.PhotoCompareActivity
import com.sza.fastmediasorter.ui.player.PlayerActivity

/** Drops the photos the compare screen deleted or moved away and shows the one the user kept. */
internal fun PlayerActivity.applyCompareResult(data: Intent?) {
    val removed = data?.getStringArrayListExtra(PhotoCompareActivity.EXTRA_RESULT_REMOVED_PATHS).orEmpty()
    val resourceId = viewModel.state.value.resource?.id
    removed.forEach { path ->
        // The resume that follows reloads the list from this cache, which would bring the photo back.
        if (resourceId != null) MediaFilesCacheManager.removeFile(resourceId, path)
        viewModel.removeDeletedFile(path)
    }
    val winnerPath = data?.getStringExtra(PhotoCompareActivity.EXTRA_RESULT_WINNER_PATH)
    val state = viewModel.state.value
    val winnerIndex = state.files.indexOfFirst { it.path == winnerPath }
    if (winnerIndex >= 0 && winnerIndex != state.currentIndex) {
        viewModel.jumpToIndex(winnerIndex, manual = true)
    }
}
