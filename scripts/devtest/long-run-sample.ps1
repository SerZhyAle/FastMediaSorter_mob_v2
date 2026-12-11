#requires -Version 7.0
<#
.SYNOPSIS
    Sample memory and frame statistics of a long-running app session on an emulator.

.DESCRIPTION
    Manual tool: run by an agent or the owner around a long playback or slideshow session; no gate or build invokes it.
    Start the scenario in the app first (slideshow, video on repeat, radio), then:

      -Verb Start   pushes a sampler that runs ON THE DEVICE, so it needs no live host process.
                    Every -IntervalMinutes it records pid, PSS, heaps, view and activity counts,
                    the top activity, the playing media sessions and the gfxinfo counters of the
                    interval (counters are reset after each sample).
      -Verb Report  pulls the samples, prints one row per sample and the PSS trend, and counts
                    new files/logs/fastmediasorter_crash_*.log. Safe while sampling is running.
      -Verb Stop    kills the sampler.

.PARAMETER Serial
    emulator-NNNN serial. Take the device lease first (device-lease.ps1).

.PARAMETER Name
    Scenario name; names the sample file on the device and the report under -OutDir.

.PARAMETER Minutes
    Length of the run. Default 60.

.PARAMETER IntervalMinutes
    Sampling period. Default 5.

.PARAMETER GrowthLimitMbPerHour
    Report fails when the PSS slope after the first sample (warm-up) exceeds this. Default 60.

.NOTES
    Exit codes: 0 done (Report: memory flat, one process, no crash file), 1 Report found growth,
    a process restart or a crash file, 2 could not run.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidateSet('Start', 'Report', 'Stop')][string]$Verb,
    [Parameter(Mandatory)][string]$Serial,
    [Parameter(Mandatory)][ValidatePattern('^[a-z0-9-]+$')][string]$Name,
    [int]$Minutes = 60,
    [int]$IntervalMinutes = 5,
    [int]$GrowthLimitMbPerHour = 60,
    [string]$Package = 'com.sza.fastmediasorter.debug',
    [string]$OutDir
)

$ErrorActionPreference = 'Stop'

function Stop-Run([string]$Message) {
    [Console]::Error.WriteLine("long-run-sample: $Message")
    exit 2
}

function Invoke-Adb {
    & $script:Adb -s $Serial @args 2>&1 | ForEach-Object { "$_" }
}

if ($Serial -notmatch '^emulator-\d+$') { Stop-Run "refusing '$Serial': emulator serials only." }
$script:Adb = Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe'
if (-not (Test-Path $script:Adb)) { $script:Adb = (Get-Command adb).Source }
if (-not $OutDir) { $OutDir = Join-Path $PSScriptRoot '../../temp/scratch/long-run' }
$OutDir = (New-Item -ItemType Directory -Force $OutDir).FullName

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
    $count = [math]::Floor($Minutes / $IntervalMinutes)
    $sleep = $IntervalMinutes * 60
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
    [IO.File]::WriteAllText($local, "$body`n")
    Invoke-Adb push $local $remoteScript | Out-Null
    Invoke-Adb shell "nohup sh $remoteScript > /dev/null 2>&1 &" | Out-Null
    Start-Sleep -Seconds 8
    $first = @(Invoke-Adb shell "cat $remoteLog 2>/dev/null") | Where-Object { $_ -like 't=*' }
    if (-not $first) { Stop-Run "sampler wrote no sample on $Serial." }
    "long-run-sample: started $Name on $Serial, $($count + 1) samples every $IntervalMinutes min"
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
$lines | Set-Content (Join-Path $OutDir "$Name-samples.log")
if ($lines -contains 'done') { Invoke-Adb pull "$remoteLog.gfx" (Join-Path $OutDir "$Name-gfxinfo.txt") | Out-Null }

$origin = [long]$samples[0].t
$samples | ForEach-Object {
    'min={0,3} pid={1} pssMB={2,5} javaMB={3,4} nativeMB={4,4} views={5} act={6} frames={7} janky={8} p90={9} playing={10} audio={11} top={12}' -f
    [int](([long]$_.t - $origin) / 60), $_.pid, [int]($_.pss / 1024), [int]($_.java / 1024), [int]($_.native / 1024),
    $_.views, $_.activities, $_.frames, $_.janky, $_.p90, $_.playing, $_.audio, $_.top
}

$tail = @($samples | Select-Object -Skip 1 | Where-Object { $_.pss })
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
$pids = @($samples.pid | Select-Object -Unique)
$base = [int](@(Invoke-Adb shell "cat $remoteLog.crashbase 2>/dev/null") | Select-Object -First 1)
$now = @(@(Invoke-Adb shell "ls $crashDir 2>/dev/null") | Where-Object { $_ -like 'fastmediasorter_crash_*' }).Count
$crashes = [math]::Max(0, $now - $base)
$state = if ($lines -contains 'done') { 'complete' } else { 'running' }
$bad = $slope -gt $GrowthLimitMbPerHour -or $pids.Count -gt 1 -or $crashes -gt 0
"name=$Name state=$state samples=$($samples.Count) pssSlopeMbPerHour=$([math]::Round($slope, 1)) processes=$($pids.Count) newCrashFiles=$crashes verdict=$(if ($bad) { 'FINDING' } else { 'FLAT' })"
exit ([int]$bad)
