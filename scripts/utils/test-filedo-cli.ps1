<#
.SYNOPSIS
    Self-test suite for scripts/utils/filedo-cli.ps1 in both live FileDO CLI and fallback modes.

.DESCRIPTION
    Exercises every exported helper in scripts/utils/filedo-cli.ps1 inside an isolated scratch
    folder under temp/scratch/test-filedo-cli-* first with the live filedo.exe (if installed)
    and then with FILEDO_CLI_DISABLE=1 forced native fallback. Designed to finish in under 5 s.

    Exit codes:
      0  All live and fallback assertions passed.
      1  One or more assertions failed.

.EXAMPLE
    pwsh -NoProfile -File scripts/utils/test-filedo-cli.ps1
#>

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot 'filedo-cli.ps1')

$repoRoot = Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
$scratchRoot = Join-Path $repoRoot ("temp\scratch\test-filedo-cli-" + [guid]::NewGuid().ToString('N').Substring(0, 8))
$prevDisable = $env:FILEDO_CLI_DISABLE
$prevFriction = $env:FILEDO_CLI_FRICTION_LOG
$sw = [System.Diagnostics.Stopwatch]::StartNew()
$passed = 0
$failed = 0

function Assert-True {
    param([bool]$Condition, [string]$Message)
    if ($Condition) {
        $script:passed++
    } else {
        $script:failed++
        Write-Host "FAIL: $Message" -ForegroundColor Red
    }
}

function Invoke-SuitePass {
    param([string]$ModeName, [bool]$DisableCli)

    $env:FILEDO_CLI_DISABLE = if ($DisableCli) { '1' } else { $null }
    Reset-FileDoCliCache
    $cli = Resolve-FileDoCli
    if ($DisableCli) {
        Assert-True ($null -eq $cli) "[$ModeName] Resolve-FileDoCli returns null when FILEDO_CLI_DISABLE=1"
    } else {
        if ($null -eq $cli) {
            Write-Host "SKIP: [$ModeName] filedo.exe not installed on this host" -ForegroundColor Yellow
            return
        }
        Assert-True ($cli.Ops.Contains('hash')) "[$ModeName] manifest advertises hash"
        Assert-True ($cli.NoHistOps.Contains('hash')) "[$ModeName] hash advertises nohist"
        Assert-True (-not $cli.NoHistOps.Contains('query processes')) "[$ModeName] query processes does not advertise nohist"
    }

    $work = Join-Path $scratchRoot $ModeName
    $srcDir = Join-Path $work 'src'
    $subDir = Join-Path $srcDir 'sub'
    [void][IO.Directory]::CreateDirectory($subDir)

    $aPath = Join-Path $srcDir 'a.txt'
    $bPath = Join-Path $subDir 'b.txt'
    [IO.File]::WriteAllText($aPath, "alpha-line`n", [Text.UTF8Encoding]::new($false))
    [IO.File]::WriteAllText($bPath, "beta-line`r`n", [Text.UTF8Encoding]::new($false))

    # Hash single (SHA256 + MD5) and batch folder map
    $nativeShaA = (Get-FileHash -LiteralPath $aPath -Algorithm SHA256).Hash.ToLowerInvariant()
    $nativeMd5A = (Get-FileHash -LiteralPath $aPath -Algorithm MD5).Hash.ToLowerInvariant()
    $gotShaA = Get-FileDoSha256 -Path $aPath
    $gotShaUpper = Get-FileDoSha256 -Path $aPath -Upper
    $gotMd5A = Get-FileDoHash -Path $aPath -Algorithm MD5
    Assert-True ($gotShaA -ceq $nativeShaA) "[$ModeName] Get-FileDoSha256 matches native SHA256"
    Assert-True ($gotShaUpper -ceq $nativeShaA.ToUpperInvariant()) "[$ModeName] Get-FileDoSha256 -Upper matches uppercase"
    Assert-True ($gotMd5A -ceq $nativeMd5A) "[$ModeName] Get-FileDoHash -Algorithm MD5 matches native MD5"

    $dirMap = Get-FileDoDirSha256Map -Path $srcDir
    Assert-True ($dirMap['a.txt'] -ceq $nativeShaA) "[$ModeName] Get-FileDoDirSha256Map maps relative a.txt"
    Assert-True ($dirMap['sub/b.txt'] -ceq (Get-FileHash -LiteralPath $bPath -Algorithm SHA256).Hash.ToLowerInvariant()) "[$ModeName] Get-FileDoDirSha256Map maps nested sub/b.txt"

    # Copy file (new + replace + keep) and directory compare
    $copyDir = Join-Path $work 'copy'
    Copy-FileDoItem -Source $srcDir -Destination $copyDir -Replace -Permanent
    Assert-True (Compare-FileDoDirs -Left $srcDir -Right $copyDir) "[$ModeName] Compare-FileDoDirs equal after copy"

    $singleCopy = Join-Path $work 'single.txt'
    Copy-FileDoItem -Source $aPath -Destination $singleCopy -Replace -Permanent
    Assert-True ((Get-FileDoSha256 -Path $singleCopy) -ceq $nativeShaA) "[$ModeName] Copy-FileDoItem single file matches hash"
    Copy-FileDoItem -Source $bPath -Destination $singleCopy -Permanent
    Assert-True ((Get-FileDoSha256 -Path $singleCopy) -ceq $nativeShaA) "[$ModeName] Copy-FileDoItem without -Replace keeps existing"
    Copy-FileDoItem -Source $bPath -Destination $singleCopy -Replace -Permanent
    Assert-True ((Get-FileDoSha256 -Path $singleCopy) -ceq $dirMap['sub/b.txt']) "[$ModeName] Copy-FileDoItem with -Replace overwrites"

    # Compare differing dirs
    [IO.File]::WriteAllText((Join-Path $copyDir 'extra.txt'), 'diff', [Text.UTF8Encoding]::new($false))
    Assert-True (-not (Compare-FileDoDirs -Left $srcDir -Right $copyDir)) "[$ModeName] Compare-FileDoDirs detects difference"

    # Move file (overwrite and into folder) + Delete
    $moveDst = Join-Path $work 'moved.txt'
    Move-FileDoItem -Source $singleCopy -Destination $moveDst -Replace -Permanent
    Assert-True ((-not (Test-Path -LiteralPath $singleCopy)) -and (Test-Path -LiteralPath $moveDst)) "[$ModeName] Move-FileDoItem moves file"
    $moveDir = Join-Path $work 'move-dir'
    [void][IO.Directory]::CreateDirectory($moveDir)
    Move-FileDoItem -Source $moveDst -Destination $moveDir -Permanent
    Assert-True (Test-Path -LiteralPath (Join-Path $moveDir 'moved.txt')) "[$ModeName] Move-FileDoItem moves into directory"
    Remove-FileDoItem -Path $moveDir -Permanent
    Assert-True (-not (Test-Path -LiteralPath $moveDir)) "[$ModeName] Remove-FileDoItem removes directory"
    Remove-FileDoItem -Path (Join-Path $work 'missing-item.tmp') -Permanent -IgnoreErrors
    Assert-True $true "[$ModeName] Remove-FileDoItem ignores missing path"

    # Backup zip + restore zip & .aar
    $zipPath = Join-Path $work 'pack.zip'
    New-FileDoZip -Source $srcDir -Destination $zipPath -Level 1
    Assert-True (Test-Path -LiteralPath $zipPath -PathType Leaf) "[$ModeName] New-FileDoZip creates zip"
    $aarPath = Join-Path $work 'pack.aar'
    Copy-FileDoItem -Source $zipPath -Destination $aarPath -Replace -Permanent
    $extractDir = Join-Path $work 'extracted'
    Expand-FileDoZip -Archive $aarPath -Destination $extractDir -Force
    Assert-True (Compare-FileDoDirs -Left $srcDir -Right $extractDir) "[$ModeName] Expand-FileDoZip extracts .aar identically"

    # Process query (must not pass nohist to query processes)
    $selfName = (Get-Process -Id $PID).ProcessName
    Assert-True (Test-FileDoProcessRunning -Name $selfName) "[$ModeName] Test-FileDoProcessRunning finds current process ($selfName)"
    Assert-True ((Get-FileDoProcessCount -Name $selfName) -ge 1) "[$ModeName] Get-FileDoProcessCount >= 1 for $selfName"
    Assert-True (-not (Test-FileDoProcessRunning -Name 'nonexistent-filedo-probe-xyz-9999')) "[$ModeName] Test-FileDoProcessRunning false for missing process"

    # Wait path + pid
    Assert-True (Wait-FileDoPath -Path $aPath -Condition exists -Timeout '2s') "[$ModeName] Wait-FileDoPath exists returns true"
    Assert-True (Wait-FileDoPath -Path (Join-Path $work 'never-exists.tmp') -Condition absent -Timeout '2s') "[$ModeName] Wait-FileDoPath absent returns true"
    Assert-True (Wait-FileDoPid -ProcessId 999999 -Timeout '1s') "[$ModeName] Wait-FileDoPid nonexistent pid returns true"

    # Text-info + replace-text
    $info = Get-FileDoTextInfo -Path $aPath
    Assert-True ($null -ne $info) "[$ModeName] Get-FileDoTextInfo returns metadata"
    $oldF = Join-Path $work 'old.txt'
    $newF = Join-Path $work 'new.txt'
    $repTarget = Join-Path $work 'rep.txt'
    [IO.File]::WriteAllText($oldF, 'alpha', [Text.UTF8Encoding]::new($false))
    [IO.File]::WriteAllText($newF, 'omega', [Text.UTF8Encoding]::new($false))
    [IO.File]::WriteAllText($repTarget, "alpha-line`n", [Text.UTF8Encoding]::new($false))
    $null = Invoke-FileDoReplaceText -Path @($repTarget) -OldFile $oldF -NewFile $newF -Expect '1'
    Assert-True (([IO.File]::ReadAllText($repTarget)) -ceq "omega-line`n") "[$ModeName] Invoke-FileDoReplaceText updates text preserving LF"
}

try {
    [void][IO.Directory]::CreateDirectory($scratchRoot)
    $frictionLog = Join-Path $scratchRoot 'friction.jsonl'
    $env:FILEDO_CLI_FRICTION_LOG = $frictionLog

    Invoke-SuitePass -ModeName 'live' -DisableCli $false
    Invoke-SuitePass -ModeName 'fallback' -DisableCli $true

    $frictionCount = if (Test-Path -LiteralPath $frictionLog) { @(Get-Content -LiteralPath $frictionLog).Count } else { 0 }
    Assert-True ($frictionCount -eq 0) "Zero FileDO CLI friction warnings during clean live+fallback run (got $frictionCount)"
} finally {
    $env:FILEDO_CLI_DISABLE = $prevDisable
    $env:FILEDO_CLI_FRICTION_LOG = $prevFriction
    Reset-FileDoCliCache
    if (Test-Path -LiteralPath $scratchRoot) {
        Remove-Item -LiteralPath $scratchRoot -Recurse -Force -ErrorAction SilentlyContinue
    }
}

$sw.Stop()
$elapsed = [Math]::Round($sw.Elapsed.TotalSeconds, 2)
if ($failed -gt 0) {
    Write-Error "test-filedo-cli: FAIL ($passed passed, $failed failed, ${elapsed}s)" -ErrorAction Continue
    exit 1
}

Write-Host "test-filedo-cli: PASS ($passed assertions, ${elapsed}s)" -ForegroundColor Green
exit 0
