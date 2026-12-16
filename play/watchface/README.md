<sub class="doc-stamp">26.12.14 09:47</sub>

# Watch face - Google Play source and owner runbook

This tree is the Play source of the watch face app `com.sza.fastmediasorter.watchface` (S4009). The phone and watch app `com.sza.fastmediasorter` is a different Play app with its own tree, `play/listing/`.

- `listing/<locale>/` - `title.txt`, `short_description.txt`, `full_description.txt` and `images/` (`icon.png` 512x512, `featureGraphic.png` 1024x500, `wearScreenshots/NN.png` square) for `en-US`, `ru-RU`, `uk-UA`.
- `release-notes.txt` - release text in the Play Console paste format: one `<en-US>`, `<ru-RU>`, `<uk>` block each.

The listing text must stay honest about a store-only install: the buttons show whatever data source the user picks in the watch face editor, and FastMediaSorter shortcuts and the phone battery bar appear only with the sideload (`noLegal`) watch build, because the services that fill them are declared in that build alone. It never names steps, heart rate, health or unread notifications - the app's Health declaration answer is "no health features".

Sources checked 2026-09-30:

- Create and distribute a watch face: https://support.google.com/googleplay/android-developer/answer/13560201
- Form factor releases on dedicated tracks (the Wear OS opt-in): https://support.google.com/googleplay/android-developer/answer/13295490

## What the campaign does

When the face is part of the release order, use `/skill-release-wear` Steps 3b and 4c.

1. `.\a.ps1 wfr` (or `scripts/builders/build-watchface-release.ps1 -VersionName .. -VersionCode ..` from the campaign's stamp) builds `DOWNLOADS/FastMediaSorter_watchface_release.aab`, verifies the signature against `scripts/release/expected-signing-fingerprint.txt` and prints the versionCode. Nothing is bumped by hand.
2. Confirm the face app's prerequisites under the [Play publishing procedure](../../scripts/release/README.md#google-play-publishing-procedure). Bind the AAB and `play/watchface/release-notes.txt` to `com.sza.fastmediasorter.watchface` and the verified `wear:production` track.
3. Include changed `play/watchface/listing` content in the same edit and use one guarded commit.

Before offering a signed watch-face APK outside Google Play, follow the
[external APK registration check](../../scripts/release/README.md#external-apk-registration-check)
for the staged release. The watch-face application id and every signer
certificate must have a verified registration in the publishing state record.

After the publishing edit ends, read the configured face tracks with `pwsh -NoProfile -File scripts/release/read-play-tracks.ps1 -Json -Package com.sza.fastmediasorter.watchface`. Confirm the review and public serving separately.

## First delivery - 2026-09-30

- Bundle `versionCode 260930119`, `versionName 2.60.9301.146`, signer SHA-256 `6A:A6:EA:72:75:2A:E9:44:09:29:F1:E0:BA:F8:F2:AD:13:CC:21:CE:C4:60:6B:F6:22:9D:69:02:06:C4:35:A6`.
- Uploaded to `wear:internal` as a **draft** release with the three-language notes; the API accepted it, so the Wear OS form factor is already added to the face app.
- Store listing committed for `en-US`, `ru-RU`, `uk`: texts, icon, feature graphic, three Wear screenshots.
- Track reader afterwards: `wear:internal` holds `{status: draft, versionCodes: [260930119], name: 2.60.9301.146}`; every other track is empty.

## Console actions left to the owner

Use Play Console for form-factor setup, declarations and separately authorized review actions.

1. **Wear OS opt-in.** Test and release -> Advanced settings -> Form factors tab. If Wear OS does not yet read as opted in, choose "Opt in to Wear OS and agree to the review policy". Its preconditions - a Wear OS screenshot and a Wear bundle on a test track - are now met (source: answer 13295490).
2. **Store settings.** Grow users -> Store presence -> Store settings: category **Personalization**, and the watch face tag, so the face is listed among watch faces (source: answer 13560201).
3. **Internal test (optional).** Testing -> Internal testing, form factor selector **Wear OS only**: open the draft release `260930119`, add yourself as a tester, roll it out, and install once from the tester link on the Galaxy Watch.
4. **Production.** Follow the approved API publication in Step 4c. A Console bootstrap or continuation requires authorization for each action under the Play publishing procedure.
5. **Go-live check.** After approval, `https://play.google.com/store/apps/details?id=com.sza.fastmediasorter.watchface` must answer before any app or site page carrying a link to it is released (strategic 5.1 "Порядок выхода").

## How the graphics were made

- `icon.png`, the launcher icon `watchface/src/main/res/mipmap-*/ic_watch_face_launcher.png` and the picker preview `watchface/src/main/res/drawable/preview.png` all come from one screenshot of the real face. Play rule WO-G4 (single-face apps): the icon must accurately represent the face, carry nothing the face does not draw, and be a centred round face touching the icon's edges. A drawn icon - the brand waves, later with the time added - was rejected on 2026-10-18 for not representing the face, because the face draws thin translucent lanes and the drawing showed thick bright ones.
- Recipe: debug face (`.\a.ps1 wfd`) on the `Wear_OS_XL_Round` emulator (480x480, the face's own canvas), selected with the `DEBUG_SURFACE set-watchface` broadcast, nothing bound in the editor, clock set to 10:08 (`cmd alarm set-time`, the face's `PREVIEW_TIME`), notifications cleared so the system's unread dot is gone. `preview.png` is the capture itself; the icons are its inscribed circle with transparent corners, resized at 512 px for the store and 48/72/96/144/192 px for `mipmap-mdpi` through `mipmap-xxxhdpi`. The top bar in the capture is the face's own watch battery bar.
- A change to the face's look means re-capturing all of them in one go, the three locale copies of `icon.png` included: pass the 480x480 capture to `pwsh -NoProfile -File scripts/release/derive-watchface-graphics.ps1 -Capture <path>` to regenerate `preview.png`, all five `mipmap-*/ic_watch_face_launcher.png` files, all three `play/watchface/listing/*/images/icon.png` files and the 200x200 icon tile of each `featureGraphic.png` in one pass.
- `wearScreenshots/` - captured on the reviewed `Wear_OS_Large_Round` emulator (454x454, API 37): `01` with three buttons bound in the face editor, `02` as a store-only install shows the face, `03` always-on.
- `featureGraphic.png` - drawn by `compose()` of `scripts/release/compose-feature-graphic.py` with the face icon, screenshot `01` as the mockup and the face headline per locale. On 2026-10-18 only its icon tile was replaced by the captured round face, over the composer's own `draw_background()`, so the headlines stayed as composed.
