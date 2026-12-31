#requires -Version 7.0
<#
.SYNOPSIS
    Export the STREAM-BANK example builds, bank-manifest cases and channel identity vectors.

.DESCRIPTION
    Writes two generated sets into `stream-catalog/vectors/` of the contracts root (STREAM-BANK 2.23):

      manifest/   two consecutive miniature bank builds, each complete: the archive, both tile packs with
                  their sidecars, `artwork-manifest.json` and the `stream-bank-manifest.json` that names them
                  (items AT, AU, AV); and the manifest cases a reader must refuse or tolerate.
      identity/   input URL -> channel identity key (item AZ), answered by the reference implementation.

    The identity keys come from `StreamChannelIdentity` of the compiled library
    `com.sza.streams:streams-catalog`, in the version the surrounding repository pins. The
    publisher's own port of the key is not consulted: it is one of the implementations these vectors judge.

    The tile packs and sidecars of the example builds are the valid packs of `vectors/artwork/`, copied under
    their published names. Nothing is fetched. Every file is built in memory and checked before the first
    write; the output is deterministic (fixed timestamps, stored ZIP entries, LF, UTF-8 without BOM).

.PARAMETER CatalogRoot
    Root of the shared contracts catalog. Defaults to $env:FMS_CONTRACTS_ROOT.

.PARAMETER OutDir
    The vectors folder to write into. Defaults to `<CatalogRoot>/stream-catalog/vectors`.

.PARAMETER VersionsFile
    The Gradle version catalog that pins the reference library and Kotlin. Defaults to HostFiles.VersionCatalog
    of config.psd1, read from the repository this folder sits in.

.PARAMETER ReferenceJar
    Compiled `streams-catalog` library. Defaults to the pinned version in the sza-android-core Maven folder
    ($env:SZA_ANDROID_CORE_MAVEN_DIR, else HostFiles.ReferenceMaven of config.psd1).

.PARAMETER KotlinStdlibJar
    Kotlin standard library the reference needs. Defaults to the pinned Kotlin version in the gradle cache.

.PARAMETER JavaExe
    Java launcher, version 17 or later. Defaults to $env:JAVA_HOME, else `java` on PATH.

.PARAMETER Check
    Write nothing: generate, then compare with the files already there.

.EXAMPLE
    pwsh -NoProfile -File stream-bank/tools/export-bank-contract-vectors.ps1

.EXAMPLE
    pwsh -NoProfile -File stream-bank/tools/export-bank-contract-vectors.ps1 -Check

.NOTES
    Exit codes:
      0  every file was generated, checked and written; under -Check, every file is byte-identical.
      1  a generated file failed its own check and nothing was written; under -Check, a file is missing or differs.
      2  could not verify: no contracts root, no artwork vectors, no reference library, or no Java launcher.
#>
[CmdletBinding()]
param(
    [string]$CatalogRoot = $env:FMS_CONTRACTS_ROOT,
    [string]$OutDir,
    [string]$VersionsFile,
    [string]$ReferenceJar,
    [string]$KotlinStdlibJar,
    [string]$JavaExe,
    [switch]$Check
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$ContractVersion = '2.23'
. (Join-Path $PSScriptRoot '../modules/StreamPublisher.Common.ps1')
$config = Get-BankConfig
$Generator = 'pwsh -NoProfile -File ' + $config.PublishedNames.BankVectorsScript
$ManifestName = 'stream-bank-manifest.json'
$ArchiveName = $config.Addresses.BrowserRouteAsset
$MaxManifestBytes = 1048576
$Utf8 = [System.Text.UTF8Encoding]::new($false)

function Stop-Export {
    param([int]$Code, [string]$Message, [string[]]$Reasons = @())
    foreach ($reason in $Reasons) { Write-Host "  - $reason" }
    Write-Host "export-bank-contract-vectors: $Message"
    exit $Code
}

function Get-Sha256 {
    param([byte[]]$Bytes)
    return [Convert]::ToHexString([System.Security.Cryptography.SHA256]::HashData($Bytes)).ToLowerInvariant()
}

function ConvertTo-JsonBytes {
    param([object]$Value)
    $text = ($Value | ConvertTo-Json -Depth 8).Replace("`r`n", "`n") + "`n"
    return , $Utf8.GetBytes($text)
}

# --- inputs ------------------------------------------------------------------------------------------------

if (-not $CatalogRoot) { Stop-Export 2 'COULD NOT VERIFY - no contracts root (FMS_CONTRACTS_ROOT is not set).' }
$contractDir = Join-Path $CatalogRoot 'stream-catalog'
if (-not (Test-Path -LiteralPath $contractDir -PathType Container)) {
    Stop-Export 2 "COULD NOT VERIFY - no stream-catalog folder under $CatalogRoot."
}
if (-not $OutDir) { $OutDir = Join-Path $contractDir 'vectors' }

$versionsPath = if ($VersionsFile) { $VersionsFile } else { Join-Path (Split-Path -Parent (Get-BankRoot)) $config.HostFiles.VersionCatalog }
if (-not (Test-Path -LiteralPath $versionsPath)) { Stop-Export 2 "COULD NOT VERIFY - not found: $versionsPath" }
$versionsText = [IO.File]::ReadAllText($versionsPath, $Utf8)
$libraryPin = [regex]::Match($versionsText, '(?m)^sza-streams-catalog\s*=\s*"([^"]+)"').Groups[1].Value
$kotlinPin = [regex]::Match($versionsText, '(?m)^kotlin-compose\s*=.*?version\s*=\s*"([^"]+)"').Groups[1].Value

if (-not $ReferenceJar) {
    $mavenDir = if ($env:SZA_ANDROID_CORE_MAVEN_DIR) { $env:SZA_ANDROID_CORE_MAVEN_DIR } else { $config.HostFiles.ReferenceMaven }
    $ReferenceJar = Join-Path $mavenDir "com/sza/streams/streams-catalog/$libraryPin/streams-catalog-$libraryPin.jar"
}
if (-not $KotlinStdlibJar) {
    $gradleHome = if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { Join-Path $HOME '.gradle' }
    $stdlibDir = Join-Path $gradleHome "caches/modules-2/files-2.1/org.jetbrains.kotlin/kotlin-stdlib/$kotlinPin"
    $stdlibName = "kotlin-stdlib-$kotlinPin.jar"
    if ([IO.Directory]::Exists($stdlibDir)) {
        $KotlinStdlibJar = [IO.Directory]::EnumerateFiles($stdlibDir, $stdlibName, [IO.SearchOption]::AllDirectories) |
            Select-Object -First 1
    }
}
foreach ($jar in @($ReferenceJar, $KotlinStdlibJar)) {
    if (-not $jar -or -not (Test-Path -LiteralPath $jar)) {
        Stop-Export 2 "COULD NOT VERIFY - the reference library or its Kotlin runtime is absent: '$jar'."
    }
}
if (-not $JavaExe) {
    $homeJava = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/java.exe' } else { '' }
    if ($homeJava -and (Test-Path -LiteralPath $homeJava)) { $JavaExe = $homeJava }
    else { $JavaExe = (Get-Command java -ErrorAction SilentlyContinue)?.Source }
}
if (-not $JavaExe) { Stop-Export 2 'COULD NOT VERIFY - no Java launcher (JAVA_HOME, PATH or -JavaExe).' }

$artworkDir = Join-Path $contractDir 'vectors/artwork'
$artworkSources = [ordered]@{
    'channel-preview-tiles.zip'   = 'channel-preview-tiles-valid.zip'
    'channel-preview-coords.json' = 'channel-preview-coords-valid.json'
    'stream-logo-tiles.zip'       = 'stream-logo-tiles-valid.zip'
    'stream-logo-coords.json'     = 'stream-logo-coords-valid.json'
}
$artworkBytes = [ordered]@{}
foreach ($name in $artworkSources.Keys) {
    $source = Join-Path $artworkDir $artworkSources[$name]
    if (-not (Test-Path -LiteralPath $source)) { Stop-Export 2 "COULD NOT VERIFY - artwork vector absent: $source" }
    $artworkBytes[$name] = [IO.File]::ReadAllBytes($source)
}

# --- identity vectors --------------------------------------------------------------------------------------

# Hosts under .example and .invalid are reserved, so no vector names a real station. A host with an
# underscore is left out on purpose: java.net.URI accepts it on Android and refuses it on a desktop JVM.
$identityCases = @(
    @('https', 'https://radio.example/live'),
    @('http twin of https', 'http://radio.example/live'),
    @('scheme and host case fold', 'HTTPS://Radio.EXAMPLE/live'),
    @('path case is kept', 'https://radio.example/Live'),
    @('one trailing slash is dropped', 'https://radio.example/live/'),
    @('only one trailing slash is dropped', 'https://radio.example/live//'),
    @('bare host', 'https://radio.example'),
    @('bare host with a slash', 'https://radio.example/'),
    @('default http port is dropped', 'http://radio.example:80/live'),
    @('default https port is dropped', 'https://radio.example:443/live'),
    @('http port on https is kept', 'https://radio.example:80/live'),
    @('https port on http is kept', 'http://radio.example:443/live'),
    @('other port is kept', 'http://radio.example:8000/live'),
    @('other port, bare host with a slash', 'http://radio.example:8000/'),
    @('shoutcast semicolon', 'http://radio.example:8000/;stream.mp3'),
    @('query is kept', 'https://radio.example/live?token=Ab1&q=2'),
    @('slash before a query is dropped', 'https://radio.example/live/?q=1'),
    @('slash at the end of a query is kept', 'https://radio.example/live?next=/'),
    @('empty query is kept', 'https://radio.example/live?'),
    @('fragment is kept', 'https://radio.example/live#main'),
    @('user info is kept', 'http://User:Pa55@Radio.example/live'),
    @('percent encoding is kept', 'https://radio.example/a%2Fb%20c'),
    @('dot segments are kept', 'https://radio.example/a/../b'),
    @('IPv4 host', 'http://203.0.113.7:8080/stream'),
    @('IPv6 host', 'http://[2001:DB8::1]:80/live'),
    @('surrounding blanks are trimmed', '  https://radio.example/live  '),
    @('rtsp keeps its scheme', 'rtsp://cam.example/stream1'),
    @('default rtsp port is dropped', 'RTSP://Cam.example:554/stream1/'),
    @('other rtsp port is kept', 'rtsp://cam.example:8554/stream1'),
    @('rtmp keeps its scheme and port', 'rtmp://live.example:1935/app/key'),
    @('unparsable: blank in the path', 'http://Radio.example:80/Radio One/'),
    @('unparsable: quote in the path', 'http://radio.example:9008/"/feed'),
    @('brackets in a query are kept', 'https://TV.example/live.m3u8?app=[APP]'),
    @('unparsable: vertical bar', 'https://tv.example/live.m3u8|User-Agent=Player'),
    @('unparsable: non-ASCII host', "https://r$([char]0x00E1)dio.example/live"),
    @('non-ASCII path is kept', "https://radio.example/caf$([char]0x00E9)/"),
    @('no scheme', 'Radio.example/live/'),
    @('no host', 'http:///live/'),
    @('empty', '')
)

$launcher = @'
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;

public class IdentityKeys {
    public static void main(String[] args) throws Exception {
        var keys = new ArrayList<String>();
        for (String line : Files.readAllLines(Path.of(args[0]))) {
            var url = new String(Base64.getDecoder().decode(line), StandardCharsets.UTF_8);
            var key = com.sza.streams.catalog.StreamChannelIdentity.INSTANCE.of(url);
            keys.add(Base64.getEncoder().encodeToString(key.getBytes(StandardCharsets.UTF_8)));
        }
        Files.write(Path.of(args[1]), keys);
    }
}
'@

$workDir = Join-Path ([IO.Path]::GetTempPath()) "fms-identity-$([guid]::NewGuid().ToString('N'))"
[void][IO.Directory]::CreateDirectory($workDir)
try {
    $launcherPath = Join-Path $workDir 'IdentityKeys.java'
    $inputPath = Join-Path $workDir 'input.txt'
    $keyPath = Join-Path $workDir 'keys.txt'
    [IO.File]::WriteAllText($launcherPath, $launcher, $Utf8)
    $encoded = foreach ($case in $identityCases) { [Convert]::ToBase64String($Utf8.GetBytes($case[1])) }
    [IO.File]::WriteAllText($inputPath, (($encoded -join "`n") + "`n"), $Utf8)
    $classPath = @($ReferenceJar, $KotlinStdlibJar) -join [IO.Path]::PathSeparator
    $javaOutput = & $JavaExe -cp $classPath $launcherPath $inputPath $keyPath 2>&1
    if ($LASTEXITCODE -ne 0 -or -not [IO.File]::Exists($keyPath)) {
        Stop-Export 2 'COULD NOT VERIFY - the reference implementation did not answer.' @($javaOutput | ForEach-Object { "$_" })
    }
    $keys = @([IO.File]::ReadAllLines($keyPath, $Utf8) | ForEach-Object { $Utf8.GetString([Convert]::FromBase64String($_)) })
}
finally {
    [IO.Directory]::Delete($workDir, $true)
}

$problems = [System.Collections.Generic.List[string]]::new()
if ($keys.Count -ne $identityCases.Count) { $problems.Add("$($identityCases.Count) identity input(s), $($keys.Count) key(s)") }

$files = [ordered]@{}
$identityVectors = for ($i = 0; $i -lt [Math]::Min($keys.Count, $identityCases.Count); $i++) {
    [ordered]@{ name = $identityCases[$i][0]; url = $identityCases[$i][1]; key = $keys[$i] }
}
$files['identity/identity-keys.json'] = ConvertTo-JsonBytes ([ordered]@{
        contract  = 'STREAM-BANK'
        version   = $ContractVersion
        generator = $Generator
        reference = "com.sza.streams:streams-catalog:$libraryPin StreamChannelIdentity"
        vectors   = @($identityVectors)
    })

# --- example builds ----------------------------------------------------------------------------------------

Add-Type -AssemblyName System.IO.Compression

$columns = 'category,topic,name,url,media_kind,protocol,format,bitrate,is_live,https,language,country,homepage,source_kind,license_note,notes,confidence,favicon_index,access'

function New-ExampleRow {
    param([string]$Name, [string]$Url, [string]$Kind, [string]$Protocol, [string]$Format, [string]$Topic)
    $https = if ($Url.StartsWith('https://')) { 'true' } else { 'false' }
    $category = if ($Kind -eq 'AUDIO') { 'Radio' } else { 'Live TV' }
    return "$category,$Topic,$Name,$Url,$Kind,$Protocol,$Format,,true,$https,english,GB,,COMMUNITY,,,high,,"
}

$rowsFirst = @(
    (New-ExampleRow 'Vector Radio A' 'https://vector.example/radio-a' 'AUDIO' 'ICECAST' 'mp3' 'Pop'),
    (New-ExampleRow 'Vector Radio B' 'https://vector.example/radio-b' 'AUDIO' 'ICECAST' 'aac' 'Jazz & Blues'),
    (New-ExampleRow 'Vector Radio C' 'https://vector.example/radio-c' 'AUDIO' 'ICECAST' 'mp3' 'News'),
    (New-ExampleRow 'Vector TV A' 'https://vector.example/tv-a.m3u8' 'VIDEO' 'HLS' 'm3u8' 'General'),
    (New-ExampleRow 'Vector TV B' 'https://vector.example/tv-b.m3u8' 'VIDEO' 'HLS' 'm3u8' 'News'),
    (New-ExampleRow 'Vector Camera A' 'rtsp://vector.example/camera-a' 'RTSP' 'RTSP' '' 'General')
)
$rowsSecond = @($rowsFirst | Where-Object { $_ -notmatch 'radio-c' }) +
    @(New-ExampleRow 'Vector Radio D' 'https://vector.example/radio-d' 'AUDIO' 'ICECAST' 'mp3' 'Classical')

function New-CatalogZipBytes {
    param([string[]]$Rows)
    $csv = $Utf8.GetBytes((@($columns) + $Rows -join "`r`n") + "`r`n")
    $buffer = [System.IO.MemoryStream]::new()
    $zip = [System.IO.Compression.ZipArchive]::new($buffer, [System.IO.Compression.ZipArchiveMode]::Create, $true)
    try {
        $entry = $zip.CreateEntry('streams.csv', [System.IO.Compression.CompressionLevel]::NoCompression)
        $entry.LastWriteTime = [DateTimeOffset]::new(2026, 12, 31, 0, 0, 0, [TimeSpan]::Zero)
        $stream = $entry.Open()
        try { $stream.Write($csv, 0, $csv.Length) } finally { $stream.Dispose() }
    }
    finally { $zip.Dispose() }
    return , $buffer.ToArray()
}

function New-ArtworkManifestBytes {
    param([string]$GeneratedAt)
    $sets = [ordered]@{}
    foreach ($set in @(
            @{ Key = 'channelPreview'; Pack = 'channel-preview-tiles.zip'; Coords = 'channel-preview-coords.json' },
            @{ Key = 'streamLogo'; Pack = 'stream-logo-tiles.zip'; Coords = 'stream-logo-coords.json' })) {
        $sets[$set.Key] = [ordered]@{
            stamp = Get-Sha256 $artworkBytes[$set.Pack]
            files = @(foreach ($name in @($set.Pack, $set.Coords)) {
                    [ordered]@{ name = $name; size = $artworkBytes[$name].Length; sha256 = Get-Sha256 $artworkBytes[$name] }
                })
        }
    }
    return , (ConvertTo-JsonBytes ([ordered]@{ schemaVersion = 1; generatedAt = $GeneratedAt; sets = $sets }))
}

$artworkManifest = New-ArtworkManifestBytes '2026-12-31T00:00:00Z'

function New-BankManifest {
    param([hashtable]$Build)
    $assets = @(foreach ($name in $Build.Assets.Keys) {
            [ordered]@{ name = $name; bytes = $Build.Assets[$name].Length; sha256 = Get-Sha256 $Build.Assets[$name] }
        })
    return [ordered]@{
        schemaVersion   = 1
        contract        = 'STREAM-BANK'
        contractVersion = $ContractVersion
        buildId         = $Build.Id
        previousBuildId = $Build.Previous
        generatedAt     = $Build.GeneratedAt
        assets          = $assets
        rows            = $Build.Rows
        verdicts        = $Build.Verdicts
        changes         = $Build.Changes
    }
}

$builds = foreach ($spec in @(
        @{ Folder = 'build-1'; Id = '20261231-060000'; Previous = $null; GeneratedAt = '2026-12-31T06:04:30Z'; Csv = $rowsFirst; Changes = $null },
        @{ Folder = 'build-2'; Id = '20261231-180000'; Previous = '20261231-060000'; GeneratedAt = '2026-12-31T18:03:10Z'; Csv = $rowsSecond
            Changes = [ordered]@{ admitted = 1; removed = 1 }
        })) {
    $assets = [ordered]@{ $ArchiveName = New-CatalogZipBytes $spec.Csv }
    foreach ($name in $artworkBytes.Keys) { $assets[$name] = $artworkBytes[$name] }
    $assets['artwork-manifest.json'] = $artworkManifest
    $build = $spec + @{
        Assets   = $assets
        Rows     = [ordered]@{ total = 6; AUDIO = 3; VIDEO = 2; RTSP = 1; blank = 0 }
        Verdicts = [ordered]@{ alive = 5; dead = 0; geo = 0; unknown = 1; notProbed = 0 }
    }
    $build.Manifest = New-BankManifest $build
    $build
}
foreach ($build in $builds) {
    foreach ($name in $build.Assets.Keys) { $files["manifest/$($build.Folder)/$name"] = $build.Assets[$name] }
    $files["manifest/$($build.Folder)/$ManifestName"] = ConvertTo-JsonBytes $build.Manifest
}

# --- manifest cases ----------------------------------------------------------------------------------------

function Copy-SecondManifest { return ($builds[1].Manifest | ConvertTo-Json -Depth 8 | ConvertFrom-Json -AsHashtable) }

$case = Copy-SecondManifest
$case.assets[0].sha256 = '0' * 64
$files['manifest/cases/digest-mismatch.json'] = ConvertTo-JsonBytes $case
$case = Copy-SecondManifest
$case.assets[0].bytes = $case.assets[0].bytes + 1
$files['manifest/cases/bytes-mismatch.json'] = ConvertTo-JsonBytes $case
$case = Copy-SecondManifest
$case.schemaVersion = 2
$files['manifest/cases/higher-schema.json'] = ConvertTo-JsonBytes $case
$case = Copy-SecondManifest
$case.Remove('buildId')
$files['manifest/cases/no-build-id.json'] = ConvertTo-JsonBytes $case
$case = Copy-SecondManifest
$case.assets = @($case.assets | Where-Object { $_.name -ne $ArchiveName })
$files['manifest/cases/no-archive.json'] = ConvertTo-JsonBytes $case
$case = Copy-SecondManifest
$case['futureField'] = [ordered]@{ note = 'a field added later' }
$case.assets = @($case.assets) + @([ordered]@{ name = 'future-asset.bin'; bytes = 1; sha256 = 'f' * 64 })
$files['manifest/cases/unknown-members.json'] = ConvertTo-JsonBytes $case
$case = Copy-SecondManifest
foreach ($field in 'contract', 'contractVersion', 'previousBuildId', 'generatedAt', 'rows', 'verdicts', 'changes') { $case.Remove($field) }
$files['manifest/cases/required-only.json'] = ConvertTo-JsonBytes $case
$whole = $files["manifest/build-2/$ManifestName"]
$files['manifest/cases/unparseable.json'] = [byte[]]$whole[0..([int]($whole.Length / 2))]

# --- self-check --------------------------------------------------------------------------------------------

function Get-ManifestProblems {
    param([string]$Label, [byte[]]$Bytes, [System.Collections.IDictionary]$Assets)
    $found = [System.Collections.Generic.List[string]]::new()
    if ($Bytes.Length -gt $MaxManifestBytes) { $found.Add("$Label is over $MaxManifestBytes bytes") }
    $json = $Utf8.GetString($Bytes) | ConvertFrom-Json -AsHashtable -DateKind String
    $fields = 'schemaVersion', 'contract', 'contractVersion', 'buildId', 'previousBuildId', 'generatedAt', 'assets', 'rows', 'verdicts', 'changes'
    if ((@($json.Keys) -join ',') -cne ($fields -join ',')) { $found.Add("$Label carries the fields $(@($json.Keys) -join ',')") }
    if ($json.schemaVersion -ne 1) { $found.Add("$Label schemaVersion is $($json.schemaVersion)") }
    if ($json.contractVersion -cnotmatch '^\d+\.\d+$') { $found.Add("$Label contractVersion is $($json.contractVersion)") }
    if ($json.buildId -cnotmatch '^\d{8}-\d{6}$') { $found.Add("$Label buildId is $($json.buildId)") }
    if ($null -ne $json.previousBuildId -and ($json.previousBuildId -cnotmatch '^\d{8}-\d{6}$' -or $json.previousBuildId -ceq $json.buildId)) {
        $found.Add("$Label previousBuildId is $($json.previousBuildId)")
    }
    if ($json.generatedAt -cnotmatch '^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ$') { $found.Add("$Label generatedAt is $($json.generatedAt)") }
    if (($null -eq $json.previousBuildId) -ne ($null -eq $json.changes)) { $found.Add("$Label states changes without a previous build, or the reverse") }
    if ($json.rows.AUDIO + $json.rows.VIDEO + $json.rows.RTSP + $json.rows.blank -ne $json.rows.total) { $found.Add("$Label row counts do not add up") }
    if (($json.verdicts.Values | Measure-Object -Sum).Sum -ne $json.rows.total) { $found.Add("$Label verdict counts do not add up to the rows") }
    if ((@($json.assets | ForEach-Object { $_.name }) -join ',') -cne (@($Assets.Keys) -join ',')) { $found.Add("$Label does not name exactly the assets of its build") }
    foreach ($asset in $json.assets) {
        if (-not $Assets.Contains($asset.name)) { continue }
        if ($asset.bytes -ne $Assets[$asset.name].Length) { $found.Add("$Label states a wrong size for $($asset.name)") }
        if ($asset.sha256 -cne (Get-Sha256 $Assets[$asset.name])) { $found.Add("$Label states a wrong digest for $($asset.name)") }
    }
    return , $found
}

foreach ($build in $builds) {
    $label = "$($build.Folder)/$ManifestName"
    foreach ($problem in (Get-ManifestProblems $label $files["manifest/$label"] $build.Assets)) { $problems.Add($problem) }
    $zip = [System.IO.Compression.ZipArchive]::new([System.IO.MemoryStream]::new($build.Assets[$ArchiveName]))
    try {
        if ($zip.Entries.Count -ne 1 -or $zip.Entries[0].FullName -cne 'streams.csv') { $problems.Add("$($build.Folder) archive entries are wrong") }
        $reader = [System.IO.StreamReader]::new($zip.Entries[0].Open(), $Utf8)
        try { $rows = @($reader.ReadToEnd() | ConvertFrom-Csv) } finally { $reader.Dispose() }
        if ($rows.Count -ne $build.Rows.total) { $problems.Add("$($build.Folder) archive has $($rows.Count) row(s), the manifest $($build.Rows.total)") }
        foreach ($kind in 'AUDIO', 'VIDEO', 'RTSP') {
            $count = @($rows | Where-Object { $_.media_kind -ceq $kind }).Count
            if ($count -ne $build.Rows[$kind]) { $problems.Add("$($build.Folder) archive has $count $kind row(s), the manifest $($build.Rows[$kind])") }
        }
    }
    finally { $zip.Dispose() }
}
if ((Get-Sha256 $builds[0].Assets[$ArchiveName]) -ceq (Get-Sha256 $builds[1].Assets[$ArchiveName])) {
    $problems.Add('the two example builds carry the same archive')
}
$parsed = $true
try { $null = $Utf8.GetString($files['manifest/cases/unparseable.json']) | ConvertFrom-Json } catch { $parsed = $false }
if ($parsed) { $problems.Add('unparseable.json parses') }

$keyByName = @{}
foreach ($vector in $identityVectors) { $keyByName[$vector.name] = $vector.key }
foreach ($pair in @(
        @('https', 'http twin of https', $true), @('https', 'scheme and host case fold', $true),
        @('https', 'default http port is dropped', $true), @('https', 'path case is kept', $false),
        @('https', 'other port is kept', $false), @('bare host', 'bare host with a slash', $true))) {
    if (($keyByName[$pair[0]] -ceq $keyByName[$pair[1]]) -ne $pair[2]) {
        $problems.Add("identity: '$($pair[0])' and '$($pair[1])' should $(if ($pair[2]) { 'share a key' } else { 'differ' })")
    }
}
if ($keyByName.Count -ne $identityCases.Count) { $problems.Add('two identity cases share a name') }

if ($problems.Count -gt 0) { Stop-Export 1 "FAIL - $($problems.Count) problem(s); nothing written." $problems }

# --- index and provenance ----------------------------------------------------------------------------------

$expectations = [ordered]@{
    "build-1/$ManifestName"      = @('build', 'accepted: the first build, no previous id; every asset it names is beside it and matches')
    "build-2/$ManifestName"      = @('build', 'accepted: with build-1 installed a new list is offered; with build-2 installed nothing is offered; the artwork digests equal those of build-1, so only the archive is fetched')
    'cases/digest-mismatch.json' = @('refuse-download', 'the archive of build-2 fails its digest: a failed download, the installed build stays whole')
    'cases/bytes-mismatch.json'  = @('refuse-download', 'the archive of build-2 fails its size: a failed download, the installed build stays whole')
    'cases/higher-schema.json'   = @('as-absent', 'schemaVersion 2: read as if there were no manifest')
    'cases/unparseable.json'     = @('as-absent', 'truncated JSON: read as if there were no manifest')
    'cases/no-build-id.json'     = @('as-absent', 'a required field is missing: read as if there were no manifest')
    'cases/no-archive.json'      = @('as-absent', "$ArchiveName is not named: read as if there were no manifest")
    'cases/unknown-members.json' = @('accepted', 'an unknown field and an unknown asset are ignored; everything else is read as in build-2')
    'cases/required-only.json'   = @('accepted', 'only the required fields: read as in build-2, with no counts to show')
}
$files['manifest/vectors.json'] = ConvertTo-JsonBytes ([ordered]@{
        contract  = 'STREAM-BANK'
        version   = $ContractVersion
        generator = $Generator
        note      = 'The builds are miniatures: their tile packs and sidecars are below the minimum sizes of consumer-limits.json, which these vectors do not exercise.'
        vectors   = @(foreach ($name in $expectations.Keys) {
                $bytes = $files["manifest/$name"]
                [ordered]@{ file = $name; group = $expectations[$name][0]; bytes = $bytes.Length; sha256 = Get-Sha256 $bytes; expected = $expectations[$name][1] }
            })
    })
foreach ($set in @(
        @{ Folder = 'manifest'; Title = '# Example bank builds and manifest cases for STREAM-BANK rule 17 (doc 15, items AT to AV).' },
        @{ Folder = 'identity'; Title = '# Channel identity vectors for STREAM-BANK rule 19 (doc 15, item AZ).' })) {
    $lines = [System.Collections.Generic.List[string]]::new()
    $lines.Add($set.Title)
    $lines.Add('# Generated; never edit by hand.')
    $lines.Add('contract: STREAM-BANK')
    $lines.Add("version: $ContractVersion")
    $lines.Add("generator: $Generator")
    if ($set.Folder -eq 'identity') {
        $lines.Add("reference: com.sza.streams:streams-catalog:$libraryPin (sha256 $(Get-Sha256 ([IO.File]::ReadAllBytes($ReferenceJar))))")
    }
    $names = [string[]]@($files.Keys | Where-Object { $_.StartsWith("$($set.Folder)/") })
    [array]::Sort($names, [System.StringComparer]::Ordinal)
    foreach ($name in $names) { $lines.Add("sha256 $($name.Substring($set.Folder.Length + 1)) $(Get-Sha256 $files[$name])") }
    $files["$($set.Folder)/PROVENANCE.txt"] = $Utf8.GetBytes(($lines -join "`n") + "`n")
}

# --- write or compare --------------------------------------------------------------------------------------

if ($Check) {
    $differences = @(foreach ($name in $files.Keys) {
            $path = Join-Path $OutDir $name
            if (-not (Test-Path -LiteralPath $path)) { "missing: $name" }
            elseif ((Get-Sha256 ([IO.File]::ReadAllBytes($path))) -cne (Get-Sha256 $files[$name])) { "differs: $name" }
        })
    if ($differences.Count -gt 0) { Stop-Export 1 "FAIL - $($differences.Count) of $($files.Count) file(s) missing or different." $differences }
    Stop-Export 0 "PASS - $($files.Count) file(s) byte-identical in $OutDir."
}

foreach ($folder in @($files.Keys | ForEach-Object { Split-Path -Parent (Join-Path $OutDir $_) } | Select-Object -Unique)) {
    if (-not (Test-Path -LiteralPath $folder -PathType Container)) {
        New-Item -ItemType Directory -Path $folder -Force | Out-Null
    }
}
foreach ($name in $files.Keys) { [IO.File]::WriteAllBytes((Join-Path $OutDir $name), $files[$name]) }
Stop-Export 0 "PASS - $($files.Count) file(s) written to $OutDir ($($identityCases.Count) identity vector(s), $($builds.Count) example build(s))."
