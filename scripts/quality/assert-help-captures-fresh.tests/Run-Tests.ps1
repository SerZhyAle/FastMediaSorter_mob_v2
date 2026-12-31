#requires -Version 7.0
<#
.SYNOPSIS
    Contract suite for scripts/quality/assert-help-captures-fresh.ps1 (S5519, CONTEXT-HELP rung 2).

# Subject: scripts/quality/assert-help-captures-fresh.ps1

.DESCRIPTION
    Hermetic: builds temporary fixture repos under the system temp directory and runs
    assert-help-captures-fresh.ps1 as a child process across absent captures.json, fresh inputsHash,
    stale inputs, valid hash-bound carry-forward, and malformed JSON cases.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/run-script-suites.ps1 -ChangedFiles "scripts/quality/assert-help-captures-fresh.ps1"

.NOTES
    Exit codes:
      0 - every case passed.
      1 - at least one case failed.
#>

[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '../../..')).Path
$gate = Join-Path $repoRoot 'scripts/quality/assert-help-captures-fresh.ps1'
. (Join-Path $repoRoot 'scripts/docs/lib/help-captures.ps1')

$passed = 0
$failed = 0
$fixtures = [System.Collections.Generic.List[string]]::new()

function Assert-Case([string]$Name, [bool]$Condition) {
    if ($Condition) { $script:passed++; Write-Host "PASS $Name" }
    else { $script:failed++; Write-Host "FAIL $Name" }
}

function Invoke-Gate([string[]]$GateArgs) {
    $out = & pwsh -NoProfile -File $gate @GateArgs 2>&1
    return [pscustomobject]@{ Exit = $LASTEXITCODE; Text = (($out | ForEach-Object { $_.ToString() }) -join "`n") }
}

function New-FixtureRepo {
    $root = Join-Path ([System.IO.Path]::GetTempPath()) ('s5519-fresh-' + [guid]::NewGuid().ToString('N'))
    $fixtures.Add($root)
    $srcDir = Join-Path $root 'docs/content/help'
    $valEn = Join-Path $root 'app_v2/src/main/res/values'
    $layout = Join-Path $root 'app_v2/src/main/res/layout'
    $imgRoot = Join-Path $root 'app_v2/src/main/assets/help/img'
    $null = New-FmsFileDoItem -ItemType Directory -Path $srcDir, $valEn, $layout, $imgRoot -Force
    (Write-FmsFileDoText ((Join-Path $root 'app_v2/build.gradle.kts')) ('val defaultAppVersionName = "2.60.9012.140"' + "`n"))
    (Write-FmsFileDoText ((Join-Path $srcDir 'main.json')) ('{ "help": "main", "elements": [ { "id": "filter", "viewId": "btnFilter", "labelKey": "filter" } ] }'))
    (Write-FmsFileDoText ((Join-Path $valEn 'strings.xml')) ('<resources><string name="filter">Filter</string></resources>'))
    (Write-FmsFileDoText ((Join-Path $layout 'activity_main.xml')) ('<LinearLayout><Button android:id="@+id/btnFilter"/></LinearLayout>'))
    (Write-FmsFileDoText ((Join-Path $imgRoot 'main-en-light.webp')) ('img-light'))
    return [pscustomobject]@{ Root = $root; ImgRoot = $imgRoot; ValEn = $valEn }
}

try {
    $fx = New-FixtureRepo
    $rAbsentAllow = Invoke-Gate @('-Root', $fx.Root, '-AllowNoCaptures')
    Assert-Case 'absent captures.json with -AllowNoCaptures exits 0 NOT APPLICABLE' ($rAbsentAllow.Exit -eq 0 -and $rAbsentAllow.Text -match 'NOT APPLICABLE')

    $rAbsentFail = Invoke-Gate @('-Root', $fx.Root)
    Assert-Case 'absent captures.json without -AllowNoCaptures exits 1 UNRECORDED' ($rAbsentFail.Exit -eq 1 -and $rAbsentFail.Text -match 'UNRECORDED main-en-light\.webp')

    $hash = Get-HelpCaptureInputsHash -RepoRoot $fx.Root -HelpId 'main' -Locale 'en'
    Set-HelpCaptureRecord -ImageRoot $fx.ImgRoot -ImageName 'main-en-light.webp' -Version '2.62.1210.0900' -Date '2026-12-10' -InputsHash $hash
    $rFresh = Invoke-Gate @('-Root', $fx.Root, '-TargetVersion', '2.62.1210.0900', '-RequireInputsHash')
    Assert-Case 'matching inputsHash and targetVersion exits 0 PASS' ($rFresh.Exit -eq 0 -and $rFresh.Text -match 'assert-help-captures-fresh: PASS')

    # Edit string -> stale -> exits 1
    (Write-FmsFileDoText ((Join-Path $fx.ValEn 'strings.xml')) ('<resources><string name="filter">Filter items</string></resources>'))
    $rStale = Invoke-Gate @('-Root', $fx.Root, '-TargetVersion', '2.62.1210.0900', '-RequireInputsHash')
    Assert-Case 'modified string fails with STALE-INPUTS exit 1' ($rStale.Exit -eq 1 -and $rStale.Text -match 'STALE-INPUTS')

    # Malformed captures.json -> exit 2 COULD NOT VERIFY
    (Write-FmsFileDoText ((Join-Path $fx.ImgRoot 'captures.json')) ('{ "schemaVersion": 99 }'))
    $rBad = Invoke-Gate @('-Root', $fx.Root)
    Assert-Case 'malformed captures.json exits 2 COULD NOT VERIFY' ($rBad.Exit -eq 2 -and $rBad.Text -match 'COULD NOT VERIFY')
}
finally {
    Remove-FmsFileDoItem -Path $fixtures -Permanent -IgnoreErrors
}

Write-Host "assert-help-captures-fresh tests: $(if ($failed -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($passed + $failed) skipped=0)"
if ($failed -gt 0) { exit 1 }
exit 0
