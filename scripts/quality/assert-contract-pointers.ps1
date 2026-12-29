<#
.SYNOPSIS
    Contract gate: the contract pointer files, their index, the summary table and the catalog registry
    must name one set of ids and versions.

.DESCRIPTION
    REPO-LAYOUT 0.13 rule 2 places local contract pointers under dev/contracts/<ID>.md (declared via
    paths.contractsDir in .sza-profile.json, with dev/contracts then docs/contracts fallback). The
    repository also keeps <contractsDir>/README.md as the index and docs/CROSS_PROJECT_CONTRACTS.md as
    the one-page summary with the obligation each contract puts on this product - a column the pointer
    files cannot generate. Three lists of the same ids drift apart by hand: on 2026-09-24 the
    LIVE-BROADCAST pointer still read 0.9 while the summary and the catalog registry read 0.11 (S3457).

    In-repo half, always run:
      - every pointer file carries an Id row and a Version row whose versions pair with its ids;
      - the index links every pointer file, and every file it links exists;
      - the summary tables name exactly the pointer ids, each with the pointer's version.
    Catalog half, run when the catalog is reachable: every pointer id has a row in the catalog's
    _meta/REGISTRY.md with the same version.

    The catalog lives OUTSIDE this repository and its location is named in exactly one tracked file,
    CLAUDE.md, so this gate never spells it: it takes -CatalogRoot, falls back to
    $env:FMS_CONTRACTS_ROOT, and answers COULD NOT VERIFY (exit 2) when the in-repo half passed and the
    catalog could not be read - the same shape as assert-stream-asset-revisions.ps1 (CHECK-VERDICT 0.12
    item A.2: a requested comparison that did not run is never an advisory and never a pass).

.PARAMETER AllowNoCatalog
    The caller declaring a checkout without the shared contracts catalog acceptable for this run.
    `assert-fast-gates.ps1` passes it, because the GitHub Static Gates job runs on a clone that does
    not carry the catalog. With it, an unreachable catalog ends
    `assert-contract-pointers: PASS (.. agree in the repository; catalog registry not compared;
    -AllowNoCatalog)` with exit 0: the in-repo half is real work that passed, so the word is PASS and
    the parenthesis names the half the caller declared optional. Without it the same situation is exit 2.

.PARAMETER AllowAbsentInput
    The caller declaring a checkout without the gitignored contract-pointers root acceptable for this run.
    `assert-fast-gates.ps1` passes it, because the GitHub Static Gates job runs on a clone that does
    not carry dev/contracts/ or docs/contracts/ (REPO-LAYOUT 0.13 rule 8). With it an absent pointers
    root ends `assert-contract-pointers: NOT APPLICABLE (..)` with exit 0; without it the same absence
    is exit 2.

.NOTES
    Exit codes:
      0  pointers, index, summary and registry agree on every id and version; or, with -AllowNoCatalog
         and an unreachable catalog, the in-repo half agrees and the registry half was not compared;
         or NOT APPLICABLE when the pointers directory is absent under -AllowAbsentInput.
      1  a pointer, the index, the summary or the registry disagrees - each finding is printed.
      2  could not verify: the pointers directory (unless -AllowAbsentInput), its README.md or the summary file is missing, no pointer
         file or summary row parsed at all, or the in-repo half passed but the shared contracts catalog
         is not reachable from this machine (unless -AllowNoCatalog).

    The last stdout line is the verdict: `PASS (..)`, `FAIL (..)` or `COULD NOT VERIFY (..)`.
#>
param(
    # Accepted for the fast-gate batch's uniform call shape; the gate prints one verdict line either way.
    [switch] $Quiet,
    [switch] $AllowNoCatalog,
    [switch] $AllowAbsentInput,
    [string] $RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path,
    # Never defaulted to a literal path - CLAUDE.md is the one tracked file allowed to name it.
    [string] $CatalogRoot = $env:FMS_CONTRACTS_ROOT
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

. (Join-Path $PSScriptRoot 'lib/check-subject.ps1')
. (Join-Path $PSScriptRoot 'lib/absent-input.ps1')

$name = 'assert-contract-pointers'
$pointerDirRel = $null
$profilePath = Join-Path $RepoRoot '.sza-profile.json'
if (Test-FmsFileDoPath -LiteralPath $profilePath -PathType Leaf) {
    try {
        $prof = Get-FmsFileDoContent -LiteralPath $profilePath -Raw | ConvertFrom-Json
        if ($prof.paths -and $prof.paths.PSObject.Properties['contractsDir'] -and
            -not [string]::IsNullOrWhiteSpace([string]$prof.paths.contractsDir)) {
            $normCtr = (([string]$prof.paths.contractsDir).Trim() -replace '\\', '/').Trim('/')
            if ($normCtr) { $pointerDirRel = $normCtr }
        }
    } catch { }
}
if (-not $pointerDirRel) {
    $pointerDirRel = if (Test-FmsFileDoPath -LiteralPath (Join-Path $RepoRoot 'dev/contracts') -PathType Container) {
        'dev/contracts'
    } else {
        'docs/contracts'
    }
}
$pointerDir = Join-Path $RepoRoot ($pointerDirRel -replace '/', [IO.Path]::DirectorySeparatorChar)
$indexPath = Join-Path $pointerDir 'README.md'
$summaryPath = Join-Path $RepoRoot 'docs/CROSS_PROJECT_CONTRACTS.md'

Write-CheckSubject -Axes ([ordered]@{ module = 'docs'; scope = 'contract-pointers'; files = "$pointerDirRel,docs/CROSS_PROJECT_CONTRACTS.md" })

if (-not (Test-FmsFileDoPath -LiteralPath $pointerDir)) {
    Exit-InputAbsent -Gate 'assert-contract-pointers' -Path "$pointerDirRel/" `
        -Reason 'gitignored - present only on a workstation checkout' -Allow:$AllowAbsentInput
}

function Deny([string] $message) {
    Write-Error "assert-contract-pointers: COULD NOT VERIFY - $message" -ErrorAction Continue
    # CHECK-VERDICT rules 2.5 and 2.11: the verdict line is last on stdout, on the failure path too.
    Write-Host 'assert-contract-pointers: COULD NOT VERIFY (see the error above)'
    exit 2
}

function Get-Ids([string] $cell) {
    return @([regex]::Matches($cell, '`(?<id>[A-Z0-9][A-Z0-9-]+)`') | ForEach-Object { $_.Groups['id'].Value })
}

# A version cell may carry prose after the number ("0.11, draft", "2.1 (reads schemas 1-2)",
# "1.0 each"); only the dotted numbers before that prose are versions.
function Get-Versions([string] $cell) {
    $head = ($cell -replace '\(.*?\)', '') -split '[,;]\s*(?=[a-z])' | Select-Object -First 1
    return @([regex]::Matches($head, '\b\d+\.\d+\b') | ForEach-Object { $_.Value })
}

# Pairs ids with versions: one version per id, or one version shared by every id ("0.9 each").
function Join-IdVersion([string[]] $ids, [string[]] $versions, [string] $where, [ref] $findings) {
    $pairs = [ordered]@{}
    if ($versions.Count -eq $ids.Count) {
        for ($i = 0; $i -lt $ids.Count; $i++) { $pairs[$ids[$i]] = $versions[$i] }
    } elseif ($versions.Count -eq 1) {
        foreach ($id in $ids) { $pairs[$id] = $versions[0] }
    } else {
        $findings.Value += "$where names $($ids.Count) id(s) but $($versions.Count) version(s)"
    }
    return $pairs
}

foreach ($required in @($pointerDir, $indexPath, $summaryPath)) {
    if (-not (Test-FmsFileDoPath -LiteralPath $required)) { Deny "cannot run - $required missing." }
}

$findings = @()

$pointers = [ordered]@{}
$pointerFiles = @(Get-FmsFileDoChildItem -LiteralPath $pointerDir -Filter '*.md' -File | Where-Object Name -ne 'README.md')
if ($pointerFiles.Count -eq 0) { Deny "no pointer file in $pointerDir." }
foreach ($file in $pointerFiles) {
    $text = Get-FmsFileDoContent -LiteralPath $file.FullName -Raw
    $idRow = [regex]::Match($text, '(?m)^\|\s*\*\*Id\*\*\s*\|(?<cell>[^|]+)\|')
    $versionRow = [regex]::Match($text, '(?m)^\|\s*\*\*Version\*\*\s*\|(?<cell>[^|]+)\|')
    if (-not $idRow.Success -or -not $versionRow.Success) {
        $findings += "$($file.Name) has no **Id** or **Version** row"
        continue
    }
    $ids = Get-Ids $idRow.Groups['cell'].Value
    if ($ids.Count -eq 0) { $findings += "$($file.Name) names no id in its **Id** row"; continue }
    $pairs = Join-IdVersion $ids (Get-Versions $versionRow.Groups['cell'].Value) $file.Name ([ref] $findings)
    foreach ($id in $pairs.Keys) {
        if ($pointers.Contains($id)) {
            $findings += "$id has two pointer files: $($pointers[$id].File) and $($file.Name)"
        } else {
            $pointers[$id] = [pscustomobject]@{ File = $file.Name; Version = $pairs[$id] }
        }
    }
}

$indexed = @([regex]::Matches((Get-FmsFileDoContent -LiteralPath $indexPath -Raw), '\]\((?<file>[A-Za-z0-9-]+\.md)\)') |
    ForEach-Object { $_.Groups['file'].Value } | Where-Object { $_ -ne 'README.md' } | Sort-Object -Unique)
foreach ($file in $pointerFiles) {
    if ($file.Name -notin $indexed) { $findings += "$pointerDirRel/README.md does not index $($file.Name)" }
}
foreach ($file in $indexed) {
    if (-not (Test-FmsFileDoPath -LiteralPath (Join-Path $pointerDir $file))) {
        $findings += "$pointerDirRel/README.md indexes $file, which does not exist"
    }
}

$summary = [ordered]@{}
foreach ($line in Get-FmsFileDoContent -LiteralPath $summaryPath) {
    if ($line -notmatch '^\|\s*`') { continue }
    $cells = $line.Trim().Trim('|') -split '\|'
    if ($cells.Count -lt 2) { continue }
    $ids = Get-Ids $cells[0]
    $pairs = Join-IdVersion $ids (Get-Versions $cells[1]) "the summary row for $($ids -join ', ')" ([ref] $findings)
    foreach ($id in $pairs.Keys) { $summary[$id] = $pairs[$id] }
}
if ($summary.Count -eq 0) { Deny "no contract row parsed from $summaryPath." }

foreach ($id in $pointers.Keys) {
    if (-not $summary.Contains($id)) {
        $findings += "$id has a pointer file but no row in docs/CROSS_PROJECT_CONTRACTS.md"
    } elseif ($summary[$id] -ne $pointers[$id].Version) {
        $findings += "$id reads $($pointers[$id].Version) in $($pointers[$id].File) but $($summary[$id]) in docs/CROSS_PROJECT_CONTRACTS.md"
    }
}
foreach ($id in $summary.Keys) {
    if (-not $pointers.Contains($id)) { $findings += "$id has a row in docs/CROSS_PROJECT_CONTRACTS.md but no pointer file" }
}

$catalogNote = $null
$registryPath = if ([string]::IsNullOrWhiteSpace($CatalogRoot)) { $null } else { Join-Path $CatalogRoot '_meta/REGISTRY.md' }
if ($null -eq $registryPath) {
    $catalogNote = 'the shared contracts catalog is not configured - set FMS_CONTRACTS_ROOT (CLAUDE.md names its location).'
} elseif (-not (Test-FmsFileDoPath -LiteralPath $registryPath)) {
    $catalogNote = "the catalog registry is not readable at '$registryPath'."
} else {
    # A contract row is the first table row whose second cell links the contract's home; later
    # tables (exceptions, adoption) mention the same ids without a version.
    $registry = @{}
    foreach ($line in Get-FmsFileDoContent -LiteralPath $registryPath) {
        $row = [regex]::Match($line, '^\|\s*`(?<id>[A-Z0-9][A-Z0-9-]+)`\s*\|\s*\[[^\]]*\]\([^)]*\)\s*\|\s*(?<version>\d+\.\d+)\s*\|')
        if ($row.Success -and -not $registry.ContainsKey($row.Groups['id'].Value)) {
            $registry[$row.Groups['id'].Value] = $row.Groups['version'].Value
        }
    }
    foreach ($id in $pointers.Keys) {
        if (-not $registry.ContainsKey($id)) {
            $findings += "$id has a pointer file but no row in the catalog registry"
        } elseif ($registry[$id] -ne $pointers[$id].Version) {
            $findings += "$id reads $($pointers[$id].Version) in $($pointers[$id].File) but $($registry[$id]) in the catalog registry"
        }
    }
}

if ($findings.Count -gt 0) {
    foreach ($finding in $findings) { Write-Host "  - $finding" -ForegroundColor Red }
    Write-Host ("assert-contract-pointers: FAIL - $($findings.Count) finding(s). The catalog registry decides the version; " +
        'update the pointer file, its index row and its summary row together.') -ForegroundColor Red
    exit 1
}

if ($null -ne $catalogNote) {
    if ($AllowNoCatalog) {
        # The in-repo half ran and passed, so this is not NOT APPLICABLE (nothing inspected): the word is
        # PASS and the parenthesis names the half the caller declared optional.
        Write-Host ("${name}: PASS ($($pointers.Count) contract id(s) agree in the repository; " +
            'catalog registry not compared; -AllowNoCatalog)') -ForegroundColor Green
        exit 0
    }
    Deny "$($pointers.Count) id(s) agree in the repository, but $catalogNote"
}

Write-Host "assert-contract-pointers: PASS - $($pointers.Count) contract id(s) in $($pointerFiles.Count) pointer file(s) agree with the index, the summary and the catalog registry." -ForegroundColor Green
exit 0
