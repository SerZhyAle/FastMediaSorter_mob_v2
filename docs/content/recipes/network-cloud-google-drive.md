---
page_id: network.cloud-google-drive
title: Google Drive Integration
nav_title: Google Drive integration
description: Signing in to Google Drive and adding a Drive folder as a resource, the one Google Account card that also unlocks Drive backup, why the connection survives an app update, and the private Drive queue that carries files and settings to your other devices.
category: Network & Cloud
category_slug: network
ticket: S2950
availability: SUPPORT_CLOUD
availability_note: Standard, noLegal, Photos, Legacy, VR and XR - not Lite or FOSS. Play editions (Standard, Photos, Legacy, XR) use app-created Drive folders; sideload editions (noLegal, VR) browse any Drive folder. Needs a Google account.
recipe_number: "05"
canonical_url: documentation/network/cloud-google-drive.html
why: |
  Sign in to Google Drive once to keep cloud folders next to your local ones, back up your settings, and let your phone and tablet swap files through your own private corner of Drive. In Google Play editions (`standard`, `photos`, `legacy`, `xr`), the app uses Google's `drive.file` access and works with folders and files created by the app itself; in direct-download editions (`noLegal`, `vr`), it can browse any folder in your Drive.
ingredients:
  - "Fast Media Sorter & Organizer in the Standard, noLegal, Photos, Legacy, VR or XR [edition](term:edition) - not Lite or FOSS. See [The Six Editions](page:flavors.overview-and-comparison)."
  - "A Google account, and a browser installed that can handle the sign-in window (any everyday browser does)."
steps:
  - number: 1
    id: add-drive-folder
    title: Sign in and add a Drive folder
    text: |
      In the resource list tap **Add**, then **Cloud Storage** - "Tap on a provider to authenticate and select folders" - and choose **Google Drive** on the **Select Cloud Provider** screen. A sign-in window opens for your Google account; approve it, and the app shows "Signed in: " with your address.

      In Google Play editions (`standard`, `photos`, `legacy`, `xr`), the picker explains that the app sees only folders it created itself (`drive.file`). Tap **Create app folder**, confirm a name (suggested: `FastMediaSorter media`), and the folder is created inside the current folder and added as a [resource](term:resource) at once; you can then copy files into it from the app. Files uploaded to Drive from the website or a PC stay invisible in Play editions, even inside an app folder. If a previously saved non-app folder is no longer reachable, Browse shows a one-time notice with **Create app folder** and **Got it**.

      In direct-download editions (`noLegal`, `vr`), tap **Select Folder** and pick any [Drive](term:google-drive) folder you want to see in the app. Each folder you choose becomes a resource of its own, sitting in the resource list like a folder on the phone. If the sign-in window is closed or canceled, the app says so plainly and nothing is added; if a later check fails, it reports "Connection failed: " with the reason instead of a bare error.
    image_bookmark:
      shot_id: network.cloud-google-drive-select-folder
      device_profile: phone
      screen_state: google-drive-select-folder-picker
      alt: The Select Folder screen for Google Drive, showing the signed-in account's folder tree with one folder highlighted
      caption: "Pick the Drive folder you want to see in the app."
      title: "Screenshot: Google Drive Select Folder"
      desc: Add Resource, Cloud Storage, Google Drive chosen and signed in, Select Folder screen open with a folder tree, one subfolder highlighted.
  - number: 2
    id: google-account-card
    title: One sign-in, in one place
    text: |
      Open **Settings**, the **General** tab, and find the **Google Account** card, just above **Saved authorizations**. Signed out, it explains itself - "Sign in once to use Google Drive backup and add Drive folders without re-entering your account" - with a **Sign in to Google** button. Signed in, it reads "Connected as " and offers **Sign out**.

      If the connection ever needs refreshing, the card asks you to **Reconnect** instead of starting over, and if your phone has no browser Google's sign-in can use, it says so directly rather than failing silently. This account is shared by every Drive folder you add and by Drive backup below - sign in here once, and both are ready.

      The connection also survives an app update: it does not quietly drop just because a new version arrived, so you are not sent back to sign in again for no reason.
    image:
      src: assets/images/network/cloud-google-drive-account-card.png
      alt: The Google Account card in General settings showing Connected as, with the address hidden, and a Sign out button
      caption: "One Google Account card for Drive folders and Drive backup alike."
  - number: 3
    id: drive-backup
    title: Back up your settings to the same account
    text: |
      Once you are signed in, the same **Settings**, **General** tab gains **Backup settings to Google Drive** and **Restore settings from Google Drive**, in the **Backups, restore and settings export** card - a full copy of your settings, resources and Favorites, kept in your own Drive and restorable on any device signed in to that account. The full walk-through, including what exactly gets backed up, is in [Backing up your settings and keeping devices in sync](page:settings.backup-and-device-sync).
    image_bookmark:
      shot_id: network.cloud-google-drive-drive-backup
      device_profile: phone
      screen_state: network-cloud-google-drive-drive-backup
      alt: "Fast Media Sorter & Organizer screen showing Back up your settings to the same account"
      caption: "Back up your settings to the same account."
      title: "Screenshot: Back up your settings to the same account"
      desc: "App UI demonstrating Back up your settings to the same account (phone)."
  - number: 4
    id: cross-device-transfer
    title: Send files and settings to your other devices
    text: |
      Still in the **Backups, restore and settings export** card, **Pending device transfers** opens a private queue that runs entirely through your own Google Drive - nothing is shared with anyone else. From another one of your devices, sending a file (its action sheet's **Send to my device (Drive)** button) or settings (the queue's own **Send to my device (Drive)** button) uploads it there; open the same screen on this device and it is waiting for you.

      Each item can be picked up two ways: **Receive and keep in cloud** leaves the uploaded copy in Drive for a while longer, **Receive and delete from cloud** removes it once taken. A packet nobody picked up is dropped automatically after seven days, or right away with **Remove expired packets**.

      Turn on **Files via Google Drive** at the top of that screen to use the path via Google Drive. Sending a file then asks which of your devices gets it - one of them, or any of them - and tells you it is waiting until that device receives it. When a folder attached **From my devices** cannot be reached directly or through the exchange server, the error offers **Open via Google Drive**: the other phone answers from its shared folders the next time it checks Google Drive, so the list arrives after a short wait, and the files you pick are saved to the app incoming folder. A folder protected with a PIN stays locked on this path. **Check via Google Drive in the background** lets this phone answer every 15 minutes while the app is closed. One transfer carries up to 5 GiB and uses the space of your Google account; a watch gets such files through its phone.
    image_bookmark:
      shot_id: network.cloud-google-drive-pending-transfers
      device_profile: phone
      screen_state: pending-device-transfers-dialog-with-packet
      alt: The Pending device transfers dialog listing one waiting item, with Send to my device (Drive) and Remove expired packets buttons
      caption: "Files and settings, queued for your other devices through your own Drive."
      title: "Screenshot: Pending device transfers"
      desc: Pending device transfers dialog open, one packet listed, Send to my device (Drive) and Remove expired packets buttons visible.
outcome: |
  Your Drive folders (app-created folders in Google Play editions, or any chosen folder in direct-download editions) sit in the resource list like any other, one Google Account card covers both adding folders and backing up settings, the connection keeps working across app updates, and your own devices can hand files and settings to each other through a private queue in your Drive - nothing more, nothing shared with anyone else.
tips:
  - "**Canceled a sign-in by mistake?** The app says so in plain words and adds nothing - just tap Google Drive again to retry."
  - "**Looking for Dropbox or OneDrive instead?** See [Dropbox and OneDrive](page:network.cloud-dropbox-onedrive)."
  - "**Want the full backup and restore picture?** [Backing up your settings and keeping devices in sync](page:settings.backup-and-device-sync) covers the file-based backup too, not only Drive."
  - "**Adding network folders and cloud storage in general** is covered from the top in [Adding network folders and cloud storage as sources](page:storage.network-and-cloud-sources)."
  - "**Want one shared box for all your own devices?** The [media exchange portal](../../docs/media-exchange-portal/clouds.html) shows how Google Drive, Dropbox and OneDrive sit next to the other ways of moving media between your devices."
  - "**No Google sign-in on your device?** Without Google Play services - some TV boxes and headsets - the Google Account card, Drive backup and restore, Drive transfers and Google Drive in Add Resource are simply hidden, and a direct sign-in is refused in plain words instead of looping."
next_recipes:
  - title: Dropbox and OneDrive
    url: page:network.cloud-dropbox-onedrive
    badge: Network
    badge_type: docs
    description: Sign in and add folders from the other two cloud providers.
  - title: Backing up your settings and keeping devices in sync
    url: page:settings.backup-and-device-sync
    badge: Settings
    badge_type: docs
    description: The full backup and restore picture, file and Google Drive alike.
  - title: Adding network folders and cloud storage as sources
    url: page:storage.network-and-cloud-sources
    badge: Storage
    badge_type: other
    description: The overview of every kind of place you can add as a resource.
---

<sub class="doc-stamp">26.12.24 17:05</sub>

Sign in to Google Drive once and it opens folders as resources, backs up your settings, and moves files and settings between your own devices through a private Drive queue - all from the same [Google Account](term:google-drive) connection, which keeps working across app updates.
