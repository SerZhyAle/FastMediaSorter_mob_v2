<sub class="doc-stamp">26.12.11 00:24</sub>

# Input parity rung 3 - every screen per device and input (INPUT-PARITY 0.9)

- requires: add-resources
- flavor: standard

## Intent

Contract `INPUT-PARITY` 0.9 section 6 rung 3 requires walking every screen with the keyboard only and with
each supported input device (phone: touch, keyboard, mouse, gamepad, D-pad; watch: touch, rotary crown)
and recording the observed result in the shared contracts catalog registry. Phone 0.4 `VIEWER-KEYBOARD.md`
rows (`G`, `N`, `F4`, frame step, `Shift+L` A-B loop, standalone hosts) and the watch crown detent zoom
remain carried by `S4898`.

## Walk

### 1. parity.phone-script-run - run input-parity-rung3.ps1 across declared phone screens

- Do: run `pwsh -NoProfile -File scripts/devtest/input-parity-rung3.ps1 -Module phone -DeviceId <serial>`
  and capture a confirmation frame `walk.ps1 step -Name parity.phone-script-run -Settle 1500`.
- Expect: `checklist.json` and `report.md` record `PASS` or `PERMANENT_VARIANT` for every reachable phone
  screen across `touch`, `keyboard`, `mouse`, `gamepad` and `dpad`, with zero crashes.
- Defect if: any reachable screen fails focus visibility, crashes, or drops an applicable action.

### 2. parity.phone-keyboard-focus - keyboard-only traversal on Main, Browse, Settings and Player

- Do: with virtual keyboard attached (`adb.ps1 hid-attach -Kind keyboard`), navigate Main, Browse,
  Settings and Player using `TAB`, `DPAD_DOWN`, `ENTER`, `ESCAPE`, `F1` and `Ctrl+F`, and capture
  `walk.ps1 step -Name parity.phone-keyboard-focus -Settle 1500`.
- Expect: focus stays visible after every keyboard move (`INPUT-PARITY` rule 2), `F1` opens Help,
  `Ctrl+F` focuses search where offered, and `ESCAPE` returns cleanly without losing state.
- Defect if: focus disappears after a key move, traps inside a pane, or `ESCAPE` leaves a dialog stuck.

### 3. parity.phone-mouse - virtual mouse buttons, wheel scroll and back button

- Do: attach virtual mouse (`adb.ps1 hid-attach -Kind mouse`), send `RIGHT`, `WHEEL_DOWN` and `BACK`
  (`X1`) on Browse and Player, then detach (`adb.ps1 hid-detach -Kind mouse`) and capture
  `walk.ps1 step -Name parity.phone-mouse -Settle 1500`.
- Expect: right click opens the item context actions, wheel scrolls the list, and `X1` navigates back.
- Defect if: right click acts like a left click, wheel does not scroll, or `X1` is ignored.

### 4. parity.phone-gamepad-dpad - virtual gamepad and D-pad action mapping

- Do: attach virtual gamepad (`adb.ps1 hid-attach -Kind gamepad`), navigate with `DPAD_DOWN`, confirm
  with `A`, select with `X`, open context with `Y`, search with `START` on Browse, pause/play with `A`
  on Player, return with `B`, detach (`adb.ps1 hid-detach -Kind gamepad`), and capture
  `walk.ps1 step -Name parity.phone-gamepad-dpad -Settle 1500`.
- Expect: visible focus tracks every D-pad move, each button matches the `INPUT-PARITY` section 4 table,
  and system buttons keep platform meaning.
- Defect if: focus disappears, `A`/`B`/`X`/`Y` diverge from the table, or a system button is hijacked.

### 5. parity.phone-touch-lock - WaterFlashlightActivity touch-locked permanent variant

- Do: open `WaterFlashlightActivity`, tap the locked surface, capture
  `walk.ps1 step -Name parity.phone-touch-lock -Settle 1500`, then exit via physical volume key hold
  (>=1500 ms) or three physical key events inside 2000 ms.
- Expect: tapping or swiping the glass leaves `WaterFlashlightActivity` locked (`INPUT-PARITY` 0.7 K/L,
  0.9 P); only the physical hardware exit gate leaves it.
- Defect if: any touch tap or generic Back gesture dismisses the water flashlight.

### 6. parity.watch-script-run - Wear OS touch, rotary crown and touch-lock walk

- Do: on `Wear_OS_Large_Round` emulator, run
  `pwsh -NoProfile -File scripts/devtest/input-parity-rung3.ps1 -Module watch -DeviceId <wear-serial>`
  and verify `WaterFlashlightScreen` and `TouristLockOverlay` touch-lock invariants, capturing
  `walk.ps1 step -Name parity.watch-script-run -Settle 1500`.
- Expect: `checklist.json` and `report.md` show `PASS` across `touch` and `rotary_crown` (scroll on lists,
  volume in player with touch volume route available per 0.9 item O) and `PERMANENT_VARIANT` on the
  two touch-locked watch surfaces.
- Defect if: a watch list fails crown scroll, player lacks a touch volume route, or a touch-locked
  surface unlocks on touch or generic Back.

### 7. parity.registry-record - verify report and update shared contracts registry

- Do: inspect both `report.md` summaries and update the `INPUT-PARITY` row of the shared contracts
  catalog `_meta/REGISTRY.md` with the observed rung-3 phone and watch results, capturing
  `walk.ps1 step -Name parity.registry-record -Settle 1000`.
- Expect: the registry row records the observed date, walked screen counts per device, and explicit
  note that 0.4 `VIEWER-KEYBOARD.md` rows and crown detent zoom remain with `S4898`.
- Defect if: `report.md` is incomplete or the registry row lacks the observed rung-3 evidence.
