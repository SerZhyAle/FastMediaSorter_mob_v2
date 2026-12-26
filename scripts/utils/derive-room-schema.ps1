#requires -Version 7.0
<#
.SYNOPSIS
    Write the exported Room schema of the declared database version without a compile.

.DESCRIPTION
    S5151. Between releases a compile is refused (CLAUDE.md Rule 37), yet the schema-conformance gate
    refuses a declared version with no exported schema. This command derives that file from the
    previous schema, the SQL of the one migration hop and the entity sources, in seconds. What it
    derives and what it refuses is described in lib/room-schema.ps1.

    The next compile of the module writes the same file and must leave it unchanged. -Check proves
    that: run it after the release compile.

.PARAMETER Database
    Key of a row in scripts/quality/lib/room-databases.ps1. Default app_v2.

.PARAMETER Check
    Derive and compare with the schema on disk; write nothing.

.PARAMETER Overwrite
    Replace an existing schema that differs from the derived one. Every refusal still applies.

.PARAMETER OutputPath
    Write the derived schema to this file instead of the module's schema directory.

.PARAMETER RepoRoot
    Tree to read. Default: the repository holding this script. The contract suite passes a sandbox.

.PARAMETER Help
    Show help documentation and usage.

.EXAMPLE
    pwsh -NoProfile -File scripts/utils/derive-room-schema.ps1

.EXAMPLE
    pwsh -NoProfile -File scripts/utils/derive-room-schema.ps1 -Database wear-voice-note -Check

.NOTES
    Exit codes (CLAUDE.md Rule 7):
      0  written, already identical, or -Check found the file identical.
      1  the sources disagree (SQL against entity, a change no migration carries), the schema on disk
         differs from the derived one, or -Check found no schema file.
      2  cannot derive: unknown -Database, unsupported schema statement or source shape, missing
         previous schema, unproven Room version, or an unexpected failure.
      4  the target's code domain is held by another session; nothing was written, the queue place
         is held.
#>
[CmdletBinding()]
param(
    [string]$Database = 'app_v2',
    [switch]$Check,
    [switch]$Overwrite,
    [string]$OutputPath,
    [string]$RepoRoot,
    [switch]$Help
)

$fmsGuard = "$PSScriptRoot/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } }; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

if ($Help) {
    Get-Help $PSCommandPath -Detailed
    exit 0
}

. (Join-Path $PSScriptRoot '../quality/lib/room-databases.ps1')
. (Join-Path $PSScriptRoot 'lib/room-schema.ps1')

$root = if ($RepoRoot) { (Resolve-Path -LiteralPath $RepoRoot).Path } else { Split-Path -Parent (Split-Path -Parent $PSScriptRoot) }

function Format-Line([string]$Text) {
    if ($Text.Length -le 200) { return $Text }
    return $Text.Substring(0, 200) + ' ..'
}

function Write-FirstDifference([string]$Derived, [string]$OnDisk) {
    $left = $Derived -split "`n"
    $right = $OnDisk -split "`n"
    for ($i = 0; $i -lt [Math]::Max($left.Count, $right.Count); $i++) {
        $expected = if ($i -lt $left.Count) { $left[$i] } else { '<end of file>' }
        $actual = if ($i -lt $right.Count) { $right[$i] } else { '<end of file>' }
        if ($expected -cne $actual) {
            Write-Host "  line $($i + 1) expected: $(Format-Line $expected.Trim())"
            Write-Host "  line $($i + 1) actual:   $(Format-Line $actual.Trim())"
            return
        }
    }
}

try {
    $rows = @(Get-RoomDatabaseRegistry -RepoRoot $root)
    $row = $rows | Where-Object { $_.Key -eq $Database } | Select-Object -First 1
    if ($null -eq $row) {
        Write-Host "derive-room-schema: COULD NOT VERIFY - unknown -Database '$Database'; known: $(($rows.Key) -join ', ')" -ForegroundColor Yellow
        exit 2
    }
    $derived = Get-RoomDerivedSchema -Database $row -RepoRoot $root
}
catch {
    $code = if ($_.Exception.Data.Contains('RoomSchemaExit')) { [int]$_.Exception.Data['RoomSchemaExit'] } else { 2 }
    $verdict = if ($code -eq 1) { 'FAIL' } else { 'COULD NOT VERIFY' }
    Write-Host "derive-room-schema: $verdict - [$Database] $($_.Exception.Message)" -ForegroundColor Red
    exit $code
}

$relative = "$($row.RelativePaths.SchemaDir)/$($derived.Version).json"
$target = Join-Path $row.SchemaDir "$($derived.Version).json"
$destination = if ($OutputPath) { $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($OutputPath) } else { $target }
$existing = if (Test-FmsFileDoPath -LiteralPath $destination) { (Read-FmsFileDoText ($destination)).Replace("`r`n", "`n").TrimEnd("`n") } else { $null }
$identical = $null -ne $existing -and $existing -ceq $derived.Text
$shown = if ($OutputPath) { $destination } else { $relative }

if ($Check) {
    if ($identical) {
        Write-Host "derive-room-schema: PASS - $shown is identical to the derivation (identityHash $($derived.IdentityHash))." -ForegroundColor Green
        exit 0
    }
    if ($null -eq $existing) {
        Write-Host "derive-room-schema: FAIL - $shown does not exist." -ForegroundColor Red
        exit 1
    }
    Write-Host "derive-room-schema: FAIL - $shown differs from the derivation." -ForegroundColor Red
    Write-FirstDifference $derived.Text $existing
    exit 1
}

if ($identical) {
    Write-Host "derive-room-schema: PASS - $shown already identical, nothing written (identityHash $($derived.IdentityHash))." -ForegroundColor Green
    exit 0
}
if ($null -ne $existing -and -not $Overwrite) {
    Write-Host "derive-room-schema: FAIL - $shown exists and differs; pass -Overwrite to replace it." -ForegroundColor Red
    Write-FirstDifference $derived.Text $existing
    exit 1
}

. (Join-Path $PSScriptRoot 'code-lock-scope.ps1')
$scope = $null
try {
    $scope = Enter-CodeLockOrExit -Path $destination -Reason 'derive-room-schema.ps1'
    (Write-FmsFileDoText ($destination) ($derived.Text) ([System.Text.UTF8Encoding]::new($false)))
}
finally { Exit-CodeLockScope -Scope $scope }

$columns = @($derived.Changes | Where-Object { $_.Kind -eq 'column' }).Count
$indices = @($derived.Changes | Where-Object { $_.Kind -eq 'index' }).Count
Write-Host "derive-room-schema: PASS - wrote $shown (identityHash $($derived.IdentityHash); added columns: $columns, indices: $indices)." -ForegroundColor Green
Write-Host "  After the next compile of the module: pwsh -NoProfile -File scripts/utils/derive-room-schema.ps1 -Database $Database -Check"
exit 0
