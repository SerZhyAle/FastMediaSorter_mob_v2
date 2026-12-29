# publish-libvlc-so.ps1
# ==============================================================================
# Extracts libVLC's arm64-v8a native libraries from the resolved libvlc-all AAR
# and publishes them to the permanent delivery release, so the noLegal build can
# fetch them at runtime instead of carrying 44 MB in the APK (S1971).
#
# Why a script and not a one-off manual copy: DeliverableDescriptorCatalog.kt
# compiles a SHA-256 per payload file, and that pin is the only thing standing
# between the mirror and a substituted binary. A hash cannot be compared by eye,
# so the comparison has to be the thing that gates the upload.
#
# The assets are versioned in the file NAME (arm64-v8a-libvlc-v1.so) and are
# never deleted - an already-released app keeps fetching the revision it pins.
# A rebuilt payload uploads a NEW revision, it does not clobber this one. That is
# the opposite of publish-prebuilt-native-aar.ps1, whose assets are build-time only.
#
# Usage (from project root):
#   pwsh -NoProfile -File scripts/builders/publish-libvlc-so.ps1 -WhatIf
#   pwsh -NoProfile -File scripts/builders/publish-libvlc-so.ps1
#
# Exit: 0 - assets uploaded (or measured, with -WhatIf)
#       1 - upload failed, or a measured hash/size did not match the pin
#       2 - could not verify: AAR not resolved in the Gradle cache, an expected
#           jni entry is absent, or gh CLI not found
# ==============================================================================

[CmdletBinding()]
param(
    [string] $Version = '3.7.8',
    [string] $Abi = 'arm64-v8a',
    [string] $Tag = 'delivery-so-v1',
    [string] $Rev = 'v2',
    [switch] $WhatIf
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name New-FmsFileDoItem -Value New-Item; Set-Alias -Name Get-FmsFileDoItemFact -Value Get-Item; Set-Alias -Name Find-FmsFileDoProgram -Value Get-Command }

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')
$projectRoot = $PSScriptRoot | Split-Path | Split-Path

# The pins compiled into DeliverableDescriptorCatalog.kt. Keep both sides equal:
# a payload whose hash differs from the pin fails verification on every device,
# and the device is a far more expensive place to discover it than this script.
$expected = [ordered]@{
    'libvlc.so'    = @{ Size = 45875392L; Sha256 = 'ff467e3014a794bd97e59bf0088180588014b76bad8e40cc08aa32df22fe9d45' }
    'libvlcjni.so' = @{ Size = 101104L; Sha256 = '956cc34ec81f798accb84fce707267d0247821a29af64ab20e129ff320f90c4c' }
}

$gradleHome = if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { Join-Path $env:USERPROFILE '.gradle' }
$cacheRoot = Join-Path $gradleHome "caches\modules-2\files-2.1\org.videolan.android\libvlc-all\$Version"
if (-not (Test-FmsFileDoPath -LiteralPath $cacheRoot)) {
    Write-Error "libvlc-all $Version is not resolved in the Gradle cache ($cacheRoot). Run a noLegal build first." -ErrorAction Continue
    exit 2
}

$aar = Get-FmsFileDoChildItem -LiteralPath $cacheRoot -Recurse -Filter "libvlc-all-$Version.aar" -File | Select-Object -First 1
if (-not $aar) {
    Write-Error "No libvlc-all-$Version.aar under $cacheRoot." -ErrorAction Continue
    exit 2
}

$ghExe = $null
if (-not $WhatIf) {
    # gh is installed but is absent from PATH in both shells here, so resolve it
    # explicitly rather than failing with a misleading "not installed".
    $ghExe = (Find-FmsFileDoProgram gh -ErrorAction SilentlyContinue).Source
    if (-not $ghExe) {
        $fallback = Join-Path $env:ProgramFiles 'GitHub CLI\gh.exe'
        if (Test-FmsFileDoPath -LiteralPath $fallback) { $ghExe = $fallback }
    }
    if (-not $ghExe) {
        Write-Error 'gh CLI not found (checked PATH and "%ProgramFiles%\GitHub CLI\gh.exe").' -ErrorAction Continue
        exit 2
    }
}

$stagingDir = Join-Path $projectRoot 'temp\S1971\payload'
New-FmsFileDoItem -ItemType Directory -Force -Path $stagingDir | Out-Null

$zipEntries = @(Get-FmsFileDoZipEntries -Archive $aar.FullName)
$extracted = [ordered]@{}
foreach ($soName in $expected.Keys) {
    $entryPath = "jni/$Abi/$soName"
    $hit = $zipEntries | Where-Object { $_.Path -ceq $entryPath } | Select-Object -First 1
    if (-not $hit) {
        Write-Error "AAR has no entry $entryPath." -ErrorAction Continue
        exit 2
    }
    $dest = Join-Path $stagingDir $soName
    Expand-FmsFileDoZipEntry -Archive $aar.FullName -Entry $entryPath -Destination $dest -Replace
    $extracted[$soName] = $dest
}

$mismatch = $false
foreach ($soName in $expected.Keys) {
    $path = $extracted[$soName]
    $size = (Get-FmsFileDoItemFact -LiteralPath $path).Length
    $hash = Get-FmsFileDoSha256 -Path $path
    $pin = $expected[$soName]
    Write-Host ("{0,-14} {1,12:N0} bytes  {2}" -f $soName, $size, $hash) -ForegroundColor Cyan
    if ($size -ne $pin.Size) {
        Write-Host ("    size mismatch: pinned {0:N0}" -f $pin.Size) -ForegroundColor Red
        $mismatch = $true
    }
    if ($hash -ne $pin.Sha256) {
        Write-Host ("    sha256 mismatch: pinned {0}" -f $pin.Sha256) -ForegroundColor Red
        $mismatch = $true
    }
}

if ($mismatch) {
    Write-Error 'Extracted payload does not match the pins in DeliverableDescriptorCatalog.kt. Update the pins and the app together, or publish a new revision.' -ErrorAction Continue
    exit 1
}

if ($WhatIf) {
    Write-Host 'Pins match. -WhatIf: nothing uploaded.' -ForegroundColor Green
    exit 0
}

foreach ($soName in $expected.Keys) {
    $bare = [System.IO.Path]::GetFileNameWithoutExtension($soName)
    $assetName = "$Abi-$bare-$Rev.so"
    $assetPath = Join-Path $stagingDir $assetName
    Copy-FmsFileDoItem -Source $extracted[$soName] -Destination $assetPath -Replace -Permanent

    Write-Host ("Uploading {0} .." -f $assetName) -ForegroundColor Cyan
    # No --clobber: a published revision is permanent, because installs already
    # in the field fetch exactly this name. A changed payload gets -v2.
    & $ghExe release upload $Tag $assetPath
    if ($LASTEXITCODE -ne 0) {
        Write-Error "gh release upload failed for $assetName (exit $LASTEXITCODE)" -ErrorAction Continue
        exit 1
    }
    Write-Host ('    https://github.com/SerZhyAle/FastMediaSorter_mob_v2/releases/download/{0}/{1}' -f $Tag, $assetName) -ForegroundColor DarkGray
}

Write-Host 'Published. Record the set in delivery/INVENTORY.md.' -ForegroundColor Green
exit 0
