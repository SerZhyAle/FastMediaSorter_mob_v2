<sub class="doc-stamp">26.12.13 16:25</sub>

# Meta Horizon Store listing source

This tree is the **Meta Horizon Store** listing source for the `vr` flavor (S0555), the sibling of
`play/listing/` for Google Play. Meta exposes no API for listing metadata - the build goes up with
`ovr-platform-util`, everything here is entered by hand in the developer dashboard
(App submissions -> v1 -> App metadata). This tree is what that hand entry copies from.

## Layout

- `<locale>/title.txt` - app name. Meta forbids "VR" in it and requires the cover art to show it verbatim.
- `<locale>/short_description.txt` - at most 500 characters.
- `<locale>/full_description.txt` - at most 1500 characters; the field accepts markdown.
- `<locale>/keywords.txt` - one per line, at most 5 (the dashboard refuses a sixth).
- `uk-UA/` has no destination: the dashboard offers no Ukrainian listing language (checked 2026-12-13).
- `images/` - every image the Assets section asks for, generated; never edit by hand.

## Images

Regenerate with `py -3 scripts/release/compose-meta-store-assets.py` (`--identity-only` leaves the screenshots alone).
Uploaded to the draft listing on 2026-12-13: the three covers, hero, icon and logo. The dashboard has no slot for the mini landscape.

- Cover art (landscape 2560x1440, square 1440x1440, portrait 1008x1440), hero 3000x900, mini
  landscape 1080x360 and the transparent logo carry the dark-tone mark and the title in the family
  typeface; the covers stand on a flat dark fill. The title and the mark stay inside the safe area the
  dashboard previews on upload. The logo title has a dark outline, so it also reads on a light page.
- `icon_512.png` is the Google Play icon flattened to 24-bit - one product, one icon on every store.
- `screenshots/` are the raw Play tablet captures (`temp/play-shots-tablet/`) cropped to 2560x1440
  without the status bar or the gesture strip. They show only screens the `vr` flavor has; the
  launcher and the paired-watch row are left out. Meta asks for in-headset content, so a reviewer may
  ask for headset captures instead.

## Dashboard fields that are not files

- Website: https://serzhyale.github.io/FastMediaSorter_mob_v2/
- Privacy policy: https://serzhyale.github.io/FastMediaSorter_mob_v2/docs/PRIVACY_POLICY.html
- Support link: https://github.com/SerZhyAle/FastMediaSorter_mob_v2/issues
- Category: Apps; genres Utility, Entertainment, Productivity (or the nearest the form offers).
- Specs: no Early Access, stationary, sitting and standing, comfortable, no internet required, no
  subscription, Quest 1 purchase-blocked.
- Price: free; no ads; no in-app purchases; build age group Teens and adults.
- Content rating: a fresh IARC questionnaire for this app - never a rating id copied from another
  product (the watch face has its own).

## Permission explanations

Meta asks for a reason for each of these at submission. The list is what the uploaded build 2.61.2131.556-VR requests.

- READ_MEDIA_IMAGES, READ_MEDIA_VIDEO, READ_MEDIA_AUDIO - the app is a media file manager: it browses, plays, sorts, moves and deletes the photos, videos and music the user already has on the headset.
- READ_EXTERNAL_STORAGE - the same access on Horizon OS versions below Android 13.
- CAMERA - optional photo and video capture, text recognition in the camera view and QR code scanning. The app works without it.
- RECORD_AUDIO - optional voice notes, the audio recorder and the sound of a captured video.
- POST_NOTIFICATIONS - local notices only: playback controls, file transfer progress, results of scheduled file operations. No push messages.
- RECEIVE_BOOT_COMPLETED - restores the file operations the user scheduled, after a restart.
- WAKE_LOCK - keeps background playback and long file transfers running.
