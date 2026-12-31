#requires -Version 7.0
<#
.SYNOPSIS
    S4896 release-scope gate for contract PRODUCT-IDENTITY conformance rungs 2, 3 and 8.

.DESCRIPTION
    Runs scripts/identity/build-identity.ps1 -Check (rung 3: the generator rerun changes no byte; rung 8: the family
    copy matches the catalog), then the catalog's reference checker product-identity/reference/Test-ProductIdentity.ps1
    against this repository (rung 2: every manifest row exists with its declared size and SHA-256). The catalog root
    is FMS_CONTRACTS_ROOT; without it the reference half cannot run and the verdict is COULD NOT VERIFY.

    Gate class: release-scope (CLAUDE.md Rule 33) - the subject is the whole identity manifest against the master,
    the render takes longer than the fast tier allows, and a stale rendition reaches a user only when a release ships.

.PARAMETER Release
    Pass -Release to the reference checker: a row rendered from an earlier master (`renderedFrom`) becomes a finding,
    as rule 10 holds at a release's pre-flight.

.PARAMETER Quiet
    Print only the verdict line.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-product-identity.ps1 -Release

.NOTES
    Exit codes:
      0  PASS - both checks passed.
      1  FAIL - a rendition drifted, the family copy disagrees, or the reference checker found a row at fault.
      2  COULD NOT VERIFY - no catalog root, no Python with the generator's modules, or a check could not run.
#>
[CmdletBinding()]
param(
    [switch]$Release,
    [switch]$Quiet
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path }
$ErrorActionPreference = 'Stop'

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
. (Join-Path $PSScriptRoot 'lib/check-subject.ps1')
Write-CheckSubject -Axes ([ordered]@{ module = 'identity'; scope = 'product-identity'; files = 'assets/identity/identity-manifest.json' })
$catalog = $env:FMS_CONTRACTS_ROOT
$checker = if ($catalog) { Join-Path $catalog 'product-identity/reference/Test-ProductIdentity.ps1' }
if (-not $checker -or -not (Test-FmsFileDoPath $checker)) {
    Write-Output 'assert-product-identity: COULD NOT VERIFY (set FMS_CONTRACTS_ROOT to the contracts catalog)'
    exit 2
}

$generatorOut = & pwsh -NoProfile -File (Join-Path $repoRoot 'scripts/identity/build-identity.ps1') -Check 2>&1
$generatorCode = $LASTEXITCODE
$checkerArgs = @('-NoProfile', '-File', $checker, '-RepoRoot', $repoRoot)
if ($Release) { $checkerArgs += '-Release' }
$checkerOut = & pwsh @checkerArgs 2>&1
$checkerCode = $LASTEXITCODE

if (-not $Quiet) {
    $generatorOut | ForEach-Object { Write-Output "  $_" }
    $checkerOut | ForEach-Object { Write-Output "  $_" }
}
if ($generatorCode -eq 1 -or $checkerCode -eq 1) {
    Write-Output "assert-product-identity: FAIL (build-identity -Check exit $generatorCode, Test-ProductIdentity exit $checkerCode)"
    exit 1
}
if ($generatorCode -ne 0 -or $checkerCode -ne 0) {
    Write-Output "assert-product-identity: COULD NOT VERIFY (build-identity -Check exit $generatorCode, Test-ProductIdentity exit $checkerCode)"
    exit 2
}
Write-Output 'assert-product-identity: PASS (generator honest, family matches the catalog, every manifest row verified)'
exit 0
