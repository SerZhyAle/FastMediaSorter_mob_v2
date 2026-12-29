#requires -Version 7.0
<#
.SYNOPSIS
    Contract tests for scripts/release/run-readiness-pass.ps1 (FMSAND-5698).

.DESCRIPTION
    Hermetic: every case runs the pass against a fixture root under temp/FMSAND-5698/ whose scripts
    are stubs, so no case builds, gates, translates or files a ticket in the live repository. The
    pass edits the tree unattended, so its refusal paths are what is proven here.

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

$pass = Join-Path (Split-Path -Parent $PSScriptRoot) 'run-readiness-pass.ps1'
$repoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$pwshExe = (Get-Process -Id $PID).Path
$fixture = Join-Path $repoRoot ("temp/FMSAND-5698/readiness-fixture-{0}" -f $PID)
$script:cases = 0
$script:failures = 0

function Assert-Case([string]$Name, [scriptblock]$Body) {
    $script:cases++
    try {
        $message = & $Body
        if ($message) { $script:failures++; Write-Host "FAIL  $Name - $message" -ForegroundColor Red }
        else { Write-Host "PASS  $Name" -ForegroundColor Green }
    }
    catch {
        $script:failures++
        Write-Host "FAIL  $Name - threw: $($_.Exception.Message)" -ForegroundColor Red
    }
}

function New-Fixture([bool]$FreezeHeld) {
    if (Test-FmsFileDoPath -LiteralPath $fixture) { Remove-FmsFileDoItem -Path $fixture -Permanent }
    $utils = Join-Path $fixture 'scripts/utils'
    New-FmsFileDoItem -ItemType Directory -Path $utils -Force | Out-Null
    $held = if ($FreezeHeld) { '$true' } else { '$false' }
    @"
param([string]`$Verb, [string]`$Scope, [switch]`$Json)
Add-Content -LiteralPath (Join-Path `$PSScriptRoot 'calls.log') -Value "freeze:`$Scope"
[ordered]@{ held = $held; scope = `$Scope; ownerName = 'fixture-sweep' } | ConvertTo-Json -Compress
exit 0
"@ | Set-FmsFileDoContent -LiteralPath (Join-Path $utils 'release-freeze.ps1') -Encoding utf8NoBOM
}

function Invoke-Pass([string[]]$Extra = @()) {
    $out = & $pwshExe -NoProfile -File $pass -RepoRoot $fixture @Extra 2>&1 | Out-String
    return [pscustomobject]@{ Code = [int]$LASTEXITCODE; Text = $out }
}

try {
    Assert-Case 'a held release freeze skips the pass with exit 3 and a report' {
        New-Fixture -FreezeHeld $true
        $r = Invoke-Pass
        if ($r.Code -ne 3) { return "expected exit 3, got $($r.Code): $($r.Text)" }
        $last = Join-Path $fixture 'temp/readiness/last.json'
        if (-not (Test-FmsFileDoPath -LiteralPath $last)) { return 'no last.json written' }
        $report = Get-FmsFileDoContent -LiteralPath $last -Raw | ConvertFrom-Json
        if ($report.status -ne 'skipped') { return "expected status skipped, got $($report.status)" }
        if (@($report.steps).Count -ne 0) { return "expected no step run, got $(@($report.steps).Count)" }
        return $null
    }

    Assert-Case '-DryRun prints every step and runs nothing' {
        New-Fixture -FreezeHeld $false
        $r = Invoke-Pass -Extra @('-DryRun')
        if ($r.Code -ne 0) { return "expected exit 0, got $($r.Code)" }
        foreach ($step in @('compile', 'settings', 'content', 'translate', 'scope', 'suites')) {
            if ($r.Text -notmatch "(?m)^\s+$step\s") { return "plan line for '$step' missing - got: $($r.Text)" }
        }
        if (Test-FmsFileDoPath -LiteralPath (Join-Path $fixture 'scripts/utils/calls.log')) { return 'a dry run called a script' }
        if (Test-FmsFileDoPath -LiteralPath (Join-Path $fixture 'temp/readiness')) { return 'a dry run wrote a report directory' }
        return $null
    }

    Assert-Case 'another live pass skips this one with exit 3' {
        New-Fixture -FreezeHeld $false
        $dir = Join-Path $fixture 'temp/readiness'
        New-FmsFileDoItem -ItemType Directory -Path $dir -Force | Out-Null
        $holder = [System.IO.File]::Open((Join-Path $dir 'pass.lock'), 'OpenOrCreate', 'ReadWrite', 'None')
        try { $r = Invoke-Pass } finally { $holder.Dispose() }
        if ($r.Code -ne 3) { return "expected exit 3, got $($r.Code): $($r.Text)" }
        if ($r.Text -notmatch 'another readiness pass is alive') { return "refusal reason missing - got: $($r.Text)" }
        return $null
    }
}
finally {
    if (Test-FmsFileDoPath -LiteralPath $fixture) { Remove-FmsFileDoItem -Path $fixture -Permanent -IgnoreErrors }
}

if ($script:failures -gt 0) {
    Write-Host "run-readiness-pass.tests: FAIL (run=$script:cases skipped=0, failed=$script:failures)" -ForegroundColor Red
    exit 1
}
Write-Host "run-readiness-pass.tests: PASS (run=$script:cases skipped=0)" -ForegroundColor Green
exit 0
