package com.sza.fastmediasorter.identity

import com.sza.fastmediasorter.domain.identity.GoogleDriveScopePolicy
import com.sza.fastmediasorter.domain.identity.GoogleScope
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Play-flavor (`standard`, `photos`, `legacy`, `xr`) and no-cloud (`lite`, `foss`) Google Drive
 * scope policy restricted to non-sensitive `drive.file` + `drive.appdata` to avoid CASA AL1 (FMSAND-0639).
 */
@Singleton
class DriveFileGoogleDriveScopePolicy @Inject constructor() : GoogleDriveScopePolicy {
    override val signInScopes: Set<GoogleScope> = setOf(
        GoogleScope.DRIVE_FILE,
        GoogleScope.DRIVE_APPDATA,
        GoogleScope.EMAIL,
        GoogleScope.PROFILE,
        GoogleScope.OPENID,
    )

    override val driveApiScopes: Set<GoogleScope> = setOf(GoogleScope.DRIVE_FILE)

    override val thumbnailScopes: Set<GoogleScope> = setOf(GoogleScope.DRIVE_FILE)

    override val driveConsentGrantScopes: Set<GoogleScope> = setOf(
        GoogleScope.DRIVE_FILE,
        GoogleScope.DRIVE_APPDATA,
    )

    override val requiredDriveConsentScopes: Set<GoogleScope> = setOf(GoogleScope.DRIVE_FILE)

    override val supportsArbitraryFolderBrowse: Boolean = false
}
