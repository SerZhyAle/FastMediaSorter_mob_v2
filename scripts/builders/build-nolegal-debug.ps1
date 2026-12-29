# Build NoLegal Debug APK
# S0156: noLegal = standard + VR + sideload-only capabilities (single universal APK).
# Installs on any Android device (4 ABIs); OpenXR bridge compiled for arm64-v8a only.
# Version format: Y.YM.MDDH.Hmm (e.g., 2.62.0501.151)

param(
    # noLegal debug is a sideload DISTRIBUTION artifact (installed via `ivn`), so it must
    # carry the real build timestamp by default. Frozen versions belong to compile-only fast
    # checks (fk/fc/fr/fu) that produce no APK. Pass -AutoVersion:$false to opt into the
    # frozen default when config-cache reuse matters more than a fresh version.
    [switch]$AutoVersion = $true,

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
Enter-BuildLockOrExit -Reason "build-nolegal-debug.ps1" -Domain Build.Phone
try {

Write-Host "Building NoLegal Debug APK.." -ForegroundColor Cyan
Write-Host "Features: Standard runtime + sideload-only extras (NewPipe, etc.)" -ForegroundColor Yellow
Write-Host "Distribution: ADB sideload only - not for any public store." -ForegroundColor Magenta
if ($AutoVersion) {
    Write-Host "Mode: auto-versioned sideload artifact build" -ForegroundColor Yellow
}
else {
    Write-Host "Mode: frozen-version sideload build (-AutoVersion:`$false, config-cache reuse)" -ForegroundColor Yellow
}

# Resolve paths relative to script location
$projectRoot = Resolve-Path "$PSScriptRoot\..\..\"
$gradlew = "$projectRoot\gradlew.bat"

# Clean stale Gradle CMake .tmp files that cause "Access is denied" lock errors.
# These are left behind when a previous build is aborted; new builds cannot hash them.
$cxxDebugDir = Join-Path $projectRoot "app_v2\build\intermediates\cxx\Debug"
if (Test-FmsFileDoPath $cxxDebugDir) {
    $tmpFiles = @(Get-FmsFileDoChildItem -Path $cxxDebugDir -Recurse -Filter "*.tmp" -ErrorAction SilentlyContinue -File)
    foreach ($f in $tmpFiles) {
        Remove-FmsFileDoItem -Path $f.FullName -Permanent -IgnoreErrors
        if (-not (Test-FmsFileDoPath $f.FullName)) {
            Write-Host "  Cleaned stale lock: $($f.Name)" -ForegroundColor DarkGray
        }
    }
}

# Start the Gradle build process.
# --no-configuration-cache: Chaquopy 17.x is not configuration-cache-compatible (S0175).
# -Pchaquopy.enabled=true: noLegal flavor REQUIRES the Chaquopy Python runtime.
#   Passing the flag explicitly removes the dependency on a machine-local
#   `chaquopy.enabled=true` line in `local.properties` (which is gitignored and
#   may be commented out / absent on a fresh checkout).
# S1972: no -Pfms.abiSplits here, and it cannot be added. The two mechanisms are mutually exclusive
# for this flavor: AGP refuses ndk.abiFilters alongside splits.abi, while Chaquopy refuses their
# ABSENCE - "Variant 'noLegalDebug': Chaquopy requires ndk.abiFilters", measured 2026-08-26. So
# noLegal keeps its single arm64-v8a APK, which is what the owner ruled for on 2026-08-23 anyway;
# the emulator variant this ticket hoped to hand back is not expressible while Chaquopy is in the
# build. The other flavors, which build with -Pchaquopy.enabled=false, are split normally.
$gradleArgs = @(
    ":app_v2:assembleNoLegalDebug",
    "-Pchaquopy.enabled=true",
    "--no-configuration-cache"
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
    # S3513: without the flag the in-build stamp still moved the version every minute.
    $gradleArgs += "-Pfms.stableVersion=true"
}
& $gradlew @gradleArgs

if ($LASTEXITCODE -ne 0) {
    Write-Host "`nBuild Failed! Exiting..." -ForegroundColor Red
    # CHECK-VERDICT 2.15: gradle 1 -> 1 (the step failed), any other non-zero code -> 2 (no verdict).
    if ($LASTEXITCODE -eq 1) { exit 1 }
    exit 2
}

Write-Host "`nBuild Successful!" -ForegroundColor Green

# Resolve actual APK path from AGP output metadata
$apkDir = Join-Path $projectRoot "app_v2\build\outputs\apk\noLegal\debug"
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
Write-Host "Package name: com.sza.fastmediasorter.debug" -ForegroundColor Cyan

# Copy to DOWNLOADS folder
$downloadsDir = "$projectRoot\DOWNLOADS"
if (!(Test-FmsFileDoPath -Path $downloadsDir)) {
    New-FmsFileDoItem -ItemType Directory -Path $downloadsDir | Out-Null
}
$destName = "FastMediaSorter_nolegal_debug.apk"
# Judge what was produced, not what was intended. A packaging path that lost its version
# property still writes a fresh file - only the artifact's own metadata shows that the
# version inside it belongs to an older build (S1873). Checked before the copy, because the
# copy is what puts it in DOWNLOADS and on Google Drive.
if ($AutoVersion) {
    & (Join-Path $PSScriptRoot "..\quality\assert-artifact-version-fresh.ps1") -Path $apkPath
    if ($LASTEXITCODE -eq 1) {
        Write-Host "Refusing to distribute an artifact whose version is not its own." -ForegroundColor Red
        exit 1
    }
}

Copy-FmsFileDoItem -Source $apkPath -Destination "$downloadsDir\$destName" -Replace -Permanent
Write-Host "APK copied to $downloadsDir\$destName" -ForegroundColor Green

# Log build to journal
$journalPath = "$downloadsDir\builds_versions.lst"
$timestamp = Get-Date -Format "yyyy-MM-dd HH:mm:ss"
$logEntry = "$timestamp | nolegal-debug | $destName"
Add-FmsFileDoText -Path $journalPath -Value $logEntry
Write-Host "Build logged to journal" -ForegroundColor Gray

# S4679: record the build in the release ledger; the wrapper reports and never fails the build.
& "$PSScriptRoot\..\utils\log-release-ledger-build.ps1" -Package phone -Flavor nolegal -Kind debug -Version $versionName -Artifact "$downloadsDir\$destName"

& "$PSScriptRoot\..\utils\publish-artifact.ps1" -Path "$downloadsDir\$destName" -Name $destName -VersionStamp $(if ($AutoVersion) { $versionName })

}
finally {
    Exit-AgentLock -Name 'Build' -Domains @('Build.Phone')
}
