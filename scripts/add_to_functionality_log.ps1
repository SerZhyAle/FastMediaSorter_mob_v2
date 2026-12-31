<#
.SYNOPSIS
    Appends a structured entry to the functionality log (dev/FUNCTIONALITY.log).

.DESCRIPTION
    Developer-facing history of user-visible functionality lifecycle
    (created, changed, deleted, fixed). Distinct from dev/CHANGELOG.md
    (low-level code-change journal) and docs/FEATURES.md (end-user catalogue).

    One line per record:
        [YYYY-MM-DD HH:MM] [Sxxxx|------] [OP    ] <english description>

    Trigger: a completed user-visible behaviour change. Skip refactors,
    internal optimisations, or anything a user cannot perceive.

.PARAMETER Id
    Spec ticket id in the form Sxxxx (4 digits). Empty/omitted -> the slot
    is rendered as [------], used for infrastructural records without a spec.

.PARAMETER Op
    Operation code. One of: ADD, CHANGE, DELETE, FIX (case-insensitive input,
    UPPER in the log, padded to 6 chars).

.PARAMETER Description
    Short English description of the change. Newlines are collapsed to spaces;
    surrounding whitespace is trimmed.

.EXAMPLE
    .\scripts\add_to_functionality_log.ps1 -Id S0123 -Op ADD -Description "Per-folder thumbnail cache size override"

.EXAMPLE
    .\scripts\add_to_functionality_log.ps1 -Op CHANGE -Description "Player overflow menu reordered for one-hand reach"

.EXAMPLE
    .\scripts\add_to_functionality_log.ps1 -Id S0099 -Op FIX -Description "StandalonePlayer delete IAE on API 35"


.NOTES
    Exit codes:
      0 - entry appended successfully
      1 - script is retired (S0489), invalid Id format, invalid Op, or empty description
#>
param(
    [Parameter(Mandatory = $false)]
    [string]$Id = "",

    [Parameter(Mandatory = $true)]
    [string]$Op,

    [Parameter(Mandatory = $true)]
    [string]$Description
)

$fmsGuard = "$PSScriptRoot/utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

. (Join-Path $PSScriptRoot 'utils\filedo-cli.ps1')

$ErrorActionPreference = "Stop"
$repoRoot = Split-Path -Parent $PSScriptRoot
. (Join-Path $PSScriptRoot 'utils/ticket-id-grammar.ps1')

# RETIRED 2026-06-17 (S0489): the chronological functionality log is no longer
# written. Record capabilities in the developer inventory via
# scripts/all_features/add.ps1 instead. Fail fast without appending.
Write-Error "add_to_functionality_log.ps1 is retired (S0489). Use scripts/all_features/add.ps1 to record a capability in docs/ALL_FEATURES.jsonl."
exit 1

# Validate Id (empty allowed; if present must be Sxxxx)
$idSlot = "------"
if (-not [string]::IsNullOrWhiteSpace($Id)) {
    $trimmedId = $Id.Trim()
    if (-not (Test-TicketId -Id $trimmedId -RepoRoot $repoRoot)) {
        Write-Error "Invalid -Id '$trimmedId'. Expected format: Sxxxx (e.g. S0123) or empty."
        exit 1
    }
    $idSlot = $trimmedId
}

# Validate Op
$opUpper = $Op.Trim().ToUpperInvariant()
$validOps = @("ADD", "CHANGE", "DELETE", "FIX")
if ($validOps -notcontains $opUpper) {
    Write-Error "Invalid -Op '$Op'. Expected one of: ADD, CHANGE, DELETE, FIX."
    exit 1
}
$opSlot = $opUpper.PadRight(6, ' ')

# Sanitize description: collapse newlines, trim, squeeze internal whitespace
$desc = $Description -replace "`r`n", " " -replace "`n", " " -replace "`r", " "
$desc = ($desc -replace '\s+', ' ').Trim()
if ([string]::IsNullOrWhiteSpace($desc)) {
    Write-Error "Description is empty after sanitisation."
    exit 1
}

# Resolve paths -- script lives at <repo>/scripts/add_to_functionality_log.ps1
$scriptDir = $PSScriptRoot
if (-not $scriptDir) { $scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path }
$repoRoot = Split-Path -Parent $scriptDir
if (-not $repoRoot -or -not (Test-FmsFileDoPath (Join-Path $repoRoot "settings.gradle.kts"))) {
    $repoRoot = (Get-Location).Path
}
$logFile = Join-Path (Join-Path $repoRoot "dev") "FUNCTIONALITY.log"

# UTF-8 (no BOM) encoding object for all writes
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)

# Create log file with header if it doesn't exist
if (-not (Test-FmsFileDoPath $logFile)) {
    $headerLines = @(
        "# Functionality Log",
        "# Developer-facing history of user-visible functionality (created/changed/deleted/fixed).",
        "# Format: [YYYY-MM-DD HH:MM] [Sxxxx|------] [OP    ] <english description>",
        "# User-facing feature catalogue: docs/FEATURES.md.",
        "# Code-change journal: dev/CHANGELOG.md.",
        ""
    )
    $headerText = ($headerLines -join "`n") + "`n"
    (Write-FmsFileDoText ($logFile) ($headerText) ($utf8NoBom))
}

# Compose and append entry (always ends with newline)
$timestamp = Get-Date -Format "yyyy-MM-dd HH:mm"
$entry = "[$timestamp] [$idSlot] [$opSlot] $desc"
Add-FmsFileDoText -Path $logFile -Text ($entry + "`n")

Write-Host "[FUNC_LOG] [$idSlot] [$($opUpper)] $desc" -ForegroundColor Green
