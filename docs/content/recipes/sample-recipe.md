---
page_id: audio.music-playback-and-organization
title: How to Play and Organize Music Files
description: A practical cookbook recipe for playing, controlling playback order, and organizing music tracks across local and network storage.
category: Audio & Music
category_slug: audio
ticket: S2946
availability: SUPPORT_AUDIO
availability_note: All editions except Photos; background playback not in Lite
recipe_number: "01"
canonical_url: documentation/sample-recipe.html
noindex: true
ingredients:
  - "Fast Media Sorter & Organizer in any [edition](term:edition) except Photos."
  - "Audio permission granted so the app can read music files on your device."
  - "Local music files (MP3, FLAC, AAC, M4A, OGG, Opus, WAV, or MIDI)."
  - "(Optional) Local Wi-Fi network for streaming directly from a configured [network folder](term:network-folder) ([SMB / SFTP](page:network.smb-samba-shares))."
steps:
  - number: 1
    id: step-1
    title: Open Your Music Folder
    text: Launch Fast Media Sorter & Organizer. In the [resource list](term:resource-list), switch to the **Local** tab (or stay on **ALL**) and open **All Music**, a local music folder, or a configured [network folder](term:network-folder). The [file browser](term:file-browser) lists your tracks with file size, date, duration, selection checkboxes, and quick play and favorite buttons.
    image:
      src: assets/images/sample-step1.png
      alt: File browser opened on the Music folder showing audio tracks with checkboxes, file size, date, duration, and quick play and favorite buttons
      caption: "Figure 1: Music folder in the file browser with file size, date, duration, and selection checkboxes."
  - number: 2
    id: step-2
    title: Start Playback and Control the Queue
    text: |
      Tap any audio track to open the full-screen [audio player](term:audio-player) and start playback through the integrated Media3 engine:

      * **Progress and track navigation:** Drag the seek bar to jump within the track, or swipe left and right (or use the previous and next buttons) to move through the folder's audio files.
      * **Playback order:** Tap the repeat button on the left of the playback controls to cycle through **Loop list**, **Play through**, **Shuffle**, and **Repeat one**. The [queue](term:queue) follows the current folder's sort order.
      * **Background playback and Now Playing:** When you leave the player with music continuing in the background (not in Lite), the **[Now Playing](term:now-playing)** bar stays at the bottom of other screens. Tap it to open the **Now Playing** sheet with play/pause, previous/next, a seek bar, and the **Queue** list to jump directly to another track.
    image:
      src: assets/images/audio-playback-deck.png
      alt: Audio player showing track artwork, spinning vinyl indicator, title, seek bar, playback controls, and Copy to and Move to bars at the bottom
      caption: "Figure 2: Full-screen audio player with seek bar, playback controls, and Copy to.. / Move to.. bars."
    callout:
      type: tip
      title: Background Playback & Media Controls
      text: In all editions except Photos and Lite, Fast Media Sorter & Organizer continues playing in the background with notification and lock-screen controls, a Quick Settings tile, and Bluetooth headset media button support.
  - number: 3
    id: step-3
    title: Sort Tracks into Folders
    text: |
      You can organize tracks either while listening or in batches from the file browser:

      1. **While listening:** Tap **Copy to..** or **Move to..** at the bottom of the audio player and pick one of your configured [destinations](term:destination). Playback advances to the next track.
      2. **Batch selection in the file browser:** Tick the checkboxes next to the tracks or folders you want (or tick the first item and long-press the last to select a range).
      3. Tap **Copy** or **Move** in the bottom operations bar and choose a destination folder (or **Select Folder**).
    callout:
      type: warning
      title: Keep Large Network Transfers Running Reliably
      text: When copying or moving files across network shares (<span class="doc-link-term" data-term="SMB">SMB</span> or <span class="doc-link-term" data-term="SFTP">SFTP</span>), you can tap **Background** on the progress window, and excluding Fast Media Sorter & Organizer from aggressive vendor battery optimization helps long transfers finish without interruption.
next_recipes:
  - title: Playing and Organizing Music Files
    url: page:audio.playing-and-organizing-music
    badge: Audio
    badge_type: music
    description: Covers, lyrics, animated backgrounds, Chromecast, and sorting tracks while you listen.
  - title: Playback Order, Sleep Timer and Listening in the Background
    url: page:audio.playlists-and-audio-queues
    badge: Audio
    badge_type: music
    description: Shuffle, repeat, sleep timer, Now Playing bar, notification controls, and Quick Settings tile.
  - title: Setting Up SMB Streaming on Home NAS
    url: page:network.smb-samba-shares
    badge: Network
    badge_type: docs
    description: Stream your high-resolution FLAC library directly without filling your device storage.
---

<sub class="doc-stamp">26.12.01 21:06</sub>

Whether you have thousands of lossless FLAC tracks on an SD card or albums shared across a home <span class="doc-link-term" data-term="NAS">NAS</span> server, Fast Media Sorter & Organizer lets you browse, play, and sort your audio library without altering your physical folder hierarchy.
