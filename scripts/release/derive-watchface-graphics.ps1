#requires -Version 7.0
<#
.SYNOPSIS
    Derive all watch face preview, launcher, Play store icon and feature graphic icon-tile PNGs from one capture (S5562).

.DESCRIPTION
    Wrapper for scripts/release/derive-watchface-graphics.py. Cuts all 12 watch face graphics from one 480x480 PNG
    capture of the real face on the Wear_OS_XL_Round emulator (PRODUCT-IDENTITY 0.13 section 14 item 5, GOOGLE-PLAY
    rule 25): watchface/src/main/res/drawable/preview.png, the five mipmap-*/ic_watch_face_launcher.png files,
    play/watchface/listing/{en-US,ru-RU,uk-UA}/images/icon.png (512x512 inscribed circle) and the 200x200 circular
    icon tile inside play/watchface/listing/{en-US,ru-RU,uk-UA}/images/featureGraphic.png.

.PARAMETER Capture
    Path to the 480x480 PNG capture of the real watch face.

.PARAMETER Root
    Repository root to write outputs under. Defaults to two levels above this script.

.EXAMPLE
    pwsh -NoProfile -File scripts/release/derive-watchface-graphics.ps1 -Capture temp/S5562/face-480.png

.NOTES
    Exit codes:
      0  PASS - all 12 files written and verified at their declared dimensions.
      1  FAIL - capture missing or not 480x480, or an expected featureGraphic.png is missing or malformed.
      2  COULD NOT VERIFY - no Python interpreter with Pillow available, or an unexpected runtime error.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$Capture,
    [string]$Root = ''
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Find-FmsFileDoProgram -Value Get-Command }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$targetRoot = if ([string]::IsNullOrWhiteSpace($Root)) { $repoRoot } else { $Root }

. (Join-Path $repoRoot 'scripts/utils/lib/python-interpreter.ps1')
$candidates = @(
    (Join-Path $repoRoot '.venv/Scripts/python.exe'),
    (Find-FmsFileDoProgram python -CommandType Application -All -ErrorAction SilentlyContinue | ForEach-Object { $_.Source }),
    (Find-FmsFileDoProgram py -CommandType Application -All -ErrorAction SilentlyContinue | ForEach-Object { $_.Source })
) | ForEach-Object { $_ } | Where-Object { $_ -and (Test-FmsFileDoPath $_) -and -not (Test-StoreAliasPath -Path $_) } | Select-Object -Unique

$pythonExe = $null
foreach ($candidate in $candidates) {
    & $candidate -c 'import PIL' 2>$null
    if ($LASTEXITCODE -eq 0) { $pythonExe = $candidate; break }
}
if (-not $pythonExe) {
    Write-Output ('derive-watchface-graphics: COULD NOT VERIFY (no Python with Pillow; tried: {0})' -f ($candidates -join ', '))
    exit 2
}

$pyScript = Join-Path $PSScriptRoot 'derive-watchface-graphics.py'
& $pythonExe $pyScript --capture $Capture --root $targetRoot
$code = $LASTEXITCODE
if ($code -eq 0) {
    exit 0
}
if ($code -eq 1) {
    Write-Error 'derive-watchface-graphics: FAIL (see python output above)' -ErrorAction Continue
    exit 1
}
Write-Output "derive-watchface-graphics: COULD NOT VERIFY (python exited $code)"
exit 2
