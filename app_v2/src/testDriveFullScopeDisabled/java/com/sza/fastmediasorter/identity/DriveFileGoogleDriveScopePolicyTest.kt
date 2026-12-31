package com.sza.fastmediasorter.identity

import com.sza.fastmediasorter.domain.identity.GoogleScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DriveFileGoogleDriveScopePolicyTest {

    private val policy = DriveFileGoogleDriveScopePolicy()

    @Test
    fun `no scope set ever contains restricted DRIVE or DRIVE_READONLY scopes`() {
        val allSets = listOf(
            policy.signInScopes,
            policy.driveApiScopes,
            policy.thumbnailScopes,
            policy.driveConsentGrantScopes,
            policy.requiredDriveConsentScopes,
        )
        allSets.forEach { scopes ->
            assertFalse(GoogleScope.DRIVE in scopes)
            assertFalse(GoogleScope.DRIVE_READONLY in scopes)
        }
    }

    @Test
    fun `scope sets expose DRIVE_FILE and disable arbitrary folder browsing`() {
        assertEquals(
            setOf(
                GoogleScope.DRIVE_FILE,
                GoogleScope.DRIVE_APPDATA,
                GoogleScope.EMAIL,
                GoogleScope.PROFILE,
                GoogleScope.OPENID,
            ),
            policy.signInScopes,
        )
        assertEquals(setOf(GoogleScope.DRIVE_FILE), policy.driveApiScopes)
        assertEquals(setOf(GoogleScope.DRIVE_FILE), policy.thumbnailScopes)
        assertEquals(setOf(GoogleScope.DRIVE_FILE, GoogleScope.DRIVE_APPDATA), policy.driveConsentGrantScopes)
        assertFalse(policy.supportsArbitraryFolderBrowse)
    }

    @Test
    fun `hasDriveAccess accepts only DRIVE_FILE`() {
        assertTrue(policy.hasDriveAccess(setOf(GoogleScope.DRIVE_FILE)))
        assertFalse(policy.hasDriveAccess(setOf(GoogleScope.DRIVE_APPDATA)))
        assertFalse(policy.hasDriveAccess(setOf(GoogleScope.DRIVE)))
        assertFalse(policy.hasDriveAccess(setOf(GoogleScope.DRIVE_READONLY)))
    }
}
