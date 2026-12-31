# Run-Tests.ps1 (S1463) - regression suite for scripts/builders/gradle-run-verdict.ps1.
#
# The defect being guarded: a dead Gradle test worker used to be reported with exit 1, the same code a
# genuine red test returns, so "nothing was proven" and "a test failed" were indistinguishable in the
# verdict. Two things get asserted, because a helper that only ever says yes proves nothing:
#   * it RECOGNISES the worker-death signature and repeats the run once,
#   * it SPARES an ordinary red test - no repeat, verdict passed straight through.
#
# Hermetic: no Gradle is invoked. Invoke-GradleRunWithRetry takes its runner as a script block exactly
# so the retry policy can be driven from crafted output here.
#
# Usage:  pwsh -NoProfile -File scripts/builders/gradle-run-verdict.tests/Run-Tests.ps1
#
# Exit codes:
#   0   all cases pass.
#   1   at least one case failed.

[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..' '..' '..')).Path
. (Join-Path $repoRoot 'scripts/builders/gradle-run-verdict.ps1')

$script:pass = 0
$script:fail = 0

function Assert-That([string]$name, [bool]$ok, [string]$detail) {
    if ($ok) {
        Write-Host "  PASS  $name" -ForegroundColor Green
        $script:pass++
    } else {
        Write-Host "  FAIL  $name -> $detail" -ForegroundColor Red
        $script:fail++
    }
}

# Verbatim from daemon-30316.out.log, 2026-08-07 - the shape this suite exists for.
$deathOutput = @(
    'Unexpected exception thrown.',
    "org.gradle.internal.remote.internal.MessageIOException: Could not write '/127.0.0.1:51595'.",
    'Caused by: java.io.IOException: Connection reset by peer',
    "> Task :app_v2:testStandardDebugUnitTest FAILED",
    "Process 'Gradle Test Executor 33' finished with non-zero exit value 10",
    'BUILD FAILED in 9s'
)

$genericDeathOutput = @(
    'Execution failed for task ":app_v2:testStandardDebugUnitTest".',
    '> Test process encountered an unexpected problem.'
)

$redTestOutput = @(
    'PermissionRegistryManifestParityTest > every declared permission is a registry row FAILED',
    '    java.lang.AssertionError: Declared with no registry row and no exemption:',
    '12 tests completed, 1 failed',
    'BUILD FAILED in 41s'
)

$greenOutput = @('BUILD SUCCESSFUL in 14s', '42 actionable tasks: 1 executed, 41 up-to-date')

Write-Host "gradle-run-verdict regression suite" -ForegroundColor Cyan

# --- detection -------------------------------------------------------------------------------
Assert-That 'detects the executor-exit-value death' `
(Test-GradleWorkerDeath -Lines $deathOutput) 'signature not recognised'

Assert-That 'detects the generic worker-problem death' `
(Test-GradleWorkerDeath -Lines $genericDeathOutput) 'signature not recognised'

Assert-That 'spares a red test' `
(-not (Test-GradleWorkerDeath -Lines $redTestOutput)) 'a failing test was read as a dead worker'

Assert-That 'spares a green run' `
(-not (Test-GradleWorkerDeath -Lines $greenOutput)) 'a passing run was read as a dead worker'

Assert-That 'spares empty output' `
(-not (Test-GradleWorkerDeath -Lines @())) 'empty output was read as a dead worker'

# Regression, observed on this helper's own first real run: PowerShell unrolls a single-element array
# when binding, so one blank output line arrives as the scalar '' and a Mandatory [string[]] threw
# mid-run - turning a working check into a crash. Each shape below is a real capture, not a curiosity.
foreach ($shape in @(
        @{ Name = 'single blank line'; Value = @('') },
        @{ Name = 'single real line'; Value = @('BUILD SUCCESSFUL in 3s') },
        @{ Name = 'null output'; Value = $null }
    )) {
    $threw = $false
    try { $null = Test-GradleWorkerDeath -Lines $shape.Value } catch { $threw = $true }
    Assert-That "binds $($shape.Name) without throwing" (-not $threw) 'parameter binding threw'
}

# The same shapes must survive the retry wrapper, which is where the crash actually surfaced.
$result = Invoke-GradleRunWithRetry -RunOnce {
    param([int]$Attempt)
    return [pscustomobject]@{ ExitCode = 1; Lines = @('') }
} -MaxAttempts 2

Assert-That 'retry wrapper survives single-blank-line output' `
($result.Attempts -eq 1 -and $result.ExitCode -eq 1 -and -not $result.WorkerDeath) `
"attempts=$($result.Attempts) exit=$($result.ExitCode)"

# --- retry policy ----------------------------------------------------------------------------
# A death that clears on the repeat is the common case: the run must end green, having run twice.
$attempts = 0
$result = Invoke-GradleRunWithRetry -RunOnce {
    param([int]$Attempt)
    $script:attempts = $Attempt
    if ($Attempt -eq 1) { return [pscustomobject]@{ ExitCode = 1; Lines = $deathOutput } }
    return [pscustomobject]@{ ExitCode = 0; Lines = $greenOutput }
} -MaxAttempts 2

Assert-That 'transient death retries and succeeds' `
($result.ExitCode -eq 0 -and $result.Attempts -eq 2 -and -not $result.WorkerDeath) `
"exit=$($result.ExitCode) attempts=$($result.Attempts) death=$($result.WorkerDeath)"

# A death on both attempts must stop at two - a third would only spend more time saying the same.
$result = Invoke-GradleRunWithRetry -RunOnce {
    param([int]$Attempt)
    return [pscustomobject]@{ ExitCode = 1; Lines = $deathOutput }
} -MaxAttempts 2

Assert-That 'persistent death stops at two attempts and reports no verdict' `
($result.Attempts -eq 2 -and $result.WorkerDeath) `
"attempts=$($result.Attempts) death=$($result.WorkerDeath)"

# A red test must NOT be retried - repeating it only doubles the wait for the same answer.
$result = Invoke-GradleRunWithRetry -RunOnce {
    param([int]$Attempt)
    return [pscustomobject]@{ ExitCode = 1; Lines = $redTestOutput }
} -MaxAttempts 2

Assert-That 'red test runs once and keeps its own verdict' `
($result.Attempts -eq 1 -and $result.ExitCode -eq 1 -and -not $result.WorkerDeath) `
"attempts=$($result.Attempts) exit=$($result.ExitCode) death=$($result.WorkerDeath)"

# A green run must not be retried either.
$result = Invoke-GradleRunWithRetry -RunOnce {
    param([int]$Attempt)
    return [pscustomobject]@{ ExitCode = 0; Lines = $greenOutput }
} -MaxAttempts 2

Assert-That 'green run runs once' `
($result.Attempts -eq 1 -and $result.ExitCode -eq 0) `
"attempts=$($result.Attempts) exit=$($result.ExitCode)"

# --- stale Kotlin incremental state (S2127) ----------------------------------------------------
# Verbatim from temp/check_fast_20260827_110848.log. The file named is a src/main consumer nobody
# edited; the class it cannot see had just moved into a flavor source set. Everything about this
# output reads as a source defect, which is exactly why it needs a signature of its own.
$staleIncrementalOutput = @(
    '> Task :app_v2:compileNoLegalDebugKotlin',
    ("e: file:///P:/ANDROID/FastMediaSorter_mob_v2/app_v2/src/main/java/com/sza/fastmediasorter/ui/" +
        "browse/managers/BrowseManagerInitializer.kt:118:53 Cannot access class 'ReviewRequestManager'. " +
        'Check your module classpath for missing or conflicting dependencies.'),
    "e: BrowseManagerInitializer.kt:390:42 Unresolved reference 'onSortOperationSuccess'.",
    '> Task :app_v2:compileNoLegalDebugKotlin FAILED',
    'BUILD FAILED in 1m 6s'
)

# A real compile error. It shares the "Unresolved reference" line with the fixture above and carries
# none of the classpath sentence - the discrimination this whole feature rests on.
$redCompileOutput = @(
    "e: BrowseFileOperationsManager.kt:88:31 Unresolved reference 'renameSelectedFile'.",
    '> Task :app_v2:compileStandardDebugKotlin FAILED',
    'BUILD FAILED in 21s'
)

Assert-That 'detects the stale-incremental-state signature' `
(Test-KotlinStaleIncrementalState -Lines $staleIncrementalOutput) 'signature not recognised'

Assert-That 'spares a genuine compile error' `
(-not (Test-KotlinStaleIncrementalState -Lines $redCompileOutput)) `
'an ordinary unresolved reference was read as stale incremental state'

Assert-That 'spares a green run' `
(-not (Test-KotlinStaleIncrementalState -Lines $greenOutput)) 'a passing run was read as stale state'

Assert-That 'spares a dead worker' `
(-not (Test-KotlinStaleIncrementalState -Lines $deathOutput)) 'a dead worker was read as stale state'

foreach ($shape in @(
        @{ Name = 'single blank line'; Value = @('') },
        @{ Name = 'null output'; Value = $null }
    )) {
    $threw = $false
    try { $null = Test-KotlinStaleIncrementalState -Lines $shape.Value } catch { $threw = $true }
    Assert-That "stale-state detector binds $($shape.Name) without throwing" (-not $threw) 'binding threw'
}

# The common case: clearing the state fixes it, so the run must end green having repaired exactly once.
$repairCalls = 0
$result = Invoke-GradleRunWithRetry -RunOnce {
    param([int]$Attempt)
    if ($Attempt -eq 1) { return [pscustomobject]@{ ExitCode = 1; Lines = $staleIncrementalOutput } }
    return [pscustomobject]@{ ExitCode = 0; Lines = $greenOutput }
} -MaxAttempts 2 -RepairStaleIncrementalState { $script:repairCalls++ }

Assert-That 'stale state is repaired once and the retry succeeds' `
($result.ExitCode -eq 0 -and $result.Attempts -eq 2 -and $repairCalls -eq 1 -and $result.StaleIncrementalState) `
"exit=$($result.ExitCode) attempts=$($result.Attempts) repairs=$repairCalls"

# A genuinely missing dependency looks identical on attempt 1 and survives the repair. It costs one
# extra compile and then reports its own verdict - it must never be repaired twice or hidden.
$repairCalls = 0
$result = Invoke-GradleRunWithRetry -RunOnce {
    param([int]$Attempt)
    return [pscustomobject]@{ ExitCode = 1; Lines = $staleIncrementalOutput }
} -MaxAttempts 2 -RepairStaleIncrementalState { $script:repairCalls++ }

Assert-That 'a failure surviving the repair keeps its own verdict' `
($result.ExitCode -eq 1 -and $result.Attempts -eq 2 -and $repairCalls -eq 1) `
"exit=$($result.ExitCode) attempts=$($result.Attempts) repairs=$repairCalls"

# A red compile must not be repaired at all - the repair costs a full non-incremental rebuild.
$repairCalls = 0
$result = Invoke-GradleRunWithRetry -RunOnce {
    param([int]$Attempt)
    return [pscustomobject]@{ ExitCode = 1; Lines = $redCompileOutput }
} -MaxAttempts 2 -RepairStaleIncrementalState { $script:repairCalls++ }

Assert-That 'a red compile is neither repaired nor retried' `
($result.Attempts -eq 1 -and $repairCalls -eq 0 -and -not $result.StaleIncrementalState) `
"attempts=$($result.Attempts) repairs=$repairCalls"

# Without the block the old behaviour must be untouched: one attempt, no repair, verdict passed through.
$result = Invoke-GradleRunWithRetry -RunOnce {
    param([int]$Attempt)
    return [pscustomobject]@{ ExitCode = 1; Lines = $staleIncrementalOutput }
} -MaxAttempts 2

Assert-That 'no repair block means the previous behaviour is unchanged' `
($result.Attempts -eq 1 -and $result.ExitCode -eq 1 -and -not $result.StaleIncrementalState) `
"attempts=$($result.Attempts) exit=$($result.ExitCode)"

# The repair is a flag, not a deletion, so it cannot be defeated by a daemon holding a file handle.
$repairArgs = @(Get-KotlinStaleIncrementalRepairArgs)
Assert-That 'the repair turns incremental compilation off for the retry' `
($repairArgs -contains '-Pkotlin.incremental=false') "args=$($repairArgs -join ' ')"

# --- fresh device artifact (S3094) -------------------------------------------------------------
# Dropping any one flag reopens a reuse channel that can ship a stale Hilt component, and the script
# would still parse green - so the exact set is asserted, not merely its presence.
$freshArgs = @(Get-FreshGeneratedArtifactBuildArgs)
$expectedFresh = @('--no-build-cache', '--rerun-tasks', '-Pkotlin.incremental=false')
Assert-That 'fresh artifact args are exactly the three reuse-disabling flags' `
((@(Compare-Object $freshArgs $expectedFresh).Count -eq 0) -and $freshArgs.Count -eq 3) `
"args=$($freshArgs -join ' ')"

Assert-That 'fresh artifact args leave configuration cache to the caller' `
(-not ($freshArgs -match 'configuration-cache')) "args=$($freshArgs -join ' ')"

$deviceBuilder = Get-FmsFileDoContent -LiteralPath (Join-Path $repoRoot 'scripts/builders/build-standard-device.ps1') -Raw
# S3290 moved the invocation from a bare `& $gradlew .. @freshArtifactArgs` splat into the progress
# watcher, which takes its argument vector as an array - so the assertion follows the args into that
# array instead of demanding the splat token. S3510 made the flags conditional on a full rebuild, so
# the assertion follows them into that branch: a full rebuild still hands them to Gradle.
Assert-That 'device builder passes the fresh artifact args to Gradle on a full rebuild' `
($deviceBuilder -match 'Get-FreshGeneratedArtifactBuildArgs' -and
    $deviceBuilder -match 'if \(\$fullRebuild\) \{\s*\$gradleArgs\s*=\s*\$baseGradleArgs \+ \$freshArtifactArgs') `
'build-standard-device.ps1 does not use the fresh artifact args on a full rebuild'

# --- JUnit report outcome (S1464) --------------------------------------------------------------
# Existence is not execution. Each fixture below is a report a gate might be handed; only one of them
# licenses the claim "the thing under test is wrong".
$sandbox = Join-Path $env:TEMP "gradle-run-verdict.tests.$PID"
New-FmsFileDoItem -ItemType Directory -Path $sandbox -Force | Out-Null

function New-Report([string]$name, [string]$body) {
    $p = Join-Path $sandbox $name
    (Write-FmsFileDoText ($p) ($body))
    return $p
}

try {
    # Verbatim shape from S1464 section 1: a dead worker leaves a fresh, well-formed, skipped report.
    $skippedReport = New-Report 'skipped.xml' @'
<?xml version="1.0" encoding="UTF-8"?>
<testsuite name="SettingsManifestExportTest" tests="1" skipped="1" failures="0" errors="0">
  <testcase name="committed manifest is fresh"><skipped/></testcase>
</testsuite>
'@
    $emptyReport = New-Report 'empty.xml' @'
<?xml version="1.0" encoding="UTF-8"?>
<testsuite name="SettingsManifestExportTest" tests="0" skipped="0" failures="0" errors="0"/>
'@
    $failedReport = New-Report 'failed.xml' @'
<?xml version="1.0" encoding="UTF-8"?>
<testsuite name="SettingsManifestExportTest" tests="1" skipped="0" failures="1" errors="0">
  <testcase name="committed manifest is fresh"><failure>manifest differs</failure></testcase>
</testsuite>
'@
    $greenReport = New-Report 'green.xml' @'
<?xml version="1.0" encoding="UTF-8"?>
<testsuite name="SettingsManifestExportTest" tests="1" skipped="0" failures="0" errors="0">
  <testcase name="committed manifest is fresh"/>
</testsuite>
'@

    # S3487: shape of the attached report - every test red on a native-library exception, no assertion reached.
    $infraReport = New-Report 'infra.xml' @'
<?xml version="1.0" encoding="UTF-8"?>
<testsuite name="SettingsManifestExportTest" tests="2" skipped="0" failures="2" errors="0">
  <testcase name="a"><failure message="x" type="java.lang.UnsatisfiedLinkError">nativeOpen</failure></testcase>
  <testcase name="b"><failure message="x" type="java.lang.UnsatisfiedLinkError">nativeOpen</failure></testcase>
</testsuite>
'@
    $assertReport = New-Report 'assert.xml' @'
<?xml version="1.0" encoding="UTF-8"?>
<testsuite name="SettingsManifestExportTest" tests="2" skipped="0" failures="2" errors="0">
  <testcase name="a"><failure message="x" type="java.lang.AssertionError">differs</failure></testcase>
  <testcase name="b"><failure message="x" type="java.lang.UnsatisfiedLinkError">nativeOpen</failure></testcase>
</testsuite>
'@

    $o = Get-JUnitSuiteOutcome -ReportPath $infraReport
    Assert-That 'environment-only failures carry zero assertion failures' `
    ($o.Failed -and $o.AssertionFailures -eq 0 -and ($o.FailureTypes -join ',') -eq 'java.lang.UnsatisfiedLinkError') `
        "failed=$($o.Failed) assertions=$($o.AssertionFailures) types=$($o.FailureTypes -join ',')"

    $o = Get-JUnitSuiteOutcome -ReportPath $assertReport
    Assert-That 'a typed assertion failure still counts as an assertion' `
    ($o.Failed -and $o.AssertionFailures -eq 1) "failed=$($o.Failed) assertions=$($o.AssertionFailures)"

    $o = Get-JUnitSuiteOutcome -ReportPath $failedReport
    Assert-That 'a typeless failure counts as an assertion' `
    ($o.AssertionFailures -eq 1) "assertions=$($o.AssertionFailures)"

    $o = Get-JUnitSuiteOutcome -ReportPath $skippedReport
    Assert-That 'skipped report does not count as executed' `
    (-not $o.Executed -and $o.Reason -match 'skipped') "executed=$($o.Executed) reason=$($o.Reason)"

    $o = Get-JUnitSuiteOutcome -ReportPath $emptyReport
    Assert-That 'empty report does not count as executed' `
    (-not $o.Executed -and $o.Reason -match 'no tests') "executed=$($o.Executed) reason=$($o.Reason)"

    $o = Get-JUnitSuiteOutcome -ReportPath $failedReport
    Assert-That 'genuine failure counts as executed and failed' `
    ($o.Executed -and $o.Failed) "executed=$($o.Executed) failed=$($o.Failed)"

    $o = Get-JUnitSuiteOutcome -ReportPath $greenReport
    Assert-That 'passing report counts as executed, not failed' `
    ($o.Executed -and -not $o.Failed) "executed=$($o.Executed) failed=$($o.Failed)"

    $o = Get-JUnitSuiteOutcome -ReportPath (Join-Path $sandbox 'does-not-exist.xml')
    Assert-That 'missing report does not count as executed' `
    (-not $o.Executed -and $o.Reason -eq 'report missing') "executed=$($o.Executed) reason=$($o.Reason)"
} finally {
    Remove-FmsFileDoItem -Path $sandbox -Permanent -IgnoreErrors
}

Write-Host ""
# The client exits while a descendant still owns stdout/stderr. An EOF-based capture would wait
# for that descendant; file redirection must report the client's own exit code immediately.
if ($IsWindows) {
    $captureSandbox = Join-Path $repoRoot "temp/scratch/gradle-capture-$PID"
    New-FmsFileDoItem -ItemType Directory -Path $captureSandbox -Force | Out-Null
    $descendantId = $null
    try {
        $fastBuilder = Get-FmsFileDoContent -LiteralPath (Join-Path $repoRoot 'scripts/builders/check-standard-fast.ps1') -Raw
        Assert-That 'the fast builder uses file capture for every attempt' `
            ($fastBuilder -match 'Invoke-GradleClientWithFileOutput' -and
                $fastBuilder -notmatch '& "\$projectRoot\\gradlew.bat"') 'fast builder still captures a native pipe'
        $pidPath = Join-Path $captureSandbox 'descendant.pid'
        $spawnerPath = Join-Path $captureSandbox 'spawn.ps1'
        $escapedPidPath = $pidPath.Replace("'", "''")
        @"
`$info = [System.Diagnostics.ProcessStartInfo]::new()
`$info.FileName = (Get-Process -Id `$PID).Path
`$info.UseShellExecute = `$false
`$info.CreateNoWindow = `$true
`$info.ArgumentList.Add('-NoProfile')
`$info.ArgumentList.Add('-Command')
`$info.ArgumentList.Add('Start-Sleep -Seconds 30')
`$descendant = [System.Diagnostics.Process]::Start(`$info)
[System.IO.File]::WriteAllText('$escapedPidPath', [string]`$descendant.Id)
`$descendant.Dispose()
"@ | Set-FmsFileDoContent -LiteralPath $spawnerPath -Encoding utf8
        $wrapperPath = Join-Path $captureSandbox 'fake gradlew.bat'
        @'
@echo off
echo argument="%~1"
echo empty=[%~2]
1>&2 echo fixture stderr
pwsh -NoProfile -File "%~dp0spawn.ps1"
echo BUILD SUCCESSFUL
<nul set /p "=unterminated"
exit /b %~3
'@ | Set-FmsFileDoContent -LiteralPath $wrapperPath -Encoding ascii
        $driverPath = Join-Path $captureSandbox 'driver.ps1'
        $helperPath = Join-Path $repoRoot 'scripts/builders/gradle-run-verdict.ps1'
        $logPath = Join-Path $captureSandbox 'client output.log'
        $resultPath = Join-Path $captureSandbox 'result.json'
        $driver = @'
param($Helper, $Wrapper, $Log, $Result, $Code)
. $Helper
$verdict = Invoke-GradleClientWithFileOutput -GradleWrapper $Wrapper `
    -Arguments @('space & percent%PATH% bang! caret^', '', $Code) -LogPath $Log
$verdict | ConvertTo-Json | Set-Content -LiteralPath $Result
'@
        $driver | Set-FmsFileDoContent -LiteralPath $driverPath -Encoding utf8
        foreach ($expectedExit in @(0, 7)) {
            $driverInfo = [System.Diagnostics.ProcessStartInfo]::new()
            $driverInfo.FileName = (Get-Process -Id $PID).Path
            $driverInfo.UseShellExecute = $false
            $driverInfo.CreateNoWindow = $true
            foreach ($token in @('-NoProfile', '-File', $driverPath, $helperPath, $wrapperPath,
                    $logPath, $resultPath, [string]$expectedExit)) {
                $driverInfo.ArgumentList.Add($token)
            }
            $driverProcess = [System.Diagnostics.Process]::Start($driverInfo)
            try {
                $returned = $driverProcess.WaitForExit(5000)
                if (Test-FmsFileDoPath -LiteralPath $pidPath) {
                    $descendantId = [int](Get-FmsFileDoContent -LiteralPath $pidPath -Raw)
                }
                Assert-That "client exit $expectedExit returns while output holder lives" $returned 'capture waited for EOF'
                if (-not $returned) { $driverProcess.Kill(); continue }
                $descendantId = [int](Get-FmsFileDoContent -LiteralPath $pidPath -Raw)
                $holder = Get-Process -Id $descendantId -ErrorAction SilentlyContinue
                Assert-That 'the inherited-output holder remains alive' ($null -ne $holder) 'holder exited or was killed'
                $captured = Get-FmsFileDoContent -LiteralPath $resultPath -Raw | ConvertFrom-Json
                Assert-That 'client exit code is preserved' ($captured.ExitCode -eq $expectedExit) "exit=$($captured.ExitCode)"
                Assert-That 'spaces and shell metacharacters stay literal' `
                    ($captured.Lines -contains 'argument="space & percent%PATH% bang! caret^"') 'argument was changed'
                Assert-That 'an empty argument survives' ($captured.Lines -contains 'empty=[]') 'empty argument lost'
                Assert-That 'stderr is captured with stdout' ($captured.Lines -contains 'fixture stderr') 'stderr lost'
                Assert-That 'an unterminated final line is captured' ($captured.Lines -contains 'unterminated') 'tail lost'
                Assert-That 'persistent log contains the verdict' `
                    ((Get-FmsFileDoContent -LiteralPath $logPath -Raw) -match 'BUILD SUCCESSFUL') 'log lost'
            }
            finally {
                $driverProcess.Dispose()
                if ($descendantId) {
                    Stop-Process -Id $descendantId -Force -ErrorAction SilentlyContinue
                    $descendantId = $null
                }
            }
        }

        # Reproduce the original native pipeline in isolation so its EOF wait cannot hang the suite.
        $legacyDriver = Join-Path $captureSandbox 'legacy.ps1'
        @'
param($Wrapper)
& $Wrapper 'plain' '' '0' 2>&1 | ForEach-Object { [string]$_ | Out-Null }
'@ | Set-FmsFileDoContent -LiteralPath $legacyDriver -Encoding utf8
        $legacyInfo = [System.Diagnostics.ProcessStartInfo]::new()
        $legacyInfo.FileName = (Get-Process -Id $PID).Path
        $legacyInfo.UseShellExecute = $false
        $legacyInfo.CreateNoWindow = $true
        foreach ($token in @('-NoProfile', '-File', $legacyDriver, $wrapperPath)) {
            $legacyInfo.ArgumentList.Add($token)
        }
        $legacyProcess = [System.Diagnostics.Process]::Start($legacyInfo)
        try {
            $legacyReturned = $legacyProcess.WaitForExit(3000)
            $descendantId = [int](Get-FmsFileDoContent -LiteralPath $pidPath -Raw)
            Assert-That 'the previous native pipeline reproduces the EOF wait' `
                (-not $legacyReturned) 'the native pipeline did not reproduce the wait'
        }
        finally {
            if (-not $legacyProcess.HasExited) { $legacyProcess.Kill() }
            $legacyProcess.Dispose()
            if ($descendantId) {
                Stop-Process -Id $descendantId -Force -ErrorAction SilentlyContinue
                $descendantId = $null
            }
        }
    }
    finally {
        if ($descendantId) { Stop-Process -Id $descendantId -Force -ErrorAction SilentlyContinue }
        Remove-FmsFileDoItem -Path $captureSandbox -Permanent -IgnoreErrors
    }
}

Write-Host "gradle-run-verdict.tests: $(if ($script:fail -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($script:pass + $script:fail) skipped=0)"
if ($script:fail -gt 0) { exit 1 }
exit 0
