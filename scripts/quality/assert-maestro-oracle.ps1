#requires -Version 7.0
<#
.SYNOPSIS
    Audit Maestro flow YAML for violations of the oracle convention (S1612).

.DESCRIPTION
    A Maestro flow is green only when it PROVES the behaviour happened. Three
    authoring mistakes make a flow green while proving nothing, which is how the
    earlier generation of flows became fictitious. This gate rejects all three,
    statically, before a flow ever reaches a device. A fourth (S2396) does the
    opposite - it makes a flow RED while nothing is wrong - and is judged here
    because it lives in the same files and the same convention text.

    Authoritative convention text: maestro/WRITING_TESTS.md, "Oracle convention".
    This script encodes exactly those rules and must not drift from them.

    Rules enforced:
      1. optional-proof   - `optional: true` attached to assertVisible /
                            assertNotVisible. `optional` is legal on a navigation
                            tapOn whose target genuinely varies (a system
                            permission dialog, a skippable onboarding page), and
                            illegal on the assertion that is the point of the test.
      2. regex-selector   - a regex in an `id:` / `text:` selector value (the `.*`
                            sequence). Maestro does not reliably match these, so
                            the step silently never fires.
      3. coordinate-tap   - a `point:` selector. It proves nothing about which
                            element was hit and breaks on the next layout change.
      4. scroll-visibility - a `scrollUntilVisible` block with no
                            `visibilityPercentage`, or one above 60. Maestro
                            defaults that parameter to 100, which an element
                            sitting last in a scroll container can never reach:
                            the container runs out of scroll first and the step
                            times out with the element drawn whole on screen.
                            Measured 2026-09-02 (S2396) as the cause of two of
                            three suite failures that day.

    Scanned: maestro/ and scripts/devtest/maestro/, *.yaml and *.yml.

    Exempt (see $exemptRelativePaths): maestro/_shared/permissions.yaml - a
    fragment consisting solely of optional system-permission taps, which the
    convention sanctions explicitly. The exemption is a path list, deliberately
    not a filename convention: a name-based rule would silently exempt any future
    file someone happens to call permissions.yaml.

    Exit codes (S1070):
      0 - clean: no violation found.
      1 - substantive failure: at least one violation remains.
      2 - the gate itself cannot run (no scan root exists / a file is unreadable).
          Distinct from 1 on purpose: "found a defect" and "did not look" are
          different answers.

.PARAMETER Gate
    Accepted for uniformity with the assert-fast-gates.ps1 batch, which passes -Gate to every
    entry. This gate is fail-closed by construction - a violation always exits 1 - so the switch
    changes nothing. It exists because the batch would otherwise fail on an unknown parameter.

.PARAMETER Quiet
    Suppress the per-finding list; print only the expected/actual summary line.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-maestro-oracle.ps1
.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-maestro-oracle.ps1 -Quiet
#>
[CmdletBinding()]
param(
    [switch]$Gate,
    [switch]$Quiet
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

# Repo root = two levels up from scripts/quality/
$repoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)

$scanRoots = @(
    (Join-Path $repoRoot 'maestro'),
    (Join-Path $repoRoot 'scripts/devtest/maestro')
) | Where-Object { Test-FmsFileDoPath $_ }

if ($scanRoots.Count -eq 0) {
    Write-Error 'assert-maestro-oracle: no Maestro flow directory found - nothing to verify.' -ErrorAction Continue
    Write-Host 'assert-maestro-oracle: COULD NOT VERIFY (see the error above)'
    exit 2
}

# Paths the convention exempts, repo-relative with forward slashes.
# Every entry states WHY it is exempt and what removes the exemption.
$exemptRelativePaths = @(
    # Fragment of nothing but optional system-permission taps, sanctioned by the convention.
    # Permanent exemption.
    'maestro/_shared/permissions.yaml'
)

function Get-RelativePath {
    param([string]$FullPath)
    $rel = $FullPath.Substring($repoRoot.Length).TrimStart('\', '/')
    return $rel -replace '\\', '/'
}

# An assertion command opens a block; `optional: true` belongs to the most recent
# command opener at the same or shallower indent. Tracking the opener is what
# separates rule 1 from a legal optional tapOn, so a per-line regex is not enough.
$assertionOpener = '^\s*-\s*(assertVisible|assertNotVisible)\s*:'
$anyOpener       = '^\s*-\s*([A-Za-z]+)\s*:'
$optionalLine    = '^\s*optional\s*:\s*true\s*$'
$regexSelector   = '^\s*(id|text)\s*:\s*"[^"]*\.\*'
$pointSelector   = '^\s*point\s*:'

# Rule 4 (S2396). A scrollUntilVisible block spans from its opener to the next line indented at or
# left of the opener's dash, so the parameter is read per block and not per file: one flow may hold
# a compliant block and a bare one, and a file-wide search would call that file clean.
$scrollOpener      = '^(\s*)-\s*scrollUntilVisible\s*:'
$visibilityLine    = '^\s*visibilityPercentage\s*:\s*(\d+)\s*$'
$maxVisibilityPct  = 60

function Get-LineIndent {
    param([string]$Line)
    if ($Line -match '^(\s*)') { return $Matches[1].Length }
    return 0
}

# Verdict on one finished scrollUntilVisible block. Returns zero or one finding.
function Get-ScrollFinding {
    param([hashtable]$Block, [string]$Rel)
    if (-not $Block) { return @() }
    if ($null -eq $Block.Percent) {
        return @([pscustomobject]@{
            File = $Rel; Line = $Block.Line; Rule = 'scroll-visibility'
            Text = 'scrollUntilVisible with no visibilityPercentage (Maestro defaults it to 100)'
        })
    }
    if ($Block.Percent -gt $maxVisibilityPct) {
        return @([pscustomobject]@{
            File = $Rel; Line = $Block.PercentLine; Rule = 'scroll-visibility'
            Text = ("visibilityPercentage {0} exceeds the {1} ceiling" -f $Block.Percent, $maxVisibilityPct)
        })
    }
    return @()
}

$findings = [System.Collections.Generic.List[object]]::new()
$scanned = 0

foreach ($root in $scanRoots) {
    $files = Get-FmsFileDoChildItem -LiteralPath $root -Recurse -File |
        Where-Object { $_.Extension -in @('.yaml', '.yml') }

    foreach ($file in $files) {
        $rel = Get-RelativePath $file.FullName
        if ($exemptRelativePaths -contains $rel) { continue }

        try {
            $lines = Get-FmsFileDoContent -LiteralPath $file.FullName
        } catch {
            Write-Error "assert-maestro-oracle: cannot read $rel - $($_.Exception.Message)" -ErrorAction Continue
            Write-Host 'assert-maestro-oracle: COULD NOT VERIFY (see the error above)'
            exit 2
        }

        $scanned++
        $lastOpenerWasAssertion = $false
        $scrollBlock = $null

        for ($i = 0; $i -lt $lines.Count; $i++) {
            $line = $lines[$i]
            $lineNo = $i + 1

            # Comments carry the convention text itself - never a violation.
            if ($line -match '^\s*#') { continue }

            if ($scrollBlock -and $line.Trim() -ne '' -and (Get-LineIndent $line) -le $scrollBlock.Indent) {
                foreach ($f in (Get-ScrollFinding -Block $scrollBlock -Rel $rel)) { $findings.Add($f) }
                $scrollBlock = $null
            }

            if ($scrollBlock -and $line -match $visibilityLine) {
                $scrollBlock.Percent = [int]$Matches[1]
                $scrollBlock.PercentLine = $lineNo
            }

            if ($line -match $scrollOpener) {
                $scrollBlock = @{ Indent = $Matches[1].Length; Line = $lineNo; Percent = $null; PercentLine = $lineNo }
            }

            if ($line -match $anyOpener) {
                $lastOpenerWasAssertion = $line -match $assertionOpener
            }

            if ($line -match $optionalLine -and $lastOpenerWasAssertion) {
                $findings.Add([pscustomobject]@{
                    File = $rel; Line = $lineNo; Rule = 'optional-proof'
                    Text = 'optional: true on a proof assertion'
                })
            }

            if ($line -match $regexSelector) {
                $findings.Add([pscustomobject]@{
                    File = $rel; Line = $lineNo; Rule = 'regex-selector'
                    Text = $line.Trim()
                })
            }

            if ($line -match $pointSelector) {
                $findings.Add([pscustomobject]@{
                    File = $rel; Line = $lineNo; Rule = 'coordinate-tap'
                    Text = $line.Trim()
                })
            }
        }

        # A block that runs to the last line of the file is closed by end of file, not by a dedent.
        foreach ($f in (Get-ScrollFinding -Block $scrollBlock -Rel $rel)) { $findings.Add($f) }
    }
}

if (-not $Quiet -and $findings.Count -gt 0) {
    foreach ($f in $findings) {
        Write-Host ("  {0}:{1} [{2}] {3}" -f $f.File, $f.Line, $f.Rule, $f.Text)
    }
}

Write-Host ("assert-maestro-oracle: scanned {0} flow file(s)." -f $scanned)
Write-Host ("expected: 0 oracle violation(s) | actual: {0}" -f $findings.Count)

if ($findings.Count -gt 0) {
    Write-Host 'assert-maestro-oracle: FAIL (see maestro/WRITING_TESTS.md "Oracle convention").'
    exit 1
}

Write-Host 'assert-maestro-oracle: PASS'
exit 0
