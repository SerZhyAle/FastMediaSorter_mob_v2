package com.sza.fastmediasorter.domain.identity

/**
 * Flavor-isolated contract defining which Google Drive OAuth scopes this build requests.
 *
 * Play-distributed flavors bind the non-sensitive `drive.file` policy (`src/driveFullScopeDisabled`),
 * avoiding annual ADA-CASA AL1 verification; sideload flavors (`noLegal`, `vr`) bind full Drive
 * access (`src/driveFullScope`). Callers in `src/main` must read scopes exclusively through this
 * interface rather than branching on flavor flags (Rule 14).
 */
interface GoogleDriveScopePolicy {
    /** Complete OAuth scope set requested during interactive Google Drive sign-in (GMS and browser). */
    val signInScopes: Set<GoogleScope>

    /** Drive scopes requested when minting an access token for file/folder API operations. */
    val driveApiScopes: Set<GoogleScope>

    /** Drive scopes requested when minting an access token for Drive thumbnail loading. */
    val thumbnailScopes: Set<GoogleScope>

    /** Non-identity Drive scopes requested when granting Drive access on top of an already-bound account. */
    val driveConsentGrantScopes: Set<GoogleScope>

    /** Minimum Drive scope set of which at least one must be granted for Drive sign-in to succeed. */
    val requiredDriveConsentScopes: Set<GoogleScope>

    /** True when the granted scope permits listing arbitrary user-created folders on Google Drive. */
    val supportsArbitraryFolderBrowse: Boolean

    /** Returns true when [grantedScopes] includes at least one scope required for Drive access. */
    fun hasDriveAccess(grantedScopes: Set<GoogleScope>): Boolean =
        requiredDriveConsentScopes.any { it in grantedScopes }
}
