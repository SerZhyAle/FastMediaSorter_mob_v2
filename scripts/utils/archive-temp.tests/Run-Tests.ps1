#requires -Version 7.0
<#
.SYNOPSIS
    Test suite for scripts/utils/archive-temp.ps1 (S3037).
#>
# Subject: scripts/utils/archive-temp.ps1

$fmsGuard = "$PSScriptRoot/../filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Set-FmsFileDoFileTime { param([Alias('LiteralPath')][string]$Path,[datetime]$Time,[switch]$Utc,[switch]$Force) if ($Utc) { (Get-Item -LiteralPath $Path -Force).LastWriteTimeUtc = $Time } else { (Get-Item -LiteralPath $Path -Force).LastWriteTime = $Time } }; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\filedo-cli.ps1')

$scriptDir = $PSScriptRoot
$repoRoot = (Resolve-Path (Join-Path $scriptDir '..' '..' '..')).Path
$archiveScript = Join-Path (Split-Path $scriptDir -Parent) 'archive-temp.ps1'
$fixtureDir = Join-Path $scriptDir 'temp_test_fixture'
$mockSelectCli = Join-Path $scriptDir 'mock-select.ps1'

if (Test-FmsFileDoPath -LiteralPath $fixtureDir) {
    Remove-FmsFileDoItem -Path $fixtureDir -Permanent
}
New-FmsFileDoItem -ItemType Directory -Path $fixtureDir | Out-Null

# Create mock select CLI returning fixed catalog json
$mockSelectContent = @'
param(
    [string]$Format
)
$specs = @(
    @{ id = "S1000"; status = "In Progress" },
    @{ id = "S2000"; status = "Verified" }
)
$specs | ConvertTo-Json -Compress
'@
(Write-FmsFileDoText ($mockSelectCli) ($mockSelectContent) ([System.Text.UTF8Encoding]::new($false)))

try {
    $stamp = "test_run_stamp"
    $oldTime = (Get-Date).AddDays(-10)
    $freshTime = (Get-Date).AddDays(-1)

    # -------------------------------------------------------------------------
    # Test 1: Fixed infrastructure (dirs, files, patterns) never move
    # -------------------------------------------------------------------------
    $scratchDir = Join-Path $fixtureDir 'scratch'
    $leasesDir = Join-Path $fixtureDir 'SPEC-TICKET.LEASES'
    $deviceRegistryDir = Join-Path $fixtureDir 'DEVICE.REGISTRY'
    New-FmsFileDoItem -ItemType Directory -Path $scratchDir | Out-Null
    New-FmsFileDoItem -ItemType Directory -Path $leasesDir | Out-Null
    New-FmsFileDoItem -ItemType Directory -Path $deviceRegistryDir | Out-Null
    Set-FmsFileDoFileTime -LiteralPath $scratchDir -Time ($oldTime)
    Set-FmsFileDoFileTime -LiteralPath $leasesDir -Time ($oldTime)
    Set-FmsFileDoFileTime -LiteralPath $deviceRegistryDir -Time ($oldTime)

    $releaseFreezeFile = Join-Path $fixtureDir 'RELEASE-FREEZE.json'
    $gitignoreFile = Join-Path $fixtureDir '.gitignore'
    $fixedPatternFile = Join-Path $fixtureDir 'fastmediasorter_20260912.log'
    (Write-FmsFileDoText ($releaseFreezeFile) ('{}'))
    (Write-FmsFileDoText ($gitignoreFile) ('*'))
    (Write-FmsFileDoText ($fixedPatternFile) ('log line'))
    Set-FmsFileDoFileTime -LiteralPath $releaseFreezeFile -Time ($oldTime)
    Set-FmsFileDoFileTime -LiteralPath $gitignoreFile -Time ($oldTime)
    Set-FmsFileDoFileTime -LiteralPath $fixedPatternFile -Time ($oldTime)

    # -------------------------------------------------------------------------
    # Test 2: Ticket scratch liveness check (S1000 live, S2000 verified, S9999 absent)
    # -------------------------------------------------------------------------
    $s1000Dir = Join-Path $fixtureDir 'S1000'
    $s2000Dir = Join-Path $fixtureDir 'S2000'
    $s9999Dir = Join-Path $fixtureDir 'S9999'
    New-FmsFileDoItem -ItemType Directory -Path $s1000Dir | Out-Null
    New-FmsFileDoItem -ItemType Directory -Path $s2000Dir | Out-Null
    New-FmsFileDoItem -ItemType Directory -Path $s9999Dir | Out-Null
    Set-FmsFileDoFileTime -LiteralPath $s1000Dir -Time ($oldTime)
    Set-FmsFileDoFileTime -LiteralPath $s2000Dir -Time ($oldTime)
    Set-FmsFileDoFileTime -LiteralPath $s9999Dir -Time ($oldTime)

    # -------------------------------------------------------------------------
    # Test 3: Age cutoff for loose files & unprotected directories
    # -------------------------------------------------------------------------
    $staleLog = Join-Path $fixtureDir 'old_logcat.log'
    $freshLog = Join-Path $fixtureDir 'recent_logcat.log'
    $staleDir = Join-Path $fixtureDir 'unprotected_stale_dir'
    $freshDir = Join-Path $fixtureDir 'unprotected_fresh_dir'

    (Write-FmsFileDoText ($staleLog) ('stale log content'))
    (Write-FmsFileDoText ($freshLog) ('fresh log content'))
    New-FmsFileDoItem -ItemType Directory -Path $staleDir | Out-Null
    New-FmsFileDoItem -ItemType Directory -Path $freshDir | Out-Null

    Set-FmsFileDoFileTime -LiteralPath $staleLog -Time ($oldTime)
    Set-FmsFileDoFileTime -LiteralPath $freshLog -Time ($freshTime)
    Set-FmsFileDoFileTime -LiteralPath $staleDir -Time ($oldTime)
    Set-FmsFileDoFileTime -LiteralPath $freshDir -Time ($freshTime)

    # -------------------------------------------------------------------------
    # Test 4: -IncludeScratch handling
    # -------------------------------------------------------------------------
    $staleScratchFile = Join-Path $scratchDir 'old_scratch.txt'
    $freshScratchFile = Join-Path $scratchDir 'new_scratch.txt'
    (Write-FmsFileDoText ($staleScratchFile) ('stale scratch'))
    (Write-FmsFileDoText ($freshScratchFile) ('fresh scratch'))
    Set-FmsFileDoFileTime -LiteralPath $staleScratchFile -Time ($oldTime)
    Set-FmsFileDoFileTime -LiteralPath $freshScratchFile -Time ($freshTime)

    # -------------------------------------------------------------------------
    # Test 5: DryRun verification
    # -------------------------------------------------------------------------
    $dryRunFile = Join-Path $fixtureDir 'dry_run_stale.ps1'
    (Write-FmsFileDoText ($dryRunFile) ('echo test'))
    Set-FmsFileDoFileTime -LiteralPath $dryRunFile -Time ($oldTime)

    & pwsh -NoProfile -File $archiveScript -RepoRoot $repoRoot -TempDir $fixtureDir -SelectCli $mockSelectCli -Stamp $stamp -DryRun
    if ($LASTEXITCODE -ne 0) {
        throw "DryRun failed with exit code $LASTEXITCODE"
    }
    if (-not (Test-FmsFileDoPath -LiteralPath $dryRunFile)) {
        throw "DryRun failed: stale dry run file was moved!"
    }
    $archivePath = Join-Path $fixtureDir "archive/$stamp"
    if (Test-FmsFileDoPath -LiteralPath $archivePath) {
        throw "DryRun failed: archive directory $archivePath was created!"
    }

    # -------------------------------------------------------------------------
    # Execution: Run actual sweep with -IncludeScratch
    # -------------------------------------------------------------------------
    & pwsh -NoProfile -File $archiveScript -RepoRoot $repoRoot -TempDir $fixtureDir -SelectCli $mockSelectCli -Stamp $stamp -IncludeScratch
    if ($LASTEXITCODE -ne 0) {
        throw "archive-temp.ps1 execution failed with exit code $LASTEXITCODE"
    }

    # Assertions after real sweep:
    # 1. Protected infrastructure survived in root
    if (-not (Test-FmsFileDoPath -LiteralPath $scratchDir)) { throw "ASSERT FAIL: temp/scratch/ was moved or removed!" }
    if (-not (Test-FmsFileDoPath -LiteralPath $leasesDir)) { throw "ASSERT FAIL: SPEC-TICKET.LEASES was moved!" }
    if (-not (Test-FmsFileDoPath -LiteralPath $deviceRegistryDir)) { throw "ASSERT FAIL: DEVICE.REGISTRY was moved!" }
    if (-not (Test-FmsFileDoPath -LiteralPath $releaseFreezeFile)) { throw "ASSERT FAIL: RELEASE-FREEZE.json was moved!" }
    if (-not (Test-FmsFileDoPath -LiteralPath $gitignoreFile)) { throw "ASSERT FAIL: .gitignore was moved!" }
    if (-not (Test-FmsFileDoPath -LiteralPath $fixedPatternFile)) { throw "ASSERT FAIL: fastmediasorter_*.log was moved!" }

    # 2. Live ticket survived, Verified & absent moved
    if (-not (Test-FmsFileDoPath -LiteralPath $s1000Dir)) { throw "ASSERT FAIL: Live ticket S1000 scratch was moved!" }
    if (Test-FmsFileDoPath -LiteralPath $s2000Dir) { throw "ASSERT FAIL: Verified ticket S2000 scratch was NOT moved!" }
    if (Test-FmsFileDoPath -LiteralPath $s9999Dir) { throw "ASSERT FAIL: Absent ticket S9999 scratch was NOT moved!" }
    if (-not (Test-FmsFileDoPath -LiteralPath (Join-Path $archivePath 'tickets/S2000/S2000'))) { throw "ASSERT FAIL: S2000 not found in archive!" }
    if (-not (Test-FmsFileDoPath -LiteralPath (Join-Path $archivePath 'tickets/S9999/S9999'))) { throw "ASSERT FAIL: S9999 not found in archive!" }

    # 3. Age cutoff for loose files & dirs
    if (Test-FmsFileDoPath -LiteralPath $staleLog) { throw "ASSERT FAIL: Stale log file was NOT moved!" }
    if (-not (Test-FmsFileDoPath -LiteralPath $freshLog)) { throw "ASSERT FAIL: Fresh log file was moved!" }
    if (Test-FmsFileDoPath -LiteralPath $staleDir) { throw "ASSERT FAIL: Stale dir was NOT moved!" }
    if (-not (Test-FmsFileDoPath -LiteralPath $freshDir)) { throw "ASSERT FAIL: Fresh dir was moved!" }

    if (-not (Test-FmsFileDoPath -LiteralPath (Join-Path $archivePath 'logs/old_logcat.log'))) { throw "ASSERT FAIL: Stale logcat file not found in archive/logs!" }
    if (-not (Test-FmsFileDoPath -LiteralPath (Join-Path $archivePath 'dirs/unprotected_stale_dir'))) { throw "ASSERT FAIL: Stale dir not found in archive/dirs!" }

    # 4. Scratch contents with -IncludeScratch
    if (Test-FmsFileDoPath -LiteralPath $staleScratchFile) { throw "ASSERT FAIL: Stale scratch file was NOT moved!" }
    if (-not (Test-FmsFileDoPath -LiteralPath $freshScratchFile)) { throw "ASSERT FAIL: Fresh scratch file was moved!" }
    if (-not (Test-FmsFileDoPath -LiteralPath (Join-Path $archivePath 'scratch/old_scratch.txt'))) { throw "ASSERT FAIL: Stale scratch file not found in archive/scratch!" }

    Write-Host "ALL archive-temp UNIT TESTS PASSED." -ForegroundColor Green
    exit 0
}
finally {
    if (Test-FmsFileDoPath -LiteralPath $fixtureDir) {
        Remove-FmsFileDoItem -Path $fixtureDir -Permanent -IgnoreErrors
    }
    if (Test-FmsFileDoPath -LiteralPath $mockSelectCli) {
        Remove-FmsFileDoItem -Path $mockSelectCli -Permanent -IgnoreErrors
    }
}
