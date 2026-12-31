#requires -Version 7.0
# Tier: release
<#
.SYNOPSIS
    Contract tests for scripts/quality/assert-libvlc-delivery.ps1 (FMSAND-6026).

.DESCRIPTION
    Runs offline: a stub gh answers for the release and a small synthetic file stands in for
    libvlc.so, so every verdict is decided by altered copies of the real manifest.

.NOTES
    Exit codes:
    0 - every case passed.
    1 - at least one case failed.
#>

[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

$ErrorActionPreference = 'Stop'

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '../../..')).Path
$gate = Join-Path $repoRoot 'scripts/quality/assert-libvlc-delivery.ps1'
$source = Get-FmsFileDoContent -LiteralPath (Join-Path $repoRoot 'scripts/builders/libvlc-delivery.json') -Raw
$work = Join-Path ([IO.Path]::GetTempPath()) "libvlc-delivery-tests-$PID"
New-FmsFileDoItem -ItemType Directory -Force -Path $work | Out-Null
$failures = 0

function New-Case {
    # Writes a synthetic libvlc.so holding exactly the disclosed parts (plus -ExtraText), a manifest that
    # pins it, and a gh stub whose release carries every pinned asset except -MissingAsset.
    param([string]$Id, [string]$ExtraText = '', [string]$DropModule = '', [string]$MissingAsset = '')
    $doc = $source | ConvertFrom-Json
    $current = $doc.revisions | Where-Object rev -EQ $doc.currentRev
    $parts = @($current.gplModules | Where-Object { $_ -ne $DropModule }) + @($doc.gplLibraries.marker) + @($ExtraText)
    $so = Join-Path $work "$Id.so"
    [IO.File]::WriteAllBytes($so, [Text.Encoding]::Latin1.GetBytes(($parts -join "`0")))
    $assets = foreach ($revision in $doc.revisions) {
        foreach ($pin in @($revision.files) + @($revision.sources, $revision.buildConfig)) {
            if ($pin.asset -ne $MissingAsset) { @{ name = $pin.asset; digest = "sha256:$($pin.sha256)" } }
        }
    }
    $release = Join-Path $work "$Id.release.json"
    Set-FmsFileDoContent -LiteralPath $release -Value (@{ assets = @($assets) } | ConvertTo-Json -Depth 4) -Encoding utf8
    $gh = Join-Path $work "$Id.gh.ps1"
    Set-FmsFileDoContent -LiteralPath $gh -Value "[IO.File]::ReadAllText('$release'); `$global:LASTEXITCODE = 0" -Encoding utf8
    return @{ So = $so; Gh = $gh }
}

function Invoke-Gate {
    param([hashtable]$GateArgs)
    $flat = foreach ($key in $GateArgs.Keys) { "-$key"; if ($GateArgs[$key] -isnot [bool]) { $GateArgs[$key] } }
    $output = & pwsh -NoProfile -File $gate @flat 2>&1
    return [pscustomobject]@{ Code = $LASTEXITCODE; Text = ($output | Out-String) }
}

function Assert-Verdict {
    param([string]$Name, $Result, [int]$Code, [string[]]$Has = @(), [string[]]$HasNot = @())
    $wrong = @()
    if ($Result.Code -ne $Code) { $wrong += "expected exit $Code, got $($Result.Code)" }
    foreach ($text in $Has) { if (-not $Result.Text.Contains($text)) { $wrong += "missing '$text'" } }
    foreach ($text in $HasNot) { if ($Result.Text.Contains($text)) { $wrong += "unexpected '$text'" } }
    if ($wrong.Count -gt 0) {
        Write-Host "FAIL  $Name - $($wrong -join '; ')`n$($Result.Text)" -ForegroundColor Red
        $script:failures++
    } else { Write-Host "PASS  $Name" }
}

try {
    $noGh = Join-Path $work 'no-such-gh.exe'

    # The synthetic binary never has the pinned hash, so that one finding is present in every -SoPath case.
    $clean = New-Case -Id 'clean'
    Assert-Verdict 'only the hash finding for a binary that is not the pinned one' `
        (Invoke-Gate @{ SoPath = $clean.So; GhPath = $clean.Gh }) 1 `
        -Has @('is not the pinned v2 binary', 'FAIL (1 finding(s)') -HasNot @('isolation:', 'pins:', 'notice:', 'release:')

    $extra = New-Case -Id 'extra' -ExtraText '../../modules/codec/x265.c'
    Assert-Verdict 'an undisclosed GPL library is named' (Invoke-Gate @{ SoPath = $extra.So; GhPath = $extra.Gh }) 1 `
        -Has @('libvlc.so contains x265')

    $gone = New-Case -Id 'gone' -DropModule 'modules/codec/x264.c'
    Assert-Verdict 'a disclosed module absent from the binary is named' (Invoke-Gate @{ SoPath = $gone.So; GhPath = $gone.Gh }) 1 `
        -Has @('disclosed GPL module modules/codec/x264.c is not in libvlc.so')

    $unhosted = New-Case -Id 'unhosted' -MissingAsset 'libvlc-3.7.8-sources-v2.tar'
    Assert-Verdict 'a binary hosted without its source archive is named' (Invoke-Gate @{ SoPath = $unhosted.So; GhPath = $unhosted.Gh }) 1 `
        -Has @('does not carry libvlc-3.7.8-sources-v2.tar')

    $wrongLicence = Join-Path $work 'licence.json'
    Set-FmsFileDoContent -LiteralPath $wrongLicence -Value ($source -replace '"spdx": "[^"]+"', '"spdx": "LGPL-2.1-or-later"') -Encoding utf8
    Assert-Verdict 'a notice that disagrees with the binary is named' (Invoke-Gate @{ ManifestPath = $wrongLicence; GhPath = $noGh; AllowOffline = $true }) 1 `
        -Has @('the binary is LGPL-2.1-or-later')

    $absent = Join-Path $work 'absent.so'
    Assert-Verdict 'nothing readable is cannot-verify' (Invoke-Gate @{ SoPath = $absent; GhPath = $noGh }) 2 -Has @('COULD NOT VERIFY')
    Assert-Verdict '-AllowOffline passes the static subjects and names what was not read' `
        (Invoke-Gate @{ SoPath = $absent; GhPath = $noGh; AllowOffline = $true }) 0 -Has @('PASS', 'not read under -AllowOffline')
    Assert-Verdict 'a missing manifest is cannot-verify' (Invoke-Gate @{ ManifestPath = $absent }) 2 -Has @('COULD NOT VERIFY (missing')
} finally {
    [IO.Directory]::Delete($work, $true)
}

if ($failures -gt 0) {
    Write-Host "assert-libvlc-delivery.tests: FAIL ($failures case(s))" -ForegroundColor Red
    exit 1
}
Write-Host 'assert-libvlc-delivery.tests: PASS' -ForegroundColor Green
exit 0
