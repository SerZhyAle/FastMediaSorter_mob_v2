#requires -Version 7.0
<#
.SYNOPSIS
    S2870: shared reader for the gate-placement registry and for runner membership.

.DESCRIPTION
    Dot-sourced by assert-gate-placement.ps1 (the verifier) and by measure-gate-frequency.ps1 (the
    placement report). The rule lives here once so the verdict written at closure and the view the
    operator reads at the release boundary cannot disagree - the S1621 rule.

    Membership is read from a script's STRING TOKENS, never from its raw text. Every runner's
    comment-based help enumerates the gates it runs, and assert-fast-gates.ps1 additionally
    describes gates that LEFT it for release scope; a text grep therefore reports a gate as wired
    by the very paragraph explaining that it is not. Measured 2026-09-10 while seeding the
    registry: the grep answer was 43/60/18 gates against the token answer's 39/59/17, and all four
    of the extra names were prose.

    The prerelease stage is fed by a command file as well as by its gate script: step 0.6 of
    /spec-prerelease invokes assert-deobfuscation-retained.ps1 directly, so a membership map that
    reads only .ps1 runners reports that gate as wired nowhere.

    Ticket openness (CHECK-PLACEMENT 0.10 rule 7) is read from a spec-catalog journal path the
    caller names - one JSON Lines record per ticket carrying `id` and `status`. Verified counts as
    closed, not open: a finished ticket will never come back to judge the seeded record that names
    it. The functions take the path as a parameter and hold no repository-root default, so the
    fixture suite can drive them from sandbox trees.

.NOTES
    Exit codes (CLAUDE.md Rule 7): none - this file defines functions and returns no exit code.
    A caller that dot-sources it and passes an unreadable path gets a terminating error.
#>

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

# The runner that satisfies each placement class, in the order a gate's real placement is decided.
# per-ticket comes first because a gate wired into the closure IS per-ticket whatever else lists it.
# fast-batch comes LAST on purpose: membership in the hand-typed batch is what a gate falls back to
# when no closure, release or build runner claims it, and it is never what satisfies per-ticket.
$script:GatePlacementPrecedence = @('per-ticket', 'release-scope', 'prerelease-content', 'build', 'fast-batch')

# Aggregators that match the assert-* glob but run other gates rather than checking anything.
$script:GatePlacementRunnerFiles = @(
    'assert-fast-gates.ps1'
    'assert-release-scope-gates.ps1'
    'assert-prerelease-content-gates.ps1'
)

# The journal statuses that mean a ticket can no longer act on anything - the two finished states.
# A seeded record whose owner reached one of them will never be judged by it; every other status,
# and only an id this set answers for, counts as an open owner.
$script:GatePlacementClosedTicketStatuses = @('Verified', 'Archived')

function Get-GatePlacementRegistryPath {
    param([Parameter(Mandatory)][string]$RepoRoot)
    return (Join-Path $RepoRoot 'scripts/quality/gate-placement.jsonl')
}

# Both return plain string arrays of fixed length > 1, so they are emitted bare: wrapping them with
# the comma operator would hand the caller a ONE-element array holding the array, and `@(..)` around
# that does not unroll it - the known-scope list then reads as the single value 'System.Object[]'.
function Get-GatePlacementRunnerNames {
    return $script:GatePlacementRunnerFiles
}

function Get-GatePlacementPrecedence {
    return $script:GatePlacementPrecedence
}

<#
.SYNOPSIS
    Gate script names referenced by one file, read from string tokens (.ps1) or command lines (.md).
#>
function Get-GateReferenceNames {
    param([Parameter(Mandatory)][string]$Path)

    $names = [System.Collections.Generic.HashSet[string]]::new()
    if (-not (Test-FmsFileDoPath -LiteralPath $Path)) { return , $names }

    if ($Path -like '*.md') {
        # A command driver is prose around shell lines; only a line that actually invokes pwsh is
        # an invocation, so a gate merely named in a sentence does not count as wired.
        foreach ($line in (Get-FmsFileDoContent -LiteralPath $Path)) {
            if ($line -notmatch 'pwsh') { continue }
            foreach ($m in [regex]::Matches($line, 'assert-[A-Za-z0-9-]+\.ps1')) { [void]$names.Add($m.Value) }
        }
        return , $names
    }

    $tokens = $null; $errors = $null
    [void][System.Management.Automation.Language.Parser]::ParseFile($Path, [ref]$tokens, [ref]$errors)
    foreach ($t in $tokens) {
        if ($t.Kind -notin @('StringLiteral', 'StringExpandable')) { continue }
        foreach ($m in [regex]::Matches([string]$t.Value, 'assert-[A-Za-z0-9-]+\.ps1')) { [void]$names.Add($m.Value) }
    }
    # Comma operator: a bare return enumerates the set into the pipeline, so a one-element set
    # arrives as a String, whose .Contains() is SUBSTRING matching and answers wrong in silence.
    return , $names
}

<#
.SYNOPSIS
    Gate script names referenced by one file and by the lib files it dot-sources.

.DESCRIPTION
    S3254: a runner's argument vectors can live in a dot-sourced lib beside it (the Rule 2 ceiling
    extraction of post-change.ps1), so a gate's only textual reference may sit one hop from the
    runner's own text. This follows exactly that hop: string tokens of the runner naming a
    lib/*.ps1 are resolved against the repo root when they carry it, else against the runner's own
    directory, and the lib's token references are unioned in. One level only - no lib in this tree
    dot-sources another.

    S4169: a gate defined in an argument vector ($argv* = @(..., assert-*.ps1, ...)) is counted as
    wired ONLY if its vector is actually consumed to read its verdict (via Invoke-GateChild,
    Invoke-FixedInputGate, Invoke-Gate, Invoke-Step, Invoke-AdvisoryStep, & $pwsh, etc.) or if the
    gate is directly referenced in a verdict-reading command. Merely starting it via Start-PooledGate
    or defining an unused argv does not satisfy wiring, so an unawaited pooled gate cannot masquerade
    as a per-ticket check.
#>
function Get-GateReferenceNamesWithLibs {
    param(
        [Parameter(Mandatory)][string]$Path,
        [Parameter(Mandatory)][string]$RepoRoot
    )

    if (-not (Test-FmsFileDoPath -LiteralPath $Path)) { return , [System.Collections.Generic.HashSet[string]]::new() }

    $tokens = $null; $errors = $null
    $runnerAst = [System.Management.Automation.Language.Parser]::ParseFile($Path, [ref]$tokens, [ref]$errors)
    $runnerDir = Split-Path -Parent $Path

    $allAsts = [System.Collections.Generic.List[System.Management.Automation.Language.ScriptBlockAst]]::new()
    $allAsts.Add($runnerAst)

    foreach ($t in $tokens) {
        if ($t.Kind -notin @('StringLiteral', 'StringExpandable')) { continue }
        $lib = [string]$t.Value
        if ($lib -notmatch '(^|[\\/])lib[\\/][A-Za-z0-9_-]+\.ps1$') { continue }
        $libPath = if ($lib -match '^([A-Za-z]:|[\\/])') { $lib }
            elseif ($lib -match '^scripts[\\/]') { Join-Path $RepoRoot $lib }
            else { Join-Path $runnerDir $lib }
        if (Test-FmsFileDoPath -LiteralPath $libPath) {
            $lTokens = $null; $lErrors = $null
            $allAsts.Add([System.Management.Automation.Language.Parser]::ParseFile($libPath, [ref]$lTokens, [ref]$lErrors))
        }
    }

    $allGateMatches = [System.Collections.Generic.HashSet[string]]::new()
    foreach ($ast in $allAsts) {
        $strExprs = $ast.FindAll({
            $args[0] -is [System.Management.Automation.Language.StringConstantExpressionAst] -or
            $args[0] -is [System.Management.Automation.Language.ExpandableStringExpressionAst]
        }, $true)
        foreach ($se in $strExprs) {
            $val = if ($se -is [System.Management.Automation.Language.StringConstantExpressionAst]) { $se.Value } else { $se.Extent.Text }
            foreach ($m in [regex]::Matches($val, 'assert-[A-Za-z0-9-]+\.ps1')) {
                [void]$allGateMatches.Add($m.Value)
            }
        }
    }

    $gateToArgvs = @{}
    foreach ($ast in $allAsts) {
        $assigns = $ast.FindAll({ $args[0] -is [System.Management.Automation.Language.AssignmentStatementAst] }, $true)
        foreach ($a in $assigns) {
            $leftText = $a.Left.Extent.Text
            if ($leftText -match '^\$([a-zA-Z0-9_]+)') {
                $varName = $Matches[1]
                if ($varName -like 'argv*') {
                    $rightText = $a.Right.Extent.Text
                    foreach ($m in [regex]::Matches($rightText, 'assert-[A-Za-z0-9-]+\.ps1')) {
                        if (-not $gateToArgvs.ContainsKey($m.Value)) {
                            $gateToArgvs[$m.Value] = [System.Collections.Generic.List[string]]::new()
                        }
                        [void]$gateToArgvs[$m.Value].Add($varName)
                    }
                }
            }
        }
    }

    $consumedVars = [System.Collections.Generic.HashSet[string]]::new()
    foreach ($ast in $allAsts) {
        $varExprs = $ast.FindAll({ $args[0] -is [System.Management.Automation.Language.VariableExpressionAst] }, $true)
        foreach ($ve in $varExprs) {
            $vName = $ve.VariablePath.UserPath
            $p = $ve.Parent
            while ($p -and $p -isnot [System.Management.Automation.Language.CommandAst]) {
                $p = $p.Parent
            }
            if ($p -is [System.Management.Automation.Language.CommandAst]) {
                if ($p.InvocationOperator -eq [System.Management.Automation.Language.TokenKind]::Ampersand -or
                    $p.InvocationOperator -eq [System.Management.Automation.Language.TokenKind]::Dot) {
                    [void]$consumedVars.Add($vName)
                }
                else {
                    $cmdName = $p.GetCommandName()
                    if ($cmdName -and $cmdName -ne 'Start-PooledGate' -and $cmdName -ne 'Join-Path') {
                        [void]$consumedVars.Add($vName)
                    }
                }
            }
        }
    }

    $directlyConsumedGates = [System.Collections.Generic.HashSet[string]]::new()
    foreach ($ast in $allAsts) {
        $cmdAsts = $ast.FindAll({ $args[0] -is [System.Management.Automation.Language.CommandAst] }, $true)
        foreach ($ca in $cmdAsts) {
            $cmdName = $ca.GetCommandName()
            if ($cmdName -eq 'Start-PooledGate' -or $cmdName -eq 'Join-Path') { continue }
            $text = $ca.Extent.Text
            foreach ($m in [regex]::Matches($text, 'assert-[A-Za-z0-9-]+\.ps1')) {
                [void]$directlyConsumedGates.Add($m.Value)
            }
        }
    }

    $names = [System.Collections.Generic.HashSet[string]]::new()
    foreach ($g in $allGateMatches) {
        if ($gateToArgvs.ContainsKey($g)) {
            $isConsumed = $false
            foreach ($v in $gateToArgvs[$g]) {
                if ($consumedVars.Contains($v)) { $isConsumed = $true; break }
            }
            if ($isConsumed -or $directlyConsumedGates.Contains($g)) {
                [void]$names.Add($g)
            }
        }
        else {
            [void]$names.Add($g)
        }
    }

    return , $names
}

<#
.SYNOPSIS
    Map of placement class -> set of gate names the runners for that class actually reference.
#>
function Get-GatePlacementMembership {
    param(
        [Parameter(Mandatory)][string]$RepoRoot,
        [hashtable]$SourceOverride
    )

    $sources = if ($SourceOverride) { $SourceOverride } else {
        @{
            'per-ticket'         = @('scripts/post-change.ps1')
            'release-scope'      = @('scripts/quality/assert-release-scope-gates.ps1')
            'prerelease-content' = @('scripts/quality/assert-prerelease-content-gates.ps1', '.claude/commands/spec-prerelease.md', '.claude/commands/spec-prerelease-wear.md')
            'fast-batch'         = @('scripts/quality/assert-fast-gates.ps1')
            'build'              = @('scripts/release/standard-release-gate.ps1')
        }
    }

    $map = @{}
    foreach ($class in $sources.Keys) {
        $set = [System.Collections.Generic.HashSet[string]]::new()
        foreach ($rel in $sources[$class]) {
            foreach ($n in (Get-GateReferenceNamesWithLibs -Path (Join-Path $RepoRoot $rel) -RepoRoot $RepoRoot)) { [void]$set.Add($n) }
        }
        $map[$class] = $set
    }

    # The build scripts invoke a couple of gates directly rather than through any runner.
    if (-not $SourceOverride) {
        $buildersDir = Join-Path $RepoRoot 'scripts/builders'
        if (Test-FmsFileDoPath -LiteralPath $buildersDir) {
            foreach ($f in (Get-FmsFileDoChildItem -LiteralPath $buildersDir -Filter '*.ps1' -File)) {
                foreach ($n in (Get-GateReferenceNames $f.FullName)) { [void]$map['build'].Add($n) }
            }
        }
    }

    return $map
}

<#
.SYNOPSIS
    Placement class a gate's actual wiring implies, independent of what the registry declares.
#>
function Resolve-GatePlacementScope {
    param(
        [Parameter(Mandatory)][string]$GateName,
        [Parameter(Mandatory)][hashtable]$Membership
    )

    if ($script:GatePlacementRunnerFiles -contains $GateName) { return 'runner' }
    foreach ($class in $script:GatePlacementPrecedence) {
        if ($Membership.ContainsKey($class) -and $Membership[$class].Contains($GateName)) { return $class }
    }
    return 'hand-run'
}

<#
.SYNOPSIS
    Map of gate name -> the sibling gate that invokes it directly.

.DESCRIPTION
    A gate invoked by ANOTHER gate is a stage of it: it inherits its parent's placement and must
    not be read as unwired. assert-settings-catalog-complete.ps1 is stage 1 of
    assert-settings-doc-sync.ps1 and is referenced by no runner at all.
#>
function Get-GateStageParents {
    param([Parameter(Mandatory)][string]$RepoRoot)

    $parents = @{}
    $dir = Join-Path $RepoRoot 'scripts/quality'
    if (-not (Test-FmsFileDoPath -LiteralPath $dir)) { return $parents }

    foreach ($f in (Get-FmsFileDoChildItem -LiteralPath $dir -Filter 'assert-*.ps1' -File -Depth 1 | Sort-Object Name)) {
        if ($script:GatePlacementRunnerFiles -contains $f.Name) { continue }
        foreach ($n in (Get-GateReferenceNames $f.FullName)) {
            if ($n -ne $f.Name -and -not $parents.ContainsKey($n)) { $parents[$n] = $f.Name }
        }
    }
    return $parents
}

<#
.SYNOPSIS
    Registry records, in file order, with the source line number for reporting.
#>
function Get-GatePlacementRecords {
    param([Parameter(Mandatory)][string]$Path)

    if (-not (Test-FmsFileDoPath -LiteralPath $Path)) { throw "gate-placement registry not found: $Path" }

    $records = [System.Collections.Generic.List[object]]::new()
    $n = 0
    foreach ($line in (Get-FmsFileDoContent -LiteralPath $Path)) {
        $n++
        if (-not $line.Trim()) { continue }
        try { $rec = $line | ConvertFrom-Json }
        catch { throw "gate-placement registry line ${n}: not valid JSON - $($_.Exception.Message)" }
        $rec | Add-Member -NotePropertyName 'line' -NotePropertyValue $n -Force
        $records.Add($rec)
    }
    return , $records
}

<#
.SYNOPSIS
    Map of ticket id -> journal status, read from a spec-catalog journal.

.DESCRIPTION
    Returns $null when the path is missing or a line is not valid JSON - the caller decides what
    an unreadable journal means. The gate turns that into its exit-2 cannot-verify, exactly as it
    does for an unreadable registry; a fixture without a journal must say so, never read as
    "every owner is open".
#>
function Get-GatePlacementJournalStatuses {
    param([Parameter(Mandatory)][string]$Path)

    if (-not (Test-FmsFileDoPath -LiteralPath $Path)) { return $null }

    $map = @{}
    foreach ($line in (Get-FmsFileDoContent -LiteralPath $Path)) {
        if (-not $line.Trim()) { continue }
        try { $rec = $line | ConvertFrom-Json } catch { return $null }
        if (-not $rec.id) { continue }
        $map[[string]$rec.id] = [string]$rec.status
    }
    return $map
}

<#
.SYNOPSIS
    Whether one ticket id can still act on the record that names it.

.DESCRIPTION
    Closed = status Verified, status Archived, or the id absent from the map. Open = any other
    journal status (Draft, Approved, Tactical, In Progress, Implemented, Partial, Broken, and the
    Block* states can all still act on their tickets). An absent or null map answers closed for
    everything, so a caller that skipped loading the journal cannot silently pass seeded records.
#>
function Test-GatePlacementOwnerOpen {
    param(
        [Parameter(Mandatory)][string]$TicketId,
        [AllowNull()][hashtable]$StatusMap
    )

    if (-not $StatusMap) { return $false }
    if (-not $StatusMap.ContainsKey($TicketId)) { return $false }
    return $script:GatePlacementClosedTicketStatuses -notcontains $StatusMap[$TicketId]
}

<#
.SYNOPSIS
    Path filters of a workflow's push and pull_request triggers (CHECK-PLACEMENT 0.11 rule 2).

.DESCRIPTION
    Returns a hashtable keyed by the events present among push and pull_request: the value is the
    array of `paths:` globs, or $null when that event carries no path filter. No YAML module exists
    for PowerShell here, so the parse is indentation-aware over raw lines, the same shape
    assert-ci-cost-map.ps1 uses: `on:` at column 0, events at two spaces, `paths:` at four, its
    list items at six. An inline `on: [push]` form carries no filter at all.
#>
function Get-WorkflowPathFilters {
    param([Parameter(Mandatory)][string]$Path)

    $result = @{}
    $inOn = $false
    $currentEvent = $null
    $inPaths = $false
    foreach ($line in (Get-FmsFileDoContent -LiteralPath $Path)) {
        if ($line -match '^on:\s*(\S.*)?$') {
            $inOn = $true
            if ($Matches[1]) {
                foreach ($e in @('push', 'pull_request')) { if ($Matches[1] -match "\b$e\b") { $result[$e] = $null } }
            }
            continue
        }
        if (-not $inOn) { continue }
        if ($line -match '^\S') { break }
        if ($line -match '^  ([A-Za-z_]+):') {
            $name = $Matches[1]
            $currentEvent = if ($name -in @('push', 'pull_request')) { $name } else { $null }
            if ($currentEvent) { $result[$currentEvent] = $null }
            $inPaths = $false
            continue
        }
        if (-not $currentEvent) { continue }
        if ($line -match '^    ([A-Za-z_-]+):') {
            $inPaths = $Matches[1] -eq 'paths'
            if ($inPaths -and $null -eq $result[$currentEvent]) { $result[$currentEvent] = @() }
            continue
        }
        if ($inPaths -and $line -match '^\s+-\s+[''"]?([^''"#]+?)[''"]?\s*$') {
            $result[$currentEvent] = @($result[$currentEvent]) + $Matches[1]
        }
    }
    return $result
}
