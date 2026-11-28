<sub class="doc-stamp">26.11.27 18:46</sub>

# Contract pointers

Every file in this folder is a **pointer**, never a copy. The contracts themselves live in the shared
contracts catalog, whose location is named in exactly one file in this repository -
[`CLAUDE.md`](../../CLAUDE.md), the cross-project contracts bullet. Everything else, here and in the
source, cites a contract by its **id** and a rule or section number: `STREAM-BANK rule 4`,
`OCR-OVERLAY rule 12`, `FDSEC-FORMAT.md section 8`. Never a path, because whoever clones this repository
does not have the drive the catalog sits on.

A pointer that grows a second page has become a copy. If this repository ever disagrees with a contract,
that difference is an amendment to write in the catalog or a dated exception to record in its registry -
not a local edit and not a local copy kept "in sync". Verification dates and exceptions live only in the
catalog's `_meta/REGISTRY.md`; none are repeated here.

The one-page summary of the same set, with the one obligation each contract puts on this product, is
[`../CROSS_PROJECT_CONTRACTS.md`](../CROSS_PROJECT_CONTRACTS.md). The two must name the same ids and
versions; a version bump in the catalog updates both, and
`scripts/quality/assert-contract-pointers.ps1` (in `.\a.ps1 fg`) holds the pointers, this index, the summary and the
catalog registry to one set of ids and versions.

| Pointer | Id | This product's role |
| --- | --- | --- |
| [`TEST-LAB.md`](TEST-LAB.md) | `TEST-LAB` | Android platform owner and reporter |
| [`STREAM-BANK.md`](STREAM-BANK.md) | `STREAM-BANK` | owner; producer (publish script) and consumer (phone and watch importers) |
| [`LIVE-BROADCAST.md`](LIVE-BROADCAST.md) | `LIVE-BROADCAST` | owner; producer and receiver (phone and watch), and a consumer of its own descriptor |
| [`FMSCFG.md`](FMSCFG.md) | `FMSCFG` | consumer (the `.fmscfg` importer); also writes `.fmscfg` files and `FMSCFG1:` QR payloads |
| [`SHARE-SESSION.md`](SHARE-SESSION.md) | `SHARE-SESSION` | client - the SFTP connection to a shared folder |
| [`ANYWHERE-ACCESS.md`](ANYWHERE-ACCESS.md) | `ANYWHERE-ACCESS` | owner; reference producer (phone shares over rendezvous/tunnel) and consumer (reads others' shares) |
| [`DEVICE-EXCHANGE.md`](DEVICE-EXCHANGE.md) | `DEVICE-EXCHANGE` | owner; phone - resource producer and consumer, broadcaster, receiver; watch - broadcaster of sound and receiver of sound and video |
| [`REMOTE-CONTROL.md`](REMOTE-CONTROL.md) | `REMOTE-CONTROL` | target - the phone app answers commands from the account's other devices |
| [`OCR-OVERLAY.md`](OCR-OVERLAY.md) | `OCR-OVERLAY` | consumer - the player's OCR + translation overlay |
| [`LETTERBOX-FILL.md`](LETTERBOX-FILL.md) | `LETTERBOX-BARS`, `LETTERBOX-HALO` | consumer - the player's edge-extended background behind a fitted photo |
| [`OCR-ACCURACY.md`](OCR-ACCURACY.md) | `OCR-ACCURACY` | owner of the record |
| [`FDSEC.md`](FDSEC.md) | `FDSEC-FORMAT`, `FDSEC-BEHAVIOUR` | a port: writer and reader of `.fd-sec` containers, phone and watch |
| [`INSTALL-TRUST.md`](INSTALL-TRUST.md) | `INSTALL-TRUST` | producer - the sideload trust page |
| [`WAVE-PARTICLES.md`](WAVE-PARTICLES.md) | `WAVE-PARTICLES` | owner; producer on phone, launcher, watch and the website |
| [`ICON-SET.md`](ICON-SET.md) | `ICON-SET` | owner and reference implementation; phone, launcher, watch, docs and site |
| [`ICON-EXTERNAL.md`](ICON-EXTERNAL.md) | `ICON-EXTERNAL` | owner; phone, launcher and watch |
| [`CHECK-VERDICT.md`](CHECK-VERDICT.md) | `CHECK-VERDICT` | owner and reference implementation |
| [`CHECK-BASELINE.md`](CHECK-BASELINE.md) | `CHECK-BASELINE` | owner |
| [`CONTEXT-HELP.md`](CONTEXT-HELP.md) | `CONTEXT-HELP` | consumer - the phone app's F1 and `?` help, help map and offline help pages; the watch app's reasoned `none` map |
| [`CHECK-PLACEMENT.md`](CHECK-PLACEMENT.md) | `CHECK-PLACEMENT` | owner |
| [`BUILD-EVIDENCE.md`](BUILD-EVIDENCE.md) | `BUILD-EVIDENCE` | owner |
| [`ICON-RENDER.md`](ICON-RENDER.md) | `ICON-RENDER` | owner and reference implementation; phone, launcher, watch, docs and site |
| [`PRODUCT-IDENTITY.md`](PRODUCT-IDENTITY.md) | `PRODUCT-IDENTITY` | consumer - one master of the product mark, generated renditions, help head and glyphs |
| [`PAGE-CONTENT.md`](PAGE-CONTENT.md) | `PAGE-CONTENT` | consumer - the product site |
| [`PAGE-STYLE.md`](PAGE-STYLE.md) | `PAGE-STYLE` | consumer - the product site |
| [`SITE-FAMILY-MAP.md`](SITE-FAMILY-MAP.md) | `SITE-FAMILY-MAP` | consumer - the product site's footer |
| [`ABOUT-PAGE.md`](ABOUT-PAGE.md) | `ABOUT-PAGE` | consumer - the phone About group and the watch About screen |
| [`MEDIA-CLASSIFICATION.md`](MEDIA-CLASSIFICATION.md) | `MEDIA-CLASSIFICATION` | owner; producer and consumer (file and stream media category classifier) |
| [`CAPTURE-OUTPUT.md`](CAPTURE-OUTPUT.md) | `CAPTURE-OUTPUT` | owner; producer (screenshots, recordings, photos, frames, text and translation files) |
| [`PACKAGE-VERSIONING.md`](PACKAGE-VERSIONING.md) | `PACKAGE-VERSIONING` | owner and reference implementation (the version stamps of the phone app, the watch app and the watch face) |
| [`GOOGLE-PLAY.md`](GOOGLE-PLAY.md) | `GOOGLE-PLAY` | owner and publisher (the phone and watch console app and the watch face console app) |
| [`LAN-DISCOVERY.md`](LAN-DISCOVERY.md) | `LAN-DISCOVERY` | consumer (companion SFTP mDNS/DNS-SD discovery) |
| [`UPDATE-MANIFEST.md`](UPDATE-MANIFEST.md) | `UPDATE-MANIFEST` | declared consumer; no feed client ships yet |
| [`DIAGNOSTIC-REPORT.md`](DIAGNOSTIC-REPORT.md) | `DIAGNOSTIC-REPORT` | producer and consumer (sanitized diagnostic logs and export bundle) |
| [`USER-PLAYLIST.md`](USER-PLAYLIST.md) | `USER-PLAYLIST` | consumer (stream playlist import and parsing) |
| [`REPO-STAMP.md`](REPO-STAMP.md) | `REPO-STAMP` | adopter - `.sza-canon.json` |
| [`HARNESS-PROFILE.md`](HARNESS-PROFILE.md) | `HARNESS-PROFILE` | adopter - `.sza-profile.json` |
| [`REPO-LAYOUT.md`](REPO-LAYOUT.md) | `REPO-LAYOUT` | adopter - the names tools address by |
| [`RULE-DELIVERY.md`](RULE-DELIVERY.md) | `RULE-DELIVERY` | adopter - the `sza` plugin |
| [`DOC-INTERNAL-QUALITY.md`](DOC-INTERNAL-QUALITY.md) | `DOC-INTERNAL-QUALITY` | owner and reference implementation (internal engineering docs quality) |
| [`DOC-EXTERNAL-QUALITY.md`](DOC-EXTERNAL-QUALITY.md) | `DOC-EXTERNAL-QUALITY` | owner and reference implementation (external published docs quality) |
| [`PRODUCT-SITE.md`](PRODUCT-SITE.md) | `SITE-STRUCTURE`, `SITE-EXPERIENCE`, `SITE-REPRESENTATION` | owner and reference implementation (the product site and its help portal: pages, look and behaviour, how the product and each function are presented) |
| [`INPUT-PARITY.md`](INPUT-PARITY.md) | `INPUT-PARITY` | steward of the touch, gamepad and TV remote / D-pad columns |
| [`MEDIA-VIEWER.md`](MEDIA-VIEWER.md) | `MEDIA-VIEWER` | consumer, scoped - the phone's Browse list and player, the watch image slideshow |
| [`UI-SIZING.md`](UI-SIZING.md) | `UI-SIZING` | consumer - phone, launcher and watch (migration S4619) |
| [`BUTTONS.md`](BUTTONS.md) | `BUTTONS` | consumer - phone, launcher, watch and the help pages (migration S4619) |
| [`BOOLEAN-OPTION.md`](BOOLEAN-OPTION.md) | `BOOLEAN-OPTION` | consumer - phone, launcher and watch settings (migration S4619) |
| [`COLLAPSIBLE-GROUP.md`](COLLAPSIBLE-GROUP.md) | `COLLAPSIBLE-GROUP` | consumer - phone, launcher and watch (migration S4619) |
| [`SETTINGS-NAVIGATION.md`](SETTINGS-NAVIGATION.md) | `SETTINGS-NAVIGATION` | consumer - main settings, settings dialogs and watch settings (phone form by owner decision S4634) |
| [`EXCHANGE-MARK.md`](EXCHANGE-MARK.md) | `EXCHANGE-MARK` | consumer - mark of the exchange server on phone, watch, portal and docs |
| [`RELEASE-LEDGER.md`](RELEASE-LEDGER.md) | `RELEASE-LEDGER` | adopter - the release ledger of the phone, watch app and watch face; the canon ships the only writer |
