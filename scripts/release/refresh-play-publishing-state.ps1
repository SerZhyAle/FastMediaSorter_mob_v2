#!/usr/bin/env pwsh
#requires -Version 7.0
<#
.SYNOPSIS
    Rewrite the measured half of docs/PLAY_PUBLISHING_STATE.md from live reads (S2272).

.DESCRIPTION
    The state record has three blocks and two of them are machine-readable: what the store serves
    (read-play-public-serve.ps1 - the served version while the listing page carries one, and always
    the store's update stamp) and what each track holds (read-play-tracks.ps1). This script is the
    only writer of those two. It replaces exactly the regions between the `s2272:measured:*` marker
    comments and touches no byte outside them, so the surrounding prose, the recovery plan and the
    drift notes survive a refresh.

    The track table carries one row per release, not per track, because a track holds several at once;
    rows of one track are ordered live-first (`completed`, `inProgress`, `halted`, `draft`, then any
    other status) and by version code descending inside a rank, so a track's first row is what it
    serves (S4881). A release's every version code is rendered.

    The third block is `Policy status`. The Play Developer API exposes no policy or rejection surface,
    so that block is transcribed by the owner and no script can refresh it. Silently carrying it
    forward would make the record read as current when its most consequential half is not, so this
    script instead reports the transcription date it finds and how old it is. That is a line to read,
    not a failure.

    A reader that cannot verify leaves its own block untouched and makes this script exit 2. A block
    is never written from a failed read: strategic risk 7 of S2272 is that the record ages silently
    and is believed anyway, and a block stamped with today's date from yesterday's data is exactly
    that failure.

.PARAMETER Check
    Compute the same replacement and write nothing. Exit 1 if either block would change. This is the
    staleness probe - safe in a gate, safe on a dirty tree.

.PARAMETER Package
    Application id to read. Defaults to com.sza.fastmediasorter.

.EXAMPLE
    pwsh -NoProfile -File scripts/release/refresh-play-publishing-state.ps1

.EXAMPLE
    pwsh -NoProfile -File scripts/release/refresh-play-publishing-state.ps1 -Check

.NOTES
    Exit codes:
      0 - both measured blocks refreshed, or -Check found both already current
      1 - -Check found at least one block out of date; nothing was written
      2 - could not verify: a reader failed, the document is missing, or a marker pair is absent
#>
[CmdletBinding()]
param(
    [switch] $Check,
    [string] $Package = 'com.sza.fastmediasorter'
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

$ErrorActionPreference = 'Stop'

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$docPath = Join-Path $repoRoot 'docs\PLAY_PUBLISHING_STATE.md'
$tracksReader = Join-Path $PSScriptRoot 'read-play-tracks.ps1'
$serveReader = Join-Path $PSScriptRoot 'read-play-public-serve.ps1'
$pwshExe = [Diagnostics.Process]::GetCurrentProcess().MainModule.FileName

# Shared with watch-play-vitals.ps1 (S2917), so both writers treat the bytes around a block alike.
. (Join-Path $PSScriptRoot 'lib\marked-region.ps1')

foreach ($required in @($docPath, $tracksReader, $serveReader)) {
    if (-not (Test-FmsFileDoPath -LiteralPath $required)) {
        $msg = "refresh-play-publishing-state: required file not found - $required"
        Write-Error $msg -ErrorAction Continue
        exit 2
    }
}

$measuredUtc = [DateTime]::UtcNow.ToString('yyyy-MM-dd')

function Invoke-ReaderJson {
    param([string] $ScriptPath, [string[]] $Arguments)
    $raw = & $pwshExe -NoProfile -File $ScriptPath @Arguments 2>&1
    $code = $LASTEXITCODE
    if ($code -ne 0) {
        return [pscustomobject] @{ Ok = $false; ExitCode = $code; Data = $null; Output = ($raw -join "`n") }
    }
    $jsonText = ($raw | Where-Object { $_ -isnot [System.Management.Automation.ErrorRecord] }) -join "`n"
    try {
        $data = $jsonText | ConvertFrom-Json
    } catch {
        return [pscustomobject] @{ Ok = $false; ExitCode = 2; Data = $null; Output = $jsonText }
    }
    return [pscustomobject] @{ Ok = $true; ExitCode = 0; Data = $data; Output = $jsonText }
}

# A track release's `name` is free text: the internal track carries "260622232 (2.60.6222.324)".
# Prefer the four-segment version inside it, so the column holds a version and not a label.
function Get-VersionName {
    param([string] $RawName)
    if (-not $RawName) { return '-' }
    $match = [regex]::Match($RawName, '\d+\.\d+\.\d+\.\d+')
    if ($match.Success) { return $match.Value }
    return $RawName
}

$serve = Invoke-ReaderJson -ScriptPath $serveReader -Arguments @('-Json', '-Package', $Package)
$tracks = Invoke-ReaderJson -ScriptPath $tracksReader -Arguments @('-Json', '-Package', $Package)

if (-not $serve.Ok -and -not $tracks.Ok) {
    $msg = "refresh-play-publishing-state: both readers failed (public-serve exit $($serve.ExitCode), " +
        "tracks exit $($tracks.ExitCode)). Nothing written."
    Write-Error $msg -ErrorAction Continue
    exit 2
}

$newLine = if ((Get-FmsFileDoContent -LiteralPath $docPath -Raw) -match "`r`n") { "`r`n" } else { "`n" }
$content = Get-FmsFileDoContent -LiteralPath $docPath -Raw

function Build-ServeBlock {
    param($Reader)
    $d = $Reader.Data
    $updated = if ($d.updatedOn) { $d.updatedOn } else { 'unknown' }
    # ConvertFrom-Json turns an ISO timestamp string into a DateTime, and interpolating that prints it in
    # the machine's culture; render it back in the reader's own format so the cell is culture-proof.
    $updatedAt = 'unknown'
    if ($d.updatedAtUtc) {
        $stamp = if ($d.updatedAtUtc -is [datetime]) {
            $d.updatedAtUtc.ToUniversalTime().ToString('yyyy-MM-dd\THH:mm:ss\Z', [System.Globalization.CultureInfo]::InvariantCulture)
        } else {
            [string] $d.updatedAtUtc
        }
        $updatedAt = "``$stamp``"
    }
    # The listing page stopped carrying a version on 2026-10-27 (S4463); the row says so instead of
    # printing an empty code span that reads as a version.
    $version = if ($d.servedVersion) { "``$($d.servedVersion)``" } else { 'not on the page' }
    $rows = @(
        '| Served version | Store `Updated on` | Updated at (UTC) | Detected by | Measured (UTC) |'
        '|----------------|--------------------|------------------|-------------|----------------|'
        "| $version | $updated | $updatedAt | $($d.detectedBy) | $($d.measuredUtc) |"
        ''
        'Reader exit code: 0.'
    )
    return $rows
}

# A track holds several releases at once - on 2026-11-24 `internal` carried a draft of 261112175 beside
# the completed 260622232 that was still serving internal testers. Rendering only the first release
# dropped the live one and made the record read as though the stale artifact were gone (S4881). The top
# row of a track is what a hurried reader takes as the answer, and the API does not document a stable
# release order, so rank the live statuses above `draft` rather than trusting the order as received.
function Get-ReleaseStatusRank {
    param([string] $Status)
    switch ($Status) {
        'completed' { return 0 }
        'inProgress' { return 1 }
        'halted' { return 2 }
        'draft' { return 3 }
        default { return 4 }
    }
}

function Build-TracksBlock {
    param($Reader, [string] $Stamp)
    $rows = @(
        '| Track | versionName | versionCode | Status | Measured (UTC) |'
        '|-------|-------------|-------------|--------|----------------|'
    )
    foreach ($track in $Reader.Data.tracks) {
        $releases = @($track.releases) | Where-Object { $null -ne $_ }
        if ($releases.Count -eq 0) {
            $rows += "| ``$($track.track)`` | - | - | no release | $Stamp |"
            continue
        }
        # Ranked by the highest code, not the first: a phone release also lists its Android 7 bundle, ten times smaller.
        $ordered = $releases | Sort-Object `
            @{ Expression = { Get-ReleaseStatusRank -Status $_.status } }, `
            @{ Expression = { [int64] (@($_.versionCodes) | ForEach-Object { [int64] $_ } | Measure-Object -Maximum).Maximum }; Descending = $true }
        foreach ($release in $ordered) {
            $version = Get-VersionName -RawName $release.name
            # A release may carry several version codes; all of them are what the track holds.
            $code = (@($release.versionCodes) | ForEach-Object { "``$_``" }) -join ', '
            $rows += "| ``$($track.track)`` | ``$version`` | $code | $($release.status) | $Stamp |"
        }
    }
    $rows += ''
    $rows += 'Reader exit code: 0.'
    return $rows
}

$updatedContent = $content
$refreshed = @()
$skipped = @()

if ($serve.Ok) {
    $next = Set-MarkedRegion -Text $updatedContent -Begin '<!-- s2272:measured:public-serve:begin -->' -End '<!-- s2272:measured:public-serve:end -->' -Body (Build-ServeBlock -Reader $serve) -Eol $newLine
    if ($null -eq $next) {
        $msg = 'refresh-play-publishing-state: the public-serve marker pair is missing from the document.'
        Write-Error $msg -ErrorAction Continue
        exit 2
    }
    $updatedContent = $next
    $refreshed += 'public-serve'
} else {
    $skipped += "public-serve (reader exit $($serve.ExitCode))"
}

if ($tracks.Ok) {
    $body = Build-TracksBlock -Reader $tracks -Stamp $measuredUtc
    $next = Set-MarkedRegion -Text $updatedContent -Begin '<!-- s2272:measured:tracks:begin -->' -End '<!-- s2272:measured:tracks:end -->' -Body $body -Eol $newLine
    if ($null -eq $next) {
        $msg = 'refresh-play-publishing-state: the tracks marker pair is missing from the document.'
        Write-Error $msg -ErrorAction Continue
        exit 2
    }
    $updatedContent = $next
    $refreshed += 'tracks'
} else {
    $skipped += "tracks (reader exit $($tracks.ExitCode))"
}

$wouldChange = $updatedContent -ne $content

if ($Check) {
    if ($wouldChange) {
        $msg = "refresh-play-publishing-state: -Check found the measured blocks out of date " +
            "($($refreshed -join ', ')). Run without -Check to rewrite them."
        Write-Error $msg -ErrorAction Continue
        exit 1
    }
    Write-Host 'refresh-play-publishing-state: -Check - measured blocks are current.'
} else {
    if ($wouldChange) {
        (Write-FmsFileDoText ($docPath) ($updatedContent) ([System.Text.UTF8Encoding]::new($false)))
        Write-Host "refresh-play-publishing-state: rewrote $($refreshed -join ', ') in docs/PLAY_PUBLISHING_STATE.md."
    } else {
        Write-Host 'refresh-play-publishing-state: measured blocks already current, nothing written.'
    }
}

# The transcribed block is never written here; its age is reported so the record cannot look fresher
# than its least fresh half.
$transcribedMatch = [regex]::Match($updatedContent, 's2272:transcribed:policy-status.*?\*\*Transcribed:\*\*\s*(\d{4}-\d{2}-\d{2})', 'Singleline')
if ($transcribedMatch.Success) {
    $transcribedOn = $transcribedMatch.Groups[1].Value
    $ageDays = [int] ([DateTime]::UtcNow.Date - [DateTime]::Parse($transcribedOn)).TotalDays
    Write-Host "refresh-play-publishing-state: Policy status transcribed $transcribedOn - $ageDays day(s) old. Only the owner can refresh it."
} else {
    Write-Host 'refresh-play-publishing-state: Policy status block carries no transcription date - read it as unmeasured.'
}

if ($skipped.Count -gt 0) {
    $msg = "refresh-play-publishing-state: left untouched - $($skipped -join '; '). A block is never " +
        'written from a failed read.'
    Write-Error $msg -ErrorAction Continue
    exit 2
}

exit 0
