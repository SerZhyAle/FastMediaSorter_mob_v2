<#
.SYNOPSIS
  S4249 pre-release sweep - the phone's device half on several emulators at once.

.DESCRIPTION
  Replaces steps 1.1, 1.4, 2, 3 and 3.5 of /spec-prerelease when two or more emulators are
  available. One build, the shard emulators prepared and configured in parallel, then the Maestro
  suite split into shards that run concurrently, one per shard emulator, while a separate
  self-test emulator runs the Room migration tests (.\a.ps1 fam) followed by the device self-test
  (run-device-selftest.ps1). The results come back in the shapes step 4 already reads: one merged
  maestro_suite_<stamp>.json (maestro/merge-shard-results.ps1) and one run_<stamp>.log.

  Roles: shard i on -DeviceIds[i], the self-test on -SelfTestDeviceId. Every id must be a sweep
  emulator (^emulator-\d+$) and the self-test device must not be a shard device - the migration run
  and the self-test end with the app uninstalled (lib/device-half-plan.ps1).

  Everything else runs as concurrent lanes (lib/device-half-lanes.ps1), each step starting the moment
  the steps it requires have passed:
    - shard lane i: prerelease-prepare.ps1 (shard 1 with the build; every other shard waits for that
      build and installs it with -SkipBuild - one Gradle build, never one per emulator), then
      prerelease-configure.ps1, then adb logcat -v threadtime *:V into run_<stamp>_<serial>.log
      (cleared first), then maestro/run-tests.ps1 -ShardIndex i -ShardCount n -Json into
      maestro_shard<i>_<stamp>.json. No shard starts before the one clear of the per-user Maestro
      session directory, which waits for every configure: a shard never clears it itself, because
      it would delete a sibling's live session.
    - self-test lane: .\a.ps1 fam then run-device-selftest.ps1. It waits only for every prepare,
      since fam rebuilds the APK the -SkipBuild prepares install. The self-test device gets no
      prepare or configure: fam installs its own build and the self-test provisions the device.
  Then the captures stop, the shards are merged, the shard captures are concatenated in shard order
  into run_<stamp>.log - the self-test device is left out, its instrumented tests throw by design and
  the single-device sweep never captured them - and the stage timings go to stages_<stamp>.json.

  A failed step skips every step that requires it (recorded with no exit code, folded as "could not
  verify"); independent lanes run on. Each child is given its device explicitly: nothing relies on
  single-device auto-detect.

  S5223: outside -SetupOnly the run refuses to start while the release-scope gates are running on this
  host, and marks itself as a device walk so the gates refuse to start beside it
  (lib/host-load-guard.ps1). Setup may overlap the gates; the walk may not.

  Step 2's UI checklist (.claude/reference/spec-prerelease.md "UI checklist") cannot run inside this
  script: run -SetupOnly, apply it on each shard device through the Maestro MCP server, then run
  again with -SkipSetup and the same -DeviceIds.

  Exit codes:
    0 - every shard flow passed (advisory and flaky outcomes are the verdict's business), the
        migration run and the self-test passed
    1 - content failure: a flow failed (runner/merge 3 - an advisory flow included; whether it
        blocks is the verdict's decision, step 4), a migration test failed (fam 1) or a self-test
        failed (1)
    2 - could not verify: bad device roles, the release-scope gates are running on this host, a setup
        stage failed, a runner or merge could not judge (runner 1/2/4/5, merge 2/4), the migration or
        self-test could not run, or a branch never ran

.PARAMETER DeviceIds
  Shard emulator serials, one shard per id (comma-separated string accepted).

.PARAMETER SelfTestDeviceId
  The emulator that runs the migration tests and the device self-test. Never a shard device.

.PARAMETER Suite
  maestro/run-tests.ps1 selection (default all).

.PARAMETER OutDir
  Directory for the merged result, the run log, the per-device captures, the child outputs and the
  stage timings (default temp/S0484, the sweep's evidence directory).

.PARAMETER Stamp
  File-name stamp shared by every artifact of this run (default yyyyMMdd_HHmmss now).

.PARAMETER SetupOnly
  Prepare and configure the shard devices, then exit (0 = every setup step passed, 2 = one did not).
  Nothing is judged and the self-test lane does not run.

.PARAMETER SkipSetup
  Skip prepare and configure: the shard devices were set up by an earlier -SetupOnly run. The
  self-test lane starts at once.

.PARAMETER Json
  Emit one JSON summary object instead of human-readable lines.

.PARAMETER FullWalk
  Force every section in maestro/walk-sections.json to run instead of selecting only changed
  sections since last-valid-pass.json (FMSAND-5703).

.PARAMETER PlanOnly
  Compute and write walk_plan_<Stamp>.json without claiming host-load markers, touching adb, or
  running any device lane.

.PARAMETER WalkSectionsPath
  Optional override path for walk-sections.json (default maestro/walk-sections.json).

.PARAMETER LastValidPassPath
  Optional override path for last-valid-pass.json (default temp/scratch/maestro/last-valid-pass.json).
  When supplied without -LastFailedPath, last-failed.json is resolved beside it rather than from
  temp/scratch/maestro so isolated runs stay self-contained.

.PARAMETER LastFailedPath
  Optional override path for last-failed.json (default temp/scratch/maestro/last-failed.json, or
  sibling last-failed.json beside -LastValidPassPath when -LastValidPassPath is supplied).

.EXAMPLE
  pwsh -NoProfile -File scripts/devtest/prerelease-device-half.ps1 -DeviceIds emulator-5554,emulator-5556 -SelfTestDeviceId emulator-5558
.EXAMPLE
  pwsh -NoProfile -File scripts/devtest/prerelease-device-half.ps1 -DeviceIds emulator-5554,emulator-5556 -SelfTestDeviceId emulator-5558 -PlanOnly -Json
.EXAMPLE
  pwsh -NoProfile -File scripts/devtest/prerelease-device-half.ps1 -DeviceIds emulator-5554,emulator-5556 -SelfTestDeviceId emulator-5558 -SetupOnly
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string[]]$DeviceIds,
    [Parameter(Mandatory)][string]$SelfTestDeviceId,
    [string]$Suite = 'all',
    [string]$OutDir,
    [string]$Stamp,
    [switch]$SetupOnly,
    [switch]$SkipSetup,
    [switch]$Json,
    [switch]$FullWalk,
    [switch]$PlanOnly,
    [string]$WalkSectionsPath,
    [string]$LastValidPassPath,
    [string]$LastFailedPath
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; Set-Alias -Name Find-FmsFileDoProgram -Value Get-Command }

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)

$RepoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
. (Join-Path $PSScriptRoot 'lib/device-half-plan.ps1')
. (Join-Path $PSScriptRoot 'lib/device-half-lanes.ps1')
. (Join-Path $PSScriptRoot 'lib/host-load-guard.ps1')
. (Join-Path $RepoRoot 'maestro/lib/flow-selection.ps1')
. (Join-Path $RepoRoot 'maestro/lib/walk-sections.ps1')

if (-not $OutDir) { $OutDir = Join-Path $RepoRoot 'temp/S0484' }
if (-not $Stamp) { $Stamp = (Get-Date).ToString('yyyyMMdd_HHmmss') }
$ChildDir = Join-Path $OutDir "device-half_$Stamp"
New-FmsFileDoItem -ItemType Directory -Path $ChildDir -Force | Out-Null

$pwshExe = (Get-Process -Id $PID).Path
$stages = [System.Collections.Generic.List[object]]::new()
$timingsPath = Join-Path $OutDir "stages_$Stamp.json"

function Write-Info {
    param([string]$Text, [string]$Color = 'White')
    if (-not $Json) { Write-Host $Text -ForegroundColor $Color }
}

function Get-Adb {
    foreach ($root in @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT)) {
        if ($root) { $c = Join-Path $root 'platform-tools\adb.exe'; if (Test-FmsFileDoPath $c) { return $c } }
    }
    $onPath = Find-FmsFileDoProgram adb -ErrorAction SilentlyContinue
    if ($onPath) { return $onPath.Source }
    $known = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
    if (Test-FmsFileDoPath $known) { return $known }
    return $null
}

function Get-PwshArgs {
    param([string]$Script, [string[]]$Rest)
    return @('-NoProfile', '-File', (Join-Path $RepoRoot $Script)) + $Rest
}

function Invoke-HalfLanes {
    param([object[]]$Lanes)
    return Invoke-Lanes -Lanes $Lanes -ChildDir $ChildDir -WorkingDirectory $RepoRoot -Stages $stages -Quiet:$Json
}
function Clear-MaestroSessions {
    foreach ($root in @($env:USERPROFILE, $env:HOME) | Where-Object { $_ } | ForEach-Object { Join-Path $_ '.maestro' }) {
        $sessions = Join-Path $root 'sessions'
        if (Test-FmsFileDoPath -Path $sessions -PathType Container) {
            Remove-FmsFileDoItem -Path $sessions -Permanent -IgnoreErrors
        }
    }
}

$summary = [ordered]@{
    exitCode         = $null
    stamp            = $Stamp
    shards           = @()
    selfTestDevice   = $SelfTestDeviceId
    mergedResult     = $null
    runLog           = $null
    timings          = $timingsPath
    walkPlan         = $null
    walkMode         = 'explicit-suite'
    flowsToRun       = $null
    flowsCarried     = 0
    selectedSections = @()
    carriedSections  = @()
    mergeExit        = $null
    migrationExit    = $null
    selfTestExit     = $null
}

function Complete-Half {
    param([int]$Code, [string]$Reason)
    Clear-HostLoadMarker -Role 'device-walk'
    Write-StageTimings -Stages @($stages) -Path $timingsPath | Out-Null
    $summary.exitCode = $Code
    if ($Reason) { $summary['reason'] = $Reason }
    if ($Json) { $summary | ConvertTo-Json -Depth 5 -Compress }
    else {
        Write-Host ("DEVICE-HALF exit {0} - merged={1} log={2} timings={3} migration={4} selftest={5}{6}" -f `
            $Code, $summary.mergedResult, $summary.runLog, $timingsPath, $summary.migrationExit, $summary.selfTestExit,
            $(if ($Reason) { " - $Reason" } else { '' }))
    }
    exit $Code
}

# ---------- 1. roles ----------
try {
    $roles = Resolve-DeviceRoles -DeviceIds $DeviceIds -SelfTestDeviceId $SelfTestDeviceId
} catch {
    Complete-Half -Code 2 -Reason $_.Exception.Message
}
if ($SetupOnly -and $SkipSetup) { Complete-Half -Code 2 -Reason '-SetupOnly and -SkipSetup exclude each other' }
if ($PlanOnly -and $SetupOnly) { Complete-Half -Code 2 -Reason '-PlanOnly and -SetupOnly exclude each other' }
$summary.shards = @($roles.Shards | ForEach-Object { [ordered]@{ index = $_.Index; device = $_.DeviceId } })
Write-Info ("ROLES shards: {0} | self-test: {1}" -f (($roles.Shards | ForEach-Object { "$($_.Index)=$($_.DeviceId)" }) -join ' '), $roles.SelfTestDeviceId) 'Cyan'

# ---------- 1b. walk section selection (FMSAND-5703) ----------
$maestroRoot = Join-Path $RepoRoot 'maestro'
$maestroLogDir = Join-Path $RepoRoot 'temp/scratch/maestro'
$effectiveSectionsPath = if ($WalkSectionsPath) { $WalkSectionsPath } else { Join-Path $maestroRoot 'walk-sections.json' }
$effectiveLastValidPath = if ($LastValidPassPath) { $LastValidPassPath } else { Join-Path $maestroLogDir 'last-valid-pass.json' }
# Keep last-failed.json beside a custom -LastValidPassPath so isolated callers do not inherit live failures.
$effectiveLastFailedPath = if ($LastFailedPath) {
    $LastFailedPath
} elseif ($LastValidPassPath) {
    $lastValidDir = Split-Path -Parent $LastValidPassPath
    if ($lastValidDir) {
        Join-Path $lastValidDir (Get-LastFailedFileName)
    } else {
        Join-Path $maestroLogDir (Get-LastFailedFileName)
    }
} else {
    Join-Path $maestroLogDir (Get-LastFailedFileName)
}
$effectiveLastFailedDir = Split-Path -Parent $effectiveLastFailedPath
if (-not $effectiveLastFailedDir) { $effectiveLastFailedDir = $maestroLogDir }
$walkPlan = $null
if ($Suite.ToLower() -eq 'all') {
    $resolvedAllFlows = Get-DefaultSuiteFlowFiles -MaestroDir $maestroRoot
    $walkCfg = Read-WalkSectionsConfig -Path $effectiveSectionsPath
    $lastValidDoc = if ($FullWalk) { $null } else { Read-WalkLastValidPass -Path $effectiveLastValidPath }
    $previouslyFailed = @()
    $lastFailedPath = $effectiveLastFailedPath
    if (Test-FmsFileDoPath -LiteralPath $lastFailedPath -PathType Leaf) {
        try {
            $previouslyFailed = @((Get-FmsFileDoContent -LiteralPath $lastFailedPath -Raw | ConvertFrom-Json) | ForEach-Object { [string]$_ })
        } catch {
            $previouslyFailed = @()
        }
    }
    $walkPlan = Select-ChangedWalkFlows -RepoRoot $RepoRoot -Config $walkCfg -ResolvedFlows $resolvedAllFlows `
        -LastValidPass $lastValidDoc -PreviouslyFailed $previouslyFailed -FullWalk:$FullWalk
    $summary.walkMode = $walkPlan.mode
    $summary.flowsToRun = $walkPlan.flowsToRun.Count
    $summary.flowsCarried = $walkPlan.carriedFlows.Count
    $summary.selectedSections = @($walkPlan.selectedSections | ForEach-Object { $_.id })
    $summary.carriedSections = @($walkPlan.carriedSections | ForEach-Object { $_.id })

    $walkPlanPath = Join-Path $OutDir ("walk_plan_{0}.json" -f $Stamp)
    $walkPlanPayload = [ordered]@{
        schemaVersion      = 1
        stamp              = $Stamp
        mode               = $walkPlan.mode
        flowsToRunCount    = $walkPlan.flowsToRun.Count
        carriedCount       = $walkPlan.carriedFlows.Count
        flowsToRun         = @($walkPlan.flowsToRun | ForEach-Object { ConvertTo-WalkRelativePath -RepoRoot $RepoRoot -Path $_.FullName })
        globalChanged      = [bool]$walkPlan.globalChanged
        globalChangedFiles = @($walkPlan.globalChangedFiles)
        selectedSections   = @($walkPlan.selectedSections)
        carriedSections    = @($walkPlan.carriedSections)
        unmappedFlows      = @($walkPlan.unmappedFlows)
    }
    Set-FmsFileDoContent -LiteralPath $walkPlanPath -Encoding utf8NoBOM -Value ($walkPlanPayload | ConvertTo-Json -Depth 8)
    $summary.walkPlan = $walkPlanPath
    Write-Info ("WALK-PLAN mode={0} fresh={1} carried={2} plan={3}" -f $walkPlan.mode, $walkPlan.flowsToRun.Count, $walkPlan.carriedFlows.Count, $walkPlanPath) 'Cyan'
}

if ($PlanOnly) {
    Complete-Half -Code 0 -Reason "plan only - mode=$($summary.walkMode) fresh=$($summary.flowsToRun) carried=$($summary.flowsCarried)"
}

if (-not $SetupOnly) {
    # S5223: the walk is marked before the gates are looked for, so two starts cannot both pass.
    Set-HostLoadMarker -Role 'device-walk' | Out-Null
    $gates = Get-LiveHostLoadMarker -Role 'release-gates'
    if ($gates) {
        Complete-Half -Code 2 -Reason "the release-scope gates are running on this host (pid $($gates.pid)); let them finish, then start the device walk"
    }
}

# ---------- 2. the lanes ----------
# One call, so independent work overlaps instead of waiting at stage boundaries:
#   shard lane i : prepare (shard 1 builds, the rest wait for that build and -SkipBuild) -> configure
#                  -> start this device's capture -> its Maestro shard, which waits for the one
#                  session clear, which waits for every configure.
#   self-test    : the migration run, then the device self-test. It waits only for every prepare,
#                  because fam rebuilds the debug APK the -SkipBuild prepares are installing. The
#                  self-test device needs no prepare or configure of its own: fam installs its own
#                  build and run-device-selftest.ps1 provisions the device itself.
$adb = Get-Adb
if (-not $adb) { Complete-Half -Code 2 -Reason 'adb not found - no log capture, so no verdict could rest on this run' }

$zeroFreshWalk = (-not $SetupOnly) -and ($null -ne $walkPlan) -and ($walkPlan.flowsToRun.Count -eq 0) -and ($walkPlan.carriedFlows.Count -gt 0)
$activeShards = @($roles.Shards)
$flowListPath = $null
if (-not $SetupOnly -and $null -ne $walkPlan) {
    if ($zeroFreshWalk) {
        $activeShards = @()
    } else {
        $activeCount = [Math]::Min($roles.Shards.Count, $walkPlan.flowsToRun.Count)
        $activeShards = @($roles.Shards | Select-Object -First $activeCount)
        $flowListPath = Join-Path $ChildDir 'selected-flows.txt'
        $selectedRelLines = @($walkPlan.flowsToRun | ForEach-Object { ConvertTo-WalkRelativePath -RepoRoot $RepoRoot -Path $_.FullName })
        Set-FmsFileDoContent -LiteralPath $flowListPath -Value $selectedRelLines -Encoding utf8NoBOM
    }
    $summary.shards = @($activeShards | ForEach-Object { [ordered]@{ index = $_.Index; device = $_.DeviceId } })
}

$shardDevices = @($activeShards | ForEach-Object { $_.DeviceId })
$firstDevice = if ($shardDevices.Count -gt 0) { $shardDevices[0] } else { $null }
$prepareNames = @($shardDevices | ForEach-Object { "prepare-$_" })
$configureNames = @($shardDevices | ForEach-Object { "configure-$_" })
$captures = [System.Collections.Generic.List[object]]::new()
$shardOut = @{}

function New-CaptureAction {
    param([string]$Device)
    $adbExe = $adb
    $out = $OutDir
    $child = $ChildDir
    $stampText = $Stamp
    $sink = $captures
    return {
        & $adbExe -s $Device logcat -c *> $null
        $capFile = Join-Path $out ("run_{0}_{1}.log" -f $stampText, $Device)
        $capErr = Join-Path $child ("logcat_{0}.err" -f $Device)
        $cap = Start-Process -FilePath $adbExe -ArgumentList @('-s', $Device, 'logcat', '-v', 'threadtime', '*:V') -NoNewWindow -PassThru `
            -RedirectStandardOutput $capFile -RedirectStandardError $capErr
        $sink.Add([pscustomobject]@{ Device = $Device; Process = $cap; File = $capFile })
        return 0
    }.GetNewClosure()
}

$lanes = @()
$activeShardTotal = $activeShards.Count
foreach ($shard in $activeShards) {
    $d = $shard.DeviceId
    $steps = @()
    if (-not $SkipSetup) {
        if ($d -eq $firstDevice) {
            $steps += [pscustomobject]@{ Name = "prepare-$d"; Device = $d
                Arguments = (Get-PwshArgs 'scripts/devtest/prerelease-prepare.ps1' @('-DeviceId', $d, '-Json')) }
        }
        else {
            $steps += [pscustomobject]@{ Name = "prepare-$d"; Device = $d; Requires = @("prepare-$firstDevice")
                Arguments = (Get-PwshArgs 'scripts/devtest/prerelease-prepare.ps1' @('-DeviceId', $d, '-SkipBuild', '-Json')) }
        }
        $steps += [pscustomobject]@{ Name = "configure-$d"; Device = $d; Requires = @("prepare-$d")
            Arguments = (Get-PwshArgs 'scripts/devtest/prerelease-configure.ps1' @('-DeviceId', $d, '-Json')) }
    }
    if (-not $SetupOnly) {
        if ($d -eq $firstDevice) {
            # A shard never clears the shared Maestro session directory (it would delete a sibling's
            # live session), so it is cleared once here, before any shard starts.
            $steps += [pscustomobject]@{ Name = 'sessions-clear'; Device = $d
                Requires = $(if ($SkipSetup) { $null } else { $configureNames })
                Action = { Clear-MaestroSessions; return 0 } }
        }
        $steps += [pscustomobject]@{ Name = "capture-$d"; Device = $d
            Requires = $(if ($SkipSetup) { $null } else { @("configure-$d") })
            Action = (New-CaptureAction -Device $d) }
        $resultFile = Join-Path $OutDir ("maestro_shard{0}_{1}.json" -f $shard.Index, $Stamp)
        $shardOut[$shard.Index] = $resultFile
        # The runner prints its -Json object on stdout; this wrapper writes it to the shard file so
        # the child's console stream and its result stay apart.
        $runnerArgStr = if ($flowListPath) {
            "-FlowListFile '{0}'" -f $flowListPath
        } else {
            "-Suite '{0}'" -f $Suite
        }
        if ($LastFailedPath -or $LastValidPassPath) {
            $runnerArgStr += (" -LastFailedPath '{0}'" -f $effectiveLastFailedPath)
        }
        $wrapper = "& '{0}' {1} -DeviceId '{2}' -ShardIndex {3} -ShardCount {4} -Json | Set-Content -LiteralPath '{5}' -Encoding utf8NoBOM; exit `$LASTEXITCODE" -f `
            (Join-Path $RepoRoot 'maestro/run-tests.ps1'), $runnerArgStr, $d, $shard.Index, $activeShardTotal, $resultFile
        $steps += [pscustomobject]@{ Name = "shard$($shard.Index)"; Device = $d; Requires = @('sessions-clear', "capture-$d")
            Arguments = @('-NoProfile', '-Command', $wrapper) }
    }
    $lanes += , $steps
}
if (-not $SetupOnly) {
    $selfTest = $roles.SelfTestDeviceId
    $migRequires = if ($SkipSetup -or $prepareNames.Count -eq 0) { $null } else { $prepareNames }
    $lanes += , @(
        # FMS_LOCK_BLOCK: fam is gradle-backed; the build prepare may still hold Build.Phone, and a
        # busy domain must queue it, not refuse it.
        [pscustomobject]@{ Name = 'migration'; Device = $selfTest; Env = @{ FMS_LOCK_BLOCK = '1' }
            Requires = $migRequires
            Arguments = (Get-PwshArgs 'a.ps1' @('fam', '-DeviceId', $selfTest)) },
        [pscustomobject]@{ Name = 'selftest'; Device = $selfTest
            Arguments = (Get-PwshArgs 'scripts/devtest/run-device-selftest.ps1' @('-DeviceId', $selfTest)) }
    )
}

$laneStart = Get-Date
try {
    $codes = Invoke-HalfLanes -Lanes $lanes
}
finally {
    foreach ($c in $captures) {
        if (-not $c.Process.HasExited) { Stop-FmsFileDoProcess -ProcessId $c.Process.Id -Name ([string]$c.Process.ProcessName) -Quiet }
    }
}
$stages.Add((New-StageRecord -Name 'device-half-total' -Device $null -Start $laneStart -End (Get-Date) -Exit $null))

$setupCodes = @()
if (-not $SkipSetup -and $activeShards.Count -gt 0) {
    $setupCodes = @(@($prepareNames) + @($configureNames) | ForEach-Object { $codes[$_] })
}
if ($SetupOnly) {
    $setupCode = Get-HalfExitCode -SetupCodes $setupCodes -RunnerCodes @(0) -MergeCode 0 -MigrationCode 0 -SelfTestCode 0
    Complete-Half -Code $setupCode -Reason $(if ($setupCode -eq 0) { 'setup only - shard devices prepared and configured, nothing judged' } else { 'setup failed' })
}

# ---------- 3. merge, one run log ----------
$summary.migrationExit = $codes['migration']
$summary.selfTestExit = $codes['selftest']
$merged = Join-Path $OutDir "maestro_suite_$Stamp.json"
$runLog = Join-Path $OutDir "run_$Stamp.log"

if ($zeroFreshWalk) {
    $emptyBase = [ordered]@{
        pass         = $true
        total        = 0
        failed       = 0
        skipped      = 0
        reason       = 'all sections unchanged since last valid pass'
        launcherMode = 'unknown'
        flows        = @()
    }
    $enriched = Merge-CarriedFlowsIntoResult -RunResult $emptyBase -Plan $walkPlan
    Set-FmsFileDoContent -LiteralPath $merged -Encoding utf8NoBOM -Value ($enriched | ConvertTo-Json -Depth 8 -Compress)
    $summary.mergedResult = $merged
    $summary.mergeExit = 0
    Set-FmsFileDoContent -LiteralPath $runLog -Encoding utf8NoBOM -Value (
        "prerelease-device-half: 0 fresh Maestro flows; $($walkPlan.carriedFlows.Count) carried from last valid pass ($Stamp)"
    )
    $summary.runLog = $runLog
    $code = Get-HalfExitCode -SetupCodes $setupCodes -RunnerCodes @(0) -MergeCode 0 -MigrationCode $codes['migration'] -SelfTestCode $codes['selftest']
    Complete-Half -Code $code
}

$runnerCodes = @($activeShards | ForEach-Object { $codes["shard$($_.Index)"] })

$mergeStart = Get-Date
$mergeInputs = @($activeShards | ForEach-Object { $shardOut[$_.Index] }) -join ','
$mergeArgs = @('-NoProfile', '-File', (Join-Path $RepoRoot 'maestro/merge-shard-results.ps1'), '-Inputs', $mergeInputs, '-Output', $merged, '-ExpectedCount', $activeShards.Count)
if ($LastFailedPath -or $LastValidPassPath) {
    $mergeArgs += @('-LastFailedDir', $effectiveLastFailedDir)
}
& $pwshExe @mergeArgs *> (Join-Path $ChildDir 'merge.out')
$mergeCode = $LASTEXITCODE
$stages.Add((New-StageRecord -Name 'merge' -Device $null -Start $mergeStart -End (Get-Date) -Exit $mergeCode))
$summary.mergeExit = $mergeCode
if (Test-FmsFileDoPath -LiteralPath $merged) {
    if ($null -ne $walkPlan -and $mergeCode -in @(0, 3)) {
        $mergedObj = Get-FmsFileDoContent -LiteralPath $merged -Raw -Encoding utf8NoBOM | ConvertFrom-Json
        $enriched = Merge-CarriedFlowsIntoResult -RunResult $mergedObj -Plan $walkPlan
        Set-FmsFileDoContent -LiteralPath $merged -Encoding utf8NoBOM -Value ($enriched | ConvertTo-Json -Depth 8 -Compress)
        $null = Update-WalkLastValidPass -StatePath $effectiveLastValidPath -Plan $walkPlan -RunResult $enriched -Stamp $Stamp
    }
    $summary.mergedResult = $merged
}

# The run log step 4's verdict and log audit already read: the shard devices in shard order. The
# self-test device is left out on purpose - its instrumented tests throw by design, and the
# single-device sweep never captured them either. A pid shared by two shard devices can only add
# findings to the audit, never hide one.
Set-FmsFileDoContent -LiteralPath $runLog -Value $null -Encoding utf8NoBOM
foreach ($device in $shardDevices) {
    $capFile = Join-Path $OutDir ("run_{0}_{1}.log" -f $Stamp, $device)
    if (Test-FmsFileDoPath -LiteralPath $capFile) {
        Get-Content -LiteralPath $capFile -ReadCount 5000 | Add-Content -LiteralPath $runLog -Encoding utf8NoBOM
    }
}
$summary.runLog = $runLog

$code = Get-HalfExitCode -SetupCodes $setupCodes -RunnerCodes $runnerCodes -MergeCode $mergeCode -MigrationCode $codes['migration'] -SelfTestCode $codes['selftest']
Complete-Half -Code $code
