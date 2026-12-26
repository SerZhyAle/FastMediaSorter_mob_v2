param(
    [string] $VersionName,
    [int] $VersionCode
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

# Release build of the phone listing: the standard AAB + APK and the legacy AAB.
# Version format: Y.YM.MDDH.Hmm (e.g., 2.62.0501.151)
#
# Google Play serves the listing from TWO phone bundles: standard (Android 8+) and legacy (Android
# 7.0-7.1), which must ship in one release under one version name. The pair is therefore built here and
# not by the optional GitHub spectrum: a release that lost the second bundle would take the app away from
# every Android 7 device without any step failing.

Write-Host "Building release AAB pair + APK..." -ForegroundColor Cyan

$versionNameProvided = -not [string]::IsNullOrWhiteSpace($VersionName)
$versionCodeProvided = $VersionCode -gt 0
if ($versionNameProvided -xor $versionCodeProvided) {
    throw "Pass both -VersionName and -VersionCode together, or omit both for auto-versioning."
}

# S1873: one formula for the whole repository, and it travels as a build property - a build
# never writes build.gradle.kts, so the working tree stays clean and nothing has to revert it.
. "$PSScriptRoot\..\utils\build-version-stamp.ps1"

if ([string]::IsNullOrWhiteSpace($VersionName)) {
    $stamp = Get-BuildVersionStamp
    $versionName = $stamp.VersionName
    $versionCodeInt = $stamp.AppVersionCode
} else {
    $versionName = $VersionName.Trim()
    $versionCodeInt = $VersionCode
}

# Refuses a pin that is not a phone code, before anything is built.
$legacyVersionCodeInt = ConvertTo-LegacyVersionCode -AppVersionCode $versionCodeInt

Write-Host "Version: $versionName (standard code: $versionCodeInt, legacy code: $legacyVersionCodeInt)" -ForegroundColor Green

# Resolve paths relative to script location
$projectRoot = Resolve-Path "$PSScriptRoot\..\..\"
$gradlew = "$projectRoot\gradlew.bat"

# CRITICAL: pin CWD to $projectRoot for the duration of the gradle invocations.
# Gradle derives its project directory from CWD, not from gradlew.bat's path,
# so an inherited CWD (e.g. when a.ps1 delegates from the dev worktree to the
# release worktree) would silently build the wrong project. The previous
# "sibling fallback" search was a band-aid that hid exactly this bug - after
# the Push-Location below, outputs are guaranteed to be under $projectRoot.
# S3029: app_v2/libs/ is gitignored, so a release worktree carries no prebuilt native AAR until
# something fetches one. Gradle's verifyPrebuiltNativeAars does catch it, but only after the build
# has configured, where it reads as a broken build - the v2.60.9121.346 release lost a detour to
# exactly that. Asserted here, before the lock and before gradle, so the refusal names the cause.
& "$PSScriptRoot\..\ci\ensure-prebuilt-libs.ps1" -RepoRoot $projectRoot
if ($LASTEXITCODE -ne 0) {
    throw "Prebuilt native AARs are not ready (ensure-prebuilt-libs.ps1 exit $LASTEXITCODE) - see its output above."
}

. "$PSScriptRoot\..\utils\agent-lock.ps1"
. "$PSScriptRoot\..\utils\filedo-cli.ps1"
. "$PSScriptRoot\..\utils\project-paths.ps1"
Enter-BuildLockOrExit -Reason "build-aab-release.ps1" -Domain Build.Phone

Push-Location $projectRoot
try {

# S1873 / ADR-4: the version travels as a property, so the S2117 parity warning that used to sit
# here has nothing left to warn about - this script no longer writes either module's build file,
# and the checked-in constants it would compare are untouched by the run.

# Start the Gradle build process for AAB (Release with R8 optimizations)
Write-Host "Running: gradlew bundleStandardRelease" -ForegroundColor Yellow
& $gradlew :app_v2:bundleStandardRelease "-Pfms.versionCode=$versionCodeInt" "-Pfms.versionName=$versionName" "-Pchaquopy.enabled=false" --configuration-cache

if ($LASTEXITCODE -ne 0) {
    Write-Host "`nAAB Build Failed! Exiting..." -ForegroundColor Red
    # CHECK-VERDICT 2.15: gradle 1 -> 1 (the step failed), any other non-zero code -> 2 (no verdict).
    if ($LASTEXITCODE -eq 1) { exit 1 }
    exit 2
}

Write-Host "`nAAB Build Successful!" -ForegroundColor Green

# A separate invocation, so two R8 runs never share one daemon's memory. The same phone pin: the build
# file turns it into the legacy code itself.
Write-Host "Running: gradlew bundleLegacyRelease" -ForegroundColor Yellow
& $gradlew :app_v2:bundleLegacyRelease "-Pfms.versionCode=$versionCodeInt" "-Pfms.versionName=$versionName" "-Pchaquopy.enabled=false" --configuration-cache

if ($LASTEXITCODE -ne 0) {
    Write-Host "`nLegacy AAB Build Failed! Exiting..." -ForegroundColor Red
    # CHECK-VERDICT 2.15: gradle 1 -> 1 (the step failed), any other non-zero code -> 2 (no verdict).
    if ($LASTEXITCODE -eq 1) { exit 1 }
    exit 2
}

Write-Host "`nLegacy AAB Build Successful!" -ForegroundColor Green

# Build APK as well
Write-Host "Running: gradlew assembleStandardRelease" -ForegroundColor Yellow
& $gradlew :app_v2:assembleStandardRelease "-Pfms.versionCode=$versionCodeInt" "-Pfms.versionName=$versionName" "-Pchaquopy.enabled=false" --configuration-cache

if ($LASTEXITCODE -ne 0) {
    Write-Host "`nAPK Build Failed! Exiting..." -ForegroundColor Red
    # CHECK-VERDICT 2.15: gradle 1 -> 1 (the step failed), any other non-zero code -> 2 (no verdict).
    if ($LASTEXITCODE -eq 1) { exit 1 }
    exit 2
}

Write-Host "`nAPK Build Successful!" -ForegroundColor Green

# Find the AAB file. With CWD pinned to $projectRoot above, Gradle writes
# outputs deterministically under $projectRoot/app_v2/build/outputs/.
# A missing file here is a hard error, not a hint to search elsewhere.
$aabDir = Join-Path $projectRoot "app_v2\build\outputs\bundle\standardRelease"
$aabPath = Get-FmsFileDoChildItem -Path $aabDir -Filter *.aab -ErrorAction SilentlyContinue -File | Sort-Object LastWriteTime -Descending | Select-Object -First 1

if (-not $aabPath) {
    Write-Host "Error: AAB not found in $aabDir" -ForegroundColor Red
    Write-Host "  Gradle reported success but produced no AAB at the expected path." -ForegroundColor Red
    Write-Host "  This usually means CWD/project-dir mismatch - check gradle invocation." -ForegroundColor Red
    exit 1
}

Write-Host "AAB location: $($aabPath.FullName)" -ForegroundColor Green

# The legacy bundle is held to more than "a file is there": Play refuses a mixed pair only after both
# uploads, so the count, the name and the code are settled here.
$legacyAabDir = Join-Path $projectRoot "app_v2\build\outputs\bundle\legacyRelease"
$legacyAabs = @(Get-FmsFileDoChildItem -Path $legacyAabDir -Filter *.aab -ErrorAction SilentlyContinue -File)
if ($legacyAabs.Count -ne 1) {
    Write-Host "Error: expected exactly one legacy AAB in $legacyAabDir, found $($legacyAabs.Count)." -ForegroundColor Red
    Write-Host "  A phone release without it removes the app from Android 7 devices, so nothing is delivered." -ForegroundColor Red
    exit 1
}
$legacyAabPath = $legacyAabs[0]
$pairProblems = @()
foreach ($expectation in @(
        @{ Flavor = 'standard'; Code = $versionCodeInt },
        @{ Flavor = 'legacy'; Code = $legacyVersionCodeInt })) {
    $packaged = Get-ReleaseArtifactVersion -ProjectRoot $projectRoot -Flavor $expectation.Flavor
    if (-not $packaged) {
        $pairProblems += "$($expectation.Flavor): no readable output-metadata.json in $((Get-ReleaseMetadataCandidate -ProjectRoot $projectRoot -Flavor $expectation.Flavor) -join ', ')"
        continue
    }
    # The build appends an edition label to the name; the stamped part is what one release shares.
    if (($packaged.VersionName -split '-', 2)[0] -ne $versionName) {
        $pairProblems += "$($expectation.Flavor): packaged versionName $($packaged.VersionName), this release is $versionName"
    }
    if ($packaged.VersionCode -ne $expectation.Code) {
        $pairProblems += "$($expectation.Flavor): packaged versionCode $($packaged.VersionCode), expected $($expectation.Code)"
    }
}
if ($pairProblems.Count -gt 0) {
    Write-Host "Error: the two phone bundles do not belong to one release:" -ForegroundColor Red
    $pairProblems | ForEach-Object { Write-Host "  $_" -ForegroundColor Red }
    exit 1
}
Write-Host "Legacy AAB location: $($legacyAabPath.FullName)" -ForegroundColor Green

# Copy AAB to DOWNLOADS folder
$downloadsDir = Join-Path $projectRoot "DOWNLOADS"
if (-not (Test-FmsFileDoPath -Path $downloadsDir)) {
    New-FmsFileDoItem -Path $downloadsDir -ItemType Directory | Out-Null
}

$destAabPath = Join-Path $downloadsDir "FastMediaSorter_standard_release.aab"
Copy-FmsFileDoItem -Source $aabPath.FullName -Destination $destAabPath -Replace -Permanent
Write-Host "AAB copied to $destAabPath" -ForegroundColor Green

$destLegacyAabPath = Join-Path $downloadsDir "FastMediaSorter_legacy_release.aab"
Copy-FmsFileDoItem -Source $legacyAabPath.FullName -Destination $destLegacyAabPath -Replace -Permanent
Write-Host "Legacy AAB copied to $destLegacyAabPath" -ForegroundColor Green

# Get AAB file size
$aabSize = [math]::Round($aabPath.Length / 1MB, 2)
$legacyAabSize = [math]::Round($legacyAabPath.Length / 1MB, 2)
Write-Host "AAB size: $aabSize MB, legacy AAB size: $legacyAabSize MB" -ForegroundColor Cyan

# Find the APK file (same CWD guarantee as for AAB above).
$apkDir = Join-Path $projectRoot "app_v2\build\outputs\apk\standard\release"
$apkPath = Get-FmsFileDoChildItem -Path $apkDir -Filter *.apk -ErrorAction SilentlyContinue -File | Sort-Object LastWriteTime -Descending | Select-Object -First 1

if (-not $apkPath) {
    Write-Host "Warning: APK not found in $apkDir" -ForegroundColor Yellow
} else {
    Write-Host "APK location: $($apkPath.FullName)" -ForegroundColor Green
    $destApkPath = Join-Path $downloadsDir "FastMediaSorter_standard_release.apk"
    Copy-FmsFileDoItem -Source $apkPath.FullName -Destination $destApkPath -Replace -Permanent
    Write-Host "APK copied to $destApkPath" -ForegroundColor Green
    $apkSize = [math]::Round($apkPath.Length / 1MB, 2)
    Write-Host "APK size: $apkSize MB" -ForegroundColor Cyan
}

# Retain the deobfuscation payload for this release (S1695). Extracted from the
# bundle rather than from build/outputs, because the .aab is byte-for-byte what
# ships, so the archived mapping cannot drift from the release it describes.
# Non-blocking by design: the bundle is already built and good at this point, so
# an archive problem must not destroy a valid release. The pre-release gate
# (assert-deobfuscation-retained.ps1) catches a miss before the next release.
$retainScript = Join-Path $projectRoot "scripts\release\retain-deobfuscation.ps1"
if (Test-FmsFileDoPath $retainScript) {
    foreach ($retained in @(
            @{ Variant = 'standard'; Code = $versionCodeInt; Bundle = $aabPath.FullName },
            @{ Variant = 'legacy'; Code = $legacyVersionCodeInt; Bundle = $legacyAabPath.FullName })) {
        Write-Host "Retaining $($retained.Variant) deobfuscation artifacts (versionCode=$($retained.Code)).." -ForegroundColor Yellow
        & $retainScript -Variant $retained.Variant -VersionCode $retained.Code -VersionName $versionName -Bundle $retained.Bundle
        if ($LASTEXITCODE -ne 0) {
            Write-Host "Warning: $($retained.Variant) deobfuscation retention failed (exit $LASTEXITCODE) - resolve before the next release, the pre-release gate will refuse it." -ForegroundColor Yellow
        } else {
            Write-Host "$($retained.Variant) deobfuscation artifacts retained." -ForegroundColor Green
        }
    }
} else {
    Write-Host "Note: retention script not found at $retainScript - skipping retention step." -ForegroundColor DarkGray
}

# The APK is optional here - an AAB-only run still has to deliver - and only the APK is sideloadable,
# so it is the one that goes to the Commander folder and the Commander half is skipped without it.
$hasApk = $destApkPath -and (Test-FmsFileDoPath -Path $destApkPath)
$deliverables = @($destAabPath, $destLegacyAabPath)
if ($hasApk) { $deliverables += $destApkPath }

& "$PSScriptRoot\..\utils\publish-artifact.ps1" `
    -Path $deliverables -CommanderPath $destApkPath -NoCommander:(-not $hasApk)

# Generate fastlane changelogs for IzzyOnDroid / F-Droid (S0215 Phase 04).
# Non-blocking - warnings on failure; does not abort the release flow.
$changelogScript = Join-Path $projectRoot "scripts\release\gen_fastlane_changelog.ps1"
if (Test-FmsFileDoPath $changelogScript) {
    Write-Host "Generating fastlane changelogs (versionCode=$versionCodeInt)..." -ForegroundColor Yellow
    & $changelogScript -VersionCode $versionCodeInt 2>&1 | ForEach-Object { Write-Host $_ }
    if ($LASTEXITCODE -ne 0) {
        Write-Host "Warning: fastlane changelog generation failed - F-Droid changelogs not updated." -ForegroundColor Yellow
    } else {
        Write-Host "Fastlane changelogs generated." -ForegroundColor Green
    }
} else {
    Write-Host "Note: gen_fastlane_changelog.ps1 not found - skipping F-Droid changelog step." -ForegroundColor DarkGray
}

# Log to builds journal
$journalPath = Join-Path $downloadsDir "builds_versions.lst"
$apkSizeStr = if ($apkPath) { ", APK: $apkSize MB" } else { "" }
$buildInfo = "AAB+APK Release - $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') - AAB: $aabSize MB, legacy AAB: $legacyAabSize MB$apkSizeStr - Version: $versionName"
Add-FmsFileDoText -Path $journalPath -Value $buildInfo
Write-Host "Build logged to journal" -ForegroundColor Cyan

# S4679: record the build in the release ledger; the wrapper reports and never fails the build.
& "$PSScriptRoot\..\utils\log-release-ledger-build.ps1" -Package phone -Flavor standard -Kind release -Version $versionName -Artifact "$destAabPath"
& "$PSScriptRoot\..\utils\log-release-ledger-build.ps1" -Package phone -Flavor legacy -Kind release -Version $versionName -Artifact "$destLegacyAabPath"

Write-Host "`nAAB pair + APK build complete!" -ForegroundColor Green
Write-Host "Ready for upload to Google Play Console" -ForegroundColor Cyan

}
finally {
    Pop-Location
    Exit-AgentLock -Name 'Build' -Domains @('Build.Phone')
}
