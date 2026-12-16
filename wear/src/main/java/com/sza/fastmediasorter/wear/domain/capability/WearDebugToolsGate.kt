package com.sza.fastmediasorter.wear.domain.capability

/**
 * FMSAND-5642: build-type gate for debug-only watch tools (true in debug, false in release).
 */
interface WearDebugToolsGate {

    val offersTicketComposer: Boolean

    companion object {
        val Disabled: WearDebugToolsGate = object : WearDebugToolsGate {
            override val offersTicketComposer: Boolean = false
        }

        val Enabled: WearDebugToolsGate = object : WearDebugToolsGate {
            override val offersTicketComposer: Boolean = true
        }
    }
}
