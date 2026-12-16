---
page_id: streams.custom-m3u-playlists
title: Adding Your Own Streams and M3U Playlists
nav_title: Add your own streams
description: How to add a channel by typing its web address, bring in a whole station list from a remote M3U playlist, and edit a manual channel afterwards - including giving it an audio or video type that sticks.
category: Internet Streams
category_slug: streams
ticket: S2954
availability: SUPPORT_STREAMS
recipe_number: "03"
canonical_url: documentation/streams/custom-m3u-playlists.html
why: |
  The built-in channel catalog covers a lot of ground, but it will never have everything - your favorite small radio station, a work IPTV feed, or a camera link someone sent you. Fast Media Sorter & Organizer lets you add any of these yourself: one channel at a time by its web address, or a whole station list at once by importing a playlist.

  An M3U playlist is a plain text file that lists stream web addresses one after another, usually with a name next to each one - it is one of the oldest and most common ways radio and IPTV providers publish their channel lists. See [M3U on Wikipedia](https://en.wikipedia.org/wiki/M3U) for the full format. Fast Media Sorter & Organizer downloads and reads the file for you; you never need to open or edit it yourself.
ingredients:
  - "Fast Media Sorter & Organizer installed in the Standard, noLegal, Legacy or VR [edition](term:edition). Streams and everything on this page is absent from Lite and Photos."
  - "The [Streams](term:streams-screen) screen open."
  - "The web address of the stream, or of the M3U playlist, you want to add - copy it from wherever you found it."
  - "Browsing the built-in catalog instead of adding your own? See [Browsing internet stream channels](page:streams.channel-catalog-browsing)."
steps:
  - number: 1
    id: add-a-stream
    title: Add a stream by its web address
    text: |
      Open the Streams screen's overflow menu <img src="../../docs/icons/doc/ic_more_vert.png" alt="More actions" width="18" height="18" class="doc-inline-icon"> and tap **Add stream**. Type the address into **Stream URL (http, https, rtsp)** - a plain http or https link, or an rtsp:// address for a camera or IPTV feed - and, if you like, a **Title (optional)** so the channel shows the name you chose instead of whatever the stream itself reports. Tap **OK** and the channel appears in your list right away.
    image_bookmark:
      shot_id: streams.add-stream-dialog
      device_profile: phone
      screen_state: streams-add-dialog-open
      alt: The Add stream dialog over the Streams screen with a Stream URL field and an optional Title field
      caption: "Add stream - a web address and an optional title."
      title: "Screenshot: Add stream dialog"
      desc: Streams screen with the Add stream dialog open, URL field focused, Title field below, OK and Cancel buttons.
  - number: 2
    id: import-m3u-playlist
    title: Import a whole playlist from its web address
    text: |
      To bring in a whole station list at once, open the overflow menu and tap **Import from URL**. Paste the playlist's address into **Playlist URL (.m3u, .m3u8)** and tap **OK**. Fast Media Sorter & Organizer downloads the file and adds every channel it finds in it as its own entry in your list.

      This is different from **Update catalog**, the toolbar button next to it - that one refreshes Fast Media Sorter & Organizer's own built-in channel list, not anything of yours. See [Browsing internet stream channels](page:streams.channel-catalog-browsing) for that side of Streams.

      A playlist's group names (**group-title**) become the channels' category, and a badly written User-Agent or Referrer line is skipped without stopping the import.
    image_bookmark:
      shot_id: streams.import-playlist-dialog
      device_profile: phone
      screen_state: streams-import-url-dialog-open
      alt: The Import from URL dialog over the Streams screen with a Playlist URL field for an M3U address
      caption: "Import from URL - paste the playlist's address."
      title: "Screenshot: Import from URL dialog"
      desc: Streams screen with the Import from URL dialog open, Playlist URL field focused, OK and Cancel buttons.
  - number: 3
    id: import-skips-duplicates
    title: Importing the same playlist again only adds what is new
    text: |
      A moment after an import finishes, Fast Media Sorter & Organizer tells you how many channels it actually added - **Imported n streams**. Run the same import again later, after the station has updated its list, and only the new entries come in: anything already in your list is quietly left alone rather than added a second time. If every channel in the playlist is already there, you will simply see **Imported 0 streams**.
    image_bookmark:
      shot_id: streams.import-done-toast
      device_profile: phone
      screen_state: streams-import-done-message
      alt: The Streams screen showing an Imported n streams confirmation message after a playlist import finished
      caption: "The import tells you how many channels it actually added."
      title: "Screenshot: Import finished message"
      desc: Streams screen shortly after an M3U import, the Imported n streams message visible.
  - number: 4
    id: duplicate-guard
    title: Adding a stream you already have
    text: |
      Try to add a stream by hand whose web address is already in your list, and Fast Media Sorter & Organizer stops before it makes a copy: it shows **A stream with this address already exists** instead of adding the channel twice. Fix the address, or tap **Cancel** if you meant to open the existing one instead.
    image_bookmark:
      shot_id: streams.duplicate-url-message
      device_profile: phone
      screen_state: streams-duplicate-url-error
      alt: The Add stream dialog showing the message A stream with this address already exists after trying to add a duplicate URL
      caption: "Adding a URL you already have - no duplicate, just a clear message."
      title: "Screenshot: Duplicate stream message"
      desc: Add stream dialog with the duplicate-address error message shown beneath the URL field.
  - number: 5
    id: edit-and-set-type
    title: Edit a channel, and pin down its type
    text: |
      A channel you added by hand or brought in through an import can be edited afterwards - open its ⋮ menu, on the row or the tile, and tap **Edit**. The **Edit channel** dialog reopens with the same URL and title fields, plus a **Type** row with **Auto**, **Audio** and **Video** choices that settle how Fast Media Sorter & Organizer treats the stream when the address alone does not make it obvious.

      Pick **Audio** or **Video** yourself if Auto guesses wrong, and Fast Media Sorter & Organizer remembers it: open Edit again later and your choice, not Auto, is what is still selected. Catalog channels do not offer Edit, since you did not set their address in the first place.
    image_bookmark:
      shot_id: streams.edit-channel-type
      device_profile: phone
      screen_state: streams-edit-dialog-type-selected
      alt: The Edit channel dialog with the Type row showing Auto, Audio and Video options and Video selected
      caption: "Edit channel - the Type row keeps whatever you pick."
      title: "Screenshot: Edit channel dialog with Type row"
      desc: Edit channel dialog open, URL and Title fields filled in, Type row with Video selected.
outcome: |
  You can add any stream by hand, bring in a whole station list from an M3U playlist without doubling up what you already have, fix a wrong address or title afterwards, and lock in whether a channel plays as audio or video when Fast Media Sorter & Organizer would otherwise have to guess.
tips:
  - "**Addresses with a user name and password inside** - such as `http://user:password@host/stream` - sign in to the stream correctly instead of being reported as unreachable."
  - "**Not sure whether an address is http, https or rtsp?** Copy it exactly as the station or camera gave it to you - Fast Media Sorter & Organizer accepts all three in the same field."
  - "**Only channels you added yourself can be edited.** A channel from the built-in catalog keeps Edit off its menu; if you want a different title or type for one of those, add it again by hand with the address you want."
  - "**Want to keep your own channels within reach?** Pinning and Favorites work the same for a channel you added as for one from the catalog - see [Pinned and favorite channels](page:streams.favorites-and-epg)."
  - "**A separate stream player:** [StreamsPlayer for Android](https://play.google.com/store/apps/details?id=com.sza.streamsplayer) - an independent product of the same family that plays streams and live broadcasts without the launcher and the file manager."
next_recipes:
  - title: Browsing internet stream channels
    url: page:streams.channel-catalog-browsing
    badge: Streams
    badge_type: docs
    description: Filter, sort and search the built-in channel catalog to find stations without typing an address.
  - title: Pinned and favorite channels
    url: page:streams.favorites-and-epg
    badge: Streams
    badge_type: docs
    description: Pin channels to the top of your list and star them into Favorites.
  - title: Channel Pictures, Logos and Badges
    url: page:streams.channel-pictures-and-badges
    badge: Streams
    badge_type: docs
    description: Why a channel shows a live frame, a logo, a flag or a plain icon, and what its status dot means.
---

<sub class="doc-stamp">26.12.16 15:21</sub>

Bring your own [channels](term:channel) into [Streams](term:streams-screen): type a web address for a single stream, or import a whole station list from a remote M3U playlist. This page covers adding, importing, editing and the duplicate-address check that keeps one address from ending up in your list twice.
