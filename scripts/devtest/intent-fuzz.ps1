#requires -Version 7.0
<#
.SYNOPSIS
  S5382 - fire foreign and malformed inbound intents at an installed build on an emulator.

.DESCRIPTION
  Manual tool: run by an agent or the owner on a free emulator to probe inbound intent handling; no gate or build invokes it.
  Builds a case list from the INSTALLED package's own manifest (read with aapt2, because
  `dumpsys package` does not print the exported flag per component), then fires:
    view    "Open with": no data, unsupported MIME, file:// URIs (good, missing, corrupt, empty),
            content:// URIs the app cannot read, junk URIs - at every exported VIEW target.
    send    "Share": text only, nothing at all, a String where a Uri belongs, an unreadable stream,
            SEND_MULTIPLE with -BatchSize URIs, mixed types and Strings instead of URIs (through
            lib/IntentFuzzSendMany.java, compiled with javac + d8) - at every own SEND target.
    comp    every exported activity, service and receiver: empty intent, malformed extras, and one
            call per declared action.
  After each case it reads the crash and main log buffers, the app's own crash files and the focused
  window. view and send cases also keep a screenshot, which a reader judges for a readable message.

  Reports: <OutDir>/report.json (one object per case) and <OutDir>/report.md. Crash text goes to
  <OutDir>/evidence/. Verdicts: CRASH, ANR, DENIED (the platform refused the shell), UNDELIVERED
  (nothing resolved), OK (delivered, process survived - the screenshot still needs a reader).

  Emulator only: the sweep clears logcat, force-stops the app, grants storage access and pushes
  fixtures, so any serial that does not start with 'emulator-' is refused. Take the device lease
  (scripts/devtest/device-lease.ps1) before running it.

  Exit codes:
    0  sweep finished, no CRASH and no ANR
    1  sweep finished with at least one CRASH or ANR
    2  could not run: not an emulator, device offline, package or aapt2 missing, no cases

.PARAMETER Serial
  adb serial of the emulator.

.PARAMETER Package
  Application id of the installed build.

.PARAMETER Group
  Which case groups to run.

.PARAMETER Only
  Regex over case ids; used to re-run a single finding.

.PARAMETER OutDir
  Report folder. Default: temp/S5382/run-<timestamp>.

.PARAMETER BatchSize
  Number of URIs in the large SEND_MULTIPLE cases.

.PARAMETER SettleMs
  Wait after each case before reading the result.

.PARAMETER Skip
  Cases to skip from the start of the filtered list; with -Take it slices a long sweep into runs
  that each fit one foreground call.

.PARAMETER Take
  Cases to run after -Skip. 0 means all.

.PARAMETER Cold
  Force-stop the app before every case. By default the process stays warm and is stopped only at the
  start and after a CRASH or ANR; confirm a finding with -Only <id> -Cold.

.PARAMETER ListOnly
  Write the case list and exit without firing anything.

.EXAMPLE
  pwsh -NoProfile -File scripts/devtest/intent-fuzz.ps1 -Serial emulator-5554
  pwsh -NoProfile -File scripts/devtest/intent-fuzz.ps1 -Serial emulator-5554 -Only 'send-multiple' -Cold
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Serial,
    [string]$Package = 'com.sza.fastmediasorter.debug',
    [ValidateSet('view', 'send', 'comp')][string[]]$Group = @('view', 'send', 'comp'),
    [string]$Only,
    [string]$OutDir,
    [int]$BatchSize = 500,
    [int]$SettleMs = 2000,
    [int]$Skip = 0,
    [int]$Take = 0,
    [switch]$Cold,
    [switch]$ListOnly
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; Set-Alias -Name Find-FmsFileDoProgram -Value Get-Command; function Write-FmsFileDoBytes { param([string]$Path,[byte[]]$Bytes) [IO.File]::WriteAllBytes($Path,$Bytes) }; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
. (Join-Path $PSScriptRoot 'lib/find-adb.ps1')

function Stop-Sweep([string]$Message) {
    [Console]::Error.WriteLine("intent-fuzz: $Message")
    exit 2
}

if ($Serial -notmatch '^emulator-\d+$') { Stop-Sweep "'$Serial' is not an emulator serial; this sweep is emulator-only." }
$adb = Find-Adb
if (-not $adb) { Stop-Sweep 'adb not found.' }
if ((& $adb -s $Serial get-state 2>$null) -ne 'device') { Stop-Sweep "$Serial is not online." }

# One string per command: the device shell parses it, so quoting is done once, here.
function Invoke-Device([string]$Command) {
    return ((& $adb -s $Serial shell $Command 2>&1) -join "`n")
}

$apkOnDevice = (Invoke-Device "pm path $Package") -split "`n" |
    Where-Object { $_ -match '^package:.*base\.apk|^package:.*\.apk' } | Select-Object -First 1
if (-not $apkOnDevice) { Stop-Sweep "$Package is not installed on $Serial." }
$apkOnDevice = ($apkOnDevice -replace '^package:', '').Trim()

$repoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
if (-not $OutDir) { $OutDir = Join-Path $repoRoot ("temp/S5382/run-{0:yyyyMMdd-HHmmss}" -f (Get-Date)) }
$evidence = Join-Path $OutDir 'evidence'
New-FmsFileDoItem -ItemType Directory -Path $evidence -Force | Out-Null

# --- exported components, from the installed APK ---------------------------------------------

$sdk = @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, "$env:LOCALAPPDATA\Android\Sdk") |
    Where-Object { $_ -and (Test-FmsFileDoPath (Join-Path $_ 'build-tools')) } | Select-Object -First 1
if (-not $sdk) { Stop-Sweep 'Android SDK build-tools not found.' }
$aapt2 = Get-FmsFileDoChildItem (Join-Path $sdk 'build-tools') -Directory | Sort-Object Name -Descending |
    ForEach-Object { Join-Path $_.FullName 'aapt2.exe' } | Where-Object { Test-FmsFileDoPath $_ } | Select-Object -First 1
if (-not $aapt2) { Stop-Sweep 'aapt2 not found.' }

$localApk = Join-Path $OutDir 'installed-base.apk'
& $adb -s $Serial pull $apkOnDevice $localApk *> $null
if (-not (Test-FmsFileDoPath $localApk)) { Stop-Sweep "could not pull $apkOnDevice." }
$tree = & $aapt2 dump xmltree --file AndroidManifest.xml $localApk
Remove-FmsFileDoItem -Path $localApk -Permanent

$components = [Collections.Generic.List[object]]::new()
$current = $null
$currentIndent = -1
$element = ''
foreach ($line in $tree) {
    if ($line -match '^(\s*)E: (\S+)') {
        $indent = $Matches[1].Length
        $element = $Matches[2]
        if ($element -in 'activity', 'activity-alias', 'service', 'receiver') {
            $current = [pscustomobject]@{
                Kind = $element -replace 'activity-alias', 'activity'; Name = ''; Exported = $false; Enabled = $true
                Permission = ''; Actions = [Collections.Generic.List[string]]::new()
                Mimes = [Collections.Generic.List[string]]::new()
            }
            $currentIndent = $indent
            $components.Add($current)
        } elseif ($indent -le $currentIndent) {
            $current = $null
        }
        continue
    }
    if (-not $current -or $line -notmatch '^\s*A: (?:\S+:)?(\w+)(?:\([^)]*\))?=(.*)$') { continue }
    $attr = $Matches[1]
    $value = $Matches[2]
    $text = if ($value -match '^"([^"]*)"') { $Matches[1] } else { $value }
    switch ($element) {
        'action' { if ($attr -eq 'name') { $current.Actions.Add($text) } }
        'data' { if ($attr -eq 'mimeType') { $current.Mimes.Add($text) } }
        { $_ -in 'activity', 'activity-alias', 'service', 'receiver' } {
            if ($attr -eq 'name') { $current.Name = $text }
            if ($attr -eq 'exported') { $current.Exported = $value -match 'true|0xffffffff' }
            if ($attr -eq 'enabled') { $current.Enabled = $value -notmatch '^false|=false|0x0$' }
            if ($attr -eq 'permission') { $current.Permission = $text }
        }
    }
}
$exported = @($components | Where-Object { $_.Exported -and $_.Name })
if ($exported.Count -eq 0) { Stop-Sweep 'no exported component parsed from the manifest.' }

function Get-ComponentArg($Component) {
    $name = $Component.Name
    if ($name.StartsWith('.')) { $name = "$Package$name" }
    return "'$Package/$name'"
}

function Get-ShortName($Component) { return ($Component.Name -split '\.')[-1] }

# --- cases ------------------------------------------------------------------------------------

$fixtureDir = '/sdcard/Download/intentfuzz'
$png = "file://$fixtureDir/pic.png"
# No grant is ever issued for this document URI, which is what a revoked grant looks like to the app.
$denied = 'content://com.android.externalstorage.documents/document/primary%3ADownload%2Fintentfuzz%2Fpic.png'

# `am` has no option for a list of URIs, so a real SEND_MULTIPLE goes through a one-class helper
# compiled here and run under app_process.
$helperRemote = '/data/local/tmp/intentfuzz-helper.jar'
function Install-Helper {
    $javac = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/javac.exe' } else { (Find-FmsFileDoProgram javac -ErrorAction SilentlyContinue).Source }
    $d8 = Join-Path (Split-Path -Parent $aapt2) 'd8.bat'
    $androidJar = Get-FmsFileDoChildItem (Join-Path $sdk 'platforms') -Directory | Sort-Object Name -Descending |
        ForEach-Object { Join-Path $_.FullName 'android.jar' } | Where-Object { Test-FmsFileDoPath $_ } | Select-Object -First 1
    if (-not $javac -or -not (Test-FmsFileDoPath $javac) -or -not (Test-FmsFileDoPath $d8) -or -not $androidJar) { return $false }
    $work = Join-Path $OutDir 'helper'
    New-FmsFileDoItem -ItemType Directory -Path $work -Force | Out-Null
    & $javac -nowarn -source 8 -target 8 -classpath $androidJar -d $work (Join-Path $PSScriptRoot 'lib/IntentFuzzSendMany.java') *> (Join-Path $work 'javac.log')
    if ($LASTEXITCODE -ne 0) { return $false }
    $jar = Join-Path $work 'helper.jar'
    & $d8 --min-api 26 --lib $androidJar --output $jar (Join-Path $work 'IntentFuzzSendMany.class') *> (Join-Path $work 'd8.log')
    if ($LASTEXITCODE -ne 0) { return $false }
    & $adb -s $Serial push $jar $helperRemote *> $null
    return ($LASTEXITCODE -eq 0)
}
$hasHelper = Install-Helper

$cases = [Collections.Generic.List[object]]::new()
function Add-Case([string]$GroupName, [string]$Id, [string]$Command, [bool]$Shot) {
    if ($Group -notcontains $GroupName) { return }
    if ($Only -and $Id -notmatch $Only) { return }
    $cases.Add([pscustomobject]@{ Group = $GroupName; Id = $Id; Command = $Command; Shot = $Shot })
}

# The view and send matrices run against the app's own activities only; library activities
# (OAuth redirects, debug tooling) still get the comp group.
$activities = @($exported | Where-Object { $_.Kind -eq 'activity' -and $_.Name -match '^(\.|com\.sza\.)' })
# The typed player aliases all resolve to one activity, which gets the full matrix through the
# typeless alias; each typed alias only repeats the inputs where its routing could differ.
$aliasSubset = 'nodata', 'unsupported-mime', 'file-missing', 'content-denied'
foreach ($target in @($activities | Where-Object { $_.Actions -contains 'android.intent.action.VIEW' })) {
    $c = Get-ComponentArg $target
    $n = Get-ShortName $target
    $view = "am start -W -n $c -a android.intent.action.VIEW"
    $inputs = [ordered]@{
        'nodata'          = ''
        'nodata-typed'    = '-t image/png'
        'unsupported-mime' = "-d file://$fixtureDir/blob.xyz -t application/x-intentfuzz"
        'file-image'      = "-d $png -t image/png"
        'file-missing'    = "-d file://$fixtureDir/missing.jpg -t image/jpeg"
        'file-corrupt'    = "-d file://$fixtureDir/corrupt.jpg -t image/jpeg"
        'file-empty-video' = "-d file://$fixtureDir/empty.mp4 -t video/mp4"
        'file-wrong-mime' = "-d $png -t video/mp4"
        'content-denied'  = "-d '$denied' -t image/png"
        'content-noprovider' = "-d content://intentfuzz.missing/item/1 -t video/mp4"
        'content-gone'    = "-d content://media/external/images/media/999999999 -t image/jpeg"
        'junk-uri'        = "-d 'not a uri %%% ' -t audio/mpeg"
        'long-uri'        = "-d file://$fixtureDir/$('a' * 3000).jpg -t image/jpeg"
    }
    $isTypedAlias = $n -match '^Standalone(Image|Video|Audio|Docs|Text)Player$'
    foreach ($key in $inputs.Keys) {
        if ($isTypedAlias -and $key -notin $aliasSubset) { continue }
        Add-Case 'view' "view-$key@$n" "$view $($inputs[$key])" $true
    }
}

foreach ($target in @($activities | Where-Object { $_.Actions -match '^android\.intent\.action\.SEND' })) {
    $c = Get-ComponentArg $target
    $n = Get-ShortName $target
    if ($target.Actions -contains 'android.intent.action.SEND') {
        $send = "am start -W -n $c -a android.intent.action.SEND"
        Add-Case 'send' "send-text-only@$n" "$send -t text/plain --es android.intent.extra.TEXT 'hello from intent fuzz'" $true
        # Windows caps a command line at 32767 characters, which bounds this case and the batch ones.
        Add-Case 'send' "send-huge-text@$n" "$send -t text/plain --es android.intent.extra.TEXT '$('x' * 25000)'" $true
        Add-Case 'send' "send-nothing@$n" "$send -t image/png" $true
        Add-Case 'send' "send-notype@$n" "$send" $true
        Add-Case 'send' "send-stream-as-string@$n" "$send -t image/png --es android.intent.extra.STREAM notauri" $true
        Add-Case 'send' "send-stream-file@$n" "$send -t image/png --eu android.intent.extra.STREAM $png" $true
        Add-Case 'send' "send-stream-denied@$n" "$send -t image/png --eu android.intent.extra.STREAM '$denied'" $true
        Add-Case 'send' "send-stream-missing@$n" "$send -t video/mp4 --eu android.intent.extra.STREAM content://intentfuzz.missing/item/1" $true
    }
    if ($target.Actions -contains 'android.intent.action.SEND_MULTIPLE') {
        $multi = "am start -W -n $c -a android.intent.action.SEND_MULTIPLE"
        Add-Case 'send' "send-multiple-nothing@$n" "$multi -t 'image/*'" $true
        if ($hasHelper) {
            $helper = "CLASSPATH=$helperRemote app_process /system/bin IntentFuzzSendMany $c"
            Add-Case 'send' "send-multiple-batch@$n" "$helper 'image/*' uris $BatchSize" $true
            Add-Case 'send' "send-multiple-strings@$n" "$helper 'image/*' strings $BatchSize" $true
            $mixed = "$png,file://$fixtureDir/note.txt,file://$fixtureDir/empty.mp4,file://$fixtureDir/blob.xyz,content://intentfuzz.missing/item/1"
            Add-Case 'send' "send-multiple-mixed@$n" "$helper '*/*' list '$mixed'" $true
        }
    }
}

$malformed = "-d content://intentfuzz.missing/%00 -t bogus/type --es android.intent.extra.STREAM junk " +
    "--ei android.intent.extra.TEXT 7 --es resourceId notanumber --ei resourcePath 7 --ez filePath true " +
    "--ei path -1 --es position NaN --es index -999999 --el id -9223372036854775807 --es appWidgetId x " +
    "--ei uri 0 --esn url"
foreach ($component in @($exported | Where-Object { $_.Name -notmatch '^(leakcanary\.|androidx\.compose\.ui\.tooling\.)' })) {
    $c = Get-ComponentArg $component
    $n = Get-ShortName $component
    $verb = switch ($component.Kind) { 'activity' { 'am start -W' } 'service' { 'am start-foreground-service' } 'receiver' { 'am broadcast' } }
    $actions = @($component.Actions | Select-Object -Unique |
            Where-Object { $_ -notin 'android.intent.action.MAIN', 'android.intent.action.VIEW' })
    Add-Case 'comp' "$($component.Kind)-empty@$n" "$verb -n $c" $false
    # Receivers and services branch on the action before reading extras, so the bad extras ride on it.
    $first = if ($actions.Count) { "-a $($actions[0]) " } else { '' }
    Add-Case 'comp' "$($component.Kind)-malformed@$n" "$verb -n $c $first$malformed" $false
    foreach ($action in $actions) {
        Add-Case 'comp' "$($component.Kind)-action-$(($action -split '\.')[-1])@$n" "$verb -n $c -a $action" $false
    }
}

$exported | Select-Object Kind, Name, Permission, Actions, Mimes | ConvertTo-Json -Depth 4 |
    Set-FmsFileDoContent (Join-Path $OutDir 'components.json')
if ($Skip -or $Take) {
    $slice = @($cases | Select-Object -Skip $Skip)
    if ($Take) { $slice = @($slice | Select-Object -First $Take) }
    $cases = $slice
}
if ($cases.Count -eq 0) { Stop-Sweep 'the filters left no case to run.' }
if ($ListOnly) {
    $cases | Select-Object Group, Id | ConvertTo-Json | Set-FmsFileDoContent (Join-Path $OutDir 'cases.json')
    "intent-fuzz: $($exported.Count) exported components, $($cases.Count) cases -> $OutDir"
    exit 0
}

# --- fixtures and preparation -----------------------------------------------------------------

$fixtures = Join-Path $OutDir 'fixtures'
New-FmsFileDoItem -ItemType Directory -Path $fixtures -Force | Out-Null
$onePixel = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=='
(Write-FmsFileDoBytes ((Join-Path $fixtures 'pic.png')) ([Convert]::FromBase64String($onePixel)))
(Write-FmsFileDoBytes ((Join-Path $fixtures 'corrupt.jpg')) ([byte[]](0xFF, 0xD8, 0xFF, 0xE0, 1, 2, 3)))
(Write-FmsFileDoBytes ((Join-Path $fixtures 'empty.mp4')) ([byte[]]@()))
(Write-FmsFileDoText ((Join-Path $fixtures 'note.txt')) ('intent fuzz note'))
(Write-FmsFileDoText ((Join-Path $fixtures 'blob.xyz')) ('unknown type'))
Invoke-Device "mkdir -p $fixtureDir" | Out-Null
foreach ($file in Get-FmsFileDoChildItem $fixtures -File) { & $adb -s $Serial push $file.FullName "$fixtureDir/$($file.Name)" *> $null }
Invoke-Device "appops set $Package MANAGE_EXTERNAL_STORAGE allow" | Out-Null
foreach ($permission in 'READ_MEDIA_IMAGES', 'READ_MEDIA_VIDEO', 'READ_MEDIA_AUDIO', 'POST_NOTIFICATIONS', 'READ_EXTERNAL_STORAGE') {
    Invoke-Device "pm grant $Package android.permission.$permission" | Out-Null
}

# The "Open with" aliases ship disabled until the user opts in, so the app's own disabled activities
# are enabled for the run and put back afterwards. Only the app's uid may do that (debug build).
$packageDump = Invoke-Device "dumpsys package $Package 2>/dev/null"
function Get-DumpList([string]$Header) {
    if ($packageDump -match "(?m)^\s*${Header}:\s*\n((?:\s{8}\S+\s*\n)+)") {
        return @($Matches[1] -split "`n" | ForEach-Object { $_.Trim() } | Where-Object { $_ })
    }
    return @()
}
$userDisabled = Get-DumpList 'disabledComponents'
$userEnabled = Get-DumpList 'enabledComponents'
$restore = [Collections.Generic.List[string]]::new()
# The app re-applies the user's choice at process start, so the enable is repeated before each case.
$enable = @{}
foreach ($component in @($exported | Where-Object { $_.Kind -eq 'activity' -and $_.Name -match '^(\.|com\.sza\.)' })) {
    $full = if ($component.Name.StartsWith('.')) { "$Package$($component.Name)" } else { $component.Name }
    $wasDisabled = $userDisabled -contains $full
    if (-not $wasDisabled -and ($component.Enabled -or $userEnabled -contains $full)) { continue }
    $enable["$Package/$full"] = "run-as $Package pm enable --user 0 $Package/$full >/dev/null"
    $restore.Add("run-as $Package pm $(if ($wasDisabled) { 'disable' } else { 'default-state' }) --user 0 $Package/$full")
}

$logDir = "/sdcard/Android/data/$Package/files/logs"
function Get-CrashFiles {
    return @((Invoke-Device "ls $logDir 2>/dev/null") -split "`n" |
            ForEach-Object { $_.Trim() } | Where-Object { $_ -like 'fastmediasorter_crash_*' })
}

# --- run ----------------------------------------------------------------------------------------

$results = [Collections.Generic.List[object]]::new()
$index = $Skip
# A cold start per case costs tens of seconds on a loaded host, so the process stays warm and is
# stopped only at the start and after a failure; -Cold restores one process per case for a re-run.
$stopFirst = $true
$knownFiles = Get-CrashFiles
foreach ($case in $cases) {
    $index++
    $slug = '{0:D3}_{1}' -f $index, ($case.Id -replace '[^\w@.-]', '_')
    $prepare = 'input keyevent HOME; logcat -b all -c'
    if ($Cold -or $stopFirst) { $prepare = "am force-stop $Package; $prepare" }
    foreach ($target in $enable.Keys) {
        if ($case.Command.Contains("'$target'")) { $prepare = "$prepare; $($enable[$target])" }
    }
    Invoke-Device $prepare | Out-Null
    # CLEAR_TASK gives every activity case a fresh instance inside the warm process.
    $output = Invoke-Device ($case.Command -replace '^am start -W ', 'am start -W -f 0x10008000 ')
    Wait-FmsFileDoDuration -Milliseconds $SettleMs
    # A 500-item batch outlasts the plain settle on a loaded host.
    if ($case.Id -match 'multiple') { Wait-FmsFileDoDuration -Milliseconds ($SettleMs * 2) }

    $probe = Invoke-Device ("logcat -d -b crash; echo '#FUZZ#'; " +
        "logcat -d -b main,system,events | grep -E 'ANR in $Package|am_anr.*$Package'; echo '#FUZZ#'; " +
        "ls $logDir 2>/dev/null; echo '#FUZZ#'; dumpsys window 2>/dev/null | grep mCurrentFocus")
    $crashLog, $anr, $listing, $focusText = ($probe -split '#FUZZ#', 4) + @('', '', '', '') | Select-Object -First 4
    $nowFiles = @($listing -split "`n" | ForEach-Object { $_.Trim() } | Where-Object { $_ -like 'fastmediasorter_crash_*' })
    $newFiles = @($nowFiles | Where-Object { $knownFiles -notcontains $_ })
    $knownFiles = @($knownFiles) + $newFiles
    $focus = (($focusText -split "`n" | Where-Object { $_ -match 'mCurrentFocus' } | Select-Object -Last 1) ?? '').Trim()
    $crashed =($crashLog -match "Process: $([regex]::Escape($Package))\b") -or
        ($crashLog -match ">>> $([regex]::Escape($Package))\S* <<<") -or ($newFiles.Count -gt 0)

    $verdict = if ($crashed) { 'CRASH' }
    elseif ($anr.Trim()) { 'ANR' }
    elseif ($output -match 'SecurityException|Permission Denial') { 'DENIED' }
    elseif ($output -match 'unable to resolve Intent|does not exist|^Error: ' ) { 'UNDELIVERED' }
    else { 'OK' }
    $stopFirst = $verdict -in 'CRASH', 'ANR'

    $signature = ''
    if ($crashed) {
        $text = $crashLog
        foreach ($file in $newFiles) { $text += "`n===== $file =====`n" + (Invoke-Device "cat $logDir/$file") }
        Set-FmsFileDoContent (Join-Path $evidence "$slug.crash.txt") $text
        $signature = (($crashLog -split "`n" | Where-Object { $_ -match 'Exception|Error|Caused by|com\.sza\.' } |
                    Select-Object -First 6) | ForEach-Object { ($_ -replace '^.*?(AndroidRuntime|DEBUG)\s*:\s*', '').Trim() }) -join ' | '
    } elseif ($verdict -eq 'ANR') {
        Set-FmsFileDoContent (Join-Path $evidence "$slug.anr.txt") $anr
    }
    if ($case.Shot) {
        Invoke-Device 'screencap -p /sdcard/intentfuzz.png' | Out-Null
        & $adb -s $Serial pull /sdcard/intentfuzz.png (Join-Path $evidence "$slug.png") *> $null
    }
    $totalMs = if ($output -match 'TotalTime: (\d+)') { [int]$Matches[1] } else { $null }
    $short = if ($output.Length -gt 400) { $output.Substring(0, 400) } else { $output }
    $results.Add([pscustomobject]@{
            n = $index; id = $case.Id; group = $case.Group; verdict = $verdict; totalMs = $totalMs
            focus = $focus; signature = $signature; crashFiles = $newFiles; am = $short
        })
    "[$index/$($cases.Count)] $verdict $($case.Id)"
    # Written per case so an interrupted run keeps what it measured.
    ConvertTo-Json -InputObject @($results) -Depth 4 | Set-FmsFileDoContent (Join-Path $OutDir 'report.json')
}
foreach ($command in $restore) { Invoke-Device $command | Out-Null }
Invoke-Device "am force-stop $Package; rm -rf $fixtureDir /sdcard/intentfuzz.png $helperRemote" | Out-Null

$summary = $results | Group-Object verdict | Sort-Object Name | ForEach-Object { "$($_.Name) $($_.Count)" }
$md = @(
    "# Intent fuzz - $Package on $Serial", '',
    "- Cases: $($results.Count) ($($summary -join ', '))",
    "- Exported components: $($exported.Count)",
    "- SEND_MULTIPLE helper: $(if ($hasHelper) { "compiled, batch of $BatchSize URIs" } else { 'unavailable (javac, d8 or android.jar missing) - real batch not fired' })", '',
    '## CRASH and ANR', ''
)
$bad = @($results | Where-Object { $_.verdict -in 'CRASH', 'ANR' })
$md += if ($bad.Count) { $bad | ForEach-Object { "- $($_.verdict) ``$($_.id)`` - $($_.signature)" } } else { '- none' }
$md += '', '## All cases', ''
$md += $results | ForEach-Object { "- $($_.n) $($_.verdict) ``$($_.id)`` $($_.focus -replace '^mCurrentFocus=', '')" }
Set-FmsFileDoContent (Join-Path $OutDir 'report.md') $md
"intent-fuzz: $($results.Count) cases ($($summary -join ', ')) -> $OutDir"
exit ([int]($bad.Count -gt 0))
