#requires -Version 7.0
<#
.SYNOPSIS
    S3151: refuse a Trivial ticket whose changed set outgrew the Trivial checklist.

.DESCRIPTION
    /spec-all and /spec-code declare a ticket Trivial by checklist before any file exists (S3151
    ADR-3), so the declaration is checked here, at closure, against what was actually changed. The
    limits live in the `trivial` key of .sza-profile.json:
      maxFiles                    most paths the set may hold; deleted paths count
      forbidNewFiles              a path absent from HEAD is refused - new types, layouts and
                                  navigation graphs all arrive as new files
      forbiddenPatterns           regular expressions refused on added lines
      forbiddenPatternExtensions  extensions whose added lines are judged by forbiddenPatterns
    Paths under PLAN/ and temp/ are not judged: the Trivial spec itself lives there, gitignored.

    S3182: the base of the comparison is a per-ticket SNAPSHOT, not HEAD. This work tree always
    carries the uncommitted work of other open tickets, so every line a sibling left behind reads
    as added by this one - on S3180 a `data class` another ticket had written escalated a change
    that added no type at all. `-RecordBaseline` takes the snapshot before the first edit and
    writes its sha to temp/<Id>/trivial-base.txt; the judging run reads it from there. S3872: the
    snapshot is an unreferenced commit built from a private copy of the index (`git add -u`,
    `write-tree`, `commit-tree` under GIT_INDEX_FILE), so neither the real index nor the work tree
    is written and a stale index stat cannot refuse it the way it refused `git stash create`. A
    snapshot that still fails records HEAD plus a `fallback-to-HEAD` marker and says "fallback to
    HEAD" on its own line - at record time and again in every judging run. A missing, unreadable
    or pruned snapshot is NOT a refusal either: the run falls back to HEAD and says so.
    S4520: the snapshot also records untracked, non-ignored files (`git add -A --ignore-errors` on
    the same private index). "New" means absent from the snapshot, so a file that already existed
    untracked when the baseline was taken is an edit, not a creation, and a file the ticket creates
    afterwards is still new. Before this, `git cat-file -e <snapshot>:<path>` failed for every
    untracked file and a Trivial ticket editing one was escalated for creating nothing. A path
    untracked in the real index cannot be diffed against the snapshot directly (git reports it as
    deleted), so its added lines are read through a private index that holds it intent-to-add. A
    snapshot recorded before S4520, or the HEAD fallback, still reads an untracked file as new.

    S3515: a path the document registry (docs/DOCUMENT_REGISTRY.jsonl under -RepoRoot) marks
    `generated` is not judged at all - neither counted toward maxFiles nor tested as new. A
    generated document is rewritten by its generator, not chosen by the ticket: on S3514 the
    closure regenerated docs/SCRIPT_CHEATSHEET.md, it became the fourth file, and a three-file
    change left the Trivial path for the Simple one with nothing about the change being larger.

    S3166: a path git IGNORES is exempt from forbidNewFiles. A whole tree can be untracked by
    design - `.claude/` is here - and no commit ever holds it, so "absent from the base" cannot
    tell an edit from a creation there. The rule exists to catch new types, layouts and navigation
    graphs; applying it to an ignored tree escalated every edit under it instead.

    S4298: an edited declaration line of an existing class, interface or object is not judged as an
    added type. A modified line reads as added in git diff -U0, so if its type name also appears on a
    removed declaration line of the same file, it is an edit (e.g. constructor parameter added)
    rather than a new type.

.PARAMETER Id
    Ticket id, echoed in the verdict; also names the snapshot under temp/<Id>/.

.PARAMETER RecordBaseline
    Take the snapshot instead of judging. Requires -Id. Exits 0 after writing the sha.

.PARAMETER Files
    Comma-separated changed set, repository-relative.

.PARAMETER Deleted
    Comma-separated deleted paths; counted toward maxFiles, never judged as new.

.PARAMETER RepoRoot
    Work tree to judge. Defaults to this repository; the contract suite passes a fixture.

    Exit codes:
      0  trivial-scope: PASS - the set fits the checklist, or the baseline was recorded.
      1  trivial-scope: ESCALATE - the set outgrew it; the ticket continues on the Simple path.
      2  bad invocation - no -Files, -RecordBaseline without -Id, no readable `trivial` profile
         key, or not a git work tree.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-trivial-scope.ps1 -RecordBaseline -Id S3200

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-trivial-scope.ps1 -Id S3200 -Files "app_v2/src/main/res/values/strings.xml"
#>
[CmdletBinding()]
param(
    [string]$Id = '',
    [string]$Files = '',
    [string]$Deleted = '',
    [string]$RepoRoot = '',
    [switch]$RecordBaseline
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

. (Join-Path $PSScriptRoot 'lib/changed-files.ps1')

function Stop-BadInvocation([string]$Reason) {
    Write-Host "trivial-scope: cannot judge - $Reason"
    Write-Host "assert-trivial-scope: COULD NOT VERIFY ($Reason)"
    exit 2
}

function Split-PathList([string]$Text) {
    return @($Text -split ',' |
            ForEach-Object { ($_.Trim() -replace '\\', '/') -replace '^\./', '' } |
            Where-Object { $_ })
}

if (-not $RepoRoot) { $RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path }
if (-not (Test-FmsFileDoPath -LiteralPath $RepoRoot)) { Stop-BadInvocation "repo root '$RepoRoot' does not exist" }

& git -C $RepoRoot rev-parse --is-inside-work-tree *> $null
if ($LASTEXITCODE -ne 0) { Stop-BadInvocation "'$RepoRoot' is not a git work tree" }

. (Join-Path $PSScriptRoot 'lib/changed-files-delta.ps1')
Assert-GitHeadResolvable -GateName 'assert-trivial-scope' -RepoRoot $RepoRoot

$label = if ($Id) { "$Id " } else { '' }
function Stop-Escalate([string]$Reason) {
    Write-Host "trivial-scope: ${label}ESCALATE - $Reason"
    Write-Host "assert-trivial-scope: FAIL (${label}ESCALATE - $Reason)"
    exit 1
}
function Get-BaselinePath([string]$Ticket) {
    return (Join-Path $RepoRoot "temp/$Ticket/trivial-base.txt")
}
$HeadFallbackMarker = 'fallback-to-HEAD'

# Runs $Body with GIT_INDEX_FILE pointing at a private copy of the real index, so nothing the body
# stages reaches the real index or the work tree. Returns @{ Ok; Reason; Value }; Value is what the
# body returned.
function Invoke-WithPrivateIndex([scriptblock]$Body) {
    $indexPath = "$(& git -C $RepoRoot rev-parse --git-path index 2> $null)".Trim()
    if (-not $indexPath) { return @{ Ok = $false; Reason = 'git rev-parse --git-path index failed'; Value = $null } }
    if (-not [System.IO.Path]::IsPathRooted($indexPath)) { $indexPath = Join-Path $RepoRoot $indexPath }
    if (-not (Test-FmsFileDoPath -LiteralPath $indexPath)) { return @{ Ok = $false; Reason = "no index at $indexPath"; Value = $null } }
    $tempIndex = Join-Path ([System.IO.Path]::GetTempPath()) "trivial-scope-index-$PID-$([guid]::NewGuid().ToString('N'))"
    $previousIndex = $env:GIT_INDEX_FILE
    try {
        Copy-FmsFileDoItem -Source $indexPath -Destination $tempIndex -Replace -Permanent
        $env:GIT_INDEX_FILE = $tempIndex
        return @{ Ok = $true; Reason = ''; Value = (& $Body) }
    }
    catch { return @{ Ok = $false; Reason = $_.Exception.Message; Value = $null } }
    finally {
        if ($null -eq $previousIndex) { Remove-Item Env:GIT_INDEX_FILE -ErrorAction SilentlyContinue }
        else { $env:GIT_INDEX_FILE = $previousIndex }
        Remove-FmsFileDoItem -Path $tempIndex -Permanent -IgnoreErrors
    }
}

# S3872: `git stash create` refused a work tree whose index stat was stale ("not uptodate. Cannot
# merge") and the old code then recorded HEAD silently. A private copy of the index is refreshed and
# staged instead: the real index and the work tree are never written, and a failure is reported.
# S4520: untracked files are staged too, so "absent from the snapshot" means "created after it".
function New-WorkTreeSnapshot([string]$Parent) {
    $built = Invoke-WithPrivateIndex {
        $addOut = & git -C $RepoRoot add -u 2>&1 | Out-String
        if ($LASTEXITCODE -ne 0) { return @{ Sha = ''; Reason = "git add -u on a private index: $($addOut.Trim())"; Note = '' } }
        # --ignore-errors keeps one unreadable file from discarding the whole snapshot; the exit code
        # then only decides whether the untracked half is complete, and the gap is reported.
        $untrackedOut = & git -C $RepoRoot add -A --ignore-errors 2>&1 | Out-String
        $note = ''
        if ($LASTEXITCODE -ne 0) { $note = "some untracked files were not recorded: $($untrackedOut.Trim())" }
        $tree = "$(& git -C $RepoRoot write-tree 2> $null)".Trim()
        if (-not $tree) { return @{ Sha = ''; Reason = 'git write-tree on a private index failed'; Note = '' } }
        $sha = "$(& git -C $RepoRoot -c user.name=trivial-scope -c user.email=trivial-scope@localhost commit-tree $tree -p $Parent -m "trivial-scope baseline $Id" 2> $null)".Trim()
        if (-not $sha) { return @{ Sha = ''; Reason = 'git commit-tree failed'; Note = '' } }
        return @{ Sha = $sha; Reason = ''; Note = $note }
    }
    if (-not $built.Ok) { return @{ Sha = ''; Reason = $built.Reason; Note = '' } }
    return $built.Value
}

# `git diff <base> -- <path>` reports a path that is untracked in the real index as deleted, so an
# untracked path is diffed through a private index that holds it intent-to-add.
function Get-DiffLinesAgainstBase([string]$Repo, [string]$Base, [string]$Path) {
    if (-not $Repo) { return @() }
    & git -C $Repo ls-files --error-unmatch -- $Path *> $null
    if ($LASTEXITCODE -eq 0) { return @(& git -C $Repo diff -U0 $Base -- $Path) }
    if ($Repo -eq $RepoRoot) {
        $diffed = Invoke-WithPrivateIndex {
            & git -C $Repo add -N -- $Path *> $null
            return @(& git -C $Repo diff -U0 $Base -- $Path)
        }
        if (-not $diffed.Ok) { Stop-Escalate "$Path is untracked and its diff against the baseline could not be read ($($diffed.Reason))" }
        if ($null -eq $diffed.Value) { return @() }
        return @($diffed.Value)
    }
    else {
        return @(& git -C $Repo diff -U0 $Base -- $Path)
    }
}

if ($RecordBaseline) {
    if (-not $Id) { Stop-BadInvocation '-RecordBaseline needs -Id' }
    $head = "$(& git -C $RepoRoot rev-parse --verify -q HEAD 2> $null)".Trim()
    if (-not $head) { Stop-BadInvocation "'$RepoRoot' has no commit to use as a baseline" }
    $snapshot = New-WorkTreeSnapshot $head
    $basePath = Get-BaselinePath $Id
    New-FmsFileDoItem -ItemType Directory -Force -Path (Split-Path -Parent $basePath) | Out-Null
    if ($snapshot.Sha) {
        Set-FmsFileDoContent -LiteralPath $basePath -Value $snapshot.Sha -Encoding ascii
        Write-Host "trivial-scope: ${label}baseline $($snapshot.Sha)"
        if ($snapshot.Note) { Write-Host "trivial-scope: ${label}note - $($snapshot.Note)" }
        Write-Host "assert-trivial-scope: PASS (${label}baseline recorded)"
        exit 0
    }
    # The marker line lets the judging run repeat the warning instead of passing HEAD off as a snapshot.
    Set-FmsFileDoContent -LiteralPath $basePath -Value @($head, $HeadFallbackMarker) -Encoding ascii
    Write-Host "trivial-scope: ${label}snapshot failed - $($snapshot.Reason)"
    Write-Host "trivial-scope: ${label}fallback to HEAD $head - uncommitted sibling lines will read as this ticket's"
    Write-Host "assert-trivial-scope: PASS (${label}baseline recorded from the HEAD fallback)"
    exit 0
}

$changed = @(Split-PathList $Files)
$removed = @(Split-PathList $Deleted)
if ($changed.Count -eq 0 -and $removed.Count -eq 0) { Stop-BadInvocation 'no -Files given' }

$profilePath = Join-Path $RepoRoot '.sza-profile.json'
$trivial = $null
try { $trivial = (Get-FmsFileDoContent -LiteralPath $profilePath -Raw | ConvertFrom-Json).trivial }
catch { Stop-BadInvocation "unreadable profile '$profilePath': $($_.Exception.Message)" }
if ($null -eq $trivial) { Stop-BadInvocation "no 'trivial' key in $profilePath" }

$base = 'HEAD'
$baseSource = 'HEAD (no snapshot)'
if ($Id) {
    $basePath = Get-BaselinePath $Id
    if (Test-FmsFileDoPath -LiteralPath $basePath) {
        $candidate = ''
        $recordLines = @()
        try { $recordLines = @(Get-FmsFileDoContent -LiteralPath $basePath | ForEach-Object { "$_".Trim() } | Where-Object { $_ }) }
        catch { $recordLines = @() }
        if ($recordLines.Count -gt 0) { $candidate = $recordLines[0] }
        if ($recordLines -contains $HeadFallbackMarker) {
            $candidate = ''
            $baseSource = 'fallback to HEAD - the snapshot failed at -RecordBaseline, sibling lines count as this ticket''s'
        }
        if ($candidate) {
            & git -C $RepoRoot cat-file -e "$candidate^{commit}" 2> $null
            if ($LASTEXITCODE -eq 0) {
                $base = $candidate
                $baseSource = "snapshot $($candidate.Substring(0, [Math]::Min(12, $candidate.Length)))"
            }
            else { $baseSource = 'HEAD (snapshot pruned)' }
        }
    }
}
Write-Host "trivial-scope: ${label}baseline: $baseSource"

$generatedPatterns = [System.Collections.Generic.List[string]]::new()
$registryPath = Join-Path $RepoRoot 'dev/DOCUMENT_REGISTRY.jsonl'
if (-not (Test-FmsFileDoPath -LiteralPath $registryPath)) {
    $registryPath = Join-Path $RepoRoot 'docs/DOCUMENT_REGISTRY.jsonl'
}
if (Test-FmsFileDoPath -LiteralPath $registryPath) {
    foreach ($line in (Get-FmsFileDoContent -LiteralPath $registryPath -Encoding UTF8)) {
        if (-not "$line".Trim()) { continue }
        # A malformed line is the registry validator's finding, not this gate's: skip it.
        $record = $null
        try { $record = "$line" | ConvertFrom-Json } catch { continue }
        if (-not ($record.PSObject.Properties.Name -contains 'generated') -or -not $record.generated) { continue }
        foreach ($p in @($record.paths)) { $generatedPatterns.Add(([string]$p -replace '\\', '/')) }
    }
}
function Test-GeneratedPath([string]$Path) {
    foreach ($pattern in $generatedPatterns) {
        if ($Path -ieq $pattern -or $Path -ilike $pattern -or $Path -ilike "$pattern/*") { return $true }
    }
    return $false
}

$judgedChanged = [System.Collections.Generic.List[string]]::new()
foreach ($path in @($changed | Where-Object { $_ -notmatch '^(PLAN|temp)/' })) {
    if (Test-GeneratedPath $path) {
        Write-Host "trivial-scope: ${label}$path is generated (document registry) - not counted."
        continue
    }
    $judgedChanged.Add($path)
}
$judgedRemoved = @($removed | Where-Object { $_ -notmatch '^(PLAN|temp)/' -and -not (Test-GeneratedPath $_) })
$total = $judgedChanged.Count + $judgedRemoved.Count
if ($total -eq 0) {
    # Every path is under PLAN/, temp/ or generated: nothing to judge, and said in the one form (CHECK-VERDICT 2.12).
    Write-EmptySetPass -GateName 'assert-trivial-scope'
    exit 0
}
if ($total -gt [int]$trivial.maxFiles) {
    Stop-Escalate "$total files changed, the Trivial limit is $($trivial.maxFiles)"
}

$extensions = @($trivial.forbiddenPatternExtensions)
$patterns = @($trivial.forbiddenPatterns)
$fullRepoRoot = [System.IO.Path]::GetFullPath($RepoRoot).TrimEnd('\', '/')
foreach ($path in $judgedChanged) {
    $resolvedPath = if ([System.IO.Path]::IsPathRooted($path)) {
        [System.IO.Path]::GetFullPath($path)
    } else {
        [System.IO.Path]::GetFullPath((Join-Path $RepoRoot $path))
    }
    $isUnderRepoRoot = $resolvedPath.StartsWith($fullRepoRoot + [System.IO.Path]::DirectorySeparatorChar, [System.StringComparison]::OrdinalIgnoreCase) -or
                       $resolvedPath.StartsWith($fullRepoRoot + [System.IO.Path]::AltDirectorySeparatorChar, [System.StringComparison]::OrdinalIgnoreCase) -or
                       ($resolvedPath -ieq $fullRepoRoot)

    if ($isUnderRepoRoot) {
        $targetRepo = $RepoRoot
        $targetRelPath = [System.IO.Path]::GetRelativePath($fullRepoRoot, $resolvedPath) -replace '\\', '/'
        $targetBase = $base
    } else {
        $parentDir = if (Test-FmsFileDoPath -LiteralPath $resolvedPath -PathType Container) { $resolvedPath } else { Split-Path -Parent $resolvedPath }
        $extRepo = if (Test-FmsFileDoPath -LiteralPath $parentDir) {
            (& git -C $parentDir rev-parse --show-toplevel 2>$null)
        } else { $null }

        if ($extRepo) {
            $targetRepo = $extRepo
            $targetRelPath = [System.IO.Path]::GetRelativePath($extRepo, $resolvedPath) -replace '\\', '/'
            $targetBase = 'HEAD'
        } else {
            $targetRepo = $null
            $targetRelPath = $path
            $targetBase = $null
        }
    }

    if ($targetRepo) {
        & git -C $targetRepo cat-file -e "${targetBase}:$targetRelPath" 2> $null
        if ($LASTEXITCODE -ne 0) {
            & git -C $targetRepo check-ignore -q -- $targetRelPath 2> $null
            if ($LASTEXITCODE -eq 0) {
                Write-Host "trivial-scope: ${label}$path is gitignored - no commit holds it, so it is not judged as new."
                continue
            }
            if ($trivial.forbidNewFiles) { Stop-Escalate "$path is a new file" }
            continue
        }
    } else {
        if (-not (Test-FmsFileDoPath -LiteralPath $resolvedPath)) {
            if ($trivial.forbidNewFiles) { Stop-Escalate "$path is a new file" }
            continue
        }
    }
    if ([System.IO.Path]::GetExtension($path) -notin $extensions) { continue }
    # -U0 leaves only the changed lines; the '+++' / '---' file headers are not added/removed lines.
    $diffLines = @(Get-DiffLinesAgainstBase $targetRepo $targetBase $targetRelPath)
    $added = @($diffLines | Where-Object { $_ -match '^\+(?!\+\+)' } | ForEach-Object { $_.Substring(1) })
    $removedLines = @($diffLines | Where-Object { $_ -match '^\-(?!\-\-)' } | ForEach-Object { $_.Substring(1) })

    $removedTypeNames = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::Ordinal)
    $typeDeclRegex = '^\s*(?:(?:public|private|internal|protected|abstract|open|sealed|data|enum|inner|value|annotation|fun)\s+)*(?:class|interface|object)\s+(\w+)'
    foreach ($rLine in $removedLines) {
        if ($rLine -match $typeDeclRegex) {
            [void]$removedTypeNames.Add($Matches[1])
        }
    }

    foreach ($line in $added) {
        foreach ($pattern in $patterns) {
            if ($line -match $pattern) {
                # S4298: an edited declaration line of an existing type (e.g. constructor parameter
                # added) reads as an added line in git diff -U0. If its type name also appears on a
                # removed declaration line of the same file, it is a modification, not a new type.
                if ($pattern.Contains('class|interface|object') -and $line -match $typeDeclRegex) {
                    $typeName = $Matches[1]
                    if ($removedTypeNames.Contains($typeName)) {
                        continue
                    }
                }
                Stop-Escalate "$path adds '$($line.Trim())' (pattern $pattern)"
            }
        }
    }
}

Write-Host "assert-trivial-scope: PASS (${label}$total file(s) within the Trivial checklist)"
exit 0
