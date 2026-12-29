#requires -Version 7.0
<#
.SYNOPSIS
    S0848 Phase 04: shared changed-files delta for count-vs-baseline ratchet gates.

.DESCRIPTION
    A count-ratchet gate normally scans all of src/main and compares the total against a
    committed integer baseline. Under post-change -ScopeToFile that full scan is wasteful
    (it re-counts the whole tree just to soften the verdict to advisory). This helper lets a
    gate judge only the CHANGED files with a real delta instead:

      new occurrences = max(0, count(working copy) - count(HEAD copy))   summed over changed files

    A "new occurrence" is one the uncommitted change INTRODUCED (present in the working file,
    absent from its committed HEAD version). Pre-existing (baselined) occurrences in the same
    file do not fail - they are already in HEAD. A brand-new file (absent from HEAD) counts all
    its occurrences as new (fail-closed: new code must not add the anti-pattern); a RENAMED file is
    compared against its pre-rename HEAD copy, so moving a file does not re-charge its existing
    occurrences to the change that moved it (S3244). This preserves
    the "count must not grow" guarantee for the changed file without a full-project scan, and
    without needing a per-file baseline (the integer baseline is untouched).

    Dot-source this file and call Measure-ChangedFileGrowth with the gate's OWN counting logic
    as the -CountInText callback, so the per-file count is byte-for-byte what the full scan uses.
    The full-scan path (no -ChangedFiles) is unaffected by this helper.
#>

# S1184: shared -ChangedFiles CSV-splitting normalizer (Expand-ChangedFiles).
$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

. (Join-Path $PSScriptRoot 'changed-files.ps1')

# A gate that judges N rules over the same changed files reads each file's HEAD copy and working copy
# once per process instead of once per rule. Measured on 3 .kt files and 84 rules: ~120 `git show` /
# `git diff` subprocesses cost 12.6 s of a 16.7 s run; one read per path costs 0.4 s. The working copy
# is keyed by length and write time, so an edit made between two calls in one process is re-read. HEAD
# and the rename table cannot move under a running gate; Clear-ChangedFileDeltaCache is the reset for
# a caller that commits mid-process.
$script:headTextCache = @{}
$script:workTextCache = @{}
$script:renameRecordCache = @{}

function Clear-ChangedFileDeltaCache {
    $script:headTextCache = @{}
    $script:workTextCache = @{}
    $script:renameRecordCache = @{}
}

# Returns the HEAD version text of a repo-relative path, or '' if untracked / git unavailable.
function Get-GitHeadText {
    param([Parameter(Mandatory)][string]$RepoRoot, [Parameter(Mandatory)][string]$RelPath)
    $cacheKey = "$RepoRoot|$RelPath"
    if ($script:headTextCache.ContainsKey($cacheKey)) { return $script:headTextCache[$cacheKey] }
    $result = ''
    try {
        $text = & git -C $RepoRoot show "HEAD:$RelPath" 2>$null | Out-String
        if ($LASTEXITCODE -eq 0) { $result = $text }
    }
    catch { $result = '' }
    $script:headTextCache[$cacheKey] = $result
    return $result
}

# The working copy text of an absolute path, or '' when absent; re-read when the file changed.
function Get-WorkingFileText {
    param([Parameter(Mandatory)][string]$AbsPath)
    if (-not (Test-FmsFileDoPath -LiteralPath $AbsPath)) { return '' }
    $info = [System.IO.FileInfo]::new($AbsPath)
    $stamp = '{0}|{1}' -f $info.Length, $info.LastWriteTimeUtc.Ticks
    $hit = $script:workTextCache[$AbsPath]
    if ($hit -and $hit.Stamp -eq $stamp) { return $hit.Text }
    $text = Get-FmsFileDoContent -LiteralPath $AbsPath -Raw
    if ($null -eq $text) { $text = '' }
    $script:workTextCache[$AbsPath] = @{ Stamp = $stamp; Text = $text }
    return $text
}

# S3244: the path a renamed file had in HEAD, or '' when it is not a rename. Without this, a rename
# reads as a brand-new file and every occurrence the file already carried counts as introduced today -
# renaming dialog_stream_offload_offer.xml to sheet_stream_offload_offer.xml scored 18 new hardcoded
# dimens that no edit added. Rename detection is git's (-M), so a rewritten file is still judged new.
function Get-GitRenameSource {
    param([Parameter(Mandatory)][string]$RepoRoot, [Parameter(Mandatory)][string]$RelPath)
    try {
        # No pathspec: git only reports a rename when BOTH halves are in the diff, so narrowing to the
        # new path returns a bare 'A' and the rename is invisible. One diff per repository per process.
        if (-not $script:renameRecordCache.ContainsKey($RepoRoot)) {
            $fetched = & git -C $RepoRoot diff -M --name-status --diff-filter=R HEAD 2>$null
            $script:renameRecordCache[$RepoRoot] = if ($LASTEXITCODE -eq 0) { @($fetched) } else { $null }
        }
        $records = $script:renameRecordCache[$RepoRoot]
        if ($null -eq $records) { return '' }
        foreach ($record in $records) {
            $fields = $record -split "`t"
            if ($fields.Count -ge 3 -and $fields[0] -match '^R' -and $fields[2] -eq $RelPath) { return $fields[1] }
        }
        return ''
    }
    catch { return '' }
}

# S4378 (CHECK-VERDICT rule 2.12): Get-GitHeadText answers '' for a failing git, which the delta below reads as
# "every occurrence is new". A tree whose HEAD cannot be resolved is an undetermined baseline, not a finding:
# COULD NOT VERIFY, exit 2. Memoised, because a delta check may call this once per rule.
$script:headResolvable = $null
function Assert-GitHeadResolvable {
    param(
        [Parameter(Mandatory)][string]$GateName,
        [Parameter(Mandatory)][string]$RepoRoot
    )
    if ($null -eq $script:headResolvable) {
        $script:headResolvable = $false
        try {
            & git -C $RepoRoot rev-parse --verify --quiet HEAD *> $null
            $script:headResolvable = ($LASTEXITCODE -eq 0)
        }
        catch { $script:headResolvable = $false }
    }
    if ($script:headResolvable) { return }
    Write-Host ("{0}: COULD NOT VERIFY (no resolvable HEAD to measure the delta against)" -f $GateName)
    exit 2
}

function Measure-ChangedFileGrowth {
    param(
        [Parameter(Mandatory)][AllowEmptyCollection()][string[]]$ChangedFiles,
        [Parameter(Mandatory)][string]$RepoRoot,
        [Parameter(Mandatory)][string[]]$Extensions,      # e.g. @('.kt') or @('.xml')
        [Parameter(Mandatory)][scriptblock]$CountInText,  # param([string]$text) -> [int]
        [string[]]$ExcludeNames = @()
    )

    $rootNorm = ($RepoRoot -replace '\\', '/').TrimEnd('/')
    $growth = 0
    $perFile = [System.Collections.Generic.List[object]]::new()

    # S1184: split a comma-joined -ChangedFiles into individual paths - pwsh -File binds a CSV as one
    # array element, which would otherwise be treated as a single bogus path that Test-Path misses.
    foreach ($cf in (Expand-ChangedFiles -ChangedFiles $ChangedFiles)) {
        if ([string]::IsNullOrWhiteSpace($cf)) { continue }
        $ext = [System.IO.Path]::GetExtension($cf)
        if ($Extensions -notcontains $ext) { continue }
        $name = [System.IO.Path]::GetFileName($cf)
        if ($ExcludeNames -contains $name) { continue }

        $abs = if ([System.IO.Path]::IsPathRooted($cf)) { $cf } else { Join-Path $RepoRoot $cf }
        $rel = ($abs -replace '\\', '/')
        if ($rel.ToLower().StartsWith($rootNorm.ToLower() + '/')) {
            $rel = $rel.Substring($rootNorm.Length + 1)
        }

        $workText = Get-WorkingFileText -AbsPath $abs
        $headText = Get-GitHeadText -RepoRoot $RepoRoot -RelPath $rel
        if ([string]::IsNullOrEmpty($headText)) {
            $renamedFrom = Get-GitRenameSource -RepoRoot $RepoRoot -RelPath $rel
            if ($renamedFrom) { $headText = Get-GitHeadText -RepoRoot $RepoRoot -RelPath $renamedFrom }
        }

        # S3255: the path rides along as a second positional argument so a predicate whose count is
        # a property of a file pair (landscape parity) sees it; existing param($text) predicates
        # are unaffected.
        $workCount = [int](& $CountInText $workText $rel)
        $headCount = [int](& $CountInText $headText $rel)
        $delta = $workCount - $headCount
        if ($delta -lt 0) { $delta = 0 }
        $growth += $delta
        $perFile.Add([pscustomobject]@{ Path = $rel; Work = $workCount; Head = $headCount; New = $delta })
    }

    [pscustomobject]@{ Growth = $growth; PerFile = $perFile }
}
