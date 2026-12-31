#requires -Version 7.0
<#
.SYNOPSIS
    Contract tests for scripts/quality/release-scope-fingerprint.ps1 (S3010).

.DESCRIPTION
    Every case runs against a fixture tree that FMS_REPO_ROOT points the script at, so no case reads
    or writes the repository's own temp/RELEASE-FREEZE-FINGERPRINTS.json - which a live sweep may be
    holding at the time.

    The direction that matters most is the false NEGATIVE: a fingerprint that reports "stable" over a
    tree that moved would let a sweep certify a gate nobody re-ran, which is the exact failure the
    whole ticket exists to close. Hence a case per kind of movement - content, addition, deletion -
    and a case pinning that an unrecorded group counts as moved rather than as absent.

.EXIT CODES
    0 - every case passed.
    1 - at least one case failed.
#>

[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

$script = Join-Path (Split-Path -Parent $PSScriptRoot) 'release-scope-fingerprint.ps1'
if (-not (Test-FmsFileDoPath -LiteralPath $script)) {
    Write-Error "script not found: $script" -ErrorAction Continue
    exit 1
}

$pwshExe = if (Test-FmsFileDoPath "$env:ProgramFiles\PowerShell\7\pwsh.exe") { "$env:ProgramFiles\PowerShell\7\pwsh.exe" } else { 'pwsh' }

$failures = 0
$root = Join-Path ([System.IO.Path]::GetTempPath()) ("fingerprint-tests-" + [guid]::NewGuid().ToString('n').Substring(0, 8))
foreach ($dir in @('temp', 'docs', 'app_v2\src', 'wear\src', 'play', 'scripts', 'PLAN\DONE', 'PLAN\archive')) {
    New-FmsFileDoItem -ItemType Directory -Path (Join-Path $root $dir) -Force | Out-Null
}
Set-FmsFileDoContent -LiteralPath (Join-Path $root 'docs\one.md') -Value 'one' -Encoding UTF8
Set-FmsFileDoContent -LiteralPath (Join-Path $root 'app_v2\src\Main.kt') -Value 'class Main' -Encoding UTF8

$recordPath = Join-Path $root 'temp\RELEASE-FREEZE-FINGERPRINTS.json'

$previousRoot = $env:FMS_REPO_ROOT
$env:FMS_REPO_ROOT = $root

function Invoke-Fingerprint {
    param([string[]] $FingerprintArgs)
    & $pwshExe -NoProfile -File $script @FingerprintArgs *> $null
    return $LASTEXITCODE
}

function Get-CompareJson {
    $out = & $pwshExe -NoProfile -File $script -Verb Compare -Json 2>$null
    if (-not $out) { return $null }
    return ($out | Out-String).Trim() | ConvertFrom-Json
}

$script:executed = 0
function Assert-Case {
    param([string] $Name, [scriptblock] $Body)
    $script:executed++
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

try {
    Assert-Case 'E1 Compare with no record exits 2' {
        Remove-FmsFileDoItem -Path $recordPath -Permanent -IgnoreErrors
        $code = Invoke-Fingerprint @('-Verb', 'Compare')
        if ($code -ne 2) { return "expected exit 2, got $code" }
        return $null
    }

    Assert-Case 'E2 Record writes every group' {
        $code = Invoke-Fingerprint @('-Verb', 'Record')
        if ($code -ne 0) { return "expected exit 0, got $code" }
        if (-not (Test-FmsFileDoPath -LiteralPath $recordPath)) { return 'no record written' }
        $record = Get-FmsFileDoContent -LiteralPath $recordPath -Raw -Encoding UTF8 | ConvertFrom-Json
        $names = @($record.groups.PSObject.Properties.Name)
        foreach ($expected in @('phone-src', 'wear-src', 'play-listing', 'docs', 'scripts', 'specs-archive')) {
            if ($names -notcontains $expected) { return "group '$expected' missing from the record" }
        }
        return $null
    }

    Assert-Case 'E3 an unchanged tree compares stable' {
        $code = Invoke-Fingerprint @('-Verb', 'Compare')
        if ($code -ne 0) { return "expected exit 0, got $code" }
        $state = Get-CompareJson
        if ($state.status -ne 'stable') { return "expected status stable, got '$($state.status)'" }
        return $null
    }

    Assert-Case 'E4 a changed file moves its group and only its group' {
        Set-FmsFileDoContent -LiteralPath (Join-Path $root 'docs\one.md') -Value 'one changed' -Encoding UTF8
        $code = Invoke-Fingerprint @('-Verb', 'Compare')
        if ($code -ne 3) { return "expected exit 3, got $code" }
        $state = Get-CompareJson
        if (@($state.moved) -notcontains 'docs') { return "expected docs among moved, got '$($state.moved -join ',')'" }
        if (@($state.moved) -contains 'phone-src') { return 'phone-src reported moved although nothing under it changed' }
        return $null
    }

    Assert-Case 'E5 a new file moves its group' {
        [void](Invoke-Fingerprint @('-Verb', 'Record'))
        Set-FmsFileDoContent -LiteralPath (Join-Path $root 'wear\src\Watch.kt') -Value 'class Watch' -Encoding UTF8
        $code = Invoke-Fingerprint @('-Verb', 'Compare')
        if ($code -ne 3) { return "expected exit 3, got $code" }
        $state = Get-CompareJson
        if (@($state.moved) -notcontains 'wear-src') { return "expected wear-src among moved, got '$($state.moved -join ',')'" }
        return $null
    }

    Assert-Case 'E6 a deleted file moves its group' {
        [void](Invoke-Fingerprint @('-Verb', 'Record'))
        Remove-FmsFileDoItem -Path (Join-Path $root 'wear\src\Watch.kt') -Permanent
        $code = Invoke-Fingerprint @('-Verb', 'Compare')
        if ($code -ne 3) { return "expected exit 3, got $code" }
        $state = Get-CompareJson
        if (@($state.moved) -notcontains 'wear-src') { return "expected wear-src among moved, got '$($state.moved -join ',')'" }
        return $null
    }

    # An older record carries fewer groups than the script now declares. Reporting the new one as
    # unchanged would silently exempt a whole class of gate from the second pass.
    Assert-Case 'E7 a group the record does not carry counts as moved' {
        [void](Invoke-Fingerprint @('-Verb', 'Record'))
        $record = Get-FmsFileDoContent -LiteralPath $recordPath -Raw -Encoding UTF8 | ConvertFrom-Json
        $record.groups.PSObject.Properties.Remove('docs')
        Set-FmsFileDoContent -LiteralPath $recordPath -Value ($record | ConvertTo-Json -Depth 6) -Encoding UTF8
        $code = Invoke-Fingerprint @('-Verb', 'Compare')
        if ($code -ne 3) { return "expected exit 3, got $code" }
        $state = Get-CompareJson
        if (@($state.moved) -notcontains 'docs') { return "expected docs among moved, got '$($state.moved -join ',')'" }
        return $null
    }

    Assert-Case 'E8 an unreadable record exits 2' {
        Set-FmsFileDoContent -LiteralPath $recordPath -Value 'not json' -Encoding UTF8
        $code = Invoke-Fingerprint @('-Verb', 'Compare')
        if ($code -ne 2) { return "expected exit 2, got $code" }
        return $null
    }

    Assert-Case 'E9 a missing group directory is not an error' {
        Remove-FmsFileDoItem -Path (Join-Path $root 'play') -Permanent
        $code = Invoke-Fingerprint @('-Verb', 'Record')
        if ($code -ne 0) { return "expected exit 0, got $code" }
        return $null
    }

    # S4249: the watch sweep's own fingerprint.
    Assert-Case 'E10 the wear scope writes its own record with only its groups' {
        $wearRecordPath = Join-Path $root 'temp\RELEASE-FREEZE-FINGERPRINTS-WEAR.json'
        $code = Invoke-Fingerprint @('-Verb', 'Record', '-Scope', 'wear')
        if ($code -ne 0) { return "expected exit 0, got $code" }
        if (-not (Test-FmsFileDoPath -LiteralPath $wearRecordPath)) { return 'no wear record written' }
        $record = Get-FmsFileDoContent -LiteralPath $wearRecordPath -Raw -Encoding UTF8 | ConvertFrom-Json
        $names = (@($record.groups.PSObject.Properties.Name) | Sort-Object) -join ','
        if ($names -ne 'docs,scripts,wear-src') { return "expected docs,scripts,wear-src, got '$names'" }
        if ($record.scope -ne 'wear') { return "expected scope wear, got '$($record.scope)'" }
        return $null
    }

    Assert-Case 'E11 the wear scope ignores a moved phone-src group' {
        [void](Invoke-Fingerprint @('-Verb', 'Record', '-Scope', 'wear'))
        Set-FmsFileDoContent -LiteralPath (Join-Path $root 'app_v2\src\Main.kt') -Value 'class Main2' -Encoding UTF8
        $code = Invoke-Fingerprint @('-Verb', 'Compare', '-Scope', 'wear')
        if ($code -ne 0) { return "expected exit 0 for the wear scope, got $code" }
        [void](Invoke-Fingerprint @('-Verb', 'Record'))
        Set-FmsFileDoContent -LiteralPath (Join-Path $root 'app_v2\src\Main.kt') -Value 'class Main3' -Encoding UTF8
        $code = Invoke-Fingerprint @('-Verb', 'Compare')
        if ($code -ne 3) { return "expected exit 3 for the phone scope, got $code" }
        return $null
    }

    # S4498: `since` is the time a group's current hash was first recorded. The previous record is
    # backdated by hand so the cases need no sleep to tell "kept" from "restamped".
    function Set-RecordBackdated {
        param([string] $Path, [switch] $DropSince)
        $record = Get-FmsFileDoContent -LiteralPath $Path -Raw -Encoding UTF8 | ConvertFrom-Json
        $record.recordedAt = '2026-01-01T00:00:00'
        foreach ($group in $record.groups.PSObject.Properties) {
            if ($DropSince) { $group.Value.PSObject.Properties.Remove('since') }
            else { $group.Value.since = '2026-01-01T00:00:00' }
        }
        Set-FmsFileDoContent -LiteralPath $Path -Value ($record | ConvertTo-Json -Depth 6) -Encoding UTF8
    }

    function Get-SinceOf {
        param([string] $Path, [string] $Group)
        $record = Get-FmsFileDoContent -LiteralPath $Path -Raw -Encoding UTF8 | ConvertFrom-Json
        $value = $record.groups.$Group.since
        if ($value -is [datetime]) { return $value.ToString('s') }
        return [string]$value
    }

    Assert-Case 'E12 a re-record keeps since for an unchanged group and restamps a moved one' {
        [void](Invoke-Fingerprint @('-Verb', 'Record'))
        Set-RecordBackdated -Path $recordPath
        Set-FmsFileDoContent -LiteralPath (Join-Path $root 'docs\one.md') -Value 'one moved again' -Encoding UTF8
        $code = Invoke-Fingerprint @('-Verb', 'Record')
        if ($code -ne 0) { return "expected exit 0, got $code" }
        $kept = Get-SinceOf -Path $recordPath -Group 'wear-src'
        if ($kept -ne '2026-01-01T00:00:00') { return "wear-src did not move, its since should be kept, got '$kept'" }
        $kept = Get-SinceOf -Path $recordPath -Group 'phone-src'
        if ($kept -ne '2026-01-01T00:00:00') { return "phone-src did not move, its since should be kept, got '$kept'" }
        $restamped = Get-SinceOf -Path $recordPath -Group 'docs'
        if ($restamped -eq '2026-01-01T00:00:00') { return 'docs moved, its since should carry the new recordedAt' }
        $record = Get-FmsFileDoContent -LiteralPath $recordPath -Raw -Encoding UTF8 | ConvertFrom-Json
        $recordedAt = if ($record.recordedAt -is [datetime]) { $record.recordedAt.ToString('s') } else { [string]$record.recordedAt }
        if ($restamped -ne $recordedAt) { return "docs since '$restamped' should equal recordedAt '$recordedAt'" }
        return $null
    }

    Assert-Case 'E13 a record written before S4498 hands its recordedAt on as since' {
        [void](Invoke-Fingerprint @('-Verb', 'Record'))
        Set-RecordBackdated -Path $recordPath -DropSince
        $code = Invoke-Fingerprint @('-Verb', 'Record')
        if ($code -ne 0) { return "expected exit 0, got $code" }
        $carried = Get-SinceOf -Path $recordPath -Group 'wear-src'
        if ($carried -ne '2026-01-01T00:00:00') { return "an unchanged group should inherit the old recordedAt, got '$carried'" }
        return $null
    }

    Assert-Case 'E14 a first record stamps every group with its own recordedAt' {
        Remove-FmsFileDoItem -Path $recordPath -Permanent -IgnoreErrors
        $code = Invoke-Fingerprint @('-Verb', 'Record')
        if ($code -ne 0) { return "expected exit 0, got $code" }
        $record = Get-FmsFileDoContent -LiteralPath $recordPath -Raw -Encoding UTF8 | ConvertFrom-Json
        $recordedAt = if ($record.recordedAt -is [datetime]) { $record.recordedAt.ToString('s') } else { [string]$record.recordedAt }
        foreach ($group in $record.groups.PSObject.Properties) {
            $since = Get-SinceOf -Path $recordPath -Group $group.Name
            if ($since -ne $recordedAt) { return "group '$($group.Name)' since '$since' should equal recordedAt '$recordedAt'" }
        }
        return $null
    }
}
finally {
    if ($null -eq $previousRoot) { Remove-Item Env:\FMS_REPO_ROOT -ErrorAction SilentlyContinue }
    else { $env:FMS_REPO_ROOT = $previousRoot }
    Remove-FmsFileDoItem -Path $root -Permanent -IgnoreErrors
}

if ($failures -gt 0) {
    Write-Host "release-scope-fingerprint tests: $(if ($failures -gt 0) { 'FAIL' } else { 'PASS' }) (run=$script:executed skipped=0)"
    exit 1
}
Write-Host "release-scope-fingerprint tests: $(if ($failures -gt 0) { 'FAIL' } else { 'PASS' }) (run=$script:executed skipped=0)"
exit 0
