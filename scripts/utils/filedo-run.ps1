<#
.SYNOPSIS
    Supervised FileDO process runner with live echo, log capture, and native Tee-Object fallback.

.DESCRIPTION
    Dot-sourced helper library loaded alongside scripts/utils/filedo-cli.ps1 (FMSAND-6088).
    Runs a child program through one supervised `filedo run --echo --log <path> --json -- <program>`
    call when filedo.exe is available and supports `--echo` (probed once per process via
    `filedo can run --echo --json`). Reads the child program's exact exit code from `data.exitCode`
    in the JSON answer, forwards `--keep-descendants` and `--cwd`, and preserves prior log bytes
    when `-Append` is requested on an existing log file.

    Falls back transparently to native PowerShell `Tee-Object | Out-Host` when `filedo.exe` is
    absent, disabled (`FILEDO_CLI_DISABLE=1`), or older than `--echo`.

    Exit codes:
      Dot-sourced library; does not call exit. Invoke-FmsFileDoRunLogged returns the child
      program's integer exit code.

.EXAMPLE
    . (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')
    $code = Invoke-FmsFileDoRunLogged -FilePath 'javac' -ArgumentList @('-version') -LogPath 'temp/scratch/javac.log'
#>

if (-not (Get-Variable -Name 'FmsFileDoRunEchoProbed' -Scope Script -ErrorAction SilentlyContinue)) {
    $script:FmsFileDoRunEchoProbed = $false
}
if (-not (Get-Variable -Name 'FmsFileDoRunEchoSupported' -Scope Script -ErrorAction SilentlyContinue)) {
    $script:FmsFileDoRunEchoSupported = $false
}
if (-not (Get-Variable -Name 'FmsFileDoRunExePath' -Scope Script -ErrorAction SilentlyContinue)) {
    $script:FmsFileDoRunExePath = $null
}

function Reset-FmsFileDoRunEchoCache {
    $script:FmsFileDoRunEchoProbed = $false
    $script:FmsFileDoRunEchoSupported = $false
    $script:FmsFileDoRunExePath = $null
}

function ConvertTo-FmsRunArgString {
    param([string[]]$Arguments)
    $quoted = foreach ($a in @($Arguments)) {
        if ($a -ne '' -and $a -notmatch '[\s"]') { $a; continue }
        $escaped = [regex]::Replace($a, '(\\*)"', '$1$1\"')
        '"' + [regex]::Replace($escaped, '(\\+)$', '$1$1') + '"'
    }
    return (@($quoted) -join ' ')
}

function Resolve-FmsFileDoRunExe {
    if ($env:FILEDO_CLI_DISABLE -eq '1') { return $null }
    if (-not [string]::IsNullOrWhiteSpace($env:FILEDO_CLI_EXE)) {
        if ([IO.File]::Exists($env:FILEDO_CLI_EXE)) { return $env:FILEDO_CLI_EXE }
        return $null
    }
    if (Get-Command -Name 'Resolve-FmsFileDoCli' -CommandType Function -ErrorAction SilentlyContinue) {
        $cli = Resolve-FmsFileDoCli
        if ($null -ne $cli -and $cli.Exe) { return [string]$cli.Exe }
        return $null
    }
    $names = if ($IsWindows -or $env:OS -eq 'Windows_NT') { @('filedo.exe') } else { @('filedo') }
    foreach ($dir in ([string]$env:PATH).Split([IO.Path]::PathSeparator)) {
        $dir = $dir.Trim().Trim('"')
        if (-not $dir) { continue }
        foreach ($name in $names) {
            $candidate = [IO.Path]::Combine($dir, $name)
            if ([IO.File]::Exists($candidate)) { return $candidate }
        }
    }
    return $null
}

function Invoke-FmsRunStartInfo {
    param(
        [Parameter(Mandatory)][string]$Exe,
        [Parameter(Mandatory)][string[]]$Arguments,
        [bool]$RedirectStdErr = $true
    )
    $utf8 = New-Object System.Text.UTF8Encoding($false)
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    if ($Exe -match '\.(cmd|bat)$') {
        $comspec = if ($env:ComSpec) { $env:ComSpec } else { 'cmd.exe' }
        $psi.FileName = $comspec
        $cmdArgs = @('/d', '/c', $Exe) + $Arguments
        $psi.Arguments = ConvertTo-FmsRunArgString $cmdArgs
    } else {
        $psi.FileName = $Exe
        $psi.Arguments = ConvertTo-FmsRunArgString $Arguments
    }
    $psi.WorkingDirectory = (Get-Location -PSProvider FileSystem).ProviderPath
    $psi.UseShellExecute = $false
    $psi.CreateNoWindow = $true
    $psi.RedirectStandardOutput = $true
    $psi.StandardOutputEncoding = $utf8
    $psi.RedirectStandardError = $RedirectStdErr
    if ($RedirectStdErr) { $psi.StandardErrorEncoding = $utf8 }

    $process = [System.Diagnostics.Process]::Start($psi)
    try {
        $errTask = if ($RedirectStdErr) { $process.StandardError.ReadToEndAsync() } else { $null }
        $stdout = $process.StandardOutput.ReadToEnd()
        $process.WaitForExit()
        $stderr = if ($null -ne $errTask) { [string]$errTask.Result } else { '' }
        return [pscustomobject]@{
            ExitCode = [int]$process.ExitCode
            StdOut   = [string]$stdout
            StdErr   = $stderr
        }
    } finally {
        $process.Dispose()
    }
}

function Test-FmsFileDoRunEchoSupport {
    if ($env:FILEDO_CLI_DISABLE -eq '1') { return $false }
    if ($script:FmsFileDoRunEchoProbed) { return [bool]$script:FmsFileDoRunEchoSupported }
    $script:FmsFileDoRunEchoProbed = $true
    $script:FmsFileDoRunEchoSupported = $false
    $script:FmsFileDoRunExePath = $null

    $exe = Resolve-FmsFileDoRunExe
    if (-not $exe) { return $false }

    try {
        $probe = Invoke-FmsRunStartInfo -Exe $exe -Arguments @('can', 'run', '--echo', '--json') -RedirectStdErr $true
        if ($probe.ExitCode -eq 0 -and -not [string]::IsNullOrWhiteSpace($probe.StdOut)) {
            $json = $probe.StdOut.Trim() | ConvertFrom-Json
            if ($null -ne $json.data -and $json.data.supported -eq $true) {
                $script:FmsFileDoRunEchoSupported = $true
                $script:FmsFileDoRunExePath = $exe
            }
        }
    } catch {
        $script:FmsFileDoRunEchoSupported = $false
    }
    return [bool]$script:FmsFileDoRunEchoSupported
}

function Merge-FmsLogPart {
    param(
        [Parameter(Mandatory)][string]$Destination,
        [Parameter(Mandatory)][string]$PartPath
    )
    if (-not [IO.File]::Exists($PartPath)) { return }
    try {
        $dstStream = [IO.FileStream]::new($Destination, [IO.FileMode]::Append, [IO.FileAccess]::Write, [IO.FileShare]::Read)
        try {
            $srcStream = [IO.FileStream]::new($PartPath, [IO.FileMode]::Open, [IO.FileAccess]::Read, [IO.FileShare]::ReadWrite)
            try {
                $srcStream.CopyTo($dstStream)
            } finally {
                $srcStream.Dispose()
            }
        } finally {
            $dstStream.Dispose()
        }
    } finally {
        try { [IO.File]::Delete($PartPath) } catch { $null = $_ }
    }
}

function Invoke-FmsFileDoRunLogged {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$FilePath,
        [string[]]$ArgumentList = @(),
        [Parameter(Mandatory)][string]$LogPath,
        [switch]$Append,
        [switch]$KeepDescendants,
        [string]$WorkingDirectory = ''
    )

    $cwd = (Get-Location -PSProvider FileSystem).ProviderPath
    $fullLog = if ([IO.Path]::IsPathRooted($LogPath)) {
        [IO.Path]::GetFullPath($LogPath)
    } else {
        [IO.Path]::GetFullPath((Join-Path $cwd $LogPath))
    }
    $logDir = Split-Path -Parent $fullLog
    if ($logDir -and -not [IO.Directory]::Exists($logDir)) {
        [void][IO.Directory]::CreateDirectory($logDir)
    }

    if (Test-FmsFileDoRunEchoSupport) {
        $partLog = $null
        $targetLog = $fullLog
        if ($Append -and [IO.File]::Exists($fullLog) -and (New-Object IO.FileInfo $fullLog).Length -gt 0) {
            $partLog = "$fullLog.part.$([guid]::NewGuid().ToString('N').Substring(0, 8)).log"
            $targetLog = $partLog
        }

        $runArgs = New-Object System.Collections.Generic.List[string]
        [void]$runArgs.Add('run')
        [void]$runArgs.Add('--echo')
        [void]$runArgs.Add('--log')
        [void]$runArgs.Add($targetLog)
        if ($KeepDescendants) { [void]$runArgs.Add('--keep-descendants') }
        if (-not [string]::IsNullOrWhiteSpace($WorkingDirectory)) {
            [void]$runArgs.Add('--cwd')
            [void]$runArgs.Add($WorkingDirectory)
        }
        [void]$runArgs.Add('--json')
        [void]$runArgs.Add('--')
        [void]$runArgs.Add($FilePath)
        foreach ($arg in @($ArgumentList)) {
            [void]$runArgs.Add([string]$arg)
        }

        try {
            $res = Invoke-FmsRunStartInfo -Exe $script:FmsFileDoRunExePath -Arguments $runArgs.ToArray() -RedirectStdErr $false
            $raw = $res.StdOut.Trim()
            if (-not [string]::IsNullOrWhiteSpace($raw)) {
                try {
                    $json = $raw | ConvertFrom-Json
                    if ($null -ne $json.data -and $null -ne $json.data.PSObject.Properties['exitCode'] -and $null -ne $json.data.exitCode) {
                        return [int]$json.data.exitCode
                    }
                    if ($res.ExitCode -eq 10 -and ($raw -match 'unknown[-_]option')) {
                        $script:FmsFileDoRunEchoSupported = $false
                    } else {
                        return [int]$res.ExitCode
                    }
                } catch {
                    return [int]$res.ExitCode
                }
            } else {
                return [int]$res.ExitCode
            }
        } finally {
            if ($null -ne $partLog) {
                Merge-FmsLogPart -Destination $fullLog -PartPath $partLog
            }
        }
    }

    # Native fallback when filedo.exe is absent, disabled, or older than --echo.
    $prevEap = $ErrorActionPreference
    $hasNativePref = $null -ne (Get-Variable -Name 'PSNativeCommandUseErrorActionPreference' -ErrorAction SilentlyContinue)
    $prevNativePref = if ($hasNativePref) { $PSNativeCommandUseErrorActionPreference } else { $false }
    $pushed = $false
    try {
        $ErrorActionPreference = 'Continue'
        if ($hasNativePref) { $PSNativeCommandUseErrorActionPreference = $false }
        if (-not [string]::IsNullOrWhiteSpace($WorkingDirectory)) {
            Push-Location -LiteralPath $WorkingDirectory
            $pushed = $true
        }
        if ($Append) {
            & $FilePath @ArgumentList 2>&1 | Tee-Object -FilePath $fullLog -Append | Out-Host
        } else {
            & $FilePath @ArgumentList 2>&1 | Tee-Object -FilePath $fullLog | Out-Host
        }
        return [int]$LASTEXITCODE
    } finally {
        if ($pushed) { Pop-Location }
        $ErrorActionPreference = $prevEap
        if ($hasNativePref) { $PSNativeCommandUseErrorActionPreference = $prevNativePref }
    }
}
