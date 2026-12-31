#requires -Version 7.0
<#
.SYNOPSIS
    Contract suite for scripts/devtest/capture-about-evidence.ps1 (S5519, ABOUT-PAGE 1.1 section 4).

# Subject: scripts/devtest/capture-about-evidence.ps1

.DESCRIPTION
    Hermetic: verifies 13-locale discovery from locales_config.xml and wear string lookup across all
    13 locales via AST helper extraction, then drives capture-about-evidence.ps1 against a temporary
    fake adb wrapper covering phone portrait+landscape, watch capture, build naming, state restoration,
    and version-mismatch failure.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/run-script-suites.ps1 -ChangedFiles "scripts/devtest/capture-about-evidence.ps1"

.NOTES
    Exit codes:
      0 - every case passed.
      1 - at least one case failed.
#>

[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '../../..')).Path
$scriptPath = Join-Path $repoRoot 'scripts/devtest/capture-about-evidence.ps1'
$localesConfigPath = Join-Path $repoRoot 'app_v2/src/main/res/xml/locales_config.xml'
$wearResRoot = Join-Path $repoRoot 'wear/src/main/res'

$passed = 0
$failed = 0
$tempRoots = [System.Collections.Generic.List[string]]::new()

function Assert-Case([string]$Name, [bool]$Condition) {
    if ($Condition) { $script:passed++; Write-Host "PASS $Name" }
    else { $script:failed++; Write-Host "FAIL $Name" }
}

function New-TempDir {
    $d = Join-Path ([System.IO.Path]::GetTempPath()) ('s5519-abt-' + [guid]::NewGuid().ToString('N'))
    $tempRoots.Add($d)
    $null = New-FmsFileDoItem -ItemType Directory -Path $d -Force
    return $d
}

try {
    # AST check: verify all 13 locales and wear localized labels resolve without any device
    $tokens = $null; $errs = $null
    $ast = [System.Management.Automation.Language.Parser]::ParseFile($scriptPath, [ref]$tokens, [ref]$errs)
    Assert-Case 'capture-about-evidence.ps1 parses with zero errors' ($errs.Count -eq 0)
    $wantedFns = @('Get-ShippedLocales', 'ConvertTo-AndroidValuesDir', 'Get-WearString', 'Test-AboutCreditInNodes')
    foreach ($fn in $ast.FindAll({ param($n) $n -is [System.Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -in $wantedFns }, $true)) {
        . ([scriptblock]::Create($fn.Extent.Text))
    }
    $shipped = @(Get-ShippedLocales -ConfigPath $localesConfigPath)
    Assert-Case 'all 13 shipped locales discovered from locales_config.xml' ($shipped.Count -eq 13 -and ($shipped -contains 'zh-Hans') -and ($shipped -contains 'ar') -and ($shipped -contains 'ur'))
    Assert-Case 'zh-Hans maps to values-b+zh+Hans' ((ConvertTo-AndroidValuesDir 'zh-Hans') -ceq 'values-b+zh+Hans')

    $wearLabelsOk = $true
    foreach ($loc in $shipped) {
        $s = Get-WearString -Key 'settings' -Locale $loc
        $a = Get-WearString -Key 'about' -Locale $loc
        if ([string]::IsNullOrWhiteSpace($s) -or [string]::IsNullOrWhiteSpace($a)) { $wearLabelsOk = $false }
    }
    Assert-Case 'wear settings and about strings resolve in all 13 locales' $wearLabelsOk

    $work = New-TempDir
    $stubPath = Join-Path $work 'fake-adb.ps1'
    $logFile = Join-Path $work 'calls.log'
    $stubBody = @'
param(
    [Parameter(Position = 0)][string]$Verb,
    [string]$Cmd = '',
    [string]$ResourceId = '',
    [string]$Label = '',
    [string]$DeviceId = '',
    [string]$Package = '',
    [string]$OutDir = '',
    [switch]$Ids,
    [switch]$Exact,
    [switch]$Json
)
Add-Content -LiteralPath $env:FMS_ABT_LOG -Value "$DeviceId $Verb $Cmd $ResourceId $Label"
$verShown = if ($env:FMS_ABT_SHOWN_VER) { $env:FMS_ABT_SHOWN_VER } else { '2.62.1210.0900' }

switch ($Verb) {
    'devices' { Write-Output '{"ok":true,"data":[{"serial":"emulator-5554","state":"ok"},{"serial":"emulator-5556","state":"ok"}]}'; exit 0 }
    'shell' {
        if ($Cmd -match '^dumpsys package ') {
            Write-Output '{"ok":true,"data":{"out":"versionCode=2621210 minSdk=26\nversionName=2.62.1210.0900-NoLegal-DEBUG\ninstallerPackageName=com.android.vending"}}'
            exit 0
        }
        if ($Cmd -match 'get-app-locales') { Write-Output '{"ok":true,"data":{"out":"Locales for app are []"}}'; exit 0 }
        if ($Cmd -match 'settings get') { Write-Output '{"ok":true,"data":{"out":"1"}}'; exit 0 }
        Write-Output '{"ok":true,"data":{"out":""}}'; exit 0
    }
    'uidump' {
        $nodes = @(
            @{ resIdShort = 'headerAboutApp'; text = 'About'; x1 = 0; y1 = 0; x2 = 100; y2 = 40 },
            @{ resIdShort = 'tvAboutVersion'; text = "Version $verShown"; x1 = 0; y1 = 40; x2 = 100; y2 = 80 },
            @{ resIdShort = 'tvAboutAuthor'; text = 'Author: Serhii Zhyhunenko'; x1 = 0; y1 = 80; x2 = 100; y2 = 120 },
            @{ resIdShort = 'tvAboutAuthorSite'; text = 'https://sza.od.ua'; x1 = 0; y1 = 120; x2 = 100; y2 = 160 }
        )
        Write-Output (@{ ok = $true; data = @{ nodes = $nodes } } | ConvertTo-Json -Compress -Depth 5)
        exit 0
    }
    'shot' {
        $f = Join-Path $OutDir ('shot-' + [guid]::NewGuid().ToString('N') + '.png')
        [System.IO.File]::WriteAllText($f, "fake-about-$DeviceId")
        Write-Output (@{ ok = $true; data = @{ file = $f } } | ConvertTo-Json -Compress -Depth 4)
        exit 0
    }
    default { Write-Output '{"ok":true,"data":{}}'; exit 0 }
}
'@
    (Write-FmsFileDoText ($stubPath) ($stubBody) ([System.Text.UTF8Encoding]::new($false)))
    $env:FMS_ABT_LOG = $logFile

    $null = & pwsh -NoProfile -File $scriptPath -AdbWrapper $stubPath 2>&1
    Assert-Case 'missing both device ids exits 2' ($LASTEXITCODE -eq 2)

    $outSlice = Join-Path $work 'out-slice'
    $null = & pwsh -NoProfile -File $scriptPath -PhoneDeviceId 'emulator-5554' -WatchDeviceId 'emulator-5556' -Locales 'en,zh-Hans' -OutDir $outSlice -SettleSeconds 0 -AdbWrapper $stubPath 2>&1
    Assert-Case 'phone + watch capture for en,zh-Hans exits 0' ($LASTEXITCODE -eq 0)

    $manifest = Get-FmsFileDoContent -LiteralPath (Join-Path $outSlice 'manifest.json') -Raw | ConvertFrom-Json
    Assert-Case 'phone captures portrait + landscape and watch captures zh-Hans' (
        $manifest.phone.Count -eq 2 -and $manifest.watch.Count -eq 2 -and
        (Test-FmsFileDoPath -LiteralPath (Join-Path $outSlice 'phone/about-zh-Hans-portrait.png')) -and
        (Test-FmsFileDoPath -LiteralPath (Join-Path $outSlice 'phone/about-zh-Hans-landscape.png')) -and
        (Test-FmsFileDoPath -LiteralPath (Join-Path $outSlice 'watch/about-zh-Hans.png'))
    )
    Assert-Case 'manifest names both installed builds and report.md exists' (
        $manifest.phoneBuild.versionName -eq '2.62.1210.0900-NoLegal-DEBUG' -and
        $manifest.watchBuild.versionName -eq '2.62.1210.0900-NoLegal-DEBUG' -and
        (Test-FmsFileDoPath -LiteralPath (Join-Path $outSlice 'report.md'))
    )

    $calls = Get-FmsFileDoContent -LiteralPath $logFile -Raw
    Assert-Case 'phone and watch app locales restored in finally' ($calls -match 'emulator-5554 shell cmd locale set-app-locales .* --locales ""' -and $calls -match 'emulator-5556 shell cmd locale set-app-locales .* --locales ""')

    $env:FMS_ABT_SHOWN_VER = '1.0.0.0'
    $null = & pwsh -NoProfile -File $scriptPath -PhoneDeviceId 'emulator-5554' -Locales 'en' -OutDir (Join-Path $work 'out-bad') -SettleSeconds 0 -SkipLandscape -AdbWrapper $stubPath 2>&1
    Assert-Case 'version mismatch on screen fails exit 1' ($LASTEXITCODE -eq 1)
}
finally {
    Remove-Item Env:FMS_ABT_LOG -ErrorAction SilentlyContinue
    Remove-Item Env:FMS_ABT_SHOWN_VER -ErrorAction SilentlyContinue
    Remove-FmsFileDoItem -Path $tempRoots -Permanent -IgnoreErrors
}

Write-Host "capture-about-evidence tests: $(if ($failed -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($passed + $failed) skipped=0)"
if ($failed -gt 0) { exit 1 }
exit 0
