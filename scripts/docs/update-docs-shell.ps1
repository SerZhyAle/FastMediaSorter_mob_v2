<#
.SYNOPSIS
    Normalize the hand-maintained documentation hubs using the shared portal shell.
.PARAMETER Check
    Check generated shell freshness without changing files.
.NOTES
    Run by hand after a hand-maintained portal hub (index*, overview*, design-system) is edited. -Check runs in the
    closure through scripts/quality/assert-docs-hub-shell.ps1 (S4114).
    Exit codes:
      0 - every hub is current, or the requested shell updates were written.
      1 - Check found at least one stale shell.
#>
# Normalize the hand-maintained portal hubs. Recipe/glossary/index pages use their owning generators.
[CmdletBinding()]
param([switch]$Check)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } }; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }
$ErrorActionPreference = 'Stop'
# S4105/S4114: a hub's line endings follow core.autocrlf, not the shell, so -Check compares content only.
function Test-ShellCurrent([string]$Old, [string]$New) { return ($Old -replace "`r`n", "`n") -ceq ($New -replace "`r`n", "`n") }
. (Join-Path $PSScriptRoot 'DocumentationShell.ps1')
$root = Join-Path $PSScriptRoot '../../documentation'
$failed = $false
$designFile = Join-Path $root 'design-system/index.html'
$designOld = (Read-FmsFileDoText ($designFile))
$designNew = ConvertTo-DocumentationShell -Html $designOld -RelativePath 'design-system/index.html' -DocumentationRoot $root
if ($Check) { if (-not (Test-ShellCurrent $designOld $designNew)) { Write-Host 'OUTDATED: design-system/index.html'; $failed = $true } }
else { (Write-FmsFileDoText ($designFile) ($designNew) ([Text.UTF8Encoding]::new($false))) }
foreach ($stem in 'index', 'overview') {
    foreach ($suffix in '', '-ru', '-uk') {
        $relative = "$stem$suffix.html"
        $file = Join-Path $root $relative
        $old = (Read-FmsFileDoText ($file))
        $new = ConvertTo-DocumentationShell -Html $old -RelativePath $relative -DocumentationRoot $root
        if ($Check) {
            if (-not (Test-ShellCurrent $old $new)) { Write-Host "OUTDATED: $relative"; $failed = $true }
        } else { (Write-FmsFileDoText ($file) ($new) ([Text.UTF8Encoding]::new($false))) }
    }
}
if ($failed) { exit 1 }
Write-Host 'Documentation hub shell: PASS'
exit 0
