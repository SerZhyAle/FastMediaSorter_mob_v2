#requires -Version 7.0
<#
.SYNOPSIS
    FMSAND-5703 contract suite for change-based Maestro walk section selection and carry-forward.

# Subject: maestro/lib/walk-sections.ps1, maestro/walk-sections.json, maestro/run-tests.ps1, scripts/devtest/prerelease-device-half.ps1

.DESCRIPTION
    Hermetic: validates live maestro/walk-sections.json against Get-DefaultSuiteFlowFiles,
    exercises maestro/lib/walk-sections.ps1 on an isolated scratch tree (initial run, unchanged
    carry-forward, source/flow/global invalidation, partial/advisory failures, PreviouslyFailed,
    unmapped flow, -FullWalk, corrupt state, duplicate-flow merge refusal), and checks CLI
    integration of maestro/run-tests.ps1 and prerelease-device-half.ps1 -PlanOnly with no adb.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/run-script-suites.ps1 -ChangedFiles "maestro/lib/walk-sections.ps1"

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
$flowSelLib = Join-Path $repoRoot 'maestro/lib/flow-selection.ps1'
$walkLib = Join-Path $repoRoot 'maestro/lib/walk-sections.ps1'
$sectionsConfigPath = Join-Path $repoRoot 'maestro/walk-sections.json'
$runnerPath = Join-Path $repoRoot 'maestro/run-tests.ps1'
$halfPath = Join-Path $repoRoot 'scripts/devtest/prerelease-device-half.ps1'

foreach ($required in @($flowSelLib, $walkLib, $sectionsConfigPath, $runnerPath, $halfPath)) {
    if (-not (Test-FmsFileDoPath -LiteralPath $required)) {
        Write-Host "FAIL | not found: $required" -ForegroundColor Red
        exit 1
    }
}
. $flowSelLib
. $walkLib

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

function Write-TextFile {
    param([string]$Root, [string]$RelPath, [string]$Content)
    $full = Join-Path $Root ($RelPath -replace '/', '\')
    $dir = Split-Path -Parent $full
    if ($dir -and -not (Test-FmsFileDoPath -LiteralPath $dir -PathType Container)) {
        New-FmsFileDoItem -ItemType Directory -Path $dir -Force | Out-Null
    }
    Set-FmsFileDoContent -LiteralPath $full -Value $Content -Encoding utf8NoBOM
    return Get-Item -LiteralPath $full
}

$scratch = Join-Path ([System.IO.Path]::GetTempPath()) ('fmsand5703-walk-' + [guid]::NewGuid().ToString('N'))
New-FmsFileDoItem -ItemType Directory -Path $scratch -Force | Out-Null

try {
    # --- 1. Live repo config coverage -----------------------------------------------------------
    $liveCfg = Read-WalkSectionsConfig -Path $sectionsConfigPath
    Assert-Equal -Label 'live config: schemaVersion is 1 and 10 sections declared' -Expected '1/10' `
        -Actual ("{0}/{1}" -f $liveCfg.schemaVersion, $liveCfg.sections.Count)

    $liveFlows = Get-DefaultSuiteFlowFiles -MaestroDir (Join-Path $repoRoot 'maestro')
    Assert-Equal -Label 'live config: default suite resolves 26 flows' -Expected 26 -Actual $liveFlows.Count

    $livePlan = Select-ChangedWalkFlows -RepoRoot $repoRoot -Config $liveCfg -ResolvedFlows $liveFlows -LastValidPass $null
    Assert-Equal -Label 'live config: zero unmapped default-suite flows' -Expected 0 -Actual $livePlan.unmappedFlows.Count

    $missingFlowFiles = 0
    $emptyPathSections = 0
    foreach ($sec in $liveCfg.sections) {
        foreach ($f in $sec.flows) {
            if (-not (Test-FmsFileDoPath -LiteralPath (Join-Path $repoRoot ($f -replace '/', '\')) -PathType Leaf)) {
                $missingFlowFiles++
            }
        }
        $expanded = Expand-WalkSectionFiles -RepoRoot $repoRoot -Patterns $sec.paths
        if ($expanded.Count -eq 0) { $emptyPathSections++ }
    }
    Assert-Equal -Label 'live config: all mapped flows exist on disk' -Expected 0 -Actual $missingFlowFiles
    Assert-Equal -Label 'live config: every section resolves at least one source or layout file' -Expected 0 -Actual $emptyPathSections

    # --- 2. Scratch fixture tree tests ----------------------------------------------------------
    $tree = Join-Path $scratch 'repo'
    $null = Write-TextFile -Root $tree -RelPath 'maestro/_shared/perms.yaml' -Content "- runFlow: ok"
    $null = Write-TextFile -Root $tree -RelPath 'maestro/config.yaml' -Content "flows: ['*']"
    $null = Write-TextFile -Root $tree -RelPath 'src/App.kt' -Content "class App"
    $flowA = Write-TextFile -Root $tree -RelPath 'maestro/smoke/a.yaml' -Content "- launchApp"
    $flowB = Write-TextFile -Root $tree -RelPath 'maestro/smoke/b.yaml' -Content "- launchApp"
    $null = Write-TextFile -Root $tree -RelPath 'src/a/FeatureA.kt' -Content "class FeatureA { val v = 1 }"
    $null = Write-TextFile -Root $tree -RelPath 'src/b/FeatureB.kt' -Content "class FeatureB { val v = 1 }"

    $cfgJson = [ordered]@{
        schemaVersion = 1
        globalPaths   = @('maestro/_shared', 'maestro/config.yaml', 'src/App.kt')
        sections      = @(
            [ordered]@{ id = 'sec-a'; description = 'A'; flows = @('maestro/smoke/a.yaml'); paths = @('src/a') },
            [ordered]@{ id = 'sec-b'; description = 'B'; flows = @('maestro/smoke/b.yaml'); paths = @('src/b') }
        )
    } | ConvertTo-Json -Depth 5
    $cfgPath = (Write-TextFile -Root $tree -RelPath 'maestro/walk-sections.json' -Content $cfgJson).FullName
    $cfg = Read-WalkSectionsConfig -Path $cfgPath
    $statePath = Join-Path $scratch 'last-valid-pass.json'

    # Case 1: first run with no state
    $p1 = Select-ChangedWalkFlows -RepoRoot $tree -Config $cfg -ResolvedFlows @($flowA, $flowB) -LastValidPass (Read-WalkLastValidPass -Path $statePath)
    Assert-Equal -Label 'initial run: selects both sections and carries none' -Expected '2/0/sec-a,sec-b' `
        -Actual ("{0}/{1}/{2}" -f $p1.flowsToRun.Count, $p1.carriedFlows.Count, (($p1.selectedSections | ForEach-Object { $_.id }) -join ','))

    # Case 2: record all passing, then re-run unchanged
    $r1 = [ordered]@{
        pass = $true; total = 2; failed = 0; skipped = 0; launcherMode = 'off'
        flows = @(
            [ordered]@{ flow = 'a.yaml'; pass = $true; status = 'pass'; log = 'a.log'; advisory = $null; flaky = $false },
            [ordered]@{ flow = 'b.yaml'; pass = $true; status = 'pass'; log = 'b.log'; advisory = $null; flaky = $false }
        )
    }
    $null = Update-WalkLastValidPass -StatePath $statePath -Plan $p1 -RunResult $r1 -Stamp 'stamp_01'
    $p2 = Select-ChangedWalkFlows -RepoRoot $tree -Config $cfg -ResolvedFlows @($flowA, $flowB) -LastValidPass (Read-WalkLastValidPass -Path $statePath)
    Assert-Equal -Label 'unchanged re-run: 0 fresh flows and 2 carried flows' -Expected '0/2/sec-a,sec-b' `
        -Actual ("{0}/{1}/{2}" -f $p2.flowsToRun.Count, $p2.carriedFlows.Count, (($p2.carriedSections | ForEach-Object { $_.id }) -join ','))
    Assert-Equal -Label 'unchanged re-run: carried flow carries stamp and carried=True' -Expected 'True/stamp_01' `
        -Actual ("{0}/{1}" -f $p2.carriedFlows[0].carried, $p2.carriedFlows[0].carriedFromStamp)

    # Case 3: edit section A source file
    $null = Write-TextFile -Root $tree -RelPath 'src/a/FeatureA.kt' -Content "class FeatureA { val v = 2 }"
    $p3 = Select-ChangedWalkFlows -RepoRoot $tree -Config $cfg -ResolvedFlows @($flowA, $flowB) -LastValidPass (Read-WalkLastValidPass -Path $statePath)
    Assert-Equal -Label 'source edit in A: runs only sec-a and carries sec-b' -Expected '1/1/sec-a/sec-b' `
        -Actual ("{0}/{1}/{2}/{3}" -f $p3.flowsToRun.Count, $p3.carriedFlows.Count, (($p3.selectedSections | ForEach-Object { $_.id }) -join ','), (($p3.carriedSections | ForEach-Object { $_.id }) -join ','))
    Assert-Equal -Label 'source edit in A: changedFiles names modified file' -Expected 'src/a/FeatureA.kt' `
        -Actual ($p3.selectedSections[0].changedFiles -join ',')

    # Refresh A pass, then edit flow B
    $r3 = [ordered]@{ pass = $true; total = 1; failed = 0; skipped = 0; launcherMode = 'off'
        flows = @([ordered]@{ flow = 'a.yaml'; pass = $true; status = 'pass'; log = 'a2.log'; advisory = $null; flaky = $false }) }
    $null = Update-WalkLastValidPass -StatePath $statePath -Plan $p3 -RunResult $r3 -Stamp 'stamp_02'

    # Case 4: edit flow B yaml
    $flowB = Write-TextFile -Root $tree -RelPath 'maestro/smoke/b.yaml' -Content "- launchApp`n- assertVisible: x"
    $p4 = Select-ChangedWalkFlows -RepoRoot $tree -Config $cfg -ResolvedFlows @($flowA, $flowB) -LastValidPass (Read-WalkLastValidPass -Path $statePath)
    Assert-Equal -Label 'flow edit in B: runs only sec-b and carries sec-a' -Expected '1/1/sec-b/sec-a' `
        -Actual ("{0}/{1}/{2}/{3}" -f $p4.flowsToRun.Count, $p4.carriedFlows.Count, (($p4.selectedSections | ForEach-Object { $_.id }) -join ','), (($p4.carriedSections | ForEach-Object { $_.id }) -join ','))

    # Refresh B pass, then edit global file
    $r4 = [ordered]@{ pass = $true; total = 1; failed = 0; skipped = 0; launcherMode = 'off'
        flows = @([ordered]@{ flow = 'b.yaml'; pass = $true; status = 'pass'; log = 'b2.log'; advisory = $null; flaky = $false }) }
    $null = Update-WalkLastValidPass -StatePath $statePath -Plan $p4 -RunResult $r4 -Stamp 'stamp_03'

    # Case 5: global input edit invalidates all sections
    $null = Write-TextFile -Root $tree -RelPath 'maestro/_shared/perms.yaml' -Content "- runFlow: updated"
    $p5 = Select-ChangedWalkFlows -RepoRoot $tree -Config $cfg -ResolvedFlows @($flowA, $flowB) -LastValidPass (Read-WalkLastValidPass -Path $statePath)
    Assert-Equal -Label 'global edit: invalidates all sections' -Expected '2/0/True' `
        -Actual ("{0}/{1}/{2}" -f $p5.flowsToRun.Count, $p5.carriedFlows.Count, $p5.globalChanged)

    # Case 6: partial failure (sec-a passes, sec-b fails) saves only sec-a
    $r5Partial = [ordered]@{
        pass = $false; total = 2; failed = 1; skipped = 0; launcherMode = 'off'
        flows = @(
            [ordered]@{ flow = 'a.yaml'; pass = $true; status = 'pass'; log = 'a3.log'; advisory = $null; flaky = $false },
            [ordered]@{ flow = 'b.yaml'; pass = $false; status = 'fail'; log = 'b3.log'; advisory = $null; flaky = $false }
        )
    }
    $null = Update-WalkLastValidPass -StatePath $statePath -Plan $p5 -RunResult $r5Partial -Stamp 'stamp_04'
    $p6 = Select-ChangedWalkFlows -RepoRoot $tree -Config $cfg -ResolvedFlows @($flowA, $flowB) -LastValidPass (Read-WalkLastValidPass -Path $statePath)
    Assert-Equal -Label 'partial fail: next run carries passed sec-a and re-runs failed sec-b' -Expected '1/1/sec-b/sec-a' `
        -Actual ("{0}/{1}/{2}/{3}" -f $p6.flowsToRun.Count, $p6.carriedFlows.Count, (($p6.selectedSections | ForEach-Object { $_.id }) -join ','), (($p6.carriedSections | ForEach-Object { $_.id }) -join ','))

    # Case 7: advisory failure is never recorded as valid pass
    $r6AdvFail = [ordered]@{
        pass = $false; total = 1; failed = 1; skipped = 0; launcherMode = 'off'
        flows = @([ordered]@{ flow = 'b.yaml'; pass = $false; status = 'fail'; log = 'b4.log'; advisory = 'network'; flaky = $false })
    }
    $null = Update-WalkLastValidPass -StatePath $statePath -Plan $p6 -RunResult $r6AdvFail -Stamp 'stamp_05'
    $p7 = Select-ChangedWalkFlows -RepoRoot $tree -Config $cfg -ResolvedFlows @($flowA, $flowB) -LastValidPass (Read-WalkLastValidPass -Path $statePath)
    Assert-Equal -Label 'advisory fail: section still re-runs on next pass' -Expected 'sec-b' `
        -Actual (($p7.selectedSections | ForEach-Object { $_.id }) -join ',')

    # Save B passing for remaining checks
    $r7Pass = [ordered]@{ pass = $true; total = 1; failed = 0; skipped = 0; launcherMode = 'off'
        flows = @([ordered]@{ flow = 'b.yaml'; pass = $true; status = 'pass'; log = 'b5.log'; advisory = $null; flaky = $false }) }
    $null = Update-WalkLastValidPass -StatePath $statePath -Plan $p7 -RunResult $r7Pass -Stamp 'stamp_06'

    # Case 8: PreviouslyFailed forces re-run even with matching files
    $p8 = Select-ChangedWalkFlows -RepoRoot $tree -Config $cfg -ResolvedFlows @($flowA, $flowB) -LastValidPass (Read-WalkLastValidPass -Path $statePath) -PreviouslyFailed @('a.yaml')
    Assert-Equal -Label 'PreviouslyFailed: forces sec-a to re-run while sec-b stays carried' -Expected '1/1/sec-a' `
        -Actual ("{0}/{1}/{2}" -f $p8.flowsToRun.Count, $p8.carriedFlows.Count, (($p8.selectedSections | ForEach-Object { $_.id }) -join ','))

    # Case 9: unmapped flow always runs
    $flowUnmapped = Write-TextFile -Root $tree -RelPath 'maestro/smoke/new_flow.yaml' -Content "- launchApp"
    $p9 = Select-ChangedWalkFlows -RepoRoot $tree -Config $cfg -ResolvedFlows @($flowA, $flowB, $flowUnmapped) -LastValidPass (Read-WalkLastValidPass -Path $statePath)
    Assert-Equal -Label 'unmapped flow: always selected alongside carried sections' -Expected '1/2/maestro/smoke/new_flow.yaml' `
        -Actual ("{0}/{1}/{2}" -f $p9.flowsToRun.Count, $p9.carriedFlows.Count, ($p9.unmappedFlows -join ','))

    # Case 10: -FullWalk forces all sections
    $p10 = Select-ChangedWalkFlows -RepoRoot $tree -Config $cfg -ResolvedFlows @($flowA, $flowB) -LastValidPass (Read-WalkLastValidPass -Path $statePath) -FullWalk
    Assert-Equal -Label 'FullWalk: runs all sections and carries 0' -Expected '2/0/full-walk' `
        -Actual ("{0}/{1}/{2}" -f $p10.flowsToRun.Count, $p10.carriedFlows.Count, $p10.mode)

    # Case 11: corrupt last-valid-pass.json safely falls back to null
    $corruptPath = (Write-TextFile -Root $tree -RelPath 'corrupt-state.json' -Content '{ broken json').FullName
    Assert-Equal -Label 'corrupt state: Read-WalkLastValidPass returns null' -Expected $true -Actual ($null -eq (Read-WalkLastValidPass -Path $corruptPath))

    # Case 12: Merge-CarriedFlowsIntoResult totals and duplicate guard
    $mergedOk = Merge-CarriedFlowsIntoResult -RunResult ([ordered]@{
        pass = $true; total = 1; failed = 0; skipped = 0; launcherMode = 'off'
        flows = @([ordered]@{ flow = 'a.yaml'; pass = $true; status = 'pass'; log = 'x.log' })
    }) -Plan $p8
    Assert-Equal -Label 'merge: combines fresh and carried flows cleanly' -Expected 'True/2/1/1/changed-only' `
        -Actual ("{0}/{1}/{2}/{3}/{4}" -f $mergedOk.pass, $mergedOk.total, $mergedOk.fresh, $mergedOk.carried, $mergedOk.walkSelection.mode)

    $dupThrew = $false
    try {
        $null = Merge-CarriedFlowsIntoResult -RunResult ([ordered]@{
            pass = $true; total = 1; failed = 0; skipped = 0; launcherMode = 'off'
            flows = @([ordered]@{ flow = 'b.yaml'; pass = $true; status = 'pass'; log = 'x.log' })
        }) -Plan $p8
    } catch { $dupThrew = $true }
    Assert-Equal -Label 'merge: rejects duplicate flow appearing in fresh and carried' -Expected $true -Actual $dupThrew

    # --- 3. CLI integration tests (no adb / no Maestro) -----------------------------------------
    $missingState = Join-Path $scratch 'cli-missing-last-valid.json'
    $listOut = & pwsh -NoProfile -File $runnerPath -Suite all -ChangedOnly -ListFlows -LastValidPassPath $missingState 2>&1
    Assert-Equal -Label 'CLI run-tests -ChangedOnly -ListFlows exits 0' -Expected 0 -Actual $LASTEXITCODE
    Assert-Equal -Label 'CLI run-tests -ChangedOnly -ListFlows prints 26 to run, 0 carried' -Expected $true `
        -Actual (($listOut -join "`n") -match '26 to run, 0 carried')

    # Seed live all-pass state in scratch and verify 0-flow carry-forward JSON output
    $seededState = Join-Path $scratch 'cli-seeded-last-valid.json'
    $seedFlows = @($liveFlows | ForEach-Object { [ordered]@{ flow = $_.Name; pass = $true; status = 'pass'; log = 'seed.log'; advisory = $null; flaky = $false } })
    $null = Update-WalkLastValidPass -StatePath $seededState -Plan $livePlan -RunResult ([ordered]@{ pass = $true; total = $seedFlows.Count; failed = 0; skipped = 0; flows = $seedFlows }) -Stamp 'seed_01'

    $zeroJsonRaw = & pwsh -NoProfile -File $runnerPath -Suite all -ChangedOnly -Json -LastValidPassPath $seededState 2>&1
    Assert-Equal -Label 'CLI run-tests -ChangedOnly -Json with all unchanged exits 0 without Maestro/adb' -Expected 0 -Actual $LASTEXITCODE
    $zeroJson = ($zeroJsonRaw | Where-Object { $_ -match '^\s*\{' } | Select-Object -First 1) | ConvertFrom-Json
    Assert-Equal -Label 'CLI run-tests zero-fresh JSON reports 26 carried and pass=True' -Expected 'True/26/26/0/26' `
        -Actual ("{0}/{1}/{2}/{3}/{4}" -f $zeroJson.pass, $zeroJson.total, $zeroJson.carried, $zeroJson.walkSelection.ranCount, $zeroJson.walkSelection.carriedCount)

    $halfOutDir = Join-Path $scratch 'half-out'
    $planOutRaw = & pwsh -NoProfile -File $halfPath -DeviceIds 'emulator-5554,emulator-5556' -SelfTestDeviceId 'emulator-5558' -PlanOnly -OutDir $halfOutDir -LastValidPassPath $missingState -Json 2>&1
    Assert-Equal -Label 'CLI prerelease-device-half -PlanOnly (cold) exits 0' -Expected 0 -Actual $LASTEXITCODE
    $planJson = ($planOutRaw | Where-Object { $_ -match '^\s*\{' } | Select-Object -First 1) | ConvertFrom-Json
    Assert-Equal -Label 'CLI prerelease-device-half -PlanOnly (cold) reports 26 fresh, 0 carried' -Expected 'changed-only/26/0/True' `
        -Actual ("{0}/{1}/{2}/{3}" -f $planJson.walkMode, $planJson.flowsToRun, $planJson.flowsCarried, (Test-FmsFileDoPath -LiteralPath $planJson.walkPlan))

    $planWarmRaw = & pwsh -NoProfile -File $halfPath -DeviceIds 'emulator-5554,emulator-5556' -SelfTestDeviceId 'emulator-5558' -PlanOnly -OutDir $halfOutDir -LastValidPassPath $seededState -Json 2>&1
    Assert-Equal -Label 'CLI prerelease-device-half -PlanOnly (warm) exits 0' -Expected 0 -Actual $LASTEXITCODE
    $planWarmJson = ($planWarmRaw | Where-Object { $_ -match '^\s*\{' } | Select-Object -First 1) | ConvertFrom-Json
    Assert-Equal -Label 'CLI prerelease-device-half -PlanOnly (warm) reports 0 fresh, 26 carried' -Expected 'changed-only/0/26' `
        -Actual ("{0}/{1}/{2}" -f $planWarmJson.walkMode, $planWarmJson.flowsToRun, $planWarmJson.flowsCarried)

    # Sibling last-failed.json beside -LastValidPassPath and explicit -LastFailedPath override
    $null = Write-TextFile -Root $scratch -RelPath 'last-failed.json' -Content '["stream_playback.yaml"]'
    $sibListOut = & pwsh -NoProfile -File $runnerPath -Suite all -ChangedOnly -ListFlows -LastValidPassPath $seededState 2>&1
    Assert-Equal -Label 'CLI run-tests reads sibling last-failed.json beside -LastValidPassPath' -Expected '0/True' `
        -Actual ("{0}/{1}" -f $LASTEXITCODE, (($sibListOut -join "`n") -match '1 to run, 25 carried'))

    $sibHalfRaw = & pwsh -NoProfile -File $halfPath -DeviceIds 'emulator-5554,emulator-5556' -SelfTestDeviceId 'emulator-5558' -PlanOnly -OutDir $halfOutDir -LastValidPassPath $seededState -Json 2>&1
    $sibHalfJson = ($sibHalfRaw | Where-Object { $_ -match '^\s*\{' } | Select-Object -First 1) | ConvertFrom-Json
    Assert-Equal -Label 'CLI prerelease-device-half reads sibling last-failed.json beside -LastValidPassPath' -Expected '0/changed-only/1/25' `
        -Actual ("{0}/{1}/{2}/{3}" -f $LASTEXITCODE, $sibHalfJson.walkMode, $sibHalfJson.flowsToRun, $sibHalfJson.flowsCarried)

    $cleanLastFailed = Join-Path $scratch 'clean-last-failed.json'
    $overrideJsonRaw = & pwsh -NoProfile -File $runnerPath -Suite all -ChangedOnly -Json -LastValidPassPath $seededState -LastFailedPath $cleanLastFailed 2>&1
    $overrideJson = ($overrideJsonRaw | Where-Object { $_ -match '^\s*\{' } | Select-Object -First 1) | ConvertFrom-Json
    Assert-Equal -Label 'CLI run-tests -LastFailedPath override ignores sibling last-failed.json' -Expected '0/True/26/26/0/26' `
        -Actual ("{0}/{1}/{2}/{3}/{4}/{5}" -f $LASTEXITCODE, $overrideJson.pass, $overrideJson.total, $overrideJson.carried, $overrideJson.walkSelection.ranCount, $overrideJson.walkSelection.carriedCount)

    $overrideHalfRaw = & pwsh -NoProfile -File $halfPath -DeviceIds 'emulator-5554,emulator-5556' -SelfTestDeviceId 'emulator-5558' -PlanOnly -OutDir $halfOutDir -LastValidPassPath $seededState -LastFailedPath $cleanLastFailed -Json 2>&1
    $overrideHalfJson = ($overrideHalfRaw | Where-Object { $_ -match '^\s*\{' } | Select-Object -First 1) | ConvertFrom-Json
    Assert-Equal -Label 'CLI prerelease-device-half -LastFailedPath override ignores sibling last-failed.json' -Expected '0/changed-only/0/26' `
        -Actual ("{0}/{1}/{2}/{3}" -f $LASTEXITCODE, $overrideHalfJson.walkMode, $overrideHalfJson.flowsToRun, $overrideHalfJson.flowsCarried)
}
finally {
    Remove-FmsFileDoItem -Path $scratch -Permanent -IgnoreErrors
}

Write-Host ""
Write-Host "maestro-walk-sections.tests: $(if ($script:failed -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($script:passed + $script:failed) skipped=0)"
if ($script:failed -gt 0) { exit 1 }
exit 0
