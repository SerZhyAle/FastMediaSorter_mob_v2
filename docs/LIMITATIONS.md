---
layout: doc
title: "Program Limitations"
description: "Known limits of Fast Media Sorter & Organizer: Android versions, hardware, storage access, network and cloud sources, file formats, AI and OCR models."
permalink: /docs/LIMITATIONS.html
---

<sub class="doc-stamp">26.12.10 21:20</sub>

<a id="️-program-limitations"></a>

# Program Limitations

This document outlines the current technical constraints, functional limitations, and performance considerations of Fast Media Sorter & Organizer.

---

## 📱 System Requirements
- **Android Version:** Android 8.0 (API 26) or newer is required for Standard / Lite / Photos. The Legacy edition covers Android 7.0 and 7.1 (API 24-25), without the launcher, the Network Monitor, screen capture and the watch companion; Google Play picks it for those devices by itself. XR / noLegal builds require supported headset hardware and the current OpenXR / sideload runtime path for your build.
- **Hardware:** Performance may vary based on device CPU and RAM, especially for large collections (5000+ files).
- **Storage Access:** Full functionality requires the "All Files Access" (MANAGE_EXTERNAL_STORAGE) permission on newer Android versions. Without it, a folder added by direct path still shows your photos, videos and music, but not documents - the browse list, the filter dialog and the resource count now say so on screen instead of quietly showing an incomplete listing.

---

## 🌐 Network & Cloud Limitations

### Protocol Support
- **SMB:** Best performance on local Wi-Fi. Supports SMB v2/v3 (v1 is deprecated but may work in some configurations).
- **Cloud (Google Drive, OneDrive, Dropbox):** Files are streamed/cached on demand. There is no background sync for offline use.
- **Undo Operation:** The "Undo" feature for move/delete operations is **NOT available** for network and cloud resources. Once deleted, they are gone (unless the server provides its own trash bin).

### Internet Requirement
- **Local Files:** Works completely offline.
- **Network/Cloud:** Requires an active connection.
- **OCR/Translation:** Requires a one-time internet connection to download language models (~15-50 MB depending on the language).

### Internet Streams
- **Lite flavor:** The Streams feature is entirely absent - there is no screen and no entry point, so no protocol works there. Lite is a local-media build in general: no network sources (SMB, SFTP, FTP), no cloud storage, no documents or EPUB, no animations, and no background audio playback. Local video, images, and audio with lyrics do work.
- **Photos flavor:** The Streams feature is entirely absent.
- **Live HLS/DASH:** Only VOD (on-demand) HLS/DASH is supported in this release. Live-offset / live-edge HLS/DASH playback is deferred.
- **Playlist formats:** Only `.m3u` playlist import and the curated Fast Media Sorter & Organizer catalog are supported. `.pls`, `.xspf`, and custom-JSON imports are deferred.
- **Playback position:** Stream playback position is not saved or restored (dynamic source by nature).
- **DRM:** No DRM-protected streams.
- **Closed platforms:** YouTube, Twitch, and similar closed-platform URLs are not supported.
- **EPG / DVR / Timeshift:** Not supported.

### Live Broadcast Announcements
- **Drive carries only the address:** with **Files via Google Drive** on, a live broadcast is announced to your own devices through the hidden app folder of your Google account, and that needs no shared network. The sound and the picture never go through Drive. They travel directly to the listener or through your exchange server, so the listener still needs a route to one of the two.
- **A guest account announces nothing,** neither through Drive nor through the exchange server. The **Via Google Drive** line on the broadcast screen names the reason.
- **Google must be signed in:** if Google asks you to sign in again, the broadcast is not announced until you do, and the same line says so.
- **Editions:** going on air from a phone exists in Standard, noLegal and Legacy.

---

## 📂 File & Media Support

### Formats & Codecs
- **Images:** JPG, JPEG, PNG, GIF, BMP, WEBP, HEIC, HEIF, AVIF. **RAW formats (CR2, NEF, ARW, DNG, etc.) are NOT supported.**
- **Videos:** MP4, MKV, MOV, WMV, FLV, WEBM, TS, M2TS, VOB, OGV, DIVX, MTS and more. Playback depends on the codecs supported by your device's decoder: if a file uses an unsupported codec (e.g., HEVC on older devices), the built-in player shows an error overlay inside the media frame instead of playing it. **Solution:** For local files, tap **Open in External Player** right on the error overlay (or skip to the next file); for network or cloud files, copy the file to a local folder first to open it in another player.
- **Text:** Large text files (>100MB) may load slowly in the internal viewer.
- **EPUB:** Supports DRM-free EPUB files only. Encrypted or DRM-protected books will not open.

### Large Collections
- **Performance:** Folders with 5000+ files may experience scrolling lag while thumbnails are generating.
- **Thumbnail Cache:** Limited to 2GB by default (configurable in settings).

---

## 🛠️ Functional Constraints

### Favorites
- **Local Only:** Favorites are stored in a local database on your device. They are not synced to the actual files or across different devices.

### Trash System
- **Soft Delete:** Local files are moved to a hidden `.trash/` folder. This takes up space until you manually select "Empty Trash" in settings.

### Wear OS App
- **Read-only network access:** SMB, FTP and SFTP resources are reachable from the watch and can be walked into their subfolders, but they are read-only there - moving, deleting and renaming apply to the watch's own storage only.
- **Performance:** Image and video processing on watches is significantly slower than on phones.

### Home-Screen (Launcher) Mode

- **Standard and noLegal only:** the Lite, Photos, Legacy and VR builds have no launcher mode at all. On a headset the home environment belongs to the system.
- **Android decides, not the app:** turning the setting on cannot make the app your home screen by itself - Android shows its own chooser and you have to confirm there. Cancelling that chooser leaves the mode off.
- **Some devices forget the choice:** a few cheap car radios and built-in Android boxes restore their factory home screen on every boot, whatever you picked. That is firmware overriding the choice, and no app can work around it.
- **Contact cells follow your address book only in noLegal:** there, a pinned contact shows the person's current name and photo once you allow the optional Contacts permission. If you refuse, or the contact is deleted, the cell keeps the details saved when you pinned it. The Google Play version of Standard has no contacts permission at all, so a pinned contact there is a snapshot: editing that contact later in your address book does not update the cell, and the **Message in an app** cell is not offered.

### VR Edition

- **Hardware:** Runs only on Meta Quest 2/3/Pro and Android XR headsets (`arm64-v8a` + OpenXR runtime). On a phone without an XR runtime, the app shows a fallback screen and does not start playback.
- **Distribution:** Two channels - Meta Horizon Store / Google Play (`vr` flavor, Store-clean: no GPL extractors / no yt-dlp) and ADB sideload (`noLegal` flavor, all-inclusive: VR + Python + yt-dlp + GPL extractors, runtime-gated on non-XR devices).
- **No Wear OS Companion:** headsets have no paired watch.
- See [VR Edition](VR_EDITION.md) for the full constraint list.

---

## 🧩 AI & OCR Models
- **Engines:** Tesseract reads the text; Google ML Kit only translates it and identifies its language.
- **Recognition languages:** Tesseract reads Latin and Cyrillic text (English, Russian, Ukrainian, Bulgarian, Belarusian); other Latin-script languages are read with the English model. Text in other scripts is not recognized.
- **Source language:** With the source language on "Auto", text is read with the English model. When most of what it reads cannot be used, no translation is drawn over the image and the app asks you to choose the original language in the translation settings.
- **Latencies:** The first use of a language loads its text model, which adds a short delay.
- **Accuracy:** Recognition quality depends heavily on image clarity and lighting.

---

**Last Update:** 2026-06-05
**Version:** Current public docs set
