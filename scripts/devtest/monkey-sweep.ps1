#requires -Version 7.0
<#
.SYNOPSIS
    Seeded adb monkey sweep, one app section per run, on an emulator.

.DESCRIPTION
    Manual tool: run by an agent or the owner on a free emulator to hunt crashes and ANRs; no gate or build invokes it.
    For every section and seed in monkey-seeds.json: force-stop the app, start the section's
    activity, run `monkey -s <seed>`, then collect what broke - monkey's own CRASH / NOT
    RESPONDING block, the logcat crash buffer and any new
    files/logs/fastmediasorter_crash_*.log. The same section, seed, event count and build
    replay a crash: -Section <name> -Seed <n>.

    Emulator only: monkey presses whatever it finds, delete buttons included.

.PARAMETER Serial
    emulator-NNNN serial. Take the device lease first (device-lease.ps1).

.PARAMETER Section
    Run only these sections. Default: all.

.PARAMETER Seed
    Replay one seed instead of the seed list (use with one -Section).

.PARAMETER Events
    Events per seed. Default: the seed file's value.

.PARAMETER OutDir
    Where the per-seed output and summary.txt go. Default: temp/scratch/monkey-sweep/<stamp>.

.NOTES
    Exit codes: 0 every seed finished with no crash or ANR, 1 at least one crash or ANR,
    2 could not run (not an emulator, device offline, package missing, unknown section) or a
    seed stopped early without a crash or ANR of the app (INCOMPLETE).
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Serial,
    [string[]]$Section,
    [int]$Seed = 0,
    [int]$Events = 0,
    [string]$OutDir
)

$ErrorActionPreference = 'Stop'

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

if ($Serial -notmatch '^emulator-\d+$') { Stop-Sweep "refusing '$Serial': emulator serials only." }
$script:Adb = Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe'
if (-not (Test-Path $script:Adb)) { $script:Adb = (Get-Command adb).Source }

$config = Get-Content (Join-Path $PSScriptRoot 'monkey-seeds.json') -Raw | ConvertFrom-Json
$package = $config.package
$script:LogDir = "/sdcard/Android/data/$package/files/logs"
if (-not (@(Invoke-Adb shell pm path $package) -match '^package:')) { Stop-Sweep "$package is not installed on $Serial." }

$wanted = @($Section -split ',' | ForEach-Object { $_.Trim() } | Where-Object { $_ })
$sections = @($config.sections | Where-Object { -not $wanted -or $_.name -in $wanted })
if ($sections.Count -eq 0) { Stop-Sweep "unknown section '$($wanted -join ',')'." }
if ($Events -le 0) { $Events = [int]$config.events }
if (-not $OutDir) {
    $OutDir = Join-Path $PSScriptRoot "../../temp/scratch/monkey-sweep/$(Get-Date -Format 'yyyyMMdd-HHmmss')"
}
$OutDir = (New-Item -ItemType Directory -Force $OutDir).FullName
$summary = Join-Path $OutDir 'summary.txt'
$version = (@(Invoke-Adb shell dumpsys package $package) -match 'versionName=' | Select-Object -First 1).Trim()
"serial=$Serial package=$package $version events=$Events throttleMs=$($config.throttleMs)" | Tee-Object -FilePath $summary -Append

# LeakCanary adds a second launcher activity to debug builds; monkey would spend the run in the
# library's UI and report its stalls as the app's.
$leakLauncher = "$package/leakcanary.internal.activity.LeakLauncherActivity"
if (-not (@(Invoke-Adb shell pm disable $leakLauncher) -match 'new state: disabled')) {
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
        Invoke-Adb shell am force-stop $package | Out-Null
        Invoke-Adb logcat -b crash -c | Out-Null

        $component = "$package/$($config.namespace)$($s.activity)"
        if ($s.mime) {
            $dir = "$($config.mediaRoot)/$($s.file)"
            $first = @(Invoke-Adb shell "ls $dir 2>/dev/null") | Select-Object -First 1
            if (-not $first) {
                "$tag SKIP no media in $dir" | Tee-Object -FilePath $summary -Append
                continue
            }
            Invoke-Adb shell am start -W -a android.intent.action.VIEW -t "'$($s.mime)'" -d "'file://$dir/$first'" -n $component |
                Out-File (Join-Path $OutDir "$tag-start.txt")
        }
        else {
            Invoke-Adb shell am start -W -n $component | Out-File (Join-Path $OutDir "$tag-start.txt")
        }
        Start-Sleep -Seconds 3

        $started = Get-Date
        $output = @(Invoke-Adb shell monkey -p $package -s $value --throttle $config.throttleMs --pct-syskeys 0 --pct-appswitch 2 -v $Events)
        $seconds = [int]((Get-Date) - $started).TotalSeconds
        $output | Set-Content (Join-Path $OutDir "$tag-monkey.txt")

        $crashBuffer = @(Invoke-Adb logcat -b crash -d) | Where-Object { $_ -and $_ -notlike '---------*' }
        $newFiles = @(Get-CrashFile | Where-Object { $_ -notin $before })
        foreach ($f in $newFiles) { Invoke-Adb pull "$script:LogDir/$f" (Join-Path $OutDir "$tag-$f") | Out-Null }
        $ownCrash = @($output -match "^// CRASH: $([regex]::Escape($package))")
        $ownAnr = @($output -match "^// NOT RESPONDING: $([regex]::Escape($package))")
        $ownBuffer = @($crashBuffer -match [regex]::Escape($package))
        if ($crashBuffer) { $crashBuffer | Set-Content (Join-Path $OutDir "$tag-crashbuffer.txt") }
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

# Monkey's rotation events freeze the orientation; leave the AVD as it was found.
Invoke-Adb shell wm user-rotation free | Out-Null
Invoke-Adb shell pm enable $leakLauncher | Out-Null
Invoke-Adb shell am force-stop $package | Out-Null
"findings=$findings incomplete=$incomplete out=$OutDir" | Tee-Object -FilePath $summary -Append
if ($findings -gt 0) { Write-Host "monkey-sweep: FAIL - $findings crash/ANR finding(s), summary $summary"; exit 1 }
if ($incomplete -gt 0) { Write-Host "monkey-sweep: COULD NOT VERIFY - $incomplete run(s) incomplete, summary $summary"; exit 2 }
exit 0
