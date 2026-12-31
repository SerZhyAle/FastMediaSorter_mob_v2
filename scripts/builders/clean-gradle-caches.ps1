# Gradle caches clean script (project-level)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path }

$ErrorActionPreference = "Stop"
. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

. "$PSScriptRoot\..\utils\agent-lock.ps1"
Enter-BuildLockOrExit -Reason "clean-gradle-caches.ps1"
try {

$projectRoot = Resolve-Path "$PSScriptRoot\..\..\"

Write-Host "Cleaning Gradle caches and build artifacts..." -ForegroundColor Cyan

$gradleWrapper = Join-Path $projectRoot "gradlew.bat"

Write-Host "Stopping Gradle daemons..." -ForegroundColor Gray
& $gradleWrapper --stop | Out-Null

$pathsToRemove = @(
    (Join-Path $projectRoot ".gradle"),
    (Join-Path $projectRoot "build"),
    (Join-Path $projectRoot "app_v2\build")
)

foreach ($path in $pathsToRemove) {
    if (Test-FmsFileDoPath -Path $path) {
        Write-Host "Removing: $path" -ForegroundColor Gray
        Remove-FmsFileDoItem -Path $path -Permanent -IgnoreErrors
    }
}

Write-Host "Running gradlew clean --no-build-cache..." -ForegroundColor Gray
& $gradleWrapper clean --no-build-cache

if ($LASTEXITCODE -ne 0) {
    Write-Host "Gradle clean failed with exit code $LASTEXITCODE" -ForegroundColor Red
    # CHECK-VERDICT 2.15: gradle 1 -> 1 (the step failed), any other non-zero code -> 2 (no verdict).
    if ($LASTEXITCODE -eq 1) { exit 1 }
    exit 2
}

Write-Host "Gradle cache cleanup completed." -ForegroundColor Green

}
finally {
    Exit-AgentLock -Name Build
}
