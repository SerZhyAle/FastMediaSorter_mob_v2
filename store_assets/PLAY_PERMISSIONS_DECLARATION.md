<sub class="doc-stamp">26.12.13 14:30</sub>

# Play Console permission declarations and history

This file contains separate materials for the retired phone All files access declaration, the Wear
photos and videos declaration, and the active location declaration. Their status is independent.

## All files access - historical only (S1989)

The standard Google Play phone artifact does not declare `MANAGE_EXTERNAL_STORAGE` (S2012). The
fields, video, and review notes in the historical All files access section preserve the 2026-08-24
submission history. Do not paste them into a current phone submission. The current locale descriptions
explain the media permissions used by the standard Play artifact. The App category,
Wear, and location sections retain their separate current state.

The form lives only in the web console. The text below records what was submitted and why the update
was rejected with `All Files Access Permission policy: Not a core feature` on 2026-08-24.

The other hand-pasted Console form is the Data safety location section, whose source is
`PLAY_DATA_SAFETY_LOCATION.md` (S2083). Same shape, same reason: no API endpoint, so the repository
is the only reviewable copy.

The current phone listing lives in `play/listing/<locale>/` and is published by
`scripts/release/publish-play-listing.ps1`. Its permission paragraph describes the standard artifact's
media permissions; the former declaration/listing pairing below is historical.

---

## Historical usage selection

- `Core functionality` - **checked**.
- The other five usage options - **unchecked**.

The app has no backup, no antivirus, no document-management-suite and no file-transfer-only mode that
would justify a second box. Ticking more than the one true option invites the reviewer to test the
weakest of them.

---

## Historical field 1 - "All files access" (limit 500 characters)

Uses 492 of 500 characters.

```text
Core feature: sorting files into folders the user chooses. The user opens a source folder, views each file, then copies, moves, renames or deletes it into a destination folder anywhere on shared storage. This is the app's core function and the opening line of its store listing. Without all-files access the app cannot read the source folder the user picked or write into the destination folder, so the sort loop cannot run and the app does nothing. Every file type is sorted, not only media.
```

## Historical field 2 - "Technical reason" (limit 500 characters)

Uses 474 of 500 characters.

```text
MediaStore indexes media collections only; the app also sorts PDF, EPUB, TXT and archives, which it does not cover. A SAF grant is issued per document tree, so moving a file between two independently chosen folders needs one grant for each, and scheduled transfers run with no user present to grant them. Broad read and write over shared storage is what lets the user name any source and any destination once, then have single moves, batch runs and schedules work over them.
```

---

## Historical evidence video

The former form took a video link (an unlisted YouTube upload was accepted). The archived evidence
plan described the operation that was broken without the permission:

1. Grant All files access, then open a source folder that is **not** a media collection - `Download`
   or a folder created by hand at the root of shared storage.
2. Show a file MediaStore does not index - a PDF, an EPUB or a `.zip`.
3. Move it into a destination folder chosen by the user elsewhere on shared storage, and show it
   arriving there.
4. Show a scheduled transfer between two folders running with no picker and no user interaction.

The archived video excluded the viewers, players, camera and radio because they had made the former
listing read as a media player.

### Historical take of 2026-08-24

**Historical evidence link (do not submit):** https://youtube.com/shorts/FstAoyHtCXI

Uploaded 2026-08-24 as `allfiles evidence` on the owner's channel. Verified reachable without signing
in - YouTube's oEmbed endpoint answers `200` for it, which it does for public and unlisted videos and
refuses for private ones. If that ever starts failing, the reviewer cannot open the video either, and
the submission dies quietly.

- File: `store_assets/allfiles_evidence.mp4`. 1 min 10 s, 1080x2424, no audio, 2.2 MB.

Two earlier links exist and neither may be pasted again. `hxMUsW3354g` went with the **rejected**
submission. `vgFAqm0ggGQ` is the first cut of this same footage: 129 of its 146 seconds are a still
frame, including 29 unbroken seconds of a motionless PDF immediately after the grant - long enough
that the owner read it as the recording having frozen, and a reviewer would have too.

The recut drops only dead air; every screen and transition survives. Find the dead air mechanically
rather than by eye - `ffmpeg -i <video> -vf "freezedetect=n=-45dB:d=2" -f null -` lists every hold
with its timestamp. Run it from the PowerShell tool: `ffmpeg` is not on the Bash tool's PATH, and
piping a missing binary through `grep` prints nothing, which looks exactly like a clean result.
- Build: `standard release` **2.60.8241.413**, which carries the S1992 fix. This matters: on the
  build that was reviewed, granting the permission left the `Permissions required` dialog on screen,
  so the reviewer's own path ended with the app saying the permission did not work.
- Device: `emulator-5554` (Android 15). The owner's phone was deliberately not touched, because the
  scenario requires revoking `MANAGE_EXTERNAL_STORAGE`.

What is on screen, in order: the `Permissions required` rationale; the system `All files access`
screen being switched on; the app returning with no dialog left over; the source folder
`/storage/emulated/0/Inbox` listing five files MediaStore does not index (PDF, EPUB, ZIP, TXT); the
invoice PDF rendered inside the app with the `Copy to..` / `Move to..` destination bars; the move
into `/storage/emulated/0/Archive/Invoices` and the file arriving there; the scheduled rule
`Inbox -> Books, every 24h, documents only`; its run; the operations log listing four `MOVE .. OK`
lines; and `Books` holding the three moved documents.

**One honest caveat, in case a reviewer asks.** Step 4 above says "running with no user
interaction". The rule in the video is configured with a real schedule (`At 14:36, every 24h`) but
is fired by its `Run now` button, because waiting for a timed firing is not filmable. What the
footage does prove is the part the permission is about: the transfer runs against two folders chosen
in advance, with no SAF picker and no per-file grant. If a reviewer challenges that specific point,
re-shoot with the start time set a few minutes ahead and let it fire on its own.

Fixture, so the take is reproducible: source `/sdcard/Inbox`, destinations `/sdcard/Archive/Invoices`
and `/sdcard/Archive/Books`, all three added as resources (the two destinations marked
`Mark for quick sort`). Every document in it is synthetic - generated for this recording. Do not
reuse `c:\Common\test_media`: its PDFs are real signed documents naming a real person, and one of
them reached an earlier take before it was caught.

Do not hand-roll the synthetic files either - the fixtures written for that take lived in `temp/` and
did not survive it, which is why the store screenshot sets had to be shot from scratch (S2602). The
generator is now a tracked script: `scripts/release/seed-store-shot-media.ps1` builds images, audio,
video, a PDF and an EPUB from arithmetic and pushes them to a device root of their own. Use it for
any material an outside reviewer will see.

---

## Historical review notes from the rejected submission

These notes preserve the reasoning from the rejected 2026-08-24 submission. They are historical and
do not describe the current standard Play permission set.

- `SAF insufficient for batch file sorting across directories` - refutable. SAF does perform batch
  operations: `ACTION_OPEN_DOCUMENT_TREE` yields a tree, and `DocumentsContract.moveDocument` and
  `copyDocument` work inside it. The true statement is narrower and is the one used above: a grant
  covers one tree, so a move between two independently chosen folders needs a grant for each.
- `File organizer apps explicitly permitted MANAGE_EXTERNAL_STORAGE per Google policy` - a verdict,
  and the reviewer is the one who delivers it. Describe the operation that breaks instead.
- The declaration claimed a file organizer while the then-current store description opened with
  `an all-in-one file manager and media player` and then spent most of its length on the video
  player, music, TV, radio, OCR and AR translation. The current listing has since been rewritten to
  lead with sorting and to describe the standard artifact's media permissions. The old declaration
  pairing is historical.

---

## App category

The category is `Tools` (owner decision 2026-09-24, replacing `Photography`). It reflects the app's
file-organizing function and the listing's device-side positioning, not an All files access request.
Console step: `PLAY_CONSOLE_CHECKLIST.md` section D.

The current listing's media-permissions paragraph must match the standard Play artifact and must not
claim `MANAGE_EXTERNAL_STORAGE`.

---

## Wear OS - photos and videos (S4029)

The watch bundle is a separate artifact under the same app, and from the next watch release its store
build declares `READ_MEDIA_IMAGES` and `READ_MEDIA_VIDEO` (with `READ_MEDIA_AUDIO`, which needs no
declaration). Text to paste for the watch, under `Photo and video permissions`:

- Usage: `Core functionality`.
- Text: "The watch app browses and plays the photos and videos stored on the watch itself - a folder
  view, an image viewer with slideshow and a video player. Browsing is repeated, everyday use of the
  whole watch library, which a one-time picker selection cannot provide."

Not declared for the watch: health and body sensors, activity recognition and the full-screen intent -
none of them is in the store build (`wear/config/store-boundary-policy.json`, version 2).

---

## ACCESS_FINE_LOCATION declaration (S4501)

Source of truth for the **location permissions declaration** that Google's announcement of 2026-10-29
asks of every app using `ACCESS_FINE_LOCATION`. Console form: `App content -> Location permissions`
(section "Console form" below). State and date: `docs/PLAY_PUBLISHING_STATE.md`,
block `s4501:transcribed:location-declaration`. Walk-through: `PLAY_CONSOLE_CHECKLIST.md` section C8.

**Deadline and scope.** Google's preview lists the `ACCESS_FINE_LOCATION` declaration under
2027-01-27. Its text puts the API 37 condition on the location-button rule only and says nothing either
way about the declaration, so this file is written to be pasted before the target level moves (S4502)
rather than after.

### Facts measured in the tree, 2026-10-30

- Foreground only. `ACCESS_BACKGROUND_LOCATION` is declared in no manifest of either module, and no
  foreground service of type `location` exists in `app_v2` or `wear`.
- The phone declares fine and coarse in `app_v2/src/main/AndroidManifest.xml`, so every flavor carries
  them. The watch store build declares the same pair for the network monitor's satellite section.
- Consumers that need a precise, continuous stream while their screen is open:
  - Speed, altitude, bearing and trip-distance tiles of the launcher desktop (`standard`, `noLegal`):
    `MotionReadingSource` requests GPS and network updates every 500 ms and removes them when its
    collector leaves.
  - Satellite section of the network monitor (`standard`, `noLegal`): `GnssStatusDataSource` registers a
    GNSS status callback, which the platform grants only with `ACCESS_FINE_LOCATION`, and refuses to
    start without it.
  - Tourist dashboard instrument (every flavor): the position, altitude and speed readouts refresh
    while the dashboard is open; precise access enables GPS and satellite information.
- Consumers served by coarse location - they no longer justify the fine declaration:
  - Camera geotag (every flavor, opt-in, off by default): the toggle asks `ACCESS_COARSE_LOCATION`
    (S4670, the 2026-10-29 minimum-scope rule for one-time, user-initiated fixes), the capture accepts
    a fine grant too, and the coordinate is written into the photo's own metadata.
  - Map and Google Maps Live gadgets read the last known fix (coarse since S4504).
  - The phone and watch Tourist dashboards accept approximate access and show a network position when
    available. Precise GPS and satellite information remain unavailable until precise access is granted.
  - The Wi-Fi section of the network monitor needs the fine grant only because the platform hides SSID
    and BSSID without it; it reads no coordinate, and the declaration does not lean on it.
- The Android location button is not an alternative here: it returns one fix per tap (session-scoped),
  its Jetpack API is Compose-only while this app is a View-based module, and the
  `onlyForLocationButton` flag would block the continuous consumers' ordinary permission grants.

### Console form (read 2026-12-03)

The form sits on the `Need attention` tab of `App content`; the console shows the compliance deadline as
Jan 28, 2027 and offers `Request additional time` under it. It asks two questions and wants no video.

- Question 1, "Which user-facing features in your app require ACCESS_FINE_LOCATION?" - checkboxes, described
  in Play Console Help answer 17033915:
  - Tick `Live tracking` - "continuously monitoring and displaying location in real time", Google's example
    including "continuous location tracking for functions like measurement". It covers the gadgets and the
    Tourist dashboard.
  - Tick `Other` and paste the block "Other feature" below - the GNSS satellite status.
  - Leave `Network diagnostics` unticked: the only network-monitor reason it would cover is the Wi-Fi SSID,
    which this declaration does not argue.
  - Leave `Location tagging by user` and `Automated location tagging` unticked: the camera geotag asks coarse
    location since S4670.
- Question 2, "Explain why ACCESS_COARSE_LOCATION is not sufficient and you still need ACCESS_FINE_LOCATION",
  plus the location button for apps targeting 37 - one text field, limit 4000 characters. Paste Field 1,
  an empty line, then Field 2.

### Other feature (limit 500; 269 characters)

```text
GNSS satellite status in the network monitor: while its screen is open it lists the visible satellites by constellation with their signal strength and whether each one is used in the fix. Android delivers GNSS status callbacks only to apps holding ACCESS_FINE_LOCATION.
```

### Field 1 - why the app needs precise location (416 characters; first part of question 2)

```text
Precise location is the feature of three tools, each active only while its screen is open. The speed, altitude and trip-distance gadgets read GPS fixes every 500 ms. The network monitor shows GNSS satellite status, which Android exposes only with precise location. The Tourist dashboard shows position, altitude and speed while it is open. No background access, no foreground service, nothing is sent off the device.
```

### Field 2 - why coarse location or the location button is not enough (262 characters; second part of question 2)

```text
Approximate location can provide a less precise position, but cannot provide reliable GPS speed, altitude, bearing or GNSS satellite status. The location button returns one fix per tap, while the gadgets, satellite view and Tourist dashboard update continuously.
```

With the empty line between them the two parts fill 680 of the field's 4000 characters.

### What a reviewer can challenge

- The Wi-Fi section is the weakest consumer: it reads no coordinate - the grant exists only because
  Android hides SSID and BSSID without it. The declaration argues the gadgets, the satellite status
  and the Tourist instrument, never SSID.
- Data safety must keep saying what `PLAY_DATA_SAFETY_LOCATION.md` says: location is processed on the
  device and not collected. A change to any consumer above moves both files together.
- The store description and the in-app rationale must keep naming speed, altitude, satellites and photo
  coordinates, because Play reads the declaration against what the app tells the user (S2013).

### Evidence video

The form may ask for one. Show, in order: the speed tile receiving a fix on the launcher desktop; the
satellite section of the network monitor listing constellations; the Tourist dashboard showing position,
altitude and speed. Use the free-hand emulator or the test phone (`docs/DEVICE_FLEET.md`),
never the owner's personal phone.

---

## Submission is manual

The Play Developer API exposes no endpoint for the Permissions Declaration Form, so this text is
pasted by hand and the video link is attached by hand. `publish-play-listing.ps1` publishes the store
listing only; it cannot touch this form.

While the app is under a policy enforcement, Play also refuses to send an edit for review
automatically - `publish-play-listing.py` therefore commits the listing edit **held**, and the
operator sends it from `Publishing overview -> Send changes for review` together with the
resubmitted declaration.
