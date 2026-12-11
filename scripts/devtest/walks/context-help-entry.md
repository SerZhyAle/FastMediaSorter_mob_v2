<sub class="doc-stamp">26.12.11 00:05</sub>

# Context help entry - F1, help button, inherit dialogs and capture footers (CONTEXT-HELP rung 3)

- requires: none
- flavor: standard

## Intent

Contract `CONTEXT-HELP` 0.8 section 4 rung 3 requires pressing F1 and tapping the `?` help button across
surfaces in light and dark themes and recording one row per surface. This scenario pairs the scripted
matrix run (`capture-help-screenshots.ps1 -WalkMatrix`) with direct visual checks on dialogs (`inherit`),
the `ask: "off"` water flashlight surface, and the rendered help footer (rule 8 item 7) and inline
`EXCHANGE-MARK` (rule 11).

## Walk

### 1. help.matrix-run - scripted F1 and help-button matrix across mapped surfaces

- Do: run `pwsh -NoProfile -File scripts/docs/help/capture-help-screenshots.ps1 -DeviceId <serial> -WalkMatrix -Locales en,ru,uk -Themes light,dark`,
  then verify `temp/release-captures/context-help/walk-matrix.md` and capture a confirmation frame
  `walk.ps1 step -Name help.matrix-run -Settle 1500`.
- Expect: `walk-matrix.json` and `walk-matrix.md` record `PASS` for both F1 and `?` button on every
  walked activity and settings tab across locales and themes.
- Defect if: any surface fails to open `HelpPageActivity` on F1 or `?`, or opens the wrong help page.

### 2. help.settings-tabs - Settings tabs help entry in light and dark

- Do: open Settings (`SettingsActivity` tab 0), tap `btnSettingsHelp` to open `settings-general` help,
  capture `walk.ps1 step -Name help.settings-light -Settle 1500`, switch to dark theme (`cmd uimode night yes`),
  reopen help and capture `walk.ps1 step -Name help.settings-dark -Settle 1500` (restore `cmd uimode night no`).
- Expect: the help page opens offline with the product mark on the title line, the 24 px exchange mark
  beside the title, and clean contrast in both light and dark themes.
- Defect if: the `?` button overlaps Search or Back, the inline mark is missing, or dark contrast fails.

### 3. help.inherit-dialog - inherit dialog F1 and title-row help button

- Do: open a non-trivial `inherit` dialog (for example Copy-To or Slideshow settings), capture
  `walk.ps1 step -Name help.inherit-dialog -Settle 1500`, press F1 (`input keyevent 131`) and confirm
  `HelpPageActivity` opens the parent surface's help without dismissing the dialog; return via BACK and
  tap the dialog title-row `?` button.
- Expect: the `?` button sits at the trailing end of the dialog title row and both F1 and `?` open the
  same parent help page, leaving the dialog alive on Back.
- Defect if: `?` is absent, replaces another control, or Back loses the dialog.

### 4. help.ask-off - water flashlight carries no help control and ignores F1

- Do: enable Water Flashlight in Operations settings, launch it from the programs menu, capture
  `walk.ps1 step -Name help.ask-off -Settle 1500`, press F1 (`input keyevent 131`) and confirm
  `WaterFlashlightActivity` stays in the foreground.
- Expect: no `?` control is drawn on the wet-touch surface and F1 does not open `HelpPageActivity`
  (`CONTEXT-HELP` 0.2 item B, `ask: "off"`).
- Defect if: a help button appears on the light surface or F1 interrupts it.

### 5. help.footer-and-mark - rendered help footer version/date and settings-general screenshot

- Do: after running `capture-help-screenshots.ps1` (producing `app_v2/src/main/assets/help/img/captures.json`)
  with `-ShowExchangeMark` for `settings-general` and regenerating via `generate-help-pages.ps1`, open
  `settings-general` help on device and capture `walk.ps1 step -Name help.footer-and-mark -Settle 1500`.
- Expect: the `settings-general` screenshot shows the `ic_exchange_mono` exchange mark in place and the
  page footer reads `Captured against Fast Media Sorter & Organizer <version>, <date>`.
- Defect if: the footer omits the captured version/date or the screenshot still lacks the mark.
