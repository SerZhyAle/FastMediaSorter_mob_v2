$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; Set-Alias -Name Get-FmsFileDoItemFact -Value Get-Item; function Write-FmsFileDoBytes { param([string]$Path,[byte[]]$Bytes) [IO.File]::WriteAllBytes($Path,$Bytes) } }

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

$modulePath = Join-Path $PSScriptRoot '..\streams\modules\StreamPublisher.Artwork.ps1'
$MaxAtlasBytes = 1024
$LogoCacheDir = $TestDrive
$FaviconTimeoutSec = 1
$FaviconS2Fallback = $false
$FaviconThrottle = 1
$DomainFallback = $false
$FfmpegPath = ''
$PreviewFrameDir = $TestDrive
. (Join-Path $PSScriptRoot '..\streams\modules\StreamPublisher.Common.ps1')
. $modulePath

Describe 'StreamPublisher.Artwork' {
    It 'keeps the favicon atlas geometry contract' {
        $script:FaviconTile | Should Be 32
        $script:FaviconCols | Should Be 16
    }

    It 'accepts an atlas at the byte ceiling' {
        $path = Join-Path $TestDrive 'atlas-ok.bin'
        (Write-FmsFileDoBytes ($path) ((New-Object byte[] 1024)))
        { Assert-AtlasBudget -Path $path -Tiles 16 } | Should Not Throw
    }

    It 'rejects and removes an over-budget atlas' {
        $path = Join-Path $TestDrive 'atlas-over.bin'
        (Write-FmsFileDoBytes ($path) ((New-Object byte[] 1025)))
        $threw = $false
        try { Assert-AtlasBudget -Path $path -Tiles 16 } catch { $threw = $true }
        $threw | Should Be $true
        Test-FmsFileDoPath $path | Should Be $false
    }

    It 'enforces the 48 MiB preview tile pack ceiling and restores backup when over cap' {
        $packPath = Join-Path $TestDrive 'preview-pack-cap.zip'
        $backupPath = Join-Path $TestDrive 'preview-pack-cap.zip.bak'
        (Write-FmsFileDoBytes ($packPath) ((New-Object byte[] 1024)))
        { Assert-PreviewTilePackBudget -Path $packPath -Tiles 10 -MaxBytes 1024 } | Should Not Throw

        (Write-FmsFileDoBytes ($backupPath) ([byte[]]@(1, 2, 3)))
        (Write-FmsFileDoBytes ($packPath) ((New-Object byte[] 1025)))
        $threw = $false
        try { Assert-PreviewTilePackBudget -Path $packPath -Tiles 10 -MaxBytes 1024 -RestoreFrom $backupPath } catch { $threw = $true }
        $threw | Should Be $true
        (Get-FmsFileDoItemFact -LiteralPath $packPath).Length | Should Be 3
    }

    It 'builds channel-preview-tiles.zip directly from cached frames without creating a sprite sheet' {
        Add-Type -AssemblyName System.Drawing
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $frameDir = Join-Path $TestDrive 'direct-frames'
        New-FmsFileDoItem -ItemType Directory -Path $frameDir -Force | Out-Null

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
            $count = Build-ChannelPreviewTilePackFromFrames -Rows $rows -OutZip $outZip -CoordsFile $coordsPath -Quality 80
            $count | Should Be 2
            Test-FmsFileDoPath -LiteralPath $sheetCheck | Should Be $false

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

            $coords = Get-FmsFileDoContent -LiteralPath $coordsPath -Raw | ConvertFrom-Json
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
    $exportScript = Join-Path $PSScriptRoot '..\streams\export-artwork-vectors.ps1'
    $vecDir = Join-Path $TestDrive 'artwork-vectors'

    It 'generates all 18 deterministic conformance vectors and self-verifies' {
        & $exportScript -OutDir $vecDir
        $LASTEXITCODE | Should Be 0
        (Get-FmsFileDoChildItem -LiteralPath $vecDir -File).Count | Should Be 18
    }

    It 'covers the manifest positive and negative cases' {
        $valid = Get-FmsFileDoContent -LiteralPath (Join-Path $vecDir 'manifest-valid.json') -Raw | ConvertFrom-Json
        $valid.schemaVersion | Should Be 1
        [string]::IsNullOrWhiteSpace($valid.sets.channelPreview.stamp) | Should Be $false
        [string]::IsNullOrWhiteSpace($valid.sets.streamLogo.stamp) | Should Be $false

        $badJson = $false
        try { $null = Get-FmsFileDoContent -LiteralPath (Join-Path $vecDir 'manifest-unparseable.json') -Raw | ConvertFrom-Json } catch { $badJson = $true }
        $badJson | Should Be $true

        $higher = Get-FmsFileDoContent -LiteralPath (Join-Path $vecDir 'manifest-higher-schema.json') -Raw | ConvertFrom-Json
        $higher.schemaVersion | Should Be 2

        $unknown = Get-FmsFileDoContent -LiteralPath (Join-Path $vecDir 'manifest-unknown-set.json') -Raw | ConvertFrom-Json
        [string]::IsNullOrWhiteSpace($unknown.sets.channelBanner.stamp) | Should Be $false

        $over = Get-FmsFileDoContent -LiteralPath (Join-Path $vecDir 'manifest-over-cap.json') -Raw | ConvertFrom-Json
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

        $stale = Get-FmsFileDoContent -LiteralPath (Join-Path $vecDir 'coords-stale-index.json') -Raw | ConvertFrom-Json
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

        $provLines = Get-FmsFileDoContent -LiteralPath (Join-Path $vecDir 'PROVENANCE.txt') | Where-Object { $_ -match '^sha256\s+' }
        $provLines.Count | Should Be 17
        foreach ($line in $provLines) {
            $parts = $line -split '\s+'
            $actual = (Get-FmsFileDoHash -Path (Join-Path $vecDir $parts[1]))
            $actual | Should Be $parts[2]
        }
    }
}
