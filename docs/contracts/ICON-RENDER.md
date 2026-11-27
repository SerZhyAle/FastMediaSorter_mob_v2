<sub class="doc-stamp">26.11.26 18:51</sub>

# Pointer - `ICON-RENDER`

| | |
| --- | --- |
| **Id** | `ICON-RENDER` |
| **Version** | 0.28, draft. Owner: this product |
| **Home** | `iconography/README.md` sections 3, 10, 25 and 28 in the shared contracts catalog |
| **Role here** | owner and reference implementation - phone, launcher, watch, documentation and the website |

## What this repository must do to stay conformant

- A glyph takes its colour from the theme role its record names; never a baked white or black.
- Every glyph stays legible on light, dark and all six accent themes (3 : 1 against its surface).
- A toggle shows its state, a live transport control shows its action.
- Direction glyphs mirror in right-to-left layouts; media transport never does. Paging the pages and
  chapters of a document is direction and shows the mirrored form (0.18, rule 7), S4126.
- On the web a glyph-only control is at least 28 CSS px under a fine pointer and 44 under
  `(pointer: coarse)` (0.18, rule 5), S4127; Android keeps 48 dp.
- The colour look of a dialog's answer buttons (0.19, section 14) is a Windows desktop surface; the
  phone and the watch are untouched by it and keep the mono look on a command button.
- One drawing at every size tier (16, 20, 24, 32, 40, 48); a plate changes the scale, never the shape.
- A glyph-only control carries its meaning's canonical name as its accessible name.
- Every edition's launcher icon is adaptive and has a monochrome layer that keeps the edition or debug badge, on the
  phone (`debug` included) and on the watch (S4695, S4784).
- The `state.warning` day tone is `#EF6C00` with a white on-plate colour (section 10 item D); the
  `warning_color` resource carries it and the exporter reads it from there.
- A sibling set draws a glyph on every member or on none (0.25, section 25): one level of a menu, the group headers of
  one page, the rows of one group, list, picker or sheet, one level of a rail. A submenu, a toolbar and its overflow
  menu, and a header and its rows are separate sets; a missing external picture shows its `ICON-EXTERNAL` stand-in; a
  row-level "no glyph" allowance of another contract holds only where the whole set carries none. New and reworked
  surfaces conform at once; this product's own mixed sets are its dated migration under S4570.
- Since 0.26 (section 28 items I and J): the commands of a toolbar are not held to that rule as one set when a command
  is a text action that `BUTTONS` permits to be text-only, and a select or another input is not a member of the set of
  commands; a mark of an item's current state - the group triangle, a now-playing disc over a favicon - is not a member
  of a sibling set while the item's own picture is drawn on every member or on none.
- Since 0.27 and 0.28 (sections 36 and 37, additive): pointer-first Windows products may size compact pointer controls
  to their declared compact floor, and fixed-destination navigation windows may repeat the active destination glyph in
  its identity ink at the page title start; neither binds the Android phone or launcher.
- The deviations currently open are recorded as exceptions in the catalog's registry.

## Where it lives here

- Measured style: `scripts/quality/assert-icon-style.ps1` and its exceptions file.
- Accessible names: the `accessible-name` dimension of `scripts/quality/assert-icon-contract.ps1`.
- Contrast on every theme: the contrast report of `scripts/docs/export-icon-contract.ps1`.
- Looks and palette: `docs/icons/README.md`.
