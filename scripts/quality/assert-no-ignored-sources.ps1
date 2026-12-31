#requires -Version 7.0
<#
.SYNOPSIS
    Gate: no file under a build input tree is hidden from git by an ignore rule unless it is allowlisted.

.DESCRIPTION
    FMSAND-6210. A broad ignore rule hid a file the build needed twice in one release (a convention
    plugin and a contract test vector). Both compiled locally and failed only on a clean checkout, so the
    check has to run here: CI never sees the ignored file.

    Trees: app_v2/src, wear/src, gradle, lint-rules. Build outputs inside lint-rules and gradle, and
    Python caches anywhere, are not findings. Intended exceptions: ignored-sources-allowlist.txt.

.PARAMETER Gate
    Exit 1 on a finding. Without it the script reports and exits 0.

.PARAMETER Quiet
    No output on success.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-no-ignored-sources.ps1 -Gate

.NOTES
    Exit codes (CLAUDE.md Rule 7):
      0  nothing unlisted is ignored (or reporting only).
      1  under -Gate: at least one unlisted ignored file.
      2  cannot verify - git could not list the files, or the allowlist is missing.
#>
[CmdletBinding()]
param(
    [switch]$Gate,
    [switch]$Quiet
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot 'lib/check-subject.ps1')

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$allowlistFile = Join-Path $PSScriptRoot 'ignored-sources-allowlist.txt'
if (-not [IO.File]::Exists($allowlistFile)) {
    Write-Host "assert-no-ignored-sources: COULD NOT VERIFY (allowlist not found: $allowlistFile)"
    exit 2
}

$ignored = @(& git -C $repoRoot -c core.quotepath=off ls-files --others --ignored --exclude-standard -- app_v2/src wear/src gradle lint-rules)
if ($LASTEXITCODE -ne 0) {
    Write-Host "assert-no-ignored-sources: COULD NOT VERIFY (git ls-files exited $LASTEXITCODE)"
    exit 2
}

$allowed = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
foreach ($line in [IO.File]::ReadAllLines($allowlistFile)) {
    $path = ($line -split '#', 2)[0].Trim()
    if ($path) { [void]$allowed.Add($path) }
}

$generated = '^(lint-rules|gradle)/(.*/)?(build|bin|\.gradle|\.kotlin)/|(^|/)__pycache__/'
$findings = @($ignored | Where-Object { $_ -notmatch $generated -and -not $allowed.Contains($_) })

Write-CheckSubject -Axes ([ordered]@{ scope = 'app_v2/src,wear/src,gradle,lint-rules'; files = $ignored.Count })

if ($findings.Count -gt 0) {
    Write-Host "assert-no-ignored-sources: FAIL - $($findings.Count) file(s) of a build input tree are hidden by an ignore rule:"
    foreach ($finding in $findings) { Write-Host "  $finding" }
    Write-Host '  Re-include a needed file in .gitignore by exact path; list an intended one in scripts/quality/ignored-sources-allowlist.txt.'
    if ($Gate) { exit 1 }
    exit 0
}

if (-not $Quiet) { Write-Host "assert-no-ignored-sources: PASS ($($allowed.Count) allowlisted)" }
exit 0
