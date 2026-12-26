# Release build script for Wear OS
# S1873: -VersionName/-VersionCode carry the release orchestrator's single shared stamp, which is
# what keeps the watch and the phone on one versionName. Omitted, the invocation clock applies -
# reusing the checked-in constants was never a decision, and after ADR-4 nothing writes them, so
# that path would have shipped the sentinel.
#
# S4956: a distributed 'standard' bundle gets its R8 mapping retained under this build's wear
# versionCode (scripts/release/retain-deobfuscation.ps1). This builder is what the watch release
# campaign runs, so the retention sits here and not in a step of the campaign. -NoDistribute, a
# noLegal build and an APK-only build retain nothing. A failed retention ends the run non-zero after
# every copy is made, so the campaign stops before it publishes a bundle nobody could decode.
#
# Exit codes:
#   0 - requested artifacts built and copied, and a distributed standard bundle's mapping retained
#   1 - the Gradle build failed, an artifact is missing after a successful run, an argument is unusable,
#       or the retention failed (unreadable bundle, no mapping in it, or a different mapping already
#       stored under this versionCode)
#   2 - could not verify: Gradle ended with a code other than 0 or 1, or the retention archive is
#       unreachable
[CmdletBinding()]
param(
    # Build the artifacts but publish none of them: no DOWNLOADS copy, no journal line, no Google
    # Drive mirror. For a caller that needs the artifact in wear/build/outputs and nothing else -
    # the pre-release run (S1984), whose job is to judge a build, not to hand it to anyone. Without
    # this the verification run overwrites the Drive copy and the AAB publish-play-release.ps1
    # addresses by path with an unstamped ad-hoc build, which is why that run's build branch had
    # never once been executed. The phone sweep avoids the same trap by refusing its own
    # distributing builder outright (scripts/devtest/prerelease-prepare.ps1, stage 2).
    [switch] $NoDistribute,

    # Apk  - sideload asset for GitHub releases (the historic behaviour, still the default).
    # Aab  - the only artifact the Play Wear OS track accepts; Play refuses an APK (S1707).
    # Both - one Gradle invocation produces the pair, so the store artifact and the sideload
    #        asset are provably the same build rather than two runs minutes apart.
    [ValidateSet('Apk', 'Aab', 'Both')]
    [string] $Artifact = 'Apk',

    # Pin the published version instead of whatever is checked in. Both must be given together:
    # a name without a code, or a code without a name, produces an artifact that disagrees with
    # the release it claims to be.
    [string] $VersionName,
    [int] $VersionCode,

    # S2090: which watch variant to build. 'standard' is what Play accepts and stays the default;
    # 'noLegal' is the sideload variant, built on request rather than on every release (ADR-6).
    [ValidateSet('standard', 'noLegal')]
    [string] $Flavor = 'standard'
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

if ([string]::IsNullOrWhiteSpace($VersionName) -xor ($VersionCode -le 0)) {
    Write-Host "Error: -VersionName and -VersionCode must be supplied together." -ForegroundColor Red
    exit 1
}

. "$PSScriptRoot\..\utils\build-version-stamp.ps1"
if ([string]::IsNullOrWhiteSpace($VersionName)) {
    $stamp = Get-BuildVersionStamp
    # WearVersionCode, not AppVersionCode: both modules publish under one applicationId and Play
    # refuses a release whose artifacts repeat a versionCode.
    $VersionName = $stamp.VersionName
    $VersionCode = $stamp.WearVersionCode
}
$versionArgs = @("-Pfms.versionName=$VersionName", "-Pfms.versionCode=$VersionCode")

$buildApk = $Artifact -in @('Apk', 'Both')
$buildAab = $Artifact -in @('Aab', 'Both')

. "$PSScriptRoot\..\utils\agent-lock.ps1"
. "$PSScriptRoot\..\utils\filedo-cli.ps1"
Enter-BuildLockOrExit -Reason "build-wear-release.PS1" -Domain Build.Wear
try {

# AGP capitalises the flavor inside a task name. The two output trees then disagree, and the
# disagreement is not cosmetic: an APK lands in apk/<flavor>/<buildType>/ while a BUNDLE lands
# in bundle/<flavor><BuildType>/ - one segment, flavor camel-joined to the build type. Reading
# the APK rule onto the bundle path made every wear AAB unfindable after S2090 split the
# module into flavors: gradle reported BUILD SUCCESSFUL and this script exited 1 (2026-09-04).
$taskFlavor = $Flavor.Substring(0, 1).ToUpperInvariant() + $Flavor.Substring(1)

$gradleTasks = @()
if ($buildApk) { $gradleTasks += ":wear:assemble${taskFlavor}Release" }
if ($buildAab) { $gradleTasks += ":wear:bundle${taskFlavor}Release" }

$versionLabel = "$VersionName ($VersionCode)"
Write-Host "Building Wear OS release [$Flavor] [$($gradleTasks -join ', ')] - $versionLabel.." -ForegroundColor Cyan

# Start the Gradle build process
& "$PSScriptRoot\..\..\gradlew.bat" @gradleTasks @versionArgs --configuration-cache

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
if (-not $NoDistribute -and !(Test-FmsFileDoPath -Path $downloadsDir)) {
    New-FmsFileDoItem -ItemType Directory -Path $downloadsDir | Out-Null
}

if ($buildAab) {
    # The Play Wear OS track accepts a bundle only. Kept next to the phone AAB under the same
    # naming scheme so publish-play-release.ps1 can address either by path alone.
    $aabDir = Join-Path $projectRoot "wear\build\outputs\bundle\${Flavor}Release"
    $aab = Get-FmsFileDoChildItem -Path $aabDir -Filter *.aab -ErrorAction SilentlyContinue -File |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if (-not $aab) {
        Write-Host "Error: AAB not found in $aabDir" -ForegroundColor Red
        exit 1
    }
    if ($NoDistribute) {
        Write-Host "AAB built at $($aab.FullName) - not copied (-NoDistribute)" -ForegroundColor Yellow
    }
    else {
        $aabDest = Join-Path $downloadsDir "FastMediaSorter_wear_release.aab"
        Copy-FmsFileDoItem -Source $aab.FullName -Destination $aabDest -Replace -Permanent
        Write-Host "AAB copied to $aabDest ($([math]::Round($aab.Length / 1MB, 2)) MB)" -ForegroundColor Green
    }
}

if ($buildApk) {

# Resolve the built APK path from AGP output metadata.
$apkDir = Join-Path $projectRoot "wear\build\outputs\apk\$Flavor\release"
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

if ($NoDistribute) {
    Write-Host "APK built - not copied, not journalled, not mirrored (-NoDistribute)" -ForegroundColor Yellow
}
else {

$destName = "FastMediaSorter_wear_release.apk"
Copy-FmsFileDoItem -Source $apkPath -Destination "$downloadsDir\$destName" -Replace -Permanent
Write-Host "APK copied to $downloadsDir\$destName" -ForegroundColor Green

# Log build to journal
$journalPath = "$downloadsDir\builds_versions.lst"
$timestamp = Get-Date -Format "yyyy-MM-dd HH:mm:ss"
$logEntry = "$timestamp | wear-release | $destName"
Add-FmsFileDoText -Path $journalPath -Value $logEntry
Write-Host "Build logged to journal" -ForegroundColor Gray

# S4679: record the build in the release ledger; the wrapper reports and never fails the build.
& "$PSScriptRoot\..\utils\log-release-ledger-build.ps1" -Package wear -Flavor standard -Kind release -Version $VersionName -Artifact "$downloadsDir\$destName"

# Mirror to Google Drive - raw file plus password ZIP. The pair used to be written out
# here; it now lives in one place so the release path can call the same thing.
& "$PSScriptRoot\..\utils\copy-to-drive.ps1" -Path "$downloadsDir\$destName" -Name $destName

}   # end if (-not $NoDistribute)

}   # end if ($buildApk)

# Last on purpose: a failure must not cost the copies above. Fed the DOWNLOADS file because that is
# the exact bundle the release publishes.
if ($buildAab -and -not $NoDistribute -and $Flavor -eq 'standard') {
    $retainScript = Join-Path $projectRoot 'scripts\release\retain-deobfuscation.ps1'
    Write-Host "`nRetaining the watch deobfuscation payload (versionCode=$VersionCode).." -ForegroundColor Yellow
    & $retainScript -Variant wear -VersionCode $VersionCode -VersionName $VersionName -Bundle $aabDest
    $retainExit = $LASTEXITCODE
    if ($retainExit -ne 0) {
        Write-Host "Error: mapping not retained (exit $retainExit). The artifacts are built and copied; publish nothing until this passes:" -ForegroundColor Red
        Write-Host "  pwsh -NoProfile -File scripts/release/retain-deobfuscation.ps1 -Variant wear -VersionCode $VersionCode -VersionName $VersionName -Bundle $aabDest" -ForegroundColor Red
        exit $retainExit
    }
}

}
finally {
    Exit-AgentLock -Name 'Build' -Domains @('Build.Wear')
}
