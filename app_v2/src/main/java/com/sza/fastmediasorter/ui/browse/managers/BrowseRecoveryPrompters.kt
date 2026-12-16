package com.sza.fastmediasorter.ui.browse.managers

import com.sza.fastmediasorter.ui.dialog.HostKeyRepinPrompter
import com.sza.fastmediasorter.ui.dialog.ResourcePinReprompter
import javax.inject.Inject

/**
 * Bundles interactive recovery prompters for Browse error surfaces so [BrowseHostFactory],
 * [BrowseDomainServices], and [BrowseErrorDisplayManager] stay within the detekt parameter ceiling.
 */
class BrowseRecoveryPrompters @Inject constructor(
    val hostKey: HostKeyRepinPrompter,
    val resourcePin: ResourcePinReprompter,
)
