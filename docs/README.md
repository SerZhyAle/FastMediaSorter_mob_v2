---
layout: doc
title: "Fast Media Sorter & Organizer"
description: "Fast Media Sorter & Organizer for Android: a home-screen launcher, media player and file manager for local storage, SMB, SFTP, FTP and cloud accounts."
permalink: /docs/README.html
---

<sub class="doc-stamp">26.12.10 19:21</sub>

<img src="../assets/identity/out/readme-head-128.png" width="64" height="64" alt="">

# Fast Media Sorter & Organizer {#fastmediasorter-v2-}

![Kotlin](https://img.shields.io/badge/Kotlin-2.4.21-purple?style=flat-square&logo=kotlin)
![Android](https://img.shields.io/badge/Platform-Android-green?style=flat-square&logo=android)
![License](https://img.shields.io/badge/License-Apache_2.0-blue?style=flat-square&logo=apache)

**📦 Download:** [GitHub Releases](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/releases/latest) · [Add to Obtainium](obtainium://add/https://github.com/SerZhyAle/FastMediaSorter_mob_v2)

Installing the APK directly? Android warns about a package it has not seen before - [why the warning appears, and what to tap](INSTALL_TRUST.md).

**📘 User documentation:** [step-by-step guides for every feature, with search](https://fastmediasorter.sza.od.ua/documentation/)

**🔁 Media exchange portal:** [which way fits you to move and open media between your own phone, watch, TV, VR headset and Windows PC](https://fastmediasorter.sza.od.ua/docs/media-exchange-portal/)

## About the Project

**Fast Media Sorter & Organizer** is a complete shell for an Android device. It takes over the home screen, plays your media, opens live streams, launches your apps, talks to your watch, keeps an eye on the device, and manages every file you own - in local folders, on network drives (SMB, SFTP, FTP) and in cloud storage (Google Drive, OneDrive, Dropbox).

It is built on eight pillars: device shell, media player, live streams, app launching, a replacement for stock apps, a companion on the watch, device monitoring and a full file manager. Sorting files across all of those sources is where the app started, and it is still the foundation the rest is built on - but it is no longer the whole of it.

This manual now follows the same public vocabulary as the canonical feature inventory in [FEATURES.md](FEATURES.md) and the doc map in [DOCS_MAP.md](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/docs/DOCS_MAP.md). Use those two pages as the current source of truth for the app story, available editions, and current feature surface.

## Windows Version 🖥️

Looking for a desktop solution? Check out **Fast Media Sorter & Sharing for Windows** - a lightweight Windows Forms application for quickly sorting, viewing, and managing image and video files:

🔗 **[Fast Media Sorter & Sharing for Windows](https://github.com/SerZhyAle/FastMediaSorter_Lite)**

📄 [How to publish PC folders to Android](https://serzhyale.github.io/FastMediaSorter_Lite/publish-folders-android.html) - share your PC folders with the app over SFTP (companion import / QR scan on the phone).

Features include:

- Fast navigation through large folders of images and videos
- Slideshow and random file viewing modes
- Recent files and folders tracking
- File operations: move, copy, rename, and delete
- Image panel for quick visual navigation
- Customizable keyboard shortcuts for efficient workflow
- Multi-language support (English/Russian)
- Supports Windows 7/10/11 with .NET Framework 4.8

## Browser Version 🌐

[FastMediaSorter for Web](https://serzhyale.github.io/FastMediaSorter_WEB/) lets you browse photos and videos, play audio and video, sort files into folders and use your exchange account in a browser. In Chrome or Edge on a computer, move files into selected destination folders with number keys. It serves people on macOS, Linux, ChromeOS, iOS and iPadOS, and anyone who cannot install a native program.

## Table of Contents

- [Download](#download-)
- [Editions](#editions-)
- [Key Features](#key-features)
- [Supported Media Formats](#supported-media-formats-)
- [Screenshots](#screenshots-)
- [Usage Scenarios](#usage-scenarios-)
- [Documentation](#documentation-)
- [Wear OS Companion](#wear-os-companion-)
- [Build Instructions](#build-instructions)
- [Testing](#testing-)
- [First Steps](#first-steps-quick-usage-guide-)
- [Tech Stack](#technology-stack)

## Editions 🎯

Fast Media Sorter & Organizer ships **six editions** - four for everyday phones and tablets (Standard, Lite, Photos, Legacy) plus two headset and sideload builds, VR and noLegal. The canonical capability grid is generated from the build in [FLAVOR_MATRIX.md](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/docs/FLAVOR_MATRIX.md):

| Edition | Description | Notes |
|--------|-------------|-------|
| **Standard** | Full-featured release | Broadest feature set for media, documents, OCR, translation, and cloud access |
| **Lite** | Lightweight release | Local files only - video, audio and images; no network sources, cloud, documents or Streams |
| **Photos** | Photo-first release | Images only, with SMB/FTP/SFTP and cloud; no video and no audio |
| **Legacy** | Compatibility-focused release | The Standard features for Android 7 (API 24-25), including SMB/FTP/SFTP and cloud (Google Drive, Dropbox, OneDrive), without the launcher, the Network Monitor, screen capture and the watch companion |
| **VR** | Store-clean headset build | Full media set for headsets; no Google Cast and no Wear OS companion |
| **noLegal** | Sideload build | Everything in Standard plus the OpenXR immersive player and sideload-only extras |

### Which Edition Should I Download?

- **Standard** ⭐ **(Recommended)**: Best default choice for most users
- **Lite**: Prefer this if you want a lighter package and simpler setup
- **Photos**: Prefer this for photo-first workflows
- **Legacy**: Google Play installs it on Android 7 devices (API 24-25) from the same app page - includes network and cloud
- **VR**: Choose this for an XR headset - the store build without Cast and Wear support
- **noLegal**: Sideload only - pick it when you need the OpenXR immersive player

For exact feature-by-edition availability, use the canonical documentation:

- [Feature Inventory (canonical)](FEATURES.md)
- [How-To (feature availability table)](HOW_TO.md)
- [Quick Start (edition chooser)](QUICK_START.md)
- [Program Limitations](LIMITATIONS.md)

> 🧭 **First launch:** right under the language picker, the app lets you pick a **device profile** (phone, tablet, TV, car, photo frame, VR, and more) that tailors the starting defaults for you - changeable anytime in Settings. See [First Launch: Choose Your Device Profile](QUICK_START.md#first-launch-choose-your-device-profile-30-seconds-).

## Download 📥

📲 **[Get it on Google Play](https://play.google.com/store/apps/details?id=com.sza.fastmediasorter)**

**Compiled APK files are NOT stored in this GitHub repository.** All builds are available on **Google Drive**:

🔗 **[Download All Builds from Google Drive](https://drive.google.com/drive/folders/1_U47It406WWQKaXkGGzNVPcKE4OPV0Jp?usp=sharing)**

| Edition | File Name | Description |
|--------|-----------|-------------|
| **Standard** | `FastMediaSorter_standard_release.zip` | Full features (Cloud, OCR, EPUB, Translation) |
| **Lite** | `FastMediaSorter_lite_release.zip` | Local media only (Videos, Audio, Images; no network, cloud, documents or Streams) |
| **Photos** | `FastMediaSorter_photos_release.zip` | Images only, with network (SMB/FTP/SFTP) and cloud |
| **Legacy** | Google Play | Android 7 (API 24-25), including network (SMB/FTP/SFTP) and cloud, without the launcher, the Network Monitor, screen capture and the watch companion |

> **Note**: All builds are automatically uploaded to Google Drive after successful compilation.
>
> 🔐 **ZIP Password: `1`** (APK files are packaged as password-protected ZIP archives to bypass Google Drive restrictions)

## Screenshots 📱

| Resource List | File Actions | Settings |
|:-----------:|:------------:|:--------:|
| <a href="images/Screenshot_20251109_000251.png"><img src="images/Screenshot_20251109_000251.png" width="200" alt="Welcome page of the first-run tour, listing what the app does"></a> | <a href="images/Screenshot_20251109_000314.png"><img src="images/Screenshot_20251109_000314.png" width="200" alt="First-run tour page explaining the gesture controls of the player"></a> | <a href="images/Screenshot_20251109_000323.png"><img src="images/Screenshot_20251109_000323.png" width="200" alt="First-run tour page explaining sources and quick destination folders"></a> |
| **Player View** | | |
| <a href="images/Screenshot_20251114_184930.png"><img src="images/Screenshot_20251114_184930.png" width="200" alt="Tablet tour page showing the nine touch zones of the player"></a> | | |

Full-size images:

- [Resource List](images/Screenshot_20251109_000251.png)
- [File Actions](images/Screenshot_20251109_000314.png)
- [Settings](images/Screenshot_20251109_000323.png)
- [Player View](images/Screenshot_20251114_184930.png)

## Key Features

- 🗂️ **Unified Interface:** View and manage files from all sources in one window.
- ⚡ **Fast Sorting:** Copy or move files to pre-configured destination folders with one click.
- ⭐ **Favorites System:** Mark important files as favorites and access them quickly from a dedicated tab that aggregates favorites across all sources.
- 🔒 **PIN Protection:** Secure individual resources with access PIN codes to prevent unauthorized browsing and editing.
- ⚙️ **Per-Resource Configuration:** Customize slideshow interval, scan depth (subdirectories), and thumbnail generation for each folder individually.
- 🧭 **Device Profile Setup:** Choose a first-run profile for phones, tablets, TV/media boxes, car head units, media players, photo frames, audio players, e-book readers, VR headsets, or custom defaults; the app applies matching safety, screen, content, and command-priority defaults.
- 📋 **Predefined Smart Resources:** Built-in virtual resources - **All Music**, **All Videos**, **All Photos** - that aggregate media from your entire device with zero configuration. Instantly access your full media library without manually adding individual folders.
- 🖥️ **Network and Cloud Support:** Work with files on your network drives (SMB with automatic network scanning), SFTP servers, FTP, and in cloud storage (Google Drive, Dropbox, OneDrive).
- 🖼️ **Flexible Viewing:** Display files as a customizable grid or detailed list with pagination support for large collections (1000+ files).
- ▶️ **Built-in Player:** Playback of video and audio, viewing images and GIFs without leaving the app. Supports slideshow and full-screen zooming.
- 🧩 **Default Player Integration:** Optional playback toggles let Fast Media Sorter & Organizer act as a system media handler for open/share intents (ACTION_VIEW / ACTION_SEND), and route hardware media-button wake events to the audio playback service.
- 🎛️ **Hardware Button Support:** Steering wheel controls, headset buttons, and physical media keys (Play/Pause, Next, Previous) are fully supported via the background audio service - no screen interaction required.
- 📻 **Internet Streams (Streams screen):** Play internet radio (http/https, Icecast/Shoutcast with ICY now-playing), HLS/DASH streams, and RTSP sources directly from a dedicated Streams screen. Add URLs manually, import a `.m3u` playlist, or download a curated Fast Media Sorter & Organizer catalog. Pin favourites to the top; filter by category and language. Inline audio: radio plays from the list via a sticky bottom mini-control while the list stays scrollable. Video and RTSP open in the fullscreen player. Available in Standard, Legacy, VR and noLegal; absent in Lite and Photos. A separate stream player of the same family, [StreamsPlayer for Android](https://play.google.com/store/apps/details?id=com.sza.streamsplayer), plays streams and live broadcasts on its own.
- 🎵 **Lyrics Support:** View song lyrics for the currently playing track. A `.lrc` file with the same name next to the song gives timed lyrics that highlight the current line; without one, the app searches by metadata (Artist/Title) using `api.lyrics.ovh`, with fallback to filename parsing. While music plays in the background, Browse shows a now-playing bar with the track and pause and stop buttons.
- 🎶 **Slideshow Background Music:** Play background music during image slideshows. Select any audio resource as your music source, with random track playback, volume control, and track name display. Tap the track name to skip to a different random track. Works seamlessly with network and cloud files.
- ✏️ **Image Editing:** Rotate, flip, apply filters (grayscale, sepia, negative), adjust brightness/contrast/saturation - for both local and network files.
- 🏷️ **Rename Files:** Rename one file, or a whole selection at once by a name pattern - `{name}` keeps the old name, `{n}` or `{nnn}` adds a counter - with extensions kept and a preview in the file list.
- 🗂️ **Binary Files Support:** View and manage binary files (ZIP, RAR, APK, ISO, EXE, DLL, etc.) with generated thumbnails showing file extensions. Context menu with Share/Open With/Copy/Move/Rename/Delete. Available only in "All Files mode".
- ⌨️ **Keyboard, Mouse & Gamepad:** Full keyboard, mouse, and gamepad input across all screens - Browse, Player, Settings, dialogs. Fully remappable via Settings → Management → Controls & Keybindings; press F1 on any screen for a per-surface help overlay. D-pad list navigation; right-click context menu and hover effects for mouse.
- 🔍 **Sorting and Filtering:** Order files by name, date, size, and duration. Apply filters for quick search. Support for hidden files (starting with `.`) with dedicated toggle.
- ↩️ **Undo & Trash:** Ability to undo the last action (copy, move, delete) with soft-delete to `.trash/` folder. Includes "Empty Trash" functionality for resources.
- 🎨 **Modern Interface:** Support for light and dark themes, intuitive controls, Material Design 3.
- 💾 **Smart Caching:** Two-stage video metadata loading (1MB initial, 5MB extended) and configurable thumbnail cache (2GB default, up to 16GB).
- 📄 **Document Viewer:** Built-in viewer for Text files (.txt, .md, .log, .json, .xml) and PDF documents with zoom, pan, and gesture navigation.
- 📚 **EPUB E-Book Reader:** Native EPUB reader with chapter navigation, table of contents, font size control, in-book search, and dark/light theme support. Works with local and network files.
- 📥 **Download & Open:** Download network files (SMB/SFTP/FTP) to local storage and open them in external apps with progress tracking.
- 🌐 **Auto-Translation:** Instantly translate text from images, PDFs, and text files fully on-device: **Tesseract** reads the text in Latin and Cyrillic scripts, and Google ML Kit translates it. Shows the translation either as separate text or as **blocks painted over the original text** right on the image.
- 📱 **Widget Support:** Over a dozen home-screen widgets covering a wide range - resource shortcuts, media players, camera capture, calculators, scheduled tasks, favorites, mini-games, and more. Browse the full selection in your launcher's widget picker.
- 🏠 **Home-Screen Mode:** Let the app be your device's home screen (Standard and noLegal builds): its own desktop with resource shortcuts that open straight into browse, slideshow or play, resizable gadgets like a clock and weather, contact cells that work even without the contacts permission, an app grid, and a taskbar. Turn it off at any time and Android restores your previous home screen.
- ⏰ **Scheduled File Operations:** Automate file operations (Copy/Move/Delete) using time-based rules with flexible filters and background execution.
- 👆 **Advanced Gestures:** Smart zoom controls (2x/3x/4x) for images and intuitive touch zones for file navigation.
- 📸 **Save Frame:** Capture the current video frame as a PNG or JPG snapshot and save it to any configured resource - local or network. Output format and destination resource are set in Video Settings.
- 🖨️ **Print:** Send documents (PDF, TXT) and images to a printer directly from the built-in player. Network and cloud files are cached locally before printing.
- ⬇️ **Stream Offload:** Download a network file to local cache with a real-time progress dialog before or during playback. An optional cleanup prompt reclaims storage afterward.
- 🔊 **DTS/DTS-HD Audio:** DTS and DTS-HD audio tracks are decoded in software via a custom FFmpeg build - no special hardware required.
- 🎨 **Video Color & Brightness:** Adjust Hue and Brightness in real time using Media3 GPU effects. Settings persist across video files during the session.
- 📤 **Share to Fast Media Sorter & Organizer:** Receive files from any app via the standard Android Share sheet and copy them to a selected resource with a single tap.
- 📷 **Camera Capture in Browse:** Take a photo with the device camera and save it directly to the current resource - local or network - without leaving the app.
- 🔗 **Link Auto-Download:** Share any http(s) URL to the app via the Android Share sheet; the media file is downloaded and saved to a selected resource automatically.
- 👁️ **Single-Eye 3D Mode:** Crop stereo (SBS/OU) content to one eye for comfortable viewing on flat screens; works for both video and images.
- 📲 **Screen Capture & Recording:** Left-edge gesture strip for screenshots, quick photos, crop-and-share, and screen/voice/video recording without leaving the current file.
- 📊 **Usage Statistics (opt-in):** Local dashboard of files sorted, space freed, and playback time - nothing leaves the device unless you export it.
- 🧹 **Duplicate Finder & Size Cleanup:** Content-based duplicate scan (size, quick hash, SHA-256) with manual or automatic delete, plus a delete-by-size sweep.

## Supported Media Formats 🎞️

Fast Media Sorter & Organizer supports a wide range of formats:

- **Images:** JPG, JPEG, PNG, GIF, BMP, WEBP, HEIC, HEIF
- **Video:** MP4, MKV, MOV, WMV, FLV, WEBM, M4V, 3GP, MPG, MPEG
- **Audio:** MP3, FLAC, AAC, OGG, M4A, WMA, OPUS, DTS, DTS-HD
- **Documents:** TXT, MD, LOG, JSON, XML, PDF, **EPUB**
- **Binary Files** (All Files mode): ZIP, RAR, 7z, TAR, GZ, ISO, DMG, IMG, APK, EXE, DLL, SO, and 60+ other formats

## Usage Scenarios 💡

Here are a few ways Fast Media Sorter & Organizer can help you:

### 1. 📸 Organizing Camera Photos

Connect your phone or open a local camera folder. Set up a "Best Photos" destination folder. Open the viewer, quickly swipe through thousands of photos, and tap the destination button to instantly copy the best shots.

### 2. 🏠 Network Backup (NAS)

Add your home NAS via SMB. Browse your local media files. Select multiple files or a range, and "Move" them to your NAS for safe keeping, freeing up space on your device.

### 3. ☁️ Cloud Management

Connect your Google Drive, Dropbox, or OneDrive account. Browse your cloud files without downloading them all. Delete unwanted files or organize them into folders directly in the cloud.

### 4. 📺 Slideshow & Presentation

Open a folder with family photos or presentation slides. Hit "Play" to start a slideshow. Use the per-resource settings to adjust the slide duration to your liking.

### 5. ⭐ Managing Favorites

Mark important files with the star button while browsing. Later, tap the "Favorites" tab in the main menu to instantly access all your favorite files from all sources in one place - perfect for creating a curated collection of your best media.

### 6. 🎶 Slideshow with Background Music

Add your music collection as a resource. In **Settings → Media → Images**, enable **"Play music during slideshow"** and select your music resource. Now when you start a slideshow of your photos, your favorite tracks will play in the background. Tap the track name to skip to a different random song, creating the perfect ambiance for your photo presentations.

### 7. 🖼️ Digital Photo Frame on a Tablet

Turn any Android **tablet** into a beautiful always-on digital photo frame. Place it on a stand, connect to your home PC (SMB) or cloud storage - photos stream directly without occupying any local storage. Adjust the slide interval, keep the screen always on, add background music, and enjoy your memories. Even old, slow budget tablets work perfectly for this purpose - the app is optimized for low-resource continuous playback.

### 8. 🍿 Home Cinema & VR

Watch your favorite series stored on your PC or cloud directly on your phone or VR headset. No need to wait for copying or worry about free space. Just press play, and the next episode will start automatically.

**VR Headset Use Cases** - Fast Media Sorter & Organizer runs natively on Android-based VR headsets (Meta Quest, Pico, and similar) without any modifications:

- **🎬 Giant Virtual Cinema**: Open a video from your home NAS or cloud storage and watch it on a virtual screen the size of an entire wall. No need to copy gigabyte files to the headset - the app streams directly over your home network. When one episode ends, the next starts automatically.
- **🎵 Immersive Music Player**: Launch your music collection in the VR environment. The background audio service keeps music playing even when you switch between apps or open the VR home screen. Hardware headset buttons (play/pause, next track) work without touching the controller.
- **🖼️ Wall-Sized VR Photo Frame**: Turn your VR headset into an immersive photo experience - start a slideshow and your photos fill an enormous virtual wall around you. Pair it with background music for a cinematic, room-filling memories experience. Stream photos directly from your home PC or cloud so the headset storage stays free.

### 9. 🧹 Download Organizer

Downloads folder cluttered? Open it in the source panel, set up destination buttons for "Documents", "Images", and "Installers". Quickly scan through files, preview them, and sort them into the right places with a single tap. You can even sort files directly on your network computer using your phone as a remote control.

### 10. 🚗 In-Car Music with Android Head Unit

Install Fast Media Sorter & Organizer on your Android-powered car stereo or head unit. Add USB drive or SD card music folders - or use the built-in **All Music** virtual resource to instantly access your entire collection with zero setup. Hardware media buttons (steering wheel controls, volume knobs) work seamlessly via the background audio service: play/pause, next/previous track, all without touching the screen. The app remembers playback position and resumes automatically on startup.

With the **Streams** screen enabled, the same head unit also plays internet radio stations directly over mobile data or Wi-Fi - no separate radio app needed. Add any radio URL, or import a curated station catalog from the Extensions screen. The sticky mini-control shows the current ICY track name while the station list stays visible.

### 11. 📺 Media Center on an Android TV Box

Install Fast Media Sorter & Organizer on any Android TV box (Xiaomi Mi Box, Nvidia Shield, Amazon Fire TV, or a generic Android box). Connect to a home NAS over SMB, add Google Drive or Dropbox, or plug in a USB drive - all from one app. Control the full flow with a remote or Bluetooth keyboard: the D-pad moves focus, **OK** opens items, **Back** returns to the previous level, and **Backspace** moves one folder up in the browser. The remote's colored buttons map to common file actions (**Red** = Delete, **Green** = Copy, **Yellow** = Move, **Blue** = Rename). Start a fullscreen slideshow with background music on the TV, or switch to audio playback with album art and lyrics. No touchscreen is required.

## Documentation 📚

**🗺️ Documentation Map / Карта документации:** [View all docs / Все документы](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/docs/DOCS_MAP.md)

**🌐 Official Website:** [https://fastmediasorter.sza.od.ua/](https://fastmediasorter.sza.od.ua/)

### Canonical Sources (Single Source of Truth)

The following files should be treated as the authoritative sources for user-facing details:

- [Complete Feature List](FEATURES.md)
- [Documentation Map](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/docs/DOCS_MAP.md)
- [Product History](PRODUCT_HISTORY.md)
- [Downloads (EN)](DOWNLOADS.md)
- [How-To Guides](HOW_TO.md)
- [Program Limitations](LIMITATIONS.md)
- [Quick Start Guide](QUICK_START.md)
- [Terms of Service](TERMS_OF_SERVICE.md)

Detailed guides are available in multiple languages:

**🇺🇸 English:**

- [Product History](PRODUCT_HISTORY.md)
- [How-To Guides](HOW_TO.md)
- [Launcher Web Portal](launcher/index.md)
- [Wear OS Web Portal](wear/index.md)
- [Quick Start](QUICK_START.md)
- [FAQ](FAQ.md)
- [Troubleshooting](TROUBLESHOOTING.md)
- [Program Limitations](LIMITATIONS.md)
- [Downloads Guide](DOWNLOADS.md)
- [Complete Feature List](FEATURES.md)

**🇷🇺 Русский:**

- [История продукта](PRODUCT_HISTORY-ru.md)
- [Руководства](HOW_TO-ru.md)
- [Быстрый Старт](QUICK_START-ru.md)
- [FAQ](FAQ-ru.md)
- [Устранение неполадок](TROUBLESHOOTING-ru.md)
- [Ограничения программы](LIMITATIONS-ru.md)
- [Скачивание сборок](DOWNLOADS-ru.md)

**🇺🇦 Українська:**

- [Історія продукту](PRODUCT_HISTORY-uk.md)
- [Посібники](HOW_TO-uk.md)
- [Швидкий Старт](QUICK_START-uk.md)
- [FAQ](FAQ-uk.md)
- [Вирішення проблем](TROUBLESHOOTING-uk.md)
- [Обмеження програми](LIMITATIONS-uk.md)
- [Завантаження збірок](DOWNLOADS-uk.md)

**Technical / Developer Docs:**

- [Architecture Overview](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/docs/ARCHITECTURE.md)
- [DevOps & Build Scripts](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/docs/DEV_OPS.md)
- [Technology Stack](TECH_STACK.md)
- [Wear OS Documentation](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/docs/WEAR_OS_QUICK_START.md)
- [Open Source Components](OPEN_SOURCE.md)

## Wear OS Companion ⌚

Fast Media Sorter & Organizer includes a full-featured Wear OS standalone app and phone companion designed for smartwatch form factors.

- Browse and play folders and favourites from the paired phone, the watch's own storage, and SMB/FTP/SFTP shares the watch reaches directly over Wi-Fi
- Cloud resources stay on the phone - the watch has no cloud client of its own; a cloud file reaches it only when you send it from the phone with "Send to.."
- Move files between the phone and the watch, broadcast live from the watch, and use small built-in tools (calculator, network monitor, mini-game) without opening the phone app
- UI and runtime behavior optimized for round and compact displays
- Dedicated web portal, setup guides, and troubleshooting for watch workflows

Media, network shares and file transfer are in the full version of the watch app (direct APK). The Google Play version is a small first release - calculator, stopwatch, mini-game and settings; the [Wear OS portal](wear/index.md) marks what each version has.

There is also a separate, free watch face for Wear OS 6 and newer: [FastMediaSorter Watch Face](https://play.google.com/store/apps/details?id=com.sza.fastmediasorter.watchface). It shows a large time, the date, waves and drifting particles, battery bars, and up to eight round buttons for Fast Media Sorter & Organizer shortcuts or other watch data; the buttons appear together with the FastMediaSorter watch app. Install it from Google Play on the watch (search for FastMediaSorter), or open its page on the watch from the Wear settings in the phone app.

Wear OS documentation:

- 🌟 **[Wear OS Web Portal](wear/index.md)** - Complete feature showcase, screenshots, and app store downloads
- [Wear OS Quick Start](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/docs/WEAR_OS_QUICK_START.md) - Step-by-step pairing and setup guide
- [Wear OS Setup](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/docs/WEAR_OS_SETUP.md) - Module architecture and companion bridge configuration
- [Wear OS section in Features](FEATURES.md#6-a-companion-on-the-watch)

## Build Instructions

### Requirements

- Android Studio Hedgehog (2023.1.1) or newer

- JDK 17+
- Android SDK 35
- Minimum Android version: 8.0 (API 26) for Standard/Lite/Photos/VR/noLegal; 7.0 (API 24) for Legacy

### Build

1. Clone the repository:

    ```bash
    git clone https://github.com/SerZhyAle/FastMediaSorter_mob_v2.git
    cd FastMediaSorter_mob_v2
    ```

2. Open the project in Android Studio.
3. Wait for Gradle synchronization to complete.
4. Run the app on an emulator or physical device.

### Preferred Build Commands (Windows / PowerShell)

```powershell
.\build-debug.PS1
.\gradlew.bat :app_v2:assembleStandardDebug
.\gradlew.bat testStandardDebugUnitTest
.\gradlew.bat :app_v2:lintStandardDebug
```

### Built APKs 📦

After every successful build, the generated APK file is automatically copied to the `DOWNLOADS` folder in the project root with a timestamp. You can find all your build history there.

## Testing 🧪

Fast Media Sorter & Organizer uses **Maestro** for end-to-end testing to ensure app quality and reliability.

### Quick Test Run

```bash
# Install Maestro - macOS/Linux (Homebrew)
brew tap mobile-dev-inc/tap
brew install maestro

# Or Linux/macOS (curl)
curl -Ls "https://get.maestro.mobile.dev" | bash

# Windows (PowerShell as Administrator) - External: install.ps1 is the Maestro installer
Invoke-WebRequest -Uri "https://get.maestro.mobile.dev/install.ps1" -OutFile install.ps1
.\install.ps1  # External: Maestro installer
Remove-Item install.ps1  # External: Maestro installer

# Run smoke tests (2-3 minutes)
./maestro/run-tests.sh smoke    # Linux/macOS
.\maestro\run-tests.ps1 smoke   # Windows

# Or use shortcut
.\scripts\utils\run-maestro-smoke.ps1  # Windows
```

**Note**: DO NOT use `npm install -g maestro-cli` - that's a different, unrelated package!

### Test Suites

- **Smoke Tests** (`maestro/smoke/`): Core functionality tests (~2-3 min)
  - App launch and permissions
  - Local file browsing
  - Media playback
  - Image viewing

- **Critical Path Tests** (`maestro/critical/`): Essential operations (~1-2 min)
  - File operations (copy, move, delete)
  - Settings persistence

### Documentation

- 📚 [Quick Start Guide](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/maestro/INDEX.md)
- 📝 [Writing Tests](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/maestro/WRITING_TESTS.md)
- 🔍 [Test Examples](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/maestro/EXAMPLES.md)
- 🔧 [Troubleshooting](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/maestro/TROUBLESHOOTING.md)
- 📖 [Full Documentation](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/maestro/README.md)

### CI/CD Integration

Tests run automatically on every push via GitHub Actions. See [`.github/workflows/maestro-tests.yml`](../.github/workflows/maestro-tests.yml).

## First Steps (Quick Usage Guide) 🚀

1. **Adding a Folder (Resource):**
    - In the resource list, press the button with the "Plus" (+) icon to add a new resource.
    - Select the resource type (e.g., "Local Folder").
    - Use scanning or add the folder manually. After adding, it will appear in the list in the resource list.

2. **Viewing Files:**
    - Double-tap (or long press) on the added resource in the list.
    - The browse screen will open, where you will see all media files from this folder as a list or grid.
    - Use the buttons on the top panel for sorting, filtering, or switching view.

3. **Playback and Sorting:**
    - Tap on any file to open it in the full-screen player.
    - Use swipes left/right or touch zones for navigation between files.
    - For operations (copy, move), use the corresponding touch zones or buttons on the control panel.

4. **Configuring Destination Folders (Destinations):**
    - In settings, on the "Destinations" tab, you can specify up to 30 folders that will be used for quick sorting.
    - Alternatively, enable "Is Destination" in any resource's edit screen to add it to the quick sort list.
    - After that, buttons for quick copying or moving files to these folders will appear on the player screen.

## Technology Stack

- **Language**: Kotlin
- **Architecture**: Clean Architecture, MVVM
- **UI**: Android View System (XML), Material Design 3
- **Asynchrony**: Kotlin Coroutines & Flow
- **DI**: Hilt (Dagger)
- **Database**: Room 2.7.0
- **Navigation**: AndroidX Navigation Component
- **Media**: ExoPlayer (Media3 1.2.1)
- **Image Loading**: Glide 5.0.10 with custom NetworkFileModelLoader
- **Network Protocols**:
  - SMB: SMBJ 0.15.0 with BouncyCastle (transitive)
  - SFTP: JSch 0.2.26 (com.github.mwiede fork, Ed25519 built in)
  - FTP: Apache Commons Net 3.10.0
- **Cloud**: Google Drive API, OneDrive (MSAL), Dropbox API with OAuth 2.0
- **OCR & Translation**:
  - Tesseract4Android (Tesseract 5.3.x) - text extraction for Latin and Cyrillic scripts
  - Google ML Kit (Translation, Language Identification) - translation of the extracted text
- **Search & Lyrics**: api.lyrics.ovh (JSON API)

## Build Version

Version format: `Y.YM.MDDH.Hmm` (e.g., `2.60.1102.207` for 2026/01/10 20:07)

See [GitHub Releases](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/releases) for detailed release notes.

---

## Contributing 🤝

Pull requests are welcome. For major changes, please open an issue first to discuss what you would like to change.

## Contact 📧

- **Developer**: <sza@ukr.net>
- **Website**: [https://fastmediasorter.sza.od.ua/](https://fastmediasorter.sza.od.ua/)
- **GitHub Issues**: [https://github.com/SerZhyAle/FastMediaSorter_mob_v2/issues](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/issues)

## License 📄

Project legal information:

- [Terms of Service](TERMS_OF_SERVICE.md)
- [Privacy Policy](PRIVACY_POLICY.md)
- [Open Source Components](OPEN_SOURCE.md)
