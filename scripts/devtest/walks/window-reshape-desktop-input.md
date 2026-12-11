<sub class="doc-stamp">26.12.10 04:12</sub>

# Window reshape and desktop input - the screen changes under the user

- requires: add-resources
- flavor: standard; emulator only (it changes display, theme, overlay and navigation settings)

## Intent

A user works in a window: resizes it, snaps it beside another app, unfolds the phone, switches to the dark
theme, and drives the app with a mouse and a keyboard. Nothing slides under a system bar or a cutout, the
screen keeps its place and its running work, and every touch action has a mouse and keyboard equivalent.

## Setup

Benches: `S4171_Googlebook_API37_1` or `Large_Desktop` for windows, mouse and keyboard; `Pixel_10_Pro_Fold`
for fold, cutout and navigation mode (a phone AVD covers cutout and navigation mode too).

1. `walk.ps1 begin -Scenario add-resources,window-reshape-desktop-input -DeviceId <serial> -Fresh -Yes`
2. Walk `add-resources` first, then the checkpoints below with `walk.ps1 step -Name win.<slug>`.

Reshape commands, each sent through `adb.ps1 shell -DeviceId <serial> -Cmd "<command>"`:

- window size: `wm size <W>x<H>`, restore with `wm size reset`; the window's own maximize, snap and drag-resize
  handles where the bench has desktop windowing (`input mouse draganddrop <x1> <y1> <x2> <y2>`);
- theme: `cmd uimode night yes`, restore with `cmd uimode night no`;
- cutout: `cmd overlay enable com.android.internal.display.cutout.emulation.tall` (also `corner`, `double`),
  restore with `cmd overlay disable ..`;
- navigation: `cmd overlay enable com.android.internal.systemui.navbar.threebutton` and `..navbar.gestural`;
- fold: `adb -s <serial> emu fold` / `emu unfold` (foldable bench only);
- keyboard: `input keyevent TAB`, `DPAD_DOWN`, `ENTER`, `ESCAPE`, `FORWARD_DEL`, `F2`; combinations with
  `input keycombination CTRL_LEFT A`;
- mouse: `input mouse tap <x> <y>`; right button, wheel and hover need a virtual mouse registered through
  `uinput -` (the device lives while its stdin stays open).

At every checkpoint ask the same three questions: is anything under a bar, a caption or a cutout; is the user
still where he was (screen, scroll position, selection, open dialog, playback, running copy); can the next
action still be reached.

## Walk

### 1. win.baseline - main screen and browse in the default window

- Do: capture the main screen, open `src`, capture.
- Expect: toolbar below the caption bar; the list uses the window's width.
- Defect if: content under the caption or taskbar; a narrow column in a wide window.

### 2. win.resize-browse - shrink and grow with a selection active

- Do: select two files, `wm size` to a narrow phone-like window, capture, to a short wide one, capture, reset.
- Expect: the same folder, the same two files selected, every selection action reachable.
- Defect if: selection lost, folder reset to root, action bar clipped.

### 3. win.resize-dialog - reshape with a dialog open

- Do: open the copy dialog, resize, capture, reset; cancel. Repeat with the sort or filter dialog.
- Expect: the dialog stays, refits, its buttons stay on screen.
- Defect if: the dialog vanishes, doubles, or its actions fall outside the window.

### 4. win.resize-viewer - reshape during an image and a video

- Do: open an image, resize, capture; open the clip, resize while it plays, capture twice.
- Expect: the same file, the picture refits, playback continues from its position.
- Defect if: restart from zero, black surface, controls off screen.

### 5. win.theme-toggle - dark theme on an open screen

- Do: toggle night mode on browse (with selection), in a dialog, in settings, in the viewer.
- Expect: the screen repaints and keeps its state.
- Defect if: lost selection or dialog, unreadable text, a surface that kept the old theme.

### 6. win.freeform - snap, split and maximize

- Do: put the app beside another app (split screen or snapped halves), capture, maximize again.
- Expect: usable at half width; state kept.
- Defect if: letterboxing, clipped toolbar, restart on every move.

### 7. win.cutout - tall, corner and double cutouts

- Do: enable each overlay on the main screen, browse and viewer, in portrait and landscape.
- Expect: no text or control inside the cutout.
- Defect if: a toolbar icon or title under the notch.

### 8. win.navbar - three buttons against gestures

- Do: switch the navigation overlay with browse and the viewer open.
- Expect: the bottom row stays above the navigation bar.
- Defect if: a bottom button under the bar.

### 9. win.fold - fold and unfold during playback and a copy

- Do: start the clip, `emu fold`, capture, `emu unfold`; start a large copy and repeat.
- Expect: playback and the copy continue.
- Defect if: restart, lost progress dialog, partial file in `dst`.
- Truth: `walk.ps1 fs -Path dst`.

### 10. win.keyboard-traverse - the main screen and browse without a pointer

- Do: from the main screen press TAB and arrows through every control; ENTER on a resource; ENTER on a file;
  ESCAPE back.
- Expect: focus is always visible, reaches toolbar, list and row actions, and never gets trapped.
- Defect if: invisible focus, an unreachable control, ESCAPE does nothing.

### 11. win.keyboard-shortcuts - selection and file actions

- Do: `CTRL_LEFT A`, `FORWARD_DEL` (cancel the dialog), `F2`, `CTRL_LEFT C`; in the viewer left and right arrows,
  SPACE, ESCAPE.
- Expect: the desktop meaning of each key, or at least no surprise.
- Defect if: a key that destroys without confirmation, arrows that do nothing in the viewer.

### 12. win.mouse - right button, wheel, hover

- Do: with a virtual mouse: right-click a row and a resource, scroll the wheel over the list, an image and
  settings, hover a toolbar button.
- Expect: right-click opens what a long press opens; the wheel scrolls; hover is visible.
- Defect if: right-click acts as a plain click; the wheel does nothing.

## Afterwards

`walk.ps1 end -DeviceId <serial>`; then by hand `cmd uimode night no`, `wm size reset` and disable every
overlay enabled above.
