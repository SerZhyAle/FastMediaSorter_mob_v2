<#
.SYNOPSIS
    Reports what the development tools asked of FileDO and times the same steps both ways.

.DESCRIPTION
    scripts/utils/filedo-cli.ps1 records every step it runs: the script line that asked, the way that answered
    (filedo or native), milliseconds, exit code and the reason of a native answer. This script sums those records.

    -Verb Report  One line per operation, the slowest steps, the failures and the reasons of native answers.
    -Verb Measure Replays the recorded listings and checksums through filedo and natively, compares the two answers and
                  adds the mutating operations (copy, move, delete, wait, processes) on a small scratch tree. Nothing is
                  timed twice during ordinary work: this is the only place that runs a step both ways.

    A step slower than the native way by more than -SlowFactor and -SlowMs, or answering differently, is a defect of
    FileDO: file it in the filedo queue with the printed line, after looking for an open ticket.

.PARAMETER Verb
    Report or Measure.
.PARAMETER Days
    How many days of records to read.
.PARAMETER Top
    How many steps a table shows, and how many recorded listings Measure replays.
.PARAMETER SlowFactor
    Measure flags a step whose filedo time is this many times the native time ..
.PARAMETER SlowMs
    .. and at least this many milliseconds more.
.PARAMETER Repeat
    How many times Measure runs each way; the median counts.
.PARAMETER OutFile
    Also write the rows as JSON lines to this file.

.EXAMPLE
    pwsh -NoProfile -File scripts/utils/filedo-step-stats.ps1 -Verb Report -Days 7
.EXAMPLE
    pwsh -NoProfile -File scripts/utils/filedo-step-stats.ps1 -Verb Measure -Top 15

.NOTES
    Exit codes:
      0  Report printed, or every measured step answered the same both ways.
      1  Measure found a step that answers differently through filedo.
      2  Nothing to do: no records, or filedo is absent.
#>
[CmdletBinding()]
param(
    [ValidateSet('Report', 'Measure')][string]$Verb = 'Report',
    [ValidateRange(1, 365)][int]$Days = 7,
    [ValidateRange(1, 500)][int]$Top = 15,
    [double]$SlowFactor = 2,
    [double]$SlowMs = 50,
    [ValidateRange(1, 25)][int]$Repeat = 3,
    [string]$OutFile = ''
)

$fmsGuard = "$PSScriptRoot/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'filedo-cli.ps1')

function Get-Median([double[]]$Values) {
    $sorted = @($Values | Sort-Object)
    if ($sorted.Count -eq 0) { return 0 }
    return $sorted[[int][Math]::Floor(($sorted.Count - 1) / 2)]
}

function Read-StepRecords {
    $dir = Join-Path (Get-FmsFileDoStateDir) 'steps'
    if (-not (Test-FmsFileDoPath -LiteralPath $dir -PathType Container)) { return }
    $since = [DateTime]::UtcNow.Date.AddDays(1 - $Days).ToString('yyyyMMdd')
    foreach ($file in @(Get-ChildItem -LiteralPath $dir -Filter '*.jsonl' -File | Where-Object { $_.BaseName -ge $since } | Sort-Object Name)) {
        foreach ($line in [IO.File]::ReadLines($file.FullName)) {
            if (-not $line.Trim()) { continue }
            try { $line | ConvertFrom-Json } catch { Write-Warning "torn record in $($file.Name) skipped" }
        }
    }
}

function Write-Rows([object[]]$Rows) {
    if (-not $OutFile) { return }
    $lines = @($Rows | ForEach-Object { $_ | ConvertTo-Json -Compress -Depth 4 })
    [IO.File]::WriteAllLines((ConvertTo-FmsFileDoFullPath $OutFile), [string[]]$lines, [Text.UTF8Encoding]::new($false))
}

function Show-Report([object[]]$Records) {
    Write-Host "filedo-step-stats: $($Records.Count) step(s) over $Days day(s)"
    $operations = foreach ($group in $Records | Group-Object operation | Sort-Object Name) {
        $viaFiledo = @($group.Group | Where-Object way -EQ 'filedo')
        $times = [double[]]@($viaFiledo | ForEach-Object { [double]$_.ms })
        [pscustomobject]@{
            operation = $group.Name
            filedo    = $viaFiledo.Count
            native    = $group.Count - $viaFiledo.Count
            medianMs  = Get-Median $times
            maxMs     = if ($times.Count) { ($times | Measure-Object -Maximum).Maximum } else { 0 }
            totalS    = if ($times.Count) { [Math]::Round(($times | Measure-Object -Sum).Sum / 1000, 1) } else { 0 }
            failed    = @($viaFiledo | Where-Object { $_.reason }).Count
        }
    }
    $operations | Format-Table -AutoSize | Out-String -Width 200 | Write-Host

    Write-Host "Slowest steps through filedo:"
    $Records | Where-Object way -EQ 'filedo' | Group-Object step, operation | ForEach-Object {
        [pscustomobject]@{
            totalMs  = [Math]::Round(($_.Group | Measure-Object ms -Sum).Sum)
            calls    = $_.Count
            medianMs = Get-Median ([double[]]@($_.Group | ForEach-Object { [double]$_.ms }))
            step     = $_.Name
        }
    } | Sort-Object totalMs -Descending | Select-Object -First $Top | Format-Table -AutoSize | Out-String -Width 200 | Write-Host

    Write-Host "Native answers by reason:"
    $Records | Where-Object way -EQ 'native' | Group-Object operation, reason | Sort-Object Count -Descending |
        ForEach-Object { Write-Host ("  {0,6}  {1}" -f $_.Count, $_.Name) }

    $troubles = @($Records | Where-Object { $_.way -eq 'filedo' -and $_.reason })
    if ($troubles.Count) {
        Write-Host "Failures and refusals of filedo:"
        $troubles | Group-Object operation, reason | Sort-Object Count -Descending | Select-Object -First $Top |
            ForEach-Object { Write-Host ("  {0,6}  {1}" -f $_.Count, $_.Name) }
    }
    Write-Rows @($operations)
}

function Measure-Step([string]$Name, [scriptblock]$Body, [scriptblock]$Before = {}) {
    $sides = foreach ($way in 'filedo', 'native') {
        $env:FILEDO_CLI_DISABLE = if ($way -eq 'native') { '1' } else { $null }
        $answer = $null
        $times = foreach ($i in 1..$Repeat) {
            & $Before
            $clock = [Diagnostics.Stopwatch]::StartNew()
            $answer = (@(& $Body) | ForEach-Object { [string]$_ }) -join "`n"
            $clock.Elapsed.TotalMilliseconds
        }
        [pscustomobject]@{ Ms = Get-Median ([double[]]$times); Answer = $answer }
    }
    $same = $sides[0].Answer -ceq $sides[1].Answer
    $slow = $sides[0].Ms -gt $sides[1].Ms * $SlowFactor -and $sides[0].Ms - $sides[1].Ms -gt $SlowMs
    return [pscustomobject]@{
        verdict  = if (-not $same) { 'DIFFERENT' } elseif ($slow) { 'SLOW' } else { 'ok' }
        filedoMs = [Math]::Round($sides[0].Ms)
        nativeMs = [Math]::Round($sides[1].Ms)
        lines    = if ($sides[1].Answer) { $sides[1].Answer.Split("`n").Count } else { 0 }
        step     = $Name
    }
}

function Get-RecordedListing([object]$Record) {
    # The arguments of a recorded `filedo list`, turned back into the call that made it.
    $call = @{ LiteralPath = [string]$Record.arguments[1]; File = $true; Recurse = $true }
    $names = @()
    for ($i = 2; $i -lt $Record.arguments.Count - 1; $i++) {
        if ($Record.arguments[$i] -eq '--name') { $names += [string]$Record.arguments[$i + 1] }
        if ($Record.arguments[$i] -eq '--depth') { $call['Depth'] = [int]$Record.arguments[$i + 1] - 1 }
    }
    if ($names.Count -eq 1) { $call['Filter'] = $names[0] } elseif ($names.Count) { $call['Include'] = $names }
    return $call
}

function Show-Measure([object[]]$Records) {
    $rows = New-Object System.Collections.Generic.List[object]
    $listings = @($Records | Where-Object { $_.way -eq 'filedo' -and $_.helper -eq 'Get-FmsFileDoChildItem' -and [IO.Directory]::Exists([string]$_.arguments[1]) } |
            Group-Object { $_.arguments -join ' ' } | Sort-Object Count -Descending | Select-Object -First $Top)
    foreach ($listing in $listings) {
        $call = Get-RecordedListing $listing.Group[0]
        $rows.Add((Measure-Step $listing.Name { (Get-FmsFileDoChildItem @call).FullName }))
    }

    $scratch = Join-Path ([IO.Path]::GetTempPath()) "filedo-step-stats-$PID"
    try {
        $source = Join-Path $scratch 'source'
        [void](New-FmsFileDoItem -ItemType Directory -Force -Path ($source))
        $chunk = New-Object 'byte[]' 65536
        foreach ($i in 1..50) { [IO.File]::WriteAllBytes((Join-Path $source "file-$i.bin"), $chunk) }
        $one = Join-Path $source 'file-1.bin'
        $target = Join-Path $scratch 'target'
        $clean = { if (Test-FmsFileDoPath -LiteralPath $target) { [IO.Directory]::Delete($target, $true) } }
        $filled = { & $clean; [void](New-FmsFileDoItem -ItemType Directory -Force -Path ($target)); foreach ($f in [IO.Directory]::GetFiles($source)) { [IO.File]::Copy($f, (Join-Path $target ([IO.Path]::GetFileName($f)))) } }
        $rows.Add((Measure-Step 'hash one 64 KB file' { Get-FmsFileDoSha256 -Path $one }))
        $rows.Add((Measure-Step 'hash a folder of 50 files' { $map = Get-FmsFileDoDirSha256Map -Path $source; $map.Keys | Where-Object { $_ -notmatch '\\' } | Sort-Object | ForEach-Object { "$_ $($map[$_])" } }))
        $rows.Add((Measure-Step 'copy a folder of 50 files' { Copy-FmsFileDoItem -Source $source -Destination $target -Replace -Permanent; [IO.Directory]::GetFiles($target).Count } $clean))
        $rows.Add((Measure-Step 'delete a folder of 50 files' { Remove-FmsFileDoItem -Path $target -Permanent; Test-FmsFileDoPath -LiteralPath $target } $filled))
        $rows.Add((Measure-Step 'move a folder of 50 files' { Move-FmsFileDoItem -Source $target -Destination "$target-moved" -Permanent -NoUndo; [IO.Directory]::GetFiles("$target-moved").Count; [IO.Directory]::Delete("$target-moved", $true) } $filled))
        $rows.Add((Measure-Step 'count processes by name' { (Get-FmsFileDoProcessCount -Name 'explorer') -gt 0 }))
        $rows.Add((Measure-Step 'one process with details' { (Get-FmsFileDoProcesses -ProcessId $PID -Details).ProcessId }))
        $rows.Add((Measure-Step 'wait for a file that is there' { Wait-FmsFileDoPath -Path $one -Condition exists -Timeout '2s' }))
    } finally {
        if (Test-FmsFileDoPath -LiteralPath $scratch) { [IO.Directory]::Delete($scratch, $true) }
    }

    $rows | Format-Table -AutoSize | Out-String -Width 260 | Write-Host
    Write-Rows $rows.ToArray()
    $different = @($rows | Where-Object verdict -EQ 'DIFFERENT').Count
    $slow = @($rows | Where-Object verdict -EQ 'SLOW').Count
    Write-Host "filedo-step-stats: $($rows.Count) step(s) measured, $slow slow, $different different"
    return $different
}

$previousDisable = $env:FILEDO_CLI_DISABLE
$previousStats = $env:FILEDO_CLI_STATS
$exitCode = 0
try {
    $records = @(Read-StepRecords)
    if ($Verb -eq 'Report') {
        if ($records.Count -eq 0) {
            Write-Host "filedo-step-stats: no records in the last $Days day(s)"
            $exitCode = 2
        } else {
            Show-Report $records
        }
    } elseif ($null -eq (Resolve-FmsFileDoCli)) {
        Write-Host 'filedo-step-stats: filedo is absent or disabled, nothing to compare'
        $exitCode = 2
    } else {
        # The replay must not feed the statistics it reads.
        $env:FILEDO_CLI_STATS = '0'
        if ((Show-Measure $records) -gt 0) { $exitCode = 1 }
    }
} finally {
    $env:FILEDO_CLI_DISABLE = $previousDisable
    $env:FILEDO_CLI_STATS = $previousStats
}
exit $exitCode
