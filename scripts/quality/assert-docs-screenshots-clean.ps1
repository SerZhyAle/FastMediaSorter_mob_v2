#requires -Version 7.0
<#
.SYNOPSIS
    Assert published documentation PNG screenshots carry no debug-build marks (S4993).

.DESCRIPTION
    Quality gate backed by scripts/quality/docs_screenshots_clean.py (Pillow + Tesseract OCR).
    Detects bottom-right VersionOverlayManager stamps, -DEBUG version suffixes, the Settings
    "Debug logs and test tools" group, Chucker references, Wear top-edge -DEBUG labels, and the
    red debug launcher icon on Android App Info frames. Release-visible "Share Debug Logs" and
    "Save Debug Logs" buttons are explicitly excluded.

    Known already-published debug-marked PNGs live in
    scripts/quality/docs-screenshots-debug-marks-baseline.txt (down-only set baseline until
    Phase 02 recaptures them from standardRelease).

.PARAMETER Files
    Comma-separated repository-relative or absolute PNG paths to scan. When omitted, scans every
    PNG under documentation/assets/images/.

.PARAMETER RepoRoot
    Repository root path. Defaults to the repository containing this script.

.PARAMETER BaselinePath
    Shrink-only set baseline path. Defaults to
    scripts/quality/docs-screenshots-debug-marks-baseline.txt.

.PARAMETER IgnoreBaseline
    Ignore the baseline file and fail on any detected debug mark (used by capture-docs-screenshots.ps1
    and direct verification).

.PARAMETER CheckStale
    Exit 3 if any checked baselined PNG is now clean (has no detected debug marks).

.PARAMETER Quiet
    Suppress the PASS summary line.

.PARAMETER Gate
    Fail-closed switch accepted for consistency with other quality gates (this gate already fails
    with exit 1 on unbaselined findings).

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-docs-screenshots-clean.ps1 -Files "documentation/assets/images/getting-started/main-screen-resource-list.png"

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-docs-screenshots-clean.ps1 -Gate

.NOTES
    Exit codes:
      0 - no unbaselined debug marks found (or no matching PNG files in -Files)
      1 - one or more unbaselined PNGs contain debug-build marks
      2 - could not verify (missing python, Pillow, tesseract, baseline, or target path)
      3 - -CheckStale was passed and one or more checked baselined PNGs are now clean
#>
[CmdletBinding()]
param (
    [string[]]$Files,
    [string]$RepoRoot = '',
    [string]$BaselinePath = '',
    [switch]$IgnoreBaseline,
    [switch]$CheckStale,
    [switch]$Quiet,
    [switch]$Gate
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot 'lib/check-subject.ps1')
. (Join-Path $PSScriptRoot 'lib/changed-files.ps1')

if ([string]::IsNullOrWhiteSpace($RepoRoot)) {
    $RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
} else {
    if (-not (Test-Path -LiteralPath $RepoRoot -PathType Container)) {
        Write-Error "assert-docs-screenshots-clean: COULD NOT VERIFY - RepoRoot not found: $RepoRoot" -ErrorAction Continue
        exit 2
    }
    $RepoRoot = (Resolve-Path -LiteralPath $RepoRoot).Path
}
$RepoRoot = $RepoRoot.TrimEnd('\', '/')

if ([string]::IsNullOrWhiteSpace($BaselinePath)) {
    $BaselinePath = Join-Path $RepoRoot 'scripts/quality/docs-screenshots-debug-marks-baseline.txt'
}

$detector = Join-Path $PSScriptRoot 'docs_screenshots_clean.py'
if (-not (Test-Path -LiteralPath $detector -PathType Leaf)) {
    Write-Error "assert-docs-screenshots-clean: COULD NOT VERIFY - detector missing: $detector" -ErrorAction Continue
    exit 2
}

$pythonCmd = Get-Command python -ErrorAction SilentlyContinue
if (-not $pythonCmd) {
    Write-Error 'assert-docs-screenshots-clean: COULD NOT VERIFY - python not found on PATH' -ErrorAction Continue
    exit 2
}

$explicitFiles = [System.Collections.Generic.List[string]]::new()
$hasFilesArg = ($null -ne $Files -and @($Files).Count -gt 0)
if ($hasFilesArg) {
    foreach ($entry in $Files) {
        foreach ($part in ([string]$entry -split ',')) {
            $trimmed = $part.Trim()
            if ([string]::IsNullOrWhiteSpace($trimmed)) { continue }
            $resolvedCandidate = if ([System.IO.Path]::IsPathRooted($trimmed)) {
                $trimmed
            } else {
                Join-Path $RepoRoot $trimmed
            }
            if (-not (Test-Path -LiteralPath $resolvedCandidate -PathType Leaf)) { continue }
            if ($resolvedCandidate -notmatch '\.png$') { continue }
            $norm = (Resolve-Path -LiteralPath $resolvedCandidate).Path
            $rel = [System.IO.Path]::GetRelativePath($RepoRoot, $norm) -replace '\\', '/'
            if (-not $IgnoreBaseline -and $rel -notmatch '^documentation/assets/images/.*\.png$') { continue }
            if (-not $explicitFiles.Contains($norm)) { $explicitFiles.Add($norm) }
        }
    }
    Write-CheckSubject ([ordered]@{ scope = 'docs-screenshots-clean'; mode = $(if ($IgnoreBaseline) { 'strict' } else { 'baselined' }); files = ($explicitFiles.Count) })
    if ($explicitFiles.Count -eq 0) {
        Write-EmptySetPass -GateName 'assert-docs-screenshots-clean'
        exit 0
    }
} else {
    $imagesDir = Join-Path $RepoRoot 'documentation/assets/images'
    if (-not (Test-Path -LiteralPath $imagesDir -PathType Container)) {
        Write-Error "assert-docs-screenshots-clean: COULD NOT VERIFY - directory missing: $imagesDir" -ErrorAction Continue
        exit 2
    }
    Write-CheckSubject ([ordered]@{ scope = 'docs-screenshots-clean'; mode = $(if ($IgnoreBaseline) { 'strict' } else { 'baselined' }); files = 'documentation/assets/images/**/*.png' })
}

$baselineSet = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
if (-not $IgnoreBaseline) {
    if (-not (Test-Path -LiteralPath $BaselinePath -PathType Leaf)) {
        Write-Error "assert-docs-screenshots-clean: COULD NOT VERIFY - baseline missing: $BaselinePath" -ErrorAction Continue
        exit 2
    }
    foreach ($line in (Get-Content -LiteralPath $BaselinePath -Encoding UTF8)) {
        $t = $line.Trim()
        if (-not $t -or $t.StartsWith('#')) { continue }
        [void]$baselineSet.Add(($t -replace '\\', '/'))
    }
}

$pyArgs = @($detector, '--root', $RepoRoot, '--json')
if ($hasFilesArg) {
    $pyArgs += '--files'
    $pyArgs += $explicitFiles
} else {
    $pyArgs += @('--dir', 'documentation/assets/images')
}

$rawOut = & $pythonCmd.Source @pyArgs 2>&1
$pyExit = $LASTEXITCODE
if ($pyExit -ne 0) {
    $errText = ($rawOut | Out-String).Trim()
    Write-Error "assert-docs-screenshots-clean: COULD NOT VERIFY - detector exited ${pyExit}: $errText" -ErrorAction Continue
    exit 2
}

$jsonText = ($rawOut | Where-Object { $_ -is [string] -and $_.TrimStart().StartsWith('[') } | Select-Object -Last 1)
if ([string]::IsNullOrWhiteSpace($jsonText)) {
    $jsonText = ($rawOut | Out-String).Trim()
}
try {
    $findings = @($jsonText | ConvertFrom-Json)
} catch {
    Write-Error "assert-docs-screenshots-clean: COULD NOT VERIFY - invalid detector JSON: $($_.Exception.Message)" -ErrorAction Continue
    exit 2
}

$dirtyMap = @{}
foreach ($item in $findings) {
    $key = ([string]$item.file) -replace '\\', '/'
    $dirtyMap[$key] = @($item.reasons)
}

$unbaselined = [System.Collections.Generic.List[object]]::new()
foreach ($key in ($dirtyMap.Keys | Sort-Object)) {
    if ($IgnoreBaseline -or -not $baselineSet.Contains($key)) {
        $unbaselined.Add([pscustomobject]@{ File = $key; Reasons = $dirtyMap[$key] })
    }
}

if ($unbaselined.Count -gt 0) {
    $lines = $unbaselined | ForEach-Object { "  - $($_.File): $($_.Reasons -join '; ')" }
    Write-Error ("assert-docs-screenshots-clean: FAIL - $($unbaselined.Count) screenshot(s) carry debug-build marks (recapture from standardRelease):`n" + ($lines -join "`n")) -ErrorAction Continue
    exit 1
}

if ($CheckStale -and -not $IgnoreBaseline) {
    $checkedRelSet = if ($hasFilesArg) {
        @($explicitFiles | ForEach-Object { ([System.IO.Path]::GetRelativePath($RepoRoot, $_)) -replace '\\', '/' })
    } else {
        @($baselineSet)
    }
    $stale = @($checkedRelSet | Where-Object { $baselineSet.Contains($_) -and -not $dirtyMap.ContainsKey($_) } | Sort-Object)
    if ($stale.Count -gt 0) {
        Write-Host ("assert-docs-screenshots-clean: PASS WITH ADVISORIES - STALE BASELINE - $($stale.Count) clean file(s) can be removed from baseline:`n  - " + ($stale -join "`n  - ")) -ForegroundColor Yellow
        exit 3
    }
}

if (-not $Quiet) {
    $baselinedCount = $dirtyMap.Count
    Write-Host "assert-docs-screenshots-clean: PASS (0 unbaselined; $baselinedCount baselined)" -ForegroundColor Green
}
exit 0
