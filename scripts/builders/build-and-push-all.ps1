# Master Build and Push Script
# Builds ALL flavors (Standard, Lite, Photos, Legacy, VR, noLegal) in both Debug and Release modes
# Also builds Wear OS (Debug + Release)
# Copies artifacts to DOWNLOADS folder
# Commits and pushes to git only when asked - see -Push below.
#
# Exit codes:
#   0 - every artifact built (and, with -Push, the commit and push were attempted)
#   1 - the build failed after its retries

param(
    # S1873, owner decision 2026-08-21: publishing is opt-in and OFF by default. The tail of this
    # script used to run `git add .` unconditionally, so the only way to observe the sweep's own
    # output was to publish everything else in the tree at the same time - including whatever a
    # parallel session had in flight. That made the sweep's central claim, that all fourteen
    # artifacts carry one versionName, unverifiable by construction rather than merely unverified.
    [switch]$Push
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

$ErrorActionPreference = "Stop"
. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

$scriptPath = $PSScriptRoot
$projectRoot = Resolve-Path "$scriptPath\..\.."
$gradlew = "$projectRoot\gradlew.bat"
$downloadsDir = "$projectRoot\DOWNLOADS"
# Rule 1: no root writes, so the build log goes to the scratch root rather than the checkout root.
$buildLog = "$projectRoot\temp\scratch\build_all_log.txt"
New-FmsFileDoItem -ItemType Directory -Path (Split-Path -Parent $buildLog) -Force | Out-Null

# 1. Clean and Build All
Write-Host "=== Starting Full Build: Standard / Lite / Photos / Legacy / VR / NoLegal + Wear OS - Debug + Release ===" -ForegroundColor Cyan
Write-Host "This may take a while..." -ForegroundColor Yellow

# Try to force-delete locked wear build directory (Windows file lock issue)
Write-Host "Cleaning wear build directory manually..." -ForegroundColor Yellow
Remove-FmsFileDoItem -Path "$projectRoot\wear\build" -Permanent -IgnoreErrors

# Retry logic for locked files (Windows issue with lint cache)
$maxRetries = 2
$retryCount = 0
$buildSuccess = $false
. "$PSScriptRoot\..\utils\build-version-stamp.ps1"
. "$PSScriptRoot\..\utils\project-paths.ps1"

. "$PSScriptRoot\..\utils\agent-lock.ps1"
# S2109: builds every flavor AND the watch module, so it genuinely holds both build domains.
Enter-BuildLockOrExit -Reason "build-and-push-all.ps1" -Domain @('Build.Phone', 'Build.Wear')
try {

$stamp = Get-BuildVersionStamp
Write-Host "Version override: $($stamp.VersionName)" -ForegroundColor Green

while (-not $buildSuccess -and $retryCount -lt $maxRetries) {
    try {
        if ($retryCount -gt 0) {
            Write-Host "`nRetry $retryCount of $maxRetries... Waiting 5 seconds for file locks to release" -ForegroundColor Yellow
            Wait-FmsFileDoDuration -Seconds 5
            # Force delete again before retry
            Remove-FmsFileDoItem -Path "$projectRoot\wear\build" -Permanent -IgnoreErrors
        }
        
        Write-Host "Running Gradle build... Logs saved to $buildLog" -ForegroundColor Yellow
        # Two-pass build: non-noLegal flavors first (Chaquopy disabled), then noLegal (Chaquopy enabled).
        # Chaquopy 17.x must not see non-noLegal variants (minSdk/ABI incompatibilities).
        # -Pchaquopy.enabled=false overrides local.properties so standard/lite/etc. variants are enabled.
        Write-Host "  Pass 1: non-noLegal flavors..." -ForegroundColor DarkGray
        # --max-workers=4 (2026-07-12): the full 12-variant one-shot invocation with the
        # default 8 workers OOMs the Kotlin daemon (GC overhead limit exceeded) under parallel
        # compilation of this many flavors at once - see agent-memory project_build_gotchas.md
        # #13. Capping concurrency here trades some wall-clock for not crashing the daemon.
        $pass1Exit = Invoke-FmsFileDoRunLogged -FilePath $gradlew -ArgumentList @(
            ':app_v2:assembleStandardDebug', ':app_v2:assembleLiteDebug', ':app_v2:assemblePhotosDebug', ':app_v2:assembleLegacyDebug', ':app_v2:assembleVrDebug',
            ':app_v2:assembleStandardRelease', ':app_v2:assembleLiteRelease', ':app_v2:assemblePhotosRelease', ':app_v2:assembleLegacyRelease', ':app_v2:assembleVrRelease',
            '-Pchaquopy.enabled=false',
            "-Pfms.versionCode=$($stamp.AppVersionCode)",
            "-Pfms.versionName=$($stamp.VersionName)",
            '--max-workers=4',
            '--configuration-cache'
        ) -LogPath $buildLog -KeepDescendants

        if ($pass1Exit -ne 0) {
            throw "Pass 1 (non-noLegal) failed with exit code $pass1Exit"
        }

        # S2090: the watch task names carry a flavor segment now. Only the store variant is built here -
        # this script mirrors artifacts to Drive and the tc folder, and the sideload watch variant is
        # built on request rather than on every batch run (ADR-6). The copy loop below still scans both,
        # so a noLegal build made by hand is still picked up and mirrored under its own name.
        Write-Host "  Pass 1b: Wear OS (standard)..." -ForegroundColor DarkGray
        $pass1bExit = Invoke-FmsFileDoRunLogged -FilePath $gradlew -ArgumentList @(
            ':wear:assembleStandardDebug', ':wear:assembleStandardRelease',
            '-Pchaquopy.enabled=false',
            "-Pfms.versionCode=$($stamp.WearVersionCode)",
            "-Pfms.versionName=$($stamp.VersionName)",
            '--max-workers=4',
            '--configuration-cache'
        ) -LogPath $buildLog -Append -KeepDescendants

        if ($pass1bExit -ne 0) {
            throw "Pass 1b (Wear OS) failed with exit code $pass1bExit"
        }

        Write-Host "  Pass 2: noLegal flavor..." -ForegroundColor DarkGray
        $pass2Exit = Invoke-FmsFileDoRunLogged -FilePath $gradlew -ArgumentList @(
            ':app_v2:assembleNoLegalDebug', ':app_v2:assembleNoLegalRelease',
            '-Pchaquopy.enabled=true',
            "-Pfms.versionCode=$($stamp.AppVersionCode)",
            "-Pfms.versionName=$($stamp.VersionName)",
            '--max-workers=4',
            '--no-configuration-cache'
        ) -LogPath $buildLog -Append -KeepDescendants

        if ($pass2Exit -eq 0) {
            $buildSuccess = $true
        }
        else {
            $retryCount++
            if ($retryCount -ge $maxRetries) {
                Write-Host "`nBuild Exit Code Non-Zero after $maxRetries attempts! Stopping." -ForegroundColor Red
                # CHECK-VERDICT 2.15: gradle 1 -> 1 (the step failed), any other non-zero code -> 2 (no verdict).
                if ($pass2Exit -eq 1) { exit 1 }
                exit 2
            }
        }
    }
    catch {
        $retryCount++
        if ($retryCount -ge $maxRetries) {
            Write-Host "`nBuild Failed after $maxRetries attempts! Check $buildLog for details." -ForegroundColor Red
            exit 1
        }
    }
}

}
finally {
    Exit-AgentLock -Name 'Build' -Domains @('Build.Phone', 'Build.Wear')
}

if (-not $buildSuccess) {
    Write-Host "`nBuild Failed! Stopping." -ForegroundColor Red
    exit 1
}

Write-Host "`nBuild Successful! Processing Artifacts..." -ForegroundColor Green

# 2. Copy Artifacts
if (!(Test-FmsFileDoPath -Path $downloadsDir)) {
    New-FmsFileDoItem -ItemType Directory -Path $downloadsDir | Out-Null
}

$timestamp = Get-Date -Format "yyyy-MM-dd HH:mm:ss"
$journalPath = "$downloadsDir\builds_versions.lst"

# Resolve one artifact per variant this script actually built, rather than walking the whole apk
# tree. The walk produced a destination name from the two parent directory names, so every output
# of a split variant mapped to the SAME name and each copy silently overwrote the last, leaving
# whichever the enumeration happened to reach last (S1972 §2.1).
. "$PSScriptRoot\..\utils\find-build-artifact.ps1"

$builtVariants = @(
    @{ Flavor = 'standard'; BuildType = 'debug' }
    @{ Flavor = 'standard'; BuildType = 'release' }
    @{ Flavor = 'lite'; BuildType = 'debug' }
    @{ Flavor = 'lite'; BuildType = 'release' }
    @{ Flavor = 'photos'; BuildType = 'debug' }
    @{ Flavor = 'photos'; BuildType = 'release' }
    @{ Flavor = 'legacy'; BuildType = 'debug' }
    @{ Flavor = 'legacy'; BuildType = 'release' }
    @{ Flavor = 'vr'; BuildType = 'debug' }
    @{ Flavor = 'vr'; BuildType = 'release' }
    @{ Flavor = 'noLegal'; BuildType = 'debug' }
    @{ Flavor = 'noLegal'; BuildType = 'release' }
)

foreach ($variant in $builtVariants) {
    $flavor = $variant.Flavor
    $buildType = $variant.BuildType
    $variantDir = "$projectRoot\app_v2\build\outputs\apk\$flavor\$buildType"

    $apk = Find-BuildArtifact -Dir $variantDir
    if (-not $apk) {
        Write-Host "Skipped: $flavor $buildType - no artifact in $variantDir" -ForegroundColor Yellow
        continue
    }

    $newName = "FastMediaSorter_${flavor}_${buildType}.apk"
    $destPath = "$downloadsDir\$newName"
    Copy-FmsFileDoItem -Source $apk.FullName -Destination $destPath -Replace -Permanent
    Write-Host "Copied: $newName" -ForegroundColor Gray

    # Log to journal
    $logEntry = "$timestamp | $flavor-$buildType-batch | $newName"
    Add-FmsFileDoText -Path $journalPath -Value $logEntry

    # S4679: record the build in the release ledger; the wrapper reports and never fails the build.
    & "$PSScriptRoot\..\utils\log-release-ledger-build.ps1" -Package phone -Flavor $flavor -Kind $buildType -Version $($stamp.VersionName) -Artifact $destPath

    & "$PSScriptRoot\..\utils\publish-artifact.ps1" -Path $destPath -Name $newName
}

Write-Host "`nArtifacts copied to $downloadsDir" -ForegroundColor Green

# 2b. Copy Wear OS APKs
Write-Host "`nProcessing Wear OS artifacts..." -ForegroundColor Cyan
$wearApkRoot = "$projectRoot\wear\build\outputs\apk"
if (Test-FmsFileDoPath $wearApkRoot) {
    # S2090: the watch grew a flavor dimension, so its outputs sit one directory deeper. The store
    # variant keeps the historic destination name - callers and the Drive mirror address it by that
    # name - and only the sideload variant carries a flavor segment in what it is copied to.
    foreach ($wearFlavor in @("standard", "noLegal")) {
    foreach ($buildType in @("debug", "release")) {
        $wearApkDir = "$wearApkRoot\$wearFlavor\$buildType"
        if (-not (Test-FmsFileDoPath $wearApkDir)) { continue }

        # S1972: one resolver for every builder - it selects by ABI from output-metadata.json
        # and refuses to guess, where this block used to take element 0 and then the newest file.
        . "$PSScriptRoot\..\utils\find-build-artifact.ps1"
        $resolvedArtifact = Find-BuildArtifact -Dir $wearApkDir
        $apkPath = if ($resolvedArtifact) { $resolvedArtifact.FullName } else { $null }

        if (-not $apkPath -or -not (Test-FmsFileDoPath $apkPath)) {
            Write-Host "  Warning: Wear $wearFlavor $buildType APK not found, skipping." -ForegroundColor Yellow
            continue
        }

        $wearSuffix = if ($wearFlavor -eq 'standard') { '' } else { "_$wearFlavor" }
        $wearBaseName = "FastMediaSorter_wear${wearSuffix}_$buildType"
        $wearDest = "$downloadsDir\$wearBaseName.apk"
        Copy-FmsFileDoItem -Source $apkPath -Destination $wearDest -Replace -Permanent
        Write-Host "Copied: $wearBaseName.apk" -ForegroundColor Gray

        $logEntry = "$timestamp | wear-$wearFlavor-$buildType-batch | $wearBaseName.apk"
        Add-FmsFileDoText -Path $journalPath -Value $logEntry

        # S4679: record the build in the release ledger; the wrapper reports and never fails the build.
        & "$PSScriptRoot\..\utils\log-release-ledger-build.ps1" -Package wear -Flavor $wearFlavor -Kind $buildType -Version $($stamp.VersionName) -Artifact $wearDest

        & "$PSScriptRoot\..\utils\publish-artifact.ps1" -Path $wearDest -Name "$wearBaseName.apk"
    }
    }
} else {
    Write-Host "  Warning: Wear build output not found at $wearApkRoot" -ForegroundColor Yellow
}

# 3. Git Operations - opt-in only (S1873)
if (-not $Push) {
    Write-Host "`nSkipping git commit and push (-Push not given)." -ForegroundColor Cyan
    Write-Host "  Artifacts are in $downloadsDir and in each module's build/outputs." -ForegroundColor DarkGray
    Write-Host "  Every artifact of this sweep carries versionName $($stamp.VersionName)." -ForegroundColor DarkGray
    Write-Host "  Re-run with -Push to commit and push them." -ForegroundColor DarkGray
    return
}

Write-Host "`nStarting Git Push..." -ForegroundColor Cyan

# Check if there are changes to commit (specifically in DOWNLOADS or elsewhere)
$gitStatus = git status --porcelain
if ($gitStatus) {
    Write-Host "Changes detected. Committing..." -ForegroundColor Yellow
    
    # Add all changes (including new APKs thanks to .gitignore update)
    git add .
    
    $commitMsg = "Build artifacts $timestamp (Standard / Lite / Photos / Legacy / VR / NoLegal + Wear OS)"
    git commit -m "$commitMsg"
    
    Write-Host "Pushing to remote..." -ForegroundColor Yellow
    git push
    
    if ($LASTEXITCODE -eq 0) {
        Write-Host "Successfully pushed to git!" -ForegroundColor Green
    }
    else {
        Write-Host "Git push failed. Please check your connection or credentials." -ForegroundColor Red
    }
}
else {
    Write-Host "No changes to commit." -ForegroundColor Yellow
}

Write-Host "`nDone!" -ForegroundColor Green
