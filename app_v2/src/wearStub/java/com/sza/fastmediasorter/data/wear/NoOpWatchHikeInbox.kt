package com.sza.fastmediasorter.data.wear

import com.sza.fastmediasorter.domain.tourist.WatchHikeInbox
import javax.inject.Inject

/** FMSAND-5666: a build without the Wear companion has no watch to receive hikes from. */
class NoOpWatchHikeInbox @Inject constructor() : WatchHikeInbox {

    override suspend fun pull() = Unit
}
