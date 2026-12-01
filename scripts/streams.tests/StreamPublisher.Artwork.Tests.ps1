$modulePath = Join-Path $PSScriptRoot '..\streams\modules\StreamPublisher.Artwork.ps1'
$MaxAtlasBytes = 1024
$LogoCacheDir = $TestDrive
$FaviconTimeoutSec = 1
$FaviconS2Fallback = $false
$FaviconThrottle = 1
$DomainFallback = $false
$FfmpegPath = ''
$PreviewFrameDir = $TestDrive
. $modulePath

Describe 'StreamPublisher.Artwork' {
    It 'keeps the favicon atlas geometry contract' {
        $script:FaviconTile | Should Be 32
        $script:FaviconCols | Should Be 16
    }

    It 'accepts an atlas at the byte ceiling' {
        $path = Join-Path $TestDrive 'atlas-ok.bin'
        [System.IO.File]::WriteAllBytes($path, (New-Object byte[] 1024))
        { Assert-AtlasBudget -Path $path -Tiles 16 } | Should Not Throw
    }

    It 'rejects and removes an over-budget atlas' {
        $path = Join-Path $TestDrive 'atlas-over.bin'
        [System.IO.File]::WriteAllBytes($path, (New-Object byte[] 1025))
        $threw = $false
        try { Assert-AtlasBudget -Path $path -Tiles 16 } catch { $threw = $true }
        $threw | Should Be $true
        Test-Path $path | Should Be $false
    }
}

Describe 'export-artwork-vectors' {
    $exportScript = Join-Path $PSScriptRoot '..\streams\export-artwork-vectors.ps1'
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
            $actual = (Get-FileHash -LiteralPath (Join-Path $vecDir $parts[1]) -Algorithm SHA256).Hash.ToLowerInvariant()
            $actual | Should Be $parts[2]
        }
    }
}
