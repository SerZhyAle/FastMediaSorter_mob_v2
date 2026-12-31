#requires -Version 7.0
<#
.SYNOPSIS
    Keep docs/ALL_FEATURES.jsonl well-formed and from silently shrinking (S0489).

.DESCRIPTION
    Eight checks on the developer feature inventory:
      1. Inventory validation - delegates to scripts/all_features/validate.ps1:
         JSON well-formed, required fields, flavor enum, id uniqueness, EN-only, and the S1934
         ungated-flavors ratchet. It is run without its -Gate, which would silence the schema
         errors, and its output is printed only when it fails (S5212).
      2. Ratchet - the public inventory record count must not drop below the
         committed baseline (scripts/quality/allfeatures-sync-baseline.txt). A drop
         means records were lost; it fails the gate unless -UpdateBaseline is used.
      3. Area vocabulary (S2842, S3170) - every record's 'area' must appear in the closed
         enum declared by docs/ALL_FEATURES.schema.json. The field was a free string
         until S2842 and had grown 91 spellings over 1059 records, near-duplicates
         included, so counting capabilities per area meant merging twin groups by
         hand first. S3170 added early schema-based area validation into add.ps1,
         so invalid area names are rejected before writing to ALL_FEATURES.jsonl,
         and this gate serves as the final repository-level verification.
      4. Subject reach (S2933) - a record whose subject is named in
         scripts/quality/allfeatures-subject-reach.json must declare either that
         subject's flag row in docs/FLAVOR_MATRIX.md or the full flavor dimension.
         The S1934 ratchet inside validate.ps1 accepts an ungated set that equals
         the row of ANY flag, so a set that is right only by coincidence is
         indistinguishable from one that is right on purpose - 491 of 1085 records
         sat in that position when this was measured on 2026-09-11, two of them
         claiming the SUPPORT_CAST row while describing phone-to-watch settings
         sync. This check lives here for the same reason check 3 does: validate.ps1
         is a canon forwarder whose body this repository does not own (S2402), and
         the subject map is the project's.

      5. Gate retention (S3209) - a record that carried a 'gate' in
         scripts/quality/allfeatures-gate-baseline.txt must still carry that same
         flag. The sanctioned closure path destroys the field: all_features/add.ps1
         upserts the WHOLE record rather than merging fields, and close-and-log.ps1
         never passes Gate at all (S2937), so any -FuncOp CHANGE/FIX landing on an
         existing gated id silently strips its flag. Measured 2026-09-17 on the
         S3208 closure: launcher.start-panel-rows lost "gate":"SUPPORT_LAUNCHER"
         and validate.ps1 returned PASS both before and after - the schema does not
         require the field, and the flavors set was untouched, so check 4 saw a
         correct reach too. 141 of 1177 records carry a gate, which is the size of
         the exposed set. This check lives here for the same reason checks 3 and 4
         do: validate.ps1 is a canon forwarder whose body this repository does not
         own (S2402), and the baseline is the project's. Restoring a stripped flag
         is scripts/all_features/patch.ps1 -Id <id> -Gate <flag>; an intentional
         re-gate or removal is -UpdateBaseline.

      6. Wear store boundary (S3264) - a record named in
         scripts/quality/allfeatures-wear-boundary-map.json must declare
         wearFlavors ["noLegal"], and every category that map names must still sit
         in the noLegalOnly set of wear/config/store-boundary-policy.json. The
         ledger's `flavors` field answers "which PHONE build gates this" and says
         nothing about the watch, so before this check a capability the wear module
         ships only in its sideload variant declared the full phone dimension and
         every showcase generated from that file promised it to Play. Measured
         2026-09-18: wear-os-ui.tourist-glanceable-dashboard-and-touch-lock rode the
         tourist_info route, which S3178 confines to noLegal, while the ledger
         claimed it everywhere. The second half of the check is the extensibility
         hook of the spec: returning a category to standardAllowlist fails this gate
         until its records are re-read, rather than leaving them narrow in silence.
         The map is a declaration rather than a derivation because a ledger record
         names no route, component or permission - there is nothing to join on.
         The writer is scripts/all_features/set-wear-flavors.ps1: add.ps1 has no
         parameter for the field and patch.ps1 rebuilds the record without it, which
         is the same strip check 5 holds `gate` against.

      7. Ungated single-flag reach (S2937) - an ungated record whose flavors set equals the row of
         exactly one flag in docs/FLAVOR_MATRIX.md must name that flag in `gate`. The S1934
         ratchet inside validate.ps1 counts such a record as explained, so a set that is right by
         coincidence (SUPPORT_CLOUD's row is the third most common set in the ledger) and a set
         that is right on purpose read the same. The rule was unsatisfiable while the closure path
         could not write the field: hooks.postClose runs this script in the same call that wrote the
         record, so the close failed before the author could add the gate. close-and-log.ps1
         -FeatGate (canon plugin 2026.1113.8) opened the channel. Existing offenders are the set
         in scripts/quality/allfeatures-ungated-single-flag-baseline.txt and leave it as their
         gate is written. The logic is scripts/quality/lib/allfeatures-ungated-reach.ps1; its
         suite is assert-allfeatures-sync.tests/.

      8. Ungated shared-row reach (S4633) - an ungated record whose flavors set equals a row that
         SEVERAL flags share ([noLegal,standard] is SUPPORT_LAUNCHER, SUPPORT_WEAR_COMPANION and
         SUPPORT_NETWORK_MONITOR) must name a gate too: a narrowed reach is caused by something
         whichever flag it is, and any of the sharing flags satisfies validate.ps1 because their
         rows are identical. The author names the one the capability lives behind; when none
         does, the set is wrong. Existing offenders are the set in
         scripts/quality/allfeatures-ungated-shared-row-baseline.txt, kept apart from check 7's so
         each debt shrinks and reports on its own.

    Default mode is an audit: it reports and exits 0, and its last line reads ADVISORY, never PASS,
    when any check failed (S5212). With -Gate it fails closed (exit 1)
    on a validation error, an unexplained record-count drop, an unknown area, a
    subject record whose reach is neither its flag's row nor the full dimension,
    a baseline record that lost its gate, or a new ungated record on a flag's row.

    Exit codes (S1070):
      0 - clean, or audit mode (findings end ADVISORY).
      1 - substantive failure: validation error, record-count regression, a record
          carrying an area outside the schema's enum, a subject record declaring
          a reach the build system does not produce, a record that lost the gate
          the baseline recorded for it, or a wear record whose store-boundary
          isolation is not declared in the ledger, or an ungated record that sits on
          a flag's row and is not in the ungated-single-flag or shared-row baseline.
      2 - the gate itself cannot run (inventory, validate.ps1, the schema's area
          enum, the subject map, the wear boundary map, the wear store-boundary
          policy, the ungated-single-flag or shared-row baseline or the flavor matrix
          missing or malformed, or validate.ps1 itself answering 2).
          Distinct from 1 on purpose: "the gate is broken" is not "the code is
          bad" - and an unreadable input must not read as a pass, which is the one
          way this check could silently switch itself off. Also: -UpdateBaseline would
          lower the floor, drop a gate row or add an ungated row to either debt baseline
          without -Reason (nothing is written).
      4 - Code.Scripts is held by another session, so no baseline was written. The queue
          place is held - wait for the turn in the background and rerun (S2635).

.PARAMETER Gate
    Fail-closed: exit 1 on validation failure, record-count regression, an unknown
    area, a bad subject reach, a lost record gate, an undeclared wear store
    boundary, or a new ungated record on a flag's row.

.PARAMETER Quiet
    Print only the expected/actual summary line.

.PARAMETER UpdateBaseline
    Rewrite the four baselines - the record count, the id/gate pairs, the ungated
    single-flag ids and the ungated shared-row ids - then exit 0. Raising the floor, adding
    gate rows and shrinking an ungated set need nothing; lowering the floor, dropping a gate
    row or adding an ungated id needs -Reason, and every added or dropped row is printed
    (S3460).

.PARAMETER Reason
    Why -UpdateBaseline may lower the floor, drop a gate row or accept a new ungated id.
    Recorded as a header line of the gate baseline and of both ungated ones.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-allfeatures-sync.ps1
    pwsh -NoProfile -File scripts/quality/assert-allfeatures-sync.ps1 -Gate
    pwsh -NoProfile -File scripts/quality/assert-allfeatures-sync.ps1 -UpdateBaseline
#>
[CmdletBinding()]
param(
    [switch]$Gate,
    [switch]$Quiet,
    [switch]$UpdateBaseline,
    [string]$Reason
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'lib/baseline-set-writer.ps1')

$repoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
. (Join-Path $PSScriptRoot '../utils/code-lock-scope.ps1')
. (Join-Path $PSScriptRoot 'lib/flavor-matrix.ps1')
. (Join-Path $PSScriptRoot 'lib/allfeatures-ungated-reach.ps1')

$dataFile = Join-Path $repoRoot 'docs/ALL_FEATURES.jsonl'
$validate = Join-Path $repoRoot 'scripts/all_features/validate.ps1'
$schemaFile = Join-Path $repoRoot 'docs/ALL_FEATURES.schema.json'
$baselineFile = Join-Path $PSScriptRoot 'allfeatures-sync-baseline.txt'
$gateBaselineFile = Join-Path $PSScriptRoot 'allfeatures-gate-baseline.txt'
$ungatedBaselineFile = Join-Path $PSScriptRoot 'allfeatures-ungated-single-flag-baseline.txt'
$subjectMapFile = Join-Path $PSScriptRoot 'allfeatures-subject-reach.json'
$wearBoundaryMapFile = Join-Path $PSScriptRoot 'allfeatures-wear-boundary-map.json'
$wearPolicyFile = Join-Path $repoRoot 'wear/config/store-boundary-policy.json'
$ungatedBaselineHeader = '# S2937: ids of ungated ledger records whose flavors set equals the row of exactly one flag. Debt set, shrink-only: an id leaves as its record gains a gate (-FeatGate / patch.ps1 -Gate). Writer: assert-allfeatures-sync.ps1 -UpdateBaseline.'
$sharedBaselineFile = Join-Path $PSScriptRoot 'allfeatures-ungated-shared-row-baseline.txt'
$sharedBaselineHeader = '# S4633: ids of ungated ledger records whose flavors set equals a row several flags share. Debt set, shrink-only: an id leaves as its record gains a gate (-FeatGate / patch.ps1 -Gate) or its set is corrected. Writer: assert-allfeatures-sync.ps1 -UpdateBaseline.'

# S3209. One reader for both callers - -UpdateBaseline writes from it and check 5 judges against
# it - so the baseline can never be written by a rule the check does not apply. A malformed line is
# check 1's finding and is skipped here rather than reported twice.
function Get-RecordGateMap {
    param([Parameter(Mandatory)][string]$Path)
    $map = [ordered]@{}
    foreach ($l in (Get-FmsFileDoContent -LiteralPath $Path -Encoding UTF8)) {
        if ($l.Trim().Length -eq 0) { continue }
        $o = $null
        try { $o = $l | ConvertFrom-Json -ErrorAction Stop } catch { continue }
        $id = "$($o.id)"
        if (-not $id) { continue }
        $g = ''
        if ($o.PSObject.Properties.Name -contains 'gate') { $g = "$($o.gate)".Trim() }
        $map[$id] = $g
    }
    return $map
}

# S2937. One read of the ledger as objects for both the baseline writer and check 7, for the reason
# Get-RecordGateMap exists: the two must judge the same records. A malformed line is check 1's.
function Read-LedgerRecord {
    param([Parameter(Mandatory)][string]$Path)
    $records = [System.Collections.Generic.List[object]]::new()
    foreach ($l in (Get-FmsFileDoContent -LiteralPath $Path -Encoding UTF8)) {
        if ($l.Trim().Length -eq 0) { continue }
        try { $records.Add(($l | ConvertFrom-Json -ErrorAction Stop)) } catch { continue }
    }
    return $records.ToArray()
}

if (-not (Test-FmsFileDoPath $dataFile)) { Write-Error "ALL_FEATURES.jsonl not found at $dataFile" -ErrorAction Continue; Write-Host 'assert-allfeatures-sync: COULD NOT VERIFY (ALL_FEATURES.jsonl not found)'; exit 2 }
if (-not (Test-FmsFileDoPath $validate)) { Write-Error "validate.ps1 not found at $validate" -ErrorAction Continue; Write-Host 'assert-allfeatures-sync: COULD NOT VERIFY (validate.ps1 not found)'; exit 2 }
if (-not (Test-FmsFileDoPath $schemaFile)) { Write-Error "ALL_FEATURES.schema.json not found at $schemaFile" -ErrorAction Continue; Write-Host 'assert-allfeatures-sync: COULD NOT VERIFY (ALL_FEATURES.schema.json not found)'; exit 2 }
if (-not (Test-FmsFileDoPath $subjectMapFile)) { Write-Error "allfeatures-subject-reach.json not found at $subjectMapFile" -ErrorAction Continue; Write-Host 'assert-allfeatures-sync: COULD NOT VERIFY (allfeatures-subject-reach.json not found)'; exit 2 }

# Current public record count (non-blank lines)
$count = @(Get-FmsFileDoContent -LiteralPath $dataFile | Where-Object { $_.Trim().Length -gt 0 }).Count

if ($UpdateBaseline) {
    # S3209: both baselines move under ONE lock acquisition. Written separately they could disagree -
    # a count taken from one read of the ledger and a gate map from another - and the gate ratchet
    # would then be armed against a ledger state that never existed.
    $gateRows = @()
    foreach ($kv in (Get-RecordGateMap -Path $dataFile).GetEnumerator()) {
        if ($kv.Value) { $gateRows += "$($kv.Key) $($kv.Value)" }
    }
    $gateRows = @($gateRows | Sort-Object)
    # S3460: both files guard against LOSS, so the harmful direction is the reverse of a debt set -
    # a lower floor and a dropped gate row need -Reason; a higher floor and a new gate row do not.
    $previousCount = 0
    if (Test-FmsFileDoPath -LiteralPath $baselineFile) {
        $rawPrevious = (Get-FmsFileDoContent -LiteralPath $baselineFile -Raw).Trim()
        if ($rawPrevious -match '^\d+$') { $previousCount = [int]$rawPrevious }
    }
    $previousRows = @()
    if (Test-FmsFileDoPath -LiteralPath $gateBaselineFile) {
        $previousRows = @(Get-FmsFileDoContent -LiteralPath $gateBaselineFile -Encoding UTF8 | ForEach-Object { $_.Trim() } |
            Where-Object { $_ -and -not $_.StartsWith('#') } | ForEach-Object { ($_ -split '\s+', 2) -join ' ' })
    }
    # S2937: the ungated set is a DEBT set, the opposite of the gate rows - adding an id is the harmful
    # direction and needs -Reason, shrinking it as records gain their gate needs nothing.
    $baselineMatrix = Get-FlavorMatrixTable
    if ($baselineMatrix.Flags.Count -eq 0) {
        Write-Error "docs/FLAVOR_MATRIX.md could not be read ($($baselineMatrix.Path)) - the ungated single-flag baseline cannot be derived. Regenerate it with scripts/docs/generate-flavor-matrix.ps1." -ErrorAction Continue
        Write-Host 'assert-allfeatures-sync: COULD NOT VERIFY (docs/FLAVOR_MATRIX.md could not be read)'
        exit 2
    }
    $ledgerRecords = @(Read-LedgerRecord -Path $dataFile)
    $baselineFullSig = Get-FlavorSetSignature -Flavors $baselineMatrix.Flavors
    $ungatedIds = @(Get-UngatedSingleFlagRecord -Records $ledgerRecords -FlagRows $baselineMatrix.Flags `
            -FullSignature $baselineFullSig | ForEach-Object { $_.Id } | Sort-Object -Unique)
    $sharedIds = @(Get-UngatedSharedRowRecord -Records $ledgerRecords -FlagRows $baselineMatrix.Flags `
            -FullSignature $baselineFullSig | ForEach-Object { $_.Id } | Sort-Object -Unique)
    $previousUngated = @()
    if (Test-FmsFileDoPath -LiteralPath $ungatedBaselineFile) { $previousUngated = @(Read-UngatedReachBaseline -Path $ungatedBaselineFile) }
    $previousShared = @()
    if (Test-FmsFileDoPath -LiteralPath $sharedBaselineFile) { $previousShared = @(Read-UngatedReachBaseline -Path $sharedBaselineFile) }
    $floorAllowed = Test-BaselineFloorWrite -Gate 'assert-allfeatures-sync' -Previous $previousCount -Current $count -Reason $Reason
    $rowsAllowed = Test-BaselineWrite -Gate 'assert-allfeatures-sync' -Previous $previousRows -Current $gateRows `
        -Reason $Reason -Guard Removals
    $ungatedAllowed = Test-BaselineWrite -Gate 'assert-allfeatures-sync' -Previous $previousUngated -Current $ungatedIds `
        -Reason $Reason -Guard Additions
    $sharedAllowed = Test-BaselineWrite -Gate 'assert-allfeatures-sync' -Previous $previousShared -Current $sharedIds `
        -Reason $Reason -Guard Additions
    if (-not ($floorAllowed -and $rowsAllowed -and $ungatedAllowed -and $sharedAllowed)) { Write-Host 'assert-allfeatures-sync: COULD NOT VERIFY (the baseline write was refused)'; exit 2 }
    $scope = $null
    try {
        $scope = Enter-CodeLockOrExit -Path $baselineFile -Reason 'assert-allfeatures-sync.ps1 -UpdateBaseline'
        Set-FmsFileDoContent -LiteralPath $baselineFile -Value "$count" -Encoding utf8 -NoNewline
        Set-FmsFileDoContent -LiteralPath $gateBaselineFile -Value (@(Get-BaselineReasonLine -Reason $Reason) + $gateRows) -Encoding utf8
        Set-FmsFileDoContent -LiteralPath $ungatedBaselineFile -Value (@($ungatedBaselineHeader) + @(Get-BaselineReasonLine -Reason $Reason) + $ungatedIds) -Encoding utf8
        Set-FmsFileDoContent -LiteralPath $sharedBaselineFile -Value (@($sharedBaselineHeader) + @(Get-BaselineReasonLine -Reason $Reason) + $sharedIds) -Encoding utf8
    }
    finally { Exit-CodeLockScope -Scope $scope }
    Write-Host "assert-allfeatures-sync: baselines updated -> count $count, gated records $($gateRows.Count), ungated single-flag records $($ungatedIds.Count), ungated shared-row records $($sharedIds.Count)"
    Write-Host 'assert-allfeatures-sync: PASS (baselines updated)'
    exit 0
}

# 1. Inventory validation (schema rules and the S1934 ratchet, both inside validate.ps1)
$pwshExe = if (Test-FmsFileDoPath "$env:ProgramFiles\PowerShell\7\pwsh.exe") { "$env:ProgramFiles\PowerShell\7\pwsh.exe" } else { 'pwsh' }
# S5212: no -Gate here - under it validate.ps1 refuses a schema error without naming it.
$validateOutput = @(& $pwshExe -NoProfile -File $validate 2>&1)
$validateExit = $LASTEXITCODE
if ($validateExit -ne 0) { foreach ($line in $validateOutput) { Write-Host "$line" } }
if ($validateExit -eq 2) { Write-Host 'assert-allfeatures-sync: COULD NOT VERIFY (validate.ps1 could not run)'; exit 2 }
$validationOk = ($validateExit -eq 0)

# 2. Ratchet
$baseline = 0
if (Test-FmsFileDoPath $baselineFile) {
    $raw = (Get-FmsFileDoContent -LiteralPath $baselineFile -Raw).Trim()
    if ($raw -match '^\d+$') { $baseline = [int]$raw }
}
$regressed = ($count -lt $baseline)

# 3. Area vocabulary (S2842). The schema's enum is the only dictionary; nothing here
# restates it, so widening the list stays a one-line edit in one file (S1392).
$schema = $null
try { $schema = Get-FmsFileDoContent -LiteralPath $schemaFile -Raw -Encoding UTF8 | ConvertFrom-Json }
catch { Write-Error "ALL_FEATURES.schema.json is not valid JSON: $($_.Exception.Message)" -ErrorAction Continue; Write-Host 'assert-allfeatures-sync: COULD NOT VERIFY (ALL_FEATURES.schema.json is not valid JSON)'; exit 2 }
$allowedAreas = @()
if ($schema.PSObject.Properties.Name -contains 'properties' -and
    $schema.properties.PSObject.Properties.Name -contains 'area' -and
    $schema.properties.area.PSObject.Properties.Name -contains 'enum') {
    $allowedAreas = @($schema.properties.area.enum | ForEach-Object { [string]$_ })
}
if ($allowedAreas.Count -eq 0) {
    Write-Error "docs/ALL_FEATURES.schema.json declares no 'area' enum - the vocabulary check cannot run." -ErrorAction Continue
    Write-Host 'assert-allfeatures-sync: COULD NOT VERIFY (the schema declares no area enum)'
    exit 2
}

# 4. Subject reach (S2933). The map declares which flag dictates a subject's reach; the matrix
# supplies that flag's row and the full dimension. Both are read once, before the record walk.
$subjects = @()
try { $subjectMap = Get-FmsFileDoContent -LiteralPath $subjectMapFile -Raw -Encoding UTF8 | ConvertFrom-Json }
catch { Write-Error "allfeatures-subject-reach.json is not valid JSON: $($_.Exception.Message)" -ErrorAction Continue; Write-Host 'assert-allfeatures-sync: COULD NOT VERIFY (allfeatures-subject-reach.json is not valid JSON)'; exit 2 }
if ($subjectMap.PSObject.Properties.Name -contains 'subjects') { $subjects = @($subjectMap.subjects) }

$matrix = Get-FlavorMatrixTable
if ($subjects.Count -gt 0 -and $matrix.Flags.Count -eq 0) {
    # Only when a subject is actually declared: a repository with an empty map has no reach rule to
    # run and must not be failed for a grid it never consults.
    Write-Error "docs/FLAVOR_MATRIX.md could not be read ($($matrix.Path)) - the subject-reach check cannot run. Regenerate it with scripts/docs/generate-flavor-matrix.ps1." -ErrorAction Continue
    Write-Host 'assert-allfeatures-sync: COULD NOT VERIFY (docs/FLAVOR_MATRIX.md could not be read)'
    exit 2
}
$fullDimensionSig = Get-FlavorSetSignature -Flavors $matrix.Flavors
foreach ($s in $subjects) {
    $flag = [string]$s.gate
    if (-not $matrix.Flags.ContainsKey($flag)) {
        # A subject pointing at a flag the matrix does not carry checks nothing while looking like
        # it does - the same silent switch-off an unknown `gate` value is rejected for in validate.ps1.
        Write-Error "allfeatures-subject-reach.json: subject '$($s.name)' names gate '$flag', which is not a flag in docs/FLAVOR_MATRIX.md." -ErrorAction Continue
        Write-Host 'assert-allfeatures-sync: COULD NOT VERIFY (a subject names a gate that is not in the flavor matrix)'
        exit 2
    }
}

$badAreas = [System.Collections.Generic.List[string]]::new()
$badReach = [System.Collections.Generic.List[string]]::new()
$lineNo = 0
foreach ($line in (Get-FmsFileDoContent -LiteralPath $dataFile -Encoding UTF8)) {
    $lineNo++
    if ($line.Trim().Length -eq 0) { continue }
    # A malformed line is check 1's finding, not this one's - reporting it twice would
    # make one defect look like two.
    $obj = $null
    try { $obj = $line | ConvertFrom-Json -ErrorAction Stop } catch { continue }
    $area = [string]$obj.area
    if (-not ($allowedAreas -ccontains $area)) {
        $badAreas.Add("L${lineNo}: area '$area' (id '$($obj.id)')")
    }

    # A record naming its own gate is validate.ps1's to judge: that script compares the set against
    # the named row, which is a stronger claim than this check makes. It is also the in-band exit for
    # a subject record that genuinely lives behind some other flag.
    if ($obj.PSObject.Properties.Name -contains 'gate' -and -not [string]::IsNullOrWhiteSpace("$($obj.gate)")) { continue }
    if (-not ($obj.PSObject.Properties.Name -contains 'flavors')) { continue }

    $recordSig = Get-FlavorSetSignature -Flavors @($obj.flavors)
    foreach ($s in $subjects) {
        $matched = (@($s.areas) -ccontains $area) -or ("$($obj.id)" -match [string]$s.idPattern)
        if (-not $matched) { continue }
        $rowSig = Get-FlavorSetSignature -Flavors $matrix.Flags[[string]$s.gate]
        if ($recordSig -eq $rowSig -or $recordSig -eq $fullDimensionSig) { break }
        $badReach.Add("L${lineNo}: $($obj.id) declares [$recordSig] - $($s.name) reaches [$rowSig] ($($s.gate)), or [$fullDimensionSig] when nothing narrows it")
        break
    }
}
$areasOk = ($badAreas.Count -eq 0)
$reachOk = ($badReach.Count -eq 0)

# 5. Gate retention (S3209). The ledger's own writer cannot tell "say nothing about the gate" from
# "remove the gate" - add.ps1 upserts the whole record - so the only place the distinction survives
# is a baseline written when the field was still there.
$lostGates = [System.Collections.Generic.List[string]]::new()
$gateBaselineRows = 0
if (Test-FmsFileDoPath -LiteralPath $gateBaselineFile) {
    $currentGates = Get-RecordGateMap -Path $dataFile
    foreach ($row in (Get-FmsFileDoContent -LiteralPath $gateBaselineFile -Encoding UTF8)) {
        $trimmed = $row.Trim()
        if ($trimmed.Length -eq 0 -or $trimmed.StartsWith('#')) { continue }
        $parts = @($trimmed -split '\s+', 2)
        if ($parts.Count -ne 2) {
            Write-Error "allfeatures-gate-baseline.txt: '$trimmed' is not a '<id> <gate>' pair." -ErrorAction Continue
            Write-Host 'assert-allfeatures-sync: COULD NOT VERIFY (a gate baseline row is not an id-gate pair)'
            exit 2
        }
        $gateBaselineRows++
        $bId = $parts[0]; $bGate = $parts[1].Trim()
        if (-not $currentGates.Contains($bId)) {
            $lostGates.Add("$bId - the record is gone from the ledger (it carried $bGate)")
            continue
        }
        $now = [string]$currentGates[$bId]
        if ($now -cne $bGate) {
            $nowText = if ($now) { "carries $now" } else { 'carries no gate' }
            $lostGates.Add("$bId - baseline $bGate, ledger $nowText")
        }
    }
}
$gatesOk = ($lostGates.Count -eq 0)

# 6. Wear store boundary (S3264). Two halves, and they fail for opposite reasons: a mapped record
# that does not declare its isolation is a ledger overclaim, a mapped category the policy no longer
# excludes is a boundary that MOVED and left the ledger behind.
$badBoundary = [System.Collections.Generic.List[string]]::new()
$boundaryIdCount = 0
if (-not (Test-FmsFileDoPath -LiteralPath $wearBoundaryMapFile)) {
    Write-Error "allfeatures-wear-boundary-map.json not found at $wearBoundaryMapFile" -ErrorAction Continue; Write-Host 'assert-allfeatures-sync: COULD NOT VERIFY (allfeatures-wear-boundary-map.json not found)'; exit 2
}
if (-not (Test-FmsFileDoPath -LiteralPath $wearPolicyFile)) {
    Write-Error "wear/config/store-boundary-policy.json not found at $wearPolicyFile - the wear boundary check cannot run." -ErrorAction Continue; Write-Host 'assert-allfeatures-sync: COULD NOT VERIFY (store-boundary-policy.json not found)'; exit 2
}
try { $wearMap = Get-FmsFileDoContent -LiteralPath $wearBoundaryMapFile -Raw -Encoding UTF8 | ConvertFrom-Json }
catch { Write-Error "allfeatures-wear-boundary-map.json is not valid JSON: $($_.Exception.Message)" -ErrorAction Continue; Write-Host 'assert-allfeatures-sync: COULD NOT VERIFY (allfeatures-wear-boundary-map.json is not valid JSON)'; exit 2 }
try { $wearPolicy = Get-FmsFileDoContent -LiteralPath $wearPolicyFile -Raw -Encoding UTF8 | ConvertFrom-Json }
catch { Write-Error "wear/config/store-boundary-policy.json is not valid JSON: $($_.Exception.Message)" -ErrorAction Continue; Write-Host 'assert-allfeatures-sync: COULD NOT VERIFY (store-boundary-policy.json is not valid JSON)'; exit 2 }

$expectedWear = @($wearMap.wearFlavors | ForEach-Object { [string]$_ })
if ($expectedWear.Count -eq 0) {
    Write-Error "allfeatures-wear-boundary-map.json declares no 'wearFlavors' value - there is no requirement to check." -ErrorAction Continue; Write-Host 'assert-allfeatures-sync: COULD NOT VERIFY (the wear boundary map declares no wearFlavors value)'; exit 2
}
$policyCategories = @($wearPolicy.noLegalOnly | ForEach-Object { [string]$_.category })
if ($policyCategories.Count -eq 0) {
    Write-Error "wear/config/store-boundary-policy.json declares no noLegalOnly categories - the wear boundary check cannot run." -ErrorAction Continue; Write-Host 'assert-allfeatures-sync: COULD NOT VERIFY (the wear store-boundary policy declares no noLegalOnly category)'; exit 2
}

# One read of the ledger for the axis, for the same reason Get-RecordGateMap exists: the record walk
# above answers about lines, this answers about ids.
$ledgerWear = [ordered]@{}
foreach ($l in (Get-FmsFileDoContent -LiteralPath $dataFile -Encoding UTF8)) {
    if ($l.Trim().Length -eq 0) { continue }
    $o = $null
    try { $o = $l | ConvertFrom-Json -ErrorAction Stop } catch { continue }
    $wfDeclared = if ($o.PSObject.Properties.Name -contains 'wearFlavors') { @($o.wearFlavors | ForEach-Object { [string]$_ }) } else { @() }
    $ledgerWear["$($o.id)"] = $wfDeclared
}

foreach ($entry in @($wearMap.noLegalOnly)) {
    $cat = [string]$entry.category
    if ($policyCategories -cnotcontains $cat) {
        $badBoundary.Add("category '$cat' is no longer noLegal-only in the policy - re-read its $(@($entry.ids).Count) record(s) before keeping them narrow")
        continue
    }
    foreach ($id in @($entry.ids)) {
        $boundaryIdCount++
        if (-not $ledgerWear.Contains([string]$id)) {
            $badBoundary.Add("$id - mapped to '$cat' but absent from the ledger")
            continue
        }
        $have = @($ledgerWear[[string]$id])
        if (-not (Compare-Object -ReferenceObject @($expectedWear | Sort-Object) -DifferenceObject @($have | Sort-Object) -SyncWindow 0)) { continue }
        $haveText = if ($have.Count -eq 0) { 'no wearFlavors (the assertion "every watch build")' } else { "[$($have -join ',')]" }
        $badBoundary.Add("$id - '$cat' is noLegal-only, so the record must declare [$($expectedWear -join ',')]; it declares $haveText")
    }
}
$boundaryOk = ($badBoundary.Count -eq 0)

# 7. Ungated single-flag reach (S2937). The baseline is the debt the rule found when it was armed; an
# id outside it is a record written after the channel (-FeatGate) existed, so it has no excuse.
if (-not (Test-FmsFileDoPath -LiteralPath $ungatedBaselineFile)) {
    Write-Error "allfeatures-ungated-single-flag-baseline.txt not found at $ungatedBaselineFile" -ErrorAction Continue; Write-Host 'assert-allfeatures-sync: COULD NOT VERIFY (allfeatures-ungated-single-flag-baseline.txt not found)'; exit 2
}
if ($matrix.Flags.Count -eq 0) {
    Write-Error "docs/FLAVOR_MATRIX.md could not be read ($($matrix.Path)) - the ungated single-flag check cannot run. Regenerate it with scripts/docs/generate-flavor-matrix.ps1." -ErrorAction Continue
    Write-Host 'assert-allfeatures-sync: COULD NOT VERIFY (docs/FLAVOR_MATRIX.md could not be read)'
    exit 2
}
$ungatedExcused = [System.Collections.Generic.HashSet[string]]::new([string[]]@(Read-UngatedReachBaseline -Path $ungatedBaselineFile), [System.StringComparer]::Ordinal)
$ungatedFound = @(Get-UngatedSingleFlagRecord -Records @(Read-LedgerRecord -Path $dataFile) -FlagRows $matrix.Flags -FullSignature $fullDimensionSig)
$newUngated = [System.Collections.Generic.List[string]]::new()
$ungatedStillOffending = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::Ordinal)
foreach ($u in $ungatedFound) {
    [void]$ungatedStillOffending.Add($u.Id)
    if (-not $ungatedExcused.Contains($u.Id)) { $newUngated.Add("$($u.Id) [$($u.Signature)] - the row of $($u.Flag)") }
}
$staleUngated = @($ungatedExcused | Where-Object { -not $ungatedStillOffending.Contains($_) } | Sort-Object)
$ungatedOk = ($newUngated.Count -eq 0)

# 8. Ungated shared-row reach (S4633). Same shape as check 7, its own debt set.
if (-not (Test-FmsFileDoPath -LiteralPath $sharedBaselineFile)) {
    Write-Error "allfeatures-ungated-shared-row-baseline.txt not found at $sharedBaselineFile" -ErrorAction Continue; Write-Host 'assert-allfeatures-sync: COULD NOT VERIFY (allfeatures-ungated-shared-row-baseline.txt not found)'; exit 2
}
$sharedExcused = [System.Collections.Generic.HashSet[string]]::new([string[]]@(Read-UngatedReachBaseline -Path $sharedBaselineFile), [System.StringComparer]::Ordinal)
$sharedFound = @(Get-UngatedSharedRowRecord -Records @(Read-LedgerRecord -Path $dataFile) -FlagRows $matrix.Flags -FullSignature $fullDimensionSig)
$newShared = [System.Collections.Generic.List[string]]::new()
$sharedStillOffending = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::Ordinal)
foreach ($u in $sharedFound) {
    [void]$sharedStillOffending.Add($u.Id)
    if (-not $sharedExcused.Contains($u.Id)) { $newShared.Add("$($u.Id) [$($u.Signature)] - the row of $($u.Flags -join ', ')") }
}
$staleShared = @($sharedExcused | Where-Object { -not $sharedStillOffending.Contains($_) } | Sort-Object)
$sharedOk = ($newShared.Count -eq 0)

if (-not $Quiet) {
    if (-not $validationOk) { Write-Host "  ALL_FEATURES inventory validation FAILED - a schema rule or the ungated-flavors ratchet (validate.ps1 output above)" -ForegroundColor Red }
    if ($regressed) { Write-Host "  ALL_FEATURES record count dropped: baseline $baseline -> current $count (run -UpdateBaseline if intentional)" -ForegroundColor Red }
}
if (-not $areasOk) {
    Write-Host "  ALL_FEATURES area outside the closed vocabulary ($($badAreas.Count) record(s)):" -ForegroundColor Red
    foreach ($b in $badAreas) { Write-Host "    $b" -ForegroundColor Red }
    Write-Host "  Use an existing area (scripts\all_features\add.ps1 -ListAreas), or add the new one to 'area.enum' in docs/ALL_FEATURES.schema.json." -ForegroundColor Yellow
}
if (-not $reachOk) {
    Write-Host "  ALL_FEATURES record claims a reach its subject does not produce ($($badReach.Count) record(s)):" -ForegroundColor Red
    foreach ($b in $badReach) { Write-Host "    $b" -ForegroundColor Red }
    Write-Host "  Correct the set with scripts\all_features\patch.ps1 -SetFlavors, or name the flag the capability really lives behind with -Gate (scripts\all_features\README.md, 'The three legal shapes')." -ForegroundColor Yellow
}

if (-not $gatesOk) {
    Write-Host "  ALL_FEATURES record lost the gate the baseline recorded for it ($($lostGates.Count) record(s)):" -ForegroundColor Red
    foreach ($b in $lostGates) { Write-Host "    $b" -ForegroundColor Red }
    Write-Host "  The closure path strips it (S3209): restore with scripts\all_features\patch.ps1 -Id <id> -Gate <flag>." -ForegroundColor Yellow
    Write-Host "  Re-gated or removed the record on purpose? Re-run this script with -UpdateBaseline." -ForegroundColor Yellow
}

if (-not $boundaryOk) {
    Write-Host "  ALL_FEATURES record contradicts the wear store boundary ($($badBoundary.Count) finding(s)):" -ForegroundColor Red
    foreach ($b in $badBoundary) { Write-Host "    $b" -ForegroundColor Red }
    Write-Host "  Declare the isolation: scripts\all_features\set-wear-flavors.ps1 -Ids <id> -WearFlavors noLegal." -ForegroundColor Yellow
    Write-Host "  A capability that came BACK to the store watch artifact leaves scripts\quality\allfeatures-wear-boundary-map.json instead." -ForegroundColor Yellow
}

if (-not $ungatedOk) {
    Write-Host "  ALL_FEATURES record sits on one flag's row without naming it ($($newUngated.Count) record(s)):" -ForegroundColor Red
    foreach ($b in $newUngated) { Write-Host "    $b" -ForegroundColor Red }
    Write-Host "  Name the flag the capability lives behind: close-and-log.ps1 -FeatGate <FLAG> (or scripts\all_features\patch.ps1 -Id <id> -Gate <FLAG> after the fact)." -ForegroundColor Yellow
    Write-Host "  If no single flag dictates the reach, the set is wrong rather than the gate: scripts\all_features\patch.ps1 -Id <id> -SetFlavors, or a NAME+NAME conjunction that produces the same set." -ForegroundColor Yellow
}
if ($staleUngated.Count -gt 0 -and -not $Quiet) {
    Write-Host "  ALL_FEATURES ungated single-flag baseline holds $($staleUngated.Count) id(s) that no longer offend (gated, retyped or removed) - shrink it with -UpdateBaseline." -ForegroundColor Yellow
}
if (-not $sharedOk) {
    Write-Host "  ALL_FEATURES record sits on a row several flags share without naming a gate ($($newShared.Count) record(s)):" -ForegroundColor Red
    foreach ($b in $newShared) { Write-Host "    $b" -ForegroundColor Red }
    Write-Host "  Name the one the capability lives behind - any of them satisfies validate.ps1: close-and-log.ps1 -FeatGate <FLAG> (or scripts\all_features\patch.ps1 -Id <id> -Gate <FLAG> after the fact)." -ForegroundColor Yellow
    Write-Host "  If none of them dictates the reach, the set is wrong rather than the gate: scripts\all_features\patch.ps1 -Id <id> -SetFlavors." -ForegroundColor Yellow
}
if ($staleShared.Count -gt 0 -and -not $Quiet) {
    Write-Host "  ALL_FEATURES ungated shared-row baseline holds $($staleShared.Count) id(s) that no longer offend (gated, retyped or removed) - shrink it with -UpdateBaseline." -ForegroundColor Yellow
}

Write-Host ("assert-allfeatures-sync: expected: validation ok, count >= {0}, every area in the {1}-value vocabulary, every subject record at its flag's reach, all {2} baseline gates retained, all {3} wear boundary records isolated, no ungated record on one flag's row outside the {10}-id baseline, no ungated record on a shared row outside the {12}-id baseline | actual: validation {4}, count {5}, areas {6}, reach {7}, gates {8}, wear boundary {9}, ungated single-flag {11}, ungated shared-row {13}" -f `
    $baseline, $allowedAreas.Count, $gateBaselineRows, $boundaryIdCount, $(if ($validationOk) { 'ok' } else { 'FAIL' }), $count, `
    $(if ($areasOk) { 'ok' } else { "FAIL ($($badAreas.Count))" }), `
    $(if ($reachOk) { 'ok' } else { "FAIL ($($badReach.Count))" }), `
    $(if ($gatesOk) { 'ok' } else { "FAIL ($($lostGates.Count))" }), `
    $(if ($boundaryOk) { 'ok' } else { "FAIL ($($badBoundary.Count))" }), `
    $ungatedExcused.Count, `
    $(if ($ungatedOk) { 'ok' } else { "FAIL ($($newUngated.Count))" }), `
    $sharedExcused.Count, `
    $(if ($sharedOk) { 'ok' } else { "FAIL ($($newShared.Count))" }))

# One list for both modes, so the last line cannot disagree with the checks printed above it (S5212).
$failed = @()
if (-not $validationOk) { $failed += 'inventory validation' }
if ($regressed) { $failed += "record count ($count below baseline $baseline)" }
if (-not $areasOk) { $failed += "area vocabulary ($($badAreas.Count) record(s))" }
if (-not $reachOk) { $failed += "subject reach ($($badReach.Count) record(s))" }
if (-not $gatesOk) { $failed += "gate retention ($($lostGates.Count) record(s))" }
if (-not $boundaryOk) { $failed += "wear store boundary ($($badBoundary.Count) finding(s))" }
if (-not $ungatedOk) { $failed += "ungated single-flag reach ($($newUngated.Count) record(s))" }
if (-not $sharedOk) { $failed += "ungated shared-row reach ($($newShared.Count) record(s))" }

if ($failed.Count -eq 0) {
    Write-Host 'assert-allfeatures-sync: PASS'
    exit 0
}
if (-not $Gate) {
    Write-Host "assert-allfeatures-sync: ADVISORY ($($failed -join '; ')) - audit mode exits 0; -Gate refuses this."
    exit 0
}
# Named rather than a bare `exit 1`: this script runs as a hooks.postClose step, where the
# caller reports the step as FAILED and the detail above may be many lines up the transcript.
Write-Error "assert-allfeatures-sync: FAIL - $($failed -join '; '). The per-check detail is printed above." -ErrorAction Continue
Write-Host "assert-allfeatures-sync: FAIL ($($failed -join '; '))"
exit 1
