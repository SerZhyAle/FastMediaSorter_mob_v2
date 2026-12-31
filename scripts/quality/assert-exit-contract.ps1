#requires -Version 7.0
<#
.SYNOPSIS
    Gate: a documented exit code must actually be reachable (S1070).

.DESCRIPTION
    Under `$ErrorActionPreference = 'Stop'` a bare `Write-Error` raises a TERMINATING
    error. Any `exit N` written after it never runs, so the process dies with 1 and the
    intended code is silently lost. The message still prints, which is exactly why this
    survives review: the output looks right and only the number lies.

    The cure is one token - `Write-Error $msg -ErrorAction Continue` - after which the
    following `exit N` executes and the caller sees the code the script meant to send.

    This gate exists because the class keeps regrowing rather than because any single
    site is dramatic: S0082-era mutators, then close-and-log.ps1 (S1063), then 18 sites
    across 9 scripts (S1070). CLAUDE.md Rule 19/20 - a recurring finding becomes a
    mechanical gate.

    A site is reported only when all three hold, so legitimate code is left alone:
      1. the file runs under $ErrorActionPreference = 'Stop' - it either assigns the mode
         itself, or dot-sources a library that does (otherwise Write-Error is non-terminating
         already and the exit line is reached);
      2. a `Write-Error` carries no explicit -ErrorAction;
      3. an `exit N` with N != 1 starts within a few lines of where that statement ends.

    S1547 corrected condition 1. It used to read the scanned file's own lines only - true for a
    file with no dot-sources, wrong for one with them. The 21 scripts sourcing
    scripts/spec_catalog/_lib.ps1 - the whole spec-catalog toolchain, the path every status
    transition takes - inherit Stop from it, so rule A skipped them all while the summary printed
    PASS. Found on a live example: check-owner-inputs.ps1 documented exit 2 and delivered 1.
    The resolver reads ONE level and only a literal path spelled from $PSScriptRoot; a path built
    from a variable is left unresolved, because its value is not statically known and a guess
    would carry the mode into files that may never run under it. Rules B and C were never
    affected - both run before this condition.
    N = 1 is excluded deliberately: the collapse also produces 1, so such a site is
    already delivering its intended code and rewriting it would be noise.

    RULE C - a non-zero exit must carry a reason (S1338 phase 09). 480 recorded agent
    failures reported nothing but `Exit code 1`, which forces a blind re-run with
    different arguments just to learn what went wrong. So an `exit N` with N non-zero
    must be preceded, within a short lookback, by any `Write-*` call carrying an argument
    (project helpers such as Write-FailLine count), a direct `[Console]::Error.Write*`, a
    `throw` whose text a trap prints, or (S1368) a pipeline whose tail renders to the
    success stream - ConvertTo-Json/Csv/Xml, Format-Table/List/Wide, Out-Host/Default/String.
    Out-Null, Out-File and Set-Content are excluded on purpose: they swallow or divert the
    output instead of showing it. Block-comment bodies and `#` lines are skipped,
    and `exit $var` is
    ignored because its value is not statically known. Rule C ratchets against
    scripts/quality/exit-reason-baseline.txt: the count may fall, never rise.

    S2609 moved rule A off the line and onto the PowerShell parser. A `Write-Error (...)`
    wrapped over several physical lines used to be read one line at a time, so an
    `-ErrorAction Continue` sitting on a continuation line was outside what the scan could
    see. That cost both directions: a cured site was reported as a defect - measured on
    assert-wear-mirrored-strings.ps1:174, whose suggested fix was already applied - and an
    UNCURED wrapped site was missed exactly as silently, leaving the class this gate was
    written for unchecked wherever a statement breaks. Conditions 2 and 3 now read a
    `CommandAst` and an `ExitStatementAst`, which buys three things beyond the wrapped flag:
    a here-string body is no longer mistaken for code, `-ea` and any unambiguous prefix of
    -ErrorAction count as cured, and the `exit N` window is measured from the statement's
    LAST line instead of its first. A splatted `Write-Error @params` is spared - its
    parameter set is not statically known, and guessing is the over-block case K4 refuses.

    Rules B and C stay line-based on purpose: they read `exit` statements and printed
    reasons, neither of which a line break disturbs, and widening the rewrite would grow the
    failure surface of a gate that runs in the fast battery.

    A file the parser refuses falls back to the line scan and is NAMED in the report rather
    than dropped - a gate that skips a file silently answers a question nobody asked. The
    scanned roots hold no such file: assert-script-parses.ps1 (S2619) refuses one outright,
    since a file the parser cannot read cannot be executed either. The fallback stays as the
    degradation path, so if one ever appears between runs this gate names it instead of
    quietly reporting a verdict about a smaller set than its summary line claims.

    RULE D - a check names its verdict (S3423, contract CHECK-VERDICT rule 5). Every
    `assert-*.ps1` under the scanned roots carries, outside comments, the literals
    `<basename>: PASS` and `<basename>: FAIL`. A 2026-09-23 conformance sample found a gate
    whose passing run ended on a count line with no verdict word, and two thin wrappers
    whose only verdict line named the aggregator they forward to - a reader matching on the
    script's own name found nothing. Measured 2026-09-24: 62 of 147 checks lacked it - one of
    them, assert-fast-gates.ps1, composes its PASS word in a variable, which a lexical rule
    cannot see; it stays listed rather than widening the match to any interpolation. They
    are listed by path in scripts/quality/verdict-line-baseline.txt, which may only shrink:
    a listed script that now complies, or no longer exists, fails the gate until its line
    is removed. A -Path fixture probe gates with an empty list.

    RULE E - exit 2 has one spelling (S4056, contract CHECK-VERDICT 0.11 rule 5). The closed
    verdict set gained COULD NOT VERIFY, and "no other spelling stands in for it". Measured
    2026-10-02: the old CANNOT VERIFY sat 115 times in 64 scripts, lowercase "<subject>: cannot
    verify" in 45 more, the closure facade among them. Every scanned script - the .tests suites
    included, since they assert the word their subject prints - is refused when a code line
    carries the upper-case old word, a lowercase "<subject>: cannot|could not verify", or "FAIL (cannot verify)". No
    baseline: the migration that introduced the rule left none.

    RULE F - NOT APPLICABLE has one spelling (S4130, contract CHECK-VERDICT 0.12 item A). A check
    whose work the caller switched off exits 0 under "<subject>: NOT APPLICABLE", and the three
    aggregators read that word case-sensitively off the verdict line - a lowercase spelling is read
    as a pass. Every scanned script, the suites included, is refused when a code line carries a
    lowercase "<subject>: not applicable". No baseline: S4130 migrated the two sites it measured.

    RULE G - test counter writers use run=N skipped=M (CHECK-VERDICT 0.13).
    The parser distinguishes live output commands from comments and fixture bodies. Exact
    path-plus-command identities in test-count-baseline.txt allow only the existing residue;
    new writers and stale residue fail. Check aggregators count checks and are outside this rule.
    Without -Path it also reads maestro/, whose runners print flow counts; no other rule reads it.

    RULE H - a failing or undecided path names its verdict (S4367, contract CHECK-VERDICT rule 2.11:
    the verdict line is owed on every path that sets a verdict code, the failure path included). In
    every `assert-*.ps1` an `exit 1`, `exit 2` or `exit 3` with a constant code must have the check's
    own `<basename>: FAIL | COULD NOT VERIFY | PASS WITH ADVISORIES | PASS | NOT APPLICABLE` in a code
    line within the eight code lines above it, because a run that dies on that path otherwise hands
    its caller a number and a prose error nobody can match. Read off the parser, so a string that
    merely contains "exit 2" is not a site; `exit $code` is not judged (its value is not statically
    known); an exit that follows a `| ConvertTo-Json` pipeline within twelve lines is exempt, because
    its stdout is a JSON document by contract and a text line would corrupt it. Measured 2026-10-18:
    96 sites in 49 of 169 checks. No baseline: S4367 gave every one its line.

    RULE I - empty determined change set prints PASS (0 file(s) inspected) (S4378, CHECK-VERDICT
    rule 2.12). Every `assert-*.ps1` whose param block declares ChangedFiles, Files, Manifests or
    ChangedPaths must carry Write-EmptySetPass or the literal '0 file(s) inspected' in a code line,
    or be listed in scripts/quality/empty-set-form-exempt.txt. A listed check that carries the form,
    no longer declares the parameter, or no longer exists fails the gate. A -Path probe gates with an empty list.

    RULE J - a runner wrapper reports its skips (S4923, CHECK-VERDICT rule 2.13). A script that starts
    a runner whose pass can hide skipped tests (a Gradle JUnit task, Pester, pytest, unittest, go test,
    dotnet test, node --test, am instrument) reads the skip counter and prints skipped= in code. Exit 2
    on a skip that covers a declared input is behaviour a static read cannot prove: the shared readers
    carry it and their suites test it. Existing residue: scripts/quality/runner-skip-baseline.txt.

    RULE K - a wrapper maps the outcomes of what it wraps (S4923, CHECK-VERDICT rule 2.15). An exit
    that hands a native tool's own code to the caller (`exit $LASTEXITCODE` after gradle, adb, maestro,
    python and the other tools the library lists, or a variable or .ExitCode holding it) is refused;
    constants per branch are a mapping. A .ps1 child is not judged - a project script already answers
    in the 0..4 vocabulary. Existing residue: scripts/quality/exit-forward-baseline.txt.

    Both rules read the Rule G file set, node_modules excluded, through lib/runner-wrapper-contract.ps1.
    Their baselines are exact keys without line numbers that may only shrink: a new finding fails, and
    so does a listed one that the tree no longer holds. A -Path probe gates with empty lists.

    Exit codes:
      0 - no unreachable exit site, no silent script, Rule C at or below baseline,
          no unlisted or stale Rule D entry, no Rule H site, no Rule I violation, no new or stale
          Rule J or K finding (or report mode).
      1 - substantive failure: an unreachable exit site, a silent script, Rule C
          above its baseline, a Rule D check with no verdict line / a stale listing,
          a Rule E line spelling exit 2 other than COULD NOT VERIFY, or a Rule F line
          spelling NOT APPLICABLE in lowercase, new/stale Rule G test counters, a Rule H
          exit site with no verdict line of its own, a Rule I empty-set form violation / stale exempt
          row, or a new/stale Rule J or Rule K finding.
      2 - the gate itself cannot run (scan root missing). Distinct from 1 on purpose -
          this gate must not commit the very sin it audits.

.PARAMETER Gate
    Fail-closed: exit 1 when any unreachable exit site is found.

.PARAMETER Path
    Optional scan root (default: the repository's scripts/ directory). Accepts a single
    file, so the tests can point the gate at a fixture.

.PARAMETER Quiet
    Print only the expected/actual summary line.

.PARAMETER ReasonBaseline
    Override the Rule C ratchet. Without it a repo scan reads
    scripts/quality/exit-reason-baseline.txt and a -Path fixture probe is report-only
    (it cannot know which of the repo's baselined sites it is looking at). Pass 0 to make
    a fixture assert that a reasonless exit is refused.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-exit-contract.ps1 -Gate
.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-exit-contract.ps1 -Path temp/probe.ps1
#>
[CmdletBinding()]
param(
    [switch]$Gate,
    [string]$Path = '',
    [switch]$Quiet,
    [int]$ReasonBaseline = -1
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

. (Join-Path $PSScriptRoot 'lib/test-count-contract.ps1')
. (Join-Path $PSScriptRoot 'lib/runner-wrapper-contract.ps1')

# The gate's own refusal path must reach its own exit code - see the note above.
function Reject([string]$msg) {
    Write-Error $msg -ErrorAction Continue
    Write-Host "assert-exit-contract: COULD NOT VERIFY ($msg)"
    exit 2
}

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..' '..')).Path

# S1192: scripts/ is not the only place we keep executable scripts. The catalog tooling lives under
# dev/, is called in loops that test $LASTEXITCODE, and was outside this gate entirely - which is how
# seven scripts that never set an exit code at all went unnoticed until a wrapper reported five
# successful writes as five failures. Vendored trees (.venv, .github hooks) and agent-local scripts
# (.claude) stay out: not our code, not our contract.
$defaultRoots = @(
    (Join-Path $repoRoot 'scripts'),
    (Join-Path $repoRoot 'dev/CATALOG/scripts'),
    (Join-Path $repoRoot 'dev/ACTIVITY_CATALOG/scripts')
)
if ($Path) {
    $scanRoots = @($Path)
    if (-not (Test-FmsFileDoPath $Path)) { Reject "Scan root not found: $Path" }
} else {
    $defaultExists = @(Test-FmsFileDoPath -LiteralPath $defaultRoots)
    $scanRoots = @(for ($i = 0; $i -lt $defaultRoots.Count; $i++) { if ($defaultExists[$i]) { $defaultRoots[$i] } })
    if ($scanRoots.Count -eq 0) { Reject "No scan root found under: $repoRoot" }
}

# Rule B applies only where a caller reads the exit code in a loop. Repo-wide it would flag ~150
# scripts whose callers rely on exceptions instead, which is a different (and legitimate) contract.
$silenceRuleRoots = @(
    (Join-Path $repoRoot 'dev/CATALOG/scripts'),
    (Join-Path $repoRoot 'dev/ACTIVITY_CATALOG/scripts')
)

# How far after a Write-Error an `exit N` still counts as "the code it meant to send".
# 3 covers the observed shapes (same line; next line; a closing brace between).
$lookahead = 3

# Rule C: how far BACK from an `exit N` a printed reason still counts as that exit's reason.
# 4 covers the observed shapes (same line via `;`; the line above; a closing brace or a
# blank line between the message and the exit).
$reasonLookback = 4
$reasonBaselineFile = Join-Path $PSScriptRoot 'exit-reason-baseline.txt'

# Rule D: the scripts that predate the rule, by repo-relative path. A -Path fixture probe gates with an
# empty residue so it can assert the refusal; it cannot know which of the repo's residue it is looking at.
$verdictBaselineFile = Join-Path $PSScriptRoot 'verdict-line-baseline.txt'
$verdictResidue = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
if (-not $Path -and (Test-FmsFileDoPath -LiteralPath $verdictBaselineFile)) {
    foreach ($l in (Get-FmsFileDoContent -LiteralPath $verdictBaselineFile)) {
        $t = $l.Trim()
        if ($t -and -not $t.StartsWith('#')) { [void]$verdictResidue.Add($t) }
    }
}

# Rule I (S4378, CHECK-VERDICT rule 2.12): exempt checks outside the empty-set PASS line requirement.
# A -Path fixture probe gates with an empty list.
$emptySetExemptFile = Join-Path $PSScriptRoot 'empty-set-form-exempt.txt'
$emptySetExempt = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
$emptySetExemptMalformed = [System.Collections.Generic.List[string]]::new()
if (-not $Path -and (Test-FmsFileDoPath -LiteralPath $emptySetExemptFile)) {
    foreach ($l in (Get-FmsFileDoContent -LiteralPath $emptySetExemptFile)) {
        $t = $l.Trim()
        if (-not $t -or $t.StartsWith('#')) { continue }
        $parts = $t -split '\s*\|\s*'
        if ($parts.Count -lt 3 -or [string]::IsNullOrWhiteSpace($parts[0])) {
            $emptySetExemptMalformed.Add($t)
        } else {
            [void]$emptySetExempt.Add($parts[0].Trim())
        }
    }
}

# --- Condition 1, S1547: the terminating mode can be inherited ---------------------------------
# One predicate for both uses - the scanned file and any library it sources - so the two can never
# drift apart and let a mode through on one side that the other would refuse.
function Test-SetsStopMode([string[]]$lines) {
    foreach ($l in $lines) {
        # A commented-out assignment sets nothing. This matters most on the library side: a doc
        # comment in one shared file would otherwise hand the mode to every script sourcing it.
        if ($l -match '^\s*#') { continue }
        if ($l -match '\$ErrorActionPreference\s*=\s*[''"]Stop[''"]') { return $true }
    }
    return $false
}

# Literal, one level, anchored at $PSScriptRoot - the two forms actually written in this tree.
# `. $someVar` is deliberately not resolved; see the header note.
function Get-DotSourcedPaths([string[]]$lines, [string]$dir) {
    $paths = @()
    foreach ($l in $lines) {
        if ($l -match '^\s*#') { continue }
        if ($l -notmatch '^\s*\.\s') { continue }
        $m = [regex]::Match($l, 'Join-Path\s+\$PSScriptRoot\s+[''"]([^''"]+)[''"]')
        if ($m.Success) { $paths += (Join-Path $dir $m.Groups[1].Value); continue }
        $m = [regex]::Match($l, '^\s*\.\s+"?\$PSScriptRoot[\\/]([^"'']+?)"?\s*$')
        if ($m.Success) { $paths += (Join-Path $dir $m.Groups[1].Value) }
    }
    return $paths
}

# One shared library serves 21 callers here, so its verdict is memoised: the gate sits in the fast
# static battery and must not read the same file once per caller.
$script:stopModeMemo = @{}
function Test-LibrarySetsStop([string]$path) {
    if (-not $path) { return $false }
    $key = $path.ToLowerInvariant()
    if ($script:stopModeMemo.ContainsKey($key)) { return $script:stopModeMemo[$key] }
    $verdict = $false
    if (Test-FmsFileDoPath -LiteralPath $path -PathType Leaf) {
        $libLines = Get-FmsFileDoContent -LiteralPath $path -ErrorAction SilentlyContinue
        if ($libLines) { $verdict = Test-SetsStopMode $libLines }
    }
    $script:stopModeMemo[$key] = $verdict
    return $verdict
}

# --- Rule A, the line-based form (S1070) -------------------------------------------------------
# Kept only as the fallback for a file the parser refuses (S2609). The scanned roots hold no such
# file - assert-script-parses.ps1 (S2619) refuses one outright - but skipping a file here would
# print a verdict about a smaller set than the summary line names, so the fallback stays.
function Get-RuleAFindingsByLine([string[]]$lines) {
    $found = @()
    for ($i = 0; $i -lt $lines.Count; $i++) {
        $line = $lines[$i]
        # Condition 2: a Write-Error with no explicit -ErrorAction. Skip comment lines -
        # a header explaining this very rule must not trip the gate that enforces it.
        if ($line -match '^\s*#') { continue }
        if ($line -notmatch 'Write-Error') { continue }
        if ($line -match '-ErrorAction') { continue }

        # Condition 3: an exit N (N != 1) within reach.
        for ($k = $i; $k -lt [Math]::Min($i + $script:lookahead + 1, $lines.Count); $k++) {
            if ($lines[$k] -match '\bexit\s+([2-9])\b') {
                $found += [pscustomobject]@{
                    Line = $i + 1
                    Code = [int]$Matches[1]
                    Text = $line.Trim()
                    Span = 1
                }
                break
            }
        }
    }
    return , $found
}

# --- Rule A, the parsed form (S2609) -----------------------------------------------------------
# A `Write-Error (...)` wrapped over several physical lines put its -ErrorAction on a continuation
# line, and the scan above reads one line at a time, so the flag was outside what it could see: a
# cured site was reported as a defect, and an UNcured wrapped site was missed the same way - the very
# class this gate exists for, unchecked wherever a statement breaks. The parser reads the whole
# invocation, so a line break stops meaning anything. Returns $null when the file does not parse, so
# the caller can tell "nothing found" from "could not look" - the distinction this gate audits.
function Get-RuleAFindingsByAst([string[]]$lines) {
    $tokens = $null
    $errors = $null
    $ast = [System.Management.Automation.Language.Parser]::ParseInput(
        ($lines -join "`n"), [ref]$tokens, [ref]$errors)
    if ($errors -and $errors.Count -gt 0) { return $null }

    # An `exit N` with N >= 2, keyed by the line it starts on. The old scan spelled this `[2-9]`, a
    # shorthand for the header's "N = 1 is excluded deliberately" that silently stopped at one digit,
    # so `exit 11` was never checked at all.
    $exitLines = @{}
    $exitAsts = $ast.FindAll(
        { param($n) $n -is [System.Management.Automation.Language.ExitStatementAst] }, $true)
    foreach ($e in $exitAsts) {
        if (-not $e.Pipeline) { continue }
        $expr = $e.Pipeline.GetPureExpression()
        if ($expr -isnot [System.Management.Automation.Language.ConstantExpressionAst]) { continue }
        if ($expr.Value -isnot [int]) { continue }
        $code = [int]$expr.Value
        if ($code -lt 2) { continue }
        $exitLines[$e.Extent.StartLineNumber] = $code
    }

    $found = @()
    $cmdAsts = $ast.FindAll(
        { param($n) $n -is [System.Management.Automation.Language.CommandAst] }, $true)
    foreach ($cmd in $cmdAsts) {
        if ($cmd.GetCommandName() -ne 'Write-Error') { continue }

        $cured = $false
        foreach ($el in $cmd.CommandElements) {
            # PowerShell binds any unambiguous prefix plus the -ea alias, so the literal spelling is
            # not the only cured shape a reader may have written.
            if ($el -is [System.Management.Automation.Language.CommandParameterAst]) {
                $p = $el.ParameterName
                if ($p -and ($p -eq 'ea' -or 'erroraction'.StartsWith($p.ToLowerInvariant()))) {
                    $cured = $true
                    break
                }
            }
            # A splatted call keeps its parameters in a hashtable whose contents are not statically
            # known. Guessing would over-block - the trade case K4 already refused for a dot-source
            # path assembled at run time.
            if ($el -is [System.Management.Automation.Language.VariableExpressionAst] -and $el.Splatted) {
                $cured = $true
                break
            }
        }
        if ($cured) { continue }

        # Condition 3, measured from the statement's LAST line: a five-line invocation used to run
        # past the three-line lookahead before the lookahead had anywhere left to look.
        $startLine = $cmd.Extent.StartLineNumber
        $endLine = $cmd.Extent.EndLineNumber
        for ($ln = $endLine; $ln -le $endLine + $script:lookahead; $ln++) {
            if (-not $exitLines.ContainsKey($ln)) { continue }
            $found += [pscustomobject]@{
                Line = $startLine
                Code = $exitLines[$ln]
                Text = $lines[$startLine - 1].Trim()
                Span = $endLine - $startLine + 1
            }
            break
        }
    }
    return , $found
}

$scanRootIsLeaf = if ($scanRoots.Count -gt 0) { @(Test-FmsFileDoPath -LiteralPath $scanRoots -PathType Leaf) } else { @() }
$files = @(for ($ri = 0; $ri -lt $scanRoots.Count; $ri++) {
    $root = $scanRoots[$ri]
    if ($scanRootIsLeaf[$ri]) {
        Get-Item -LiteralPath $root
    } else {
        # Skip scripts/<subject>.tests/ - a regression suite for this very gate has to carry the defect
        # verbatim as a fixture, and the scan is line-based, so it cannot tell a here-string fixture from
        # live code. Found by this gate's own harness on its first run. An explicit -Path still scans a
        # test file when one is aimed at deliberately.
        Get-FmsFileDoChildItem -LiteralPath $root -Recurse -File -Filter *.ps1 -ErrorAction SilentlyContinue |
            Where-Object { $_.DirectoryName -notmatch '\.tests($|[\\/])' }
    }
})

$findings = @()
$silent = @()
$reasonless = @()
$parseFallback = @()
$noVerdict = @()
$verdictScanned = @()
# Rule H: exit 1|2|3 sites of a check with no verdict line of its own above them.
$exitNoVerdict = @()
# Rule I: checks with change-set parameter missing form or stale exempt list entries.
$ruleIFailures = [System.Collections.Generic.List[object]]::new()
$seenChangeSetParamChecks = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
$staleExemptChecks = [System.Collections.Generic.List[object]]::new()
$oldSpelling = @()
# Rule E reads the suites too: the main scan skips them for rule A's sake, but a suite asserting the
# old word is exactly what would pin a subject to it.
$spellingFiles = @($files)
if (-not $Path) {
    $spellingFiles += @(foreach ($root in $scanRoots) {
        Get-FmsFileDoChildItem -LiteralPath $root -Recurse -File -Filter *.ps1 -ErrorAction SilentlyContinue |
            Where-Object { $_.DirectoryName -match '\.tests($|[\/])' }
    })
}
# The third form is a verdict word carrying the opposite outcome: "FAIL (cannot verify)" exits 2
# under a word that tells a tail reader the run found a defect.
$oldSpellingPattern = '(?-i)CANNOT[ ]VERIFY|[A-Za-z0-9)-]: (cannot|could not)[ ]verify\b|(FAIL|PASS) \((cannot|could not)[ ]verify'
# Rule F (S4130, CHECK-VERDICT 0.12 item A): the word for a deselected check is upper-case, because
# the aggregators read it off the verdict line case-sensitively and a lowercase spelling counts as a pass.
$naSpellingPattern = '(?-i)[A-Za-z0-9)-]: not[ ]applicable\b'
$naSpelling = @()
$testCountBaselineFile = Join-Path $PSScriptRoot 'test-count-baseline.txt'
$testCountBaseline = if (-not $Path -and (Test-FmsFileDoPath -LiteralPath $testCountBaselineFile)) {
    @(Get-FmsFileDoContent -LiteralPath $testCountBaselineFile)
} else { @() }
$runnerSkipBaselineFile = Join-Path $PSScriptRoot 'runner-skip-baseline.txt'
$runnerSkipBaseline = if (-not $Path -and (Test-FmsFileDoPath -LiteralPath $runnerSkipBaselineFile)) {
    @(Get-FmsFileDoContent -LiteralPath $runnerSkipBaselineFile)
} else { @() }
$exitForwardBaselineFile = Join-Path $PSScriptRoot 'exit-forward-baseline.txt'
$exitForwardBaseline = if (-not $Path -and (Test-FmsFileDoPath -LiteralPath $exitForwardBaselineFile)) {
    @(Get-FmsFileDoContent -LiteralPath $exitForwardBaselineFile)
} else { @() }
# maestro/ is read by rules G, J and K only: its runners print flow counts and wrap the maestro CLI,
# while rules A-F, H and I were never scoped to it and would report a finding class nobody measured
# (S4894, S4923).
$testCountRoots = @($scanRoots)
if (-not $Path) {
    $maestroRoot = Join-Path $repoRoot 'maestro'
    if (Test-FmsFileDoPath -LiteralPath $maestroRoot) { $testCountRoots += $maestroRoot }
}
try {
    $tcRootIsLeaf = if ($testCountRoots.Count -gt 0) { @(Test-FmsFileDoPath -LiteralPath $testCountRoots -PathType Leaf) } else { @() }
    $testCountFiles = @(for ($ti = 0; $ti -lt $testCountRoots.Count; $ti++) {
        $root = $testCountRoots[$ti]
        if ($tcRootIsLeaf[$ti]) { Get-Item -LiteralPath $root }
        else { Get-FmsFileDoChildItem -LiteralPath $root -Recurse -File -Filter *.ps1 }
    })
    $legacyTestCounts = @(Get-LegacyTestCountWriter -Files @($testCountFiles.FullName) -RepoRoot $repoRoot)
    $testCountResidue = Get-TestCountResidue -Writers $legacyTestCounts -Baseline $testCountBaseline
    # Vendored node packages ship their own scripts; they are not wrappers of this repository.
    $wrapperFiles = @($testCountFiles.FullName | Where-Object { $_ -and $_ -notmatch '[\\/]node_modules[\\/]' })
    # Get-TestCountResidue is a plain exact-key comparison, so both new baselines reuse it.
    $skipBlind = @(Get-SkipBlindRunnerWrapper -Files $wrapperFiles -RepoRoot $repoRoot)
    $skipBlindResidue = Get-TestCountResidue -Writers $skipBlind -Baseline $runnerSkipBaseline
    $exitForwards = @(Get-UnmappedExitForward -Files $wrapperFiles -RepoRoot $repoRoot)
    $exitForwardResidue = Get-TestCountResidue -Writers $exitForwards -Baseline $exitForwardBaseline
} catch {
    Write-Host "assert-exit-contract: COULD NOT VERIFY - $($_.Exception.Message)"
    exit 2
}
foreach ($f in $spellingFiles) {
    $spellLines = Get-FmsFileDoContent -LiteralPath $f.FullName -ErrorAction SilentlyContinue
    if (-not $spellLines) { continue }
    $inBlock = $false
    for ($i = 0; $i -lt $spellLines.Count; $i++) {
        $spell = $spellLines[$i]
        if ($inBlock) { if ($spell -match '#>') { $inBlock = $false }; continue }
        if ($spell -match '^\s*<#' -and $spell -notmatch '#>') { $inBlock = $true; continue }
        if ($spell -match '^\s*#') { continue }
        if ($spell -cmatch $oldSpellingPattern) {
            $oldSpelling += [pscustomobject]@{
                File = $f.FullName.Replace($repoRoot + [IO.Path]::DirectorySeparatorChar, '') -replace '\\', '/'
                Line = $i + 1
                Text = $spell.Trim()
            }
        }
        if ($spell -cmatch $naSpellingPattern) {
            $naSpelling += [pscustomobject]@{
                File = $f.FullName.Replace($repoRoot + [IO.Path]::DirectorySeparatorChar, '') -replace '\\', '/'
                Line = $i + 1
                Text = $spell.Trim()
            }
        }
    }
}
foreach ($f in $files) {
    $lines = Get-FmsFileDoContent -LiteralPath $f.FullName -ErrorAction SilentlyContinue
    if (-not $lines) { continue }

    # Rule D (S3423, CHECK-VERDICT rule 5): an assert-*.ps1 names itself on its verdict line, with a
    # closed-set word on both outcomes. Lexical is enough - the subject is the file's own name, known
    # statically. Comments are stripped first, so a header's .EXAMPLE output cannot stand in for code.
    if ($f.Name -like 'assert-*.ps1') {
        $rel = $f.FullName.Replace($repoRoot + [IO.Path]::DirectorySeparatorChar, '') -replace '\\', '/'
        $verdictScanned += $rel
        $code = ((($lines -join "`n") -replace '(?s)<#.*?#>', '') -split "`n" |
            Where-Object { $_ -notmatch '^\s*#' }) -join "`n"
        $subject = [regex]::Escape($f.BaseName)
        if (-not (($code -match "$($subject):\s*PASS") -and ($code -match "$($subject):\s*FAIL"))) {
            $noVerdict += $rel
        }

        # Rule H (S4367, CHECK-VERDICT rule 2.11): the same name must stand within eight code lines above
        # every constant exit 1|2|3. The parser keeps a string that merely says "exit 2" out of the count.
        $verdictRx = [regex]::new("$($subject):\s*(PASS WITH ADVISORIES|PASS|FAIL|COULD NOT VERIFY|NOT APPLICABLE)")
        $hAst = [System.Management.Automation.Language.Parser]::ParseInput(($lines -join "`n"), [ref]$null, [ref]$null)
        foreach ($exitAst in $hAst.FindAll({ param($n) $n -is [System.Management.Automation.Language.ExitStatementAst] }, $true)) {
            if (-not $exitAst.Pipeline) { continue }
            $exitExpr = $exitAst.Pipeline.GetPureExpression()
            if ($exitExpr -isnot [System.Management.Automation.Language.ConstantExpressionAst] -or $exitExpr.Value -isnot [int]) { continue }
            if ($exitExpr.Value -lt 1 -or $exitExpr.Value -gt 3) { continue }
            $exitLine = $exitAst.Extent.StartLineNumber
            $above = @(for ($k = [Math]::Max(1, $exitLine - 8); $k -le $exitLine; $k++) { if ($lines[$k - 1] -notmatch '^\s*#') { $lines[$k - 1] } })
            if ($verdictRx.IsMatch($above -join "`n")) { continue }
            # A verb that renders JSON owes its caller a JSON document, not a text line.
            $jsonAbove = @(for ($k = [Math]::Max(1, $exitLine - 12); $k -lt $exitLine; $k++) { $lines[$k - 1] }) -join "`n"
            if ($jsonAbove -match '\|\s*ConvertTo-Json') { continue }
            $exitNoVerdict += [pscustomobject]@{ File = $rel; Line = $exitLine; Code = $exitExpr.Value }
        }

        # Rule I (S4378, CHECK-VERDICT rule 2.12): every assert-*.ps1 declaring a change-set parameter
        # must carry Write-EmptySetPass or '0 file(s) inspected' in a code line, or be listed in the exempt file.
        $hasChangeSetParam = $false
        if ($hAst.ParamBlock -and $hAst.ParamBlock.Parameters) {
            foreach ($p in $hAst.ParamBlock.Parameters) {
                $pName = $p.Name.VariablePath.UserPath
                if ($pName -in @('ChangedFiles', 'Files', 'Manifests', 'ChangedPaths')) {
                    $hasChangeSetParam = $true
                    break
                }
            }
        }
        $hasEmptySetForm = ($code -match '\bWrite-EmptySetPass\b') -or ($code -match '0 file\(s\) inspected')
        $isExempt = $emptySetExempt.Contains($f.BaseName)

        if ($hasChangeSetParam) {
            [void]$seenChangeSetParamChecks.Add($f.BaseName)
            if ($isExempt) {
                if ($hasEmptySetForm) {
                    $staleExemptChecks.Add([pscustomobject]@{ Name = $f.BaseName; Reason = 'carries the empty-set form but is listed in exempt file' })
                }
            } else {
                if (-not $hasEmptySetForm) {
                    $ruleIFailures.Add([pscustomobject]@{ File = $rel; Name = $f.BaseName; Reason = 'declares change-set parameter but lacks Write-EmptySetPass / 0 file(s) inspected' })
                }
            }
        } else {
            if ($isExempt) {
                $staleExemptChecks.Add([pscustomobject]@{ Name = $f.BaseName; Reason = 'listed in exempt file but does not declare a change-set parameter' })
            }
        }
    }

    # Rule C: an `exit N` (N non-zero) with no message printed just before it. Unlike rules A
    # and B this one does not depend on $ErrorActionPreference, so it runs over every file.
    $inBlockComment = $false
    for ($i = 0; $i -lt $lines.Count; $i++) {
        $line = $lines[$i]
        # A header's ".NOTES Exit codes:" prose is not code; block comments are skipped whole.
        if ($inBlockComment) {
            if ($line -match '#>') { $inBlockComment = $false }
            continue
        }
        if ($line -match '<#') { $inBlockComment = ($line -notmatch '#>'); continue }
        if ($line -match '^\s*#') { continue }
        # Token offsets distinguish trailing comments from executable exits without stripping '#'
        # inside a string. Rule C remains line-based for its reason lookback.
        if ($line -notmatch '(^|\s|\}|;)exit\s+([1-9]\d*)\b') { continue }
        $commentTokens = $null
        $commentErrors = $null
        [void][System.Management.Automation.Language.Parser]::ParseInput($line, [ref]$commentTokens, [ref]$commentErrors)
        $trailingComment = @($commentTokens | Where-Object Kind -eq Comment | Select-Object -First 1)
        $exitLine = if ($trailingComment.Count) { $line.Substring(0, $trailingComment[0].Extent.StartOffset) } else { $line }
        if ($exitLine -notmatch '(^|\s|\}|;)exit\s+([1-9]\d*)\b') { continue }
        $exitCode = [int]$Matches[2]

        $hasReason = $false
        $back = [Math]::Max(0, $i - $reasonLookback)
        for ($k = $i; $k -ge $back; $k--) {
            $cand = $lines[$k]
            if ($cand -match '^\s*#') { continue }
            # Any Write-* call with an argument counts, including project helpers such as
            # Write-FailLine / Write-Info, plus direct writes to the console streams.
            if ($cand -match '(Write-[A-Za-z]+\s+\S|\[Console\]::(Error|Out)\.Write)') { $hasReason = $true; break }
            if ($cand -match '^\s*throw\b') { $hasReason = $true; break }
            # S3461: the two baseline-write guards print their refusal with Write-Error before
            # returning false, so `if (-not (Test-BaselineWrite ..)) { exit 2 }` already says why.
            # Seven -UpdateBaseline paths were flagged, and a second Write-Error there would repeat it.
            if ($cand -match '\bTest-Baseline(Floor)?Write\b') { $hasReason = $true; break }
            # S1368: a pipeline that renders to the success stream is a printed reason too. The
            # machine-readable verbs matter most - `-Verb CheckContext` signals its outcome as a
            # JSON object plus exit 3, and the only "fix" this heuristic used to accept would have
            # been a Write-Error announcing an expected result and corrupting that JSON. The tail
            # cmdlet is what decides: Out-Null / Out-File / Set-Content swallow or divert output
            # and are deliberately absent from the list.
            if ($cand -match '\|\s*(ConvertTo-(Json|Csv|Xml)|Format-(Table|List|Wide)|Out-(Host|Default|String))\b') { $hasReason = $true; break }
        }
        if (-not $hasReason) {
            $reasonless += [pscustomobject]@{
                File = $f.FullName.Replace($repoRoot + [IO.Path]::DirectorySeparatorChar, '')
                Line = $i + 1
                Code = $exitCode
                Text = $line.Trim()
            }
        }
    }

    # Rule B (S1192): under the roots whose callers read $LASTEXITCODE, a script must state its
    # outcome. Falling off the end leaves the caller's $LASTEXITCODE untouched - on a first iteration
    # that is empty, and `if ($LASTEXITCODE -ne 0)` calls a success a failure. It fails the other way
    # too: a real error goes unnoticed when the previous command happened to exit 0.
    $inSilenceRoot = $silenceRuleRoots | Where-Object { $f.FullName.StartsWith($_, [StringComparison]::OrdinalIgnoreCase) }
    if ($inSilenceRoot) {
        $declaresExit = $false
        foreach ($l in $lines) {
            if ($l -match '^\s*#') { continue }
            if ($l -match '(^|\s|\}|;)exit\s') { $declaresExit = $true; break }
        }
        if (-not $declaresExit) {
            $silent += $f.FullName.Replace($repoRoot + [IO.Path]::DirectorySeparatorChar, '')
        }
    }

    # Condition 1: the file runs under Stop. Without it Write-Error does not terminate. The mode
    # counts whether the file assigns it or inherits it from a library it sources (S1547).
    $inheritedFrom = $null
    $underStop = Test-SetsStopMode $lines
    if (-not $underStop) {
        foreach ($lib in (Get-DotSourcedPaths $lines $f.DirectoryName)) {
            if (Test-LibrarySetsStop $lib) {
                $underStop = $true
                $inheritedFrom = $lib.Replace($repoRoot + [IO.Path]::DirectorySeparatorChar, '')
                break
            }
        }
    }
    if (-not $underStop) { continue }

    # Conditions 2 and 3 are the parser's job (S2609). A file it refuses is scanned by the old
    # line pass instead of being dropped, and named in the report below - "found nothing" and
    # "could not look" are the two answers this gate exists to keep apart.
    $ruleAHits = Get-RuleAFindingsByAst $lines
    if ($null -eq $ruleAHits) {
        $parseFallback += $f.FullName.Replace($repoRoot + [IO.Path]::DirectorySeparatorChar, '')
        $ruleAHits = Get-RuleAFindingsByLine $lines
    }
    foreach ($hit in $ruleAHits) {
        $findings += [pscustomobject]@{
            File = $f.FullName.Replace($repoRoot + [IO.Path]::DirectorySeparatorChar, '')
            Line = $hit.Line
            Code = $hit.Code
            Text = $hit.Text
            Span = $hit.Span
            Inherited = $inheritedFrom
        }
    }
}

if (-not $Quiet) {
    foreach ($x in $findings) {
        Write-Host ("  {0}:{1}  exit {2} unreachable - Write-Error terminates first" -f $x.File, $x.Line, $x.Code) -ForegroundColor Red
        # Without this line the file looks innocent: it carries no assignment of its own, and the
        # reader has no way to see why the rule applied to it at all.
        if ($x.Inherited) {
            Write-Host ("      runs under Stop inherited from {0}" -f $x.Inherited) -ForegroundColor DarkGray
        }
        Write-Host ("      {0}" -f $x.Text) -ForegroundColor DarkGray
        # The line printed above is only the first of several, and on its own it looks like a call
        # that could still carry the flag further down. Say how far the statement actually runs.
        if ($x.Span -gt 1) {
            Write-Host ("      statement spans lines {0}-{1}" -f $x.Line, ($x.Line + $x.Span - 1)) -ForegroundColor DarkGray
        }
    }
    if ($findings.Count -gt 0) {
        Write-Host ''
        Write-Host '  Fix: add -ErrorAction Continue to the Write-Error so the exit line is reached.' -ForegroundColor Yellow
    }
    foreach ($p in $parseFallback) {
        Write-Host ("  {0}  does not parse - rule A used the line scan for it (owned by S2619)" -f $p) -ForegroundColor DarkYellow
    }
    foreach ($s in $silent) {
        Write-Host ("  {0}  sets no exit code - the caller keeps whatever `$LASTEXITCODE it had" -f $s) -ForegroundColor Red
    }
    if ($silent.Count -gt 0) {
        Write-Host ''
        Write-Host '  Fix: end every terminating path with an explicit exit, and list the codes in the header.' -ForegroundColor Yellow
    }
}

# Rule C ratchets on a count. An explicit -Path run is a fixture probe, not the repo scan, so by
# default it reports without gating - it cannot know which of the repo's baselined sites it sees.
# -ReasonBaseline 0 turns a fixture into an assertion.
$reasonBaseline = if ($ReasonBaseline -ge 0) { $ReasonBaseline }
    elseif ($Path) { $reasonless.Count }
    elseif (Test-FmsFileDoPath -LiteralPath $reasonBaselineFile) {
        [int]((Get-FmsFileDoContent -LiteralPath $reasonBaselineFile -TotalCount 1).Trim())
    } else { 0 }

if (-not $Quiet -and $reasonless.Count -gt 0) {
    foreach ($x in $reasonless) {
        Write-Host ("  {0}:{1}  exit {2} with no reason printed" -f $x.File, $x.Line, $x.Code) -ForegroundColor Red
        Write-Host ("      {0}" -f $x.Text) -ForegroundColor DarkGray
    }
    Write-Host ''
    Write-Host '  Fix: print why before exiting - Write-Error "<what failed and what fixes it>" -ErrorAction Continue.' -ForegroundColor Yellow
}

# Rule D ratchets on NAMES, not a count: a count lets one fix pay for one new offender unseen. A listed
# script that now complies - or no longer exists - is stale and must leave the list, so the list shrinks.
$newNoVerdict = @($noVerdict | Where-Object { -not $verdictResidue.Contains($_) })
$staleVerdict = @($verdictResidue | Where-Object { $noVerdict -notcontains $_ } | Sort-Object)
if (-not $Quiet) {
    foreach ($v in $newNoVerdict) {
        Write-Host ("  {0}  prints no '<name>: PASS' and '<name>: FAIL' verdict line" -f $v) -ForegroundColor Red
    }
    if ($newNoVerdict.Count -gt 0) {
        Write-Host ''
        Write-Host ("  Fix: end every judging path with Write-Host '<script name>: PASS' or '<script name>: FAIL' (CHECK-VERDICT rule 5); '<script name>: COULD NOT VERIFY' for exit 2.") -ForegroundColor Yellow
    }
    foreach ($v in $staleVerdict) {
        Write-Host ("  {0}  is listed in verdict-line-baseline.txt but now complies or is gone" -f $v) -ForegroundColor Red
    }
    if ($staleVerdict.Count -gt 0) {
        Write-Host ''
        Write-Host '  Fix: delete those lines from scripts/quality/verdict-line-baseline.txt - the residue may only shrink.' -ForegroundColor Yellow
    }
}

if (-not $Quiet -and $oldSpelling.Count -gt 0) {
    foreach ($x in $oldSpelling) {
        Write-Host ("  {0}:{1}  spells exit 2 other than COULD NOT VERIFY" -f $x.File, $x.Line) -ForegroundColor Red
        Write-Host ("      {0}" -f $x.Text) -ForegroundColor DarkGray
    }
    Write-Host ''
    Write-Host "  Fix: print '<script name>: COULD NOT VERIFY' for exit 2 (CHECK-VERDICT 0.11 rule 5), and match that word in a suite." -ForegroundColor Yellow
}

if (-not $Quiet -and $naSpelling.Count -gt 0) {
    foreach ($x in $naSpelling) {
        Write-Host ("  {0}:{1}  spells NOT APPLICABLE in lowercase" -f $x.File, $x.Line) -ForegroundColor Red
        Write-Host ("      {0}" -f $x.Text) -ForegroundColor DarkGray
    }
    Write-Host ''
    Write-Host "  Fix: print '<script name>: NOT APPLICABLE (<what was switched off>)' with exit 0 when the caller switched the work off (CHECK-VERDICT 0.12 item A); a requested run that could not happen is '<script name>: COULD NOT VERIFY' with exit 2." -ForegroundColor Yellow
}

Write-Host ("assert-exit-contract: expected: 0 | actual: {0} unreachable exit site(s), {1} silent script(s), {2} reasonless exit(s) (baseline {3}), {4} verdict-less check(s) of {5} (residue {6}, stale {7}), {8} old exit-2 spelling(s), {9} lowercase not-applicable spelling(s)" -f $findings.Count, $silent.Count, $reasonless.Count, $reasonBaseline, $newNoVerdict.Count, $verdictScanned.Count, $verdictResidue.Count, $staleVerdict.Count, $oldSpelling.Count, $naSpelling.Count)

if (-not $Quiet) {
    foreach ($writer in $testCountResidue.New) {
        Write-Host ("  {0}:{1} legacy test counters: {2}" -f $writer.File, $writer.Line, $writer.Text)
    }
    foreach ($entry in $testCountResidue.Stale) { Write-Host "  stale test-count baseline: $entry" }
}
Write-Host ("assert-exit-contract rule G: expected: 0 new/stale | actual: {0} new, {1} stale (residue {2})" -f $testCountResidue.New.Count, $testCountResidue.Stale.Count, $testCountResidue.Count)

if (-not $Quiet) {
    foreach ($x in $exitNoVerdict) {
        Write-Host ("  {0}:{1}  exit {2} with no '<name>: FAIL | COULD NOT VERIFY | PASS WITH ADVISORIES' verdict line within eight lines above" -f $x.File, $x.Line, $x.Code) -ForegroundColor Red
    }
    if ($exitNoVerdict.Count -gt 0) {
        Write-Host ''
        Write-Host "  Fix: print the check's own verdict line right before the exit - FAIL for 1, COULD NOT VERIFY for 2, PASS WITH ADVISORIES for 3 (CHECK-VERDICT rule 2.11)." -ForegroundColor Yellow
    }
}
Write-Host ("assert-exit-contract rule H: expected: 0 | actual: {0} exit site(s) of a check with no verdict line of its own" -f $exitNoVerdict.Count)

# Rule I: checks in emptySetExempt that no longer exist
if (-not $Path) {
    $missingCandidates = @(foreach ($exName in $emptySetExempt) {
            if (-not $seenChangeSetParamChecks.Contains($exName)) {
                [pscustomobject]@{ Name = $exName; Path = (Join-Path (Join-Path $repoRoot 'scripts/quality') "$exName.ps1") }
            }
        })
    if ($missingCandidates.Count -gt 0) {
        $mcExists = @(Test-FmsFileDoPath -LiteralPath @($missingCandidates.Path))
        for ($i = 0; $i -lt $missingCandidates.Count; $i++) {
            if (-not $mcExists[$i]) {
                $staleExemptChecks.Add([pscustomobject]@{ Name = $missingCandidates[$i].Name; Reason = 'listed in exempt file but script does not exist' })
            }
        }
    }
}

if (-not $Quiet) {
    foreach ($f in $ruleIFailures) {
        Write-Host ("  {0}  declares change-set parameter but lacks Write-EmptySetPass / 0 file(s) inspected" -f $f.File) -ForegroundColor Red
    }
    foreach ($s in $staleExemptChecks) {
        Write-Host ("  {0}  is stale in empty-set-form-exempt.txt: {1}" -f $s.Name, $s.Reason) -ForegroundColor Red
    }
    foreach ($m in $emptySetExemptMalformed) {
        Write-Host ("  empty-set-form-exempt.txt  malformed row: {0}" -f $m) -ForegroundColor Red
    }
    if ($ruleIFailures.Count -gt 0 -or $staleExemptChecks.Count -gt 0 -or $emptySetExemptMalformed.Count -gt 0) {
        Write-Host ''
        Write-Host '  Fix: implement Write-EmptySetPass for empty determined set, or update/prune scripts/quality/empty-set-form-exempt.txt (CHECK-VERDICT rule 2.12).' -ForegroundColor Yellow
    }
}
$ruleITotal = $ruleIFailures.Count + $staleExemptChecks.Count + $emptySetExemptMalformed.Count
Write-Host ("assert-exit-contract rule I: expected: 0 | actual: {0} non-conforming check(s), {1} stale exempt row(s), {2} malformed row(s)" -f $ruleIFailures.Count, $staleExemptChecks.Count, $emptySetExemptMalformed.Count)

if (-not $Quiet) {
    foreach ($x in $skipBlindResidue.New) {
        Write-Host ("  {0}  starts {1} and has {2}" -f $x.File, $x.Runner, $x.Missing) -ForegroundColor Red
    }
    if ($skipBlindResidue.New.Count -gt 0) {
        Write-Host ''
        Write-Host '  Fix: read the runner report''s skip counter (Get-JUnitSuiteOutcome, Pester SkippedCount, the report''s skipped attribute), print skipped=<n> on the verdict line, and exit 2 when a skip covers a declared input (CHECK-VERDICT rule 2.13).' -ForegroundColor Yellow
    }
    foreach ($entry in $skipBlindResidue.Stale) {
        Write-Host "  stale runner-skip-baseline.txt line, delete it: $entry" -ForegroundColor Red
    }
    foreach ($x in $exitForwardResidue.New) {
        Write-Host ("  {0}:{1}  '{2}' hands the {3} exit code to the caller" -f $x.File, $x.Line, $x.Text, $x.Tool) -ForegroundColor Red
    }
    if ($exitForwardResidue.New.Count -gt 0) {
        Write-Host ''
        Write-Host '  Fix: map each outcome of the tool to 0/1/2/3 on purpose and write the mapping down in the wrapper (CHECK-VERDICT rule 2.15).' -ForegroundColor Yellow
    }
    foreach ($entry in $exitForwardResidue.Stale) {
        Write-Host "  stale exit-forward-baseline.txt line, delete it: $entry" -ForegroundColor Red
    }
}
Write-Host ("assert-exit-contract rule J: expected: 0 new/stale | actual: {0} new, {1} stale (residue {2})" -f $skipBlindResidue.New.Count, $skipBlindResidue.Stale.Count, $skipBlindResidue.Count)
Write-Host ("assert-exit-contract rule K: expected: 0 new/stale | actual: {0} new, {1} stale (residue {2})" -f $exitForwardResidue.New.Count, $exitForwardResidue.Stale.Count, $exitForwardResidue.Count)
$wrapperTotal = $skipBlindResidue.New.Count + $skipBlindResidue.Stale.Count + $exitForwardResidue.New.Count + $exitForwardResidue.Stale.Count

if ($Gate -and ($findings.Count -gt 0 -or $silent.Count -gt 0 -or $reasonless.Count -gt $reasonBaseline -or $newNoVerdict.Count -gt 0 -or $staleVerdict.Count -gt 0 -or $oldSpelling.Count -gt 0 -or $naSpelling.Count -gt 0 -or $testCountResidue.New.Count -gt 0 -or $testCountResidue.Stale.Count -gt 0 -or $exitNoVerdict.Count -gt 0 -or $ruleITotal -gt 0 -or $wrapperTotal -gt 0)) {
    Write-Host 'assert-exit-contract: FAIL - unreachable or silent exit, missing verdict, invalid verdict spelling, new/stale legacy test counters, exit site with no verdict line, rule I empty-set form violation, or a new/stale runner-wrapper finding (rules J, K).' -ForegroundColor Red
    exit 1
}
if (-not $Quiet -and $findings.Count -eq 0 -and $silent.Count -eq 0 -and $newNoVerdict.Count -eq 0 -and $staleVerdict.Count -eq 0 -and $oldSpelling.Count -eq 0 -and $naSpelling.Count -eq 0 -and $testCountResidue.New.Count -eq 0 -and $testCountResidue.Stale.Count -eq 0 -and $exitNoVerdict.Count -eq 0 -and $ruleITotal -eq 0 -and $wrapperTotal -eq 0) {
    Write-Host 'assert-exit-contract: PASS - every exit code is reachable, every scanned script sets one, every check names its verdict, and empty-set forms conform.' -ForegroundColor Green
}
exit 0
