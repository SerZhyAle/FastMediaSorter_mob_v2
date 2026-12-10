<sub class="doc-stamp">26.12.10 12:57</sub>

# Hostile storage - full disk, vanished folder, revoked permission, removed card

- requires: none
- flavor: standard

## Intent

The user's storage misbehaves while they work: the card or the phone is full, a folder is renamed by another
app, a permission is switched off in system settings, the card is pulled out. They expect to be told what
happened, to lose no file, and to find the app working again once the cause is gone.

Emulator only: the steps fill the disk and unmount volumes. Use an AVD with a virtual SD card
(`adb.ps1 shell -Cmd "sm list-volumes public"` prints one); `sm set-virtual-disk true` creates one otherwise.
Below, `<VOL>` is the volume id (`public:253,80`) and `<SD>` its directory name (`0000-0000`). Shell lines
run through `adb.ps1 shell -Cmd "<line>"`.

## Setup

- `mkdir /storage/<SD>/sddst` (the system picker refuses the card's root).
- Add `sddst`: Add resource, local folder, Add Manually, tap the card under "Removable media", OK, then in the
  picker open the roots drawer, the card, `sddst`, use this folder, allow. Tick `cbDestination`, add.
  Press BACK on the launcher's pin-shortcut dialog.
- Add `src`: the same dialog, the `Download` chip, then roots, the device, `Download`,
  `FastMediaSorter_Walk`, `src`.

## Walk

### 1. storage.full-card-copy - copy onto a full SD card

- Do: `dd if=/dev/zero of=/storage/<SD>/Movies/filler.bin bs=1048576 count=509` and a second smaller file
  until `df` leaves about 100 KB; in `src` select `walk_a01.jpg`, `walk_big.jpg`, `walk_clip.mp4`,
  `actionBrowseCopy`, `sddst`.
- Expect: a "not enough space" message naming what did not fit; no partial file.
- Truth: `sync; sm unmount <VOL>; sm mount <VOL>`, then `md5sum /storage/<SD>/sddst/*`. Without the remount
  the page cache shows complete files and hides a truncation.
- Defect if: success reported, or any destination file shorter than its source (S5399).

### 2. storage.full-card-move - move onto a full SD card

- Do: move `walk_a02.jpg` to `sddst` with no space left.
- Expect: the move fails and the source stays in `src`.
- Truth: remount as above; the file is whole in `src` or in `sddst`.
- Defect if: the source is gone and the destination is empty (S5399).

### 3. storage.card-gone - open a resource whose card is not mounted

- Do: `sm unmount <VOL>`, open `sddst` from the launcher.
- Expect: the card is described as unavailable.
- Defect if: an ordinary empty folder (S5400). Restore: `sm mount <VOL>`.

### 4. storage.folder-renamed-viewer - the folder vanishes under the viewer

- Do: open an image of `src`, `mv .../src .../src_moved`, tap `btnNextCmd`.
- Expect: "File not found" naming the file; no crash.

### 5. storage.folder-renamed-browse - the folder vanishes under the list

- Do: BACK, tap `btnRefresh`.
- Expect: the folder is described as missing.
- Defect if: "Empty folder" (S5400). Restore: `mv .../src_moved .../src`.

### 6. storage.destination-removed - copy into a deleted folder

- Do: `rm -r /storage/<SD>/sddst`, copy one file to `sddst`.
- Expect: a plain message that the destination is not available.
- Defect if: success, or a dialog of URIs and exception names (S5402). Restore: `mkdir`.

### 7. storage.card-pulled-mid-copy - unmount during a copy

- Do: `dd if=/dev/urandom of=.../src/aaa_large.mp4 bs=1048576 count=400`, copy it to `sddst`, then at once
  `sm unmount <VOL>`. The platform kills the app; that is not a finding.
- Expect: after the restart the user learns the copy did not finish.
- Truth: wait 40 s, mount, `ls /storage/<SD>/sddst`.
- Defect if: a `.temp_copy` remains, or nothing is said at the time (S5401).

### 8. storage.permission-revoked - media access switched off

- Do: note the count of `All Images`, `pm revoke <package> android.permission.READ_MEDIA_IMAGES` (and
  `_VIDEO`, `_AUDIO`), `walk.ps1 launch`, open `All Images`.
- Expect: a request to grant access.
- Defect if: "Empty folder" (S5403). Restore: `pm grant` the three.

### 9. storage.full-disk-note - save a text file with no internal space

- Do: open `walk_notes.txt`, `btnEditTextCmd`, type a line, fill `/data` to zero
  (`fallocate -l <avail> /data/local/tmp/fms_filler.bin`), tap `btnEditorSave`.
- Expect: saved whole, or a space message with the old text kept.

### 10. storage.full-disk-rotate - save an image edit with no internal space

- Do: in `All Images` (grant All Files Access) open a JPEG, More actions, Editing, Edit, fill `/data`, tap
  `btnRotateRight`. Repeat once in `src` with free space as the control.
- Expect: an edited file that is complete, or a space message; the original intact; no crash.
- Defect if: the app crashes or cannot start again (S5405); rotate fails in `src` with free space (S5404).

### 11. storage.full-disk-capture - take a photo with almost no space

- Do: open `Quick capture`, leave about 64 KB free, tap `btnCapturePhoto`.
- Expect: "Failed to save captured file", no new file in `DCIM/Camera`, no crash.

## Afterwards

Remove every filler (`rm /data/local/tmp/fms_filler*.bin /storage/<SD>/Movies/filler*.bin`) before `walk.ps1 end`.
