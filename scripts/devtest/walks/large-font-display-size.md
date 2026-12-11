<sub class="doc-stamp">26.12.10 03:20</sub>

# Large font and display size - every action stays reachable

- requires: none
- flavor: standard; emulator only (it changes system text and display settings and wipes app data)

## Intent

A user with weak eyesight sets the phone's text and display size to the largest step and expects every
screen to stay usable: every button whole and tappable, every row readable, every list scrollable to its
end.

## Setup

The narrow bench is `UI_Sweep_Small_Phone` (720x1280 @ 320dpi, 360 dp). When it is leased, take any free
phone AVD and add `wm size 720x1280`.

1. `walk.ps1 begin -Scenario large-font-display-size -DeviceId <serial> -Fresh -Yes`
2. After `begin`, so the state journal holds the originals and `end` restores them:
   `adb.ps1 shell -DeviceId <serial> -Cmd "wm size 720x1280; wm density 360; settings put system font_scale 2.0"`
   Density 360 on 720 px is 320 dp wide, the largest display size step of a 360 dp phone.

Android 13 and below scale text linearly; Android 14+ scales large text less. Name the API level in the report.

Capture every checkpoint with `walk.ps1 step -Name big.<slug>`. At each one the same three questions decide
the verdict: is every action whole and on screen; does anything overlap, truncate to nothing or break
mid-word; does a swipe reach the last item. A `button` the digest lists with a height or width far below its
neighbours is clipped even when it is "on screen".

## Walk

### 1. big.permission-dialog - the first dialog of the launcher

- Do: `walk.ps1 step -Name big.permission-dialog`, then `-Tap button2` until the chain ends.
- Expect: both actions whole; the message scrolls.
- Defect if: the second button is a sliver at the bottom edge of the dialog.

### 2. big.launcher - desktop and Start menu

- Do: `walk.ps1 step -Name big.launcher`; `-Tap btnStart`; scroll to `rowExitMode`; `-Tap btnAllApps`.
- Expect: gadgets apart from each other; the last menu row reachable.
- Defect if: one gadget drawn over another.

### 3. big.main-empty - main screen with nothing added

- Do: `-Tap btnStart`, `-Tap rowOpenApp`.
- Expect: the first-step hint readable, the add button whole.
- Defect if: the hint is a one-word-wide column.

### 4. big.add-local - add a folder

- Do: `-Tap btnAddResource`, `-Tap cardLocalFolder`, `-Tap btnAddManually`, scroll the dialog to
  `btnBrowseWithSAF`, Cancel, `-Tap btnScan`. Scroll the results to the fixture's `src`, tick `cbAdd`,
  tick `cbDestination`, `-Tap btnAddToResources`.
- Expect: every option reachable; button labels whole words.
- Defect if: a button label breaks mid-word.

### 5. big.main-list - resource rows

- Do: `walk.ps1 step -Name big.main-list`; scroll to the end; `-Tap btnFilter` and scroll to Apply;
  `-Tap btnMainDropdownMenu`, `-TapLabel "Download by link"`.
- Expect: every resource name readable; both dialogs' actions reachable.
- Defect if: a name one letter per line, or no name at all.

### 6. big.browse - file list, selection, dialogs

- Do: open a folder resource; capture; scroll once; `-Tap btnDeleteItem` (Cancel); `-Tap btnRenameItem`,
  capture with the keyboard up and again after `-Key BACK`; `-Tap btnCopyItem` (Cancel); `-Tap btnSort`;
  `-Tap btnFilter`; `-Tap cbSelect` for the selection bar.
- Expect: at least one whole file row on screen; dialog buttons above the keyboard.
- Defect if: header and banner leave no list; row buttons cover the thumbnail; Apply or Cancel clipped.

### 7. big.viewer - image viewer

- Do: open an image (tap the thumbnail's edge if row buttons cover its centre); capture the first-run hint;
  dismiss it; `-Tap btnOverflowMenu`, `-TapLabel "File Information"`.
- Expect: the hint readable to its last line; the dialog's OK whole.
- Defect if: hint text cut off.

### 8. big.settings - every tab

- Do: open Settings; `-Tap btnExpandAllGroups`; scroll the General tab; open Media and Management; expand
  Quick Sort destinations.
- Expect: header buttons all on screen; rows without overlap.
- Defect if: a header button pushed off the edge; a label broken mid-word.

### 9. big.network-form - add an SMB share

- Do: `-Tap btnAddResource`, `-Tap cardNetworkFolder`; read the node tree (the screen refuses
  screenshots); scroll to `btnSmbAddManually`.
- Expect: every field wide enough to type into.
- Defect if: a field or button a few dozen pixels wide.

### 10. big.wizard - first run

- Do: `adb.ps1 shell -DeviceId <serial> -Cmd "pm clear com.sza.fastmediasorter.debug"`, `walk.ps1 launch`,
  capture each page, `-Tap btnNext`.
- Expect: headings, Skip, Previous and Next never overlap.
- Defect if: two texts drawn on top of each other.

## Afterwards

`walk.ps1 end -DeviceId <serial>` restores size, density and font scale. Optional repeat: bold text and
high-contrast text (`settings put secure font_weight_adjustment 300`,
`settings put secure high_text_contrast_enabled 1`), restored by hand.
