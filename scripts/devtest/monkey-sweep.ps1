#requires -Version 7.0
<#
.SYNOPSIS
    Seeded adb monkey sweep, one app section per run, on an emulator or dedicated test device.

.DESCRIPTION
    Manual tool: run by an agent or the owner on a free emulator or dedicated test hardware listed in
    docs/DEVICE_FLEET.md to hunt crashes and ANRs; no gate or build invokes it.
    Refuses protected personal devices, guest phones, and unknown serials (pre-adb and post-adb via ro.serialno).
    For every section and seed in monkey-seeds.json: force-stop the app, start the section's
    activity, run `monkey -s <seed>`, then collect what broke - monkey's own CRASH / NOT
    RESPONDING block, the logcat crash buffer and any new
    files/logs/fastmediasorter_crash_*.log. The same section, seed, event count and build
    replay a crash: -Section <name> -Seed <n>.

    Emulator or dedicated test device only: monkey presses whatever it finds, delete buttons included.

.PARAMETER Serial
    Emulator serial or dedicated test device serial from docs/DEVICE_FLEET.md. Take the device lease first (device-lease.ps1).

.PARAMETER Section
    Run only these sections. Default: all.

.PARAMETER Seed
    Replay one seed instead of the seed list (use with one -Section).

.PARAMETER Events
    Events per seed. Default: the seed file's value.

.PARAMETER Package
    Override the target application package name from monkey-seeds.json.

.PARAMETER KeepOrientation
    Pass --pct-rotation 0 to monkey and skip `wm user-rotation free` on exit so the caller owns orientation.

.PARAMETER OutDir
    Where the per-seed output and summary.txt go. Default: temp/scratch/monkey-sweep/<stamp>.

.EXAMPLE
    pwsh -NoProfile -File scripts/devtest/monkey-sweep.ps1 -Serial RFCR110NBQJ -Section main -Events 200 -KeepOrientation

.NOTES
    Exit codes: 0 every seed finished with no crash or ANR, 1 at least one crash or ANR,
    2 could not run (refused serial, adb missing, device offline, package missing, unknown section) or a
    seed stopped early without a crash or ANR of the app (INCOMPLETE).
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Serial,
    [string[]]$Section,
    [int]$Seed = 0,
    [int]$Events = 0,
    [string]$Package,
    [switch]$KeepOrientation,
    [string]$OutDir
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
. (Join-Path $PSScriptRoot 'lib/find-adb.ps1')
. (Join-Path $PSScriptRoot 'lib/test-device-guard.ps1')

function Stop-Sweep([string]$Message) {
    [Console]::Error.WriteLine("monkey-sweep: $Message")
    exit 2
}

function Invoke-Adb {
    & $script:Adb -s $Serial @args 2>&1 | ForEach-Object { "$_" }
}

function Get-CrashFile {
    @(Invoke-Adb shell "ls $script:LogDir 2>/dev/null") | Where-Object { $_ -like 'fastmediasorter_crash_*' }
}

try {
    $null = Assert-TestDeviceAllowed -Serial $Serial -RepoRoot $repoRoot -Caller 'monkey-sweep'
} catch {
    Stop-Sweep $_.Exception.Message
}

$script:Adb = Find-Adb
if (-not $script:Adb) { Stop-Sweep 'adb not found.' }

try {
    $null = Assert-TestDeviceAllowed -Serial $Serial -Adb $script:Adb -RepoRoot $repoRoot -Caller 'monkey-sweep'
} catch {
    Stop-Sweep $_.Exception.Message
}

$config = Get-FmsFileDoContent (Join-Path $PSScriptRoot 'monkey-seeds.json') -Raw | ConvertFrom-Json
$targetPackage = if ($Package) { $Package } else { $config.package }
$script:LogDir = "/sdcard/Android/data/$targetPackage/files/logs"
if (-not (@(Invoke-Adb shell pm path $targetPackage) -match '^package:')) { Stop-Sweep "$targetPackage is not installed on $Serial." }

$wanted = @($Section -split ',' | ForEach-Object { $_.Trim() } | Where-Object { $_ })
$sections = @($config.sections | Where-Object { -not $wanted -or $_.name -in $wanted })
if ($sections.Count -eq 0) { Stop-Sweep "unknown section '$($wanted -join ',')'." }
if ($Events -le 0) { $Events = [int]$config.events }
if (-not $OutDir) {
    $OutDir = Join-Path $PSScriptRoot "../../temp/scratch/monkey-sweep/$(Get-Date -Format 'yyyyMMdd-HHmmss')"
}
$OutDir = (New-FmsFileDoItem -ItemType Directory -Force $OutDir).FullName
$summary = Join-Path $OutDir 'summary.txt'
$version = (@(Invoke-Adb shell dumpsys package $targetPackage) -match 'versionName=' | Select-Object -First 1).Trim()
# Keeps Tee-Object below: writes single PowerShell summary lines to stdout and summary.txt, not a child program.
"serial=$Serial package=$targetPackage $version events=$Events throttleMs=$($config.throttleMs)" | Tee-Object -FilePath $summary -Append

# LeakCanary adds a second launcher activity to debug builds; monkey would spend the run in the
# library's UI and report its stalls as the app's.
$leakLauncher = "$targetPackage/leakcanary.internal.activity.LeakLauncherActivity"
$leakDisabled = $false
if (@(Invoke-Adb shell pm disable $leakLauncher) -match 'new state: disabled') {
    $leakDisabled = $true
} else {
    # API 35 refuses the component change from the shell.
    "warning: LeakCanary launcher not disabled; an ANR labelled LeakLauncherActivity is the library's" |
        Tee-Object -FilePath $summary -Append
}

$findings = 0
$incomplete = 0
foreach ($s in $sections) {
    $seeds = if ($Seed -ne 0) { @($Seed) } else { @($s.seeds) }
    foreach ($value in $seeds) {
        $tag = "$($s.name)-$value"
        $before = @(Get-CrashFile)
        Invoke-Adb shell am force-stop $targetPackage | Out-Null
        Invoke-Adb logcat -b crash -c | Out-Null

        $component = "$targetPackage/$($config.namespace)$($s.activity)"
        if ($s.mime) {
            $dir = "$($config.mediaRoot)/$($s.file)"
            $first = @(Invoke-Adb shell "ls $dir 2>/dev/null") | Select-Object -First 1
            if (-not $first) {
                "$tag SKIP no media in $dir" | Tee-Object -FilePath $summary -Append
                continue
            }
            Invoke-Adb shell am start -W -a android.intent.action.VIEW -t "'$($s.mime)'" -d "'file://$dir/$first'" -n $component |
                Set-FmsFileDoContent -LiteralPath (Join-Path $OutDir "$tag-start.txt")
        }
        else {
            Invoke-Adb shell am start -W -n $component | Set-FmsFileDoContent -LiteralPath (Join-Path $OutDir "$tag-start.txt")
        }
        Wait-FmsFileDoDuration -Seconds 3

        $started = Get-Date
        $monkeyArgs = @('-p', $targetPackage, '-s', "$value", '--throttle', "$($config.throttleMs)", '--pct-syskeys', '0', '--pct-appswitch', '2')
        if ($KeepOrientation) { $monkeyArgs += @('--pct-rotation', '0') }
        $monkeyArgs += @('-v', "$Events")
        $output = @(Invoke-Adb shell monkey @monkeyArgs)
        $seconds = [int]((Get-Date) - $started).TotalSeconds
        $output | Set-FmsFileDoContent (Join-Path $OutDir "$tag-monkey.txt")

        $crashBuffer = @(Invoke-Adb logcat -b crash -d) | Where-Object { $_ -and $_ -notlike '---------*' }
        $newFiles = @(Get-CrashFile | Where-Object { $_ -notin $before })
        foreach ($f in $newFiles) { Invoke-Adb pull "$script:LogDir/$f" (Join-Path $OutDir "$tag-$f") | Out-Null }
        $ownCrash = @($output -match "^// CRASH: $([regex]::Escape($targetPackage))")
        $ownAnr = @($output -match "^// NOT RESPONDING: $([regex]::Escape($targetPackage))")
        $ownBuffer = @($crashBuffer -match [regex]::Escape($targetPackage))
        if ($crashBuffer) { $crashBuffer | Set-FmsFileDoContent (Join-Path $OutDir "$tag-crashbuffer.txt") }
        $injected = "$($output -match '^Events injected: \d+' | Select-Object -Last 1)" -replace '\D'
        # A system stall ends monkey early without naming the app; that seed proved nothing.
        # The count is checked too: a "finished" line was seen after 3 of 2000 events.
        $finished = [bool]($output -match '^// Monkey finished') -and [int]$injected -ge $Events

        $verdict = if ($ownAnr) { 'ANR' }
        elseif ($ownCrash -or $newFiles -or $ownBuffer) { 'CRASH' }
        elseif (-not $finished) { 'INCOMPLETE' }
        else { 'OK' }
        if ($verdict -in 'ANR', 'CRASH') { $findings++ }
        if ($verdict -eq 'INCOMPLETE') { $incomplete++ }
        "$tag $verdict seconds=$seconds injected=$injected newCrashFiles=$($newFiles.Count)" | Tee-Object -FilePath $summary -Append
    }
}

if (-not $KeepOrientation) {
    # Monkey's rotation events freeze the orientation; leave the device as it was found.
    Invoke-Adb shell wm user-rotation free | Out-Null
}
if ($leakDisabled) {
    Invoke-Adb shell pm enable $leakLauncher | Out-Null
}
Invoke-Adb shell am force-stop $targetPackage | Out-Null
"findings=$findings incomplete=$incomplete out=$OutDir" | Tee-Object -FilePath $summary -Append
if ($findings -gt 0) { Write-Host "monkey-sweep: FAIL - $findings crash/ANR finding(s), summary $summary"; exit 1 }
if ($incomplete -gt 0) { Write-Host "monkey-sweep: COULD NOT VERIFY - $incomplete run(s) incomplete, summary $summary"; exit 2 }
exit 0
