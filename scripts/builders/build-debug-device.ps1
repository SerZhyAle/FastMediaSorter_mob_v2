# Build, install, and launch debug build on connected device
# Version format: Y.YM.MDDH.Hmm (e.g., 2.62.0501.151)
#
# EXIT CODES
#   0 - built, installed and launched on the resolved device.
#   1 - gradle, adb install or adb launch failed, APK not found after a successful build, or no
#       unambiguous target device.
#   2 - could not verify: gradle or adb ended with a code other than 0 or 1.

param(
    # S3513: a debug build for device testing keeps the checked-in version, passed as
    # -Pfms.stableVersion=true, so its configuration-cache entry and its BuildConfig survive the next
    # run. Pass -AutoVersion for a build-time stamp; only `dav` and release carry one by default.
    [switch]$AutoVersion,

    # S3169: with a watch also paired the unqualified adb call resolves nothing and this script
    # used to report success anyway. ANDROID_SERIAL is the default so an exported serial works
    # without touching the call site.
    [string]$DeviceId = $env:ANDROID_SERIAL
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

. "$PSScriptRoot\..\utils\agent-lock.ps1"
. "$PSScriptRoot\..\utils\filedo-cli.ps1"
. "$PSScriptRoot\..\utils\project-paths.ps1"
Enter-BuildLockOrExit -Reason "build-debug-device.ps1" -Domain Build.Phone
try {

# ADB path
$adb = Get-ToolPath -Tool Adb

Write-Host "Building debug APK.." -ForegroundColor Cyan
if ($AutoVersion) {
    Write-Host "Mode: auto-versioned device build" -ForegroundColor Yellow
}
else {
    Write-Host "Mode: fast device build (stable Gradle version fields)" -ForegroundColor Yellow
}

# Start the Gradle build process (Debug only for speed)
# Note: Now builds 'standardDebug' flavor automatically
# Resolve paths relative to script location
$projectRoot = Resolve-Path "$PSScriptRoot\..\..\"
$gradlew = "$projectRoot\gradlew.bat"
$logDir = "$projectRoot\temp"

# Start the Gradle build process (Debug only for speed)
# Note: Now builds 'standardDebug' flavor automatically
$gradleArgs = @(
    ":app_v2:assembleStandardDebug",
    "-Pchaquopy.enabled=false",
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
& $gradlew @gradleArgs

if ($LASTEXITCODE -ne 0) {
    Write-Host "`nBuild Failed! Exiting..." -ForegroundColor Red
    # CHECK-VERDICT 2.15: gradle 1 -> 1 (the step failed), any other non-zero code -> 2 (no verdict).
    if ($LASTEXITCODE -eq 1) { exit 1 }
    exit 2
}

# Resolve actual APK path from AGP output metadata
$apkDir = Join-Path $projectRoot "app_v2\build\outputs\apk\standard\debug"
# S1972: one resolver for every builder - it selects by ABI from output-metadata.json
# and refuses to guess, where this block used to take element 0 and then the newest file.
. "$PSScriptRoot\..\utils\find-build-artifact.ps1"
$resolvedArtifact = Find-BuildArtifact -Dir $apkDir
$apkPath = if ($resolvedArtifact) { $resolvedArtifact.FullName } else { $null }

if (-not $apkPath -or -not (Test-FmsFileDoPath -Path $apkPath)) {
    Write-Host "Error: APK not found in $apkDir" -ForegroundColor Red
    exit 1
}

# Resolve the target device once, before anything is sent to it (S3169).
. "$PSScriptRoot\..\devtest\lib\target-device.ps1"
try {
    $targetSerial = Resolve-TargetDevice -Adb $adb -DeviceId $DeviceId
}
catch {
    Write-Host "Error: $($_.Exception.Message)" -ForegroundColor Red
    exit 1
}
$target = @('-s', $targetSerial)
Write-Host "`nTarget device: $targetSerial" -ForegroundColor Gray

# Wait for device
Write-Host "Waiting for device..." -ForegroundColor Yellow
& $adb @target wait-for-device

# Clear logcat before launching
Write-Host "Clearing logcat..." -ForegroundColor Cyan
& $adb @target logcat -c

# Install and launch the debug build (updated path with 'standard' flavor)
Write-Host "Installing and launching debug build..." -ForegroundColor Cyan
& $adb @target install -r -d $apkPath
if ($LASTEXITCODE -ne 0) {
    Write-Host "Install failed on $targetSerial (exit $LASTEXITCODE)." -ForegroundColor Red
    # CHECK-VERDICT 2.15: adb 1 -> 1 (the step failed), any other non-zero code -> 2 (no verdict).
    if ($LASTEXITCODE -eq 1) { exit 1 }
    exit 2
}
& $adb @target shell am start -n com.sza.fastmediasorter.debug/com.sza.fastmediasorter.ui.main.MainActivity
if ($LASTEXITCODE -ne 0) {
    Write-Host "Launch failed on $targetSerial (exit $LASTEXITCODE)." -ForegroundColor Red
    # CHECK-VERDICT 2.15: adb 1 -> 1 (the step failed), any other non-zero code -> 2 (no verdict).
    if ($LASTEXITCODE -eq 1) { exit 1 }
    exit 2
}

Write-Host "`nDebug build launched successfully on $targetSerial!" -ForegroundColor Green

# Copy to DOWNLOADS folder
$downloadsDir = "$projectRoot\DOWNLOADS"
if (!(Test-FmsFileDoPath -Path $downloadsDir)) {
    New-FmsFileDoItem -ItemType Directory -Path $downloadsDir | Out-Null
}
$destName = "FastMediaSorter_standard_debug.apk"
Copy-FmsFileDoItem -Source $apkPath -Destination "$downloadsDir\$destName" -Replace -Permanent
Write-Host "APK copied to $downloadsDir\$destName" -ForegroundColor Green

# Log build to journal
$journalPath = "$downloadsDir\builds_versions.lst"
$timestamp = Get-Date -Format "yyyy-MM-dd HH:mm:ss"
$logEntry = "$timestamp | standard-debug-device | $destName"
Add-FmsFileDoText -Path $journalPath -Value $logEntry
Write-Host "Build logged to journal" -ForegroundColor Gray

# S4679: record the build in the release ledger; the wrapper reports and never fails the build.
& "$PSScriptRoot\..\utils\log-release-ledger-build.ps1" -Package phone -Flavor standard -Kind debug -Version $versionName -Artifact "$downloadsDir\$destName"

& "$PSScriptRoot\..\utils\publish-artifact.ps1" -Path "$downloadsDir\$destName" -Name $destName

# Initializing log saving
if (!(Test-FmsFileDoPath -Path $logDir)) {
    New-FmsFileDoItem -ItemType Directory -Path $logDir | Out-Null
}
$timestamp = Get-Date -Format "yyyyMMdd_HHmmss"
$logFile = "$logDir\logcat_$timestamp.log"

# Capture the install-and-launch window the `logcat -c` above cleared for, then stop. S3297: the
# background stream this replaces was started after `am start`, so it never held the launch it was
# meant to record, and nothing ever stopped it.
. "$PSScriptRoot\..\devtest\lib\logcat-snapshot.ps1"
$snapshot = Save-DeviceLogcatSnapshot -Adb $adb -Serial $targetSerial -Path $logFile
if ($snapshot.Ok) {
    Write-Host "Logcat snapshot: $($snapshot.Lines) line(s) -> $($snapshot.Path)" -ForegroundColor Green
}
else {
    Write-Host "Logcat snapshot failed: $($snapshot.Message)" -ForegroundColor Yellow
}

}
finally {
    Exit-AgentLock -Name 'Build' -Domains @('Build.Phone')
}
