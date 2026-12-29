<#
Run-Tests.ps1 - contract tests for assert-gate-placement.ps1 (S2870).

Every case builds a throwaway repository root under the system temp directory and runs the gate
against it, so no case reads the live registry or the live runners - a suite judging those would
pass or fail by whatever the host tree happens to carry this minute.

The decisive case is "per-ticket declared, wired into the fast batch only". That is the shape that
crashed the app (S2300) and deleted the owner's database (S2306), and in both incidents the gate
involved passed every by-hand run, so it is proved here on fixed input rather than by argument.

Exit codes (CLAUDE.md Rule 7):
  0  every case passed
  1  at least one case failed
#>

[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

$Gate = (Resolve-Path (Join-Path $PSScriptRoot '..\assert-gate-placement.ps1')).Path
$passed = 0
$failed = 0
$fixtures = [System.Collections.Generic.List[string]]::new()

function New-Fixture {
    param(
        [hashtable[]]$Records = @(),
        [string[]]$GateFiles = @(),
        [string[]]$InPostChange = @(),
        [string[]]$InFastGates = @(),
        [string[]]$InReleaseScope = @(),
        [switch]$OmitRegistry,
        [string]$RawRegistry,
        [switch]$OmitJournal,
        [string[]]$BaselineEntries
    )

    $root = Join-Path ([System.IO.Path]::GetTempPath()) ("s2870-" + [guid]::NewGuid().ToString('N'))
    $fixtures.Add($root)
    New-FmsFileDoItem -ItemType Directory -Path (Join-Path $root 'scripts/quality/lib') -Force | Out-Null
    New-FmsFileDoItem -ItemType Directory -Path (Join-Path $root 'scripts/release') -Force | Out-Null

    foreach ($g in $GateFiles) {
        Set-FmsFileDoContent -LiteralPath (Join-Path $root "scripts/quality/$g") -Encoding utf8 -Value @(
            '#requires -Version 7.0'
            '# fixture gate'
            'exit 0'
        )
    }

    # Runners reference their gates from STRING literals, the same shape the real ones use.
    function Write-Runner([string]$Path, [string[]]$Names) {
        $lines = @('#requires -Version 7.0', '$gates = @(')
        foreach ($n in $Names) { $lines += "    '$n'" }
        $lines += ')'
        Set-FmsFileDoContent -LiteralPath $Path -Encoding utf8 -Value $lines
    }

    Write-Runner (Join-Path $root 'scripts/post-change.ps1') $InPostChange
    Write-Runner (Join-Path $root 'scripts/quality/assert-fast-gates.ps1') $InFastGates
    Write-Runner (Join-Path $root 'scripts/quality/assert-release-scope-gates.ps1') $InReleaseScope
    Write-Runner (Join-Path $root 'scripts/quality/assert-prerelease-content-gates.ps1') @()
    Write-Runner (Join-Path $root 'scripts/release/standard-release-gate.ps1') @()

    # The gate judges seeded-record owner openness against a spec-catalog journal under PLAN/ and a
    # missing journal is a cannot-verify, so every sandbox carries one: S0001 open, S0002 closed
    # (Verified). A case that needs the shrink-only seeded baseline names it via -BaselineEntries.
    if (-not $OmitJournal) {
        New-FmsFileDoItem -ItemType Directory -Path (Join-Path $root 'PLAN') -Force | Out-Null
        Set-FmsFileDoContent -LiteralPath (Join-Path $root 'PLAN/spec-catalog.jsonl') -Encoding utf8 -Value @(
            '{"id":"S0001","status":"In Progress"}'
            '{"id":"S0002","status":"Verified"}'
        )
    }
    if ($PSBoundParameters.ContainsKey('BaselineEntries')) {
        Set-FmsFileDoContent -LiteralPath (Join-Path $root 'scripts/quality/gate-placement-seeded-baseline.txt') -Encoding utf8 -Value $BaselineEntries
    }

    $registryPath = Join-Path $root 'scripts/quality/gate-placement.jsonl'
    if ($PSBoundParameters.ContainsKey('RawRegistry')) {
        Set-FmsFileDoContent -LiteralPath $registryPath -Value $RawRegistry -Encoding utf8
    }
    elseif (-not $OmitRegistry) {
        # The three aggregators match the assert-* glob, so they need records like any other file
        # there. Every fixture gets them, so a case's own records stay about the case.
        $all = @($Records) + @(
            (New-Record -Gate 'assert-fast-gates.ps1' -Scope 'runner' -Kind 'runner' -Reason 'aggregator')
            (New-Record -Gate 'assert-release-scope-gates.ps1' -Scope 'runner' -Kind 'runner' -Reason 'aggregator')
            (New-Record -Gate 'assert-prerelease-content-gates.ps1' -Scope 'runner' -Kind 'runner' -Reason 'aggregator')
        )
        $lines = foreach ($r in $all) { ([pscustomobject]$r | ConvertTo-Json -Compress -Depth 3) }
        Set-FmsFileDoContent -LiteralPath $registryPath -Value $lines -Encoding utf8
    }

    return $root
}

function New-Record {
    param(
        [string]$Gate,
        [string]$Scope,
        [string]$Kind = 'gate',
        [string]$Reason = 'fixture reason',
        [string]$Basis = 'seeded',
        [string]$Ticket = 'S0001'
    )
    return @{ gate = $Gate; kind = $Kind; scope = $Scope; decided = '2026-09-10'; ticket = $Ticket; basis = $Basis; reason = $Reason }
}

function Invoke-Gate {
    param([string]$Root, [string[]]$ChangedFiles, [switch]$Chatty)
    $argv = @('-NoProfile', '-File', $Gate, '-Gate', '-RepoRoot', $Root)
    if (-not $Chatty) { $argv += '-Quiet' }
    if ($PSBoundParameters.ContainsKey('ChangedFiles')) { $argv += @('-ChangedFiles'); $argv += $ChangedFiles }
    $out = & pwsh @argv 2>&1 | Out-String
    return [pscustomobject]@{ ExitCode = $LASTEXITCODE; Output = $out }
}

function Assert-Case {
    param([string]$Name, [int]$Expected, [pscustomobject]$Result, [string]$MustContain)

    $ok = $Result.ExitCode -eq $Expected
    if ($ok -and $MustContain) { $ok = $Result.Output -match [regex]::Escape($MustContain) }

    if ($ok) {
        $script:passed++
        Write-Host ("  PASS  {0}" -f $Name) -ForegroundColor Green
    }
    else {
        $script:failed++
        Write-Host ("  FAIL  {0}" -f $Name) -ForegroundColor Red
        Write-Host ("        expected exit {0}, got {1}" -f $Expected, $Result.ExitCode) -ForegroundColor Red
        if ($MustContain) { Write-Host ("        expected output to contain: {0}" -f $MustContain) -ForegroundColor Red }
        Write-Host ($Result.Output -split "`n" | Select-Object -First 12 | ForEach-Object { "        $_" })
    }
}

Write-Host 'assert-gate-placement contract tests (S2870)'

# --- 1. green: registry agrees with the runners ------------------------------------------------
$root = New-Fixture -GateFiles @('assert-alpha.ps1', 'assert-beta.ps1') `
    -InPostChange @('assert-alpha.ps1') -InFastGates @('assert-beta.ps1') `
    -Records @((New-Record -Gate 'assert-alpha.ps1' -Scope 'per-ticket'),
               (New-Record -Gate 'assert-beta.ps1' -Scope 'fast-batch'))
Assert-Case -Name 'registry matching the wiring passes' -Expected 0 -Result (Invoke-Gate -Root $root)

# --- 2. THE decisive case: per-ticket declared, fast batch only ---------------------------------
$root = New-Fixture -GateFiles @('assert-alpha.ps1') `
    -InPostChange @() -InFastGates @('assert-alpha.ps1') `
    -Records @((New-Record -Gate 'assert-alpha.ps1' -Scope 'per-ticket'))
Assert-Case -Name 'per-ticket wired into fast batch only fails (S2300/S2306 shape)' -Expected 1 `
    -Result (Invoke-Gate -Root $root) -MustContain 'post-change.ps1 does not reference it'

# --- 3. a gate on disk with no record ------------------------------------------------------------
$root = New-Fixture -GateFiles @('assert-alpha.ps1', 'assert-orphan.ps1') `
    -InPostChange @('assert-alpha.ps1') `
    -Records @((New-Record -Gate 'assert-alpha.ps1' -Scope 'per-ticket'))
Assert-Case -Name 'gate with no registry record fails' -Expected 1 `
    -Result (Invoke-Gate -Root $root) -MustContain 'assert-orphan.ps1 has no registry record'

# --- 4. a record naming a file that is gone -----------------------------------------------------
$root = New-Fixture -GateFiles @('assert-alpha.ps1') `
    -InPostChange @('assert-alpha.ps1') `
    -Records @((New-Record -Gate 'assert-alpha.ps1' -Scope 'per-ticket'),
               (New-Record -Gate 'assert-vanished.ps1' -Scope 'hand-run'))
Assert-Case -Name 'record for an absent gate fails' -Expected 1 `
    -Result (Invoke-Gate -Root $root) -MustContain 'which is not on disk'

# --- 5. unknown scope vocabulary -----------------------------------------------------------------
$root = New-Fixture -GateFiles @('assert-alpha.ps1') `
    -InPostChange @('assert-alpha.ps1') `
    -Records @((New-Record -Gate 'assert-alpha.ps1' -Scope 'whenever'))
Assert-Case -Name 'unknown scope value fails' -Expected 1 `
    -Result (Invoke-Gate -Root $root) -MustContain "unknown scope 'whenever'"

# --- 6. a release-scope gate silently re-added to the closure ------------------------------------
$root = New-Fixture -GateFiles @('assert-alpha.ps1') `
    -InPostChange @('assert-alpha.ps1') -InReleaseScope @('assert-alpha.ps1') `
    -Records @((New-Record -Gate 'assert-alpha.ps1' -Scope 'release-scope' -Basis 'judged'))
Assert-Case -Name 'retired gate re-added to the closure fails' -Expected 1 `
    -Result (Invoke-Gate -Root $root) -MustContain "declared 'release-scope' but its wiring says 'per-ticket'"

# --- 7. empty reason ------------------------------------------------------------------------------
$root = New-Fixture -GateFiles @('assert-alpha.ps1') `
    -InPostChange @('assert-alpha.ps1') `
    -Records @((New-Record -Gate 'assert-alpha.ps1' -Scope 'per-ticket' -Reason ''))
Assert-Case -Name 'empty reason fails' -Expected 1 -Result (Invoke-Gate -Root $root) -MustContain 'empty reason'

# --- 8. missing registry is COULD NOT VERIFY, not a finding -----------------------------------------
$root = New-Fixture -GateFiles @('assert-alpha.ps1') -InPostChange @('assert-alpha.ps1') -OmitRegistry
Assert-Case -Name 'absent registry exits 2' -Expected 2 -Result (Invoke-Gate -Root $root)

# --- 9. malformed JSON is COULD NOT VERIFY ----------------------------------------------------------
$root = New-Fixture -GateFiles @('assert-alpha.ps1') -InPostChange @('assert-alpha.ps1') -RawRegistry '{ this is not json'
Assert-Case -Name 'malformed registry line exits 2' -Expected 2 -Result (Invoke-Gate -Root $root)

# --- 10. fixed-input contract: findings exist but the change touches nothing declared -------------
$root = New-Fixture -GateFiles @('assert-alpha.ps1', 'assert-orphan.ps1') `
    -InPostChange @('assert-alpha.ps1') `
    -Records @((New-Record -Gate 'assert-alpha.ps1' -Scope 'per-ticket'))
Assert-Case -Name 'unrelated changed set is advisory, not fatal (S2824)' -Expected 3 `
    -Result (Invoke-Gate -Root $root -ChangedFiles @('app_v2/src/main/java/com/sza/Foo.kt'))

# --- 11. fixed-input contract: the change DOES touch a gate script --------------------------------
Assert-Case -Name 'changed set carrying a gate script is fatal' -Expected 1 `
    -Result (Invoke-Gate -Root $root -ChangedFiles @('scripts/quality/assert-orphan.ps1'))

# --- 12. a forwarder must name its umbrella dimension ---------------------------------------------
$root = New-Fixture -GateFiles @('assert-alpha.ps1') `
    -Records @((New-Record -Gate 'assert-alpha.ps1' -Scope 'hand-run' -Kind 'forwarder' -Reason 'thin wrapper'))
Assert-Case -Name 'forwarder with no dimension named fails' -Expected 1 `
    -Result (Invoke-Gate -Root $root) -MustContain 'names no umbrella dimension'

# --- 13. a seeded record whose owner ticket is closed fails (CHECK-PLACEMENT 0.10 rule 7, S3439) --
$root = New-Fixture -GateFiles @('assert-alpha.ps1') -InPostChange @('assert-alpha.ps1') `
    -Records @((New-Record -Gate 'assert-alpha.ps1' -Scope 'per-ticket' -Ticket 'S0002'))
Assert-Case -Name 'seeded record whose owner is Verified fails' -Expected 1 `
    -Result (Invoke-Gate -Root $root) -MustContain 'owner ticket S0002 is closed'

# --- 14. the same record absorbed by the shrink-only baseline passes ------------------------------
$root = New-Fixture -GateFiles @('assert-alpha.ps1') -InPostChange @('assert-alpha.ps1') `
    -Records @((New-Record -Gate 'assert-alpha.ps1' -Scope 'per-ticket' -Ticket 'S0002')) `
    -BaselineEntries @('assert-alpha.ps1')
Assert-Case -Name 'closed owner absorbed by the baseline passes' -Expected 0 -Result (Invoke-Gate -Root $root)

# --- 15. a judged record never triggers the owner rule ---------------------------------------------
$root = New-Fixture -GateFiles @('assert-alpha.ps1') -InPostChange @('assert-alpha.ps1') `
    -Records @((New-Record -Gate 'assert-alpha.ps1' -Scope 'per-ticket' -Ticket 'S0002' -Basis 'judged'))
Assert-Case -Name 'judged record with a closed owner passes' -Expected 0 -Result (Invoke-Gate -Root $root)

# --- 16. a baseline line whose record is judged again is stale -------------------------------------
$root = New-Fixture -GateFiles @('assert-alpha.ps1') -InPostChange @('assert-alpha.ps1') `
    -Records @((New-Record -Gate 'assert-alpha.ps1' -Scope 'per-ticket' -Basis 'judged')) `
    -BaselineEntries @('assert-alpha.ps1')
Assert-Case -Name 'stale baseline line fails' -Expected 1 `
    -Result (Invoke-Gate -Root $root) -MustContain 'no longer a violating seeded record'

# --- 17. a baseline line naming no registry record is stale ----------------------------------------
$root = New-Fixture -GateFiles @('assert-alpha.ps1') -InPostChange @('assert-alpha.ps1') `
    -Records @((New-Record -Gate 'assert-alpha.ps1' -Scope 'per-ticket')) `
    -BaselineEntries @('assert-vanished.ps1')
Assert-Case -Name 'baseline line with no registry record fails' -Expected 1 `
    -Result (Invoke-Gate -Root $root) -MustContain 'names no registry record'

# --- 18. a missing spec-catalog journal is COULD NOT VERIFY -------------------------------------------
$root = New-Fixture -GateFiles @('assert-alpha.ps1') -InPostChange @('assert-alpha.ps1') -OmitJournal
Assert-Case -Name 'absent spec-catalog journal exits 2' -Expected 2 -Result (Invoke-Gate -Root $root)

# --- 19. a seeded record with no owner ticket fails -------------------------------------------------
$root = New-Fixture -GateFiles @('assert-alpha.ps1') -InPostChange @('assert-alpha.ps1') `
    -Records @((New-Record -Gate 'assert-alpha.ps1' -Scope 'per-ticket' -Ticket ''))
Assert-Case -Name 'ownerless seeded record fails' -Expected 1 `
    -Result (Invoke-Gate -Root $root) -MustContain 'names no owner ticket'

# --- 20. the named seeded inventory prints when not quiet, the finding always does ------------------
$root = New-Fixture -GateFiles @('assert-alpha.ps1') -InPostChange @('assert-alpha.ps1') `
    -Records @((New-Record -Gate 'assert-alpha.ps1' -Scope 'per-ticket' -Ticket 'S0002'))
Assert-Case -Name 'non-quiet output names the seeded record and its owner state' -Expected 1 `
    -Result (Invoke-Gate -Root $root -Chatty) -MustContain 'owner closed (violating)'
Assert-Case -Name 'quiet output still carries the finding itself' -Expected 1 `
    -Result (Invoke-Gate -Root $root) -MustContain 'owner ticket S0002 is closed'

# --- 21-23. class mapping beside the registry, and the CI trigger filter (S4057) --------------------
function Write-ClassMap {
    param([string]$Root, [string[]]$Classes, [string]$WorkflowPaths)
    New-FmsFileDoItem -ItemType Directory -Path (Join-Path $Root '.github/workflows') -Force | Out-Null
    $wf = @('name: fixture', 'on:', '  push:', '    branches: [ main ]')
    if ($WorkflowPaths) { $wf += @('    paths:', "      - '$WorkflowPaths'") }
    $wf += @('jobs:', '  g:', '    runs-on: ubuntu-latest')
    Set-FmsFileDoContent -LiteralPath (Join-Path $Root '.github/workflows/gates.yml') -Encoding utf8 -Value $wf
    $contract = @{ 'per-ticket' = 'agent-closure'; 'fast-batch' = 'per-change'; 'release-scope' = 'release'
        'prerelease-content' = 'release'; 'build' = 'build'; 'hand-run' = 'hand-run'; 'stage' = 'inherited'; 'runner' = 'not-a-check' }
    $lines = foreach ($c in $Classes) {
        $row = [ordered]@{ class = $c; contract = $contract[$c]; runner = 'fixture'; reason = 'fixture reason' }
        if ($c -eq 'fast-batch') { $row.workflow = '.github/workflows/gates.yml'; $row.inputs = @('**') }
        [pscustomobject]$row | ConvertTo-Json -Compress
    }
    Set-FmsFileDoContent -LiteralPath (Join-Path $Root 'scripts/quality/gate-placement-classes.jsonl') -Encoding utf8 -Value $lines
}
$allClasses = @('per-ticket', 'fast-batch', 'release-scope', 'prerelease-content', 'build', 'hand-run', 'stage', 'runner')

$root = New-Fixture -GateFiles @('assert-alpha.ps1') -InPostChange @('assert-alpha.ps1') `
    -Records @((New-Record -Gate 'assert-alpha.ps1' -Scope 'per-ticket'))
Write-ClassMap -Root $root -Classes $allClasses
Assert-Case -Name 'full class mapping with an unfiltered workflow passes' -Expected 0 -Result (Invoke-Gate -Root $root)

$root = New-Fixture -GateFiles @('assert-alpha.ps1') -InPostChange @('assert-alpha.ps1') `
    -Records @((New-Record -Gate 'assert-alpha.ps1' -Scope 'per-ticket'))
Write-ClassMap -Root $root -Classes ($allClasses | Where-Object { $_ -ne 'build' })
Assert-Case -Name 'a registry class with no mapping row fails' -Expected 1 `
    -Result (Invoke-Gate -Root $root) -MustContain "no row for class 'build'"

$root = New-Fixture -GateFiles @('assert-alpha.ps1') -InPostChange @('assert-alpha.ps1') `
    -Records @((New-Record -Gate 'assert-alpha.ps1' -Scope 'per-ticket'))
Write-ClassMap -Root $root -Classes $allClasses -WorkflowPaths 'app_v2/**'
Assert-Case -Name 'a path filter that cannot cover a whole-tree input fails' -Expected 1 `
    -Result (Invoke-Gate -Root $root) -MustContain "does not cover input '**'"

# --- S4169: a gate named in an argv lib but only pooled fails per-ticket ------------------------
$root = New-Fixture -GateFiles @('assert-alpha.ps1') `
    -InPostChange @() `
    -Records @((New-Record -Gate 'assert-alpha.ps1' -Scope 'per-ticket'))
Set-FmsFileDoContent -LiteralPath (Join-Path $root 'scripts/quality/lib/post-change-gate-argvs.ps1') -Encoding utf8 -Value @(
    '#requires -Version 7.0'
    '$argvAlpha = @(''-NoProfile'', ''-File'', ''scripts/quality/assert-alpha.ps1'', ''-Gate'')'
)
Set-FmsFileDoContent -LiteralPath (Join-Path $root 'scripts/post-change.ps1') -Encoding utf8 -Value @(
    '#requires -Version 7.0'
    '. (Join-Path $PSScriptRoot ''quality/lib/post-change-gate-argvs.ps1'')'
    'Start-PooledGate @argvAlpha'
)
Assert-Case -Name 'gate named in an argv lib but only pooled fails per-ticket (S4169)' -Expected 1 `
    -Result (Invoke-Gate -Root $root) -MustContain 'post-change.ps1 does not reference it'

# --- S4169: a gate named in an argv lib and consumed by Invoke-GateChild passes per-ticket -------
Set-FmsFileDoContent -LiteralPath (Join-Path $root 'scripts/post-change.ps1') -Encoding utf8 -Value @(
    '#requires -Version 7.0'
    '. (Join-Path $PSScriptRoot ''quality/lib/post-change-gate-argvs.ps1'')'
    'Start-PooledGate @argvAlpha'
    'Invoke-GateChild @argvAlpha'
)
Assert-Case -Name 'gate named in an argv lib and consumed passes per-ticket (S4169)' -Expected 0 `
    -Result (Invoke-Gate -Root $root)

Remove-FmsFileDoItem -Path $fixtures -Permanent -IgnoreErrors

Write-Host ''
Write-Host "assert-gate-placement tests: $(if ($failed -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($passed + $failed) skipped=0)"
if ($failed -gt 0) { exit 1 }
exit 0
