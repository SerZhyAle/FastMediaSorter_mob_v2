#requires -Version 7.0
<#
.SYNOPSIS
    Contract tests for scripts/quality/assert-release-tier-closure.ps1 (FMSAND-5701).

.DESCRIPTION
    Runs hermetic tests against an isolated fixture git repository under temp/FMSAND-5701/
    with a stub closure script passed via -PostChangeScript and explicit -CachePath / -RepoRoot
    overrides, so no case reads or mutates the live repository cache or runs real post-change.ps1.

.NOTES
    Exit codes:
      0  every case passed.
      1  at least one case failed.
#>

[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

$gate = Join-Path (Split-Path -Parent $PSScriptRoot) 'assert-release-tier-closure.ps1'
if (-not (Test-FmsFileDoPath -LiteralPath $gate -PathType Leaf)) {
    Write-Error "assert-release-tier-closure.tests: gate not found: $gate" -ErrorAction Continue
    exit 1
}

$pwshExe = if (Test-FmsFileDoPath "$env:ProgramFiles\PowerShell\7\pwsh.exe") { "$env:ProgramFiles\PowerShell\7\pwsh.exe" } else { 'pwsh' }
$repoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$fixture = Join-Path $repoRoot ("temp/FMSAND-5701/fixture-{0}" -f $PID)
$failures = 0
$cases = 0

function Assert-Case {
    param([string]$Name, [scriptblock]$Body)
    $script:cases++
    try {
        $message = & $Body
        if ($message) {
            Write-Host "FAIL  $Name - $message" -ForegroundColor Red
            $script:failures++
        }
        else {
            Write-Host "PASS  $Name" -ForegroundColor Green
        }
    }
    catch {
        Write-Host "FAIL  $Name - threw: $($_.Exception.Message)" -ForegroundColor Red
        $script:failures++
    }
}

$stubContent = @'
param(
    [string[]]$Files,
    [string]$Tier,
    [switch]$GatesOnly,
    [switch]$NoReuse,
    [string]$Target,
    [string]$Description,
    [string]$ChangeType,
    [string]$Module,
    [switch]$SkipScriptSuites
)
$logPath = $env:FMS_TEST_STUB_LOG
$rootDir = $env:FMS_TEST_STUB_ROOT
$list = @($Files | ForEach-Object { ($_ -replace '\\', '/') })
if ($logPath) {
    Add-Content -LiteralPath $logPath -Value ($list -join ',') -Encoding utf8
    $flags = 'skip={0};ledger={1};chunk={2}' -f [bool]$SkipScriptSuites, (-not [string]::IsNullOrWhiteSpace($env:FMS_GATE_REPLAY_LEDGER)), $env:FMS_GATE_REPLAY_CHUNK
    Add-Content -LiteralPath "$logPath.flags" -Value $flags -Encoding utf8
}
$exitCode = 0
foreach ($rel in $list) {
    $full = Join-Path $rootDir $rel
    if (-not (Test-Path -LiteralPath $full -PathType Leaf)) { continue }
    $text = [System.IO.File]::ReadAllText($full)
    if ($text -match 'FAIL_ME') {
        $exitCode = 1
    }
    elseif ($text -match 'UNVERIFIED_ME' -and $exitCode -eq 0) {
        $exitCode = 2
    }
    elseif ($text -match 'MUTATE_ME') {
        $updated = $text -replace 'MUTATE_ME', 'MUTATED_ONCE'
        [System.IO.File]::WriteAllText($full, $updated, [System.Text.UTF8Encoding]::new($false))
    }
}
exit $exitCode
'@

$fAlpha1 = 'app_v2/src/main/java/com/sza/fastmediasorter/chunk_test/alpha_group_padding_segment_one/AlphaFirstFile.kt'
$fAlpha2 = 'app_v2/src/main/java/com/sza/fastmediasorter/chunk_test/alpha_group_padding_segment_two/AlphaSecondFile.kt'
$fBeta1 = 'app_v2/src/main/java/com/sza/fastmediasorter/chunk_test/beta_group_padding_segment_one/BetaFirstFile.kt'
$fBeta2 = 'app_v2/src/main/java/com/sza/fastmediasorter/chunk_test/beta_group_padding_segment_two/BetaSecondFile.kt'
$fEarly = 'app_v2/src/main/java/com/sza/fastmediasorter/chunk_test/00_early_padding_segment/EarlyNewFile.kt'
$gateFile = 'scripts/quality/mock-gate.ps1'

function New-FixtureRepo {
    if (Test-FmsFileDoPath -LiteralPath $fixture) {
        Remove-FmsFileDoItem -Path $fixture -Permanent
    }
    New-FmsFileDoItem -ItemType Directory -Path $fixture -Force | Out-Null

    $stubPath = Join-Path $fixture 'stub-post-change.ps1'
    Set-FmsFileDoContent -LiteralPath $stubPath -Value $stubContent -Encoding utf8NoBOM

    $mockGateFull = Join-Path $fixture $gateFile
    New-FmsFileDoItem -ItemType Directory -Path (Split-Path -Parent $mockGateFull) -Force | Out-Null
    Set-FmsFileDoContent -LiteralPath $mockGateFull -Value '# mock gate v1' -Encoding utf8NoBOM

    & git -C $fixture init -q | Out-Null
    & git -C $fixture config user.email 'test@example.com' | Out-Null
    & git -C $fixture config user.name 'Test Runner' | Out-Null
    & git -C $fixture config core.autocrlf false | Out-Null

    Set-FmsFileDoContent -LiteralPath (Join-Path $fixture 'README.md') -Value 'base' -Encoding utf8NoBOM
    & git -C $fixture add 'README.md' 'scripts/quality/mock-gate.ps1' 'stub-post-change.ps1' | Out-Null
    & git -C $fixture commit -q -m 'base v0.9.0' | Out-Null
    & git -C $fixture tag 'v0.9.0' | Out-Null
    & git -C $fixture commit -q --allow-empty -m 'release v1.0.0' | Out-Null
    & git -C $fixture tag 'v1.0.0' | Out-Null

    foreach ($rel in @($fAlpha1, $fAlpha2, $fBeta1, $fBeta2)) {
        $full = Join-Path $fixture $rel
        New-FmsFileDoItem -ItemType Directory -Path (Split-Path -Parent $full) -Force | Out-Null
        Set-FmsFileDoContent -LiteralPath $full -Value "// $rel" -Encoding utf8NoBOM
    }
    & git -C $fixture add 'app_v2' | Out-Null
    & git -C $fixture commit -q -m 'feature changes' | Out-Null
}

function Invoke-ClosureTest {
    param(
        [string]$BaseRef = 'v1.0.0',
        [switch]$NoCache,
        [string]$CampaignId,
        [int]$ChunkBudget = 256,
        [switch]$OutOfProcess
    )
    $cachePath = Join-Path $fixture 'cache.json'
    $stubPath = Join-Path $fixture 'stub-post-change.ps1'
    $logPath = Join-Path $fixture 'stub.log'
    if (Test-FmsFileDoPath -LiteralPath $logPath) { Remove-FmsFileDoItem -Path $logPath -Permanent }
    if (Test-FmsFileDoPath -LiteralPath "$logPath.flags") { Remove-FmsFileDoItem -Path "$logPath.flags" -Permanent }

    $prevLog = $env:FMS_TEST_STUB_LOG
    $prevRoot = $env:FMS_TEST_STUB_ROOT
    $prevTier = $env:FMS_TIER
    $env:FMS_TEST_STUB_LOG = $logPath
    $env:FMS_TEST_STUB_ROOT = $fixture
    try {
        if ($OutOfProcess) {
            $cliArgs = @(
                '-NoProfile', '-File', $gate,
                '-RepoRoot', $fixture,
                '-CachePath', $cachePath,
                '-PostChangeScript', $stubPath,
                '-BaseRef', $BaseRef,
                '-ChunkBudget', "$ChunkBudget"
            )
            if ($NoCache) { $cliArgs += '-NoCache' }
            if ($PSBoundParameters.ContainsKey('CampaignId')) { $cliArgs += @('-CampaignId', $CampaignId) }
            $out = & $pwshExe @cliArgs 2>&1
            $code = [int]$LASTEXITCODE
            $text = ($out | Out-String)
        }
        else {
            $ps = [powershell]::Create()
            try {
                $invokeParams = @{
                    RepoRoot         = $fixture
                    CachePath        = $cachePath
                    PostChangeScript = $stubPath
                    BaseRef          = $BaseRef
                    ChunkBudget      = $ChunkBudget
                }
                if ($NoCache) { $invokeParams['NoCache'] = $true }
                if ($PSBoundParameters.ContainsKey('CampaignId')) { $invokeParams['CampaignId'] = $CampaignId }
                $null = $ps.AddScript('param($GatePath, $BoundArgs) & $GatePath @BoundArgs; $global:LASTEXITCODE')
                $null = $ps.AddArgument($gate)
                $null = $ps.AddArgument($invokeParams)
                $res = @($ps.Invoke())
                $code = if ($res.Count -gt 0) { [int]$res[-1] } else { 0 }
                $lines = @()
                foreach ($info in $ps.Streams.Information) { $lines += [string]$info }
                foreach ($err in $ps.Streams.Error) { $lines += [string]$err }
                $text = ($lines -join "`n")
            }
            finally {
                $ps.Dispose()
            }
        }

        $invocations = @(if (Test-FmsFileDoPath -LiteralPath $logPath) {
                @(Get-FmsFileDoContent -LiteralPath $logPath | Where-Object { $_ })
            })
        $checked = @($invocations | ForEach-Object { $_ -split ',' } | Where-Object { $_ })
        $flagLines = @(if (Test-FmsFileDoPath -LiteralPath "$logPath.flags") {
                @(Get-FmsFileDoContent -LiteralPath "$logPath.flags" | Where-Object { $_ })
            })
        return [pscustomobject]@{
            Code        = $code
            Text        = $text
            Invocations = $invocations
            Checked     = $checked
            CachePath   = $cachePath
            Flags       = $flagLines
        }
    }
    finally {
        $env:FMS_TEST_STUB_LOG = $prevLog
        $env:FMS_TEST_STUB_ROOT = $prevRoot
        $env:FMS_TIER = $prevTier
    }
}

try {
    New-FixtureRepo

    Assert-Case 'T1 partial failure rerun checks only failed chunk' {
        Set-FmsFileDoContent -LiteralPath (Join-Path $fixture $fBeta2) -Value 'FAIL_ME' -Encoding utf8NoBOM
        $r1 = Invoke-ClosureTest
        if ($r1.Code -ne 1) { return "run 1 expected exit 1, got $($r1.Code): $($r1.Text)" }
        if ($r1.Invocations.Count -ne 2) { return "run 1 expected 2 chunks, got $($r1.Invocations.Count)" }

        Set-FmsFileDoContent -LiteralPath (Join-Path $fixture $fBeta2) -Value '// fixed' -Encoding utf8NoBOM
        $r2 = Invoke-ClosureTest
        if ($r2.Code -ne 0) { return "run 2 expected exit 0, got $($r2.Code): $($r2.Text)" }
        if ($r2.Invocations.Count -ne 1) { return "run 2 expected 1 chunk, got $($r2.Invocations.Count): $($r2.Invocations -join ' | ')" }
        if ($r2.Checked -contains $fAlpha1 -or $r2.Checked -contains $fAlpha2) {
            return "passed chunk alpha was re-checked: $($r2.Checked -join ',')"
        }
        if ($r2.Checked -notcontains $fBeta1 -or $r2.Checked -notcontains $fBeta2) {
            return "failed chunk beta was not re-checked: $($r2.Checked -join ',')"
        }
        return $null
    }

    Assert-Case 'T2 clean rerun uses cache with zero child invocations' {
        $r = Invoke-ClosureTest -OutOfProcess
        if ($r.Code -ne 0) { return "expected exit 0, got $($r.Code): $($r.Text)" }
        if ($r.Invocations.Count -ne 0) { return "expected 0 invocations, got $($r.Invocations.Count)" }
        if ($r.Text -notmatch 'PASS \(cached') { return "expected cached PASS line, got: $($r.Text)" }
        return $null
    }

    Assert-Case 'T3 editing one passed file rechecks only that file' {
        Set-FmsFileDoContent -LiteralPath (Join-Path $fixture $fAlpha1) -Value '// edited alpha1' -Encoding utf8NoBOM
        $r = Invoke-ClosureTest
        if ($r.Code -ne 0) { return "expected exit 0, got $($r.Code): $($r.Text)" }
        if ($r.Checked.Count -ne 1 -or $r.Checked[0] -ne $fAlpha1) {
            return "expected only [$fAlpha1], got [$($r.Checked -join ',')]"
        }
        return $null
    }

    Assert-Case 'T4 adding alphabetically early file rechecks only the new file' {
        $earlyFull = Join-Path $fixture $fEarly
        New-FmsFileDoItem -ItemType Directory -Path (Split-Path -Parent $earlyFull) -Force | Out-Null
        Set-FmsFileDoContent -LiteralPath $earlyFull -Value '// early new file' -Encoding utf8NoBOM
        & git -C $fixture add $fEarly | Out-Null
        & git -C $fixture commit -q -m 'add early file' | Out-Null
        $r = Invoke-ClosureTest
        if ($r.Code -ne 0) { return "expected exit 0, got $($r.Code): $($r.Text)" }
        if ($r.Checked.Count -ne 1 -or $r.Checked[0] -ne $fEarly) {
            return "expected only [$fEarly], got [$($r.Checked -join ',')]"
        }
        return $null
    }

    Assert-Case 'T5 editing a gate script invalidates cache and rechecks all files' {
        Set-FmsFileDoContent -LiteralPath (Join-Path $fixture $gateFile) -Value '# mock gate v2' -Encoding utf8NoBOM
        $r = Invoke-ClosureTest
        if ($r.Code -ne 0) { return "expected exit 0, got $($r.Code): $($r.Text)" }
        foreach ($expected in @($fEarly, $fAlpha1, $fAlpha2, $fBeta1, $fBeta2, $gateFile)) {
            if ($r.Checked -notcontains $expected) { return "missing re-checked file '$expected' in [$($r.Checked -join ',')]" }
        }
        if ($r.Checked.Count -ne 6) { return "expected 6 files re-checked, got $($r.Checked.Count)" }
        return $null
    }

    Assert-Case 'T6 changing BaseRef invalidates cache and rechecks all files' {
        $r = Invoke-ClosureTest -BaseRef 'v0.9.0'
        if ($r.Code -ne 0) { return "expected exit 0, got $($r.Code): $($r.Text)" }
        if ($r.Checked.Count -ne 6) { return "expected all 6 files re-checked, got $($r.Checked.Count)" }
        return $null
    }

    Assert-Case 'T7 -NoCache bypasses cache and rechecks all files' {
        [void](Invoke-ClosureTest)
        $r = Invoke-ClosureTest -NoCache
        if ($r.Code -ne 0) { return "expected exit 0, got $($r.Code): $($r.Text)" }
        if ($r.Checked.Count -ne 6) { return "expected all 6 files re-checked, got $($r.Checked.Count)" }
        return $null
    }

    Assert-Case 'T8 mid-run file mutation prevents caching that chunk' {
        Set-FmsFileDoContent -LiteralPath (Join-Path $fixture $fAlpha1) -Value 'MUTATE_ME' -Encoding utf8NoBOM
        $r1 = Invoke-ClosureTest
        if ($r1.Code -ne 0) { return "run 1 expected exit 0, got $($r1.Code)" }
        $r2 = Invoke-ClosureTest
        if ($r2.Code -ne 0) { return "run 2 expected exit 0, got $($r2.Code)" }
        if ($r2.Checked -notcontains $fAlpha1) { return "mutated file was wrongly cached after run 1" }
        $r3 = Invoke-ClosureTest
        if ($r3.Invocations.Count -ne 0) { return "run 3 expected 0 invocations after clean run 2, got $($r3.Invocations.Count)" }
        return $null
    }

    Assert-Case 'T9 exit 2 unverified chunk is not cached' {
        Set-FmsFileDoContent -LiteralPath (Join-Path $fixture $fBeta2) -Value 'UNVERIFIED_ME' -Encoding utf8NoBOM
        $r1 = Invoke-ClosureTest
        if ($r1.Code -ne 2) { return "run 1 expected exit 2, got $($r1.Code)" }
        $r2 = Invoke-ClosureTest
        if ($r2.Code -ne 2) { return "run 2 expected exit 2, got $($r2.Code)" }
        if ($r2.Checked -notcontains $fBeta2) { return "unverified file was wrongly cached" }
        Set-FmsFileDoContent -LiteralPath (Join-Path $fixture $fBeta2) -Value '// fixed exit 2' -Encoding utf8NoBOM
        $r3 = Invoke-ClosureTest
        if ($r3.Code -ne 0) { return "run 3 expected exit 0, got $($r3.Code)" }
        return $null
    }

    Assert-Case 'T10 corrupt cache JSON degrades cleanly to cold run' {
        Set-FmsFileDoContent -LiteralPath (Join-Path $fixture 'cache.json') -Value '{corrupt json' -Encoding utf8NoBOM
        $r = Invoke-ClosureTest
        if ($r.Code -ne 0) { return "expected exit 0, got $($r.Code): $($r.Text)" }
        if ($r.Checked.Count -ne 6) { return "expected all 6 files checked on cold fallback, got $($r.Checked.Count)" }
        $repaired = Get-FmsFileDoContent -LiteralPath $r.CachePath -Raw | ConvertFrom-Json
        if ([int]$repaired.schema -ne 1) { return "repaired cache schema expected 1, got $($repaired.schema)" }
        return $null
    }

    Assert-Case 'T11 changing CampaignId invalidates cache' {
        $r1 = Invoke-ClosureTest -CampaignId 'r51-test-a'
        if ($r1.Code -ne 0) { return "campaign A run expected exit 0, got $($r1.Code)" }
        $r2 = Invoke-ClosureTest -CampaignId 'r51-test-a'
        if ($r2.Invocations.Count -ne 0) { return "campaign A rerun expected cached 0 invocations, got $($r2.Invocations.Count)" }
        $r3 = Invoke-ClosureTest -CampaignId 'r51-test-b'
        if ($r3.Code -ne 0) { return "campaign B run expected exit 0, got $($r3.Code)" }
        if ($r3.Checked.Count -ne 6) { return "expected all 6 files checked under new campaign, got $($r3.Checked.Count)" }
        return $null
    }

    Assert-Case 'T12 every chunk skips script suites under one replay ledger that is removed afterwards' {
        $r = Invoke-ClosureTest -NoCache
        if ($r.Code -ne 0) { return "expected exit 0, got $($r.Code): $($r.Text)" }
        if ($r.Flags.Count -lt 2) { return "expected at least 2 chunk calls, got $($r.Flags.Count)" }
        for ($n = 0; $n -lt $r.Flags.Count; $n++) {
            $want = 'skip=True;ledger=True;chunk={0}/{1}' -f ($n + 1), $r.Flags.Count
            if ($r.Flags[$n] -ne $want) { return "chunk call $($n + 1) - expected: $want | actual: $($r.Flags[$n])" }
        }
        if ($env:FMS_GATE_REPLAY_LEDGER) { return "FMS_GATE_REPLAY_LEDGER outlived the run: $env:FMS_GATE_REPLAY_LEDGER" }
        $left = @(Get-FmsFileDoChildItem -LiteralPath $fixture -Filter 'release-tier-gate-replay-*.jsonl' -File -ErrorAction SilentlyContinue)
        if ($left.Count -gt 0) { return "replay ledger left behind: $($left[0].Name)" }
        return $null
    }
}
finally {
    if (Test-FmsFileDoPath -LiteralPath $fixture) {
        Remove-FmsFileDoItem -Path $fixture -Permanent -IgnoreErrors
    }
}

if ($failures -gt 0) {
    Write-Error "assert-release-tier-closure.tests: FAIL (run=$cases skipped=0, failed=$failures)" -ErrorAction Continue
    exit 1
}
Write-Host "assert-release-tier-closure.tests: PASS (run=$cases skipped=0)" -ForegroundColor Green
exit 0
