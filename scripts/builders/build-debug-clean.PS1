# Quick debug build script with CLEAN BUILD; -AutoVersion stamps the build time into the version.
# Version format: Y.YM.MDDH.Hmm (e.g., 2.62.0501.151 for 2026/02/05 01:51)

param(
    [switch]$SkipZip,
    # S3513: a debug build for device testing keeps the checked-in version, passed as
    # -Pfms.stableVersion=true, so its configuration-cache entry and its BuildConfig survive the next
    # run. Pass -AutoVersion for a build-time stamp; only `dav` and release carry one by default.
    [switch]$AutoVersion,

    # S1972: which slice of the split debug build to report and copy. Empty means "ask the connected
    # device", which is the right answer whenever exactly one is attached; name it explicitly when
    # several are, or when building for a device that is not plugged in.
    [string]$Abi = ''
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

. "$PSScriptRoot\..\utils\agent-lock.ps1"
. "$PSScriptRoot\..\utils\filedo-cli.ps1"
. "$PSScriptRoot\..\utils\project-paths.ps1"
Enter-BuildLockOrExit -Reason "build-debug-clean.PS1" -Domain Build.Phone
try {

Write-Host "Cleaning caches and building debug APK.." -ForegroundColor Cyan
if ($AutoVersion) {
    Write-Host "Mode: auto-versioned artifact build" -ForegroundColor Yellow
}
else {
    Write-Host "Mode: clean fast build (stable Gradle version fields)" -ForegroundColor Yellow
}

# Define paths
$projectRoot = Resolve-Path "$PSScriptRoot\..\..\"

# --- CLEANING CACHES ---
Write-Host "Cleaning project..." -ForegroundColor Yellow

# Remove build directories manually for thorough clean
$appBuild = Join-Path $projectRoot "app_v2\build"
if (Test-FmsFileDoPath $appBuild) {
    Write-Host "Removing app_v2\build..." -ForegroundColor Gray
    Remove-FmsFileDoItem -Path $appBuild -Permanent -IgnoreErrors
}

$rootBuild = Join-Path $projectRoot "build"
if (Test-FmsFileDoPath $rootBuild) {
    Write-Host "Removing root build..." -ForegroundColor Gray
    Remove-FmsFileDoItem -Path $rootBuild -Permanent -IgnoreErrors
}

# Run Gradle Clean with no build cache
Write-Host "Running gradlew clean..." -ForegroundColor Gray
& "$projectRoot\gradlew.bat" clean --no-build-cache

if ($LASTEXITCODE -ne 0) {
    Write-Host "`nClean Failed! Exiting..." -ForegroundColor Red
    # CHECK-VERDICT 2.15: gradle 1 -> 1 (the step failed), any other non-zero code -> 2 (no verdict).
    if ($LASTEXITCODE -eq 1) { exit 1 }
    exit 2
}
# -----------------------

# Start the Gradle build process (Debug only for speed)
Write-Host "Starting build (no cache)..." -ForegroundColor Yellow
# Using --no-build-cache to force recompilation
$gradleArgs = @(
    ":app_v2:assembleStandardDebug",
    "-Pfms.abiSplits=true",
    "-Pchaquopy.enabled=false",
    "--no-build-cache",
    "--configuration-cache"
)
. "$PSScriptRoot\..\utils\build-version-stamp.ps1"
if ($AutoVersion) {
    $stamp = Get-BuildVersionStamp
    $versionCodeInt = $stamp.AppVersionCode
    $versionName = $stamp.VersionName
    Write-Host "Version override: $versionName (code: $versionCodeInt)" -ForegroundColor Green
    $gradleArgs += @(
        "-Pfms.versionCode=$versionCodeInt",
        "-Pfms.versionName=$versionName"
    )
}
else {
    $gradleArgs += "-Pfms.stableVersion=true"
}
& "$projectRoot\gradlew.bat" @gradleArgs

if ($LASTEXITCODE -ne 0) {
    Write-Host "`nBuild Failed! Exiting..." -ForegroundColor Red
    # CHECK-VERDICT 2.15: gradle 1 -> 1 (the step failed), any other non-zero code -> 2 (no verdict).
    if ($LASTEXITCODE -eq 1) { exit 1 }
    exit 2
}

Write-Host "`nBuild Successful!" -ForegroundColor Green

# Copy to DOWNLOADS folder
$downloadsDir = "$projectRoot\DOWNLOADS"

# Resolve the built APK path from AGP output metadata.
$apkDir = Join-Path $projectRoot "app_v2\build\outputs\apk\standard\debug"
# S1972: one resolver for every builder - it selects by ABI from output-metadata.json
# and refuses to guess, where this block used to take element 0 and then the newest file.
. "$PSScriptRoot\..\utils\find-build-artifact.ps1"
. "$PSScriptRoot\..\utils\get-device-abi.ps1"
# arm64-v8a is the fallback, not a guess: adb refuses the property read whenever more than one
# device is online, which is this repo's normal state (phone + watch + emulator, S1986), and the
# phone is the thing a debug APK is built for. Pass -Abi x86_64 to take the emulator slice.
$wantedAbi = if ($Abi) { $Abi } else { Get-TargetDeviceAbi -Fallback 'arm64-v8a' }
try {
    $resolvedArtifact = Find-BuildArtifact -Dir $apkDir -Abi $wantedAbi
}
catch {
    Write-Host "Error: $($_.Exception.Message)" -ForegroundColor Red
    exit 1
}
$apkPath = if ($resolvedArtifact) { $resolvedArtifact.FullName } else { $null }

if (-not $apkPath -or -not (Test-FmsFileDoPath -Path $apkPath)) {
    Write-Host "Error: APK not found in $apkDir" -ForegroundColor Red
    exit 1
}

Write-Host "APK location: $apkPath" -ForegroundColor Cyan

if (!(Test-FmsFileDoPath -Path $downloadsDir)) {
    New-FmsFileDoItem -ItemType Directory -Path $downloadsDir | Out-Null
}
$destName = "FastMediaSorter_standard_debug.apk"
Copy-FmsFileDoItem -Source $apkPath -Destination "$downloadsDir\$destName" -Replace -Permanent
Write-Host "APK copied to $downloadsDir\$destName" -ForegroundColor Green

# Log build to journal
$journalPath = "$downloadsDir\builds_versions.lst"
$timestamp = Get-Date -Format "yyyy-MM-dd HH:mm:ss"
$logEntry = "$timestamp | standard-debug-clean | $destName"
Add-FmsFileDoText -Path $journalPath -Value $logEntry
Write-Host "Build logged to journal" -ForegroundColor Gray

# S4679: record the build in the release ledger; the wrapper reports and never fails the build.
& "$PSScriptRoot\..\utils\log-release-ledger-build.ps1" -Package phone -Flavor standard -Kind debug -Version $versionName -Artifact "$downloadsDir\$destName"

& "$PSScriptRoot\..\utils\publish-artifact.ps1" -Path "$downloadsDir\$destName" -Name $destName -NoCommander -NoZip:$SkipZip

}
finally {
    Exit-AgentLock -Name 'Build' -Domains @('Build.Phone')
}
