---
layout: doc
title: "Fast Media Sorter & Organizer VR Edition"
permalink: /docs/VR_EDITION.html
---

<sub class="doc-stamp">26.12.13 18:37</sub>

# Fast Media Sorter & Organizer VR Edition

## What is the VR Edition?

Fast Media Sorter & Organizer VR is a dedicated build of Fast Media Sorter & Organizer for VR headsets - Meta Quest 3, Quest Pro, Quest 2, and Android XR devices. It shares the exact same codebase and features as Standard, plus the OpenXR layer for stereoscopic headset rendering.

The VR edition is not a separate app - it is the same codebase built as a `vr` product flavor with an additional OpenXR rendering layer.

**Immersive mode:** the per-eye headset experience runs in the `vr` build and in the `noLegal` sideload build (see the [VR Sideloading Guide](VR_SIDELOAD.md)). The controls are on [VR Immersive Controls](VR_CONTROLS.md).

## Key Differences from Standard

| Feature | Standard | VR (`vr` / `noLegal`) |
|---------|----------|----|
| Single-eye 3D crop for SBS/OU/180/360 content | Included, works in the flat player | Included, same code |
| Full per-eye immersive rendering on a headset | Not available | Yes |
| Manual 3D-format override + detection-source settings | Hidden | Active (3D tab in the Control dialog, VR/3D block in Media settings) |
| Wear OS companion | Included | Not included |
| Target devices | Phones, tablets | Phones, tablets, Quest and Android XR headsets |

## What's Identical

Everything else works the same - file operations (copy, move, delete, rename), sorting, favorites, network drives (SMB, SFTP, FTP), cloud storage (Google Drive, OneDrive, Dropbox), subtitles, audio track selection, sleep timer, slideshow, and all navigation controls. Internet Streams is fully included - radio and video stream playback (http/HLS/DASH/RTSP), the curated stream catalog, inline audio mini-player with ICY now-playing metadata, and category/language filters all work the same as on the phone.

## How It Works

1. **Single-eye 3D, every flavor:** SBS/OU/180/360 content is auto-detected (filename markers, MP4/Matroska metadata, or an optional aspect-ratio heuristic) and cropped to one eye so it plays back normally on any flat screen - phone, tablet, or a headset's regular 2D window. This works out of the box, no VR build required.

2. **Full immersion, `vr` and `noLegal`:** on a Quest or other OpenXR headset, opening 3D content through the player's VR badge, Browse's "Open in VR Cinema" menu item, or the "Test Immersive" button in Settings starts a dedicated OpenXR session with real per-eye rendering for SBS/OU/180/360 content. A HUD strip in the headset carries the transport, a seek bar, volume, stereo depth and the audio and subtitle tracks; the thumbstick seeks, and grip with the thumbstick steps between files. **A** or **X**, or the strip's **EXIT** button, returns to the flat screen at the same position.

**Browsing inside the headset:** the immersive session has its own browse window, so you are not limited to the one file that opened it. Choosing **"Open in VR Cinema"** on a *local folder resource* (stored on the headset) opens that resource as a tile grid in front of you. Aim the controller ray or hand pointer at a tile and pull the trigger or pinch, or walk the grid with the thumbstick: folders open in place, and a video or 3D image starts in the immersive player without ever dropping back to the flat screen. Tiles carry previews, 3D images are classified by the same SBS/OU/equirectangular detection the flat player uses, and header **UP** / **EXIT** buttons plus a lower-third **GRID / PLAY-PAUSE / HIDE / EXIT** playback strip keep navigation reachable in both controller and hand-tracking modes. Network and cloud folders stay in the flat panel (network and cloud photos can still enter immersive view through the flat player's VR badge).

## Supported Content

| Content Type | Rendering |
|-------------|-----------|
| SBS video (Side-by-Side) | Single-eye crop everywhere; full per-eye stereo in immersive mode |
| OU video (Over-Under) | Same as above |
| SBS/OU photos | Single-eye crop everywhere; per-eye stereo in immersive mode |
| 180° / 360° video and photos | A hemisphere or a sphere around you in immersive mode |
| 2D video / 2D photos | Normal playback and display, same as Standard |
| Audio | Standard playback (inherited) |
| Internet radio (http/HLS, ICY) | Inline audio playback via Streams mini-player |
| Video stream / RTSP | Fullscreen player, same as Standard |

## Distribution

| Store | Platform | Build | Immersive mode |
|-------|----------|-------|--------|
| Meta Horizon Store | Quest 3 / Quest Pro / Quest 2 | `assembleVrRelease` | Yes |
| Google Play | Android XR devices | `bundleVrRelease` (AAB) | Yes |
| Sideload | Phones, tablets, Quest, Android XR | `noLegal` APK | Yes |

Package name: `com.sza.fastmediasorter` - shared with the `standard` flavor (see Technical Constraints below).

To install without a store, see the [VR Sideloading Guide](VR_SIDELOAD.md).

## Build Commands

`build-vr-release.ps1` is the only VR builder script. Debug builds and the AAB run through Gradle directly.

```powershell
# Release APK (Meta Horizon Store) - alias: .\a.ps1 vr
.\scripts\builders\build-vr-release.ps1

# Debug APK
.\gradlew.bat assembleVrDebug

# Release APK / AAB (Google Play / Android XR)
.\gradlew.bat assembleVrRelease
.\gradlew.bat bundleVrRelease
```

To install a build on a headset, see the [VR Sideloading Guide](VR_SIDELOAD.md).

## Technical Constraints

- **Supported ABI:** `arm64-v8a` only. Meta Quest 2/3/Pro and Android XR headsets are exclusively 64-bit ARM - no `armeabi-v7a` or `x86_64` slices are produced for VR flavors.
- **Minimum Android:** API 29 (Android 10) for the `vr` store flavor - the Meta Horizon Store accepts a minimum between API 29 and 34, and the range bottom keeps every Quest model in reach. The sideload-VR `noLegal` build stays at API 26 (Android 8.0). Quest 2 ≈ Android 10, Quest 3 ≥ Android 12.
- **Target Android:** API 34 for the `vr` store flavor, which Meta requires exactly for an immersive app rather than as a ceiling. Every other flavor targets API 36.
- **XR runtime:** OpenXR 1.1.48+ is required to enter immersive mode. Without an XR runtime detected, the app plays normally in the flat player - there is no separate fallback screen.
- **Native code:** ships the OpenXR loader AAR plus `openxr_native.so` (C++ bridge built by CMake). Adds ~8 MB of native payload over the standard build.
- **No Wear OS companion:** headsets have no paired watch, so `SUPPORT_WEAR_COMPANION = false`.
- **Package ID:** the `vr` flavor has no `applicationIdSuffix` of its own - it shares `com.sza.fastmediasorter` with `standard` and with the sideload-VR `noLegal` build. Only one of the three can be installed on a device at a time; installing another replaces whichever is already there.
- **DTS / extended codecs:** always bundled via `fms-ffmpeg-dts.aar`. Quest hardware is uniformly arm64, so the single-ABI AAR is sufficient for every VR user.

### Distribution Channels

Two flavors carry the immersive VR/XR session:

- **`noLegal`** - ADB sideload via Developer Mode. The all-inclusive sideload build covers phones, tablets, Quest, and Android XR in a single APK. Always ships DTS, Python+yt-dlp+NewPipeExtractor, and the full VR runtime regardless of store policy. The VR feature surface is runtime-gated: on devices without an OpenXR runtime the VR controls show as disabled with an advisory notice.
- **`vr`** - Meta Horizon Store / Google Play AAB. Stays Store-clean: no GPL extractors, no Python runtime, no yt-dlp. Carries the same immersive OpenXR session as `noLegal`.

> **Historical note.** The current VR / noLegal surface is documented in [FEATURES.md](FEATURES.md) and [VR_SIDELOAD.md](VR_SIDELOAD.md). The legacy `vrUnlicensed` split is no longer the public reference path in this repository.

### Phone Fallback

If the `vr` APK is launched on a regular phone without an XR runtime, it works exactly like Standard and plays everything in the normal flat player.

## Related Documentation

- [VR Sideloading Guide](VR_SIDELOAD.md) - how to install the VR APK on Quest without a store
- [VR Immersive Controls](VR_CONTROLS.md) - controller bindings in the headset
- [Features](FEATURES.md) - full feature inventory
- [Architecture](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/docs/ARCHITECTURE.md) - project architecture overview
