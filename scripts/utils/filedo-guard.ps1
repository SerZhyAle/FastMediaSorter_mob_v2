<#
.SYNOPSIS
    File-service checks, reads, atomic writes, directory creation and downloads answered by FileDO.

.DESCRIPTION
    Dot-sourced by the repository's own scripts in place of Test-Path, Get-Content, Set-Content,
    Add-Content, New-Item -ItemType Directory, and matching [IO.File]/[IO.Directory] members.
    Deliberately separate from filedo-cli.ps1: that wrapper costs a command-list probe and a step
    record per call, which a guard executed hundreds of times cannot pay.

    The native cmdlet or .NET method answers whenever FileDO would not give the same answer: FileDO
    absent or disabled, a non-filesystem provider, wildcards, unsupported parameters or encodings,
    an empty path, a binary/refused file, or an unusable reply. Every FileDO call passes nohist;
    mkdir also passes --no-undo.

    One process per call costs 10-20 ms, one question to an open `filedo mcp` session well under 1 ms.
    So existence checks and reads of a PowerShell process go through one shared session from the third
    call on; the first two stay single calls, because opening a session costs more than they do. That
    is why a call inside a loop needs no batching. The session ends with the PowerShell process.
    Files read one after another in the order of a Get-FmsFileDoChildItem listing are fetched in batches.

    Exported functions:
      Test-FmsFileDoPath      - Test-Path equivalent over `filedo exists` (supports --items-from)
      Get-FmsFileDoItemFact   - size and write time of one file, for (Get-Item x).Length and the like
      Save-FmsFileDoUrl       - Invoke-WebRequest -OutFile equivalent over `filedo fetch get`
      Close-FmsGuardSession   - ends the shared session early (long pauses)
      Get-FmsFileDoContent    - Get-Content equivalent over `filedo read-text`
      Read-FmsFileDoText      - [IO.File]::ReadAllText equivalent over `filedo read-text`
      Read-FmsFileDoLines     - [IO.File]::ReadAllLines equivalent over `filedo read-text`
      Set-FmsFileDoContent    - Set-Content equivalent over `filedo write-text --stdin --replace`
      Add-FmsFileDoContent    - Add-Content equivalent over `filedo write-text --stdin --append`
      Write-FmsFileDoText     - [IO.File]::WriteAllText equivalent over `filedo write-text`
      Add-FmsFileDoAppendedText - [IO.File]::AppendAllText equivalent over `filedo write-text`
      Write-FmsFileDoLines    - [IO.File]::WriteAllLines equivalent over `filedo write-text`
      Write-FmsFileDoBytes    - [IO.File]::WriteAllBytes equivalent over `filedo write-text --base64`
      New-FmsFileDoItem       - New-Item -ItemType Directory equivalent over `filedo mkdir --no-undo`
      Find-FmsFileDoProgram   - Get-Command <program> equivalent over `filedo query path`

    Environment variables:
      FILEDO_CLI_DISABLE=1   Always answer natively.
      FILEDO_CLI_EXE=<path>  Use this filedo executable.
      FILEDO_GUARD_SESSION=0 One process per call, no shared session; =1 opens the session at the first call.

    Exit codes:
      Dot-sourced library; does not call exit.

.EXAMPLE
    . (Join-Path $PSScriptRoot '..\utils\filedo-guard.ps1')
    if (Test-FmsFileDoPath -LiteralPath 'README.md' -PathType Leaf) { 'yes' }
#>

# Global: the functions are inherited by child scripts that never load this file, and those have their own script scope.
if (-not (Get-Variable -Name 'FmsGuardState' -Scope Global -ErrorAction SilentlyContinue)) {
    $global:FmsGuardState = @{
        Resolved    = $false
        Exe         = $null
        NoExists    = $false
        NoReadText  = $false
        NoWriteText = $false
        NoMkdir     = $false
        NoFetch     = $false
        NoQueryPath = $false
    }
}
# Ensure fields exist even if an older version of this library already initialized the global map.
foreach ($flag in 'NoExists', 'NoReadText', 'NoWriteText', 'NoMkdir', 'NoFetch', 'NoQueryPath') {
    if (-not $global:FmsGuardState.ContainsKey($flag)) { $global:FmsGuardState[$flag] = $false }
}

function Resolve-FmsGuardExe {
    if ($env:FILEDO_CLI_DISABLE -eq '1') { return $null }
    # ArgumentList is missing in Windows PowerShell 5.1; its scripts stay native.
    if ($PSVersionTable.PSVersion.Major -lt 6) { return $null }
    if ($global:FmsGuardState.Resolved) { return $global:FmsGuardState.Exe }
    $global:FmsGuardState.Resolved = $true
    if ($env:FILEDO_CLI_EXE) {
        if ([IO.File]::Exists($env:FILEDO_CLI_EXE)) { $global:FmsGuardState.Exe = $env:FILEDO_CLI_EXE }
        return $global:FmsGuardState.Exe
    }
    # A PATH scan: Get-Command takes seconds to report a missing program.
    $names = if ($IsWindows) { @('filedo.exe') } else { @('filedo') }
    foreach ($dir in ([string]$env:PATH).Split([IO.Path]::PathSeparator)) {
        $dir = $dir.Trim().Trim('"')
        if (-not $dir) { continue }
        foreach ($name in $names) {
            $candidate = [IO.Path]::Combine($dir, $name)
            if ([IO.File]::Exists($candidate)) {
                $global:FmsGuardState.Exe = $candidate
                return $candidate
            }
        }
    }
    return $null
}

function ConvertTo-FmsGuardFullPath {
    # The file-system path FileDO must be asked about, or $null when only the cmdlet can answer.
    param([string]$Path, [bool]$Literal)
    if ([string]::IsNullOrWhiteSpace($Path)) { return $null }
    if (-not $Literal -and $Path.IndexOfAny([char[]]'*?[') -ge 0) { return $null }
    # env:, variable:, function:, HKLM: and provider-qualified names; a one-letter drive is a disk.
    if ($Path.Contains('::') -or $Path -match '^[^\\/:]{2,}:' -or $Path.StartsWith('~')) { return $null }
    if ($Path -match '^[A-Za-z]:(?![\\/])') { return $null }
    $location = Get-Location
    if ([IO.Path]::IsPathFullyQualified($Path)) { $full = $Path }
    elseif ($location.Provider.Name -ne 'FileSystem') { return $null }
    else { $full = [IO.Path]::Combine($location.ProviderPath, $Path) }
    # Only drives the session knows: a custom PSDrive or a missing letter is the cmdlet's to answer.
    if ($full -match '^([A-Za-z]):' -and -not [IO.Directory]::Exists($matches[1] + ':\')) { return $null }
    return $full
}

function Test-FmsGuardUnsupportedCommand {
    # FileDO returns exit 10 both for unknown commands/options and for per-file refusals (e.g. binary-file).
    # Disable the command for the rest of the process only when the CLI itself does not know it.
    param([string]$OutputText)
    if ([string]::IsNullOrWhiteSpace($OutputText)) { return $false }
    return ($OutputText -match '"reason"\s*:\s*"(unknown[-_]command|unknown[-_]option)"' -or
        $OutputText -match '(?i)\bunknown (command|option)\b')
}

function Get-FmsGuardSessionStore {
    # One store per process, not per runspace: parallel runspaces share the session under its lock.
    $domain = [AppDomain]::CurrentDomain
    $store = $domain.GetData('FmsGuardSession')
    if ($null -eq $store) {
        $store = [hashtable]::Synchronized(@{ Process = $null; NextId = 1; Calls = 0; Failures = 0 })
        $domain.SetData('FmsGuardSession', $store)
    }
    return $store
}

function Close-FmsGuardSession {
    # A closed input ends the server. The next question opens a new session.
    $store = [AppDomain]::CurrentDomain.GetData('FmsGuardSession')
    if ($null -eq $store) { return }
    [Threading.Monitor]::Enter($store)
    try {
        $process = $store.Process
        $store.Process = $null
        if ($null -eq $process) { return }
        try { $process.StandardInput.Close() } catch { Write-Debug "filedo session input: $($_.Exception.Message)" }
        try { if (-not $process.WaitForExit(500)) { $process.Kill() } } catch { Write-Debug "filedo session end: $($_.Exception.Message)" }
        $process.Dispose()
    } finally {
        [Threading.Monitor]::Exit($store)
    }
}

function Send-FmsGuardSessionLine {
    # One request line, one answer line; $null when the server is gone or silent.
    param($Process, [string]$Line, [int]$TimeoutMs)
    $Process.StandardInput.Write($Line + "`n")
    $Process.StandardInput.Flush()
    $answer = $Process.StandardOutput.ReadLineAsync()
    if (-not $answer.Wait($TimeoutMs)) { return $null }
    return $answer.Result
}

function Open-FmsGuardSession {
    # The running server process, or $null. The caller holds the store lock.
    param([string]$Exe, $Store)
    if ($Store.Process) { return $Store.Process }
    $utf8 = [Text.UTF8Encoding]::new($false)
    $psi = [Diagnostics.ProcessStartInfo]::new($Exe)
    $psi.ArgumentList.Add('mcp')
    $psi.UseShellExecute = $false
    $psi.CreateNoWindow = $true
    $psi.RedirectStandardInput = $true
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.StandardInputEncoding = $utf8
    $psi.StandardOutputEncoding = $utf8
    # Not the caller's folder: a process keeps its working folder from being deleted.
    $psi.WorkingDirectory = [IO.Path]::GetDirectoryName([IO.Path]::GetFullPath($Exe))
    $process = [Diagnostics.Process]::Start($psi)
    $Store.Process = $process
    $process.BeginErrorReadLine()
    $hello = '{"jsonrpc":"2.0","id":0,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"filedo-guard","version":"1"}}}'
    $answer = Send-FmsGuardSessionLine -Process $process -Line $hello -TimeoutMs 5000
    if (-not $answer -or -not $answer.StartsWith('{') -or -not $answer.Contains('"serverInfo"')) { throw 'no filedo session' }
    $process.StandardInput.Write('{"jsonrpc":"2.0","method":"notifications/initialized"}' + "`n")
    return $process
}

function Invoke-FmsGuardSession {
    # The answer line of one tool call, or $null when the caller must ask with a single process.
    param([string]$Exe, [string]$Tool, [string]$ArgumentsJson)
    if ($env:FILEDO_GUARD_SESSION -eq '0') { return $null }
    $store = Get-FmsGuardSessionStore
    [Threading.Monitor]::Enter($store)
    try {
        if ($store.Failures -ge 2) { return $null }
        $store.Calls++
        if ($store.Calls -le 2 -and $env:FILEDO_GUARD_SESSION -ne '1') { return $null }
        try {
            $process = Open-FmsGuardSession -Exe $Exe -Store $store
            $id = $store.NextId++
            $line = '{"jsonrpc":"2.0","id":' + $id + ',"method":"tools/call","params":{"name":"' + $Tool + '","arguments":' + $ArgumentsJson + '}}'
            $answer = Send-FmsGuardSessionLine -Process $process -Line $line -TimeoutMs 60000
            if ($answer -and $answer.StartsWith('{"id":' + $id + ',')) { return $answer }
        } catch {
            Write-Debug "filedo session: $($_.Exception.Message)"
        }
        $store.Failures++
        Close-FmsGuardSession
        return $null
    } finally {
        [Threading.Monitor]::Exit($store)
    }
}

function Get-FmsGuardSessionResult {
    # structuredContent of an answer line; $null for a refusal. The caller disposes the document.
    param([Text.Json.JsonDocument]$Document)
    $result = [Text.Json.JsonElement]::new()
    if (-not $Document.RootElement.TryGetProperty('result', [ref]$result)) { return $null }
    $content = [Text.Json.JsonElement]::new()
    if (-not $result.TryGetProperty('structuredContent', [ref]$content)) { return $null }
    if ($content.GetProperty('exitCode').GetInt32() -ne 0) { return $null }
    return $content.GetProperty('data')
}

function Get-FmsGuardSessionKinds {
    param([string]$Exe, [string[]]$FullPath)
    $answer = Invoke-FmsGuardSession -Exe $Exe -Tool 'exists' -ArgumentsJson ('{"paths":' + [Text.Json.JsonSerializer]::Serialize($FullPath, [string[]]) + '}')
    if (-not $answer) { return $null }
    $document = [Text.Json.JsonDocument]::Parse($answer)
    try {
        $data = Get-FmsGuardSessionResult $document
        if ($null -eq $data) { return $null }
        $rows = $data.GetProperty('paths')
        if ($rows.GetArrayLength() -ne $FullPath.Count) { return $null }
        $kinds = [string[]]::new($FullPath.Count)
        for ($i = 0; $i -lt $kinds.Count; $i++) {
            $kinds[$i] = $rows[$i].GetProperty('kind').GetString()
            if ($kinds[$i] -notin 'file', 'folder', 'none') { return $null }
        }
        return , $kinds
    } finally {
        $document.Dispose()
    }
}

function Get-FmsGuardSessionText {
    # Parts with the fields a single read-text call gives (text or lines), or $null. The session returns text with
    # LF line ends and no last line end; the exact text is rebuilt from the counts, and mixed line ends are left out.
    param([string]$Exe, [string[]]$FullPath, [string]$Only, [bool]$KeepEol, [string]$EncodingName, [long]$Head, [long]$Tail)
    $request = [ordered]@{ files = @(foreach ($p in $FullPath) { @{ path = $p } }); 'max-bytes' = '64MB' }
    if ($EncodingName) { $request.encoding = $EncodingName }
    if ($Head -gt 0) { $request.head = $Head } elseif ($Tail -gt 0) { $request.tail = $Tail }
    $answer = Invoke-FmsGuardSession -Exe $Exe -Tool 'read_text' -ArgumentsJson (ConvertTo-Json -InputObject $request -Depth 4 -Compress)
    if (-not $answer) { return $null }
    $document = [Text.Json.JsonDocument]::Parse($answer)
    try {
        $data = Get-FmsGuardSessionResult $document
        if ($null -eq $data) { return $null }
        $numbers = $document.RootElement.GetProperty('result').GetProperty('structuredContent').GetProperty('numbers')
        $crlf = $numbers.GetProperty('crlfCount').GetInt64()
        $lf = $numbers.GetProperty('lfCount').GetInt64()
        $selected = $numbers.GetProperty('selectedLines').GetInt64()
        if ($numbers.GetProperty('crCount').GetInt64() -ne 0 -or $data.GetProperty('hasBroken').GetBoolean()) { return $null }
        if (-not $EncodingName -and $data.GetProperty('encoding').GetProperty('name').GetString() -notin 'utf-8', 'utf-16le', 'utf-16be', 'ascii') { return $null }
        $text = $data.GetProperty('text').GetString()
        if ($Only -eq 'lines') {
            $lines = @(if ($selected -gt 0) { $text.Split([char]10) })
            if ($lines.Count -ne $selected) { return $null }
            return , @([pscustomobject]@{ lines = $lines })
        }
        if (-not $KeepEol -or ($crlf -gt 0 -and $lf -gt 0)) { return $null }
        if ($selected -gt 0) {
            $ends = $crlf + $lf
            if ($ends -ne $selected -and $ends -ne $selected - 1) { return $null }
            if ($ends -eq $selected) { $text += "`n" }
            if ($crlf -gt 0) { $text = $text.Replace("`n", "`r`n") }
        }
        return , @([pscustomobject]@{ text = $text })
    } finally {
        $document.Dispose()
    }
}

function Add-FmsGuardReadAhead {
    # Tells the library which files a listing just returned, in order. Nothing is read here.
    param([AllowEmptyCollection()][string[]]$Path)
    # A few files gain nothing.
    if ($Path.Count -lt 8 -or $env:FILEDO_GUARD_SESSION -eq '0') { return }
    if (-not (Get-Variable -Name 'FmsGuardAhead' -Scope Global -ErrorAction SilentlyContinue) -or $global:FmsGuardAhead.Paths.Count -gt 60000) {
        $global:FmsGuardAhead = @{
            Paths = [Collections.Generic.List[string]]::new()
            Index = [Collections.Generic.Dictionary[string, int]]::new([StringComparer]::OrdinalIgnoreCase)
            Ready = [Collections.Generic.Dictionary[string, object]]::new([StringComparer]::OrdinalIgnoreCase)
            Next  = -1
            Chunk = 8
        }
    }
    $ahead = $global:FmsGuardAhead
    foreach ($p in $Path) {
        $ahead.Index[$p] = $ahead.Paths.Count
        $ahead.Paths.Add($p)
    }
}

function Get-FmsGuardAheadPart {
    # One file of a listing that is being read in order, taken from a batch: one question for up to 256 files.
    # An entry answers until the next batch, and only while the file keeps the size and write time it had before it.
    param([string]$Exe, [string]$FullPath, [string]$Only, [bool]$KeepEol, [string]$EncodingName)
    if (-not (Get-Variable -Name 'FmsGuardAhead' -Scope Global -ErrorAction SilentlyContinue)) { return $null }
    $ahead = $global:FmsGuardAhead
    $at = 0
    if (-not $ahead.Index.TryGetValue($FullPath, [ref]$at)) { return $null }
    $entry = $null
    if (-not $ahead.Ready.TryGetValue($FullPath, [ref]$entry)) {
        # Reading in order is what pays: the second file in a row starts the batches, a jump makes them small again.
        $inOrder = $ahead.Next -ge 0 -and $at -ge $ahead.Next -and $at -le $ahead.Next + 64
        $ahead.Next = $at + 1
        if (-not $inOrder) { $ahead.Chunk = 8; return $null }
        $ahead.Ready.Clear()
        $batch = [Collections.Generic.List[string]]::new()
        $stamps = [Collections.Generic.List[object]]::new()
        $bytes = 0
        for ($i = $at; $i -lt $ahead.Paths.Count -and $batch.Count -lt $ahead.Chunk -and $bytes -lt 8MB; $i++) {
            $info = [IO.FileInfo]::new($ahead.Paths[$i])
            if (-not $info.Exists -or $info.Length -gt 2MB) { continue }
            $batch.Add($ahead.Paths[$i])
            $stamps.Add(@($info.Length, $info.LastWriteTimeUtc.Ticks))
            $bytes += $info.Length
        }
        if ($batch.Count -lt 2) { return $null }
        $ahead.Chunk = [Math]::Min(256, $ahead.Chunk * 2)
        # A single process, not the session: only the command line keeps line ends as they are, and in one file of
        # three here they are mixed.
        $itemsFile = [IO.Path]::Combine([IO.Path]::GetTempPath(), 'fms-guard-ahead-' + [guid]::NewGuid().ToString('N') + '.txt')
        try {
            [IO.File]::WriteAllText($itemsFile, ($batch -join "`n"), [Text.UTF8Encoding]::new($false))
            $once = Invoke-FmsGuardOnce -Exe $Exe -Arguments @('read-text', '--items-from', $itemsFile, '--keep-eol', '--only', 'text', '--max-bytes', '64MB', '--json', 'nohist')
        } finally {
            [IO.File]::Delete($itemsFile)
        }
        $document = [Text.Json.JsonDocument]::Parse($once.Text)
        try {
            # A batch with a binary or vanished file is still an answer for the others: each part says so itself.
            $parts = $document.RootElement.GetProperty('data').GetProperty('parts')
            if ($parts.GetArrayLength() -ne $batch.Count) { return $null }
            $none = [Text.Json.JsonElement]::new()
            for ($i = 0; $i -lt $batch.Count; $i++) {
                $part = $parts[$i]
                # Not usable from a batch until proven below; such a file is asked for alone, not with a new batch.
                $ahead.Ready[$batch[$i]] = $null
                if ($part.TryGetProperty('error', [ref]$none) -or $part.GetProperty('hasBroken').GetBoolean() -or $part.GetProperty('truncated').GetBoolean()) { continue }
                if ($part.GetProperty('encoding').GetProperty('name').GetString() -notin 'utf-8', 'ascii') { continue }
                $ahead.Ready[$batch[$i]] = @{ Text = $part.GetProperty('text').GetString(); Stamp = $stamps[$i] }
            }
        } finally {
            $document.Dispose()
        }        if (-not $ahead.Ready.TryGetValue($FullPath, [ref]$entry)) { return $null }
    }
    $ahead.Next = $at + 1
    if ($null -eq $entry) { return $null }
    if ($EncodingName -and $EncodingName -ne 'utf-8') { return $null }
    $info = [IO.FileInfo]::new($FullPath)
    if (-not $info.Exists -or $info.Length -ne $entry.Stamp[0] -or $info.LastWriteTimeUtc.Ticks -ne $entry.Stamp[1]) { return $null }
    $text = $entry.Text
    if ($Only -eq 'lines') {
        # The three line ends of .NET; a last one closes its line and opens no other.
        if ($text.Contains([char]13)) { $text = $text.Replace("`r`n", "`n").Replace("`r", "`n") }
        if ($text.EndsWith("`n")) { $text = $text.Substring(0, $text.Length - 1); $lines = $text.Split([char]10) }
        else { $lines = @(if ($text.Length) { $text.Split([char]10) }) }
        return [pscustomobject]@{ lines = $lines }
    }
    if (-not $KeepEol) { return $null }    return [pscustomobject]@{ text = $text }
}

function Get-FmsGuardKinds {
    # 'file' | 'folder' | 'none' per path, in the order asked; $null when FileDO gave no usable answer.
    param([string]$Exe, [string[]]$FullPath)
    try {
        $kinds = Get-FmsGuardSessionKinds -Exe $Exe -FullPath $FullPath
        if ($null -ne $kinds) { return , $kinds }
    } catch {
        Write-Debug "filedo session answer: $($_.Exception.Message)"
    }
    if ($global:FmsGuardState.NoExists) { return $null }
    $utf8 = [Text.UTF8Encoding]::new($false)
    $psi = [Diagnostics.ProcessStartInfo]::new($Exe)
    $itemsFile = $null
    $totalChars = 0
    foreach ($p in $FullPath) { $totalChars += $p.Length }
    $useItemsFile = ($FullPath.Count -gt 200) -or ($totalChars -gt 20000)
    try {
        if ($useItemsFile) {
            $itemsFile = [IO.Path]::Combine([IO.Path]::GetTempPath(), 'fms-guard-items-' + [guid]::NewGuid().ToString('N') + '.txt')
            [IO.File]::WriteAllText($itemsFile, ($FullPath -join "`n"), $utf8)
            foreach ($a in @('exists', '--items-from', $itemsFile, '--json', 'nohist')) { $psi.ArgumentList.Add($a) }
        } else {
            foreach ($a in @('exists') + $FullPath + @('--json', 'nohist')) { $psi.ArgumentList.Add($a) }
        }
        $psi.UseShellExecute = $false
        $psi.CreateNoWindow = $true
        $psi.RedirectStandardOutput = $true
        $psi.StandardOutputEncoding = $utf8
        $process = [Diagnostics.Process]::Start($psi)
        try {
            $text = $process.StandardOutput.ReadToEnd()
            $process.WaitForExit()
            if ($process.ExitCode -ne 0) {
                # An older build without the command: stop asking exists for the rest of this process.
                if ($process.ExitCode -eq 10 -and (Test-FmsGuardUnsupportedCommand $text)) { $global:FmsGuardState.NoExists = $true }
                return $null
            }
        } finally {
            $process.Dispose()
        }
        $rows = @((ConvertFrom-Json -InputObject $text).data.paths)
    } catch {
        return $null
    } finally {
        if ($itemsFile -and [IO.File]::Exists($itemsFile)) {
            [IO.File]::Delete($itemsFile)
        }
    }
    if ($rows.Count -ne $FullPath.Count) { return $null }
    $kinds = [string[]]::new($rows.Count)
    for ($i = 0; $i -lt $rows.Count; $i++) {
        $kind = [string]$rows[$i].kind
        if ($kind -notin 'file', 'folder', 'none') { return $null }
        $kinds[$i] = $kind
    }
    return , $kinds
}

function ConvertTo-FmsGuardEncoding {
    # Maps PowerShell encoding names or [Text.Encoding] instances to FileDO encoding + BOM; $null means native.
    param([object]$Encoding, [switch]$ForWrite)
    if ($null -eq $Encoding) { return $null }
    if ($Encoding -is [Text.Encoding]) {
        $web = $Encoding.WebName.ToLowerInvariant()
        $bom = ($Encoding.GetPreamble().Length -gt 0)
        switch ($web) {
            'utf-8'      { return @{ Name = 'utf-8'; Bom = $bom } }
            'utf-16'     { return @{ Name = 'utf-16le'; Bom = $bom } }
            'utf-16le'   { return @{ Name = 'utf-16le'; Bom = $bom } }
            'utf-16be'   { return @{ Name = 'utf-16be'; Bom = $bom } }
            'iso-8859-1' { return @{ Name = 'iso-8859-1'; Bom = $false } }
            'us-ascii'   { if ($ForWrite) { return $null } else { return @{ Name = 'utf-8'; Bom = $false } } }
            default      { return $null }
        }
    }
    $name = ([string]$Encoding).Trim().ToLowerInvariant()
    switch ($name) {
        'utf8'             { return @{ Name = 'utf-8'; Bom = $false } }
        'utf-8'            { return @{ Name = 'utf-8'; Bom = $false } }
        'utf8nobom'        { return @{ Name = 'utf-8'; Bom = $false } }
        'utf8bom'          { return @{ Name = 'utf-8'; Bom = $true } }
        'unicode'          { return @{ Name = 'utf-16le'; Bom = $true } }
        'utf16'            { return @{ Name = 'utf-16le'; Bom = $true } }
        'utf-16'           { return @{ Name = 'utf-16le'; Bom = $true } }
        'utf16le'          { return @{ Name = 'utf-16le'; Bom = $true } }
        'bigendianunicode' { return @{ Name = 'utf-16be'; Bom = $true } }
        'utf16be'          { return @{ Name = 'utf-16be'; Bom = $true } }
        'utf-16be'         { return @{ Name = 'utf-16be'; Bom = $true } }
        'latin1'           { return @{ Name = 'iso-8859-1'; Bom = $false } }
        'iso-8859-1'       { return @{ Name = 'iso-8859-1'; Bom = $false } }
        default            { return $null }
    }
}

function Invoke-FmsGuardReadText {
    # Returns an array of FileDO read-text part objects in path order, or $null when native must handle it.
    param(
        [string]$Exe,
        [string[]]$FullPath,
        [ValidateSet('text', 'lines')][string]$Only = 'text',
        [bool]$KeepEol = $false,
        [string]$EncodingName = '',
        [long]$Head = 0,
        [long]$Tail = 0
    )
    if ($FullPath.Count -eq 1) {
        try {
            if ($Head -le 0 -and $Tail -le 0) {
                $aheadPart = Get-FmsGuardAheadPart -Exe $Exe -FullPath $FullPath[0] -Only $Only -KeepEol $KeepEol -EncodingName $EncodingName
                if ($null -ne $aheadPart) { return $aheadPart }
            }
            $sessionParts = Get-FmsGuardSessionText -Exe $Exe -FullPath $FullPath -Only $Only -KeepEol $KeepEol -EncodingName $EncodingName -Head $Head -Tail $Tail
            if ($null -ne $sessionParts) { return $sessionParts }
        } catch {
            Write-Debug "filedo session answer: $($_.Exception.Message)"
        }
    }
    if ($global:FmsGuardState.NoReadText) { return $null }
    $utf8 = [Text.UTF8Encoding]::new($false)
    $psi = [Diagnostics.ProcessStartInfo]::new($Exe)
    $itemsFile = $null
    $totalChars = 0
    foreach ($p in $FullPath) { $totalChars += $p.Length }
    $useItemsFile = ($FullPath.Count -gt 200) -or ($totalChars -gt 20000)
    try {
        $psi.ArgumentList.Add('read-text')
        if ($useItemsFile) {
            $itemsFile = [IO.Path]::Combine([IO.Path]::GetTempPath(), 'fms-guard-read-' + [guid]::NewGuid().ToString('N') + '.txt')
            [IO.File]::WriteAllText($itemsFile, ($FullPath -join "`n"), $utf8)
            $psi.ArgumentList.Add('--items-from')
            $psi.ArgumentList.Add($itemsFile)
        } else {
            foreach ($p in $FullPath) { $psi.ArgumentList.Add($p) }
        }
        if ($KeepEol) { $psi.ArgumentList.Add('--keep-eol') }
        $psi.ArgumentList.Add('--only')
        $psi.ArgumentList.Add($Only)
        if ($EncodingName) {
            $psi.ArgumentList.Add('--encoding')
            $psi.ArgumentList.Add($EncodingName)
        }
        if ($Head -gt 0) {
            $psi.ArgumentList.Add('--head')
            $psi.ArgumentList.Add([string]$Head)
        } elseif ($Tail -gt 0) {
            $psi.ArgumentList.Add('--tail')
            $psi.ArgumentList.Add([string]$Tail)
        }
        foreach ($a in @('--max-bytes', '64MB', '--json', 'nohist')) { $psi.ArgumentList.Add($a) }
        $psi.UseShellExecute = $false
        $psi.CreateNoWindow = $true
        $psi.RedirectStandardOutput = $true
        $psi.StandardOutputEncoding = $utf8
        $process = [Diagnostics.Process]::Start($psi)
        try {
            $text = $process.StandardOutput.ReadToEnd()
            $process.WaitForExit()
            if ($process.ExitCode -ne 0) {
                if ($process.ExitCode -eq 10 -and (Test-FmsGuardUnsupportedCommand $text)) { $global:FmsGuardState.NoReadText = $true }
                return $null
            }
        } finally {
            $process.Dispose()
        }
        $data = (ConvertFrom-Json -InputObject $text).data
    } catch {
        return $null
    } finally {
        if ($itemsFile -and [IO.File]::Exists($itemsFile)) {
            [IO.File]::Delete($itemsFile)
        }
    }
    if ($null -eq $data) { return $null }
    $parts = if ($data.PSObject.Properties['parts']) { @($data.parts) } else { @($data) }
    if ($parts.Count -ne $FullPath.Count) { return $null }
    $allowedEnc = @('utf-8', 'utf-16le', 'utf-16be', 'ascii')
    foreach ($part in $parts) {
        if ($part.PSObject.Properties['error'] -and $part.error) { return $null }
        if ($part.PSObject.Properties['hasBroken'] -and $part.hasBroken) { return $null }
        if (-not $EncodingName -and $part.PSObject.Properties['encoding'] -and $part.encoding) {
            $det = ([string]$part.encoding.name).ToLowerInvariant()
            if ($det -notin $allowedEnc) { return $null }
        }
    }
    return , $parts
}

function Get-FmsFileDoContent {
    <#
    .SYNOPSIS
        Get-Content answered by one FileDO read-text call; same output as the cmdlet.
    #>
    [CmdletBinding(DefaultParameterSetName = 'Path')]
    param(
        [Parameter(ParameterSetName = 'Path', Position = 0, ValueFromPipeline)]
        [AllowNull()][AllowEmptyCollection()][AllowEmptyString()][string[]]$Path,
        [Parameter(ParameterSetName = 'Literal', ValueFromPipelineByPropertyName)]
        [Alias('PSPath', 'LP')]
        [AllowNull()][AllowEmptyCollection()][AllowEmptyString()][string[]]$LiteralPath,
        [switch]$Raw,
        [object]$Encoding,
        [Alias('First', 'Head')][long]$TotalCount = -1,
        [Alias('Last')][long]$Tail = -1,
        [long]$ReadCount = 1,
        [string]$Delimiter,
        [switch]$Wait,
        [switch]$AsByteStream,
        [string]$Filter,
        [string[]]$Include,
        [string[]]$Exclude,
        [string]$Stream,
        [switch]$Force
    )
    process {
        $literal = $PSCmdlet.ParameterSetName -eq 'Literal'
        $asked = @(if ($literal) { $LiteralPath } else { $Path })
        $hasCount = $PSBoundParameters.ContainsKey('TotalCount')
        $hasTail = $PSBoundParameters.ContainsKey('Tail')
        $unsupported = $Wait -or $AsByteStream -or $Filter -or $Include -or $Exclude -or $Stream -or $Force -or
            $PSBoundParameters.ContainsKey('ReadCount') -or $PSBoundParameters.ContainsKey('Delimiter') -or
            ($Raw -and ($hasCount -or $hasTail)) -or ($hasCount -and $hasTail) -or
            ($hasCount -and $TotalCount -le 0) -or ($hasTail -and $Tail -le 0)
        $encName = ''
        if (-not $unsupported -and $PSBoundParameters.ContainsKey('Encoding')) {
            $encInfo = ConvertTo-FmsGuardEncoding -Encoding $Encoding
            if ($null -eq $encInfo) { $unsupported = $true } else { $encName = $encInfo.Name }
        }
        if (-not $unsupported -and $asked.Count -gt 0) {
            $exe = Resolve-FmsGuardExe
            if ($exe) {
                $full = @(foreach ($p in $asked) { ConvertTo-FmsGuardFullPath -Path $p -Literal $literal })
                if ($full.Count -eq $asked.Count -and $full -notcontains $null) {
                    $only = if ($Raw) { 'text' } else { 'lines' }
                    $headArg = if ($hasCount) { $TotalCount } else { 0 }
                    $tailArg = if ($hasTail) { $Tail } else { 0 }
                    $parts = @(Invoke-FmsGuardReadText -Exe $exe -FullPath $full -Only $only -KeepEol ([bool]$Raw) -EncodingName $encName -Head $headArg -Tail $tailArg)
                    if ($parts.Count -eq $full.Count -and $null -ne $parts[0]) {
                        foreach ($part in $parts) {
                            if ($Raw) {
                                $t = [string]$part.text
                                # Match Get-Content -Raw: emit nothing (null) for an empty file.
                                if ($t.Length -gt 0) { $t }
                            } else {
                                foreach ($line in @($part.lines)) { [string]$line }
                            }
                        }
                        return
                    }
                }
            }
        }
        Get-Content @PSBoundParameters
    }
}

function Read-FmsFileDoText {
    <#
    .SYNOPSIS
        [IO.File]::ReadAllText answered by FileDO read-text; returns empty string for 0-byte files.
    #>
    param([string]$Path, [Text.Encoding]$Encoding)
    $encName = ''
    $supported = $true
    if ($PSBoundParameters.ContainsKey('Encoding') -and $null -ne $Encoding) {
        $encInfo = ConvertTo-FmsGuardEncoding -Encoding $Encoding
        if ($null -eq $encInfo) { $supported = $false } else { $encName = $encInfo.Name }
    }
    if ($supported) {
        $exe = Resolve-FmsGuardExe
        if ($exe) {
            $full = ConvertTo-FmsGuardFullPath -Path $Path -Literal $true
            if ($full) {
                $parts = @(Invoke-FmsGuardReadText -Exe $exe -FullPath @($full) -Only 'text' -KeepEol $true -EncodingName $encName)
                if ($parts.Count -eq 1 -and $null -ne $parts[0]) { return [string]$parts[0].text }
            }
        }
    }
    if ($PSBoundParameters.ContainsKey('Encoding') -and $null -ne $Encoding) {
        return [IO.File]::ReadAllText($Path, $Encoding)
    }
    return [IO.File]::ReadAllText($Path)
}

function Read-FmsFileDoLines {
    <#
    .SYNOPSIS
        [IO.File]::ReadAllLines answered by FileDO read-text; preserves string[] return shape.
    #>
    param([string]$Path, [Text.Encoding]$Encoding)
    $encName = ''
    $supported = $true
    if ($PSBoundParameters.ContainsKey('Encoding') -and $null -ne $Encoding) {
        $encInfo = ConvertTo-FmsGuardEncoding -Encoding $Encoding
        if ($null -eq $encInfo) { $supported = $false } else { $encName = $encInfo.Name }
    }
    if ($supported) {
        $exe = Resolve-FmsGuardExe
        if ($exe) {
            $full = ConvertTo-FmsGuardFullPath -Path $Path -Literal $true
            if ($full) {
                $parts = @(Invoke-FmsGuardReadText -Exe $exe -FullPath @($full) -Only 'lines' -KeepEol $false -EncodingName $encName)
                if ($parts.Count -eq 1 -and $null -ne $parts[0]) { return [string[]]@($parts[0].lines) }
            }
        }
    }
    if ($PSBoundParameters.ContainsKey('Encoding') -and $null -ne $Encoding) {
        return [IO.File]::ReadAllLines($Path, $Encoding)
    }
    return [IO.File]::ReadAllLines($Path)
}

function Invoke-FmsGuardWriteText {
    # Writes exact text to one file via `filedo write-text --stdin`; returns $true on exit 0.
    param(
        [string]$Exe,
        [string]$FullPath,
        [string]$Content,
        [switch]$Append,
        [string]$EncodingName = 'utf-8',
        [bool]$Bom = $false,
        [switch]$Base64
    )
    if ($global:FmsGuardState.NoWriteText) { return $false }
    $utf8 = [Text.UTF8Encoding]::new($false)
    $psi = [Diagnostics.ProcessStartInfo]::new($Exe)
    $psi.ArgumentList.Add('write-text')
    $psi.ArgumentList.Add($FullPath)
    $psi.ArgumentList.Add('--stdin')
    $psi.ArgumentList.Add($(if ($Append) { '--append' } else { '--replace' }))
    if ($Base64) {
        $psi.ArgumentList.Add('--base64')
    } else {
        $psi.ArgumentList.Add('--encoding')
        $psi.ArgumentList.Add($EncodingName)
    }
    if (-not $Base64 -and $Bom -and -not $Append -and $EncodingName -in 'utf-8', 'utf-16le', 'utf-16be') {
        $psi.ArgumentList.Add('--bom')
    }
    $psi.ArgumentList.Add('--json')
    $psi.ArgumentList.Add('nohist')
    $psi.UseShellExecute = $false
    $psi.CreateNoWindow = $true
    $psi.RedirectStandardInput = $true
    $psi.RedirectStandardOutput = $true
    $psi.StandardOutputEncoding = $utf8
    try {
        $process = [Diagnostics.Process]::Start($psi)
        try {
            if (-not [string]::IsNullOrEmpty($Content)) {
                $bytes = $utf8.GetBytes($Content)
                $process.StandardInput.BaseStream.Write($bytes, 0, $bytes.Length)
            }
            $process.StandardInput.Close()
            $text = $process.StandardOutput.ReadToEnd()
            $process.WaitForExit()
            if ($process.ExitCode -ne 0) {
                if ($process.ExitCode -eq 10 -and (Test-FmsGuardUnsupportedCommand $text)) { $global:FmsGuardState.NoWriteText = $true }
                return $false
            }
            return $true
        } finally {
            $process.Dispose()
        }
    } catch {
        return $false
    }
}

function Invoke-FmsGuardMkdir {
    # Creates one or more directories via `filedo mkdir --no-undo`; returns reply data or $null.
    param([string]$Exe, [string[]]$FullPath)
    if ($global:FmsGuardState.NoMkdir) { return $null }
    $utf8 = [Text.UTF8Encoding]::new($false)
    $psi = [Diagnostics.ProcessStartInfo]::new($Exe)
    $psi.ArgumentList.Add('mkdir')
    foreach ($p in $FullPath) { $psi.ArgumentList.Add($p) }
    $psi.ArgumentList.Add('--no-undo')
    $psi.ArgumentList.Add('--json')
    $psi.ArgumentList.Add('nohist')
    $psi.UseShellExecute = $false
    $psi.CreateNoWindow = $true
    $psi.RedirectStandardOutput = $true
    $psi.StandardOutputEncoding = $utf8
    try {
        $process = [Diagnostics.Process]::Start($psi)
        try {
            $text = $process.StandardOutput.ReadToEnd()
            $process.WaitForExit()
            if ($process.ExitCode -ne 0) {
                if ($process.ExitCode -eq 10 -and (Test-FmsGuardUnsupportedCommand $text)) { $global:FmsGuardState.NoMkdir = $true }
                return $null
            }
        } finally {
            $process.Dispose()
        }
        return (ConvertFrom-Json -InputObject $text).data
    } catch {
        return $null
    }
}

function Format-FmsGuardContentPayload {
    param([System.Collections.Generic.List[object]]$Items, [bool]$NoNewline)
    $strs = [System.Collections.Generic.List[string]]::new()
    foreach ($item in $Items) {
        if ($null -eq $item) { continue }
        if ($item -is [System.Array] -and -not ($item -is [byte[]])) {
            foreach ($sub in $item) {
                if ($null -ne $sub) { $strs.Add([string]$sub) }
            }
        } else {
            $strs.Add([string]$item)
        }
    }
    if ($strs.Count -eq 0) { return '' }
    if ($NoNewline) { return [string]::Concat($strs) }
    return (($strs -join [Environment]::NewLine) + [Environment]::NewLine)
}

function Invoke-FmsGuardContentWrite {
    param(
        [hashtable]$BoundParams,
        [string]$ParamSet,
        [string[]]$Asked,
        [System.Collections.Generic.List[object]]$Items,
        [object]$Encoding,
        [bool]$HasEncoding,
        [bool]$NoNewline,
        [bool]$PassThru,
        [bool]$Append,
        [bool]$Unsupported
    )
    $literal = ($ParamSet -eq 'Literal')
    $encName = 'utf-8'
    $bom = $false
    if (-not $Unsupported -and $HasEncoding) {
        $encInfo = ConvertTo-FmsGuardEncoding -Encoding $Encoding -ForWrite
        if ($null -eq $encInfo) { $Unsupported = $true }
        else { $encName = $encInfo.Name; $bom = [bool]$encInfo.Bom }
    }
    if (-not $Unsupported -and $Asked.Count -eq 1) {
        $exe = Resolve-FmsGuardExe
        if ($exe) {
            $full = ConvertTo-FmsGuardFullPath -Path $Asked[0] -Literal $literal
            if ($full) {
                $payload = Format-FmsGuardContentPayload -Items $Items -NoNewline $NoNewline
                if (Invoke-FmsGuardWriteText -Exe $exe -FullPath $full -Content $payload -Append:$Append -EncodingName $encName -Bom $bom) {
                    if ($PassThru) { foreach ($item in $Items) { $item } }
                    return
                }
            }
        }
    }
    $native = @{}
    foreach ($k in $BoundParams.Keys) { $native[$k] = $BoundParams[$k] }
    if ($Items.Count -gt 0 -and -not $native.ContainsKey('Value')) {
        $native['Value'] = $Items.ToArray()
    }
    if ($Append) { Add-Content @native } else { Set-Content @native }
}

function Set-FmsFileDoContent {
    <#
    .SYNOPSIS
        Set-Content answered by FileDO write-text --stdin --replace.
    #>
    [CmdletBinding(DefaultParameterSetName = 'Path', SupportsShouldProcess)]
    param(
        [Parameter(ParameterSetName = 'Path', Position = 0)]
        [AllowNull()][AllowEmptyCollection()][AllowEmptyString()][string[]]$Path,
        [Parameter(ParameterSetName = 'Literal')]
        [Alias('PSPath', 'LP')]
        [AllowNull()][AllowEmptyCollection()][AllowEmptyString()][string[]]$LiteralPath,
        [Parameter(Position = 1, ValueFromPipeline)]
        [AllowNull()][AllowEmptyCollection()][AllowEmptyString()][object[]]$Value,
        [object]$Encoding,
        [switch]$NoNewline,
        [switch]$PassThru,
        [switch]$Force,
        [switch]$AsByteStream,
        [string]$Filter,
        [string[]]$Include,
        [string[]]$Exclude,
        [string]$Stream
    )
    begin {
        $items = [System.Collections.Generic.List[object]]::new()
        $hasVal = $PSBoundParameters.ContainsKey('Value')
        $hasEnc = $PSBoundParameters.ContainsKey('Encoding')
    }
    process {
        if ($PSBoundParameters.ContainsKey('Value') -and $null -ne $Value) {
            foreach ($v in $Value) { $items.Add($v) }
        }
    }
    end {
        $asked = @(if ($PSCmdlet.ParameterSetName -eq 'Literal') { $LiteralPath } else { $Path })
        $unsupported = $Force -or $AsByteStream -or $Filter -or $Include -or $Exclude -or $Stream -or
            $PSBoundParameters.ContainsKey('WhatIf') -or $PSBoundParameters.ContainsKey('Confirm')
        if (-not $unsupported -and -not $hasVal -and $items.Count -eq 0) {
            $unsupported = $false
        }
        Invoke-FmsGuardContentWrite -BoundParams $PSBoundParameters -ParamSet $PSCmdlet.ParameterSetName `
            -Asked $asked -Items $items -Encoding $Encoding -HasEncoding $hasEnc `
            -NoNewline ([bool]$NoNewline) -PassThru ([bool]$PassThru) -Append $false -Unsupported $unsupported
    }
}

function Add-FmsFileDoContent {
    <#
    .SYNOPSIS
        Add-Content answered by FileDO write-text --stdin --append.
    #>
    [CmdletBinding(DefaultParameterSetName = 'Path', SupportsShouldProcess)]
    param(
        [Parameter(ParameterSetName = 'Path', Position = 0)]
        [AllowNull()][AllowEmptyCollection()][AllowEmptyString()][string[]]$Path,
        [Parameter(ParameterSetName = 'Literal')]
        [Alias('PSPath', 'LP')]
        [AllowNull()][AllowEmptyCollection()][AllowEmptyString()][string[]]$LiteralPath,
        [Parameter(Position = 1, ValueFromPipeline)]
        [AllowNull()][AllowEmptyCollection()][AllowEmptyString()][object[]]$Value,
        [object]$Encoding,
        [switch]$NoNewline,
        [switch]$PassThru,
        [switch]$Force,
        [switch]$AsByteStream,
        [string]$Filter,
        [string[]]$Include,
        [string[]]$Exclude,
        [string]$Stream
    )
    begin {
        $items = [System.Collections.Generic.List[object]]::new()
        $hasEnc = $PSBoundParameters.ContainsKey('Encoding')
    }
    process {
        if ($PSBoundParameters.ContainsKey('Value') -and $null -ne $Value) {
            foreach ($v in $Value) { $items.Add($v) }
        }
    }
    end {
        $asked = @(if ($PSCmdlet.ParameterSetName -eq 'Literal') { $LiteralPath } else { $Path })
        $unsupported = $Force -or $AsByteStream -or $Filter -or $Include -or $Exclude -or $Stream -or
            $PSBoundParameters.ContainsKey('WhatIf') -or $PSBoundParameters.ContainsKey('Confirm')
        Invoke-FmsGuardContentWrite -BoundParams $PSBoundParameters -ParamSet $PSCmdlet.ParameterSetName `
            -Asked $asked -Items $items -Encoding $Encoding -HasEncoding $hasEnc `
            -NoNewline ([bool]$NoNewline) -PassThru ([bool]$PassThru) -Append $true -Unsupported $unsupported
    }
}

function Write-FmsFileDoText {
    <#
    .SYNOPSIS
        [IO.File]::WriteAllText answered by FileDO write-text --stdin --replace.
    #>
    param([string]$Path, [string]$Content, [Text.Encoding]$Encoding)
    $encName = 'utf-8'
    $bom = $false
    $supported = $true
    if ($PSBoundParameters.ContainsKey('Encoding') -and $null -ne $Encoding) {
        $encInfo = ConvertTo-FmsGuardEncoding -Encoding $Encoding -ForWrite
        if ($null -eq $encInfo) { $supported = $false }
        else { $encName = $encInfo.Name; $bom = [bool]$encInfo.Bom }
    }
    if ($supported) {
        $exe = Resolve-FmsGuardExe
        if ($exe) {
            $full = ConvertTo-FmsGuardFullPath -Path $Path -Literal $true
            if ($full -and (Invoke-FmsGuardWriteText -Exe $exe -FullPath $full -Content $Content -EncodingName $encName -Bom $bom)) {
                return
            }
        }
    }
    if ($PSBoundParameters.ContainsKey('Encoding') -and $null -ne $Encoding) {
        [IO.File]::WriteAllText($Path, $Content, $Encoding)
    } else {
        [IO.File]::WriteAllText($Path, $Content)
    }
}

function Add-FmsFileDoAppendedText {
    <#
    .SYNOPSIS
        [IO.File]::AppendAllText answered by FileDO write-text --stdin --append.
    #>
    param([string]$Path, [string]$Content, [Text.Encoding]$Encoding)
    $encName = 'utf-8'
    $supported = $true
    if ($PSBoundParameters.ContainsKey('Encoding') -and $null -ne $Encoding) {
        $encInfo = ConvertTo-FmsGuardEncoding -Encoding $Encoding -ForWrite
        if ($null -eq $encInfo) { $supported = $false }
        else { $encName = $encInfo.Name }
    }
    if ($supported) {
        $exe = Resolve-FmsGuardExe
        if ($exe) {
            $full = ConvertTo-FmsGuardFullPath -Path $Path -Literal $true
            if ($full -and (Invoke-FmsGuardWriteText -Exe $exe -FullPath $full -Content $Content -Append -EncodingName $encName)) {
                return
            }
        }
    }
    if ($PSBoundParameters.ContainsKey('Encoding') -and $null -ne $Encoding) {
        [IO.File]::AppendAllText($Path, $Content, $Encoding)
    } else {
        [IO.File]::AppendAllText($Path, $Content)
    }
}

function Write-FmsFileDoLines {
    <#
    .SYNOPSIS
        [IO.File]::WriteAllLines answered by FileDO write-text; every line, the last one too, ends in a line break.
    #>
    param([string]$Path, [AllowNull()][AllowEmptyCollection()][AllowEmptyString()][string[]]$Lines, [Text.Encoding]$Encoding)
    $list = @($Lines)
    $content = if ($list.Count) { ($list -join [Environment]::NewLine) + [Environment]::NewLine } else { '' }
    if ($null -ne $Encoding) { Write-FmsFileDoText -Path $Path -Content $content -Encoding $Encoding }
    else { Write-FmsFileDoText -Path $Path -Content $content }
}

function Write-FmsFileDoBytes {
    <#
    .SYNOPSIS
        [IO.File]::WriteAllBytes answered by FileDO write-text --base64.
    #>
    param([string]$Path, [AllowEmptyCollection()][byte[]]$Bytes)
    $exe = if ($null -ne $Bytes) { Resolve-FmsGuardExe }
    $full = if ($exe) { ConvertTo-FmsGuardFullPath -Path $Path -Literal $true }
    if ($full -and (Invoke-FmsGuardWriteText -Exe $exe -FullPath $full -Content ([Convert]::ToBase64String($Bytes)) -Base64)) { return }
    [IO.File]::WriteAllBytes($Path, $Bytes)
}

function Find-FmsFileDoProgram {
    <#
    .SYNOPSIS
        Get-Command <program> answered by `filedo query path`: the same command objects, in the order of PATH.
    .DESCRIPTION
        FileDO names the file, Get-Command turns that one path into its usual object. A function or alias of that name,
        a path, a wildcard and a name FileDO does not find go to Get-Command, which alone knows the session's commands.
    #>
    [CmdletBinding()]
    param(
        [Parameter(Mandatory, Position = 0)][AllowNull()][AllowEmptyString()][string]$Name,
        [System.Management.Automation.CommandTypes]$CommandType,
        [switch]$All
    )
    $plain = $Name -and $Name.IndexOfAny([char[]]'\/:*?[') -lt 0 -and
        (-not $PSBoundParameters.ContainsKey('CommandType') -or $CommandType -eq 'Application') -and
        ($CommandType -eq 'Application' -or -not (Get-Command -Name $Name -CommandType Alias, Function, Cmdlet -ErrorAction Ignore))
    $exe = if ($plain -and -not $global:FmsGuardState.NoQueryPath) { Resolve-FmsGuardExe }
    if ($exe) {
        try {
            $once = Invoke-FmsGuardOnce -Exe $exe -Arguments @('query', 'path', $Name, '--json', 'nohist')
            if ($once.ExitCode -eq 0) {
                # One name is answered in `data` itself, several in `data.programs`.
                $data = (ConvertFrom-Json -InputObject $once.Text).data
                $row = if ($data.PSObject.Properties['programs']) { @($data.programs)[0] } else { $data }
                $found = @(if ($row.PSObject.Properties['matches']) { $row.matches | ForEach-Object { [string]$_.path } })
                if ($found.Count) {
                    $chosen = if ($All) { $found } else { $found[0] }
                    $commands = @(foreach ($path in $chosen) { Get-Command -Name $path -CommandType Application -ErrorAction Ignore })
                    if ($commands.Count -eq @($chosen).Count) { return $commands }
                }
            } elseif ($once.ExitCode -eq 10 -and (Test-FmsGuardUnsupportedCommand $once.Text)) { $global:FmsGuardState.NoQueryPath = $true }
        } catch {
            Write-Debug "filedo query path: $($_.Exception.Message)"
        }
    }
    Get-Command @PSBoundParameters
}

function New-FmsFileDoItem {
    <#
    .SYNOPSIS
        New-Item -ItemType Directory answered by FileDO mkdir --no-undo; other types fall back.
    #>
    [CmdletBinding(DefaultParameterSetName = 'Path', SupportsShouldProcess)]
    param(
        [Parameter(ParameterSetName = 'Path', Position = 0, ValueFromPipelineByPropertyName)]
        [string[]]$Path,
        [Parameter(ParameterSetName = 'Name', Position = 0, ValueFromPipelineByPropertyName)]
        [string]$Name,
        [Alias('Type')][string]$ItemType,
        [object]$Value,
        [object]$Target,
        [switch]$Force
    )
    $isDir = $ItemType -and ($ItemType.Trim().ToLowerInvariant() -in 'directory', 'dir')
    $unsupported = (-not $isDir) -or
        $PSBoundParameters.ContainsKey('Value') -or
        $PSBoundParameters.ContainsKey('Target') -or
        $PSBoundParameters.ContainsKey('WhatIf') -or
        $PSBoundParameters.ContainsKey('Confirm') -or
        ($PSCmdlet.ParameterSetName -ne 'Path') -or
        ($null -eq $Path -or $Path.Count -eq 0)
    if (-not $unsupported) {
        $exe = Resolve-FmsGuardExe
        if ($exe) {
            $full = @(foreach ($p in $Path) { ConvertTo-FmsGuardFullPath -Path $p -Literal $true })
            if ($full.Count -eq $Path.Count -and $full -notcontains $null) {
                # Without -Force, New-Item throws if any target already exists; let the cmdlet throw.
                $anyExisting = $false
                if (-not $Force) {
                    $kinds = Get-FmsGuardKinds -Exe $exe -FullPath $full
                    if ($null -eq $kinds) { $anyExisting = $true }
                    else { foreach ($k in $kinds) { if ($k -ne 'none') { $anyExisting = $true; break } } }
                }
                if (-not $anyExisting) {
                    $data = Invoke-FmsGuardMkdir -Exe $exe -FullPath $full
                    if ($null -ne $data) {
                        foreach ($fp in $full) { [IO.DirectoryInfo]::new($fp) }
                        return
                    }
                }
            }
        }
    }
    New-Item @PSBoundParameters
}

function Test-FmsFileDoPath {
    <#
    .SYNOPSIS
        Test-Path answered by one FileDO call; same output as the cmdlet.
    #>
    [CmdletBinding(DefaultParameterSetName = 'Path')]
    param(
        [Parameter(ParameterSetName = 'Path', Position = 0, ValueFromPipeline)]
        [AllowNull()][AllowEmptyCollection()][AllowEmptyString()][string[]]$Path,
        [Parameter(ParameterSetName = 'Literal', ValueFromPipelineByPropertyName)]
        [Alias('PSPath', 'LP')]
        [AllowNull()][AllowEmptyCollection()][AllowEmptyString()][string[]]$LiteralPath,
        [ValidateSet('Any', 'Container', 'Leaf')][string]$PathType = 'Any',
        [switch]$IsValid,
        [string]$Filter,
        [string[]]$Include,
        [string[]]$Exclude,
        [datetime]$NewerThan,
        [datetime]$OlderThan
    )
    process {
        $literal = $PSCmdlet.ParameterSetName -eq 'Literal'
        $asked = @(if ($literal) { $LiteralPath } else { $Path })
        $plain = -not ($IsValid -or $Filter -or $Include -or $Exclude -or
            $PSBoundParameters.ContainsKey('NewerThan') -or $PSBoundParameters.ContainsKey('OlderThan'))
        if ($plain -and $asked.Count -gt 0) {
            $exe = Resolve-FmsGuardExe
            if ($exe) {
                $full = @(foreach ($p in $asked) { ConvertTo-FmsGuardFullPath -Path $p -Literal $literal })
                if ($full.Count -eq $asked.Count -and $full -notcontains $null) {
                    $kinds = Get-FmsGuardKinds -Exe $exe -FullPath $full
                    if ($null -ne $kinds) {
                        foreach ($kind in $kinds) {
                            switch ($PathType) {
                                'Leaf' { $kind -eq 'file' }
                                'Container' { $kind -eq 'folder' }
                                default { $kind -ne 'none' }
                            }
                        }
                        return
                    }
                }
            }
        }
        Test-Path @PSBoundParameters
    }
}

function Invoke-FmsGuardOnce {
    # One filedo process. Not `& $exe`: that would overwrite the caller's $LASTEXITCODE.
    param([string]$Exe, [string[]]$Arguments)
    $psi = [Diagnostics.ProcessStartInfo]::new($Exe)
    foreach ($a in $Arguments) { $psi.ArgumentList.Add($a) }
    $psi.UseShellExecute = $false
    $psi.CreateNoWindow = $true
    $psi.RedirectStandardOutput = $true
    $psi.StandardOutputEncoding = [Text.UTF8Encoding]::new($false)
    $process = [Diagnostics.Process]::Start($psi)
    try {
        $text = $process.StandardOutput.ReadToEnd()
        $process.WaitForExit()
        return [pscustomobject]@{ ExitCode = $process.ExitCode; Text = $text }
    } finally {
        $process.Dispose()
    }
}

function Get-FmsFileDoItemFact {
    <#
    .SYNOPSIS
        Length, LastWriteTime and LastWriteTimeUtc of one file from `filedo exists`; anything but an existing file
        goes to Get-Item, which answers or fails as it always did.
    #>
    [CmdletBinding(DefaultParameterSetName = 'Path')]
    param(
        [Parameter(Mandatory, ParameterSetName = 'Path', Position = 0)][string]$Path,
        [Parameter(Mandatory, ParameterSetName = 'Literal')][Alias('PSPath', 'LP')][string]$LiteralPath,
        [switch]$Force
    )
    $literal = $PSCmdlet.ParameterSetName -eq 'Literal'
    $exe = Resolve-FmsGuardExe
    $full = if ($exe) { ConvertTo-FmsGuardFullPath -Path $(if ($literal) { $LiteralPath } else { $Path }) -Literal $literal }
    if ($full) {
        try {
            $answer = Invoke-FmsGuardSession -Exe $exe -Tool 'exists' -ArgumentsJson ('{"paths":' + [Text.Json.JsonSerializer]::Serialize([string[]]@($full), [string[]]) + '}')
            $data = $null
            if ($answer) {
                $data = (ConvertFrom-Json -InputObject $answer).result.structuredContent.data
            } else {
                $once = Invoke-FmsGuardOnce -Exe $exe -Arguments @('exists', $full, '--json', 'nohist')
                if ($once.ExitCode -eq 0) { $data = (ConvertFrom-Json -InputObject $once.Text).data }
            }
            $row = if ($data) { @($data.paths)[0] }
            if ($row -and $row.kind -eq 'file') {
                $stamp = $row.modTime
                $utc = if ($stamp -is [datetime]) { $stamp.ToUniversalTime() } else { [DateTimeOffset]::Parse([string]$stamp, [cultureinfo]::InvariantCulture).UtcDateTime }
                return [pscustomobject]@{ Length = [long]$row.sizeBytes; LastWriteTime = $utc.ToLocalTime(); LastWriteTimeUtc = $utc }
            }
        } catch {
            Write-Debug "filedo exists: $($_.Exception.Message)"
        }
    }
    Get-Item @PSBoundParameters
}

function Set-FmsFileDoFileTime {
    # (Get-Item x).LastWriteTime[Utc] = t answered by `filedo touch`, which keeps the 100 ns part of a UTC stamp.
    [CmdletBinding(DefaultParameterSetName = 'Path')]
    param(
        [Parameter(Mandatory, ParameterSetName = 'Path', Position = 0)][string]$Path,
        [Parameter(Mandatory, ParameterSetName = 'Literal')][Alias('PSPath', 'LP')][string]$LiteralPath,
        [Parameter(Mandatory)][datetime]$Time,
        [switch]$Utc,
        [switch]$Force
    )
    $literal = $PSCmdlet.ParameterSetName -eq 'Literal'
    # A time of no stated kind is read as .NET reads it: UTC for the Utc property, local for the other.
    if ($Time.Kind -eq 'Unspecified') { $Time = [datetime]::SpecifyKind($Time, $(if ($Utc) { 'Utc' } else { 'Local' })) }
    $exe = Resolve-FmsGuardExe
    $full = if ($exe) { ConvertTo-FmsGuardFullPath -Path $(if ($literal) { $LiteralPath } else { $Path }) -Literal $literal }
    if ($full -and $full -notmatch '[*?]' -and ([IO.File]::Exists($full) -or [IO.Directory]::Exists($full))) {
        $once = Invoke-FmsGuardOnce -Exe $exe -Arguments @('touch', $full, '--date', $Time.ToUniversalTime().ToString('o'), '--modified', '--no-undo', '--json', 'nohist')
        if ($once.ExitCode -eq 0) { return }
    }
    $item = if ($literal) { Get-Item -LiteralPath $LiteralPath -Force:$Force } else { Get-Item -Path $Path -Force:$Force }
    if ($item) { $item.LastWriteTimeUtc = $Time.ToUniversalTime() }
}

function Save-FmsFileDoUrl {
    <#
    .SYNOPSIS
        Invoke-WebRequest -OutFile answered by `filedo fetch get`; a refusal or an HTTP failure goes to the cmdlet,
        whose error the caller already handles.
    #>
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Uri,
        [Parameter(Mandatory)][string]$OutFile,
        [int]$TimeoutSec = 0,
        [int]$MaximumRedirection = -1,
        [switch]$UseBasicParsing
    )
    $exe = Resolve-FmsGuardExe
    $full = if ($exe -and -not $global:FmsGuardState.NoFetch -and $Uri -match '^https?://') { ConvertTo-FmsGuardFullPath -Path $OutFile -Literal $true }
    if ($full) {
        $arguments = @('fetch', 'get', $Uri, $full, '--replace', '--json', 'nohist')
        if ($TimeoutSec -gt 0) { $arguments += @('--timeout', "${TimeoutSec}s") }
        if ($MaximumRedirection -ge 0) { $arguments += @('--max-redirects', "$MaximumRedirection") }
        $once = Invoke-FmsGuardOnce -Exe $exe -Arguments $arguments
        if ($once.ExitCode -eq 0 -and [IO.File]::Exists($full)) { return }
        if ($once.ExitCode -eq 10 -and (Test-FmsGuardUnsupportedCommand $once.Text)) { $global:FmsGuardState.NoFetch = $true }
    }
    Invoke-WebRequest @PSBoundParameters
}
