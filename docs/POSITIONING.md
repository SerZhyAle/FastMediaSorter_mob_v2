<sub class="doc-stamp">26.12.05 22:58</sub>

# Product positioning - the canonical source

**Owner ticket:** S2271
**Locales:** [Русский](POSITIONING-ru.md) · [Українська](POSITIONING-uk.md)

Every external surface of the product is written **from this file**: the landing pages, the README and its translations, the public feature showcase, the store listings, the screenshot captions. No surface is ever written from another surface - if two pages disagree, this file decides which one is wrong.

The pillar order below is fixed. Wherever a surface lists what the product does, it lists these eight in this order.

---

## 1. What the product is

**Fast Media Sorter & Organizer is a complete shell for an Android device: it takes over the home screen, plays your media, opens live streams, launches your apps, talks to your watch, keeps an eye on the device, and manages every file you own.**

You install one app and stop needing several. It sits where the stock launcher used to sit, so everything starts from it: the photos and videos on the phone, the films on the network drive, the radio and TV streams from the internet, the apps you use every day, the watch on your wrist. Nothing has to be handed to another program to be opened. Managing and sorting files across local, network and cloud storage is part of what it does - it is the foundation the rest is built on, not the whole of it.

---

## 2. The eight pillars

1. **Device shell.** It replaces the launcher and becomes the home screen, so the device starts in your layout instead of the manufacturer's.
2. **Media player.** Photos, video, music and books open and play inside the app, with no hand-off to another program.
3. **Live streams.** Internet radio, TV and camera feeds sit beside your own files as an equal source of content.
4. **App launching.** Your installed apps are listed, grouped and started from the shell, with the ones you use most within reach.
5. **A replacement for stock apps.** Gallery, music player, file manager, launcher, reader - after installing this, several of them stop being needed.
6. **A companion on the watch.** The Wear OS side is a full half of the product: your content and controls follow you onto the wrist, not a notification mirror.
7. **Device monitoring.** Storage, battery, network and what is running are visible without leaving the shell.
8. **A full file manager.** Copy, move, rename, delete, and of course sort - across the phone, network shares and cloud accounts, with the same tools everywhere.

---

## 3. How to use this file

- **Do not copy sentences verbatim** into a store listing or a landing page. Each surface has its own genre and its own length limit. Carry the **claims** across, not the wording.
- **Keep the order.** A surface that lists the pillars lists them 1 to 8. A surface too short for all eight names the first two or three.
- **File management is eighth**, except in the Google Play full description, where it has to be named as a core function in the opening block - the All Files Access permission is granted against that statement, and a listing that read as a media player was rejected once already. See `store_assets/PLAY_PERMISSIONS_DECLARATION.md`.
- **Write for a person, not a developer.** "Device shell" is explained by what someone does with it, never by an architecture term. Tone rules: `COMMUNICATION_POLICY.md`.
- **Change this file first.** A surface whose wording turns out to be wrong is fixed here before it is fixed there, or the drift starts again.

---

## 4. Positioning worksheet

The half of the canon promotion worksheet (canon PROMOTION.md section 2) that sections 1 and 2 do not carry. Every surface that needs a category, a persona or a short claim takes it from here. Campaign ticket: S1268.

### 4.1 Market category

- **Searched category, in this order: Android launcher, then media player, then file manager.** These are the words people type; "device shell" is the positioning statement of section 1, not a category anyone searches, and a solo developer does not invent a category.
- A surface with room for one category says "launcher"; with room for three, it names all three in this order.
- **Google Play exception:** the full description names file management in its opening block (section 3, All Files Access).

### 4.2 Competitive alternatives

What a user does today instead of installing this app. Named by kind, never by product (no competitor's name on any surface we publish):

- the launcher, gallery, music player and file manager the device ships with;
- a separate client app for network shares (SMB, SFTP, FTP);
- each cloud provider's own app, one per account;
- a separate video player for films kept on a home network drive;
- a separate internet-radio app;
- a separate reader for PDF and EPUB books.

Source: the capability list of `docs/REPLACES.md`. Re-confirm at each campaign checkpoint against real store reviews and forum threads, read in the owner-held Play Console and the venues of the campaign.

### 4.3 Unique attributes, with pointers

Each claim on a surface rests on one of these. Edition differences come from `docs/FLAVOR_MATRIX.md`, never from memory.

- **Home-screen replacement** - `LauncherHomeActivity` (`app_v2/src/main/java/com/sza/fastmediasorter/ui/launcher/`), registered for the HOME intent in `app_v2/src/launcherEnabled/AndroidManifest.xml`; flag `SUPPORT_LAUNCHER`.
- **Network shares as first-class sources** - SMB (`smbj`), SFTP (`jsch`) and FTP (`commons-net`) in `gradle/libs.versions.toml`, beside local storage.
- **Cloud sources** - Google Drive, OneDrive, Dropbox; flag `SUPPORT_CLOUD`.
- **Radio and TV streams** - a catalogue of public free-to-air radio and TV streams, plus the user's own links; flag `SUPPORT_STREAMS`; catalogue built by `scripts/streams/collect-stream-candidates.ps1`.
- **Wear OS companion** - the `wear/` module; flag `SUPPORT_WEAR_COMPANION`.
- **Device monitoring** - flag `SUPPORT_NETWORK_MONITOR` and the programs of pillar 7.
- **Android 6.0 and 7.0 reach** - the editions with `minSdk` 23 and 24 in `docs/FLAVOR_MATRIX.md`; the main line runs on Android 8.0 and newer.

### 4.4 Value

"My photos, films and music live on the phone, a network drive at home and a cloud account. I want one app that opens all of them and is my home screen, so I stop switching between five apps."

### 4.5 Target persona

- **Primary - every store, site and general venue:** an ordinary Android user, not technical, whose media sits in more than one place. Plain words; no protocol names in the first sentence.
- **Secondary - technical venues only** (self-hosting, home-lab, NAS and data-hoarding communities): owners of a home network drive. These texts may lead with SMB, SFTP and NAS.

### 4.6 Derived fields

The current values, each derived from sections 1, 2 and 4.1-4.5:

- **Public name:** Fast Media Sorter & Organizer
- **Site title:** "Fast Media Sorter & Organizer - Android launcher, player and file manager".
- **Landing h1:** the job in the user's words - "Your home screen, your media and your files - in one app."
- **Store short description:** "Home screen launcher, media player, radio and TV streams, full file manager".
- **Repository description and topics:** as approved in S1268 section 4.
