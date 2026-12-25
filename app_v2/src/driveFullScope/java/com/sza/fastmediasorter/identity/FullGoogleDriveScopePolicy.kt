package com.sza.fastmediasorter.identity

import com.sza.fastmediasorter.domain.identity.GoogleDriveScopePolicy
import com.sza.fastmediasorter.domain.identity.GoogleScope
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Sideload-flavor (`noLegal`, `vr`) Google Drive scope policy retaining full Drive access
 * against a dedicated unverified Google Cloud project (FMSAND-0639).
 */
@Singleton
class FullGoogleDriveScopePolicy @Inject constructor() : GoogleDriveScopePolicy {
    override val signInScopes: Set<GoogleScope> = setOf(
        GoogleScope.DRIVE,
        GoogleScope.DRIVE_READONLY,
        GoogleScope.DRIVE_APPDATA,
        GoogleScope.EMAIL,
        GoogleScope.PROFILE,
        GoogleScope.OPENID,
    )

    override val driveApiScopes: Set<GoogleScope> = setOf(
        GoogleScope.DRIVE,
        GoogleScope.DRIVE_READONLY,
    )

    override val thumbnailScopes: Set<GoogleScope> = setOf(GoogleScope.DRIVE_READONLY)

    override val driveConsentGrantScopes: Set<GoogleScope> = setOf(
        GoogleScope.DRIVE,
        GoogleScope.DRIVE_READONLY,
        GoogleScope.DRIVE_APPDATA,
    )

    override val requiredDriveConsentScopes: Set<GoogleScope> = setOf(
        GoogleScope.DRIVE,
        GoogleScope.DRIVE_READONLY,
    )

    override val supportsArbitraryFolderBrowse: Boolean = true
}
