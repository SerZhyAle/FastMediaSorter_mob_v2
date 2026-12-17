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

    Exit codes:
      Dot-sourced library; does not call exit. Functions return values or throw on hard errors.

.EXAMPLE
    . (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')
    $sha = Get-FileDoSha256 -Path 'README.md'

.EXAMPLE
    $map = Get-FileDoDirSha256Map -Path 'play/listings' -Upper
#>

if (-not (Get-Variable -Name 'FileDoCliProbed' -Scope Script -ErrorAction SilentlyContinue)) {
    $script:FileDoCliProbed = $false
}
if (-not (Get-Variable -Name 'FileDoCliCache' -Scope Script -ErrorAction SilentlyContinue)) {
    $script:FileDoCliCache = $null
}

function Reset-FileDoCliCache {
    $script:FileDoCliCache = $null
    $script:FileDoCliProbed = $false
}

function Write-FileDoFrictionRecord {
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

function Get-FileDoFrictionFixHint {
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

function Invoke-FileDoExe {
    # FileDO writes UTF-8, while PowerShell decodes a native program with the console encoding: an OEM console
    # (cp866) would damage every non-ASCII path in the answer.
    param(
        [Parameter(Mandatory)][string]$Exe,
        [Parameter(Mandatory)][string[]]$Arguments
    )
    $saved = $null
    try {
        $saved = [Console]::OutputEncoding
        [Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false)
    } catch {
        $saved = $null
    }
    try {
        & $Exe @Arguments 2>&1
    } finally {
        if ($null -ne $saved) {
            try { [Console]::OutputEncoding = $saved } catch { }
        }
    }
}

function Resolve-FileDoCli {
    if ($env:FILEDO_CLI_DISABLE -eq '1') {
        return $null
    }
    if ($script:FileDoCliProbed) {
        return $script:FileDoCliCache
    }
    $script:FileDoCliProbed = $true

    $candidates = New-Object System.Collections.Generic.List[string]
    if (-not [string]::IsNullOrWhiteSpace($env:FILEDO_CLI_EXE)) {
        [void]$candidates.Add($env:FILEDO_CLI_EXE)
    }
    # On Windows a PATH entry may hold an extensionless 'filedo' (a Git Bash shim in ~/bin). PowerShell
    # resolves it first and calling it opens the "Select an app" dialog, which blocks the caller.
    $cmd = Get-Command filedo -CommandType Application -All -ErrorAction SilentlyContinue |
        Where-Object { $env:OS -ne 'Windows_NT' -or [IO.Path]::GetExtension($_.Source) } |
        Select-Object -First 1
    if ($cmd -and $cmd.Source) {
        [void]$candidates.Add($cmd.Source)
    }
    if (-not [string]::IsNullOrWhiteSpace($env:SZA_DELIVERY_ROOT)) {
        [void]$candidates.Add((Join-Path $env:SZA_DELIVERY_ROOT 'filedo.exe'))
    }
    # The delivery folder that holds filedo.exe is a machine path, and project-paths.ps1 is the one
    # file allowed to name it (S2326). That file requires PowerShell 7, so a Windows PowerShell 5.1
    # caller skips this candidate and relies on PATH, FILEDO_CLI_EXE or SZA_DELIVERY_ROOT.
    $commanderSink = $null
    $sinkUnusable = $true
    if (Get-Command Get-ArtifactSink -CommandType Function -ErrorAction SilentlyContinue) {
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
        if (Test-Path -LiteralPath $projectPaths -PathType Leaf) {
            try {
                $commanderSink = & { . $projectPaths; Get-ArtifactSink -Kind Commander -Quiet }
            } catch {
                $commanderSink = $null
            }
        }
    }
    if ($commanderSink) {
        [void]$candidates.Add((Join-Path $commanderSink 'filedo.exe'))
    }

    $exe = $null
    foreach ($c in $candidates) {
        if ($c -and (Test-Path -LiteralPath $c -PathType Leaf)) {
            $exe = $c
            break
        }
    }
    if (-not $exe) {
        $script:FileDoCliCache = $null
        return $null
    }

    $ops = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)
    $noHistOps = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)
    try {
        $raw = Invoke-FileDoExe -Exe $exe -Arguments @('commands', '--json')
        $code = $LASTEXITCODE
        $text = ($raw | Out-String).Trim()
        if ($code -ne 0 -or -not $text) {
            $friction = "friction on 'commands --json': exit=$code"
            $hint = "Ensure 'filedo commands --json' returns exit 0 and valid JSON."
            Write-Warning "[filedo-cli] $friction | fix: $hint"
            Write-FileDoFrictionRecord -Operation 'commands' -Arguments @('commands', '--json') -ExitCode $code -Friction $friction -FixHint $hint -RawTail $text
            $script:FileDoCliCache = $null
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
        Write-Warning "[filedo-cli] $friction | fix: $hint"
        Write-FileDoFrictionRecord -Operation 'commands' -Arguments @('commands', '--json') -ExitCode -1 -Friction $friction -FixHint $hint -RawTail $_.Exception.Message
        $script:FileDoCliCache = $null
        return $null
    }

    $script:FileDoCliCache = @{
        Exe       = $exe
        Ops       = $ops
        NoHistOps = $noHistOps
    }
    return $script:FileDoCliCache
}

function Test-FileDoCliOperation {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Name
    )
    $cli = Resolve-FileDoCli
    if ($null -eq $cli) { return $false }
    return $cli.Ops.Contains($Name)
}

function Invoke-FileDoJson {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Operation,
        [Parameter(Mandatory)][string[]]$Arguments,
        [int[]]$AllowExitCodes = @(0),
        [int[]]$SilentExitCodes = @()
    )
    $cli = Resolve-FileDoCli
    if ($null -eq $cli -or -not $cli.Ops.Contains($Operation)) {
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

    $rawLines = @(Invoke-FileDoExe -Exe $cli.Exe -Arguments $argv.ToArray())
    $exitCode = $LASTEXITCODE
    $rawText = ($rawLines | ForEach-Object { [string]$_ }) -join "`n"
    $lastLine = @($rawLines | ForEach-Object { ([string]$_).Trim() } | Where-Object { $_ }) | Select-Object -Last 1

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
        $fixHint = Get-FileDoFrictionFixHint -Operation $Operation -ExitCode $exitCode -FrictionText $friction -RawText $rawText
        Write-Warning "[filedo-cli] $friction | fix: $fixHint"
        Write-FileDoFrictionRecord -Operation $Operation -Arguments $argv.ToArray() -ExitCode $exitCode -Friction $friction -FixHint $fixHint -RawTail $rawText
    }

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

function ConvertTo-FileDoFullPath([string]$Path) {
    if ([IO.Path]::IsPathRooted($Path)) {
        return [IO.Path]::GetFullPath($Path)
    }
    return [IO.Path]::GetFullPath((Join-Path (Get-Location).Path $Path))
}

function Get-FileDoHash {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Path,
        [ValidateSet('SHA256', 'SHA1', 'MD5')][string]$Algorithm = 'SHA256',
        [switch]$Upper
    )
    $full = ConvertTo-FileDoFullPath $Path
    $argsList = New-Object System.Collections.Generic.List[string]
    [void]$argsList.Add('hash')
    [void]$argsList.Add($full)
    if ($Algorithm -ne 'SHA256') {
        [void]$argsList.Add('--algo')
        [void]$argsList.Add($Algorithm.ToLowerInvariant())
    }
    $res = Invoke-FileDoJson -Operation 'hash' -Arguments $argsList.ToArray()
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

function Get-FileDoSha256 {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Path,
        [switch]$Upper
    )
    return Get-FileDoHash -Path $Path -Algorithm SHA256 -Upper:$Upper
}

function Get-FileDoDirSha256Map {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Path,
        [switch]$Upper
    )
    $full = ConvertTo-FileDoFullPath $Path
    $map = @{}
    if (-not (Test-Path -LiteralPath $full -PathType Container)) {
        return $map
    }
    $res = Invoke-FileDoJson -Operation 'hash' -Arguments @('hash', $full)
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

function Copy-FileDoItem {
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
    $srcFull = ConvertTo-FileDoFullPath $Source
    $dstFull = ConvertTo-FileDoFullPath $Destination

    if (Test-FileDoCliOperation 'copy') {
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
        $res = Invoke-FileDoJson -Operation 'copy' -Arguments $argsList.ToArray() -AllowExitCodes $allow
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

function Move-FileDoItem {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Source,
        [Parameter(Mandatory)][string]$Destination,
        [switch]$Replace,
        [switch]$Permanent,
        [switch]$NoUndo
    )
    $srcFull = ConvertTo-FileDoFullPath $Source
    $dstFull = ConvertTo-FileDoFullPath $Destination

    $dstParent = if (Test-Path -LiteralPath $dstFull -PathType Container) { $dstFull } else { Split-Path -Parent $dstFull }
    if ($dstParent -and -not (Test-Path -LiteralPath $dstParent -PathType Container)) {
        [void][IO.Directory]::CreateDirectory($dstParent)
    }

    if (Test-FileDoCliOperation 'move') {
        $argsList = New-Object System.Collections.Generic.List[string]
        [void]$argsList.Add('move')
        [void]$argsList.Add($srcFull)
        [void]$argsList.Add($dstFull)
        [void]$argsList.Add('--yes')
        if ($Replace) { [void]$argsList.Add('--replace') }
        if ($Permanent) { [void]$argsList.Add('--permanent') }
        if ($NoUndo) { [void]$argsList.Add('--no-undo') }
        $res = Invoke-FileDoJson -Operation 'move' -Arguments $argsList.ToArray() -AllowExitCodes @(0)
        if (-not $res.Ok) {
            throw "filedo move failed '$Source' -> '$Destination' (exit $($res.ExitCode)): $($res.Friction)"
        }
        return
    }

    Move-Item -LiteralPath $srcFull -Destination $dstFull -Force:$Replace
}

function Remove-FileDoItem {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Path,
        [switch]$Permanent,
        [switch]$IgnoreErrors
    )
    $full = ConvertTo-FileDoFullPath $Path
    if (-not (Test-Path -LiteralPath $full)) {
        return
    }

    if (Test-FileDoCliOperation 'delete') {
        $argsList = New-Object System.Collections.Generic.List[string]
        [void]$argsList.Add('delete')
        [void]$argsList.Add($full)
        [void]$argsList.Add('--yes')
        if ($Permanent) { [void]$argsList.Add('--permanent') }
        $res = Invoke-FileDoJson -Operation 'delete' -Arguments $argsList.ToArray() -AllowExitCodes @(0, 11)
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

function Compare-FileDoDirs {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Left,
        [Parameter(Mandatory)][string]$Right
    )
    $leftFull = ConvertTo-FileDoFullPath $Left
    $rightFull = ConvertTo-FileDoFullPath $Right
    $res = Invoke-FileDoJson -Operation 'compare' -Arguments @('compare', $leftFull, $rightFull, '--strict', '--by-hash') -AllowExitCodes @(0, 1)
    if ($res.Available) {
        if (-not $res.Ok) {
            throw "filedo compare failed '$Left' vs '$Right' (exit $($res.ExitCode)): $($res.Friction)"
        }
        return ($res.ExitCode -eq 0)
    }

    $leftMap = Get-FileDoDirSha256Map -Path $leftFull
    $rightMap = Get-FileDoDirSha256Map -Path $rightFull
    $leftRel = @($leftMap.Keys | Where-Object { -not [IO.Path]::IsPathRooted($_) } | Sort-Object)
    $rightRel = @($rightMap.Keys | Where-Object { -not [IO.Path]::IsPathRooted($_) } | Sort-Object)
    if ($leftRel.Count -ne $rightRel.Count) { return $false }
    for ($i = 0; $i -lt $leftRel.Count; $i++) {
        if ($leftRel[$i] -cne $rightRel[$i]) { return $false }
        if ($leftMap[$leftRel[$i]] -cne $rightMap[$rightRel[$i]]) { return $false }
    }
    return $true
}

function Get-FileDoProcessCount {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Name
    )
    $exeName = if ($Name.EndsWith('.exe', [System.StringComparison]::OrdinalIgnoreCase)) { $Name } else { "$Name.exe" }
    $res = Invoke-FileDoJson -Operation 'query processes' -Arguments @('query', 'processes', '--name', $exeName)
    if ($res.Available -and $res.Ok -and $res.Json.data) {
        return @($res.Json.data.processes).Count
    }
    $short = [IO.Path]::GetFileNameWithoutExtension($Name)
    return @(Get-Process -Name $short -ErrorAction SilentlyContinue).Count
}

function Test-FileDoProcessRunning {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Name
    )
    return ((Get-FileDoProcessCount -Name $Name) -gt 0)
}

function New-FileDoZip {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Source,
        [Parameter(Mandatory)][string]$Destination,
        [ValidateRange(0, 9)][int]$Level = 6,
        [switch]$IncludeRoot
    )
    $srcFull = ConvertTo-FileDoFullPath $Source
    $dstFull = ConvertTo-FileDoFullPath $Destination
    $dstParent = Split-Path -Parent $dstFull
    if ($dstParent -and -not (Test-Path -LiteralPath $dstParent -PathType Container)) {
        [void][IO.Directory]::CreateDirectory($dstParent)
    }
    if (Test-Path -LiteralPath $dstFull) {
        Remove-FileDoItem -Path $dstFull -Permanent
    }

    if ((Test-Path -LiteralPath $srcFull -PathType Container) -and (Test-FileDoCliOperation 'backup')) {
        $argsList = New-Object System.Collections.Generic.List[string]
        [void]$argsList.Add('backup')
        [void]$argsList.Add($srcFull)
        [void]$argsList.Add('to')
        [void]$argsList.Add($dstFull)
        [void]$argsList.Add('level')
        [void]$argsList.Add([string]$Level)
        if ($IncludeRoot) { [void]$argsList.Add('--include-root') }
        [void]$argsList.Add('y')
        $res = Invoke-FileDoJson -Operation 'backup' -Arguments $argsList.ToArray() -AllowExitCodes @(0, 10) -SilentExitCodes @(10)
        if ($res.Ok -and (Test-Path -LiteralPath $dstFull -PathType Leaf)) {
            return
        }
        if ($res.ExitCode -ne 10) {
            throw "filedo backup failed '$Source' -> '$Destination' (exit $($res.ExitCode)): $($res.Friction)"
        }
    }

    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $compression = if ($Level -eq 0) {
        [System.IO.Compression.CompressionLevel]::NoCompression
    } elseif ($Level -le 3) {
        [System.IO.Compression.CompressionLevel]::Fastest
    } else {
        [System.IO.Compression.CompressionLevel]::Optimal
    }
    [System.IO.Compression.ZipFile]::CreateFromDirectory($srcFull, $dstFull, $compression, [bool]$IncludeRoot)
}

function Expand-FileDoZip {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Archive,
        [Parameter(Mandatory)][string]$Destination,
        [switch]$Force
    )
    $arcFull = ConvertTo-FileDoFullPath $Archive
    $dstFull = ConvertTo-FileDoFullPath $Destination
    if (Test-FileDoCliOperation 'restore') {
        $dstExists = Test-Path -LiteralPath $dstFull
        if ($dstExists -and $Force) {
            Remove-FileDoItem -Path $dstFull -Permanent
            $dstExists = $false
        }
        $dstParent = Split-Path -Parent $dstFull
        if ($dstParent -and -not (Test-Path -LiteralPath $dstParent -PathType Container)) {
            [void][IO.Directory]::CreateDirectory($dstParent)
        }
        if ($dstExists) {
            $res = Invoke-FileDoJson -Operation 'restore' -Arguments @('restore', $arcFull, 'to', $dstFull, 'into-existing', 'y') -AllowExitCodes @(0, 10) -SilentExitCodes @(10)
            if ($res.Ok) {
                return
            }
            if ($res.ExitCode -eq 10) {
                Add-Type -AssemblyName System.IO.Compression.FileSystem
                [System.IO.Compression.ZipFile]::ExtractToDirectory($arcFull, $dstFull, $false)
                return
            }
            throw "filedo restore failed '$Archive' -> '$Destination' (exit $($res.ExitCode)): $($res.Friction)"
        }
        $res = Invoke-FileDoJson -Operation 'restore' -Arguments @('restore', $arcFull, 'to', $dstFull, 'y')
        if ($res.Ok) {
            return
        }
        throw "filedo restore failed '$Archive' -> '$Destination' (exit $($res.ExitCode)): $($res.Friction)"
    }

    if ($Force -and (Test-Path -LiteralPath $dstFull)) {
        Remove-FileDoItem -Path $dstFull -Permanent
    }
    if (-not (Test-Path -LiteralPath $dstFull -PathType Container)) {
        [void][IO.Directory]::CreateDirectory($dstFull)
    }
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    [System.IO.Compression.ZipFile]::ExtractToDirectory($arcFull, $dstFull, [bool]$Force)
}

function Get-FileDoZipEntries {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Archive
    )
    $arcFull = ConvertTo-FileDoFullPath $Archive
    $res = Invoke-FileDoJson -Operation 'archive list' -Arguments @('archive', 'list', $arcFull)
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

function Expand-FileDoZipEntry {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Archive,
        [Parameter(Mandatory)][string]$Entry,
        [Parameter(Mandatory)][string]$Destination,
        [switch]$Replace
    )
    $arcFull = ConvertTo-FileDoFullPath $Archive
    $dstFull = ConvertTo-FileDoFullPath $Destination
    $dstParent = Split-Path -Parent $dstFull
    if ($dstParent -and -not (Test-Path -LiteralPath $dstParent -PathType Container)) {
        [void][IO.Directory]::CreateDirectory($dstParent)
    }

    if (Test-FileDoCliOperation 'archive extract') {
        $entries = @(Get-FileDoZipEntries -Archive $arcFull)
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
        $res = Invoke-FileDoJson -Operation 'archive extract' -Arguments $argsList.ToArray()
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

function Add-FileDoZipEntry {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Archive,
        [Parameter(Mandatory)][string]$Source,
        [string]$NameInArchive = '',
        [switch]$Replace
    )
    $arcFull = ConvertTo-FileDoFullPath $Archive
    $srcFull = ConvertTo-FileDoFullPath $Source
    $arcParent = Split-Path -Parent $arcFull
    if ($arcParent -and -not (Test-Path -LiteralPath $arcParent -PathType Container)) {
        [void][IO.Directory]::CreateDirectory($arcParent)
    }
    $entryName = if ([string]::IsNullOrWhiteSpace($NameInArchive)) { Split-Path -Leaf $srcFull } else { $NameInArchive }

    if ((Test-Path -LiteralPath $arcFull -PathType Leaf) -and (Test-FileDoCliOperation 'archive add')) {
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
        $res = Invoke-FileDoJson -Operation 'archive add' -Arguments $argsList.ToArray()
        if (-not $res.Ok) {
            throw "filedo archive add failed '$Source' -> '$Archive' (exit $($res.ExitCode)): $($res.Friction)"
        }
        return
    }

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

function Get-FileDoProcesses {
    [CmdletBinding()]
    param(
        [string]$Name = '',
        [int]$ProcessId = 0,
        [switch]$Details
    )
    $cli = Resolve-FileDoCli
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
        $res = Invoke-FileDoJson -Operation 'query processes' -Arguments $argsList.ToArray() -AllowExitCodes @(0, 10) -SilentExitCodes @(10)
        if ($res.Ok -and $res.Json.data) {
            $items = New-Object System.Collections.Generic.List[object]
            foreach ($p in @($res.Json.data.processes)) {
                if ($null -eq $p) { continue }
                $started = $null
                if ($p.PSObject.Properties['startedAt'] -and $p.startedAt) {
                    try { $started = [DateTimeOffset]::Parse([string]$p.startedAt).LocalDateTime } catch { $started = $null }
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
    $cimParams = @{ ClassName = 'Win32_Process'; Property = @('ProcessId', 'ParentProcessId', 'Name', 'ExecutablePath', 'CommandLine', 'WorkingSetSize', 'CreationDate', 'SessionId') }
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
        })
    }
    return $items.ToArray()
}

function Get-FileDoSystemInfo {
    [CmdletBinding()]
    param()
    $res = Invoke-FileDoJson -Operation 'query system' -Arguments @('query', 'system')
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

function Get-FileDoChildDirs {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Path,
        [int]$Depth = 1
    )
    $full = ConvertTo-FileDoFullPath $Path
    if (-not (Test-Path -LiteralPath $full -PathType Container)) {
        return @()
    }
    $res = Invoke-FileDoJson -Operation 'list' -Arguments @('list', $full, '--dirs', '--depth', [string]$Depth) -AllowExitCodes @(0, 10) -SilentExitCodes @(10)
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

function Wait-FileDoPid {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][int]$ProcessId,
        [string]$Timeout = '10s'
    )
    $res = Invoke-FileDoJson -Operation 'wait' -Arguments @('wait', '--pid', [string]$ProcessId, '--allow-missing', '--timeout', $Timeout) -AllowExitCodes @(0, 2, 10, 11) -SilentExitCodes @(10)
    if ($res.Available -and $res.ExitCode -eq 10) {
        $res = Invoke-FileDoJson -Operation 'wait' -Arguments @('wait', '--pid', [string]$ProcessId, '--timeout', $Timeout) -AllowExitCodes @(0, 2, 11)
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

function Wait-FileDoPath {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Path,
        [Parameter(Mandatory)][ValidateSet('exists', 'absent', 'stable', 'unlocked')][string]$Condition,
        [string]$Timeout = '10s'
    )
    $full = ConvertTo-FileDoFullPath $Path
    $res = Invoke-FileDoJson -Operation 'wait' -Arguments @('wait', $full, "--$Condition", '--timeout', $Timeout) -AllowExitCodes @(0, 2)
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

function Get-FileDoTextInfo {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Path,
        [switch]$OnlyMixed,
        [switch]$OnlyIssues
    )
    $full = ConvertTo-FileDoFullPath $Path
    $argsList = New-Object System.Collections.Generic.List[string]
    [void]$argsList.Add('text-info')
    [void]$argsList.Add($full)
    if ($OnlyMixed) { [void]$argsList.Add('--only-mixed') }
    if ($OnlyIssues) { [void]$argsList.Add('--only-issues') }
    $res = Invoke-FileDoJson -Operation 'text-info' -Arguments $argsList.ToArray() -AllowExitCodes @(0)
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

function Invoke-FileDoReplaceText {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string[]]$Path,
        [Parameter(Mandatory)][string]$OldFile,
        [Parameter(Mandatory)][string]$NewFile,
        [string]$Expect = '',
        [switch]$DryRun
    )
    $oldFull = ConvertTo-FileDoFullPath $OldFile
    $newFull = ConvertTo-FileDoFullPath $NewFile

    if (Test-FileDoCliOperation 'replace-text') {
        $argsList = New-Object System.Collections.Generic.List[string]
        [void]$argsList.Add('replace-text')
        foreach ($p in $Path) {
            [void]$argsList.Add((ConvertTo-FileDoFullPath $p))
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
        $res = Invoke-FileDoJson -Operation 'replace-text' -Arguments $argsList.ToArray() -AllowExitCodes @(0)
        if (-not $res.Ok) {
            throw "filedo replace-text failed (exit $($res.ExitCode)): $($res.Friction)"
        }
        return $res.Json.data
    }

    $oldText = [IO.File]::ReadAllText($oldFull)
    $newText = [IO.File]::ReadAllText($newFull)
    $total = 0
    foreach ($p in $Path) {
        $full = ConvertTo-FileDoFullPath $p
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
