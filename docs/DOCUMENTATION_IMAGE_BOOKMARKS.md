<sub class="doc-stamp">26.12.11 01:28</sub>

# Documentation Image Bookmarks Specification & Authoring Guide

This specification defines the canonical image bookmark format for the FastMediaSorter v2 documentation corpus (S2977).

## Purpose

To enable authors of all 22 thematic documentation tickets (S2946 - S2967) to author rich, illustrated culinary recipes without needing to manually capture or crop screenshots. Authors insert standardized image bookmark placeholders specifying the desired screen, state, and device profile.

During **Phase B (Batch Capture)**, automated capture scenarios execute on target emulators/devices and replace the bookmark placeholders with optimized production screenshots.

---

## Canonical Image Bookmark Syntax

When an image bookmark is not yet captured on disk, `scripts/docs/generate-docs-pages.ps1` emits it as an empty `hidden` marker keeping all `data-*` attributes for `scripts/quality/assert-docs-screenshots.ps1` while hiding uncaptured placeholders from readers:

```html
<div class="doc-img-bookmark" hidden
     data-shot-id="audio.queue-reorder"
     data-device-profile="phone"
     data-screen-state="audio-queue-active"
     data-alt="Music player playback queue view displaying track list and drag-reorder handles"
     data-caption="Figure: Reordering tracks in the active playback queue."
     data-title="Screenshot: Audio Playback Queue"
     data-desc="Shows multi-track queue with drag handles and shuffle button active."></div>
```

---

## Data Attributes Reference

| Attribute | Required | Description | Example |
|-----------|:--------:|-------------|---------|
| `data-shot-id` | Yes | Unique dot-separated screenshot identifier | `audio.queue-reorder`, `settings.search-query` |
| `data-device-profile` | Yes | Target device profile (`phone`, `tablet`, `wear-round`, `wear-square`) | `phone`, `wear-round` |
| `data-screen-state` | Yes | Identifier of the UI screen state or dialog | `settings-overview-main`, `browser-multiselect` |
| `data-alt` | Yes | Complete accessibility alt-text for the eventual image | `"Browsing local storage folders with metadata badges"` |
| `data-caption` | No | Optional figure caption text | `"Figure 1: Navigating storage folders."` |
| `data-title` | No | Optional short screenshot title used in capture manifests | `"Screenshot: Audio Playback Queue"` |
| `data-desc` | No | Optional short description of the target screen state | `"Shows multi-track queue with drag handles."` |

---

## Supported Device Profiles

1. `phone`: Standard Android Phone (1080x2400 portrait / landscape)
2. `tablet`: Android Tablet (1920x1200 / 2560x1600 landscape)
3. `wear-round`: Wear OS Round Watch (Large 227dp / Small 192dp)
4. `wear-square`: Wear OS Square Watch

---

## Validation & Quality Gates

- `scripts/quality/assert-site-representation-pages.ps1` checks `SITE-REPRESENTATION` 0.2 rules 7 and 10 across all published (non-`noindex`) recipes in `en`, `ru` and `uk`: every step must carry `image`, a registered `image_bookmark` (`shot_id` in `docs/docs-screenshots-manifest.jsonl`), or `figure_exempt: vendor-ui` with a non-empty `figure_exempt_reason` (for third-party / OS / storefront interfaces per `DOC-EXTERNAL-QUALITY` section 8 item E, emitted on the step container as `data-figure-exempt="vendor-ui"`), and no function page may repeat setting defaults covered by `SETTINGS_REFERENCE*.html`.
- `scripts/quality/assert-docs-screenshots.ps1` parses all HTML/Markdown files in `documentation/`.
- `scripts/quality/assert-docs-screenshots-clean.ps1` checks published PNGs under `documentation/assets/images/` for debug-build marks (bottom-right version overlay, `-DEBUG` suffixes, the `Debug logs and test tools` settings group, Chucker, and the debug launcher icon). Published screenshots must be captured from `standardRelease` (`com.sza.fastmediasorter`).
- `scripts/docs/capture-docs-screenshots.ps1` warns if a `.debug` build is in the foreground and rejects encoded frames containing debug-build marks before saving.
- The closure (`scripts/post-change.ps1`) runs `assert-docs-screenshots.ps1`, fatal, whenever the changed set carries a file under `documentation/`, `docs/content/` or `docs/docs-pages-manifest.jsonl`, and runs `assert-docs-screenshots-clean.ps1` whenever `documentation/assets/images/*.png` changes.
- In normal development mode, valid image bookmarks are counted and reported as pending capture items.
- In strict mode (`-Strict`, used in release certification S2975), any unrendered image bookmark causes a gate failure.
