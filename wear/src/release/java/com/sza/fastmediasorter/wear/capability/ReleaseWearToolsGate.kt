package com.sza.fastmediasorter.wear.capability

import com.sza.fastmediasorter.wear.domain.capability.WearDebugToolsGate
import javax.inject.Inject

/** FMSAND-5642: withholds debug-only watch sub-programs from release builds. */
class ReleaseWearToolsGate @Inject constructor() : WearDebugToolsGate {
    override val offersTicketComposer: Boolean = false
}
