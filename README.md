<sub class="doc-stamp">26.12.11 12:41</sub>

<picture><source media="(prefers-color-scheme: dark)" srcset="assets/identity/out/readme-head-128-dark.png"><img src="assets/identity/out/readme-head-128.png" width="64" height="64" alt=""></picture>

# Fast Media Sorter & Organizer 🚀

![Kotlin](https://img.shields.io/badge/Kotlin-2.4.21-purple?style=flat-square&logo=kotlin)
![Android](https://img.shields.io/badge/Platform-Android-green?style=flat-square&logo=android)
![License](https://img.shields.io/badge/License-Apache_2.0-blue?style=flat-square&logo=apache)

**📖 Other Languages:** [🇷🇺 Русский](docs/README-ru.md) | [🇺🇦 Українська](docs/README-uk.md)

**📦 Download:** [GitHub Releases](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/releases/latest) · [Add to Obtainium](obtainium://add/https://github.com/SerZhyAle/FastMediaSorter_mob_v2)

Installing the APK directly? Android warns about a package it has not seen before - [why the warning appears, and what to tap](docs/INSTALL_TRUST.md).

## About the Project

**Fast Media Sorter & Organizer** is a complete shell for an Android device. It takes over the home screen, plays your media, opens live streams, launches your apps, talks to your watch, keeps an eye on the device, and manages every file you own - in local folders, on network drives (SMB, SFTP, FTP) and in cloud storage (Google Drive, OneDrive, Dropbox).

It is built on eight pillars: device shell, media player, live streams, app launching, a replacement for stock apps, a companion on the watch, device monitoring and a full file manager. Sorting files across all of those sources is where the app started, and it is still the foundation the rest is built on - but it is no longer the whole of it.

## Home Screen 🏠

Set Fast Media Sorter & Organizer as the home screen and the device starts in your layout: a desktop with your folders, clock, weather and live gadgets, a taskbar with a Start menu, pinned and recent apps, and every installed app one tap away. *(Standard / noLegal)*

| Desktop | Apps | Network Monitor |
|:-------:|:----:|:---------------:|
| <a href="assets/landing/en/home-screen.webp"><img src="assets/landing/en/home-screen.webp" width="200" alt="The launcher desktop with a clock, weather, a compass, media shortcuts and a taskbar at the bottom"></a> | <a href="assets/landing/en/apps.webp"><img src="assets/landing/en/apps.webp" width="200" alt="The list of installed apps with search and letter groups"></a> | <a href="assets/landing/en/monitor.webp"><img src="assets/landing/en/monitor.webp" width="200" alt="The network monitor listing every live connection of the device"></a> |

Guides: [Desktop](documentation/launcher/desktop-grid-and-icons.html) · [Gadgets](documentation/launcher/built-in-gadgets.html) · [Taskbar](documentation/launcher/taskbar-and-dock.html) · [Widgets](documentation/launcher/home-screen-widgets.html)

## What Fast Media Sorter & Organizer Replaces 🧩

Fast Media Sorter & Organizer is a complete shell for an Android device - home screen, media player, live streams, app launching, a companion on the watch, device monitoring and a full file manager in one app. That one app covers what normally takes a dozen separate tools.

**Home Screen & Apps**

- **Launcher** (stock launcher) - the app becomes the home screen: a desktop of gadgets and widgets, a taskbar along the edge you prefer, weather, clock and sensor cells, and a desktop that locks itself. *(Standard / noLegal)*
- **App drawer & quick launch** - every installed app on one screen, app shortcuts on a long press, and a quick-launch panel that mixes apps, tools, streams and resources. *(Standard / noLegal)*

**Viewing & Playback**

- **Video player** - video, Blu-ray TS/.m2ts, picture-in-picture, frame screenshots, Chromecast casting.
- **Audio player** - background playback, lyrics, MIDI, sleep timer, visualizations, notification controls.
- **Internet radio / IPTV player** - Streams screen plays http/https radio with ICY metadata, HLS/DASH VOD, and RTSP; curated catalog included. *(Standard / Legacy / VR / noLegal; absent in Lite and Photos)*
- **Gallery / image viewer** - images and GIFs, crop, filters, rotate.
- **PDF / EPUB reader** - books, chapter maps, themes, Read Aloud (TTS).
- **Slideshow / photo frame** - rotating photos with background music, plus a photo-frame widget.
- **TV media center** - D-pad, keyboard, mouse, gamepad, and TV-remote-friendly browsing and playback.
- **VR media player** - stereo SBS/OU, VR180, 360°, virtual cinema screen. *(VR edition)*

**Capture & Create**

- **Camera** (stock camera) - photo and video straight to a chosen local, network, or cloud folder.
- **Voice recorder** - voice notes plus a quick-record widget.
- **Drawing editor** - canvas, brushes, shapes, text, custom brush color and size.
- **Document / text scanner** - on-device OCR from the camera with area crop.

**Text & Utilities**

- **Text / Markdown editor** - edit `.txt`/`.md` with syntax highlighting and auto-save.
- **Translator** - fully offline translation.
- **Calculator** - built-in evaluation of expressions from selected text. *(basic)*
- **Cast to TV** - Chromecast for both video and audio.
- **Home-screen widget pack** - quick-launch and status widgets for recorder, camera OCR, scheduled tasks, now playing, and photo frame.
- **Settings backup tool** - export and restore app setup, sources, favorites, schedules, passwords, and sign-ins. *(app setup only)*

**Watch & Device**

- **Watch media app** - the Wear OS companion browses the phone's folders, plays audio, video and live streams on the wrist, and receives files from the phone. *(Standard / noLegal with a paired Wear OS watch)*
- **Device monitor** - the app's own network connections, a full system-information report and automatic power saving, without leaving the shell. *(network monitor: Standard / noLegal)*

**File Management**

- **File manager** - local, network, and cloud files in one place.
- **FTP/SFTP/SMB client** - network sources with SSH keys and host-key pinning.
- **Cloud clients** (Google Drive, Dropbox, OneDrive) - cloud drives as media sources.
- **Duplicate finder** - 3-phase Size -> Hash -> SHA-256 engine.
- **Recycle bin** - soft delete with one-tap restore.
- **Archive extractor** - ZIP extraction, including password-protected. *(basic)*
- **Download manager** - paste a link and save directly to a chosen folder.
- **Task scheduler** - scheduled file operations.

> *Honesty notes: the calculator and archiver are basic (evaluate-from-text / ZIP extraction), not full replacements. Settings backup covers the app's own setup, not full-device backup. The VR player is VR-edition only.*

## What's New in v2.61.2311.613 (December 2026)

**New:**
Personal access that links your devices once and opens their files anywhere, installation from Google Play on Android 7, one card per computer in My devices, scheduled operations and questions across your devices, stars and pins that match everywhere, playlists from a file, casting of a watched broadcast, a slideshow straight from a folder, text edits saved back to network and cloud folders, reading aloud with pause and stop, a save folder chosen on the camera screen, a clearer Tourist, page swipes over launcher gadgets, a watch that joins your devices by itself and plays music without gaps.

**Fixed:**
Network folders crashing the app on Android 7, the app icon opening the wrong screen, a lost place in the list after a subfolder, shared folders disappearing when unreachable, Windows system folders on remote drives, streams failing on one video decoder, stream search by words in another order, camcorder .MTS videos, Undo of auto-sort in picked folders, unsaved text dropped without a question, subtitles lost silently when trimming, repeated exports that could not be imported, cut calculator captions.

[Full release notes →](docs/WHATS_NEW.md)

## Previous Release: v2.61.1250.223 (November 2026)

**New:**
Notes with sync and send to Keep, a text editor with separate Save and Save and close, feedback with the log attached, external control from your other devices, broadcasts announced through Google Drive, Recent and Own in Streams with search by rubric, language changes without a restart, help from dialogs with a subject index, a first-step card, a gyroscope tile in Tourist, camera geotagging, media keys and number-key shortcuts, folder order by your language, a trash-aware delete confirmation, the FastMediaSorter mark on every surface, broadcast failover on the watch.

**Fixed:**
Live audio reconnecting after a server close, ended broadcasts recognised everywhere, the mini control after a finished track, a skipped transfer announced, the move result message, the Send to.. hint, the main list under the navigation bar, large-font settings, browse row names, no-match search, watch onboarding Back, shared folder guidance, audio player back-exit.

[Full release notes →](docs/WHATS_NEW.md)

---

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

- [Home Screen](#home-screen-)
- [What It Replaces](#what-fastmediasorter-replaces-)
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

Fast Media Sorter & Organizer ships **six editions** - four for everyday phones and tablets (Standard, Lite, Photos, Legacy) plus two headset and sideload builds, VR and noLegal. The exact capability grid is generated from the build in [FLAVOR_MATRIX.md](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/docs/FLAVOR_MATRIX.md):

| Edition | Description | Features |
|---------|-------------|----------|
| **Standard** | Full-featured version | Broadest feature set for media, documents, OCR, and integrations |
| **Lite** | Lightweight daily-use version | Local files only - video, audio and images; no network sources, cloud, documents or Streams |
| **Photos** | Image-centric version | Images only, with network sources and cloud; no video and no audio |
| **Legacy** | Compatibility-focused version | For Android 7 (API 24-25): the Standard features without the launcher, the Network Monitor, screen capture and the watch companion |
| **VR** | Store-clean headset build | Full media set for headsets; no Google Cast and no Wear OS companion |
| **noLegal** | Sideload build | Everything in Standard plus the OpenXR immersive player and sideload-only extras |

### Which Edition Should I Download?

- **Standard** ⭐ **(Recommended)**: Best default choice for most users
- **Lite**: Prefer this if you want a lighter package and simpler setup
- **Photos**: Prefer this for photo-first workflows
- **Legacy**: Nothing to choose - Google Play installs it on Android 7 from the same app page, and Standard on Android 8 and newer
- **VR**: Choose this for an XR headset - the store build without Cast and Wear support
- **noLegal**: Sideload only - pick it when you need the OpenXR immersive player

For exact feature-by-edition availability, use the canonical documentation:

- [Feature Inventory (canonical)](docs/FEATURES.md)
- [How-To (feature availability table)](docs/HOW_TO.md)
- [Quick Start (edition chooser)](docs/QUICK_START.md)
- [Program Limitations](docs/LIMITATIONS.md)

## Download 📥

📲 **[Get it on Google Play](https://play.google.com/store/apps/details?id=com.sza.fastmediasorter)**

<a href="https://github-store.org/app?repo=SerZhyAle/FastMediaSorter_mob_v2">
  <img src="https://raw.githubusercontent.com/OpenHub-Store/GitHub-Store/main/media-resources/ghs_download_badge.png" alt="Get it on GitHub Store" height="80" />
</a>

Available on GitHub Store - install, update, and discover apps directly from GitHub releases.

**Compiled APK files are NOT stored in this GitHub repository.** All builds are available on **Google Drive**:

🔗 **[Download All Builds from Google Drive](https://drive.google.com/drive/folders/1_U47It406WWQKaXkGGzNVPcKE4OPV0Jp?usp=sharing)**

| Edition | File Name | Description |
|--------|-----------|-------------|
| **Standard** | `FastMediaSorter_standard_release.zip` | Full features (Cloud, OCR, EPUB, Translation) |
| **Lite** | `FastMediaSorter_lite_release.zip` | Local media only (Videos, Audio, Images; no network, cloud, documents or Streams) |
| **Photos** | `FastMediaSorter_photos_release.zip` | Images only (with network and cloud support) |
| **Legacy** | Google Play | Android 7 (API 24-25), without the launcher, the Network Monitor, screen capture and the watch companion |

> **Note**: All builds are automatically uploaded to Google Drive after successful compilation.
>
> 🔐 **ZIP Password: `1`** (APK files are packaged as password-protected ZIP archives to bypass Google Drive restrictions)

## Screenshots 📱

| Home Screen | Apps | Network Monitor |
|:-----------:|:----:|:---------------:|
| <a href="assets/landing/en/home-screen.webp"><img src="assets/landing/en/home-screen.webp" width="200"></a> | <a href="assets/landing/en/apps.webp"><img src="assets/landing/en/apps.webp" width="200"></a> | <a href="assets/landing/en/monitor.webp"><img src="assets/landing/en/monitor.webp" width="200"></a> |
| **Main Screen** | **File Actions** | **Settings** |
| <a href="docs/images/Screenshot_20251109_000251.png"><img src="docs/images/Screenshot_20251109_000251.png" width="200"></a> | <a href="docs/images/Screenshot_20251109_000314.png"><img src="docs/images/Screenshot_20251109_000314.png" width="200"></a> | <a href="docs/images/Screenshot_20251109_000323.png"><img src="docs/images/Screenshot_20251109_000323.png" width="200"></a> |
| **Player View** | | |
| <a href="docs/images/Screenshot_20251114_184930.png"><img src="docs/images/Screenshot_20251114_184930.png" width="200"></a> | | |

Full-size images:

- [Home Screen](assets/landing/en/home-screen.webp)
- [Apps](assets/landing/en/apps.webp)
- [Network Monitor](assets/landing/en/monitor.webp)
- [Main Screen](docs/images/Screenshot_20251109_000251.png)
- [File Actions](docs/images/Screenshot_20251109_000314.png)
- [Settings](docs/images/Screenshot_20251109_000323.png)
- [Player View](docs/images/Screenshot_20251114_184930.png)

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
- 📻 **Internet Streams:** Dedicated Streams screen for internet audio and video sources - add URLs manually, import `.m3u` playlists, or download the curated Fast Media Sorter & Organizer station catalog. Inline audio: radio plays from the list via a sticky bottom mini-control showing ICY now-playing metadata; the list stays interactive. Video and RTSP open in the fullscreen player.
- 🎵 **Lyrics Support:** View song lyrics for the currently playing track. Automatically searches by metadata (Artist/Title) using `api.lyrics.ovh`, with fallback to filename parsing.
- 🎶 **Slideshow Background Music:** Play background music during image slideshows. Select any audio resource as your music source, with random track playback, volume control, and track name display. Tap the track name to skip to a different random track. Works seamlessly with network and cloud files.
- ✏️ **Image Editing:** Rotate, flip, apply filters (grayscale, sepia, negative), adjust brightness/contrast/saturation - for both local and network files.
- 🗂️ **Binary Files Support:** View and manage binary files (ZIP, RAR, APK, ISO, EXE, DLL, etc.) with generated thumbnails showing file extensions. Context menu with Share/Open With/Copy/Move/Rename/Delete. Available only in "All Files mode".
- ⌨️ **Keyboard & Mouse Support:** Full keyboard navigation (arrow keys, shortcuts like Ctrl+A/C/X, F2, F5, Delete, Backspace) and mouse support (right-click context menu, hover effects, focus indicators) for ChromeOS and desktop mode.
- 🔍 **Sorting and Filtering:** Order files by name, date, size, and duration. Apply filters for quick search. Support for hidden files (starting with `.`) with dedicated toggle.
- ↩️ **Undo & Trash:** Ability to undo the last action (copy, move, delete) with soft-delete to `.trash/` folder. Includes "Empty Trash" functionality for resources.
- 🎨 **Modern Interface:** Support for light and dark themes, intuitive controls, Material Design 3.
- 💾 **Smart Caching:** Two-stage video metadata loading (1MB initial, 5MB extended) and configurable thumbnail cache (2GB default, up to 16GB).
- 📄 **Document Viewer:** Built-in viewer for Text files (.txt, .md, .log, .json, .xml) and PDF documents with zoom, pan, and gesture navigation.
- 📚 **EPUB E-Book Reader:** Native EPUB reader with chapter navigation, table of contents, font size control, in-book search, and dark/light theme support. Works with local and network files.
- 📥 **Download & Open:** Download network files (SMB/SFTP/FTP) to local storage and open them in external apps with progress tracking.
- 🌐 **Auto-Translation:** Instantly translate text from images, PDFs, and text files using a **Hybrid OCR System** (Google ML Kit + Tesseract) for superior accuracy in both Latin and Cyrillic scripts. Shows the translation either as separate text or as **blocks painted over the original text** right on the image.
- 📱 **Widget Support:** Quick access to your favorite resources directly from your home screen with two widget types: **Resource Shortcut** (opens any saved resource instantly) and **Continue Reading** (launches slideshow mode immediately).
- ⏰ **Scheduled File Operations:** Automate file operations (Copy/Move/Delete) using time-based rules with flexible filters and background execution.
- 👆 **Advanced Gestures:** Smart zoom controls (2x/3x/4x) for images and intuitive touch zones for file navigation.
- 📸 **Save Frame:** Capture the current video frame as a PNG or JPG snapshot and save it to any configured resource - local or network. Output format and destination resource are set in Video Settings.
- 🖨️ **Print:** Send documents (PDF, TXT) and images to a printer directly from the built-in player. Network and cloud files are cached locally before printing.
- ⬇️ **Stream Offload:** Download a network file to local cache with a real-time progress dialog before or during playback. An optional cleanup prompt reclaims storage afterward.
- 🔊 **DTS/DTS-HD Audio:** DTS and DTS-HD audio tracks are decoded in software via a custom FFmpeg build - no special hardware required.
- 🎨 **Video Color & Brightness:** Adjust Hue and Brightness in real time using Media3 GPU effects. Settings persist across video files during the session.
- 📤 **Share to Fast Media Sorter & Organizer:** Receive files from any app via the standard Android Share sheet and copy them to a selected resource with a single tap.

## Supported Media Formats 🎞️

Fast Media Sorter & Organizer supports a wide range of formats:

- **Images:** JPG, JPEG, PNG, GIF, BMP, WEBP, HEIC, HEIF
- **Video:** MP4, MKV, MOV, WMV, FLV, WEBM, M4V, 3GP, MPG, MPEG
- **Audio:** MP3, FLAC, AAC, OGG, M4A, WMA, OPUS, DTS, DTS-HD
- **Documents:** TXT, MD, LOG, JSON, XML, PDF, **EPUB**
- **Binary Files** (All Files mode): ZIP, RAR, 7z, TAR, GZ, ISO, DMG, IMG, APK, EXE, DLL, SO, and 60+ other formats

## Usage Scenarios 💡

Here are a few ways Fast Media Sorter & Organizer can help you:

### 1. 📱 Home Screen Replacement (Launcher)

Set Fast Media Sorter & Organizer as the home screen and the device starts in your layout instead of the manufacturer's. Place folders, gadgets, contacts and app shortcuts on a desktop that keeps portrait and landscape apart, use the Start menu and the taskbar for recent and pinned apps, and open any installed app from the list with search and letter groups. Turn an old tablet into a wall panel showing the clock, the weather and your NAS photo folder. You can leave launcher mode whenever you want. *(Standard / noLegal)*

### 2. 📺 Media Centre on an Android TV Box

Install Fast Media Sorter & Organizer on any Android TV box (Xiaomi Mi Box, Nvidia Shield, Amazon Fire TV, or a generic Android set-top box). Connect to your home NAS over SMB, add Google Drive or Dropbox, or plug in a USB drive - all from the same app. Navigate entirely with a TV remote or Bluetooth keyboard: D-pad moves focus, **OK** opens items, **Back** goes up one level, **Backspace** jumps one folder up in Browse. Color keys map to the most common file operations (**Red** = Delete, **Green** = Copy, **Yellow** = Move, **Blue** = Rename). Start a slideshow with background music and run it full-screen, or play an audio queue while the screen shows cover art and lyrics. No touchscreen needed at any step.

### 3. 🚗 In-Car Music with Android Head Unit

Install Fast Media Sorter & Organizer on your Android-powered car stereo or head unit. Add USB drive or SD card music folders - or use the built-in **All Music** virtual resource to instantly access your entire collection with zero setup. Hardware media buttons (steering wheel controls, volume knobs) work seamlessly via the background audio service: play/pause, next/previous track, all without touching the screen. The app remembers playback position and resumes automatically on startup.

With the **Streams** screen, the same head unit plays internet radio stations over Wi-Fi or mobile data - no separate radio app required. Add any station URL or import the curated catalog from Extensions. The sticky bottom mini-control shows the current track name while the full station list remains scrollable and interactive.

### 4. 🖼️ Digital Photo Frame on a Tablet

Turn any Android **tablet** into a beautiful always-on digital photo frame. Place it on a stand, connect to your home PC (SMB) or cloud storage - photos stream directly without occupying any local storage. Adjust the slide interval, keep the screen always on, add background music, and enjoy your memories. Even old, slow budget tablets work perfectly for this purpose - the app is optimized for low-resource continuous playback.

### 5. 🍿 Home Cinema & VR

Watch your favorite series stored on your PC or cloud directly on your phone or VR headset. No need to wait for copying or worry about free space. Just press play, and the next episode will start automatically.

**VR Headset Use Cases** - Fast Media Sorter & Organizer runs natively on Android-based VR headsets (Meta Quest, Pico, and similar) without any modifications:

- **🎬 Giant Virtual Cinema**: Open a video from your home NAS or cloud storage and watch it on a virtual screen the size of an entire wall. No need to copy gigabyte files to the headset - the app streams directly over your home network. When one episode ends, the next starts automatically.
- **🎵 Immersive Music Player**: Launch your music collection in the VR environment. The background audio service keeps music playing even when you switch between apps or open the VR home screen. Hardware headset buttons (play/pause, next track) work without touching the controller.
- **🖼️ Wall-Sized VR Photo Frame**: Turn your VR headset into an immersive photo experience - start a slideshow and your photos fill an enormous virtual wall around you. Pair it with background music for a cinematic, room-filling memories experience. Stream photos directly from your home PC or cloud so the headset storage stays free.

### 6. 📺 Slideshow & Presentation

Open a folder with family photos or presentation slides. Hit "Play" to start a slideshow. Use the per-resource settings to adjust the slide duration to your liking.

### 7. 🎶 Slideshow with Background Music

Add your music collection as a resource. In Settings → Audio, enable "Slideshow Background Music" and select your music resource. Now when you start a slideshow of your photos, your favorite tracks will play in the background. Tap the track name to skip to a different random song, creating the perfect ambiance for your photo presentations.

### 8. ⭐ Managing Favorites

Mark important files with the star button while browsing. Later, tap the "Favorites" tab in the main menu to instantly access all your favorite files from all sources in one place - perfect for creating a curated collection of your best media.

### 9. 📸 Organizing Camera Photos

Connect your phone or open a local camera folder. Set up a "Best Photos" destination folder. Open the viewer, quickly swipe through thousands of photos, and tap the destination button to instantly copy the best shots.

### 10. 🏠 Network Backup (NAS)

Add your home NAS via SMB. Browse your local media files. Select multiple files or a range, and "Move" them to your NAS for safe keeping, freeing up space on your device.

### 11. ☁️ Cloud Management

Connect your Google Drive, Dropbox, or OneDrive account. Browse your cloud files without downloading them all. Delete unwanted files or organize them into folders directly in the cloud.

### 12. 🧹 Download Organizer

Downloads folder cluttered? Open it in the source panel, set up destination buttons for "Documents", "Images", and "Installers". Quickly scan through files, preview them, and sort them into the right places with a single tap. You can even sort files directly on your network computer using your phone as a remote control.

## Documentation 📚

**🗺️ Documentation Map / Карта документации:** [View all docs / Все документы](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/docs/DOCS_MAP.md)

**🌐 Official Website:** [https://fastmediasorter.sza.od.ua/](https://fastmediasorter.sza.od.ua/)

**📘 User Documentation:** [step-by-step guides for every feature, with search](https://fastmediasorter.sza.od.ua/documentation/)

**❓ In-app Help:** [a help page for each main screen](https://fastmediasorter.sza.od.ua/documentation/help/index.html) - inside the app the `?` button and F1 open the same pages without internet.

**🔁 Media Exchange Portal:** [which way fits you to move and open media between your own phone, watch, TV, VR headset and Windows PC](https://fastmediasorter.sza.od.ua/docs/media-exchange-portal/)

### Canonical Sources (Single Source of Truth)

The following files should be treated as the authoritative sources for user-facing details:

- [Complete Feature List](docs/FEATURES.md)
- [Documentation Map](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/docs/DOCS_MAP.md)
- [Product History](docs/PRODUCT_HISTORY.md)
- [Downloads (EN)](docs/DOWNLOADS.md)
- [How-To Guides](docs/HOW_TO.md)
- [Program Limitations](docs/LIMITATIONS.md)
- [Quick Start Guide](docs/QUICK_START.md)
- [Terms of Service](docs/TERMS_OF_SERVICE.md)

Detailed guides are available in multiple languages:

**🇺🇸 English:**

- [Product History](docs/PRODUCT_HISTORY.md)
- [How-To Guides](docs/HOW_TO.md)
- [Quick Start](docs/QUICK_START.md)
- [FAQ](docs/FAQ.md)
- [Troubleshooting](docs/TROUBLESHOOTING.md)
- [Program Limitations](docs/LIMITATIONS.md)
- [Downloads Guide](docs/DOWNLOADS.md)
- [Complete Feature List](docs/FEATURES.md)

**🇷🇺 Русский:**

- [История продукта](docs/PRODUCT_HISTORY-ru.md)
- [Руководства](docs/HOW_TO-ru.md)
- [Быстрый Старт](docs/QUICK_START-ru.md)
- [FAQ](docs/FAQ-ru.md)
- [Устранение неполадок](docs/TROUBLESHOOTING-ru.md)
- [Ограничения программы](docs/LIMITATIONS-ru.md)
- [Скачивание сборок](docs/DOWNLOADS-ru.md)

**🇺🇦 Українська:**

- [Історія продукту](docs/PRODUCT_HISTORY-uk.md)
- [Посібники](docs/HOW_TO-uk.md)
- [Швидкий Старт](docs/QUICK_START-uk.md)
- [FAQ](docs/FAQ-uk.md)
- [Вирішення проблем](docs/TROUBLESHOOTING-uk.md)
- [Обмеження програми](docs/LIMITATIONS-uk.md)
- [Завантаження збірок](docs/DOWNLOADS-uk.md)

**Technical / Developer Docs:**

- [Architecture Overview](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/docs/ARCHITECTURE.md)
- [DevOps & Build Scripts](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/docs/DEV_OPS.md)
- [Technology Stack](docs/TECH_STACK.md)
- [Wear OS Documentation](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/docs/WEAR_OS_QUICK_START.md)
- [Open Source Components](docs/OPEN_SOURCE.md)

## Wear OS Companion ⌚

Fast Media Sorter & Organizer includes a Wear OS companion app that has grown from a local-media viewer into a real second screen for your library.

- Browse and play your paired phone's folders and favourites, or the watch's own local storage, directly on Wear OS devices
- Send files between phone and watch, play live streams straight from the watch, and reach small built-in tools (calculator, network monitor, mini-game) without opening the app on your phone
- UI and runtime behavior optimized for small circular/compact screens
- Dedicated setup, build, and troubleshooting documentation for watch workflows

There is also a separate, free watch face for Wear OS 6 and newer: [FastMediaSorter Watch Face](https://play.google.com/store/apps/details?id=com.sza.fastmediasorter.watchface). It shows a large time, the date, waves and drifting particles, battery bars, and up to eight round buttons for Fast Media Sorter & Organizer shortcuts or other watch data; the buttons appear together with the FastMediaSorter watch app. Install it from Google Play on the watch (search for FastMediaSorter), or open its page on the watch from the Wear settings in the phone app.

Wear OS docs:

- [Wear OS Quick Start](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/docs/WEAR_OS_QUICK_START.md)
- [Wear OS Setup](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/docs/WEAR_OS_SETUP.md)
- [Wear OS Status](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/docs/WEAR_OS_STATUS.md)
- [Wear OS section in Features](docs/FEATURES.md#20-wear-os-companion-app)

## Build Instructions

Which module and which flavor you build, and how to switch between them: [Module Selection Guide](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/docs/MODULE_SELECTION.md).

### Requirements

- Android Studio Hedgehog (2023.1.1) or newer

- JDK 17+
- Android SDK 35
- Minimum Android version: 8.0 (API 26) for Standard/Lite/Photos/VR/noLegal; 7.0 (API 24) for Legacy; 6.0 (API 23) for FOSS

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
.\gradlew.bat assembleStandardDebug
.\gradlew.bat testStandardDebugUnitTest
.\gradlew.bat lintStandardDebug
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

# Windows (PowerShell as Administrator)
Invoke-WebRequest -Uri "https://get.maestro.mobile.dev/install.ps1" -OutFile install.ps1
.\install.ps1
Remove-Item install.ps1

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

- 📝 [Writing Tests](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/maestro/WRITING_TESTS.md)
- 🔍 [Test Examples](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/maestro/EXAMPLES.md)
- 🔧 [Troubleshooting](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/maestro/TROUBLESHOOTING.md)
- 📖 [Full Documentation](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/maestro/README.md)

### CI/CD Integration

Tests run automatically on every push via GitHub Actions. See [`.github/workflows/maestro-tests.yml`](.github/workflows/maestro-tests.yml).

## First Steps (Quick Usage Guide) 🚀

1. **Adding a Folder (Resource):**
    - On the main screen, press the button with the "Plus" (+) icon to add a new resource.
    - Select the resource type (e.g., "Local Folder").
    - Use scanning or add the folder manually. After adding, it will appear in the list on the main screen.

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
- **Database**: Room (version 6 with cloud provider support)
- **Navigation**: AndroidX Navigation Component
- **Media**: ExoPlayer (Media3 1.2.1)
- **Image Loading**: Glide 4.16.0 with custom NetworkFileModelLoader
- **Network Protocols**:
  - SMB: SMBJ 0.15.0 with BouncyCastle (transitive)
  - SFTP: JSch 0.2.26 (com.github.mwiede fork, Ed25519 built in)
  - FTP: Apache Commons Net 3.10.0
- **Cloud**: Google Drive API, OneDrive (MSAL), Dropbox API with OAuth 2.0
- **OCR & Translation**:
  - Google ML Kit (Text Recognition v2, Translation) for Latin scripts
  - Tesseract4Android (Tesseract 5.3.x) for high-accuracy Cyrillic OCR
- **Search & Lyrics**: api.lyrics.ovh (JSON API)

## Build Version

Version format: `Y.YM.MDDH.Hmm` (e.g., `2.60.1102.207` for 2026/01/10 20:07)

See [GitHub Releases](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/releases) for detailed release notes.

---

## Development Methodology 🧠

The AI-assisted development workflow behind this project - research-first investigation, strategic/tactical spec separation, slash-command pipelines, persistent agent memory, and mechanical anti-slop checks - is distilled into a portable, stack-agnostic toolkit:

🔗 **[Universal Agent Kit](https://serzhyale.github.io/universal-agent-kit/)** - a small "operating system" on top of AI assistants, released under MIT.

---

## Contributing 🤝

Pull requests are welcome. For major changes, please open an issue first to discuss what you would like to change.

## Contact 📧

- **Developer**: <sza@ukr.net>
- **Author's page**: [https://sza.od.ua](https://sza.od.ua)
- **Website**: [https://fastmediasorter.sza.od.ua/](https://fastmediasorter.sza.od.ua/)
- **GitHub Issues**: [https://github.com/SerZhyAle/FastMediaSorter_mob_v2/issues](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/issues)

## License 📄

Project legal information:

- [Terms of Service](docs/TERMS_OF_SERVICE.md)
- [Privacy Policy](docs/PRIVACY_POLICY.md)
- [Open Source Components](docs/OPEN_SOURCE.md)
