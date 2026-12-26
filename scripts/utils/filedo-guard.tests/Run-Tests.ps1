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
        $rParts = @(Invoke-FmsGuardReadText -Exe $exe -FullPath @($rCrlf) -Only 'text' -KeepEol $true)
        if ($rParts.Count -ne 1 -or $null -eq $rParts[0] -or $rParts[0].text -cne "alpha`r`nпривет`r`n") { $failed++; Write-Host "FAIL filedo read-text gave no answer" }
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
Write-Host "OK: $($cases.Count) path + $($readCases.Count) read + 7 write/append/mkdir forms equal both ways"
exit 0
