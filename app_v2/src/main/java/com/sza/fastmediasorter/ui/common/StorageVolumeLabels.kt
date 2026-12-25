package com.sza.fastmediasorter.ui.common

import android.content.Context
import android.content.res.Resources
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.StorageVolumeInfo
import java.util.Locale

/**
 * Render-time localization for storage volume descriptions.
 *
 * Android's `StorageVolume.getDescription(Context)` ignores the passed `Context` and returns
 * `mDescription` in the OS system locale. Resolving primary and generic removable labels here
 * keeps `@Singleton` `PlatformStorageVolumeSource` free of UI-locale state and survives live
 * in-app language switches.
 */
object StorageVolumeLabels {

    private val GENERIC_SD_CARD_NAMES = setOf("sd card")
    private val GENERIC_USB_DRIVE_NAMES = setOf("usb drive", "usb storage")

    internal enum class GenericVolumeKind {
        PRIMARY,
        SD_CARD,
        USB_DRIVE,
        REMOVABLE_FALLBACK,
    }

    fun resolve(context: Context, volume: StorageVolumeInfo): String =
        resolve(
            context = context,
            volumeId = volume.id,
            rawDisplayName = volume.displayName,
            isRemovable = volume.isRemovable,
        )

    fun resolve(
        context: Context,
        volumeId: String?,
        rawDisplayName: String?,
        isRemovable: Boolean = false,
    ): String {
        val trimmed = rawDisplayName?.trim().orEmpty()
        val kind = classifyGeneric(
            volumeId = volumeId,
            rawDisplayName = trimmed,
            isRemovable = isRemovable,
            osSdCardLabel = systemString("storage_sd_card"),
            osUsbDriveLabels = listOfNotNull(
                systemString("storage_usb_drive"),
                systemString("storage_usb"),
            ),
        )
        return when (kind) {
            GenericVolumeKind.PRIMARY -> context.getString(R.string.filler_volume_internal)
            GenericVolumeKind.SD_CARD -> context.getString(R.string.storage_volume_sd_card)
            GenericVolumeKind.USB_DRIVE -> context.getString(R.string.storage_volume_usb_drive)
            GenericVolumeKind.REMOVABLE_FALLBACK -> context.getString(R.string.storage_volume_removable)
            null -> trimmed.ifEmpty { volumeId.orEmpty() }
        }
    }

    /**
     * Pure classification seam for JVM tests: maps primary or generic OS-locale removable labels
     * to a [GenericVolumeKind], returning null when [rawDisplayName] is a custom volume label
     * that must be preserved verbatim.
     */
    internal fun classifyGeneric(
        volumeId: String?,
        rawDisplayName: String?,
        isRemovable: Boolean = false,
        osSdCardLabel: String? = null,
        osUsbDriveLabels: Collection<String> = emptyList(),
    ): GenericVolumeKind? {
        val trimmed = rawDisplayName?.trim().orEmpty()
        val lowered = trimmed.lowercase(Locale.ROOT)
        return when {
            volumeId.equals(StorageVolumeInfo.PRIMARY_VOLUME_ID, ignoreCase = true) ->
                GenericVolumeKind.PRIMARY
            trimmed.isEmpty() ->
                if (isRemovable) GenericVolumeKind.REMOVABLE_FALLBACK else null
            lowered in GENERIC_SD_CARD_NAMES ||
                (!osSdCardLabel.isNullOrBlank() && trimmed.equals(osSdCardLabel.trim(), ignoreCase = true)) ->
                GenericVolumeKind.SD_CARD
            lowered in GENERIC_USB_DRIVE_NAMES ||
                osUsbDriveLabels.any { it.isNotBlank() && trimmed.equals(it.trim(), ignoreCase = true) } ->
                GenericVolumeKind.USB_DRIVE
            else -> null
        }
    }

    @Suppress("DiscouragedApi")
    private fun systemString(name: String): String? =
        try {
            val system = Resources.getSystem()
            val resId = system.getIdentifier(name, "string", "android")
            if (resId != 0) system.getString(resId) else null
        } catch (_: Resources.NotFoundException) {
            null
        }
}
