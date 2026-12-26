# Build Legacy Release APK
# Version format: Y.YM.MDDH.Hmm (e.g., 2.62.0501.151)
#
# Exit codes:
#   0 - the APK was built and located
#   1 - gradle failed, the APK was not found, or the build lock was refused
#   2 - the wait for the build lock timed out, or gradle ended with a code other than 0 or 1 (no verdict)
#   3 - no usable JDK, so gradle was never started

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

. "$PSScriptRoot\..\utils\agent-lock.ps1"
. "$PSScriptRoot\..\utils\filedo-cli.ps1"
. "$PSScriptRoot\..\utils\project-paths.ps1"
Enter-BuildLockOrExit -Reason "build-legacy-release.ps1" -Domain Build.Phone
try {

Write-Host "Building Legacy Release APK (auto-versioned)..." -ForegroundColor Cyan
Write-Host "Features: Full (Android 7.0+ compatibility)" -ForegroundColor Yellow

# S1873: one formula for the whole repository, and it travels as a build property - a build
# never writes build.gradle.kts, so the working tree stays clean and nothing has to revert it.
. "$PSScriptRoot\..\utils\build-version-stamp.ps1"
$stamp = Get-BuildVersionStamp
$versionName = $stamp.VersionName
$versionCodeInt = $stamp.AppVersionCode

Write-Host "Version: $versionName (code: $versionCodeInt)" -ForegroundColor Green

# Start the Gradle build process (Release with R8 optimizations)
# Resolve paths relative to script location
$projectRoot = Resolve-Path "$PSScriptRoot\..\..\"
$gradlew = "$projectRoot\gradlew.bat"

# Start the Gradle build process (Release with R8 optimizations)
& $gradlew :app_v2:assembleLegacyRelease "-Pfms.versionCode=$versionCodeInt" "-Pfms.versionName=$versionName" "-Pchaquopy.enabled=false" --configuration-cache

if ($LASTEXITCODE -ne 0) {
    Write-Host "`nBuild Failed! Exiting..." -ForegroundColor Red
    # CHECK-VERDICT 2.15: gradle 1 -> 1 (the step failed), any other non-zero code -> 2 (no verdict).
    if ($LASTEXITCODE -eq 1) { exit 1 }
    exit 2
}

Write-Host "`nBuild Successful!" -ForegroundColor Green

# Resolve actual APK path from AGP output metadata
$apkDir = Join-Path $projectRoot "app_v2\build\outputs\apk\legacy\release"
# S1972: one resolver for every builder - it selects by ABI from output-metadata.json
# and refuses to guess, where this block used to take element 0 and then the newest file.
. "$PSScriptRoot\..\utils\find-build-artifact.ps1"
$resolvedArtifact = Find-BuildArtifact -Dir $apkDir
$apkPath = if ($resolvedArtifact) { $resolvedArtifact.FullName } else { $null }

if (-not $apkPath -or -not (Test-FmsFileDoPath -Path $apkPath)) {
    Write-Host "Error: APK not found in $apkDir" -ForegroundColor Red
    exit 1
}

Write-Host "APK location: $apkPath" -ForegroundColor Cyan
Write-Host "Package name: com.sza.fastmediasorter" -ForegroundColor Cyan
Write-Host "Min Android: API 24 (Android 7.0)" -ForegroundColor Yellow

# Copy to DOWNLOADS folder
$downloadsDir = "$projectRoot\DOWNLOADS"
if (!(Test-FmsFileDoPath -Path $downloadsDir)) {
    New-FmsFileDoItem -ItemType Directory -Path $downloadsDir | Out-Null
}
$destName = "FastMediaSorter_legacy_release.apk"
Copy-FmsFileDoItem -Source $apkPath -Destination "$downloadsDir\$destName" -Replace -Permanent
Write-Host "APK copied to $downloadsDir\$destName" -ForegroundColor Green

# Log build to journal
$journalPath = "$downloadsDir\builds_versions.lst"
$timestamp = Get-Date -Format "yyyy-MM-dd HH:mm:ss"
$logEntry = "$timestamp | legacy-release | $destName"
Add-FmsFileDoText -Path $journalPath -Value $logEntry
Write-Host "Build logged to journal" -ForegroundColor Gray

# S4679: record the build in the release ledger; the wrapper reports and never fails the build.
& "$PSScriptRoot\..\utils\log-release-ledger-build.ps1" -Package phone -Flavor legacy -Kind release -Version $versionName -Artifact "$downloadsDir\$destName"

& "$PSScriptRoot\..\utils\publish-artifact.ps1" -Path "$downloadsDir\$destName" -Name $destName
}
finally {
    Exit-AgentLock -Name 'Build' -Domains @('Build.Phone')
}
