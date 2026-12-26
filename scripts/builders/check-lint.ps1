<#
.SYNOPSIS
    Runs Android lint for one module: :app_v2:lintStandardDebug or :wear:lintStandardDebug.

.DESCRIPTION
    S3155: lint ran nowhere on the workstation. No a.ps1 target invoked it, so fk / fkn / fc / fr /
    fg / fu all exited 0 without a single lint task, and CI was the only place the check executed.
    Hundreds of errors accumulated unseen that way - 479 in app_v2 and 116 in wear by the time the
    gate was read - because the only feedback loop was a 58-minute CI round trip.

    This is that loop brought local. It prints the module it checked in its banner, because a
    verdict quoted against the wrong module is this repository's most-repeated measurement error
    (CLAUDE.md section 9), and it names the XML report so the findings can be read as data.

    Rule 23: acquires the module's own build domain - Build.Phone for app_v2, Build.Wear for wear -
    and releases it on both the success and the failure path. The two modules are separate domains
    since S2109, so a phone lint and a watch lint may genuinely run at once.

.PARAMETER Module
    Which module to lint: app_v2 or wear.

.PARAMETER Flavor
    Standard (default) or Legacy - app_v2 only. Legacy lints against minSdk 24 for NewApi (S3891).

.PARAMETER Regenerate
    Delete the module's lint-baseline.xml first, so the run rewrites it from the current tree.
    Only ever run this AFTER the real defects are fixed - a baseline regenerated first records
    them as accepted, which is the blanket regeneration S3155 exists to prevent. Requires -Reason;
    after the file is written the identifier snapshot <module>/lint-baseline.ids is re-seeded through
    assert-lint-baseline-absorption.ps1 -Update, which prints every newly accepted finding (S3459).

.PARAMETER Reason
    Why the regeneration is intentional. Mandatory with -Regenerate; recorded in the snapshot header.

.PARAMETER Quiet
    Suppress UP-TO-DATE / NO-SOURCE / FROM-CACHE noise lines.

.NOTES
    Exit codes:
    0 - lint ran and found no error above the baseline; or, under -Regenerate, the baseline was
        written (which gradle itself reports as a failure, on purpose - see the branch below).
    1 - the build domain is held by a live build, or lint failed (gradle reports 1 when lint aborts
        on errors).
    2 - gradle ended with a code other than 0 or 1; lint reported success but produced no XML report, so nothing was actually verified; or
        -Regenerate wrote no baseline, ran without -Reason, or could not re-seed the identifier
        snapshot. Distinguished from a real failure because the fix is
        different: a silently absent artifact is a harness defect, not a source defect.
#>

param(
    [Parameter(Mandatory = $true)]
    [ValidateSet('app_v2', 'wear')]
    [string]$Module,

    # S3891: NewApi is judged against each flavor's own minSdk, and legacy (24) sits below the
    # standard floor (26), so a standard-only lint run never sees an API 24-25 call that crashes legacy.
    [ValidateSet('Standard', 'Legacy')]
    [string]$Flavor = 'Standard',

    [switch]$Regenerate,
    [string]$Reason,
    [switch]$Quiet
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path }

$ErrorActionPreference = "Stop"

# Refused before the build domain is taken: a reasonless re-freeze is the CHECK-BASELINE rule 6 event.
if ($Regenerate -and -not $Reason) {
    Write-Error "check-lint.ps1 -Regenerate requires -Reason '<why>' - every row it writes is a finding accepted as permanent." -ErrorAction Continue
    exit 2
}

$domain = if ($Module -eq 'wear') { 'Build.Wear' } else { 'Build.Phone' }

. "$PSScriptRoot\..\utils\agent-lock.ps1"
. "$PSScriptRoot\..\utils\filedo-cli.ps1"
. "$PSScriptRoot\..\quality\lib\check-subject.ps1"
Enter-BuildLockOrExit -Reason "check-lint.ps1 -Module $Module" -Domain $domain
try {

    $projectRoot = Resolve-Path "$PSScriptRoot\..\.."
    Set-Location $projectRoot

    $baseline = Join-Path $projectRoot "$Module\lint-baseline.xml"
    if ($Regenerate) {
        if (Test-FmsFileDoPath -LiteralPath $baseline) {
            Remove-FmsFileDoItem -Path $baseline -Permanent
            Write-Host "Deleted $Module\lint-baseline.xml - this run rewrites it." -ForegroundColor Yellow
        }
        else {
            Write-Host "No $Module\lint-baseline.xml to delete - this run creates it." -ForegroundColor Yellow
        }
    }

    $gradleArgs = New-Object System.Collections.Generic.List[string]
    if ($Flavor -ne 'Standard' -and $Module -eq 'wear') {
        Write-Error "check-lint.ps1: the wear module has no $Flavor flavor." -ErrorAction Continue
        exit 2
    }
    if ($Flavor -ne 'Standard' -and $Regenerate) {
        Write-Error "check-lint.ps1: -Regenerate writes the one shared baseline and runs on Standard only." -ErrorAction Continue
        exit 2
    }
    $null = $gradleArgs.Add(":${Module}:lint${Flavor}Debug")
    if ($Regenerate) {
        # Overrides the repository default in gradle.properties, which makes a MISSING baseline mean
        # an EMPTY one so an ordinary run reports everything and writes nothing. Without this
        # override -Regenerate would delete the file and then never write it back.
        $null = $gradleArgs.Add("-Pandroid.experimental.lint.missingBaselineIsEmptyBaseline=false")
    }

    Write-Host "Android lint - module: $Module" -ForegroundColor Cyan
    Write-Host "Lint is a ticket-end check: fix all findings from the XML report, verify with fk/fkn, re-run lint once per flavor at the end - never after each fix." -ForegroundColor DarkYellow
    Write-CheckSubject -Axes ([ordered]@{ module = $Module; flavor = $Flavor; buildtype = "Debug"; mode = "Lint" })
    Write-Host "Command: .\gradlew.bat $($gradleArgs -join ' ')" -ForegroundColor DarkGray

    & "$projectRoot\gradlew.bat" @gradleArgs 2>&1 | ForEach-Object {
        $line = [string]$_
        if ($Quiet -and ($line -match " UP-TO-DATE$" -or $line -match " NO-SOURCE$" -or $line -match " FROM-CACHE$")) {
            return
        }
        Write-Host $line
    }

    $gradleExit = $LASTEXITCODE
    $xmlReport = Join-Path $projectRoot "$Module\build\reports\lint-results.xml"

    # A successful regeneration FAILS the gradle build on purpose: lint writes the file and then
    # reports "Aborting build since new baseline file was created", so the developer cannot mistake a
    # freshly recorded finding for a passing check. The file existing is the verdict that matters
    # here, so only a regeneration that produced nothing is a failure.
    if ($Regenerate) {
        if (Test-FmsFileDoPath -LiteralPath $baseline) {
            Write-Host "`nBaseline regenerated: $Module\lint-baseline.xml" -ForegroundColor Green
            $absorption = Join-Path $projectRoot 'scripts\quality\assert-lint-baseline-absorption.ps1'
            & pwsh -NoProfile -File $absorption -Module $Module -Update -Reason $Reason
            if ($LASTEXITCODE -ne 0) {
                Write-Error "Baseline written, but the identifier snapshot was not re-seeded (exit $LASTEXITCODE)." -ErrorAction Continue
                exit 2
            }
            Write-Host "Read the accepted list above before committing - every row is a finding you are accepting." -ForegroundColor Yellow
            exit 0
        }
        Write-Error "Regeneration wrote no $Module\lint-baseline.xml (gradle exit $gradleExit)." -ErrorAction Continue
        exit 2
    }

    if ($gradleExit -ne 0) {
        Write-Host "`nLint FAILED for $Module (gradle exit $gradleExit)." -ForegroundColor Red
        if (Test-FmsFileDoPath -LiteralPath $xmlReport) {
            Write-Host "Report: $Module\build\reports\lint-results.xml" -ForegroundColor Gray
        }
        # CHECK-VERDICT 2.15: gradle 1 -> 1 (the step failed), any other non-zero code -> 2 (no verdict).
        if ($gradleExit -eq 1) { exit 1 }
        exit 2
    }

    if (-not (Test-FmsFileDoPath -LiteralPath $xmlReport)) {
        Write-Error "No lint XML report at $xmlReport - lint reported success without producing one." -ErrorAction Continue
        exit 2
    }

    Write-Host "`nLint passed for $Module." -ForegroundColor Green
    Write-Host "Report: $Module\build\reports\lint-results.xml" -ForegroundColor Gray

}
finally {
    Exit-AgentLock -Name 'Build' -Domains @($domain)
}
