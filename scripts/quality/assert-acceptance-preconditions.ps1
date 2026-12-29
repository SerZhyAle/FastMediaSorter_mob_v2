#requires -Version 7.0
<#
.SYNOPSIS
    Refuse an acceptance criterion that rests on accumulated state without naming it (S1914).

.DESCRIPTION
    Reads only the acceptance section of `PLAN/Sxxxx_*.md`. A criterion that claims something
    survives - a migration, an import, an upgrade, a merge - is satisfied identically on a device
    where that something never existed. S1832 is the measured case: five criteria required pinned
    channels, order, history and a launcher cell to survive a schema upgrade, and the device carried
    no pinned channel and no cell at all. Run as written, every criterion passed, because nothing
    was there to lose. Only a migration log line printing a count told the difference, and only
    because a human had seeded the state by hand.

    So this gate asks one question of such a criterion: does it name the state that must exist
    before the run? The accepted form is not a new field but the wording the corpus already uses in
    three of eight sampled criteria - "a channel ALREADY PINNED AND WITH HISTORY survives ..".

    Deliberately narrow (strategic S1914 section 6.4). It fires only where state accumulates OUTSIDE
    the test session. A criterion about surviving a restart or a rotation is procedurally safe - the
    tester sets the toggle and then restarts, so the state is created by a step of the same scenario -
    and demanding a precondition there would be ritual.

.PARAMETER Gate
    Gate framing: exit 1 on any violation outside the baseline. Without it the script reports and
    exits 0, so it can be run for information without failing a closure.

.PARAMETER Quiet
    Suppress the informational counters. Violations are always printed.

.PARAMETER Path
    Audit a single file instead of the corpus. Used by the fixtures in the ticket's own proof and by
    an author checking one spec before closing it.

.PARAMETER UpdateBaseline
    Rewrite the baseline from the current corpus. Authoring mode, never used by a gate run.
    Dropping entries needs nothing; adding one needs -Reason, and every added or dropped key is
    printed (S3460, CHECK-BASELINE rule 6).

.PARAMETER Reason
    Why -UpdateBaseline may accept new entries. Recorded as a header line of the baseline.

.NOTES
    Exit codes:
      0 - clean, or violations reported in audit mode.
      1 - `-Gate` found a criterion outside the baseline that names no precondition.
      2 - PLAN/ is absent from this checkout (unless -AllowAbsentInput); the spec corpus or the baseline
          cannot be read; or -UpdateBaseline would add an entry without -Reason (nothing is written).
      4 - Code.Scripts is held by another session, so no baseline was written. The queue place is
          held - wait for the turn in the background and rerun (S2635).

.PARAMETER AllowAbsentInput
    The caller declaring a checkout without the gitignored root acceptable for this run.
    assert-fast-gates.ps1 passes it, because the GitHub Static Gates job runs on a clone that does
    not carry PLAN/ or .claude/. With it the absence ends `<gate>: NOT APPLICABLE (..)` with exit 0,
    which every aggregator counts as skipped, never as passed (CHECK-VERDICT 0.12 item A.1); without
    it the same absence is exit 2 (S4380, lib/absent-input.ps1).
#>
[CmdletBinding()]
param(
    [switch] $Gate,
    [switch] $Quiet,
    [string] $Path,
    [switch] $UpdateBaseline,
    [string] $Reason,
    [switch]$AllowAbsentInput
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

$repoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
. (Join-Path $PSScriptRoot '../utils/code-lock-scope.ps1')

$planRoot = Join-Path $repoRoot 'PLAN'
$baselinePath = Join-Path $PSScriptRoot 'acceptance-precondition-baseline.txt'

. (Join-Path $PSScriptRoot 'lib/absent-input.ps1')
. (Join-Path $PSScriptRoot 'lib/baseline-set-writer.ps1')

# S3075: this gate reads acceptance sections out of PLAN/Sxxxx_*.md, and PLAN/ is gitignored - so a
# fresh clone, a release worktree and a CI runner carry no subject at all.
if (-not (Test-FmsFileDoPath -LiteralPath $planRoot)) {
    Exit-InputAbsent -Gate 'assert-acceptance-preconditions' -Path 'PLAN/' `
        -Reason 'gitignored - present only on a workstation checkout' -Allow:$AllowAbsentInput
}

# S1914 section 6.2. A criterion only interests this gate when it claims survival.
# Stems, not full forms: the corpus inflects these freely, and matching "сохраняется" while missing
# "сохраняет" is how the first run of this gate reported zero violations across 308 specs.
$survivalTriggers = @(
    'пережива', 'сохраня', 'не теря', 'уцеле', 'не потеря',
    'survive', 'preserved', 'retained', 'kept across'
)

# S1914 section 6.4. Narrow to state accumulated outside the test session. A restart or a rotation
# is created by a scenario step, so it is excluded on purpose rather than forgotten.
$accumulationMarkers = @(
    'миграц', 'импорт', 'апгрейд', 'обновлени схем', 'схем', 'слияни', 'банк', 'накопл',
    'migration', 'import', 'upgrade', 'schema', 'merge', 'accumulated', 'existing data', 'legacy'
)

$sessionLocalMarkers = @(
    'перезапуск', 'поворот', 'restart', 'rotation', 'relaunch', 'process death', 'recreate'
)

# A precondition is a named prior state. These are the shapes the corpus already uses.
$preconditionMarkers = @(
    'уже', 'ранее', 'существующ', 'заранее', 'предварительно', 'при наличии', 'непуст',
    'already', 'pre-existing', 'preexisting', 'previously', 'seeded', 'given a', 'given an',
    'with at least', 'non-empty', 'that exists', 'having'
)

function Test-ContainsAny {
    param([string] $Text, [string[]] $Needles)
    foreach ($needle in $Needles) {
        if ($Text -like "*$needle*") { return $true }
    }
    return $false
}

function Get-AcceptanceCriteria {
    <#
        Returns the criterion lines of a spec's acceptance section. The section is found by heading
        rather than by number, because specs written at different times number it differently.
    #>
    param([string] $FilePath)

    $lines = Get-FmsFileDoContent -LiteralPath $FilePath -ErrorAction Stop
    $inSection = $false
    $criteria = @()
    for ($i = 0; $i -lt $lines.Count; $i++) {
        $line = $lines[$i]
        if ($line -match '^#{2,3}\s') {
            $heading = $line.ToLowerInvariant()
            # The corpus writes this heading three ways - "Критерии приёмки", "Критерии
            # готовности" and "Acceptance criteria". Matching only the first found zero violations
            # across 308 specs while S1832 alone carries five, which is the same vacuous pass this
            # gate exists to refuse.
            $inSection = ($heading -match 'критери') -or ($heading -match 'acceptance')
            continue
        }
        if (-not $inSection) { continue }
        $trimmed = $line.Trim()
        if ($trimmed -match '^(-|\*|\d+\.)\s+\S') {
            $criteria += [pscustomobject]@{ Line = $i + 1; Text = $trimmed }
        }
    }
    return $criteria
}

function Test-Violation {
    <# A criterion violates when it claims survival of accumulated state and names no prior state. #>
    param([string] $Text)

    $lower = $Text.ToLowerInvariant()
    if (-not (Test-ContainsAny -Text $lower -Needles $survivalTriggers)) { return $false }
    if (Test-ContainsAny -Text $lower -Needles $sessionLocalMarkers) { return $false }
    if (-not (Test-ContainsAny -Text $lower -Needles $accumulationMarkers)) { return $false }
    if (Test-ContainsAny -Text $lower -Needles $preconditionMarkers) { return $false }
    return $true
}

$specFiles = if ($Path) {
    if (-not (Test-FmsFileDoPath -LiteralPath $Path)) {
        # Not Write-Error: with $ErrorActionPreference = 'Stop' it terminates the script before the
        # exit below, so the documented code 2 would never actually be delivered (CLAUDE.md Rule 7).
        [Console]::Error.WriteLine("assert-acceptance-preconditions: cannot read '$Path'")
        Write-Host "assert-acceptance-preconditions: COULD NOT VERIFY (cannot read '$Path')"
        exit 2
    }
    @(Get-Item -LiteralPath $Path)
} else {
    if (-not (Test-FmsFileDoPath -LiteralPath $planRoot)) {
        [Console]::Error.WriteLine("assert-acceptance-preconditions: cannot read the spec corpus at '$planRoot'")
        Write-Host "assert-acceptance-preconditions: COULD NOT VERIFY (cannot read the spec corpus at '$planRoot')"
        exit 2
    }
    @(Get-FmsFileDoChildItem -LiteralPath $planRoot -Filter 'S*.md' -File)
}

$violations = @()
foreach ($file in $specFiles) {
    foreach ($criterion in (Get-AcceptanceCriteria -FilePath $file.FullName)) {
        if (Test-Violation -Text $criterion.Text) {
            $violations += [pscustomobject]@{
                Key  = "$($file.Name):$($criterion.Line)"
                Text = $criterion.Text
            }
        }
    }
}

if ($UpdateBaseline) {
    $header = @(
        '# S1914 acceptance-precondition baseline.',
        '# A debt record, not an approval: every line is a criterion that claims accumulated state',
        '# survives without naming the state that must exist first. Entries leave this list when the',
        '# criterion is reworded; nothing is added except by a deliberate -UpdateBaseline -Reason run.'
    ) + @(Get-BaselineReasonLine -Reason $Reason)
    $previous = @()
    if (Test-FmsFileDoPath -LiteralPath $baselinePath) {
        $previous = @(Get-FmsFileDoContent -LiteralPath $baselinePath | ForEach-Object { $_.Trim() } |
            Where-Object { $_ -and -not $_.StartsWith('#') })
    }
    $currentKeys = @(@($violations) | ForEach-Object { $_.Key })
    if (-not (Test-BaselineWrite -Gate 'assert-acceptance-preconditions' -Previous $previous -Current $currentKeys -Reason $Reason)) {
        Write-Host 'assert-acceptance-preconditions: COULD NOT VERIFY (the baseline write was refused)'
        exit 2
    }
    $scope = $null
    try {
        $scope = Enter-CodeLockOrExit -Path $baselinePath -Reason 'assert-acceptance-preconditions.ps1 -UpdateBaseline'
        Set-FmsFileDoContent -LiteralPath $baselinePath -Value ($header + $currentKeys) -Encoding utf8
    }
    finally { Exit-CodeLockScope -Scope $scope }
    Write-Host "assert-acceptance-preconditions: baseline rewritten with $(@($violations).Count) entry(ies)."
    Write-Host 'assert-acceptance-preconditions: PASS (baseline rewritten)'
    exit 0
}

[string[]] $baseline = @()
if (Test-FmsFileDoPath -LiteralPath $baselinePath) {
    $baseline = @(Get-FmsFileDoContent -LiteralPath $baselinePath |
        ForEach-Object { $_.Trim() } |
        Where-Object { $_ -and -not $_.StartsWith('#') })
}

$new = @($violations | Where-Object { $baseline -notcontains $_.Key })

if ($new.Count -gt 0) {
    Write-Host 'Acceptance criteria resting on accumulated state without naming a precondition:'
    Write-Host ''
    foreach ($violation in $new) {
        Write-Host "  $($violation.Key)"
        Write-Host "      $($violation.Text)"
    }
    Write-Host ''
    Write-Host 'Name the state that must exist before the run, in the criterion itself - for example'
    Write-Host '"a channel ALREADY PINNED AND WITH HISTORY survives the upgrade". A run on a device'
    Write-Host 'without that state passes such a criterion by having nothing to lose (S1832/S1914).'
}

if (-not $Quiet) {
    Write-Host ("assert-acceptance-preconditions: expected: 0 | actual: {0} new violation(s) ({1} spec(s), {2} baselined)" -f
        @($new).Count, @($specFiles).Count, @($baseline).Count)
}

if ($Gate -and $new.Count -gt 0) { Write-Host "assert-acceptance-preconditions: FAIL ($($new.Count) new violation(s))"; exit 1 }
Write-Host ("assert-acceptance-preconditions: PASS ({0} new violation(s){1})" -f @($new).Count, $(if ($new.Count -gt 0) { '; report mode, -Gate not set' } else { '' }))
exit 0
