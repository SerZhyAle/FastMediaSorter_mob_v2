#requires -Version 7.0
<#
.SYNOPSIS
    Release-point check of both sweep verdicts - the phone one and the watch ones (S4249).

.DESCRIPTION
    The phone and the watch pre-release sweeps run side by side since S4249, each under its own
    freeze and fingerprint, and the release point reads both before the tag (strategic S4249 section
    5.2). This script is that read. A parallel branch that silently drops out of the verdict is the
    risk it exists for (strategic section 7), so every refusal below is a refusal, never a warning:

      - the file is missing or does not parse - exit 2;
      - pass is not true, or blocked is true - exit 1;
      - a verdict written before the latest local release/v* tag is from an earlier release
        and is refused as PREVIOUS-RELEASE - exit 1. Git's creator date is the tagger date
        for an annotated tag and the tagged commit's committer date for a lightweight tag.
        No readable release boundary - exit 2.
      - a PASSED verdict older than a change to a group it JUDGED is STALE-ACCEPTED (S4904, owner
        order 2026-11-25): printed with the group and the change time, exit 0. A release campaign
        runs each long device sweep once; the delta after it is covered by the release build, the
        unit suite and lint that /skill-release runs on the final tree, and by each ticket's own
        checks. Staleness is still computed and printed, never a reason to walk a device again.
        A FAILED or BLOCKED verdict stays exit 1 whether stale or not.
        How staleness is read (S4498): the judged groups are
        `verdictGroups` in scripts\quality\release-scope-fingerprint.groups.json (phone-src for the
        phone, wear-src for the watch), their `since` stamp is in temp\RELEASE-FREEZE-FINGERPRINTS.json
        (phone) or temp\RELEASE-FREEZE-FINGERPRINTS-WEAR.json (watch) - the verdict is about an older
        tree than the one recorded. A re-record that found those groups unchanged leaves
        `since` alone, so the re-record the sweep procedure orders after a moved compare no longer
        stales a verdict by itself; a moved group outside the judged ones (docs, scripts) is
        re-gated by the procedure and does not stale it either. A record with no `since` for a judged
        group (written before S4498) falls back to its recordedAt.
        A scope with no fingerprint record, or no `verdictGroups` entry, is "could not verify", exit 2.

    -NoWear skips the watch verdicts for a release that ships no watch build, and is refused without
    -NoWearReason: an unexplained absence is exactly the silent drop this check exists to catch.

    Exit codes:
      0 - every verdict exists, passed and is not blocked; a passed verdict older than a judged group
          is printed STALE-ACCEPTED and still counts (S4904)
      1 - a verdict FAILED, is BLOCKED or belongs to a previous release
      2 - a verdict file, a fingerprint record or the verdictGroups map is missing or unreadable, or
          the release boundary or arguments are unusable (no watch verdict without -NoWear,
          -NoWear without a reason)

.PARAMETER PhoneVerdict
    The phone sweep's verdict JSON (prerelease-verdict.ps1 -Json output, step 4 of /spec-prerelease).

.PARAMETER WearVerdicts
    The watch sweep's verdict JSON files, one per reviewed shape (prerelease-wear-half.ps1 writes
    <OutRoot>\wear-prerelease-<shape>\verdict.json). A comma-separated string is accepted too.

.PARAMETER NoWear
    This release ships no watch build; skip the watch verdicts. Requires -NoWearReason.

.PARAMETER NoWearReason
    Why there is no watch verdict. Printed on the result line.

.PARAMETER RepoRoot
    Git repository to read the last release tag, fingerprint records and groups file from
    (default: this repository). The contract suite points it at a fixture repository.

.EXAMPLE
    pwsh -NoProfile -File scripts/release/assert-sweep-verdicts.ps1 -PhoneVerdict temp/S0484/verdict_20261014.json -WearVerdicts temp/scratch/wear-prerelease-small-round/verdict.json,temp/scratch/wear-prerelease-large-round/verdict.json

.EXAMPLE
    pwsh -NoProfile -File scripts/release/assert-sweep-verdicts.ps1 -PhoneVerdict temp/S0484/verdict_20261014.json -NoWear -NoWearReason 'phone-only hotfix'
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$PhoneVerdict,
    [string[]]$WearVerdicts = @(),
    [switch]$NoWear,
    [string]$NoWearReason,
    [string]$RepoRoot
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)

if (-not $RepoRoot) { $RepoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot) }

$wearList = @($WearVerdicts | ForEach-Object { ([string]$_) -split ',' } | ForEach-Object { $_.Trim() } | Where-Object { $_ })

if ($NoWear -and [string]::IsNullOrWhiteSpace($NoWearReason)) {
    Write-Host 'assert-sweep-verdicts: COULD NOT VERIFY (-NoWear needs -NoWearReason; an unexplained missing watch verdict is the silent drop this check exists to catch)' -ForegroundColor Red
    exit 2
}
if (-not $NoWear -and $wearList.Count -eq 0) {
    Write-Host 'assert-sweep-verdicts: COULD NOT VERIFY (no watch verdict given; pass -WearVerdicts, or -NoWear -NoWearReason <why> for a release with no watch build)' -ForegroundColor Red
    exit 2
}

try {
    $releaseRef = & git -C $RepoRoot for-each-ref --count=1 --sort=-creatordate `
        '--format=%(creatordate:unix) %(refname:short)' 'refs/tags/release/v*'
    if ($LASTEXITCODE -ne 0 -or $releaseRef -notmatch '^(\d+) (release/v\S+)$') {
        throw 'No readable release/v* tag.'
    }
    $releaseBoundary = [datetimeoffset]::FromUnixTimeSeconds([long]$Matches[1]).UtcDateTime
    $releaseTag = $Matches[2]
}
catch {
    Write-Host "assert-sweep-verdicts: COULD NOT VERIFY (previous release boundary: $($_.Exception.Message))" -ForegroundColor Red
    exit 2
}

function ConvertTo-Stamp {
    param($Value)
    if ($Value -is [datetime]) { return $Value }
    return [datetime]::Parse([string]$Value)
}

# The groups a scope's verdict judged. Held in the fingerprint's own groups file so the vocabulary
# has one home; a missing map is "could not verify", never "judged nothing" (which would pass every
# verdict whatever moved).
function Get-JudgedGroups {
    param([string]$Scope)
    $path = Join-Path $RepoRoot 'scripts\quality\release-scope-fingerprint.groups.json'
    if (-not (Test-FmsFileDoPath -LiteralPath $path)) { return $null }
    try {
        $groups = Get-FmsFileDoContent -LiteralPath $path -Raw -Encoding UTF8 | ConvertFrom-Json
        if ($groups.PSObject.Properties.Name -notcontains 'verdictGroups') { return $null }
        if ($groups.verdictGroups.PSObject.Properties.Name -notcontains $Scope) { return $null }
        $list = @($groups.verdictGroups.$Scope)
        if ($list.Count -eq 0) { return $null }
        return $list
    }
    catch {
        return $null
    }
}

# When did the judged groups last change, as the scope's fingerprint record saw it? `since` is the
# time a group's current hash was first recorded (S4498); the latest of the judged ones decides. A
# record from before S4498 has no `since`, and recordedAt then stands in for it - the old reading.
function Get-JudgedSince {
    param([string]$Scope)
    $name = if ($Scope -eq 'wear') { 'temp\RELEASE-FREEZE-FINGERPRINTS-WEAR.json' } else { 'temp\RELEASE-FREEZE-FINGERPRINTS.json' }
    $path = Join-Path $RepoRoot $name
    $fail = [pscustomobject]@{ Ok = $false; Path = $path; At = $null; Group = $null; Reason = "the scope's record $path is missing or unreadable" }
    if (-not (Test-FmsFileDoPath -LiteralPath $path)) { return $fail }
    $judged = Get-JudgedGroups -Scope $Scope
    if ($null -eq $judged) {
        $fail.Reason = "no verdictGroups entry for scope '$Scope' in scripts\quality\release-scope-fingerprint.groups.json"
        return $fail
    }
    try {
        $record = Get-FmsFileDoContent -LiteralPath $path -Raw -Encoding UTF8 | ConvertFrom-Json
        $recordedAt = ConvertTo-Stamp $record.recordedAt
        $latest = $null
        $latestGroup = $null
        foreach ($group in $judged) {
            if ($record.groups.PSObject.Properties.Name -notcontains $group) {
                $fail.Reason = "the scope's record $path carries no group '$group'"
                return $fail
            }
            $entry = $record.groups.$group
            $since = if ($entry.PSObject.Properties.Name -contains 'since') { ConvertTo-Stamp $entry.since } else { $recordedAt }
            if ($null -eq $latest -or $since -gt $latest) { $latest = $since; $latestGroup = $group }
        }
        return [pscustomobject]@{ Ok = $true; Path = $path; At = $latest; Group = $latestGroup; Reason = $null }
    }
    catch {
        return $fail
    }
}

$checks = @([pscustomobject]@{ Scope = 'phone'; Path = $PhoneVerdict })
if (-not $NoWear) { $checks += @($wearList | ForEach-Object { [pscustomobject]@{ Scope = 'wear'; Path = $_ } }) }

$worst = 0
foreach ($check in $checks) {
    $path = $check.Path
    if (-not (Test-FmsFileDoPath -LiteralPath $path -PathType Leaf)) {
        Write-Host ("  {0,-5} MISSING   {1}" -f $check.Scope, $path) -ForegroundColor Red
        $worst = [Math]::Max($worst, 2)
        continue
    }
    $file = Get-Item -LiteralPath $path
    $verdict = $null
    try {
        $verdict = Get-FmsFileDoContent -LiteralPath $path -Raw -Encoding UTF8 | ConvertFrom-Json
    }
    catch {
        $verdict = $null
    }
    if ($null -eq $verdict -or $verdict.PSObject.Properties.Name -notcontains 'pass') {
        Write-Host ("  {0,-5} UNREADABLE {1}" -f $check.Scope, $path) -ForegroundColor Red
        $worst = [Math]::Max($worst, 2)
        continue
    }
    $fingerprint = Get-JudgedSince -Scope $check.Scope
    if (-not $fingerprint.Ok) {
        Write-Host ("  {0,-5} NO-FINGERPRINT {1} - {2}" -f $check.Scope, $path, $fingerprint.Reason) -ForegroundColor Red
        $worst = [Math]::Max($worst, 2)
        continue
    }
    $written = $file.LastWriteTime.ToString('s')
    $blocked = ($verdict.PSObject.Properties.Name -contains 'blocked') -and [bool]$verdict.blocked
    # Source movement within a release is accepted only after the release boundary check.
    $result = if ($blocked) { 'BLOCKED' }
              elseif (-not [bool]$verdict.pass) { 'FAIL' }
              elseif ($file.LastWriteTimeUtc -lt $releaseBoundary) { 'PREVIOUS-RELEASE' }
              elseif ($file.LastWriteTime -lt $fingerprint.At) { 'STALE-ACCEPTED' }
              else { 'PASS' }
    $colour = switch ($result) { 'PASS' { 'Green' } 'STALE-ACCEPTED' { 'Yellow' } default { 'Red' } }
    $note = if ($result -eq 'STALE-ACCEPTED') {
        " - group $($fingerprint.Group) changed at $($fingerprint.At.ToString('s')), after the verdict; covered by the release build, fu and lint, not by a second sweep"
    } elseif ($result -eq 'PREVIOUS-RELEASE') {
        " - predates $releaseTag ($($releaseBoundary.ToString('u'))); run the sweep for the current release"
    } else { '' }
    Write-Host ("  {0,-5} {1,-14} {2}  written {3}{4}" -f $check.Scope, $result, $path, $written, $note) -ForegroundColor $colour
    if ($result -in 'BLOCKED', 'FAIL', 'PREVIOUS-RELEASE') { $worst = [Math]::Max($worst, 1) }
}
if ($NoWear) {
    Write-Host ("  wear  SKIPPED   -NoWear: {0}" -f $NoWearReason) -ForegroundColor Yellow
}

# 2 outranks 1: a verdict that could not be read says nothing, and "nothing" must not be ranked
# below a known failure that a fix could clear while the unread one stays unread.
switch ($worst) {
    0 { Write-Host 'assert-sweep-verdicts: PASS - every sweep verdict passed (a STALE-ACCEPTED line names a change made after its sweep).' -ForegroundColor Green }
    1 { Write-Host 'assert-sweep-verdicts: FAIL - a verdict failed, is blocked or belongs to a previous release.' -ForegroundColor Red }
    default { Write-Host 'assert-sweep-verdicts: COULD NOT VERIFY - a verdict or a fingerprint record is missing or unreadable.' -ForegroundColor Red }
}
exit $worst
