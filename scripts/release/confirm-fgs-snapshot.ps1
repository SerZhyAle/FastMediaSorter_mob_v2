#requires -Version 7.0
<#
.SYNOPSIS
    Promote a release's pending foreground-service type snapshot to the confirmed baseline
    once Google Play production carries that versionCode (S4499).

.DESCRIPTION
    retain-deobfuscation.ps1 writes <ArchiveRoot>/<versionCode>/fgs-types.pending.json when a
    standard bundle is built, before Play has accepted it. assert-fgs-types-vs-previous.ps1 takes
    its baseline from fgs-types.json only, so a bundle Play refused (release 47: HTTP 403 over
    dataSync) never becomes "the previous release". This script is the single step that turns a
    pending snapshot into fgs-types.json.

    publish-play-release.ps1 calls it after a production commit that is not held. Run it by hand
    when the release reached production some other way, or after the held changes were sent for
    review in the Console.

    A confirmed fgs-types.json that already exists for the versionCode wins: the pending file is
    removed and nothing else changes.

    The same run promotes the versionCode's required-features.pending.txt (S4937, the baseline of
    assert-required-features-vs-previous.ps1) to required-features.txt, under the same
    confirmed-wins rule. It happens whatever the FGS verdict is and does not change the exit code.

    -Artifact wear or watchface (S4952) confirms that watch artifact alone: its
    required-features.<artifact>.pending.txt becomes required-features.<artifact>.txt, no FGS
    snapshot is read, and the exit code answers for that snapshot. The two share a versionCode and
    are published as separate commits, so one is never confirmed on the other's behalf.

    -Artifact legacy confirms the Android 7 bundle of the phone listing: the same two snapshots under
    its own names (fgs-types.legacy.json, required-features.legacy.txt) and its own versionCode.

.PARAMETER VersionCode
    The versionCode Play production now carries; the archive key of the snapshot.

.PARAMETER Artifact
    The committed artifact: phone (default), legacy, wear or watchface.

.PARAMETER ArchiveRoot
    The deobfuscation archive root that holds <versionCode>/fgs-types.pending.json. Default: the
    resolved Deobfuscation artifact sink - the root retain-deobfuscation.ps1 writes to.

.PARAMETER Help
    Print this help and exit 0.

.EXAMPLE
    pwsh -NoProfile -File scripts/release/confirm-fgs-snapshot.ps1 -VersionCode 261030100

.EXAMPLE
    pwsh -NoProfile -File scripts/release/confirm-fgs-snapshot.ps1 -VersionCode 261030107 -Artifact wear

.NOTES
    Exit codes (CLAUDE.md Rule 7):
      0 - the snapshot is confirmed: promoted now, or already confirmed (phone: fgs-types.json;
          wear and watchface: that artifact's required-features file).
      1 - there is no snapshot of that versionCode, pending or confirmed: nothing to confirm.
      2 - could not verify: the archive root is unreachable, or the pending FGS file is unreadable,
          has no types, or names another versionCode.
#>
[CmdletBinding()]
param(
    [long] $VersionCode,
    [ValidateSet('phone', 'legacy', 'wear', 'watchface')] [string] $Artifact = 'phone',
    [string] $ArchiveRoot,
    [switch] $Help
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } } }

if ($Help) {
    Get-Help -Full $MyInvocation.MyCommand.Path
    exit 0
}

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

if ($VersionCode -le 0) {
    Write-Host 'confirm-fgs-snapshot: COULD NOT VERIFY (-VersionCode is required)' -ForegroundColor Red
    exit 2
}

if (-not $ArchiveRoot) {
    . (Join-Path $PSScriptRoot '../utils/project-paths.ps1')
    $ArchiveRoot = Get-ArtifactSink -Kind Deobfuscation -Quiet
}
if (-not $ArchiveRoot -or -not (Test-FmsFileDoPath -LiteralPath $ArchiveRoot -PathType Container)) {
    Write-Host "confirm-fgs-snapshot: COULD NOT VERIFY (archive root not found: $ArchiveRoot)" -ForegroundColor Red
    exit 2
}

$releaseDir = Join-Path $ArchiveRoot "$VersionCode"

$snapshotStem = if ($Artifact -eq 'phone') { 'required-features' } else { "required-features.$($Artifact.ToLowerInvariant())" }
$featuresPending = Join-Path $releaseDir "$snapshotStem.pending.txt"
$featuresConfirmed = Join-Path $releaseDir "$snapshotStem.txt"
if (Test-FmsFileDoPath -LiteralPath $featuresPending -PathType Leaf) {
    if (Test-FmsFileDoPath -LiteralPath $featuresConfirmed -PathType Leaf) {
        Remove-FmsFileDoItem -Path $featuresPending -Permanent
    }
    else {
        Move-FmsFileDoItem -Source $featuresPending -Destination $featuresConfirmed -Replace -Permanent
        Write-Host "confirm-fgs-snapshot: required-features snapshot confirmed -> $featuresConfirmed" -ForegroundColor Green
    }
}

if ($Artifact -in 'wear', 'watchface') {
    if (Test-FmsFileDoPath -LiteralPath $featuresConfirmed -PathType Leaf) {
        Write-Host "confirm-fgs-snapshot: PASS (versionCode $VersionCode $Artifact confirmed: $featuresConfirmed)" -ForegroundColor Green
        exit 0
    }
    Write-Host "confirm-fgs-snapshot: FAIL (no $Artifact required-features snapshot for versionCode $VersionCode under $ArchiveRoot - run assert-required-features-vs-previous.ps1 -Artifact $Artifact -SnapshotTo from the shipped bundle)" -ForegroundColor Red
    exit 1
}

$fgsStem = if ($Artifact -eq 'legacy') { 'fgs-types.legacy' } else { 'fgs-types' }
$pendingPath = Join-Path $releaseDir "$fgsStem.pending.json"
$confirmedPath = Join-Path $releaseDir "$fgsStem.json"
$hasPending = Test-FmsFileDoPath -LiteralPath $pendingPath -PathType Leaf
$hasConfirmed = Test-FmsFileDoPath -LiteralPath $confirmedPath -PathType Leaf

if ($hasConfirmed) {
    if ($hasPending) { Remove-FmsFileDoItem -Path $pendingPath -Permanent }
    Write-Host "confirm-fgs-snapshot: PASS (versionCode $VersionCode already confirmed: $confirmedPath)" -ForegroundColor Green
    exit 0
}
if (-not $hasPending) {
    Write-Host "confirm-fgs-snapshot: FAIL (no fgs-types snapshot for versionCode $VersionCode under $ArchiveRoot - the bundle was built without retention, or retention could not read its merged manifest)" -ForegroundColor Red
    exit 1
}

$snap = $null
try { $snap = (Read-FmsFileDoText ($pendingPath)) | ConvertFrom-Json } catch { $snap = $null }
if (-not $snap -or $snap.PSObject.Properties.Name -notcontains 'types' -or $snap.PSObject.Properties.Name -notcontains 'versionCode') {
    Write-Host "confirm-fgs-snapshot: COULD NOT VERIFY (pending snapshot unreadable or has no types/versionCode: $pendingPath)" -ForegroundColor Red
    exit 2
}
if ([long]$snap.versionCode -ne $VersionCode) {
    Write-Host "confirm-fgs-snapshot: COULD NOT VERIFY (pending snapshot names versionCode $($snap.versionCode), expected ${VersionCode}: $pendingPath)" -ForegroundColor Red
    exit 2
}

Move-FmsFileDoItem -Source $pendingPath -Destination $confirmedPath -Replace -Permanent
$typeList = if (@($snap.types).Count -gt 0) { @($snap.types) -join ', ' } else { '(none)' }
Write-Host "confirm-fgs-snapshot: PASS (versionCode $VersionCode confirmed; types: $typeList -> $confirmedPath)" -ForegroundColor Green
exit 0
