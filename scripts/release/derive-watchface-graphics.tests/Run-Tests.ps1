# Run-Tests.ps1 (S5562) - contract regression suite for scripts/release/derive-watchface-graphics.ps1.
#
# Subject: scripts/release/derive-watchface-graphics.ps1 + derive-watchface-graphics.py
#
# Runs entirely inside an isolated scratch directory under [IO.Path]::GetTempPath(); writes nothing into the repo.
#
# Usage:  pwsh -NoProfile -File scripts/release/derive-watchface-graphics.tests/Run-Tests.ps1
#
# Exit codes:
#   0  all cases pass.
#   1  at least one case failed.
#   2  the suite could not run (wrapper missing or no Python with Pillow).

[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; Set-Alias -Name Find-FmsFileDoProgram -Value Get-Command }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..' '..' '..')).Path
$wrapper = Join-Path $repoRoot 'scripts/release/derive-watchface-graphics.ps1'
$pyScript = Join-Path $repoRoot 'scripts/release/derive-watchface-graphics.py'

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
if (-not (Test-FmsFileDoPath -LiteralPath $wrapper) -or -not (Test-FmsFileDoPath -LiteralPath $pyScript) -or -not $pythonExe) {
    Write-Host 'derive-watchface-graphics.tests: COULD NOT VERIFY (script or Python+Pillow missing)'
    exit 2
}

$script:pass = 0
$script:fail = 0

function Assert-That([string]$name, [bool]$ok, [string]$detail) {
    if ($ok) {
        $script:pass++
        Write-Host ("  PASS  {0}" -f $name)
    }
    else {
        $script:fail++
        Write-Host ("  FAIL  {0}`n          {1}" -f $name, $detail)
    }
}

$work = Join-Path ([System.IO.Path]::GetTempPath()) "s5562-wf-graphics-$PID"
New-FmsFileDoItem -ItemType Directory -Force $work | Out-Null
try {
    $badCapture = Join-Path $work 'bad-256.png'
    $goodCapture = Join-Path $work 'capture-480.png'
    $fakeRoot = Join-Path $work 'repo'

    $setup = @'
import os, sys
from PIL import Image, ImageDraw

bad_path, good_path, root = sys.argv[1], sys.argv[2], sys.argv[3]

Image.new('RGBA', (256, 256), (10, 20, 30, 255)).save(bad_path)

cap = Image.new('RGBA', (480, 480), (5, 7, 12, 255))
draw = ImageDraw.Draw(cap)
draw.rectangle([180, 180, 300, 300], fill=(88, 159, 255, 255))
draw.rectangle([208, 35, 271, 98], fill=(147, 192, 255, 255))
cap.save(good_path)

for idx, loc in enumerate(('en-US', 'ru-RU', 'uk-UA')):
    img_dir = os.path.join(root, 'play', 'watchface', 'listing', loc, 'images')
    os.makedirs(img_dir, exist_ok=True)
    fg = Image.new('RGB', (1024, 500), (10, 20, 40))
    px = fg.load()
    for y in range(500):
        for x in range(1024):
            px[x, y] = (10 + (x // 64), 20 + (y // 25), 40 + idx * 10)
    # Paint an old red icon inside the (53, 150, 253, 350) tile and distinct sentinel blocks outside it.
    fg_draw = ImageDraw.Draw(fg)
    fg_draw.ellipse([53, 150, 252, 349], fill=(220, 20, 20))
    fg_draw.rectangle([340, 120, 620, 360], fill=(250, 250, 250))
    fg_draw.rectangle([720, 100, 960, 400], fill=(40, 180, 90))
    fg.save(os.path.join(img_dir, 'featureGraphic.png'))
'@
    $setupFile = Join-Path $work 'setup.py'
    Set-FmsFileDoContent -LiteralPath $setupFile -Value $setup -Encoding UTF8
    & $pythonExe $setupFile $badCapture $goodCapture $fakeRoot
    if ($LASTEXITCODE -ne 0) {
        Write-Host 'derive-watchface-graphics.tests: COULD NOT VERIFY (fixture setup failed)'
        exit 2
    }

    # Case 1: wrong capture size is refused with code 1
    $badOut = & pwsh -NoProfile -File $wrapper -Capture $badCapture -Root $fakeRoot 2>&1
    $badExit = $LASTEXITCODE
    Assert-That 'non-480x480 capture is refused (code 1)' ($badExit -eq 1) "expected: 1 | actual: $badExit ($badOut)"

    # Case 2: valid 480x480 capture succeeds with exit 0
    $okOut = & pwsh -NoProfile -File $wrapper -Capture $goodCapture -Root $fakeRoot 2>&1
    $okExit = $LASTEXITCODE
    Assert-That 'valid 480x480 capture exits 0' ($okExit -eq 0) "expected: exit 0 | actual: exit $okExit ($okOut)"

    # Case 3 & 4: inspect all 12 outputs
    $verify = @'
import os, sys
from PIL import Image

good_path, root = sys.argv[1], sys.argv[2]
cap = Image.open(good_path).convert('RGBA')

preview = Image.open(os.path.join(root, 'watchface', 'src', 'main', 'res', 'drawable', 'preview.png')).convert('RGBA')
print('preview_size=%dx%d' % preview.size)
print('preview_exact=%s' % (list(preview.getdata()) == list(cap.getdata())))

circle_paths = [
    (os.path.join(root, 'watchface', 'src', 'main', 'res', f'mipmap-{d}', 'ic_watch_face_launcher.png'), s)
    for d, s in (('mdpi', 48), ('hdpi', 72), ('xhdpi', 96), ('xxhdpi', 144), ('xxxhdpi', 192))
] + [
    (os.path.join(root, 'play', 'watchface', 'listing', loc, 'images', 'icon.png'), 512)
    for loc in ('en-US', 'ru-RU', 'uk-UA')
]

sizes_ok = True
corners_transparent = True
centres_opaque = True
for path, expected in circle_paths:
    im = Image.open(path).convert('RGBA')
    if im.size != (expected, expected):
        sizes_ok = False
    for cx, cy in ((0, 0), (expected - 1, 0), (0, expected - 1), (expected - 1, expected - 1)):
        if im.getpixel((cx, cy))[3] != 0:
            corners_transparent = False
    mid = im.getpixel((expected // 2, expected // 2))
    if mid[3] != 255 or mid[2] < 200:
        centres_opaque = False

print('circle_sizes_ok=%s' % sizes_ok)
print('corners_transparent=%s' % corners_transparent)
print('centres_opaque=%s' % centres_opaque)

fg_sizes_ok = True
fg_outside_preserved = True
fg_tile_updated = True
fg_corner_clean = True
for idx, loc in enumerate(('en-US', 'ru-RU', 'uk-UA')):
    fg = Image.open(os.path.join(root, 'play', 'watchface', 'listing', loc, 'images', 'featureGraphic.png')).convert('RGB')
    if fg.size != (1024, 500):
        fg_sizes_ok = False
    # Sentinel headline & mockup blocks outside the (53, 150, 253, 350) tile must stay exact.
    if fg.getpixel((400, 200)) != (250, 250, 250) or fg.getpixel((800, 250)) != (40, 180, 90):
        fg_outside_preserved = False
    # Centre of the new icon tile at (153, 250) must be blue from the new capture, not old red (220, 20, 20).
    c_r, c_g, c_b = fg.getpixel((153, 250))
    if not (c_b > 200 and c_r < 120):
        fg_tile_updated = False
    # Corner of the tile square at (53, 150) is outside the inscribed circle and must match background, not red.
    k_r, k_g, k_b = fg.getpixel((53, 150))
    if k_r > 40:
        fg_corner_clean = False

print('fg_sizes_ok=%s' % fg_sizes_ok)
print('fg_outside_preserved=%s' % fg_outside_preserved)
print('fg_tile_updated=%s' % fg_tile_updated)
print('fg_corner_clean=%s' % fg_corner_clean)
'@
    $verifyFile = Join-Path $work 'verify.py'
    Set-FmsFileDoContent -LiteralPath $verifyFile -Value $verify -Encoding UTF8
    $raw = & $pythonExe $verifyFile $goodCapture $fakeRoot 2>&1
    $vExit = $LASTEXITCODE
    Assert-That 'verification probe exited 0' ($vExit -eq 0) "expected: exit 0 | actual: exit $vExit ($raw)"

    $m = @{}
    foreach ($line in $raw) {
        if ([string]$line -match '^([a-z0-9_]+)=(.*)$') { $m[$Matches[1]] = $Matches[2] }
    }
    Assert-That 'preview.png is 480x480 and pixel-identical to capture' ($m['preview_size'] -eq '480x480' -and $m['preview_exact'] -eq 'True') "actual: size=$($m['preview_size']) exact=$($m['preview_exact'])"
    Assert-That 'all 8 circular icons match declared sizes' ($m['circle_sizes_ok'] -eq 'True') "actual: $($m['circle_sizes_ok'])"
    Assert-That 'all 8 circular icons have transparent corners' ($m['corners_transparent'] -eq 'True') "actual: $($m['corners_transparent'])"
    Assert-That 'all 8 circular icons have opaque capture centre' ($m['centres_opaque'] -eq 'True') "actual: $($m['centres_opaque'])"
    Assert-That 'all 3 featureGraphic.png files stay 1024x500' ($m['fg_sizes_ok'] -eq 'True') "actual: $($m['fg_sizes_ok'])"
    Assert-That 'featureGraphic.png headlines and mockup outside tile are untouched' ($m['fg_outside_preserved'] -eq 'True') "actual: $($m['fg_outside_preserved'])"
    Assert-That 'featureGraphic.png icon tile reflects new capture' ($m['fg_tile_updated'] -eq 'True') "actual: $($m['fg_tile_updated'])"
    Assert-That 'featureGraphic.png tile corners reconstruct background without halo' ($m['fg_corner_clean'] -eq 'True') "actual: $($m['fg_corner_clean'])"
}
finally {
    Remove-FmsFileDoItem -Path $work -Permanent -IgnoreErrors
}

Write-Host ("derive-watchface-graphics.tests: {0} (run={1} skipped=0)" -f $(if ($script:fail -gt 0) { 'FAIL' } else { 'PASS' }), ($script:pass + $script:fail))
if ($script:fail -gt 0) { exit 1 }
exit 0
