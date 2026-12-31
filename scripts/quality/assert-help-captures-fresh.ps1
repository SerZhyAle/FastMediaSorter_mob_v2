#requires -Version 7.0
<#
.SYNOPSIS
    Release-scope static freshness gate for CONTEXT-HELP section 4 rung 2 and 0.8 section 13 item S.

.DESCRIPTION
    Reads app_v2/src/main/assets/help/img/captures.json through scripts/docs/lib/help-captures.ps1 and
    evaluates every published <help>-<locale>-<theme>.webp image against:
      - presence of a capture record (UNRECORDED);
      - exact image SHA-256 bytes on disk (IMAGE-HASH-MISMATCH);
      - non-sentinel build version (SENTINEL-VERSION);
      - screen-scoped inputsHash freshness and optional -TargetVersion, accepting an explicit hash-bound
        carryForward attestation when current inputsHash matches the attested hash (STALE-INPUTS,
        VERSION-MISMATCH, MISSING-INPUTS-HASH).

    Gate class: release-scope (CLAUDE.md Rule 33) - the subject is the whole published help screenshot set
    against the release capture manifest; a stale screenshot reaches a user only when a release ships it.

.PARAMETER Root
    Repository root to judge. Defaults to the checkout holding this script.

.PARAMETER TargetVersion
    Optional dotted four-part release version (e.g. 2.62.1210.0900). When set, each image record must match
    this version or be covered by an active hash-bound carryForward entry targeting this version.

.PARAMETER AllowNoCaptures
    Return NOT APPLICABLE (exit 0) when captures.json does not exist yet on disk (before the release
    recapture step runs). Omitted, an absent captures.json with published images fails (exit 1).

.PARAMETER RequireInputsHash
    Fail records that omit inputsHash even when -TargetVersion is not specified.

.PARAMETER Quiet
    Print only the subject line, findings and final verdict line.

.PARAMETER Help
    Show help documentation and usage.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-help-captures-fresh.ps1

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-help-captures-fresh.ps1 -AllowNoCaptures

.NOTES
    Scope class (CLAUDE.md Rule 33): RELEASE-SCOPE. Wired into scripts/quality/assert-release-scope-gates.ps1
    and recorded in scripts/quality/gate-placement.jsonl.

    Exit codes:
      0  PASS (all published images fresh or covered by valid hash-bound carry-forward), or NOT APPLICABLE
         when -AllowNoCaptures is passed and captures.json is absent.
      1  FAIL - at least one image is unrecorded, altered, sentinel-stamped, missing inputsHash, or stale.
      2  COULD NOT VERIFY - root, help image folder, build.gradle.kts, or help-captures.ps1 is missing, or
         captures.json is malformed.
#>
[CmdletBinding()]
param(
    [string]$Root = '',
    [string]$TargetVersion = '',
    [switch]$AllowNoCaptures,
    [switch]$RequireInputsHash,
    [switch]$Quiet,
    [switch]$Help
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

if ($Help) {
    Get-Help $PSCommandPath
    exit 0
}

function Stop-CannotVerify([string]$Reason) {
    Write-Output "assert-help-captures-fresh: COULD NOT VERIFY - $Reason"
    exit 2
}

if ([string]::IsNullOrWhiteSpace($Root)) {
    $Root = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
}
if (-not (Test-FmsFileDoPath -LiteralPath $Root -PathType Container)) { Stop-CannotVerify "root not found: $Root" }
$Root = (Resolve-Path -LiteralPath $Root).Path

. (Join-Path $PSScriptRoot 'lib/check-subject.ps1')
Write-CheckSubject -Axes ([ordered]@{ module = 'app_v2'; scope = 'help-captures-fresh'; files = 'app_v2/src/main/assets/help/img' })

$libPath = Join-Path (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path 'scripts/docs/lib/help-captures.ps1'
if (-not (Test-FmsFileDoPath -LiteralPath $libPath -PathType Leaf)) { Stop-CannotVerify "library missing: $libPath" }
. $libPath

$imageRoot = Join-Path $Root 'app_v2/src/main/assets/help/img'
if (-not (Test-FmsFileDoPath -LiteralPath $imageRoot -PathType Container)) { Stop-CannotVerify "help image folder not found: $imageRoot" }

$gradlePath = Join-Path $Root 'app_v2/build.gradle.kts'
$sentinel = ''
if (Test-FmsFileDoPath -LiteralPath $gradlePath -PathType Leaf) {
    try { $sentinel = Get-HelpSentinelVersion -GradlePath $gradlePath }
    catch { Stop-CannotVerify $_.Exception.Message }
}

$capturesPath = Join-Path $imageRoot 'captures.json'
if (-not (Test-FmsFileDoPath -LiteralPath $capturesPath -PathType Leaf)) {
    if ($AllowNoCaptures) {
        Write-Output 'assert-help-captures-fresh: NOT APPLICABLE (captures.json absent; run capture-help-screenshots.ps1 at release)'
        exit 0
    }
}

try {
    $result = Test-HelpCaptureFreshness `
        -RepoRoot $Root `
        -ImageRoot $imageRoot `
        -TargetVersion $TargetVersion `
        -SentinelVersion $sentinel `
        -RequireInputsHash:$RequireInputsHash
} catch {
    Stop-CannotVerify $_.Exception.Message
}

if ($result.Checked -eq 0) {
    Write-Output 'assert-help-captures-fresh: NOT APPLICABLE (no published help screenshots found)'
    exit 0
}

if (-not $result.Passed) {
    foreach ($f in $result.Findings) { Write-Output "  $f" }
    Write-Output "assert-help-captures-fresh: FAIL ($($result.Findings.Count) finding(s) across $($result.Checked) image(s))"
    exit 1
}

$cfNote = if ($result.CarriedForward -gt 0) { ", $($result.CarriedForward) carried forward" } else { '' }
Write-Output "assert-help-captures-fresh: PASS ($($result.Checked) image(s) fresh$cfNote)"
exit 0
