# Run-Tests.ps1 (S1504) - regression suite for argument binding in scripts/spec_catalog/update.ps1
# Parallel: serial
# and insert.ps1, and for the `name` integrity check in _lib.ps1's Assert-Record.
#
# Regression origin: closing S1474 on 2026-08-08, a status note ending
# `Probe tags: 3 lines tagged \"S1474:\" in logcat.` silently renamed the ticket. Backslash is not
# an escape character in PowerShell, so the parser closed the string at the first \" and handed the
# binder three arguments instead of one: `Probe tags: 3 lines tagged \` bound to -StatusNote, and
# the unnamed remainder `S1474:\ in logcat.` bound POSITIONALLY to the first free slot - $Name,
# third in the param block. Assert-Record only required `name` to be non-empty, so the rename
# reached disk and surfaced only when a human read the record back. A renamed ticket breaks slug
# resolution (select.ps1 -Name) and the release-queue reconciliation that matches on name.
#
# The same failure shape was already fixed once on close-and-log.ps1 (S1063), where it had degraded
# from hard error to silent mis-bind as new optional [string] params were added. This suite pins the
# barrier itself (PositionalBinding = $false) rather than any single field, so it cannot rot the
# same way as the param blocks grow.
#
# What this runner touches (hermetic since FMSAND-6121):
#   * A throwaway sandbox under temp/scratch/S1504-update-binding-<runId> selected via
#     SZA_PROJECT_ROOT, holding its own .sza-profile.json, CLAUDE.md, PLAN/spec-catalog.jsonl
#     (an In Progress record for $SubjectId), and a sample Timber.d probe in app_v2/src/ProbeSample.kt.
#     The live catalog is never read or mutated, so an archived live ticket (TASK-FLOW 0.52
#     archive-reason gate) cannot fail Case C or the cleanup restore.
#   * The harness update.ps1, insert.ps1, select.ps1 and _lib.ps1 are resolved from the SAME
#     harness root before SZA_PROJECT_ROOT is overridden, and invoked directly rather than through
#     the forwarders (which pin SZA_PROJECT_ROOT back to the repo root, S2520).
#
# Usage:  pwsh -NoProfile -File scripts/spec_catalog/update.tests/Run-Tests.ps1
#         pwsh -NoProfile -File .../Run-Tests.ps1 -SubjectId S0223   # any live catalog id
#
# Exit codes:
#   0   all cases pass.
#   1   at least one case failed, or the subject id could not be resolved.

[CmdletBinding(PositionalBinding = $false)]
param(
    # Any id present in the active catalog. Its status is read and echoed straight back, so the
    # choice is inert - it defaults to the ticket that introduced these guarantees.
    [string]$SubjectId = 'S1504'
)

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..' '..' '..')).Path
$pwshExe = if (Test-FmsFileDoPath "$env:ProgramFiles\PowerShell\7\pwsh.exe") {
    "$env:ProgramFiles\PowerShell\7\pwsh.exe"
} else { 'pwsh' }

# Resolve harness scripts before overriding SZA_PROJECT_ROOT (forwarders overwrite it, S2520).
. (Join-Path $repoRoot 'scripts/spec_catalog/_status-sets.ps1')
$harnessSpecDir = Split-Path (Get-SzaHarnessScript 'spec_catalog/update.ps1') -Parent
$updatePs1 = Join-Path $harnessSpecDir 'update.ps1'
$insertPs1 = Join-Path $harnessSpecDir 'insert.ps1'
$selectPs1 = Join-Path $harnessSpecDir 'select.ps1'
$harnessLib = Join-Path $harnessSpecDir '_lib.ps1'
$probeHelper = Join-Path $harnessSpecDir 'lib/ticket-acceptance-probes.ps1'

$runId = [Guid]::NewGuid().ToString().Substring(0, 8)
$sandboxRoot = Join-Path $repoRoot "temp/scratch/S1504-update-binding-$runId"
$catalog = Join-Path $sandboxRoot 'PLAN/spec-catalog.jsonl'
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)

try {
    New-FmsFileDoItem -ItemType Directory -Force -Path (Join-Path $sandboxRoot 'PLAN') | Out-Null
    New-FmsFileDoItem -ItemType Directory -Force -Path (Join-Path $sandboxRoot 'temp') | Out-Null
    New-FmsFileDoItem -ItemType Directory -Force -Path (Join-Path $sandboxRoot 'app_v2/src') | Out-Null
    New-FmsFileDoItem -ItemType Directory -Force -Path (Join-Path $sandboxRoot 'wear/src') | Out-Null
    Copy-Item -LiteralPath (Join-Path $repoRoot '.sza-profile.json') -Destination (Join-Path $sandboxRoot '.sza-profile.json') -Force
    [IO.File]::WriteAllText((Join-Path $sandboxRoot 'CLAUDE.md'), "# sandbox`n", $utf8NoBom)
    [IO.File]::WriteAllText((Join-Path $sandboxRoot "PLAN/${SubjectId}_bugfix-statusnote-quotes-corrupt-catalog.md"), "# $SubjectId`n`n**Status:** In Progress`n`n## 1. Goal`n`nsandbox`n", $utf8NoBom)
    $seedRecord = [ordered]@{
        id       = $SubjectId
        name     = 'bugfix-statusnote-quotes-corrupt-catalog'
        status   = 'In Progress'
        priority = 50
        tier     = 3
        file     = "PLAN/${SubjectId}_bugfix-statusnote-quotes-corrupt-catalog.md"
        created  = '2026-08-08'
        updated  = '2026-08-08 00:00'
    } | ConvertTo-Json -Compress
    [IO.File]::WriteAllText($catalog, "$seedRecord`n", $utf8NoBom)
    [IO.File]::WriteAllText((Join-Path $sandboxRoot 'app_v2/src/ProbeSample.kt'), "Timber.d(`"${SubjectId}: sample acceptance probe`")`n", $utf8NoBom)
} catch {
    Write-Error "update binding tests: COULD NOT PREPARE SANDBOX - $($_.Exception.Message)" -ErrorAction Continue
    exit 2
}

$prevProjectRoot = $env:SZA_PROJECT_ROOT
$env:SZA_PROJECT_ROOT = $sandboxRoot

$script:pass = 0
$script:fail = 0
$script:skipped = 0

function Assert-That([string]$name, [bool]$ok, [string]$detail) {
    if ($ok) {
        Write-Host "  PASS  $name" -ForegroundColor Green
        $script:pass++
    } else {
        Write-Host "  FAIL  $name -> $detail" -ForegroundColor Red
        $script:fail++
    }
}

function Get-SubjectRecord {
    return (& $pwshExe -NoProfile -File $selectPs1 -Id $SubjectId -Format json | ConvertFrom-Json)
}

function Get-SubjectField([string]$field) {
    $rec = Get-SubjectRecord
    if ($rec.PSObject.Properties.Name -contains $field) { return $rec.$field }
    return $null
}

function Get-LineCount([string]$path) {
    if (Test-FmsFileDoPath $path) { return @(Get-FmsFileDoContent -LiteralPath $path).Count }
    return 0
}

$subject = Get-SubjectRecord
if (-not $subject) { Write-Host "Cannot resolve $SubjectId" -ForegroundColor Red; exit 1 }
$subjectStatus = $subject.status
$priorNote = if ($subject.PSObject.Properties.Name -contains 'statusNote') { $subject.statusNote } else { $null }
$priorName = $subject.name
$candidateId = $null
$candidateStatus = $null
$candidatePriorNote = $null
Write-Host "subject: $SubjectId (status '$subjectStatus', name '$priorName')" -ForegroundColor DarkGray

try {
    # --- A: a plainly stray unnamed token must die at bind time. This is the invariant; case B is
    # the specific keystrokes that produced one in the field. ---
    Write-Host "A: a stray positional argument is rejected before any write" -ForegroundColor Yellow
    $updBefore = Get-SubjectField 'updated'
    $outA = & $pwshExe -NoProfile -File $updatePs1 -Id $SubjectId -Status $subjectStatus 'stray-token' 2>&1 | Out-String
    $exitA = $LASTEXITCODE
    Assert-That "A1 non-zero exit" ($exitA -ne 0) "exit=$exitA"
    Assert-That "A2 error names the stray positional arg" ($outA -match 'positional parameter cannot be found') "out=$($outA.Trim())"
    Assert-That "A3 name not overwritten" ((Get-SubjectField 'name') -eq $priorName) "name=$(Get-SubjectField 'name')"
    Assert-That "A4 record not mutated" ((Get-SubjectField 'updated') -eq $updBefore) "updated moved from $updBefore"

    # --- B: the S1474 keystrokes verbatim. Invoke-Expression is what makes this faithful - the
    # split happens in PowerShell's own parse of the command TEXT, so passing the note through a
    # variable (which re-quotes correctly) would not reproduce it at all. ---
    Write-Host "B: the S1474 note shape is rejected instead of renaming the ticket" -ForegroundColor Yellow
    $updBefore = Get-SubjectField 'updated'
    $corruptCall = '& "' + $pwshExe + '" -NoProfile -File "' + $updatePs1 + '" -Id ' + $SubjectId +
        " -Status '" + $subjectStatus + "'" +
        ' -StatusNote "Probe tags: 3 lines tagged \"' + $SubjectId + ':\" in logcat." 2>&1 | Out-String'
    $outB = Invoke-Expression $corruptCall
    $exitB = $LASTEXITCODE
    Assert-That "B1 non-zero exit" ($exitB -ne 0) "exit=$exitB"
    Assert-That "B2 error names the stray positional arg" ($outB -match 'positional parameter cannot be found') "out=$($outB.Trim())"
    Assert-That "B3 name survives (the S1474 defect)" ((Get-SubjectField 'name') -eq $priorName) "name=$(Get-SubjectField 'name')"
    Assert-That "B4 record not mutated" ((Get-SubjectField 'updated') -eq $updBefore) "updated moved from $updBefore"

    # --- C: the legitimate form must keep working. The probe-tag convention actively pushes quotes
    # into notes, since the tag reads Timber.d("Sxxxx: .."), so a fix that banned them would break
    # the very case the convention needs. ---
    Write-Host "C: a note carrying real double quotes round-trips verbatim" -ForegroundColor Yellow
    $goodNote = 'Probe tags: 3 lines tagged "' + $SubjectId + ':" in logcat.'
    $outC = & $pwshExe -NoProfile -File $updatePs1 -Id $SubjectId -Status $subjectStatus -StatusNote $goodNote 2>&1 | Out-String
    $exitC = $LASTEXITCODE
    Assert-That "C1 exit 0" ($exitC -eq 0) "exit=$exitC out=$($outC.Trim())"
    Assert-That "C2 note stored verbatim" ((Get-SubjectField 'statusNote') -eq $goodNote) "stored=$(Get-SubjectField 'statusNote')"
    Assert-That "C3 name untouched by the note" ((Get-SubjectField 'name') -eq $priorName) "name=$(Get-SubjectField 'name')"

    # --- C2: explicit markers must be source-backed. Pick an existing temporary
    # Timber.d probe so the positive case does not add a fixture to production sources. ---
    Write-Host "C2: explicit acceptance-probe contracts are checked before write" -ForegroundColor Yellow
    . $probeHelper
    $active = @((Get-FmsFileDoContent -LiteralPath $catalog | ForEach-Object { $_ | ConvertFrom-Json }) | ForEach-Object { $_.id })
    $candidates = @(Get-TimberProbeTemplates -SourceRoots @((Join-Path $sandboxRoot 'app_v2/src'), (Join-Path $sandboxRoot 'wear/src')) |
        Where-Object { $_.Ticket -in $active } | Select-Object -First 1)
    # S2372: indexing `[0]` on an empty pipeline threw "Index was outside the bounds of the array" and
    # took the whole suite down whenever the tree carried no active temporary probe - a tree state,
    # not a defect in update.ps1. The positive case cannot run without a fixture in production
    # sources, so it is SKIPPED loudly rather than passed silently or crashed.
    $candidate = if ($candidates.Count -gt 0) { $candidates[0] } else { $null }
    if ($null -eq $candidate) {
        Write-Host "  SKIP  C2 - no active temporary Timber probe in the tree; the source-backed contract case is not exercised this run" -ForegroundColor Yellow
        $script:skipped++
    }
    else {
        $candidateId = $candidate.Ticket
        $candidateRecord = (& $pwshExe -NoProfile -File $selectPs1 -Id $candidateId -Format json | ConvertFrom-Json)
        $candidateStatus = $candidateRecord.status
        $candidatePriorNote = if ($candidateRecord.PSObject.Properties.Name -contains 'statusNote') { $candidateRecord.statusNote } else { $null }
        $acceptedNote = "Probe literal: $($candidate.Ticket): $($candidate.Template)"
        $outC2 = & $pwshExe -NoProfile -File $updatePs1 -Id $candidateId -Status $candidateStatus -StatusNote $acceptedNote 2>&1 | Out-String
        $exitC2 = $LASTEXITCODE
        Assert-That "C2.2 source-backed contract accepted" ($exitC2 -eq 0) "exit=$exitC2 out=$($outC2.Trim())"
        $outC3 = & $pwshExe -NoProfile -File $updatePs1 -Id $candidateId -Status $candidateStatus -StatusNote "Probe literal: S9999: absent literal" 2>&1 | Out-String
        $exitC3 = $LASTEXITCODE
        Assert-That "C2.3 foreign/absent contract rejected" ($exitC3 -ne 0 -and $outC3 -match 'Invalid acceptance-probe contract') "exit=$exitC3 out=$($outC3.Trim())"
    }

    # --- D: the write-time net. Even if some future caller finds a new way to smuggle a fragment
    # into `name`, Assert-Record refuses it before it reaches disk. ---
    Write-Host "D: Assert-Record refuses a name carrying quote/backslash/control chars" -ForegroundColor Yellow
    . $harnessLib
    $template = [pscustomobject]@{
        id = 'S9999'; name = 'legit-slug-name'; status = 'Draft'; priority = 50
        file = 'PLAN/S9999_legit-slug-name.md'; created = '2026-08-08'; updated = '2026-08-08 00:00'
    }
    $okBaseline = $true
    try { Assert-Record -Record $template } catch { $okBaseline = $false }
    Assert-That "D1 a normal slug still passes" $okBaseline "a legitimate name was rejected"
    foreach ($badName in @('S1474:\ in logcat.', 'name "quoted" fragment', "line`tbreak")) {
        $bad = $template.PSObject.Copy()
        $bad.name = $badName
        $rejected = $false
        try { Assert-Record -Record $bad } catch { $rejected = $true }
        Assert-That "D2 rejected: [$badName]" $rejected "Assert-Record accepted a corrupt name"
    }

    # --- E: insert.ps1 shares the exposure - $Name leads its param block, so a stray token would
    # name a brand-new record rather than fail the call. ---
    Write-Host "E: insert.ps1 rejects a stray positional argument with no record created" -ForegroundColor Yellow
    $catBefore = Get-LineCount $catalog
    $outE = & $pwshExe -NoProfile -File $insertPs1 -Name 's1504-binding-probe' -Slug 's1504-binding-probe' 'stray-token' 2>&1 | Out-String
    $exitE = $LASTEXITCODE
    Assert-That "E1 non-zero exit" ($exitE -ne 0) "exit=$exitE"
    Assert-That "E2 error names the stray positional arg" ($outE -match 'positional parameter cannot be found') "out=$($outE.Trim())"
    Assert-That "E3 no record created" ((Get-LineCount $catalog) -eq $catBefore) "catalog grew by $((Get-LineCount $catalog) - $catBefore)"
}
finally {
    if ($null -eq $prevProjectRoot) { Remove-Item Env:SZA_PROJECT_ROOT -ErrorAction SilentlyContinue }
    else { $env:SZA_PROJECT_ROOT = $prevProjectRoot }
    Remove-Item -LiteralPath $sandboxRoot -Recurse -Force -ErrorAction SilentlyContinue
}

Write-Host ""
if ($script:fail -eq 0) {
    Write-Host "update binding tests: PASS (run=$($script:pass + $script:fail) skipped=$script:skipped)" -ForegroundColor Green
    exit 0
}
Write-Host "update binding tests: FAIL (run=$($script:pass + $script:fail) skipped=$script:skipped)" -ForegroundColor Red
exit 1
