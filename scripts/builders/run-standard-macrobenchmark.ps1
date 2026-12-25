# Runs the :benchmark module's connected macrobenchmarks on the attached device.
#
# Exit codes (CHECK-VERDICT rules 13 and 15):
#   0 - every macrobenchmark ran and passed, or -DryRun listed the command
#   1 - gradle failed (a compile error, a red benchmark, or no usable device)
#   2 - could not verify: gradle ended with any other code, this run wrote no report, executed no
#       benchmark, or skipped one. The baseline profile generator is the exception: the benchmark
#       variant skips it by design, so its skip is named and does not decide.
#   4 - queued: Build.Phone is held by another session

param(
    [switch]$DryRun,
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$GradleArgs
)

$ErrorActionPreference = "Stop"

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

. "$PSScriptRoot\..\utils\agent-lock.ps1"
. "$PSScriptRoot\gradle-run-verdict.ps1"
# S2170: Build.Phone, not the full set. The :benchmark module builds against app_v2's release
# variant and never touches wear, so the only real collision is with a phone build - holding the
# watch domain here would queue a wear session behind a benchmark it shares nothing with.
Enter-BuildLockOrExit -Reason "run-standard-macrobenchmark.ps1" -Domain Build.Phone
try {

$projectRoot = Resolve-Path "$PSScriptRoot\..\.."
Set-Location $projectRoot

$gradleCommand = New-Object System.Collections.Generic.List[string]
$null = $gradleCommand.Add(":benchmark:connectedBenchmarkAndroidTest")
$null = $gradleCommand.Add("-Pchaquopy.enabled=false")

if ($GradleArgs) {
    $GradleArgs | ForEach-Object { $null = $gradleCommand.Add($_) }
}

Write-Host "Run standard macrobenchmark.." -ForegroundColor Cyan
Write-Host "Command: .\gradlew.bat $($gradleCommand -join ' ')" -ForegroundColor DarkGray

if ($DryRun) {
    exit 0
}

$startedAt = Get-Date
& "$projectRoot\gradlew.bat" @gradleCommand
$gradleExit = $LASTEXITCODE

$reports = @(Get-FmsFileDoChildItem -LiteralPath (Join-Path $projectRoot 'benchmark\build\outputs\androidTest-results\connected') `
        -Filter 'TEST-*.xml' -File -Recurse -ErrorAction SilentlyContinue |
        Where-Object { $_.LastWriteTime -ge $startedAt })
$counts = Get-JUnitRunCount -ReportPath @($reports | ForEach-Object { $_.FullName })
foreach ($name in $counts.SkippedNames) { Write-Host "skipped: $name" -ForegroundColor DarkYellow }
$countText = "run=$($counts.Run) skipped=$($counts.Skipped)"
# A skipped count the reports do not name cannot be shown to be the generator's, so it counts too.
$generatorSkips = @($counts.SkippedNames | Where-Object { $_ -match '\.BaselineProfileGenerator\.' }).Count
$declaredSkips = $counts.Skipped - $generatorSkips

# CHECK-VERDICT 2.15: gradle 1 -> 1 (failed), any other non-zero -> 2 (no verdict).
if ($gradleExit -eq 1) {
    Write-Host "run-standard-macrobenchmark: FAIL ($countText, gradle exit 1)" -ForegroundColor Red
    exit 1
}
if ($gradleExit -ne 0) {
    Write-Host "run-standard-macrobenchmark: COULD NOT VERIFY ($countText, gradle exit $gradleExit)" -ForegroundColor Red
    exit 2
}
if ($counts.Unreadable.Count -gt 0 -or $counts.Run -lt 1 -or $declaredSkips -gt 0) {
    Write-Host "run-standard-macrobenchmark: COULD NOT VERIFY ($countText - a report is missing or unreadable, nothing ran, or a benchmark was skipped)" -ForegroundColor Yellow
    exit 2
}
Write-Host "run-standard-macrobenchmark: PASS ($countText)" -ForegroundColor Green
exit 0

}
finally {
    Exit-AgentLock -Name 'Build' -Domains @('Build.Phone')
}
