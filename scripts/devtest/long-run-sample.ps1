#requires -Version 7.0
<#
.SYNOPSIS
    Sample memory and frame statistics of a long-running app session on an emulator or test device.

.DESCRIPTION
    Manual tool: run by an agent or the owner around a long playback or slideshow session; no gate or build invokes it.
    Allows Android emulators and dedicated test hardware listed in docs/DEVICE_FLEET.md, and refuses protected
    personal devices, guest phones, and unknown serials (pre-adb and post-adb via ro.serialno).
    Start the scenario in the app first (slideshow, video on repeat, radio), then:

      -Verb Start   pushes a sampler that runs ON THE DEVICE, so it needs no live host process.
                    Every -IntervalMinutes (or -IntervalSeconds) it records pid, PSS, heaps, view and
                    activity counts, the top activity, the playing media sessions and the gfxinfo
                    counters of the interval (counters are reset after each sample).
      -Verb Report  pulls the samples, prints one row per sample and the PSS trend, and counts
                    new files/logs/fastmediasorter_crash_*.log. Safe while sampling is running.
      -Verb Stop    kills the sampler.

.PARAMETER Verb
    Action to perform: Start, Report, or Stop.

.PARAMETER Serial
    Emulator serial or dedicated test device serial from docs/DEVICE_FLEET.md. Take the device lease first (device-lease.ps1).

.PARAMETER Name
    Scenario name; names the sample file on the device and the report under -OutDir.

.PARAMETER Minutes
    Length of the run in minutes when -DurationSeconds is 0. Default 60.

.PARAMETER IntervalMinutes
    Sampling period in minutes when -IntervalSeconds is 0. Default 5.

.PARAMETER DurationSeconds
    Optional run length override in seconds (> 0 overrides -Minutes). Default 0.

.PARAMETER IntervalSeconds
    Optional sampling period override in seconds (> 0 overrides -IntervalMinutes). Default 0.

.PARAMETER GrowthLimitMbPerHour
    Report fails when the PSS slope after the first sample (warm-up) exceeds this. Default 60.

.PARAMETER Package
    Target application package name. Default com.sza.fastmediasorter.debug.

.PARAMETER OutDir
    Directory where sampler script, pulled samples, and gfxinfo dump are written. Default: temp/scratch/long-run.

.EXAMPLE
    pwsh -NoProfile -File scripts/devtest/long-run-sample.ps1 -Verb Start -Serial RFCR110NBQJ -Name soak -DurationSeconds 60 -IntervalSeconds 15

.NOTES
    Exit codes: 0 done (Report: memory flat, one process, no crash file), 1 Report found growth,
    a process restart or a crash file, 2 could not run (refused serial, missing adb, package not running, no samples).
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidateSet('Start', 'Report', 'Stop')][string]$Verb,
    [Parameter(Mandatory)][string]$Serial,
    [Parameter(Mandatory)][ValidatePattern('^[a-z0-9-]+$')][string]$Name,
    [int]$Minutes = 60,
    [int]$IntervalMinutes = 5,
    [int]$DurationSeconds = 0,
    [int]$IntervalSeconds = 0,
    [int]$GrowthLimitMbPerHour = 60,
    [string]$Package = 'com.sza.fastmediasorter.debug',
    [string]$OutDir
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
. (Join-Path $PSScriptRoot 'lib/find-adb.ps1')
. (Join-Path $PSScriptRoot 'lib/test-device-guard.ps1')

function Stop-Run([string]$Message) {
    [Console]::Error.WriteLine("long-run-sample: $Message")
    exit 2
}

function Invoke-Adb {
    & $script:Adb -s $Serial @args 2>&1 | ForEach-Object { "$_" }
}

try {
    $null = Assert-TestDeviceAllowed -Serial $Serial -RepoRoot $repoRoot -Caller 'long-run-sample'
} catch {
    Stop-Run $_.Exception.Message
}

$script:Adb = Find-Adb
if (-not $script:Adb) { Stop-Run 'adb not found.' }

try {
    $null = Assert-TestDeviceAllowed -Serial $Serial -Adb $script:Adb -RepoRoot $repoRoot -Caller 'long-run-sample'
} catch {
    Stop-Run $_.Exception.Message
}

if (-not $OutDir) { $OutDir = Join-Path $PSScriptRoot '../../temp/scratch/long-run' }
$OutDir = (New-FmsFileDoItem -ItemType Directory -Force $OutDir).FullName

$remoteScript = "/data/local/tmp/fms_longrun_$Name.sh"
$remoteLog = "/data/local/tmp/fms_longrun_$Name.log"
$remotePid = "/data/local/tmp/fms_longrun_$Name.pid"
$crashDir = "/sdcard/Android/data/$Package/files/logs"

if ($Verb -eq 'Stop') {
    Invoke-Adb shell "kill `$(cat $remotePid) 2>/dev/null; rm -f $remotePid" | Out-Null
    "long-run-sample: stopped $Name on $Serial"
    exit 0
}

if ($Verb -eq 'Start') {
    if (-not (@(Invoke-Adb shell pidof $Package) -match '^\d+')) { Stop-Run "$Package is not running; start the scenario first." }
    $totalSeconds = if ($DurationSeconds -gt 0) { $DurationSeconds } else { $Minutes * 60 }
    $sleep = if ($IntervalSeconds -gt 0) { $IntervalSeconds } else { $IntervalMinutes * 60 }
    if ($sleep -le 0) { Stop-Run 'interval must be greater than zero.' }
    $count = [math]::Floor($totalSeconds / $sleep)
    $body = @'
#!/system/bin/sh
echo $$ > __PID__
ls __CRASH__ 2>/dev/null | grep -c fastmediasorter_crash_ > __LOG__.crashbase
: > __LOG__
dumpsys gfxinfo __PKG__ reset > /dev/null
i=0
while [ $i -le __COUNT__ ]; do
  mem=$(dumpsys meminfo __PKG__)
  # Kept per pass so the file ends up with the last interval's full dump, taken before the reset.
  dumpsys gfxinfo __PKG__ > __LOG__.gfx
  gfx=$(dumpsys gfxinfo __PKG__ reset)
  pss=$(echo "$mem" | grep -m1 'TOTAL PSS:' | awk '{print $3}')
  java=$(echo "$mem" | grep -m1 'Java Heap:' | awk '{print $3}')
  native=$(echo "$mem" | grep -m1 ' Native Heap:' | awk '{print $3}')
  views=$(echo "$mem" | grep -m1 ' Views:' | awk '{print $2}')
  acts=$(echo "$mem" | grep -m1 ' Activities:' | awk '{print $4}')
  frames=$(echo "$gfx" | grep -m1 'Total frames rendered:' | awk '{print $4}')
  janky=$(echo "$gfx" | grep -m1 'Janky frames:' | awk '{print $3}')
  p90=$(echo "$gfx" | grep -m1 '90th percentile:' | awk '{print $3}')
  playing=$(dumpsys media_session | grep -cE 'state=(PLAYING\(3\)|3,)')
  audio=$(dumpsys audio | grep -c 'state:started')
  top=$(dumpsys activity activities | grep -m1 topResumedActivity | sed 's/.*\///; s/[ }].*//')
  echo "t=$(date +%s) i=$i pid=$(pidof __PKG__) pss=$pss java=$java native=$native views=$views activities=$acts frames=$frames janky=$janky p90=$p90 playing=$playing audio=$audio top=$top" >> __LOG__
  i=$((i+1))
  [ $i -le __COUNT__ ] && sleep __SLEEP__
done
echo done >> __LOG__
'@
    $body = $body.Replace('__PID__', $remotePid).Replace('__LOG__', $remoteLog).Replace('__CRASH__', $crashDir).
        Replace('__PKG__', $Package).Replace('__COUNT__', "$count").Replace('__SLEEP__', "$sleep").Replace("`r", '')
    $local = Join-Path $OutDir "$Name-sampler.sh"
    (Write-FmsFileDoText ($local) ("$body`n"))
    Invoke-Adb push $local $remoteScript | Out-Null
    Invoke-Adb shell "nohup sh $remoteScript > /dev/null 2>&1 &" | Out-Null
    $initialWait = [math]::Min(8, [math]::Max(2, [int]$sleep))
    $first = @()
    $waited = 0
    while ($waited -lt 8) {
        Wait-FmsFileDoDuration -Seconds $initialWait
        $waited += $initialWait
        $first = @(Invoke-Adb shell "cat $remoteLog 2>/dev/null") | Where-Object { $_ -like 't=*' }
        if ($first) { break }
        $initialWait = 2
    }
    if (-not $first) { Stop-Run "sampler wrote no sample on $Serial." }
    "long-run-sample: started $Name on $Serial, $($count + 1) samples every ${sleep}s"
    $first
    exit 0
}

$lines = @(Invoke-Adb shell "cat $remoteLog 2>/dev/null")
$samples = @($lines | Where-Object { $_ -like 't=*' } | ForEach-Object {
        $row = [ordered]@{}
        foreach ($pair in $_ -split ' ') {
            $k, $v = $pair -split '=', 2
            if ($k) { $row[$k] = $v }
        }
        [pscustomobject]$row
    })
if ($samples.Count -eq 0) { Stop-Run "no samples for $Name on $Serial." }
$lines | Set-FmsFileDoContent (Join-Path $OutDir "$Name-samples.log")
if ($lines -contains 'done') { Invoke-Adb pull "$remoteLog.gfx" (Join-Path $OutDir "$Name-gfxinfo.txt") | Out-Null }

$origin = [long]$samples[0].t
$samples | ForEach-Object {
    $pssVal = if ($_.pss -match '^\d+$') { [int]([double]$_.pss / 1024) } else { 0 }
    $javaVal = if ($_.java -match '^\d+$') { [int]([double]$_.java / 1024) } else { 0 }
    $nativeVal = if ($_.native -match '^\d+$') { [int]([double]$_.native / 1024) } else { 0 }
    'min={0,3} pid={1} pssMB={2,5} javaMB={3,4} nativeMB={4,4} views={5} act={6} frames={7} janky={8} p90={9} playing={10} audio={11} top={12}' -f
    [int](([long]$_.t - $origin) / 60), $_.pid, $pssVal, $javaVal, $nativeVal,
    $_.views, $_.activities, $_.frames, $_.janky, $_.p90, $_.playing, $_.audio, $_.top
}

$tail = @($samples | Select-Object -Skip 1 | Where-Object { $_.pss -match '^\d+$' })
$slope = 0.0
if ($tail.Count -ge 3) {
    $x = @($tail | ForEach-Object { ([long]$_.t - $origin) / 3600.0 })
    $y = @($tail | ForEach-Object { [double]$_.pss / 1024.0 })
    $mx = ($x | Measure-Object -Average).Average
    $my = ($y | Measure-Object -Average).Average
    $num = 0.0; $den = 0.0
    for ($n = 0; $n -lt $x.Count; $n++) {
        $num += ($x[$n] - $mx) * ($y[$n] - $my)
        $den += ($x[$n] - $mx) * ($x[$n] - $mx)
    }
    if ($den -gt 0) { $slope = $num / $den }
}
$pids = @($samples.pid | Where-Object { $_ } | Select-Object -Unique)
$baseRaw = (@(Invoke-Adb shell "cat $remoteLog.crashbase 2>/dev/null") | Select-Object -First 1)
$base = if ($baseRaw -match '^\d+$') { [int]$baseRaw } else { 0 }
$now = @(@(Invoke-Adb shell "ls $crashDir 2>/dev/null") | Where-Object { $_ -like 'fastmediasorter_crash_*' }).Count
$crashes = [math]::Max(0, $now - $base)
$state = if ($lines -contains 'done') { 'complete' } else { 'running' }
$bad = $slope -gt $GrowthLimitMbPerHour -or $pids.Count -gt 1 -or $crashes -gt 0
"name=$Name state=$state samples=$($samples.Count) pssSlopeMbPerHour=$([math]::Round($slope, 1)) processes=$($pids.Count) newCrashFiles=$crashes verdict=$(if ($bad) { 'FINDING' } else { 'FLAT' })"
exit ([int]$bad)
