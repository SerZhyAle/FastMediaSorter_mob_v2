<#
.SYNOPSIS
    Stream publisher module: run settings, file and archive helpers, and the URL, name, topic, language and country
    normalisers every other module uses.
#>

# --- Run settings --------------------------------------------------------------------------------
# One table carries every setting of a run. The entry builds it from config.psd1 plus the switches the caller
# named, and passes it to each function that needs a setting as -Run. No function reads a variable of its caller.

# The folder this module's folder sits in: the root every path of config.psd1 is relative to.
function Get-BankRoot {
    return (Split-Path -Parent $PSScriptRoot)
}

function Get-BankConfig {
    param([string]$Root = (Get-BankRoot))
    return (Import-PowerShellDataFile -LiteralPath (Join-Path $Root 'config.psd1'))
}

function New-BankSettings {
    param(
        # Settings the caller named; they win over the config.
        [System.Collections.IDictionary]$Overrides = @{},
        [string]$Root = (Get-BankRoot)
    )
    $config = Get-BankConfig -Root $Root
    $settings = @{ BankRoot = $Root; Schema = $config.Schema; PublishedNames = $config.PublishedNames }
    foreach ($name in $config.Switches) { $settings[$name] = $false }
    foreach ($section in @('Addresses', 'Agents', 'Limits', 'Defaults')) {
        foreach ($name in $config[$section].Keys) { $settings[$name] = $config[$section][$name] }
    }
    foreach ($name in $config.Paths.Keys) {
        $settings[$name] = [IO.Path]::GetFullPath((Join-Path $Root $config.Paths[$name]))
    }
    foreach ($name in $Overrides.Keys) { $settings[$name] = $Overrides[$name] }
    foreach ($name in @('UnknownRetryThrottle', 'UnknownRetryTimeoutSec', 'MaxPreviewTilePackBytes')) {
        if ([long]$settings[$name] -le 0) { $settings[$name] = $config.Defaults[$name] }
    }
    # Several defaults depend on whether the caller pinned the value, not on the value itself.
    foreach ($name in @('Axis', 'PruneStatuses', 'Throttle')) {
        if (-not $settings.ContainsKey("${name}Explicit")) { $settings["${name}Explicit"] = $Overrides.Contains($name) }
    }
    return $settings
}

# --- Files, archives, tools ----------------------------------------------------------------------

function Get-BankSha256 {
    param([Parameter(Mandatory)][string]$Path)
    return (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash.ToLowerInvariant()
}

# Copies one file over its target. A destination that is a folder keeps the file's name.
function Copy-BankFile {
    param([Parameter(Mandatory)][string]$Source, [Parameter(Mandatory)][string]$Destination)
    New-BankParentFolder -Path $Destination
    Copy-Item -LiteralPath $Source -Destination $Destination -Force -ErrorAction Stop
}

function Move-BankFile {
    param([Parameter(Mandatory)][string]$Source, [Parameter(Mandatory)][string]$Destination)
    New-BankParentFolder -Path $Destination
    Move-Item -LiteralPath $Source -Destination $Destination -Force -ErrorAction Stop
}

function New-BankParentFolder {
    param([Parameter(Mandatory)][string]$Path)
    $parent = Split-Path -Parent $Path
    if ($parent) { New-Item -ItemType Directory -Path $parent -Force | Out-Null }
}

# Removes files or folders; a path that is not there is not an error.
function Remove-BankItem {
    param([AllowNull()][AllowEmptyCollection()][string[]]$Path, [switch]$IgnoreErrors)
    foreach ($one in @($Path | Where-Object { $_ })) {
        if (-not (Test-Path -LiteralPath $one)) { continue }
        try { Remove-Item -LiteralPath $one -Recurse -Force -Confirm:$false -ErrorAction Stop }
        catch { if (-not $IgnoreErrors) { throw } }
    }
}

# Appends one file to a ZIP, creating it when it is absent. Entries keep the order of the calls.
function Add-BankZipEntry {
    param([Parameter(Mandatory)][string]$Archive, [Parameter(Mandatory)][string]$Source)
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    New-BankParentFolder -Path $Archive
    $zip = [IO.Compression.ZipFile]::Open([IO.Path]::GetFullPath($Archive, $PWD.ProviderPath), [IO.Compression.ZipArchiveMode]::Update)
    try {
        [void][IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, (Resolve-Path -LiteralPath $Source).ProviderPath,
            (Split-Path -Leaf $Source), [IO.Compression.CompressionLevel]::Optimal)
    }
    finally { $zip.Dispose() }
}

# Packs the files of one folder without compression, in name order, with no folder entry.
function New-BankStoredZip {
    param([Parameter(Mandatory)][string]$SourceDir, [Parameter(Mandatory)][string]$Archive)
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    New-BankParentFolder -Path $Archive
    Remove-BankItem -Path $Archive
    $zip = [IO.Compression.ZipFile]::Open([IO.Path]::GetFullPath($Archive, $PWD.ProviderPath), [IO.Compression.ZipArchiveMode]::Create)
    try {
        foreach ($file in @(Get-ChildItem -LiteralPath $SourceDir -File | Sort-Object Name)) {
            [void][IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $file.FullName, $file.Name,
                [IO.Compression.CompressionLevel]::NoCompression)
        }
    }
    finally { $zip.Dispose() }
}

function Get-BankZipEntries {
    param([Parameter(Mandatory)][string]$Archive)
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [IO.Compression.ZipFile]::OpenRead((Resolve-Path -LiteralPath $Archive).ProviderPath)
    try {
        foreach ($entry in $zip.Entries) {
            [pscustomobject]@{ FullName = $entry.FullName; UncompressedSize = $entry.Length; CompressedSize = $entry.CompressedLength }
        }
    }
    finally { $zip.Dispose() }
}

# ffmpeg from FMS_FFMPEG, then PATH, then the usual install folders. Virtual Desktop Streamer ships a full build
# with https, hls and libwebp, which is what a machine without a standalone ffmpeg usually has.
function Find-BankFfmpeg {
    if ($env:FMS_FFMPEG) {
        if (-not (Test-Path -LiteralPath $env:FMS_FFMPEG -PathType Leaf)) { throw "FMS_FFMPEG is set to '$env:FMS_FFMPEG', which is not a file." }
        return (Resolve-Path -LiteralPath $env:FMS_FFMPEG).Path
    }
    $onPath = Get-Command ffmpeg -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($onPath) { return $onPath.Source }
    foreach ($root in @($env:ProgramFiles, ${env:ProgramFiles(x86)}, $env:ProgramData) | Where-Object { $_ }) {
        foreach ($folder in @('ffmpeg\bin', 'Virtual Desktop Streamer', 'chocolatey\bin')) {
            $candidate = Join-Path $root (Join-Path $folder 'ffmpeg.exe')
            if (Test-Path -LiteralPath $candidate -PathType Leaf) { return $candidate }
        }
    }
    throw 'ffmpeg not found.'
}

# --- Shared normalisers --------------------------------------------------------------------------

# Public suffixes made of two labels. Without them 'live-evg10.tv360.bitel.com.pe' would reduce to
# 'com.pe' and every Peruvian channel would end up sharing one icon.
$script:MultiLabelSuffixes = @(
    'co.uk', 'org.uk', 'ac.uk', 'com.au', 'net.au', 'com.br', 'com.tr', 'co.jp', 'co.kr', 'com.ua',
    'net.ua', 'org.ua', 'co.za', 'com.mx', 'com.ar', 'co.in', 'net.in', 'com.pl', 'com.sg', 'co.nz',
    'com.hk', 'com.cn', 'co.il', 'com.co', 'com.pe', 'com.ve', 'com.ec', 'com.py', 'com.uy', 'com.bo',
    'com.pk', 'com.ng', 'com.gh', 'com.eg', 'com.sa', 'co.th', 'or.th', 'com.my', 'com.ph', 'com.vn',
    'com.tw', 'com.hr', 'com.mt', 'com.cy', 'com.do', 'com.gt', 'com.sv', 'com.ni', 'com.pa', 'com.bd',
    'com.np', 'com.lb', 'com.jo', 'com.kw', 'com.bh', 'com.om', 'com.qa'
)

# Registrable domain of a host ('mumt04.tangotv.in' -> 'tangotv.in'), or $null when the host is a bare
# IP address (nothing to crawl) or otherwise unusable.
function Get-RegistrableDomain {
    param([string]$hostName)
    if ([string]::IsNullOrWhiteSpace($hostName)) { return $null }
    $normalized = $hostName.Trim().ToLowerInvariant()
    if ($normalized -match '^\d{1,3}(\.\d{1,3}){3}$') { return $null }
    if ($normalized -notmatch '\.') { return $null }
    $labels = $normalized.Split('.')
    if ($labels.Count -ge 3 -and ($script:MultiLabelSuffixes -contains ($labels[-2] + '.' + $labels[-1]))) {
        return ($labels[-3..-1] -join '.')
    }
    return ($labels[-2..-1] -join '.')
}

# Cache path for one homepage's best artwork. Keyed by the homepage, so a re-run reuses what was
# already crawled instead of hitting the site again (a full pass over the catalog is ~2900 sites).
function Get-LogoCacheFile {
    param([string]$homepage, [string]$dir)
    $sha = [System.Security.Cryptography.SHA1]::Create()
    try { $hash = $sha.ComputeHash([System.Text.Encoding]::UTF8.GetBytes($homepage)) } finally { $sha.Dispose() }
    return (Join-Path $dir (([System.BitConverter]::ToString($hash) -replace '-', '').ToLowerInvariant() + '.img'))
}

function Get-Host2([string]$url) {
    try { return ([uri]$url).Host.ToLowerInvariant() } catch { return '' }
}

function Get-FormatFromUrl([string]$url) {
    $u = $url.ToLowerInvariant()
    if ($u -match '\.m3u8(\?|$)') { return 'm3u8' }
    if ($u -match '\.mpd(\?|$)') { return 'mpd' }
    if ($u -match '\.aac(\?|$)') { return 'aac' }
    if ($u -match '\.mp3(\?|$)') { return 'mp3' }
    if ($u -match '\.ogg(\?|$)') { return 'ogg' }
    if ($u.StartsWith('rtsp')) { return 'rtsp' }
    return ''
}

function Get-ProtocolFromUrl([string]$url, [string]$fmt) {
    if ($url.ToLowerInvariant().StartsWith('rtsp')) { return 'RTSP' }
    switch ($fmt) {
        'm3u8' { 'HLS' }
        'mpd' { 'DASH' }
        default { 'ICECAST' }
    }
}

function To-Title([string]$s) {
    if ([string]::IsNullOrWhiteSpace($s)) { return '' }
    return (Get-Culture).TextInfo.ToTitleCase($s.ToLowerInvariant())
}

function Format-DurationShort([TimeSpan]$duration) {
    $hours = [int][Math]::Floor($duration.TotalHours)
    if ($hours -gt 0) {
        return ('{0:00}:{1:00}:{2:00}' -f $hours, $duration.Minutes, $duration.Seconds)
    }
    return ('{0:00}:{1:00}' -f $duration.Minutes, $duration.Seconds)
}

function Backup-IfExists([string]$Path, [hashtable]$Run) {
    $StateDir = $Run.StateDir
    if (-not (Test-Path $Path)) { return '' }
    $ts = (Get-Date).ToString('yyyyMMdd-HHmmss')
    $backup = Join-Path $StateDir ("{0}.{1}.bak" -f (Split-Path -Leaf $Path), $ts)
    Copy-BankFile -Source $Path -Destination $backup
    if (-not (Test-Path $backup)) { throw "Backup failed: $backup" }
    return $backup
}

function Write-CsvUtf8 {
    param([object[]]$Rows, [string]$Path, [string[]]$Columns)
    $parent = Split-Path -Parent $Path
    if ($parent -and -not (Test-Path $parent)) {
        New-Item -ItemType Directory -Path $parent -Force | Out-Null
    }
    $Rows | Select-Object $Columns | Export-Csv -Path $Path -NoTypeInformation -Encoding utf8
}

function Show-LivenessSummary {
    param([object[]]$Rows, [string]$Title)
    Write-Host ''
    Write-Host $Title -ForegroundColor Green
    $Rows | Group-Object liveness_status | Sort-Object Name | ForEach-Object {
        "{0,-8} {1}" -f $_.Name, $_.Count
    }
}

# Map iptv-org category id -> our topic vocabulary.
# --- Topic rubrics (S1477) ----------------------------------------------------------------------
# The catalog's `topic` cell is what the app shows as a "rubric" facet, and every source hands us its
# own free text: radio-browser tags, laut.fm genres, iptv-org categories, a station's own strapline.
# Left alone that produced 436 distinct rubrics over 3916 rows, 333 of them used once or twice - a
# picker nobody can use. Every topic is folded into the closed set below, at ingest and on demand.
#
# Two ordered stages, because neither alone is honest:
#  - the exact table pins values whose plain reading is wrong ("Adult Contemporary" is a pop format,
#    not adult content; "Chr" is Contemporary Hit Radio; "Blues Rock" belongs with rock, not blues);
#  - the pattern list then catches the long tail, and its ORDER is the specificity ranking. A rule
#    higher up wins, so 'metal' must be tested before 'rock' and 'adult contemporary' before 'adult'.
$script:TopicRubricExact = @{
    'adult contemporary' = 'Pop'; 'soft adult contemporary' = 'Pop'; 'chr' = 'Pop'; 'am pop' = 'Pop'
    'top 40' = 'Pop'; 'top hits' = 'Pop'; 'hits' = 'Pop'; 'charts' = 'Pop'; 'city pop' = 'Pop'
    'blues rock' = 'Rock'; 'gothic' = 'Rock'; 'darkwave' = 'Rock'; 'dark wave' = 'Rock'
    'new wave' = 'Rock'; 'aor' = 'Rock'; 'indy' = 'Rock'; 'anarchy' = 'Rock'
    # Pinned, not pattern-matched: a bare 'alternative' is a rock format, but 'alternative country'
    # must still reach the country rule, so the word cannot become a Rock pattern.
    'alternative' = 'Rock'; 'classic alternative' = 'Rock'; 'experimental' = 'Rock'
    # A seasonal pop format, not devotional programming - 'christ' would otherwise send it to Religious.
    'christmas music' = 'Pop'; 'holiday music (nov-dec)' = 'Pop'
    'anni 80' = 'Oldies'
    'hardcore' = 'Metal'; 'deathcore' = 'Metal'
    'beats' = 'Electronic'; 'mixes' = 'Electronic'; 'party' = 'Electronic'; 'balearic' = 'Electronic'
    'abstract' = 'Electronic'; 'garage' = 'Electronic'; 'ebm' = 'Electronic'
    'acoustic' = 'Chillout'; 'chilled trap' = 'Chillout'
    'vocal' = 'Jazz & Blues'; 'all-vinyl' = 'Jazz & Blues'
    'classics' = 'Classical'; 'blasmusik' = 'Classical'; 'orquestrada' = 'Classical'
    'evergreens' = 'Oldies'; 'discography' = 'Oldies'; 'archive' = 'Oldies'
    'calypso' = 'World'; 'roma' = 'World'; 'galicia' = 'World'; 'breton' = 'World'
    'amchikonkani' = 'World'; 'akan' = 'World'; 'amharic' = 'World'
    'الموسيقى العربية' = 'World'; 'arab music' = 'World'; 'arabic music' = 'World'
    'military' = 'Talk'; 'conspiracies' = 'Talk'; 'artists' = 'Talk'; 'p4' = 'Talk'
    'legislative' = 'Talk'; 'conservative' = 'Talk'; 'public' = 'Talk'
    'fantasy' = 'Movies & Series'; 'video games' = 'Movies & Series'; 'disney' = 'Kids'
    'life guide' = 'Lifestyle'; 'romance' = 'Lifestyle'; 'auto' = 'Lifestyle'; 'bikers' = 'Lifestyle'
    'commercial' = 'Business'; 'explicit' = 'Adult'
    'eclectic' = 'General'; 'variety' = 'General'; 'music' = 'General'; 'misc' = 'General'
    'others' = 'General'; 'undefined' = 'General'; 'bizzare' = 'General'; 'aris' = 'General'
    'ai' = 'General'; 'acir' = 'General'; 'adazoa' = 'General'; 'apache 207' = 'Hip-hop'
    # Its own rubric rather than 'Webcam': a TfL camera republishes a short clip, so it is not the
    # continuous feed the webcam rubric promises, and the owner asked for it to stay distinguishable.
    'traffic cams' = 'Traffic cams'; 'traffic' = 'Traffic cams'
}

# The closed rubric set the app's topic filter matches on. Each id is pinned as an identity entry, so a
# rewrite of an already folded bank changes nothing (STREAM-BANK 2.4): without it 'Test' matched no rule
# and every rewrite moved the Test rubric to General. Mirrors StreamTopicFolding.rubricIds in streams-catalog; the
# shared vector file tests/vectors/topic-fold-v1.tsv holds both sides to it.
$script:TopicRubricIds = @(
    'General', 'News', 'Pop', 'Religious', 'Kids', 'Oldies', 'Movies & Series', 'Country & Folk',
    'Rock', 'Sports', 'World', 'Jazz & Blues', 'Chillout', 'Electronic', 'Hip-hop', 'Talk',
    'Local radio', 'Comedy', 'Classical', 'Latin', 'Documentary', 'Education', 'Test', 'R&B & Soul',
    'Metal', 'Webcam', 'Traffic cams', 'Reggae', 'Shopping', 'Business', 'Lifestyle', 'Adult'
)
foreach ($rubricId in $script:TopicRubricIds) { $script:TopicRubricExact[$rubricId.ToLowerInvariant()] = $rubricId }

# Ordered specificity ranking; first match wins. Patterns are matched against the lowercased topic.
$script:TopicRubricRules = @(
    @{ P = 'test pattern|^m3u8$|^https?:|^#$|^\d+kbps$'; R = 'Test' }
    @{ P = 'quran|قران|القرآن|islam|اسلامي|christ|gospel|bible|biblia|catholic|evangel|adventist|baptist|^ccm$|religio|cristian|alistair begg'; R = 'Religious' }
    @{ P = 'webcam|outdoor|traffic|^zoo|beach|weather|nature cam'; R = 'Webcam' }
    @{ P = 'metal|deathcore'; R = 'Metal' }
    @{ P = 'rap|hip.?hop|^trap$|^drill$|g-funk|deutschrap'; R = 'Hip-hop' }
    @{ P = 'punk|rock|grunge|deutschrock'; R = 'Rock' }
    @{ P = 'jazz|blues|bebop|bossa'; R = 'Jazz & Blues' }
    @{ P = 'classic(al)? music|opera|choral|orchestr|symphon|medieval|ancient music|cl[aá]ssic[oa]'; R = 'Classical' }
    @{ P = 'techno|house|trance|electro|^edm$|drum ?(and|&) ?bass|breakbeat|broken beat|chiptune|^dance|dance classics|club|^#?dj$|mashup'; R = 'Electronic' }
    @{ P = 'ambient|chill|lo-?fi|lounge|relax'; R = 'Chillout' }
    @{ P = 'soul|funk|r ?& ?b|rnb|boogie|amapiano|groovy'; R = 'R&B & Soul' }
    @{ P = 'reggae|dancehall|^ska$'; R = 'Reggae' }
    @{ P = 'country|folk|bluegrass|americana|celtic|ethnic|etnic|türkü|aboriginal|nordic'; R = 'Country & Folk' }
    @{ P = 'latin|salsa|bachata|cumbia|reggaeton|sertanej|pagode|^banda$|brasil|bras[ií]lia|mexic|tango|fiesta|clásicos|clasicos|baladas|argentin|bogota|buenos aires|^chile$|ciudad de m'; R = 'Latin' }
    @{ P = 'afro|afric|arab|bolly|india|indones|dangdut|koplo|campursari|yogyakarta|greek|chines|korea|^kpop$|^enka$|filipino|bangla|balkan|bosnia|biesiada|chanson|musique|müzik|world|international|^opm$|^turkey$|anadolu'; R = 'World' }
    @{ P = 'oldies|nostalgi|golden|^classic hits|^classic$|disco'; R = 'Oldies' }
    @{ P = '^#?(19|20)?\d{2}''?(s|er)\b|^\d{4}''?s'; R = 'Oldies' }
    @{ P = 'j-?pop|^pop|pop music|pop$|charts|hits|ballad'; R = 'Pop' }
    @{ P = 'news|noticia|actualidad|^infos?$|informa'; R = 'News' }
    @{ P = 'talk|podcast|audiobook|^books?$|drama|politic|debate|speech|public radio|culture|cultural'; R = 'Talk' }
    @{ P = 'sport|futbol|futebol|soccer|hockey|baseball|deporte|desporto|^spor$|era spor'; R = 'Sports' }
    @{ P = 'kids|child|crian|fairytale|cartoon'; R = 'Kids' }
    @{ P = 'movie|series|cinema|^film|anime'; R = 'Movies & Series' }
    @{ P = 'document|science|space|history'; R = 'Documentary' }
    @{ P = 'educat|learn|school|universit'; R = 'Education' }
    @{ P = 'comedy|humor'; R = 'Comedy' }
    @{ P = 'business|finance|econom'; R = 'Business' }
    @{ P = 'shop'; R = 'Shopping' }
    @{ P = 'lifestyle|cooking|^food|health|fashion'; R = 'Lifestyle' }
    @{ P = 'adult'; R = 'Adult' }
    @{ P = '^\d{2,4}([.,]\d+)?\s*(fm|am|mhz|khz)?$|^(fm|am)\b|\bfm\b|\bam\d|local|region|community radio|public radio|iheart|bauer radio|sveriges|duna|full service'; R = 'Local radio' }
)

# Write one already-known artwork URL straight into the crawl cache, under the key the atlas builders
# derive from a homepage. This is for a source that publishes a per-station image (laut.fm): crawling
# its pages would cost hours and return the platform's own icon, identical for every station on it.
# Never overwrites: an image already in the cache was either crawled or seeded, and both beat a refetch.
function Save-ArtworkFromUrl {
    param([string]$Homepage, [string]$ImageUrl, [hashtable]$Run)
    $FaviconTimeoutSec = $Run.FaviconTimeoutSec
    $LogoCacheDir = $Run.LogoCacheDir
    $ua = $Run.UserAgent
    if ([string]::IsNullOrWhiteSpace($Homepage) -or [string]::IsNullOrWhiteSpace($ImageUrl)) { return $false }
    if (-not (Test-Path $LogoCacheDir)) { New-Item -ItemType Directory -Path $LogoCacheDir -Force | Out-Null }
    $cacheFile = Get-LogoCacheFile -homepage $Homepage -dir (Resolve-Path $LogoCacheDir).Path
    if (Test-Path $cacheFile) { return $false }
    try {
        $resp = Invoke-WebRequest -Uri $ImageUrl -UseBasicParsing -Headers @{ 'User-Agent' = $ua } `
            -ConnectionTimeoutSeconds $FaviconTimeoutSec -OperationTimeoutSeconds ($FaviconTimeoutSec * 2) `
            -MaximumRedirection 4 -ErrorAction Stop
        $bytes = $resp.Content
        if ($bytes -is [string]) { $bytes = [System.Text.Encoding]::UTF8.GetBytes($bytes) }
        if (-not $bytes -or $bytes.Length -lt 256) { return $false }
        [IO.File]::WriteAllBytes($cacheFile, [byte[]]$bytes)
        return $true
    }
    catch { return $false }
}

# Fold one source-supplied topic into the closed rubric set. Everything unrecognised becomes 'General'
# rather than surviving as its own rubric - a rubric used by one station is noise in the picker. A blank
# cell stays blank: STREAM-BANK 2.4 forbids the fallback from inventing a filter id for a row that stated
# no topic.
function Get-CanonicalTopic {
    param([string]$topic)
    if ([string]::IsNullOrWhiteSpace($topic)) { return '' }
    # Typographic apostrophes are folded to the straight one FIRST, so every pattern below can assume a
    # single spelling. They must be written as escapes: PowerShell treats U+2018/U+2019 as string
    # delimiters, so a literal one inside a quoted pattern silently ends the string.
    $curly = "[`u{2018}`u{2019}`u{0060}`u{00B4}]"
    $normalized = ($topic -replace $curly, "'").Trim().ToLowerInvariant() -replace '\s+', ' '
    if ($script:TopicRubricExact.ContainsKey($normalized)) { return $script:TopicRubricExact[$normalized] }
    foreach ($rule in $script:TopicRubricRules) {
        if ($normalized -match $rule.P) { return $rule.R }
    }
    return 'General'
}

# Grouping values are a producer contract: the Android filter matches these ids directly, so each source
# must converge before a candidate reaches a CSV write. Categories preserve an unknown value for review;
# topics intentionally keep their existing closed-set fallback of General; language and country fold to
# the closed sets of StreamPublisher.Facets.ps1 (STREAM-BANK 2.3, amendment O).
# Rubrics that make a row a camera. Assigning the category from the RUBRIC rather than from the
# collecting source is what lets one rule cover both new candidates and the rows already shipped:
# the published CSV has no 'source' column, so a source-keyed rule could never reach them (S1476).
$script:CameraTopics = @('Webcam', 'Traffic cams')

function Get-CanonicalCategory {
    param([string]$Category, [string]$Topic)
    # The camera test runs on the CANONICAL topic, not the raw one, so this does not depend on whether
    # the caller has already folded the topic - Normalize-CatalogFacetRows normalizes category first.
    if ($PSBoundParameters.ContainsKey('Topic') -and -not [string]::IsNullOrWhiteSpace($Topic)) {
        if ((Get-CanonicalTopic $Topic) -in $script:CameraTopics) { return 'Webcam' }
    }
    $normalized = ($Category ?? '').Trim().ToLowerInvariant() -replace '\s+', ' '
    switch ($normalized) {
        { $_ -in @('radio', 'radio (somafm)', 'somafm') } { return 'Radio' }
        { $_ -in @('live tv', 'tv', 'television') } { return 'Live TV' }
        { $_ -in @('open movies', 'movie', 'movies', 'on demand video', 'on-demand video') } {
            return 'On-demand video'
        }
        { $_ -in @('test', 'test stream', 'test streams') } { return 'Test streams' }
        { $_ -in @('webcam', 'webcams', 'cam', 'cams') } { return 'Webcam' }
        default { return $Category.Trim() }
    }
}

function Map-IptvTopic([string]$cat) {
    switch ($cat) {
        'news' { 'News' }
        'documentary' { 'Documentary' }
        'movies' { 'Movies & Series' }
        'music' { 'Pop' }
        'sports' { 'Sports' }
        'kids' { 'Kids' }
        'family' { 'Kids' }
        'animation' { 'Kids' }
        'science' { 'Documentary' }
        'general' { 'General' }
        'entertainment' { 'General' }
        default { Get-CanonicalTopic $cat }
    }
}

function Normalize-PruneStatuses([string[]]$Statuses) {
    @($Statuses |
        ForEach-Object { $_ -split ',' } |
        ForEach-Object { $_.Trim() } |
        Where-Object { $_ })
}

$script:ValidStreamAxes = @(
    'official', 'livetv', 'genres', 'geo', 'webcam',
    'iptvindex', 'iptvcam', 'tfl', 'webradiodb', 'radioparadise', 'akc', 'lautfm', 'xiph', 'language'
)

function Normalize-StreamAxes([string[]]$Axes) {
    $seen = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::OrdinalIgnoreCase)
    $result = [System.Collections.Generic.List[string]]::new()
    foreach ($entry in @($Axes)) {
        if ($null -eq $entry) { continue }
        foreach ($token in ($entry -split ',')) {
            $trimmed = $token.Trim().ToLowerInvariant()
            if (-not $trimmed) { continue }
            if ($seen.Add($trimmed)) { [void]$result.Add($trimmed) }
        }
    }
    if ($result.Count -eq 0) {
        throw ("No valid -Axis values provided. Allowed: {0}" -f ($script:ValidStreamAxes -join ', '))
    }
    $invalid = @($result | Where-Object { $script:ValidStreamAxes -notcontains $_ })
    if ($invalid.Count -gt 0) {
        throw ("Invalid -Axis value(s): {0}. Allowed: {1}" -f ($invalid -join ', '), ($script:ValidStreamAxes -join ', '))
    }
    return @($result)
}

# S2645: the name column is the only facet copied from the upstream directory untouched, and the four
# functions below are the repair rules the -NormalizeNames mode applies to it. They are pure - no IO, no
# network - so the mode that rewrites a shipped bank can be reasoned about from its tests alone.
#
# The rules NEVER drop a row. The bank's inclusion policy is every live channel, and the last mass
# removal cost 1 321 live stations along with the pins filed against them (S1830, S1832); a nameless row
# therefore has a name derived for it rather than being deleted.

# Two decoding passes cover the double-encoded names measured in the bank (`102 FM L&amp;#039;Originale`
# needs two), and the ceiling exists so a station whose real name contains the literal text of an entity
# cannot be rewritten indefinitely.
$script:CatalogNameDecodePasses = 3

# Anchored at the start only, and it requires a digit: `- 0 N - Blues on Radio` is a serialised encoder
# slot, while `- NEUERSCHEINUNGEN - Radio Charts` is a real station name that begins with a dash.
$script:CatalogNameMachinePrefix = '^\s*-\s*\d+\s*\p{L}?\s*-\s+'

# S2651: words whose accented letter arrived already destroyed, as the Unicode replacement character
# U+FFFD. Measured 2026-09-06: all 31 affected rows come from the Xiph YP directory, and its own bytes
# carry `EF BF BD` where the letter belongs, so no re-read of the source returns it - the only cure is
# knowing the word. The key is the broken word lower-cased, the value the word as the station writes it.
#
# Restore ONLY the letter that stands at the replacement character. `A<U+FFFD>UCAR` becomes `Açucar`,
# not `Açúcar`: the second accent was already missing upstream, and adding it would make this table a
# renamer of stations rather than a repair of one lost byte.
$script:CatalogNameAccentRepairs = @{
    "r$([char]0xFFFD)di$([char]0xFFFD)" = 'Rádió'      # Hungarian - Roxy, Danubius, Youventus
    "r$([char]0xFFFD)dio"              = 'Rádio'       # Portuguese
    "li$([char]0xFFFD)ge"              = 'Liège'
    "ni$([char]0xFFFD)vre"             = 'Nièvre'
    "m$([char]0xFFFD)ditation"         = 'Méditation'
    "t$([char]0xFFFD)moignage"         = 'Témoignage'
    "chr$([char]0xFFFD)tienne"         = 'Chrétienne'
    "pr$([char]0xFFFD)dication"        = 'Prédication'
    "$([char]0xFFFD)vangile"           = 'Évangile'
    "uni$([char]0xFFFD)n"              = 'Unión'
    "conexi$([char]0xFFFD)n"           = 'Conexión'
    "$([char]0xFFFD)xitos"             = 'Éxitos'
    "rumi$([char]0xFFFD)ahui"          = 'Rumiñahui'
    "tulc$([char]0xFFFD)n"             = 'Tulcán'
    "fayc$([char]0xFFFD)n"             = 'Faycán'
    "l$([char]0xFFFD)beck"             = 'Lübeck'
    "p$([char]0xFFFD)o"                = 'Pão'
    "a$([char]0xFFFD)ucar"             = 'Açucar'
    "avar$([char]0xFFFD)"              = 'Avaré'
}

# Restore the accented letters of one name through the table above, word by word. A word the table does
# not know is returned untouched, so the row keeps its replacement character and the publish gate refuses
# the bank instead of this function inventing a letter.
function Repair-CatalogAccents {
    param([string]$Name)
    $value = [string]$Name
    if ($value.IndexOf([char]0xFFFD) -lt 0) { return $value }
    # Split on the separators only, keeping them, so punctuation and spacing survive the rebuild. U+FFFD
    # counts as part of the word: it is a symbol, not a letter, so a plain letter-or-digit split would cut
    # `R<U+FFFD>di<U+FFFD>` into four pieces and no table key would ever match.
    $parts = [regex]::Split($value, "([^\p{L}\p{N}$([char]0xFFFD)]+)")
    for ($i = 0; $i -lt $parts.Count; $i++) {
        $word = $parts[$i]
        if ($word.IndexOf([char]0xFFFD) -lt 0) { continue }
        $key = $word.ToLowerInvariant()
        if (-not $script:CatalogNameAccentRepairs.ContainsKey($key)) { continue }
        $fixed = [string]$script:CatalogNameAccentRepairs[$key]
        # An all-caps source word keeps its case: `<U+FFFD>XITOS 89.7 FM` is written that way by the
        # station. A word with no cased letter besides the lost one cannot say, and takes the table value.
        $cased = @($word.ToCharArray() | Where-Object { [char]::IsLetter($_) -and $_ -ne [char]0xFFFD })
        if ($cased.Count -gt 0 -and -not ($cased | Where-Object { [char]::IsLower($_) })) {
            $fixed = $fixed.ToUpperInvariant()
        }
        $parts[$i] = $fixed
    }
    return ($parts -join '')
}

# Trailing separators only. Leading punctuation is deliberately absent: `.977 Country`,
# `#joint radio Blues Rock` and `_Funky Corner Radio (USA)` are the stations' own names, and trimming
# them would be this repair inventing a defect of its own.
$script:CatalogNameTrailingSeparators = ' -_|,;:'

# Names the encoder wrote because the broadcaster never set one, lower-cased with runs of whitespace
# already collapsed. Every entry is measured in the published bank, not guessed: the counts behind the
# top of this list are in the S2645 strategic spec section 5. Grows as new encoder defaults surface.
$script:CatalogNamePlaceholders = @(
    'online radio',
    'онлайн радио',
    'unspecified name',
    'default stream',
    'orban opticodec-pc encoder',
    'this is my server name',
    'my station name',
    'my radio',
    'mb studio',
    'mbstudio',
    'mbstudiocloud',
    'mb recaster',
    'radioboss stream',
    'radiocaster stream',
    'instreamer',
    'stream',
    'streaming',
    'no name',
    'noname',
    'unknown',
    'untitled',
    'new station',
    'server 1',
    'testserver 1',
    'test',
    'test stream',
    'radio',
    '(null)',
    'null'
)

# Drop a trailing parenthetical that only repeats the name (STREAM-BANK 2.5, item AO). Clients may drop an
# exact `Name (Name)` only, so the other spellings (`Dnipro TV (DniproTV)`) have to be folded here.
# Whitespace and case are ignored; punctuation is not, because `Canal (Canal+)` names another channel.
# A quality suffix is the one difference folded in, and the longer form wins so the marker survives.
function Remove-CatalogRedundantParenthetical {
    param([string]$Name)
    $value = [string]$Name
    while ($value -match '^(?<outer>[^\s].*?)\s*\((?<inner>[^()]+)\)$') {
        $outer = $Matches['outer']
        $inner = $Matches['inner'].Trim()
        $outerKey = ($outer -replace '\s+', '').ToLowerInvariant()
        $innerKey = ($inner -replace '\s+', '').ToLowerInvariant()
        if (-not $innerKey) { break }
        if ($innerKey -ceq $outerKey) { $value = $outer }
        elseif (@('sd', 'hd', 'fhd', 'uhd') -ccontains ($innerKey -replace ('^' + [regex]::Escape($outerKey)), '') -and
            $innerKey.StartsWith($outerKey, [StringComparison]::Ordinal)) { $value = $inner }
        elseif (@('sd', 'hd', 'fhd', 'uhd') -ccontains ($outerKey -replace ('^' + [regex]::Escape($innerKey)), '') -and
            $outerKey.StartsWith($innerKey, [StringComparison]::Ordinal)) { $value = $outer }
        else { break }
    }
    return $value
}

# The placeholder lookup key: folded, and unwrapped from one enclosing pair, because encoders write
# `(MBStudioCloud)` as often as `MBStudioCloud`.
function Get-CatalogPlaceholderKeys {
    param([string]$Name)
    $folded = (([string]$Name).Trim().ToLowerInvariant() -replace '\s+', ' ')
    $folded
    if ($folded -match '^\(\s*(?<inner>[^()]+?)\s*\)$') { $Matches['inner'] }
}

# Repair one catalog name. Returns the input unchanged when no rule applies.
function Repair-CatalogName {
    param([string]$Name)
    $value = [string]$Name
    if ([string]::IsNullOrWhiteSpace($value)) { return '' }
    for ($pass = 0; $pass -lt $script:CatalogNameDecodePasses; $pass++) {
        $decoded = [System.Net.WebUtility]::HtmlDecode($value)
        if ($decoded -ceq $value) { break }
        $value = $decoded
    }
    $value = Repair-CatalogAccents -Name $value
    $value = $value -replace $script:CatalogNameMachinePrefix, ''
    $value = ($value -replace '\s+', ' ').Trim()
    $value = $value.TrimEnd($script:CatalogNameTrailingSeparators.ToCharArray()).Trim()
    return Remove-CatalogRedundantParenthetical -Name $value
}

# The token an uninformative name is rebuilt from: the host, plus the port when the row carries a
# non-default one.
#
# The port is in here because of a measurement, not for completeness. Shared streaming hosts give every
# tenant the same hostname and a port of its own, so a host-only token leaves the wall standing: over the
# 1 622 uninformative rows of the 2026-09-06 bank, a bare host still left 1 099 rows sharing a name
# (67 of them reading `Online Radio (hoth.alonhosting.com)`), while host-and-port left 83. Appending the
# mount path as well reaches 0, and is deliberately not done - it puts `/stream` in front of the user in
# every one of those names to settle 83 rows out of 19 149.
function Get-CatalogNameFromUrl {
    param([string]$Url)
    $trimmed = ([string]$Url).Trim()
    if ($trimmed -notmatch '^(?<scheme>[A-Za-z][A-Za-z0-9+.\-]*)://(?<authority>[^/?#]*)') {
        return ''
    }
    $scheme = $Matches['scheme'].ToLowerInvariant()
    $authority = $Matches['authority']
    $at = $authority.LastIndexOf('@')
    if ($at -ge 0) { $authority = $authority.Substring($at + 1) }
    if (-not $authority) { return '' }

    $hostPart = $authority
    $port = ''
    $colon = $authority.LastIndexOf(':')
    if ($colon -ge 0 -and $authority.Substring($colon + 1) -match '^\d+$') {
        $hostPart = $authority.Substring(0, $colon)
        $port = $authority.Substring($colon + 1)
    }
    if (-not $hostPart) { return '' }

    $defaultPort = switch ($scheme) {
        'http' { '80' }
        'https' { '443' }
        'rtsp' { '554' }
        default { '' }
    }
    $suffix = if ($port -and $port -ne $defaultPort) { ':' + $port } else { '' }
    return $hostPart.ToLowerInvariant() + $suffix
}

# The subset of the placeholders that is REPLACED by the token rather than keeping its words in front of
# it. The test is what the existing name is about: a value that names the encoder software, the server, or
# simply asserts there is no name tells the user nothing a host already tells them better, so carrying it
# through only lengthens the result - `Orban Opticodec-PC Encoder (stream.valenzuelasistemas.net.ar:8000)`
# is 66 characters that say less than its last 37.
#
# What stays OUT of this list, and is therefore kept and suffixed: the values that describe the MEDIUM -
# `Online Radio`, `Radio`, `stream`. In a bank holding radio, live TV and webcams side by side, "this one
# is a radio" is a real signal, and it is the broadcaster's own word for the channel.
$script:CatalogNameNullTokens = @(
    '(null)',
    'null',
    'no name',
    'noname',
    'unknown',
    'untitled',
    'unspecified name',
    'new station',
    'my station name',
    'my radio',
    'this is my server name',
    'server 1',
    'testserver 1',
    'test',
    'test stream',
    'default stream',
    'orban opticodec-pc encoder',
    'mb studio',
    'mbstudio',
    'mbstudiocloud',
    'mb recaster',
    'radioboss stream',
    'radiocaster stream',
    'instreamer'
)

# True when the name tells the user nothing: no letter and no digit at all, or a known encoder default.
function Test-CatalogNameUninformative {
    param([string]$Name)
    $value = ([string]$Name).Trim()
    if (-not $value) { return $true }
    if ($value -notmatch '[\p{L}\p{N}]') { return $true }
    return @(Get-CatalogPlaceholderKeys $value | Where-Object { $script:CatalogNamePlaceholders -contains $_ }).Count -gt 0
}

# True when nothing in the name is worth carrying into the repaired one.
function Test-CatalogNameDiscardable {
    param([string]$Name)
    $value = ([string]$Name).Trim()
    if (-not $value) { return $true }
    if ($value -notmatch '[\p{L}\p{N}]') { return $true }
    return @(Get-CatalogPlaceholderKeys $value | Where-Object { $script:CatalogNameNullTokens -contains $_ }).Count -gt 0
}

# Name the repair that fired, so the move report reads rule by rule. A restored accent gets its own label
# rather than joining the general `repair` count: it rewrites a letter the user reads, which is a class the
# owner reviews on its own (S2651).
function Get-CatalogNameRepairRule {
    param([string]$Original, [string]$Repaired)
    if ($Repaired -ceq ([string]$Original)) { return '' }
    if (([string]$Original).IndexOf([char]0xFFFD) -ge 0 -and $Repaired.IndexOf([char]0xFFFD) -lt 0) {
        return 'repair-accent'
    }
    return 'repair'
}

# Resolve the final name for one catalog row: repair it, then rebuild it from the row's host when the
# result still says nothing. Returns the name and the rule that produced it ('' when nothing fired), so
# the caller's move report can be read rule by rule instead of row by row.
function Resolve-CatalogName {
    param([string]$Name, [string]$Url)
    $repaired = Repair-CatalogName -Name $Name
    if (-not (Test-CatalogNameUninformative -Name $repaired)) {
        $rule = Get-CatalogNameRepairRule -Original $Name -Repaired $repaired
        return [pscustomobject]@{ Name = $repaired; Rule = $rule }
    }
    $token = Get-CatalogNameFromUrl -Url $Url
    # No host to build from: leave the row exactly as it arrived. The publish gate then refuses the bank
    # and names the row, which is the honest outcome - inventing a name here would hide the real defect.
    if (-not $token) {
        $rule = Get-CatalogNameRepairRule -Original $Name -Repaired $repaired
        return [pscustomobject]@{ Name = $repaired; Rule = $rule }
    }
    if (Test-CatalogNameDiscardable -Name $repaired) {
        return [pscustomobject]@{ Name = $token; Rule = 'derive-replace' }
    }
    return [pscustomobject]@{ Name = ('{0} ({1})' -f $repaired, $token); Rule = 'derive-suffix' }
}
