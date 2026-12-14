<sub class="doc-stamp">26.12.13 12:59</sub>

# Samsung Galaxy Store - listing source and operator checklist

Ticket FMSAND-0775. Samsung's rules with their sources:
`docs/STORE_PREPUBLISH_TOOLS_AND_REQUIREMENTS.md`, section 4.

The first version goes in by hand through Seller Portal (https://seller.samsungapps.com): the Content
Publish API and Samsung's fastlane plugin work only on an app that is already registered.

## 1. What is uploaded

- [ ] Binary: the standard release APK of the released version,
      `DOWNLOADS/FastMediaSorter_standard_release.apk`. Never a debug, noLegal or VR build.
- [ ] Certificate SHA-256 equals `scripts/release/expected-signing-fingerprint.txt`
      (`apksigner verify --print-certs <apk>`).
- [ ] Google Mobile Services question: **Yes**. The build uses Google sign-in, Cast and ML Kit.
- [ ] Every later binary has a higher version code and the same certificate.

**Why the APK and not the AAB.** For an AAB Samsung must manage the signing key, so the release key
would have to be handed over or a third certificate would appear. The APK stays signed by the same key
as the GitHub release.

**What the certificate means for users.** Google holds the key of the Play builds. A Galaxy Store copy
cannot update a copy installed from Google Play, and the other way round; moving between the two stores
needs an uninstall. A Galaxy Store copy and a GitHub copy do update each other.

## 2. Listing texts

Source: `fastlane/metadata/galaxystore/<ENG|RUS|UKR>/`, the folder names Samsung's fastlane plugin reads.

- Limits are in **bytes**, not characters: title 100, short description 40, long description 4000, release
  notes 4000. A Cyrillic letter takes two bytes, so the Play texts do not fit and must not be pasted.
- The title is the name the phone shows, `Fast Media Sorter & Organizer`, in every language. Samsung compares
  the two. The localized Play titles do not match the app label.
- Default language: English. No emoji - the API refuses them.
- No link to or mention of another app store (distribution guide 1.3.7). The Play text links the watch face
  on Google Play.
- The watch app is left out: it is not distributed in Galaxy Store.
- No all-files-access paragraph: the standard build does not request `MANAGE_EXTERNAL_STORAGE`.
- Release notes: `new_feature.txt` beside the other texts, written per release from
  `fastlane/metadata/android/<locale>/changelogs/<versionCode>.txt`.

Byte check, run after every edit:

```powershell
$limits = @{ 'title.txt' = 100; 'short_description.txt' = 40; 'long_description.txt' = 4000; 'new_feature.txt' = 4000 }
Get-ChildItem fastlane/metadata/galaxystore -Recurse -Filter *.txt | ForEach-Object {
    $bytes = [Text.Encoding]::UTF8.GetByteCount([IO.File]::ReadAllText($_.FullName).TrimEnd())
    '{0}/{1} {2}/{3} {4}' -f $_.Directory.Name, $_.Name, $bytes, $limits[$_.Name], ($bytes -le $limits[$_.Name] ? 'OK' : 'OVER')
}
```

## 3. Images

- [ ] Icon: `store_assets/icon_512.png` (PNG, 512x512, at most 1024 KB).
- [ ] Screenshots: the eight files of `fastlane/metadata/android/en-US/images/phoneScreenshots/`. Samsung
      takes 4 to 8 files, 320-3840 px, long side at most twice the short side. No copy is kept for this store.
- [ ] `06.png` and `08.png` carry a small `DEBUG` version stamp in the corner. Replace them before the
      upload if the set has been retaken by then.
- No cover image: the field belongs to the Games category.

## 4. Seller Portal fields

- [ ] Category: **Tool** (the Play category is `Tools`). It cannot be changed later.
- [ ] Price: free. No in-app purchases.
- [ ] Support email: the address in the Contact section of `docs/PRIVACY_POLICY.md`.
- [ ] Support site: https://serzhyale.github.io/FastMediaSorter_mob_v2/
- [ ] Privacy policy: https://serzhyale.github.io/FastMediaSorter_mob_v2/docs/PRIVACY_POLICY.html
- [ ] Open source address: https://github.com/SerZhyAle/FastMediaSorter_mob_v2
- [ ] Collected user data: the same answers as the Play Data safety form, sources
      `store_assets/PLAY_DATA_SAFETY_*.md`.
- [ ] Age rating (0, 4, 12, 16 or 18): not lower than the rating the Play Console shows for the app. The
      stream catalogue opens third-party radio and TV.
- [ ] Export declaration: the app uses standard encryption only (HTTPS, SFTP, SMB 3).
- [ ] Countries: every country offered. Countries that enforce Android developer verification stay closed
      until the package name and this certificate are registered (FMSAND-1079).

## 5. Policy pre-check

Build read: v2.61.2111.238, version code 261211123, on 2026-12-13.

- PASS - no self-update (1.1.8): the only update code shows a notice after an update has happened.
- PASS - no app download inside the app (1.2.8, 3.2.2): `REQUEST_INSTALL_PACKAGES` is absent; OCR, DTS and
  translation libraries are inside the APK, and only data files are fetched on demand.
- PASS - not debuggable, all four ABIs, target API 37, minimum API 26.
- PASS - no donation or payment link in the app.
- WARN - device defaults (1.4.2): the app can become the home screen, only after the user picks it in the
  system dialog. The description says so.
- WARN - other stores: the watch app offer and the watch face action open Google Play. The rule covers the
  listing, not the app, so the links stay. If a reviewer objects, the fix is to open our own watch page for
  installs that did not come from Google Play, as the About screen already does.

## 6. Every later release

- [ ] Upload the same released APK, then the changed texts and `new_feature.txt`, then submit for review.
- [ ] Text change in `play/listing/`: carry it into `fastlane/metadata/galaxystore/` in the same edit and run
      the byte check.
- Automation after the first published version: the `galaxystore` fastlane plugin (upload of the APK and
  texts, submit, staged rollout). It needs a service account and token from Seller Portal,
  `Assistance > API Service`, and the 12-digit content id.
- Never run the plugin's `galaxy_store_app_info` over this tree: it deletes and recreates the whole
  `fastlane/metadata/galaxystore/` folder.
