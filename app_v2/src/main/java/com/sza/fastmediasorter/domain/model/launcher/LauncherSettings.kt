package com.sza.fastmediasorter.domain.model.launcher

import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.LauncherAllAppsSwipeAction
import com.sza.fastmediasorter.domain.model.LauncherDesktopSwipeAction
import com.sza.fastmediasorter.domain.model.ScreenshotGestureAction

/**
 * S2300: the launcher-mode desktop settings, held by [AppSettings] as one nested field.
 *
 * They live here rather than inline in [AppSettings] because a JVM method descriptor may carry at most
 * 255 slots including `this`, and Kotlin's synthetic default-argument constructor spends one slot per
 * parameter (two per non-nullable `Long`) plus one bitmask int per 32 parameters plus a marker. At 236
 * inline parameters that descriptor reached 256 slots, which kotlinc emitted without complaint and ART
 * rejected at class-verification time - every `AppSettings()` and every `AppSettings.copy(..)` in the
 * process, so the app died in `Application.onCreate`. Grouping a domain into a nested class costs one
 * slot instead of one per field.
 */
data class LauncherSettings(
    // S0404: launcher-mode desktop tuning. Grid geometry is computed from the screen; this factor is
    // the user's manual nudge on top of it (higher factor = smaller cells = more columns), needed
    // because head units and TV boxes report unreliable densities. Desktop content itself lives in
    // Room, not here - a device profile seeds it once and never re-applies (ADR-4).
    // S2320 named the value in AppSettings so the settings rows derive their index; S2903 ships the
    // sparse default - the profile preset may still override it for a device that asks.
    val densityFactor: Float = AppSettings.DEFAULT_LAUNCHER_DENSITY_FACTOR,
    // S2251: number of desktop screens in launcher mode (1..5, default 2).
    val screenCount: Int = 2,
    // S2730: draws the screen number over the desktop while paging, independently of whether animation
    // is allowed. S2323 tied the badge to the animation ban, which made a live branded backdrop and the
    // number mutually exclusive; ADR-3 hands the badge to this switch alone. Off by default - the owner
    // asked for an opt-in, and the page dots below the desktop already point at the current screen.
    val showScreenNumber: Boolean = AppSettings.DEFAULT_LAUNCHER_SHOW_SCREEN_NUMBER,
    // S1643: which screen edge the whole taskbar composition is anchored to, one of
    // [AppSettings.LAUNCHER_TASKBAR_PLACEMENT_OPTIONS]. Stored as a token (like [wallpaperMode]) so an
    // unknown value from a newer build degrades to the bottom edge. Defaults to the bottom edge
    // because an update must not move an existing user's bar before the user asks for it (ADR-2);
    // the car head unit profile overrides it to the top edge through the preset CSV.
    val taskbarPlacement: String = AppSettings.LAUNCHER_TASKBAR_PLACEMENT_BOTTOM,
    // FMSAND-5683: independent landscape taskbar edge; defaults to the right side on fresh installs
    // while existing upgrades carry over [taskbarPlacement] until the user picks a different edge.
    val taskbarPlacementLandscape: String = AppSettings.DEFAULT_LAUNCHER_TASKBAR_PLACEMENT_LANDSCAPE,
    // S3131: how many rows tall the taskbar is drawn, within
    // [AppSettings.MIN_LAUNCHER_TASKBAR_ROWS]..[AppSettings.MAX_LAUNCHER_TASKBAR_ROWS]. One row is the
    // pre-S3131 bar, so an install that never touches the row keeps the layout it had. A taller bar
    // buys recents capacity and stacks the tray rather than enlarging any icon.
    val taskbarRows: Int = AppSettings.DEFAULT_LAUNCHER_TASKBAR_ROWS,
    val taskbarShowRecents: Boolean = true,
    val taskbarShowPinned: Boolean = true,
    val taskbarShowTray: Boolean = true,
    // S2017: hides the system status bar by default so a fresh install looks like the requested
    // "Hide system status bar" state without a manual toggle.
    val replaceSystemStatusArea: Boolean = true,
    // S1431: moves the clock and the indicator set off the taskbar tray and onto the freed top band,
    // which frees the Start panel for a longer recents list. Meaningful only while
    // [replaceSystemStatusArea] is on, since without it there is no freed band to draw in.
    val topStatusStripMode: Boolean = false,
    // S1465 ADR-4 default OFF was superseded by S2017 ADR-1 (explicit owner instruction, 2026-08-25):
    // whether the top strip also shows other applications' pending notifications as an icon and a count.
    // The store-policy risk ADR-4 raised - reusing a notification-listener grant given for an unrelated
    // purpose - is real but narrow (only a pre-existing install that never touched this row and already
    // holds that grant); S2017 records it as an accepted risk rather than blocking the default flip.
    val foreignNotificationsEnabled: Boolean = true,
    // S1415: composition of the tray itself, one switch per indicator, in the tray's left-to-right order.
    // [taskbarShowTray] above stays the master switch for the whole block; these only decide what
    // the block contains once it is shown. All default ON so an upgrade looks exactly like the old tray
    // plus the indicators the device can actually report - except the clock (S2017: duplicates the top
    // bar's own clock once [replaceSystemStatusArea] is on by default).
    val trayShowClock: Boolean = false,
    val trayShowBluetooth: Boolean = true,
    val trayShowTethering: Boolean = true,
    val trayShowSim1: Boolean = true,
    val trayShowSim2: Boolean = true,
    val trayShowNetwork: Boolean = true,
    val trayShowBattery: Boolean = true,
    val trayShowSpeed: Boolean = false,
    // S0404: one-shot - true once the first-rotation hint has been shown, so it never repeats. No UI row
    // (invisible to the settings-doc gate); it is a remembered event, not a user-facing toggle.
    val rotationHintShown: Boolean = false,
    // S1090: guards entry into desktop edit mode. Off by default so the long-press gesture stays
    // discoverable; the Start-menu entry is deliberate and stays reachable regardless of this flag.
    val desktopLocked: Boolean = false,
    // S2249: applies a convenient lock toggle only to a double tap that starts on empty desktop space.
    val desktopDoubleTapLockEnabled: Boolean = true,
    val desktopSwipeUpAction: LauncherDesktopSwipeAction = LauncherDesktopSwipeAction.OpenAllApps,
    val desktopSwipeDownAction: LauncherDesktopSwipeAction =
        LauncherDesktopSwipeAction.EdgeGestureAction(ScreenshotGestureAction.OPEN_NOTIFICATION_SHADE),
    val desktopSwipeLeftAction: LauncherDesktopSwipeAction =
        LauncherDesktopSwipeAction.EdgeGestureAction(ScreenshotGestureAction.DO_NOT_USE),
    val desktopSwipeRightAction: LauncherDesktopSwipeAction =
        LauncherDesktopSwipeAction.EdgeGestureAction(ScreenshotGestureAction.DO_NOT_USE),
    // Launcher desktop directions can execute the same targeted actions as edge gestures. The payload
    // is a package name for OPEN_APP or a URL for OPEN_URL; other actions ignore it.
    val desktopSwipeUpPayload: String = "",
    val desktopSwipeDownPayload: String = "",
    val desktopSwipeLeftPayload: String = "",
    val desktopSwipeRightPayload: String = "",
    // S2304: the All apps panel keeps its own slot family - two of its routes act on the open panel and
    // mean nothing on the desktop, so the desktop family cannot carry them.
    val allAppsSwipeUpAction: LauncherAllAppsSwipeAction = LauncherAllAppsSwipeAction.ExpandAllApps,
    val allAppsSwipeDownAction: LauncherAllAppsSwipeAction = LauncherAllAppsSwipeAction.BackToDesktop,
    // Horizontal slots start unassigned: the owner named only the vertical pair, and the vertical axis is
    // the only one where a movement on this panel already means something.
    val allAppsSwipeLeftAction: LauncherAllAppsSwipeAction = LauncherAllAppsSwipeAction.Unassigned,
    val allAppsSwipeRightAction: LauncherAllAppsSwipeAction = LauncherAllAppsSwipeAction.Unassigned,
    val allAppsSwipeUpPayload: String = "",
    val allAppsSwipeDownPayload: String = "",
    val allAppsSwipeLeftPayload: String = "",
    val allAppsSwipeRightPayload: String = "",
    // S1101: desktop wallpaper mode, one of [AppSettings.LAUNCHER_WALLPAPER_MODES]. Stored as a token (like
    // [colorTheme]) so an unknown value from a newer build degrades to the branded default.
    val wallpaperMode: String = AppSettings.LAUNCHER_WALLPAPER_BRANDED,
    // S1101: absolute path of the user image copied into app-private storage; empty unless
    // [wallpaperMode] is [AppSettings.LAUNCHER_WALLPAPER_IMAGE].
    val wallpaperImagePath: String = "",
    // S2076: chosen camera lens id in [CameraLensEntry.id] form; empty unless [wallpaperMode]
    // is [AppSettings.LAUNCHER_WALLPAPER_CAMERA].
    val wallpaperCameraId: String = "",
    // S2730: how strongly the branded backdrop is drawn. Was a constant in the render layer until this
    // ticket; it lives here so it reaches the settings backup, which is what S2632 and S2727 lost.
    val wallpaperIntensity: Float = AppSettings.DEFAULT_LAUNCHER_WALLPAPER_INTENSITY,
    // S2730: multiplier on the backdrop's per-frame time advance.
    val wallpaperAnimationSpeed: Float = AppSettings.DEFAULT_LAUNCHER_WALLPAPER_ANIMATION_SPEED,
    // S2730: multiplier on the backdrop's seeded particle count; 0 draws the waves without particles.
    val wallpaperParticleDensity: Float = AppSettings.DEFAULT_LAUNCHER_WALLPAPER_PARTICLE_DENSITY,
    // S1401: the all-apps screen's chosen order, stored as an [InstalledAppSortOrder] name rather than
    // an ordinal so reordering the enum later cannot silently repoint a saved preference.
    // S4530: category groups are the default; a stored order, S2736's included, is never rewritten.
    val allAppsSortOrder: String = InstalledAppSortOrder.CATEGORY.name,
    val allAppsSortDescending: Boolean = false,
    // S1741/S2384: idle seconds before the launcher turns the screen off (0 = Off, on by default).
    val screenBlackoutTimeoutSeconds: Int = AppSettings.DEFAULT_LAUNCHER_SCREEN_TIMEOUT_SECONDS,
    // S3284: the same countdown while the device is plugged in, wired or wireless. It fully replaces
    // [screenBlackoutTimeoutSeconds] whenever power is connected (owner ruling 2026-09-18), so 0 - the
    // default - keeps the desktop lit for as long as the charger is attached.
    val screenBlackoutTimeoutOnChargeSeconds: Int = AppSettings.DEFAULT_LAUNCHER_SCREEN_TIMEOUT_ON_CHARGE_SECONDS,
    // S5000: an explicit hold while power is connected. The timeout rows above only steer the app's own
    // black-out countdown; this one also keeps the system from sleeping the window, which is the part
    // the global prevent-sleep setting and the power-saving level can otherwise withdraw.
    val keepScreenOnWhileCharging: Boolean = false,
    // S5572: controls whether the .LauncherPlaceShare share-sheet target is enabled alongside launcher
    // mode. Off by default so sharing a link goes straight to media download without Android's submenu.
    val offerIncomingLinksOnDesktop: Boolean = false,
    // S1748/S2253: launcher shared-surface opacity (0.0f = fully transparent, 1.0f = fully opaque).
    val widgetBackdropAlpha: Float = AppSettings.DEFAULT_LAUNCHER_WIDGET_BACKDROP_ALPHA,
    // S2213: the place last picked for a weather gadget, in `WeatherLocation.encode` form. It lives here
    // rather than only inside the desktop cell because clearing the desktop is exactly what a launcher
    // reset does, and the picked place must outlive it. Empty until the user picks one. No UI row
    // (invisible to the settings-doc gate); it is a remembered choice, not a user-facing toggle.
    val weatherLastLocation: String = "",
    // S2239: resetting the launcher steps widget stores the cumulative step count and timestamp of reset.
    val stepsResetCount: Long = 0L,
    val stepsResetTimestamp: Long = 0L,
    // S2223: animation color palette for procedural waves/particles (DYNAMIC, GREEN, PINK, BLUE).
    val animationPalette: String = AppSettings.ANIMATION_PALETTE_DYNAMIC,
    // FMSAND-5684: desktop tile caption size, line clamp and prominent focus frame, all user-editable
    // and seeded per device profile on fresh install or reset.
    val captionSize: String = AppSettings.DEFAULT_LAUNCHER_CAPTION_SIZE,
    val singleLineCaptions: Boolean = false,
    val strongFocusFrame: Boolean = false,
)
