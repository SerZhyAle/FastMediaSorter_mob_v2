#requires -Version 7.0
<#
.SYNOPSIS
    Keep the closure facade's gate labels and the recovery-hint registry in step.

.DESCRIPTION
    scripts/post-change.ps1 prints a recovery hint under every failed gate, read
    from scripts/quality/gate-recovery-hints.psd1 and keyed by the gate label.
    A label with no entry prints without a hint, which is harmless at the moment
    it happens and invisible until then - the gap surfaces only when that gate
    next fails, which is exactly when the hint was needed (S1598).

    This gate reports both directions of drift:
      - a facade label with no registry entry (a gate that will fail mute);
      - a registry key naming no facade label (a hint for a gate that is gone).

    Label collection covers both dispatch forms the facade uses: the block form
    (Invoke-Gate / Invoke-Step / Invoke-AdvisoryStep / a wrapper variable, each
    taking a quoted label before its script block) and the argument form
    (Invoke-FixedInputGate, taking the label as its first positional argument).
    A new dispatch head that carries a label requires an edit here as well -
    S2841 was eight hints reported as orphaned because the argument form was
    added to the facade and never taught to this collector.

    Collection spans the facade and every lib it dot-sources out of
    scripts/quality/lib/, because a gate that moved into such a lib still runs
    per ticket and its hint is still reachable.

    Exit codes (S1070):
      0 - registry and facade agree (or audit mode).
      1 - substantive failure: at least one label or key is unpaired (-Gate only).
      2 - the gate itself cannot run: the facade or the registry is missing or
          unreadable, so nothing could be compared.

.PARAMETER Gate
    Fail-closed: exit 1 when any label or key is unpaired.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-gate-hints-sync.ps1
    pwsh -NoProfile -File scripts/quality/assert-gate-hints-sync.ps1 -Gate
#>
[CmdletBinding()]
param(
    [switch]$Gate
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$repoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$facade = Join-Path $repoRoot 'scripts/post-change.ps1'
$registry = Join-Path $repoRoot 'scripts/quality/gate-recovery-hints.psd1'

foreach ($required in @($facade, $registry)) {
    if (-not (Test-FmsFileDoPath -LiteralPath $required)) {
        Write-Error "assert-gate-hints-sync: not found: $required" -ErrorAction Continue
        Write-Host 'assert-gate-hints-sync: COULD NOT VERIFY (the facade or the hint registry was not found)'
        exit 2
    }
}

try {
    $hints = Import-PowerShellDataFile -LiteralPath $registry
}
catch {
    Write-Error "assert-gate-hints-sync: unreadable registry: $($_.Exception.Message)" -ErrorAction Continue
    Write-Host 'assert-gate-hints-sync: COULD NOT VERIFY (the hint registry is unreadable)'
    exit 2
}

# Two dispatch forms carry a label, and both must be collected.
#
# Block form: "a label followed by its script block". The head varies - the
# ratchet gates are called through a variable holding either the fatal or the
# advisory wrapper, so matching the wrapper names alone would miss them.
#
# Argument form: a fixed-input gate takes its label as the first positional
# argument and passes it on in a variable, so the label never stands before a
# brace and the block pattern cannot see it (S2841).
$stepRx = [regex]'(?:Invoke-Gate|Invoke-Step|Invoke-AdvisoryStep|&\s+\$\w+)\s+"([^"]+)"\s*\{'
$argRx = [regex]'Invoke-FixedInputGate\s+"([^"]+)"'
$facadeText = Get-FmsFileDoContent -LiteralPath $facade -Raw

# S2841's lesson one level out: the facade dispatches part of its battery from libs it dot-sources, so
# a label can stand outside post-change.ps1 while the gate it belongs to still runs per ticket. Reading
# the facade alone reported four such gates as hints for gates that are gone. Every lib the facade
# sources out of scripts/quality/lib/ is collected, so a further split needs no edit here.
$sourcedRx = [regex]'(?m)^\s*\.\s+\(Join-Path\s+\$root\s+[''"]([^''"]+)[''"]\)'
$dispatchTexts = [System.Collections.Generic.List[string]]::new()
$dispatchTexts.Add($facadeText)
foreach ($match in $sourcedRx.Matches($facadeText)) {
    $relative = $match.Groups[1].Value
    if ($relative -notlike 'scripts/quality/lib/*') { continue }
    $sourced = Join-Path $repoRoot $relative
    if (Test-FmsFileDoPath -LiteralPath $sourced) { $dispatchTexts.Add((Get-FmsFileDoContent -LiteralPath $sourced -Raw)) }
}
$dispatchText = $dispatchTexts -join "`n"

$labels = @(
    @($stepRx.Matches($dispatchText)) + @($argRx.Matches($dispatchText)) |
        ForEach-Object { $_.Groups[1].Value } |
        Sort-Object -Unique
)

if ($labels.Count -eq 0) {
    Write-Error "assert-gate-hints-sync: no gate labels found in $facade or the libs it dot-sources - the extraction pattern no longer matches the facade." -ErrorAction Continue
    Write-Host 'assert-gate-hints-sync: COULD NOT VERIFY (no gate label was found in the facade; the extraction pattern no longer matches)'
    exit 2
}

$keys = @($hints.Keys | Sort-Object)
$missingHint = @($labels | Where-Object { $_ -notin $keys })
$orphanKey = @($keys | Where-Object { $_ -notin $labels })

if ($missingHint.Count -gt 0) {
    Write-Host "Gate labels with no recovery hint:`n"
    foreach ($label in $missingHint) { Write-Host "  $label" }
    Write-Host ''
}

if ($orphanKey.Count -gt 0) {
    Write-Host "Recovery hints naming no gate label:`n"
    foreach ($key in $orphanKey) { Write-Host "  $key" }
    Write-Host ''
}

$actual = $missingHint.Count + $orphanKey.Count
Write-Host ("assert-gate-hints-sync: expected: 0 | actual: {0}  (labels: {1}, hints: {2})" -f $actual, $labels.Count, $keys.Count)

if ($Gate -and $actual -gt 0) { Write-Host "assert-gate-hints-sync: FAIL ($actual label/hint divergence(s))"; exit 1 }
Write-Host ("assert-gate-hints-sync: PASS (actual {0}{1})" -f $actual, $(if ($actual -gt 0) { '; report mode, -Gate not set' } else { '' }))
exit 0
