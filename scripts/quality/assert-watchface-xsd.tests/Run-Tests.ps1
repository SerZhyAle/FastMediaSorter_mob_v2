#requires -Version 7.0
<#
.SYNOPSIS
    Contract tests for scripts/quality/assert-watchface-xsd.ps1 and its wiring (S4953).

.DESCRIPTION
    Cases that need the real validator use the gate's own per-user cache and are skipped, not failed,
    when it cannot be fetched. The integrity cases and the builder wiring case run offline. The
    builder is exercised as a copy in a sandbox with a refusing stub in place of the gate, so no case
    reaches the build lock or gradle.

.NOTES
    Exit codes:
    0 - every case passed or was skipped for want of the validator.
    1 - at least one case failed.
#>

[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

$qualityDir = Split-Path -Parent $PSScriptRoot
$repoRoot = (Resolve-Path (Join-Path $qualityDir '..\..')).Path
$gate = Join-Path $qualityDir 'assert-watchface-xsd.ps1'
$builder = Join-Path $repoRoot 'scripts\builders\build-watchface-release.ps1'
$markup = Join-Path $repoRoot 'watchface\src\main\res\raw\watchface.xml'
foreach ($required in @($gate, $builder, $markup)) {
    if (-not (Test-FmsFileDoPath -LiteralPath $required)) {
        Write-Error "subject not found: $required" -ErrorAction Continue
        exit 1
    }
}

$sandbox = Join-Path ([System.IO.Path]::GetTempPath()) "s4953-$([guid]::NewGuid().ToString('N'))"
New-FmsFileDoItem -ItemType Directory -Path $sandbox | Out-Null
$pin = Get-FmsFileDoContent -LiteralPath (Join-Path $qualityDir 'watchface-validator-pin.json') -Raw | ConvertFrom-Json
$failures = 0

function Invoke-Gate {
    param([hashtable]$GateArgs = @{})
    $output = & $gate @GateArgs *>&1 | Out-String
    return [pscustomobject]@{ Code = $LASTEXITCODE; Text = $output }
}

function New-Pin {
    param([string]$Name, [string]$Url)
    $path = Join-Path $sandbox $Name
    @{ url = $Url; sha256 = $pin.sha256 } | ConvertTo-Json | Set-FmsFileDoContent -LiteralPath $path
    return $path
}

function Assert-Case {
    param([string]$Name, [scriptblock]$Body)
    $message = & $Body
    if ($message -eq 'SKIP') {
        Write-Host "SKIP  $Name - the validator cannot be fetched"
    } elseif ($message) {
        Write-Host "FAIL  $Name - $message" -ForegroundColor Red
        $script:failures++
    } else {
        Write-Host "PASS  $Name"
    }
}

try {
    $tree = Invoke-Gate
    $validatorMissing = $tree.Code -eq 2 -and $tree.Text -match 'cannot be fetched'

    Assert-Case 'the markup in the tree passes' {
        if ($validatorMissing) { 'SKIP' }
        elseif ($tree.Code -ne 0) { "expected exit 0, got $($tree.Code): $($tree.Text)" }
    }

    Assert-Case 'an invalid attribute value fails although the validator exits 0' {
        if ($validatorMissing) { return 'SKIP' }
        $source = Get-FmsFileDoContent -LiteralPath $markup -Raw
        $broken = ([regex]'align="CENTER"').Replace($source, 'align="RIGHT"', 1)
        if ($broken -ceq $source) { return 'the markup holds no align="CENTER" to break' }
        $path = Join-Path $sandbox 'broken.xml'
        Set-FmsFileDoContent -LiteralPath $path -Value $broken -NoNewline
        $r = Invoke-Gate @{ XmlPath = $path }
        if ($r.Code -ne 1) { "expected exit 1, got $($r.Code): $($r.Text)" }
        elseif ($r.Text -notmatch 'SEVERE') { "the refusal does not quote the validator: $($r.Text)" }
    }

    Assert-Case 'a local source with the pinned bytes fills an empty cache' {
        if ($validatorMissing) { return 'SKIP' }
        $cached = Join-Path $env:LOCALAPPDATA "FastMediaSorter\tools\wff-validator\$($pin.sha256)\wff-validator.jar"
        $r = Invoke-Gate @{ PinFile = (New-Pin 'local.json' $cached); CacheDir = (Join-Path $sandbox 'cache-local') }
        if ($r.Code -ne 0) { "expected exit 0, got $($r.Code): $($r.Text)" }
    }

    Assert-Case 'an unreachable source with an empty cache is cannot-verify' {
        $r = Invoke-Gate @{
            PinFile = (New-Pin 'unreachable.json' 'https://s4953-validator.invalid/wff-validator.jar')
            CacheDir = (Join-Path $sandbox 'cache-empty')
            TimeoutSec = 10
        }
        if ($r.Code -ne 2) { "expected exit 2, got $($r.Code): $($r.Text)" }
        elseif ($r.Text -notmatch 'cannot be fetched') { "verdict does not say why: $($r.Text)" }
    }

    Assert-Case 'bytes that differ from the pin are never run, cached or fetched' {
        $wrong = Join-Path $sandbox 'wrong.jar'
        Set-FmsFileDoContent -LiteralPath $wrong -Value 'not the validator'
        $cache = Join-Path $sandbox 'cache-tampered'
        New-FmsFileDoItem -ItemType Directory -Path (Join-Path $cache $pin.sha256) -Force | Out-Null
        Copy-FmsFileDoItem -Source $wrong -Destination (Join-Path $cache "$($pin.sha256)\wff-validator.jar") -Replace -Permanent
        $r = Invoke-Gate @{ PinFile = (New-Pin 'wrong.json' $wrong); CacheDir = $cache }
        if ($r.Code -ne 2) { "expected exit 2, got $($r.Code): $($r.Text)" }
        elseif ($r.Text -notmatch 'differs from the pin') { "verdict does not say why: $($r.Text)" }
        elseif (Get-FmsFileDoChildItem -LiteralPath (Join-Path $cache $pin.sha256) -Filter *.part -File) { 'a partial download was left behind' }
    }

    Assert-Case 'a manifest without a format version is cannot-verify' {
        $path = Join-Path $sandbox 'AndroidManifest.xml'
        Set-FmsFileDoContent -LiteralPath $path -Value '<manifest xmlns:android="http://schemas.android.com/apk/res/android" />'
        $r = Invoke-Gate @{ ManifestPath = $path }
        if ($r.Code -ne 2) { "expected exit 2, got $($r.Code): $($r.Text)" }
        elseif ($r.Text -notmatch 'format\.version') { "verdict does not name the property: $($r.Text)" }
    }

    $fakeRoot = Join-Path $sandbox 'repo'
    foreach ($dir in 'scripts\builders', 'scripts\quality', 'scripts\release') {
        New-FmsFileDoItem -ItemType Directory -Path (Join-Path $fakeRoot $dir) -Force | Out-Null
    }
    Copy-FmsFileDoItem -Source $builder -Destination (Join-Path $fakeRoot 'scripts\builders') -Replace -Permanent
    Set-FmsFileDoContent -LiteralPath (Join-Path $fakeRoot 'keystore.properties') -Value ''
    Set-FmsFileDoContent -LiteralPath (Join-Path $fakeRoot 'scripts\release\expected-signing-fingerprint.txt') -Value 'AA:BB'

    foreach ($case in @(@{ Gate = 1; Builder = 1 }, @{ Gate = 2; Builder = 2 })) {
        Assert-Case "the bundle builder stops before gradle when the gate exits $($case.Gate)" {
            Set-FmsFileDoContent -LiteralPath (Join-Path $fakeRoot 'scripts\quality\assert-watchface-xsd.ps1') -Value "exit $($case.Gate)"
            $text = & pwsh -NoProfile -File (Join-Path $fakeRoot 'scripts\builders\build-watchface-release.ps1') 2>&1 | Out-String
            if ($LASTEXITCODE -ne $case.Builder) { "expected exit $($case.Builder), got ${LASTEXITCODE}: $text" }
            elseif ($text -notmatch 'the bundle is not built') { "the builder stopped for another reason: $text" }
        }
    }
}
finally {
    Remove-FmsFileDoItem -Path $sandbox -Permanent -IgnoreErrors
}

if ($failures -gt 0) {
    Write-Host "assert-watchface-xsd.tests: FAIL ($failures case(s))" -ForegroundColor Red
    exit 1
}
Write-Host 'assert-watchface-xsd.tests: PASS' -ForegroundColor Green
exit 0
