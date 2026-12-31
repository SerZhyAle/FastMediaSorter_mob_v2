#requires -Version 7.0
<#
.SYNOPSIS
    Restores and verifies pinned com.sza.core:core-diagnostics Maven artifacts (ANDROID-CORE-ENGINE rule 18).

.DESCRIPTION
    Verifies SHA-256 digests listed in gradle/core-diagnostics.sha256 against files under
    gradle/maven-repo (or restores missing files from -SourceDir after verifying both source and
    copied digests). Refuses malformed pin lines, path traversal, missing files, and mismatched
    hashes so a clean clone or build never consumes an unpinned or tampered artifact.

.PARAMETER SourceDir
    Source Maven repository directory when copying missing artifacts. Defaults to
    $env:SZA_ANDROID_CORE_MAVEN_DIR or ../sza-android-core/maven-repo relative to the repo root.

.PARAMETER DestDir
    Destination checkout-local Maven directory. Defaults to <repo>/gradle/maven-repo.

.PARAMETER PinFile
    SHA-256 pin manifest path. Defaults to <repo>/gradle/core-diagnostics.sha256.

.PARAMETER VerifyOnly
    Verify existing destination artifacts without copying from -SourceDir.

.EXAMPLE
    pwsh -NoProfile -File scripts/utils/restore-sza-core-diagnostics.ps1 -VerifyOnly

.EXAMPLE
    pwsh -NoProfile -File scripts/utils/restore-sza-core-diagnostics.ps1 -SourceDir ../sza-android-core/maven-repo

Exit codes (CHECK-VERDICT):
  0  all pinned artifacts verified (and restored when missing)
  1  missing artifact, SHA-256 mismatch, or tampered existing destination file
  2  invalid arguments, unreadable/malformed pin file, path traversal, or zero pin entries
#>
[CmdletBinding(PositionalBinding = $false)]
param(
    [string] $SourceDir = '',
    [string] $DestDir = '',
    [string] $PinFile = '',
    [switch] $VerifyOnly
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

function Exit-WithVerdict {
    param([int] $Code, [string] $Status, [string] $Message)
    if ($Code -ne 0) {
        Write-Error "restore-sza-core-diagnostics: $Status - $Message" -ErrorAction Continue
    }
    Write-Output "restore-sza-core-diagnostics: $Status ($Message)"
    exit $Code
}

function Get-FileSha256Lower {
    param([string] $Path)
    $sha = [Security.Cryptography.SHA256]::Create()
    try {
        $stream = [IO.File]::Open($Path, [IO.FileMode]::Open, [IO.FileAccess]::Read, [IO.FileShare]::Read)
        try {
            $bytes = $sha.ComputeHash($stream)
            return ([BitConverter]::ToString($bytes) -replace '-', '').ToLowerInvariant()
        } finally {
            $stream.Dispose()
        }
    } finally {
        $sha.Dispose()
    }
}

function Resolve-SafeChildPath {
    param([string] $RootFull, [string] $RelPath)
    if ([string]::IsNullOrWhiteSpace($RelPath) -or $RelPath.Contains('\') -or [IO.Path]::IsPathRooted($RelPath)) {
        Exit-WithVerdict -Code 2 -Status 'COULD NOT VERIFY' -Message "pin path must be relative with forward slashes: '$RelPath'"
    }
    foreach ($seg in $RelPath.Split('/')) {
        if ($seg -eq '' -or $seg -eq '.' -or $seg -eq '..') {
            Exit-WithVerdict -Code 2 -Status 'COULD NOT VERIFY' -Message "pin path contains unsafe segment: '$RelPath'"
        }
    }
    $combined = [IO.Path]::GetFullPath((Join-Path $RootFull ($RelPath -replace '/', [IO.Path]::DirectorySeparatorChar)))
    $prefix = if ($RootFull.EndsWith([IO.Path]::DirectorySeparatorChar)) { $RootFull } else { $RootFull + [IO.Path]::DirectorySeparatorChar }
    $cmp = if ([OperatingSystem]::IsWindows()) { [StringComparison]::OrdinalIgnoreCase } else { [StringComparison]::Ordinal }
    if (-not $combined.StartsWith($prefix, $cmp)) {
        Exit-WithVerdict -Code 2 -Status 'COULD NOT VERIFY' -Message "pin path escapes root '$RootFull': '$RelPath'"
    }
    return $combined
}

$repoRoot = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../..'))
if ([string]::IsNullOrWhiteSpace($PinFile)) {
    $PinFile = Join-Path $repoRoot 'gradle/core-diagnostics.sha256'
}
$pinFull = [IO.Path]::GetFullPath($PinFile)
if (-not (Test-Path -LiteralPath $pinFull -PathType Leaf)) {
    Exit-WithVerdict -Code 2 -Status 'COULD NOT VERIFY' -Message "missing pin file: $pinFull"
}

if ([string]::IsNullOrWhiteSpace($DestDir)) {
    $DestDir = Join-Path $repoRoot 'gradle/maven-repo'
}
$destFull = [IO.Path]::GetFullPath($DestDir)

if (-not $VerifyOnly) {
    if ([string]::IsNullOrWhiteSpace($SourceDir)) {
        if (-not [string]::IsNullOrWhiteSpace($env:SZA_ANDROID_CORE_MAVEN_DIR)) {
            $SourceDir = $env:SZA_ANDROID_CORE_MAVEN_DIR
        } else {
            $SourceDir = Join-Path (Split-Path -Parent $repoRoot) 'sza-android-core/maven-repo'
        }
    }
    $sourceFull = [IO.Path]::GetFullPath($SourceDir)
    if (-not (Test-Path -LiteralPath $sourceFull -PathType Container)) {
        Exit-WithVerdict -Code 1 -Status 'FAIL' -Message "source Maven directory not found: $sourceFull"
    }
} else {
    $sourceFull = $destFull
}

$pinEntries = [Collections.Generic.List[object]]::new()
foreach ($rawLine in [IO.File]::ReadLines($pinFull, [Text.Encoding]::UTF8)) {
    $line = $rawLine.Trim()
    if ([string]::IsNullOrEmpty($line) -or $line.StartsWith('#')) { continue }
    $parts = $line -split '\s+', 2
    if ($parts.Count -ne 2 -or $parts[0] -cnotmatch '^[0-9a-fA-F]{64}$') {
        Exit-WithVerdict -Code 2 -Status 'COULD NOT VERIFY' -Message "malformed line in '$pinFull': $line"
    }
    $pinEntries.Add([pscustomobject]@{
        Sha256 = $parts[0].ToLowerInvariant()
        RelPath = $parts[1].Trim()
    })
}

if ($pinEntries.Count -eq 0) {
    Exit-WithVerdict -Code 2 -Status 'COULD NOT VERIFY' -Message "pin file is empty: $pinFull"
}

$verified = 0
$copied = 0
$skipped = 0

foreach ($item in $pinEntries) {
    $destPath = Resolve-SafeChildPath -RootFull $destFull -RelPath $item.RelPath
    if ($VerifyOnly) {
        if (-not (Test-Path -LiteralPath $destPath -PathType Leaf)) {
            Exit-WithVerdict -Code 1 -Status 'FAIL' -Message "missing pinned artifact: $($item.RelPath)"
        }
        $actual = Get-FileSha256Lower -Path $destPath
        if ($actual -cne $item.Sha256) {
            Exit-WithVerdict -Code 1 -Status 'FAIL' -Message "SHA-256 mismatch for $($item.RelPath) (expected=$($item.Sha256), actual=$actual)"
        }
        $verified++
        continue
    }

    if (Test-Path -LiteralPath $destPath -PathType Leaf) {
        $existingHash = Get-FileSha256Lower -Path $destPath
        if ($existingHash -cne $item.Sha256) {
            Exit-WithVerdict -Code 1 -Status 'FAIL' -Message "existing destination differs from pin for $($item.RelPath) (expected=$($item.Sha256), actual=$existingHash)"
        }
        $verified++
        $skipped++
        continue
    }

    $srcPath = Resolve-SafeChildPath -RootFull $sourceFull -RelPath $item.RelPath
    if (-not (Test-Path -LiteralPath $srcPath -PathType Leaf)) {
        Exit-WithVerdict -Code 1 -Status 'FAIL' -Message "missing source artifact: $($item.RelPath)"
    }
    $srcHash = Get-FileSha256Lower -Path $srcPath
    if ($srcHash -cne $item.Sha256) {
        Exit-WithVerdict -Code 1 -Status 'FAIL' -Message "source SHA-256 mismatch for $($item.RelPath) (expected=$($item.Sha256), actual=$srcHash)"
    }

    $destParent = [IO.Path]::GetDirectoryName($destPath)
    if (-not (Test-Path -LiteralPath $destParent -PathType Container)) {
        [void][IO.Directory]::CreateDirectory($destParent)
    }
    $tmpPath = "$destPath.tmp.$PID"
    try {
        [IO.File]::Copy($srcPath, $tmpPath, $true)
        $copiedHash = Get-FileSha256Lower -Path $tmpPath
        if ($copiedHash -cne $item.Sha256) {
            Exit-WithVerdict -Code 1 -Status 'FAIL' -Message "copied SHA-256 mismatch for $($item.RelPath) (expected=$($item.Sha256), actual=$copiedHash)"
        }
        [IO.File]::Move($tmpPath, $destPath, $false)
    } finally {
        if (Test-Path -LiteralPath $tmpPath -PathType Leaf) {
            [IO.File]::Delete($tmpPath)
        }
    }
    $verified++
    $copied++
}

Exit-WithVerdict -Code 0 -Status 'PASS' -Message "verified=$verified copied=$copied skipped=$skipped dest=$destFull"
