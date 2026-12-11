<sub class="doc-stamp">26.12.10 12:57</sub>

# Process death - Android kills the app behind the user's back, on every screen with state

- requires: add-resources
- flavor: standard

## Intent

The user is in the middle of something, switches to another app, and Android takes the memory back. When
they return through Recents they expect the same screen, what they typed and what they ticked, and a file
operation that either finished once or says that it did not.

Emulator only.

## Walk

Every checkpoint is the same three moves: get into the state, capture it, then

`walk.ps1 kill` and `walk.ps1 step -Name death.<slug>-after`.

`kill` prints the old and the new pid; equal or missing pids mean the checkpoint proved nothing. Add `-Hard`
when a foreground service keeps the process alive, and `-System` when a system screen is on top.

Do not rely on the developer option "Don't keep activities": `settings put global always_finish_activities`
from a shell is not proven to apply without a restart, and `kill` covers the same restore path.

### 1. death.selection - a file ticked in a folder

- Do: open `src`, `walk.ps1 act -Tap cbSelect -Index 2`, `step -Name death.selection`, kill, step.
- Expect: the same folder, the same file still selected.
- Defect if: nothing is selected, or another screen.

### 2. death.rename - the rename dialog with a typed name

- Do: select one file, `act -Tap actionBrowseRename`, `act -Field etFileName -Text typed_name.jpg`, step, kill, step.
- Expect: the dialog with `typed_name.jpg`.
- Defect if: the dialog is gone or shows the old name.
- Truth: `walk.ps1 fs -Path src -Expect walk_a01.jpg`.

### 3. death.batch-rename - the rename dialog for two files

- Do: select two files, `act -Tap actionBrowseRename`, step, kill, step.
- Expect: the same two-file dialog.
- Defect if: the dialog is gone.

### 4. death.viewer - an image, a text file and a clip open in the player

- Do: open the second image (`act -Tap ivThumbnail -Index 2`), step, kill, step. Repeat with `walk_clip.mp4`.
- Expect: the player on the same file, the clip near the same position.
- Defect if: the folder list, or the error "No media files in this folder".

### 5. death.text-edit - unsaved changes in a text file

- Do: open `walk_notes.txt`, `act -Tap btnEditTextCmd`, `act -Field etTextContent -Text PD_EDIT_MARK`, step,
  kill, step; then open the file and its editor again.
- Expect: the editor with the mark, at once or as a restored draft.
- Defect if: the mark is gone.
- Truth: `walk.ps1 fs -Path src` - the file itself changes only after Save.

### 6. death.image-edit - the image edit dialog with a pending change

- Do: open an image, open its edit dialog, move a slider, step, kill, step.
- Expect: the dialog with the slider where it was left.
- Defect if: the dialog or the value is gone.

### 7. death.note - a new note with typed text

- Do: main menu, Notes, `act -Tap notesNewButton`, `act -Field etTextContent -Text PD_NOTE_MARK`, step, kill, step.
- Expect: the editor with the mark.
- Defect if: the mark is gone.

### 8. death.add-form - a half-filled add-resource form

- Do: `act -Tap btnAddResource`, `act -TapLabel "SFTP / FTP" -Exact`, `act -Field etSftpHost -Text 192.168.77.5`,
  step, kill, step.
- Expect: the same form with the host.
- Defect if: the type chooser, or an empty field.

### 9. death.folder-picker - the system folder picker open

- Do: Add, `act -TapLabel "Local Folder" -Exact`, `act -Tap btnAddManually`, `act -Tap btnBrowseWithSAF`,
  `step -System`, `kill -System`, then `act -Tap button1`, confirm Allow, step.
- Expect: the local folder form listing the picked folder.
- Defect if: the type chooser, a stray button, or the picked folder missing.

### 10. death.settings-search - a query in settings search

- Do: `act -Tap btnSettings`, `act -Tap searchButton`, `act -Field searchInput -Text theme`, step, kill, step.
- Expect: the search with its query and results.
- Defect if: plain settings.

### 11. death.welcome - the welcome tutorial on its third page

- Do: settings, search `welcome`, open it and tap Welcome Tutorial, `act -Tap btnNext` twice, step, kill, step.
- Expect: the same page.
- Defect if: the first page or the main screen.

### 12. death.copy - a copy in flight

- Do: make a file large enough to still be copying a few seconds later (`adb.ps1 shell -Cmd "dd if=/dev/urandom
  of=<root>/src/walk_huge.mp4 bs=1048576 count=150"`, `md5sum` it), select it, copy to `dst`, `kill -Hard`
  at once, wait 60 s.
- Expect: exactly one complete file in `dst`, no `.temp_copy` left.
- Defect if: missing, truncated, duplicated, or a leftover temp file.
- Truth: `walk.ps1 fs -Path dst` and the md5 taken before the copy.

### 13. death.move - a move in flight

- Do: as 12 with move.
- Expect: one complete file in `dst`, none in `src`.
- Defect if: the file is in both, in neither, or truncated.
- Truth: `walk.ps1 fs -Path src` and `-Path dst`.

### 14. death.quick-launch - the "add a tile" picker of the quick-launch panel

- Do: main menu, Quick launch, tap an empty tile, open the feature list, step, kill, step.
- Expect: judge with care - the panel host is excluded from Recents by design, so a return to the main screen
  is not by itself a defect.
- Defect if: a half-added or duplicated tile afterwards.

### 15. death.launcher-add - an add flow on the app's own home screen

- Do: with the app as the home screen, start adding an item, step, `kill -Hard`, step.
- Expect: the home screen intact, no half-added item.
- Defect if: a broken or duplicated item.
