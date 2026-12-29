#requires -Version 7.0
<#
.SYNOPSIS
    Contract suite for scripts/devtest/capture-exchange-mark.ps1 (S5519, EXCHANGE-MARK 0.7 rung 3).

# Subject: scripts/devtest/capture-exchange-mark.ps1

.DESCRIPTION
    Hermetic: verifies all declared places in docs/EXCHANGE_MARK_PLACES.md have recipes via AST
    inspection, then drives capture-exchange-mark.ps1 against a temporary fake adb wrapper script
    covering reachable, state-dependent, help, light/dark, strict mode, device-state restoration,
    and unmapped-place refusal.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/run-script-suites.ps1 -ChangedFiles "scripts/devtest/capture-exchange-mark.ps1"

.NOTES
    Exit codes:
      0 - every case passed.
      1 - at least one case failed.
#>

[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } }; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '../../..')).Path
$scriptPath = Join-Path $repoRoot 'scripts/devtest/capture-exchange-mark.ps1'
$placesDoc = Join-Path $repoRoot 'docs/EXCHANGE_MARK_PLACES.md'

$passed = 0
$failed = 0
$tempRoots = [System.Collections.Generic.List[string]]::new()

function Assert-Case([string]$Name, [bool]$Condition) {
    if ($Condition) { $script:passed++; Write-Host "PASS $Name" }
    else { $script:failed++; Write-Host "FAIL $Name" }
}

function New-TempDir {
    $d = Join-Path ([System.IO.Path]::GetTempPath()) ('s5519-exm-' + [guid]::NewGuid().ToString('N'))
    $tempRoots.Add($d)
    $null = New-FmsFileDoItem -ItemType Directory -Path $d -Force
    return $d
}

try {
    # AST check: parses cleanly and covers all 10 declared places in docs/EXCHANGE_MARK_PLACES.md
    $tokens = $null; $errs = $null
    $ast = [System.Management.Automation.Language.Parser]::ParseFile($scriptPath, [ref]$tokens, [ref]$errs)
    Assert-Case 'capture-exchange-mark.ps1 parses with zero errors' ($errs.Count -eq 0)
    $fn = $ast.Find({ param($n) $n -is [System.Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -eq 'Get-DeclaredExchangePlaces' }, $true)
    . ([scriptblock]::Create($fn.Extent.Text))
    $declared = @(Get-DeclaredExchangePlaces -DocPath $placesDoc)
    $rawText = (Read-FmsFileDoText ($scriptPath))
    $allMapped = ($declared.Count -eq 10) -and (@($declared | Where-Object { $rawText -notmatch "'$([regex]::Escape($_))'\s*=" }).Count -eq 0)
    Assert-Case 'all 10 declared places in docs/EXCHANGE_MARK_PLACES.md have recipes' $allMapped

    $work = New-TempDir
    $stubPath = Join-Path $work 'fake-adb.ps1'
    $stateFile = Join-Path $work 'stub-state.txt'
    $logFile = Join-Path $work 'stub-calls.log'
    $stubBody = @'
param(
    [Parameter(Position = 0)][string]$Verb,
    [string]$Cmd = '',
    [string]$ResourceId = '',
    [string]$DeviceId = '',
    [string]$Package = '',
    [string]$OutDir = '',
    [switch]$Ids,
    [switch]$Exact,
    [switch]$Json
)
$stateFile = $env:FMS_EXM_STATE
$logFile = $env:FMS_EXM_LOG
Add-Content -LiteralPath $logFile -Value "$Verb $Cmd $ResourceId"
$screen = if (Test-Path -LiteralPath $stateFile) { (Get-Content -LiteralPath $stateFile -Raw).Trim() } else { 'SettingsActivity' }

switch ($Verb) {
    'devices' { Write-Output '{"ok":true,"data":[{"serial":"emulator-5554","state":"ok"}]}'; exit 0 }
    'stop' { Set-Content -LiteralPath $stateFile -Value 'Stopped'; Write-Output '{"ok":true,"data":{}}'; exit 0 }
    'shell' {
        if ($Cmd -match 'SettingsActivity') { Set-Content -LiteralPath $stateFile -Value 'SettingsActivity'; Write-Output '{"ok":true,"data":{"out":"Starting"}}'; exit 0 }
        if ($Cmd -match 'input keyevent 131') { Set-Content -LiteralPath $stateFile -Value 'HelpPageActivity'; Write-Output '{"ok":true,"data":{"out":""}}'; exit 0 }
        if ($Cmd -match 'topResumedActivity') { Write-Output ("{`"ok`":true,`"data`":{`"out`":`"topResumedActivity=$screen`"}}"); exit 0 }
        if ($Cmd -match 'versionName=') { Write-Output '{"ok":true,"data":{"out":"    versionName=2.62.1210.0900"}}'; exit 0 }
        if ($Cmd -match 'get-app-locales') { Write-Output '{"ok":true,"data":{"out":"Locales for app are []"}}'; exit 0 }
        if ($Cmd -match '^cmd uimode night$') { Write-Output '{"ok":true,"data":{"out":"Night mode: no"}}'; exit 0 }
        if ($Cmd -match 'settings get') { Write-Output '{"ok":true,"data":{"out":"1"}}'; exit 0 }
        Write-Output '{"ok":true,"data":{"out":""}}'; exit 0
    }
    'tap-id' {
        if ($ResourceId -eq 'btnSftpExchangeMyDevices') { Set-Content -LiteralPath $stateFile -Value 'MyDevicesActivity' }
        elseif ($ResourceId -eq 'btnOpenExternalControl') { Set-Content -LiteralPath $stateFile -Value 'ExternalControlActivity' }
        Write-Output '{"ok":true,"data":{}}'; exit 0
    }
    'uidump' {
        $nodes = @(
            @{ resIdShort = 'headerSftpExchange'; x1 = 0; y1 = 0; x2 = 100; y2 = 50 },
            @{ resIdShort = 'rowSftpExchangeEnabled'; x1 = 0; y1 = 50; x2 = 100; y2 = 100 },
            @{ resIdShort = 'btnSftpExchangeMyDevices'; x1 = 0; y1 = 100; x2 = 100; y2 = 150 }
        )
        Write-Output (@{ ok = $true; data = @{ nodes = $nodes } } | ConvertTo-Json -Compress -Depth 5)
        exit 0
    }
    'shot' {
        $f = Join-Path $OutDir ('shot-' + [guid]::NewGuid().ToString('N') + '.png')
        [System.IO.File]::WriteAllText($f, "fake-png-$screen")
        Write-Output (@{ ok = $true; data = @{ file = $f } } | ConvertTo-Json -Compress -Depth 4)
        exit 0
    }
    default { Write-Output '{"ok":true,"data":{}}'; exit 0 }
}
'@
    (Write-FmsFileDoText ($stubPath) ($stubBody) ([System.Text.UTF8Encoding]::new($false)))
    $env:FMS_EXM_STATE = $stateFile
    $env:FMS_EXM_LOG = $logFile

    $outDir = Join-Path $work 'out'
    $null = & pwsh -NoProfile -File $scriptPath -DeviceId 'emulator-5554' -Places 'settings-rows,server-card,help-settings-general' -Themes 'light,dark' -OutDir $outDir -SettleSeconds 0 -AdbWrapper $stubPath 2>&1
    Assert-Case 'light/dark capture slice exits 0' ($LASTEXITCODE -eq 0)

    $manifestPath = Join-Path $outDir 'manifest.json'
    $reportPath = Join-Path $outDir 'report.md'
    Assert-Case 'manifest.json and report.md are written' ((Test-FmsFileDoPath -LiteralPath $manifestPath) -and (Test-FmsFileDoPath -LiteralPath $reportPath))

    $manifest = Get-FmsFileDoContent -LiteralPath $manifestPath -Raw | ConvertFrom-Json
    Assert-Case '2 reachable x 2 themes = 4 captured, 1 state-dependent x 2 = 2' ($manifest.captured -eq 4 -and $manifest.stateDependent -eq 2 -and $manifest.failed -eq 0)
    Assert-Case 'light and dark PNGs exist for settings-rows and help-settings-general' (
        (Test-FmsFileDoPath -LiteralPath (Join-Path $outDir 'settings-rows-light.png')) -and
        (Test-FmsFileDoPath -LiteralPath (Join-Path $outDir 'settings-rows-dark.png')) -and
        (Test-FmsFileDoPath -LiteralPath (Join-Path $outDir 'help-settings-general-light.png')) -and
        (Test-FmsFileDoPath -LiteralPath (Join-Path $outDir 'help-settings-general-dark.png'))
    )

    $calls = Get-FmsFileDoContent -LiteralPath $logFile -Raw
    Assert-Case 'device night mode and rotation restored in finally' ($calls -match 'cmd uimode night no' -and $calls -match 'settings put system accelerometer_rotation 1')

    # StrictStateDependent exits 1 on a single state-dependent place
    $null = & pwsh -NoProfile -File $scriptPath -DeviceId 'emulator-5554' -Places 'server-card' -Themes @('light') -OutDir (Join-Path $work 'out-strict') -SettleSeconds 0 -StrictStateDependent -AdbWrapper $stubPath 2>&1
    Assert-Case '-StrictStateDependent exits 1 when server-card is absent' ($LASTEXITCODE -eq 1)

    # Doc with unmapped place exits 2 before touching device
    $badDoc = Join-Path $work 'BAD_PLACES.md'
    (Write-FmsFileDoText ($badDoc) ("# Test`n- ``unmapped-place`` - unknown`n") ([System.Text.UTF8Encoding]::new($false)))
    $null = & pwsh -NoProfile -File $scriptPath -DeviceId 'emulator-5554' -OutDir (Join-Path $work 'out-bad') -PlacesDoc $badDoc -AdbWrapper $stubPath 2>&1
    Assert-Case 'unmapped place in places doc exits 2' ($LASTEXITCODE -eq 2)
}
finally {
    Remove-Item Env:FMS_EXM_STATE -ErrorAction SilentlyContinue
    Remove-Item Env:FMS_EXM_LOG -ErrorAction SilentlyContinue
    Remove-FmsFileDoItem -Path $tempRoots -Permanent -IgnoreErrors
}

Write-Host "capture-exchange-mark tests: $(if ($failed -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($passed + $failed) skipped=0)"
if ($failed -gt 0) { exit 1 }
exit 0
