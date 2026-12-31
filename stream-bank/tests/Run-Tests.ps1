#requires -Version 7.0
<#
.SYNOPSIS
    Run the offline tests of the stream bank publisher.

.DESCRIPTION
    Runs every *.Tests.ps1 beside this file with the installed Pester. No test opens a network connection or
    changes a file of data/ or state/.

    The files are Pester specs, so running one by its own path executes nothing; this runner is the way to run
    them. It sets no strict mode: Pester 3 predates it and the setting is inherited by the specs.

.PARAMETER Name
    Run only the suites whose file name matches this wildcard, for example -Name '*Delivery*'.

.EXAMPLE
    pwsh -NoProfile -File stream-bank/tests/Run-Tests.ps1

.NOTES
    Exit codes:
      0  every test passed.
      1  at least one test failed.
      2  could not verify: Pester is not installed, no test ran, or a test was skipped.
#>
[CmdletBinding()]
param([string]$Name = '*')

$ErrorActionPreference = 'Stop'

if (-not (Get-Module -ListAvailable -Name Pester)) {
    Write-Host 'streams.tests: COULD NOT VERIFY (Pester is not installed)'
    exit 2
}
Import-Module Pester

$suites = @(Get-ChildItem -LiteralPath $PSScriptRoot -Filter '*.Tests.ps1' -File | Where-Object Name -Like $Name | Sort-Object Name)
$total = 0
$passed = 0
$failed = 0
foreach ($suite in $suites) {
    $result = Invoke-Pester -Path $suite.FullName -PassThru
    $total += [int]$result.TotalCount
    $passed += [int]$result.PassedCount
    $failed += [int]$result.FailedCount
}

$ran = $passed + $failed
$skipped = [Math]::Max(0, $total - $ran)
$word = if ($failed -gt 0) { 'FAIL' } elseif ($ran -eq 0 -or $skipped -gt 0) { 'COULD NOT VERIFY' } else { 'PASS' }
Write-Host "streams.tests: $word (run=$ran skipped=$skipped)" -ForegroundColor Cyan

if ($failed -gt 0) { exit 1 }
if ($ran -eq 0 -or $skipped -gt 0) { exit 2 }
exit 0
