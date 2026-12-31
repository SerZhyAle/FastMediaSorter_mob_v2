<#
.SYNOPSIS
    Self-test suite for scripts/utils/filedo-cli.ps1 in both live FileDO CLI and fallback modes.

.DESCRIPTION
    Exercises every exported helper in scripts/utils/filedo-cli.ps1 inside an isolated scratch
    folder under temp/scratch/test-filedo-cli-* first with the live filedo.exe (if installed)
    and then with FILEDO_CLI_DISABLE=1 forced native fallback. Designed to finish in under 5 s.

    Exit codes:
      0  All live and fallback assertions passed.
      1  One or more assertions failed.

.EXAMPLE
    pwsh -NoProfile -File scripts/utils/test-filedo-cli.ps1
#>

$fmsGuard = "$PSScriptRoot/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } }; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot 'filedo-cli.ps1')

$repoRoot = Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
$scratchRoot = Join-Path $repoRoot ("temp\scratch\test-filedo-cli-" + [guid]::NewGuid().ToString('N').Substring(0, 8))
$prevDisable = $env:FILEDO_CLI_DISABLE
$prevFriction = $env:FILEDO_CLI_FRICTION_LOG
$prevState = $env:FILEDO_CLI_STATE_DIR
$prevStats = $env:FILEDO_CLI_STATS
$prevCi = $env:CI
$prevPath = $env:PATH
$prevDelivery = $env:SZA_DELIVERY_ROOT
$prevExe = $env:FILEDO_CLI_EXE
$sw = [System.Diagnostics.Stopwatch]::StartNew()
$passed = 0
$failed = 0

function Assert-True {
    param([bool]$Condition, [string]$Message)
    if ($Condition) {
        $script:passed++
    } else {
        $script:failed++
        Write-Host "FAIL: $Message" -ForegroundColor Red
    }
}

function Invoke-SuitePass {
    param([string]$ModeName, [bool]$DisableCli)

    $env:FILEDO_CLI_DISABLE = if ($DisableCli) { '1' } else { $null }
    Reset-FmsFileDoCliCache
    $cli = Resolve-FmsFileDoCli
    if ($DisableCli) {
        Assert-True ($null -eq $cli) "[$ModeName] Resolve-FmsFileDoCli returns null when FILEDO_CLI_DISABLE=1"
    } else {
        if ($null -eq $cli) {
            Write-Host "SKIP: [$ModeName] filedo.exe not installed on this host" -ForegroundColor Yellow
            return
        }
        Assert-True ($cli.Ops.Contains('hash')) "[$ModeName] manifest advertises hash"
        Assert-True ($cli.NoHistOps.Contains('hash')) "[$ModeName] hash advertises nohist"
        Assert-True ($cli.NoHistOps.Contains('query processes')) "[$ModeName] query processes advertises nohist"
    }

    $work = Join-Path $scratchRoot $ModeName
    $srcDir = Join-Path $work 'src'
    $subDir = Join-Path $srcDir 'sub'
    [void](New-FmsFileDoItem -ItemType Directory -Force -Path ($subDir))

    $aPath = Join-Path $srcDir 'a.txt'
    $bPath = Join-Path $subDir 'b.txt'
    (Write-FmsFileDoText ($aPath) ("alpha-line`n") ([Text.UTF8Encoding]::new($false)))
    (Write-FmsFileDoText ($bPath) ("beta-line`r`n") ([Text.UTF8Encoding]::new($false)))

    # Hash single (SHA256 + MD5) and batch folder map
    $nativeShaA = (Get-FileHash -LiteralPath $aPath -Algorithm SHA256).Hash.ToLowerInvariant()
    $nativeMd5A = (Get-FileHash -LiteralPath $aPath -Algorithm MD5).Hash.ToLowerInvariant()
    $gotShaA = Get-FmsFileDoSha256 -Path $aPath
    $gotShaUpper = Get-FmsFileDoSha256 -Path $aPath -Upper
    $gotMd5A = Get-FmsFileDoHash -Path $aPath -Algorithm MD5
    Assert-True ($gotShaA -ceq $nativeShaA) "[$ModeName] Get-FmsFileDoSha256 matches native SHA256"
    Assert-True ($gotShaUpper -ceq $nativeShaA.ToUpperInvariant()) "[$ModeName] Get-FmsFileDoSha256 -Upper matches uppercase"
    Assert-True ($gotMd5A -ceq $nativeMd5A) "[$ModeName] Get-FmsFileDoHash -Algorithm MD5 matches native MD5"

    $dirMap = Get-FmsFileDoDirSha256Map -Path $srcDir
    Assert-True ($dirMap['a.txt'] -ceq $nativeShaA) "[$ModeName] Get-FmsFileDoDirSha256Map maps relative a.txt"
    Assert-True ($dirMap['sub/b.txt'] -ceq (Get-FileHash -LiteralPath $bPath -Algorithm SHA256).Hash.ToLowerInvariant()) "[$ModeName] Get-FmsFileDoDirSha256Map maps nested sub/b.txt"

    $hashMap = Get-FmsFileDoHashMap -Path @($aPath, $bPath)
    Assert-True ($hashMap.Count -eq 2 -and $hashMap[$aPath] -ceq $nativeShaA -and $hashMap[$bPath] -ceq $dirMap['sub/b.txt']) "[$ModeName] Get-FmsFileDoHashMap hashes several files in one call"

    # Copy file (new + replace + keep) and directory compare
    $copyDir = Join-Path $work 'copy'
    Copy-FmsFileDoItem -Source $srcDir -Destination $copyDir -Replace -Permanent
    Assert-True (Compare-FmsFileDoDirs -Left $srcDir -Right $copyDir) "[$ModeName] Compare-FmsFileDoDirs equal after copy"

    $singleCopy = Join-Path $work 'single.txt'
    Copy-FmsFileDoItem -Source $aPath -Destination $singleCopy -Replace -Permanent
    Assert-True ((Get-FmsFileDoSha256 -Path $singleCopy) -ceq $nativeShaA) "[$ModeName] Copy-FmsFileDoItem single file matches hash"
    Copy-FmsFileDoItem -Source $bPath -Destination $singleCopy -Permanent
    Assert-True ((Get-FmsFileDoSha256 -Path $singleCopy) -ceq $nativeShaA) "[$ModeName] Copy-FmsFileDoItem without -Replace keeps existing"
    Copy-FmsFileDoItem -Source $bPath -Destination $singleCopy -Replace -Permanent
    Assert-True ((Get-FmsFileDoSha256 -Path $singleCopy) -ceq $dirMap['sub/b.txt']) "[$ModeName] Copy-FmsFileDoItem with -Replace overwrites"

    # Compare differing dirs
    (Write-FmsFileDoText ((Join-Path $copyDir 'extra.txt')) ('diff') ([Text.UTF8Encoding]::new($false)))
    Assert-True (-not (Compare-FmsFileDoDirs -Left $srcDir -Right $copyDir)) "[$ModeName] Compare-FmsFileDoDirs detects difference"

    # Move file (overwrite, --no-undo, and into folder) + Delete
    $moveDst = Join-Path $work 'moved.txt'
    Move-FmsFileDoItem -Source $singleCopy -Destination $moveDst -Replace -Permanent -NoUndo
    Assert-True ((-not (Test-FmsFileDoPath -LiteralPath $singleCopy)) -and (Test-FmsFileDoPath -LiteralPath $moveDst)) "[$ModeName] Move-FmsFileDoItem -NoUndo moves file"
    $moveDir = Join-Path $work 'move-dir'
    [void](New-FmsFileDoItem -ItemType Directory -Force -Path ($moveDir))
    Move-FmsFileDoItem -Source $moveDst -Destination $moveDir -Permanent
    Assert-True (Test-FmsFileDoPath -LiteralPath (Join-Path $moveDir 'moved.txt')) "[$ModeName] Move-FmsFileDoItem moves into directory"
    Remove-FmsFileDoItem -Path $moveDir -Permanent
    Assert-True (-not (Test-FmsFileDoPath -LiteralPath $moveDir)) "[$ModeName] Remove-FmsFileDoItem removes directory"
    Remove-FmsFileDoItem -Path (Join-Path $work 'missing-item.tmp') -Permanent -IgnoreErrors
    Assert-True $true "[$ModeName] Remove-FmsFileDoItem ignores missing path"
    $pair = @((Join-Path $work 'pair-1.tmp'), (Join-Path $work 'pair-2.tmp'))
    foreach ($one in $pair) { [IO.File]::WriteAllText($one, 'p') }
    Remove-FmsFileDoItem -Path $pair -Permanent
    Assert-True (@($pair | Where-Object { Test-Path -LiteralPath $_ }).Count -eq 0) "[$ModeName] Remove-FmsFileDoItem removes several paths"
    $many = @(1..101 | ForEach-Object { Join-Path $work "many-$_.tmp" })
    foreach ($one in $many) { [IO.File]::WriteAllText($one, 'm') }
    Remove-FmsFileDoItem -Path $many -Permanent
    Assert-True (@([IO.Directory]::GetFiles($work, 'many-*.tmp')).Count -eq 0) "[$ModeName] Remove-FmsFileDoItem removes more paths than one call takes"
    $emptyThrew = $false
    try { Remove-FmsFileDoItem -Path @() -Permanent } catch { $emptyThrew = $true }
    Assert-True (-not $emptyThrew) "[$ModeName] Remove-FmsFileDoItem accepts an empty list"
    Assert-True ((Test-FmsFileDoProcessAlive -ProcessId $PID) -and -not (Test-FmsFileDoProcessAlive -ProcessId 999999)) "[$ModeName] Test-FmsFileDoProcessAlive tells a live id from a free one"

    # Copy with ExcludeDir / ExcludeFile / KeepEmptyDirs
    $emptyDirSrc = Join-Path $work 'copy-opts-src'
    [void](New-FmsFileDoItem -ItemType Directory -Force -Path ((Join-Path $emptyDirSrc 'empty-keep')))
    [void](New-FmsFileDoItem -ItemType Directory -Force -Path ((Join-Path $emptyDirSrc 'skip-dir')))
    (Write-FmsFileDoText ((Join-Path $emptyDirSrc 'keep.txt')) ('k') ([Text.UTF8Encoding]::new($false)))
    (Write-FmsFileDoText ((Join-Path $emptyDirSrc 'skip.tmp')) ('s') ([Text.UTF8Encoding]::new($false)))
    (Write-FmsFileDoText ((Join-Path $emptyDirSrc 'skip-dir\x.txt')) ('x') ([Text.UTF8Encoding]::new($false)))
    $emptyDirDst = Join-Path $work 'copy-opts-dst'
    Copy-FmsFileDoItem -Source $emptyDirSrc -Destination $emptyDirDst -Replace -Permanent -KeepEmptyDirs -ExcludeDir @('skip-dir') -ExcludeFile @('*.tmp')
    Assert-True ((Test-FmsFileDoPath -LiteralPath (Join-Path $emptyDirDst 'keep.txt')) -and -not (Test-FmsFileDoPath -LiteralPath (Join-Path $emptyDirDst 'skip.tmp')) -and -not (Test-FmsFileDoPath -LiteralPath (Join-Path $emptyDirDst 'skip-dir'))) "[$ModeName] Copy-FmsFileDoItem honors ExcludeDir and ExcludeFile"

    # Backup zip (flat + IncludeRoot) + restore (new + into-existing) + archive list/extract/add
    $zipPath = Join-Path $work 'pack.zip'
    New-FmsFileDoZip -Source $srcDir -Destination $zipPath -Level 1
    Assert-True (Test-FmsFileDoPath -LiteralPath $zipPath -PathType Leaf) "[$ModeName] New-FmsFileDoZip creates zip"
    $entries = @(Get-FmsFileDoZipEntries -Archive $zipPath)
    Assert-True (@($entries | Where-Object { $_.Path -eq 'a.txt' }).Count -eq 1) "[$ModeName] Get-FmsFileDoZipEntries lists a.txt"

    $zipRootPath = Join-Path $work 'pack-root.zip'
    New-FmsFileDoZip -Source $srcDir -Destination $zipRootPath -Level 1 -IncludeRoot
    $rootEntries = @(Get-FmsFileDoZipEntries -Archive $zipRootPath)
    Assert-True (@($rootEntries | Where-Object { $_.Path -eq 'src/a.txt' }).Count -eq 1) "[$ModeName] New-FmsFileDoZip -IncludeRoot preserves src/ prefix"
    Assert-True (@($rootEntries | Where-Object { $_.Path -ceq 'src/sub/b.txt' }).Count -eq 1) "[$ModeName] New-FmsFileDoZip names a nested entry with forward slashes"

    $singleExtract = Join-Path $work 'single-extracted.txt'
    Expand-FmsFileDoZipEntry -Archive $zipPath -Entry 'sub/b.txt' -Destination $singleExtract -Replace
    Assert-True ((Get-FmsFileDoSha256 -Path $singleExtract) -ceq $dirMap['sub/b.txt']) "[$ModeName] Expand-FmsFileDoZipEntry extracts single entry accurately"

    $orderedZip = Join-Path $work 'ordered.zip'
    Add-FmsFileDoZipEntry -Archive $orderedZip -Source $aPath -NameInArchive 'streams.csv' -Replace
    Add-FmsFileDoZipEntry -Archive $orderedZip -Source $bPath -NameInArchive 'atlas.webp' -Replace
    $orderedEntries = @(Get-FmsFileDoZipEntries -Archive $orderedZip)
    Assert-True ($orderedEntries.Count -eq 2 -and $orderedEntries[0].Path -ceq 'streams.csv' -and $orderedEntries[1].Path -ceq 'atlas.webp') "[$ModeName] Add-FmsFileDoZipEntry preserves exact entry-0 order"

    $aarPath = Join-Path $work 'pack.aar'
    Copy-FmsFileDoItem -Source $zipPath -Destination $aarPath -Replace -Permanent
    $extractDir = Join-Path $work 'extracted'
    Expand-FmsFileDoZip -Archive $aarPath -Destination $extractDir -Force
    Assert-True (Compare-FmsFileDoDirs -Left $srcDir -Right $extractDir) "[$ModeName] Expand-FmsFileDoZip extracts .aar identically"

    $existingDir = Join-Path $work 'existing-dst'
    [void](New-FmsFileDoItem -ItemType Directory -Force -Path ($existingDir))
    Expand-FmsFileDoZip -Archive $zipPath -Destination $existingDir
    Assert-True (Test-FmsFileDoPath -LiteralPath (Join-Path $existingDir 'a.txt')) "[$ModeName] Expand-FmsFileDoZip extracts directly into existing folder"

    # Process query (count, running, details, system, child dirs)
    $selfName = (Get-Process -Id $PID).ProcessName
    Assert-True (Test-FmsFileDoProcessRunning -Name $selfName) "[$ModeName] Test-FmsFileDoProcessRunning finds current process ($selfName)"
    Assert-True ((Get-FmsFileDoProcessCount -Name $selfName) -ge 1) "[$ModeName] Get-FmsFileDoProcessCount >= 1 for $selfName"
    Assert-True (-not (Test-FmsFileDoProcessRunning -Name 'nonexistent-filedo-probe-xyz-9999')) "[$ModeName] Test-FmsFileDoProcessRunning false for missing process"
    $selfProc = @(Get-FmsFileDoProcesses -ProcessId $PID -Details)
    Assert-True ($selfProc.Count -eq 1 -and $selfProc[0].ProcessId -eq $PID -and -not [string]::IsNullOrWhiteSpace($selfProc[0].CommandLine)) "[$ModeName] Get-FmsFileDoProcesses -ProcessId -Details returns CommandLine"
    Assert-True ($selfProc[0].CpuSeconds -gt 0 -and $selfProc[0].CreationDate -le [datetime]::Now) "[$ModeName] Get-FmsFileDoProcesses -Details carries processor time and start"
    $sysInfo = Get-FmsFileDoSystemInfo
    Assert-True ($null -ne $sysInfo -and -not [string]::IsNullOrWhiteSpace($sysInfo.ProcessorName) -and $sysInfo.LogicalProcessors -ge 1) "[$ModeName] Get-FmsFileDoSystemInfo returns ProcessorName"
    $childDirs = @(Get-FmsFileDoChildDirs -Path $srcDir)
    Assert-True ($childDirs.Count -eq 1 -and $childDirs[0].Name -ceq 'sub') "[$ModeName] Get-FmsFileDoChildDirs lists sub"

    # Wait path + pid
    Assert-True (Wait-FmsFileDoPath -Path $aPath -Condition exists -Timeout '2s') "[$ModeName] Wait-FmsFileDoPath exists returns true"
    Assert-True (Wait-FmsFileDoPath -Path (Join-Path $work 'never-exists.tmp') -Condition absent -Timeout '2s') "[$ModeName] Wait-FmsFileDoPath absent returns true"
    Assert-True (Wait-FmsFileDoPid -ProcessId 999999 -Timeout '1s') "[$ModeName] Wait-FmsFileDoPid nonexistent pid returns true"

    # Text-info + replace-text
    $info = Get-FmsFileDoTextInfo -Path $aPath
    Assert-True ($null -ne $info) "[$ModeName] Get-FmsFileDoTextInfo returns metadata"
    $oldF = Join-Path $work 'old.txt'
    $newF = Join-Path $work 'new.txt'
    $repTarget = Join-Path $work 'rep.txt'
    (Write-FmsFileDoText ($oldF) ('alpha') ([Text.UTF8Encoding]::new($false)))
    (Write-FmsFileDoText ($newF) ('omega') ([Text.UTF8Encoding]::new($false)))
    (Write-FmsFileDoText ($repTarget) ("alpha-line`n") ([Text.UTF8Encoding]::new($false)))
    $null = Invoke-FmsFileDoReplaceText -Path @($repTarget) -OldFile $oldF -NewFile $newF -Expect '1'
    Assert-True (((Read-FmsFileDoText ($repTarget))) -ceq "omega-line`n") "[$ModeName] Invoke-FmsFileDoReplaceText updates text preserving LF"

    # Get-FmsFileDoChildItem answers like Get-ChildItem: same items, same order, hidden entries only with -Force
    $tree = Join-Path $work 'tree'
    foreach ($dir in 'a\b', 'a-b', 'a_b\deep\er', 'hidden-dir', 'Zeta', 'empty') { [void][IO.Directory]::CreateDirectory((Join-Path $tree $dir)) }
    $cyrillicName = [string][char]0x0438 + [char]0x043C + [char]0x044F + ' ' + [char]0x0451 + '.txt'
    foreach ($file in 'z.txt', 'B.TXT', 'check-a.txt', 'check_b.txt', 'check.txt', 'a-b\1.txt', 'a_b\2.txt', 'a_b\deep\er\3.txt', 'page.html', 'hidden.txt', 'a\b\c.txt', 'a\x[1].txt', "a\$cyrillicName", 'a\it''s & (1).txt', 'hidden-dir\h.txt', 'Zeta\noext') {
        [IO.File]::WriteAllText((Join-Path $tree $file), 'x')
    }
    foreach ($link in 'junc0', 'a\junc') { $null = New-Item -ItemType Junction -Path (Join-Path $tree $link) -Target (Join-Path $tree 'a_b') }
    foreach ($entry in 'hidden.txt', 'hidden-dir') { [IO.File]::SetAttributes((Join-Path $tree $entry), [IO.FileAttributes]::Hidden) }
    $calls = [ordered]@{
        'files deep'        = @{ LiteralPath = $tree; Recurse = $true; File = $true }
        'files deep force'  = @{ LiteralPath = $tree; Recurse = $true; File = $true; Force = $true }
        'filter deep'       = @{ LiteralPath = $tree; Recurse = $true; File = $true; Filter = '*.txt' }
        'filter flat'       = @{ LiteralPath = $tree; File = $true; Filter = '*.txt' }
        'no match for .htm' = @{ LiteralPath = $tree; Recurse = $true; File = $true; Filter = '*.htm' }
        'include deep'      = @{ LiteralPath = $tree; Recurse = $true; File = $true; Include = @('*.html', '1.txt', '2.txt', '3.txt', 'c.txt') }
        'depth one'         = @{ LiteralPath = $tree; Depth = 1; File = $true }
        'two roots'         = @{ LiteralPath = @((Join-Path $tree 'Zeta'), (Join-Path $tree 'a')); Recurse = $true; File = $true }
        'include no links'  = @{ LiteralPath = (Join-Path $tree 'a_b'); Recurse = $true; File = $true; Include = @('2.txt', '3.txt') }
        'empty folder'      = @{ LiteralPath = (Join-Path $tree 'empty'); Recurse = $true; File = $true }
        'folders and files' = @{ LiteralPath = $tree; Recurse = $true }
        'folders and files force' = @{ LiteralPath = $tree; Recurse = $true; Force = $true }
        'mixed flat force'  = @{ LiteralPath = $tree; Force = $true }
        'folders flat'      = @{ LiteralPath = $tree; Directory = $true }
        'folders deep'      = @{ LiteralPath = $tree; Recurse = $true; Directory = $true }
        'folders deep force' = @{ LiteralPath = $tree; Recurse = $true; Directory = $true; Force = $true }
        'folders filter'    = @{ LiteralPath = $tree; Recurse = $true; Directory = $true; Filter = 'a*' }
        'folders depth one' = @{ LiteralPath = $tree; Depth = 1; Directory = $true }
        'folders two roots' = @{ LiteralPath = @((Join-Path $tree 'a'), (Join-Path $tree 'a-b'), (Join-Path $tree 'Zeta')); Directory = $true }
        'mixed two roots'   = @{ LiteralPath = @((Join-Path $tree 'a_b'), (Join-Path $tree 'a')); Recurse = $true }
        'same root twice'   = @{ LiteralPath = @((Join-Path $tree 'a'), (Join-Path $tree 'a')); Recurse = $true }
        'file and directory' = @{ LiteralPath = $tree; File = $true; Directory = $true }
        'path wildcard'     = @{ Path = (Join-Path $tree '*.txt'); File = $true }
        'literal bracket'   = @{ LiteralPath = $tree; Recurse = $true; File = $true; Filter = 'x[1].txt' }
    }
    foreach ($call in $calls.Keys) {
        $callArgs = $calls[$call]
        $want = @(Get-ChildItem @callArgs | ForEach-Object { $_.PSPath }) -join "`n"
        $got = @(Get-FmsFileDoChildItem @callArgs | ForEach-Object { $_.PSPath }) -join "`n"
        Assert-True ($got -ceq $want) "[$ModeName] Get-FmsFileDoChildItem equals Get-ChildItem: $call"
    }
    # Get-FmsFileDoFilePath: the same files as text, hidden ones included, links not entered
    $everyFile = @(Get-ChildItem -LiteralPath $tree -Recurse -File -Force)
    $pathCalls = [ordered]@{
        'whole tree'     = @{ Ask = @{ Path = $tree }; Want = { $true } }
        'two filters'    = @{ Ask = @{ Path = $tree; Filter = '*.html', 'c*.txt' }; Want = { $_.Name -like '*.html' -or $_.Name -like 'c*.txt' } }
        'top only'       = @{ Ask = @{ Path = $tree; TopOnly = $true }; Want = { $_.DirectoryName -eq $tree } }
        'excluded names' = @{ Ask = @{ Path = $tree; ExcludeDir = 'DEEP', 'a' }; Want = { $_.FullName.Substring($tree.Length) -notmatch '\\(deep|a)\\' } }
        'two roots'      = @{ Ask = @{ Path = (Join-Path $tree 'Zeta'), (Join-Path $tree 'a_b') }; Want = { $_.FullName.Substring($tree.Length) -match '^\\(Zeta|a_b)\\' } }
        'missing root'   = @{ Ask = @{ Path = (Join-Path $tree 'nowhere') }; Want = { $false } }
    }
    foreach ($call in $pathCalls.Keys) {
        $ask = $pathCalls[$call].Ask
        $want = @($everyFile | Where-Object $pathCalls[$call].Want | ForEach-Object FullName | Sort-Object) -join "`n"
        $got = @(Get-FmsFileDoFilePath @ask | Sort-Object) -join "`n"
        Assert-True ($got -ceq $want) "[$ModeName] Get-FmsFileDoFilePath names the same files: $call"
    }

    # The start time of a process, to the millisecond and in local time
    $ownStart = (Get-Process -Id $PID).StartTime
    $told = @(Get-FmsFileDoProcesses -ProcessId $PID -Details)[0].CreationDate
    Assert-True ($null -ne $told -and [Math]::Abs(($told - $ownStart).TotalMilliseconds) -lt 1) "[$ModeName] Get-FmsFileDoProcesses tells the start time of this process: $told, wanted $ownStart"

    # More roots than one command line holds
    $wide = Join-Path $work ('wide-' + ('w' * 100))
    $wideRoots = @(foreach ($n in 1..130) { Join-Path $wide ('folder-{0:000}-{1}' -f $n, ('x' * 60)) })
    foreach ($dir in $wideRoots) { [void][IO.Directory]::CreateDirectory($dir) }
    (Write-FmsFileDoText ((Join-Path $wideRoots[0] 'first.txt')) ('x'))
    (Write-FmsFileDoText ((Join-Path $wideRoots[129] 'last.txt')) ('x'))
    Assert-True (@(Split-FmsFileDoRootBatch $wideRoots).Count -gt 1) "[$ModeName] many roots are split into several command lines"
    Assert-True ((@(Get-FmsFileDoChildItem -LiteralPath $wideRoots -File | ForEach-Object Name) -join ',') -ceq 'first.txt,last.txt') "[$ModeName] Get-FmsFileDoChildItem answers for many roots"
    Assert-True (@(Get-FmsFileDoFilePath -Path $wideRoots).Count -eq 2) "[$ModeName] Get-FmsFileDoFilePath answers for many roots"

    # Remove-FmsFileDoEmptyDir: children first, a folder with content stays
    $hollow = Join-Path $work 'hollow'
    foreach ($dir in 'one\two', 'kept') { [void][IO.Directory]::CreateDirectory((Join-Path $hollow $dir)) }
    (Write-FmsFileDoText ((Join-Path $hollow 'kept\file.txt')) ('x'))
    $removed = Remove-FmsFileDoEmptyDir -Path @('one\two', 'one', 'kept', 'absent' | ForEach-Object { Join-Path $hollow $_ })
    Assert-True ($removed -eq 2 -and -not (Test-FmsFileDoPath -LiteralPath (Join-Path $hollow 'one'))) "[$ModeName] Remove-FmsFileDoEmptyDir removes empty folders, children first"
    Assert-True (Test-FmsFileDoPath -LiteralPath (Join-Path $hollow 'kept\file.txt')) "[$ModeName] Remove-FmsFileDoEmptyDir leaves a folder with content"
    Assert-True ((Remove-FmsFileDoEmptyDir -Path @()) -eq 0) "[$ModeName] Remove-FmsFileDoEmptyDir accepts an empty list"

    $missingRoot = @{ LiteralPath = (Join-Path $tree 'nowhere'); Recurse = $true; File = $true }
    Assert-True (@(Get-FmsFileDoChildItem @missingRoot -ErrorAction SilentlyContinue).Count -eq 0) "[$ModeName] Get-FmsFileDoChildItem stays silent on a missing root when asked to"
    $threw = $false
    try { $null = Get-FmsFileDoChildItem @missingRoot -ErrorAction Stop } catch { $threw = $true }
    Assert-True $threw "[$ModeName] Get-FmsFileDoChildItem reports a missing root like the native command"
    & ([Diagnostics.Process]::GetCurrentProcess().MainModule.FileName) -NoProfile -Command 'exit 7'
    $null = @(Get-FmsFileDoChildItem -LiteralPath $tree -File)
    Assert-True ($LASTEXITCODE -eq 7) "[$ModeName] a FileDO call leaves the caller's LASTEXITCODE alone"

    # Every call leaves one step record that names this suite, the way and the reason
    $records = @(Get-FmsFileDoContent -LiteralPath (Get-ChildItem -LiteralPath (Join-Path $env:FILEDO_CLI_STATE_DIR 'steps') -File | Select-Object -Last 1).FullName -Encoding UTF8 | ConvertFrom-Json)
    $listRecords = @($records | Where-Object { $_.helper -eq 'Get-FmsFileDoChildItem' })
    $wayNow = if ($DisableCli) { 'native' } else { 'filedo' }
    Assert-True (@($listRecords | Where-Object { $_.way -eq $wayNow -and $_.ms -ge 0 -and $_.step -like '*test-filedo-cli.ps1:*' }).Count -gt 0) "[$ModeName] a listing leaves a step record"
    Assert-True (@($listRecords | Where-Object { $_.reason -eq 'file-and-directory' }).Count -gt 0) "[$ModeName] a native answer records its reason"
}

try {
    [void](New-FmsFileDoItem -ItemType Directory -Force -Path ($scratchRoot))
    $frictionLog = Join-Path $scratchRoot 'friction.jsonl'
    $env:FILEDO_CLI_FRICTION_LOG = $frictionLog
    $env:FILEDO_CLI_STATE_DIR = Join-Path $scratchRoot 'state'
    $env:FILEDO_CLI_STATS = $null
    $env:CI = $null

    Invoke-SuitePass -ModeName 'live' -DisableCli $false
    Invoke-SuitePass -ModeName 'fallback' -DisableCli $true

    $frictionCount = if (Test-FmsFileDoPath -LiteralPath $frictionLog) { @(Get-FmsFileDoContent -LiteralPath $frictionLog).Count } else { 0 }
    Assert-True ($frictionCount -eq 0) "Zero FileDO CLI friction warnings during clean live+fallback run (got $frictionCount)"

    # An inherited Get-ArtifactSink without its script-scope table throws under strict mode; resolution must survive it.
    # A program found earlier must not pay for the sink question at all.
    $env:FILEDO_CLI_DISABLE = $null
    Reset-FmsFileDoCliCache
    $script:sinkAsked = 0
    function Get-ArtifactSink { $script:sinkAsked++; throw 'sink table missing' }
    if (Find-FmsFileDoOnPath) {
        [void](Resolve-FmsFileDoCli)
        Assert-True ($script:sinkAsked -eq 0) 'Resolve-FmsFileDoCli skips the artifact sink when PATH holds filedo'
    }
    $env:PATH = Join-Path $scratchRoot 'no-programs'
    $env:SZA_DELIVERY_ROOT = $null
    $env:FILEDO_CLI_EXE = $null
    Reset-FmsFileDoCliCache
    $sinkThrew = $false
    try { [void](Resolve-FmsFileDoCli) } catch { $sinkThrew = $true }
    Remove-Item -LiteralPath Function:\Get-ArtifactSink -ErrorAction SilentlyContinue
    Assert-True ($script:sinkAsked -eq 1 -and -not $sinkThrew) 'Resolve-FmsFileDoCli survives a throwing Get-ArtifactSink'
} finally {
    $env:FILEDO_CLI_DISABLE = $prevDisable
    $env:FILEDO_CLI_FRICTION_LOG = $prevFriction
    $env:FILEDO_CLI_STATE_DIR = $prevState
    $env:FILEDO_CLI_STATS = $prevStats
    $env:CI = $prevCi
    $env:PATH = $prevPath
    $env:SZA_DELIVERY_ROOT = $prevDelivery
    $env:FILEDO_CLI_EXE = $prevExe
    Reset-FmsFileDoCliCache
    if (Test-FmsFileDoPath -LiteralPath $scratchRoot) {
        Remove-Item -LiteralPath $scratchRoot -Recurse -Force -ErrorAction SilentlyContinue
    }
}

$sw.Stop()
$elapsed = [Math]::Round($sw.Elapsed.TotalSeconds, 2)
if ($failed -gt 0) {
    Write-Error "test-filedo-cli: FAIL ($passed passed, $failed failed, ${elapsed}s)" -ErrorAction Continue
    exit 1
}

Write-Host "test-filedo-cli: PASS ($passed assertions, ${elapsed}s)" -ForegroundColor Green
exit 0
