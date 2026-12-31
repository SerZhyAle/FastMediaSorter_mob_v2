# Quick debug build script for Wear OS
# Version format: Y.YM.MDDH.Hmm - byte-identical to app_v2. Both versionCodes are nine digits of
# yyMMddHH plus a separator digit the phone and the watch partition between them - phone 0..5,
# watch 6..9 (S2721) - so the two never collide under the shared applicationId (S1681). A release
# stamps both modules from one timestamp via
# scripts/release/build-release-spectrum.ps1; this script stamps only its own debug artifact.

param(
    # The wear debug APK is a sideload DISTRIBUTION artifact - it is copied to DOWNLOADS and to
    # Google Drive and installed on the watch by hand - so it must carry the real build timestamp
    # by default (S1816). Frozen versions belong to the compile-only fast checks (fw/fwr/fwu) that
    # produce no APK. Without a stamp two watch builds separated by any amount of code change
    # report one identical versionName, and the device cannot say which one it is running.
    # Pass -AutoVersion:$false to opt back into the checked-in frozen version when
    # configuration-cache reuse matters more than a fresh version.
    [switch]$AutoVersion = $true,

    # S2090: which watch variant to build. 'standard' mirrors what ships and stays the default;
    # 'noLegal' is the sideload variant.
    [ValidateSet('standard', 'noLegal')]
    [string]$Flavor = 'standard',

    # S3368: which build type to assemble. 'debug' stays the default - the sideload distribution
    # artifact. 'release' exists for verification builds that must see what AGP packages only into
    # a release artifact (a baseline profile, for one); a release build is never copied to
    # DOWNLOADS, journalled or published - it prints its location and stops.
    [ValidateSet('debug', 'release')]
    [string]$BuildType = 'debug',

    # Installs the exact APK just built through the watch-aware ADB wrapper. A caller must select
    # the watch with -DeviceId when more than one online device exists.
    [switch]$Install,
    [string]$DeviceId
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

. "$PSScriptRoot\..\utils\agent-lock.ps1"
. "$PSScriptRoot\..\utils\filedo-cli.ps1"
. "$PSScriptRoot\..\utils\project-paths.ps1"
Enter-BuildLockOrExit -Reason "build-wear-debug.PS1" -Domain Build.Wear
try {

# AGP capitalises the flavor inside a task name and lower-cases it inside an output path.
$taskFlavor = $Flavor.Substring(0, 1).ToUpperInvariant() + $Flavor.Substring(1)
$taskType = $BuildType.Substring(0, 1).ToUpperInvariant() + $BuildType.Substring(1)

Write-Host "Building Wear OS $BuildType APK [$Flavor].." -ForegroundColor Cyan

# Start the Gradle build process.
$gradleArgs = @(":wear:assemble${taskFlavor}${taskType}", "--configuration-cache")
. "$PSScriptRoot\..\utils\build-version-stamp.ps1"
if ($AutoVersion) {
    # Taken from the shared derivation, never written out here: Play refuses two artifacts
    # repeating a versionCode under one applicationId, and the watch's separator digit is what
    # keeps it clear of every phone code. assert-module-version-parity.ps1 guards the checked-in
    # pair; this override is per-invocation and invisible to it.
    $stamp = Get-BuildVersionStamp
    $versionCodeInt = $stamp.WearVersionCode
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
    Write-Host "Mode: frozen-version build (-AutoVersion:`$false, config-cache reuse)" -ForegroundColor Yellow
}

& "$PSScriptRoot\..\..\gradlew.bat" @gradleArgs

if ($LASTEXITCODE -ne 0) {
    Write-Host "`nBuild Failed! Exiting..." -ForegroundColor Red
    # CHECK-VERDICT 2.15: gradle 1 -> 1 (the step failed), any other non-zero code -> 2 (no verdict).
    if ($LASTEXITCODE -eq 1) { exit 1 }
    exit 2
}

Write-Host "`nBuild Successful!" -ForegroundColor Green

# Copy to DOWNLOADS folder
$projectRoot = Resolve-Path "$PSScriptRoot\..\..\"
$downloadsDir = "$projectRoot\DOWNLOADS"

# Resolve the built APK path from AGP output metadata.
$apkDir = Join-Path $projectRoot "wear\build\outputs\apk\$Flavor\$BuildType"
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

if ($Install) {
    $adbCli = Join-Path $PSScriptRoot '..\devtest\adb.ps1'
    & $adbCli install -Module wear -Flavor $Flavor -Apk $apkPath -DeviceId $DeviceId
    if ($LASTEXITCODE -ne 0) {
        Write-Host "Wear APK install failed. Build artifact remains at: $apkPath" -ForegroundColor Red
        exit $LASTEXITCODE
    }
}

# The distribution path below is the debug artifact's alone: DOWNLOADS, the journal and the
# Commander publish exist so a human can sideload the watch build. A release verification build
# is judged where it lies and never distributed from here (S3368).
if ($BuildType -eq 'debug') {

if (!(Test-FmsFileDoPath -Path $downloadsDir)) {
    New-FmsFileDoItem -ItemType Directory -Path $downloadsDir | Out-Null
}
$destName = "FastMediaSorter_wear_debug.apk"
# Judge what was produced, not what was intended. A packaging path that lost its version
# property still writes a fresh file - only the artifact's own metadata shows that the
# version inside it belongs to an older build (S1873). Checked before the copy, because the
# copy is what puts it in DOWNLOADS and on Google Drive.
if ($AutoVersion) {
    & (Join-Path $PSScriptRoot "..\quality\assert-artifact-version-fresh.ps1") -Path $apkDir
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
$logEntry = "$timestamp | wear-debug | $destName"
Add-FmsFileDoText -Path $journalPath -Value $logEntry
Write-Host "Build logged to journal" -ForegroundColor Gray

# S4679: record the build in the release ledger; the wrapper reports and never fails the build.
& "$PSScriptRoot\..\utils\log-release-ledger-build.ps1" -Package wear -Flavor $Flavor.ToLowerInvariant() -Kind debug -Version $versionName -Artifact "$downloadsDir\$destName"

# The watch APK reaches the Commander folder too, unlike its five siblings that mirror to Drive
# alone: it is the one debug artifact routinely sideloaded from there onto a paired watch.
& "$PSScriptRoot\..\utils\publish-artifact.ps1" -Path "$downloadsDir\$destName" -Name $destName

}

}
finally {
    Exit-AgentLock -Name 'Build' -Domains @('Build.Wear')
}
