package com.sza.fastmediasorter.wear.complication

import com.sza.fastmediasorter.wear.domain.tourist.WearHikingReadingsRefresher
import javax.inject.Inject

/**
 * FMSAND-5669: the store edition has no hiking source, and its face slots draw nothing for a hiking choice
 * because Tourist is withheld, so there is nothing to redraw.
 */
class WithheldHikingReadingsRefresher @Inject constructor() : WearHikingReadingsRefresher {
    override fun requestRefresh() = Unit
}
