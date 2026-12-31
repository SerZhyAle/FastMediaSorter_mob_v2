#requires -Version 7.0
<#
.SYNOPSIS
    S1825: detect orphaned compiled resource artifacts (.flat) in merged_res.

.DESCRIPTION
    Incremental resource merging in AGP updates changed files but does not delete
    compiled .flat intermediate artifacts in build/intermediates/merged_res/ when
    a source resource file is deleted from src/*/res. This gate inspects .flat
    files in <module>/build/intermediates/merged_res/, maps each non-excluded
    artifact back to source resource directories (src/*/res or build/generated/res),
    and flags orphaned artifacts whose source files no longer exist.

    Exclusions (legitimate generated artifacts without direct source files):
      - values-*/*.arsc.flat (binary value aggregates compiled by AAPT2)
      - mipmap-anydpi*/ic_launcher*.flat (generated adaptive launcher icons)

    Exit codes (S1070):
      0 - clean (or audit mode).
      1 - substantive failure: at least one orphaned .flat artifact exists (-Gate only).
      2 - gate execution error (e.g. invalid module path).

.PARAMETER Gate
    Fail-closed: exit 1 if any orphaned .flat artifact is found.

.PARAMETER Quiet
    Suppress per-finding output; print only summary.

.PARAMETER Module
    Module to inspect ('app_v2' by default, or 'wear').

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-orphaned-merged-resources.ps1
    pwsh -NoProfile -File scripts/quality/assert-orphaned-merged-resources.ps1 -Gate
    pwsh -NoProfile -File scripts/quality/assert-orphaned-merged-resources.ps1 -Gate -Module wear
#>
[CmdletBinding()]
param(
    [switch]$Gate,
    [switch]$Quiet,
    [ValidateSet('app_v2', 'wear')]
    [string]$Module = 'app_v2'
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

$repoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$moduleDir = Join-Path $repoRoot $Module

if (-not (Test-FmsFileDoPath -LiteralPath $moduleDir)) {
    Write-Error "assert-orphaned-merged-resources: module directory not found at $moduleDir" -ErrorAction Continue
    Write-Host "assert-orphaned-merged-resources: COULD NOT VERIFY (module directory not found at $moduleDir)"
    exit 2
}

$mergedResDir = Join-Path $moduleDir 'build/intermediates/merged_res'
if (-not (Test-FmsFileDoPath -LiteralPath $mergedResDir)) {
    if (-not $Quiet) {
        Write-Host "assert-orphaned-merged-resources: merged_res directory does not exist ($mergedResDir). Nothing to check." -ForegroundColor Gray
    }
    Write-Host "expected: 0 orphaned merged resource artifacts | actual: 0" -ForegroundColor Green
    Write-Host 'assert-orphaned-merged-resources: PASS (no merged_res directory; 0 orphaned)'
    exit 0
}

# Collect source resource directories under <module>/src/*/res and <module>/build/generated
$srcDir = Join-Path $moduleDir 'src'
$sourceResDirs = [System.Collections.Generic.List[string]]::new()

if (Test-FmsFileDoPath -LiteralPath $srcDir) {
    foreach ($rd in Get-FmsFileDoChildItem -Path $srcDir -Recurse -Directory -Filter 'res' -ErrorAction SilentlyContinue) {
        $sourceResDirs.Add($rd.FullName)
    }
}

$genDir = Join-Path $moduleDir 'build/generated'
if (Test-FmsFileDoPath -LiteralPath $genDir) {
    foreach ($rd in Get-FmsFileDoChildItem -Path $genDir -Recurse -Directory -Filter 'res' -ErrorAction SilentlyContinue) {
        $sourceResDirs.Add($rd.FullName)
        # A task's own output is a resource root of its own: generated/res/<task>/xml/<file>.
        foreach ($taskRoot in Get-FmsFileDoChildItem -LiteralPath $rd.FullName -Directory -ErrorAction SilentlyContinue) {
            $sourceResDirs.Add($taskRoot.FullName)
        }
    }
}

$flatFiles = Get-FmsFileDoChildItem -Path $mergedResDir -Filter '*.flat' -Recurse -ErrorAction SilentlyContinue -File

if ($null -eq $flatFiles -or $flatFiles.Count -eq 0) {
    if (-not $Quiet) {
        Write-Host "assert-orphaned-merged-resources: no .flat files found in $mergedResDir." -ForegroundColor Gray
    }
    Write-Host "expected: 0 orphaned merged resource artifacts | actual: 0" -ForegroundColor Green
    Write-Host 'assert-orphaned-merged-resources: PASS (no .flat files; 0 orphaned)'
    exit 0
}

$orphans = [System.Collections.Generic.List[PSCustomObject]]::new()

foreach ($f in $flatFiles) {
    $filename = $f.Name
    # Exclusion 1: AAPT2 binary value aggregates (*.arsc.flat)
    if ($filename -like '*.arsc.flat') { continue }

    $nameWithoutExt = $filename.Substring(0, $filename.Length - 5) # remove .flat
    $firstIdx = $nameWithoutExt.IndexOf('_')
    if ($firstIdx -lt 0) { continue }

    $folder = $nameWithoutExt.Substring(0, $firstIdx)
    $realFile = $nameWithoutExt.Substring($firstIdx + 1)

    # Exclusion 2: Generated adaptive launcher icons (mipmap-anydpi*/ic_launcher*)
    if ($folder -match '^mipmap-anydpi' -and $realFile -match '^ic_launcher') { continue }

    # Candidate folder names:
    # 1. $folder (exact)
    # 2. $folder with trailing -v\d+ removed (e.g. layout-w600dp-v13 -> layout-w600dp)
    $candidates = [System.Collections.Generic.List[string]]::new()
    $candidates.Add($folder)
    if ($folder -match '-v\d+$') {
        $stripped = $folder -replace '-v\d+$', ''
        if ($stripped.Length -gt 0 -and -not $candidates.Contains($stripped)) {
            $candidates.Add($stripped)
        }
    }

    $found = $false
    foreach ($cand in $candidates) {
        foreach ($rd in $sourceResDirs) {
            $testPath = Join-Path $rd (Join-Path $cand $realFile)
            if (Test-FmsFileDoPath -LiteralPath $testPath) {
                $found = $true
                break
            }
        }
        if ($found) { break }
    }

    if (-not $found) {
        # Derive variant name relative to mergedResDir
        $relPath = [System.IO.Path]::GetRelativePath($mergedResDir, $f.FullName)
        $variant = $relPath.Split([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar)[0]
        $orphans.Add([PSCustomObject]@{
            FlatFile = $filename
            Variant  = $variant
            Folder   = $folder
            File     = $realFile
            FullPath = $f.FullName
        })
    }
}

if ($orphans.Count -gt 0) {
    if (-not $Quiet) {
        Write-Host "assert-orphaned-merged-resources: found $($orphans.Count) orphaned merged resource artifact(s):" -ForegroundColor Red
        foreach ($o in $orphans) {
            Write-Host "  [$($o.Variant)] $($o.FlatFile) (Folder: $($o.Folder), File: $($o.File))" -ForegroundColor Yellow
        }
    }
    Write-Host "fix: pwsh -NoProfile -File scripts/quality/assert-no-orphan-merged-resources.ps1 -Module $Module -Fix (drops the artifacts and the variant's incremental merge state; the next build of that variant re-merges)" -ForegroundColor Yellow
    Write-Host "expected: 0 orphaned merged resource artifacts | actual: $($orphans.Count)" -ForegroundColor Red
    if ($Gate) {
        Write-Host "assert-orphaned-merged-resources: FAIL ($($orphans.Count) orphaned merged resource artifact(s))"
        exit 1
    }
    Write-Host "assert-orphaned-merged-resources: PASS (report mode, -Gate not set; $($orphans.Count) orphaned artifact(s) listed above)"
    exit 0
}

if (-not $Quiet) {
    Write-Host "assert-orphaned-merged-resources: verified $($flatFiles.Count) .flat artifacts - 0 orphaned." -ForegroundColor Green
}
Write-Host "expected: 0 orphaned merged resource artifacts | actual: 0" -ForegroundColor Green
Write-Host 'assert-orphaned-merged-resources: PASS (0 orphaned)'
exit 0
