<#
.SYNOPSIS
    Shared FileDO CLI wrapper with capability probing, friction detection, and native fallbacks.

.DESCRIPTION
    Dot-sourced helper library for FastMediaSorter v2 repository automation scripts (FMSAND-5658,
    portfolio campaign filedo:FILEDO-0312 / canon:CANONR-0463).
    Works under both PowerShell 7 (pwsh) and Windows PowerShell 5.1 (powershell), including
    under Set-StrictMode -Version Latest and $ErrorActionPreference = 'Stop'.
    Probes `filedo commands --json` once per process, appends `nohist` only on operations that
    advertise `nohist` in `commands --json`, appends `--json`, detects unexpected exit codes or
    JSON/exitCode mismatches with concrete fix hints, and falls back cleanly to native
    PowerShell/.NET operations when `filedo.exe` is absent (e.g. CI runners) or lacks the
    requested operation.

    Environment variables:
      FILEDO_CLI_DISABLE=1        Force native fallback (skip probing filedo.exe).
      FILEDO_CLI_EXE=<path>       Override candidate filedo.exe path.
      FILEDO_CLI_FRICTION_LOG=<p> Append JSONL friction records when CLI warnings occur.
      FILEDO_CLI_STATS=0          Do not record steps (they are not recorded while CI is set either).
      FILEDO_CLI_STATE_DIR=<dir>  Folder of the step records and of the saved capability manifest;
                                  default %LOCALAPPDATA%\filedo-cli.

    Every step is recorded with the script line that asked, the way that answered, its time and the
    reason of a native answer; filedo-step-stats.ps1 reports them and times both ways.

    Every function carries the Fms prefix: the shared harness dot-sources its own FileDO helper into the same scope,
    and equal names there replaced these with other parameters.

    Exit codes:
      Dot-sourced library; does not call exit. Functions return values or throw on hard errors.

.EXAMPLE
    . (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')
    $sha = Get-FmsFileDoSha256 -Path 'README.md'

.EXAMPLE
    $map = Get-FmsFileDoDirSha256Map -Path 'play/listings' -Upper
#>

if (-not (Get-Variable -Name 'FmsFileDoCliProbed' -Scope Script -ErrorAction SilentlyContinue)) {
    $script:FmsFileDoCliProbed = $false
}
if (-not (Get-Variable -Name 'FmsFileDoCliCache' -Scope Script -ErrorAction SilentlyContinue)) {
    $script:FmsFileDoCliCache = $null
}

function Reset-FmsFileDoCliCache {
    $script:FmsFileDoCliCache = $null
    $script:FmsFileDoCliProbed = $false
}

function Write-FmsFileDoFrictionRecord {
    param(
        [Parameter(Mandatory)][string]$Operation,
        [Parameter(Mandatory)][string[]]$Arguments,
        [Parameter(Mandatory)][int]$ExitCode,
        [Parameter(Mandatory)][string]$Friction,
        [string]$FixHint = '',
        [string]$RawTail = ''
    )

    $logPath = $env:FILEDO_CLI_FRICTION_LOG
    if ([string]::IsNullOrWhiteSpace($logPath)) { return }

    try {
        $dir = Split-Path -Parent $logPath
        if ($dir -and -not [IO.Directory]::Exists($dir)) {
            [void][IO.Directory]::CreateDirectory($dir)
        }
        $tail = if ($RawTail.Length -gt 600) { $RawTail.Substring($RawTail.Length - 600) } else { $RawTail }
        $row = [ordered]@{
            timestampUtc = [DateTime]::UtcNow.ToString('o')
            operation    = $Operation
            arguments    = @($Arguments)
            exitCode     = $ExitCode
            friction     = $Friction
            fixHint      = $FixHint
            outputTail   = $tail
        }
        $line = ($row | ConvertTo-Json -Compress -Depth 4) + [Environment]::NewLine
        [IO.File]::AppendAllText($logPath, $line, [Text.UTF8Encoding]::new($false))
    } catch {
        # Never turn friction telemetry into a caller failure.
        $null = $_
    }
}

function Write-FmsFileDoNotice([string]$Text) {
    # Not Write-Warning: a console host prints that on stdout, where callers of many scripts and hooks expect JSON.
    [Console]::Error.WriteLine("WARNING: $Text")
}

function Get-FmsFileDoFrictionFixHint {
    param(
        [string]$Operation,
        [int]$ExitCode,
        [string]$FrictionText,
        [string]$RawText
    )

    $combined = "$FrictionText $RawText"
    if ($combined -match 'nohist|Expected --name with one non-empty value') {
        return "Accept/ignore 'nohist' across all FileDO command families (query/vd) or filter by 'commands --json' options."
    }
    if ($combined -match 'non-JSON|JSON parse|empty output') {
        return "Ensure 'filedo $Operation --json' emits a single valid JSON object on stdout even on errors."
    }
    if ($combined -match 'ExitCode mismatch') {
        return "Align process exitCode with the JSON payload 'exitCode' field for 'filedo $Operation'."
    }
    if ($ExitCode -eq 10) {
        return "Verify CLI argument order/flags for 'filedo $Operation' against 'filedo commands --json'."
    }
    return "Inspect 'filedo $Operation' failure (exit $ExitCode) and log a FileDO fix ticket if unexpected."
}

function ConvertTo-FmsFileDoArgumentString {
    # Windows PowerShell 5.1 has no ProcessStartInfo.ArgumentList, so the command line is quoted here by the rules
    # of CommandLineToArgvW: backslashes double only in front of a quote.
    param([string[]]$Arguments)
    $quoted = foreach ($a in @($Arguments)) {
        if ($a -ne '' -and $a -notmatch '[\s"]') { $a; continue }
        $escaped = [regex]::Replace($a, '(\\*)"', '$1$1\"')
        '"' + [regex]::Replace($escaped, '(\\+)$', '$1$1') + '"'
    }
    return (@($quoted) -join ' ')
}

function Invoke-FmsFileDoExe {
    # A Process object instead of the call operator: gates run in parallel runspaces of one process, where swapping
    # [Console]::OutputEncoding to read UTF-8 races and damages non-ASCII paths, and `&` would overwrite the
    # caller's $LASTEXITCODE - Get-ChildItem, which these helpers stand in for, never touches it.
    param(
        [Parameter(Mandatory)][string]$Exe,
        [Parameter(Mandatory)][string[]]$Arguments
    )
    $utf8 = New-Object System.Text.UTF8Encoding($false)
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $Exe
    $psi.Arguments = ConvertTo-FmsFileDoArgumentString $Arguments
    $psi.WorkingDirectory = (Get-Location -PSProvider FileSystem).ProviderPath
    $psi.UseShellExecute = $false
    $psi.CreateNoWindow = $true
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.StandardOutputEncoding = $utf8
    $psi.StandardErrorEncoding = $utf8
    $process = [System.Diagnostics.Process]::Start($psi)
    try {
        $errorRead = $process.StandardError.ReadToEndAsync()
        $stdout = $process.StandardOutput.ReadToEnd()
        $process.WaitForExit()
        return [pscustomobject]@{
            ExitCode = $process.ExitCode
            StdOut   = $stdout
            StdErr   = [string]$errorRead.Result
        }
    } finally {
        $process.Dispose()
    }
}

function Get-FmsFileDoField($Object, [string]$Name) {
    # Strict mode throws on a field an older build does not answer.
    if ($null -eq $Object) { return $null }
    $property = $Object.PSObject.Properties[$Name]
    if ($null -eq $property) { return $null }
    return $property.Value
}

function Get-FmsFileDoStateDir {
    if (-not [string]::IsNullOrWhiteSpace($env:FILEDO_CLI_STATE_DIR)) { return $env:FILEDO_CLI_STATE_DIR }
    $base = [Environment]::GetFolderPath('LocalApplicationData')
    if ([string]::IsNullOrWhiteSpace($base)) { return $null }
    return (Join-Path $base 'filedo-cli')
}

function Write-FmsFileDoStepRecord {
    # One JSON line per step: which script line asked, which way answered, how long it took. Read by
    # filedo-step-stats.ps1. A lost record never fails the caller.
    param(
        [Parameter(Mandatory)][string]$Operation,
        [Parameter(Mandatory)][ValidateSet('filedo', 'native')][string]$Way,
        [double]$Milliseconds = -1,
        [int]$ExitCode = 0,
        [string]$Reason = '',
        [string[]]$Arguments = @(),
        [int]$Count = -1,
        [string]$AnsweredBy = ''
    )
    if ($env:FILEDO_CLI_STATS -eq '0' -or $env:CI) { return }
    try {
        $state = Get-FmsFileDoStateDir
        if (-not $state) { return }
        $dir = Join-Path $state 'steps'
        [void][IO.Directory]::CreateDirectory($dir)
        $file = Join-Path $dir ([DateTime]::UtcNow.ToString('yyyyMMdd') + '.jsonl')
        # A runaway loop must not fill the disk; a day that large already holds every step.
        if ([IO.File]::Exists($file) -and (New-Object IO.FileInfo $file).Length -gt 32MB) { return }

        $repoRoot = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..')).TrimEnd('\', '/')
        $step = ''
        $helper = ''
        foreach ($frame in @(Get-PSCallStack)) {
            if ($frame.ScriptName -and [IO.Path]::GetFileName($frame.ScriptName) -ne 'filedo-cli.ps1') {
                $script = $frame.ScriptName
                if ($script.StartsWith($repoRoot, [StringComparison]::OrdinalIgnoreCase)) { $script = $script.Substring($repoRoot.Length + 1) }
                $step = ($script -replace '\\', '/') + ':' + $frame.ScriptLineNumber
                break
            }
            if ($frame.FunctionName -match '-FmsFileDo' -and $frame.FunctionName -notmatch '^(Write-FmsFileDoStepRecord|Invoke-FmsFileDoJson)') {
                $helper = $frame.FunctionName -replace '<.*$', ''
            }
        }
        $row = [ordered]@{
            at         = [DateTime]::UtcNow.ToString('o')
            step       = $step
            helper     = $helper
            operation  = $Operation
            way        = $Way
            ms         = [Math]::Round($Milliseconds, 1)
            exitCode   = $ExitCode
            reason     = $Reason
            answeredBy = $AnsweredBy
            count      = $Count
            arguments  = @($Arguments)
        }
        $bytes = (New-Object Text.UTF8Encoding($false)).GetBytes(($row | ConvertTo-Json -Compress -Depth 3) + "`n")
        for ($try = 0; $try -lt 5; $try++) {
            try {
                $stream = New-Object IO.FileStream($file, [IO.FileMode]::Append, [IO.FileAccess]::Write, [IO.FileShare]::Read)
                try { $stream.Write($bytes, 0, $bytes.Length) } finally { $stream.Dispose() }
                return
            } catch {
                # Another process holds the day's file for its own line.
                [Threading.Thread]::Sleep(5)
            }
        }
    } catch {
        # Never turn statistics into a caller failure.
        $null = $_
    }
}

function Find-FmsFileDoOnPath {
    # A direct PATH scan: Get-Command takes about three seconds to say that a program is absent (command discovery
    # over the installed modules), which every CI runner would pay. On Windows only names with an extension count: a
    # PATH entry may hold an extensionless 'filedo' (a Git Bash shim in ~/bin), and calling it opens the "Select an
    # app" dialog, which blocks the caller.
    $names = if ($env:OS -eq 'Windows_NT') { 'filedo.exe', 'filedo.com', 'filedo.cmd', 'filedo.bat' } else { 'filedo' }
    foreach ($dir in ([string]$env:PATH).Split([IO.Path]::PathSeparator)) {
        $dir = $dir.Trim().Trim('"')
        if (-not $dir) { continue }
        foreach ($name in $names) {
            $candidate = $dir.TrimEnd('\', '/') + [IO.Path]::DirectorySeparatorChar + $name
            if ([IO.File]::Exists($candidate)) { return $candidate }
        }
    }
    return $null
}

function Read-FmsFileDoCapabilityFile {
    param([Parameter(Mandatory)][string]$Key)
    try {
        $state = Get-FmsFileDoStateDir
        if (-not $state) { return $null }
        $file = Join-Path $state 'capabilities.json'
        if (-not [IO.File]::Exists($file)) { return $null }
        $saved = [IO.File]::ReadAllText($file) | ConvertFrom-Json
        if ([string]$saved.key -cne $Key -or @($saved.ops).Count -eq 0) { return $null }
        return $saved
    } catch {
        # A torn or foreign file only costs a fresh probe.
        return $null
    }
}

function Save-FmsFileDoCapabilityFile {
    param([Parameter(Mandatory)][string]$Key, [string[]]$Ops, [string[]]$NoHistOps)
    try {
        $state = Get-FmsFileDoStateDir
        if (-not $state) { return }
        [void][IO.Directory]::CreateDirectory($state)
        $file = Join-Path $state 'capabilities.json'
        $draft = "$file.$PID.$([Guid]::NewGuid().ToString('N').Substring(0, 6)).tmp"
        $json = [ordered]@{ key = $Key; ops = @($Ops); noHistOps = @($NoHistOps) } | ConvertTo-Json -Compress
        [IO.File]::WriteAllText($draft, $json, (New-Object Text.UTF8Encoding($false)))
        [IO.File]::Copy($draft, $file, $true)
        [IO.File]::Delete($draft)
    } catch {
        # Only the next process pays for a second probe.
        $null = $_
    }
}

function Resolve-FmsFileDoCli {
    if ($env:FILEDO_CLI_DISABLE -eq '1') {
        return $null
    }
    if ($script:FmsFileDoCliProbed) {
        return $script:FmsFileDoCliCache
    }
    $script:FmsFileDoCliProbed = $true

    $candidates = New-Object System.Collections.Generic.List[string]
    if (-not [string]::IsNullOrWhiteSpace($env:FILEDO_CLI_EXE)) {
        [void]$candidates.Add($env:FILEDO_CLI_EXE)
    }
    $onPath = Find-FmsFileDoOnPath
    if ($onPath) {
        [void]$candidates.Add($onPath)
    }
    if (-not [string]::IsNullOrWhiteSpace($env:SZA_DELIVERY_ROOT)) {
        [void]$candidates.Add((Join-Path $env:SZA_DELIVERY_ROOT 'filedo.exe'))
    }
    $exe = $null
    foreach ($c in $candidates) {
        if ($c -and (Test-Path -LiteralPath $c -PathType Leaf)) {
            $exe = $c
            break
        }
    }
    # The delivery folder that holds filedo.exe is a machine path, and project-paths.ps1 is the one
    # file allowed to name it (S2326). That file requires PowerShell 7, so a Windows PowerShell 5.1
    # caller skips this candidate and relies on PATH, FILEDO_CLI_EXE or SZA_DELIVERY_ROOT. It is asked
    # only when none of those answered: a fresh process pays for it before its first step.
    if (-not $exe) {
        $commanderSink = $null
        $sinkUnusable = $true
        # Test-Path, not Get-Command: for an absent name Get-Command searches every installed module,
        # which took 1.7 to 3.7 s in each fresh process.
        if (Test-Path -LiteralPath 'Function:\Get-ArtifactSink') {
            try {
                $commanderSink = Get-ArtifactSink -Kind Commander -Quiet
                $sinkUnusable = $false
            } catch {
                # A function copied into another scope or runspace arrives without the script-scope sink table it
                # reads, and strict mode turns that into a throw; the isolated reload below rebuilds both.
                $commanderSink = $null
            }
        }
        if ($sinkUnusable -and $PSVersionTable.PSVersion.Major -ge 7) {
            $projectPaths = Join-Path $PSScriptRoot 'project-paths.ps1'
            if ([IO.File]::Exists($projectPaths)) {
                try {
                    $commanderSink = & { . $projectPaths; Get-ArtifactSink -Kind Commander -Quiet }
                } catch {
                    $commanderSink = $null
                }
            }
        }
        if ($commanderSink) {
            $inSink = Join-Path $commanderSink 'filedo.exe'
            if ([IO.File]::Exists($inSink)) { $exe = $inSink }
        }
    }
    if (-not $exe) {
        $script:FmsFileDoCliCache = $null
        return $null
    }

    $ops = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)
    $noHistOps = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)
    # The manifest of one build never changes, and asking for it costs every fresh process about 100 ms.
    $exeInfo = New-Object IO.FileInfo $exe
    $buildKey = "$($exeInfo.FullName)|$($exeInfo.Length)|$($exeInfo.LastWriteTimeUtc.Ticks)"
    $saved = Read-FmsFileDoCapabilityFile -Key $buildKey
    if ($null -ne $saved) {
        foreach ($name in @($saved.ops)) { [void]$ops.Add([string]$name) }
        foreach ($name in @($saved.noHistOps)) { [void]$noHistOps.Add([string]$name) }
        $script:FmsFileDoCliCache = @{ Exe = $exe; Ops = $ops; NoHistOps = $noHistOps }
        return $script:FmsFileDoCliCache
    }
    try {
        $probe = Invoke-FmsFileDoExe -Exe $exe -Arguments @('commands', '--json')
        $code = $probe.ExitCode
        $text = $probe.StdOut.Trim()
        if ($code -ne 0 -or -not $text) {
            $friction = "friction on 'commands --json': exit=$code"
            $hint = "Ensure 'filedo commands --json' returns exit 0 and valid JSON."
            Write-FmsFileDoNotice "[filedo-cli] $friction | fix: $hint"
            Write-FmsFileDoFrictionRecord -Operation 'commands' -Arguments @('commands', '--json') -ExitCode $code -Friction $friction -FixHint $hint -RawTail $text
            $script:FmsFileDoCliCache = $null
            return $null
        }
        $manifest = $text | ConvertFrom-Json
        if ($manifest.PSObject.Properties['families']) {
            foreach ($fam in @($manifest.families)) {
                foreach ($op in @($fam.operations)) {
                    if ($op.name) {
                        $opName = [string]$op.name
                        [void]$ops.Add($opName)
                        if ($op.PSObject.Properties['options'] -and (@($op.options) -contains 'nohist')) {
                            [void]$noHistOps.Add($opName)
                        }
                    }
                }
            }
        }
        if ($manifest.PSObject.Properties['commands']) {
            foreach ($c in @($manifest.commands)) {
                if ($c.name) { [void]$ops.Add([string]$c.name) }
            }
        }
    } catch {
        $friction = "friction probing '$exe commands --json': $($_.Exception.Message)"
        $hint = "Ensure 'filedo commands --json' outputs valid UTF-8 JSON."
        Write-FmsFileDoNotice "[filedo-cli] $friction | fix: $hint"
        Write-FmsFileDoFrictionRecord -Operation 'commands' -Arguments @('commands', '--json') -ExitCode -1 -Friction $friction -FixHint $hint -RawTail $_.Exception.Message
        $script:FmsFileDoCliCache = $null
        return $null
    }

    Save-FmsFileDoCapabilityFile -Key $buildKey -Ops @($ops) -NoHistOps @($noHistOps)
    $script:FmsFileDoCliCache = @{
        Exe       = $exe
        Ops       = $ops
        NoHistOps = $noHistOps
    }
    return $script:FmsFileDoCliCache
}

function Get-FmsFileDoAbsenceReason($Cli) {
    if ($null -ne $Cli) { return 'operation-missing' }
    if ($env:FILEDO_CLI_DISABLE -eq '1') { return 'disabled' }
    return 'filedo-absent'
}

function Test-FmsFileDoCliOperation {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Name
    )
    $cli = Resolve-FmsFileDoCli
    if ($null -ne $cli -and $cli.Ops.Contains($Name)) { return $true }
    Write-FmsFileDoStepRecord -Operation $Name -Way native -Reason (Get-FmsFileDoAbsenceReason $cli)
    return $false
}

function Invoke-FmsFileDoJson {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Operation,
        [Parameter(Mandatory)][string[]]$Arguments,
        [int[]]$AllowExitCodes = @(0),
        [int[]]$SilentExitCodes = @()
    )
    $cli = Resolve-FmsFileDoCli
    if ($null -eq $cli -or -not $cli.Ops.Contains($Operation)) {
        Write-FmsFileDoStepRecord -Operation $Operation -Way native -Reason (Get-FmsFileDoAbsenceReason $cli)
        return [pscustomobject]@{
            Available = $false
            Ok        = $false
            ExitCode  = -1
            Json      = $null
            Raw       = ''
            Friction  = $null
            FixHint   = $null
        }
    }

    $argv = New-Object System.Collections.Generic.List[string]
    foreach ($a in $Arguments) {
        if ($null -ne $a -and $a -ne '') { [void]$argv.Add([string]$a) }
    }
    if ($cli.NoHistOps.Contains($Operation) -and ($argv -notcontains 'nohist') -and ($argv -notcontains 'no_history')) {
        [void]$argv.Add('nohist')
    }
    if ($argv -notcontains '--json') {
        [void]$argv.Add('--json')
    }

    $clock = [System.Diagnostics.Stopwatch]::StartNew()
    $run = Invoke-FmsFileDoExe -Exe $cli.Exe -Arguments $argv.ToArray()
    $elapsedMs = $clock.Elapsed.TotalMilliseconds
    $exitCode = $run.ExitCode
    $rawText = ($run.StdOut + $run.StdErr).Trim()
    $answer = $run.StdOut.TrimEnd()
    $lastLine = $answer.Substring($answer.LastIndexOf("`n") + 1).Trim()
    if (-not $lastLine) { $lastLine = $run.StdErr.Trim() }

    $parsed = $null
    $parseErr = $null
    if ($lastLine -and $lastLine.StartsWith('{')) {
        try {
            $parsed = $lastLine | ConvertFrom-Json
        } catch {
            $parseErr = $_.Exception.Message
        }
    } elseif ($lastLine) {
        $parseErr = "non-JSON output: $lastLine"
    } else {
        $parseErr = 'empty output'
    }

    $friction = $null
    if ($parseErr) {
        $friction = "JSON parse friction on '$Operation' (exit $exitCode): $parseErr"
    } elseif ($parsed.PSObject.Properties['exitCode'] -and [int]$parsed.exitCode -ne $exitCode) {
        $friction = "ExitCode mismatch on '$Operation': process=$exitCode json=$($parsed.exitCode)"
    } elseif ($AllowExitCodes -notcontains $exitCode) {
        $msg = if ($parsed.PSObject.Properties['message'] -and $parsed.message) { [string]$parsed.message } else { $lastLine }
        $friction = "Command '$Operation' exited $($exitCode): $msg"
    }

    $fixHint = $null
    $isSilent = ($SilentExitCodes -contains $exitCode)
    if ($friction -and -not $isSilent) {
        $fixHint = Get-FmsFileDoFrictionFixHint -Operation $Operation -ExitCode $exitCode -FrictionText $friction -RawText $rawText
        Write-FmsFileDoNotice "[filedo-cli] $friction | fix: $fixHint"
        Write-FmsFileDoFrictionRecord -Operation $Operation -Arguments $argv.ToArray() -ExitCode $exitCode -Friction $friction -FixHint $fixHint -RawTail $rawText
    }

    $matched = Get-FmsFileDoField (Get-FmsFileDoField $parsed 'numbers') 'matchedFiles'
    $record = @{
        Operation    = $Operation
        Way          = 'filedo'
        Milliseconds = $elapsedMs
        ExitCode     = $exitCode
        Reason       = if (-not $friction) { '' } elseif ($isSilent) { "exit-$exitCode" } else { $friction }
        Arguments    = $argv.ToArray()
        Count        = if ($null -eq $matched) { -1 } else { [int]$matched }
        AnsweredBy   = [string](Get-FmsFileDoField (Get-FmsFileDoField $parsed 'data') 'answeredBy')
    }
    Write-FmsFileDoStepRecord @record

    $ok = ($AllowExitCodes -contains $exitCode) -and ($null -ne $parsed)
    return [pscustomobject]@{
        Available = $true
        Ok        = $ok
        ExitCode  = $exitCode
        Json      = $parsed
        Raw       = $rawText
        Friction  = $friction
        FixHint   = $fixHint
    }
}

function ConvertTo-FmsFileDoFullPath([string]$Path) {
    if ([IO.Path]::IsPathRooted($Path)) {
        return [IO.Path]::GetFullPath($Path)
    }
    return [IO.Path]::GetFullPath((Join-Path (Get-Location).Path $Path))
}

function Get-FmsFileDoHash {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Path,
        [ValidateSet('SHA256', 'SHA1', 'MD5')][string]$Algorithm = 'SHA256',
        [switch]$Upper
    )
    $full = ConvertTo-FmsFileDoFullPath $Path
    $argsList = New-Object System.Collections.Generic.List[string]
    [void]$argsList.Add('hash')
    [void]$argsList.Add($full)
    if ($Algorithm -ne 'SHA256') {
        [void]$argsList.Add('--algo')
        [void]$argsList.Add($Algorithm.ToLowerInvariant())
    }
    $res = Invoke-FmsFileDoJson -Operation 'hash' -Arguments $argsList.ToArray()
    if ($res.Available) {
        if (-not $res.Ok -or -not $res.Json.data -or -not $res.Json.data.hash) {
            throw "filedo hash ($Algorithm) failed for '$Path' (exit $($res.ExitCode)): $($res.Friction)"
        }
        $hex = [string]$res.Json.data.hash
        if ($Upper) { return $hex.ToUpperInvariant() }
        return $hex.ToLowerInvariant()
    }
    $hex = (Get-FileHash -LiteralPath $full -Algorithm $Algorithm).Hash
    if ($Upper) { return $hex.ToUpperInvariant() }
    return $hex.ToLowerInvariant()
}

function Get-FmsFileDoHashMap {
    # SHA-256 of many files in one filedo call: full path -> lower-case hex. A process per file would cost more than
    # the hashing itself.
    [CmdletBinding()]
    param([Parameter(Mandatory)][AllowEmptyCollection()][string[]]$Path)
    $map = @{}
    $full = @($Path | Where-Object { $_ } | ForEach-Object { ConvertTo-FmsFileDoFullPath $_ } | Sort-Object -Unique)
    if ($full.Count -eq 0) { return $map }
    if ($full.Count -gt 1 -and (Test-FmsFileDoCliOperation 'hash')) {
        $list = [IO.Path]::GetTempFileName()
        try {
            [IO.File]::WriteAllLines($list, [string[]]$full, (New-Object Text.UTF8Encoding($false)))
            $res = Invoke-FmsFileDoJson -Operation 'hash' -Arguments @('hash', '--items-from', $list)
            if ($res.Ok) {
                # The answer names each file relative to the folder all of them share.
                $shared = [IO.Path]::GetDirectoryName($full[0]).TrimEnd('\') + '\'
                foreach ($one in $full) {
                    while ($shared -and -not $one.StartsWith($shared, [StringComparison]::OrdinalIgnoreCase)) {
                        $cut = $shared.TrimEnd('\').LastIndexOf('\')
                        $shared = if ($cut -lt 0) { '' } else { $shared.Substring(0, $cut + 1) }
                    }
                }
                foreach ($entry in @(Get-FmsFileDoField (Get-FmsFileDoField $res.Json 'data') 'files' | Where-Object { $_ })) {
                    $map[$shared + ([string]$entry.path).Replace('/', '\')] = ([string]$entry.hash).ToLowerInvariant()
                }
            }
        } finally {
            [IO.File]::Delete($list)
        }
    }
    foreach ($one in $full) {
        if (-not $map.ContainsKey($one)) { $map[$one] = (Get-FileHash -LiteralPath $one -Algorithm SHA256).Hash.ToLowerInvariant() }
    }
    return $map
}

function Get-FmsFileDoSha256 {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Path,
        [switch]$Upper
    )
    return Get-FmsFileDoHash -Path $Path -Algorithm SHA256 -Upper:$Upper
}

function Get-FmsFileDoDirSha256Map {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Path,
        [switch]$Upper
    )
    $full = ConvertTo-FmsFileDoFullPath $Path
    $map = @{}
    if (-not (Test-Path -LiteralPath $full -PathType Container)) {
        return $map
    }
    $res = Invoke-FmsFileDoJson -Operation 'hash' -Arguments @('hash', $full)
    if ($res.Available) {
        if (-not $res.Ok -or -not $res.Json.data) {
            throw "filedo hash failed for folder '$Path' (exit $($res.ExitCode)): $($res.Friction)"
        }
        if ($res.Json.data.PSObject.Properties['files']) {
            foreach ($entry in @($res.Json.data.files)) {
                if (-not $entry -or -not $entry.path -or -not $entry.hash) { continue }
                $rel = ([string]$entry.path) -replace '\\', '/'
                $hex = [string]$entry.hash
                $hex = if ($Upper) { $hex.ToUpperInvariant() } else { $hex.ToLowerInvariant() }
                $map[$rel] = $hex
                $abs = [IO.Path]::GetFullPath((Join-Path $full ($rel -replace '/', '\')))
                $map[$abs] = $hex
            }
        }
        return $map
    }

    $basePrefix = $full.TrimEnd('\', '/') + '\'
    foreach ($f in @(Get-ChildItem -LiteralPath $full -Recurse -File)) {
        $rel = if ($f.FullName.StartsWith($basePrefix, [System.StringComparison]::OrdinalIgnoreCase)) {
            $f.FullName.Substring($basePrefix.Length) -replace '\\', '/'
        } else {
            $f.Name
        }
        $hex = (Get-FileHash -LiteralPath $f.FullName -Algorithm SHA256).Hash
        $hex = if ($Upper) { $hex.ToUpperInvariant() } else { $hex.ToLowerInvariant() }
        $map[$rel] = $hex
        $map[$f.FullName] = $hex
    }
    return $map
}

function Copy-FmsFileDoItem {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Source,
        [Parameter(Mandatory)][string]$Destination,
        [switch]$Replace,
        [switch]$Permanent,
        [string[]]$ExcludeDir = @(),
        [string[]]$ExcludeFile = @(),
        [switch]$KeepEmptyDirs,
        [switch]$Turbo
    )
    $srcFull = ConvertTo-FmsFileDoFullPath $Source
    $dstFull = ConvertTo-FmsFileDoFullPath $Destination

    if (Test-FmsFileDoCliOperation 'copy') {
        $srcIsDir = Test-Path -LiteralPath $srcFull -PathType Container
        if ($srcIsDir) {
            if (-not (Test-Path -LiteralPath $dstFull -PathType Container)) {
                [void][IO.Directory]::CreateDirectory($dstFull)
            }
        } else {
            $dstParent = if (Test-Path -LiteralPath $dstFull -PathType Container) { $dstFull } else { Split-Path -Parent $dstFull }
            if ($dstParent -and -not (Test-Path -LiteralPath $dstParent -PathType Container)) {
                [void][IO.Directory]::CreateDirectory($dstParent)
            }
        }

        $argsList = New-Object System.Collections.Generic.List[string]
        [void]$argsList.Add('copy')
        [void]$argsList.Add($srcFull)
        [void]$argsList.Add($dstFull)
        if ($Replace) { [void]$argsList.Add('replace') }
        if ($Permanent) { [void]$argsList.Add('--permanent') }
        if ($KeepEmptyDirs) { [void]$argsList.Add('--keep-empty-dirs') }
        if ($Turbo) { [void]$argsList.Add('--turbo') }
        foreach ($d in @($ExcludeDir)) {
            if (-not [string]::IsNullOrWhiteSpace($d)) {
                [void]$argsList.Add('--exclude-dir')
                [void]$argsList.Add($d)
            }
        }
        foreach ($f in @($ExcludeFile)) {
            if (-not [string]::IsNullOrWhiteSpace($f)) {
                [void]$argsList.Add('--exclude-file')
                [void]$argsList.Add($f)
            }
        }
        $allow = if ($Replace) { @(0) } else { @(0, 2) }
        $res = Invoke-FmsFileDoJson -Operation 'copy' -Arguments $argsList.ToArray() -AllowExitCodes $allow
        if (-not $res.Ok) {
            throw "filedo copy failed '$Source' -> '$Destination' (exit $($res.ExitCode)): $($res.Friction)"
        }
        return
    }

    if (Test-Path -LiteralPath $srcFull -PathType Container) {
        if (-not (Test-Path -LiteralPath $dstFull -PathType Container)) {
            [void][IO.Directory]::CreateDirectory($dstFull)
        }
        foreach ($child in @(Get-ChildItem -LiteralPath $srcFull -Force)) {
            if ($child.PSIsContainer -and ($ExcludeDir -contains $child.Name)) { continue }
            if (-not $child.PSIsContainer) {
                $skip = $false
                foreach ($pat in @($ExcludeFile)) {
                    if ($pat -and ($child.Name -like $pat)) { $skip = $true; break }
                }
                if ($skip) { continue }
            }
            Copy-Item -LiteralPath $child.FullName -Destination $dstFull -Recurse -Force:$Replace
        }
    } else {
        $dstIsDir = Test-Path -LiteralPath $dstFull -PathType Container
        $dstParent = if ($dstIsDir) { $dstFull } else { Split-Path -Parent $dstFull }
        if ($dstParent -and -not (Test-Path -LiteralPath $dstParent -PathType Container)) {
            [void][IO.Directory]::CreateDirectory($dstParent)
        }
        $dstFile = if ($dstIsDir) { Join-Path $dstFull (Split-Path -Leaf $srcFull) } else { $dstFull }
        if (-not $Replace -and (Test-Path -LiteralPath $dstFile -PathType Leaf)) {
            return
        }
        Copy-Item -LiteralPath $srcFull -Destination $dstFull -Force:$Replace
    }
}

function Move-FmsFileDoItem {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Source,
        [Parameter(Mandatory)][string]$Destination,
        [switch]$Replace,
        [switch]$Permanent,
        [switch]$NoUndo
    )
    $srcFull = ConvertTo-FmsFileDoFullPath $Source
    $dstFull = ConvertTo-FmsFileDoFullPath $Destination

    $dstParent = if (Test-Path -LiteralPath $dstFull -PathType Container) { $dstFull } else { Split-Path -Parent $dstFull }
    if ($dstParent -and -not (Test-Path -LiteralPath $dstParent -PathType Container)) {
        [void][IO.Directory]::CreateDirectory($dstParent)
    }

    if (Test-FmsFileDoCliOperation 'move') {
        $argsList = New-Object System.Collections.Generic.List[string]
        [void]$argsList.Add('move')
        [void]$argsList.Add($srcFull)
        [void]$argsList.Add($dstFull)
        [void]$argsList.Add('--yes')
        if ($Replace) { [void]$argsList.Add('--replace') }
        if ($Permanent) { [void]$argsList.Add('--permanent') }
        if ($NoUndo) { [void]$argsList.Add('--no-undo') }
        $res = Invoke-FmsFileDoJson -Operation 'move' -Arguments $argsList.ToArray() -AllowExitCodes @(0)
        if (-not $res.Ok) {
            throw "filedo move failed '$Source' -> '$Destination' (exit $($res.ExitCode)): $($res.Friction)"
        }
        return
    }

    # Move-Item -Force deletes the old file first, so a reader can meet no file at all; filedo and this overload replace
    # it in one step. Windows PowerShell 5.1 has no such overload.
    if ($Replace -and $PSVersionTable.PSVersion.Major -ge 6 -and [IO.File]::Exists($srcFull) -and -not [IO.Directory]::Exists($dstFull)) {
        [IO.File]::Move($srcFull, $dstFull, $true)
        return
    }
    Move-Item -LiteralPath $srcFull -Destination $dstFull -Force:$Replace
}

function Remove-FmsFileDoItem {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][AllowEmptyCollection()][AllowEmptyString()][AllowNull()][string[]]$Path,
        [switch]$Permanent,
        [switch]$IgnoreErrors
    )
    $present = @($Path | Where-Object { $_ } | ForEach-Object { ConvertTo-FmsFileDoFullPath $_ } | Where-Object { Test-Path -LiteralPath $_ })
    if ($present.Count -gt 1 -and (Test-FmsFileDoCliOperation 'delete')) {
        # One call for many. A single target filedo cannot open makes it refuse the whole call (exit 12) and delete
        # nothing, so whatever is still there goes through the single way below, with its own error.
        # A hundred per call: Windows limits a command line to 32767 characters.
        for ($at = 0; $at -lt $present.Count; $at += 100) {
            $batch = @($present | Select-Object -Skip $at -First 100)
            $deleteArgs = @('delete') + $batch + @('--yes') + $(if ($Permanent) { '--permanent' })
            [void](Invoke-FmsFileDoJson -Operation 'delete' -Arguments $deleteArgs -SilentExitCodes @(1, 2, 11, 12))
        }
    }
    foreach ($one in @($Path)) {
        if ([string]::IsNullOrWhiteSpace($one)) {
            if ($IgnoreErrors) { continue }
            throw 'Remove-FmsFileDoItem: empty path'
        }
        Remove-FmsFileDoSingleItem -Path $one -Permanent:$Permanent -IgnoreErrors:$IgnoreErrors
    }
}

function Remove-FmsFileDoEmptyDir {
    # Removes each named folder that is empty when its turn comes, so children stand before their parents. A folder that
    # holds anything, or that will not go, stays. Returns the number removed.
    [CmdletBinding()]
    param([Parameter(Mandatory)][AllowEmptyCollection()][string[]]$Path)
    $full = @($Path | Where-Object { $_ } | ForEach-Object { ConvertTo-FmsFileDoFullPath $_ } | Where-Object { [IO.Directory]::Exists($_) })
    if ($full.Count -eq 0) { return 0 }
    if (Test-FmsFileDoCliOperation 'delete') {
        foreach ($batch in @(Split-FmsFileDoRootBatch $full)) {
            $deleteArgs = @('delete') + $batch + @('--empty-only', '--yes', '--permanent')
            [void](Invoke-FmsFileDoJson -Operation 'delete' -Arguments $deleteArgs -SilentExitCodes @(1, 2, 10, 11, 12))
        }
    } else {
        foreach ($one in $full) {
            # Not recursive, so a folder that holds something refuses by itself.
            try { [IO.Directory]::Delete($one) } catch { $null = $_ }
        }
    }
    return @($full | Where-Object { -not [IO.Directory]::Exists($_) }).Count
}

function Remove-FmsFileDoSingleItem {
    param(
        [Parameter(Mandatory)][string]$Path,
        [switch]$Permanent,
        [switch]$IgnoreErrors
    )
    $full = ConvertTo-FmsFileDoFullPath $Path
    if (-not (Test-Path -LiteralPath $full)) {
        return
    }

    if (Test-FmsFileDoCliOperation 'delete') {
        $argsList = New-Object System.Collections.Generic.List[string]
        [void]$argsList.Add('delete')
        [void]$argsList.Add($full)
        [void]$argsList.Add('--yes')
        if ($Permanent) { [void]$argsList.Add('--permanent') }
        $res = Invoke-FmsFileDoJson -Operation 'delete' -Arguments $argsList.ToArray() -AllowExitCodes @(0, 11)
        if ($res.Ok -and -not (Test-Path -LiteralPath $full)) {
            return
        }
        if ($res.ExitCode -eq 11 -and -not (Test-Path -LiteralPath $full)) {
            return
        }
        if ($IgnoreErrors) {
            Remove-Item -LiteralPath $full -Recurse -Force -ErrorAction SilentlyContinue
            return
        }
        throw "filedo delete failed for '$Path' (exit $($res.ExitCode)): $($res.Friction)"
    }

    if ($IgnoreErrors) {
        Remove-Item -LiteralPath $full -Recurse -Force -ErrorAction SilentlyContinue
    } else {
        Remove-Item -LiteralPath $full -Recurse -Force
    }
}

function Compare-FmsFileDoDirs {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Left,
        [Parameter(Mandatory)][string]$Right
    )
    $leftFull = ConvertTo-FmsFileDoFullPath $Left
    $rightFull = ConvertTo-FmsFileDoFullPath $Right
    $res = Invoke-FmsFileDoJson -Operation 'compare' -Arguments @('compare', $leftFull, $rightFull, '--strict', '--by-hash') -AllowExitCodes @(0, 1)
    if ($res.Available) {
        if (-not $res.Ok) {
            throw "filedo compare failed '$Left' vs '$Right' (exit $($res.ExitCode)): $($res.Friction)"
        }
        return ($res.ExitCode -eq 0)
    }

    $leftMap = Get-FmsFileDoDirSha256Map -Path $leftFull
    $rightMap = Get-FmsFileDoDirSha256Map -Path $rightFull
    $leftRel = @($leftMap.Keys | Where-Object { -not [IO.Path]::IsPathRooted($_) } | Sort-Object)
    $rightRel = @($rightMap.Keys | Where-Object { -not [IO.Path]::IsPathRooted($_) } | Sort-Object)
    if ($leftRel.Count -ne $rightRel.Count) { return $false }
    for ($i = 0; $i -lt $leftRel.Count; $i++) {
        if ($leftRel[$i] -cne $rightRel[$i]) { return $false }
        if ($leftMap[$leftRel[$i]] -cne $rightMap[$rightRel[$i]]) { return $false }
    }
    return $true
}

function Get-FmsFileDoProcessCount {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Name
    )
    $exeName = if ($Name.EndsWith('.exe', [System.StringComparison]::OrdinalIgnoreCase)) { $Name } else { "$Name.exe" }
    $res = Invoke-FmsFileDoJson -Operation 'query processes' -Arguments @('query', 'processes', '--name', $exeName)
    if ($res.Available -and $res.Ok -and $res.Json.data) {
        return @($res.Json.data.processes).Count
    }
    $short = [IO.Path]::GetFileNameWithoutExtension($Name)
    return @(Get-Process -Name $short -ErrorAction SilentlyContinue).Count
}

function Test-FmsFileDoProcessRunning {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Name
    )
    return ((Get-FmsFileDoProcessCount -Name $Name) -gt 0)
}

function New-FmsFileDoZip {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Source,
        [Parameter(Mandatory)][string]$Destination,
        [ValidateRange(0, 9)][int]$Level = 6,
        [switch]$IncludeRoot
    )
    $srcFull = ConvertTo-FmsFileDoFullPath $Source
    $dstFull = ConvertTo-FmsFileDoFullPath $Destination
    $dstParent = Split-Path -Parent $dstFull
    if ($dstParent -and -not (Test-Path -LiteralPath $dstParent -PathType Container)) {
        [void][IO.Directory]::CreateDirectory($dstParent)
    }
    if (Test-Path -LiteralPath $dstFull) {
        Remove-FmsFileDoItem -Path $dstFull -Permanent
    }

    if ((Test-Path -LiteralPath $srcFull -PathType Container) -and (Test-FmsFileDoCliOperation 'backup')) {
        $argsList = New-Object System.Collections.Generic.List[string]
        [void]$argsList.Add('backup')
        [void]$argsList.Add($srcFull)
        [void]$argsList.Add('to')
        [void]$argsList.Add($dstFull)
        [void]$argsList.Add('level')
        [void]$argsList.Add([string]$Level)
        if ($IncludeRoot) { [void]$argsList.Add('--include-root') }
        [void]$argsList.Add('y')
        $res = Invoke-FmsFileDoJson -Operation 'backup' -Arguments $argsList.ToArray() -AllowExitCodes @(0, 10) -SilentExitCodes @(10)
        if ($res.Ok -and (Test-Path -LiteralPath $dstFull -PathType Leaf)) {
            return
        }
        if ($res.ExitCode -ne 10) {
            throw "filedo backup failed '$Source' -> '$Destination' (exit $($res.ExitCode)): $($res.Friction)"
        }
    }

    Add-Type -AssemblyName System.IO.Compression
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $compression = if ($Level -eq 0) {
        [System.IO.Compression.CompressionLevel]::NoCompression
    } elseif ($Level -le 3) {
        [System.IO.Compression.CompressionLevel]::Fastest
    } else {
        [System.IO.Compression.CompressionLevel]::Optimal
    }
    if ($PSVersionTable.PSVersion.Major -ge 6) {
        [System.IO.Compression.ZipFile]::CreateFromDirectory($srcFull, $dstFull, $compression, [bool]$IncludeRoot)
        return
    }

    # In Windows PowerShell 5.1 CreateFromDirectory writes backslashes into the entry names, which the zip format
    # forbids, so the entries are added one by one.
    $srcRoot = $srcFull.TrimEnd('\', '/')
    $cut = if ($IncludeRoot) { (Split-Path -Parent $srcRoot).TrimEnd('\', '/').Length + 1 } else { $srcRoot.Length + 1 }
    $items = @(Get-ChildItem -LiteralPath $srcRoot -Recurse -Force)
    $zip = [System.IO.Compression.ZipFile]::Open($dstFull, [System.IO.Compression.ZipArchiveMode]::Create)
    try {
        if ($IncludeRoot -and $items.Count -eq 0) { [void]$zip.CreateEntry((Split-Path -Leaf $srcRoot) + '/') }
        foreach ($item in $items) {
            $entryName = $item.FullName.Substring($cut).Replace('\', '/')
            if (-not $item.PSIsContainer) {
                [void][System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $item.FullName, $entryName, $compression)
            } elseif ([IO.Directory]::GetFileSystemEntries($item.FullName).Length -eq 0) {
                [void]$zip.CreateEntry("$entryName/")
            }
        }
    } finally {
        $zip.Dispose()
    }
}

function Expand-FmsFileDoZipNative {
    # .NET Framework (Windows PowerShell 5.1) has no overload with the overwrite flag; it never overwrites.
    param([string]$Archive, [string]$Destination, [bool]$Overwrite)
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    if ($PSVersionTable.PSVersion.Major -ge 6) {
        [System.IO.Compression.ZipFile]::ExtractToDirectory($Archive, $Destination, $Overwrite)
    } else {
        [System.IO.Compression.ZipFile]::ExtractToDirectory($Archive, $Destination)
    }
}

function Expand-FmsFileDoZip {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Archive,
        [Parameter(Mandatory)][string]$Destination,
        [switch]$Force
    )
    $arcFull = ConvertTo-FmsFileDoFullPath $Archive
    $dstFull = ConvertTo-FmsFileDoFullPath $Destination
    if (Test-FmsFileDoCliOperation 'restore') {
        $dstExists = Test-Path -LiteralPath $dstFull
        if ($dstExists -and $Force) {
            Remove-FmsFileDoItem -Path $dstFull -Permanent
            $dstExists = $false
        }
        $dstParent = Split-Path -Parent $dstFull
        if ($dstParent -and -not (Test-Path -LiteralPath $dstParent -PathType Container)) {
            [void][IO.Directory]::CreateDirectory($dstParent)
        }
        if ($dstExists) {
            $res = Invoke-FmsFileDoJson -Operation 'restore' -Arguments @('restore', $arcFull, 'to', $dstFull, 'into-existing', 'y') -AllowExitCodes @(0, 10) -SilentExitCodes @(10)
            if ($res.Ok) {
                return
            }
            if ($res.ExitCode -eq 10) {
                Expand-FmsFileDoZipNative -Archive $arcFull -Destination $dstFull -Overwrite $false
                return
            }
            throw "filedo restore failed '$Archive' -> '$Destination' (exit $($res.ExitCode)): $($res.Friction)"
        }
        $res = Invoke-FmsFileDoJson -Operation 'restore' -Arguments @('restore', $arcFull, 'to', $dstFull, 'y')
        if ($res.Ok) {
            return
        }
        throw "filedo restore failed '$Archive' -> '$Destination' (exit $($res.ExitCode)): $($res.Friction)"
    }

    if ($Force -and (Test-Path -LiteralPath $dstFull)) {
        Remove-FmsFileDoItem -Path $dstFull -Permanent
    }
    if (-not (Test-Path -LiteralPath $dstFull -PathType Container)) {
        [void][IO.Directory]::CreateDirectory($dstFull)
    }
    Expand-FmsFileDoZipNative -Archive $arcFull -Destination $dstFull -Overwrite ([bool]$Force)
}

function Get-FmsFileDoZipEntries {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Archive
    )
    $arcFull = ConvertTo-FmsFileDoFullPath $Archive
    $res = Invoke-FmsFileDoJson -Operation 'archive list' -Arguments @('archive', 'list', $arcFull)
    if ($res.Available) {
        if (-not $res.Ok -or -not $res.Json.data) {
            throw "filedo archive list failed for '$Archive' (exit $($res.ExitCode)): $($res.Friction)"
        }
        $out = New-Object System.Collections.Generic.List[object]
        foreach ($e in @($res.Json.data.entries)) {
            if ($null -eq $e) { continue }
            $p = [string]$e.path
            $trimmed = $p.TrimEnd('/')
            $leaf = if ($trimmed -match '([^/]+)$') { $Matches[1] } else { $p }
            $crcVal = if ($e.PSObject.Properties['crc32']) { [string]$e.crc32 } else { '' }
            [void]$out.Add([pscustomobject]@{
                Path             = $p
                FullName         = $p
                Name             = $leaf
                IsDir            = [bool]$e.dir
                UncompressedSize = [long]$e.uncompressedSize
                CompressedSize   = [long]$e.compressedSize
                Crc32            = $crcVal
            })
        }
        return $out.ToArray()
    }

    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [System.IO.Compression.ZipFile]::OpenRead($arcFull)
    try {
        $out = New-Object System.Collections.Generic.List[object]
        foreach ($e in $zip.Entries) {
            $p = [string]$e.FullName
            $isDir = $p.EndsWith('/') -or $p.EndsWith('\')
            [void]$out.Add([pscustomobject]@{
                Path             = $p
                FullName         = $p
                Name             = [string]$e.Name
                IsDir            = $isDir
                UncompressedSize = [long]$e.Length
                CompressedSize   = [long]$e.CompressedLength
                Crc32            = ''
            })
        }
        return $out.ToArray()
    } finally {
        $zip.Dispose()
    }
}

function Expand-FmsFileDoZipEntry {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Archive,
        [Parameter(Mandatory)][string]$Entry,
        [Parameter(Mandatory)][string]$Destination,
        [switch]$Replace
    )
    $arcFull = ConvertTo-FmsFileDoFullPath $Archive
    $dstFull = ConvertTo-FmsFileDoFullPath $Destination
    $dstParent = Split-Path -Parent $dstFull
    if ($dstParent -and -not (Test-Path -LiteralPath $dstParent -PathType Container)) {
        [void][IO.Directory]::CreateDirectory($dstParent)
    }

    if (Test-FmsFileDoCliOperation 'archive extract') {
        $entries = @(Get-FmsFileDoZipEntries -Archive $arcFull)
        $hit = $entries | Where-Object { $_.Path -ceq $Entry } | Select-Object -First 1
        if (-not $hit) {
            $hit = $entries | Where-Object { $_.Path -ieq $Entry } | Select-Object -First 1
        }
        if (-not $hit) {
            throw "Entry '$Entry' not found in '$Archive'"
        }
        $argsList = New-Object System.Collections.Generic.List[string]
        [void]$argsList.Add('archive')
        [void]$argsList.Add('extract')
        [void]$argsList.Add($arcFull)
        [void]$argsList.Add('--entry')
        [void]$argsList.Add([string]$hit.Path)
        [void]$argsList.Add('--out')
        [void]$argsList.Add($dstFull)
        if ($Replace) { [void]$argsList.Add('--replace') }
        $res = Invoke-FmsFileDoJson -Operation 'archive extract' -Arguments $argsList.ToArray()
        if (-not $res.Ok) {
            throw "filedo archive extract failed '$Archive' entry '$Entry' (exit $($res.ExitCode)): $($res.Friction)"
        }
        return
    }

    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [System.IO.Compression.ZipFile]::OpenRead($arcFull)
    try {
        $e = $zip.GetEntry($Entry)
        if (-not $e) {
            $e = $zip.Entries | Where-Object { $_.FullName -ieq $Entry } | Select-Object -First 1
        }
        if (-not $e) {
            throw "Entry '$Entry' not found in '$Archive'"
        }
        [System.IO.Compression.ZipFileExtensions]::ExtractToFile($e, $dstFull, [bool]$Replace)
    } finally {
        $zip.Dispose()
    }
}

function Add-FmsFileDoZipEntry {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Archive,
        [Parameter(Mandatory)][string]$Source,
        [string]$NameInArchive = '',
        [switch]$Replace
    )
    $arcFull = ConvertTo-FmsFileDoFullPath $Archive
    $srcFull = ConvertTo-FmsFileDoFullPath $Source
    $arcParent = Split-Path -Parent $arcFull
    if ($arcParent -and -not (Test-Path -LiteralPath $arcParent -PathType Container)) {
        [void][IO.Directory]::CreateDirectory($arcParent)
    }
    $entryName = if ([string]::IsNullOrWhiteSpace($NameInArchive)) { Split-Path -Leaf $srcFull } else { $NameInArchive }

    if (Test-FmsFileDoCliOperation 'archive add') {
        $missing = -not (Test-Path -LiteralPath $arcFull -PathType Leaf)
        $argsList = New-Object System.Collections.Generic.List[string]
        [void]$argsList.Add('archive')
        [void]$argsList.Add('add')
        [void]$argsList.Add($arcFull)
        [void]$argsList.Add($srcFull)
        if (-not [string]::IsNullOrWhiteSpace($NameInArchive)) {
            [void]$argsList.Add('--name-in-archive')
            [void]$argsList.Add($NameInArchive)
        }
        if ($Replace) { [void]$argsList.Add('--replace') }
        if ($missing) { [void]$argsList.Add('--create') }
        $silent = if ($missing) { @(10) } else { @() }
        $res = Invoke-FmsFileDoJson -Operation 'archive add' -Arguments $argsList.ToArray() -SilentExitCodes $silent
        if ($res.Ok) { return }
        # An older build refuses --create (exit 10); the .NET way below makes the archive then.
        if (-not ($missing -and $res.ExitCode -eq 10)) {
            throw "filedo archive add failed '$Source' -> '$Archive' (exit $($res.ExitCode)): $($res.Friction)"
        }
    }

    Add-Type -AssemblyName System.IO.Compression
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $mode = if (Test-Path -LiteralPath $arcFull -PathType Leaf) {
        [System.IO.Compression.ZipArchiveMode]::Update
    } else {
        [System.IO.Compression.ZipArchiveMode]::Create
    }
    $zip = [System.IO.Compression.ZipFile]::Open($arcFull, $mode)
    try {
        if ($mode -eq [System.IO.Compression.ZipArchiveMode]::Update -and $Replace) {
            $existing = $zip.GetEntry($entryName)
            if ($existing) { $existing.Delete() }
        }
        [void][System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $srcFull, $entryName)
    } finally {
        $zip.Dispose()
    }
}

function Get-FmsFileDoProcesses {
    [CmdletBinding()]
    param(
        [string]$Name = '',
        [int]$ProcessId = 0,
        [switch]$Details
    )
    $cli = Resolve-FmsFileDoCli
    if ($null -ne $cli -and $cli.Ops.Contains('query processes')) {
        $argsList = New-Object System.Collections.Generic.List[string]
        [void]$argsList.Add('query')
        [void]$argsList.Add('processes')
        if (-not [string]::IsNullOrWhiteSpace($Name)) {
            $exeName = if ($Name.EndsWith('.exe', [System.StringComparison]::OrdinalIgnoreCase)) { $Name } else { "$Name.exe" }
            [void]$argsList.Add('--name')
            [void]$argsList.Add($exeName)
        }
        if ($ProcessId -gt 0) {
            [void]$argsList.Add('--pid')
            [void]$argsList.Add([string]$ProcessId)
        }
        if ($Details) { [void]$argsList.Add('--details') }
        $res = Invoke-FmsFileDoJson -Operation 'query processes' -Arguments $argsList.ToArray() -AllowExitCodes @(0, 10) -SilentExitCodes @(10)
        if ($res.Ok -and $res.Json.data) {
            $items = New-Object System.Collections.Generic.List[object]
            foreach ($p in @($res.Json.data.processes)) {
                if ($null -eq $p) { continue }
                $started = $null
                # startTicks is exact; startedAt, all an older FileDO answers, is whole seconds.
                if ($p.PSObject.Properties['startTicks'] -and $p.startTicks) {
                    $started = [datetime]::new([long]$p.startTicks, [DateTimeKind]::Utc).ToLocalTime()
                } elseif ($p.PSObject.Properties['startedAt'] -and $p.startedAt) {
                    # PowerShell 7 has already turned the text into a UTC date; as text again it would lose its zone
                    # and its fraction, and an hour of difference makes every process look older than it is.
                    try {
                        $started = if ($p.startedAt -is [datetime]) { $p.startedAt.ToLocalTime() }
                        else { [DateTimeOffset]::Parse([string]$p.startedAt, [Globalization.CultureInfo]::InvariantCulture).LocalDateTime }
                    } catch { $started = $null }
                }
                $parentPid = if ($p.PSObject.Properties['parentPid'] -and $null -ne $p.parentPid) { [int]$p.parentPid } else { 0 }
                $exePath = if ($p.PSObject.Properties['path'] -and $null -ne $p.path) { [string]$p.path } else { '' }
                $cmdLine = if ($p.PSObject.Properties['commandLine'] -and $null -ne $p.commandLine) { [string]$p.commandLine } else { '' }
                $wsBytes = if ($p.PSObject.Properties['workingSetBytes'] -and $null -ne $p.workingSetBytes) { [long]$p.workingSetBytes } else { 0L }
                $sessId = if ($p.PSObject.Properties['sessionId'] -and $null -ne $p.sessionId) { [int]$p.sessionId } else { 0 }
                [void]$items.Add([pscustomobject]@{
                    ProcessId       = [int]$p.pid
                    ParentProcessId = $parentPid
                    Name            = [string]$p.name
                    ExecutablePath  = $exePath
                    CommandLine     = $cmdLine
                    WorkingSetBytes = $wsBytes
                    CreationDate    = $started
                    SessionId       = $sessId
                    CpuSeconds      = [double](Get-FmsFileDoField $p 'cpuSeconds')
                })
            }
            return $items.ToArray()
        }
        if ($res.ExitCode -ne 10 -and (-not $Details -and $ProcessId -le 0)) {
            throw "filedo query processes failed (exit $($res.ExitCode)): $($res.Friction)"
        }
    }

    $filters = New-Object System.Collections.Generic.List[string]
    if (-not [string]::IsNullOrWhiteSpace($Name)) {
        $exeName = if ($Name.EndsWith('.exe', [System.StringComparison]::OrdinalIgnoreCase)) { $Name } else { "$Name.exe" }
        [void]$filters.Add("Name='$($exeName.Replace("'", "''"))'")
    }
    if ($ProcessId -gt 0) {
        [void]$filters.Add("ProcessId=$ProcessId")
    }
    $cimParams = @{ ClassName = 'Win32_Process'; Property = @('ProcessId', 'ParentProcessId', 'Name', 'ExecutablePath', 'CommandLine', 'WorkingSetSize', 'CreationDate', 'SessionId', 'KernelModeTime', 'UserModeTime') }
    if ($filters.Count -gt 0) { $cimParams['Filter'] = $filters -join ' AND ' }
    $items = New-Object System.Collections.Generic.List[object]
    foreach ($p in @(Get-CimInstance @cimParams -ErrorAction SilentlyContinue)) {
        $started = $null
        if ($null -ne $p.CreationDate) {
            try { $started = [datetime]$p.CreationDate } catch { $started = $null }
        }
        [void]$items.Add([pscustomobject]@{
            ProcessId       = [int]$p.ProcessId
            ParentProcessId = [int]$p.ParentProcessId
            Name            = [string]$p.Name
            ExecutablePath  = [string]$p.ExecutablePath
            CommandLine     = [string]$p.CommandLine
            WorkingSetBytes = [long]$p.WorkingSetSize
            CreationDate    = $started
            SessionId       = [int]$p.SessionId
            CpuSeconds      = ([double]$p.KernelModeTime + [double]$p.UserModeTime) / 1e7
        })
    }
    return $items.ToArray()
}

function Test-FmsFileDoProcessAlive {
    # Whether a process with this id exists. Its identity is not proven: ids are reused.
    param([Parameter(Mandatory)][int]$ProcessId)
    $res = Invoke-FmsFileDoJson -Operation 'query processes' -Arguments @('query', 'processes', '--pid', [string]$ProcessId)
    if ($res.Ok) { return @(Get-FmsFileDoField (Get-FmsFileDoField $res.Json 'data') 'processes' | Where-Object { $_ }).Count -gt 0 }
    return $null -ne (Get-Process -Id $ProcessId -ErrorAction SilentlyContinue)
}

function Get-FmsFileDoSystemInfo {
    [CmdletBinding()]
    param()
    $res = Invoke-FmsFileDoJson -Operation 'query system' -Arguments @('query', 'system')
    if ($res.Available) {
        if (-not $res.Ok -or -not $res.Json.data) {
            throw "filedo query system failed (exit $($res.ExitCode)): $($res.Friction)"
        }
        $d = $res.Json.data
        $procName = if ($d.PSObject.Properties['processorName']) { [string]$d.processorName } else { '' }
        $physCores = if ($d.PSObject.Properties['physicalCores']) { [int]$d.physicalCores } else { 0 }
        return [pscustomobject]@{
            ProcessorName          = $procName
            Architecture           = [string]$d.architecture
            LogicalProcessors      = [int]$d.logicalProcessors
            PhysicalCores          = $physCores
            OsVersion              = [string]$d.osVersion
            TotalPhysicalBytes     = [long]$d.totalPhysicalBytes
            AvailablePhysicalBytes = [long]$d.availablePhysicalBytes
            UptimeSeconds          = [long]$d.uptimeSeconds
        }
    }

    $cpu = Get-CimInstance Win32_Processor -ErrorAction SilentlyContinue | Select-Object -First 1
    $os = Get-CimInstance Win32_OperatingSystem -ErrorAction SilentlyContinue | Select-Object -First 1
    $totalBytes = if ($os -and $os.TotalVisibleMemorySize) { [long]$os.TotalVisibleMemorySize * 1024L } else { 0L }
    $availBytes = if ($os -and $os.FreePhysicalMemory) { [long]$os.FreePhysicalMemory * 1024L } else { 0L }
    $uptime = if ($os -and $os.LastBootUpTime) { [long]([datetime]::Now - [datetime]$os.LastBootUpTime).TotalSeconds } else { 0L }
    return [pscustomobject]@{
        ProcessorName          = if ($cpu) { [string]$cpu.Name } else { '' }
        Architecture           = [string]$env:PROCESSOR_ARCHITECTURE
        LogicalProcessors      = [Environment]::ProcessorCount
        PhysicalCores          = if ($cpu -and $cpu.NumberOfCores) { [int]$cpu.NumberOfCores } else { 0 }
        OsVersion              = [Environment]::OSVersion.Version.ToString()
        TotalPhysicalBytes     = $totalBytes
        AvailablePhysicalBytes = $availBytes
        UptimeSeconds          = $uptime
    }
}

function Split-FmsFileDoRootBatch([string[]]$Root) {
    # Windows limits a command line to 32767 characters; the program path and the switches need the rest.
    $batch = New-Object System.Collections.Generic.List[string]
    $length = 0
    foreach ($one in $Root) {
        if ($batch.Count -gt 0 -and $length + $one.Length + 3 -gt 24000) {
            , $batch.ToArray()
            $batch.Clear()
            $length = 0
        }
        $batch.Add($one)
        $length += $one.Length + 3
    }
    if ($batch.Count -gt 0) { , $batch.ToArray() }
}

function Get-FmsFileDoFilePath {
    <#
    .SYNOPSIS
        Full paths of the files under one or more folders, as text, hidden files included, in no promised order.
    .DESCRIPTION
        For a caller that needs only the names: building one object per file costs several times the listing itself.
        A file counts when its name matches one of -Filter. A folder whose name matches -ExcludeDir is not entered, and
        neither is a junction or a symlink. A missing root is an empty answer. The native walk answers when filedo is
        absent or its answer is refused or partial; the step record names the reason.
    #>
    [CmdletBinding()]
    [OutputType([string])]
    param(
        [Parameter(Mandatory)][AllowEmptyCollection()][string[]]$Path,
        [string[]]$Filter = @(),
        [string[]]$ExcludeDir = @(),
        [switch]$TopOnly
    )
    $roots = @($Path | Where-Object { $_ } | ForEach-Object { ConvertTo-FmsFileDoFullPath $_ } |
        Where-Object { [IO.Directory]::Exists($_) } | Sort-Object -Unique)
    if ($roots.Count -eq 0) { return }
    $names = @($Filter | Where-Object { $_ -and $_ -ne '*' })

    $cli = Resolve-FmsFileDoCli
    $reason = if ($null -eq $cli -or -not $cli.Ops.Contains('list')) { Get-FmsFileDoAbsenceReason $cli } else { '' }
    $found = New-Object System.Collections.Generic.List[string]
    if (-not $reason) {
        foreach ($batch in @(Split-FmsFileDoRootBatch $roots)) {
            $listArgs = @('list') + $batch + @('--type', 'file')
            if ($TopOnly) { $listArgs += '--depth', '1' }
            foreach ($name in $names) { $listArgs += '--name', $name }
            foreach ($name in $ExcludeDir) { $listArgs += '--exclude-dir', $name }
            $res = Invoke-FmsFileDoJson -Operation 'list' -Arguments $listArgs -SilentExitCodes @(1, 11)
            if (-not $res.Ok) { $reason = "exit-$($res.ExitCode)"; break }
            $data = Get-FmsFileDoField $res.Json 'data'
            $unreadable = Get-FmsFileDoField (Get-FmsFileDoField $res.Json 'numbers') 'unreadableEntries'
            if ($null -eq $data -or (Get-FmsFileDoField $data 'truncated') -or (Get-FmsFileDoField $data 'incomplete') -or $unreadable) { $reason = 'incomplete'; break }
            # With several roots each entry names its own, spelled as data.roots spells it.
            $prefixes = @{}
            if ($batch.Count -gt 1) {
                $rootRows = @(Get-FmsFileDoField $data 'roots' | Where-Object { $_ })
                if ($rootRows.Count -ne $batch.Count -or @($rootRows | Where-Object { $_.status -ne 'listed' }).Count) { $reason = 'incomplete'; break }
                for ($r = 0; $r -lt $batch.Count; $r++) { $prefixes[[string]$rootRows[$r].path] = $batch[$r].TrimEnd('\', '/') + '\' }
            }
            $single = $batch[0].TrimEnd('\', '/') + '\'
            foreach ($entry in @(Get-FmsFileDoField $data 'files')) {
                if ($null -eq $entry) { continue }
                $prefix = if ($batch.Count -gt 1) { $prefixes[[string]$entry.root] } else { $single }
                $found.Add($prefix + ([string]$entry.path).Replace('/', '\'))
            }
        }
    }

    if ($reason) {
        $clock = [System.Diagnostics.Stopwatch]::StartNew()
        $found.Clear()
        $todo = New-Object System.Collections.Generic.Stack[string]
        foreach ($root in $roots) { $todo.Push($root) }
        while ($todo.Count) {
            $folder = $todo.Pop()
            foreach ($file in [IO.Directory]::GetFiles($folder)) {
                $leaf = [IO.Path]::GetFileName($file)
                if ($names.Count -eq 0 -or @($names | Where-Object { $leaf -like $_ }).Count -gt 0) { $found.Add($file) }
            }
            if ($TopOnly) { continue }
            foreach ($sub in [IO.Directory]::GetDirectories($folder)) {
                $leaf = [IO.Path]::GetFileName($sub)
                if (@($ExcludeDir | Where-Object { $_ -and $leaf -like $_ }).Count -gt 0) { continue }
                if (([IO.File]::GetAttributes($sub) -band [IO.FileAttributes]::ReparsePoint) -ne 0) { continue }
                $todo.Push($sub)
            }
        }
        Write-FmsFileDoStepRecord -Operation 'list' -Way native -Milliseconds $clock.Elapsed.TotalMilliseconds -Reason $reason -Arguments $roots -Count $found.Count
    }
    elseif (Test-Path -LiteralPath 'function:Add-FmsGuardReadAhead') { Add-FmsGuardReadAhead -Path $found }
    return $found
}

function Get-FmsFileDoNativeOrder {
    # The order in which Get-ChildItem emits the same files. PowerShell 7 sorts the file names of a folder in the
    # current culture and enters the subfolders afterwards in the ordinal order of the file system; with -Include it
    # enters them first and in the culture's order. PowerShell 5.1 is ordinal throughout. filedo sorts whole paths.
    # -DirectoryPath names folder entries: a folder emits its matching subfolders ahead of its files.
    param([string[]]$RelativePath, [string[]]$DirectoryPath, [switch]$FoldersFirst)
    $culture = [StringComparer]::CurrentCultureIgnoreCase
    $ordinal = [StringComparer]::OrdinalIgnoreCase
    $fileOrder = if ($PSVersionTable.PSVersion.Major -ge 6) { $culture } else { $ordinal }
    $folderOrder = if ($FoldersFirst) { $culture } else { $ordinal }
    $files = @{}
    $dirs = @{}
    $children = @{ '' = New-Object System.Collections.Generic.List[string] }
    $entries = @(
        foreach ($rel in @($RelativePath)) { if ($rel) { , @($rel, $files) } }
        foreach ($rel in @($DirectoryPath)) { if ($rel) { , @($rel, $dirs) } }
    )
    foreach ($entry in $entries) {
        $rel, $bucket = $entry
        $cut = $rel.LastIndexOf('/')
        $folder = if ($cut -lt 0) { '' } else { $rel.Substring(0, $cut) }
        if (-not $files.ContainsKey($folder) -and -not $dirs.ContainsKey($folder)) {
            # Every folder on the way up is new or already listed by its parent.
            $at = $folder
            $below = ''
            while ($true) {
                $known = $children.ContainsKey($at)
                if (-not $known) { $children[$at] = New-Object System.Collections.Generic.List[string] }
                if ($below) { $children[$at].Add($below) }
                if ($known) { break }
                $below = $at
                $up = $at.LastIndexOf('/')
                $at = if ($up -lt 0) { '' } else { $at.Substring(0, $up) }
            }
        }
        if (-not $bucket.ContainsKey($folder)) { $bucket[$folder] = New-Object System.Collections.Generic.List[string] }
        $bucket[$folder].Add($rel)
    }
    $todo = New-Object System.Collections.Generic.Stack[object]
    $todo.Push(@('', (-not $FoldersFirst)))
    while ($todo.Count) {
        $folder, $filesNow = $todo.Pop()
        if ($filesNow -and $dirs.ContainsKey($folder)) {
            $dirs[$folder].Sort($fileOrder)
            $dirs[$folder]
        }
        if ($filesNow -and $files.ContainsKey($folder)) {
            $files[$folder].Sort($fileOrder)
            $files[$folder]
        }
        # A folder whose subfolders come first is met twice; the second time only its files are left.
        if ($FoldersFirst -and $filesNow) { continue }
        if ($FoldersFirst) { $todo.Push(@($folder, $true)) }
        $subfolders = $children[$folder]
        $subfolders.Sort($folderOrder)
        for ($i = $subfolders.Count - 1; $i -ge 0; $i--) { $todo.Push(@($subfolders[$i], (-not $FoldersFirst))) }
    }
}
function Get-FmsFileDoChildItem {
    <#
    .SYNOPSIS
        Get-ChildItem answered by `filedo list`: same parameters, same objects, same order.
    .DESCRIPTION
        The parameter names are those of Get-ChildItem, so a call moves by changing the command name alone, and a
        script copied away from this library can alias the name back to Get-ChildItem.
        The items are Get-Item objects of the paths filedo names, sorted the way the native walk emits them.
        Folder and mixed listings pass --links, so junctions and symlinks come back as entries the walk does not
        enter; that form reads the disk, not the index. Several roots go to filedo in one call.
        The native walk still answers where filedo would answer differently: wildcards in the path, -Exclude,
        -Include on folders, -File together with -Directory, a partial or refused answer. Each such call is recorded
        with its reason.
    #>
    [CmdletBinding()]
    param(
        [Parameter(Position = 0)][string[]]$Path,
        [string[]]$LiteralPath,
        [Parameter(Position = 1)][string]$Filter,
        [string[]]$Include,
        [string[]]$Exclude,
        [switch]$Recurse,
        [int]$Depth,
        [switch]$File,
        [switch]$Directory,
        [switch]$Force
    )
    $clock = [System.Diagnostics.Stopwatch]::StartNew()
    $roots = @(
        if ($PSBoundParameters.ContainsKey('LiteralPath')) { $LiteralPath }
        elseif ($PSBoundParameters.ContainsKey('Path')) { $Path }
        else { (Get-Location -PSProvider FileSystem).ProviderPath }
    )
    $limited = $PSBoundParameters.ContainsKey('Depth')
    $deep = $Recurse -or $limited
    $names = @(@($Filter) + @($Include) | Where-Object { $_ -and $_ -ne '*' -and $_ -ne '*.*' })

    $reason = ''
    $type = if ($Directory) { 'dir' } elseif ($File) { 'file' } else { 'all' }
    if ($File -and $Directory) { $reason = 'file-and-directory' }
    elseif ($Include -and $type -ne 'file') { $reason = 'include-form' }
    elseif ($Exclude) { $reason = 'exclude' }
    elseif ($Filter -and $Include) { $reason = 'filter-and-include' }
    elseif ($Include -and (-not $deep -or $PSVersionTable.PSVersion.Major -lt 6)) { $reason = 'include-form' }
    elseif (@($names | Where-Object { $_ -match '[\[\]?/\\]' }).Count -gt 0) { $reason = 'name-pattern' }
    elseif (-not $PSBoundParameters.ContainsKey('LiteralPath') -and @($roots | Where-Object { $_ -match '[*?\[\]]' }).Count -gt 0) { $reason = 'path-wildcard' }

    $full = @()
    if (-not $reason) {
        $full = @(foreach ($r in $roots) { if ($r) { ConvertTo-FmsFileDoFullPath $r } })
        if ($full.Count -eq 0 -or @($full | Where-Object { -not [IO.Directory]::Exists($_) }).Count -gt 0) { $reason = 'not-a-folder' }
    }
    # One path that is a file or is not there is what `exists` answers: the native call lists a file as itself, and
    # says nothing about a missing path when asked to stay silent. A hidden file and a name filter go to the walk.
    if ($reason -eq 'not-a-folder' -and $full.Count -eq 1) {
        $probe = Invoke-FmsFileDoJson -Operation 'exists' -Arguments @('exists', $full[0])
        if ($probe.Ok) {
            $kind = [string](Get-FmsFileDoField @(Get-FmsFileDoField (Get-FmsFileDoField $probe.Json 'data') 'paths')[0] 'kind')
            if ($kind -eq 'none' -and $ErrorActionPreference -in 'SilentlyContinue', 'Ignore') { return }
            if ($kind -eq 'file' -and -not ($Filter -or $Include -or $Exclude -or $Directory)) {
                $item = Get-Item -LiteralPath $full[0] -Force
                if ($Force -or ($item.Attributes -band [IO.FileAttributes]::Hidden) -eq 0) { return $item }
            }
        }
    }
    if (-not $reason) {
        $cli = Resolve-FmsFileDoCli
        if ($null -eq $cli -or -not $cli.Ops.Contains('list')) { $reason = Get-FmsFileDoAbsenceReason $cli }
    }

    $answers = New-Object System.Collections.Generic.List[object]
    if (-not $reason) {
        # One call names many roots; a root named twice would merge into one group, so it keeps one call per root.
        $distinct = [System.Collections.Generic.HashSet[string]]::new([string[]]$full, [StringComparer]::OrdinalIgnoreCase)
        $batches = @(if ($full.Count -gt 1 -and $distinct.Count -eq $full.Count) { Split-FmsFileDoRootBatch $full } else { foreach ($r in $full) { , @($r) } })
        foreach ($batch in $batches) {
            $listArgs = New-Object System.Collections.Generic.List[string]
            $listArgs.Add('list')
            $listArgs.AddRange([string[]]$batch)
            $listArgs.AddRange([string[]]@('--type', $type))
            if ($type -ne 'file') { $listArgs.Add('--links') }
            foreach ($n in $names) { $listArgs.AddRange([string[]]@('--name', $n)) }
            if ($limited) { $listArgs.AddRange([string[]]@('--depth', [string]($Depth + 1))) }
            elseif (-not $deep) { $listArgs.AddRange([string[]]@('--depth', '1')) }
            $res = Invoke-FmsFileDoJson -Operation 'list' -Arguments $listArgs.ToArray() -SilentExitCodes @(1, 11)
            if (-not $res.Ok) { $reason = "exit-$($res.ExitCode)"; break }
            $data = Get-FmsFileDoField $res.Json 'data'
            $unreadable = Get-FmsFileDoField (Get-FmsFileDoField $res.Json 'numbers') 'unreadableEntries'
            if ($null -eq $data -or (Get-FmsFileDoField $data 'truncated') -or (Get-FmsFileDoField $data 'incomplete') -or $unreadable) { $reason = 'incomplete'; break }
            # With -Include the native walk enters junctions, which filedo never does.
            if ($Include -and (Get-FmsFileDoField (Get-FmsFileDoField $res.Json 'numbers') 'skippedLinks')) { $reason = 'include-links'; break }
            # A file listing answers in `files`, folder and mixed listings in `entries`.
            $field = if ($type -eq 'file') { 'files' } else { 'entries' }
            $entries = @(Get-FmsFileDoField $data $field | Where-Object { $_ })
            # With several roots each entry names its own, spelled as data.roots spells it.
            $rootRows = @(Get-FmsFileDoField $data 'roots' | Where-Object { $_ })
            if ($batch.Count -gt 1 -and ($rootRows.Count -ne $batch.Count -or @($rootRows | Where-Object { $_.status -ne 'listed' }).Count)) { $reason = 'incomplete'; break }
            for ($r = 0; $r -lt $batch.Count; $r++) {
                $mine = if ($batch.Count -eq 1) { $entries } else { @($entries | Where-Object { $_.root -eq $rootRows[$r].path }) }
                $prefix = $batch[$r].TrimEnd('\', '/') + '\'
                $fileRel = New-Object System.Collections.Generic.List[string]
                $dirRel = New-Object System.Collections.Generic.List[string]
                foreach ($entry in $mine) {
                    if (Get-FmsFileDoField $entry 'isDir') { $dirRel.Add($entry.path) } else { $fileRel.Add($entry.path) }
                }
                $ordered = Get-FmsFileDoNativeOrder $fileRel.ToArray() -DirectoryPath $dirRel.ToArray() -FoldersFirst:([bool]$Include)
                $paths = [string[]]@(foreach ($rel in @($ordered)) { $prefix + $rel.Replace('/', '\') })
                [void]$answers.Add([pscustomobject]@{ Prefix = $prefix; Paths = $paths })
            }
        }
    }

    if ($reason) {
        $native = @{}
        foreach ($k in 'Path', 'LiteralPath', 'Filter', 'Include', 'Exclude', 'Recurse', 'Depth', 'File', 'Directory', 'Force') {
            if ($PSBoundParameters.ContainsKey($k)) { $native[$k] = $PSBoundParameters[$k] }
        }
        $clock.Restart()
        Get-ChildItem @native
        Write-FmsFileDoStepRecord -Operation 'list' -Way native -Milliseconds $clock.Elapsed.TotalMilliseconds -Reason $reason -Arguments $roots
        return
    }

    # filedo names hidden entries without saying so; without -Force the native walk neither lists them nor enters a
    # hidden folder.
    $hiddenFolders = @{}
    $hint = $type -eq 'file' -and (Test-Path -LiteralPath 'function:Add-FmsGuardReadAhead')
    foreach ($answer in $answers) {
        if ($answer.Paths.Count -eq 0) { continue }
        if ($hint) { Add-FmsGuardReadAhead -Path $answer.Paths }
        # The provider call builds the objects Get-Item builds, faster on thousands of paths, but throws on the first
        # missing one; the silent Get-Item drops an entry deleted since the listing.
        $items = try { $ExecutionContext.InvokeProvider.Item.Get($answer.Paths, $true, $true) }
        catch { Get-Item -LiteralPath $answer.Paths -Force -ErrorAction SilentlyContinue }
        foreach ($item in @($items)) {
            if (-not $Force) {
                if (($item.Attributes -band [IO.FileAttributes]::Hidden) -ne 0) { continue }
                $folder = [IO.Path]::GetDirectoryName($item.FullName)
                if (-not $hiddenFolders.ContainsKey($folder)) {
                    # One verdict per folder, its parents included: walking up again for every file cost more than
                    # the listing.
                    $chain = New-Object System.Collections.Generic.Stack[string]
                    $at = $folder
                    while ($at.Length -ge $answer.Prefix.Length -and -not $hiddenFolders.ContainsKey($at)) {
                        $chain.Push($at)
                        $at = [IO.Path]::GetDirectoryName($at)
                    }
                    $hidden = $at.Length -ge $answer.Prefix.Length -and $hiddenFolders[$at]
                    $hiddenFolders[$folder] = $hidden
                    while ($chain.Count) {
                        $at = $chain.Pop()
                        $hidden = $hidden -or ([IO.File]::GetAttributes($at) -band [IO.FileAttributes]::Hidden) -ne 0
                        $hiddenFolders[$at] = $hidden
                    }
                }
                if ($hiddenFolders[$folder]) { continue }
            }
            $item
        }
    }
}

function Get-FmsFileDoChildDirs {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Path,
        [int]$Depth = 1
    )
    $full = ConvertTo-FmsFileDoFullPath $Path
    if (-not (Test-Path -LiteralPath $full -PathType Container)) {
        return @()
    }
    $res = Invoke-FmsFileDoJson -Operation 'list' -Arguments @('list', $full, '--dirs', '--depth', [string]$Depth) -AllowExitCodes @(0, 10) -SilentExitCodes @(10)
    if ($res.Available -and $res.Ok -and $res.Json.data) {
        $out = New-Object System.Collections.Generic.List[object]
        foreach ($e in @($res.Json.data.entries)) {
            if ($null -eq $e) { continue }
            $rel = ([string]$e.path) -replace '\\', '/'
            $abs = [IO.Path]::GetFullPath((Join-Path $full ($rel -replace '/', '\')))
            [void]$out.Add([pscustomobject]@{
                Path     = $rel
                Name     = [string]$e.name
                FullName = $abs
            })
        }
        return $out.ToArray()
    }

    $out = New-Object System.Collections.Generic.List[object]
    $basePrefix = $full.TrimEnd('\', '/') + '\'
    $gciParams = @{ LiteralPath = $full; Directory = $true }
    if ($Depth -gt 1) { $gciParams['Recurse'] = $true; $gciParams['Depth'] = ($Depth - 1) }
    foreach ($d in @(Get-ChildItem @gciParams)) {
        $rel = if ($d.FullName.StartsWith($basePrefix, [System.StringComparison]::OrdinalIgnoreCase)) {
            $d.FullName.Substring($basePrefix.Length) -replace '\\', '/'
        } else {
            $d.Name
        }
        [void]$out.Add([pscustomobject]@{
            Path     = $rel
            Name     = $d.Name
            FullName = $d.FullName
        })
    }
    return $out.ToArray()
}

function Wait-FmsFileDoPid {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][int]$ProcessId,
        [string]$Timeout = '10s'
    )
    $res = Invoke-FmsFileDoJson -Operation 'wait' -Arguments @('wait', '--pid', [string]$ProcessId, '--allow-missing', '--timeout', $Timeout) -AllowExitCodes @(0, 2, 10, 11) -SilentExitCodes @(10)
    if ($res.Available -and $res.ExitCode -eq 10) {
        $res = Invoke-FmsFileDoJson -Operation 'wait' -Arguments @('wait', '--pid', [string]$ProcessId, '--timeout', $Timeout) -AllowExitCodes @(0, 2, 11)
    }
    if ($res.Available) {
        return ($res.ExitCode -eq 0 -or $res.ExitCode -eq 11)
    }
    try {
        $p = Get-Process -Id $ProcessId -ErrorAction SilentlyContinue
        if (-not $p) { return $true }
        $ms = 10000
        if ($Timeout -match '^(\d+)s$') { $ms = [int]$Matches[1] * 1000 }
        elseif ($Timeout -match '^(\d+)ms$') { $ms = [int]$Matches[1] }
        return $p.WaitForExit($ms)
    } catch {
        return $true
    }
}

function Wait-FmsFileDoPath {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Path,
        [Parameter(Mandatory)][ValidateSet('exists', 'absent', 'stable', 'unlocked')][string]$Condition,
        [string]$Timeout = '10s'
    )
    $full = ConvertTo-FmsFileDoFullPath $Path
    $res = Invoke-FmsFileDoJson -Operation 'wait' -Arguments @('wait', $full, "--$Condition", '--timeout', $Timeout) -AllowExitCodes @(0, 2)
    if ($res.Available) {
        return ($res.ExitCode -eq 0)
    }
    $ms = 10000
    if ($Timeout -match '^(\d+)s$') { $ms = [int]$Matches[1] * 1000 }
    elseif ($Timeout -match '^(\d+)ms$') { $ms = [int]$Matches[1] }
    $deadline = [datetime]::UtcNow.AddMilliseconds($ms)
    while ([datetime]::UtcNow -lt $deadline) {
        $exists = Test-Path -LiteralPath $full
        if ($Condition -eq 'exists' -and $exists) { return $true }
        if ($Condition -eq 'absent' -and -not $exists) { return $true }
        if (($Condition -eq 'stable' -or $Condition -eq 'unlocked') -and $exists) { return $true }
        Start-Sleep -Milliseconds 100
    }
    return $false
}

function Get-FmsFileDoTextInfo {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Path,
        [switch]$OnlyMixed,
        [switch]$OnlyIssues
    )
    $full = ConvertTo-FmsFileDoFullPath $Path
    $argsList = New-Object System.Collections.Generic.List[string]
    [void]$argsList.Add('text-info')
    [void]$argsList.Add($full)
    if ($OnlyMixed) { [void]$argsList.Add('--only-mixed') }
    if ($OnlyIssues) { [void]$argsList.Add('--only-issues') }
    $res = Invoke-FmsFileDoJson -Operation 'text-info' -Arguments $argsList.ToArray() -AllowExitCodes @(0)
    if ($res.Available) {
        if (-not $res.Ok) {
            throw "filedo text-info failed for '$Path' (exit $($res.ExitCode)): $($res.Friction)"
        }
        return $res.Json.data
    }

    $items = New-Object System.Collections.Generic.List[object]
    $targets = if (Test-Path -LiteralPath $full -PathType Container) {
        @(Get-ChildItem -LiteralPath $full -Recurse -File)
    } elseif (Test-Path -LiteralPath $full -PathType Leaf) {
        @(Get-Item -LiteralPath $full)
    } else {
        @()
    }
    foreach ($f in $targets) {
        $raw = [IO.File]::ReadAllText($f.FullName)
        $hasCrLf = $raw.Contains("`r`n")
        $hasBareLf = ($raw -replace "`r`n", '').Contains("`n")
        $mixed = ($hasCrLf -and $hasBareLf)
        $eol = if ($mixed) { 'mixed' } elseif ($hasCrLf) { 'crlf' } elseif ($hasBareLf) { 'lf' } else { 'none' }
        if ($OnlyMixed -and -not $mixed) { continue }
        [void]$items.Add([pscustomobject]@{
            path     = $f.FullName
            lineEnd  = $eol
            mixedEol = $mixed
        })
    }
    return [pscustomobject]@{ files = $items.ToArray() }
}

function Invoke-FmsFileDoReplaceText {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string[]]$Path,
        [Parameter(Mandatory)][string]$OldFile,
        [Parameter(Mandatory)][string]$NewFile,
        [string]$Expect = '',
        [switch]$DryRun
    )
    $oldFull = ConvertTo-FmsFileDoFullPath $OldFile
    $newFull = ConvertTo-FmsFileDoFullPath $NewFile

    if (Test-FmsFileDoCliOperation 'replace-text') {
        $argsList = New-Object System.Collections.Generic.List[string]
        [void]$argsList.Add('replace-text')
        foreach ($p in $Path) {
            [void]$argsList.Add((ConvertTo-FmsFileDoFullPath $p))
        }
        [void]$argsList.Add('--old-file')
        [void]$argsList.Add($oldFull)
        [void]$argsList.Add('--new-file')
        [void]$argsList.Add($newFull)
        if (-not [string]::IsNullOrWhiteSpace($Expect)) {
            [void]$argsList.Add('--expect')
            [void]$argsList.Add($Expect)
        }
        if ($DryRun) { [void]$argsList.Add('--dry-run') }
        $res = Invoke-FmsFileDoJson -Operation 'replace-text' -Arguments $argsList.ToArray() -AllowExitCodes @(0)
        if (-not $res.Ok) {
            throw "filedo replace-text failed (exit $($res.ExitCode)): $($res.Friction)"
        }
        return $res.Json.data
    }

    $oldText = [IO.File]::ReadAllText($oldFull)
    $newText = [IO.File]::ReadAllText($newFull)
    $total = 0
    foreach ($p in $Path) {
        $full = ConvertTo-FmsFileDoFullPath $p
        $raw = [IO.File]::ReadAllText($full)
        $idx = 0
        $count = 0
        while (($idx = $raw.IndexOf($oldText, $idx, [System.StringComparison]::Ordinal)) -ge 0) {
            $count++
            $idx += $oldText.Length
        }
        if ($Expect -and $Expect -ne 'all') {
            $want = [int]$Expect
            if ($count -ne $want) {
                throw "replace-text expected $want match(es) in '$p', found $count"
            }
        } elseif ($count -eq 0) {
            throw "replace-text found 0 matches in '$p'"
        }
        $total += $count
        if (-not $DryRun) {
            $updated = $raw.Replace($oldText, $newText)
            [IO.File]::WriteAllText($full, $updated, [Text.UTF8Encoding]::new($false))
        }
    }
    return [pscustomobject]@{ replacements = $total; dryRun = [bool]$DryRun }
}

# The second-wave steps live beside this file (size limit). A copy of the library alone goes without them.
$fmsFileDoSteps = Join-Path $PSScriptRoot 'filedo-cli-steps.ps1'
if ([IO.File]::Exists($fmsFileDoSteps)) { . $fmsFileDoSteps }
$fmsFileDoRun = Join-Path $PSScriptRoot 'filedo-run.ps1'
if ([IO.File]::Exists($fmsFileDoRun)) { . $fmsFileDoRun }
