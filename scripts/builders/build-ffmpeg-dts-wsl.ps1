<#
.SYNOPSIS
    PowerShell launcher for the custom FFmpeg DTS AAR build via WSL2.

.DESCRIPTION
    Compiles Media3's decoder_ffmpeg Java sources on Windows via
    scripts/builders/compile-ffmpeg-classes.ps1, verifies WSL2 and an installed
    Linux NDK (r27c or fallback r25c), then executes scripts/builders/build-ffmpeg-dts.sh
    in WSL2 to produce app_v2/libs/fms-ffmpeg-dts.aar across all four ABIs with
    16 KB ELF LOAD alignment and packaged ProGuard rules.

.PARAMETER Media3Version
    Media3 version tag passed to compile-ffmpeg-classes.ps1 and MEDIA3_TAG in WSL.
    Defaults to '1.11.1'.

.PARAMETER FfmpegTag
    FFmpeg git tag passed as FFMPEG_TAG in WSL. Defaults to 'n9.1'.

.EXAMPLE
    pwsh -NoProfile -File scripts/builders/build-ffmpeg-dts-wsl.ps1

.NOTES
    Exit codes:
      0  the AAR was built and verified.
      1  WSL2 is unavailable, NDK is missing, Java compile failed, or build failed with exit 1.
      2  could not verify: wsl or the build script ended with another non-zero code.
#>

[CmdletBinding()]
param(
    [string]$Media3Version = '1.11.1',
    [string]$FfmpegTag = 'n9.1'
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name New-FmsFileDoItem -Value New-Item; Set-Alias -Name Get-FmsFileDoItemFact -Value Get-Item }

$ErrorActionPreference = 'Stop'
. "$PSScriptRoot\..\utils\project-paths.ps1"
$ProjectRoot = Get-ProjectRoot

$MountPath = '/mnt/' + $ProjectRoot.Substring(0, 1).ToLower() + ($ProjectRoot.Substring(2) -replace '\\', '/')
$WslProjectRoot = wsl wslpath -a ($ProjectRoot -replace '\\', '/') 2>$null
if (-not $WslProjectRoot) { $WslProjectRoot = $MountPath }
$BuildScript = "${WslProjectRoot}/scripts/builders/build-ffmpeg-dts.sh"
$OutDir = Join-Path $ProjectRoot 'app_v2\libs'

Write-Host ''
Write-Host '==============================================================' -ForegroundColor Cyan
Write-Host " FMS: Custom FFmpeg DTS build (Media3 $Media3Version, FFmpeg $FfmpegTag)" -ForegroundColor Cyan
Write-Host " Script : $BuildScript"
Write-Host " Output : $OutDir\fms-ffmpeg-dts.aar"
Write-Host '==============================================================' -ForegroundColor Cyan
Write-Host ''

try {
    wsl --status 2>&1 | Out-Null
} catch {
    Write-Error "WSL2 not available. Install from Microsoft Store or run 'wsl --install'." -ErrorAction Continue
    exit 1
}

$NdkCheck = (wsl bash -c 'if [ -d "$HOME/android-ndk-r27c" ]; then echo r27c; elif [ -d "$HOME/android-ndk-r25c" ]; then echo r25c; else echo missing; fi' 2>&1)
if ($NdkCheck -eq 'missing' -or -not $NdkCheck) {
    Write-Error 'Linux Android NDK missing in WSL (expected ~/android-ndk-r27c or ~/android-ndk-r25c).' -ErrorAction Continue
    exit 1
}
Write-Host "[OK] WSL Linux NDK: $NdkCheck"

$compileScript = Join-Path $PSScriptRoot 'compile-ffmpeg-classes.ps1'
& pwsh -NoProfile -File $compileScript -Media3Version $Media3Version
if ($LASTEXITCODE -ne 0) {
    Write-Error "compile-ffmpeg-classes.ps1 failed with exit $LASTEXITCODE" -ErrorAction Continue
    exit 1
}

New-FmsFileDoItem -ItemType Directory -Force -Path $OutDir | Out-Null

Write-Host "[RUN] bash $BuildScript $MountPath" -ForegroundColor Green
wsl bash -c "MEDIA3_TAG='$Media3Version' FFMPEG_TAG='$FfmpegTag' bash '$BuildScript' '$MountPath' 2>&1"
$exitCode = $LASTEXITCODE

Write-Host ''
if ($exitCode -eq 0) {
    $AarPath = Join-Path $OutDir 'fms-ffmpeg-dts.aar'
    if (Test-FmsFileDoPath $AarPath) {
        $sizeMb = [math]::Round((Get-FmsFileDoItemFact $AarPath).Length / 1MB, 2)
        Write-Host "SUCCESS: fms-ffmpeg-dts.aar ($sizeMb MB)" -ForegroundColor Green
    } else {
        Write-Error "Build exited 0 but AAR not found at $AarPath" -ErrorAction Continue
        exit 2
    }
    exit 0
} else {
    Write-Error "Build script exited with code $exitCode." -ErrorAction Continue
    if ($exitCode -eq 1) { exit 1 }
    exit 2
}
