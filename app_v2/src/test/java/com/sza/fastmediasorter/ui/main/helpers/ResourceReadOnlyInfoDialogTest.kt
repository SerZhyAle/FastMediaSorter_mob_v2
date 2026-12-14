package com.sza.fastmediasorter.ui.main.helpers

import android.graphics.Color
import com.sza.fastmediasorter.domain.model.ResourceProfile
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.testing.createMediaResource
import com.sza.fastmediasorter.ui.main.ResourceAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// destinationBadgeTextColor goes through ColorUtils, which reads android.graphics.Color.alpha; on the
// plain JVM stub that returns 0 and every background looks translucent.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ResourceReadOnlyInfoDialogTest {

    @Test
    fun `local resource without required all-files access classifies as GRANT_ALL_FILES_ACCESS`() {
        val resource = createMediaResource(
            type = ResourceType.LOCAL,
            path = "/storage/emulated/0",
            allFiles = true,
            profile = ResourceProfile.ALL_FILES,
            isWritable = false,
        )

        val reason = ResourceReadOnlyInfoDialog.classifyReason(
            resource = resource,
            requiresAllFilesAccess = true,
            isAllFilesAccessHeld = false,
            isDirectFileAccessUnobtainable = false,
            isReconnectCandidate = false,
        )

        assertEquals(ReadOnlyReason.GRANT_ALL_FILES_ACCESS, reason)
    }

    @Test
    fun `predefined All Files resource with unobtainable direct access classifies as ALL_FILES_SCOPED_ROOT`() {
        val resource = createMediaResource(
            type = ResourceType.LOCAL,
            path = "/storage/emulated/0",
            allFiles = true,
            profile = ResourceProfile.ALL_FILES,
            isWritable = false,
        )

        val reason = ResourceReadOnlyInfoDialog.classifyReason(
            resource = resource,
            requiresAllFilesAccess = false,
            isAllFilesAccessHeld = false,
            isDirectFileAccessUnobtainable = true,
            isReconnectCandidate = true,
        )

        assertEquals(ReadOnlyReason.ALL_FILES_SCOPED_ROOT, reason)
    }

    @Test
    fun `direct local folder eligible for reconnect classifies as RECONNECT_FOLDER`() {
        val resource = createMediaResource(
            type = ResourceType.LOCAL,
            path = "/storage/emulated/0/Documents",
            allFiles = false,
            isWritable = false,
        )

        val reason = ResourceReadOnlyInfoDialog.classifyReason(
            resource = resource,
            requiresAllFilesAccess = false,
            isAllFilesAccessHeld = false,
            isDirectFileAccessUnobtainable = true,
            isReconnectCandidate = true,
        )

        assertEquals(ReadOnlyReason.RECONNECT_FOLDER, reason)
    }

    @Test
    fun `network read-only resource classifies as GENERIC_READ_ONLY`() {
        val resource = createMediaResource(
            type = ResourceType.SMB,
            path = "smb://192.168.1.10/media",
            isWritable = false,
        )

        val reason = ResourceReadOnlyInfoDialog.classifyReason(
            resource = resource,
            requiresAllFilesAccess = true,
            isAllFilesAccessHeld = false,
            isDirectFileAccessUnobtainable = false,
            isReconnectCandidate = false,
        )

        assertEquals(ReadOnlyReason.GENERIC_READ_ONLY, reason)
    }

    @Test
    fun `destinationBadgeTextColor picks dark text for yellow and white for dark colors`() {
        val yellow = 0xFFFFEB3B.toInt()
        val pink = 0xFFE91E63.toInt()
        val deepPurple = 0xFF673AB7.toInt()
        val zeroAlphaYellow = 0x00FFEB3B

        assertNotEquals(Color.WHITE, ResourceAdapter.destinationBadgeTextColor(yellow))
        assertEquals(Color.WHITE, ResourceAdapter.destinationBadgeTextColor(pink))
        assertEquals(Color.WHITE, ResourceAdapter.destinationBadgeTextColor(deepPurple))
        assertNotEquals(Color.WHITE, ResourceAdapter.destinationBadgeTextColor(zeroAlphaYellow))
    }

    @Test
    fun `shouldShowReadOnlyLock hides lock for writable SFTP even when isWritable is false`() {
        val resource = createMediaResource(
            type = ResourceType.SFTP,
            path = "sftp://192.168.1.10:2222/Photos",
            isWritable = false,
            isReadOnly = false,
        )
        assertFalse(ResourceAdapter.shouldShowReadOnlyLock(resource))
    }

    @Test
    fun `shouldShowReadOnlyLock shows lock for SFTP when isReadOnly is true`() {
        val resource = createMediaResource(
            type = ResourceType.SFTP,
            path = "sftp://192.168.1.10:2222/Photos",
            isWritable = true,
            isReadOnly = true,
        )
        assertTrue(ResourceAdapter.shouldShowReadOnlyLock(resource))
    }

    @Test
    fun `shouldShowReadOnlyLock shows lock for non-writable LOCAL resource`() {
        val resource = createMediaResource(
            type = ResourceType.LOCAL,
            path = "/storage/emulated/0/Photos",
            isWritable = false,
            isReadOnly = false,
        )
        assertTrue(ResourceAdapter.shouldShowReadOnlyLock(resource))
    }
}
