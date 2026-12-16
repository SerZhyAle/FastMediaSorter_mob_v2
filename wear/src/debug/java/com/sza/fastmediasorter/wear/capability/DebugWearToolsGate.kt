package com.sza.fastmediasorter.wear.capability

import com.sza.fastmediasorter.wear.domain.capability.WearDebugToolsGate
import javax.inject.Inject

/** FMSAND-5642: enables debug-only watch sub-programs in debug builds. */
class DebugWearToolsGate @Inject constructor() : WearDebugToolsGate {
    override val offersTicketComposer: Boolean = true
}
