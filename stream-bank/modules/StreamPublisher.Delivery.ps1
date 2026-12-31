<#
.SYNOPSIS
    Stream publisher module: catalog maintenance, publish-time assertions and the publisher mode dispatch.
#>

function Invoke-CatalogMaintenance {
    param([string[]]$SkipUrls = @(), [hashtable]$Run)
    $AllowProviderLoss = $Run.AllowProviderLoss
    $AtlasPath = $Run.AtlasPath
    $CatalogLivenessReport = $Run.CatalogLivenessReport
    $DeepSignal = $Run.DeepSignal
    $ExistingCsv = $Run.ExistingCsv
    $Limit = $Run.Limit
    $MeasuredPruneStatuses = $Run.MeasuredPruneStatuses
    $ProviderLossMin = $Run.ProviderLossMin
    $ProviderLossShare = $Run.ProviderLossShare
    $PruneDead = $Run.PruneDead
    $PruneFromReport = $Run.PruneFromReport
    $pruneStatuses = $Run.PruneStatuses
    $PruneStatusesExplicit = $Run.PruneStatusesExplicit
    $Schema = $Run.Schema
    $SkipLiveness = $Run.SkipLiveness
    $WithFavicons = $Run.WithFavicons
    if (-not (Test-Path $ExistingCsv)) { throw "Catalog CSV not found: $ExistingCsv" }
    $allRows = @(Import-Csv -Path $ExistingCsv)
    if (-not $allRows -or $allRows.Count -eq 0) { throw "No rows in $ExistingCsv" }
    if ($Limit -gt 0 -and $PruneDead) { throw '-Limit cannot be combined with -PruneDead (pruning needs a full-catalog probe).' }
    Assert-PrunableStatuses -Statuses $PruneStatuses

    $pruneReportPath = [string]$PruneFromReport
    $isReplayedReport = -not [string]::IsNullOrWhiteSpace($pruneReportPath)
    if ($SkipLiveness -and ($PruneDead -or $isReplayedReport)) {
        throw '-SkipLiveness cannot be combined with -PruneDead or -PruneFromReport.'
    }
    if ($Limit -gt 0 -and $isReplayedReport) {
        throw '-Limit cannot be combined with -PruneFromReport.'
    }

    # S0668: build the favicon atlas over the FULL catalog and stamp favicon_index on every row before
    # any CSV write. Indices are set on $allRows, so the prune path's $survivors (same objects) keep
    # them. When not pruning, persist the stamped catalog immediately since maintenance returns early.
    if ($WithFavicons) {
        Set-FaviconIndices -Run $Run -Rows $allRows -AtlasFile $AtlasPath | Out-Null
        if (-not $PruneDead) {
            $backup = Backup-IfExists -Run $Run -Path $ExistingCsv
            Write-CsvUtf8 -Rows $allRows -Path $ExistingCsv -Columns $Schema
            Write-Host ("Favicons: wrote favicon_index into {0} ({1} rows); backup -> {2}" -f $ExistingCsv, $allRows.Count, $backup) -ForegroundColor Green
        }
    }

    # S5277: -SkipLiveness must return before building or writing liveness report files; otherwise
    # -CatalogOnly -SkipLiveness -Publish overwrites state/stream-catalog-liveness.csv with blank rows.
    if ($SkipLiveness) {
        Write-Host 'Catalog maintenance: -SkipLiveness set; skipping probe and keeping any existing liveness report untouched.' -ForegroundColor DarkYellow
        return
    }

    $rows = $allRows
    if ($SkipUrls -and $SkipUrls.Count -gt 0) {
        $skipSet = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
        foreach ($su in $SkipUrls) {
            if (-not [string]::IsNullOrWhiteSpace($su)) { [void]$skipSet.Add($su) }
        }
        if ($skipSet.Count -gt 0) {
            $rows = @($rows | Where-Object { -not $skipSet.Contains([string]$_.url) })
        }
    }
    if ($Limit -gt 0 -and $rows.Count -gt $Limit) {
        Write-Host ("Probing only first {0} of {1} rows (-Limit)" -f $Limit, $rows.Count) -ForegroundColor DarkYellow
        $rows = @($rows[0..($Limit - 1)])
    }

    if ($isReplayedReport) {
        if (-not (Test-Path -LiteralPath $pruneReportPath)) {
            throw "Liveness report not found for -PruneFromReport: $pruneReportPath"
        }
        $reportInput = @(Import-Csv -LiteralPath $pruneReportPath)
        if ($reportInput.Count -eq 0) {
            throw "Liveness report is empty for -PruneFromReport: $pruneReportPath"
        }
        $blankStatusCount = @($reportInput | Where-Object { [string]::IsNullOrWhiteSpace([string]$_.status) }).Count
        if ($blankStatusCount -gt 0) {
            throw ("Refusing -PruneFromReport: {0} of {1} row(s) in {2} carry an empty status." -f `
                    $blankStatusCount, $reportInput.Count, $pruneReportPath)
        }
        Write-Host ("Catalog maintenance mode (replaying report {0}) for {1} report row(s)" -f $pruneReportPath, $reportInput.Count) -ForegroundColor Cyan
        $probed = @($reportInput | ForEach-Object {
                [pscustomobject]@{
                    url             = [string]$_.url
                    liveness_status = ([string]$_.status).Trim().ToLowerInvariant()
                    http_code       = [string]$_.http
                    signal_bytes    = [string]$_.bytes
                    liveness_note   = [string]$_.note
                    media_kind      = [string]$_.media_kind
                    media_kinds     = [string]$_.media_found
                    media_codecs    = [string]$_.media_codecs
                    category        = [string]$_.category
                    topic           = [string]$_.topic
                    name            = [string]$_.name
                    country         = [string]$_.country
                    homepage        = [string]$_.homepage
                }
            })
        $reportRows = @($probed | ForEach-Object {
                [pscustomobject]@{
                    status       = $_.liveness_status
                    http         = $_.http_code
                    bytes        = $_.signal_bytes
                    note         = $_.liveness_note
                    media_kind   = $_.media_kind
                    media_found  = $_.media_kinds
                    media_codecs = $_.media_codecs
                    provider     = (Get-ProviderKey -Url ([string]$_.url))
                    category     = $_.category
                    topic        = $_.topic
                    name         = $_.name
                    url          = $_.url
                    country      = $_.country
                    homepage     = $_.homepage
                }
            })
    }
    else {
        $mode = if ($DeepSignal) { 'deep signal' } else { 'header liveness' }
        Write-Host ("Catalog maintenance mode ({0}) for {1} rows" -f $mode, $rows.Count) -ForegroundColor Cyan
        $probed = if ($DeepSignal) { Invoke-SignalProbe -Run $Run -Rows $rows -Activity 'Catalog signal' }
        else { Invoke-LivenessProbe -Run $Run -Rows $rows -Activity 'Catalog liveness' }

        $reportRows = $probed | ForEach-Object {
            [pscustomobject]@{
                status       = $_.liveness_status
                http         = $_.http_code
                bytes        = $_.signal_bytes
                note         = $_.liveness_note
                media_kind   = $_.media_kind
                media_found  = $_.media_kinds
                media_codecs = $_.media_codecs
                provider     = (Get-ProviderKey -Url ([string]$_.url))
                category     = $_.category
                topic        = $_.topic
                name         = $_.name
                url          = $_.url
                country      = $_.country
                homepage     = $_.homepage
            }
        }
        $reportColumns = @('status', 'http', 'bytes', 'note', 'media_kind', 'media_found', 'media_codecs',
            'provider', 'category', 'topic', 'name', 'url', 'country', 'homepage')
        $sortedReport = $reportRows | Sort-Object status, category, topic, name
        Write-CsvUtf8 -Rows $sortedReport -Path $CatalogLivenessReport -Columns $reportColumns

        # S1830: also keep a per-run copy. The single fixed path is overwritten by whatever runs next, and
        # on 2026-08-19 the publish run six minutes later erased the per-row verdicts of the prune that had
        # just deleted 1 906 rows - so the one action that destroyed user data left nothing to audit.
        $runStamp = (Get-Date).ToString('yyyyMMdd-HHmmss')
        $runReport = Join-Path (Split-Path -Parent $CatalogLivenessReport) `
            ("{0}.{1}.csv" -f [System.IO.Path]::GetFileNameWithoutExtension($CatalogLivenessReport), $runStamp)
        Write-CsvUtf8 -Rows $sortedReport -Path $runReport -Columns $reportColumns
        Write-Host ("Report written: {0} (per-run copy: {1})" -f $CatalogLivenessReport, $runReport) -ForegroundColor Green
    }

    Show-LivenessSummary -Rows $probed -Title '=== Catalog liveness summary ==='
    Write-Host ''

    # S1117: stamp the access flag from the deep-signal verdict onto the original catalog rows so a
    # prune write persists it. 'geo' (region-locked 403/451) -> access='geo'; every other verdict
    # clears access. Only on a full deep-signal probe (no -Limit) or replayed report so a partial run never mislabels.
    # -Parallel returns deserialized copies, so map verdicts back to $allRows by url.
    if (($DeepSignal -and -not ($Limit -gt 0)) -or $isReplayedReport) {
        $statusByUrl = @{}
        foreach ($p in $probed) { $statusByUrl[[string]$p.url] = [string]$p.liveness_status }
        foreach ($r in $allRows) {
            # A replayed report may cover a subset of the bank; a row it never measured keeps its flag.
            if (-not $statusByUrl.ContainsKey([string]$r.url)) { continue }
            $acc = if ($statusByUrl[[string]$r.url] -eq 'geo') { 'geo' } else { '' }
            if ($r.PSObject.Properties['access']) { $r.access = $acc }
            else { Add-Member -InputObject $r -NotePropertyName 'access' -NotePropertyValue $acc -Force }
        }
    }

    # S1830 supersedes the S1117 widening. 'unknown' means "this probe could not measure the row", not
    # "the channel is dead", and it does not reproduce: two identical deep-signal runs six minutes apart
    # over the same 19 534 rows disagreed by 95 rows. Pruning on it deleted 1 512 rows on 2026-08-19,
    # 79% of that day's removals, and a deletion is not recoverable - a re-added channel gets a new id,
    # so the user's pin and collection membership do not come back. Only a verdict that is a claim ABOUT
    # the channel may prune: 'dead' (404/410, DNS failure, refused) and 'geo' (403/451, owner ruling
    # 2026-08-19).
    $pruneStatuses = if (($DeepSignal -or $isReplayedReport) -and -not $PruneStatusesExplicit) { $MeasuredPruneStatuses } else { $PruneStatuses }
    Assert-PrunableStatuses -Statuses $pruneStatuses

    $catalogUrlSet = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    foreach ($r in $allRows) { [void]$catalogUrlSet.Add([string]$r.url) }

    $pruneUrls = @($probed | Where-Object {
            ($pruneStatuses -contains $_.liveness_status) -and $catalogUrlSet.Contains([string]$_.url)
        } | ForEach-Object { [string]$_.url })
    $pruneSet = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    foreach ($u in $pruneUrls) { [void]$pruneSet.Add($u) }
    $pruneCount = $pruneSet.Count

    if ($pruneCount -eq 0) {
        Write-Host "`nNothing to prune (no rows classified: $($pruneStatuses -join ', '))." -ForegroundColor Green
        return
    }

    if (-not $PruneDead) {
        Write-Host "`nWould prune $pruneCount row(s) [status in: $($pruneStatuses -join ', ')] - re-run with -PruneDead to apply:" -ForegroundColor Yellow
        $reportRows | Where-Object { $pruneSet.Contains([string]$_.url) } | Sort-Object category, topic, name |
            ForEach-Object { " - [{0}] {1}  ({2})  {3}" -f $_.category, $_.name, $_.note, $_.url }
        return
    }

    # S1830: last gate before an irreversible write. A provider losing most of its rows is what a
    # self-inflicted rate limit looks like from here, and it is invisible in every other number the run
    # prints, so it gets its own refusal rather than a line in a log nobody reads afterwards.
    $offenders = @(Get-ProviderLossOffenders -AllUrls @($allRows | ForEach-Object { [string]$_.url }) `
            -PrunedUrls @($pruneSet) -MinShare $ProviderLossShare -MinCount $ProviderLossMin)

    if ($offenders.Count -gt 0) {
        foreach ($o in $offenders) {
            Write-Host ("  provider loss: {0} - {1} of {2} row(s) ({3:P1})" -f `
                    $o.Provider, $o.Lost, $o.Total, $o.Share) -ForegroundColor Red
        }
        if (-not $AllowProviderLoss) {
            throw ("Refusing to prune: {0} provider(s) above the loss threshold ({1:P0} of their rows and at least {2}). A whole provider going dark in one run is far more often our probe under self-inflicted load than the provider actually dying - that is exactly how 1 321 live stations were deleted on 2026-08-19. Re-probe those rows on their own before deciding, or pass -AllowProviderLoss when the loss is real." -f `
                    $offenders.Count, $ProviderLossShare, $ProviderLossMin)
        }
        Write-Warning '-AllowProviderLoss set: pruning despite the provider-wide loss above.'
    }

    $backup = Backup-IfExists -Run $Run -Path $ExistingCsv
    $survivors = $allRows | Where-Object { -not $pruneSet.Contains([string]$_.url) }
    Write-CsvUtf8 -Rows $survivors -Path $ExistingCsv -Columns $Schema
    Write-Host "`nPruned $pruneCount row(s); backup: $backup; catalog now $($survivors.Count) row(s)." -ForegroundColor Green
}

# Validate that indexed rows never ship without their matching atlas.
function Assert-FaviconIndexPairing {
    param(
        [Parameter(Mandatory = $true)][object[]]$Rows,
        [Parameter(Mandatory = $true)][bool]$BundledAtlas,
        [switch]$AllowFaviconlessPublish
    )
    if ($BundledAtlas -or $AllowFaviconlessPublish) { return }
    $indexed = @($Rows | Where-Object { $_.favicon_index -match '^\d+$' }).Count
    if ($indexed -gt 0) {
        throw ("Refusing to publish: {0} row(s) carry favicon_index but no atlas is bundled." -f $indexed)
    }
}

# S2645: refuse to publish a bank whose names were never repaired. Same stance as the blank-name refusal
# in Invoke-PublishCatalog and for the same reason (S1835): a silent repair on the publish path is an
# unrecorded change to the shipped bank, and an unrecorded change to that file is what cost users their
# pins (S1830, S1832). Repair belongs to -NormalizeNames, which leaves a move report and a backup.
function Assert-CatalogNamesClean {
    param([Parameter(Mandatory = $true)][object[]]$Rows)
    $classes = @(
        @{ label = "literally '(null)'"; test = { param($n) $n.Trim() -eq '(null)' } },
        @{ label = 'no letter and no digit'; test = { param($n) $n -notmatch '[\p{L}\p{N}]' } },
        @{ label = 'an undecoded HTML entity'; test = { param($n) $n -match '&(#\d+|#x[0-9A-Fa-f]+|[A-Za-z][A-Za-z0-9]{1,31});' } },
        @{ label = 'a serialised encoder-slot prefix'; test = { param($n) $n -match $script:CatalogNameMachinePrefix } },
        # S2651: the letter is already gone in the upstream directory's own bytes, so the row shows the user a
        # black diamond in a station name. -NormalizeNames restores it from the word table or drops the row;
        # either way a bank reaching this gate with one left means a word the table does not know yet.
        @{ label = 'a Unicode replacement character (U+FFFD)'; test = { param($n) $n.IndexOf([char]0xFFFD) -ge 0 } }
    )
    $offences = @()
    foreach ($class in $classes) {
        $hits = @($Rows | Where-Object { & $class.test ([string]$_.name) })
        if ($hits.Count -gt 0) {
            $offences += ("{0} row(s) carry {1} (first: '{2}')" -f $hits.Count, $class.label, ([string]$hits[0].name))
        }
    }
    if ($offences.Count -gt 0) {
        throw ("Refusing to publish: the name column was never repaired - {0}. Run the publisher with -NormalizeNames first; it writes a move report and a backup, so the change to the shipped bank stays reviewable. Do not strip these here." -f `
            ($offences -join '; '))
    }
}

function Assert-CatalogZipEntries {
    param(
        [Parameter(Mandatory = $true)][string]$ZipPath,
        [Parameter(Mandatory = $true)][bool]$BundledAtlas,
        [bool]$BundledCollections = $false
    )
    $entries = @(Get-BankZipEntries -Archive (Resolve-Path $ZipPath).Path)
    $entryNames = @($entries | ForEach-Object { $_.FullName })
    $first = if ($entryNames.Count -gt 0) { $entryNames[0] } else { '' }
    if ($first -cne 'streams.csv') {
        throw "Compat invariant violated: zip entry 0 is '$first', expected exactly 'streams.csv' first."
    }
    if ($BundledAtlas -and -not ($entryNames -ccontains 'favicon-atlas.png')) {
        throw ("Compat invariant violated: an atlas was bundled but no entry is named exactly 'favicon-atlas.png' (entries: {0})." -f ($entryNames -join ', '))
    }
    if ($BundledCollections -and -not ($entryNames -ccontains 'collections.json')) {
        throw ("Compat invariant violated: collections were bundled but no entry is named exactly 'collections.json' (entries: {0})." -f ($entryNames -join ', '))
    }
    # S2669: both released parsers - phone and watch - take ANY .csv entry as a stream table and
    # load a second one as the fallback bank when streams.csv itself fails to parse. A payload
    # that is not the bank must therefore never carry that extension, or a user whose bank
    # stumbled is shown the other file's contents as their catalog.
    $strayCsv = @($entryNames | Where-Object { $_ -cne 'streams.csv' -and $_.ToLowerInvariant().EndsWith('.csv') })
    if ($strayCsv.Count -gt 0) {
        throw ("Compat invariant violated: entry '{0}' ends in .csv but is not the bank. Released builds load any .csv entry as a fallback stream table, so such a payload reaches users as their catalog. Rename it." -f $strayCsv[0])
    }
    return $entryNames
}

# Zip the catalog CSV (+ favicon atlas when present) and (re-)upload it as the GitHub Release asset
# users fetch on "Import list". Uploads whatever streams.csv is on disk at call time (already
# pruned/appended by the run).
#
# Compat invariant (S0668 strategic 3.2 / 11 #6): the zip MUST always contain a streams.csv entry,
# packed FIRST (entry 0), so an already-shipped app reaches the CSV via ZipInputStream without first
# streaming the whole atlas. Compress-Archive does NOT order entries by -Path, so the CSV is written
# with -Force (creating the zip with the CSV as the sole/first entry) and the atlas is appended in a
# separate -Update pass. The atlas is bundled only when it exists AND is within $MaxAtlasBytes - over
# the cap it is skipped (CSV-only publish) because the app deliberately drops an over-cap atlas while
# still importing its CSV.
function New-CatalogArchive {
    param(
        [string]$CsvPath = $Run.ExistingCsv,
        [string]$AtlasFile = $Run.AtlasPath,
        [string]$CollectionsFile = $Run.CollectionsPath,
        [hashtable]$Run
    )
    $AllowFaviconlessPublish = $Run.AllowFaviconlessPublish
    $BrowserRouteAsset = $Run.BrowserRouteAsset
    $MaxAtlasBytes = $Run.MaxAtlasBytes
    $MaxZipBytes = $Run.MaxZipBytes
    $StateDir = $Run.StateDir
    if (-not (Test-Path $CsvPath)) { throw "Catalog CSV not found for publish: $CsvPath" }
    $zip = Join-Path $StateDir $BrowserRouteAsset
    $catalogRows = @(Import-Csv $CsvPath)
    $rowCount = $catalogRows.Count
    # S1835: every consumer discards a row with an empty name or url without a word, so shipping one
    # makes our row count and theirs disagree with neither side noticing. Refuse rather than strip:
    # stripping here would be a silent prune of the published bank, which is the exact event that cost
    # users their pins (S1830, S1832). Zero such rows exist today, so this costs nothing until a
    # collector regresses - and then it names the count instead of hiding it.
    $blankRows = @($catalogRows | Where-Object {
            [string]::IsNullOrWhiteSpace([string]$_.name) -or [string]::IsNullOrWhiteSpace([string]$_.url)
        })
    if ($blankRows.Count -gt 0) {
        throw ("Refusing to publish: {0} of {1} row(s) carry an empty name or url. Consumers drop such rows silently, so publishing them makes our row count and theirs diverge unnoticed. Fix the collector that produced them rather than stripping them here." -f `
                $blankRows.Count, $rowCount)
    }
    Assert-CatalogNamesClean -Rows $catalogRows
    # S2669: -Publish implies a rebuild of the curated collections, so a publish can never ship a
    # committed artifact that has gone stale against the bank it names. The refusal is the same one
    # -BuildCollections gives, and it aborts before anything is zipped or uploaded.
    if (Test-Path (Join-Path (Get-StreamCollectionsSourceDir -Run $Run) 'rules.json')) {
        Build-StreamCollections -Run $Run -CsvPath $CsvPath -OutPath $CollectionsFile | Out-Null
        Assert-StreamCollections -Run $Run -CollectionsPath $CollectionsFile -CsvPath $CsvPath | Out-Null
    }
    Write-Host ''
    Write-Host ("Packing catalog ({0} rows): zipping {1} -> {2} .." -f $rowCount, $CsvPath, $zip) -ForegroundColor Cyan

    # CSV first (entry 0) - always present.
    if (Test-Path -LiteralPath $zip) { Remove-BankItem -Path $zip }
    Add-BankZipEntry -Archive $zip -Source $CsvPath
    Write-Host ("  + {0} ({1:N1} KB) [entry 0]" -f (Split-Path -Leaf $CsvPath), ((Get-Item $CsvPath).Length / 1KB)) -ForegroundColor DarkGray

    # Atlas appended after the CSV, only if it exists and fits the size budget.
    $bundledAtlas = $false
    if (Test-Path $AtlasFile) {
        $atlasBytes = (Get-Item $AtlasFile).Length
        if ($atlasBytes -le $MaxAtlasBytes) {
            Add-BankZipEntry -Archive $zip -Source $AtlasFile
            $bundledAtlas = $true
            Write-Host ("  + {0} ({1:N1} KB) [appended]" -f (Split-Path -Leaf $AtlasFile), ($atlasBytes / 1KB)) -ForegroundColor DarkGray
        }
        else {
            Write-Warning ("Favicon atlas {0} is {1:N1} KB > app import cap {2:N1} KB; publishing CSV-only." -f `
                    (Split-Path -Leaf $AtlasFile), ($atlasBytes / 1KB), ($MaxAtlasBytes / 1KB))
        }
    }

    # S0925: never ship a favicon-indexed CSV without the matching atlas. The app's null-atlas import
    # path (FaviconAtlasStore.write(null, coords)) discards every favicon, so all channels degrade to
    # text (portrait icon-only chips show no icon at all). Fail loudly unless explicitly acknowledged.
    Assert-FaviconIndexPairing -Rows $catalogRows -BundledAtlas $bundledAtlas -AllowFaviconlessPublish:$AllowFaviconlessPublish

    # S2669: curated collections, appended third. Absent file = a two-entry archive exactly as before,
    # which is what an app with no collections is specified to see.
    $bundledCollections = $false
    if (Test-Path $CollectionsFile) {
        Add-BankZipEntry -Archive $zip -Source $CollectionsFile
        $bundledCollections = $true
        Write-Host ("  + {0} ({1:N1} KB) [appended]" -f (Split-Path -Leaf $CollectionsFile), ((Get-Item $CollectionsFile).Length / 1KB)) -ForegroundColor DarkGray
    }

    $entryNames = @(Assert-CatalogZipEntries -ZipPath $zip -BundledAtlas $bundledAtlas -BundledCollections $bundledCollections)
    Write-Host ("  zip entries: {0}" -f ($entryNames -join ', ')) -ForegroundColor DarkGray

    $zipBytes = (Get-Item $zip).Length
    $zipKb = $zipBytes / 1KB
    # S1835: the 128 MB archive ceiling had no producer-side check. The only thing that stopped an
    # oversized upload was gh failing, caught by a generic message that never named the cause. Read as
    # MiB, matching how the 30 MiB atlas cap is already spelled in this script.
    if ($zipBytes -gt $MaxZipBytes) {
        throw ("Refusing to publish: stream-catalog.zip is {0:N1} MB, over the {1:N0} MB ceiling the catalog consumers declare. An archive past it fails their update outright. Shrink the payload (fewer bundled assets, or a smaller atlas) rather than raising this number - the ceiling belongs to the consumers, not to us." -f `
            ($zipBytes / 1MB), ($MaxZipBytes / 1MB))
    }
    $bundleNote = if ($bundledAtlas) { 'csv + atlas' } else { 'csv-only' }
    if ($bundledCollections) { $bundleNote += ' + collections' }
    return [pscustomobject]@{ Path = $zip; Rows = $rowCount; SizeKb = $zipKb; Note = $bundleNote }
}

# Builds the archive and uploads it as the release asset, then mirrors the same bytes to the browser route.
function Invoke-PublishCatalog {
    param(
        [string]$CsvPath = $Run.ExistingCsv,
        [string]$Tag = $Run.PublishTag,
        [string]$AtlasFile = $Run.AtlasPath,
        [string]$CollectionsFile = $Run.CollectionsPath,
        [hashtable]$Run
    )
    $BrowserRouteReleaseTag = $Run.BrowserRouteReleaseTag
    if (-not (Test-Path $CsvPath)) { throw "Catalog CSV not found for publish: $CsvPath" }
    $ghExe = Get-GhExe
    $archive = New-CatalogArchive -Run $Run -CsvPath $CsvPath -AtlasFile $AtlasFile -CollectionsFile $CollectionsFile
    $zip = $archive.Path
    $rowCount = $archive.Rows
    $zipKb = $archive.SizeKb
    $bundleNote = $archive.Note
    Write-Host ("  zip {0:N1} KB ({1}); uploading to release {2} (--clobber) .." -f $zipKb, $bundleNote, $Tag) -ForegroundColor Cyan
    & $ghExe release upload $Tag $zip --clobber
    if ($LASTEXITCODE -ne 0) { throw "gh release upload failed (exit $LASTEXITCODE)" }
    Write-Host ("Published stream-catalog.zip -> {0} ({1} rows, {2:N1} KB, {3})." -f $Tag, $rowCount, $zipKb, $bundleNote) -ForegroundColor Green

    # STREAM-BANK 2.16 item AH: the browser route carries the same bytes as the production asset, written in
    # the same run. A publication to a test tag must never overwrite what web consumers read.
    if ($Tag -ceq $BrowserRouteReleaseTag) {
        Publish-StreamBrowserRoute -Run $Run -ZipPath $zip | Out-Null
    }
    else {
        Write-Warning "Browser route left as it is: tag '$Tag' is not the production tag $BrowserRouteReleaseTag."
    }
}

function Normalize-CatalogFacetRows {
    param([object[]]$Rows)
    $moves = @{}
    $normalizers = @(
        @{ facet = 'category'; apply = { param($value, $row) Get-CanonicalCategory -Category $value -Topic ([string]$row.topic) } },
        @{ facet = 'topic'; apply = { param($value) Get-CanonicalTopic -topic $value } },
        @{ facet = 'language'; apply = { param($value) Get-CanonicalLanguages -Languages $value } },
        @{ facet = 'country'; apply = { param($value) Get-CanonicalCountry -Country $value } }
    )
    foreach ($row in $Rows) {
        foreach ($normalizer in $normalizers) {
            $facet = [string]$normalizer.facet
            $old = [string]$row.$facet
            $new = [string](& $normalizer.apply $old $row)
            if ($old -eq $new) { continue }
            $key = "{0}`u{001F}{1}`u{001F}{2}" -f $facet, $old, $new
            $moves[$key] = 1 + $(if ($moves.ContainsKey($key)) { $moves[$key] } else { 0 })
            $row.$facet = $new
        }
    }
    $moveRows = @($moves.GetEnumerator() | ForEach-Object {
            $parts = $_.Key -split "`u{001F}", 3
            [pscustomobject]@{ facet = $parts[0]; from = $parts[1]; to = $parts[2]; rows = $_.Value }
        } | Sort-Object facet, rows -Descending)
    [pscustomobject]@{ Rows = $Rows; Moves = $moveRows }
}

# S2645: the identity key the app files every kind of user-authored data under - the pin, its position,
# the play outcome, the desktop cell. This is a deliberate port of StreamUrlNormalizer.normalize plus
# StreamChannelIdentity.of, so two rows the app would treat as one channel are seen as one here too.
#
# Parsed by hand rather than through [uri] on purpose: the Kotlin side folds the scheme and the host and
# keeps the path, query and fragment RAW, while [uri] re-encodes and normalizes a path. A key that
# disagreed with the app's would collapse rows the app keeps apart, which is the one mistake this
# function must not make.
function Get-CatalogIdentityKey {
    param([string]$Url)
    $trimmed = ([string]$Url).Trim()
    if ($trimmed -notmatch '^(?<scheme>[A-Za-z][A-Za-z0-9+.\-]*)://(?<authority>[^/?#]*)(?<rest>.*)$') {
        return $trimmed.TrimEnd('/')
    }
    $scheme = $Matches['scheme'].ToLowerInvariant()
    $authority = $Matches['authority']
    $rest = $Matches['rest']
    if (-not $authority) { return $trimmed.TrimEnd('/') }

    $userInfo = ''
    $at = $authority.LastIndexOf('@')
    if ($at -ge 0) {
        $userInfo = $authority.Substring(0, $at) + '@'
        $authority = $authority.Substring($at + 1)
    }

    $hostPart = $authority
    $port = ''
    if ($authority.StartsWith('[')) {
        $close = $authority.IndexOf(']')
        if ($close -ge 0) {
            $hostPart = $authority.Substring(0, $close + 1)
            $tail = $authority.Substring($close + 1)
            if ($tail -match '^:(?<p>\d+)$') { $port = $Matches['p'] }
        }
    }
    else {
        $colon = $authority.LastIndexOf(':')
        if ($colon -ge 0 -and $authority.Substring($colon + 1) -match '^\d+$') {
            $hostPart = $authority.Substring(0, $colon)
            $port = $authority.Substring($colon + 1)
        }
    }
    if (-not $hostPart) { return $trimmed.TrimEnd('/') }

    $defaultPort = switch ($scheme) {
        'http' { '80' }
        'https' { '443' }
        'rtsp' { '554' }
        default { '' }
    }
    $portPart = if ($port -and $port -ne $defaultPort) { ':' + $port } else { '' }

    # Split the remainder the same way the Kotlin does: only the PATH loses a trailing slash.
    $path = $rest
    $suffix = ''
    $cut = $rest.IndexOfAny([char[]]@('?', '#'))
    if ($cut -ge 0) {
        $path = $rest.Substring(0, $cut)
        $suffix = $rest.Substring($cut)
    }
    $path = $path.TrimEnd('/')

    # http and https name the same channel; every other scheme, rtsp included, stays itself, because two
    # genuinely different protocols on one host and path are two different channels.
    $keyScheme = if ($scheme -in @('http', 'https')) { 'web' } else { $scheme }
    return $keyScheme + '://' + $userInfo + $hostPart.ToLowerInvariant() + $portPart + $path + $suffix
}

# Repair the `name` column across a catalog. Mirrors Normalize-CatalogFacetRows above: returns the rows
# it mutated in place plus a per-move report, so the rewrite can be reviewed before it is published.
function Normalize-CatalogNameRows {
    param([object[]]$Rows)
    $moves = @{}
    foreach ($row in $Rows) {
        $old = [string]$row.name
        $resolved = Resolve-CatalogName -Name $old -Url ([string]$row.url)
        $new = [string]$resolved.Name
        if ($new -ceq $old) { continue }
        $key = "{0}`u{001F}{1}`u{001F}{2}" -f $resolved.Rule, $old, $new
        $moves[$key] = 1 + $(if ($moves.ContainsKey($key)) { $moves[$key] } else { 0 })
        $row.name = $new
    }
    $moveRows = @($moves.GetEnumerator() | ForEach-Object {
            $parts = $_.Key -split "`u{001F}", 3
            [pscustomobject]@{ rule = $parts[0]; from = $parts[1]; to = $parts[2]; rows = $_.Value }
        } | Sort-Object rule, rows -Descending)
    [pscustomobject]@{ Rows = $Rows; Moves = $moveRows }
}

# Collapse rows that fold to one channel identity. This is NOT a prune: the channel survives, only its
# second copy leaves. Both copies produce the same identityKey on the device, so the pin the user puts on
# one already shows on the other - keeping them apart in the bank cannot make that correct, it only makes
# the list show the same station twice.
function Merge-CatalogIdentityDuplicates {
    param([object[]]$Rows)
    $groups = @{}
    foreach ($row in $Rows) {
        $key = Get-CatalogIdentityKey -Url ([string]$row.url)
        if (-not $groups.ContainsKey($key)) { $groups[$key] = [System.Collections.ArrayList]::new() }
        [void]$groups[$key].Add($row)
    }
    $droppedUrls = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    $dropped = [System.Collections.ArrayList]::new()
    foreach ($entry in $groups.GetEnumerator()) {
        if ($entry.Value.Count -lt 2) { continue }
        # Prefer https, then a row that carries a homepage (the artwork passes read that column), then the
        # longest name. The final ordinal tie-break exists so two runs over one bank agree.
        $ordered = @($entry.Value | Sort-Object `
            @{ Expression = { if (([string]$_.url).ToLowerInvariant().StartsWith('https://')) { 0 } else { 1 } } }, `
            @{ Expression = { if ([string]::IsNullOrWhiteSpace([string]$_.homepage)) { 1 } else { 0 } } }, `
            @{ Expression = { -([string]$_.name).Length } }, `
            @{ Expression = { [string]$_.url } })
        $kept = $ordered[0]
        foreach ($loser in $ordered[1..($ordered.Count - 1)]) {
            [void]$droppedUrls.Add([string]$loser.url)
            [void]$dropped.Add([pscustomobject]@{
                    identity = $entry.Key
                    kept_url = [string]$kept.url
                    dropped_url = [string]$loser.url
                    dropped_name = [string]$loser.name
                })
        }
    }
    # Survivors keep the published order; only the dropped rows are filtered out.
    $survivors = @($Rows | Where-Object { -not $droppedUrls.Contains([string]$_.url) })
    [pscustomobject]@{ Rows = $survivors; Dropped = @($dropped) }
}

# S2651: separate the rows whose name still carries U+FFFD after the word table ran. This is the one
# terminal exit of the name pass, and it exists because the publish gate refuses such a bank: without it a
# single unknown broken word would make the catalog unpublishable with no way forward. The dropped rows are
# returned rather than deleted in place, so the caller reports them exactly like the collapsed duplicates -
# a silent prune of the shipped bank is the event that cost users their pins (S1830, S1832).
function Split-CatalogUnrepairableNames {
    param([object[]]$Rows)
    $kept = [System.Collections.ArrayList]::new()
    $dropped = [System.Collections.ArrayList]::new()
    foreach ($row in $Rows) {
        if (([string]$row.name).IndexOf([char]0xFFFD) -ge 0) {
            [void]$dropped.Add([pscustomobject]@{
                    name = [string]$row.name
                    url = [string]$row.url
                    license_note = [string]$row.license_note
                })
        }
        else { [void]$kept.Add($row) }
    }
    [pscustomobject]@{ Rows = @($kept); Dropped = @($dropped) }
}

function Invoke-CandidateDiscoveryRun {
    param(
        [Parameter(Mandatory = $true)][string[]]$TargetAxes,
        [switch]$DryRunMode,
        [switch]$SkipFavicons,
        [switch]$SkipPublish,
        [switch]$RepairAppendedNames,
        [hashtable]$Run
    )
    $AtlasPath = $Run.AtlasPath
    $ExistingCsv = $Run.ExistingCsv
    $GenreTags = $Run.GenreTags
    $GeoCountries = $Run.GeoCountries
    $GeoLanguages = $Run.GeoLanguages
    $IptvIdPattern = $Run.IptvIdPattern
    $LautFmImageBudget = $Run.LautFmImageBudget
    $LiveTvCategories = $Run.LiveTvCategories
    $OutDir = $Run.OutDir
    $Schema = $Run.Schema
    $SkipDeepSignal = $Run.SkipDeepSignal
    $SkipLiveness = $Run.SkipLiveness

    $all = [System.Collections.Generic.List[object]]::new()

    if ($TargetAxes -contains 'official') {
        Write-Host '* direct official broadcaster feeds ..' -ForegroundColor Yellow
        $r = Get-OfficialTvSeeds -axis 'official'
        Write-Host ("    official seeds: {0}" -f $r.Count)
        $r | ForEach-Object { $all.Add($_) }
    }

    if ($TargetAxes -contains 'genres') {
        Write-Host '* radio-browser by genre tag ..' -ForegroundColor Yellow
        foreach ($t in $GenreTags) {
            $r = Get-RadioBrowserStations -Run $Run -axis 'genres' -kind 'tag' -key $t -topicHint $t
            Write-Host ("    {0,-12} {1,3} stations" -f $t, $r.Count)
            $r | ForEach-Object { $all.Add($_) }
        }
    }

    if ($TargetAxes -contains 'geo') {
        Write-Host '* radio-browser by country ..' -ForegroundColor Yellow
        foreach ($cc in $GeoCountries) {
            $r = Get-RadioBrowserStations -Run $Run -axis 'geo' -kind 'country' -key $cc -topicHint 'General'
            Write-Host ("    {0,-6} {1,3} stations" -f $cc, $r.Count)
            $r | ForEach-Object { $all.Add($_) }
        }
        Write-Host '* iptv-org by country ..' -ForegroundColor Yellow
        $r = Get-IptvCandidates -axis 'geo' -categories @() -countries $GeoCountries
        Write-Host ("    iptv-org geo: {0} channels" -f $r.Count)
        $r | ForEach-Object { $all.Add($_) }
    }

    if ($TargetAxes -contains 'language') {
        Write-Host '* radio-browser by language ..' -ForegroundColor Yellow
        foreach ($lang in $GeoLanguages) {
            $r = Get-RadioBrowserStations -Run $Run -axis 'language' -kind 'language' -key $lang -topicHint 'General'
            Write-Host ("    {0,-12} {1,3} stations" -f $lang, $r.Count)
            $r | ForEach-Object { $all.Add($_) }
        }
    }

    if ($TargetAxes -contains 'livetv') {
        Write-Host '* iptv-org by category (Live TV) ..' -ForegroundColor Yellow
        $r = Get-IptvCandidates -axis 'livetv' -categories $LiveTvCategories -countries @()
        Write-Host ("    iptv-org livetv: {0} channels" -f $r.Count)
        $r | ForEach-Object { $all.Add($_) }
    }

    if ($TargetAxes -contains 'webcam') {
        Write-Host '* webcam / 24-7 seeds ..' -ForegroundColor Yellow
        $r = Get-WebcamSeeds -axis 'webcam'
        Write-Host ("    webcam seeds: {0}" -f $r.Count)
        $r | ForEach-Object { $all.Add($_) }
    }

    if ($TargetAxes -contains 'iptvindex') {
        Write-Host '* iptv-org whole index ..' -ForegroundColor Yellow
        $r = @(Get-IptvIndexCandidates -axis 'iptvindex' -idPattern $IptvIdPattern)
        $channelCount = @($r | Select-Object -ExpandProperty channel_key -Unique).Count
        Write-Host ("    iptv-org index: {0} address(es) of {1} channel(s)" -f $r.Count, $channelCount)
        $r | ForEach-Object { $all.Add($_) }
    }

    if ($TargetAxes -contains 'iptvcam') {
        Write-Host '* iptv-org weather / outdoor / travel / relax cams ..' -ForegroundColor Yellow
        $r = Get-IptvWebcamCandidates -axis 'iptvcam'
        Write-Host ("    iptv-org cams: {0}" -f $r.Count)
        $r | ForEach-Object { $all.Add($_) }
    }

    if ($TargetAxes -contains 'tfl') {
        Write-Host '* Transport for London traffic cameras ..' -ForegroundColor Yellow
        $r = Get-TflJamCams -Run $Run -axis 'tfl'
        Write-Host ("    TfL JamCams: {0}" -f $r.Count)
        $r | ForEach-Object { $all.Add($_) }
    }

    if ($TargetAxes -contains 'webradiodb') {
        Write-Host '* WebRadioDB curated station index ..' -ForegroundColor Yellow
        $r = Get-WebRadioDbStations -Run $Run -axis 'webradiodb'
        Write-Host ("    webradiodb: {0}" -f $r.Count)
        $r | ForEach-Object { $all.Add($_) }
    }

    if ($TargetAxes -contains 'radioparadise') {
        Write-Host '* Radio Paradise channels ..' -ForegroundColor Yellow
        $r = Get-RadioParadiseStations -Run $Run -axis 'radioparadise'
        Write-Host ("    radioparadise: {0}" -f $r.Count)
        $r | ForEach-Object { $all.Add($_) }
    }

    if ($TargetAxes -contains 'akc') {
        Write-Host '* AKC broadcast enumeration ..' -ForegroundColor Yellow
        $r = Get-AkcBroadcasts -axis 'akc'
        Write-Host ("    akc candidates: {0} (liveness decides)" -f $r.Count)
        $r | ForEach-Object { $all.Add($_) }
    }

    if ($TargetAxes -contains 'lautfm') {
        Write-Host '* laut.fm community stations ..' -ForegroundColor Yellow
        $r = Get-LautFmStations -Run $Run -axis 'lautfm' -imageBudget $LautFmImageBudget
        Write-Host ("    laut.fm: {0} active station(s)" -f $r.Count)
        $r | ForEach-Object { $all.Add($_) }
    }

    if ($TargetAxes -contains 'xiph') {
        Write-Host '* Xiph public Icecast YP directory ..' -ForegroundColor Yellow
        $r = Get-XiphYpStations -Run $Run -axis 'xiph'
        Write-Host ("    xiph yp: {0}" -f $r.Count)
        $r | ForEach-Object { $all.Add($_) }
    }

    Write-Host ("Raw candidates: {0}" -f $all.Count) -ForegroundColor Cyan

    $existing = @()
    $existingKeys = [System.Collections.Generic.HashSet[string]]::new()
    $existingUrls = [System.Collections.Generic.HashSet[string]]::new()
    if (Test-Path $ExistingCsv) {
        $existing = @(Import-Csv -Path $ExistingCsv)
        foreach ($e in $existing) {
            [void]$existingUrls.Add($e.url.Trim().ToLowerInvariant())
            $h = Get-Host2 $e.url
            [void]$existingKeys.Add("$h|$($e.name.Trim().ToLowerInvariant())")
        }
        Write-Host ("Existing catalog rows: {0}" -f $existing.Count)
    }
    else {
        Write-Warning "Existing CSV not found: $ExistingCsv (catalog will be created on apply)"
    }

    $coveredChannels = Get-CoveredIndexChannels -Candidates $all -KnownUrls $existingUrls -KnownRows $existing
    $batchUrls = [System.Collections.Generic.HashSet[string]]::new()
    $deduped = [System.Collections.Generic.List[object]]::new()
    foreach ($c in $all) {
        $u = $c.url.ToLowerInvariant()
        $h = Get-Host2 $c.url
        $nameKey = "$h|$($c.name.ToLowerInvariant())"
        if ($existingUrls.Contains($u) -or $existingKeys.Contains($nameKey)) { $c.dup = 'in-catalog'; continue }
        if ($c.channel_key -and $coveredChannels.Contains($c.channel_key)) { $c.dup = 'channel-in-catalog'; continue }
        if (-not $batchUrls.Add($u)) { $c.dup = 'in-batch'; continue }
        $deduped.Add($c)
    }
    Write-Host ("After dedup: {0} new candidates" -f $deduped.Count) -ForegroundColor Cyan

    if (-not $SkipLiveness -and $deduped.Count -gt 0) {
        $probed = Invoke-LivenessProbe -Run $Run -Rows @($deduped) -Activity 'Candidate liveness'
        $deduped = [System.Collections.Generic.List[object]]::new()
        $probed | ForEach-Object { $deduped.Add($_) }
        $aliveCount = ($deduped | Where-Object { $_.liveness_status -eq 'alive' }).Count
        Write-Host ("Liveness: {0}/{1} alive" -f $aliveCount, $deduped.Count) -ForegroundColor Cyan

        if (-not $SkipDeepSignal -and $aliveCount -gt 0) {
            $headerAlive = @($deduped | Where-Object { $_.liveness_status -eq 'alive' })
            $verified = Invoke-SignalProbe -Run $Run -Rows $headerAlive -Activity 'Candidate signal'
            $verifiedByUrl = @{}
            foreach ($v in $verified) { $verifiedByUrl[[string]$v.url] = $v }
            $merged = [System.Collections.Generic.List[object]]::new()
            foreach ($row in $deduped) {
                $u = [string]$row.url
                if ($verifiedByUrl.ContainsKey($u)) { $merged.Add($verifiedByUrl[$u]) } else { $merged.Add($row) }
            }
            $deduped = $merged
            $signalAlive = @($deduped | Where-Object { $_.liveness_status -eq 'alive' }).Count
            $dropped = $headerAlive.Count - $signalAlive
            Write-Host ("Deep signal: {0}/{1} header-alive carry real signal ({2} pseudo-alive dropped)" -f `
                    $signalAlive, $headerAlive.Count, $dropped) -ForegroundColor Cyan
        }
    }

    Select-BestIndexFeeds -Rows $deduped

    if (-not (Test-Path $OutDir)) { New-Item -ItemType Directory -Path $OutDir -Force | Out-Null }
    $candPath = Join-Path $OutDir 'stream-candidates.csv'
    $reportPath = Join-Path $OutDir 'stream-candidates-report.csv'

    $sorted = $deduped | Sort-Object `
        @{ Expression = { if ($_.liveness_status -eq 'alive') { 0 } else { 1 } } }, `
        axis, @{ Expression = 'score'; Descending = $true }, category, topic, name
    $reportColumns = $Schema + @('axis', 'score', 'liveness_status', 'http_code', 'liveness_note', 'signal_bytes', 'dup')
    Write-CsvUtf8 -Rows $sorted -Path $reportPath -Columns $reportColumns

    $keep = @($sorted | Where-Object { $_.dup -ne 'channel-alternate' -and ($SkipLiveness -or $_.liveness_status -eq 'alive') })
    Write-CsvUtf8 -Rows $keep -Path $candPath -Columns $Schema

    Show-LivenessSummary -Rows $sorted -Title '=== Candidate liveness summary ==='
    Write-Host ''
    Write-Host ("Wrote {0} clean candidates -> {1}" -f $keep.Count, $candPath) -ForegroundColor Green
    Write-Host ("Wrote {0} report rows    -> {1}" -f @($sorted).Count, $reportPath) -ForegroundColor Green

    if ($DryRunMode) {
        Write-Host ''
        Write-Host 'Preview / dry-run mode: streams.csv was not changed.' -ForegroundColor Yellow
        return [pscustomobject]@{ AppendedUrls = @(); AppendedCount = 0; TotalRows = $existing.Count }
    }

    $rowsToAppend = @($keep | Select-Object $Schema)
    if ($RepairAppendedNames -and $rowsToAppend.Count -gt 0) {
        $cleanAppend = [System.Collections.Generic.List[object]]::new()
        foreach ($r in $rowsToAppend) {
            $res = Resolve-CatalogName -Name ([string]$r.name) -Url ([string]$r.url)
            $r.name = [string]$res.Name
            if (([string]$r.name).IndexOf([char]0xFFFD) -ge 0) {
                Write-Warning ("Skipping new candidate with unrepairable name: {0}" -f $r.url)
                continue
            }
            $cleanAppend.Add($r)
        }
        $rowsToAppend = @($cleanAppend)
    }

    if ($rowsToAppend.Count -eq 0) {
        Write-Host ''
        Write-Host 'No alive new rows to append to streams.csv.' -ForegroundColor Yellow
        return [pscustomobject]@{ AppendedUrls = @(); AppendedCount = 0; TotalRows = $existing.Count }
    }

    $backup = Backup-IfExists -Run $Run -Path $ExistingCsv
    $mergedRows = @($existing) + $rowsToAppend
    if (-not $SkipFavicons) { Set-FaviconIndices -Run $Run -Rows $mergedRows -AtlasFile $AtlasPath | Out-Null }
    Write-CsvUtf8 -Rows $mergedRows -Path $ExistingCsv -Columns $Schema

    Write-Host ''
    if ($backup) {
        Write-Host ("Updated catalog: +{0} row(s), now {1}; backup -> {2}" -f $rowsToAppend.Count, $mergedRows.Count, $backup) -ForegroundColor Green
    }
    else {
        Write-Host ("Created catalog: {0} row(s) -> {1}" -f $mergedRows.Count, $ExistingCsv) -ForegroundColor Green
    }

    if (-not $SkipPublish) { Invoke-PublishCatalog -Run $Run }
    return [pscustomobject]@{
        AppendedUrls  = @($rowsToAppend | ForEach-Object { [string]$_.url })
        AppendedCount = $rowsToAppend.Count
        TotalRows     = $mergedRows.Count
    }
}

function Resolve-RefreshCatalogPlan {
    param([hashtable]$Run)
    $Axis = $Run.Axis
    $AxisExplicit = $Run.AxisExplicit
    $DeepSignalThrottle = $Run.DeepSignalThrottle
    $DryRun = $Run.DryRun
    $Limit = $Run.Limit
    $MeasuredPruneStatuses = $Run.MeasuredPruneStatuses
    $NoPrune = $Run.NoPrune
    $NoPublish = $Run.NoPublish
    $PreviewOnly = $Run.PreviewOnly
    $PruneStatuses = $Run.PruneStatuses
    $PruneStatusesExplicit = $Run.PruneStatusesExplicit
    $RefreshAxis = $Run.RefreshAxis
    $SkipArtwork = $Run.SkipArtwork
    $SkipIptvIndex = $Run.SkipIptvIndex
    $Throttle = $Run.Throttle
    $ThrottleExplicit = $Run.ThrottleExplicit
    $rawAxes = if ($AxisExplicit) { @($Axis) } else { @($RefreshAxis) }
    if ($SkipIptvIndex) {
        $rawAxes = @($rawAxes | Where-Object { $_ -ne 'iptvindex' })
    }
    if ($rawAxes.Count -eq 0) {
        throw 'RefreshCatalog has no axes left to run (check -Axis and -SkipIptvIndex).'
    }

    $isDryRun = [bool]($DryRun -or $PreviewOnly)
    $shouldPrune = (-not $isDryRun) -and (-not $NoPrune)
    $targetPruneStatuses = if ($PruneStatusesExplicit) { @($PruneStatuses) } else { @($MeasuredPruneStatuses) }
    Assert-PrunableStatuses -Statuses $targetPruneStatuses

    if ($Limit -gt 0 -and $shouldPrune) {
        throw '-Limit cannot be combined with automatic pruning in -RefreshCatalog (pass -NoPrune or -DryRun).'
    }

    $targetThrottle = if ($ThrottleExplicit) { $Throttle } else { $DeepSignalThrottle }

    [pscustomobject]@{
        Axes          = @($rawAxes)
        IsDryRun      = $isDryRun
        ShouldAppend  = (-not $isDryRun)
        ShouldPrune   = $shouldPrune
        ShouldArtwork = (-not $isDryRun) -and (-not $SkipArtwork)
        ShouldPublish = (-not $isDryRun) -and (-not $NoPublish)
        PruneStatuses = @($targetPruneStatuses)
        Throttle      = $targetThrottle
    }
}

function Invoke-RefreshCatalog {
    param([hashtable]$Run)
    $AtlasPath = $Run.AtlasPath
    $CollectionsPath = $Run.CollectionsPath
    $ExistingCsv = $Run.ExistingCsv
    $LogoAtlasPath = $Run.LogoAtlasPath
    $LogoCoordsPath = $Run.LogoCoordsPath
    $LogoTilePackPath = $Run.LogoTilePackPath
    $Schema = $Run.Schema
    $plan = Resolve-RefreshCatalogPlan -Run $Run
    Write-Host ("RefreshCatalog: axes=[{0}] dryRun={1} prune={2} ({3}) artwork={4} publish={5} throttle={6}" -f `
            ($plan.Axes -join ','), $plan.IsDryRun, $plan.ShouldPrune, ($plan.PruneStatuses -join ','), `
            $plan.ShouldArtwork, $plan.ShouldPublish, $plan.Throttle) -ForegroundColor Cyan

    $discovery = Invoke-CandidateDiscoveryRun -Run $Run -TargetAxes $plan.Axes -DryRunMode:$plan.IsDryRun `
        -SkipFavicons -SkipPublish -RepairAppendedNames

    # The maintenance pass differs from the run it belongs to in these settings only.
    $maintenance = $Run.Clone()
    $maintenance.DeepSignal = $true
    $maintenance.PruneDead = $plan.ShouldPrune
    $maintenance.Throttle = $plan.Throttle
    $maintenance.WithFavicons = $false
    $maintenance.Publish = $false
    $maintenance.PruneStatuses = $plan.PruneStatuses
    $maintenance.PruneStatusesExplicit = $true
    Invoke-CatalogMaintenance -Run $maintenance -SkipUrls $discovery.AppendedUrls

    if ($plan.ShouldArtwork) {
        $allRows = @(Import-Csv -Path $ExistingCsv)
        Set-FaviconIndices -Run $Run -Rows $allRows -AtlasFile $AtlasPath | Out-Null
        $backup = Backup-IfExists -Run $Run -Path $ExistingCsv
        Write-CsvUtf8 -Rows $allRows -Path $ExistingCsv -Columns $Schema
        Write-Host ("RefreshCatalog favicons: updated {0} ({1} rows); backup -> {2}" -f $ExistingCsv, $allRows.Count, $backup) -ForegroundColor Green

        Invoke-BuildStreamLogoAtlasRun -Run $Run
        Build-TilePackFromSheet -Run $Run -SheetPath $LogoAtlasPath -CoordsFile $LogoCoordsPath `
            -TileW $script:LogoTileW -TileH $script:LogoTileH -Cols $script:LogoCols `
            -OutZip $LogoTilePackPath -PixelFormat 'rgba' | Out-Null
        Invoke-BuildPreviewTilePackRun -Run $Run
    }
    elseif (-not $plan.IsDryRun -and -not $plan.ShouldPublish) {
        if (Test-Path (Join-Path (Get-StreamCollectionsSourceDir -Run $Run) 'rules.json')) {
            Build-StreamCollections -Run $Run -CsvPath $ExistingCsv -OutPath $CollectionsPath | Out-Null
            Assert-StreamCollections -Run $Run -CollectionsPath $CollectionsPath -CsvPath $ExistingCsv | Out-Null
        }
    }

    if ($plan.ShouldPublish) {
        Invoke-PublishCatalog -Run $Run
        if ($plan.ShouldArtwork) {
            Invoke-PublishTilePacks -Run $Run
        }
    }
}

# Only deep-signal verified rows may enter the bank. Refresh and discovery append rows, so a probe
# skip is allowed there only in a preview. Discovery honours -PreviewOnly alone, never -DryRun.
# -CatalogOnly appends nothing and stays usable for a republish without probing.
function Get-UnprobedBankRefusal {
    param([hashtable]$Run)
    $CatalogOnly = $Run.CatalogOnly
    $DryRun = $Run.DryRun
    $PreviewOnly = $Run.PreviewOnly
    $RefreshCatalog = $Run.RefreshCatalog
    $SkipDeepSignal = $Run.SkipDeepSignal
    $SkipLiveness = $Run.SkipLiveness
    if (-not ($SkipLiveness -or $SkipDeepSignal)) { return $null }
    if ($RefreshCatalog) {
        if ($DryRun -or $PreviewOnly) { return $null }
        return '-SkipLiveness/-SkipDeepSignal with -RefreshCatalog requires -DryRun or -PreviewOnly: unprobed rows must not enter the bank.'
    }
    if ($CatalogOnly -or $PreviewOnly) { return $null }
    return '-SkipLiveness/-SkipDeepSignal in discovery requires -PreviewOnly: unprobed rows must not enter the bank.'
}

function Invoke-PublisherModeDispatch {
    param([hashtable]$Run)
    $Axis = $Run.Axis
    $CatalogOnly = $Run.CatalogOnly
    $DomainFallback = $Run.DomainFallback
    $ExistingCsv = $Run.ExistingCsv
    $LogoCacheDir = $Run.LogoCacheDir
    $NormalizeFacets = $Run.NormalizeFacets
    $NormalizeNames = $Run.NormalizeNames
    $NormalizeTopics = $Run.NormalizeTopics
    $OutDir = $Run.OutDir
    $Publish = $Run.Publish
    $PublishPreviewAtlas = $Run.PublishPreviewAtlas
    $PublishStreamLogoAtlas = $Run.PublishStreamLogoAtlas
    $PublishTilePacks = $Run.PublishTilePacks
    $RefreshCatalog = $Run.RefreshCatalog
    $Schema = $Run.Schema
    $WarmArtworkCache = $Run.WarmArtworkCache
    $WithChannelPreviews = $Run.WithChannelPreviews
    $WithStreamLogos = $Run.WithStreamLogos
    $WithTilePacks = $Run.WithTilePacks
if ($NormalizeNames) {
    if (-not (Test-Path $ExistingCsv)) { throw "Catalog CSV not found: $ExistingCsv" }
    $nameRows = @(Import-Csv -Path $ExistingCsv)
    $beforeCount = $nameRows.Count
    $nameResult = Normalize-CatalogNameRows -Rows $nameRows
    $mergeResult = Merge-CatalogIdentityDuplicates -Rows $nameResult.Rows
    $unrepairable = Split-CatalogUnrepairableNames -Rows $mergeResult.Rows

    # Stamped, like the backup beside them. The documented flow is two runs - review the reports, then
    # re-run with -Publish - and a fixed name means the second run truncates the very reports the first
    # one produced for review, before it uploads. Measured on this ticket's own first pass: the review
    # artifacts for a 1 734-row rewrite were two empty files by the time the bank shipped.
    $stamp = (Get-Date).ToString('yyyyMMdd-HHmmss')
    $moveReport = Join-Path $OutDir ("name-normalization-moves.{0}.csv" -f $stamp)
    Write-CsvUtf8 -Rows $nameResult.Moves -Path $moveReport -Columns @('rule', 'from', 'to', 'rows')
    $dropReport = Join-Path $OutDir ("identity-duplicates-dropped.{0}.csv" -f $stamp)
    Write-CsvUtf8 -Rows $mergeResult.Dropped -Path $dropReport `
        -Columns @('identity', 'kept_url', 'dropped_url', 'dropped_name')

    $brokenReport = Join-Path $OutDir ("replacement-char-dropped.{0}.csv" -f $stamp)
    Write-CsvUtf8 -Rows $unrepairable.Dropped -Path $brokenReport -Columns @('name', 'url', 'license_note')

    foreach ($rule in @('repair', 'repair-accent', 'derive-suffix', 'derive-replace')) {
        $moved = @($nameResult.Moves | Where-Object { $_.rule -eq $rule } | Measure-Object -Property rows -Sum).Sum
        Write-Host ("Names: {0} row(s) via {1}." -f ($moved ?? 0), $rule) -ForegroundColor DarkGray
    }
    $afterCount = $unrepairable.Rows.Count
    Write-Host ("Names: {0} identity duplicate(s) collapsed, {1} row(s) dropped with an unrepairable name; {2} -> {3} row(s)." -f `
            $mergeResult.Dropped.Count, $unrepairable.Dropped.Count, $beforeCount, $afterCount) -ForegroundColor Cyan
    # The row count is the one number that must be explainable: anything beyond the collapsed duplicates and
    # the reported unrepairable names is a channel this mode lost, which its rules forbid.
    if ($afterCount -ne ($beforeCount - $mergeResult.Dropped.Count - $unrepairable.Dropped.Count)) {
        throw ("Refusing to write: {0} row(s) in, {1} out, {2} duplicate(s) collapsed, {3} unrepairable name(s) dropped - the difference is unaccounted for." -f `
                $beforeCount, $afterCount, $mergeResult.Dropped.Count, $unrepairable.Dropped.Count)
    }

    $nameBackup = Backup-IfExists -Run $Run -Path $ExistingCsv
    if (-not $nameBackup) { throw "Name-normalization backup failed for $ExistingCsv" }
    Write-CsvUtf8 -Rows $unrepairable.Rows -Path $ExistingCsv -Columns $Schema
    Write-Host ("Names: rewrote {0}; moves -> {1}; dropped -> {2}; unrepairable -> {3}; backup -> {4}" -f `
            $ExistingCsv, $moveReport, $dropReport, $brokenReport, $nameBackup) -ForegroundColor Green
    if ($Publish) { Invoke-PublishCatalog -Run $Run }
    return $true
}

if ($NormalizeFacets) {
    if (-not (Test-Path $ExistingCsv)) { throw "Catalog CSV not found: $ExistingCsv" }
    $facetRows = @(Import-Csv -Path $ExistingCsv)
    $result = Normalize-CatalogFacetRows -Rows $facetRows
    $mapReport = Join-Path $OutDir 'facet-normalization-moves.csv'
    Write-CsvUtf8 -Rows $result.Moves -Path $mapReport -Columns @('facet', 'from', 'to', 'rows')
    foreach ($facet in @('category', 'topic', 'language', 'country')) {
        $moved = @($result.Moves | Where-Object { $_.facet -eq $facet } | Measure-Object -Property rows -Sum).Sum
        Write-Host ("Facets: {0} move(s) in {1}." -f ($moved ?? 0), $facet) -ForegroundColor DarkGray
    }
    $stamp = (Get-Date).ToString('yyyyMMdd-HHmmss')
    $backup = Join-Path $OutDir ("streams.csv.{0}.bak" -f $stamp)
    Copy-BankFile -Source $ExistingCsv -Destination $backup
    if (-not (Test-Path -LiteralPath $backup)) { throw "Facet-normalization backup failed: $backup" }
    Write-CsvUtf8 -Rows $result.Rows -Path $ExistingCsv -Columns $Schema
    Write-Host ("Facets: rewrote {0}; moves -> {1}; backup -> {2}" -f $ExistingCsv, $mapReport, $backup) `
        -ForegroundColor Green
    if ($Publish) { Invoke-PublishCatalog -Run $Run }
    return $true
}

# S1477: rubric normalisation is its own mode - it rewrites a shipped CSV column, so it must not ride
# along with discovery, maintenance or an artwork pass. The before/after histogram is printed so the
# fold can be reviewed before -Publish sends it to every user.
if ($NormalizeTopics) {
    if (-not (Test-Path $ExistingCsv)) { throw "Catalog CSV not found: $ExistingCsv" }
    $topicRows = @(Import-Csv -Path $ExistingCsv)
    $before = @($topicRows | ForEach-Object { [string]$_.topic } | Select-Object -Unique).Count
    $moves = @{}
    $changed = 0
    foreach ($row in $topicRows) {
        $old = [string]$row.topic
        $new = Get-CanonicalTopic -topic $old
        if ($old -ne $new) {
            $changed++
            $key = "{0} -> {1}" -f $(if ([string]::IsNullOrWhiteSpace($old)) { '(blank)' } else { $old }), $new
            $moves[$key] = 1 + $(if ($moves.ContainsKey($key)) { $moves[$key] } else { 0 })
        }
        $row.topic = $new
    }
    $after = @($topicRows | Group-Object topic | Sort-Object Count -Descending)
    Write-Host ("Rubrics: {0} distinct -> {1}; {2} of {3} row(s) re-labelled." -f `
            $before, $after.Count, $changed, $topicRows.Count) -ForegroundColor Cyan
    foreach ($bucket in $after) {
        Write-Host ("  {0,5}  {1}" -f $bucket.Count, $bucket.Name) -ForegroundColor DarkGray
    }
    $mapReport = Join-Path $OutDir 'topic-rubric-moves.csv'
    Write-CsvUtf8 -Rows @($moves.GetEnumerator() | Sort-Object -Property Value -Descending |
            ForEach-Object { [pscustomobject]@{ move = $_.Key; rows = $_.Value } }) `
        -Path $mapReport -Columns @('move', 'rows')
    Write-Host ("Rubrics: per-value moves written to {0}" -f $mapReport) -ForegroundColor DarkGray
    $topicBackup = Backup-IfExists -Run $Run -Path $ExistingCsv
    Write-CsvUtf8 -Rows $topicRows -Path $ExistingCsv -Columns $Schema
    Write-Host ("Rubrics: rewrote {0}; backup -> {1}" -f $ExistingCsv, $topicBackup) -ForegroundColor Green
    if ($Publish) { Invoke-PublishCatalog -Run $Run }
    return $true
}

# Cache-warm is its own mode and writes nothing but cache files, so it is the one artwork pass that may
# run while another one is in flight: a full favicon rebuild can be crawling the declared homepages
# while this fills in the domain-derived ones. It deliberately never touches streams.csv or an atlas -
# whichever pass runs next picks the new cache entries up.
if ($WarmArtworkCache) {
    if (-not (Test-Path $ExistingCsv)) { throw "Catalog CSV not found: $ExistingCsv" }
    $warmRows = @(Import-Csv -Path $ExistingCsv)
    $declared = @($warmRows | Where-Object { -not [string]::IsNullOrWhiteSpace([string]$_.homepage) }).Count
    $warmHomepages = @($warmRows | ForEach-Object { Get-ArtHomepage -Run $Run -Row $_ } |
            Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | Select-Object -Unique)
    Write-Host ("Artwork cache warm: {0} row(s), {1} with a declared homepage, {2} distinct homepage(s) to cover{3}." -f `
            $warmRows.Count, $declared, $warmHomepages.Count, $(if ($DomainFallback) { ' (domain fallback ON)' } else { '' })) -ForegroundColor Cyan
    $warmed = Invoke-ArtworkCacheFetch -Run $Run -Homepages $warmHomepages
    Write-Host ("Artwork cache warm: {0}/{1} homepage(s) hold an image; cache dir {2}." -f `
            $warmed.Count, $warmHomepages.Count, $LogoCacheDir) -ForegroundColor Green
    return $true
}

# S1828: external consumers pin revisioned asset names in their own code and do not roll forward on
# their own, so raising a revision default strands whoever still fetches the displaced name. Refuse
# before the first upload rather than after it - rolling an asset back on GitHub costs more than a
# refusal. One guard here covers both revisioned publishers, which dispatch from four places below.
if ($PublishPreviewAtlas -or $PublishStreamLogoAtlas) {
    $revisionGate = Join-Path $PSScriptRoot '..\gates\assert-stream-asset-revisions.ps1'
    if (-not (Test-Path $revisionGate)) {
        throw "Pinned-revision gate missing at $revisionGate - refusing to publish revisioned assets unchecked."
    }
    & $revisionGate -Quiet
    if ($LASTEXITCODE -ne 0) {
        throw "Pinned asset revisions check refused this publication (exit $LASTEXITCODE); see the message above."
    }
}

# S1154 PHASE_06: the atlas build is its own mode - it never runs as a side effect of discovery or
# catalog maintenance (a capture pass costs hours and hits every live channel).
if ($WithChannelPreviews) {
    Invoke-BuildChannelPreviewAtlasRun -Run $Run
    if ($PublishPreviewAtlas) { Invoke-PublishChannelPreviewAtlas -Run $Run }
    return $true
}
if ($PublishPreviewAtlas) {
    Invoke-PublishChannelPreviewAtlas -Run $Run
    return $true
}

# S1445: repacking a finished sheet into tile packs is its own mode too - it must never ride along
# with a catalog refresh, because it publishes a payload the app pins by hash.
if ($WithTilePacks) {
    Invoke-BuildTilePacksRun -Run $Run
    if ($PublishTilePacks) { Invoke-PublishTilePacks -Run $Run }
    return $true
}
if ($PublishTilePacks) {
    Invoke-PublishTilePacks -Run $Run
    return $true
}

# S1201: the logo atlas is likewise its own mode. It reads only the artwork cache, so unlike the
# preview capture it costs minutes and no network - but it still must not run as a side effect.
if ($WithStreamLogos) {
    Invoke-BuildStreamLogoAtlasRun -Run $Run
    if ($PublishStreamLogoAtlas) { Invoke-PublishStreamLogoAtlas -Run $Run }
    return $true
}
if ($PublishStreamLogoAtlas) {
    Invoke-PublishStreamLogoAtlas -Run $Run
    return $true
}

# A bare `return` here hands the caller $null, which it reads as "no mode ran" and falls through to
# discovery: on 2026-12-11 `-CatalogOnly -SkipLiveness -Publish` published, then appended 30 unprobed
# candidates and published them too.
# Checked here, after every standalone mode has returned and before refresh or discovery writes.
$refusal = Get-UnprobedBankRefusal -Run $Run
if ($refusal) {
    [Console]::Error.WriteLine($refusal)
    exit 2
}

if ($RefreshCatalog) {
    Invoke-RefreshCatalog -Run $Run
    return $true
}

if ($CatalogOnly) {
    Invoke-CatalogMaintenance -Run $Run
    if ($Publish) { Invoke-PublishCatalog -Run $Run }
    return $true
}

Write-Host "Collecting stream candidates [axis: $($Axis -join ', ')]" -ForegroundColor Cyan
return $false
}

# Builds the curated collections and the catalog archive in the state folder and uploads nothing.
function Invoke-PackCatalog {
    param([hashtable]$Run)
    $archive = New-CatalogArchive -Run $Run
    $sha256 = Get-BankSha256 -Path $archive.Path
    Write-Host ("Packed {0} ({1} rows, {2:N1} KB, {3}, sha256 {4}). Nothing was uploaded." -f `
            $archive.Path, $archive.Rows, $archive.SizeKb, $archive.Note, $sha256) -ForegroundColor Green
}

# Favicon atlas, logo sheet and tile packs from what the caches hold: no page is crawled and no stream opened.
function Invoke-ArtworkFromCaches {
    param([hashtable]$Run)
    $favicons = $Run.Clone()
    $favicons.CatalogOnly = $true
    $favicons.WithFavicons = $true
    $favicons.ArtworkCacheOnly = $true
    $favicons.SkipLiveness = $true
    $favicons.PruneDead = $false
    Invoke-CatalogMaintenance -Run $favicons
    Invoke-BuildStreamLogoAtlasRun -Run $Run
    $packs = $Run.Clone()
    $packs.PreviewFromCacheOnly = $true
    Invoke-BuildTilePacksRun -Run $packs
}

# What the folder holds right now. Reads files only.
function Show-BankStatus {
    param([hashtable]$Run)
    $AtlasPath = $Run.AtlasPath
    $CatalogLivenessReport = $Run.CatalogLivenessReport
    $CollectionsPath = $Run.CollectionsPath
    $ExistingCsv = $Run.ExistingCsv
    $LogoAtlasPath = $Run.LogoAtlasPath
    $LogoCacheDir = $Run.LogoCacheDir
    $LogoCoordsPath = $Run.LogoCoordsPath
    $PreviewFrameDir = $Run.PreviewFrameDir
    if (Test-Path -LiteralPath $ExistingCsv) {
        $rows = @(Import-Csv -LiteralPath $ExistingCsv)
        Write-Host ("Bank: {0} row(s) in {1}" -f $rows.Count, $ExistingCsv)
        foreach ($bucket in ($rows | Group-Object media_kind | Sort-Object Name)) { Write-Host ("  {0}: {1}" -f $bucket.Name, $bucket.Count) }
    }
    else { Write-Host "Bank: no file at $ExistingCsv" }

    Write-Host 'Published sources:'
    foreach ($path in @($ExistingCsv, $AtlasPath, $CollectionsPath, $LogoAtlasPath, $LogoCoordsPath)) {
        if (Test-Path -LiteralPath $path) {
            $file = Get-Item -LiteralPath $path
            Write-Host ("  {0}  {1:N0} B  {2:yyyy-MM-dd HH:mm}  sha256 {3}" -f $file.Name, $file.Length, $file.LastWriteTime, (Get-BankSha256 -Path $path))
        }
        else { Write-Host "  $(Split-Path -Leaf $path)  absent" }
    }

    if (Test-Path -LiteralPath $CatalogLivenessReport) {
        $report = Get-Item -LiteralPath $CatalogLivenessReport
        $verdicts = @(Import-Csv -LiteralPath $CatalogLivenessReport | Group-Object status | Sort-Object Name | ForEach-Object { "$($_.Name) $($_.Count)" })
        Write-Host ("Last probe: {0:yyyy-MM-dd HH:mm}  {1}" -f $report.LastWriteTime, ($verdicts -join ', '))
    }
    else { Write-Host 'Last probe: no report' }

    foreach ($cache in @($LogoCacheDir, $PreviewFrameDir)) {
        $count = if (Test-Path -LiteralPath $cache) { [IO.Directory]::GetFiles((Resolve-Path -LiteralPath $cache).Path).Count } else { 0 }
        Write-Host ("Cache: {0} file(s) in {1}" -f $count, $cache)
    }
}
