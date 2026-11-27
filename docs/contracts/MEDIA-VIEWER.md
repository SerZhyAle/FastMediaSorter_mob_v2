<sub class="doc-stamp">26.11.26 08:38</sub>

# Pointer - `MEDIA-VIEWER`

| | |
| --- | --- |
| **Id** | `MEDIA-VIEWER` |
| **Version** | 1.0, active. Owner: shared |
| **Home** | `media-viewer/README.md` in the shared contracts catalog |
| **Role here** | consumer, scoped - the phone's Browse list and player family, and the watch image viewer and its slideshow |

## What this repository must do to stay conformant

- The browsing order, filter and junk exclusion, the slideshow's interval floor, end-of-list, shuffle, keep-awake
  and manual-navigation behaviour follow the contract's rules for every offered function; an unoffered function is
  declared, never silently half-done.
- A shuffle never shows the same file twice in a row across a cycle seam (rule 5.5).
- The keymap, still-image zoom, locale collation and destination-slot rules are implemented; the
  conformance state is recorded below in "Conformance cases" (ticket S4661).
- The deviations currently open are recorded as exceptions in the catalog's registry.

## Conformance cases

Phone in-app player is the supported profile for every clause below; the standalone players keep
pinch zoom and wheel paging. The standalone photo and GIF player routes the zoom keys and Ctrl+wheel through the
same 1.25 step, fit and actual-size targets (S4898); the standalone video's key zoom is a permanent variant below.

| Clause | Positive case | Negative case | Proof |
| --- | --- | --- | --- |
| MV-1.1 name sort | `ё` sorts beside `е` in the interface locale, for files and for folders; case does not order | `ё` never sorts after `я`; descending is the exact reverse; folders stay ascending whatever the file order | `LocaleNameCollatorTest`, `BrowseFileListManagerTest` |
| MV-1.3 folders first, stable ties | navigation folders precede every file in each sort mode | a file never sorts above a folder | `BrowseFileListManagerTest` |
| MV-1.6 junk before classification | `Thumbs.db`, `desktop.ini`, `.DS_Store`, `*.tmp`, `*.swp`, `*.~*` are dropped in every scanner | a media file with a junk-like stem is kept | `MediaTypeUtilsTest`, `MediaCategoryClassifierTest` |
| MV-2.1 random excludes current | the random pick never returns the current file when another exists | a one-file list returns that file | `PlayerNavigationManager.navigateRandomFromButton`, source reading |
| MV-3.5 view-only rotation | a quarter turn rotates the view only | no file write happens on rotate; the file edit is the separate explicit `RotateImageUseCase` | `ImageLoadingManager.applyRotation`, source reading |
| MV-3.1 zoom step | `view.zoom_in` on IMAGE and VIDEO steps multiplicatively by 1.25 | on PDF the command returns false and pages stay | `ViewerZoomMathTest`, `PlayerKeyboardHandlerMediaViewerTest` |
| MV-3.2 fit / actual size | `view.fit_screen`, `view.zoom_reset` and `view.zoom_actual_size` route as zoom actions; actual size scales relative to the fitted size, bounds raised to reach it | non-media types return false | `ViewerZoomMathTest`, `PlayerKeyboardHandlerMediaViewerTest` |
| MV-3.4 on-screen buttons | photoView zoom buttons step a still image by 1.25 | a PDF page keeps the former additive 0.5 step | `ViewerZoomMath`, `PlayerControlsSetupManager` gate |
| MV-3.7 Ctrl+wheel | Ctrl+wheel on a still or video zooms at the pointer and is consumed | without Ctrl the wheel pages as before; zoom is never called | `PlayerKeyboardHandlerMediaViewerTest` |
| MV-4.1 global slots | slot 3 is the third entry of the full ordered destination list whichever resource is open | slot 0/11 and past the list resolve to nothing; an empty slot is a no-op | `DestinationSlotResolverTest` |
| MV-4.2 digit moves, Shift+digit copies | `sorting.op_slot_3` moves, `sorting.copy_slot_3` copies; a user remap beats a new default on the same key | a slot key is a no-op when the operation is unavailable on the resource | `PlayerKeyboardHandlerMediaViewerTest`, `KeyBindingManagerTest` |
| MV-4.3 collision named | a collision-skipped file is named with its folder on the transfer completion toast, local, SAF and SMB destinations alike; FTP and SFTP refuse a collision with a named error and keep the source | a clean transfer names nothing | `TransferSkipSummaryTest`, `BrowseFileOperationsManager` `showTerminalDoneMessage`, `SmbFileOperationHandler` move loop |
| MV-4.4 same-folder refusal | a move/copy whose destination holds the file already shows an explanatory toast and enqueues nothing | a different destination transfers normally | `SameFolderTransferPolicyTest`, `PlayerKeyboardHandlerMediaViewerTest` |
| MV-4.5 moved item removed | after a successful move the old list item is removed and the next file shown | a failed or skipped move keeps the item | `PlayerNavigationCoordinator.dropCurrentFile`, source reading |
| MV-5 slideshow | default 10 s, 1 s floor at the controller and the preset path, play to end, normal order wraps, random is a no-repeat cycle whose new cycle never starts with the last item, countdown only above 3 s, manual navigation restarts the timer | an interval below 1 s is raised to 1 s; no item repeats across a cycle seam | `PlayerNavigationCoordinatorShuffleTest`, `DeviceProfilePresetApplierSlideshowIntervalTest` |
| MV-5.2 repeated start | a repeated start of a running show halves the running interval down to the 1 s floor | the stored interval preference is never written by it; stopping the show restores the stored interval | `PlayerViewModel.accelerateRunningSlideShow`, `StandalonePlayerViewModel.startOrAccelerateSlideshow`, source reading |
| MV-6 capabilities | classifying an extension never claims decoding; unrendered image kinds are classified, not listed | `.svg`, `.tiff`, `.ico`, `.wmf`, `.emf` never reach the gallery | `MediaCategoryClassifierTest` |

Device evidence (emulator key and wheel injection over the clauses above) is collected by the
ticket's device test at the release; its verdict is recorded
in the ticket's `## Last Audit` block.

Declared not offered on the phone: rule 1.2 natural-number order, rule 2.2 jump to a number, rule 2.3
opening another file through the platform picker.

## Permanent variants

Each is recorded in the catalog's registry as a permanent supported variant; this section is the place its
design record is linked from.

- Phone, rule 1.8 - the Browse kind filter offers the product's routing kinds instead of the
  `MEDIA-CLASSIFICATION` categories. Design record: S4353 research 02 section 3.3 (MV-1.8), dated 2026-10-18,
  `PLAN/archive/S4353_contract-sync-20261017/research/02_media-streams.md`.
- Watch, rules 5.1 and 5.7 - the standalone slideshow default is 5 s and no countdown is drawn. Design record:
  S4353 research 02 section 3.4, dated 2026-10-18, same file.
- Watch, rule 3 - the crown steps the image zoom by 1.25 about the centre in a 1-4 range, with no actual-size
  target and no view rotation; pinch and pan work only in crop mode. On a round screen of about 1.2 inches one
  finger both pages and dismisses, the actual size of a multi-megapixel photo on 480 px is an arbitrary fragment,
  and the crown is taken by zoom. Design record: S4898 section 3, dated 2026-11-26, `PLAN/S4898_contract-sync-watch-ui-contract-gaps.md`.
- Phone standalone video player, rules 3.1-3.2 - the zoom keys are not offered: the standalone video has no zoom
  surface the in-app player's `VideoZoom` understands, and the host opens one file handed over by another app.
  Design record: S4898 section 3, dated 2026-11-26, same file.

## Where it lives here

- Browse order and filter: `app_v2/.../ui/browse/filelist/BrowseFileListManager.kt`,
  `app_v2/.../ui/browse/cache/BrowseCacheManager.kt`, `app_v2/.../ui/browse/managers/BrowseFilterDialogManager.kt`.
- Player and slideshow: `app_v2/.../ui/player/SlideshowController.kt`,
  `app_v2/.../ui/player/helpers/PlayerNavigationCoordinator.kt`, `app_v2/.../ui/player/helpers/PlayerNavigationManager.kt`.
- Watch: `wear/.../ui/slideshow/ImageSlideshowController.kt`, `wear/.../ui/player/image/ImageViewerViewModel.kt`.
