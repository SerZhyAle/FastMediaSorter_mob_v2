package com.sza.fastmediasorter.domain.usecase

import android.content.Context
import android.hardware.camera2.CameraMetadata
import android.util.Range
import android.util.Size
import android.util.SizeF
import androidx.annotation.StringRes
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.systeminfo.CameraActiveArrayText
import com.sza.fastmediasorter.core.systeminfo.SystemInfoGroup
import com.sza.fastmediasorter.core.systeminfo.SystemInfoSection
import com.sza.fastmediasorter.data.capture.CameraHardwareDataSource
import com.sza.fastmediasorter.domain.model.CameraHardwareEntry
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject

/**
 * Renders the device's camera tree as one System info section.
 *
 * Labels, words and units are localized (the screen is read by the user). Platform identifiers
 * (hardware level, OIS/EIS, RAW) stay raw so two pasted reports remain comparable.
 */
class GatherCameraDiagnosticsUseCase @Inject constructor(
    @ApplicationContext private val context: Context,
    private val cameraHardware: CameraHardwareDataSource,
) {

    operator fun invoke(): SystemInfoSection = SystemInfoSection(
        title = context.getString(R.string.sysinfo_section_cameras),
        fields = cameraHardware.read().entries.flatMap(::fieldsOf),
        group = SystemInfoGroup.CAMERAS,
    )

    private fun fieldsOf(entry: CameraHardwareEntry): List<Pair<String, String>> {
        val id = entry.logicalParentId?.let { "$it/${entry.cameraId}" } ?: entry.cameraId
        val fields = mutableListOf<Pair<String, String>>()
        fields += label(id, R.string.sysinfo_field_camera_id) to entry.cameraId
        fields += label(id, R.string.sysinfo_field_camera_facing) to facingText(entry.lensFacing)
        entry.logicalParentId?.let {
            fields += label(id, R.string.sysinfo_field_camera_physical_of) to it
        }
        fields += label(id, R.string.sysinfo_field_camera_focal) to focalText(entry.focalLengthsMm)
        // Sensor size feeds the FOV-normalized equivalent multiplier (S1261); an unknown here means
        // the calculator's FOV path is unavailable on this device, which the report must show.
        fields += label(id, R.string.sysinfo_field_camera_sensor) to sensorText(entry.sensorSizeMm)
        // S1988: the frame CameraX computes its crop against. A sub-lens reporting a different active
        // array than its logical parent is what separates a wrong crop from a HAL that simply shows
        // one field and saves another.
        entry.activeArrayPx?.let {
            fields += label(id, R.string.sysinfo_field_camera_active_array) to
                CameraActiveArrayText.format(it.left, it.top, it.right, it.bottom)
        }
        fields += label(id, R.string.sysinfo_field_camera_zoom_range) to zoomText(entry.zoomRange)
        fields += label(id, R.string.sysinfo_field_camera_focus_distance) to
            focusText(entry.minFocusDistanceDiopters)
        fields += label(id, R.string.sysinfo_field_camera_max_photo) to sizeText(entry.maxJpegSize)
        entry.maxHighResolutionJpegSize?.let {
            fields += label(id, R.string.sysinfo_field_camera_max_photo_high_res) to sizeText(it)
        }
        entry.hardwareLevel?.let {
            fields += label(id, R.string.sysinfo_field_camera_hw_level) to hardwareLevelText(it)
        }
        if (entry.apertures.isNotEmpty()) {
            fields += label(id, R.string.sysinfo_field_camera_apertures) to
                entry.apertures.joinToString("; ") { String.format(Locale.getDefault(), "f/%.2f", it) }
        }
        entry.flashAvailable?.let {
            fields += label(id, R.string.sysinfo_field_camera_flash) to yesNo(it)
        }
        if (entry.opticalStabilization != null || entry.videoStabilization != null) {
            fields += label(id, R.string.sysinfo_field_camera_stabilization) to
                stabilizationText(entry.opticalStabilization == true, entry.videoStabilization == true)
        }
        entry.maxVideoSize?.let { videoSize ->
            val fpsSuffix = entry.maxVideoFps?.let { " @ ${it}fps" }.orEmpty()
            fields += label(id, R.string.sysinfo_field_camera_max_video) to
                "${videoSize.width}x${videoSize.height}$fpsSuffix"
        }
        if (entry.supportsRaw != null || entry.supportsTenBitDynamicRange != null) {
            fields += label(id, R.string.sysinfo_field_camera_capabilities) to
                capabilitiesText(entry.supportsRaw == true, entry.supportsTenBitDynamicRange == true)
        }
        return fields
    }

    private fun hardwareLevelText(level: Int): String = when (level) {
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        else -> unknown()
    }

    private fun stabilizationText(ois: Boolean, eis: Boolean): String = when {
        ois && eis -> "OIS + EIS"
        ois -> "OIS"
        eis -> "EIS"
        else -> context.getString(R.string.sysinfo_value_none)
    }

    private fun capabilitiesText(raw: Boolean, tenBit: Boolean): String =
        "RAW: ${yesNo(raw)}, 10-bit: ${yesNo(tenBit)}"

    private fun yesNo(value: Boolean): String =
        context.getString(if (value) R.string.sysinfo_value_yes else R.string.sysinfo_value_no)

    private fun unknown(): String = context.getString(R.string.sysinfo_value_unknown)

    private fun label(id: String, @StringRes res: Int): String = "[$id] ${context.getString(res)}"

    private fun facingText(facing: Int?): String = when (facing) {
        CameraMetadata.LENS_FACING_BACK -> context.getString(R.string.sysinfo_camera_facing_back)
        CameraMetadata.LENS_FACING_FRONT -> context.getString(R.string.sysinfo_camera_facing_front)
        CameraMetadata.LENS_FACING_EXTERNAL -> context.getString(R.string.sysinfo_camera_facing_external)
        else -> unknown()
    }

    private fun focalText(focalLengths: List<Float>): String =
        if (focalLengths.isEmpty()) {
            unknown()
        } else {
            focalLengths.joinToString("; ") {
                context.getString(R.string.sysinfo_unit_millimetres, String.format(Locale.getDefault(), "%.2f", it))
            }
        }

    private fun zoomText(range: Range<Float>?): String =
        range?.let { String.format(Locale.getDefault(), "%.2f - %.2f", it.lower, it.upper) } ?: unknown()

    private fun focusText(diopters: Float?): String = when {
        diopters == null -> unknown()
        diopters <= 0f -> context.getString(R.string.sysinfo_camera_fixed_focus)
        else -> context.getString(
            R.string.sysinfo_camera_focus_distance_value,
            String.format(Locale.getDefault(), "%.1f", diopters),
            String.format(Locale.getDefault(), "%.0f", CM_PER_METRE / diopters),
        )
    }

    private fun sensorText(size: SizeF?): String = size?.let {
        context.getString(
            R.string.sysinfo_unit_millimetres,
            String.format(Locale.getDefault(), "%.1fx%.1f", it.width, it.height),
        )
    } ?: unknown()

    private fun sizeText(size: Size?): String = size?.let {
        val megapixels = it.width.toLong() * it.height.toLong() / MEGAPIXEL
        val rounded = String.format(Locale.getDefault(), "%.1f", megapixels)
        "${it.width}x${it.height} (${context.getString(R.string.sysinfo_unit_megapixels, rounded)})"
    } ?: unknown()

    private companion object {
        const val CM_PER_METRE = 100f
        const val MEGAPIXEL = 1_000_000f
    }
}
