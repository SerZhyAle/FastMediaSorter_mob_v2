#requires -Version 7.0
<#
.SYNOPSIS
    S3043 - refuse a release build while any Timber.d("Sxxxx: probe stands in a module's shipping source sets.

.DESCRIPTION
    The phone release (/skill-release Step 12c) archives shipped tickets and deletes their probes
    in the same sweep. The watch release (/skill-release-wear) has no equivalent step, so a watch
    release ships every Timber.d("Sxxxx: probe in the wear release source sets to wear:production.

    The scan covers every source set under <module>/src that a release variant compiles: main plus
    the flavor sets (standard, noLegal). Test and debug sets are excluded because no release variant
    compiles them. S2689: scanning src/main alone passed a tree whose only standard-flavor probe sat in
    wear/src/standard, i.e. in exactly the variant the store receives.

    This gate refuses to pass while any probe of the form Timber.d("Sxxxx: ..") exists in those
    source sets, regardless of ticket status. Unlike assert-no-ticket-logs.ps1, which
    allows probes whose ticket is in BlockNeedUserTest (correct for the per-closure invariant),
    this gate treats ALL probes as release blockers: a release build must carry no probe code at all.

    Runs from /spec-prerelease-wear Step 0 only. The phone pre-release sweep is not affected: the
    phone release has its own Step 12c archive sweep that deletes probes after the build, and the
    phone release ships no watch build.

    Probe detection uses the shared blockneedusertest-probes.ps1 library (opener regex, probe-form
    regex, call-span reconstruction) so this gate's definition of "a probe" cannot drift from
    assert-no-ticket-logs.ps1 (S1621).

.PARAMETER Module
    The module whose release source sets to scan. 'wear' is the intended target; 'app_v2' is accepted
    and always exits 0, because the phone release handles its own probes via Step 12c.

.PARAMETER Quiet
    Suppress the per-finding list; print only the expected/actual summary.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-no-release-probes.ps1 -Module wear

.NOTES
    Exit codes (S1070):
      0 - no probes found in the module's src/main; or, with -Module app_v2, NOT APPLICABLE (S4130).
      1 - one or more probes found; the release must not proceed.
      2 - cannot verify: the module directory is absent, or the shared harness library is unavailable.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory)]
    [ValidateSet('app_v2', 'wear')]
    [string]$Module,

    [switch]$Quiet
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

# The phone release has its own archive mechanism (Step 12c) that deletes probes after the build.
# Running this gate against app_v2 would block the phone release for probes that Step 12c is
# designed to handle, so it is a deliberate no-op.
if ($Module -eq 'app_v2') {
    # S4130: CHECK-VERDICT 0.12 item A - the caller's -Module choice switched the work off, so the
    # line says NOT APPLICABLE and an aggregator counts it as skipped, never as passed.
    Write-Host "assert-no-release-probes: NOT APPLICABLE (-Module app_v2; the phone release removes probes at /skill-release Step 12c)"
    exit 0
}

$repoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$srcRoot = Join-Path $repoRoot "$Module/src"
$scanRoot = Join-Path $srcRoot 'main'

if (-not (Test-FmsFileDoPath -LiteralPath $scanRoot)) {
    Write-Error "assert-no-release-probes: module src/main not found at $scanRoot" -ErrorAction Continue
    Write-Host "assert-no-release-probes: COULD NOT VERIFY (module src/main not found at $scanRoot)"
    exit 2
}

# A test or debug source set never reaches a release variant; every other set under src/ may.
$scanRoots = @(Get-FmsFileDoChildItem -LiteralPath $srcRoot -Directory |
    Where-Object { $_.Name -notmatch '^(test|androidTest)' -and $_.Name -notmatch '(?i)debug' })

# S1621: dot-source the shared probe library so the opener, probe-form and call-span helpers are
# the same ones assert-no-ticket-logs.ps1 uses. Two independent probe definitions would let this
# gate pass what the tree gate fails (or vice versa).
try {
    . (Join-Path $PSScriptRoot 'lib/blockneedusertest-probes.ps1')
    . (Join-Path $repoRoot 'scripts/utils/ticket-id-grammar.ps1')
} catch {
    Write-Error "assert-no-release-probes: shared harness library unavailable - $($_.Exception.Message)" -ErrorAction Continue
    Write-Host 'assert-no-release-probes: COULD NOT VERIFY (the shared harness library is unavailable)'
    exit 2
}

$openerRx = Get-TimberOpenerRegex
$probeRx = Get-TicketIdProbeFormRegex -RepoRoot $repoRoot

$findings = [System.Collections.Generic.List[object]]::new()

$files = $scanRoots | ForEach-Object { Get-FmsFileDoChildItem -LiteralPath $_.FullName -Recurse -File -Filter '*.kt' -ErrorAction SilentlyContinue } |
    Where-Object { $_.FullName -notmatch '[\\/](build|\.gradle|\.kotlin)[\\/]' }

foreach ($file in $files) {
    $content = Get-FmsFileDoContent -LiteralPath $file.FullName -Raw
    if ([string]::IsNullOrEmpty($content)) { continue }

    foreach ($m in $openerRx.Matches($content)) {
        $level = $m.Groups['level'].Value
        # Only Timber.d can carry a probe; Timber.i/w/e with a ticket id is a forbidden permanent
        # log, not a probe, and assert-no-ticket-logs.ps1 already gates that.
        if ($level -ne 'd') { continue }

        $openParenIdx = $m.Index + $m.Length - 1
        $span = (Get-SanitizedTimberCallSpan -Content $content -PrefixStart $m.Index -OpenParenIndex $openParenIdx).Span

        $pm = $probeRx.Match($span)
        if (-not $pm.Success) { continue }

        # Skip when the opener sits in a comment - an id there is not log text.
        $lineStart = $content.LastIndexOf("`n", $m.Index) + 1
        $lineText = $content.Substring($lineStart, $m.Index - $lineStart)
        if ($lineText.Contains('//')) { continue }
        $trimmed = $lineText.TrimStart()
        if ($trimmed.StartsWith('*') -or $trimmed.StartsWith('/*')) { continue }

        $lineNo = ($content.Substring(0, $m.Index) -split "`n").Count
        $ticketId = $pm.Groups['id'].Value
        $rel = $file.FullName.Substring($repoRoot.Length).TrimStart('\', '/')
        $lineEnd = $content.IndexOf("`n", $m.Index)
        if ($lineEnd -lt 0) { $lineEnd = $content.Length }
        $wholeLine = $content.Substring($lineStart, $lineEnd - $lineStart).TrimEnd("`r").Trim()

        $findings.Add([pscustomobject]@{
            File   = ($rel -replace '\\', '/')
            Line   = $lineNo
            Ticket = $ticketId
            Text   = $wholeLine
        })
    }
}

$actual = $findings.Count

if (-not $Quiet -and $actual -gt 0) {
    Write-Host ("Release probes in {0}/src/{{{1}}}:`n" -f $Module, (($scanRoots | ForEach-Object Name) -join ','))
    foreach ($f in ($findings | Sort-Object File, Line)) {
        Write-Host ("  {0}:{1}  [{2}]  {3}" -f $f.File, $f.Line, $f.Ticket, $f.Text)
    }
    Write-Host ''
    Write-Host "  Resolve the BlockNeedUserTest tickets (which deletes their probes on status exit),"
    Write-Host "  then re-run the pre-release sweep. A release build must carry no probe code."
}

Write-Host ("assert-no-release-probes: expected: 0 | actual: {0} release probe(s) in {1}/src/{{{2}}}" -f $actual, $Module, (($scanRoots | ForEach-Object Name) -join ','))

if ($actual -gt 0) { Write-Host "assert-no-release-probes: FAIL ($actual release probe(s) in $Module)"; exit 1 }
Write-Host "assert-no-release-probes: PASS (0 release probe(s) in $Module)"
exit 0
