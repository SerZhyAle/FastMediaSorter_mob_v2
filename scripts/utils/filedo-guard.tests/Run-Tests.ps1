<#
.SYNOPSIS
    Test-FmsFileDoPath answers as Test-Path does, through FileDO and natively (FMSAND-6003).

.DESCRIPTION
    Exit codes: 0 all forms equal, 1 at least one form differs.

.EXAMPLE
    pwsh -NoProfile -File scripts/utils/filedo-guard.tests/Run-Tests.ps1
#>
[CmdletBinding()]
param([string]$Library = (Join-Path $PSScriptRoot '..\filedo-guard.ps1'))

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
. $Library

$sandbox = Join-Path ([IO.Path]::GetTempPath()) ('fms-guard-' + [guid]::NewGuid().ToString('N'))
$null = New-Item -ItemType Directory -Path (Join-Path $sandbox 'dir with space\ключ') -Force
Set-Content -LiteralPath (Join-Path $sandbox 'a.txt') -Value 'x'
Set-Content -LiteralPath (Join-Path $sandbox 'br[1].txt') -Value 'x'
Push-Location -LiteralPath $sandbox

$cases = [ordered]@{
    'file'              = @{ LiteralPath = (Join-Path $sandbox 'a.txt') }
    'file as leaf'      = @{ LiteralPath = (Join-Path $sandbox 'a.txt'); PathType = 'Leaf' }
    'file as container' = @{ LiteralPath = (Join-Path $sandbox 'a.txt'); PathType = 'Container' }
    'folder as leaf'    = @{ LiteralPath = (Join-Path $sandbox 'dir with space'); PathType = 'Leaf' }
    'folder'            = @{ LiteralPath = (Join-Path $sandbox 'dir with space\ключ'); PathType = 'Container' }
    'missing'           = @{ LiteralPath = (Join-Path $sandbox 'no\such') }
    'relative'          = @{ Path = 'a.txt' }
    'relative missing'  = @{ Path = '.\none.txt' }
    'literal brackets'  = @{ LiteralPath = (Join-Path $sandbox 'br[1].txt') }
    'wildcard'          = @{ Path = (Join-Path $sandbox '*.txt') }
    'trailing slash'    = @{ LiteralPath = ($sandbox + '\') ; PathType = 'Container' }
    'file with slash'   = @{ LiteralPath = (Join-Path $sandbox 'a.txt\') }
    'many'              = @{ LiteralPath = [string[]]@((Join-Path $sandbox 'a.txt'), (Join-Path $sandbox 'no'), $sandbox) }
    'env drive'         = @{ Path = 'env:PATH' }
    'function drive'    = @{ Path = 'function:Test-FmsFileDoPath' }
    'empty string'      = @{ LiteralPath = '' }
    'drive root'        = @{ LiteralPath = 'C:\' }
    'missing drive'     = @{ LiteralPath = 'Q:\nothing' }
}

# Read fixtures for Step 05.1 fidelity checks.
$rEmpty = Join-Path $sandbox 'r-empty.txt'
$rCrlf  = Join-Path $sandbox 'r-crlf.txt'
$rLf    = Join-Path $sandbox 'r-lf.txt'
$rBom   = Join-Path $sandbox 'r-bom.txt'
$rOnlyN = Join-Path $sandbox 'r-onlynl.txt'
$rU16   = Join-Path $sandbox 'r-u16.txt'
$rMiss  = Join-Path $sandbox 'r-missing.txt'
[IO.File]::WriteAllBytes($rEmpty, [byte[]]@())
[IO.File]::WriteAllBytes($rCrlf, [Text.UTF8Encoding]::new($false).GetBytes("alpha`r`nпривет`r`n"))
[IO.File]::WriteAllBytes($rLf, [Text.UTF8Encoding]::new($false).GetBytes("l1`nl2`nl3`nl4`n"))
[IO.File]::WriteAllBytes($rBom, [Text.UTF8Encoding]::new($true).GetBytes("bom-привет`n"))
[IO.File]::WriteAllBytes($rOnlyN, [Text.UTF8Encoding]::new($false).GetBytes("`n"))
[IO.File]::WriteAllBytes($rU16, [Text.UnicodeEncoding]::new($false, $true).GetBytes("u16`r`nline2"))

$readCases = [ordered]@{
    'empty raw'        = @{ LiteralPath = $rEmpty; Raw = $true }
    'empty lines'      = @{ LiteralPath = $rEmpty }
    'crlf raw'         = @{ LiteralPath = $rCrlf; Raw = $true }
    'crlf lines'       = @{ LiteralPath = $rCrlf }
    'lf raw'           = @{ LiteralPath = $rLf; Raw = $true }
    'lf head 2'        = @{ LiteralPath = $rLf; TotalCount = 2 }
    'lf tail 2'        = @{ LiteralPath = $rLf; Tail = 2 }
    'bom raw'          = @{ LiteralPath = $rBom; Raw = $true; Encoding = 'UTF8BOM' }
    'bom lines'        = @{ LiteralPath = $rBom; Encoding = 'UTF8' }
    'onlynl raw'       = @{ LiteralPath = $rOnlyN; Raw = $true }
    'onlynl lines'     = @{ LiteralPath = $rOnlyN }
    'u16 raw'          = @{ LiteralPath = $rU16; Raw = $true; Encoding = 'Unicode' }
    'u16 lines'        = @{ LiteralPath = $rU16; Encoding = 'Unicode' }
    'multi raw'        = @{ LiteralPath = [string[]]@($rCrlf, $rBom); Raw = $true }
    'multi lines'      = @{ LiteralPath = [string[]]@($rCrlf, $rLf) }
    'wildcard fallback'= @{ Path = (Join-Path $sandbox 'r-*.txt'); TotalCount = 1 }
    'missing throws'   = @{ LiteralPath = $rMiss; Raw = $true }
}

function Get-Answer([scriptblock]$Call) {
    try { return (@(& $Call) -join ',') } catch { return 'throws' }
}

function Get-ExactAnswer([scriptblock]$Call) {
    try {
        $v = @(& $Call)
        return ('OK:' + $v.Count + ':' + ($v -join "`u{0}"))
    } catch {
        return 'THROWS'
    }
}

$child0 = (Get-Process -Id $PID).Path
$failed = 0
$disable = $env:FILEDO_CLI_DISABLE
try {
    foreach ($way in 'filedo', 'native') {
        $env:FILEDO_CLI_DISABLE = if ($way -eq 'native') { '1' } else { $null }
        foreach ($name in $cases.Keys) {
            $p = $cases[$name]
            $want = Get-Answer { Test-Path @p 2>$null }
            $got = Get-Answer { Test-FmsFileDoPath @p 2>$null }
            if ($want -ne $got) { $failed++; Write-Host "FAIL [$way] $name : cmdlet '$want', guard '$got'" }
        }
        $piped = Get-Answer { 'a.txt', 'none' | Test-FmsFileDoPath }
        if ($piped -ne 'True,False') { $failed++; Write-Host "FAIL [$way] pipeline: '$piped'" }

        foreach ($name in $readCases.Keys) {
            $p = $readCases[$name]
            $want = Get-ExactAnswer { Get-Content @p 2>$null }
            $got = Get-ExactAnswer { Get-FmsFileDoContent @p 2>$null }
            if ($want -cne $got) { $failed++; Write-Host "FAIL [$way] read '$name' : cmdlet '$want', guard '$got'" }
        }
        # IO ReadAllText / ReadAllLines exact parity
        foreach ($rf in $rEmpty, $rCrlf, $rLf, $rBom, $rOnlyN, $rU16) {
            $wantT = [IO.File]::ReadAllText($rf)
            $gotT = Read-FmsFileDoText $rf
            if ($wantT -cne $gotT) { $failed++; Write-Host "FAIL [$way] ReadAllText '$rf'" }
            $wantL = @([IO.File]::ReadAllLines($rf))
            $gotL = @(Read-FmsFileDoLines $rf)
            if (($wantL -join "`u{0}") -cne ($gotL -join "`u{0}") -or $wantL.Count -ne $gotL.Count) {
                $failed++; Write-Host "FAIL [$way] ReadAllLines '$rf'"
            }
        }

        # Step 05.2 write / append / mkdir byte-level fidelity
        $wCases = @(
            @{ Name = 'str';      Value = 'привет';             NoNewline = $false; Encoding = 'UTF8' }
            @{ Name = 'str-nn';   Value = 'привет';             NoNewline = $true;  Encoding = 'UTF8' }
            @{ Name = 'arr';      Value = @('a', 'b');          NoNewline = $false; Encoding = 'UTF8' }
            @{ Name = 'arr-nn';   Value = @('a', 'b');          NoNewline = $true;  Encoding = 'UTF8' }
            @{ Name = 'empty';    Value = '';                   NoNewline = $false; Encoding = 'UTF8' }
            @{ Name = 'empty-nn'; Value = '';                   NoNewline = $true;  Encoding = 'UTF8' }
            @{ Name = 'bom';      Value = 'bom';                NoNewline = $false; Encoding = 'UTF8BOM' }
        )
        foreach ($wc in $wCases) {
            $wp1 = Join-Path $sandbox "w-nat-$way-$($wc.Name).txt"
            $wp2 = Join-Path $sandbox "w-grd-$way-$($wc.Name).txt"
            $splat1 = @{ LiteralPath = $wp1; Value = $wc.Value; Encoding = $wc.Encoding }
            $splat2 = @{ LiteralPath = $wp2; Value = $wc.Value; Encoding = $wc.Encoding }
            if ($wc.NoNewline) { $splat1.NoNewline = $true; $splat2.NoNewline = $true }
            Set-Content @splat1
            Set-FmsFileDoContent @splat2
            $b1 = [BitConverter]::ToString([IO.File]::ReadAllBytes($wp1))
            $b2 = [BitConverter]::ToString([IO.File]::ReadAllBytes($wp2))
            if ($b1 -ne $b2) { $failed++; Write-Host "FAIL [$way] Set-Content '$($wc.Name)': '$b1' vs '$b2'" }
        }
        $ap1 = Join-Path $sandbox "a-nat-$way.txt"
        $ap2 = Join-Path $sandbox "a-grd-$way.txt"
        Set-Content -LiteralPath $ap1 -Value 'h' -Encoding UTF8
        Set-FmsFileDoContent -LiteralPath $ap2 -Value 'h' -Encoding UTF8
        Add-Content -LiteralPath $ap1 -Value 't' -Encoding UTF8
        Add-FmsFileDoContent -LiteralPath $ap2 -Value 't' -Encoding UTF8
        if ([BitConverter]::ToString([IO.File]::ReadAllBytes($ap1)) -ne [BitConverter]::ToString([IO.File]::ReadAllBytes($ap2))) {
            $failed++; Write-Host "FAIL [$way] Add-Content bytes differ"
        }
        $io1 = Join-Path $sandbox "io-nat-$way.txt"
        $io2 = Join-Path $sandbox "io-grd-$way.txt"
        [IO.File]::WriteAllText($io1, "a`nb", [Text.Encoding]::UTF8)
        Write-FmsFileDoText $io2 "a`nb" ([Text.Encoding]::UTF8)
        [IO.File]::AppendAllText($io1, "`nc", [Text.UTF8Encoding]::new($false))
        Add-FmsFileDoAppendedText $io2 "`nc" ([Text.UTF8Encoding]::new($false))
        if ([BitConverter]::ToString([IO.File]::ReadAllBytes($io1)) -ne [BitConverter]::ToString([IO.File]::ReadAllBytes($io2))) {
            $failed++; Write-Host "FAIL [$way] IO WriteAllText/AppendAllText bytes differ"
        }
        # WriteAllLines and WriteAllBytes, byte for byte
        $large = [byte[]]::new(3MB)
        [Random]::new(7).NextBytes($large)
        $n = 0
        foreach ($write in @(
                @{ Native = { param($p) [IO.File]::WriteAllLines($p, [string[]]@('a', '', 'я')) }; Guard = { param($p) Write-FmsFileDoLines $p ([string[]]@('a', '', 'я')) } }
                @{ Native = { param($p) [IO.File]::WriteAllLines($p, [string[]]@()) }; Guard = { param($p) Write-FmsFileDoLines $p ([string[]]@()) } }
                @{ Native = { param($p) [IO.File]::WriteAllLines($p, [string[]]@('b'), [Text.UTF8Encoding]::new($true)) }; Guard = { param($p) Write-FmsFileDoLines $p ([string[]]@('b')) ([Text.UTF8Encoding]::new($true)) } }
                @{ Native = { param($p) [IO.File]::WriteAllBytes($p, [byte[]](0, 255, 13, 10, 0)) }; Guard = { param($p) Write-FmsFileDoBytes $p ([byte[]](0, 255, 13, 10, 0)) } }
                @{ Native = { param($p) [IO.File]::WriteAllBytes($p, [byte[]]@()) }; Guard = { param($p) Write-FmsFileDoBytes $p ([byte[]]@()) } }
                @{ Native = { param($p) [IO.File]::WriteAllBytes($p, $large) }; Guard = { param($p) Write-FmsFileDoBytes $p $large } })) {
            $n++
            $b1 = Join-Path $sandbox "b-nat-$way-$n"
            $b2 = Join-Path $sandbox "b-grd-$way-$n"
            $null = & $write.Native $b1
            $printed = @(& $write.Guard $b2)
            if ($printed.Count) { $failed++; Write-Host "FAIL [$way] write form $n returned a value" }
            if ([Convert]::ToBase64String([IO.File]::ReadAllBytes($b1)) -cne [Convert]::ToBase64String([IO.File]::ReadAllBytes($b2))) {
                $failed++; Write-Host "FAIL [$way] write form $n bytes differ"
            }
        }
        if ((Get-Answer { Write-FmsFileDoBytes (Join-Path $sandbox 'none\x.bin') ([byte[]](1)) }) -ne 'throws') { $failed++; Write-Host "FAIL [$way] bytes into a missing folder did not throw" }

        # Program lookup: the same command objects as Get-Command
        foreach ($form in @(
                @{ Name = 'pwsh' }, @{ Name = 'git' }, @{ Name = 'git.exe'; CommandType = 'Application' }, @{ Name = 'pwsh'; CommandType = 'Application'; All = $true },
                @{ Name = 'no-such-program-here' }, @{ Name = 'Get-Answer' }, @{ Name = 'Get-Item' }, @{ Name = $child0 })) {
            $want = Get-Answer { Get-Command @form -ErrorAction SilentlyContinue | ForEach-Object { "$($_.CommandType)|$($_.Name)|$($_.Source)" } }
            $got = Get-Answer { Find-FmsFileDoProgram @form -ErrorAction SilentlyContinue | ForEach-Object { "$($_.CommandType)|$($_.Name)|$($_.Source)" } }
            if ($want -cne $got) { $failed++; Write-Host "FAIL [$way] program '$($form.Name)': cmdlet '$want', guard '$got'" }
        }
        # File dates: local, UTC and kindless values on a file and a folder, to the tick
        $dated = Join-Path $sandbox "dated-$way"
        $datedFile = Join-Path $dated 'f[1].txt'
        [void][IO.Directory]::CreateDirectory($dated)
        [IO.File]::WriteAllText($datedFile, 'x')
        foreach ($stamp in (Get-Date).AddDays(-30), [datetime]::UtcNow.AddMinutes(-5), [datetime]::new(2026, 7, 1, 10, 11, 12), [datetime]::new(2024, 2, 29)) {
            foreach ($at in $datedFile, $dated) {
                (Get-Item -LiteralPath $at).LastWriteTime = $stamp; $want = (Get-Item -LiteralPath $at).LastWriteTimeUtc.Ticks
                (Get-Item -LiteralPath $at).LastWriteTimeUtc = $stamp; $wantUtc = (Get-Item -LiteralPath $at).LastWriteTimeUtc.Ticks
                $out = @(Set-FmsFileDoFileTime -LiteralPath $at -Time $stamp); $got = (Get-Item -LiteralPath $at).LastWriteTimeUtc.Ticks
                Set-FmsFileDoFileTime -LiteralPath $at -Utc -Time $stamp; $gotUtc = (Get-Item -LiteralPath $at).LastWriteTimeUtc.Ticks
                if ($out.Count -or $got -ne $want -or $gotUtc -ne $wantUtc) { $failed++; Write-Host "FAIL [$way] file date $stamp ($($stamp.Kind)) on '$at'" }
            }
        }
        if ((Get-Answer { Set-FmsFileDoFileTime -LiteralPath (Join-Path $dated 'none') -Time (Get-Date) }) -ne 'throws') { $failed++; Write-Host "FAIL [$way] date of a missing file did not throw" }

        $mdNew = Join-Path $sandbox "md-$way\sub"
        $di = New-FmsFileDoItem -ItemType Directory -Force -Path $mdNew
        if (-not ($di -is [IO.DirectoryInfo]) -or -not [IO.Directory]::Exists($mdNew)) {
            $failed++; Write-Host "FAIL [$way] New-FmsFileDoItem did not create dir"
        }
        $noForce = Get-Answer { New-FmsFileDoItem -ItemType Directory -Path $mdNew }
        if ($noForce -ne 'throws') { $failed++; Write-Host "FAIL [$way] New-FmsFileDoItem without -Force did not throw on existing" }
    }
    $env:FILEDO_CLI_DISABLE = $null
    # A child script inherits the functions but not the script scope they were loaded into.
    $child = Join-Path $sandbox 'child.ps1'
    Set-Content -LiteralPath $child -Value 'Set-StrictMode -Version Latest; Test-FmsFileDoPath -LiteralPath $PSCommandPath'
    $inherited = Get-Answer { & $child }
    if ($inherited -ne 'True') { $failed++; Write-Host "FAIL child script: '$inherited'" }
    # The fast way must really be FileDO, not a silent native answer.
    $exe = Resolve-FmsGuardExe
    if ($exe) {
        $kinds = Get-FmsGuardKinds -Exe $exe -FullPath @((Join-Path $sandbox 'a.txt'), $sandbox)
        if ($null -eq $kinds -or ($kinds -join ',') -ne 'file,folder') { $failed++; Write-Host "FAIL filedo gave no answer" }
        $global:FmsGuardState.NoQueryPath = $false
        $once = Invoke-FmsGuardOnce -Exe $exe -Arguments @('query', 'path', 'git', '--json', 'nohist')
        if ($once.ExitCode -ne 0 -or $once.Text -notmatch '"matches"') { $failed++; Write-Host 'FAIL filedo query path gave no answer' }
        if (-not (Invoke-FmsGuardWriteText -Exe $exe -FullPath (Join-Path $sandbox 'b64') -Content 'AAE=' -Base64)) { $failed++; Write-Host 'FAIL filedo write-text --base64 gave no answer' }
        $rParts = @(Invoke-FmsGuardReadText -Exe $exe -FullPath @($rCrlf) -Only 'text' -KeepEol $true)
        if ($rParts.Count -ne 1 -or $null -eq $rParts[0] -or $rParts[0].text -cne "alpha`r`nпривет`r`n") { $failed++; Write-Host "FAIL filedo read-text gave no answer" }
        # The shared session itself must answer, exactly as .NET reads the file.
        $session = $env:FILEDO_GUARD_SESSION
        $env:FILEDO_GUARD_SESSION = '1'
        try {
            $rTail = Join-Path $sandbox 'r-notail.txt'
            [IO.File]::WriteAllText($rTail, "a`r`n`r`nb  `r`n`r`n")
            foreach ($rf in $rEmpty, $rCrlf, $rLf, $rBom, $rOnlyN, $rTail) {
                $one = Get-FmsGuardSessionText -Exe $exe -FullPath @($rf) -Only 'text' -KeepEol $true
                if ($null -eq $one -or $one[0].text -cne [IO.File]::ReadAllText($rf)) { $failed++; Write-Host "FAIL [session] text '$rf'" }
                $one = Get-FmsGuardSessionText -Exe $exe -FullPath @($rf) -Only 'lines' -KeepEol $false
                if ($null -eq $one -or (@($one[0].lines) -join "`u{0}") -cne (@([IO.File]::ReadAllLines($rf)) -join "`u{0}")) { $failed++; Write-Host "FAIL [session] lines '$rf'" }
            }
            $rMixed = Join-Path $sandbox 'r-mixed.txt'
            [IO.File]::WriteAllText($rMixed, "a`r`nb`nc`rd")
            if ((Read-FmsFileDoText $rMixed) -cne [IO.File]::ReadAllText($rMixed)) { $failed++; Write-Host 'FAIL [session] mixed line ends' }
            if ((@(Read-FmsFileDoLines $rMixed) -join '|') -cne 'a|b|c|d') { $failed++; Write-Host 'FAIL [session] mixed lines' }
            if ((Get-FmsGuardSessionKinds -Exe $exe -FullPath @($rTail, $sandbox, $rMiss)) -join ',' -ne 'file,folder,none') { $failed++; Write-Host 'FAIL [session] kinds' }
            [IO.File]::Delete($rTail)
            if (Test-FmsFileDoPath -LiteralPath $rTail) { $failed++; Write-Host 'FAIL [session] a deleted file still exists' }
            # Files read in listing order come from batches, and a file changed after its batch is read again.
            $listed = [string[]](0..39 | ForEach-Object {
                    $p = Join-Path $sandbox "batch-$_.txt"
                    [IO.File]::WriteAllText($p, $(switch ($_ % 4) { 0 { "n$_`nя`n" } 1 { "n$_`r`n`r`n" } 2 { "n$_" } 3 { "n$_`r`nx`n" } }), [Text.UTF8Encoding]::new($_ % 5 -eq 0))
                    $p
                })
            [IO.File]::WriteAllText($listed[7], '')
            [IO.File]::WriteAllBytes($listed[9], [byte[]](0, 1, 2, 255, 0, 10))
            Add-FmsGuardReadAhead -Path $listed
            for ($i = 0; $i -lt 40; $i++) {
                if ($i -eq 12) { [IO.File]::WriteAllText($listed[13], "changed`n"); [IO.File]::Delete($listed[14]) }
                $want = Get-ExactAnswer { [IO.File]::ReadAllText($listed[$i]) }
                $got = Get-ExactAnswer { Read-FmsFileDoText $listed[$i] }
                if ($want -cne $got) { $failed++; Write-Host "FAIL [session] batch text $i : '$want' vs '$got'" }
            }
            $global:FmsGuardAhead.Next = -1
            for ($i = 0; $i -lt 40; $i++) {
                $want = Get-ExactAnswer { Get-Content -LiteralPath $listed[$i] }
                $got = Get-ExactAnswer { Get-FmsFileDoContent -LiteralPath $listed[$i] }
                if ($want -cne $got) { $failed++; Write-Host "FAIL [session] batch lines $i : '$want' vs '$got'" }
            }
            if ($global:FmsGuardAhead.Chunk -le 8) { $failed++; Write-Host 'FAIL [session] no batch was ever asked for' }
            # A server that died is replaced, and the caller sees no difference.
            (Get-FmsGuardSessionStore).Process.Kill()
            if (-not (Test-FmsFileDoPath -LiteralPath $rCrlf)) { $failed++; Write-Host 'FAIL [session] no answer after the server died' }
            Close-FmsGuardSession
            if (-not (Test-FmsFileDoPath -LiteralPath $rCrlf)) { $failed++; Write-Host 'FAIL [session] no answer after a close' }
        } finally {
            $env:FILEDO_GUARD_SESSION = $session
        }
        foreach ($way in '0', '1') {
            $env:FILEDO_GUARD_SESSION = $way
            $global:LASTEXITCODE = 77
            $fact = Get-FmsFileDoItemFact -LiteralPath $rCrlf
            $item = Get-Item -LiteralPath $rCrlf
            if ($fact.Length -ne $item.Length -or $fact.LastWriteTimeUtc.Ticks -ne $item.LastWriteTimeUtc.Ticks -or
                $fact.LastWriteTime -ne $item.LastWriteTime -or $fact -is [IO.FileInfo]) { $failed++; Write-Host "FAIL [session=$way] item fact" }
            if ($global:LASTEXITCODE -ne 77) { $failed++; Write-Host "FAIL [session=$way] LASTEXITCODE was changed" }
        }
        $env:FILEDO_GUARD_SESSION = $session
        if ((Get-Answer { Get-FmsFileDoItemFact -LiteralPath $rMiss }) -ne 'throws') { $failed++; Write-Host 'FAIL item fact of a missing file' }
        # Large batch (>200 paths) exercises --items-from.
        $bigBatch = [string[]](0..249 | ForEach-Object {
                if ($_ -eq 0) { Join-Path $sandbox 'a.txt' }
                elseif ($_ -eq 125) { $sandbox }
                else { Join-Path $sandbox "missing-$_.txt" }
            })
        $wantBig = @(Test-Path -LiteralPath $bigBatch) -join ','
        $gotBig = @(Test-FmsFileDoPath -LiteralPath $bigBatch) -join ','
        if ($wantBig -ne $gotBig) { $failed++; Write-Host "FAIL [filedo] 250-path --items-from batch differs" }
    } else {
        Write-Host 'filedo absent: only the native way was tested'
    }
} finally {
    $env:FILEDO_CLI_DISABLE = $disable
    Pop-Location
    Remove-Item -LiteralPath $sandbox -Recurse -Force -ErrorAction SilentlyContinue
}

if ($failed) { Write-Host "$failed form(s) differ"; exit 1 }
Write-Host "OK: $($cases.Count) path + $($readCases.Count) read + 13 write/append/mkdir + 8 program + 8 date forms equal both ways"
exit 0
