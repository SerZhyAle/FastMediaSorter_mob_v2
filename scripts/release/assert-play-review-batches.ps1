#!/usr/bin/env pwsh
<#
.SYNOPSIS
    Read-only pre-send check for Play review batches: enforces the one-salvo batch shape by default
    (GOOGLE-PLAY 0.6, CLAUDE.md Rule 38), or the held-fallback separate-batch split under -SplitBatch.

.DESCRIPTION
    S4083, reconciled in S4933. Play groups every unsent change of ONE app into ONE review batch,
    and the phone (track `production`) and the watch (track `wear:production`) share one app,
    com.sza.fastmediasorter. While a rejection or enforcement stands on the app, edits().commit()
    without changesNotSentForReview fails with HTTP 400 and every upload lands in Publishing overview
    as an unsent change, so the batch is formed when changes are sent for review.

    Under owner order 2026-11-25, GOOGLE-PLAY 0.6 section 10 (S4906) and CLAUDE.md Rule 38 (S4921),
    FastMediaSorter Android publishes in ONE salvo: a phone release that carries the watch sends the
    phone track, `wear:production`, the notes and the changed listing in one review submission, and
    the watch face (com.sza.fastmediasorter.watchface, its own Play app and review batch) in the same
    sitting. By default this script checks that one-salvo shape:
      - sending `phone` and `watch` together (-Send phone,watch) passes;
      - holding `phone` or `watch` in -Hold fails, because splitting them produces back-to-back
        submissions;
      - sending only one of `phone` or `watch` while the other's artifact from this session sits on
        its track fails;
      - sending `phone` alone when no new watch artifact is pending (watch unchanged and left out),
        or `watch` alone between phone releases (/skill-release-wear), passes.

    When an unauthorized or previously rejected group sits held in Publishing overview and must be
    kept out of a single-track submission with "Save for later" (GOOGLE-PLAY rules 16-17, ADR-1
    recovery), pass -SplitBatch. Under -SplitBatch the script refuses a plan where `phone` and
    `watch` share -Send, and requires any pending artifact on the sibling track to be listed in
    -Hold.

    Nothing is uploaded, committed or changed.

.PARAMETER Send
    Groups the release sends for review in ONE batch: phone, watch, face.

.PARAMETER Hold
    Groups that stay behind with "Save for later" in Publishing overview (requires -SplitBatch for
    phone or watch).

.PARAMETER PhoneCode
    versionCode of the phone artifact uploaded in this session. When the live `production` track
    holds it, the phone group is pending.

.PARAMETER WearCode
    versionCode of the watch artifact uploaded in this session; pending when `wear:production` holds
    it.

.PARAMETER StateFile
    Reader JSON (read-play-tracks.ps1 -Json) instead of a live read; for tests and offline review.

.PARAMETER SplitBatch
    Enforce the held-fallback separate-batch split (GOOGLE-PLAY rules 16-17) instead of the default
    one-salvo shape: refuse `-Send phone,watch` and require a pending sibling group to be in -Hold.

.EXAMPLE
    pwsh -NoProfile -File scripts/release/assert-play-review-batches.ps1 -Send phone,watch -PhoneCode 261125022 -WearCode 261125027

.EXAMPLE
    pwsh -NoProfile -File scripts/release/assert-play-review-batches.ps1 -SplitBatch -Send phone -Hold watch -PhoneCode 260926004 -WearCode 260926008

.NOTES
    Exit codes:
      0 - the plan matches the selected batch shape (one-salvo by default, or separate batches under -SplitBatch)
      1 - the plan violates the selected batch shape (reasons printed)
      2 - could not verify: bad arguments or the track state could not be read
#>
[CmdletBinding()]
param(
    [string[]] $Send = @(),
    [string[]] $Hold = @(),
    [long] $PhoneCode,
    [long] $WearCode,
    [string] $StateFile,
    [switch] $SplitBatch
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

$ErrorActionPreference = 'Stop'
$valid = @('phone', 'watch', 'face')

function Stop-Unverified([string] $Message) {
    Write-Host 'assert-play-review-batches: COULD NOT VERIFY' -ForegroundColor Yellow
    Write-Error "assert-play-review-batches: $Message" -ErrorAction Continue
    exit 2
}

# `pwsh -File` hands "phone,watch" over as one string, so split it here.
$Send = @($Send | ForEach-Object { $_ -split ',' } | Where-Object { $_ } | ForEach-Object { $_.Trim().ToLowerInvariant() })
$Hold = @($Hold | ForEach-Object { $_ -split ',' } | Where-Object { $_ } | ForEach-Object { $_.Trim().ToLowerInvariant() })
foreach ($g in @($Send + $Hold)) {
    if ($valid -notcontains $g) { Stop-Unverified "unknown group '$g' - use phone, watch or face." }
}
if ($Send.Count -eq 0) { Stop-Unverified 'name at least one group in -Send.' }
foreach ($g in $Send) {
    if ($Hold -contains $g) { Stop-Unverified "group '$g' is in both -Send and -Hold." }
}

if ($StateFile) {
    if (-not (Test-FmsFileDoPath -LiteralPath $StateFile)) { Stop-Unverified "state file '$StateFile' not found." }
    $raw = Get-FmsFileDoContent -LiteralPath $StateFile -Raw
}
else {
    $reader = Join-Path $PSScriptRoot 'read-play-tracks.ps1'
    $raw = (& pwsh -NoProfile -File $reader -Json) -join [Environment]::NewLine
    if ($LASTEXITCODE -ne 0) { Stop-Unverified 'could not read the live track state (read-play-tracks.ps1 failed).' }
}
try { $state = $raw | ConvertFrom-Json }
catch { Stop-Unverified "track state is not JSON: $($_.Exception.Message)" }

function Test-TrackHolds($State, [string] $TrackName, [long] $Code) {
    if ($Code -le 0) { return $false }
    foreach ($track in @($State.tracks)) {
        if ($track.track -ne $TrackName) { continue }
        foreach ($release in @($track.releases)) {
            if (@($release.versionCodes | ForEach-Object { [long]$_ }) -contains $Code) { return $true }
        }
    }
    return $false
}

# A group is pending when its artifact from this session sits on its track. The face lives in
# another app and is read with its own -Package; it never shares a batch with phone or watch.
$pending = @{
    phone = (Test-TrackHolds $state 'production' $PhoneCode)
    watch = (Test-TrackHolds $state 'wear:production' $WearCode)
}

$modeLabel = if ($SplitBatch) { 'split-batch (-SplitBatch)' } else { 'one-salvo (default)' }
$problems = New-Object System.Collections.Generic.List[string]

if ($SplitBatch) {
    if (($Send -contains 'phone') -and ($Send -contains 'watch')) {
        $problems.Add('phone and watch are in one -Send batch under -SplitBatch: a watch rejection would hold the phone (ADR-1, GOOGLE-PLAY rules 16-17).')
    }
    foreach ($pair in @(@('phone', 'watch'), @('watch', 'phone'))) {
        $sent = $pair[0]; $other = $pair[1]
        if (($Send -contains $sent) -and ($Send -notcontains $other) -and $pending[$other] -and ($Hold -notcontains $other)) {
            $problems.Add("'$sent' is sent while the $other artifact is held on its track and not in -Hold: it would ride in the same batch. Use 'Save for later' on the $other group and add it to -Hold.")
        }
    }
}
else {
    foreach ($held in @($Hold | Where-Object { $_ -in @('phone', 'watch') })) {
        $problems.Add("'$held' is in -Hold: one-salvo mode forbids splitting phone and watch into separate submissions (GOOGLE-PLAY 0.6, CLAUDE.md Rule 38). Include it in -Send, or pass -SplitBatch for a held-fallback split.")
    }
    foreach ($pair in @(@('phone', 'watch'), @('watch', 'phone'))) {
        $sent = $pair[0]; $other = $pair[1]
        if (($Send -contains $sent) -and ($Send -notcontains $other) -and $pending[$other]) {
            $problems.Add("'$sent' is sent without '$other' while the $other artifact is pending on its track: one-salvo mode requires '-Send phone,watch' when both artifacts belong to the release (GOOGLE-PLAY 0.6, CLAUDE.md Rule 38). Pass -SplitBatch -Hold $other only for an authorized held-fallback split.")
        }
    }
}

Write-Host "Review batch plan ($modeLabel): send [$($Send -join ', ')], hold [$($Hold -join ', ')]"
Write-Host ("  phone artifact pending on production:      {0}" -f $pending['phone'])
Write-Host ("  watch artifact pending on wear:production: {0}" -f $pending['watch'])
Write-Host '  face: own Play app (com.sza.fastmediasorter.watchface) - separate batch by construction'

Write-Host ''
if ($SplitBatch) {
    Write-Host 'Owner-only Console steps (-SplitBatch held-fallback, nothing here can do them):' -ForegroundColor Cyan
    Write-Host '  1. Publishing overview: read the whole unsent-change list; the phone and the watch groups must be distinct entries.'
    Write-Host '  2. "Save for later" on every group in -Hold; confirm it left the list to be sent.'
    Write-Host '  3. Send ONLY the -Send group; re-read the list - the held group must still be unsent.'
    Write-Host '  4. Send the held group only after the active review clears (GOOGLE-PLAY rule 29).'
    Write-Host '  Fallback if the watch is rejected: phone ships alone; the watch is re-submitted on its own (docs/PLAY_PUBLISHING_STATE.md, Release batches).'
}
else {
    Write-Host 'Owner-only Console steps (when changes land held in Publishing overview):' -ForegroundColor Cyan
    Write-Host '  1. Publishing overview: read the whole unsent-change list and confirm it matches the authorized batch.'
    Write-Host '  2. Send the phone, watch and changed listing together in ONE review submission (GOOGLE-PLAY 0.6, CLAUDE.md Rule 38); never send them as submissions in a row.'
    Write-Host '  3. Send the watch face in its own console app (com.sza.fastmediasorter.watchface) in the same sitting.'
    Write-Host '  Held-fallback split (only when an unauthorized group must stay behind with "Save for later"): re-run with -SplitBatch -Hold <group> (docs/PLAY_PUBLISHING_STATE.md, Release batches).'
}

if ($problems.Count -gt 0) {
    Write-Host 'assert-play-review-batches: FAIL' -ForegroundColor Red
    foreach ($p in $problems) { Write-Error "assert-play-review-batches: $p" -ErrorAction Continue }
    exit 1
}
if ($SplitBatch) {
    Write-Host 'assert-play-review-batches: PASS - plan keeps the phone and the watch in separate batches (-SplitBatch).' -ForegroundColor Green
}
else {
    Write-Host 'assert-play-review-batches: PASS - plan matches the one-salvo release order.' -ForegroundColor Green
}
exit 0
