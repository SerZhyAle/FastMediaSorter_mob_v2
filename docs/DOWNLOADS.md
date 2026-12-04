---
layout: doc
title: "Fast Media Sorter & Organizer APK Downloads"
description: "Where to get the Fast Media Sorter & Organizer APK: GitHub Releases, how the files are named and why Android shows a warning when you install one."
permalink: /docs/DOWNLOADS.html
---

<sub class="doc-stamp">26.12.01 17:51</sub>

# Fast Media Sorter & Organizer APK Downloads {#fastmediasorter-apk-downloads}

Compiled APKs are published as **GitHub Release assets** - they are not committed to the repository.

## Download (recommended)

🔗 **[Latest release](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/releases/latest)**

> Android will warn you when installing an APK it has not seen before. [Why Android warns about this APK - and what to tap](INSTALL_TRUST.md).

Each release carries one asset per public build, named `FastMediaSorter-<edition>-<version>.apk`:

- **standard** - full-featured application (mobile / TV / car)
- **vr** - Meta Quest / XR edition
- **lite** - lightweight build (images + video, no cloud)
- **photos** - image-focused build
- **legacy** - older Android devices (API 23+)
- **wear** - Wear OS companion APK (manual install via adb)

The download buttons on the website link straight to these assets and always reflect the latest version.

## Mirror (Google Drive)

🔗 **[Google Drive folder](https://drive.google.com/drive/folders/1_U47It406WWQKaXkGGzNVPcKE4OPV0Jp?usp=sharing)** - password-protected ZIP archives, **ZIP password: `1`**. Use this when a network policy blocks direct `.apk` downloads.

## How it works

1. `scripts/release/build-release-spectrum.ps1` builds every release edition at one shared version.
2. `scripts/release/publish-github-release.ps1` uploads them all to a single GitHub Release tag.
3. The Google Drive ZIP mirror is refreshed by the build scripts in parallel.
