<sub class="doc-stamp">26.12.31 14:30</sub>

# On-demand delivery inventory (S0386)

Human-readable index of the heavy payloads delivered on demand. The binaries themselves are **not**
committed here (that would bloat the git history); they live as **GitHub Release assets** at a
permanent address, which is free and does not count against the repo size. This file is the visible
inventory of what is hosted.

## Permanent address

```
https://github.com/SerZhyAle/FastMediaSorter_mob_v2/releases/download/delivery-so-v1/<asset>
```

The release tag `delivery-so-v1` is a **permanent home**, not a version - every app version fetches
from here. (The `-v1` in the tag is legacy naming; element versioning lives in the file name, below.)

## Naming convention - version is in the FILE NAME

```
<abi>-<soname>-<rev>.so      e.g.  arm64-v8a-libtesseract-v1.so
<name>-<rev>.<ext>           e.g.  anim_audio_bg_1-v1.mp4
```

- `<abi>` ∈ { arm64-v8a, armeabi-v7a, x86, x86_64 } (Paddle: arm64-v8a only).
- `<rev>` is the element revision. When an element changes incompatibly (e.g. a new OCR engine that
  needs app changes), upload a **new file** `…-v2.so` next to the old one; the old `…-v1.so` stays
  forever so already-released app versions keep working. The app's compiled
  `DeliverableDescriptorCatalog` pins, per app version, the exact file name + its SHA-256 + size, so a
  new app version requests `-v2` while older ones keep requesting `-v1`. Never delete an old rev.
- On the device the file is stored under its plain name (`libtesseract.so`); only the remote asset
  name carries the ABI + rev.
- **Exception (S1483) - artwork payloads carry no rev.** The channel-preview and stream-logo atlases
  are published under stable names (`channel-preview-tiles.zip`, `stream-logo-tiles.zip` and their
  `-coords.json` sidecars), so a rebuild lands exactly where existing installs already look. They are
  refreshed in place rather than versioned alongside.

## Authoritative integrity anchors

The pinned SHA-256 + min-size for every file live in
`app_v2/.../data/delivery/DeliverableDescriptorCatalog.kt` (compiled into the APK). The mirror cannot
substitute a payload - a mismatch fails verification and the app falls back to the bundled descriptor.

**Exception (S1483) - the artwork payloads are not hash-pinned.** The two atlases are verified by
structure and minimum size instead of by a hash frozen into the build, which is what lets them be
refreshed in place under a stable name. Every other payload is pinned as described above.

**That minimum size is a truncation guard, never an estimate (S2652).** For a pinned payload the two
coincide, because the descriptor is generated from the file it pins; for an unpinned one the floor is
round and small (1 MB for a tile pack) and reading it as a size promised the user 1 MB against a
14 MB download. The size shown before a download therefore comes from the published payload itself -
`artwork-manifest.json` for the atlases, `Content-Length` for `stream-catalog.zip` - and the numbers
compiled into `DeliverableInventoryImpl` are the offline fallback, kept honest by the release-scope
gate `scripts/quality/assert-delivery-size-estimates.ps1`.

## What state a set is in

An asset sitting on the release proves nothing about whether the app still uses it: revisions are
**never deleted**, so a withdrawn payload looks exactly like a live one. The only thing that decides
whether a set travels over the network is whether it appears in `bundledSets()` of the flavor's
`app_v2/src/<flavor>/java/com/sza/fastmediasorter/di/*BundledDeliverableSetsModule.kt` - a set listed
there reports as already installed and its download is suppressed. The three sections below are keyed
on that, so each set appears in exactly one of them (S2066).

## Delivered over the network (absent from `bundledSets()`)

- **Set C - audio-player background videos**: `anim_audio_bg_1-v1.mp4` .. `anim_audio_bg_11-v1.mp4` (H.264 Constrained Baseline, 1024x576, 24fps, ~800k cap - tuned for low-power car/cheap audio decoders; S0407)
- **Channel-preview atlas (S1154)** - streams flavors: `channel-preview-tiles.zip`,
  `channel-preview-coords.json`. A pure data payload, so it is not gated as native code and downloads
  on Play installs too. Stable names, no rev, no pinned hash - see the S1483 note above.
- **Stream logo atlas (S1201)** - streams flavors: `stream-logo-tiles.zip`,
  `stream-logo-coords.json`. Same shape and same S1483 policy as the preview atlas; it exists
  separately because a station with no video track can never have a captured frame, and the two
  payloads are worth refusing independently.
- **Set E - libVLC decoder (noLegal, arm64-v8a only)** - `arm64-v8a-libvlc-v2.so` (45,875,392 bytes),
  `arm64-v8a-libvlcjni-v2.so` (101,104 bytes). Extracted from `org.videolan.android:libvlc-all:3.7.8`
  and republished by `scripts/builders/publish-libvlc-so.ps1`, which refuses to upload when a measured
  hash differs from its pin in `scripts/builders/libvlc-delivery.json`.
  Prior `v1` assets (`arm64-v8a-libvlc-v1.so` 46,087,168 bytes, `arm64-v8a-libvlcjni-v1.so` 94,440 bytes,
  from `libvlc-all:3.7.5`) stay permanently on the release for already-shipped installs.
  This set is **downloaded, never bundled**: it is the reason S1971 exists, since the two files are
  27 % of the noLegal APK. Descriptor order matters - `libvlc.so` loads before `libvlcjni.so`, because
  libVLC's own `loadLibraries()` answers a failed load with `System.exit(1)` rather than an exception.
  `libc++_shared.so` is **not** part of the set: the APK's copy comes from another dependency and the
  runtime pairing is left exactly as it is today.
- **Corresponding source of Set E (FMSAND-6026)** - no app version fetches these; they are the source
  offer for the two binaries above, which as a whole are GPL-3.0-or-later:
  - `v2`: `libvlc-3.7.8-sources-v2.tar`, `libvlc-3.7.8-build-config-v2.txt`
  - `v1`: `libvlc-3.7.5-sources-v1.tar`, `libvlc-3.7.5-build-config-v1.txt`

  Each archive holds libvlcjni, VLC with its Android patches applied and the source archive of every
  linked library; the text file carries the commits, the compiler, the configure line and the list of GPL
  parts. They stay on the release for as long as the binary of the same revision does. Built by
  `scripts/builders/package-libvlc-sources.sh`, uploaded before the binaries by the publisher, checked by
  `scripts/quality/assert-libvlc-delivery.ps1`.

## Bundled in the APK - asset retained for older installs

S0971 returned these to the APK for every flavor, so no shipped version fetches them over the network.
All four flavor modules list them in `bundledSets()`. The assets stay hosted because app versions
released before that change still request them.

- **Set B - OCR engines (Tesseract)** - all 4 ABIs, 4 libs each:
  `<abi>-libjpeg-v1.so`, `<abi>-libpngx-v1.so`, `<abi>-libleptonica-v1.so`, `<abi>-libtesseract-v1.so`
- **Set D - FFmpeg DTS decoder** - all 4 ABIs: `<abi>-libffmpegJNI-v1.so`
- **Set A - ML Kit translation** is bundled too, and is NOT hosted here at all: on store it ships via
  a Play dynamic-feature; on sideload/VR it stays bundled in the base (Google `.so` are not re-hosted).

## Withdrawn from the app

The app carries no descriptor for these, so nothing requests them. The assets remain on the release
only because a revision is never deleted - an install from before the withdrawal must keep working.

- **PaddleOCR (was part of Set B, noLegal)** - arm64-v8a only:
  `arm64-v8a-libpaddle_light_api_shared-v1.so`, `arm64-v8a-libpaddle_lite_jni-v1.so`. Withdrawn by
  S1703; `DeliverableDescriptorCatalog.kt` no longer holds a `PADDLE` map, and Tesseract is now the
  only OCR engine any flavor delivers.

## Build-time assets (not on-demand payloads)

Three AARs share this release but play a different role: **no shipped app version fetches any of them.**
All are build-time dependencies, declared in `app_v2/build.gradle.kts` for the standard, noLegal,
legacy and vr flavors, and hosted here only so GitHub Actions can build the app - `app_v2/libs/` is
gitignored, so a CI checkout has no copy of them.

- `fms-ffmpeg-dts.aar` (11,495,586 bytes, sha256 `decba6f7f40fb823bb108246e53a1740ad4a6ebe95fbdfaba1ea2f782b5f961a`) -
  DTS and extended audio codecs. Its absence killed CI loudly: every run died resolving it (S1539).
- `fms-vpx.aar` (818,391 bytes, sha256 `ceb603bbde41cf3324ad6d62cd9fbc3dd59943e6012429fe7222b4f1c6a725a6`) -
  the software VP9 decode backstop. Its absence killed nothing, which is worse: Gradle answers an
  absent `files("libs/..")` with an empty collection, so CI stayed green and built an artifact with
  no libvpx renderer in it, published here only by S2879.
- `fms-av1.aar` (2,124,587 bytes, sha256 `6373001057e0152a48e130db66a250ae2c77071ac844dffe38a5c7ef287f700d`) -
  the software AV1 decode fallback (S1059), rebuilt for Media3 `1.11.1` + dav1d `1.5.1` (S5246). Listed
  in the manifest; republish via `scripts/builders/publish-prebuilt-native-aar.ps1 -Name fms-av1.aar` at release.

Two consequences follow from them being build-time only, and they invert the rules above:

- The names carry **no rev** and each asset is **clobbered** on every rebuild. No released app pins
  them, so there is no old revision to keep alive - CI always wants the current binary.
- Their hashes are **not** in `DeliverableDescriptorCatalog.kt`. The hashes above are recorded here
  for human comparison only; nothing verifies them at runtime because nothing downloads them then.

Which AARs belong to this class is `scripts/ci/prebuilt-native-aars.txt`, read by all three of their
consumers so none can drift. Republish after rebuilding one:
`pwsh -NoProfile -File scripts/builders/publish-prebuilt-native-aar.ps1 -Name <file.aar>`.
Consumed by `scripts/ci/fetch-prebuilt-libs.sh`, which every build job in `android-ci.yml` and
`maestro-tests.yml` runs before Gradle, and by the build's own `verifyPrebuiltNativeAars` task, which
since S2879 fails `pre<Variant>Build` rather than letting a flavor ship without a declared AAR.

## Browser mirror of the stream catalog (S5088)

`stream-catalog.zip` is also served to web pages, which cannot read a release asset, from
`https://raw.githubusercontent.com/SerZhyAle/FastMediaSorter_mob_v2/delivery-web-v1/stream-catalog.zip`:
the one commit of branch `delivery-web-v1`, written by the stream publisher in the same run as the release
upload. No app build reads it. Operating page: `stream-bank/data/README.md` "Browser route".

## Optional URL-override manifest

`delivery-so-v1/delivery-manifest.json` is an optional, stationary file that can override source URLs
(not hashes) to move endpoints without an app release. It is currently absent (the app falls back to
the compiled URLs above), which is a handled, non-error condition.
