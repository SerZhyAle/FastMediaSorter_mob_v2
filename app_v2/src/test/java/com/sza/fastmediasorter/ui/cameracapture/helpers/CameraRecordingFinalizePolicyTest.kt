package com.sza.fastmediasorter.ui.cameracapture.helpers

import androidx.camera.video.VideoRecordEvent
import com.sza.fastmediasorter.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * S4995: unit coverage for CameraX video finalize error message mapping and unusable output cleanup.
 */
class CameraRecordingFinalizePolicyTest {

    @Test
    fun `errorMessageRes maps no valid data to specific string`() {
        assertEquals(
            R.string.camera_capture_error_video_no_data,
            CameraRecordingFinalizePolicy.errorMessageRes(VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA),
        )
    }

    @Test
    fun `errorMessageRes maps insufficient storage to specific string`() {
        assertEquals(
            R.string.camera_capture_error_video_storage,
            CameraRecordingFinalizePolicy.errorMessageRes(VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE),
        )
    }

    @Test
    fun `errorMessageRes maps other finalize errors to generic video failed string`() {
        val genericErrors = listOf(
            VideoRecordEvent.Finalize.ERROR_ENCODING_FAILED,
            VideoRecordEvent.Finalize.ERROR_RECORDER_ERROR,
            VideoRecordEvent.Finalize.ERROR_UNKNOWN,
            VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE,
        )
        for (error in genericErrors) {
            assertEquals(
                "Unexpected message for finalize error $error",
                R.string.camera_capture_error_video_failed,
                CameraRecordingFinalizePolicy.errorMessageRes(error),
            )
        }
    }

    @Test
    fun `shouldDeleteOutputFile deletes no valid data even when file is non-empty`() {
        assertTrue(
            CameraRecordingFinalizePolicy.shouldDeleteOutputFile(
                error = VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA,
                fileExists = true,
                fileLength = 1024L,
            ),
        )
    }

    @Test
    fun `shouldDeleteOutputFile deletes missing or zero-length outputs`() {
        assertTrue(
            CameraRecordingFinalizePolicy.shouldDeleteOutputFile(
                error = VideoRecordEvent.Finalize.ERROR_UNKNOWN,
                fileExists = false,
                fileLength = 0L,
            ),
        )
        assertTrue(
            CameraRecordingFinalizePolicy.shouldDeleteOutputFile(
                error = VideoRecordEvent.Finalize.ERROR_ENCODING_FAILED,
                fileExists = true,
                fileLength = 0L,
            ),
        )
    }

    @Test
    fun `shouldDeleteOutputFile keeps non-empty truncated-usable outputs`() {
        val usableErrors = listOf(
            VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED,
            VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED,
            VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE,
        )
        for (error in usableErrors) {
            assertFalse(
                "Non-empty file must be kept for error $error",
                CameraRecordingFinalizePolicy.shouldDeleteOutputFile(
                    error = error,
                    fileExists = true,
                    fileLength = 2048L,
                ),
            )
        }
    }
}
