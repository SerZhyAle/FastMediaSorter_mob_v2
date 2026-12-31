#requires -Version 7.0
<#
.SYNOPSIS
    Assert every directory holding .md documents is named by a document-registry record (S2618).

.DESCRIPTION
    The reverse direction of the document registry's own check. The harness validator
    (document_registry/validate.ps1) enforces registry -> disk: every record glob must find a live
    file. Nothing enforced disk -> registry, so a directory full of documents that no record names
    failed no gate and survived indefinitely - which is how the missing `.claude/rules/*.md` glob
    reached S2607 while dev/RULE_AND_SKILL_AUTHORING.md called that record exhaustive.

    This gate judges DIRECTORIES, not files (strategic ADR-2). Measured 2026-09-06: 8708 of 9151
    files under the document roots are named by no record, and a per-file rule would demand a
    baseline row for every one-off design note in dev/ - a refusal carrying forty justifications on
    its first run gets switched off rather than read. The failure this gate exists for is
    directory-shaped: no glob reached `.claude/rules/` at all.

    S4653 narrows that decision for the two file-level roots, docs/ and dev/ (DOC-INTERNAL-QUALITY rule 2 and item V):
    there every .md file must be matched by a record glob itself, or named by a baseline row - a file
    (`dev/foo.md`), a file glob (`dev/TASK_*.md`) or its directory. Measured 2026-11-15: 32 files under
    docs/ and dev/ sat in covered directories with no record naming them, so a new file dropped into a
    covered folder passed. The other roots keep the directory rule.

    The local, gitignored registry dev/DOCUMENT_REGISTRY.jsonl is read when present (S4653): its globs name
    files like the tracked ones and count towards the covered set. An absent local registry is no finding.

    S4924: the record rules are the harness validator's and this gate keeps no copy of them - registry -> disk
    for both registries, the flags of a local record, ids unique across both, and the DOC-INTERNAL-QUALITY
    item W generator/check fields under -Strict (the profile declares the local registry, HARNESS-PROFILE
    rule 18). A tree that carries scripts/document_registry/validate.ps1 has that validator run with -Strict
    before the walk, and its refusal is this gate's refusal: the release scope is where this repository
    refuses a generated record naming neither field. A fixture tree carries no forwarder and is judged by
    the walk alone.

    The roots are DECLARED here, never derived from git (strategic ADR-1). Measured 2026-09-06, the
    git index answers "is this a maintained document" wrongly in both directions on this tree:
    `.claude/` is gitignored in full (.gitignore:71) yet carries the largest registered surface in
    the repository (the `repository-rules` record names six globs inside it), while
    scripts/mcp/docs-search-mcp/node_modules/ is tracked with 3390 files of which none is a document.

.PARAMETER RepoRoot
    Repository root to judge. Defaults to this script's grandparent. The contract suite passes a
    temporary tree here, which is the only way to prove the rule rather than the current tree.

.PARAMETER Quiet
    Print the verdict line only. Used by assert-release-scope-gates.ps1.

.PARAMETER Gate
    Accepted and ignored. assert-release-scope-gates.ps1 passes -Gate to every gate it runs, and a
    [CmdletBinding()] script that does not declare it dies on a binding error before its first line -
    exit 1, with "A parameter cannot be found" where a coverage verdict should be. That reads as a
    real finding in the runner's summary, so the gate would have been permanently and mutely red.
    There is no advisory mode to select here: this gate is fatal either way, which is why the switch
    changes nothing. Regression case: "invoked the way the release-scope runner invokes it".

Exit codes:
    0 - every directory holding documents is covered by a record or accounted for in the baseline.
    1 - a directory or a file-level-root file is unaccounted for, a baseline reason is too thin, a
        baseline row is stale, or the registry validator refused under -Strict.
    2 - cannot verify: the registry is missing or unreadable, RepoRoot does not exist, or the registry
        validator could not run.
#>
[CmdletBinding()]
param(
    [string] $RepoRoot = '',
    [switch] $Quiet,
    [switch] $Gate
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

if ([string]::IsNullOrWhiteSpace($RepoRoot)) {
    $RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
}
if (-not (Test-FmsFileDoPath -LiteralPath $RepoRoot -PathType Container)) {
    Write-Host "assert-document-registry-coverage: COULD NOT VERIFY - no such directory: $RepoRoot" -ForegroundColor Yellow
    exit 2
}
$RepoRoot = (Resolve-Path -LiteralPath $RepoRoot).Path

# --- record rules: the harness validator's, run once before the walk -------------------------------
# S4924. This gate keeps no copy of them (see the header). A non-zero exit of the validator is a verdict
# being read here, not a terminating error of this gate, hence the local preference change.
$validatorPath = Join-Path $RepoRoot 'scripts/document_registry/validate.ps1'
if (Test-FmsFileDoPath -LiteralPath $validatorPath -PathType Leaf) {
    $pwshExe = (Get-Process -Id $PID).Path
    $ErrorActionPreference = 'Continue'
    $validatorOutput = @(& $pwshExe -NoProfile -File $validatorPath -Strict 2>&1 | ForEach-Object { [string]$_ })
    $validatorExit = $LASTEXITCODE
    $ErrorActionPreference = 'Stop'
    if ($validatorExit -ne 0) {
        foreach ($line in $validatorOutput) { Write-Host "  $line" -ForegroundColor Red }
        if ($validatorExit -eq 2) {
            Write-Host "assert-document-registry-coverage: COULD NOT VERIFY - the registry validator could not run" -ForegroundColor Yellow
            exit 2
        }
        Write-Host "assert-document-registry-coverage: FAIL (registry validator refused under -Strict)" -ForegroundColor Red
        exit 1
    }
    if (-not $Quiet) {
        foreach ($line in $validatorOutput) { Write-Host "  $line" -ForegroundColor Gray }
    }
}

# A document is a .md file. Widening this set is a strategic extension point (section 5.3), not a
# free change: every added extension drags its own tree of data files into the baseline.
$documentExtensions = @('.md')

# Where a maintained document can live. This list is the answer to "what counts as a document" and
# is meant to be edited when a new documentation tree appears - see ADR-1 for why it cannot be
# derived. The repository root is walked non-recursively (CLAUDE.md, AGENTS.md, README.md live there).
$documentRoots = @(
    'docs', 'dev', '.claude', '.github', '.agents',
    'maestro', 'store_assets', 'play', 'delivery', 'scripts'
)

# Roots judged per FILE rather than per directory (S4653, DOC-INTERNAL-QUALITY rule 2). Kept to the two
# trees whose one-off notes are few enough to excuse by name; widening it is a decision, not a free edit.
$fileLevelRoots = @('docs', 'dev')

# Trees that are never documents, skipped during the walk rather than excused row by row. A baseline
# row is a DECISION about a repository tree; these are categories, and listing 3390 vendored files
# as decisions would bury the two rows that carry real judgement.
$excludedSegments = @(
    'node_modules',   # vendored third-party dependency trees - upstream's documents, not ours
    '.git',           # git's own object store
    'build',          # gradle output, regenerated on every build
    '__pycache__'     # python bytecode cache
)
$excludedPrefixes = @(
    'PLAN/',          # spec journal and ticket files - their own lifecycle and gates, not documents
    'temp/',          # scratch and artifacts, CLAUDE.md Rule 1
    'V1/',            # read-only zone, CLAUDE.md Rule 4
    'v2_6/',          # read-only zone, CLAUDE.md Rule 4
    'spec_v2/',       # read-only zone, CLAUDE.md Rule 4
    'dev/archive/'    # read-only zone, CLAUDE.md Rule 4
)

function Test-ExcludedPath {
    <#
        A directory is excluded when any of its segments names a category above, or when its path
        starts with an excluded prefix. Segment matching also covers the test trees: a directory
        named `tests` or ending in `.tests` holds fixtures, and a fixture that happens to be called
        CLAUDE.md is not a document anyone maintains.
    #>
    param([string] $RelativeDirectory)

    foreach ($prefix in $excludedPrefixes) {
        if ($RelativeDirectory.StartsWith($prefix, [StringComparison]::OrdinalIgnoreCase)) { return $true }
        if ("$RelativeDirectory/" -eq $prefix) { return $true }
    }
    foreach ($segment in ($RelativeDirectory -split '/')) {
        if (-not $segment) { continue }
        if ($excludedSegments -contains $segment.ToLowerInvariant()) { return $true }
        if ($segment -eq 'tests' -or $segment.EndsWith('.tests', [StringComparison]::OrdinalIgnoreCase)) { return $true }
    }
    return $false
}

function Test-BaselineRowMatches {
    <#
        A baseline row names one directory, or a subtree when it ends in `/**`. The subtree form
        exists because the excused trees here are per-agent: a new subagent creates a new memory
        directory, and a per-directory-only baseline would fail the gate on a tree the repository
        already decided about, teaching the next reader to add rows rather than to think.
    #>
    param([string] $Row, [string] $Directory)

    if ($Row.EndsWith('/**')) {
        $prefix = $Row.Substring(0, $Row.Length - 3)
        return ($Directory -ieq $prefix) -or $Directory.StartsWith("$prefix/", [StringComparison]::OrdinalIgnoreCase)
    }
    return ($Directory -ieq $Row)
}

function Get-RelativeDirectory {
    <#
        The directory a file sits in, repository-relative with forward slashes. A file at the
        repository root reports '.', which is a directory the baseline and the covered set can both
        name - '' would silently prefix-match everything.
    #>
    param([string] $FullPath)

    $relative = $FullPath.Substring($RepoRoot.Length).TrimStart('\', '/').Replace('\', '/')
    $lastSlash = $relative.LastIndexOf('/')
    if ($lastSlash -lt 0) { return '.' }
    return $relative.Substring(0, $lastSlash)
}

function Get-RelativePath {
    param([string] $FullPath)
    return $FullPath.Substring($RepoRoot.Length).TrimStart('\', '/').Replace('\', '/')
}

function Test-FileLevelRoot {
    param([string] $RelativeFile)
    foreach ($fileRoot in $fileLevelRoots) {
        if ($RelativeFile.StartsWith("$fileRoot/", [StringComparison]::OrdinalIgnoreCase)) { return $true }
    }
    return $false
}

function Test-FileRow {
    # A row whose left side ends in a document extension names files, not a directory.
    param([string] $Row)
    return @($documentExtensions | Where-Object { $Row.EndsWith($_, [StringComparison]::OrdinalIgnoreCase) }).Count -gt 0
}

$errors = [System.Collections.Generic.List[string]]::new()

# --- covered set: every directory a record glob actually reaches -------------------------------
# Directory EQUALITY, never prefix: `.claude/` had covered siblings when `.claude/rules/` was
# missed, so a parent counting for its children would have passed the very gap this gate exists for.
$devRegPath = Join-Path $RepoRoot 'dev/DOCUMENT_REGISTRY.jsonl'
$devLocalRegPath = Join-Path $RepoRoot 'dev/DOCUMENT_REGISTRY.local.jsonl'
$docsRegPath = Join-Path $RepoRoot 'docs/DOCUMENT_REGISTRY.jsonl'
if ((Test-FmsFileDoPath -LiteralPath $docsRegPath) -and -not (Test-FmsFileDoPath -LiteralPath $devLocalRegPath)) {
    # Legacy/fixture layout: docs/DOCUMENT_REGISTRY.jsonl is main and dev/DOCUMENT_REGISTRY.jsonl is local.
    $registryPath = $docsRegPath
    $localRegistryPath = $devRegPath
} elseif (Test-FmsFileDoPath -LiteralPath $devRegPath) {
    $registryPath = $devRegPath
    $localRegistryPath = $devLocalRegPath
} else {
    Write-Host "assert-document-registry-coverage: COULD NOT VERIFY - registry not found: dev/DOCUMENT_REGISTRY.jsonl (or docs/DOCUMENT_REGISTRY.jsonl)" -ForegroundColor Yellow
    exit 2
}

$covered = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
$namedFiles = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
$recordCount = 0
$localRecordCount = 0
# The path .sza-profile.json declares as paths.localDocumentRegistry (HARNESS-PROFILE rule 18). Read here for
# the covered set only: the record rules of both registries are the validator's (S4924).
$registrySources = @(@{ Path = $registryPath; Local = $false })
if (Test-FmsFileDoPath -LiteralPath $localRegistryPath) { $registrySources += @{ Path = $localRegistryPath; Local = $true } }
$patterns = [System.Collections.Generic.List[string]]::new()
try {
    foreach ($source in $registrySources) {
        foreach ($line in Get-FmsFileDoContent -LiteralPath $source.Path -Encoding utf8) {
            if (-not "$line".Trim()) { continue }
            $record = $null
            try { $record = "$line".Trim() | ConvertFrom-Json } catch { continue }
            if (-not ($record.PSObject.Properties.Name -contains 'paths')) { continue }
            if ($source.Local) { $localRecordCount++ } else { $recordCount++ }
            foreach ($registered in @($record.paths)) {
                $patterns.Add((Join-Path $RepoRoot ("$registered" -replace '/', [IO.Path]::DirectorySeparatorChar)))
            }
        }
    }
    # All registered paths in one question: a call per path would cost more than the whole gate.
    foreach ($file in @(Get-FmsFileDoMatchedFile -Pattern $patterns.ToArray())) {
        [void]$covered.Add((Get-RelativeDirectory -FullPath $file.FullName))
        [void]$namedFiles.Add((Get-RelativePath -FullPath $file.FullName))
    }
} catch {
    Write-Host "assert-document-registry-coverage: COULD NOT VERIFY - $($_.Exception.Message)" -ForegroundColor Yellow
    exit 2
}

# --- baseline: the trees deliberately left out, each with a reason ------------------------------
$baselinePath = Join-Path $RepoRoot 'scripts/quality/document-registry-coverage-baseline.txt'
$baseline = [ordered]@{}
if (Test-FmsFileDoPath -LiteralPath $baselinePath) {
    $lineNumber = 0
    foreach ($line in Get-FmsFileDoContent -LiteralPath $baselinePath -Encoding utf8) {
        $lineNumber++
        $trimmed = "$line".Trim()
        if (-not $trimmed -or $trimmed.StartsWith('#')) { continue }
        $parts = $trimmed -split '\|', 2
        if ($parts.Count -lt 2) {
            $errors.Add("baseline L${lineNumber}: expected '<directory> | <reason>', got: $trimmed")
            continue
        }
        $directory = $parts[0].Trim().Replace('\', '/').TrimEnd('/')
        $reason = $parts[1].Trim()
        # The four-word floor is the one validate.ps1 already applies to sitemap_exclude reasons
        # (S1803). One standard for "say why" beats two, and "internal" is not a reason either here.
        $words = @(($reason -split '\s+') | Where-Object { $_ })
        if ($words.Count -lt 4) {
            $errors.Add("baseline L${lineNumber}: reason too thin for '$directory' - say what the tree is and who it is for")
        }
        if ($baseline.Contains($directory)) {
            $errors.Add("baseline L${lineNumber}: duplicate row for '$directory'")
        } else {
            $baseline[$directory] = $reason
        }
    }
}

# --- walk: every directory that holds a document ------------------------------------------------
$documentDirectories = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
$fileLevelFiles = [System.Collections.Generic.List[string]]::new()
foreach ($file in @(Get-FmsFileDoChildItem -LiteralPath $RepoRoot -File -ErrorAction SilentlyContinue)) {
    if ($documentExtensions -contains $file.Extension.ToLowerInvariant()) { [void]$documentDirectories.Add('.') }
}
foreach ($root in $documentRoots) {
    $rootFull = Join-Path $RepoRoot $root
    if (-not (Test-FmsFileDoPath -LiteralPath $rootFull -PathType Container)) { continue }
    foreach ($file in @(Get-FmsFileDoChildItem -LiteralPath $rootFull -Recurse -File -ErrorAction SilentlyContinue)) {
        if ($documentExtensions -notcontains $file.Extension.ToLowerInvariant()) { continue }
        $directory = Get-RelativeDirectory -FullPath $file.FullName
        if (Test-ExcludedPath -RelativeDirectory $directory) { continue }
        $relativeFile = Get-RelativePath -FullPath $file.FullName
        if (Test-FileLevelRoot -RelativeFile $relativeFile) { $fileLevelFiles.Add($relativeFile); continue }
        [void]$documentDirectories.Add($directory)
    }
}

# --- verdict ------------------------------------------------------------------------------------
$baselineRows = @($baseline.Keys)
$directoryRows = @($baselineRows | Where-Object { -not (Test-FileRow -Row $_) })
$fileRows = @($baselineRows | Where-Object { Test-FileRow -Row $_ })
$unaccounted = @($documentDirectories | Where-Object {
    $directory = $_
    if ($covered.Contains($directory)) { return $false }
    -not @($directoryRows | Where-Object { Test-BaselineRowMatches -Row $_ -Directory $directory }).Count
} | Sort-Object)
$unaccountedFiles = @($fileLevelFiles | Where-Object {
    $relativeFile = $_
    if ($namedFiles.Contains($relativeFile)) { return $false }
    if (@($fileRows | Where-Object { $relativeFile -like $_ }).Count) { return $false }
    $directory = $relativeFile.Substring(0, [Math]::Max(0, $relativeFile.LastIndexOf('/')))
    -not @($directoryRows | Where-Object { Test-BaselineRowMatches -Row $_ -Directory $directory }).Count
} | Sort-Object)
foreach ($relativeFile in $unaccountedFiles) {
    $errors.Add("$relativeFile is a document that no registry record names - add it to a record glob in " +
        "docs/DOCUMENT_REGISTRY.jsonl (or dev/DOCUMENT_REGISTRY.jsonl when gitignored), or add a file row to " +
        "scripts/quality/document-registry-coverage-baseline.txt saying what the file is and why it is not maintained")
}
foreach ($directory in $unaccounted) {
    $errors.Add("$directory holds documents that no registry record names - add a record (or a glob to an " +
        "existing one) in docs/DOCUMENT_REGISTRY.jsonl, or add a row to " +
        "scripts/quality/document-registry-coverage-baseline.txt saying what the tree is and who it is for")
}

# A row naming a tree that no longer holds documents is a decision about nothing, and it reads as
# one until someone checks - the same reason validate.ps1 refuses a sitemap_exclude naming a missing
# file. Covered counts as alive: a tree that got registered after being excused is a fixed problem,
# not a stale row, and failing there would punish the fix.
$fileLevelDirectories = @($fileLevelFiles | ForEach-Object { $_.Substring(0, [Math]::Max(0, $_.LastIndexOf('/'))) } | Select-Object -Unique)
foreach ($row in $baselineRows) {
    if (Test-FileRow -Row $row) {
        if (@($fileLevelFiles | Where-Object { $_ -like $row }).Count -gt 0) { continue }
        $errors.Add("baseline row '$row' names no document file - delete the row")
        continue
    }
    if (@($fileLevelDirectories | Where-Object { Test-BaselineRowMatches -Row $row -Directory $_ }).Count -gt 0) { continue }
    $matched = @($documentDirectories | Where-Object { Test-BaselineRowMatches -Row $row -Directory $_ })
    if ($matched.Count -gt 0) { continue }
    if (@($covered | Where-Object { Test-BaselineRowMatches -Row $row -Directory $_ }).Count -gt 0) { continue }
    $errors.Add("baseline row '$row' names no directory that holds documents - delete the row")
}

if ($errors.Count -gt 0) {
    Write-Host "assert-document-registry-coverage: FAIL ($($errors.Count) finding(s))" -ForegroundColor Red
    $errors | ForEach-Object { Write-Host "  $_" -ForegroundColor Red }
    exit 1
}

if (-not $Quiet) {
    Write-Host ("  records: {0} (+{1} local)   covered directories: {2}   document directories: {3}   file-level files: {4}   baseline rows: {5}" -f `
        $recordCount, $localRecordCount, $covered.Count, $documentDirectories.Count, $fileLevelFiles.Count, $baseline.Count) -ForegroundColor Gray
}
Write-Host "assert-document-registry-coverage: PASS (every document directory is registered or accounted for)" -ForegroundColor Green
exit 0
