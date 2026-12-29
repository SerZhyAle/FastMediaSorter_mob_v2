#requires -Version 7.0
<#
.SYNOPSIS
    S2326: tests for scripts/quality/lib/gate-pool.ps1 - the closure's read-only gate pool.

.DESCRIPTION
    The pool's whole safety argument is that a consumed entry runs the same command the call site
    would have run inline, and that a key nobody started still runs. Both are asserted here against
    a real child process, because a pool that silently skipped a gate would report a green closure
    over a check that never executed.

.NOTES
    Exit codes (CLAUDE.md Rule 7):
      0  every test passed.
      1  at least one test failed.
#>
[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

$script:pass = 0
$script:fail = 0

function Test-Case([string]$Name, [scriptblock]$Body) {
    try {
        & $Body
        $script:pass++
        Write-Host "  PASS  $Name" -ForegroundColor Green
    }
    catch {
        $script:fail++
        Write-Host "  FAIL  $Name - $($_.Exception.Message)" -ForegroundColor Red
    }
}

function Assert-Equal($Expected, $Actual, [string]$What) {
    if ($Expected -ne $Actual) { throw "$What - expected: $Expected | actual: $Actual" }
}

$repoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$pwsh = (Get-Process -Id $PID).Path
. (Join-Path $repoRoot 'scripts/quality/lib/gate-pool.ps1')

$echoScript = Join-Path ([System.IO.Path]::GetTempPath()) ("gate-pool-probe-{0}.ps1" -f $PID)
@'
param([string]$Tag, [int]$Code = 0)
Write-Host "probe:$Tag"
exit $Code
'@ | Set-FmsFileDoContent -LiteralPath $echoScript -Encoding UTF8

try {
    Test-Case 'a pooled gate returns the child output and exit code' {
        $argv = @('-NoProfile', '-File', $echoScript, '-Tag', 'pooled', '-Code', '0')
        Start-PooledGate @argv
        $out = Invoke-GateChild @argv 6>&1 | Out-String
        Assert-Equal 0 $LASTEXITCODE 'exit code of a pooled pass'
        if ($out -notmatch 'probe:pooled') { throw "child output missing - got: $out" }
    }

    Test-Case 'a pooled gate reports its own elapsed time, not the wait' {
        $argv = @('-NoProfile', '-File', $echoScript, '-Tag', 'timed', '-Code', '0')
        Reset-PooledElapsedMs
        Start-PooledGate @argv
        Invoke-GateChild @argv 6>&1 | Out-Null
        $elapsed = Get-PooledElapsedMs
        if ($null -eq $elapsed) { throw 'the pooled run recorded no elapsed time' }
        if ($elapsed -le 0) { throw "elapsed must be positive - actual: $elapsed" }
    }

    Test-Case 'a non-zero child exit survives the pool' {
        $argv = @('-NoProfile', '-File', $echoScript, '-Tag', 'red', '-Code', '3')
        Start-PooledGate @argv
        Invoke-GateChild @argv 6>&1 | Out-Null
        Assert-Equal 3 $LASTEXITCODE 'exit code of a pooled failure'
    }

    Test-Case 'a key that was never pooled still runs inline' {
        $argv = @('-NoProfile', '-File', $echoScript, '-Tag', 'inline', '-Code', '4')
        Reset-PooledElapsedMs
        $out = Invoke-GateChild @argv 2>&1 | Out-String
        Assert-Equal 4 $LASTEXITCODE 'exit code of an inline run'
        if ($out -notmatch 'probe:inline') { throw "inline child output missing - got: $out" }
        if ($null -ne (Get-PooledElapsedMs)) { throw 'an inline run must not report a pooled elapsed time' }
    }

    Test-Case 'consuming an entry twice runs it again rather than returning nothing' {
        $argv = @('-NoProfile', '-File', $echoScript, '-Tag', 'twice', '-Code', '0')
        Start-PooledGate @argv
        Invoke-GateChild @argv 6>&1 | Out-Null
        $out = Invoke-GateChild @argv 2>&1 | Out-String
        Assert-Equal 0 $LASTEXITCODE 'exit code of the second consume'
        if ($out -notmatch 'probe:twice') { throw "second consume produced no output - got: $out" }
    }

    $ledger = Join-Path ([System.IO.Path]::GetTempPath()) ("gate-replay-probe-{0}.jsonl" -f $PID)
    $marker = Join-Path ([System.IO.Path]::GetTempPath()) ("gate-replay-marker-{0}.txt" -f $PID)
    $countingScript = Join-Path ([System.IO.Path]::GetTempPath()) ("gate-replay-count-{0}.ps1" -f $PID)
    @'
param([string]$Marker, [int]$Code = 0)
Add-Content -LiteralPath $Marker -Value 'ran'
Write-Host "count:$Code"
exit $Code
'@ | Set-FmsFileDoContent -LiteralPath $countingScript -Encoding UTF8
    function Get-RunCount { if (Test-FmsFileDoPath -LiteralPath $marker) { @(Get-FmsFileDoContent -LiteralPath $marker).Count } else { 0 } }
    function Reset-ReplayProbe {
        Remove-FmsFileDoItem -Path $ledger, $marker -Permanent -IgnoreErrors
        $env:FMS_GATE_REPLAY_LEDGER = $ledger
        $env:FMS_GATE_REPLAY_CHUNK = '1/2'
    }

    Test-Case 'a recorded pass replays without running the child again' {
        Reset-ReplayProbe
        $argv = @('-NoProfile', '-File', $countingScript, '-Marker', $marker, '-Code', '0')
        Invoke-GateChild @argv 6>&1 | Out-Null
        $env:FMS_GATE_REPLAY_CHUNK = '2/2'
        Start-PooledGate @argv
        $out = Invoke-GateChild @argv 6>&1 | Out-String
        Assert-Equal 0 $LASTEXITCODE 'exit code of the replay'
        Assert-Equal 1 (Get-RunCount) 'child runs across two chunks'
        if ($out -notmatch 'count:0') { throw "replay did not print the recorded output - got: $out" }
        if ($out -notmatch 'replayed: chunk 1/2') { throw "replay did not name its chunk - got: $out" }
        if ($null -eq $script:GateReplayHit) { throw 'the replay did not mark the call site' }
    }

    Test-Case 'a recorded failure replays with its exit code' {
        Reset-ReplayProbe
        $argv = @('-NoProfile', '-File', $countingScript, '-Marker', $marker, '-Code', '1')
        Invoke-GateChild @argv 6>&1 | Out-Null
        Invoke-GateChild @argv 6>&1 | Out-Null
        Assert-Equal 1 $LASTEXITCODE 'exit code of the replayed failure'
        Assert-Equal 1 (Get-RunCount) 'child runs'
    }

    Test-Case 'an unverified exit is never replayed' {
        Reset-ReplayProbe
        $argv = @('-NoProfile', '-File', $countingScript, '-Marker', $marker, '-Code', '2')
        Invoke-GateChild @argv 6>&1 | Out-Null
        Invoke-GateChild @argv 6>&1 | Out-Null
        Assert-Equal 2 (Get-RunCount) 'child runs after exit 2'
    }

    Test-Case 'a reset ledger runs the child again' {
        Reset-ReplayProbe
        $argv = @('-NoProfile', '-File', $countingScript, '-Marker', $marker, '-Code', '0')
        Invoke-GateChild @argv 6>&1 | Out-Null
        Reset-GateReplayLedger
        Invoke-GateChild @argv 6>&1 | Out-Null
        Assert-Equal 2 (Get-RunCount) 'child runs across a reset'
    }

    Test-Case 'without a ledger nothing is recorded or replayed' {
        Reset-ReplayProbe
        Remove-Item Env:FMS_GATE_REPLAY_LEDGER -ErrorAction SilentlyContinue
        $argv = @('-NoProfile', '-File', $countingScript, '-Marker', $marker, '-Code', '0')
        Invoke-GateChild @argv 6>&1 | Out-Null
        Invoke-GateChild @argv 6>&1 | Out-Null
        Assert-Equal 2 (Get-RunCount) 'child runs with no ledger'
        if (Test-FmsFileDoPath -LiteralPath $ledger) { throw 'a ledger file was written with no ledger configured' }
    }
    Remove-Item Env:FMS_GATE_REPLAY_LEDGER, Env:FMS_GATE_REPLAY_CHUNK -ErrorAction SilentlyContinue
    Remove-FmsFileDoItem -Path $ledger, $marker, $countingScript -Permanent -IgnoreErrors

    Test-Case 'Stop-GatePool leaves no job behind' {
        $argv = @('-NoProfile', '-File', $echoScript, '-Tag', 'abandoned', '-Code', '0')
        Start-PooledGate @argv
        Stop-GatePool
        Reset-PooledElapsedMs
        $out = Invoke-GateChild @argv 2>&1 | Out-String
        if ($out -notmatch 'probe:abandoned') { throw "the cleared key did not fall back to an inline run - got: $out" }
        if ($null -ne (Get-PooledElapsedMs)) { throw 'a cleared key must not resolve to a pooled result' }
    }
}
finally {
    Stop-GatePool
    Remove-FmsFileDoItem -Path $echoScript -Permanent -IgnoreErrors
}

Write-Host "gate-pool.Tests: $(if ($script:fail -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($script:pass + $script:fail) skipped=0)"
if ($script:fail -gt 0) { exit 1 }
exit 0
