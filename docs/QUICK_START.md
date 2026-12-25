---
layout: doc
title: "Quick Start Guide - Fast Media Sorter & Organizer"
description: "A short first-run guide to Fast Media Sorter & Organizer: pick an edition, grant access, add your first folder or share, then start browsing and playing."
permalink: /docs/QUICK_START.html
---
<sub class="doc-stamp">26.12.10 19:21</sub>

<a id="-quick-start-guide---fastmediasorter-v2"></a>

<a id="-quick-start-guide---fast-media-sorter--organizer"></a>

# Quick Start Guide - Fast Media Sorter & Organizer

*Get started in 5 minutes! Simple guide for beginners.*

---

## Choose Your Flavor 📱

Fast Media Sorter & Organizer ships **five flavors for everyday phones and tablets** - Standard, Lite, Photos, Legacy, FOSS - plus **three headset and sideload builds**, VR, XR and noLegal. Eight in total; the exact capability grid is generated from the build in [FLAVOR_MATRIX.md](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/blob/main/docs/FLAVOR_MATRIX.md). Pick the one that fits your needs:

| Flavor | Best For | Key Features |
|--------|----------|--------------|
| **Standard** ⭐ | Everyone | Full features: videos, photos, audio, documents, cloud storage, translation + internet radio / Streams |
| **Lite** | Smaller downloads | Photos, videos and local audio files; no cloud, no network folders, no Internet Streams, no documents or translation, and audio stops when the app leaves the foreground |
| **Photos** | Photo enthusiasts | Images only, with cloud storage and network folders; no video, no audio, no Streams |
| **Legacy** | Older Android (API 24+) | Full media + SMB/FTP/SFTP and cloud; built for older Android (API 24+) |
| **FOSS** | F-Droid users | Videos, photos, audio, documents and EPUB from the device and from SMB/FTP/SFTP; no proprietary SDKs, so no cloud, no Streams, no OCR and no translation |
| **VR / noLegal** | XR headset / sideload | VR is the Store-clean headset build; noLegal is the sideload build that adds the immersive player and sideload-only extras |

**👉 Most users should download the "Standard" flavor for the complete experience.**

---

## First Launch: Choose Your Device Profile (30 seconds) 🧭

The welcome flow opens by stating what the app is, as **roles** rather than a sample of features: on builds that ship the launcher, a **home screen** that runs the whole device and an invitation to make it yours; a **file manager**; a **player** of photos, video, music, GIFs, documents and text; a **reader** of sources on the device, on the network and in the cloud; **streams** where the build carries them; **one-tap sorting**; and, on a build with the watch companion, the **watch app** itself. Each tile names the concrete protocols and services it means - SMB, FTP, SFTP, Google Drive, OneDrive, Dropbox - and lists only what your build can actually open, so what you read there is true for the flavor in your hands.

On the very first launch, right under the language picker, the welcome screen asks **how you'll use this device**. Pick a profile and the app starts with sensible defaults for that style - layout, thumbnails, fullscreen, keep-screen-awake, background audio, delete/move confirmations, the reading view, link downloads, player controls, the streams start-up view and, where the launcher is available, the desktop itself. It's a one-time starting preset, not a lock - you can change anything afterwards.

- 🎯 **Recommended badge:** the app guesses a likely profile for your device and marks it **(Recommended)**. If it guessed right, you barely have to do anything.
- ⏭️ **Skip:** in a hurry? **Skip** simply applies the recommended profile. No wrong answer here.
- ⚙️ **Change it later:** **Settings → General → Device profile**. Switching there shows a quick **warning** that names exactly how many settings the new profile will overwrite, and asks you to confirm. Nothing changes until you say yes. A profile that would overwrite nothing is applied without asking.
- 🧩 **Other / Custom:** keeps your current settings exactly as they are. No preset applied - handy if you like tuning things by hand.
- ⬆️ **Upgrading from an older version?** Your profile shows as **Other** and your previous settings are kept untouched - no preset was auto-applied. Want one anyway? Pick a profile in Settings.
- 🎚️ **Next - pick what the app does:** after the profile, a quick screen lets you switch capabilities on or off (file manager, audio, video, documents, text recognition, translation). Optional parts download right there and turn on the moment they finish - all changeable later in Settings.

**The 11 profiles:**

- 📱 **Personal smartphone** - touch layout, background sync, default security confirmations
- 🖥️ **Tablet &amp; desktop mode** - tablets, Chromebooks, Samsung DeX; grid layout, large thumbnails, multi-window browsing
- 📺 **TV / media box** - DPAD/remote navigation, large buttons, no tiny touch controls
- 🚗 **Car head unit** - extra-large buttons, screen stays on, playback over file ops
- 🎬 **Media player** - photos, videos, music with slideshow and resume
- 🖼️ **Photo frame** - opens straight into a slideshow; file ops step aside
- 🎞️ **Video player** - quick video playback and thumbnails
- 🎵 **Audio player** - background audio and the now-playing screen
- 📚 **E-book reader** - PDF, EPUB, and text reading
- 🥽 **VR headset** - 3D/360° layouts and immersive controls on supported hardware
- 🧩 **Other / Custom** - keeps default settings unchanged, no preset applied

---

## Step 1: Add Your First Folder (30 seconds)

1. **Open the app** - you'll see the resource list
2. **Tap the "+" button** (bottom-right corner)
3. **Select "Local Folder"** (or Network/Cloud)
4. **Choose a folder**
5. **Done!** The folder appears in your list

> 💡 **Tip:** For Network drives (SMB), use the new **"Scan Network"** button to find devices automatically!

---

## Step 2: Browse Your Files (30 seconds)

1. **Tap on the folder** you just added (or long-press)
2. You'll see **all your media files** as thumbnails
3. **Switch views:**
   - Grid icon = see thumbnails
   - List icon = see file details

> 💡 **Tip:** Use the **filter button** (funnel icon) to show only photos, videos, or even **Text/PDF documents**.

---

## Step 3: View and Navigate (1 minute)

1. **Tap any photo/video** to open full-screen viewer
2. **Swipe left** = next file
3. **Swipe right** = previous file
4. **Pinch to zoom** on photos
5. **Tap screen** to show/hide controls

### Touch Zones (Screen Areas)

The screen is divided into 9 areas for quick actions:

```
┌─────────┬─────────┬─────────┐
│  BACK   │  COPY   │ RENAME  │
│   (1)   │   (2)   │   (3)   │
│         │         │         │
├─────────┼─────────┼─────────┤
│  PREV   │  MOVE   │  NEXT   │
│   (4)   │   (5)   │   (6)   │
│         │         │         │
├─────────┼─────────┼─────────┤
│ COMMAND │ DELETE  │  PLAY   │
│   (7)   │   (8)   │   (9)   │
│         │         │         │
└─────────┴─────────┴─────────┘
```

**Legend:**

1. Back | 2. Copy | 3. Rename
2. Prev | 5. Move | 6. Next
3. Cmds | 8. Del  | 9. Play

> 💡 **Enable overlay:** Settings → Player → "Always show touch zones overlay"

---

## Step 4: Sort Files Quickly (2 minutes)

**Setup Quick Sort folders:**

1. Go to **Settings** → **Management** → **Quick Sort destinations**
2. Tap **"Add to Quick Sort"**
3. Select folders where you want to sort files (e.g., "Best Photos", "Vacation")
4. **Each folder gets a number** (0-9) and color

**Now you can sort files instantly:**

1. While viewing a photo, **tap bottom-left corner** (COPY zone)
2. **OR tap the "1" button** on the command panel
3. File is copied to your Quick Sort folder #1!

---

## Step 5: Advanced Features (Optional)

### Network Drive (SMB / SFTP / FTP)

Tap **"+"** → **Network** → **SMB** or **SFTP / FTP**

- **SMB:** Use **"Scan Network"** to automatically discover your NAS and network devices. The app will search your local network and display available SMB shares.
- **SFTP/FTP:** Enter host IP, user, and password manually.

### Cloud Storage

Tap **"+"** → **Cloud Storage**

- Supports: **Google Drive**, **OneDrive**, **Dropbox**
- Tap "Sign in..", grant permissions, and pick folders.

### Favorites System

- **Tap the star icon** while viewing any file
- Access all favorites: Main menu → **Favorites** tab
- Works across all folders!

### Auto-Translation

- Enable in **Settings** → **Media** → **Other**
- Tap **Translate** button (A→文) when viewing Images/PDF/Text
- **Translation over the picture:** Turn on "Translation result in blocks" in settings to paint each translated line over the original text, right on the image

### EPUB E-Books

- Enable in **Settings** → **Media** → **Documents**
- Add folder with .epub files → Files will show "E" badge
- **Chapter navigation:** Swipe left/right or use prev/next buttons
- **Table of Contents:** Tap 📋 button for chapter list
- **Font size:** Use -A/+A buttons (6-144px range)
- **Search:** Tap 🔍 button to find text in the book
- **Dark/light theme:** Automatically adapts to app theme

### Slideshow Background Music

- Add a folder with audio files as a resource
- Go to **Settings** → **Player** → **Sorting, slideshow and playback order** → **"Play music during slideshow"**
- Select your music resource from the dropdown
- Start any slideshow - music plays automatically!
- **Tip:** Tap the track name during slideshow to skip to a different random track

### Keybinding Remapper

- Settings → **Management** → **Controls & Keybindings** - reassign any control to a different key, button, or gamepad input
- 70 built-in defaults; tap **Reset** to restore
- Press **F1** on any screen to view the active key bindings for that surface

### Camera Capture

- In Browse, tap the **camera button** in the toolbar to open the in-app camera and save straight to the current resource - local or network
- **Zoom:** tap a preset (0.5x/1x/2x..) or drag the slider for a precise level
- **Shooting scenario:** one button offers normal, night, portrait, selfie, macro, sport and document - only the ones your device can actually deliver
- **Tap to focus:** tap anywhere in the viewfinder to focus and set exposure right there
- **Photo or video:** switch modes right on the camera screen before you shoot

### Screen Capture & Edge Gestures

- Turn on **Settings → Management → Edge screen gestures → Gesture overlay**, then swipe from the left edge to take a screenshot, snap a photo, or start a screen/voice/video recording - see the edge-gestures scenario in [HOW_TO.md](HOW_TO.md) for details

### Link Auto-Download

- In any browser or messenger, share an `http(s)` link to Fast Media Sorter & Organizer via the Android Share sheet
- The app downloads the media file and saves it to your selected resource automatically
- By default it confirms each download first. To skip the question, turn on **Settings → Management → Download without asking** (off by default)

### Internet Streams (Radio & IPTV)

- Open **Streams** from the main window dropdown (or **Settings > Media > Streams** when it first appears).
- Tap **⋮** at the end of the toolbar: **Add stream** for a radio URL (http/https mp3/aac, HLS .m3u8, RTSP), or **Import from URL** for a `.m3u` playlist.
- The **Video**, **Audio** and **Own** buttons beside the search field split the list: Video and Audio show catalog and imported channels of that type, Own shows every channel you added by URL. Tap the lit button again to show all channels.
- Download the curated Fast Media Sorter & Organizer station catalog from the **Extensions** screen for a searchable, filterable library with topic and language chips.
- Radio plays inline via the sticky bottom bar - the station list stays visible. Video/RTSP streams open in the fullscreen player; Back returns to the list.
- **Available in Standard, Legacy, noLegal and VR. The Streams screen is absent from Lite and Photos - no protocol works there, because there is no entry point.**

### Home Screen Widgets

Fast Media Sorter & Organizer ships a variety of home-screen widgets. Long-press your home screen → Widgets → Fast Media Sorter & Organizer to browse them. Highlights include:

- **Resource Shortcut** - tap to instantly open any of your resources
- **Continue Reading** - launches the app straight into slideshow mode

---

## Common Questions

**Q: Where do deleted files go?**  
A: To `.trash/` folder in the same location. Use "Empty Trash" to permanently delete.

**Q: Can I undo a move operation?**  
A: Yes! Tap the "Undo" button (or bottom-right zone) within 5 seconds.

**Q: How to edit photos?**  
A: Open photo → Tap "Edit" button → Rotate, flip, filters, adjust brightness.

---

## Need Help?

- 📖 **Full documentation:** [README.md](README.md)
- ❓ **FAQ:** [FAQ.md](FAQ.md)
- 🔧 **Troubleshooting:** [TROUBLESHOOTING.md](TROUBLESHOOTING.md)
- 🐛 **Report issues:** [GitHub Issues](https://github.com/SerZhyAle/FastMediaSorter_mob_v2/issues)

---

**Next steps:** Explore Settings to customize slideshow speed, thumbnail size, and keyboard shortcuts!

