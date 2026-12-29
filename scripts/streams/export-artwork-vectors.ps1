#requires -Version 7.0
<#
.SYNOPSIS
    Generate deterministic STREAM-BANK artwork and negative-case conformance vectors.

.DESCRIPTION
    Uses the producer's StreamPublisher.Artwork.ps1 functions (Build-FaviconAtlas,
    Assert-AtlasBudget, Build-StreamLogoAtlas, Build-ChannelPreviewAtlas,
    Build-TilePackFromSheet, Write-ArtworkManifest) over synthetic deterministic artwork
    to emit positive and negative conformance vectors for STREAM-BANK rules 8, 9, and 12
    (documents 04, 09, and 12 item L).

    Output defaults to `<CatalogRoot>/stream-catalog/vectors/artwork/`. Pass -OutDir to
    write to a scratch or test directory without touching the shared contracts catalog.
    Every generated JSON, ZIP, WebP, vectors.json, and PROVENANCE.txt is deterministic
    (LF, UTF-8 without BOM, fixed UTC timestamps) and verified before exit 0.

.PARAMETER CatalogRoot
    Root of the shared contracts catalog. Defaults to $env:FMS_CONTRACTS_ROOT. Ignored
    when -OutDir is provided.

.PARAMETER OutDir
    Optional explicit output directory for the generated vector set.

.PARAMETER RepoRoot
    Repository root containing scripts/streams/modules/. Defaults to two levels above
    this script.

.PARAMETER FfmpegPath
    Optional explicit path to ffmpeg.exe. Otherwise auto-discovered via project-paths.ps1.

.PARAMETER Help
    Show help documentation and usage.

.EXAMPLE
    pwsh -NoProfile -File scripts/streams/export-artwork-vectors.ps1

.EXAMPLE
    pwsh -NoProfile -File scripts/streams/export-artwork-vectors.ps1 -OutDir temp/scratch/artwork-vectors

.NOTES
    Exit codes (CLAUDE.md Rule 7):
      0  all vectors generated, self-verified, and written with PROVENANCE.txt.
      1  self-verification failed or producer gate refused unexpectedly.
      2  could not verify: missing catalog root, missing stream-catalog/, missing module,
         or missing ffmpeg executable.
#>
[CmdletBinding()]
param(
    [string]$CatalogRoot = $env:FMS_CONTRACTS_ROOT,
    [string]$OutDir,
    [string]$RepoRoot,
    [string]$FfmpegPath = '',
    [switch]$Help
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; Set-Alias -Name Get-FmsFileDoItemFact -Value Get-Item; function Write-FmsFileDoBytes { param([string]$Path,[byte[]]$Bytes) [IO.File]::WriteAllBytes($Path,$Bytes) }; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

if ($Help) {
    Get-Help $PSCommandPath
    exit 0
}

function Stop-VectorExport {
    param(
        [Parameter(Mandatory = $true)][int]$Code,
        [Parameter(Mandatory = $true)][string]$Message
    )
    Write-Error "export-artwork-vectors: $Message" -ErrorAction Continue
    exit $Code
}

if (-not $RepoRoot) {
    $RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
}

$commonModule = Join-Path $RepoRoot 'scripts/streams/modules/StreamPublisher.Common.ps1'
$artworkModule = Join-Path $RepoRoot 'scripts/streams/modules/StreamPublisher.Artwork.ps1'
foreach ($req in @($commonModule, $artworkModule)) {
    if (-not (Test-FmsFileDoPath -LiteralPath $req -PathType Leaf)) {
        Stop-VectorExport -Code 2 -Message "COULD NOT VERIFY - required module not found: $req"
    }
}

$targetDir = if ($OutDir) {
    if ([System.IO.Path]::IsPathRooted($OutDir)) { $OutDir } else { [System.IO.Path]::GetFullPath((Join-Path (Get-Location).Path $OutDir)) }
}
else {
    if ([string]::IsNullOrWhiteSpace($CatalogRoot)) {
        Stop-VectorExport -Code 2 -Message 'COULD NOT VERIFY - FMS_CONTRACTS_ROOT is not set and -OutDir was not passed.'
    }
    $streamCatalogDir = Join-Path $CatalogRoot 'stream-catalog'
    if (-not (Test-FmsFileDoPath -LiteralPath $streamCatalogDir -PathType Container)) {
        Stop-VectorExport -Code 2 -Message "COULD NOT VERIFY - stream-catalog folder not found under $CatalogRoot."
    }
    Join-Path $streamCatalogDir 'vectors/artwork'
}

if (-not ('S4978VectorHelper' -as [type])) {
    Add-Type -TypeDefinition @'
using System;
using System.IO;
using System.Text;

public static class S4978VectorHelper
{
    private static readonly uint[] CrcTable = BuildCrcTable();

    private static uint[] BuildCrcTable()
    {
        uint[] table = new uint[256];
        for (uint n = 0; n < 256; n++)
        {
            uint c = n;
            for (int k = 0; k < 8; k++)
            {
                c = (c & 1) != 0 ? (0xedb88320u ^ (c >> 1)) : (c >> 1);
            }
            table[n] = c;
        }
        return table;
    }

    public static uint ComputeCrc32(byte[] typeBytes, byte[] dataBytes)
    {
        uint c = 0xffffffffu;
        for (int i = 0; i < typeBytes.Length; i++)
        {
            c = CrcTable[(c ^ typeBytes[i]) & 0xff] ^ (c >> 8);
        }
        for (int i = 0; i < dataBytes.Length; i++)
        {
            c = CrcTable[(c ^ dataBytes[i]) & 0xff] ^ (c >> 8);
        }
        return c ^ 0xffffffffu;
    }

    public static void PadPngWithTextChunk(string srcPath, string dstPath, long targetBytes)
    {
        byte[] orig = File.ReadAllBytes(srcPath);
        if (orig.Length < 20) throw new InvalidOperationException("PNG too short.");
        int iendOffset = orig.Length - 12;
        if (orig[iendOffset + 4] != (byte)'I' || orig[iendOffset + 5] != (byte)'E' ||
            orig[iendOffset + 6] != (byte)'N' || orig[iendOffset + 7] != (byte)'D')
        {
            throw new InvalidOperationException("Source PNG does not end with standard IEND chunk.");
        }
        long dataLenLong = targetBytes - orig.Length - 12;
        if (dataLenLong < 8) throw new InvalidOperationException("Target size too small for padding chunk.");
        int dataLen = checked((int)dataLenLong);
        byte[] typeBytes = Encoding.ASCII.GetBytes("tEXt");
        byte[] dataBytes = new byte[dataLen];
        byte[] prefix = Encoding.ASCII.GetBytes("Padding\0");
        Buffer.BlockCopy(prefix, 0, dataBytes, 0, prefix.Length);
        for (int i = prefix.Length; i < dataBytes.Length; i++) dataBytes[i] = (byte)'0';
        uint crc = ComputeCrc32(typeBytes, dataBytes);

        byte[] lenBe = new byte[4];
        lenBe[0] = (byte)((dataLen >> 24) & 0xff);
        lenBe[1] = (byte)((dataLen >> 16) & 0xff);
        lenBe[2] = (byte)((dataLen >> 8) & 0xff);
        lenBe[3] = (byte)(dataLen & 0xff);

        byte[] crcBe = new byte[4];
        crcBe[0] = (byte)((crc >> 24) & 0xff);
        crcBe[1] = (byte)((crc >> 16) & 0xff);
        crcBe[2] = (byte)((crc >> 8) & 0xff);
        crcBe[3] = (byte)(crc & 0xff);

        using (FileStream fs = new FileStream(dstPath, FileMode.Create, FileAccess.Write, FileShare.None))
        {
            fs.Write(orig, 0, iendOffset);
            fs.Write(lenBe, 0, 4);
            fs.Write(typeBytes, 0, 4);
            fs.Write(dataBytes, 0, dataBytes.Length);
            fs.Write(crcBe, 0, 4);
            fs.Write(orig, iendOffset, 12);
        }
    }

    public static void PadWebpWithJunkChunk(string srcPath, string dstPath, long targetBytes)
    {
        byte[] orig = File.ReadAllBytes(srcPath);
        if (orig.Length < 12 || orig[0] != (byte)'R' || orig[1] != (byte)'I' ||
            orig[2] != (byte)'F' || orig[3] != (byte)'F' ||
            orig[8] != (byte)'W' || orig[9] != (byte)'E' ||
            orig[10] != (byte)'B' || orig[11] != (byte)'P')
        {
            throw new InvalidOperationException("Source file is not a valid RIFF WEBP container.");
        }
        int padAlign = (orig.Length % 2 == 1) ? 1 : 0;
        long junkPayloadLong = targetBytes - orig.Length - padAlign - 8;
        if (junkPayloadLong < 0 || (junkPayloadLong % 2) != 0)
        {
            throw new InvalidOperationException("Target WebP size must leave an even non-negative JUNK payload.");
        }
        uint junkPayload = checked((uint)junkPayloadLong);
        uint riffPayload = checked((uint)(targetBytes - 8));

        using (FileStream fs = new FileStream(dstPath, FileMode.Create, FileAccess.Write, FileShare.None))
        {
            fs.Write(orig, 0, 4);
            fs.Write(BitConverter.GetBytes(riffPayload), 0, 4);
            fs.Write(orig, 8, orig.Length - 8);
            if (padAlign == 1) fs.WriteByte(0);
            fs.Write(Encoding.ASCII.GetBytes("JUNK"), 0, 4);
            fs.Write(BitConverter.GetBytes(junkPayload), 0, 4);
            byte[] zeros = new byte[65536];
            long remaining = junkPayloadLong;
            while (remaining > 0)
            {
                int chunk = (int)Math.Min(zeros.Length, remaining);
                fs.Write(zeros, 0, chunk);
                remaining -= chunk;
            }
        }
    }
}
'@
}

Add-Type -AssemblyName System.Drawing
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem

$utf8NoBom = [System.Text.UTF8Encoding]::new($false)
$fixedTimestamp = [DateTimeOffset]::new(2026, 12, 1, 0, 0, 0, [TimeSpan]::Zero)

function Write-Utf8LfFile {
    param(
        [Parameter(Mandatory = $true)][string]$Path,
        [Parameter(Mandatory = $true)][string]$Text
    )
    $normalized = ($Text -replace "`r`n", "`n").TrimEnd("`n") + "`n"
    (Write-FmsFileDoText ($Path) ($normalized) ($utf8NoBom))
}

function Write-DeterministicZip {
    param(
        [Parameter(Mandatory = $true)][string]$Path,
        [Parameter(Mandatory = $true)][object[]]$Entries,
        [System.IO.Compression.CompressionLevel]$CompressionLevel = [System.IO.Compression.CompressionLevel]::NoCompression
    )
    if (Test-FmsFileDoPath -LiteralPath $Path) { Remove-FmsFileDoItem -Path $Path -Permanent }
    $fs = [System.IO.File]::Open($Path, [System.IO.FileMode]::Create, [System.IO.FileAccess]::Write, [System.IO.FileShare]::None)
    try {
        $zip = [System.IO.Compression.ZipArchive]::new($fs, [System.IO.Compression.ZipArchiveMode]::Create, $false)
        try {
            foreach ($item in $Entries) {
                $entry = $zip.CreateEntry([string]$item.Name, $CompressionLevel)
                $entry.LastWriteTime = $fixedTimestamp
                $stream = $entry.Open()
                try {
                    [byte[]]$data = $item.Bytes
                    $stream.Write($data, 0, $data.Length)
                }
                finally { $stream.Dispose() }
            }
        }
        finally { $zip.Dispose() }
    }
    finally { $fs.Dispose() }
}

function New-SyntheticBitmapFile {
    param(
        [Parameter(Mandatory = $true)][string]$Path,
        [Parameter(Mandatory = $true)][int]$Width,
        [Parameter(Mandatory = $true)][int]$Height,
        [Parameter(Mandatory = $true)][System.Drawing.Color]$PrimaryColor,
        [Parameter(Mandatory = $true)][System.Drawing.Color]$AccentColor,
        [switch]$WithAlphaMargin
    )
    $parent = Split-Path -Parent $Path
    if ($parent -and -not (Test-FmsFileDoPath -LiteralPath $parent)) {
        New-FmsFileDoItem -ItemType Directory -Path $parent -Force | Out-Null
    }
    $fmt = if ($WithAlphaMargin) {
        [System.Drawing.Imaging.PixelFormat]::Format32bppArgb
    }
    else {
        [System.Drawing.Imaging.PixelFormat]::Format24bppRgb
    }
    $bmp = [System.Drawing.Bitmap]::new($Width, $Height, $fmt)
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $primaryBrush = [System.Drawing.SolidBrush]::new($PrimaryColor)
    $accentBrush = [System.Drawing.SolidBrush]::new($AccentColor)
    try {
        if ($WithAlphaMargin) {
            $g.Clear([System.Drawing.Color]::Transparent)
            $padX = [int]([Math]::Floor($Width / 8))
            $padY = [int]([Math]::Floor($Height / 8))
            $g.FillRectangle($primaryBrush, $padX, $padY, $Width - (2 * $padX), $Height - (2 * $padY))
            $g.FillRectangle($accentBrush, [int]($Width / 3), [int]($Height / 3), [int]($Width / 3), [int]($Height / 3))
        }
        else {
            $g.FillRectangle($primaryBrush, 0, 0, $Width, $Height)
            $g.FillRectangle($accentBrush, 0, [int]($Height / 3), $Width, [int]($Height / 3))
        }
        $bmp.Save($Path, [System.Drawing.Imaging.ImageFormat]::Png)
    }
    finally {
        $accentBrush.Dispose()
        $primaryBrush.Dispose()
        $g.Dispose()
        $bmp.Dispose()
    }
}

$workDir = Join-Path ([System.IO.Path]::GetTempPath()) ("fms-artwork-vectors-" + [Guid]::NewGuid().ToString('N'))
New-FmsFileDoItem -ItemType Directory -Path $workDir -Force | Out-Null

Push-Location $workDir
try {
    . $commonModule
    . $artworkModule

    # Configure StreamPublisher.Artwork.ps1 script-scope state for isolated synthetic runs.
    $ua = 'FastMediaSorter-catalog/1.0'
    $DomainFallback = $false
    $FaviconTimeoutSec = 5
    $FaviconThrottle = 1
    $FaviconS2Fallback = $false
    $FaviconS2Only = $false
    $RefreshLogoCache = $false
    $ArtworkCacheOnly = $true
    $RefreshPreviewFrames = $false
    $PreviewFromCacheOnly = $true
    $PreviewThrottle = 1
    $PreviewCaptureTimeoutSec = 5
    $TilePackQuality = 80
    $MaxAtlasBytes = 31457280
    $MaxPreviewAtlasBytes = 50331648
    $MaxLogoAtlasBytes = 50331648
    $script:FfmpegExe = ''

    $LogoCacheDir = Join-Path $workDir 'logo-cache'
    $PreviewFrameDir = Join-Path $workDir 'preview-frames'
    $AtlasPath = Join-Path $workDir 'favicon-atlas.png'
    $LogoAtlasPath = Join-Path $workDir 'stream-logo-sheet-valid.webp'
    $LogoCoordsPath = Join-Path $workDir 'stream-logo-coords-valid.json'
    $PreviewAtlasPath = Join-Path $workDir 'channel-preview-sheet-valid.webp'
    $PreviewCoordsPath = Join-Path $workDir 'channel-preview-coords-valid.json'
    $LogoTilePackRaw = Join-Path $workDir 'stream-logo-tiles-raw.zip'
    $PreviewTilePackRaw = Join-Path $workDir 'channel-preview-tiles-raw.zip'

    try {
        $ffmpegExe = Get-FfmpegExe
    }
    catch {
        Stop-VectorExport -Code 2 -Message "COULD NOT VERIFY - $($_.Exception.Message)"
    }

    $logoRows = @(
        [pscustomobject]@{ url = 'https://vector.example/radio-a'; homepage = 'https://logo-a.vector.example/'; media_kind = 'AUDIO'; name = 'Vector Radio A' }
        [pscustomobject]@{ url = 'https://vector.example/radio-b'; homepage = 'https://logo-b.vector.example/'; media_kind = 'AUDIO'; name = 'Vector Radio B' }
        [pscustomobject]@{ url = 'https://vector.example/radio-c'; homepage = 'https://logo-c.vector.example/'; media_kind = 'AUDIO'; name = 'Vector Radio C' }
    )
    $logoColors = @(
        @([System.Drawing.Color]::FromArgb(255, 22, 118, 210), [System.Drawing.Color]::FromArgb(255, 255, 193, 7)),
        @([System.Drawing.Color]::FromArgb(255, 46, 125, 50), [System.Drawing.Color]::FromArgb(255, 255, 255, 255)),
        @([System.Drawing.Color]::FromArgb(255, 198, 40, 40), [System.Drawing.Color]::FromArgb(255, 255, 235, 59))
    )
    New-FmsFileDoItem -ItemType Directory -Path $LogoCacheDir -Force | Out-Null
    for ($i = 0; $i -lt $logoRows.Count; $i++) {
        $logoCacheFile = Get-LogoCacheFile -homepage $logoRows[$i].homepage -dir $LogoCacheDir
        New-SyntheticBitmapFile -Path $logoCacheFile -Width 136 -Height 136 `
            -PrimaryColor $logoColors[$i][0] -AccentColor $logoColors[$i][1] -WithAlphaMargin
    }

    $previewRows = @(
        [pscustomobject]@{ url = 'https://vector.example/tv-a.m3u8'; homepage = ''; media_kind = 'VIDEO'; name = 'Vector TV A' }
        [pscustomobject]@{ url = 'https://vector.example/tv-b.m3u8'; homepage = ''; media_kind = 'VIDEO'; name = 'Vector TV B' }
    )
    $previewColors = @(
        @([System.Drawing.Color]::FromArgb(255, 25, 25, 112), [System.Drawing.Color]::FromArgb(255, 0, 188, 212)),
        @([System.Drawing.Color]::FromArgb(255, 74, 20, 140), [System.Drawing.Color]::FromArgb(255, 255, 112, 67))
    )
    New-FmsFileDoItem -ItemType Directory -Path $PreviewFrameDir -Force | Out-Null
    for ($i = 0; $i -lt $previewRows.Count; $i++) {
        $frameFile = Get-PreviewFrameFile -Url $previewRows[$i].url -Dir $PreviewFrameDir
        New-SyntheticBitmapFile -Path $frameFile -Width 240 -Height 135 `
            -PrimaryColor $previewColors[$i][0] -AccentColor $previewColors[$i][1]
    }

    $stagingOut = Join-Path $workDir 'out'
    New-FmsFileDoItem -ItemType Directory -Path $stagingOut -Force | Out-Null

    # 1. Valid sheets + sidecars + tile packs built by StreamPublisher.Artwork.ps1
    $null = Build-StreamLogoAtlas -Rows $logoRows -SheetPath $LogoAtlasPath -CoordsFile $LogoCoordsPath
    $null = Build-ChannelPreviewAtlas -Rows $previewRows -SheetPath $PreviewAtlasPath -CoordsFile $PreviewCoordsPath
    $null = Build-TilePackFromSheet -SheetPath $LogoAtlasPath -CoordsFile $LogoCoordsPath `
        -TileW $script:LogoTileW -TileH $script:LogoTileH -Cols $script:LogoCols `
        -OutZip $LogoTilePackRaw -PixelFormat 'rgba'
    $null = Build-TilePackFromSheet -SheetPath $PreviewAtlasPath -CoordsFile $PreviewCoordsPath `
        -TileW $script:PreviewTileW -TileH $script:PreviewTileH -Cols $script:PreviewCols `
        -OutZip $PreviewTilePackRaw

    Copy-FmsFileDoItem -Source $LogoAtlasPath -Destination (Join-Path $stagingOut 'stream-logo-sheet-valid.webp') -Replace -Permanent
    Copy-FmsFileDoItem -Source $PreviewAtlasPath -Destination (Join-Path $stagingOut 'channel-preview-sheet-valid.webp') -Replace -Permanent
    Write-Utf8LfFile -Path (Join-Path $stagingOut 'stream-logo-coords-valid.json') -Text (Get-FmsFileDoContent -LiteralPath $LogoCoordsPath -Raw)
    Write-Utf8LfFile -Path (Join-Path $stagingOut 'channel-preview-coords-valid.json') -Text (Get-FmsFileDoContent -LiteralPath $PreviewCoordsPath -Raw)

    # Re-pack raw tile packs with fixed timestamps and sorted decimal names for byte determinism.
    $readPackEntries = {
        param([string]$ZipPath)
        $list = [System.Collections.Generic.List[object]]::new()
        $zip = [System.IO.Compression.ZipFile]::OpenRead($ZipPath)
        try {
            foreach ($entry in ($zip.Entries | Sort-Object { [int]$_.FullName })) {
                $ms = [System.IO.MemoryStream]::new()
                $es = $entry.Open()
                try { $es.CopyTo($ms) } finally { $es.Dispose() }
                $list.Add([pscustomobject]@{ Name = $entry.FullName; Bytes = $ms.ToArray() })
                $ms.Dispose()
            }
        }
        finally { $zip.Dispose() }
        return $list.ToArray()
    }

    $logoTileEntries = & $readPackEntries $LogoTilePackRaw
    $previewTileEntries = & $readPackEntries $PreviewTilePackRaw

    $logoPackOut = Join-Path $stagingOut 'stream-logo-tiles-valid.zip'
    $previewPackOut = Join-Path $stagingOut 'channel-preview-tiles-valid.zip'
    Write-DeterministicZip -Path $logoPackOut -Entries $logoTileEntries -CompressionLevel ([System.IO.Compression.CompressionLevel]::NoCompression)
    Write-DeterministicZip -Path $previewPackOut -Entries $previewTileEntries -CompressionLevel ([System.IO.Compression.CompressionLevel]::NoCompression)

    # 2. Negative tile packs: non-decimal entry + truncated archive
    $nonDecimalEntries = @(
        [pscustomobject]@{ Name = '0'; Bytes = $logoTileEntries[0].Bytes }
        [pscustomobject]@{ Name = 'cover.webp'; Bytes = $logoTileEntries[1].Bytes }
    )
    $nonDecimalOut = Join-Path $stagingOut 'tile-pack-non-decimal-entry.zip'
    Write-DeterministicZip -Path $nonDecimalOut -Entries $nonDecimalEntries -CompressionLevel ([System.IO.Compression.CompressionLevel]::NoCompression)

    $validPackBytes = (Get-FmsFileDoBytes $logoPackOut)
    $halfLen = [int][Math]::Floor($validPackBytes.Length / 2)
    $truncatedBytes = New-Object byte[] $halfLen
    [Array]::Copy($validPackBytes, 0, $truncatedBytes, 0, $halfLen)
    $truncatedOut = Join-Path $stagingOut 'tile-pack-truncated.zip'
    (Write-FmsFileDoBytes ($truncatedOut) ($truncatedBytes))

    # 3. Negative sidecar: stale / negative / Int.MAX_VALUE indices
    $staleCoordsObj = [ordered]@{
        'https://vector.example/radio-a'        = 0
        'https://vector.example/stale-past-end' = 9999
        'https://vector.example/stale-negative' = -1
        'https://vector.example/stale-int-max'  = 2147483647
    }
    $staleCoordsOut = Join-Path $stagingOut 'coords-stale-index.json'
    Write-Utf8LfFile -Path $staleCoordsOut -Text ($staleCoordsObj | ConvertTo-Json -Compress -Depth 2)

    # 4. Manifest set (via Write-ArtworkManifest with fixed timestamp)
    $previewCoordsValid = Join-Path $stagingOut 'channel-preview-coords-valid.json'
    $logoCoordsValid = Join-Path $stagingOut 'stream-logo-coords-valid.json'

    $manifestValidRaw = Join-Path $workDir 'manifest-valid-raw.json'
    $null = Write-ArtworkManifest -Path $manifestValidRaw -Sets @{
        channelPreview = @($previewPackOut, $previewCoordsValid)
        streamLogo     = @($logoPackOut, $logoCoordsValid)
    }
    $manifestObj = Get-FmsFileDoContent -LiteralPath $manifestValidRaw -Raw | ConvertFrom-Json -AsHashtable
    $manifestObj['generatedAt'] = '2026-12-01T00:00:00Z'
    $manifestValidOut = Join-Path $stagingOut 'manifest-valid.json'
    Write-Utf8LfFile -Path $manifestValidOut -Text ($manifestObj | ConvertTo-Json -Depth 6)

    $manifestUnparseableOut = Join-Path $stagingOut 'manifest-unparseable.json'
    Write-Utf8LfFile -Path $manifestUnparseableOut -Text '{"schemaVersion": 1, "sets": {'

    $higherSchemaObj = Get-FmsFileDoContent -LiteralPath $manifestValidOut -Raw | ConvertFrom-Json -AsHashtable
    $higherSchemaObj['schemaVersion'] = 2
    $manifestHigherOut = Join-Path $stagingOut 'manifest-higher-schema.json'
    Write-Utf8LfFile -Path $manifestHigherOut -Text ($higherSchemaObj | ConvertTo-Json -Depth 6)

    $unknownSetRaw = Join-Path $workDir 'manifest-unknown-raw.json'
    $null = Write-ArtworkManifest -Path $unknownSetRaw -Sets @{
        streamLogo    = @($logoPackOut, $logoCoordsValid)
        channelBanner = @($previewPackOut, $previewCoordsValid)
    }
    $unknownSetObj = Get-FmsFileDoContent -LiteralPath $unknownSetRaw -Raw | ConvertFrom-Json -AsHashtable
    $unknownSetObj['generatedAt'] = '2026-12-01T00:00:00Z'
    $manifestUnknownOut = Join-Path $stagingOut 'manifest-unknown-set.json'
    Write-Utf8LfFile -Path $manifestUnknownOut -Text ($unknownSetObj | ConvertTo-Json -Depth 6)

    $overCapManifestObj = Get-FmsFileDoContent -LiteralPath $manifestValidOut -Raw | ConvertFrom-Json -AsHashtable
    $overCapManifestObj['sets']['streamLogo']['files'][0]['size'] = 67108865L
    $overCapManifestObj['sets']['channelPreview']['files'][0]['size'] = 67108865L
    $manifestOverCapOut = Join-Path $stagingOut 'manifest-over-cap.json'
    Write-Utf8LfFile -Path $manifestOverCapOut -Text ($overCapManifestObj | ConvertTo-Json -Depth 6)

    # 5. Over-cap sheets:
    # (a) 30 MiB + 1 B favicon PNG inside a deflated ZIP (entry 0 = streams.csv, entry 1 = favicon-atlas.png)
    $null = Build-FaviconAtlas -Rows @($logoRows[0]) -AtlasPath $AtlasPath
    $overCapPng = Join-Path $workDir 'favicon-atlas-over-cap.png'
    $targetPngBytes = [long]$MaxAtlasBytes + 1L
    [S4978VectorHelper]::PadPngWithTextChunk($AtlasPath, $overCapPng, $targetPngBytes)

    # Prove Assert-AtlasBudget rejects and deletes an over-cap favicon sheet.
    $probePngCopy = Join-Path $workDir 'favicon-atlas-probe.png'
    Copy-FmsFileDoItem -Source $overCapPng -Destination $probePngCopy -Replace -Permanent
    $budgetThrew = $false
    try {
        Assert-AtlasBudget -Path $probePngCopy -Tiles 1
    }
    catch {
        $budgetThrew = $true
    }
    if (-not $budgetThrew -or (Test-FmsFileDoPath -LiteralPath $probePngCopy)) {
        Stop-VectorExport -Code 1 -Message 'FAIL - Assert-AtlasBudget did not reject and delete the over-cap favicon PNG.'
    }

    $csvBody = @(
        'url,name,media_kind,category,topic,language,country,homepage,is_live,access,favicon_index',
        'https://vector.example/radio-a,Vector Radio A,AUDIO,Radio,General,english,US,https://logo-a.vector.example/,true,,0'
    ) -join "`n"
    $csvBytes = $utf8NoBom.GetBytes($csvBody + "`n")
    $overCapPngBytes = (Get-FmsFileDoBytes $overCapPng)
    $catalogOverCapOut = Join-Path $stagingOut 'catalog-sheet-over-cap.zip'
    Write-DeterministicZip -Path $catalogOverCapOut -Entries @(
        [pscustomobject]@{ Name = 'streams.csv'; Bytes = $csvBytes },
        [pscustomobject]@{ Name = 'favicon-atlas.png'; Bytes = $overCapPngBytes }
    ) -CompressionLevel ([System.IO.Compression.CompressionLevel]::Optimal)

    # (b) 48 MiB + 2 B decodable WebP sheet inside a deflated ZIP (stream-logo-atlas-over-cap.webp)
    $overCapWebp = Join-Path $workDir 'stream-logo-atlas-over-cap.webp'
    $targetWebpBytes = [long]$MaxLogoAtlasBytes + 2L
    [S4978VectorHelper]::PadWebpWithJunkChunk($LogoAtlasPath, $overCapWebp, $targetWebpBytes)
    $null = & $ffmpegExe -hide_banner -loglevel error -i $overCapWebp -f null - 2>&1
    if ($LASTEXITCODE -ne 0) {
        Stop-VectorExport -Code 1 -Message "FAIL - padded over-cap WebP failed ffmpeg decode check (exit $LASTEXITCODE)."
    }
    $overCapWebpBytes = (Get-FmsFileDoBytes $overCapWebp)
    $sheetOverCapOut = Join-Path $stagingOut 'sheet-over-cap-logo.webp.zip'
    Write-DeterministicZip -Path $sheetOverCapOut -Entries @(
        [pscustomobject]@{ Name = 'stream-logo-atlas-over-cap.webp'; Bytes = $overCapWebpBytes }
    ) -CompressionLevel ([System.IO.Compression.CompressionLevel]::Optimal)

    # 6. Self-verify every generated vector before writing vectors.json / PROVENANCE.txt
    $verifyFailures = [System.Collections.Generic.List[string]]::new()

    $parsedValid = Get-FmsFileDoContent -LiteralPath $manifestValidOut -Raw | ConvertFrom-Json
    if ($parsedValid.schemaVersion -ne 1 -or -not $parsedValid.sets.channelPreview.stamp -or -not $parsedValid.sets.streamLogo.stamp) {
        $verifyFailures.Add('manifest-valid.json missing schemaVersion=1 or artwork sets')
    }
    $unparseableFailed = $false
    try { $null = Get-FmsFileDoContent -LiteralPath $manifestUnparseableOut -Raw | ConvertFrom-Json } catch { $unparseableFailed = $true }
    if (-not $unparseableFailed) { $verifyFailures.Add('manifest-unparseable.json parsed unexpectedly') }

    $parsedHigher = Get-FmsFileDoContent -LiteralPath $manifestHigherOut -Raw | ConvertFrom-Json
    if ($parsedHigher.schemaVersion -ne 2) { $verifyFailures.Add('manifest-higher-schema.json schemaVersion != 2') }

    $parsedUnknown = Get-FmsFileDoContent -LiteralPath $manifestUnknownOut -Raw | ConvertFrom-Json
    if (-not $parsedUnknown.sets.channelBanner -or -not $parsedUnknown.sets.streamLogo) {
        $verifyFailures.Add('manifest-unknown-set.json missing channelBanner or streamLogo')
    }

    $parsedOverCap = Get-FmsFileDoContent -LiteralPath $manifestOverCapOut -Raw | ConvertFrom-Json
    if ([long]$parsedOverCap.sets.streamLogo.files[0].size -le 67108864L) {
        $verifyFailures.Add('manifest-over-cap.json size is not over 64 MiB ceiling')
    }

    foreach ($packInfo in @(
        @{ Path = $logoPackOut; Expected = @('0', '1', '2') },
        @{ Path = $previewPackOut; Expected = @('0', '1') }
    )) {
        $z = [System.IO.Compression.ZipFile]::OpenRead($packInfo.Path)
        try {
            $names = @($z.Entries | ForEach-Object { $_.FullName })
            if (($names -join ',') -ne ($packInfo.Expected -join ',')) {
                $verifyFailures.Add("$(Split-Path -Leaf $packInfo.Path) entry names mismatch: $($names -join ',')")
            }
            foreach ($e in $z.Entries) {
                if ($e.CompressedLength -ne $e.Length) {
                    $verifyFailures.Add("$(Split-Path -Leaf $packInfo.Path) entry $($e.FullName) is not STORED")
                }
                $hdr = New-Object byte[] 12
                $s = $e.Open()
                try { $read = $s.Read($hdr, 0, 12) } finally { $s.Dispose() }
                $riff = [System.Text.Encoding]::ASCII.GetString($hdr, 0, 4)
                $webp = [System.Text.Encoding]::ASCII.GetString($hdr, 8, 4)
                if ($read -ne 12 -or $riff -ne 'RIFF' -or $webp -ne 'WEBP') {
                    $verifyFailures.Add("$(Split-Path -Leaf $packInfo.Path) entry $($e.FullName) is not RIFF/WEBP")
                }
            }
        }
        finally { $z.Dispose() }
    }

    $zNonDecEntries = @(Get-FmsFileDoZipEntries -Archive $nonDecimalOut)
    if (-not ($zNonDecEntries | Where-Object { $_.FullName -eq 'cover.webp' })) {
        $verifyFailures.Add('tile-pack-non-decimal-entry.zip missing cover.webp')
    }

    $truncFailed = $false
    try {
        $null = Get-FmsFileDoZipEntries -Archive $truncatedOut
    }
    catch { $truncFailed = $true }
    if (-not $truncFailed) { $verifyFailures.Add('tile-pack-truncated.zip opened without error') }

    $zCatEntries = @(Get-FmsFileDoZipEntries -Archive $catalogOverCapOut)
    if ($zCatEntries.Count -ne 2 -or $zCatEntries[0].FullName -ne 'streams.csv' -or
        $zCatEntries[1].FullName -ne 'favicon-atlas.png' -or $zCatEntries[1].UncompressedSize -ne $targetPngBytes) {
        $verifyFailures.Add('catalog-sheet-over-cap.zip failed entry order or uncompressed size check')
    }

    $zWebpEntries = @(Get-FmsFileDoZipEntries -Archive $sheetOverCapOut)
    if ($zWebpEntries.Count -ne 1 -or $zWebpEntries[0].FullName -ne 'stream-logo-atlas-over-cap.webp' -or
        $zWebpEntries[0].UncompressedSize -ne $targetWebpBytes) {
        $verifyFailures.Add('sheet-over-cap-logo.webp.zip failed entry name or uncompressed size check')
    }

    if ($verifyFailures.Count -gt 0) {
        Stop-VectorExport -Code 1 -Message ("FAIL - self-verification failed: " + ($verifyFailures -join '; '))
    }

    # 7. Write vectors.json and PROVENANCE.txt
    $vectorSpecs = @(
        [ordered]@{ file = 'manifest-valid.json'; group = 'manifest'; expected = 'accepted: schemaVersion 1 with channelPreview and streamLogo stamps matching valid packs' },
        [ordered]@{ file = 'manifest-unparseable.json'; group = 'manifest-negative'; expected = 'treated as nothing new (null): malformed JSON must never error or wipe held artwork' },
        [ordered]@{ file = 'manifest-higher-schema.json'; group = 'manifest-negative'; expected = 'refused whole (nothing new): schemaVersion 2 > 1 must keep held artwork untouched' },
        [ordered]@{ file = 'manifest-unknown-set.json'; group = 'manifest-negative'; expected = 'unknown set channelBanner ignored cleanly; known streamLogo set remains accepted' },
        [ordered]@{ file = 'manifest-over-cap.json'; group = 'manifest-negative'; expected = 'refused before fetch or capped on read: declared size 67108865 exceeds consumer ceilings' },
        [ordered]@{ file = 'stream-logo-tiles-valid.zip'; group = 'tile-pack'; expected = 'accepted: STORED ZIP with decimal entries 0, 1, 2 decoding as valid RGBA WebP tiles' },
        [ordered]@{ file = 'channel-preview-tiles-valid.zip'; group = 'tile-pack'; expected = 'accepted: STORED ZIP with decimal entries 0, 1 decoding as valid 240x135 WebP tiles' },
        [ordered]@{ file = 'tile-pack-non-decimal-entry.zip'; group = 'tile-pack-negative'; expected = 'rejected by structural check: contains non-decimal entry cover.webp' },
        [ordered]@{ file = 'tile-pack-truncated.zip'; group = 'tile-pack-negative'; expected = 'rejected: truncated ZIP archive fails verification and keeps held artwork' },
        [ordered]@{ file = 'stream-logo-coords-valid.json'; group = 'sidecar'; expected = 'accepted: maps synthetic radio-a/b/c URLs to indices 0, 1, 2' },
        [ordered]@{ file = 'channel-preview-coords-valid.json'; group = 'sidecar'; expected = 'accepted: maps synthetic tv-a/b URLs to indices 0, 1' },
        [ordered]@{ file = 'coords-stale-index.json'; group = 'sidecar-negative'; expected = 'degrades to no-tile for out-of-range/negative/Int.MAX_VALUE indices; index 0 remains valid' },
        [ordered]@{ file = 'stream-logo-sheet-valid.webp'; group = 'sheet'; expected = 'accepted fallback sheet: 8024x136 RGBA WebP (136x136 tiles, 59 columns)' },
        [ordered]@{ file = 'channel-preview-sheet-valid.webp'; group = 'sheet'; expected = 'accepted fallback sheet: 8160x135 WebP (240x135 tiles, 34 columns)' },
        [ordered]@{ file = 'catalog-sheet-over-cap.zip'; group = 'sheet-negative'; expected = 'streams.csv kept, favicon-atlas.png (31457281 B > 30 MiB) dropped/degraded to no-favicon' },
        [ordered]@{ file = 'sheet-over-cap-logo.webp.zip'; group = 'sheet-negative'; expected = 'decodable WebP (50331650 B > 48 MiB) refused/discarded for exceeding sheet byte ceiling' }
    )

    $stagingHashes = Get-FmsFileDoDirSha256Map -Path $stagingOut
    $vectorIndexRows = foreach ($spec in $vectorSpecs) {
        $p = Join-Path $stagingOut $spec.file
        $h = $stagingHashes[$spec.file]
        if (-not $h) { $h = Get-FmsFileDoSha256 -Path $p }
        [ordered]@{
            file     = $spec.file
            group    = $spec.group
            bytes    = (Get-FmsFileDoItemFact -LiteralPath $p).Length
            sha256   = $h
            expected = $spec.expected
        }
    }
    $vectorsJsonObj = [ordered]@{
        contract  = 'STREAM-BANK'
        version   = '2.14'
        generator = 'pwsh -NoProfile -File scripts/streams/export-artwork-vectors.ps1'
        vectors   = @($vectorIndexRows)
    }
    $vectorsJsonOut = Join-Path $stagingOut 'vectors.json'
    Write-Utf8LfFile -Path $vectorsJsonOut -Text ($vectorsJsonObj | ConvertTo-Json -Depth 5)

    $provFiles = @(Get-FmsFileDoChildItem -LiteralPath $stagingOut -File)
    [Array]::Sort($provFiles, [System.Comparison[System.IO.FileInfo]]{ param($a, $b) [System.StringComparer]::Ordinal.Compare($a.Name, $b.Name) })
    $provLines = [System.Collections.Generic.List[string]]::new()
    $provLines.Add('# Conformance vectors for STREAM-BANK rules 8, 9, and 12 (doc 04, doc 09, doc 12 item L).')
    $provLines.Add('# Generated deterministically from StreamPublisher.Artwork.ps1; never edit by hand.')
    $provLines.Add('contract: STREAM-BANK')
    $provLines.Add('version: 2.14')
    $provLines.Add('generator: pwsh -NoProfile -File scripts/streams/export-artwork-vectors.ps1')
    foreach ($pf in $provFiles) {
        $ph = $stagingHashes[$pf.Name]
        if (-not $ph) { $ph = Get-FmsFileDoSha256 -Path $pf.FullName }
        $provLines.Add("sha256 $($pf.Name) $ph")
    }
    $provOut = Join-Path $stagingOut 'PROVENANCE.txt'
    Write-Utf8LfFile -Path $provOut -Text ($provLines -join "`n")

    if (-not (Test-FmsFileDoPath -LiteralPath $targetDir)) {
        New-FmsFileDoItem -ItemType Directory -Path $targetDir -Force | Out-Null
    }
    $written = 0
    foreach ($item in (Get-FmsFileDoChildItem -LiteralPath $stagingOut -File | Sort-Object Name)) {
        Copy-FmsFileDoItem -Source $item.FullName -Destination (Join-Path $targetDir $item.Name) -Replace -Permanent
        $written++
    }

    Write-Host ("export-artwork-vectors: PASS - {0} file(s) written to {1}" -f $written, $targetDir) -ForegroundColor Green
    exit 0
}
finally {
    Pop-Location
    if (Test-FmsFileDoPath -LiteralPath $workDir) {
        Remove-FmsFileDoItem -Path $workDir -Permanent -IgnoreErrors
    }
}
