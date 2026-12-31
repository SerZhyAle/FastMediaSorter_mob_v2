#requires -Version 7.0
<#
.SYNOPSIS
    post-change.ps1's script-suite applicability block, dot-sourced in place (FMSAND-5698 moved it out
    to keep the facade under the 2000-line ceiling of CLAUDE.md Rule 2).

.DESCRIPTION
    Reads the caller's $SkipScriptSuites, $changedFiles, $pwsh and $root and sets $runsScriptSuiteGate
    and $scriptSuiteSkipReason in the caller's scope. Dot-source only; it defines no function.

.NOTES
    Exit codes: none - this file is dot-sourced and returns nothing.
#>

# S2122 script-suite regression gate. Applicability is ASKED OF THE RUNNER, not re-derived here:
# it owns the subject-resolution rules (sibling script, sibling lib, sibling directory, nested
# tests dir, declared subject), and a second copy of that arithmetic in the facade is exactly how
# a facade and its gate come to disagree about what a suite guards. The probe is skipped entirely
# unless the set carries something under scripts/, so a Kotlin-, resource- or docs-only closure
# spawns no process and pays nothing.
$runsScriptSuiteGate = $false
$scriptSuiteSkipReason = 'not applicable - no changed file lives under scripts/'
if ($SkipScriptSuites) {
    $scriptSuiteSkipReason = 'skipped by -SkipScriptSuites - the release diff suites run in the nightly readiness pass (scripts/release/run-readiness-pass.ps1)'
}
elseif (Test-AnyChangedFile '(^|/)scripts/') {
    $suiteProbe = & $pwsh -NoProfile -File (Join-Path $root 'scripts/quality/run-script-suites.ps1') `
        -ListOnly -ChangedFiles ($changedFiles -join ',') 2>&1
    $probeMatch = [regex]::Match(($suiteProbe -join "`n"), 'run-script-suites: (\d+) suite\(s\) selected')
    $runsScriptSuiteGate = ($probeMatch.Success -and [int]$probeMatch.Groups[1].Value -gt 0)
    if (-not $runsScriptSuiteGate) {
        $scriptSuiteSkipReason = 'not applicable - no changed script has a regression suite guarding it'
    }
}
