<sub class="doc-stamp">26.12.10 02:08</sub>

# Hostile names - show them, open them, copy and rename them unchanged

- requires: hostile-media
- flavor: standard

## Intent

A user's files carry emoji, symbols, right-to-left text and very long names. They expect to read each
name as it is, to open the file, and to find the same name after a copy.

The folder is `hostile/names`; every picture shows its seed id (`emoji`, `hash`, `rtl` ..), so a name
paired with the wrong picture is visible. Shared storage is case-insensitive, so `CaseTwin.jpg` and
`casetwin.jpg` normally leave one file; `begin` prints that as `COLLIDES`.

## Walk

### 1. names.list - every name as it is

- Do: open `hostile`, then `names`, then `walk.ps1 step -Name names.list -Settle 4000` and
  `walk.ps1 step -Name names.list-end -Scroll down -Bottom`
- Expect: one row per file on disk; emoji and Hebrew/Arabic readable; `#`, `%`, `?`, quotes and double
  spaces shown literally; the two 255-byte names truncated cleanly.
- Truth: `walk.ps1 fs -Path hostile/names`
- Defect if: `%20` shown as a space, a name cut at `#` or `?`, a raw content URI, a row without a name, a
  right-to-left override that disorders the rest of the row, a long name pushing the row buttons off screen.

### 2. names.open - open each

- Do: open the first file, then page through all of them: `walk.ps1 step -Name names.open-<n> -Settle 2000`
  after each `walk.ps1 act -Scroll left`
- Expect: each file displays (including `no_extension` and the leading-dot file when listed) with the
  title matching the picture's seed id.
- Defect if: "file not found", another file's picture, a crash.

### 3. names.copy - copy them all

- Do: back to the list, select all, copy to `dst`, then `walk.ps1 step -Name names.copy -Settle 5000`
- Expect: a completion message whose count matches the selection, and no failures.
- Truth: `walk.ps1 fs -Path dst` - every name reads `same-as-fixture`.
- Defect if: a changed, shortened or percent-encoded name, a missing file, success reported for a file
  that is not there.

### 4. names.rename - rename a difficult file

- Do: use `btnRenameItem` on the `hash#tag.jpg` row, then
  `walk.ps1 step -Name names.rename-dialog` and confirm a new ASCII name containing `#` and `%`.
- Expect: the dialog starts with the full old name; the new name is applied literally.
- Truth: `walk.ps1 fs -Path hostile/names`
- Defect if: the old name is decoded or cut in the field, the extension is lost, the list keeps the old row.

### 5. names.search - search for symbols

- Do: `walk.ps1 act -Tap btnSearch`, `walk.ps1 step -Name names.search-percent -Field etSearchQuery -Text %`
- Expect: only the names containing `%`.
- Defect if: everything or nothing matches.
