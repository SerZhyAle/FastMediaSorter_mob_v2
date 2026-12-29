#requires -Version 7.0
<#
.SYNOPSIS
    S4249 contract suite for the watch half's decision function and its device refusal.

# Subject: scripts/devtest/prerelease-wear-half.ps1, scripts/devtest/lib/device-half-plan.ps1

.DESCRIPTION
    Hermetic: dot-sources scripts/devtest/lib/device-half-plan.ps1 and runs
    scripts/devtest/prerelease-wear-half.ps1 only with ids it refuses before any gate or device is
    touched. No adb call, no device. Pins strategic S4249 section 7: a missing branch is a refusal,
    never a silent pass.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/run-script-suites.ps1 -ChangedFiles "scripts/devtest/prerelease-wear-half.ps1"

.NOTES
    Exit codes:
      0 - every case passed.
      1 - at least one case failed.
#>
$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)

$repoRoot = Split-Path -Parent (Split-Path -Parent (Split-Path -Parent $PSScriptRoot))
$lib = Join-Path $repoRoot 'scripts/devtest/lib/device-half-plan.ps1'
$half = Join-Path $repoRoot 'scripts/devtest/prerelease-wear-half.ps1'
foreach ($required in @($lib, $half)) {
    if (-not (Test-FmsFileDoPath -LiteralPath $required)) {
        Write-Host "FAIL | not found: $required" -ForegroundColor Red
        exit 1
    }
}
. $lib

$script:passed = 0
$script:failed = 0

function Assert-Equal {
    param($Expected, $Actual, [string]$Label)
    if ("$Expected" -eq "$Actual") {
        Write-Host "PASS | $Label"
        $script:passed++
        return
    }
    Write-Host "FAIL | $Label" -ForegroundColor Red
    Write-Host "     | expected: $Expected | actual: $Actual" -ForegroundColor Red
    $script:failed++
}

function New-Stages {
    param([hashtable]$Override = @{})
    $base = [ordered]@{ gate1 = @('gate', 0); gate2 = @('gate', 0); build = @('setup', 0); migration = @('migration', 0)
                        install = @('setup', 0); benchS = @('bench', 0); benchL = @('bench', 0); walkS = @('walk', 0)
                        walkL = @('walk', 0); verdictS = @('verdict', 0); verdictL = @('verdict', 0) }
    foreach ($k in $Override.Keys) { $base[$k] = $Override[$k] }
    return @($base.Values | ForEach-Object { [pscustomobject]@{ kind = $_[0]; exit = $_[1] } })
}

$cleanVerdict = [pscustomobject]@{ pass = $true; blocked = $false }
$blockedVerdict = [pscustomobject]@{ pass = $false; blocked = $true }
$failedVerdict = [pscustomobject]@{ pass = $false; blocked = $false }

$scratch = Join-Path ([System.IO.Path]::GetTempPath()) ('s4249-wear-' + [guid]::NewGuid().ToString('N'))
New-FmsFileDoItem -ItemType Directory -Path $scratch -Force | Out-Null

try {
    Assert-Equal -Label 'fold: a clean run exits 0' -Expected 0 `
        -Actual (Get-WearHalfExitCode -Stages (New-Stages) -Verdicts @($cleanVerdict, $cleanVerdict))
    Assert-Equal -Label 'fold: a blocked verdict exits 1' -Expected 1 `
        -Actual (Get-WearHalfExitCode -Stages (New-Stages @{ verdictL = @('verdict', 1) }) -Verdicts @($cleanVerdict, $blockedVerdict))
    Assert-Equal -Label 'fold: a failed verdict exits 1' -Expected 1 `
        -Actual (Get-WearHalfExitCode -Stages (New-Stages @{ verdictS = @('verdict', 1) }) -Verdicts @($failedVerdict, $cleanVerdict))
    Assert-Equal -Label 'fold: a failed migration run exits 1' -Expected 1 `
        -Actual (Get-WearHalfExitCode -Stages (New-Stages @{ migration = @('migration', 1) }) -Verdicts @($cleanVerdict, $cleanVerdict))
    Assert-Equal -Label 'fold: a migration run that could not run exits 2' -Expected 2 `
        -Actual (Get-WearHalfExitCode -Stages (New-Stages @{ migration = @('migration', 2) }) -Verdicts @($cleanVerdict, $cleanVerdict))
    Assert-Equal -Label 'fold: a walk exit 2 exits 2' -Expected 2 `
        -Actual (Get-WearHalfExitCode -Stages (New-Stages @{ walkS = @('walk', 2) }) -Verdicts @($cleanVerdict, $cleanVerdict))
    Assert-Equal -Label 'fold: a missing verdict artifact exits 2' -Expected 2 `
        -Actual (Get-WearHalfExitCode -Stages (New-Stages) -Verdicts @($cleanVerdict, $null))
    Assert-Equal -Label 'fold: a failed setup stage exits 2' -Expected 2 `
        -Actual (Get-WearHalfExitCode -Stages (New-Stages @{ install = @('setup', 1) }) -Verdicts @($cleanVerdict, $cleanVerdict))
    Assert-Equal -Label 'fold: an early stop on a content gate keeps 1' -Expected 1 `
        -Actual (Get-WearHalfExitCode -Stages @([pscustomobject]@{ kind = 'gate'; exit = 1 }, [pscustomobject]@{ kind = 'gate'; exit = 0 }) -Verdicts @() -ExpectedVerdicts 0)
    Assert-Equal -Label 'fold: no stage at all exits 2' -Expected 2 `
        -Actual (Get-WearHalfExitCode -Stages @() -Verdicts @($cleanVerdict, $cleanVerdict))

    $null = & pwsh -NoProfile -File $half -SmallDeviceId 'RFGL1148CRZ' -LargeDeviceId 'emulator-5562' -OutRoot $scratch -Json 2>&1
    Assert-Equal -Label 'script: a physical watch serial is refused with exit 2' -Expected 2 -Actual $LASTEXITCODE
    $null = & pwsh -NoProfile -File $half -SmallDeviceId 'emulator-5560' -LargeDeviceId 'emulator-5560' -OutRoot $scratch -Json 2>&1
    Assert-Equal -Label 'script: one emulator for both shapes is refused with exit 2' -Expected 2 -Actual $LASTEXITCODE

    $missingReport = Save-ConnectedTestReport -XmlDir (Join-Path $scratch 'no-xml') -HtmlDir (Join-Path $scratch 'no-html') -DestDir (Join-Path $scratch 'out-missing')
    Assert-Equal -Label 'report: missing dirs return Copied=false' -Expected $false -Actual $missingReport.Copied
    Assert-Equal -Label 'report: missing dirs return 0 failures' -Expected 0 -Actual $missingReport.FailedTests.Count

    $xmlSrc = Join-Path $scratch 'xml-src'
    $htmlSrc = Join-Path $scratch 'html-src'
    New-FmsFileDoItem -ItemType Directory -Path $xmlSrc, $htmlSrc -Force | Out-Null
    Set-FmsFileDoContent -LiteralPath (Join-Path $htmlSrc 'index.html') -Value '<html><body>report</body></html>' -Encoding utf8NoBOM
    @'
<?xml version='1.0' encoding='UTF-8' ?>
<testsuite name="com.sza.fastmediasorter.wear.data.db.WearVoiceNoteMigrationTest" tests="3" failures="1" errors="1" skipped="0">
  <testcase name="passingTest" classname="com.sza.fastmediasorter.wear.data.db.WearVoiceNoteMigrationTest" time="0.05" />
  <testcase name="failedMigration" classname="com.sza.fastmediasorter.wear.data.db.WearVoiceNoteMigrationTest" time="0.10">
    <failure message="expected 1 but was 0">stack</failure>
  </testcase>
  <testcase name="erroredMigration" classname="com.sza.fastmediasorter.wear.data.db.WearVoiceNoteDatabaseMigrationChainTest" time="0.12">
    <error message="IllegalStateException">stack</error>
  </testcase>
</testsuite>
'@ | Set-FmsFileDoContent -LiteralPath (Join-Path $xmlSrc 'TEST-emulator-5578.xml') -Encoding utf8NoBOM

    $outReport = Join-Path $scratch 'out-copy'
    $savedReport = Save-ConnectedTestReport -XmlDir $xmlSrc -HtmlDir $htmlSrc -DestDir $outReport
    Assert-Equal -Label 'report: copies XML and HTML' -Expected $true -Actual $savedReport.Copied
    Assert-Equal -Label 'report: XmlCount is 1' -Expected 1 -Actual $savedReport.XmlCount
    Assert-Equal -Label 'report: HtmlCopied is true' -Expected $true -Actual $savedReport.HtmlCopied
    Assert-Equal -Label 'report: copied XML exists' -Expected $true -Actual (Test-FmsFileDoPath -LiteralPath (Join-Path $outReport 'xml/TEST-emulator-5578.xml'))
    Assert-Equal -Label 'report: copied HTML exists' -Expected $true -Actual (Test-FmsFileDoPath -LiteralPath (Join-Path $outReport 'html/index.html'))
    Assert-Equal -Label 'report: extracts 2 failing tests' -Expected 2 -Actual $savedReport.FailedTests.Count
    Assert-Equal -Label 'report: names failing test' -Expected 'com.sza.fastmediasorter.wear.data.db.WearVoiceNoteMigrationTest.failedMigration' -Actual $savedReport.FailedTests[0]
    Assert-Equal -Label 'report: names errored test' -Expected 'com.sza.fastmediasorter.wear.data.db.WearVoiceNoteDatabaseMigrationChainTest.erroredMigration' -Actual $savedReport.FailedTests[1]
}
finally {
    Remove-FmsFileDoItem -Path $scratch -Permanent -IgnoreErrors
}

Write-Host ""
Write-Host "prerelease-wear-half.tests: $(if ($script:failed -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($script:passed + $script:failed) skipped=0)"
if ($script:failed -gt 0) { exit 1 }
exit 0
