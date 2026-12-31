<#
.SYNOPSIS
    Prepares the Android device with a structured test media layout for pre-release manual testing.

.DESCRIPTION
    Creates a directory structure on the device that covers every block in
    dev/PRE_RELEASE_MANUAL_TESTS.md:

    FastMediaSorter_Test/
      DCIM/            – Block 1 (browse, filter, sort) + Block 2 (player)
        _subfolder/    – Block 1.1 (subfolder navigation)
      Docs/            – Block 2.8 (PDF, TXT, EPUB) - exactly the four named fixtures
      DocsExtra/       – any other document found in the corpus (step 10b)
      OCR/             – Block 3  (image with embedded text)
      Audio/           – Block 2.6 (audio + LRC lyrics file)
      Ops/
        src/           – Blocks 1.3-1.9 (copy/move/rename/delete/overwrite)
        dst/           – empty destination (also pre-seeded for overwrite test)
      Edge/            – Block 15 (file without extension, large video)
      Empty/           – Block 15.4 (empty-folder placeholder)

    /sdcard/Android/media/com.test.prerelease/
                       – Block 1.8 (Android/media protected path)

    When multiple devices are connected the full setup runs on every device.

.PARAMETER DeviceId
    Optional ADB serial to seed. Without it every attached online device is seeded.

.NOTES
    File Name      : setup_test_media.ps1
    Author         : Antigravity
    Prerequisite   : ADB must be installed and in the PATH.
                     Connect device(s) with USB debugging enabled before running.

    Exit codes:
      0 - test media corpus pushed to target device(s).
      1 - invalid arguments, missing ADB/device, or missing test_media source directory.
#>

[CmdletBinding()]
param(
    # Seed only this device. Without it every attached device is seeded, which reached the owner's
    # phone whenever it sat beside the sweep emulator (Rule 35).
    [string]$DeviceId
)

$fmsGuard = "$PSScriptRoot/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Find-FmsFileDoProgram -Value Get-Command }

$ErrorActionPreference = "Stop"
. (Join-Path $PSScriptRoot 'filedo-cli.ps1')

# ── Paths ─────────────────────────────────────────────────────────────────────
. "$PSScriptRoot\project-paths.ps1"

# The corpus is hand-assembled and machine-local, so it gets its own override rather than a
# sink row; without one it falls inside the tree, where CLAUDE.md Rule 1 puts scratch data.
$LocalMediaDir = if ($env:FMS_TEST_MEDIA -and (Test-FmsFileDoPath $env:FMS_TEST_MEDIA)) {
    $env:FMS_TEST_MEDIA
} elseif (Test-FmsFileDoPath (Get-ProjectPath -Relative 'test_media')) {
    Get-ProjectPath -Relative 'test_media'
} else {
    Get-ProjectPath -Relative 'temp/test_media'
}
$DeviceDestDir = "/sdcard/Download/FastMediaSorter_Test"
$AndroidMediaDir = "/sdcard/Android/media/com.test.prerelease"

# ── ADB resolution ────────────────────────────────────────────────────────────
Write-Host "--- FastMediaSorter Pre-Release Test Media Setup ---" -ForegroundColor Cyan

$AdbExe = "adb"
$PossibleAdbPath = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
if (Test-FmsFileDoPath $PossibleAdbPath) {
    $AdbExe = $PossibleAdbPath
    Write-Host "ADB: $AdbExe" -ForegroundColor DarkGray
} elseif (-not (Find-FmsFileDoProgram "adb" -ErrorAction SilentlyContinue)) {
    Write-Error "ADB not found. Add Android SDK platform-tools to PATH or install to $env:LOCALAPPDATA\Android\Sdk\platform-tools"
}

# Collect all connected device serials
$rawDevices = & $AdbExe devices
$serials = $rawDevices |
    Select-Object -Skip 1 |
    Where-Object { $_ -match "\sdevice$" } |
    ForEach-Object { ($_ -split "\s+")[0] }

if ($DeviceId) {
    if (@($serials) -notcontains $DeviceId) {
        Write-Error "Device '$DeviceId' is not attached and online."
    }
    $serials = @($DeviceId)
}

if (@($serials).Count -eq 0) {
    Write-Error "No active ADB device. Connect a device/emulator with USB debugging enabled."
}
Write-Host "Found $($serials.Count) device(s): $($serials -join ', ')" -ForegroundColor Green
Write-Host "Using test media source: $LocalMediaDir" -ForegroundColor Green

# ── Source check ──────────────────────────────────────────────────────────────
if (-not (Test-FmsFileDoPath $LocalMediaDir)) {
    Write-Error "test_media directory not found: $LocalMediaDir"
}

$script:PushedFiles = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::OrdinalIgnoreCase)
$script:FolderHashes = @{}

function New-MissingSyntheticFixtures {
    param([string]$TargetDir)
    $specs = @(
        @{ Name = 'test_image_02_green.png';  Color = '#2E7D32'; Label = 'GREEN 02' },
        @{ Name = 'test_image_03_blue.png';   Color = '#1565C0'; Label = 'BLUE 03' },
        @{ Name = 'test_image_04_orange.png'; Color = '#EF6C00'; Label = 'ORANGE 04' },
        @{ Name = 'test_image_05_purple.png'; Color = '#6A1B9A'; Label = 'PURPLE 05' },
        @{ Name = 'test_image_06_teal.png';   Color = '#00695C'; Label = 'TEAL 06' },
        @{ Name = 'test_image_07_yellow.png'; Color = '#F9A825'; Label = 'YELLOW 07' },
        @{ Name = 'test_image_08_pink.png';   Color = '#AD1457'; Label = 'PINK 08' },
        @{ Name = 'test_image_09_gray.png';   Color = '#455A64'; Label = 'GRAY 09' },
        @{ Name = 'test_image_10_black.png';  Color = '#212121'; Label = 'BLACK 10' }
    )
    $needPngs = @($specs | Where-Object { -not (Test-FmsFileDoPath -LiteralPath (Join-Path $TargetDir $_.Name)) })
    $panoPath = Join-Path $TargetDir 'image1.jpg'
    $needPano = -not (Test-FmsFileDoPath -LiteralPath $panoPath)
    if ($needPngs.Count -eq 0 -and -not $needPano) { return }

    Add-Type -AssemblyName System.Drawing
    foreach ($sp in $needPngs) {
        $out = Join-Path $TargetDir $sp.Name
        $bmp = New-Object System.Drawing.Bitmap 512, 512
        $g = [System.Drawing.Graphics]::FromImage($bmp)
        try {
            $bg = [System.Drawing.ColorTranslator]::FromHtml($sp.Color)
            $g.Clear($bg)
            $g.FillRectangle([System.Drawing.Brushes]::Red, 0, 0, 48, 48)
            $g.FillRectangle([System.Drawing.Brushes]::Lime, 464, 0, 48, 48)
            $g.FillRectangle([System.Drawing.Brushes]::Blue, 0, 464, 48, 48)
            $g.FillRectangle([System.Drawing.Brushes]::Yellow, 464, 464, 48, 48)
            $fmt = New-Object System.Drawing.StringFormat
            $fmt.Alignment = 'Center'; $fmt.LineAlignment = 'Center'
            $font = New-Object System.Drawing.Font 'Arial', 42, ([System.Drawing.FontStyle]::Bold), ([System.Drawing.GraphicsUnit]::Pixel)
            $g.DrawString($sp.Label, $font, [System.Drawing.Brushes]::White, 256, 256, $fmt)
            $bmp.Save($out, [System.Drawing.Imaging.ImageFormat]::Png)
            Write-Host "  [synth] generated $($sp.Name)" -ForegroundColor DarkGray
        } finally {
            $g.Dispose(); $bmp.Dispose()
        }
    }
    if ($needPano) {
        $bmp = New-Object System.Drawing.Bitmap 3600, 900
        $g = [System.Drawing.Graphics]::FromImage($bmp)
        try {
            $rect = New-Object System.Drawing.Rectangle 0, 0, 3600, 900
            $brush = New-Object System.Drawing.Drawing2D.LinearGradientBrush $rect, ([System.Drawing.Color]::DarkSlateBlue), ([System.Drawing.Color]::Teal), 0.0
            $g.FillRectangle($brush, $rect)
            $pen = New-Object System.Drawing.Pen ([System.Drawing.Color]::FromArgb(90, 255, 255, 255)), 4
            for ($gx = 300; $gx -lt 3600; $gx += 300) { $g.DrawLine($pen, $gx, 0, $gx, 900) }
            $g.FillRectangle([System.Drawing.Brushes]::Red, 0, 0, 80, 80)
            $g.FillRectangle([System.Drawing.Brushes]::Lime, 3520, 0, 80, 80)
            $g.FillRectangle([System.Drawing.Brushes]::Blue, 0, 820, 80, 80)
            $g.FillRectangle([System.Drawing.Brushes]::Yellow, 3520, 820, 80, 80)
            $fmt = New-Object System.Drawing.StringFormat
            $fmt.Alignment = 'Center'; $fmt.LineAlignment = 'Center'
            $font = New-Object System.Drawing.Font 'Arial', 96, ([System.Drawing.FontStyle]::Bold), ([System.Drawing.GraphicsUnit]::Pixel)
            $g.DrawString('PANORAMA 3600x900', $font, [System.Drawing.Brushes]::White, 1800, 450, $fmt)
            $bmp.Save($panoPath, [System.Drawing.Imaging.ImageFormat]::Jpeg)
            Write-Host '  [synth] generated image1.jpg (3600x900 panorama)' -ForegroundColor DarkGray
        } finally {
            $g.Dispose(); $bmp.Dispose()
        }
    }
}

New-MissingSyntheticFixtures -TargetDir $LocalMediaDir

# ── Per-device helpers ────────────────────────────────────────────────────────
# $script:CurrentSerial is set at the top of the per-device loop below.

function Push-File {
    param([string[]]$Local, [string]$Remote, [string]$Label, [switch]$AllowDuplicate)
    $found = $null
    foreach ($cand in $Local) {
        $src = Join-Path $LocalMediaDir $cand
        if (Test-FmsFileDoPath $src) {
            $found = $cand
            break
        }
    }
    if (-not $found -and $Local.Count -gt 0) {
        $ext = [System.IO.Path]::GetExtension($Local[0])
        if ($ext) {
            $matched = Get-FmsFileDoChildItem -Path $LocalMediaDir -Filter "*$ext" -ErrorAction SilentlyContinue |
                Where-Object { $AllowDuplicate -or -not $script:PushedFiles.Contains($_.Name) } |
                Select-Object -First 1
            if ($matched) {
                $found = $matched.Name
            }
        }
    }
    if (-not $found) {
        Write-Warning "  SKIP (no distinct local match): $($Local -join ' | ')"
        return
    }
    $srcPath = Join-Path $LocalMediaDir $found
    $md5 = Get-FmsFileDoHash -Path $srcPath -Algorithm MD5
    foreach ($folder in @('DCIM', 'Audio', 'Docs')) {
        $prefix = "$DeviceDestDir/$folder/"
        if ($Remote.StartsWith($prefix, [System.StringComparison]::OrdinalIgnoreCase)) {
            if (-not $script:FolderHashes.ContainsKey($folder)) { $script:FolderHashes[$folder] = @{} }
            if ($script:FolderHashes[$folder].ContainsKey($md5)) {
                Write-Warning "  WARN duplicate MD5 in ${folder}: $Remote matches $($script:FolderHashes[$folder][$md5]) ($md5)"
            } else {
                $script:FolderHashes[$folder][$md5] = $Remote
            }
        }
    }
    Write-Host "  [$Label] $found -> $Remote" -ForegroundColor DarkGray
    & $AdbExe -s $script:CurrentSerial push $srcPath $Remote | Out-Null
    [void]$script:PushedFiles.Add($found)
}

function New-DeviceDir {
    param([string]$Path)
    & $AdbExe -s $script:CurrentSerial shell "mkdir -p `"$Path`"" | Out-Null
}

# ── Run setup on every connected device ──────────────────────────────────────
foreach ($serial in $serials) {
    $script:CurrentSerial = $serial
    Write-Host "`n========================================" -ForegroundColor Cyan
    Write-Host " Setting up device: $serial" -ForegroundColor Cyan
    Write-Host "========================================" -ForegroundColor Cyan

    # ── 1. Wipe previous run ──────────────────────────────────────────────────
    Write-Host "`n[1/11] Cleaning device directories..." -ForegroundColor Yellow
    & $AdbExe -s $serial shell "rm -rf `"$DeviceDestDir`""
    & $AdbExe -s $serial shell "rm -rf `"$AndroidMediaDir`""

    # ── 2. Create folder skeleton ─────────────────────────────────────────────
    Write-Host "[2/11] Creating directory structure..." -ForegroundColor Yellow
    foreach ($dir in @(
        "$DeviceDestDir/DCIM/_subfolder",
        "$DeviceDestDir/Docs",
        "$DeviceDestDir/DocsExtra",
        "$DeviceDestDir/OCR",
        "$DeviceDestDir/Audio",
        "$DeviceDestDir/Ops/src",
        "$DeviceDestDir/Ops/dst",
        "$DeviceDestDir/Edge",
        "$DeviceDestDir/Empty",
        "$DeviceDestDir/S0029",
        "$DeviceDestDir/S0048",
        $AndroidMediaDir
    )) {
        New-DeviceDir $dir
    }

    # ── 3. DCIM - Block 1 (browse/filter/sort) + Block 2 (player) ─────────────
    Write-Host "[3/11] Pushing DCIM files (images, video, audio)..." -ForegroundColor Yellow

    #  3a. Images with "IMG_" prefix (for filter "name contains IMG" - Block 1.2)
    Push-File "test_image_02_green.png"  "$DeviceDestDir/DCIM/IMG_001_green.png"   "IMG filter"
    Push-File "test_image_03_blue.png"   "$DeviceDestDir/DCIM/IMG_002_blue.png"    "IMG filter"
    Push-File "test_image_04_orange.png" "$DeviceDestDir/DCIM/IMG_003_orange.png"  "IMG filter"
    Push-File "test_image_05_purple.png" "$DeviceDestDir/DCIM/IMG_004_purple.png"  "IMG filter"
    Push-File "test_image_06_teal.png"   "$DeviceDestDir/DCIM/IMG_005_teal.png"    "IMG filter"

    #  3b. Non-IMG images (must NOT appear when filter "IMG" is active - Block 1.2)
    Push-File "photo1.jpg"               "$DeviceDestDir/DCIM/photo_001.jpg"        "photo"
    Push-File "photo2.jpg"               "$DeviceDestDir/DCIM/photo_002.jpg"        "photo"
    Push-File "image_large.jpg"          "$DeviceDestDir/DCIM/photo_large.jpg"      "photo >1MB"
    Push-File "image_large (1).jpg"      "$DeviceDestDir/DCIM/photo_large_2.jpg"    "photo >1MB"
    Push-File "image1.jpg"               "$DeviceDestDir/DCIM/photo_panorama.jpg"   "photo"
    Push-File "image3.webp"              "$DeviceDestDir/DCIM/photo_webp_001.webp"  "webp"
    Push-File "image4.webp"              "$DeviceDestDir/DCIM/photo_webp_002.webp"  "webp"
    Push-File "Screenshot_Instagram.png" "$DeviceDestDir/DCIM/screenshot_001.png"  "screenshot"
    Push-File "20260101_154510.jpg"      "$DeviceDestDir/DCIM/shot_20260101_a.jpg"  "camera shot"
    Push-File "20260101_155306.jpg"      "$DeviceDestDir/DCIM/shot_20260101_b.jpg"  "camera shot"

    #  3c. Video - Block 2.5
    Push-File "test_video.mp4"           "$DeviceDestDir/DCIM/video_sample.mp4"     "video"
    Push-File "VID_20260117_041714_254.mp4" "$DeviceDestDir/DCIM/video_large.mp4"  "video large"

    #  3d. Subfolder - Block 1.1 subfolder navigation
    Push-File "test_image_07_yellow.png" "$DeviceDestDir/DCIM/_subfolder/sub_photo_01.png" "subfolder"
    Push-File "test_image_08_pink.png"   "$DeviceDestDir/DCIM/_subfolder/sub_photo_02.png" "subfolder"
    Push-File "test_image_09_gray.png"   "$DeviceDestDir/DCIM/_subfolder/sub_photo_03.png" "subfolder"

    # ── 4. Audio - Block 2.6 (audio player + lyrics) ─────────────────────────
    Write-Host "[4/11] Pushing audio files..." -ForegroundColor Yellow

    Push-File "frank_sinatra_My_way.mp3" "$DeviceDestDir/Audio/frank_sinatra_My_way.mp3"   "audio"
    Push-File "10 - I'm So Tired.flac"  "$DeviceDestDir/Audio/test_audio_flac.flac"        "audio flac"
    Push-File "adele_skyfall.mp3"        "$DeviceDestDir/Audio/adele_skyfall.mp3"           "audio"

    # LRC lyrics file alongside the MP3 (same base name) - Block 2.6 lyrics test
    & $AdbExe -s $serial shell @"
printf '[00:00.00]My Way - Frank Sinatra\n[00:06.00]And now, the end is near\n[00:11.00]And so I face the final curtain\n[00:17.00]My friend, I ll say it clear\n[00:22.00]I ll state my case, of which I m certain\n' > "$DeviceDestDir/Audio/frank_sinatra_My_way.lrc"
"@ | Out-Null
    Write-Host "  [lyrics] frank_sinatra_My_way.lrc created on device" -ForegroundColor DarkGray

    # ── 5. Docs - Block 2.8 (PDF, EPUB, TXT) ─────────────────────────────────
    Write-Host "[5/11] Pushing document files..." -ForegroundColor Yellow

    Push-File @("romcom.pdf", "Zhyhunenko.pdf") "$DeviceDestDir/Docs/test_doc_romcom.pdf"  "PDF"
    Push-File "Scanned_20221101-2106.pdf"      "$DeviceDestDir/Docs/test_doc_scanned.pdf" "PDF scanned"
    Push-File @("easy-a.epub", "Пелевин_В_Круть_Трансгуманизм_4_2024.epub") "$DeviceDestDir/Docs/test_book.epub" "EPUB"

    # TXT file created inline on device
    & $AdbExe -s $serial shell @"
printf 'FastMediaSorter Pre-Release Manual Test\n========================================\nThis text file is used in Block 2.8 (document viewer test).\nLine 4. Line 5. Line 6. Line 7. Line 8. Line 9. Line 10.\nEnd of file.\n' > "$DeviceDestDir/Docs/readme.txt"
"@ | Out-Null
    Write-Host "  [TXT] readme.txt created on device" -ForegroundColor DarkGray

    # ── 6. OCR - Block 3 (image with readable text) ───────────────────────────
    Write-Host "[6/11] Pushing OCR test image..." -ForegroundColor Yellow

    Push-File "Screenshot_Instagram.png"       "$DeviceDestDir/OCR/ocr_screenshot_text.png" "OCR"
    Push-File "comeon 2 Tell us all what you can about this data.jpg" "$DeviceDestDir/OCR/ocr_data_table.jpg" "OCR data"

    # ── 7. Ops - Blocks 1.3-1.9 (copy / move / rename / delete / overwrite) ───
    Write-Host "[7/11] Pushing Ops/src files (real images, not stubs)..." -ForegroundColor Yellow

    Push-File "test_image_02_green.png"  "$DeviceDestDir/Ops/src/IMG_copy_01.png"       "ops copy"
    Push-File "test_image_03_blue.png"   "$DeviceDestDir/Ops/src/IMG_copy_02.png"       "ops copy"
    Push-File "test_image_04_orange.png" "$DeviceDestDir/Ops/src/IMG_copy_03.png"       "ops copy"
    Push-File "test_image_05_purple.png" "$DeviceDestDir/Ops/src/IMG_move_01.png"       "ops move"
    Push-File "test_image_06_teal.png"   "$DeviceDestDir/Ops/src/IMG_move_02.png"       "ops move"
    Push-File "test_image_07_yellow.png" "$DeviceDestDir/Ops/src/ops_rename_me.png"     "ops rename"
    Push-File "test_image_08_pink.png"   "$DeviceDestDir/Ops/src/ops_delete_soft.png"   "ops delete"
    Push-File "test_image_09_gray.png"   "$DeviceDestDir/Ops/src/ops_undo_me.png"       "ops undo"
    Push-File "test_image_10_black.png"  "$DeviceDestDir/Ops/src/ops_overwrite_A.png"   "ops overwrite"
    Push-File "test_image_02_green.png"  "$DeviceDestDir/Ops/src/ops_overwrite_B.png"   "ops overwrite" -AllowDuplicate
    Push-File "test_image_03_blue.png"   "$DeviceDestDir/Ops/dst/ops_overwrite_A.png"   "dst pre-seed" -AllowDuplicate

    # ── 8. Edge cases - Block 15 ──────────────────────────────────────────────
    Write-Host "[8/11] Setting up edge-case files..." -ForegroundColor Yellow

    & $AdbExe -s $serial shell @"
printf 'This file has no extension. FastMediaSorter should display it without crashing.\nIt should appear in Browse and open a fallback view in Player.\n' > "$DeviceDestDir/Edge/file_without_extension"
"@ | Out-Null
    Write-Host "  [edge] file_without_extension created" -ForegroundColor DarkGray

    Push-File "Planet Unknown.2016.WEB-DL 1080p.mkv" "$DeviceDestDir/Edge/video_large_200mb.mkv" "large video"
    Write-Host "  [edge] Empty/ folder ready" -ForegroundColor DarkGray

    # Android/media protected path - Block 1.8
    $androidMediaResult = & $AdbExe -s $serial shell "ls `"$AndroidMediaDir`"" 2>&1
    if ($LASTEXITCODE -eq 0) {
        Push-File "test_image_02_green.png" "$AndroidMediaDir/protected_file_01.png" "android/media"
        Push-File "test_image_03_blue.png"  "$AndroidMediaDir/protected_file_02.png" "android/media"
        Write-Host "  [android/media] Files pushed to $AndroidMediaDir" -ForegroundColor DarkGray
    } else {
        Write-Warning "  Cannot write to $AndroidMediaDir (Android 11+ restriction)."
        Write-Warning "  For Block 1.8: use real Telegram/WhatsApp folder on the device instead."
    }

    # ── 9. S0029 - Resume Position (long + short video) ─────────────────────
    Write-Host "[9/11] Pushing S0029 video files (resume-position tests)..." -ForegroundColor Yellow

    # long.mp4 : duration > 100 s  → R1 (STATE_ENDED), R2 (near-end 5 s), R3 (50% resume)
    # short.mp4: duration ≤ 60 s   → R4 (near-end 5% ≈ 3 s)
    Push-File "long.mp4"  "$DeviceDestDir/S0029/long.mp4"  "S0029 long"
    Push-File "short.mp4" "$DeviceDestDir/S0029/short.mp4" "S0029 short"

    # ── 10. S0047/S0048 - SFTP recovery + Info Dialog metadata (local copy) ─
    Write-Host "[10/11] Pushing S0047/S0048 audio files (info-dialog + SFTP tests)..." -ForegroundColor Yellow

    # test.flac    : FLAC with artist/album/year tags + embedded cover art  → I1
    # test_cbr.mp3 : CBR MP3, ID3v2 tags, LAME header, exact bitrate        → I2
    # test_vbr.mp3 : VBR MP3, no Xing/LAME header (bitrate field must hide)  → I3
    Push-File "test.flac"     "$DeviceDestDir/S0048/test.flac"     "S0048 flac"
    Push-File "test_cbr.mp3"  "$DeviceDestDir/S0048/test_cbr.mp3"  "S0048 cbr"
    Push-File "test_vbr.mp3"  "$DeviceDestDir/S0048/test_vbr.mp3"  "S0048 vbr"

    # ── 10b. Push any remaining files from $LocalMediaDir ───────────────────
    Write-Host "[10b/11] Pushing remaining files from test media directory..." -ForegroundColor Yellow
    $allLocalFiles = Get-FmsFileDoChildItem -Path $LocalMediaDir -File -ErrorAction SilentlyContinue
    foreach ($localItem in $allLocalFiles) {
        if ($script:PushedFiles.Contains($localItem.Name)) { continue }
        $ext = $localItem.Extension.ToLowerInvariant()
        # Documents never go to Docs/: the Maestro document flows assume its four named fixtures fit
        # on one screen, and a corpus carrying 27 extra documents pushed readme.txt below the fold.
        $subDir = switch ($ext) {
            { $_ -in '.pdf', '.epub', '.txt', '.doc', '.docx' } { 'DocsExtra' }
            { $_ -in '.mp3', '.flac', '.ogg', '.wav', '.m4a', '.lrc' } { 'Audio' }
            { $_ -in '.jpg', '.jpeg', '.png', '.webp', '.avif', '.gif', '.bmp' } { 'DCIM' }
            { $_ -in '.mp4', '.mkv', '.webm', '.mov', '.3gp', '.avi' } { 'DCIM' }
            default { 'DCIM' }
        }
        $destPath = "$DeviceDestDir/$subDir/$($localItem.Name)"
        Write-Host "  [extra $subDir] $($localItem.Name) -> $destPath" -ForegroundColor DarkGray
        & $AdbExe -s $script:CurrentSerial push $localItem.FullName $destPath | Out-Null
        [void]$script:PushedFiles.Add($localItem.Name)
    }

    # ── 11. Media Store scan ─────────────────────────────────────────────────
    Write-Host "[11/11] Triggering Media Store scan..." -ForegroundColor Yellow
    $deviceFilePaths = & $AdbExe -s $serial shell "find `"$DeviceDestDir`" -type f" 2>&1 |
        Where-Object { $_ -match "^/" }
    $scannedCount = 0
    foreach ($filePath in $deviceFilePaths) {
        $cleanPath = $filePath.Trim()
        if ([string]::IsNullOrEmpty($cleanPath)) { continue }
        & $AdbExe -s $serial shell "am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d 'file://$cleanPath'" 2>&1 | Out-Null
        $scannedCount++
    }
    Write-Host "  Scan broadcasts sent for $scannedCount files" -ForegroundColor DarkGray
    Wait-FmsFileDoDuration -Seconds 3  # give MediaStore time to process

    Write-Host "  Done: $serial" -ForegroundColor Green
}

# ── Summary ───────────────────────────────────────────────────────────────────
Write-Host ""
Write-Host "═══════════════════════════════════════════════════" -ForegroundColor Cyan
Write-Host " Test media ready on $($serials.Count) device(s) - test-android.md" -ForegroundColor Cyan
Write-Host "═══════════════════════════════════════════════════" -ForegroundColor Cyan
Write-Host ""
Write-Host " Folder layout -> add as LOCAL resources in app:" -ForegroundColor White
Write-Host "  DCIM/        -> 'LOCAL - DCIM'    (Blocks 1, 2)"
Write-Host "  Audio/       -> 'LOCAL - Audio'   (Block 2.6)"
Write-Host "  Docs/        -> 'LOCAL - Docs'    (Block 2.8)"
Write-Host "  OCR/         -> 'LOCAL - OCR'     (Block 3)"
Write-Host "  Ops/src/     -> 'LOCAL - OpsSrc'  (Blocks 1.3-1.9)"
Write-Host "  Ops/dst/     -> 'LOCAL - Dest'    (copy/move destination)"
Write-Host "  Empty/       -> 'LOCAL - Empty'   (Block 15.4)"
Write-Host "  Edge/        -> 'LOCAL - Edge'    (Block 15.3, 15.5)"
Write-Host "  S0029/       -> 'LOCAL - S0029'  (R1-R4 resume position)"
Write-Host "  S0048/       -> 'LOCAL - S0048'  (I1-I6 info-dialog metadata)"
Write-Host ""
Write-Host " S0029 prerequisites (SKIP files in $LocalMediaDir if missing):" -ForegroundColor White
Write-Host "  long.mp4  - duration > 100 s (R1 STATE_ENDED, R2 near-end 5 s, R3 50%)"
Write-Host "  short.mp4 - duration <= 60 s  (R4 near-end 5% ~= 3 s)"
Write-Host ""
Write-Host " S0047/S0048 prerequisites (SKIP files in $LocalMediaDir if missing):" -ForegroundColor White
Write-Host "  test.flac    - FLAC with artist/album/year tags + embedded cover (I1)"
Write-Host "  test_cbr.mp3 - CBR MP3, ID3v2, LAME header, exact bitrate      (I2)"
Write-Host "  test_vbr.mp3 - VBR MP3, no Xing/LAME header, bitrate must hide  (I3)"
Write-Host ""
Write-Host " Android/media path (Block 1.8):" -ForegroundColor White
Write-Host "  $AndroidMediaDir"
Write-Host "  -> Add as 'LOCAL - Android/media' resource"
Write-Host "  -> If empty: see warning above -- use Telegram folder instead"
Write-Host ""
Write-Host " Filter test (Block 1.2):" -ForegroundColor White
Write-Host "  Filter 'IMG' -> should show 5 files (IMG_001..IMG_005)"
Write-Host "  Filter '>1MB' -> should show photo_large*, video_sample, video_large"
Write-Host ""
Write-Host " Lyrics test (Block 2.6):" -ForegroundColor White
Write-Host "  Open Audio/frank_sinatra_My_way.mp3 -> .lrc file is alongside"
Write-Host ""
Write-Host " Overwrite test (Block 1.9):" -ForegroundColor White
Write-Host "  Copy 'ops_overwrite_A.png' from Ops/src -> Ops/dst (already there)"
Write-Host "  -> overwrite dialog must appear"
Write-Host ""
Write-Host " All device paths are under:" -ForegroundColor DarkGray
Write-Host "  $DeviceDestDir" -ForegroundColor DarkGray
Write-Host ""
