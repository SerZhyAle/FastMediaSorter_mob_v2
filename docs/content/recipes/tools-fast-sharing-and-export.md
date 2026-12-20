---
page_id: tools.fast-sharing-and-export
title: Sending Files with the Send to.. Menu
nav_title: Sending files with Send to..
description: How the Send to.. menu picks its list of receivers, what each one does - Email, Telegram, WhatsApp, Instagram, Google Keep, Google Lens, Print, your paired watch and more - how to turn a receiver on or off, what happens for a file that lives on a network drive or in the cloud, how to grab a file from a link, and how to share an SFTP resource with another phone as a QR code.
category: OCR, Drawing & Sharing
category_slug: tools
ticket: S2957
availability: all
availability_note: All editions (details per step)
recipe_number: "04"
canonical_url: documentation/tools/fast-sharing-and-export.html
why: |
  Every app that can receive a picture or a file wants its own way in: a share button here, a copy-and-paste there, a different menu in every screen. Fast Media Sorter & Organizer keeps one list instead - the **Send to..** menu - and shows it from every screen where sending a file makes sense: the player, the file browser, the drawing editor.

  It is the app's own address book of places a file can go, not a copy of Android's system share sheet - "Other apps" is simply one more entry on the same list, next to your messenger, Google Keep, the printer and your own [resources](term:resource).
ingredients:
  - "Fast Media Sorter & Organizer in any [edition](term:edition): the Send to.. menu itself is in all seven - Standard, noLegal, Lite, Photos, Legacy and VR."
  - "The apps you want to send to (Telegram, WhatsApp, Instagram, Google Keep, Viber, Messenger, a short-video app) installed on this phone, for their row to appear."
  - "For sending straight to a watch: the Standard or noLegal edition with a paired Wear OS watch and its app open."
  - "For downloading a file before sending it: Standard, noLegal, Photos, Legacy or VR."
  - "For **Download by link** and sharing an SFTP resource as a QR code: see steps 6 and 7 for which editions carry each one."
steps:
  - number: 1
    id: open-menu
    title: Open the Send to.. menu
    text: |
      Wherever you see a share icon - the Share button in the [player](term:player)'s [command panel](term:command-panel), the [three-dots menu](term:three-dots-menu) on a file in the [file browser](term:file-browser), the overflow menu of the drawing editor - it opens the same **Send to..** list.

      If only one receiver can actually take the file, it is sent right away with no list to tap through. Otherwise a sheet lists every receiver that is turned on, available right now and able to handle that kind of file, always in the same order, ending with a permanent **Select resource..** row that copies the file to one of your resources instead of sending it anywhere.

      On a narrow player screen the Share button sometimes does not fit the bar; tap the overflow <img src="../../docs/icons/doc/ic_more_vert.png" alt="More actions" width="18" height="18" class="doc-inline-icon"> instead - the same receivers are there, one per row with its own icon.
    image_bookmark:
      shot_id: tools.send-to-bottom-sheet
      device_profile: phone
      screen_state: send-to-sheet-open
      alt: The Send to.. bottom sheet listing Email, Open in.., Print, Other apps and Select resource.. at the end
      caption: "The Send to.. menu."
      title: "Screenshot: Send to.. bottom sheet"
      desc: Send to.. sheet open over a photo in the player, several receivers visible, Select resource.. row at the bottom.
  - number: 2
    id: meet-receivers
    title: Meet the receivers
    text: |
      - **Other apps** - opens Android's own share picker; works with any file type and is always there.
      - **Open in..** - opens the file directly in another app on this device.
      - **Email** - attaches the file to a new email; offered once the phone has internet access.
      - **Print** - sends images, GIFs, PDFs, text and office documents to Android's print system.
      - **Telegram, WhatsApp, Viber, Messenger and a short-video app** such as TikTok - send straight to the installed app; each one is shown only when that app is actually on your phone, and falls back to Android's own picker if the direct hand-off fails.
      - **Instagram** - takes one image, video or GIF at a time; picking several files sends the first one, with a note that it applies only to the first file.
      - **Keep: image / Keep: text** - the two Google Keep receivers save a picture or a piece of text as a new Keep note; need the Keep app installed.
      - **Google Lens** - opens the picture in Lens for a visual search; needs Google's own services.
      - **Watch** - see step 4.
      - **Select resource..** - the row at the end of every list; copies the file to a destination resource (or a folder you pick) instead of sending it anywhere.

      A receiver whose app is not installed, or that you have turned off, simply is not in the list - there is nothing to tap that will not work.
    image_bookmark:
      shot_id: tools.send-to-receivers-photo
      device_profile: phone
      screen_state: player-send-to-sheet-photo-scrolled
      alt: The Send to.. list for a photo scrolled to its end, with the Keep image, Google Lens and Watch receivers and the Select resource.. row last
      caption: "Only the receivers that can take this file are listed."
      title: "Screenshot: Receivers for a photo"
      desc: Photo open in the player, Send to.. opened and scrolled to the end, Google Lens switched on.
  - number: 3
    id: toggle-receivers
    title: Turn a receiver on or off
    text: |
      Open **Settings**, the **Management** tab, and find the **Send file to..** card. Every receiver has its own switch and a short help note explaining what it does. Turn one off and it stops appearing in every Send to.. list across the app, even if the app it points to is installed. What each switch does is described in the [settings reference](../../docs/SETTINGS_REFERENCE.html).
    image_bookmark:
      shot_id: tools.send-to-destinations-settings
      device_profile: phone
      screen_state: settings-destinations-send-commands
      alt: The Send file to.. card in the Management settings tab with a row of switches for Email, Telegram, WhatsApp, Google Lens and other receivers
      caption: "The Send file to.. card in Settings."
      title: "Screenshot: Send file to.. settings"
      desc: Settings, Management tab, Send file to.. card expanded, several switches visible, Google Lens off.
  - number: 4
    id: watch
    title: Send a photo, video or track straight to your watch
    text: |
      *Standard and noLegal editions, with a paired watch.*

      Pick **Watch** from the Send to.. list and whatever you have open - a photo, a GIF, a video or a track - opens on the watch itself, with no need to go looking for the same file on the small screen. A file kept on a network drive or in the cloud is downloaded first, with progress you can cancel by going back.

      The watch app has to be open on the watch for the file to arrive, and the phone tells you exactly what happened: opened on the watch, the watch is not reachable, the watch did not answer, the watch app is closed, the watch cannot show that type of file, or the file is over the 32 MB the watch accepts. Documents, text and EPUB files never offer the watch as a receiver.
    image_bookmark:
      shot_id: tools.send-to-watch-opened
      device_profile: phone
      screen_state: player-send-to-watch-opened-message
      alt: The player on the phone with the message that the photo was opened on the watch, after Watch was picked from the Send to.. list
      caption: "The phone tells you what happened on the watch."
      title: "Screenshot: Sent to the watch"
      desc: Photo open in the player, a paired watch with the app open, Watch picked from Send to..
  - number: 5
    id: remote-materialization
    title: Sending a file that lives on a network drive or in the cloud
    text: |
      *Standard, noLegal, Photos, Legacy and VR.*

      Sending a file straight from a [network folder](term:network-folder) or [cloud storage](term:cloud-storage) works the same as sending a local one - the app just needs a local copy first. You see a short "Downloading file for sharing.." message and a "Copying.." window with a progress bar (or a spinner for a server that does not report progress) and a Cancel button, and the receiver opens as soon as the copy is ready. Cancelling stops the download; a failure shows "Could not prepare the file for sharing." and nothing is sent.
    image_bookmark:
      shot_id: tools.send-to-network-download
      device_profile: phone
      screen_state: send-to-network-file-downloading
      alt: The Copying.. progress window with a progress bar and Cancel button, shown while a file from a network folder is copied to the phone before it is sent
      caption: "A network file is copied to the phone first."
      title: "Screenshot: Preparing a network file"
      desc: Browse on an SMB resource, a video sent through Send to.., download about 40 percent done.
    callout:
      type: tip
      title: Where the progress goes for a bigger job
      text: "A single Send to.. download shows its own small dialog. Copying or moving a whole batch of files works the same way in the background - see [Background transfers and their progress](page:storage.background-transfers)."
  - number: 6
    id: download-by-link
    title: Grab a file from a link
    text: |
      *Standard, Lite, Photos and Legacy.*

      When link auto-download is switched on, the main menu shows **Download by link**. Tap it and a **Link to download** box opens, already filled in with whatever is on your clipboard - paste or type a different one if you need to. The file downloads the same way any link handed to the app does, straight into your chosen folder.
    image_bookmark:
      shot_id: tools.download-by-link-dialog
      device_profile: phone
      screen_state: main-menu-download-by-link-dialog
      alt: The Link to download box filled in with a link taken from the clipboard
      caption: "The link from the clipboard is already filled in."
      title: "Screenshot: Download by link"
      desc: Resource list, link auto-download on, Download by link tapped with a link on the clipboard.
  - number: 7
    id: sftp-qr-share
    title: Share an SFTP resource as a QR code
    text: |
      *Standard, Photos, Legacy and VR.*

      Open the three-dots menu of an SFTP [resource](term:resource) - one you added yourself, or one shared by the [Windows companion](term:windows-companion) - and tap **Share access..**. The **Share SFTP access** window offers **Do not include the password**, then two ways to hand it over:

      - **Share** - creates a small access file and opens the system share sheet with it, the same way you would send any file.
      - **Show QR** - shows a QR code on screen instead: "Scan to add the resource", with the hint "In Fast Media Sorter & Organizer: Add resource -> Scan QR."

      On the other phone, tap **Add** in the resource list and, under **Import a ready configuration**, tap **Import by barcode** and point the camera at the code - the resource arrives fully set up, exactly like importing a Windows companion configuration.
    image:
      src: assets/images/network/sftp-ftp-servers-share-access.png
      alt: The Share SFTP access screen with the password warning, the Do not include the password checkbox and the Share button
      caption: "Share access to a folder, password optional."
    callout:
      type: warning
      title: The file and the code both carry your password
      text: "Unless you tick **Do not include the password**, anyone with the file or a photo of the code can open the server. If it is on your home network, the app also warns that only someone on the same network can actually connect."
outcome: |
  One list, everywhere a file can be sent from, with every receiver named for what it really is, a switch to turn each one on or off, honest progress when a file has to come from the network or the cloud first, a shortcut to grab a file from a link, and a QR code to hand an SFTP server to another phone in seconds.
tips:
  - "**A shared link with auto-download on** opens the share screen and shows the download progress dialog properly - receiving such a link no longer closes the share screen with an error."
  - "**Want the full picture on backing up and restoring your whole resource list?** See [Sharing and backing up your resources](page:storage.sharing-and-backing-up-resources) - it covers the Windows companion, Google Drive backups and moving everything to a new phone."
  - "**Sending something you just drew or annotated?** The drawing editor's own overflow menu opens this same Send to.. list - see [Drawing and writing on pictures](page:tools.drawing-and-image-markup)."
  - "**A receiver you expected is missing?** Check its switch in step 3 first, then make sure the app it needs is actually installed."
  - "**A link download failed?** If you have more than one saved sign-in for that site, the failure notification offers **Choose account**, so you can try again with another one."
next_recipes:
  - title: Drawing and writing on pictures
    url: page:tools.drawing-and-image-markup
    badge: Tools
    badge_type: docs
    description: Draw, write and crop on a picture, then send the result from here.
  - title: Sharing and backing up your resources
    url: page:storage.sharing-and-backing-up-resources
    badge: Storage
    badge_type: other
    description: Move your whole list of resources to another phone, or back it up to Google Drive.
  - title: Background transfers and their progress
    url: page:storage.background-transfers
    badge: Storage
    badge_type: other
    description: What a bigger copy, move or download looks like while it runs.
---

<sub class="doc-stamp">26.12.20 04:25</sub>

One Send to.. menu reaches every receiver the app knows - messengers, Google Keep, Lens, Print, your paired watch and your own [resources](term:resource) - with a switch for each one, honest progress for network and cloud files, a shortcut to download by link, and a QR code to hand an SFTP server to another phone.
