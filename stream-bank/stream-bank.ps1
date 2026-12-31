#requires -Version 7
<#
.SYNOPSIS
  Collect, probe, clean, pack and publish the stream bank (data/streams.csv).

.DESCRIPTION
  Runs from any working directory and reads nothing outside its own folder. Every address, limit, path and
  default is in config.psd1; a path typed on the command line is relative to the working directory.

  Verbs (any switch may be added to a verb):
    collect : find new channels, probe them, append the playing ones (the mode without a verb and a mode switch)
    probe   : -CatalogOnly -DeepSignal - measure every row of the bank and write the report
    clean   : probe, then remove the rows measured dead or region-locked (-PruneDead)
    artwork : favicon atlas, logo sheet and tile packs from what the caches hold; no network
    pack    : rebuild the collections and pack the catalog archive into state/; uploads nothing
    publish : -CatalogOnly -SkipLiveness -Publish - pack and upload the bank as it is on disk
    refresh : -RefreshCatalog - the whole cycle, publication included
    status  : what the folder holds: rows, files with hashes, last probe, caches; reads files only
  Unified refresh mode (-RefreshCatalog) runs the complete cycle in one command: candidate discovery
  (including the full iptv-org index by default), header + deep-signal probing with automatic slower
  retry for transient 'unknown' verdicts, S1830-guarded pruning of confirmed 'dead' and 'geo' rows
  ('unknown' is never prunable), incremental favicon/logo/frame-direct preview tile pack generation
  (48 MiB pack cap, bypassing the 4,114-tile WebP sheet cap), collections rebuild, and guarded
  release + browser route + artwork-manifest publication.

  Default mode discovers public broadcaster streams from direct official feeds and an approved
  subset of the iptv-org index, normalizes them to the 19-column catalog schema, de-duplicates
  against the existing catalog, runs a two-stage liveness + deep-signal probe (with slower 'unknown'
  retry), writes review artifacts to the output dir, and appends the kept rows to streams.csv.

  -Axis accepts either a PowerShell array or comma-separated tokens (e.g. -Axis genres,geo) via
  in-body Normalize-StreamAxes validation.

  Preview mode keeps the old safe workflow: write artifacts only, do not touch streams.csv.

  Catalog-only mode replaces the old standalone liveness checker: probe the current catalog,
  write a maintenance report, and optionally prune confirmed-dead rows.

  Browser route (STREAM-BANK 2.16): -Publish to the delivery-so-v1 tag also mirrors the uploaded ZIP to the
  one commit of branch delivery-web-v1, which a web page can read with CORS, and fails unless the raw URL
  serves those bytes. -SyncBrowserRoute mirrors the asset currently on the release, to seed or repair it.

  Probe behavior (header liveness, default):
    - Uses .NET HttpClient with ResponseHeadersRead, so endless live bodies are NOT downloaded.
    - HEAD first, then GET fallback for media servers that reject HEAD.
    - Shows console progress with done/total, elapsed time, and ETA.

  Deep-signal probe (-DeepSignal, catalog-only): pulls a few KB of REAL media body instead of trusting
  a 2xx on the playlist. For HLS it walks master -> media playlist -> first segment and reads bytes off
  the segment, so a channel that advertises a live playlist but serves no segments is reported 'dead'.
  This catches "declared but not playing" streams that the header probe marks alive. Runs many more
  concurrent runspaces (default -Throttle 48); each fetch is CancellationToken-bounded.

  Region-locked verdict (S1117/S1830): a playlist/segment/manifest/body that returns HTTP 403 or 451 is
  classified 'geo' (region-restricted from this network). By S1830 only verdicts about the channel
  itself ('dead', 'geo') are prunable; 'unknown' (timeout/TLS/5xx) is refused because it does not
  reproduce. An un-pinned deep-signal or -PruneFromReport run prunes 'dead','geo'; header-only prune
  stays conservative ('dead' only).

  Discovery append gate (S0805): in the default discovery mode the same deep-signal verification runs
  as a SECOND stage after the header probe - only header-alive candidates are re-probed for real media
  bytes, and only signal-verified rows are appended to streams.csv. This stops "pseudo-alive" channels
  (playlist 2xx but no segment) from entering the shipped catalog. Opt out with -SkipDeepSignal for a
  fast prowl; -SkipLiveness (no probing at all) skips both stages. Unprobed rows never enter the bank:
  either switch is refused unless the run is a preview (-PreviewOnly; -RefreshCatalog also accepts
  -DryRun). -CatalogOnly appends nothing and is not affected.

  Exit codes:
    0  done.
    1  the run failed; the message says at which step.
    2  refused invocation (a probe skip on a run that writes the bank); nothing was written.

  Sources by axis:
    official : curated direct HLS feeds published by broadcasters and public institutions.
    livetv : approved iptv-org channels only; each channel id AND stream host must match the
             official-source policy. Header-gated (referrer/UA) streams are dropped.
    genres : radio-browser community DB by exact tag (AUDIO), top by clickcount.
    geo    : radio-browser by country + iptv-org by country (under-represented regions).
    webcam : curated public 24/7 HLS webcams (weather, wildlife, beaches, zoo animals), liveness-filtered.
    iptvindex : opt-in; every channel of the iptv-org index, no allowlist and no row cap, one playing
             address per channel. -IptvIdPattern narrows it by channel id.

  Inclusion policy (owner ruling 2026-12-13): a channel that plays belongs in the catalog, whoever
  transmits it; one that does not play does not. The allowlist of the livetv and geo axes only keeps
  a routine run short, it is not a condition for a row to ship.

.EXAMPLE
  pwsh -NoProfile -File stream-bank/stream-bank.ps1 status
  pwsh -NoProfile -File stream-bank/stream-bank.ps1 pack
  pwsh -NoProfile -File stream-bank/stream-bank.ps1 refresh -DryRun -SkipIptvIndex -SkipArtwork
  pwsh -NoProfile -File stream-bank/stream-bank.ps1 -RefreshCatalog -PerQuery 30 -Throttle 64
  pwsh -NoProfile -File stream-bank/stream-bank.ps1 -RefreshCatalog -DryRun -SkipIptvIndex -SkipArtwork
  pwsh -NoProfile -File stream-bank/stream-bank.ps1
  pwsh -NoProfile -File stream-bank/stream-bank.ps1 -PreviewOnly
  pwsh -NoProfile -File stream-bank/stream-bank.ps1 -Axis genres,geo -PerQuery 30
  pwsh -NoProfile -File stream-bank/stream-bank.ps1 -Axis iptvindex -IptvIdPattern '^[t-z]' -Throttle 32
  pwsh -NoProfile -File stream-bank/stream-bank.ps1 -CatalogOnly
  pwsh -NoProfile -File stream-bank/stream-bank.ps1 -CatalogOnly -DeepSignal
  pwsh -NoProfile -File stream-bank/stream-bank.ps1 -CatalogOnly -DeepSignal -Throttle 80
  pwsh -NoProfile -File stream-bank/stream-bank.ps1 -CatalogOnly -DeepSignal -Limit 50
  pwsh -NoProfile -File stream-bank/stream-bank.ps1 -CatalogOnly -DeepSignal -PruneDead
  pwsh -NoProfile -File stream-bank/stream-bank.ps1 -CatalogOnly -DeepSignal -PruneDead -Publish
  pwsh -NoProfile -File stream-bank/stream-bank.ps1 -CatalogOnly -PruneFromReport stream-bank/state/stream-catalog-liveness.20261206-020000.csv -PruneDead -Publish
  pwsh -NoProfile -File stream-bank/stream-bank.ps1 -CatalogOnly -Publish   # just (re)upload current streams.csv
  pwsh -NoProfile -File stream-bank/stream-bank.ps1 -SyncBrowserRoute        # S5088 mirror the release asset to the browser route
  pwsh -NoProfile -File stream-bank/stream-bank.ps1 -WithChannelPreviews -PreviewLimit 40   # S1154 atlas smoke run
  pwsh -NoProfile -File stream-bank/stream-bank.ps1 -WithChannelPreviews -PublishPreviewAtlas   # full atlas build + upload
  pwsh -NoProfile -File stream-bank/stream-bank.ps1 -WithChannelPreviews -PreviewFromCacheOnly  # S1831 repack from cached frames, no network
  pwsh -NoProfile -File stream-bank/stream-bank.ps1 -WithStreamLogos                            # S1201 logo atlas from the artwork cache
  pwsh -NoProfile -File stream-bank/stream-bank.ps1 -WithStreamLogos -PublishStreamLogoAtlas    # logo atlas build + upload
#>
[CmdletBinding(PositionalBinding = $false)]
param(
    # The stage to run; without it the switches alone choose the mode.
    [Parameter(Position = 0)]
    [ValidateSet('collect', 'probe', 'clean', 'artwork', 'pack', 'publish', 'refresh', 'status')]
    [string]$Verb,

    # The S1476 axes (iptvcam..xiph, language) are opt-in only: they are not in the default set, so a
    # routine collection run keeps its current cost and shape. Normalized in-body by Normalize-StreamAxes
    # so `pwsh -File ... -Axis genres,geo` works as well as an array literal.
    [string[]]$Axis,

    # How many laut.fm station images to pull into the artwork cache during an ingest. 0 = none.
    # A budget rather than "all": the logo sheet holds 3540 tiles total, so fetching 15k images would
    # spend hours downloading artwork that has nowhere to land.
    [int]$LautFmImageBudget,

    [int]$PerQuery,
    # Regular expression over the iptv-org channel id for the 'iptvindex' axis; empty = the whole index.
    [string]$IptvIdPattern,
    [int]$LivenessTimeoutSec,
    [int]$Throttle,
    [switch]$SkipLiveness,
    # S0805: skip the deep-signal append gate in discovery mode (fast prowl). By default discovery
    # verifies real media bytes on the header-alive candidates before appending, so a "pseudo-alive"
    # channel (playlist 2xx but serving no segment/body) is excluded. -SkipLiveness implies this too.
    [switch]$SkipDeepSignal,
    [switch]$PreviewOnly,
    [switch]$CatalogOnly,
    [switch]$PruneDead,
    # Unified one-command refresh: discovery (including iptvindex) -> maintenance (unknown retry +
    # S1830-guarded dead,geo prune) -> incremental artwork (frame-direct preview tile pack) -> publish.
    [switch]$RefreshCatalog,
    [switch]$DryRun,
    [switch]$NoPublish,
    [switch]$NoPrune,
    [switch]$SkipIptvIndex,
    [switch]$SkipArtwork,

    # Zip streams.csv and upload it as the delivery-so-v1 'stream-catalog.zip' release asset after the
    # run mutates (or, in catalog mode, after maintenance over) the catalog on disk.
    [switch]$Publish,
    [string]$PublishTag,
    # S5088: mirror the stream-catalog.zip currently on delivery-so-v1 to the browser route (STREAM-BANK
    # item AH.3) and exit. Seeds the route and repairs a publication whose route step failed.
    [switch]$SyncBrowserRoute,
    # S0925 guard: publishing a CSV that carries favicon_index values WITHOUT bundling the atlas ships a
    # broken artifact - the app's null-atlas import path wipes favicons for everyone (portrait then shows
    # text, not icons). Publish refuses that combination unless this switch acknowledges it (intentional
    # over-cap / favicon-less publish).
    # S1827: that acknowledgement now costs more than its own name suggests. A second consumer,
    # StreamsPlayer, does NOT wipe anything on a favicon-less publish - it keeps the atlas it already has
    # and applies the new indices to it, so its users see other stations' logos on a UI that looks
    # correct. "Ship CSV-only intentionally" means "ship silently wrong icons to a third party".
    [switch]$AllowFaviconlessPublish,

    # Favicon sprite-atlas build (S0668). When set, fetch each catalog row's favicon from its
    # homepage, pack tiles into one grid PNG, and write the per-row tile ordinal into favicon_index.
    # Default OFF so routine catalog maintenance/collection runs are unchanged.
    [switch]$WithFavicons,
    # The Google s2 favicon endpoint is a third-party fallback; ON by default but the owner can
    # disable it to keep the fetch entirely first-party (homepage favicon.ico + parsed <link>).
    [switch]$FaviconS2Fallback,
    # For a full catalog rebuild, use Google s2 as the only favicon source. This avoids holding up
    # the atlas on unreachable homepages while retaining a stable 32 px icon for reachable domains.
    [switch]$FaviconS2Only,
    [string]$AtlasPath,
    # S2669: rebuild data/collections.json from the two curator sources and
    # validate it against the bank. -Publish implies this, so a publish never ships a stale artifact.
    [switch]$BuildCollections,
    [string]$CollectionsPath,
    [int]$FaviconTimeoutSec,
    [int]$FaviconThrottle,
    # Raw artwork cache. The fetch keeps the BEST (largest) image a station's site offers - usually an
    # apple-touch-icon or og:image of 180-1200 px - instead of only the 16/32 px tab icon, so the same
    # pass can feed both the 32 px favicon atlas and a future grid-sized logo atlas (S1201) without
    # re-crawling ~2900 sites. Cached by homepage, so an interrupted run resumes.
    [string]$LogoCacheDir,
    [switch]$RefreshLogoCache,
    # A row with no homepage still carries a stream URL. -DomainFallback derives an artwork homepage
    # from that URL's registrable domain, so a broadcaster that published only a stream link still gets
    # an icon. Hosts belonging to a CDN, a stream-hosting panel or a bare IP are excluded - their
    # favicon is the provider's, and stamping it on dozens of unrelated channels reads as a bug.
    [switch]$DomainFallback,
    # Fill the artwork cache and stop: no atlas, no CSV write, no upload. Safe to run alongside another
    # artwork pass because the cache is one file per homepage, so the two never write the same path.
    [switch]$WarmArtworkCache,
    # Build atlases from what the cache already holds and crawl nothing. The catalog now carries
    # sources whose stations each have their own homepage on one platform (laut.fm): crawling those
    # would cost hours for artwork the sheets have no room for, while the images that matter are
    # seeded from the source's own API. Use this to rebuild after such an ingest.
    [switch]$ArtworkCacheOnly,

    # Fold every `topic` cell into the closed rubric set (S1477) and rewrite streams.csv. Its own mode:
    # it rewrites a shipped column, so it must never ride along with a discovery or artwork run.
    # Combine with -Publish to upload the rewritten catalog, or run it alone to review the diff first.
    [switch]$NormalizeTopics,

    # Normalize category, topic, language and country on an existing catalog. Unlike discovery this is
    # a reviewable metadata-only rewrite: it creates a move report and never runs network collection.
    [switch]$NormalizeFacets,

    # S2645: repair the `name` column on an existing catalog and collapse rows that fold to one channel
    # identity. Same shape as -NormalizeFacets - a reviewable rewrite with move reports, a backup and no
    # network. It is the only supported way past the publish-time name gate, and it never drops a named
    # row: an uninformative name is rebuilt from the row's own host instead.
    [switch]$NormalizeNames,

    # S1154 PHASE_06 channel-preview atlas. Captures one frame per VIDEO channel with ffmpeg, packs the
    # frames into the 240x135 / 34-column sheet the app's ChannelPreviewAtlasSlicer expects, and writes
    # the url->index sidecar. Off by default: a routine catalog refresh must never trigger a multi-hour
    # capture run. The payload is published separately from stream-catalog.zip (own release assets).
    [switch]$WithChannelPreviews,
    [switch]$PublishPreviewAtlas,
    [string]$PreviewAtlasPath,
    [string]$PreviewCoordsPath,
    # Captured frames are kept between runs so an interrupted capture resumes instead of restarting.
    [string]$PreviewFrameDir,
    [switch]$RefreshPreviewFrames,
    # Pack the sheet from frames the cache already holds and open no stream at all - the preview twin of
    # -ArtworkCacheOnly. Every capture is a request against somebody else's live server, so rebuilding the
    # sheet to check the packer itself must not cost them anything (S1831).
    [switch]$PreviewFromCacheOnly,
    # S1831 escape hatch. By default a VIDEO row's liveness is decided by taking its frame, which is both
    # the stronger test and half the cost of today's probe-then-capture pair. This reverts to the
    # ffprobe-only test for a run that must be compared against a pre-S1831 baseline, or if a provider ever
    # turns out to punish the capture. It does NOT change any verdict semantics - the ffprobe rung is in
    # the chain either way - only which rung gets asked first.
    [switch]$SkipCaptureFirst,
    [int]$PreviewCaptureTimeoutSec,
    [int]$PreviewThrottle,
    [int]$PreviewLimit,

    # S1201 stream logo atlas. Packs the artwork already cached by the favicon pass (-LogoCacheDir)
    # into the same 240x135 / 34-column sheet geometry the preview atlas uses, so a station with no
    # capturable frame - every radio channel - still gets a grid-sized picture. No network access: the
    # cache is the only source, which is why this run takes minutes rather than the favicon pass's hours.
    [switch]$WithStreamLogos,
    [switch]$PublishStreamLogoAtlas,
    [string]$LogoAtlasPath,
    [string]$LogoCoordsPath,
    [int]$LogoLimit,

    # S1445 tile packs. A sprite sheet is not randomly addressable - a WebP decoder walks the stream
    # from the top to reach a row - so the app now reads one small image per tile out of a ZIP
    # container instead of region-decoding the sheet. The pack is cut FROM the sheet, so tile indices
    # cannot drift from the published url->index sidecar.
    [switch]$WithTilePacks,
    [switch]$PublishTilePacks,
    # Element revisions of the published artwork assets. They are parameters rather than literals
    # because a rebuild MUST land under a new name: the app pins each payload by SHA-256, so a
    # re-upload under the published name breaks integrity for every install already pinned to it
    # (S1200). Bump the one you rebuilt, leave the other alone, and paste the printed pins into
    # DeliverableDescriptorCatalog.
    [string]$TilePackRev,
    [string]$SheetRev,
    [string]$CoordsRev,
    # Which artwork payload a publish touches. Republishing an unchanged payload is not harmless:
    # the zip is not byte-reproducible, so it would burn a revision and force a pin change for
    # content that did not change.
    [ValidateSet('both', 'preview', 'logo')]
    [string]$ArtworkPayload,
    [string]$PreviewTilePackPath,
    [string]$LogoTilePackPath,
    [int]$TilePackQuality,
    # 48 MiB read ceiling declared by StreamsPlayer (Windows) ChannelPreviewArtworkService.MaximumTilePackBytes.
    [int]$MaxPreviewTilePackBytes,

    # Explicit ffmpeg binary; empty means auto-discovery (PATH, then the usual install roots).
    [string]$FfmpegPath,
    # S1827: the shared atlas ceiling, 30 MiB, and the ONLY place this repository spells the number.
    # Three independent consumers carry their own copy of it, and each discards an over-cap atlas in its
    # own way: this publisher skips bundling it (CSV-only), the app
    # (ImportStreamCatalogUseCase.MAX_ATLAS_BYTES) drops it and wipes every favicon, and StreamsPlayer
    # (StreamBankReader.MaximumAtlasBytes, another repository) keeps the previously installed sheet and
    # applies the new CSV's indices to it, so its channels show other stations' logos while looking
    # healthy. Enforced at build time by Assert-AtlasBudget and again before publish.
    [int]$MaxAtlasBytes,

    # S1831: the PREVIEW sheet's ceiling, and a DIFFERENT contract from $MaxAtlasBytes above. That one is the
    # favicon atlas's 30 MiB, shared with the app and with StreamBankReader. This one is the 48 MiB
    # StreamsPlayer declared for the preview sheet (S1828). Conflating them applies the wrong number to both:
    # 30 MiB would refuse a legal preview sheet, 48 MiB would let an over-cap favicon atlas ship and wipe
    # every user's icons. Until this parameter existed the preview sheet was checked against nothing at all -
    # Assert-AtlasBudget has one call site and it guards the favicon atlas - so an oversized sheet reached
    # publication with no complaint from anywhere.
    [int]$MaxPreviewAtlasBytes,

    # S1841: the LOGO sheet's ceiling, and a THIRD contract distinct from both above. Three published
    # assets, three consumers, three numbers; conflating any two applies the wrong one to both, which is
    # the mistake S1831 recorded for the preview sheet. Until this parameter existed the logo sheet was
    # measured against nothing at all - Assert-AtlasBudget has one call site and it guards the favicon
    # atlas - so a sheet of any size reached publication unopposed. No external consumer declares a pin
    # or a ceiling for this asset (stream-catalog/CONSUMERS.md, S1828), so the number is ours to
    # pick: 48 MiB sits well above the 16.0 MB measured for today's 4148 tiles and above the ~28.6 MB
    # the format ceiling's 7080 tiles would cost, making it a regression alarm, not a brake on growth.
    [int]$MaxLogoAtlasBytes,

    # Deep-signal catalog probe: pull a few KB of real media body (HLS -> first segment) instead of
    # trusting a 2xx on the playlist/manifest. Catches "declared but not playing" streams.
    [switch]$DeepSignal,
    [int]$Limit,
    [int]$SignalBytes,
    [int]$SignalMinBytes,
    [int]$SignalTimeoutSec,
    # Slower retry pass for transient 'unknown' verdicts (timeouts, 5xx) in the same deep-signal run.
    [switch]$SkipUnknownRetry,
    [int]$UnknownRetryThrottle,
    [int]$UnknownRetryTimeoutSec,

    [string]$ExistingCsv,
    [string]$OutDir,
    [string]$CatalogLivenessReport,
    # S5277: replay an audited per-run deep-signal liveness CSV without repeating the ~20-minute probe.
    # Refuses missing/empty/blank-status reports, -SkipLiveness, and -Limit; enforces S1830 prune rules.
    [string]$PruneFromReport,
    # S1830: a prune that takes a large share of ONE provider is the shape of a probe failure, not of a
    # provider dying - on 2026-08-19 laut.fm lost 1 321 of its 2 038 rows and nothing printed said so,
    # because each station has its own subdomain and a per-host histogram showed only 17-row entries.
    # Refuse such a run and name the provider; -AllowProviderLoss is the deliberate override.
    [double]$ProviderLossShare,
    [int]$ProviderLossMin,
    [switch]$AllowProviderLoss,

    # Statuses removed by -PruneDead. Default 'dead'; an un-pinned deep-signal or -PruneFromReport
    # run prunes 'dead','geo' per S1830 ('unknown' is refused).
    [string[]]$PruneStatuses,

    # radio-browser genre tags (exact match) - skewed toward catalog's weak genres.
    [string[]]$GenreTags,

    # Under-represented countries (ISO-3166 alpha-2) for both radio-browser and iptv-org.
    [string[]]$GeoCountries,

    # radio-browser languages (exact match) for the opt-in 'language' axis. radio-browser knows 646
    # languages; this is the set the catalog is thinnest in, not an attempt to sweep all of them.
    [string[]]$GeoLanguages,

    # iptv-org categories to harvest for the Live TV axis.
    [string[]]$LiveTvCategories
)

$ErrorActionPreference = 'Stop'

foreach ($module in @('Common', 'Facets', 'Probes', 'Discovery', 'Artwork', 'Collections', 'BrowserRoute', 'Delivery')) {
    . (Join-Path $PSScriptRoot "modules/StreamPublisher.$module.ps1")
}

$named = @{}
foreach ($name in $PSBoundParameters.Keys) {
    if ($name -in 'Verb' -or [System.Management.Automation.PSCmdlet]::CommonParameters -contains $name) { continue }
    $value = $PSBoundParameters[$name]
    $named[$name] = if ($value -is [switch]) { [bool]$value } else { $value }
}

# A verb is a name for a set of switches; a switch the caller names himself wins.
$verbSwitches = switch ($Verb) {
    'probe' { @('CatalogOnly', 'DeepSignal') }
    'clean' { @('CatalogOnly', 'DeepSignal', 'PruneDead') }
    'publish' { @('CatalogOnly', 'SkipLiveness', 'Publish') }
    'refresh' { @('RefreshCatalog') }
}
foreach ($name in $verbSwitches) { if (-not $named.ContainsKey($name)) { $named[$name] = $true } }

$Run = New-BankSettings -Overrides $named -Root $PSScriptRoot
New-Item -ItemType Directory -Path $Run.StateDir -Force | Out-Null

# A deep-signal probe pulls media bytes, so it gains from many more concurrent runspaces than a header probe.
if ($Run.DeepSignal -and -not $Run.ThrottleExplicit) { $Run.Throttle = $Run.DeepSignalThrottle }

# `pwsh -File` cannot build an array: `-PruneStatuses dead,geo` arrives as ONE string that matches no verdict,
# and a prune over it reports "Nothing to prune", which reads exactly like a correct answer.
$Run.PruneStatuses = Normalize-PruneStatuses -Statuses $Run.PruneStatuses
$Run.Axis = Normalize-StreamAxes -Axes $Run.Axis

switch ($Verb) {
    'status' { Show-BankStatus -Run $Run; exit 0 }
    'pack' { Invoke-PackCatalog -Run $Run; exit 0 }
    'artwork' { Invoke-ArtworkFromCaches -Run $Run; exit 0 }
}

if ($Run.SyncBrowserRoute) {
    if ($Run.Publish) { throw '-SyncBrowserRoute is its own mode; -Publish already writes the browser route.' }
    Sync-StreamBrowserRoute -Run $Run | Out-Null
    exit 0
}

if ($Run.BuildCollections -and -not $Run.Publish) {
    Build-StreamCollections -Run $Run -CsvPath $Run.ExistingCsv -OutPath $Run.CollectionsPath | Out-Null
    Assert-StreamCollections -Run $Run -CollectionsPath $Run.CollectionsPath -CsvPath $Run.ExistingCsv | Out-Null
    exit 0
}

if (Invoke-PublisherModeDispatch -Run $Run) { exit 0 }
$null = Invoke-CandidateDiscoveryRun -Run $Run -TargetAxes $Run.Axis -DryRunMode:$Run.PreviewOnly `
    -SkipFavicons:(-not $Run.WithFavicons) -SkipPublish:(-not $Run.Publish)
exit 0
