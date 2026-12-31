# Run-Tests.ps1 (S1063) - regression suite for scripts/spec_catalog/close-and-log.ps1.
#
# Guards the invariants that keep a malformed call from half-closing a ticket, or from closing it
# with a false record:
#   * a bad call shape is rejected BEFORE the first mutation (bind time or pre-flight),
#   * a good call still applies every step,
#   * (S1072) a capability record carries what the caller stated - never a derived guess.
#
# Regression origin: passing a multi-element PowerShell array to -DevLogs through `pwsh -File`
# left the extra elements as positional args. They silently bound to -FeatId and only surfaced
# at the all-features step - after the status flip and first dev-log had already been written,
# leaving the ticket closed but the inventory unsynced (observed closing S1062, 2026-07-15).
# The same call shape failed LOUDLY back on S0082 (2026-06-03): the failure mode degraded from
# hard error to silent mis-bind when the -Feat* params were added (2026-06-17), because each
# new optional [string] param opens another positional slot. Hence PositionalBinding = $false
# rather than a point-check on -FeatId: it cannot rot as the param block grows.
#
# What this runner touches (hermetic since FMSAND-6121):
#   * A throwaway sandbox under temp/scratch/S1063-close-and-log-<runId> selected via
#     SZA_PROJECT_ROOT, holding its own .sza-profile.json, docs/ALL_FEATURES.schema.json,
#     docs/FLAVOR_MATRIX.md, PLAN/spec-catalog.jsonl (an Approved record for $SubjectId),
#     dev/CHANGELOG.md and docs/ALL_FEATURES.jsonl. The live journal, changelog and feature
#     inventory are never read or mutated, so an archived live ticket (TASK-FLOW 0.52
#     archive-reason gate) or concurrent sessions cannot affect the verdict.
#   * The harness close-and-log.ps1 and select.ps1 are resolved from the SAME harness root
#     before SZA_PROJECT_ROOT is overridden, and invoked directly rather than through the
#     forwarders (which pin SZA_PROJECT_ROOT back to the repo root, S2520).
#   * -SkipCatalogSync everywhere: no scan/render, nothing under dev/CATALOG is touched.
#
# Usage:  pwsh -NoProfile -File scripts/spec_catalog/close-and-log.tests/Run-Tests.ps1
#         pwsh -NoProfile -File .../Run-Tests.ps1 -SubjectId S0223   # any live catalog id
#
# Exit codes:
#   0   all cases pass.
#   1   at least one case failed.
#   2   could not verify - another instance held the suite lock past its timeout (S3022).

[CmdletBinding()]
param(
    # Any id present in the catalog. Its status is read and echoed straight back, so the choice
    # is inert - it defaults to the ticket that introduced these guarantees.
    [string]$SubjectId = 'S1063'
)

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; function Write-FmsFileDoLines { param([string]$Path,[string[]]$Lines,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllLines($Path,[string[]]@($Lines),$Encoding) } else { [IO.File]::WriteAllLines($Path,[string[]]@($Lines)) } }; function Read-FmsFileDoLines { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllLines($Path,$Encoding) } else { [IO.File]::ReadAllLines($Path) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..' '..' '..')).Path
$pwshExe = if (Test-FmsFileDoPath "$env:ProgramFiles\PowerShell\7\pwsh.exe") {
    "$env:ProgramFiles\PowerShell\7\pwsh.exe"
} else { 'pwsh' }

# Resolve harness scripts before overriding SZA_PROJECT_ROOT (forwarders overwrite it, S2520).
. (Join-Path $repoRoot 'scripts/spec_catalog/_status-sets.ps1')
$facade = Get-SzaHarnessScript 'spec_catalog/close-and-log.ps1'
$selectPs1 = Join-Path (Split-Path $facade -Parent) 'select.ps1'
$runId = [Guid]::NewGuid().ToString().Substring(0,8)
$sandboxRoot = Join-Path $repoRoot "temp/scratch/S1063-close-and-log-$runId"
$changelog = Join-Path $sandboxRoot 'dev/CHANGELOG.md'
$features = Join-Path $sandboxRoot 'docs/ALL_FEATURES.jsonl'
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)

try {
    New-FmsFileDoItem -ItemType Directory -Force -Path (Join-Path $sandboxRoot 'PLAN') | Out-Null
    New-FmsFileDoItem -ItemType Directory -Force -Path (Join-Path $sandboxRoot 'dev') | Out-Null
    New-FmsFileDoItem -ItemType Directory -Force -Path (Join-Path $sandboxRoot 'docs') | Out-Null
    New-FmsFileDoItem -ItemType Directory -Force -Path (Join-Path $sandboxRoot 'temp') | Out-Null
    Copy-Item -LiteralPath (Join-Path $repoRoot '.sza-profile.json') -Destination (Join-Path $sandboxRoot '.sza-profile.json') -Force
    Copy-Item -LiteralPath (Join-Path $repoRoot 'docs/ALL_FEATURES.schema.json') -Destination (Join-Path $sandboxRoot 'docs/ALL_FEATURES.schema.json') -Force
    Copy-Item -LiteralPath (Join-Path $repoRoot 'docs/FLAVOR_MATRIX.md') -Destination (Join-Path $sandboxRoot 'docs/FLAVOR_MATRIX.md') -Force
    [IO.File]::WriteAllText((Join-Path $sandboxRoot 'CLAUDE.md'), "# sandbox`n", $utf8NoBom)
    [IO.File]::WriteAllText((Join-Path $sandboxRoot "PLAN/${SubjectId}_sandbox.md"), "# $SubjectId`n`n**Status:** Approved`n`n## 1. Goal`n`nsandbox`n", $utf8NoBom)
    $seedRecord = [ordered]@{
        id       = $SubjectId
        name     = 'bugfix-close-and-log-funcop-id-mapping'
        status   = 'Approved'
        priority = 50
        tier     = 2
        file     = "PLAN/${SubjectId}_sandbox.md"
        created  = '2026-07-15'
        updated  = '2026-07-15 10:00'
    } | ConvertTo-Json -Compress
    [IO.File]::WriteAllText((Join-Path $sandboxRoot 'PLAN/spec-catalog.jsonl'), "$seedRecord`n", $utf8NoBom)
    [IO.File]::WriteAllText($changelog, "# CHANGELOG`n`n| Timestamp | Branch | File | Target | Description |`n| --- | --- | --- | --- | --- |`n", $utf8NoBom)
    [IO.File]::WriteAllText($features, '', $utf8NoBom)
} catch {
    Write-Error "close-and-log tests: COULD NOT PREPARE SANDBOX - $($_.Exception.Message)" -ErrorAction Continue
    exit 2
}

$prevProjectRoot = $env:SZA_PROJECT_ROOT
$env:SZA_PROJECT_ROOT = $sandboxRoot

# S3022: sandboxed suite writes its own changelog, so no cross-process mutex is needed.

$script:pass = 0
$script:fail = 0

function Assert-That([string]$name, [bool]$ok, [string]$detail) {
    if ($ok) {
        Write-Host "  PASS  $name" -ForegroundColor Green
        $script:pass++
    } else {
        Write-Host "  FAIL  $name -> $detail" -ForegroundColor Red
        $script:fail++
    }
}

function Get-SpecField([string]$field) {
    $json = & $pwshExe -NoProfile -File $selectPs1 -Id $SubjectId -Format json | ConvertFrom-Json
    return $json.$field
}

function Get-SubjectRecordIds {
    if (-not (Test-FmsFileDoPath $features)) { return @() }
    $needle = '"spec":"' + $SubjectId + '"'
    $ids = @()
    foreach ($line in @(Read-FmsFileDoLines ($features))) {
        if ($line.Contains($needle) -and $line -match '"id":"([^"]+)"') { $ids += $Matches[1] }
    }
    return $ids
}

function Get-ProbeLineCount([string]$path) {
    if (Test-FmsFileDoPath $path) { return @(Get-FmsFileDoContent -LiteralPath $path | Where-Object { $_ -match $probeRowPattern }).Count }
    return 0
}

# Echo the ticket's own status back at it: a write that cannot transition anything.
$subjectStatus = Get-SpecField 'status'
if (-not $subjectStatus) {
    if ($null -eq $prevProjectRoot) { Remove-Item Env:SZA_PROJECT_ROOT -ErrorAction SilentlyContinue } else { $env:SZA_PROJECT_ROOT = $prevProjectRoot }
    Remove-Item -LiteralPath $sandboxRoot -Recurse -Force -ErrorAction SilentlyContinue
    Write-Host "Cannot resolve status of $SubjectId" -ForegroundColor Red
    exit 1
}
Write-Host "subject: $SubjectId (status '$subjectStatus', sandboxed via SZA_PROJECT_ROOT)" -ForegroundColor DarkGray

# Everything this run writes carries the probe marker.
$probeTarget = "s1063-tests-$runId"
$probeRowPattern = '\|\s*`' + [regex]::Escape($probeTarget) + '`\s*\|'

# The ids the happy-path cases produce. B and I let close-and-log.ps1 derive one from
# -FeatArea + -FeatName; D states one outright. A change to that derivation fails I2 before
# it could orphan a record here, so this list cannot silently drift out of date.
$probeFeatureIds = @(
    'diagnostics.sandbox-capability-two', # case B, derived from "Sandbox capability two"
    'diagnostics.sandbox_probe',          # case D, passed verbatim as -FeatId
    'diagnostics.stated-name-wins'        # case I, derived from "Stated name wins"
)

function New-DevLogJson([string]$file, [string]$desc) {
    return ([ordered]@{ file = $file; target = $probeTarget; desc = "$desc ($runId)" } | ConvertTo-Json -Compress)
}

function Test-ProbeRecord([string]$recordId) {
    if (-not (Test-FmsFileDoPath $features)) { return $false }
    $needle = '"id":"' + $recordId + '"'
    foreach ($line in (Get-FmsFileDoContent -LiteralPath $features -Encoding UTF8)) {
        if ($line.Contains($needle)) { return $true }
    }
    return $false
}

# One desc per writing case, never shared: add_to_dev_log.ps1 skips a row whose
# file|target|desc signature repeats within the last eight rows (a guard added after S1181),
# so the single entry B, C and J used to share made the guard swallow C's and J's row and
# both cases failed on a zero delta (S1521). A, E and G are rejected before any write, so
# their entries never reach the journal and may reuse $j1/$j2 freely.
$j1 = New-DevLogJson 'PLAN/S1063_bugfix-close-and-log-funcop-id-mapping.md' 'sandbox entry one'
$j2 = New-DevLogJson 'scripts/spec_catalog/close-and-log.ps1' 'sandbox entry two'
$j3 = New-DevLogJson 'PLAN/S1063_bugfix-close-and-log-funcop-id-mapping.md' 'sandbox entry three'
$j4 = New-DevLogJson 'scripts/spec_catalog/close-and-log.ps1' 'sandbox entry four'

try {
    # --- A: the regression itself. Multi-element array via -File must die at bind time. ---
    Write-Host "A: multi-element -DevLogs through -File is rejected at bind time" -ForegroundColor Yellow
    $updBefore = Get-SpecField 'updated'
    $clBefore = Get-ProbeLineCount $changelog
    $outA = & $pwshExe -NoProfile -File $facade -Id $SubjectId -Status $subjectStatus -StatusOnly -SkipCatalogSync `
        -DevLogs $j1 $j2 -FuncOp ADD -FuncDesc "sandbox capability" 2>&1 | Out-String
    $exitA = $LASTEXITCODE
    Assert-That "A1 non-zero exit" ($exitA -ne 0) "exit=$exitA"
    Assert-That "A2 error names the stray positional arg" ($outA -match 'positional parameter cannot be found') "out=$($outA.Trim())"
    Assert-That "A3 status not mutated" ((Get-SpecField 'updated') -eq $updBefore) "updated moved from $updBefore"
    Assert-That "A4 no dev-log written" ((Get-ProbeLineCount $changelog) -eq $clBefore) "changelog grew"

    # --- B: the documented transport form applies every step. ---
    Write-Host "B: single JSON-array string -DevLogs + -FuncOp applies fully" -ForegroundColor Yellow
    $clBefore = Get-ProbeLineCount $changelog
    $outB = & $pwshExe -NoProfile -File $facade -Id $SubjectId -Status $subjectStatus -StatusOnly -SkipCatalogSync `
        -DevLogs "[$j1,$j2]" -FuncOp ADD -FuncDesc "sandbox capability two" `
        -FeatArea "Diagnostics" -FeatName "Sandbox capability two" -FeatFlavors "standard" -FeatGate "edition:standard" 2>&1 | Out-String
    $exitB = $LASTEXITCODE
    Assert-That "B1 exit 0" ($exitB -eq 0) "exit=$exitB out=$($outB.Trim())"
    Assert-That "B2 both dev-logs written" ((Get-ProbeLineCount $changelog) -eq ($clBefore + 2)) "delta=$((Get-ProbeLineCount $changelog) - $clBefore)"
    $recB = @(Get-FmsFileDoContent -LiteralPath $features | Where-Object { $_ -match "`"spec`":`"$SubjectId`"" })
    Assert-That "B3 capability recorded" ($recB.Count -ge 1) "records=$($recB.Count)"

    # --- C: single-element -DevLogs (the shape that always survived -File). ---
    Write-Host "C: single -DevLogs entry still works" -ForegroundColor Yellow
    $clBefore = Get-ProbeLineCount $changelog
    $outC = & $pwshExe -NoProfile -File $facade -Id $SubjectId -Status $subjectStatus -StatusOnly -SkipCatalogSync `
        -DevLogs $j3 2>&1 | Out-String
    $exitC = $LASTEXITCODE
    Assert-That "C1 exit 0" ($exitC -eq 0) "exit=$exitC out=$($outC.Trim())"
    Assert-That "C2 one dev-log written" ((Get-ProbeLineCount $changelog) -eq ($clBefore + 1)) "delta=$((Get-ProbeLineCount $changelog) - $clBefore)"

    # --- D: an explicit well-formed -FeatId still overrides the derived id. ---
    Write-Host "D: valid kebab -FeatId is honoured" -ForegroundColor Yellow
    $outD = & $pwshExe -NoProfile -File $facade -Id $SubjectId -Status $subjectStatus -StatusOnly -SkipCatalogSync `
        -FuncOp FIX -FuncDesc "sandbox explicit id" -FeatId "diagnostics.sandbox_probe" `
        -FeatArea "Diagnostics" -FeatName "Sandbox probe" -FeatFlavors "standard" -FeatGate "edition:standard" 2>&1 | Out-String
    $exitD = $LASTEXITCODE
    Assert-That "D1 exit 0" ($exitD -eq 0) "exit=$exitD out=$($outD.Trim())"
    $recD = @(Get-FmsFileDoContent -LiteralPath $features | Where-Object { $_ -match '"id":"diagnostics\.sandbox_probe"' })
    Assert-That "D2 explicit id used verbatim" ($recD.Count -eq 1) "records=$($recD.Count)"

    # --- E: a malformed -FeatId dies in pre-flight, not three mutations later. ---
    # The message assertion matters since S1072: several pre-flight rules now answer with exit 2, so
    # a bare code check could pass while the -FeatId rule itself is broken.
    Write-Host "E: malformed -FeatId rejected before any mutation" -ForegroundColor Yellow
    $updBefore = Get-SpecField 'updated'
    $clBefore = Get-ProbeLineCount $changelog
    $outE = & $pwshExe -NoProfile -File $facade -Id $SubjectId -Status $subjectStatus -StatusOnly -SkipCatalogSync `
        -DevLogs $j1 -FuncOp ADD -FuncDesc "sandbox bad id" -FeatId $j2 2>&1 | Out-String
    $exitE = $LASTEXITCODE
    Assert-That "E1 exit 2 (bad arguments)" ($exitE -eq 2) "exit=$exitE out=$($outE.Trim())"
    Assert-That "E2 rejected for the -FeatId shape, not another rule" ($outE -match 'Invalid -FeatId') "out=$($outE.Trim())"
    Assert-That "E3 status not mutated" ((Get-SpecField 'updated') -eq $updBefore) "updated moved from $updBefore"
    Assert-That "E4 no dev-log written" ((Get-ProbeLineCount $changelog) -eq $clBefore) "changelog grew"

    # --- F: -FuncOp and -FuncDesc must arrive together or not at all. ---
    Write-Host "F: -FuncOp without -FuncDesc rejected" -ForegroundColor Yellow
    $updBefore = Get-SpecField 'updated'
    $outF = & $pwshExe -NoProfile -File $facade -Id $SubjectId -Status $subjectStatus -StatusOnly -SkipCatalogSync `
        -FuncOp ADD 2>&1 | Out-String
    $exitF = $LASTEXITCODE
    Assert-That "F1 exit 2 (bad arguments)" ($exitF -eq 2) "exit=$exitF out=$($outF.Trim())"
    Assert-That "F2 rejected for the xor rule, not the S1072 Feat* rule" ($outF -match 'must be supplied together') "out=$($outF.Trim())"
    Assert-That "F3 status not mutated" ((Get-SpecField 'updated') -eq $updBefore) "updated moved from $updBefore"

    # --- G: a DevLogs entry missing a field dies in pre-flight too. ---
    Write-Host "G: malformed -DevLogs entry rejected before any mutation" -ForegroundColor Yellow
    $updBefore = Get-SpecField 'updated'
    $outG = & $pwshExe -NoProfile -File $facade -Id $SubjectId -Status $subjectStatus -StatusOnly -SkipCatalogSync `
        -DevLogs '{"file":"x.kt","target":"t"}' 2>&1 | Out-String
    $exitG = $LASTEXITCODE
    Assert-That "G1 exit 2 (bad arguments)" ($exitG -eq 2) "exit=$exitG out=$($outG.Trim())"
    Assert-That "G2 status not mutated" ((Get-SpecField 'updated') -eq $updBefore) "updated moved from $updBefore"

    # --- H (S1072): recording a capability without stating its facts is rejected, one field at a
    # time. Each of the three used to be silently invented ('General' / an 80-char cut of -FuncDesc /
    # 'standard'), producing a valid-looking but false record.
    $featCases = @(
        @{ Label = '-FeatArea'; Args = @('-FeatName', 'Sandbox H', '-FeatFlavors', 'standard') },
        @{ Label = '-FeatName'; Args = @('-FeatArea', 'Spec Tooling', '-FeatFlavors', 'standard') },
        @{ Label = '-FeatFlavors'; Args = @('-FeatArea', 'Spec Tooling', '-FeatName', 'Sandbox H') }
    )
    foreach ($case in $featCases) {
        Write-Host "H: -FuncOp without $($case.Label) rejected before any mutation" -ForegroundColor Yellow
        $updBefore = Get-SpecField 'updated'
        $clBefore = Get-ProbeLineCount $changelog
        $outH = & $pwshExe -NoProfile -File $facade -Id $SubjectId -Status $subjectStatus -StatusOnly -SkipCatalogSync `
            -FuncOp ADD -FuncDesc "sandbox missing $($case.Label)" @($case.Args) 2>&1 | Out-String
        $exitH = $LASTEXITCODE
        Assert-That "H1 $($case.Label): exit 2" ($exitH -eq 2) "exit=$exitH out=$($outH.Trim())"
        Assert-That "H2 $($case.Label): message names the missing field" ($outH -match [regex]::Escape($case.Label)) "out=$($outH.Trim())"
        Assert-That "H3 $($case.Label): status not mutated" ((Get-SpecField 'updated') -eq $updBefore) "updated moved"
        Assert-That "H4 $($case.Label): no dev-log written" ((Get-ProbeLineCount $changelog) -eq $clBefore) "changelog grew"
    }

    # --- I (S1072): a full call records exactly what it was told - no derivation anywhere. ---
    Write-Host "I: stated area/name/flavors land verbatim in the record" -ForegroundColor Yellow
    $longDesc = 'This description is deliberately far longer than eighty characters so that the old ' +
    'Substring(0,80) derivation would visibly slice it mid-word and land in the name field.'
    $outI = & $pwshExe -NoProfile -File $facade -Id $SubjectId -Status $subjectStatus -StatusOnly -SkipCatalogSync `
        -FuncOp ADD -FuncDesc $longDesc `
        -FeatArea "Diagnostics" -FeatName "Stated name wins" -FeatFlavors "standard,legacy,vr" -FeatGate "edition:standard,legacy,vr" 2>&1 | Out-String
    $exitI = $LASTEXITCODE
    Assert-That "I1 exit 0" ($exitI -eq 0) "exit=$exitI out=$($outI.Trim())"
    $recI = @(Get-FmsFileDoContent -LiteralPath $features | Where-Object { $_ -match '"id":"diagnostics\.stated-name-wins"' })
    Assert-That "I2 id derived from area + stated name" ($recI.Count -eq 1) "records=$($recI.Count)"
    if ($recI.Count -eq 1) {
        $objI = $recI[0] | ConvertFrom-Json
        Assert-That "I3 name is verbatim, not a cut of the description" ($objI.name -eq 'Stated name wins') "name=$($objI.name)"
        Assert-That "I4 area is verbatim, not 'General'" ($objI.area -eq 'Diagnostics') "area=$($objI.area)"
        Assert-That "I5 flavors are verbatim, not ['standard']" (($objI.flavors -join ',') -eq 'standard,legacy,vr') "flavors=$($objI.flavors -join ',')"
    }

    # --- J (S1072): the escape hatch still works - a change that ships no capability needs no facts. ---
    Write-Host "J: -SkipFuncLog still closes without any -Feat* field" -ForegroundColor Yellow
    $clBefore = Get-ProbeLineCount $changelog
    $strayBefore = @(Get-SubjectRecordIds | Where-Object { $_ -notin $probeFeatureIds })
    $outJ = & $pwshExe -NoProfile -File $facade -Id $SubjectId -Status $subjectStatus -StatusOnly -SkipCatalogSync `
        -SkipFuncLog -DevLogs $j4 -FuncOp ADD -FuncDesc "sandbox skipped" 2>&1 | Out-String
    $exitJ = $LASTEXITCODE
    Assert-That "J1 exit 0" ($exitJ -eq 0) "exit=$exitJ out=$($outJ.Trim())"
    Assert-That "J2 dev-log still written" ((Get-ProbeLineCount $changelog) -eq ($clBefore + 1)) "delta=$((Get-ProbeLineCount $changelog) - $clBefore)"
    # The record this call would have invented carries the subject's spec id and an id no probe
    # owns - 'general.<cut of the description>' in the shape S1072 removed.
    $strayAfter = @(Get-SubjectRecordIds | Where-Object { $_ -notin $probeFeatureIds })
    $strayNew = @($strayAfter | Where-Object { $_ -notin $strayBefore })
    Assert-That "J3 no capability recorded" ($strayNew.Count -eq 0) "invented record(s): $($strayNew -join ', ')"
}
finally {
    if ($null -eq $prevProjectRoot) { Remove-Item Env:SZA_PROJECT_ROOT -ErrorAction SilentlyContinue }
    else { $env:SZA_PROJECT_ROOT = $prevProjectRoot }
    Remove-Item -LiteralPath $sandboxRoot -Recurse -Force -ErrorAction SilentlyContinue
}

Write-Host ""
if ($script:fail -eq 0) {
    Write-Host "close-and-log tests: $(if ($script:fail -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($script:pass + $script:fail) skipped=0)"
    exit 0
}
Write-Host "close-and-log tests: $(if ($script:fail -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($script:pass + $script:fail) skipped=0)"
exit 1
