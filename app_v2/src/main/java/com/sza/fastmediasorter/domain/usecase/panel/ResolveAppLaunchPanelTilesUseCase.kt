package com.sza.fastmediasorter.domain.usecase.panel

import android.content.Context
import androidx.annotation.ColorRes
import androidx.core.content.ContextCompat
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.panel.IconHueCatalog
import com.sza.fastmediasorter.core.panel.InternalRouteCatalog
import com.sza.fastmediasorter.core.panel.OsShortcutCatalog
import com.sza.fastmediasorter.core.panel.ResourceTypeIconMap
import com.sza.fastmediasorter.core.panel.SubProgramAccentCatalog
import com.sza.fastmediasorter.domain.icon.ResourceIconProvider
import com.sza.fastmediasorter.domain.model.APP_LAUNCH_PANEL_SLOT_COUNT
import com.sza.fastmediasorter.domain.model.AppLaunchPanelTile
import com.sza.fastmediasorter.domain.model.AppLaunchPanelTileType
import com.sza.fastmediasorter.domain.model.AppLaunchPanelTileUi
import com.sza.fastmediasorter.domain.model.panel.AppLaunchPanelRouteTarget
import com.sza.fastmediasorter.domain.radio.RadioControlContract
import com.sza.fastmediasorter.domain.radio.RadioKind
import com.sza.fastmediasorter.domain.repository.AppLaunchPanelRepository
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.util.VirtualPathUtils
import com.sza.fastmediasorter.util.getApplicationInfoCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import javax.inject.Inject

/**
 * Maps the stored tile list into a fixed 15-cell render list, resolving label/icon/availability on
 * IO. Unavailable targets (uninstalled app, deleted resource, unresolvable OS intent, feature absent
 * from the build) render as empty slots (soft degrade, strategic S0623 §6.3 / S0663 §5.1.B).
 */
class ResolveAppLaunchPanelTilesUseCase @Inject constructor(
    private val repository: AppLaunchPanelRepository,
    private val resourceRepository: ResourceRepository,
    private val resolveRouteAvailability: ResolvePanelRouteAvailabilityUseCase,
    private val radioControl: RadioControlContract,
    private val resourceIconProvider: ResourceIconProvider,
    @ApplicationContext private val context: Context,
) {
    /**
     * S4828: combined with the settings-driven availability, not only the tile table, because the
     * picker reads the same availability live - a panel redrawn only on tile writes kept showing a
     * program switched off while it was open.
     */
    operator fun invoke(): Flow<List<AppLaunchPanelTileUi>> =
        combine(repository.observeTiles(), resolveRouteAvailability.observeAll()) { tiles, availability ->
            resolve(tiles, availability)
        }.flowOn(Dispatchers.IO)

    private suspend fun resolve(
        tiles: List<AppLaunchPanelTile>,
        availability: Map<String, ResolvePanelRouteAvailabilityUseCase.Availability>,
    ): List<AppLaunchPanelTileUi> {
        val bySlot = tiles.associateBy { it.slotIndex }
        return (0 until APP_LAUNCH_PANEL_SLOT_COUNT).map { slot ->
            val tile = bySlot[slot]
            if (tile == null) emptySlot(slot) else resolveTile(tile, availability) ?: emptySlot(slot)
        }
    }

    // Each early return is one unresolvable target degrading to an empty slot.
    @Suppress("ReturnCount")
    private suspend fun resolveTile(
        tile: AppLaunchPanelTile,
        availability: Map<String, ResolvePanelRouteAvailabilityUseCase.Availability>,
    ): AppLaunchPanelTileUi? {
        val pm = context.packageManager
        return when (tile.type) {
            AppLaunchPanelTileType.OWN_APP -> {
                val appInfo = pm.getApplicationInfoCompat(context.packageName, 0)
                AppLaunchPanelTileUi(
                    slotIndex = tile.slotIndex,
                    type = tile.type,
                    targetId = null,
                    label = tile.labelOverride ?: pm.getApplicationLabel(appInfo).toString(),
                    icon = pm.getApplicationIcon(appInfo),
                    isEmpty = false,
                    // App launcher icon is full-color; never tint it.
                    tintable = false,
                )
            }
            AppLaunchPanelTileType.EXTERNAL_APP -> {
                val packageName = tile.targetId ?: return null
                val appInfo = runCatching { pm.getApplicationInfoCompat(packageName, 0) }.getOrNull()
                    ?: return null
                // Hidden when not launchable (uninstalled / no launcher entry): soft degrade.
                if (pm.getLaunchIntentForPackage(packageName) == null) return null
                AppLaunchPanelTileUi(
                    slotIndex = tile.slotIndex,
                    type = tile.type,
                    targetId = packageName,
                    label = tile.labelOverride ?: pm.getApplicationLabel(appInfo).toString(),
                    icon = pm.getApplicationIcon(appInfo),
                    isEmpty = false,
                    // External app launcher icon is full-color; never tint it.
                    tintable = false,
                )
            }
            AppLaunchPanelTileType.INTERNAL_ROUTE -> resolveInternalRoute(tile, availability)
            // Empty-slot sentinel: rendered as an empty cell.
            AppLaunchPanelTileType.RESERVED -> null
        }
    }

    // Each early return is one unresolvable target degrading to an empty slot.
    @Suppress("ReturnCount")
    private suspend fun resolveInternalRoute(
        tile: AppLaunchPanelTile,
        availability: Map<String, ResolvePanelRouteAvailabilityUseCase.Availability>,
    ): AppLaunchPanelTileUi? {
        return when (val target = AppLaunchPanelRouteTarget.decode(tile.targetId)) {
            is AppLaunchPanelRouteTarget.Feature -> {
                val route = InternalRouteCatalog.byKey(target.routeKey) ?: return null
                if (!isRouteVisible(target.routeKey, availability)) return null
                // Feature glyphs are monochrome (ic_calculator, ic_stream, ..) - tint to stay legible.
                // S2510: a sub-program is tinted to its own accent rather than the neutral on-surface.
                val accent = SubProgramAccentCatalog.accentFor(target.routeKey)
                tileUi(
                    tile,
                    context.getString(route.captionRes ?: route.labelRes),
                    route.iconRes,
                    tintable = true,
                    accentRes = accent,
                    plateHueRes = IconHueCatalog.forRoute(target.routeKey),
                )
            }
            is AppLaunchPanelRouteTarget.FeatureSection -> {
                val route = InternalRouteCatalog.byKey(target.routeKey) ?: return null
                if (!isRouteVisible(target.routeKey, availability)) return null
                tileUi(
                    tile,
                    context.getString(route.captionRes ?: route.labelRes),
                    route.iconRes,
                    tintable = true,
                    accentRes = SubProgramAccentCatalog.accentFor(target.routeKey),
                    plateHueRes = IconHueCatalog.forRoute(target.routeKey),
                )
            }
            is AppLaunchPanelRouteTarget.OsShortcut -> {
                val osTarget = OsShortcutCatalog.byKey(target.targetKey) ?: return null
                if (!OsShortcutCatalog.isResolvable(context, target.targetKey)) return null
                // OS-shortcut glyphs are monochrome (ic_settings, ic_wifi, ..) - tint to stay legible.
                tileUi(
                    tile,
                    context.getString(osTarget.labelRes),
                    osIconRes(osTarget),
                    tintable = true,
                    plateHueRes = R.color.color_icon_accent,
                )
            }
            is AppLaunchPanelRouteTarget.Resource -> {
                val resource = resourceRepository.getResourceById(target.resourceId) ?: return null
                // S5038: a virtual resource is stored as LOCAL, so its type glyph drew the phone for every one
                // of them; it takes the icon the launcher desktop draws, which carries its own color.
                val isVirtual = VirtualPathUtils.isVirtualPath(resource.path)
                // Resource badges are full-color per source (green/blue/..); only the cast glyph is mono.
                val iconRes = if (isVirtual) {
                    resourceIconProvider.themeIconResFor(resource)
                } else {
                    ResourceTypeIconMap.iconFor(resource.type)
                }
                tileUi(
                    tile,
                    resource.name,
                    iconRes,
                    tintable = !isVirtual && ResourceTypeIconMap.isMonochrome(resource.type),
                    plateHueRes = IconHueCatalog.forResourceType(resource.type),
                )
            }
            null -> null
        }
    }

    /**
     * S4828 extends S1433's Monitor rule to every feature: a program switched off renders as an empty
     * slot instead of a Settings hand-off, so the panel agrees with the picker's off state. Only the
     * rendering degrades - the stored tile is left alone, so switching the program back on restores
     * the user's assignment in the same slot.
     */
    private fun isRouteVisible(
        routeKey: String,
        availability: Map<String, ResolvePanelRouteAvailabilityUseCase.Availability>,
    ): Boolean = availability[routeKey]?.isLaunchable == true

    /**
     * S1441: the same off-state rule the launcher desktop applies, read once here instead of combined into
     * the flow - the panel resolves its tiles when it opens and closes on the first tap, so there is no
     * window in which an outside change would have to reach an already-drawn tile.
     *
     * A build without the network monitor answers `null`, which keeps the catalog glyph and costs this
     * class no flavor branch of its own.
     */
    private suspend fun osIconRes(target: OsShortcutCatalog.Target): Int {
        val radio = target.radio ?: return target.iconRes
        val isOn = radioControl.state(radio).first()
        return when {
            isOn != false -> target.iconRes
            radio == RadioKind.WIFI -> R.drawable.ic_wifi_off
            else -> R.drawable.ic_bluetooth_off
        }
    }

    private fun tileUi(
        tile: AppLaunchPanelTile,
        label: String,
        iconRes: Int,
        tintable: Boolean,
        @ColorRes accentRes: Int? = null,
        @ColorRes plateHueRes: Int? = null,
    ): AppLaunchPanelTileUi =
        AppLaunchPanelTileUi(
            slotIndex = tile.slotIndex,
            type = AppLaunchPanelTileType.INTERNAL_ROUTE,
            targetId = tile.targetId,
            label = tile.labelOverride ?: label,
            icon = ContextCompat.getDrawable(context, iconRes),
            isEmpty = false,
            tintable = tintable,
            accentRes = accentRes,
            plateHueRes = plateHueRes,
        )

    private fun emptySlot(slot: Int): AppLaunchPanelTileUi =
        AppLaunchPanelTileUi(
            slotIndex = slot,
            type = AppLaunchPanelTileType.RESERVED,
            targetId = null,
            label = "",
            icon = null,
            isEmpty = true
        )
}
