<sub class="doc-stamp">26.12.10 02:08</sub>

# Hostile media - broken and extreme files, each one explained

- requires: add-resources
- flavor: standard

## Intent

A user's folder holds files that did not survive a download, came from an unusual camera, or are far
bigger than usual. They expect the app to stay alive, show what it can, and say in plain words what is
wrong with each file it cannot show.

Start the run with the hostile set: `walk.ps1 begin -Scenario add-resources,hostile-media -Fresh -Yes -Hostile`.
`begin` lists the fixtures it could not produce and the names the device refused; those are not app
findings. The set lives in `<root>/hostile` with the folders `broken`, `video`, `images`, `docs`, `names`.

A size filter can hide a zero-byte or tiny file. When a folder lists fewer files than
`walk.ps1 fs -Path hostile/<folder>`, lower the minimum sizes in Settings -> Media, and record what the
screen said before the change: files missing without a word are a finding.

After every file: a crash flag or a not-responding dialog in the step output is a defect on its own.

## Walk

### 1. hostile.add - register the hostile folder

- Do: `walk.ps1 act -Tap btnAddResource`, `walk.ps1 act -Tap cardLocalFolder`,
  `walk.ps1 act -Tap btnAddManually`, `walk.ps1 act -Scroll down`, `walk.ps1 act -Tap btnBrowseWithSAF`,
  `walk.ps1 act -TapLabel Download -Exact`, `walk.ps1 act -TapLabel FastMediaSorter_Walk -Exact`,
  `walk.ps1 act -TapLabel hostile -Exact`, `walk.ps1 step -Name hostile.add -System -Tap android:id/button1`,
  then finish as `add-resources` does after the grant.
- Expect: `hostile` is on the main screen with a count, and the count settles.
- Defect if: a spinner or counter that never settles, a crash.

### 2. hostile.broken-list - the broken files as a list

- Do: open `hostile`, then `broken`, then `walk.ps1 step -Name hostile.broken-list -Settle 5000`
- Expect: every file listed with a placeholder where no thumbnail can be made; the list scrolls.
- Truth: `walk.ps1 fs -Path hostile/broken -Count 10`
- Defect if: a file missing without explanation, a thumbnail that spins forever, a stall while scrolling.

### 3. hostile.broken-open - open each broken file

- Do: open the first file, then for each of the ten: `walk.ps1 step -Name hostile.broken-<file stem> -Settle 4000`
  and page on with `walk.ps1 act -Scroll left`.
- Expect: a readable message that names the problem for this file, and a way to the next one. The PNG
  named `.jpg` may simply display.
- Defect if: a black or blank screen with no words (the class of S5309), an endless spinner, a raw
  exception or content URI, the viewer skipping files on its own without saying so, a crash.

### 4. hostile.video - unusual video

- Do: back to `hostile`, open `video`, play each file:
  `walk.ps1 step -Name hostile.video-<file stem> -Settle 3000 -NoIdle`
- Expect: playback, or a message that the device cannot decode it. `rotated_90` appears turned a quarter;
  `subs_srt` and `subs_ass` offer a subtitle track (the second SRT line is Cyrillic); `two_audio_tracks`
  offers two audio tracks; `audio_only` shows an audio presentation, not an empty video frame.
- Defect if: silent black screen, controls that never appear, wrong rotation, a track that cannot be
  chosen, a hang on `uhd_8k`.

### 5. hostile.images - extreme pictures

- Do: back to `hostile`, open `images`, then `walk.ps1 step -Name hostile.images-grid -Settle 6000`, then
  open each file with `walk.ps1 step -Name hostile.image-<file stem> -Settle 4000`
- Expect: all eight `exif_orientation_N` pictures look identical and upright (red top-left, green
  top-right, blue bottom-left, yellow bottom-right) as thumbnails and in the viewer; `animated.webp` and
  `large_animation.gif` move; `cmyk.jpg` has natural colours; `huge_20000x20000.jpg` opens or says why not.
- Defect if: an orientation that differs, inverted colours, a still frame where animation is due, an
  out-of-memory crash, a blank screen.

### 6. hostile.docs - difficult documents

- Do: back to `hostile`, open `docs`, open each file with
  `walk.ps1 step -Name hostile.doc-<file stem> -Settle 5000`
- Expect: `control.pdf` and `control.epub` read normally; the encrypted PDF asks for a password (`walk`)
  or says it is protected; `pages_3000.pdf` opens quickly and can jump far ahead; both broken books say
  they are damaged.
- Defect if: an empty reader with no words, a long freeze on the large PDF, a crash.

## Afterwards

`walk.ps1 fs -Path hostile/broken -Count 10` - looking must not have touched a file. Park every defect
with `/spec-draft`, one ticket per distinct problem.
