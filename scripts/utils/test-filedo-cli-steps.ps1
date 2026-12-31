<#
.SYNOPSIS
    Self-test of scripts/utils/filedo-cli-steps.ps1 through filedo.exe and through the native fallback.

.DESCRIPTION
    Each function is compared with the native call it replaces, in a scratch folder under
    temp/scratch/test-filedo-cli-steps-*. Designed to finish in under 5 s; test-filedo-cli.ps1 covers the rest of
    the wrapper (FMSAND-6002).

    Manual tool: run it after an edit of filedo-cli-steps.ps1 or an update of filedo.exe.

    Exit codes:
      0  All assertions passed.
      1  One or more assertions failed.

.EXAMPLE
    pwsh -NoProfile -File scripts/utils/test-filedo-cli-steps.ps1
#>

$fmsGuard = "$PSScriptRoot/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Read-FmsFileDoLines { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllLines($Path,$Encoding) } else { [IO.File]::ReadAllLines($Path) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot 'filedo-cli.ps1')

$repoRoot = Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
$scratch = Join-Path $repoRoot ("temp\scratch\test-filedo-cli-steps-" + [guid]::NewGuid().ToString('N').Substring(0, 8))
$saved = @{}
foreach ($name in 'FILEDO_CLI_DISABLE', 'FILEDO_CLI_FRICTION_LOG', 'FILEDO_CLI_STATE_DIR', 'FILEDO_CLI_STATS', 'CI') {
    $saved[$name] = [Environment]::GetEnvironmentVariable($name)
}
$passed = 0
$failed = 0

function Assert-True {
    param([bool]$Condition, [string]$Message)
    if ($Condition) { $script:passed++ }
    else { $script:failed++; Write-Host "FAIL: $Message" -ForegroundColor Red }
}

function Start-Sleeper {
    $psi = New-Object System.Diagnostics.ProcessStartInfo 'ping.exe', '-n 30 127.0.0.1'
    $psi.UseShellExecute = $false
    $psi.CreateNoWindow = $true
    $psi.RedirectStandardOutput = $true
    return [System.Diagnostics.Process]::Start($psi)
}

function Invoke-SuitePass {
    param([string]$Mode, [bool]$Disable)

    $env:FILEDO_CLI_DISABLE = if ($Disable) { '1' } else { $null }
    Reset-FmsFileDoCliCache
    if (-not $Disable -and $null -eq (Resolve-FmsFileDoCli)) {
        Write-Host "SKIP: [$Mode] filedo.exe not installed on this host" -ForegroundColor Yellow
        return
    }
    $work = Join-Path $scratch $Mode
    $folder = Join-Path $work 'd'
    [void](New-FmsFileDoItem -ItemType Directory -Force -Path ((Join-Path $folder 'sub.md')))
    $utf8 = [Text.UTF8Encoding]::new($false)
    foreach ($name in 'b.md', 'A.md', 'c.txt') { [IO.File]::WriteAllText((Join-Path $folder $name), "$name`r`n", $utf8) }

    # Wait: both parameter forms, and no output
    $clock = [System.Diagnostics.Stopwatch]::StartNew()
    $out = @(Wait-FmsFileDoDuration -Milliseconds 120)
    Assert-True ($clock.ElapsedMilliseconds -ge 115 -and $out.Count -eq 0) "[$Mode] Wait-FmsFileDoDuration -Milliseconds pauses and stays silent"
    $clock.Restart()
    Wait-FmsFileDoDuration 0.1
    Assert-True ($clock.ElapsedMilliseconds -ge 95) "[$Mode] Wait-FmsFileDoDuration takes seconds by position"

    # Bytes: BOM, CRLF, non-ASCII, empty file
    $bin = Join-Path $work 'bytes.bin'
    [IO.File]::WriteAllBytes($bin, [byte[]](0xEF, 0xBB, 0xBF, 0x00, 0x0D, 0x0A, 0xFF, 0xD0, 0xB6))
    $got = Get-FmsFileDoBytes $bin
    Assert-True ($got -is [byte[]] -and [Convert]::ToBase64String($got) -eq [Convert]::ToBase64String([IO.File]::ReadAllBytes($bin))) "[$Mode] Get-FmsFileDoBytes returns the exact bytes"
    $empty = Join-Path $work 'empty.bin'
    [IO.File]::WriteAllBytes($empty, [byte[]]@())
    $got = Get-FmsFileDoBytes $empty
    Assert-True ($got -is [byte[]] -and $got.Length -eq 0) "[$Mode] Get-FmsFileDoBytes returns an empty array for an empty file"
    $threw = $false
    try { $null = Get-FmsFileDoBytes (Join-Path $work 'absent.bin') } catch { $threw = $true }
    Assert-True $threw "[$Mode] Get-FmsFileDoBytes throws for a missing file"

    # Append: same bytes as Add-Content and AppendAllText, new and existing file
    $native = Join-Path $work 'native.log'
    $moved = Join-Path $work 'moved.log'
    $values = 'one "quoted" \path\', 'two é -- x'
    foreach ($value in $values) { Add-Content -LiteralPath $native -Value $value; Add-FmsFileDoText -Path $moved -Value $value }
    Add-Content -LiteralPath $native -Value $values
    Add-FmsFileDoText -Path $moved -Value $values
    [IO.File]::AppendAllText($native, "{`"a`":1}`n")
    Add-FmsFileDoText -Path $moved -Text "{`"a`":1}`n"
    Assert-True ([Convert]::ToBase64String([IO.File]::ReadAllBytes($native)) -eq [Convert]::ToBase64String([IO.File]::ReadAllBytes($moved))) "[$Mode] Add-FmsFileDoText writes the bytes the native calls write"

    # Stop: a running process ends; a missing one throws unless -Quiet
    $sleeper = Start-Sleeper
    Stop-FmsFileDoProcess -ProcessId $sleeper.Id -Name $sleeper.ProcessName
    Assert-True ($sleeper.WaitForExit(2000)) "[$Mode] Stop-FmsFileDoProcess ends the process"
    $gone = $sleeper.Id
    $sleeper.Dispose()
    $threw = $false
    try { Stop-FmsFileDoProcess -ProcessId $gone -Name 'ping' } catch { $threw = $true }
    Assert-True $threw "[$Mode] Stop-FmsFileDoProcess throws for a process that is gone"
    Stop-FmsFileDoProcess -ProcessId $gone -Name 'ping' -Quiet

    # Scheduled task: read only, over a task this computer already has in the root folder
    $known = Get-ScheduledTask -TaskPath '\' -ErrorAction SilentlyContinue | Where-Object State -NE 'Running' | Select-Object -First 1
    if ($known) {
        $info = Get-ScheduledTaskInfo -TaskName $known.TaskName -TaskPath '\'
        $got = Get-FmsFileDoTask -TaskName $known.TaskName
        Assert-True ($got.State -eq [string]$known.State) "[$Mode] Get-FmsFileDoTask names the state as Get-ScheduledTask does"
        $same = [string]$got.NextRunTime -eq [string]$info.NextRunTime -and [long]$got.LastTaskResult -eq [long]$info.LastTaskResult
        Assert-True $same "[$Mode] Get-FmsFileDoTask gives the next run and the last result ($($known.TaskName))"
    }
    $absent = 'fms-absent-' + [guid]::NewGuid().ToString('N')
    Assert-True ($null -eq (Get-FmsFileDoTask -TaskName $absent)) "[$Mode] Get-FmsFileDoTask returns nothing for an absent task"
    $threw = $false
    try { Remove-FmsFileDoTask -TaskName $absent } catch { $threw = $true }
    Assert-True $threw "[$Mode] Remove-FmsFileDoTask throws for an absent task"

    # Matched files: literal, missing, mask, mask matching a folder, folder named literally
    $patterns = @(
        (Join-Path $folder 'c.txt')
        (Join-Path $folder 'absent.txt')
        (Join-Path $folder '*.txt')
        (Join-Path $folder '*.md')
        (Join-Path $work 'nowhere\*.md')
        (Join-Path $work '*\c.txt')
        (Join-Path $work 'd*\*.md')
        (Join-Path $work 'zz*\*.md')
        $folder
    )
    $expected = @(foreach ($p in $patterns) { Get-ChildItem -Path $p -File -ErrorAction SilentlyContinue | ForEach-Object FullName })
    $actual = @(Get-FmsFileDoMatchedFile -Pattern $patterns | ForEach-Object FullName)
    Assert-True (($actual -join '|') -ceq ($expected -join '|')) "[$Mode] Get-FmsFileDoMatchedFile names what Get-ChildItem names (expected $($expected -join '|'), got $($actual -join '|'))"
    Assert-True (@(Get-FmsFileDoMatchedFile -Pattern @()).Count -eq 0) "[$Mode] Get-FmsFileDoMatchedFile accepts an empty list"

    # Listing of one path that is a file, or is not there
    $one = Join-Path $folder 'c.txt'
    Assert-True ((@(Get-FmsFileDoChildItem -LiteralPath $one -Recurse -File).FullName -join '|') -ceq (@(Get-ChildItem -LiteralPath $one -Recurse -File).FullName -join '|')) "[$Mode] Get-FmsFileDoChildItem lists a file as itself"
    $gone = Join-Path $work 'nowhere'
    Assert-True (@(Get-FmsFileDoChildItem -LiteralPath $gone -Recurse -File -ErrorAction SilentlyContinue).Count -eq 0) "[$Mode] Get-FmsFileDoChildItem stays silent on a missing path when asked to"
    $threw = $false
    try { $null = Get-FmsFileDoChildItem -LiteralPath $gone -ErrorAction Stop } catch { $threw = $true }
    Assert-True $threw "[$Mode] Get-FmsFileDoChildItem reports a missing path like the native call"

    # Zip: the first add makes the archive
    $zip = Join-Path $work 'first.zip'
    Add-FmsFileDoZipEntry -Archive $zip -Source (Join-Path $folder 'c.txt') -NameInArchive 'in/c.txt'
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $archive = [IO.Compression.ZipFile]::OpenRead($zip)
    try { $entries = @($archive.Entries | ForEach-Object FullName) } finally { $archive.Dispose() }
    Assert-True (($entries -join '|') -eq 'in/c.txt') "[$Mode] Add-FmsFileDoZipEntry creates a missing archive"
}

$total = [System.Diagnostics.Stopwatch]::StartNew()
try {
    [void](New-FmsFileDoItem -ItemType Directory -Force -Path ($scratch))
    $env:FILEDO_CLI_FRICTION_LOG = Join-Path $scratch 'friction.jsonl'
    $env:FILEDO_CLI_STATE_DIR = Join-Path $scratch 'state'
    $env:FILEDO_CLI_STATS = $null
    $env:CI = $null
    Invoke-SuitePass -Mode 'live' -Disable $false
    Invoke-SuitePass -Mode 'fallback' -Disable $true
    $friction = @(if ((Test-FmsFileDoPath -LiteralPath ($env:FILEDO_CLI_FRICTION_LOG) -PathType Leaf)) { @(Read-FmsFileDoLines ($env:FILEDO_CLI_FRICTION_LOG)) })
    Assert-True ($friction.Count -eq 0) "no FileDO friction in a clean run: $($friction -join ' ')"
} finally {
    foreach ($name in $saved.Keys) { [Environment]::SetEnvironmentVariable($name, $saved[$name]) }
    Reset-FmsFileDoCliCache
    if ((Test-FmsFileDoPath -LiteralPath ($scratch) -PathType Container)) { Remove-FmsFileDoItem -Path $scratch -Permanent -IgnoreErrors }
}

$seconds = [Math]::Round($total.Elapsed.TotalSeconds, 2)
if ($failed -gt 0) {
    Write-Host "test-filedo-cli-steps: FAIL ($failed failed, $passed passed, ${seconds}s)" -ForegroundColor Red
    exit 1
}
Write-Host "test-filedo-cli-steps: PASS ($passed assertions, ${seconds}s)" -ForegroundColor Green
exit 0
