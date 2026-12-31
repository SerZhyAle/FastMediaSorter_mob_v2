package com.sza.fastmediasorter.identity

import com.sza.fastmediasorter.domain.identity.GoogleScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FullGoogleDriveScopePolicyTest {

    private val policy = FullGoogleDriveScopePolicy()

    @Test
    fun `signInScopes contains full Drive scopes and identity without DRIVE_FILE`() {
        val expected = setOf(
            GoogleScope.DRIVE,
            GoogleScope.DRIVE_READONLY,
            GoogleScope.DRIVE_APPDATA,
            GoogleScope.EMAIL,
            GoogleScope.PROFILE,
            GoogleScope.OPENID,
        )
        assertEquals(expected, policy.signInScopes)
        assertFalse(GoogleScope.DRIVE_FILE in policy.signInScopes)
    }

    @Test
    fun `api, thumbnail, and consent grant scopes preserve full Drive access`() {
        assertEquals(setOf(GoogleScope.DRIVE, GoogleScope.DRIVE_READONLY), policy.driveApiScopes)
        assertEquals(setOf(GoogleScope.DRIVE_READONLY), policy.thumbnailScopes)
        assertEquals(
            setOf(GoogleScope.DRIVE, GoogleScope.DRIVE_READONLY, GoogleScope.DRIVE_APPDATA),
            policy.driveConsentGrantScopes,
        )
        assertTrue(policy.supportsArbitraryFolderBrowse)
    }

    @Test
    fun `hasDriveAccess accepts DRIVE or DRIVE_READONLY and rejects DRIVE_FILE or DRIVE_APPDATA`() {
        assertTrue(policy.hasDriveAccess(setOf(GoogleScope.DRIVE)))
        assertTrue(policy.hasDriveAccess(setOf(GoogleScope.DRIVE_READONLY)))
        assertFalse(policy.hasDriveAccess(setOf(GoogleScope.DRIVE_FILE)))
        assertFalse(policy.hasDriveAccess(setOf(GoogleScope.DRIVE_APPDATA)))
    }
}
