<sub class="doc-stamp">26.12.11 00:05</sub>

# RTL and long-text locales - the app in Arabic, Urdu, German, Bengali and Hindi

- requires: none
- flavor: standard

## Intent

A user whose language reads right to left, or whose words are long, uses the same screens as everyone
else. They expect the layout to be mirrored, "back" and "next" to point the way they read, and every
button to say its whole word.

Needs API 33 or newer (`cmd locale set-app-locales`). Tap by id; where only a label exists (a resource
row, a sort option) use the label of the locale under test. A 360 dp wide AVD (`UI_Sweep_Small_Phone`)
shows the truncation defects best.

After every locale switch: `walk.ps1 launch -Stop`, then
`adb.ps1 shell -Cmd "am start -n com.sza.fastmediasorter.debug/com.sza.fastmediasorter.ui.main.MainActivity"`
(a plain launch may land on the launcher desktop).

In Browse, type into the search field with `adb.ps1 shell -Cmd "input text <ascii>"`, never with
`walk.ps1 -Field` or Backspace: the file-list shortcuts take those keys (S5406).

To open a file: the viewer and player checkpoints use `-Tap ivThumbnail -Index N`; close the viewer's
first-run hint with `walk.ps1 act -Tap firstRunHintOverlay`. The built-in resources "All images" and
"All videos" cover images and video; start with `walk.ps1 begin -Scenario rtl-long-locales -WithDocs`
and add `/sdcard/Download/FastMediaSorter_Walk/src` as a local resource to walk the S4126 document paging
checkpoints (`walk_sample.pdf`, `walk_sample.epub`, `walk_notes.txt`).

## Walk

### 1. loc.ar-home - the main screen in Arabic

- Do: `adb.ps1 shell -Cmd "cmd locale set-app-locales com.sza.fastmediasorter.debug --locales ar"`, then
  `walk.ps1 launch -Stop`, then `walk.ps1 step -Name loc.ar-home -Settle 4000`
- Expect: a mirrored toolbar and rows (icons on the right, text aligned right), all words Arabic.
- Defect if: a left-aligned block among right-aligned ones, English text, a cut word, an icon drawn over text.

### 2. loc.ar-add - the resource type picker

- Do: `walk.ps1 step -Name loc.ar-add -Tap btnAddResource`
- Expect: mirrored cards, the back arrow on the right pointing right.
- Defect if: a back arrow pointing left, a chevron pointing against the reading direction.

### 3. loc.ar-settings - settings tabs

- Do: back to the main screen, then `walk.ps1 step -Name loc.ar-settings -Tap btnSettings -Settle 3000`
- Expect: tabs start from the right, switches sit on the left, labels are whole.
- Defect if: untranslated rows, a switch over its label, a tab title cut off.

### 4. loc.ar-browse - a folder with mixed-script names

- Do: stage the names first:
  `adb.ps1 shell -Cmd "cd /sdcard/Download/FastMediaSorter_Walk/src && cp walk_a01.jpg 'photo_фото_صورة_01.jpg' && cp walk_a02.jpg 'صورة العائلة (2).jpg' && cp walk_a03.jpg 'Отпуск 2026 - رحلة.jpg'"`,
  scan them with `am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file://<path>`, then
  open a built-in resource that lists them and `walk.ps1 step -Name loc.ar-browse -Settle 3000`
- Expect: mirrored list; each name reads in its own order with `.jpg` kept at its logical end.
- Defect if: an extension that jumps to the front of a Latin name, a counter or size line reordered into nonsense.

### 5. loc.ar-viewer - picture viewer and swipe direction

- Do: `walk.ps1 step -Name loc.ar-viewer -Tap ivThumbnail -Index 0 -Settle 2500`, then
  `walk.ps1 step -Name loc.ar-swipe -Scroll left`
- Expect: controls mirrored, previous/next arrows follow the reading direction, a swipe moves to the file the
  mirrored arrows promise.
- Defect if: the position counter reads backwards ("total / index" swapped), arrows and swipe disagree.

### 6. loc.ar-player - video or audio controls

- Do: open the clip from the same list and `walk.ps1 step -Name loc.ar-player -NoIdle -Settle 1500`
- Expect: the seek bar fills in a direction consistent with the transport buttons; times are readable.
- Defect if: elapsed and total times swapped against the bar, rewind and forward icons pointing at each other.

### 7. loc.ur - the shorter pass in Urdu

- Do: set `--locales ur`, `walk.ps1 launch -Stop`, repeat checkpoints 1 and 3 as `loc.ur-home`, `loc.ur-settings`.
- Expect: as in Arabic, all words Urdu.
- Defect if: Arabic or English left in place of Urdu, clipped Nastaliq descenders.

### 8. loc.de - long German strings

- Do: set `--locales de`, `walk.ps1 launch -Stop`, capture `loc.de-home`, `loc.de-add`, `loc.de-settings`,
  `loc.de-browse`.
- Expect: whole words on buttons, chips and tabs; wrapping at word boundaries.
- Defect if: an ellipsis on an action button, a word broken mid-letter, a button pushed off screen.

### 9. loc.bn-hi - tall scripts

- Do: the same as checkpoint 8 with `--locales bn` and `--locales hi` (home and settings are enough).
- Expect: no clipped ascenders or descenders, whole labels.
- Defect if: glyphs cut by a fixed-height row, an ellipsis on an action.

### 10. loc.ar-pdf - PDF page arrows mirrored in Arabic (portrait and landscape)

- Do: switch back to `--locales ar`, `walk.ps1 launch -Stop`, open the local resource pointing to
  `/sdcard/Download/FastMediaSorter_Walk/src`, open `walk_sample.pdf`, show the PDF controls overlay,
  capture `walk.ps1 step -Name loc.ar-pdf -Settle 2500`, then lock landscape (`wm user-rotation lock 1`)
  and capture `walk.ps1 step -Name loc.ar-pdf-land -Settle 2000` (restore `wm user-rotation free`).
- Expect: `btnPdfPrevPage` and `btnPdfNextPage` (`ic_page_previous` / `ic_page_next`) mirror so "next page"
  points left (reading direction) while player file-transport buttons stay unflipped, in both orientations.
- Defect if: PDF page arrows still point right for next, or file-transport buttons mirror.

### 11. loc.ar-epub - EPUB chapter arrows mirrored in Arabic (portrait and landscape)

- Do: from the same Arabic session, open `walk_sample.epub`, show the EPUB controls overlay, capture
  `walk.ps1 step -Name loc.ar-epub -Settle 2500`, lock landscape and capture
  `walk.ps1 step -Name loc.ar-epub-land -Settle 2000` (restore `wm user-rotation free`).
- Expect: `btnEpubPrevChapter` and `btnEpubNextChapter` mirror so next chapter points left, in both
  portrait and landscape.
- Defect if: chapter paging arrows remain LTR-oriented under Arabic.

### 12. loc.ar-text - text viewer page arrows mirrored while find stays unflipped

- Do: open `walk_notes.txt`, open the text viewer search bar and page navigation bar, capture
  `walk.ps1 step -Name loc.ar-text -Settle 2500`, lock landscape and capture
  `walk.ps1 step -Name loc.ar-text-land -Settle 2000` (restore `wm user-rotation free`).
- Expect: `btnTextPagePrev` and `btnTextPageNext` mirror to match reading direction, while `btnFindPrev`
  and `btnFindNext` (`ic_skip_*`) and file transport stay unflipped, in both orientations.
- Defect if: text page arrows do not mirror, or find/transport arrows mirror.

### 13. loc.ur-docs - Urdu PDF and text paging check

- Do: set `--locales ur`, `walk.ps1 launch -Stop`, open `walk_sample.pdf` (`walk.ps1 step -Name loc.ur-pdf -Settle 2500`)
  and `walk_notes.txt` (`walk.ps1 step -Name loc.ur-text -Settle 2500`).
- Expect: same S4126 mirroring as Arabic: document page arrows mirror, find and file transport do not.
- Defect if: Urdu paging glyphs stay LTR or Nastaliq labels clip.

## Afterwards

Restore the language: `adb.ps1 shell -Cmd "cmd locale set-app-locales com.sza.fastmediasorter.debug --locales ''"`.
