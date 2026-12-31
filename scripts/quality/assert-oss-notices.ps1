<#
.SYNOPSIS
    S1495 - OSS notice conformance gate.

.DESCRIPTION
    Asserts that the published third-party notice pages still say what the build
    files and the licence manifest say. Two independent findings:

      drift    a rendered artifact differs from what the generator produces now
      unlisted a shipping coordinate has no entry in the licence manifest

    Before S1495 nothing compared the notice pages to the dependency set, so the
    published page named 2 libraries out of 97 shipping coordinates and the one
    GPL component in the tree appeared on no list at all. Drift was silent because
    the page was hand-maintained and nothing read the build files.

    The gate does not re-implement the comparison: it runs
    scripts/docs/generate-oss-notices.ps1 -Check, whose refusal semantics are the
    contract, and adds the manifest-coverage assertion so a missing licence is
    reported as its own finding rather than as generic drift.

.PARAMETER Gate
    Exit non-zero on any finding. Without it the script reports and exits 0,
    which is the read-only mode used while correcting the manifest.

.PARAMETER ChangedFiles
    S2828: repo-relative paths of the files the caller changed, comma-joined. Supplying it lets the
    gate decline to charge a finding when none of the files it declares as an input is among them.
    Omit it - as the release path does - and every finding stays fatal.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-oss-notices.ps1
    pwsh -NoProfile -File scripts/quality/assert-oss-notices.ps1 -Gate -Quiet

.NOTES
    Exit codes:
      0  no findings (or findings reported without -Gate)
      1  -Gate and at least one finding
      2  could not verify: generator, parser or manifest missing or unreadable
      3  S2828: findings stand, but no file this gate declares as an input is in -ChangedFiles, so
         they are not attributable to this run. The findings are printed. Distinct from 1 because
         the caller cannot fix them and from 0 because something IS wrong in the tree. Also when
         only the published pages drifted while documentation is held for release preparation.
#>
[CmdletBinding()]
param(
    [string] $RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path,
    [switch] $Gate,
    [switch] $Quiet,
    # S1184/S1340: `pwsh -File` binds only the first element of a [string[]] and rejects the rest as
    # positional args, so callers comma-join and Expand-ChangedFiles splits it back.
    [string[]] $ChangedFiles
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path }

$ErrorActionPreference = 'Stop'

# S2828: the chargeability test, shared with the other fixed-input gates.
. (Join-Path $PSScriptRoot 'lib/fixed-input-scope.ps1')

$generator = Join-Path $RepoRoot 'scripts/docs/generate-oss-notices.ps1'
$parser = Join-Path $RepoRoot 'scripts/docs/OssDependencyParser.ps1'
$manifestPath = Join-Path $RepoRoot 'scripts/docs/oss-licenses.psd1'

foreach ($required in @($generator, $parser, $manifestPath)) {
    if (-not (Test-FmsFileDoPath -LiteralPath $required)) {
        Write-Error "assert-oss-notices: COULD NOT VERIFY - missing $required" -ErrorAction Continue
        exit 2
    }
}

$findings = [System.Collections.Generic.List[string]]::new()

# 1 - manifest coverage. Reported separately from drift because "a dependency was added and
# nobody gave it a licence" and "somebody hand-edited a generated page" need different fixes.
try {
    . $parser
    $licences = Import-PowerShellDataFile -LiteralPath $manifestPath
    $flavors = Get-OssFlavorNames -Root $RepoRoot

    $declared = @()
    $declared += Get-OssDependencies -GradleFile (Join-Path $RepoRoot 'app_v2/build.gradle.kts') -Module 'app_v2' -Flavors $flavors
    $declared += Get-OssDependencies -GradleFile (Join-Path $RepoRoot 'wear/build.gradle.kts') -Module 'wear' -Flavors $flavors

    $shipping = @($declared | Where-Object { $_.Shipping } | ForEach-Object { "$($_.Group):$($_.Artifact)" } | Sort-Object -Unique)
    foreach ($coordinate in $shipping) {
        if (-not $licences.ContainsKey($coordinate)) {
            $findings.Add("unlisted: $coordinate ships but has no entry in scripts/docs/oss-licenses.psd1")
        }
    }
} catch {
    Write-Error "assert-oss-notices: COULD NOT VERIFY - $($_.Exception.Message)" -ErrorAction Continue
    exit 2
}

# 2 - rendered artifacts match what the generator produces now.
$checkOutput = & pwsh -NoProfile -File $generator -Check -Quiet 2>&1
$checkCode = $LASTEXITCODE

if ($checkCode -eq 2) {
    Write-Error "assert-oss-notices: COULD NOT VERIFY - the generator refused: $(($checkOutput | Out-String).Trim())" -ErrorAction Continue
    exit 2
}
if ($checkCode -eq 1) {
    foreach ($line in ($checkOutput | Out-String).Split("`n")) {
        if ($line -match 'out of date:\s*(.+)$') {
            $findings.Add("drift: $($Matches[1].Trim()) differs from the generated content")
        }
    }
    if ($findings.Count -eq 0) {
        $findings.Add('drift: the generator reported drift without naming an artifact')
    }
}

# FMSAND-6026: published documentation is held outside the release documentation window, so a licence
# corrected before it cannot reach the pages yet. Only page drift is excused, only while the recorded
# release-preparation state says "held", and never without that record (CI, a fresh checkout).
$held = @($findings | Where-Object { $_ -match '^drift: .*[\\/]docs[\\/]' })
if ($held.Count -gt 0 -and $held.Count -eq $findings.Count) {
    $prepPath = Join-Path $RepoRoot 'PLAN/release-prep.json'
    $prep = if (Test-FmsFileDoPath -LiteralPath $prepPath) { [IO.File]::ReadAllText($prepPath) | ConvertFrom-Json } else { $null }
    if ($prep -and -not ($prep.open -and $prep.phase -in @('window-freeze', 'docs', 'gate'))) {
        foreach ($finding in $held) { Write-Host "assert-oss-notices: held for the documentation window - $finding" }
        Write-Host 'assert-oss-notices: PASS WITH ADVISORIES (the app payloads are current; run scripts/docs/generate-oss-notices.ps1 in the documentation window)'
        exit 3
    }
}

if ($findings.Count -eq 0) {
    if (-not $Quiet) { Write-Host "assert-oss-notices: PASS ($($shipping.Count) shipping coordinates, notices current)." }
    exit 0
}

foreach ($finding in $findings) { Write-Host "assert-oss-notices: $finding" }
Write-Host 'assert-oss-notices: fix by adding the missing licence entries, then run scripts/docs/generate-oss-notices.ps1'

# S2828: the declared input set - the two build files the coordinates come from, the licence
# manifest, the pipeline that renders, and every artifact it renders. A dependency added by another
# session, or a page that session hand-edited, is that session's finding: this gate fires on any
# build-file edit, and one in four of its runs was red on debt the closing set never opened.
$declaredInputs = @(
    (Join-Path $RepoRoot 'app_v2/build.gradle.kts')
    (Join-Path $RepoRoot 'wear/build.gradle.kts')
    $manifestPath
    $parser
    $generator
    (Join-Path $RepoRoot 'docs/legal/oss-notices.json')
    (Join-Path $RepoRoot 'docs/OPEN_SOURCE.md')
    (Join-Path $RepoRoot 'docs/OPEN_SOURCE-ru.md')
    (Join-Path $RepoRoot 'docs/OPEN_SOURCE-uk.md')
) + @($flavors | ForEach-Object {
        Join-Path $RepoRoot "app_v2/src/main/res/raw/oss_notices_$($_.ToLowerInvariant()).json"
    })

if (-not (Test-FixedInputsChargeable -ChangedFiles $ChangedFiles -InputPaths $declaredInputs)) {
    Write-NotChargedVerdict -GateName 'assert-oss-notices' -Findings @($findings)
    Write-Host 'assert-oss-notices: PASS WITH ADVISORIES (see the findings above)'
    exit 3
}

if ($Gate) {
    Write-Error "assert-oss-notices: FAIL ($($findings.Count) finding(s))." -ErrorAction Continue
    exit 1
}
exit 0
