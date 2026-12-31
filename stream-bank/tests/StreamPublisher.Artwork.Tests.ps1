. (Join-Path $PSScriptRoot 'TestSettings.ps1')
$modulePath = Join-Path $PSScriptRoot '..\modules\StreamPublisher.Artwork.ps1'
$MaxAtlasBytes = 1024
$LogoCacheDir = $TestDrive
$FaviconTimeoutSec = 1
$FaviconS2Fallback = $false
$FaviconThrottle = 1
$DomainFallback = $false
$FfmpegPath = ''
$PreviewFrameDir = $TestDrive
. (Join-Path $PSScriptRoot '..\modules\StreamPublisher.Common.ps1')
. $modulePath

Describe 'StreamPublisher.Artwork' {
    It 'keeps the favicon atlas geometry contract' {
        $script:FaviconTile | Should Be 32
        $script:FaviconCols | Should Be 16
    }

    It 'accepts an atlas at the byte ceiling' {
        $path = Join-Path $TestDrive 'atlas-ok.bin'
        [IO.File]::WriteAllBytes($path, (New-Object byte[] 1024))
        { Assert-AtlasBudget -Run (New-TestRun) -Path $path -Tiles 16 } | Should Not Throw
    }

    It 'rejects and removes an over-budget atlas' {
        $path = Join-Path $TestDrive 'atlas-over.bin'
        [IO.File]::WriteAllBytes($path, (New-Object byte[] 1025))
        $threw = $false
        try { Assert-AtlasBudget -Run (New-TestRun) -Path $path -Tiles 16 } catch { $threw = $true }
        $threw | Should Be $true
        Test-Path $path | Should Be $false
    }

    It 'packs one tile for different homepages whose cached logo is the same picture' {
        Add-Type -AssemblyName System.Drawing
        $oldLogoDir = $LogoCacheDir
        try {
            $LogoCacheDir = Join-Path $TestDrive 'logo-copies'
            New-Item -ItemType Directory -Path $LogoCacheDir -Force | Out-Null
            $colors = @([System.Drawing.Color]::DarkBlue, [System.Drawing.Color]::DarkBlue, [System.Drawing.Color]::DarkGreen)
            $rows = foreach ($i in 0..2) {
                $homepage = "https://station$i.example.test/"
                $bmp = [System.Drawing.Bitmap]::new(128, 128)
                $g = [System.Drawing.Graphics]::FromImage($bmp)
                try {
                    $g.Clear($colors[$i])
                    $bmp.Save((Get-LogoCacheFile -homepage $homepage -dir $LogoCacheDir), [System.Drawing.Imaging.ImageFormat]::Png)
                }
                finally { $g.Dispose(); $bmp.Dispose() }
                [pscustomobject]@{ url = "https://stream$i.example.test/live"; homepage = $homepage; media_kind = 'AUDIO' }
            }

            $tiles = @(Select-LogoRows -Run (New-TestRun) -Rows $rows)
            $tiles.Count | Should Be 2
            ($tiles[0].Urls -join ',') | Should Be 'https://stream0.example.test/live,https://stream1.example.test/live'
            ($tiles[1].Urls -join ',') | Should Be 'https://stream2.example.test/live'
        }
        finally { $LogoCacheDir = $oldLogoDir }
    }

    It 'enforces the 48 MiB preview tile pack ceiling and restores backup when over cap' {
        $packPath = Join-Path $TestDrive 'preview-pack-cap.zip'
        $backupPath = Join-Path $TestDrive 'preview-pack-cap.zip.bak'
        [IO.File]::WriteAllBytes($packPath, (New-Object byte[] 1024))
        { Assert-PreviewTilePackBudget -Run (New-TestRun) -Path $packPath -Tiles 10 -MaxBytes 1024 } | Should Not Throw

        [IO.File]::WriteAllBytes($backupPath, [byte[]]@(1, 2, 3))
        [IO.File]::WriteAllBytes($packPath, (New-Object byte[] 1025))
        $threw = $false
        try { Assert-PreviewTilePackBudget -Run (New-TestRun) -Path $packPath -Tiles 10 -MaxBytes 1024 -RestoreFrom $backupPath } catch { $threw = $true }
        $threw | Should Be $true
        (Get-Item -LiteralPath $packPath).Length | Should Be 3
    }

    It 'builds channel-preview-tiles.zip directly from cached frames without creating a sprite sheet' {
        Add-Type -AssemblyName System.Drawing
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $frameDir = Join-Path $TestDrive 'direct-frames'
        New-Item -ItemType Directory -Path $frameDir -Force | Out-Null

        $oldFrameDir = $PreviewFrameDir
        $oldCacheOnly = $PreviewFromCacheOnly
        $oldRefresh = $RefreshPreviewFrames
        $oldThrottle = $PreviewThrottle
        $oldTimeout = $PreviewCaptureTimeoutSec
        $oldQuality = $TilePackQuality
        $oldMaxPack = $MaxPreviewTilePackBytes
        try {
            $PreviewFrameDir = $frameDir
            $PreviewFromCacheOnly = $true
            $RefreshPreviewFrames = $false
            $PreviewThrottle = 2
            $PreviewCaptureTimeoutSec = 5
            $TilePackQuality = 80
            $MaxPreviewTilePackBytes = 50331648

            $rows = @(
                [pscustomobject]@{ url = 'https://direct.example.test/one.m3u8'; media_kind = 'VIDEO' },
                [pscustomobject]@{ url = 'https://direct.example.test/two.m3u8'; media_kind = 'VIDEO' }
            )
            foreach ($idx in 0, 1) {
                $png = Get-PreviewFrameFile -Url $rows[$idx].url -Dir $frameDir
                $bmp = [System.Drawing.Bitmap]::new(240, 135)
                $g = [System.Drawing.Graphics]::FromImage($bmp)
                try {
                    $g.Clear($(if ($idx -eq 0) { [System.Drawing.Color]::DarkBlue } else { [System.Drawing.Color]::DarkGreen }))
                    $bmp.Save($png, [System.Drawing.Imaging.ImageFormat]::Png)
                }
                finally {
                    $g.Dispose()
                    $bmp.Dispose()
                }
            }

            $outZip = Join-Path $TestDrive 'channel-preview-tiles-direct.zip'
            $coordsPath = Join-Path $TestDrive 'channel-preview-coords-direct.json'
            $sheetCheck = Join-Path $TestDrive 'channel-preview-atlas.webp'
            $count = Build-ChannelPreviewTilePackFromFrames -Run (New-TestRun) -Rows $rows -OutZip $outZip -CoordsFile $coordsPath -Quality 80
            $count | Should Be 2
            Test-Path -LiteralPath $sheetCheck | Should Be $false

            $zip = [System.IO.Compression.ZipFile]::OpenRead($outZip)
            try {
                (@($zip.Entries | ForEach-Object { $_.FullName }) -join ',') | Should Be '0,1'
                foreach ($entry in $zip.Entries) {
                    $entry.CompressedLength | Should Be $entry.Length
                    $ms = [System.IO.MemoryStream]::new()
                    $es = $entry.Open()
                    try { $es.CopyTo($ms) } finally { $es.Dispose() }
                    $bytes = $ms.ToArray()
                    $ms.Dispose()
                    [System.Text.Encoding]::ASCII.GetString($bytes, 0, 4) | Should Be 'RIFF'
                    [System.Text.Encoding]::ASCII.GetString($bytes, 8, 4) | Should Be 'WEBP'
                }
            }
            finally { $zip.Dispose() }

            $coords = Get-Content -LiteralPath $coordsPath -Raw | ConvertFrom-Json
            $coords.'https://direct.example.test/one.m3u8' | Should Be 0
            $coords.'https://direct.example.test/two.m3u8' | Should Be 1
        }
        finally {
            $PreviewFrameDir = $oldFrameDir
            $PreviewFromCacheOnly = $oldCacheOnly
            $RefreshPreviewFrames = $oldRefresh
            $PreviewThrottle = $oldThrottle
            $PreviewCaptureTimeoutSec = $oldTimeout
            $TilePackQuality = $oldQuality
            $MaxPreviewTilePackBytes = $oldMaxPack
        }
    }
}

Describe 'export-artwork-vectors' {
    $exportScript = Join-Path $PSScriptRoot '..\tools\export-artwork-vectors.ps1'
    $vecDir = Join-Path $TestDrive 'artwork-vectors'

    It 'generates all 18 deterministic conformance vectors and self-verifies' {
        & $exportScript -OutDir $vecDir
        $LASTEXITCODE | Should Be 0
        (Get-ChildItem -LiteralPath $vecDir -File).Count | Should Be 18
    }

    It 'covers the manifest positive and negative cases' {
        $valid = Get-Content -LiteralPath (Join-Path $vecDir 'manifest-valid.json') -Raw | ConvertFrom-Json
        $valid.schemaVersion | Should Be 1
        [string]::IsNullOrWhiteSpace($valid.sets.channelPreview.stamp) | Should Be $false
        [string]::IsNullOrWhiteSpace($valid.sets.streamLogo.stamp) | Should Be $false

        $badJson = $false
        try { $null = Get-Content -LiteralPath (Join-Path $vecDir 'manifest-unparseable.json') -Raw | ConvertFrom-Json } catch { $badJson = $true }
        $badJson | Should Be $true

        $higher = Get-Content -LiteralPath (Join-Path $vecDir 'manifest-higher-schema.json') -Raw | ConvertFrom-Json
        $higher.schemaVersion | Should Be 2

        $unknown = Get-Content -LiteralPath (Join-Path $vecDir 'manifest-unknown-set.json') -Raw | ConvertFrom-Json
        [string]::IsNullOrWhiteSpace($unknown.sets.channelBanner.stamp) | Should Be $false

        $over = Get-Content -LiteralPath (Join-Path $vecDir 'manifest-over-cap.json') -Raw | ConvertFrom-Json
        ([long]$over.sets.streamLogo.files[0].size -gt 67108864L) | Should Be $true
    }

    It 'covers valid, non-decimal, truncated tile packs and stale sidecar' {
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $zLogo = [System.IO.Compression.ZipFile]::OpenRead((Join-Path $vecDir 'stream-logo-tiles-valid.zip'))
        try {
            (@($zLogo.Entries | ForEach-Object { $_.FullName }) -join ',') | Should Be '0,1,2'
        }
        finally { $zLogo.Dispose() }

        $zNonDec = [System.IO.Compression.ZipFile]::OpenRead((Join-Path $vecDir 'tile-pack-non-decimal-entry.zip'))
        try {
            (@($zNonDec.Entries | ForEach-Object { $_.FullName }) -contains 'cover.webp') | Should Be $true
        }
        finally { $zNonDec.Dispose() }

        $truncThrew = $false
        try {
            $zTrunc = [System.IO.Compression.ZipFile]::OpenRead((Join-Path $vecDir 'tile-pack-truncated.zip'))
            $zTrunc.Dispose()
        }
        catch { $truncThrew = $true }
        $truncThrew | Should Be $true

        $stale = Get-Content -LiteralPath (Join-Path $vecDir 'coords-stale-index.json') -Raw | ConvertFrom-Json
        $stale.'https://vector.example/stale-past-end' | Should Be 9999
        $stale.'https://vector.example/stale-negative' | Should Be -1
    }

    It 'covers over-cap sheets and matches every PROVENANCE.txt sha256 digest' {
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $zCat = [System.IO.Compression.ZipFile]::OpenRead((Join-Path $vecDir 'catalog-sheet-over-cap.zip'))
        try {
            $zCat.Entries[0].FullName | Should Be 'streams.csv'
            $zCat.Entries[1].FullName | Should Be 'favicon-atlas.png'
            $zCat.Entries[1].Length | Should Be 31457281L
        }
        finally { $zCat.Dispose() }

        $zWebp = [System.IO.Compression.ZipFile]::OpenRead((Join-Path $vecDir 'sheet-over-cap-logo.webp.zip'))
        try {
            $zWebp.Entries[0].FullName | Should Be 'stream-logo-atlas-over-cap.webp'
            $zWebp.Entries[0].Length | Should Be 50331650L
        }
        finally { $zWebp.Dispose() }

        $provLines = Get-Content -LiteralPath (Join-Path $vecDir 'PROVENANCE.txt') | Where-Object { $_ -match '^sha256\s+' }
        $provLines.Count | Should Be 17
        foreach ($line in $provLines) {
            $parts = $line -split '\s+'
            $actual = (Get-BankSha256 -Path (Join-Path $vecDir $parts[1]))
            $actual | Should Be $parts[2]
        }
    }
}
