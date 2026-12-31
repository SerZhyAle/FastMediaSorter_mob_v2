#requires -Version 7.0
<#
.SYNOPSIS
    S5519 - capture ABOUT-PAGE 1.1 section 4 evidence across all 13 shipped locales on phone and watch.

.DESCRIPTION
    Manual / release-sweep device tool. Reads the 13 shipped UI locales from
    app_v2/src/main/res/xml/locales_config.xml and captures:
      - Phone About (General settings -> "All about this application" / containerAboutCredit) in
        portrait and landscape for every requested locale;
      - Watch About (Settings -> About / AboutSettingsScreen) for every requested locale.

    For each locale and surface, inspects the UI tree to confirm ABOUT-PAGE rules 2-4 and 7:
      - displayed version contains the installed build's versionName base;
      - author credit names "Serhii Zhyhunenko" in Latin letters and "sza.od.ua".

    Device state touched (app locales, rotation lock, animation scales) is saved before the run and
    restored in `finally`. Writes <OutDir>/manifest.json and <OutDir>/report.md naming both builds.

.PARAMETER PhoneDeviceId
    adb serial of the phone emulator or test device. Omit to skip the phone pass.

.PARAMETER WatchDeviceId
    adb serial of the Wear OS emulator or watch. Omit to skip the watch pass.

.PARAMETER PhonePackage
    Phone application id. Default: com.sza.fastmediasorter.debug.

.PARAMETER WatchPackage
    Watch application id. Default: com.sza.fastmediasorter.debug.

.PARAMETER Locales
    Optional comma-separated locale tags (BCP-47, matching locales_config.xml). Default: all 13 locales.

.PARAMETER OutDir
    Destination folder for PNGs, manifest.json and report.md. Default: temp/release-captures/about-page.

.PARAMETER SkipLandscape
    Skip the phone landscape capture pass.

.PARAMETER SettleSeconds
    Wait after navigation before dumping the tree and capturing. Default: 2.

.PARAMETER AdbWrapper
    Device wrapper script. Default: scripts/devtest/adb.ps1.

.PARAMETER Help
    Show help documentation and usage.

.EXAMPLE
    pwsh -NoProfile -File scripts/devtest/capture-about-evidence.ps1 -PhoneDeviceId emulator-5554 -WatchDeviceId emulator-5556

.EXAMPLE
    pwsh -NoProfile -File scripts/devtest/capture-about-evidence.ps1 -PhoneDeviceId emulator-5554 -PhonePackage com.sza.fastmediasorter

.NOTES
    Exit codes:
      0 - every requested phone and watch locale capture passed version and author credit verification
      1 - at least one locale failed capture or version/author credit verification
      2 - precondition failure: neither -PhoneDeviceId nor -WatchDeviceId given, missing locales_config.xml,
          unknown locale, missing adb wrapper, or target device offline
#>
[CmdletBinding()]
param(
    [string]$PhoneDeviceId = '',
    [string]$WatchDeviceId = '',
    [string]$PhonePackage = 'com.sza.fastmediasorter.debug',
    [string]$WatchPackage = 'com.sza.fastmediasorter.debug',
    [string]$Locales = '',
    [string]$OutDir = '',
    [switch]$SkipLandscape,
    [int]$SettleSeconds = 2,
    [string]$AdbWrapper = '',
    [switch]$Help
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } }; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

if ($Help) {
    Get-Help $PSCommandPath
    exit 0
}

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
if ([string]::IsNullOrWhiteSpace($AdbWrapper)) { $AdbWrapper = Join-Path $repoRoot 'scripts/devtest/adb.ps1' }
if ([string]::IsNullOrWhiteSpace($OutDir)) { $OutDir = Join-Path $repoRoot 'temp/release-captures/about-page' }
elseif (-not [System.IO.Path]::IsPathRooted($OutDir)) { $OutDir = Join-Path $repoRoot $OutDir }
$localesConfigPath = Join-Path $repoRoot 'app_v2/src/main/res/xml/locales_config.xml'
$wearResRoot = Join-Path $repoRoot 'wear/src/main/res'
$workDir = Join-Path $repoRoot 'temp/scratch/about-evidence'

function Write-Fail([string]$Message) {
    Write-Error "capture-about-evidence: $Message" -ErrorAction Continue
}

if ([string]::IsNullOrWhiteSpace($PhoneDeviceId) -and [string]::IsNullOrWhiteSpace($WatchDeviceId)) {
    Write-Fail 'at least one of -PhoneDeviceId or -WatchDeviceId is required'
    exit 2
}
if (-not (Test-FmsFileDoPath -LiteralPath $AdbWrapper -PathType Leaf)) { Write-Fail "adb wrapper not found: $AdbWrapper"; exit 2 }
if (-not (Test-FmsFileDoPath -LiteralPath $localesConfigPath -PathType Leaf)) { Write-Fail "locales_config.xml not found: $localesConfigPath"; exit 2 }

function Get-ShippedLocales([string]$ConfigPath) {
    $raw = (Read-FmsFileDoText ($ConfigPath))
    $list = [System.Collections.Generic.List[string]]::new()
    foreach ($m in [regex]::Matches($raw, 'android:name="([^"]+)"')) {
        $tag = $m.Groups[1].Value.Trim()
        if ($tag -and -not $list.Contains($tag)) { $list.Add($tag) }
    }
    return @($list)
}

function ConvertTo-AndroidValuesDir([string]$Bcp47) {
    if ($Bcp47 -eq 'en') { return 'values' }
    if ($Bcp47 -match '-') { return 'values-b+' + ($Bcp47 -replace '-', '+') }
    return "values-$Bcp47"
}

function Get-WearString([string]$Key, [string]$Locale) {
    $folders = @((ConvertTo-AndroidValuesDir $Locale), 'values') | Select-Object -Unique
    foreach ($folder in $folders) {
        $dir = Join-Path $wearResRoot $folder
        if (-not (Test-FmsFileDoPath -LiteralPath $dir -PathType Container)) { continue }
        foreach ($file in @(Get-FmsFileDoChildItem -LiteralPath $dir -Filter 'strings*.xml' -File | Sort-Object Name)) {
            $raw = (Read-FmsFileDoText ($file.FullName))
            $m = [regex]::Match($raw, "<string\s+name=`"$([regex]::Escape($Key))`"[^>]*>([^<]*)</string>")
            if ($m.Success) { return [System.Net.WebUtility]::HtmlDecode($m.Groups[1].Value).Trim() }
        }
    }
    throw "wear string '$Key' not found for locale '$Locale'"
}

$shipped = @(Get-ShippedLocales -ConfigPath $localesConfigPath)
if ($shipped.Count -eq 0) { Write-Fail "no locales declared in $localesConfigPath"; exit 2 }

$targetLocales = $shipped
if (-not [string]::IsNullOrWhiteSpace($Locales)) {
    $wanted = @($Locales -split ',' | ForEach-Object { $_.Trim() } | Where-Object { $_ })
    $unknown = @($wanted | Where-Object { $shipped -notcontains $_ })
    if ($unknown.Count -gt 0) { Write-Fail "unknown locale(s): $($unknown -join ', ')"; exit 2 }
    $targetLocales = $wanted
}

function Invoke-AdbVerb {
    param([string]$Serial, [string]$Pkg, [Parameter(Mandatory)][string]$Verb, [hashtable]$VerbParams = @{}, [switch]$AllowFail)
    $callParams = @{}
    foreach ($k in $VerbParams.Keys) { $callParams[$k] = $VerbParams[$k] }
    $callParams['DeviceId'] = $Serial
    $callParams['Package'] = $Pkg
    $callParams['OutDir'] = $workDir
    $callParams['Json'] = $true
    $global:LASTEXITCODE = 0
    $out = & $AdbWrapper $Verb @callParams 2>$null
    $code = $LASTEXITCODE
    $parsed = $null
    $text = ($out | Out-String).Trim()
    $jsonLine = @($text -split "`r?`n" | Where-Object { $_.TrimStart().StartsWith('{') }) | Select-Object -Last 1
    if ($jsonLine) { $parsed = $jsonLine | ConvertFrom-Json }
    if ($code -ne 0 -and -not $AllowFail) { throw "adb wrapper ($Serial) $Verb exited $code" }
    return $parsed
}

function Invoke-DeviceShell([string]$Serial, [string]$Pkg, [string]$Command) {
    $r = Invoke-AdbVerb -Serial $Serial -Pkg $Pkg -Verb 'shell' -VerbParams @{ Cmd = $Command } -AllowFail
    if ($r -and $r.data -and $r.data.out) { return ([string]$r.data.out).Trim() }
    return ''
}

function Get-Nodes([string]$Serial, [string]$Pkg) {
    $r = Invoke-AdbVerb -Serial $Serial -Pkg $Pkg -Verb 'uidump' -VerbParams @{ Ids = $true }
    if ($r -and $r.data -and $r.data.nodes) { return @($r.data.nodes) }
    return @()
}

function Test-DeviceOnline([string]$Serial, [string]$Pkg) {
    $r = Invoke-AdbVerb -Serial $Serial -Pkg $Pkg -Verb 'devices' -AllowFail
    if (-not $r -or -not $r.ok -or -not $r.data) { return $false }
    return (@($r.data | Where-Object { $_.serial -eq $Serial -and $_.state -eq 'ok' }).Count -gt 0)
}

function Get-InstalledBuildInfo([string]$Serial, [string]$Pkg) {
    $dump = Invoke-DeviceShell -Serial $Serial -Pkg $Pkg -Command "dumpsys package $Pkg"
    $vName = if ($dump -match 'versionName=(\S+)') { $Matches[1] } else { '' }
    $vCode = if ($dump -match 'versionCode=(\d+)') { $Matches[1] } else { '' }
    $installer = if ($dump -match 'installerPackageName=(\S+)') { $Matches[1] } else { '' }
    $baseVer = ($vName -split '-')[0]
    return [ordered]@{
        package       = $Pkg
        versionName   = $vName
        versionBase   = $baseVer
        versionCode   = $vCode
        installSource = $installer
    }
}

function Find-PhoneIdScrolling([string]$Serial, [string]$Pkg, [string]$ViewId) {
    for ($i = 0; $i -lt 30; $i++) {
        if (@(Get-Nodes -Serial $Serial -Pkg $Pkg | Where-Object { $_.resIdShort -eq $ViewId }).Count -gt 0) { return $true }
        Invoke-DeviceShell -Serial $Serial -Pkg $Pkg -Command 'input swipe 540 1800 540 700 300' | Out-Null
        if ($SettleSeconds -gt 0) { Wait-FmsFileDoDuration -Milliseconds 350 }
    }
    return $false
}

function Test-AboutCreditInNodes($Nodes, [string]$ExpectedVersionBase) {
    $texts = @($Nodes | ForEach-Object { [string]$_.text } | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
    $joined = $texts -join "`n"
    $hasAuthor = $joined.Contains('Serhii Zhyhunenko')
    $hasSite = $joined.Contains('sza.od.ua')
    $hasVersion = ([string]::IsNullOrWhiteSpace($ExpectedVersionBase)) -or $joined.Contains($ExpectedVersionBase)
    return [pscustomobject]@{
        Ok         = ($hasAuthor -and $hasSite -and $hasVersion)
        HasAuthor  = $hasAuthor
        HasSite    = $hasSite
        HasVersion = $hasVersion
    }
}

function Save-Shot([string]$Serial, [string]$Pkg, [string]$DestPath) {
    $shot = Invoke-AdbVerb -Serial $Serial -Pkg $Pkg -Verb 'shot'
    $raw = if ($shot -and $shot.data -and $shot.data.file) { [string]$shot.data.file } else { '' }
    if (-not $raw -or -not (Test-FmsFileDoPath -LiteralPath $raw -PathType Leaf)) { throw "screenshot not produced for $DestPath" }
    Copy-FmsFileDoItem -Source $raw -Destination $DestPath -Replace -Permanent
    return (Get-FmsFileDoHash -Path $DestPath -Algorithm SHA256)
}

if ($PhoneDeviceId -and -not (Test-DeviceOnline -Serial $PhoneDeviceId -Pkg $PhonePackage)) {
    Write-Fail "phone device '$PhoneDeviceId' is not online"
    exit 2
}
if ($WatchDeviceId -and -not (Test-DeviceOnline -Serial $WatchDeviceId -Pkg $WatchPackage)) {
    Write-Fail "watch device '$WatchDeviceId' is not online"
    exit 2
}

New-FmsFileDoItem -ItemType Directory -Force -Path $OutDir, $workDir | Out-Null
$captureDate = (Get-Date).ToString('yyyy-MM-dd', [cultureinfo]::InvariantCulture)
$phoneBuild = $null
$watchBuild = $null
$phoneRows = [System.Collections.Generic.List[object]]::new()
$watchRows = [System.Collections.Generic.List[object]]::new()
$failedCount = 0

if ($PhoneDeviceId) {
    $phoneOut = Join-Path $OutDir 'phone'
    New-FmsFileDoItem -ItemType Directory -Force -Path $phoneOut | Out-Null
    $phoneBuild = Get-InstalledBuildInfo -Serial $PhoneDeviceId -Pkg $PhonePackage
    $savedPhone = @{
        Locales = (Invoke-DeviceShell -Serial $PhoneDeviceId -Pkg $PhonePackage -Command "cmd locale get-app-locales $PhonePackage") -replace '^.*are \[(.*)\]\s*$', '$1'
        AutoRot = Invoke-DeviceShell -Serial $PhoneDeviceId -Pkg $PhonePackage -Command 'settings get system accelerometer_rotation'
        UserRot = Invoke-DeviceShell -Serial $PhoneDeviceId -Pkg $PhonePackage -Command 'settings get system user_rotation'
    }
    $animKeys = @('animator_duration_scale', 'transition_animation_scale', 'window_animation_scale')
    foreach ($k in $animKeys) { $savedPhone["Anim:$k"] = Invoke-DeviceShell -Serial $PhoneDeviceId -Pkg $PhonePackage -Command "settings get global $k" }

    try {
        Invoke-DeviceShell -Serial $PhoneDeviceId -Pkg $PhonePackage -Command 'settings put system accelerometer_rotation 0' | Out-Null
        foreach ($k in $animKeys) { Invoke-DeviceShell -Serial $PhoneDeviceId -Pkg $PhonePackage -Command "settings put global $k 0" | Out-Null }

        foreach ($loc in $targetLocales) {
            try {
                Invoke-DeviceShell -Serial $PhoneDeviceId -Pkg $PhonePackage -Command "cmd locale set-app-locales $PhonePackage --locales $loc" | Out-Null
                Invoke-DeviceShell -Serial $PhoneDeviceId -Pkg $PhonePackage -Command 'settings put system user_rotation 0' | Out-Null
                Invoke-AdbVerb -Serial $PhoneDeviceId -Pkg $PhonePackage -Verb 'stop' -AllowFail | Out-Null
                Invoke-DeviceShell -Serial $PhoneDeviceId -Pkg $PhonePackage -Command "am start -n $PhonePackage/com.sza.fastmediasorter.ui.settings.SettingsActivity --ei extra_initial_tab 0" | Out-Null
                if ($SettleSeconds -gt 0) { Wait-FmsFileDoDuration -Seconds $SettleSeconds }

                if (-not (Find-PhoneIdScrolling -Serial $PhoneDeviceId -Pkg $PhonePackage -ViewId 'headerAboutApp')) {
                    throw 'headerAboutApp not found'
                }
                if (@(Get-Nodes -Serial $PhoneDeviceId -Pkg $PhonePackage | Where-Object { $_.resIdShort -eq 'tvAboutVersion' }).Count -eq 0) {
                    Invoke-AdbVerb -Serial $PhoneDeviceId -Pkg $PhonePackage -Verb 'tap-id' -VerbParams @{ ResourceId = 'headerAboutApp'; Exact = $true } | Out-Null
                    if ($SettleSeconds -gt 0) { Wait-FmsFileDoDuration -Seconds 1 }
                    if (-not (Find-PhoneIdScrolling -Serial $PhoneDeviceId -Pkg $PhonePackage -ViewId 'tvAboutVersion')) {
                        throw 'tvAboutVersion not visible after expanding headerAboutApp'
                    }
                }
                $nodesPort = Get-Nodes -Serial $PhoneDeviceId -Pkg $PhonePackage
                $checkPort = Test-AboutCreditInNodes -Nodes $nodesPort -ExpectedVersionBase $phoneBuild.versionBase
                $portFile = Join-Path $phoneOut "about-$loc-portrait.png"
                $portSha = Save-Shot -Serial $PhoneDeviceId -Pkg $PhonePackage -DestPath $portFile

                $landRel = ''
                $landSha = ''
                if (-not $SkipLandscape) {
                    Invoke-DeviceShell -Serial $PhoneDeviceId -Pkg $PhonePackage -Command 'settings put system user_rotation 1' | Out-Null
                    if ($SettleSeconds -gt 0) { Wait-FmsFileDoDuration -Seconds 1 }
                    $null = Find-PhoneIdScrolling -Serial $PhoneDeviceId -Pkg $PhonePackage -ViewId 'tvAboutVersion'
                    $landFile = Join-Path $phoneOut "about-$loc-landscape.png"
                    $landSha = Save-Shot -Serial $PhoneDeviceId -Pkg $PhonePackage -DestPath $landFile
                    $landRel = "phone/about-$loc-landscape.png"
                    Invoke-DeviceShell -Serial $PhoneDeviceId -Pkg $PhonePackage -Command 'settings put system user_rotation 0' | Out-Null
                }

                $status = if ($checkPort.Ok) { 'PASS' } else { 'FAIL' }
                $detail = if ($checkPort.Ok) { '' } else { "author=$($checkPort.HasAuthor) site=$($checkPort.HasSite) version=$($checkPort.HasVersion)" }
                if ($status -ne 'PASS') { $failedCount++ }
                $phoneRows.Add([ordered]@{
                    locale          = $loc
                    status          = $status
                    portraitFile    = "phone/about-$loc-portrait.png"
                    portraitSha256  = $portSha
                    landscapeFile   = $landRel
                    landscapeSha256 = $landSha
                    versionOk       = $checkPort.HasVersion
                    authorOk        = $checkPort.HasAuthor
                    siteOk          = $checkPort.HasSite
                    detail          = $detail
                })
            } catch {
                $failedCount++
                $phoneRows.Add([ordered]@{ locale = $loc; status = 'FAIL'; portraitFile = ''; portraitSha256 = ''; landscapeFile = ''; landscapeSha256 = ''; versionOk = $false; authorOk = $false; siteOk = $false; detail = $_.Exception.Message })
                Write-Fail "phone [$loc]: $($_.Exception.Message)"
            }
        }
    } finally {
        $restore = if ($savedPhone.Locales) { $savedPhone.Locales } else { '""' }
        Invoke-DeviceShell -Serial $PhoneDeviceId -Pkg $PhonePackage -Command "cmd locale set-app-locales $PhonePackage --locales $restore" | Out-Null
        if ($savedPhone.UserRot) { Invoke-DeviceShell -Serial $PhoneDeviceId -Pkg $PhonePackage -Command "settings put system user_rotation $($savedPhone.UserRot)" | Out-Null }
        if ($savedPhone.AutoRot) { Invoke-DeviceShell -Serial $PhoneDeviceId -Pkg $PhonePackage -Command "settings put system accelerometer_rotation $($savedPhone.AutoRot)" | Out-Null }
        foreach ($k in $animKeys) {
            $was = $savedPhone["Anim:$k"]
            if ($was -and $was -ne 'null') { Invoke-DeviceShell -Serial $PhoneDeviceId -Pkg $PhonePackage -Command "settings put global $k $was" | Out-Null }
            else { Invoke-DeviceShell -Serial $PhoneDeviceId -Pkg $PhonePackage -Command "settings delete global $k" | Out-Null }
        }
    }
}

if ($WatchDeviceId) {
    $watchOut = Join-Path $OutDir 'watch'
    New-FmsFileDoItem -ItemType Directory -Force -Path $watchOut | Out-Null
    $watchBuild = Get-InstalledBuildInfo -Serial $WatchDeviceId -Pkg $WatchPackage
    $savedWatchLocales = (Invoke-DeviceShell -Serial $WatchDeviceId -Pkg $WatchPackage -Command "cmd locale get-app-locales $WatchPackage") -replace '^.*are \[(.*)\]\s*$', '$1'

    try {
        foreach ($loc in $targetLocales) {
            try {
                $settingsLabel = Get-WearString -Key 'settings' -Locale $loc
                $aboutLabel = Get-WearString -Key 'about' -Locale $loc
                Invoke-DeviceShell -Serial $WatchDeviceId -Pkg $WatchPackage -Command "cmd locale set-app-locales $WatchPackage --locales $loc" | Out-Null
                Invoke-AdbVerb -Serial $WatchDeviceId -Pkg $WatchPackage -Verb 'stop' -AllowFail | Out-Null
                Invoke-DeviceShell -Serial $WatchDeviceId -Pkg $WatchPackage -Command "am start -n $WatchPackage/com.sza.fastmediasorter.wear.MainActivity" | Out-Null
                if ($SettleSeconds -gt 0) { Wait-FmsFileDoDuration -Seconds $SettleSeconds }

                Invoke-AdbVerb -Serial $WatchDeviceId -Pkg $WatchPackage -Verb 'tap-label' -VerbParams @{ Label = $settingsLabel } | Out-Null
                if ($SettleSeconds -gt 0) { Wait-FmsFileDoDuration -Seconds 1 }
                Invoke-AdbVerb -Serial $WatchDeviceId -Pkg $WatchPackage -Verb 'tap-label' -VerbParams @{ Label = $aboutLabel } | Out-Null
                if ($SettleSeconds -gt 0) { Wait-FmsFileDoDuration -Seconds $SettleSeconds }

                $nodesW = Get-Nodes -Serial $WatchDeviceId -Pkg $WatchPackage
                $checkW = Test-AboutCreditInNodes -Nodes $nodesW -ExpectedVersionBase $watchBuild.versionBase
                $wFile = Join-Path $watchOut "about-$loc.png"
                $wSha = Save-Shot -Serial $WatchDeviceId -Pkg $WatchPackage -DestPath $wFile

                $status = if ($checkW.Ok) { 'PASS' } else { 'FAIL' }
                $detail = if ($checkW.Ok) { '' } else { "author=$($checkW.HasAuthor) site=$($checkW.HasSite) version=$($checkW.HasVersion)" }
                if ($status -ne 'PASS') { $failedCount++ }
                $watchRows.Add([ordered]@{
                    locale     = $loc
                    status     = $status
                    file       = "watch/about-$loc.png"
                    sha256     = $wSha
                    versionOk  = $checkW.HasVersion
                    authorOk   = $checkW.HasAuthor
                    siteOk     = $checkW.HasSite
                    detail     = $detail
                })
            } catch {
                $failedCount++
                $watchRows.Add([ordered]@{ locale = $loc; status = 'FAIL'; file = ''; sha256 = ''; versionOk = $false; authorOk = $false; siteOk = $false; detail = $_.Exception.Message })
                Write-Fail "watch [$loc]: $($_.Exception.Message)"
            }
        }
    } finally {
        $restoreW = if ($savedWatchLocales) { $savedWatchLocales } else { '""' }
        Invoke-DeviceShell -Serial $WatchDeviceId -Pkg $WatchPackage -Command "cmd locale set-app-locales $WatchPackage --locales $restoreW" | Out-Null
    }
}

$manifest = [ordered]@{
    schemaVersion = 1
    contract      = 'ABOUT-PAGE 1.1 section 4'
    date          = $captureDate
    locales       = @($targetLocales)
    phoneBuild    = $phoneBuild
    watchBuild    = $watchBuild
    phone         = @($phoneRows)
    watch         = @($watchRows)
    failed        = $failedCount
}
$manifestText = ($manifest | ConvertTo-Json -Depth 6).Replace("`r`n", "`n") + "`n"
(Write-FmsFileDoText ((Join-Path $OutDir 'manifest.json')) ($manifestText) ([System.Text.UTF8Encoding]::new($false)))

$md = [System.Collections.Generic.List[string]]::new()
$md.Add('# ABOUT-PAGE 1.1 section 4 captures')
$md.Add('')
$md.Add("- Date: $captureDate")
if ($phoneBuild) { $md.Add("- Phone build: $($phoneBuild.package) $($phoneBuild.versionName) (code $($phoneBuild.versionCode), installer $($phoneBuild.installSource))") }
if ($watchBuild) { $md.Add("- Watch build: $($watchBuild.package) $($watchBuild.versionName) (code $($watchBuild.versionCode), installer $($watchBuild.installSource))") }
$md.Add("- Locales ($($targetLocales.Count)): $($targetLocales -join ', ')")
$md.Add("- Failed: $failedCount")
if ($phoneRows.Count -gt 0) {
    $md.Add('')
    $md.Add('## Phone')
    $md.Add('')
    $md.Add('| Locale | Status | Version | Author | Site | Portrait | Landscape | Detail |')
    $md.Add('| --- | --- | --- | --- | --- | --- | --- | --- |')
    foreach ($r in $phoneRows) {
        $md.Add("| $($r.locale) | $($r.status) | $($r.versionOk) | $($r.authorOk) | $($r.siteOk) | $($r.portraitFile) | $($r.landscapeFile) | $($r.detail) |")
    }
}
if ($watchRows.Count -gt 0) {
    $md.Add('')
    $md.Add('## Watch')
    $md.Add('')
    $md.Add('| Locale | Status | Version | Author | Site | File | Detail |')
    $md.Add('| --- | --- | --- | --- | --- | --- | --- |')
    foreach ($r in $watchRows) {
        $md.Add("| $($r.locale) | $($r.status) | $($r.versionOk) | $($r.authorOk) | $($r.siteOk) | $($r.file) | $($r.detail) |")
    }
}
(Write-FmsFileDoText ((Join-Path $OutDir 'report.md')) ((($md -join "`n") + "`n")) ([System.Text.UTF8Encoding]::new($false)))

Write-Output "capture-about-evidence: phone=$($phoneRows.Count) watch=$($watchRows.Count) failed=$failedCount out=$OutDir"
if ($failedCount -gt 0) { exit 1 }
exit 0
