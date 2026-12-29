#requires -Version 7.0
<#
.SYNOPSIS
    Contract tests for assert-docs-screenshots-clean.ps1, docs_screenshots_clean.py, and capture-docs-screenshots.ps1 (S4993).

.DESCRIPTION
    Subject: scripts/quality/assert-docs-screenshots-clean.ps1, scripts/quality/docs_screenshots_clean.py, scripts/docs/capture-docs-screenshots.ps1

    Generates synthetic PNG fixtures via Pillow in a temporary directory and verifies:
      1. Clean PNG passes (exit 0).
      2. Bottom-right version overlay (-DEBUG) fails with -IgnoreBaseline (exit 1) and passes when baselined (exit 0).
      3. "Debug logs and test tools" text fails (exit 1).
      4. Release-visible "Share Debug Logs" / "Save Debug Logs" buttons pass (exit 0).
      5. capture-docs-screenshots.ps1 -SourceFrame rejects a dirty PNG (exit 1) and leaves no target file on disk.
      6. All-black PNG fails (exit 1) with a blank-frame finding.
      7. Nearly uniform black PNG fails (exit 1) with a blank-frame finding.
      8. Visibly dark PNG with legible content passes (exit 0).
      9. Explicit how-to PNGs are checked, and the published baseline cannot exempt either
         how-to debug marks or blank published frames.
     10. The default scan checks PNGs in both screenshot roots.

.NOTES
    Exit codes:
      0 - all fixture assertions passed
      1 - one or more assertions failed
      2 - could not verify (missing python, Pillow, tesseract, or target script)
#>
[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name Add-FmsFileDoContent -Value Add-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; Set-Alias -Name Find-FmsFileDoProgram -Value Get-Command }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '../../..')).Path
$gateScript = Join-Path $repoRoot 'scripts/quality/assert-docs-screenshots-clean.ps1'
$captureScript = Join-Path $repoRoot 'scripts/docs/capture-docs-screenshots.ps1'

foreach ($req in @($gateScript, $captureScript)) {
    if (-not (Test-FmsFileDoPath -LiteralPath $req -PathType Leaf)) {
        Write-Error "Run-Tests: missing required script $req" -ErrorAction Continue
        exit 2
    }
}

$pythonCmd = Find-FmsFileDoProgram python -ErrorAction SilentlyContinue
if (-not $pythonCmd) {
    Write-Error 'Run-Tests: python not found on PATH' -ErrorAction Continue
    exit 2
}

$tmpRoot = Join-Path $repoRoot ("temp/scratch/docs-screenshots-clean-suite-" + [guid]::NewGuid().ToString('N').Substring(0, 8))
New-FmsFileDoItem -ItemType Directory -Force -Path $tmpRoot | Out-Null

try {
    $genPy = @'
import sys
from pathlib import Path
from PIL import Image, ImageDraw, ImageFont

out = Path(sys.argv[1])
out.mkdir(parents=True, exist_ok=True)
font = ImageFont.load_default()
try:
    font_lg = ImageFont.truetype("arial.ttf", 22)
    font_sm = ImageFont.truetype("arial.ttf", 12)
except Exception:
    font_lg = font
    font_sm = font

def save_with_text(name, items):
    im = Image.new("RGB", (540, 1212), (255, 255, 255))
    draw = ImageDraw.Draw(im)
    for x, y, txt, f in items:
        draw.text((x, y), txt, fill=(20, 20, 20), font=f)
    im.save(out / name)

save_with_text("clean.png", [(40, 80, "Settings General", font_lg)])
save_with_text("overlay.png", [(40, 80, "All Images", font_lg), (360, 1192, "v2.60.9251.250-DEBUG", font_sm)])
save_with_text("settings-debug.png", [(40, 200, "Debug logs and test tools", font_lg)])
save_with_text("release-log-buttons.png", [(40, 200, "Share Debug Logs", font_lg), (280, 200, "Save Debug Logs", font_lg)])

Image.new("RGB", (450, 450), (0, 0, 0)).save(out / "all-black.png")

near_black = Image.new("RGB", (450, 450), (4, 4, 4))
ImageDraw.Draw(near_black).rectangle((20, 20, 430, 430), outline=(8, 8, 8), width=2)
near_black.save(out / "near-black.png")

dark_visible = Image.new("RGB", (450, 450), (8, 8, 8))
dark_draw = ImageDraw.Draw(dark_visible)
dark_draw.text((40, 80), "Watch Music", fill=(210, 210, 210), font=font_lg)
dark_draw.text((40, 140), "Library Ready", fill=(180, 180, 180), font=font_lg)
dark_visible.save(out / "dark-visible.png")
'@
    $genOut = $genPy | & $pythonCmd.Source - $tmpRoot 2>&1
    if ($LASTEXITCODE -ne 0) {
        Write-Error "Run-Tests: fixture generation failed: $($genOut | Out-String)" -ErrorAction Continue
        exit 2
    }

    $cleanPng = Join-Path $tmpRoot 'clean.png'
    $overlayPng = Join-Path $tmpRoot 'overlay.png'
    $settingsPng = Join-Path $tmpRoot 'settings-debug.png'
    $releaseButtonsPng = Join-Path $tmpRoot 'release-log-buttons.png'
    $allBlackPng = Join-Path $tmpRoot 'all-black.png'
    $nearBlackPng = Join-Path $tmpRoot 'near-black.png'
    $darkVisiblePng = Join-Path $tmpRoot 'dark-visible.png'

    # 1. Clean PNG passes
    & pwsh -NoProfile -File $gateScript -Files $cleanPng -IgnoreBaseline -Quiet
    if ($LASTEXITCODE -ne 0) {
        Write-Error "Case 1 failed: clean.png expected exit 0, got $LASTEXITCODE" -ErrorAction Continue
        exit 1
    }

    # 2. Overlay PNG fails without baseline, passes when baselined
    $null = & pwsh -NoProfile -File $gateScript -Files $overlayPng -IgnoreBaseline -Quiet 2>&1
    if ($LASTEXITCODE -ne 1) {
        Write-Error "Case 2a failed: overlay.png with -IgnoreBaseline expected exit 1, got $LASTEXITCODE" -ErrorAction Continue
        exit 1
    }

    $fakeImagesDir = Join-Path $tmpRoot 'documentation/assets/images/getting-started'
    New-FmsFileDoItem -ItemType Directory -Force -Path $fakeImagesDir | Out-Null
    $baselinedTarget = Join-Path $fakeImagesDir 'main-screen-resource-list.png'
    Copy-FmsFileDoItem -Source $overlayPng -Destination $baselinedTarget -Replace -Permanent
    $tempBaseline = Join-Path $tmpRoot 'baseline.txt'
    Set-FmsFileDoContent -LiteralPath $tempBaseline -Encoding UTF8 -Value 'documentation/assets/images/getting-started/main-screen-resource-list.png'

    & pwsh -NoProfile -File $gateScript -RepoRoot $tmpRoot -BaselinePath $tempBaseline -Files 'documentation/assets/images/getting-started/main-screen-resource-list.png' -Quiet
    if ($LASTEXITCODE -ne 0) {
        Write-Error "Case 2b failed: baselined overlay PNG expected exit 0, got $LASTEXITCODE" -ErrorAction Continue
        exit 1
    }

    # 3. Debug logs and test tools fails
    $null = & pwsh -NoProfile -File $gateScript -Files $settingsPng -IgnoreBaseline -Quiet 2>&1
    if ($LASTEXITCODE -ne 1) {
        Write-Error "Case 3 failed: settings-debug.png expected exit 1, got $LASTEXITCODE" -ErrorAction Continue
        exit 1
    }

    # 4. Release-visible Share/Save Debug Logs buttons pass
    & pwsh -NoProfile -File $gateScript -Files $releaseButtonsPng -IgnoreBaseline -Quiet
    if ($LASTEXITCODE -ne 0) {
        Write-Error "Case 4 failed: release-log-buttons.png expected exit 0, got $LASTEXITCODE" -ErrorAction Continue
        exit 1
    }

    # 5. capture-docs-screenshots.ps1 rejects dirty source frame and writes nothing
    $captureOutRoot = Join-Path $tmpRoot 'capture-out'
    $null = & pwsh -NoProfile -File $captureScript -ShotId 'getting-started.main-screen-resource-list' -SourceFrame $overlayPng -OutRoot $captureOutRoot -Force 2>&1
    if ($LASTEXITCODE -ne 1) {
        Write-Error "Case 5 failed: capture-docs-screenshots.ps1 on dirty frame expected exit 1, got $LASTEXITCODE" -ErrorAction Continue
        exit 1
    }
    $expectedCapture = Join-Path $captureOutRoot 'documentation/assets/images/getting-started/main-screen-resource-list.png'
    if (Test-FmsFileDoPath -LiteralPath $expectedCapture) {
        Write-Error "Case 5 failed: dirty frame was written to $expectedCapture" -ErrorAction Continue
        exit 1
    }

    # 6. All-black PNG fails with blank-frame finding
    $allBlackOut = (& pwsh -NoProfile -File $gateScript -Files $allBlackPng -IgnoreBaseline -Quiet 2>&1 | Out-String)
    if ($LASTEXITCODE -ne 1) {
        Write-Error "Case 6 failed: all-black.png expected exit 1, got $LASTEXITCODE" -ErrorAction Continue
        exit 1
    }
    if ($allBlackOut -notmatch 'blank-frame:') {
        Write-Error "Case 6 failed: all-black.png expected blank-frame finding, got: $allBlackOut" -ErrorAction Continue
        exit 1
    }

    # 7. Nearly uniform black PNG fails with blank-frame finding
    $nearBlackOut = (& pwsh -NoProfile -File $gateScript -Files $nearBlackPng -IgnoreBaseline -Quiet 2>&1 | Out-String)
    if ($LASTEXITCODE -ne 1) {
        Write-Error "Case 7 failed: near-black.png expected exit 1, got $LASTEXITCODE" -ErrorAction Continue
        exit 1
    }
    if ($nearBlackOut -notmatch 'blank-frame:') {
        Write-Error "Case 7 failed: near-black.png expected blank-frame finding, got: $nearBlackOut" -ErrorAction Continue
        exit 1
    }

    # 8. Visibly dark PNG with legible content passes
    & pwsh -NoProfile -File $gateScript -Files $darkVisiblePng -IgnoreBaseline -Quiet
    if ($LASTEXITCODE -ne 0) {
        Write-Error "Case 8 failed: dark-visible.png expected exit 0, got $LASTEXITCODE" -ErrorAction Continue
        exit 1
    }

    # 9. Baseline scope and blank-frame handling in explicit mode.
    $howToDir = Join-Path $tmpRoot 'docs/howto/screenshots'
    New-FmsFileDoItem -ItemType Directory -Force -Path $howToDir | Out-Null
    $howToBlank = 'docs/howto/screenshots/blank.png'
    $howToOverlay = 'docs/howto/screenshots/overlay.png'
    $publishedBlank = 'documentation/assets/images/getting-started/blank.png'
    Copy-FmsFileDoItem -Source $allBlackPng -Destination (Join-Path $tmpRoot $howToBlank) -Replace -Permanent
    Copy-FmsFileDoItem -Source $overlayPng -Destination (Join-Path $tmpRoot $howToOverlay) -Replace -Permanent
    Copy-FmsFileDoItem -Source $allBlackPng -Destination (Join-Path $tmpRoot $publishedBlank) -Replace -Permanent
    Add-FmsFileDoContent -LiteralPath $tempBaseline -Value @($howToOverlay, $publishedBlank)

    $explicitOut = (& pwsh -NoProfile -File $gateScript -RepoRoot $tmpRoot -BaselinePath $tempBaseline `
        -Files "$howToBlank,$howToOverlay,$publishedBlank" -Quiet 2>&1 | Out-String)
    $explicitExit = $LASTEXITCODE
    if ($explicitExit -ne 1 -or $explicitOut -notlike "*${howToBlank}: blank-frame:*" -or
        $explicitOut -notlike "*${publishedBlank}: blank-frame:*" -or $explicitOut -notlike "*${howToOverlay}:*") {
        Write-Error "Case 9 failed: expected all three scoped findings and exit 1, got ${explicitExit}: $explicitOut" -ErrorAction Continue
        exit 1
    }

    # 10. The default scan includes both roots while preserving the published debug-mark baseline.
    $defaultOut = (& pwsh -NoProfile -File $gateScript -RepoRoot $tmpRoot -BaselinePath $tempBaseline `
        -Quiet 2>&1 | Out-String)
    $defaultExit = $LASTEXITCODE
    if ($defaultExit -ne 1 -or $defaultOut -notlike "*${howToBlank}: blank-frame:*" -or
        $defaultOut -notlike "*${publishedBlank}: blank-frame:*" -or $defaultOut -like '*main-screen-resource-list.png:*') {
        Write-Error "Case 10 failed: expected both blank frames and exit 1, got ${defaultExit}: $defaultOut" -ErrorAction Continue
        exit 1
    }

    Write-Host 'assert-docs-screenshots-clean.tests: PASS (10/10)' -ForegroundColor Green
    exit 0
} finally {
    Remove-FmsFileDoItem -Path $tmpRoot -Permanent -IgnoreErrors
}
