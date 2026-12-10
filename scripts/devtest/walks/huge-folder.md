<sub class="doc-stamp">26.12.10 02:08</sub>

# Huge folder - ten thousand files

- requires: add-resources
- flavor: standard

## Intent

A user's camera folder has ten thousand pictures. They expect it to open soon, scroll without freezing,
and let them sort and search.

Start the run with `walk.ps1 begin -Scenario add-resources,huge-folder -Fresh -Yes -BulkCount 10000`.
The files are `<root>/bulk/bulk_000001.jpg` .. `bulk_010000.jpg`; creating them takes a while.

## Walk

### 1. huge.add - register the folder

- Do: add `<root>/bulk` the way `add-resources` adds `src` (pick `bulk` in the system picker), then
  `walk.ps1 step -Name huge.add -Settle 3000`
- Expect: the resource appears; the count reaches 10000, with visible progress while it is being counted.
- Defect if: a count that stalls or stops short, a frozen screen, a not-responding dialog.

### 2. huge.open - open it

- Do: `walk.ps1 step -Name huge.open -TapLabel bulk -Exact -Settle 3000`, then
  `walk.ps1 step -Name huge.open-later -Settle 10000`
- Expect: rows within the first frame or a progress indication; thumbnails fill in.
- Defect if: a blank list in the second frame, a count below 10000, no progress words.

### 3. huge.scroll - scroll hard

- Do: `walk.ps1 step -Name huge.scroll -Scroll down -Repeat 20 -Settle 2000`
- Expect: the list moved far and the visible rows have thumbnails after the settle.
- Defect if: placeholders that never load, a jump back to the top, a not-responding dialog, a crash.

### 4. huge.sort - reverse the order

- Do: `walk.ps1 act -Tap btnSort`, `walk.ps1 step -Name huge.sort -TapLabel "Name (Z-A)" -Exact -Settle 5000`
- Expect: `bulk_010000.jpg` first.
- Defect if: only the loaded page is sorted, a freeze, no sign that sorting is running.

### 5. huge.search - find one file

- Do: `walk.ps1 act -Tap btnSearch`, `walk.ps1 step -Name huge.search -Field etSearchQuery -Text 009999 -Settle 4000`
- Expect: exactly `bulk_009999.jpg`.
- Defect if: no result although the file exists, a result only after scrolling, a frozen keyboard.
