---
page_id: settings.privacy-and-network-security
title: Privacy, Saved Sign-ins and Error Reports - Staying in Control and Reporting Problems Well
nav_title: Privacy and error reports
description: Reviewing and clearing saved web sign-ins and unused network credentials, keeping password screens off the Recents preview, opening and sharing a system diagnostic report, sending a crash report automatically or on your own terms, and finding a watch's log report in the phone's own log export.
category: "Settings & Navigation"
category_slug: settings
ticket: S2962
availability: all
availability_note: All editions - saved authorizations, unused credentials, secure sensitive screens, show detailed errors and the diagnostic report are in Standard, Lite, Photos and Legacy; watch log reports need Standard or noLegal with Wear Companion
recipe_number: "04"
canonical_url: documentation/settings/privacy-and-network-security.html
why: |
  A phone remembers more than you'd think on your own behalf - the sites it kept you signed into, the network passwords a deleted [resource](term:resource) left behind, the exact reason the last screen crashed. This page is about staying on top of that: seeing who's still signed in and clearing what's gone stale, keeping a password field off the Recents preview, and sending a report that actually helps - without digging through logs by hand.
ingredients:
  - "Fast Media Sorter & Organizer, any edition, with **Settings** open. See [Finding your way around Settings](page:settings.settings-overview-and-search) if this is your first visit."
steps:
  - number: 1
    id: saved-authorizations
    title: Review your saved sign-ins, and clear credentials nothing uses any more
    text: |
      In **Settings**, on the **General** tab, expand **Authorization and accounts**. Tap **Saved authorizations** to open the list of sign-in sessions the in-app web browser keeps when it auto-downloads from a site that needs you signed in - review them, and remove the ones you no longer need.

      **Unused credentials** sits on the same **General** tab under **Remote resources (SMB/(S)FTP/Cloud)**, appearing only once it has something to show: a saved network password or key that belongs to no resource any more, once it has sat unused past the grace period, is counted here - the button reads, for example, "Unused credentials - 12." Tap it and you get a full list by address, port and user name, never the password, before anything is removed.
    image_bookmark:
      shot_id: settings.saved-authorizations-and-unused-credentials
      device_profile: phone
      screen_state: settings-general-authorization-accounts-section
      alt: The Authorization and accounts section in General settings showing the Saved authorizations row
      caption: "Saved sign-ins, with unused credentials tracked under Remote resources."
      title: "Screenshot: Authorization and accounts"
      desc: Settings, General tab, Authorization and accounts section expanded with the Saved authorizations row visible.
    callout:
      type: warning
      title: Deleting unused credentials can't be undone
      text: "You'd have to enter that password or key again to reconnect. The confirmation lists every entry by address, port and user name first, so you can check before you commit."
  - number: 2
    id: secure-screens
    title: Keep passwords off the Recents preview
    text: |
      [**Secure sensitive screens**](../../docs/SETTINGS_REFERENCE.html), in **Settings**, **General**, blocks screenshots and the Recents app-switcher preview, but only on the screens that could actually show a password - adding or editing an SMB or SFTP/FTP resource, the credentials editor in Settings, the sign-in web view and the credential QR code. Everywhere else - picking a resource type, browsing a local or cloud folder - stays screenshotable as usual.
    image_bookmark:
      shot_id: settings.secure-sensitive-screens-toggle
      device_profile: phone
      screen_state: settings-general-secure-sensitive-screens
      alt: The Secure sensitive screens toggle in General settings, switched on, with its description text
      caption: "Secure sensitive screens keeps password screens out of screenshots."
      title: "Screenshot: Secure sensitive screens"
      desc: Settings, General tab, Secure sensitive screens row with its summary text, toggle on.
  - number: 3
    id: detailed-errors
    title: Ask for the technical detail behind an error
    text: |
      Turn on **Show detailed errors**, in **Settings**, on the **Management** tab under **App behavior and operating rules**, and an error dialog stops summarizing - it shows the technical codes and context behind the message instead of the plain-language version. Leave it off for the friendlier message day to day, and switch it on when you need to describe a problem precisely, for example right before reporting it.
    image_bookmark:
      shot_id: settings.show-detailed-errors-toggle
      device_profile: phone
      screen_state: settings-general-show-detailed-errors
      alt: The Show detailed errors toggle with its description in Management settings, under App behavior and operating rules
      caption: "Show detailed errors, for the full picture."
      title: "Screenshot: Show detailed errors"
      desc: Settings, Management tab, App behavior and operating rules group, Show detailed errors toggle with its description.
  - number: 4
    id: diagnostic-report
    title: Pull a diagnostic report before you ask for help
    text: |
      **About system**, in **Settings**, on the **General** tab under **All about this application** (available once **System information** is turned on under **Management** > **Additional programs and scenarios**), opens the **System information** screen - collapsible, searchable sections covering the device, Android version, app build, hardware, cameras, battery, storage and network. Open the toolbar menu for **Copy**, **Save**, **Expand all** and **Share**, or tap any row or group copy icon to copy a single value. In the noLegal edition, sensitive extended diagnostics (signature hash, local network details, mount paths) are masked as `[REDACTED]` on screen and in Copy, Save and Share; the same menu adds **Copy full report**, which asks for confirmation before copying the unmasked values.
    image_bookmark:
      shot_id: settings.diagnostic-report-dialog
      device_profile: phone
      screen_state: settings-about-system-report-dialog
      alt: The System information screen opened from About system with its collapsed sections and the toolbar overflow menu showing Copy, Save, Expand all and Share
      caption: "System information opened from About system, with Copy, Save, Expand all and Share."
      title: "Screenshot: System diagnostic report"
      desc: System information screen opened from Settings, General tab, All about this application, About system, with collapsed groups and the toolbar overflow menu open.
  - number: 5
    id: crash-reports
    title: Send a crash report, automatically or on your own terms
    text: |
      If the app closes unexpectedly, the next launch offers to send one: "**Send crash report?** The app closed unexpectedly last time. Send a crash report with the app log to the author?" Say yes and your mail app opens with the details and the log already attached - if nothing on the device can send mail, the report simply stays saved locally instead of the offer going nowhere.

      You don't have to wait for a crash to do the same thing: whenever an error dialog is showing a real exception rather than just a message, its **Email crash report to author** button sends the same package on demand.
    image_bookmark:
      shot_id: settings.crash-report-restart-prompt
      device_profile: phone
      screen_state: crash-report-prompt-after-restart
      alt: The Send crash report prompt shown on the next launch after the app closed unexpectedly
      caption: "Offered once, right after a crash."
      title: "Screenshot: Crash report prompt"
      desc: Send crash report dialog shown on app launch following a previous crash.
  - number: 6
    id: watch-logs
    title: A watch's log report travels with the phone's own logs
    text: |
      *Standard and noLegal editions, with [Wear Companion](term:wear-companion).* A log report your paired [watch](term:watch) sends over lands beside the phone's own logs, and it stays reachable even after you dismiss its arrival notification: both **Share Debug Logs** and **Save Debug Logs**, in **Settings**, on the **General** tab under **Backups, restore and settings export**, fold it into the archive they produce.
    image_bookmark:
      shot_id: settings.watch-log-in-export
      device_profile: phone
      screen_state: settings-debug-logs-watch-report-included
      alt: The Backups, restore and settings export section in General settings showing the Share Debug Logs and Save Debug Logs buttons
      caption: "A watch's log report, folded into the phone's own export."
      title: "Screenshot: Watch logs in export"
      desc: Settings, General tab, Backups, restore and settings export section showing the Share Debug Logs and Save Debug Logs buttons.
outcome: |
  You know who's still signed in and what's gone stale, password screens stay out of the Recents preview, a diagnostic report is one tap away before you ask for help, and a crash report reaches the author - automatically after a restart or by hand from any error dialog, watch logs included.
tips:
  - "**Not sure which group a setting lives in?** The search overlay in [Finding your way around Settings](page:settings.settings-overview-and-search) finds any of these by keyword."
  - "**Backing up more than one report?** [Backing up and syncing your device](page:settings.backup-and-device-sync) covers exporting the whole settings picture, not just a single diagnostic."
  - "**Navigating this page with a keyboard, D-pad or remote?** See [Controls and key remapping](page:settings.controls-and-key-remapping)."
next_recipes:
  - title: Finding your way around Settings
    url: page:settings.settings-overview-and-search
    badge: Settings
    badge_type: docs
    description: Collapsible groups, keyword search and the consistent row pattern behind every setting.
  - title: Backing up and syncing your device
    url: page:settings.backup-and-device-sync
    badge: Settings
    badge_type: docs
    description: Exporting and restoring settings, resources and favorites, and keeping devices in step.
  - title: Controls and key remapping
    url: page:settings.controls-and-key-remapping
    badge: Settings
    badge_type: docs
    description: Remapping keys, D-pad and gamepad navigation, and the travelling focus frame.
---

<sub class="doc-stamp">26.11.30 20:45</sub>

Review and clear saved sign-ins and unused network credentials, keep password screens out of the Recents preview, open and share a system diagnostic report before you ask for help, and send a crash report - automatically after a restart, by hand from any error dialog, or one that arrived from your [watch](term:watch). This page covers all of it, from [Settings](term:settings), **General** and **Management**.
