#!/usr/bin/env pwsh
<#
.SYNOPSIS
    Delete one image type from the Play store listing - a one-way write, gated by -Confirm and -Go.

.DESCRIPTION
    Wraps scripts/release/clear-play-listing-images.py in the project virtual environment. Written
    for the phone-only submission of 2026-09-02, whose listing still carried Wear OS screenshots
    uploaded in an earlier window by publish-play-listing.ps1.

    Read this before using it: deleting the images does NOT remove the pending row from Publishing
    overview. The row becomes a deletion instead of an upload and the batch keeps its size, because
    the Play Developer API has no discard operation at all. Use this when the material must go, not
    to shorten a pending-changes list.

    Reversible: the sources stay under play/listing/<locale>/images/, so publish-play-listing.ps1
    puts them back when the watch is submitted on its own.

.PARAMETER ImageType
    Play image type, e.g. wearScreenshots.

.PARAMETER Locales
    Comma-separated BCP-47 tags. Omit to act on every locale the listing carries.

.PARAMETER Confirm
    Required for the write. Without it the run is a dry run that reports what it would delete.

.PARAMETER Go
    Required with -Confirm. A ticket id (its spec under PLAN/) or a release plan file that carries
    the owner's go line for this application and target. The dry run prints the line to record.

.EXAMPLE
    pwsh -NoProfile -File scripts/release/clear-play-listing-images.ps1 -ImageType wearScreenshots

.EXAMPLE
    pwsh -NoProfile -File scripts/release/clear-play-listing-images.ps1 -ImageType wearScreenshots -Confirm -Preflight <approved JSON> -Go <Sxxxx>

.NOTES
    Manual tool: a one-way recovery lever run by hand against a live Play listing, never from a
    pipeline. No runner may reference it - a release flow that deleted listing images on its own is
    exactly the automation this script exists to undo.

    Exit codes:
      0 - the images were deleted (or, without -Confirm, the dry run reported what it would delete)
      2 - could not verify: no virtual environment, no service-account key, the API call failed,
          or a write without the owner's recorded go (-Go)
      3 - nothing to do: no image of that type exists in any requested locale
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string] $ImageType,
    [string] $Locales = '',
    [switch] $Confirm,
    [string] $Package = 'com.sza.fastmediasorter',
    [string] $Preflight,
    [string] $Go
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path }

$ErrorActionPreference = 'Stop'

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
. (Join-Path $repoRoot 'scripts/utils/ticket-id-grammar.ps1')
$venvPython = Join-Path $repoRoot '.venv\Scripts\python.exe'
$pyScript = Join-Path $PSScriptRoot 'clear-play-listing-images.py'

if (-not (Test-FmsFileDoPath -LiteralPath $venvPython)) {
    Write-Error "clear-play-listing-images: virtual environment not found at $venvPython." -ErrorAction Continue
    exit 2
}
if (-not (Test-FmsFileDoPath -LiteralPath $pyScript)) {
    Write-Error "clear-play-listing-images: worker not found at $pyScript." -ErrorAction Continue
    exit 2
}

$pyArgs = @($pyScript, '--image-type', $ImageType, '--package', $Package)
if ($Locales) { $pyArgs += @('--locales', $Locales) }
if ($Preflight) { $pyArgs += @('--preflight', (Resolve-Path -LiteralPath $Preflight).Path) }
if ($Go) {
    # A plan file path is relative to the caller; the run below changes directory.
    if (-not (Test-TicketId -Id $Go -RepoRoot $repoRoot)) { $Go = [IO.Path]::GetFullPath($Go, (Get-Location).ProviderPath) }
    $pyArgs += @('--go', $Go)
}
if (-not $Confirm) {
    $pyArgs += '--dry-run'
    Write-Host "clear-play-listing-images: DRY RUN - pass -Confirm to actually delete '$ImageType'." -ForegroundColor Yellow
}

Push-Location $repoRoot
try {
    & $venvPython @pyArgs
    $pyExit = $LASTEXITCODE
    if ($pyExit -eq 0) { exit 0 }
    Write-Host "clear-play-listing-images: the worker exited $pyExit." -ForegroundColor Yellow
    # CHECK-VERDICT 2.15: 3 is the worker's "nothing to do"; every other non-zero code, an uncaught
    # Python 1 included, means nothing was verified.
    if ($pyExit -eq 3) { exit 3 }
    exit 2
}
finally {
    Pop-Location
}
