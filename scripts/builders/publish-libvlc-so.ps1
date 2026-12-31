# publish-libvlc-so.ps1
# ==============================================================================
# Extracts a pinned libVLC revision's arm64-v8a native libraries from the resolved libvlc-all AAR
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
# FMSAND-6026: the hosted libvlc.so carries GPL parts, so a revision is published
# together with its corresponding source archive and build configuration, and the
# sources go up FIRST: a binary is never on the release without its source. Every
# pin comes from scripts/builders/libvlc-delivery.json. An asset the release already
# carries is compared by digest and left alone, so a run can be repeated.
#
# Usage (from project root):
#   wsl bash scripts/builders/package-libvlc-sources.sh 3.7.8 <libvlc.so> <SourcesDir>
#   pwsh -NoProfile -File scripts/builders/publish-libvlc-so.ps1 -SourcesDir <dir> -WhatIf
#   pwsh -NoProfile -File scripts/builders/publish-libvlc-so.ps1 -SourcesDir <dir>
#
# Exit: 0 - assets uploaded (or measured, with -WhatIf)
#       1 - upload failed, a measured hash/size did not match the pin, or the
#           release already carries an asset of that name with other bytes
#       2 - could not verify: the manifest has no such version, AAR not resolved in
#           the Gradle cache, an expected jni entry or source file is absent, gh CLI
#           not found, or the release could not be read
# ==============================================================================

[CmdletBinding()]
param(
    [string] $Version = '3.7.8',
    # Holds the archive and build config package-libvlc-sources.sh wrote for $Version.
    [Parameter(Mandatory)]
    [string] $SourcesDir,
    [switch] $WhatIf
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; Set-Alias -Name Get-FmsFileDoItemFact -Value Get-Item; Set-Alias -Name Find-FmsFileDoProgram -Value Get-Command }

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')
$projectRoot = $PSScriptRoot | Split-Path | Split-Path

# The pins also compiled into DeliverableDescriptorCatalog.kt; assert-libvlc-delivery.ps1
# holds the two sides equal. A payload whose hash differs from the pin fails verification
# on every device, and the device is a far more expensive place to discover it.
$manifestPath = Join-Path $PSScriptRoot 'libvlc-delivery.json'
$manifest = Get-FmsFileDoContent -LiteralPath $manifestPath -Raw | ConvertFrom-Json
$revision = $manifest.revisions | Where-Object { $_.version -eq $Version } | Select-Object -First 1
if (-not $revision) {
    Write-Error "libvlc-all $Version is not listed in $manifestPath." -ErrorAction Continue
    exit 2
}
$Abi = $manifest.abi
$Tag = $manifest.tag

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

$stagingDir = Join-Path $projectRoot "temp\FMSAND-6026\payload\$($revision.rev)"
New-FmsFileDoItem -ItemType Directory -Force -Path $stagingDir | Out-Null

# Sources and build configuration first, binaries last: this is also the upload order.
$uploads = [System.Collections.Generic.List[object]]::new()
foreach ($pin in @($revision.sources, $revision.buildConfig)) {
    $path = Join-Path $SourcesDir $pin.asset
    if (-not (Test-FmsFileDoPath -LiteralPath $path)) {
        Write-Error "No $($pin.asset) in $SourcesDir. Build it with package-libvlc-sources.sh." -ErrorAction Continue
        exit 2
    }
    $uploads.Add([pscustomobject]@{ Path = (Resolve-Path -LiteralPath $path).Path; Pin = $pin })
}

$zipEntries = @(Get-FmsFileDoZipEntries -Archive $aar.FullName)
foreach ($pin in $revision.files) {
    $entryPath = "jni/$Abi/$($pin.name)"
    $hit = $zipEntries | Where-Object { $_.Path -ceq $entryPath } | Select-Object -First 1
    if (-not $hit) {
        Write-Error "AAR has no entry $entryPath." -ErrorAction Continue
        exit 2
    }
    $dest = Join-Path $stagingDir $pin.asset
    Expand-FmsFileDoZipEntry -Archive $aar.FullName -Entry $entryPath -Destination $dest -Replace
    $uploads.Add([pscustomobject]@{ Path = $dest; Pin = $pin })
}

$mismatch = $false
foreach ($upload in $uploads) {
    $size = (Get-FmsFileDoItemFact -LiteralPath $upload.Path).Length
    $hash = Get-FmsFileDoSha256 -Path $upload.Path
    Write-Host ("{0,-34} {1,12:N0} bytes  {2}" -f $upload.Pin.asset, $size, $hash) -ForegroundColor Cyan
    if ($size -ne $upload.Pin.size) {
        Write-Host ("    size mismatch: pinned {0:N0}" -f $upload.Pin.size) -ForegroundColor Red
        $mismatch = $true
    }
    if ($hash -ne $upload.Pin.sha256) {
        Write-Host ("    sha256 mismatch: pinned {0}" -f $upload.Pin.sha256) -ForegroundColor Red
        $mismatch = $true
    }
}

if ($mismatch) {
    Write-Error 'Payload does not match the pins in libvlc-delivery.json. Update the pins and the app together, or publish a new revision.' -ErrorAction Continue
    exit 1
}

if ($WhatIf) {
    Write-Host 'Pins match. -WhatIf: nothing uploaded.' -ForegroundColor Green
    exit 0
}

$raw = & $ghExe release view $Tag --json assets
if ($LASTEXITCODE -ne 0 -or -not $raw) {
    Write-Error "gh release view $Tag failed (exit $LASTEXITCODE)" -ErrorAction Continue
    exit 2
}
$published = @{}
foreach ($asset in ($raw | ConvertFrom-Json).assets) { $published[$asset.name] = $asset.digest }

foreach ($upload in $uploads) {
    $assetName = $upload.Pin.asset
    if ($published.ContainsKey($assetName)) {
        if ($published[$assetName] -ne "sha256:$($upload.Pin.sha256)") {
            Write-Error "$assetName is already on $Tag with other bytes ($($published[$assetName])). Publish a new revision." -ErrorAction Continue
            exit 1
        }
        Write-Host ("{0}: already published, digest matches" -f $assetName) -ForegroundColor DarkGray
        continue
    }
    Write-Host ("Uploading {0} .." -f $assetName) -ForegroundColor Cyan
    # No --clobber: a published revision is permanent, because installs already
    # in the field fetch exactly this name. A changed payload gets a new rev.
    & $ghExe release upload $Tag $upload.Path
    if ($LASTEXITCODE -ne 0) {
        Write-Error "gh release upload failed for $assetName (exit $LASTEXITCODE)" -ErrorAction Continue
        exit 1
    }
    Write-Host ('    https://github.com/SerZhyAle/FastMediaSorter_mob_v2/releases/download/{0}/{1}' -f $Tag, $assetName) -ForegroundColor DarkGray
}

Write-Host 'Published. Record the set in delivery/INVENTORY.md, then run scripts/quality/assert-libvlc-delivery.ps1.' -ForegroundColor Green
exit 0
