<#
.SYNOPSIS
    Second-wave FileDO steps of the project wrapper: pauses, byte reads, appends, process stop, scheduled tasks,
    matched files.

.DESCRIPTION
    Dot-sourced by filedo-cli.ps1, which stays under the repository's file size limit that way (FMSAND-6002).
    Never dot-source this file by itself: every function calls the wrapper's own helpers.
    Each function answers as the native call it replaces and ends in that call when filedo is absent, disabled
    (FILEDO_CLI_DISABLE=1), lacks the operation or does not answer.

    Exit codes:
      Dot-sourced library; does not call exit. Functions return values or throw what the native call throws.

.EXAMPLE
    . (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')
    Wait-FmsFileDoDuration -Milliseconds 300
#>

if (-not (Get-Variable -Name 'FmsFileDoNoWaitFor' -Scope Script -ErrorAction SilentlyContinue)) {
    $script:FmsFileDoNoWaitFor = $false
}

function Wait-FmsFileDoDuration {
    # Start-Sleep answered by `filedo wait --for`. Seconds is the positional argument, as with Start-Sleep.
    [CmdletBinding(DefaultParameterSetName = 'Seconds')]
    param(
        [Parameter(Mandatory, Position = 0, ParameterSetName = 'Seconds')][double]$Seconds,
        [Parameter(Mandatory, ParameterSetName = 'Milliseconds')][Alias('ms')][long]$Milliseconds
    )
    $left = if ($PSCmdlet.ParameterSetName -eq 'Seconds') { [long][Math]::Round($Seconds * 1000) } else { $Milliseconds }
    if ($left -le 0) { return }
    # An idle watcher must not keep filedo.exe in use for hours: an update could not replace it.
    if ($left -ge 5000 -and (Test-Path -LiteralPath 'function:Close-FmsGuardSession')) { Close-FmsGuardSession }
    if (-not $script:FmsFileDoNoWaitFor) {
        $clock = [System.Diagnostics.Stopwatch]::StartNew()
        $res = Invoke-FmsFileDoJson -Operation 'wait' -Arguments @('wait', '--for', "${left}ms") -SilentExitCodes @(10)
        if ($res.Available -and $res.ExitCode -eq 0) { return }
        # An older build has `wait` without --for; ask it once per process.
        if ($res.Available -and $res.ExitCode -eq 10) { $script:FmsFileDoNoWaitFor = $true }
        $left -= $clock.ElapsedMilliseconds
        if ($left -le 0) { return }
    }
    Start-Sleep -Milliseconds $left
}

function Get-FmsFileDoBytes {
    # [IO.File]::ReadAllBytes answered by `filedo read-text --base64`. A relative path is taken from the process
    # folder, as .NET takes it.
    [CmdletBinding()]
    [OutputType([byte[]])]
    param([Parameter(Mandatory, Position = 0)][string]$Path)
    $full = [IO.Path]::GetFullPath($Path)
    $res = Invoke-FmsFileDoJson -Operation 'read-text' -Arguments @('read-text', $full, '--base64', '--max-bytes', '1GB') -SilentExitCodes @(10, 11)
    if ($res.Ok) {
        $data = Get-FmsFileDoField $res.Json 'data'
        $encoded = Get-FmsFileDoField $data 'base64'
        if ($null -ne $encoded -and (Get-FmsFileDoField $data 'endOfFile')) { return , [Convert]::FromBase64String($encoded) }
    }
    return , [IO.File]::ReadAllBytes($full)
}

function Add-FmsFileDoText {
    # `write-text --append` for Add-Content (-Value: one line each) and [IO.File]::AppendAllText (-Text: as is).
    # UTF-8 without a BOM, as both write by default in PowerShell 7.
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Path,
        [Parameter(Mandatory, ParameterSetName = 'Lines')][AllowEmptyString()][AllowEmptyCollection()][string[]]$Value,
        [Parameter(Mandatory, ParameterSetName = 'Text')][AllowEmptyString()][string]$Text
    )
    $lines = $PSCmdlet.ParameterSetName -eq 'Lines'
    # Add-Content takes a relative path from the PowerShell location, .NET from the process folder.
    $full = if ($lines) { ConvertTo-FmsFileDoFullPath $Path } else { [IO.Path]::GetFullPath($Path) }
    $chunk = if ($lines) { (@($Value) -join [Environment]::NewLine) + [Environment]::NewLine } else { $Text }
    # Windows PowerShell 5.1 writes Add-Content in the ANSI code page, and a command line holds 32767 characters.
    if ($chunk.Length -gt 0 -and $chunk.Length -lt 24000 -and -not ($lines -and $PSVersionTable.PSVersion.Major -lt 6)) {
        $res = Invoke-FmsFileDoJson -Operation 'write-text' -Arguments @('write-text', $full, '--text', $chunk, '--append') -SilentExitCodes @(10)
        if ($res.Available -and $res.ExitCode -eq 0) { return }
    }
    if ($lines) { Add-Content -LiteralPath $full -Value $Value }
    else { [IO.File]::AppendAllText($full, $Text) }
}

function Stop-FmsFileDoProcess {
    # Stop-Process -Id -Force answered by `filedo process stop`, which also checks the image name. Without -Quiet a
    # process that cannot be stopped throws, as Stop-Process -ErrorAction Stop does.
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][int]$ProcessId,
        [Parameter(Mandatory)][AllowEmptyString()][string]$Name,
        [switch]$Quiet
    )
    if ($Name) {
        $image = if ($Name.EndsWith('.exe', [System.StringComparison]::OrdinalIgnoreCase)) { $Name } else { "$Name.exe" }
        $res = Invoke-FmsFileDoJson -Operation 'process stop' -Arguments @('process', 'stop', '--pid', [string]$ProcessId, '--name', $image, '--force') -SilentExitCodes @(1, 10, 11, 12)
        if ($res.Available -and $res.ExitCode -eq 0) { return }
        # Exit 1: it has exited while a handle on it is still open.
        if ($res.Available -and $res.ExitCode -eq 1 -and $null -eq (Get-Process -Id $ProcessId -ErrorAction SilentlyContinue)) { return }
    }
    $onError = if ($Quiet) { 'SilentlyContinue' } else { 'Stop' }
    Stop-Process -Id $ProcessId -Force -ErrorAction $onError
}

function Get-FmsFileDoTask {
    <#
    .SYNOPSIS
        State, next and last run and last result of one task in the root folder of the scheduler, or nothing when it is absent.
    #>
    [CmdletBinding()]
    param([Parameter(Mandatory)][string]$TaskName)
    $res = Invoke-FmsFileDoJson -Operation 'task show' -Arguments @('task', 'show', $TaskName) -SilentExitCodes @(10, 11)
    if ($res.Available -and $res.ExitCode -eq 11) { return }
    if ($res.Ok) {
        $data = Get-FmsFileDoField $res.Json 'data'
        $local = {
            param($Stamp)
            if ($Stamp -is [datetime]) { $Stamp.ToLocalTime() }
            elseif ($Stamp) { [DateTimeOffset]::Parse([string]$Stamp, [cultureinfo]::InvariantCulture).LocalDateTime }
            else { $null }
        }
        $state = [string](Get-FmsFileDoField $data 'state')
        if ($state) {
            return [pscustomobject]@{
                TaskName       = $TaskName
                State          = $state.Substring(0, 1).ToUpperInvariant() + $state.Substring(1)
                NextRunTime    = & $local (Get-FmsFileDoField $data 'nextRunAt')
                LastRunTime    = & $local (Get-FmsFileDoField $data 'lastRunAt')
                LastTaskResult = Get-FmsFileDoField $data 'lastResult'
            }
        }
    }
    $task = Get-ScheduledTask -TaskName $TaskName -TaskPath '\' -ErrorAction SilentlyContinue
    if (-not $task) { return }
    $info = Get-ScheduledTaskInfo -TaskName $TaskName -TaskPath '\'
    [pscustomobject]@{
        TaskName = $TaskName; State = [string]$task.State; NextRunTime = $info.NextRunTime; LastRunTime = $info.LastRunTime; LastTaskResult = $info.LastTaskResult
    }
}

function Remove-FmsFileDoTask {
    # Unregister-ScheduledTask answered by `filedo task remove`, which keeps the definition for `filedo undo`.
    [CmdletBinding()]
    param([Parameter(Mandatory)][string]$TaskName)
    $res = Invoke-FmsFileDoJson -Operation 'task remove' -Arguments @('task', 'remove', $TaskName, '--yes') -SilentExitCodes @(1, 10, 11, 12)
    if ($res.Available -and $res.ExitCode -eq 0) { return }
    Unregister-ScheduledTask -TaskName $TaskName -TaskPath '\' -Confirm:$false -ErrorAction Stop
}

function Get-FmsFileDoMatchedFile {
    <#
    .SYNOPSIS
        The files `Get-ChildItem -Path <pattern> -File -ErrorAction SilentlyContinue` names, for many patterns.
    .DESCRIPTION
        One `exists` call answers the literal paths and tells which parent folders are there; one `list` call answers
        every mask in a last segment. A folder named literally, a mask that matches a folder and any other wildcard
        form keep the native walk, which lists the folder's content. Hidden files are left out, as without -Force.
    #>
    [CmdletBinding()]
    [OutputType([IO.FileInfo])]
    param([Parameter(Mandatory)][AllowEmptyCollection()][string[]]$Pattern)

    $items = @(foreach ($one in @($Pattern)) {
            if (-not $one) { continue }
            $full = ConvertTo-FmsFileDoFullPath $one
            $leaf = [IO.Path]::GetFileName($full)
            $parent = [IO.Path]::GetDirectoryName($full)
            $form = if ($full -notmatch '[*?\[\]]') { 'literal' }
            elseif ($full -match '[\[\]]' -or $leaf -eq '*.*' -or -not $parent) { 'other' }
            elseif ($parent -notmatch '[*?]') { 'mask' }
            elseif ([IO.Path]::GetDirectoryName($parent) -and [IO.Path]::GetDirectoryName($parent) -notmatch '[*?]') { 'tree' }
            else { 'other' }
            [pscustomobject]@{ Full = $full; Leaf = $leaf; Parent = $parent; Form = $form }
        })
    if ($items.Count -eq 0) { return }

    $cli = Resolve-FmsFileDoCli
    $reason = ''
    if ($null -eq $cli -or -not $cli.Ops.Contains('exists') -or -not $cli.Ops.Contains('list')) { $reason = Get-FmsFileDoAbsenceReason $cli }

    # A mask in the folder above the last segment: list the matching folders, then treat each as its own pattern.
    if (-not $reason -and @($items | Where-Object { $_.Form -eq 'tree' }).Count -gt 0) {
        $folders = @{}
        $expanded = @(foreach ($item in $items) {
                if ($item.Form -ne 'tree' -or $reason) { $item; continue }
                if (-not $folders.ContainsKey($item.Parent)) {
                    $above = [IO.Path]::GetDirectoryName($item.Parent)
                    $mask = [IO.Path]::GetFileName($item.Parent)
                    $found = @()
                    if ([IO.Directory]::Exists($above)) {
                        $listArgs = @('list', $above, '--type', 'all', '--links', '--depth', '1')
                        if ($mask -ne '*') { $listArgs += '--name', $mask }
                        $res = Invoke-FmsFileDoJson -Operation 'list' -Arguments $listArgs -SilentExitCodes @(1, 11)
                        $data = if ($res.Ok) { Get-FmsFileDoField $res.Json 'data' } else { $null }
                        if ($null -eq $data -or (Get-FmsFileDoField $data 'truncated') -or (Get-FmsFileDoField $data 'incomplete')) { $reason = 'incomplete' }
                        else {
                            $matching = @(Get-FmsFileDoField $data 'entries' | Where-Object { $_ -and ([string]$_.path) -like $mask })
                            # The native walk goes through a linked folder; filedo only names it.
                            if (@($matching | Where-Object { Get-FmsFileDoField $_ 'link' }).Count -gt 0) { $reason = 'linked-folder' }
                            $names = [string[]]@($matching | Where-Object { Get-FmsFileDoField $_ 'isDir' } | ForEach-Object { [string]$_.path })
                            [Array]::Sort($names, [StringComparer]::CurrentCultureIgnoreCase)
                            $found = @($names | ForEach-Object { Join-Path $above $_ } |
                                Where-Object { ([IO.File]::GetAttributes($_) -band [IO.FileAttributes]::Hidden) -eq 0 })
                        }
                    }
                    $folders[$item.Parent] = $found
                }
                if ($reason) { $item; continue }
                $form = if ($item.Leaf -match '[*?]') { 'mask' } else { 'literal' }
                foreach ($folder in $folders[$item.Parent]) {
                    [pscustomobject]@{ Full = (Join-Path $folder $item.Leaf); Leaf = $item.Leaf; Parent = $folder; Form = $form }
                }
            })
        if (-not $reason) { $items = $expanded }
        if ($items.Count -eq 0) { return }
    }

    $kind = @{}
    if (-not $reason) {
        $ask = [string[]]@($items | Where-Object { $_.Form -ne 'other' } | ForEach-Object { if ($_.Form -eq 'mask') { $_.Parent } else { $_.Full } } | Sort-Object -Unique)
        foreach ($batch in @(Split-FmsFileDoRootBatch $ask)) {
            $res = Invoke-FmsFileDoJson -Operation 'exists' -Arguments (@('exists') + $batch)
            if (-not $res.Ok) { $reason = "exit-$($res.ExitCode)"; break }
            $rows = @(Get-FmsFileDoField (Get-FmsFileDoField $res.Json 'data') 'paths' | Where-Object { $_ })
            if ($rows.Count -ne $batch.Count) { $reason = 'incomplete'; break }
            # The answer keeps the order of the question.
            for ($i = 0; $i -lt $batch.Count; $i++) { $kind[$batch[$i]] = [string]$rows[$i].kind }
        }
    }

    $inFolder = @{}
    if (-not $reason) {
        $masked = @($items | Where-Object { $_.Form -eq 'mask' -and $kind[$_.Parent] -eq 'folder' })
        $parents = [string[]]@($masked | ForEach-Object { $_.Parent } | Sort-Object -Unique)
        $leaves = @($masked | ForEach-Object { $_.Leaf } | Sort-Object -Unique)
        foreach ($batch in @(Split-FmsFileDoRootBatch $parents)) {
            if (-not $batch) { continue }
            $listArgs = @('list') + $batch + @('--type', 'all', '--links', '--depth', '1')
            # A bare '*' among the masks asks for everything.
            if ($leaves -notcontains '*') { foreach ($leaf in $leaves) { $listArgs += '--name', $leaf } }
            $res = Invoke-FmsFileDoJson -Operation 'list' -Arguments $listArgs -SilentExitCodes @(1, 11)
            $data = if ($res.Ok) { Get-FmsFileDoField $res.Json 'data' } else { $null }
            $unreadable = if ($res.Ok) { Get-FmsFileDoField (Get-FmsFileDoField $res.Json 'numbers') 'unreadableEntries' } else { $null }
            if ($null -eq $data -or (Get-FmsFileDoField $data 'truncated') -or (Get-FmsFileDoField $data 'incomplete') -or $unreadable) { $reason = 'incomplete'; break }
            $rootRows = @(Get-FmsFileDoField $data 'roots' | Where-Object { $_ })
            if ($batch.Count -gt 1 -and $rootRows.Count -ne $batch.Count) { $reason = 'incomplete'; break }
            $entries = @(Get-FmsFileDoField $data 'entries' | Where-Object { $_ })
            for ($r = 0; $r -lt $batch.Count; $r++) {
                $mine = if ($batch.Count -eq 1) { $entries } else { @($entries | Where-Object { $_.root -eq $rootRows[$r].path }) }
                $inFolder[$batch[$r]] = $mine
            }
        }
    }

    $hidden = [IO.FileAttributes]::Hidden
    foreach ($item in $items) {
        $native = $reason
        $found = @()
        if (-not $native) {
            if ($item.Form -eq 'other') { $native = 'path-wildcard' }
            elseif ($item.Form -eq 'literal') {
                if ($kind[$item.Full] -eq 'folder') { $native = 'folder-named' }
                elseif ($kind[$item.Full] -eq 'file') { $found = @($item.Full) }
            }
            elseif ($inFolder.ContainsKey($item.Parent)) {
                $matching = @($inFolder[$item.Parent] | Where-Object { ([string]$_.path) -like $item.Leaf })
                if (@($matching | Where-Object { Get-FmsFileDoField $_ 'isDir' }).Count -gt 0) { $native = 'mask-matches-folder' }
                else {
                    $names = [string[]]@($matching | ForEach-Object { [string]$_.path })
                    [Array]::Sort($names, [StringComparer]::CurrentCultureIgnoreCase)
                    $found = @($names | ForEach-Object { Join-Path $item.Parent $_ })
                }
            }
        }
        if ($native) {
            $clock = [System.Diagnostics.Stopwatch]::StartNew()
            Get-ChildItem -Path $item.Full -File -ErrorAction SilentlyContinue
            Write-FmsFileDoStepRecord -Operation 'list' -Way native -Milliseconds $clock.Elapsed.TotalMilliseconds -Reason $native -Arguments @($item.Full)
            continue
        }
        foreach ($path in $found) {
            if (([IO.File]::GetAttributes($path) -band $hidden) -ne 0) { continue }
            [IO.FileInfo]::new($path)
        }
    }
}
