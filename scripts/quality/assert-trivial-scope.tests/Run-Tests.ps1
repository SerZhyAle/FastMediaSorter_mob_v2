#requires -Version 7.0
<#
.SYNOPSIS
    S3151: contract suite for assert-trivial-scope.ps1 against a throwaway git fixture.

.DESCRIPTION
    The fixture carries the repository's own `trivial` profile key, so a pattern edited in
    .sza-profile.json is judged here exactly as the closure will judge it.

    Exit codes:
      0  every case passed.
      1  at least one case failed.
      2  cannot verify - git is not on PATH or the subject script is missing.
#>
[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name Add-FmsFileDoContent -Value Add-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; Set-Alias -Name Find-FmsFileDoProgram -Value Get-Command }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..')).Path
$subject = Join-Path $repoRoot 'scripts/quality/assert-trivial-scope.ps1'
if (-not (Test-FmsFileDoPath -LiteralPath $subject)) { Write-Host "cannot verify: $subject is missing."; exit 2 }
if (-not (Find-FmsFileDoProgram git -ErrorAction SilentlyContinue)) { Write-Host 'cannot verify: git is not on PATH.'; exit 2 }
$pwshExe = if (Test-FmsFileDoPath "$env:ProgramFiles\PowerShell\7\pwsh.exe") { "$env:ProgramFiles\PowerShell\7\pwsh.exe" } else { 'pwsh' }

$fixture = Join-Path $repoRoot "temp/scratch/trivial-scope-tests-$PID"
if (Test-FmsFileDoPath -LiteralPath $fixture) { Remove-FmsFileDoItem -Path $fixture -Permanent }
New-FmsFileDoItem -ItemType Directory -Force -Path $fixture | Out-Null

$trivialKey = (Get-FmsFileDoContent -LiteralPath (Join-Path $repoRoot '.sza-profile.json') -Raw | ConvertFrom-Json).trivial
@{ trivial = $trivialKey } | ConvertTo-Json -Depth 5 | Set-FmsFileDoContent -LiteralPath (Join-Path $fixture '.sza-profile.json') -Encoding utf8
foreach ($name in 'a', 'b', 'c', 'd') {
    Set-FmsFileDoContent -LiteralPath (Join-Path $fixture "$name.kt") -Value "package x`n`nfun $name() = 1" -Encoding utf8
}
Set-FmsFileDoContent -LiteralPath (Join-Path $fixture 'existing.kt') -Value "package x`n`ndata class Offer(val url: String)" -Encoding utf8
Set-FmsFileDoContent -LiteralPath (Join-Path $fixture '.gitignore') -Value "ignored/`n" -Encoding utf8
# S3515: one generated record, a glob, so both a modified and a brand-new generated file are covered.
New-FmsFileDoItem -ItemType Directory -Force -Path (Join-Path $fixture 'docs') | Out-Null
Set-FmsFileDoContent -LiteralPath (Join-Path $fixture 'docs/DOCUMENT_REGISTRY.jsonl') -Encoding utf8 `
    -Value '{"id":"gen","paths":["docs/GEN*.md"],"generated":true}'
Set-FmsFileDoContent -LiteralPath (Join-Path $fixture 'docs/GEN.md') -Value '# generated' -Encoding utf8
& git -C $fixture init -q *> $null
# `git stash create` (S3182's baseline) writes a commit, so the fixture needs its own identity.
& git -C $fixture config user.email suite@example.com *> $null
& git -C $fixture config user.name suite *> $null
& git -C $fixture add -A *> $null
& git -C $fixture -c user.email=suite@example.com -c user.name=suite -c core.autocrlf=false commit -q -m base *> $null

$failures = 0
function Reset-Fixture {
    # `reset` first: an intent-to-add entry would otherwise make `checkout` rewrite the file it tracks.
    & git -C $fixture reset -q *> $null
    & git -C $fixture checkout -q -- . *> $null
    & git -C $fixture clean -qfd *> $null
}
function Invoke-Case {
    param([string]$Name, [int]$Expected, [string[]]$Arguments, [string]$Needle = '')
    $out = & $pwshExe -NoProfile -File $subject @Arguments 2>&1 | Out-String
    $code = [int]$LASTEXITCODE
    if ($code -eq $Expected -and (-not $Needle -or $out -match $Needle)) {
        Write-Host "  PASS  $Name"
    }
    else {
        Write-Host "  FAIL  $Name - exit $code (expected $Expected): $($out.Trim())"
        $script:failures++
    }
    Reset-Fixture
}
function Add-Line([string]$File, [string]$Line) {
    Add-FmsFileDoContent -LiteralPath (Join-Path $fixture $File) -Value $Line -Encoding utf8
}

Write-Host 'assert-trivial-scope.tests'

Add-Line 'a.kt' 'fun extra() = 2'
Invoke-Case 'a one-file edit with no new type passes' 0 @('-RepoRoot', $fixture, '-Id', 'S0001', '-Files', 'a.kt') 'PASS'

foreach ($name in 'a', 'b', 'c', 'd') { Add-Line "$name.kt" 'fun more() = 3' }
Invoke-Case 'four changed files escalate' 1 @('-RepoRoot', $fixture, '-Files', 'a.kt,b.kt,c.kt,d.kt') 'the Trivial limit is 3'

Add-Line 'a.kt' 'fun extra() = 2'
Set-FmsFileDoContent -LiteralPath (Join-Path $fixture 'e.kt') -Value 'package x' -Encoding utf8
Invoke-Case 'a new file escalates' 1 @('-RepoRoot', $fixture, '-Files', 'a.kt,e.kt') 'e\.kt is a new file'

# S3166: an ignored tree is in no commit, so the new-file rule cannot apply to it.
Add-Line 'a.kt' 'fun extra() = 2'
New-FmsFileDoItem -ItemType Directory -Force -Path (Join-Path $fixture 'ignored') | Out-Null
Set-FmsFileDoContent -LiteralPath (Join-Path $fixture 'ignored/x.md') -Value '# ignored' -Encoding utf8
Invoke-Case 'a gitignored path is not judged as new' 0 @('-RepoRoot', $fixture, '-Files', 'a.kt,ignored/x.md') 'PASS'

Add-Line 'a.kt' 'data class Extra(val id: Int)'
Invoke-Case 'an added class declaration escalates' 1 @('-RepoRoot', $fixture, '-Files', 'a.kt') 'adds'

# S4298: an edited declaration line of an existing class/interface/object is not judged as new.
Set-FmsFileDoContent -LiteralPath (Join-Path $fixture 'existing.kt') -Value "package x`n`ndata class Offer(val url: String, val title: String?)" -Encoding utf8
Invoke-Case 'a modified class declaration line passes' 0 @('-RepoRoot', $fixture, '-Files', 'existing.kt') 'PASS'

Set-FmsFileDoContent -LiteralPath (Join-Path $fixture 'existing.kt') -Value "package x`n`ndata class RenamedOffer(val url: String)" -Encoding utf8
Invoke-Case 'a renamed class declaration line still escalates' 1 @('-RepoRoot', $fixture, '-Files', 'existing.kt') 'adds'

Add-Line 'a.kt' '@Entity(tableName = "x")'
Invoke-Case 'an added Room entity escalates' 1 @('-RepoRoot', $fixture, '-Files', 'a.kt') 'Entity'

Add-Line 'a.kt' 'fun extra() = 2'
New-FmsFileDoItem -ItemType Directory -Force -Path (Join-Path $fixture 'PLAN') | Out-Null
Set-FmsFileDoContent -LiteralPath (Join-Path $fixture 'PLAN/S0001_x.md') -Value '# spec' -Encoding utf8
Invoke-Case 'the spec under PLAN/ is not judged' 0 @('-RepoRoot', $fixture, '-Files', 'a.kt,PLAN/S0001_x.md') 'PASS'

foreach ($name in 'a', 'b', 'c') { Add-Line "$name.kt" 'fun more() = 3' }
Add-Line 'docs/GEN.md' 'regenerated'
Set-FmsFileDoContent -LiteralPath (Join-Path $fixture 'docs/GEN2.md') -Value '# new generated' -Encoding utf8
Invoke-Case 'generated documents neither count nor read as new' 0 @('-RepoRoot', $fixture, '-Files', 'a.kt,b.kt,c.kt,docs/GEN.md,docs/GEN2.md') 'GEN2\.md is generated'

Invoke-Case 'no -Files is a bad invocation' 2 @('-RepoRoot', $fixture) 'cannot judge'

Invoke-Case '-RecordBaseline without -Id is a bad invocation' 2 @('-RepoRoot', $fixture, '-RecordBaseline') 'needs -Id'

# S3182: a sibling ticket's uncommitted type line must not be charged to this ticket. The snapshot
# is taken after that line exists and before this ticket's own edit, exactly as the Trivial path does.
Add-Line 'a.kt' 'data class SiblingLeftover(val id: Int)'
Invoke-Case 'a sibling type line without a baseline escalates' 1 @('-RepoRoot', $fixture, '-Id', 'S0002', '-Files', 'a.kt') 'SiblingLeftover'

Add-Line 'a.kt' 'data class SiblingLeftover(val id: Int)'
& $pwshExe -NoProfile -File $subject -RepoRoot $fixture -Id 'S0002' -RecordBaseline *> $null
Add-Line 'a.kt' 'fun mine() = 4'
Invoke-Case 'a baseline taken after the sibling line passes' 0 @('-RepoRoot', $fixture, '-Id', 'S0002', '-Files', 'a.kt') 'snapshot'

Add-Line 'a.kt' 'data class SiblingLeftover(val id: Int)'
& $pwshExe -NoProfile -File $subject -RepoRoot $fixture -Id 'S0002' -RecordBaseline *> $null
Add-Line 'a.kt' 'data class MineNow(val id: Int)'
Invoke-Case 'a type added after the baseline still escalates' 1 @('-RepoRoot', $fixture, '-Id', 'S0002', '-Files', 'a.kt') 'MineNow'

# S3872: the snapshot must leave the real index untouched - an unstaged edit stays unstaged.
Add-Line 'b.kt' 'fun unstaged() = 5'
& $pwshExe -NoProfile -File $subject -RepoRoot $fixture -Id 'S0003' -RecordBaseline *> $null
$staged = @(& git -C $fixture diff --cached --name-only)
if ($staged.Count -eq 0) { Write-Host '  PASS  the baseline leaves the real index untouched' }
else { Write-Host "  FAIL  the baseline staged: $($staged -join ', ')"; $failures++ }
Reset-Fixture

# S3872: a snapshot that cannot be taken must say "fallback to HEAD" when recorded and when judged,
# never pass HEAD off as a snapshot. A corrupt index is the reproducible stand-in for S3871's refusal.
$indexFile = Join-Path $fixture '.git/index'
$indexBackup = Join-Path $fixture '.git/index.suite-backup'
Copy-FmsFileDoItem -Source $indexFile -Destination $indexBackup -Replace -Permanent
Set-FmsFileDoContent -LiteralPath $indexFile -Value 'not an index' -Encoding ascii
$recordOut = & $pwshExe -NoProfile -File $subject -RepoRoot $fixture -Id 'S0004' -RecordBaseline 2>&1 | Out-String
$recordCode = [int]$LASTEXITCODE
Move-FmsFileDoItem -Source $indexBackup -Destination $indexFile -Replace -Permanent -NoUndo
if ($recordCode -eq 0 -and $recordOut -match 'fallback to HEAD') { Write-Host '  PASS  a failed snapshot announces the HEAD fallback' }
else { Write-Host "  FAIL  a failed snapshot announces the HEAD fallback - exit $recordCode`: $($recordOut.Trim())"; $failures++ }
Invoke-Case 'the judging run repeats the HEAD fallback' 0 @('-RepoRoot', $fixture, '-Id', 'S0004', '-Files', 'a.kt') 'baseline: fallback to HEAD'

# S4520: a file that existed untracked when the baseline was taken is an edit, not a creation.
function Write-Untracked([string]$File) {
    Set-FmsFileDoContent -LiteralPath (Join-Path $fixture $File) -Value "package x`n`nfun $([IO.Path]::GetFileNameWithoutExtension($File))() = 1" -Encoding utf8
}
function Save-Baseline([string]$Ticket) {
    & $pwshExe -NoProfile -File $subject -RepoRoot $fixture -Id $Ticket -RecordBaseline *> $null
}

Write-Untracked 'u.kt'
Save-Baseline 'S0005'
Add-Line 'u.kt' 'fun mine() = 4'
Invoke-Case 'an untracked file present at the baseline is not a new file' 0 @('-RepoRoot', $fixture, '-Id', 'S0005', '-Files', 'u.kt') 'PASS'

# The S4513 shape: the closure registered the file intent-to-add before the gate ran.
Write-Untracked 'u.kt'
Save-Baseline 'S0006'
Add-Line 'u.kt' 'fun mine() = 4'
& git -C $fixture add -N u.kt *> $null
Invoke-Case 'an intent-to-add file present at the baseline is not a new file' 0 @('-RepoRoot', $fixture, '-Id', 'S0006', '-Files', 'u.kt') 'PASS'

Write-Untracked 'u.kt'
Save-Baseline 'S0007'
Add-Line 'u.kt' 'data class Mine(val id: Int)'
Invoke-Case 'a type added to an untracked file after the baseline escalates' 1 @('-RepoRoot', $fixture, '-Id', 'S0007', '-Files', 'u.kt') 'adds'

Write-Untracked 'u.kt'
Save-Baseline 'S0008'
Write-Untracked 'n.kt'
Invoke-Case 'a file created after the baseline is still a new file' 1 @('-RepoRoot', $fixture, '-Id', 'S0008', '-Files', 'n.kt') 'n\.kt is a new file'

Write-Untracked 'u.kt'
Save-Baseline 'S0009'
$stagedAfter = @(& git -C $fixture diff --cached --name-only)
$stillUntracked = @(& git -C $fixture ls-files --others --exclude-standard)
if ($stagedAfter.Count -eq 0 -and $stillUntracked -contains 'u.kt') { Write-Host '  PASS  the baseline leaves an untracked file untracked' }
else { Write-Host "  FAIL  the baseline touched the real index: staged=[$($stagedAfter -join ', ')] untracked=[$($stillUntracked -join ', ')]"; $failures++ }
Reset-Fixture

# External repository support: an existing file in an external git repo is not new, an uncommitted new file escalates.
$extFixture = Join-Path $repoRoot "temp/scratch/trivial-scope-ext-$PID"
if (Test-FmsFileDoPath -LiteralPath $extFixture) { Remove-FmsFileDoItem -Path $extFixture -Permanent }
New-FmsFileDoItem -ItemType Directory -Force -Path $extFixture | Out-Null
& git -C $extFixture init -q *> $null
& git -C $extFixture config user.email suite@example.com *> $null
& git -C $extFixture config user.name suite *> $null
Set-FmsFileDoContent -LiteralPath (Join-Path $extFixture 'ext-doc.md') -Value '# external doc' -Encoding utf8
& git -C $extFixture add 'ext-doc.md' *> $null
& git -C $extFixture -c user.email=suite@example.com -c user.name=suite commit -q -m 'base ext' *> $null

$extDocPath = (Join-Path $extFixture 'ext-doc.md') -replace '\\', '/'
Add-Line 'a.kt' 'fun extra() = 2'
Set-FmsFileDoContent -LiteralPath $extDocPath -Value '# modified external doc' -Encoding utf8
Invoke-Case 'an existing external catalog file is not judged as new' 0 @('-RepoRoot', $fixture, '-Files', "a.kt,$extDocPath") 'PASS'

$extNewPath = (Join-Path $extFixture 'ext-new.md') -replace '\\', '/'
Set-FmsFileDoContent -LiteralPath $extNewPath -Value '# brand new external file' -Encoding utf8
Invoke-Case 'a brand-new external catalog file escalates' 1 @('-RepoRoot', $fixture, '-Files', "a.kt,$extNewPath") 'is a new file'

Remove-FmsFileDoItem -Path $extFixture -Permanent -IgnoreErrors

Remove-FmsFileDoItem -Path $fixture -Permanent -IgnoreErrors

Write-Host ''
if ($failures -gt 0) {
    Write-Host "assert-trivial-scope.tests: FAIL ($failures case(s))."
    exit 1
}
Write-Host 'assert-trivial-scope.tests: PASS.'
exit 0
