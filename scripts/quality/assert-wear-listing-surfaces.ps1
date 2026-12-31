#requires -Version 7.0
<#
.SYNOPSIS
    Release gate: every Play listing language names each Wear OS surface the watch bundle declares (S5472).

.DESCRIPTION
    Runs the canon's tools/check-wear-listing-surfaces.ps1 against this repository (contract GOOGLE-PLAY rule 32,
    section 4 rung 2). Release scope (Rule 33): the listing reaches a reader only when the owner publishes it, its
    subject is the whole listing tree against the whole watch manifest, and each finding names its own locale and
    surface.

    Exit codes:
      0 - every listing language matches the declared surfaces.
      1 - a surface is missing from, or over-claimed by, a listing language.
      2 - could not verify: the canon checker was not found, or it could not read its inputs.
#>
[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path }

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
. (Join-Path $repoRoot 'scripts/utils/project-paths.ps1')
. (Join-Path $PSScriptRoot 'lib/check-subject.ps1')

$checker = Join-Path (Get-CanonRoot) 'tools/check-wear-listing-surfaces.ps1'
Write-CheckSubject -Axes ([ordered]@{ root = $repoRoot; checker = $checker })
if (-not (Test-FmsFileDoPath -LiteralPath $checker)) {
    Write-Host "assert-wear-listing-surfaces: COULD NOT VERIFY - missing $checker (set SZA_CANON_ROOT)" -ForegroundColor Yellow
    exit 2
}

& pwsh -NoProfile -File $checker -RepoRoot $repoRoot
$code = $LASTEXITCODE
if ($code -eq 0) {
    Write-Host 'assert-wear-listing-surfaces: PASS - every listing language matches the declared surfaces' -ForegroundColor Green
    exit 0
}
if ($code -eq 1) {
    Write-Host 'assert-wear-listing-surfaces: FAIL - a listing language misses or over-claims a declared surface' -ForegroundColor Red
    exit 1
}
Write-Host "assert-wear-listing-surfaces: COULD NOT VERIFY - the canon checker exited $code" -ForegroundColor Yellow
exit 2
