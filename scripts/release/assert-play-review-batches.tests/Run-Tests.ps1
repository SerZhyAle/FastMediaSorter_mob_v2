#requires -Version 7.0
<#
.SYNOPSIS
    Contract tests for scripts/release/assert-play-review-batches.ps1 (S4933).

.DESCRIPTION
    Exercises both the default one-salvo batch check (GOOGLE-PLAY 0.6, CLAUDE.md Rule 38) and the
    opt-in -SplitBatch held-fallback split check (GOOGLE-PLAY rules 16-17, S4083), plus argument
    and state-file validation (exit 2).

.EXIT CODES
    0 - every case passed.
    1 - at least one case failed.
#>
[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

$script = Join-Path (Split-Path -Parent $PSScriptRoot) 'assert-play-review-batches.ps1'
if (-not (Test-FmsFileDoPath -LiteralPath $script)) {
    Write-Host "assert-play-review-batches.tests: FAIL (run=0 skipped=0) - not found: $script" -ForegroundColor Red
    exit 1
}

$pwshExe = if (Test-FmsFileDoPath "$env:ProgramFiles\PowerShell\7\pwsh.exe") { "$env:ProgramFiles\PowerShell\7\pwsh.exe" } else { 'pwsh' }

$root = Join-Path ([System.IO.Path]::GetTempPath()) "play-review-batches-tests-$PID"
Remove-FmsFileDoItem -Path $root -Permanent -IgnoreErrors
New-FmsFileDoItem -ItemType Directory -Path $root -Force | Out-Null

function New-StateFixture {
    param([string] $Name, [long] $PhoneCode = 261125022, [long] $WearCode = 261125027)
    $path = Join-Path $root $Name
    $text = @"
{
  "packageName": "com.sza.fastmediasorter",
  "tracks": [
    {
      "track": "production",
      "releases": [
        { "versionCodes": [ "$PhoneCode" ], "status": "completed" }
      ]
    },
    {
      "track": "wear:production",
      "releases": [
        { "versionCodes": [ "$WearCode" ], "status": "completed" }
      ]
    }
  ]
}
"@
    (Write-FmsFileDoText ($path) ($text))
    return $path
}

function Invoke-Check {
    param([hashtable] $Params)
    $global:LASTEXITCODE = 0
    $out = & $script @Params *>&1 | Out-String
    return [pscustomobject]@{ Code = $LASTEXITCODE; Out = $out }
}

function Invoke-ChildCheck {
    param([string[]] $CheckArgs)
    $out = & $pwshExe -NoProfile -File $script @CheckArgs 2>&1 | Out-String
    return [pscustomobject]@{ Code = $LASTEXITCODE; Out = $out }
}

$script:failures = 0
$script:caseCount = 0
function Assert-Case {
    param([string] $Name, [scriptblock] $Body)
    $script:caseCount++
    try {
        $message = & $Body
        if ($message) { Write-Host "FAIL  $Name - $message" -ForegroundColor Red; $script:failures++ }
        else { Write-Host "PASS  $Name" -ForegroundColor Green }
    }
    catch {
        Write-Host "FAIL  $Name - threw: $($_.Exception.Message)" -ForegroundColor Red
        $script:failures++
    }
}

try {
    $phoneVc = 261125022L
    $wearVc = 261125027L
    $stateFile = New-StateFixture -Name 'tracks.json' -PhoneCode $phoneVc -WearCode $wearVc

    Assert-Case 'C1 default one-salvo accepts -Send phone,watch when both artifacts are pending (child process)' {
        $r = Invoke-ChildCheck @('-Send', 'phone,watch', '-PhoneCode', "$phoneVc", '-WearCode', "$wearVc", '-StateFile', $stateFile)
        if ($r.Code -ne 0) { return "expected 0, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch 'assert-play-review-batches: PASS - plan matches the one-salvo release order') { return "unexpected verdict line: $($r.Out)" }
        if ($r.Out -notmatch 'ONE review submission') { return "one-salvo Console checklist missing: $($r.Out)" }
    }

    Assert-Case 'C2 default one-salvo accepts -Send phone,watch,face' {
        $r = Invoke-Check @{ Send = @('phone,watch,face'); PhoneCode = $phoneVc; WearCode = $wearVc; StateFile = $stateFile }
        if ($r.Code -ne 0) { return "expected 0, got $($r.Code): $($r.Out)" }
    }

    Assert-Case 'C3 default one-salvo accepts phone-only when no session watch artifact is pending' {
        $r = Invoke-Check @{ Send = @('phone'); PhoneCode = $phoneVc; StateFile = $stateFile }
        if ($r.Code -ne 0) { return "expected 0, got $($r.Code): $($r.Out)" }
    }

    Assert-Case 'C4 default one-salvo accepts watch-only when no session phone artifact is pending' {
        $r = Invoke-Check @{ Send = @('watch'); WearCode = $wearVc; StateFile = $stateFile }
        if ($r.Code -ne 0) { return "expected 0, got $($r.Code): $($r.Out)" }
    }

    Assert-Case 'C5 default one-salvo accepts face-only' {
        $r = Invoke-Check @{ Send = @('face'); StateFile = $stateFile }
        if ($r.Code -ne 0) { return "expected 0, got $($r.Code): $($r.Out)" }
    }

    Assert-Case 'C6 default one-salvo refuses -Send phone -Hold watch (child process)' {
        $r = Invoke-ChildCheck @('-Send', 'phone', '-Hold', 'watch', '-PhoneCode', "$phoneVc", '-WearCode', "$wearVc", '-StateFile', $stateFile)
        if ($r.Code -ne 1) { return "expected 1, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch 'assert-play-review-batches: FAIL') { return "missing FAIL verdict: $($r.Out)" }
        if ($r.Out -notmatch "one-salvo mode forbids splitting phone and watch") { return "missing one-salvo split refusal: $($r.Out)" }
    }

    Assert-Case 'C7 default one-salvo refuses -Send phone when watch artifact is pending on wear:production' {
        $r = Invoke-Check @{ Send = @('phone'); PhoneCode = $phoneVc; WearCode = $wearVc; StateFile = $stateFile }
        if ($r.Code -ne 1) { return "expected 1, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch "requires '-Send phone,watch'") { return "missing pending watch refusal: $($r.Out)" }
    }

    Assert-Case 'C8 default one-salvo refuses -Send watch when phone artifact is pending on production' {
        $r = Invoke-Check @{ Send = @('watch'); PhoneCode = $phoneVc; WearCode = $wearVc; StateFile = $stateFile }
        if ($r.Code -ne 1) { return "expected 1, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch "'watch' is sent without 'phone'") { return "missing pending phone refusal: $($r.Out)" }
    }

    Assert-Case 'C9 -SplitBatch refuses -Send phone,watch' {
        $r = Invoke-Check @{ SplitBatch = $true; Send = @('phone,watch'); PhoneCode = $phoneVc; WearCode = $wearVc; StateFile = $stateFile }
        if ($r.Code -ne 1) { return "expected 1, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch 'phone and watch are in one -Send batch under -SplitBatch') { return "missing -SplitBatch shared-batch refusal: $($r.Out)" }
    }

    Assert-Case 'C10 -SplitBatch refuses -Send phone when watch is pending and not in -Hold' {
        $r = Invoke-Check @{ SplitBatch = $true; Send = @('phone'); PhoneCode = $phoneVc; WearCode = $wearVc; StateFile = $stateFile }
        if ($r.Code -ne 1) { return "expected 1, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch "Use 'Save for later' on the watch group and add it to -Hold") { return "missing Save for later refusal: $($r.Out)" }
    }

    Assert-Case 'C11 -SplitBatch accepts -Send phone -Hold watch when both artifacts are pending' {
        $r = Invoke-Check @{ SplitBatch = $true; Send = @('phone'); Hold = @('watch'); PhoneCode = $phoneVc; WearCode = $wearVc; StateFile = $stateFile }
        if ($r.Code -ne 0) { return "expected 0, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch 'PASS - plan keeps the phone and the watch in separate batches \(-SplitBatch\)') { return "missing -SplitBatch PASS verdict: $($r.Out)" }
    }

    Assert-Case 'C12 -SplitBatch accepts -Send watch -Hold phone when both artifacts are pending' {
        $r = Invoke-Check @{ SplitBatch = $true; Send = @('watch'); Hold = @('phone'); PhoneCode = $phoneVc; WearCode = $wearVc; StateFile = $stateFile }
        if ($r.Code -ne 0) { return "expected 0, got $($r.Code): $($r.Out)" }
    }

    Assert-Case 'C13 validation errors exit 2 with COULD NOT VERIFY' {
        $rUnknown = Invoke-Check @{ Send = @('tablet'); StateFile = $stateFile }
        if ($rUnknown.Code -ne 2 -or $rUnknown.Out -notmatch 'COULD NOT VERIFY') { return "unknown group: expected 2, got $($rUnknown.Code): $($rUnknown.Out)" }

        $rEmpty = Invoke-Check @{ Send = @(); StateFile = $stateFile }
        if ($rEmpty.Code -ne 2 -or $rEmpty.Out -notmatch 'name at least one group in -Send') { return "empty -Send: expected 2, got $($rEmpty.Code): $($rEmpty.Out)" }

        $rOverlap = Invoke-Check @{ Send = @('phone'); Hold = @('phone'); StateFile = $stateFile }
        if ($rOverlap.Code -ne 2 -or $rOverlap.Out -notmatch "in both -Send and -Hold") { return "overlap: expected 2, got $($rOverlap.Code): $($rOverlap.Out)" }

        $rMissing = Invoke-Check @{ Send = @('phone'); StateFile = (Join-Path $root 'missing.json') }
        if ($rMissing.Code -ne 2 -or $rMissing.Out -notmatch 'not found') { return "missing StateFile: expected 2, got $($rMissing.Code): $($rMissing.Out)" }

        $badJson = Join-Path $root 'bad.json'
        (Write-FmsFileDoText ($badJson) ('not-json'))
        $rBadJson = Invoke-Check @{ Send = @('phone'); StateFile = $badJson }
        if ($rBadJson.Code -ne 2 -or $rBadJson.Out -notmatch 'track state is not JSON') { return "bad JSON: expected 2, got $($rBadJson.Code): $($rBadJson.Out)" }
    }
}
finally {
    Remove-FmsFileDoItem -Path $root -Permanent -IgnoreErrors
}

if ($script:failures -gt 0) {
    Write-Host "assert-play-review-batches.tests: FAIL (run=$script:caseCount skipped=0)" -ForegroundColor Red
    exit 1
}
Write-Host "assert-play-review-batches.tests: PASS (run=$script:caseCount skipped=0)" -ForegroundColor Green
exit 0
