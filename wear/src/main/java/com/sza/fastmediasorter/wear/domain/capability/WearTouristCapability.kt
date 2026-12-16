package com.sza.fastmediasorter.wear.domain.capability

/**
 * FMSAND-5669: whether this build offers the Tourist program - the same pair the Apps catalog asks for,
 * because the dashboard reports activity as well as the device and the store policy files its route under
 * health (S4147). One answer for the launch resolver and the hiking face slots, so the two cannot disagree.
 */
fun WearRestrictedCapabilities.offersTouristProgram(): Boolean = offersHealthFeatures && offersDeviceDiagnostics
