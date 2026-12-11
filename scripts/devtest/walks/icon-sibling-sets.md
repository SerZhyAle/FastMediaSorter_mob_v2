<sub class="doc-stamp">26.12.11 00:05</sub>

# Icon sibling sets - uniform glyphs across menus, settings pages and dialogs (S4570)

- requires: none
- flavor: standard

## Intent

Contract `ICON-RENDER` 0.25 section 25 requires every sibling set (one level of a menu, the group headers
of one settings page, the rows of one group, picker or dialog) to draw a glyph on every member or on none.
The static XML gate (`assert-uniform-glyph-sets.ps1`) checks XML menus and settings layouts only; this
walk observes the code-built player overflow menus, all settings pages and the launcher wallpaper dialog
on screen in both portrait and landscape (and pairs with `assert-icon-inventory-sync.ps1 -RegenerateInventory`
at release).

## Walk

### 1. sib.player-embedded - player overflow menu in embedded mode (portrait and landscape)

- Do: open an image from the seeded resource, open the player overflow menu, capture
  `walk.ps1 step -Name sib.player-embedded -Settle 1500`; lock landscape (`wm user-rotation lock 1`),
  reopen the overflow menu, capture `walk.ps1 step -Name sib.player-embedded-land -Settle 1500`
  (restore `wm user-rotation free`).
- Expect: every menu item in the overflow and Edit submenu carries a leading glyph at consistent indent
  (including File number `ic_go_to_page` and Edit submenu header `ic_edit`).
- Defect if: any menu row or submenu header lacks a glyph beside drawn siblings.

### 2. sib.player-big - player overflow menu in big-buttons mode

- Do: enable big-buttons / full command panel mode in Playback settings, return to the player, open the
  overflow menu and capture `walk.ps1 step -Name sib.player-big -Settle 1500`.
- Expect: every item in the big-buttons overflow menu shows a glyph with uniform alignment.
- Defect if: mixed drawn/undrawn sibling items appear in the menu.

### 3. sib.player-standalone - standalone player overflow menu

- Do: open a media file through the standalone viewer intent (`ACTION_VIEW`), open the standalone overflow
  menu and capture `walk.ps1 step -Name sib.player-standalone -Settle 1500`.
- Expect: every standalone overflow item (including code-added items) shows a tinted glyph matching the
  theme role.
- Defect if: an untinted or missing icon appears beside sibling items.

### 4. sib.settings-general - General settings headers and rows (portrait and landscape)

- Do: open Settings -> General (`extra_initial_tab 0`), scroll through its collapsible sections capturing
  `walk.ps1 step -Name sib.settings-general -Settle 1500` and landscape
  `walk.ps1 step -Name sib.settings-general-land -Settle 1500`.
- Expect: every collapsible section header and every row inside an expanded group carries a leading glyph.
- Defect if: any section header or toggle/dropdown/input row lacks an icon while its siblings show one.

### 5. sib.settings-media - Media settings pages (Images, Video, Audio, Streams, Other)

- Do: open Settings -> Media (`extra_initial_tab 1`) and step through each media category page (Images,
  Video, Audio, Streams, Other), capturing `walk.ps1 step -Name sib.settings-media-images -Settle 1500`,
  `walk.ps1 step -Name sib.settings-media-video -Settle 1500`, `walk.ps1 step -Name sib.settings-media-audio -Settle 1500`,
  `walk.ps1 step -Name sib.settings-media-streams -Settle 1500` and
  `walk.ps1 step -Name sib.settings-media-other -Settle 1500` (repeat in landscape).
- Expect: every group header and settings row across all five Media pages shows a uniform glyph set.
- Defect if: any Media page mixes rows or headers with and without glyphs.

### 6. sib.settings-playback-ops - Playback and Operations / Destinations settings pages

- Do: open Settings -> Playback (`extra_initial_tab 2`, `walk.ps1 step -Name sib.settings-playback -Settle 1500`)
  and Operations / Destinations (`extra_initial_tab 3`, `walk.ps1 step -Name sib.settings-operations -Settle 1500`),
  repeating in landscape (`sib.settings-playback-land`, `sib.settings-operations-land`).
- Expect: every section header and row on Playback and Operations / Destinations carries a leading glyph.
- Defect if: any sibling header or row is unaligned or missing its glyph.

### 7. sib.launcher-wallpaper - launcher wallpaper dialog and pickers (portrait and landscape)

- Do: on a launcher-enabled build (`standard` or `noLegal`), open the launcher wallpaper settings dialog
  and capture `walk.ps1 step -Name sib.launcher-wallpaper -Settle 1500` and landscape
  `walk.ps1 step -Name sib.launcher-wallpaper-land -Settle 1500`; open a picker list with a reset/all row.
- Expect: every row of the wallpaper dialog and every picker option (including reset `ic_select_all` and
  messenger "Any app" `ic_apps`) shows a leading glyph.
- Defect if: any dialog row or picker option lacks a glyph beside drawn siblings.
