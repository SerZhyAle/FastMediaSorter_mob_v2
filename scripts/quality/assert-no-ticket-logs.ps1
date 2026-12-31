#requires -Version 7.0
<#
.SYNOPSIS
    Audit permanent Timber logs for embedded Sxxxx ticket ids.

.DESCRIPTION
    Scans app_v2 and wear Kotlin sources for `Sxxxx` ticket ids inside log
    messages. Per CLAUDE.md "Debug Verification Tags", a ticket id may appear in
    log text ONLY as a temporary probe of the exact form Timber.d("Sxxxx: ..")
    whose ticket is currently in status BlockNeedUserTest. Every other occurrence
    is a forbidden permanent-log ticket id:
      - any Sxxxx inside Timber.i / Timber.w / Timber.e;
      - any Sxxxx inside Timber.d that is not the "Sxxxx:" probe prefix;
      - a "Sxxxx:" probe whose ticket is NOT currently BlockNeedUserTest (stale).

    Exit codes (S1070):
      0 - clean (or audit mode).
      1 - substantive failure: a forbidden permanent-log ticket id remains.
      2 - the gate itself cannot run (spec-catalog.jsonl missing, or PLAN/ absent from this checkout unless
          -AllowAbsentInput - without the journal no probe's status can be resolved). Distinct from 1 on
          purpose.
      3 - only the catalog-state half failed: some ticket is BlockNeedUserTest with no
          probe, and -ChangedFiles was supplied, so the caller asked to be judged on
          its own files. Distinct from 1 because the caller cannot fix it - the probe
          belongs at the entry of ANOTHER ticket's changed flow (S1912).

    Allowed-probe status is resolved against PLAN/spec-catalog.jsonl.

    Default mode reports findings and exits 0 (audit). With -Gate the script
    exits 1 when any forbidden occurrence remains (fail-closed hygiene gate).

.PARAMETER Gate
    Fail-closed: exit 1 if any forbidden permanent-log ticket id is found.

.PARAMETER Quiet
    Suppress the per-finding list; print only the expected/actual summary.

.PARAMETER ChangedFiles
    Repo-relative paths of the files the caller changed, comma-joined. Supplying it narrows
    the forbidden-log half to those files and downgrades the missing-probe half to exit 3,
    because that half reads catalog state and belongs to no file set. Omit it - as
    assert-fast-gates.ps1 and the release path do - and both halves stay project-wide and fatal.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-no-ticket-logs.ps1
    pwsh -NoProfile -File scripts/quality/assert-no-ticket-logs.ps1 -Gate

.PARAMETER AllowAbsentInput
    The caller declaring a checkout without the gitignored root acceptable for this run.
    assert-fast-gates.ps1 passes it, because the GitHub Static Gates job runs on a clone that does
    not carry PLAN/ or .claude/. With it the absence ends `<gate>: NOT APPLICABLE (..)` with exit 0,
    which every aggregator counts as skipped, never as passed (CHECK-VERDICT 0.12 item A.1); without
    it the same absence is exit 2 (S4380, lib/absent-input.ps1).
#>
[CmdletBinding()]
param(
    [switch]$Gate,
    [switch]$Quiet,
    # S1184/S1340: `pwsh -File` binds only the first element of a [string[]] and rejects the rest as
    # positional args, so callers comma-join and this splits it back.
    [string[]]$ChangedFiles,
    [switch]$AllowAbsentInput
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

# Repo root = two levels up from scripts/quality/
$repoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$catalog = Join-Path $repoRoot 'PLAN/spec-catalog.jsonl'

. (Join-Path $PSScriptRoot 'lib/absent-input.ps1')
. (Join-Path $PSScriptRoot 'lib/changed-files.ps1')
. (Join-Path $repoRoot 'scripts/utils/ticket-id-grammar.ps1')

if (-not (Test-FmsFileDoPath $catalog)) {
    # S3075: PLAN/ is gitignored, so a fresh clone, a release worktree and a CI runner all lack the
    # journal legitimately. That is "cannot verify", never "violation" - see lib/absent-input.ps1.
    Exit-InputAbsent -Gate 'assert-no-ticket-logs' -Path 'PLAN/spec-catalog.jsonl' `
        -Reason 'PLAN/ is gitignored - present only on a workstation checkout' -Allow:$AllowAbsentInput
}

# Build the set of tickets currently in BlockNeedUserTest (allowed-probe owners).
$blockNeedUserTest = [System.Collections.Generic.HashSet[string]]::new()
foreach ($line in Get-FmsFileDoContent -LiteralPath $catalog) {
    if ([string]::IsNullOrWhiteSpace($line)) { continue }
    try { $rec = $line | ConvertFrom-Json } catch { continue }
    if ($rec.status -eq 'BlockNeedUserTest') { [void]$blockNeedUserTest.Add($rec.id) }
}

$scanRoots = @(
    (Join-Path $repoRoot 'app_v2'),
    (Join-Path $repoRoot 'wear')
) | Where-Object { Test-FmsFileDoPath $_ }

# S2324: the probe form, the multi-line call reconstruction and the baseline parse moved to
# scripts/quality/lib/blockneedusertest-probes.ps1 so that check-probe-present.ps1 - which
# refuses a transition INTO BlockNeedUserTest - decides "carries a probe" by the same code this
# gate uses. Two independent implementations of that sentence would let the closing gate refuse
# a ticket this gate passes (S1621).
. (Join-Path $PSScriptRoot 'lib/blockneedusertest-probes.ps1')

# Opener of a Timber log call. The call may span several physical lines, so the
# whole argument text is reconstructed from the source before scanning - a per-line
# match would miss `Timber.d(\n  "Sxxxx: ..")` (S0948).
$openerRx = Get-TimberOpenerRegex
# Freestanding ticket id in the reconstructed argument text. The id must not be
# part of a longer identifier (class names such as MigrateS0059UseCase or
# S0200AuthStateWipe legitimately embed an id and are NOT provenance tags) -
# hence the surrounding non-word boundaries. Local to this gate: it is how a FORBIDDEN
# id is spotted, which is this gate's own half of the invariant.
$idRx = Get-TicketIdTokenRegex -RepoRoot $repoRoot
# Probe form: Timber.d("Sxxxx: ..) - the string may sit on a later line, so the
# span is matched from its start and \s spans newlines.
$probeRx = Get-TicketIdProbeFormRegex -RepoRoot $repoRoot
# S2934: the probe-line-shape predicate, judged against the trimmed physical opener line. It used to
# be a literal spelled out at the point of use here, which made this file the ONLY home of the
# sentence "a probe owns its line" - so check-probe-present.ps1, which admits the probe in the first
# place, could not ask it and the violation surfaced later, on someone else's project-wide run
# (S1621, the same split S2324 closed for the presence half).
#
# Read straight from the profile rather than through a Get-Timber* accessor like its two neighbours
# above, deliberately: this gate runs against the RESOLVED harness, which is the plugin cache, so a
# new accessor function would be undefined here until a deploy no project session performs, while an
# unknown key in .sza-profile.json is carried into the merged tree by Merge-SzaProfileNode and reads
# correctly today.
$ownLineRx = [regex]([string](Get-SzaProfileValue 'probes.ownLineRegex'))

$findings = [System.Collections.Generic.List[object]]::new()
# Ids for which a probe call actually exists in source, whatever its status. A stale probe counts
# here too: the tag is present, and its own finding above already reports the status mismatch
# (S1290). Populated from the probe match rather than the generic id match, so only a real
# Timber.d("Sxxxx: opener qualifies.
$probeIds = [System.Collections.Generic.HashSet[string]]::new()

foreach ($root in $scanRoots) {
    $files = Get-FmsFileDoChildItem -LiteralPath $root -Recurse -File -Filter '*.kt' -ErrorAction SilentlyContinue |
        Where-Object { $_.FullName -notmatch '[\\/](build|\.gradle|\.kotlin)[\\/]' }
    foreach ($file in $files) {
        $content = Get-FmsFileDoContent -LiteralPath $file.FullName -Raw
        if ([string]::IsNullOrEmpty($content)) { continue }

        foreach ($m in $openerRx.Matches($content)) {
            $openParenIdx = $m.Index + $m.Length - 1
            $span = (Get-SanitizedTimberCallSpan -Content $content -PrefixStart $m.Index -OpenParenIndex $openParenIdx).Span

            $idm = $idRx.Match($span)
            if (-not $idm.Success) { continue }

            # Opener line number + its physical line text (for comment filtering).
            $lineNo = ($content.Substring(0, $m.Index) -split "`n").Count
            $lineStart = $content.LastIndexOf("`n", $m.Index) + 1
            $lineText = $content.Substring($lineStart, $m.Index - $lineStart)
            # Skip when the opener sits in a comment - an id there is not log text.
            if ($lineText.Contains('//')) { continue }
            $trimmed = $lineText.TrimStart()
            if ($trimmed.StartsWith('*') -or $trimmed.StartsWith('/*')) { continue }

            $level = $m.Groups['level'].Value
            $id = $idm.Groups['id'].Value

            $allowed = $false
            if ($level -eq 'd') {
                $pm = $probeRx.Match($span)
                if ($pm.Success) {
                    $probeId = $pm.Groups['id'].Value
                    [void]$probeIds.Add($probeId)
                    if ($blockNeedUserTest.Contains($probeId)) {
                        $allowed = $true
                    }

                    # probe-line-shape (owner ruling 2026-09-02): a probe must be one statement alone
                    # on its line. A probe is removed in BULK - 176 files in one sweep at the release
                    # of 2.60.9021.951 - and bulk removal is only safe when dropping the line drops
                    # exactly the probe. It was not: `}.also { Timber.d("S2354: ..") }` was also the
                    # closing brace of a `when` and `).also { .. }` closed an argument list, so the
                    # sweep broke the build hundreds of lines away with `Unresolved reference 'gcd'`.
                    # Judged on the physical opener line, which is what a line-wise sweep sees.
                    $lineEnd = $content.IndexOf("`n", $m.Index)
                    if ($lineEnd -lt 0) { $lineEnd = $content.Length }
                    $wholeLine = $content.Substring($lineStart, $lineEnd - $lineStart).TrimEnd("`r").Trim()
                    $isOwnLine = $ownLineRx.IsMatch($wholeLine)
                    if (-not $isOwnLine) {
                        $rel = $file.FullName.Substring($repoRoot.Length).TrimStart('\', '/')
                        $findings.Add([pscustomobject]@{
                            File   = ($rel -replace '\\', '/')
                            Line   = $lineNo
                            Level  = "Timber.$level"
                            Ticket = $probeId
                            Reason = 'probe shares its line with code, or wraps across lines - a bulk delete cannot drop it safely'
                            Text   = $wholeLine
                        })
                        $allowed = $true   # already reported here; do not report it twice below
                    }
                }
            }

            if (-not $allowed) {
                $reason = if ($level -ne 'd') {
                    "ticket id in permanent Timber.$level"
                } elseif ($probeRx.IsMatch($span)) {
                    "stale probe (ticket not BlockNeedUserTest)"
                } else {
                    "ticket id in long-lived Timber.d (not a probe)"
                }
                $rel = $file.FullName.Substring($repoRoot.Length).TrimStart('\', '/')
                $findings.Add([pscustomobject]@{
                    File   = ($rel -replace '\\', '/')
                    Line   = $lineNo
                    Level  = "Timber.$level"
                    Ticket = $id
                    Reason = $reason
                    Text   = (($span -split "`n")[0]).Trim()
                })
            }
        }
    }
}

$actual = $findings.Count

# S1912: the two halves of this gate have different natures. A forbidden log id is a property of a
# file's CONTENT, so a caller that names its changed set can be judged on that set alone. A missing
# probe is a property of CATALOG STATE - a ticket sits in BlockNeedUserTest without one - and belongs
# to no file set at all: the probe must sit at the entry of that ticket's changed flow, which only its
# author knows. Judging both project-wide meant one session's minutes-long window between the status
# flip and the probe blocked every other session in the tree from closing (S1889, S1895).
$scopeSet = @($ChangedFiles |
    ForEach-Object { $_ -split ',' } |
    ForEach-Object { $_.Trim() -replace '\\', '/' } |
    Where-Object { $_ })
$scoped = $scopeSet.Count -gt 0
$outOfScope = @()
if ($scoped) {
    $outOfScope = @($findings | Where-Object { $_.File -notin $scopeSet })
    $findings = [System.Collections.Generic.List[object]]@($findings | Where-Object { $_.File -in $scopeSet })
    $actual = $findings.Count
}

# S1290 - the other direction of the same invariant. The gate already holds both sides in memory
# at this point, so the check costs neither an extra catalogue read nor a second source walk.
# Exceptions are an allow-list rather than a count: measured 2026-08-14, every real gap had a
# legitimate named reason (the ticket changes tooling or documentation, so a probe has nowhere to
# live), and a bare counter would have recorded that as anonymous debt.
$baselineFile = Get-ProbeBaselinePath -RepoRoot $repoRoot
$excused = Get-ExcusedProbeTickets -BaselinePath $baselineFile

$missingProbe = @($blockNeedUserTest | Where-Object { -not $probeIds.Contains($_) -and -not $excused.Contains($_) } | Sort-Object)

# S2299: a forbidden id whose own ticket sits in BlockNeedUserTest with no probe in source is almost
# always a probe typed at the wrong level - the author wanted a probe, the surrounding call was
# naturally informational, so they reached for Timber.i. The gate already held both facts and printed
# them as two unrelated lines (a forbidden id up here, a missing-probe entry below), which is how the
# Migration53To54 line survived weeks of runs unfixed. Both sets are in memory at this point, so
# naming the connection costs neither an extra catalogue read nor a second source walk.
foreach ($finding in (@($findings) + @($outOfScope))) {
    if ($blockNeedUserTest.Contains($finding.Ticket) -and -not $probeIds.Contains($finding.Ticket)) {
        $finding.Reason = '{0} - looks like a probe typed at the wrong level; the probe form is Timber.d("{1}: ..")' -f $finding.Reason, $finding.Ticket
    }
}

if (-not $Quiet -and $actual -gt 0) {
    Write-Host "Forbidden permanent-log ticket ids:`n"
    foreach ($f in ($findings | Sort-Object File, Line)) {
        Write-Host ("  {0}:{1}  [{2}]  {3}  - {4}" -f $f.File, $f.Line, $f.Ticket, $f.Level, $f.Reason)
    }
    Write-Host ''
}

# S2517: the incident behind the probe-line-shape rule is printed HERE rather than carried on the
# always-loaded rules page, because it is needed exactly when the rule has just been broken and on
# no other request. Printed only when that rule is the one that fired.
if (-not $Quiet -and ($findings | Where-Object { $_.Reason -like 'probe shares its line*' })) {
    Write-Host @'
Why a probe must own its line, whole (owner ruling 2026-09-02):

  A probe is removed in BULK - 176 files in one sweep at the release of 2.60.9021.951 - and a bulk
  delete is only safe when dropping the line drops exactly the probe and nothing else. It did not:
  `}.also { Timber.d("S2354: ..") }` was ALSO the closing brace of a `when`, and `).also { .. }`
  closed an argument list. Removing those lines broke the build with `Unresolved reference 'gcd'`
  several hundred lines away from anything the sweep had aimed at.

  Forbidden shapes, all measured that day:
    }.also { Timber.d(..) }            - the line is also a block terminator
    ).also { Timber.d(..) }            - the line also closes an argument list
    if (cond) Timber.d(..)             - the line also carries the condition
    LaunchedEffect(x) { Timber.d(..) } - the line also opens the effect
    any Timber.d( whose arguments continue on the next line

  Correct shape: one Timber.d("Sxxxx: ..") statement, alone on its own line, ending in `)`.

'@
}

if (-not $Quiet -and $scoped -and $outOfScope.Count -gt 0) {
    # Reported, never hidden: a finding outside the changed set is still real, it just is not this
    # caller's to fix. Silently dropping it would make the scoped run read as "the tree is clean".
    Write-Host ("Outside the changed set - reported, not charged to this run ({0}):`n" -f $outOfScope.Count)
    foreach ($f in ($outOfScope | Sort-Object File, Line)) {
        Write-Host ("  {0}:{1}  [{2}]  {3}" -f $f.File, $f.Line, $f.Ticket, $f.Reason)
    }
    Write-Host ''
}

if (-not $Quiet -and $missingProbe.Count -gt 0) {
    Write-Host "BlockNeedUserTest tickets with no probe in source:`n"
    foreach ($id in $missingProbe) {
        Write-Host ("  {0}  - status BlockNeedUserTest but no Timber.d(`"{0}: ..`") in app_v2/src or wear/src" -f $id)
    }
    Write-Host "  Add the probe, or excuse the ticket with a reason in scripts/quality/blockneedusertest-probe-baseline.txt`n"
}

Write-Host ("assert-no-ticket-logs: expected: 0 | actual: {0} forbidden log id(s), {1} missing probe(s)  (BlockNeedUserTest: {2}, probes in source: {3}, excused: {4})" -f
    $actual, $missingProbe.Count, $blockNeedUserTest.Count, $probeIds.Count, $excused.Count)

# S2639: the two modes differ by contract - default audits and exits 0, -Gate is fail-closed - and a
# reader who ran this standalone saw nine findings answered by a zero and filed it as a broken gate.
# The contract is right; what was missing is the sentence saying which mode just spoke.
if (-not $Gate -and -not $Quiet -and ($actual -gt 0 -or $missingProbe.Count -gt 0)) {
    Write-Host ''
    Write-Host '  Audit mode (no -Gate): the findings above are REPORTED and this run exits 0.'
    Write-Host '  Re-run with -Gate for the fail-closed verdict - that is how a.ps1 fg invokes it.'
}

if ($Gate -and $actual -gt 0) { Write-Host "assert-no-ticket-logs: FAIL ($actual forbidden log id(s))"; exit 1 }
# S1912: a missing probe is fatal on a project-wide run - the release path and assert-fast-gates.ps1
# both take that branch - but exits 3 for a caller that named its changed set, so post-change.ps1 can
# report it without charging one session for another session's half-finished ticket.
if ($Gate -and $missingProbe.Count -gt 0) {
    # S2075: the listing above is gated on -not $Quiet, so a -Quiet -Gate caller used to hit this exit
    # with nothing printed at all. This line always fires, independent of -Quiet.
    Write-Error ("assert-no-ticket-logs: {0} BlockNeedUserTest ticket(s) missing a probe in source - {1}" -f $missingProbe.Count, ($missingProbe -join ', ')) -ErrorAction Continue
    if ($scoped) {
        Write-Host "assert-no-ticket-logs: PASS WITH ADVISORIES ($($missingProbe.Count) BlockNeedUserTest ticket(s) missing a probe in source)"
        exit 3
    }
    Write-Host "assert-no-ticket-logs: FAIL ($($missingProbe.Count) BlockNeedUserTest ticket(s) missing a probe in source)"
    exit 1
}
if ($scoped -and $missingProbe.Count -eq 0 -and -not ($scopeSet | Where-Object { $_ -match '^(app_v2|wear)/.*\.kt$' })) {
    # The declared set holds no Kotlin file this gate walks: the empty determined set (CHECK-VERDICT 2.12).
    Write-EmptySetPass -GateName 'assert-no-ticket-logs'
    exit 0
}
Write-Host ("assert-no-ticket-logs: PASS ({0} forbidden log id(s), {1} missing probe(s){2})" -f $actual, $missingProbe.Count, $(if (-not $Gate -and ($actual -gt 0 -or $missingProbe.Count -gt 0)) { '; audit mode, -Gate not set' } else { '' }))
exit 0
