$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { function Read-FmsFileDoLines { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllLines($Path,$Encoding) } else { [IO.File]::ReadAllLines($Path) } } }

$modulePath = Join-Path $PSScriptRoot '..\streams\modules\StreamPublisher.Common.ps1'
$Schema = @(
    'category', 'topic', 'name', 'url', 'media_kind', 'protocol', 'format', 'bitrate',
    'is_live', 'https', 'language', 'country', 'homepage', 'source_kind',
    'license_note', 'notes', 'confidence', 'favicon_index', 'access'
)
$ua = 'FastMediaSorter-test/1.0'
. $modulePath
. (Join-Path $PSScriptRoot '..\streams\modules\StreamPublisher.Facets.ps1')

Describe 'StreamPublisher.Common' {
    It 'preserves the published CSV schema order' {
        $Schema.Count | Should Be 19
        $Schema[0] | Should Be 'category'
        $Schema[17] | Should Be 'favicon_index'
        $Schema[18] | Should Be 'access'
    }

    It 'classifies URL formats without network access' {
        (Get-FormatFromUrl 'https://example.test/live.m3u8?token=1') | Should Be 'm3u8'
        (Get-FormatFromUrl 'https://example.test/live.mpd') | Should Be 'mpd'
        (Get-FormatFromUrl 'rtsp://example.test/live') | Should Be 'rtsp'
        (Get-FormatFromUrl 'https://example.test/live') | Should Be ''
    }

    It 'maps URL formats to the existing protocol contract' {
        (Get-ProtocolFromUrl 'rtsp://example.test/live' '') | Should Be 'RTSP'
        (Get-ProtocolFromUrl 'https://example.test/live.m3u8' 'm3u8') | Should Be 'HLS'
        (Get-ProtocolFromUrl 'https://example.test/live.mpd' 'mpd') | Should Be 'DASH'
        (Get-ProtocolFromUrl 'https://example.test/live' '') | Should Be 'ICECAST'
    }

    It 'folds unknown topics into the closed rubric set and keeps a blank topic blank' {
        (Get-CanonicalTopic 'Adult Contemporary') | Should Be 'Pop'
        # STREAM-BANK 2.4: the fallback never invents a filter id for a row that stated no topic.
        (Get-CanonicalTopic '') | Should Be ''
        (Get-CanonicalTopic 'test') | Should Be 'Test'
        (Map-IptvTopic 'sports') | Should Be 'Sports'
        (Map-IptvTopic 'unknown-category') | Should Be 'General'
    }

    It 'holds every topic fold vector shared with the phone and the watch' {
        $vectors = Join-Path $PSScriptRoot '..\..\app_v2\src\test\resources\stream-bank\topic-fold-v1.tsv'
        $failures = @()
        $count = 0
        # The raw column is untrimmed: a whitespace-only raw value is a vector, not a blank line.
        foreach ($line in @(Read-FmsFileDoLines ($vectors) ([System.Text.Encoding]::UTF8))) {
            if ($line.Length -eq 0 -or $line.StartsWith('#')) { continue }
            $parts = $line.Split("`t")
            $in = $parts[0]; $want = if ($parts.Count -gt 1) { $parts[1] } else { '' }
            $got = Get-CanonicalTopic $in
            $count++
            if ($got -cne $want) { $failures += "'$in' => '$got' (want '$want')" }
        }
        $count | Should BeGreaterThan 64
        ($failures -join '; ') | Should Be ''
    }

    It 'normalizes each grouping facet; only category keeps an unknown value for review' {
        (Get-CanonicalCategory 'Radio (SomaFM)') | Should Be 'Radio'
        (Get-CanonicalCategory 'Open movies') | Should Be 'On-demand video'
        (Get-CanonicalTopic 'Adult Contemporary') | Should Be 'Pop'
        (Get-CanonicalLanguages 'American English, Gernan') | Should Be 'english,german'
        (Get-CanonicalLanguages 'english german') | Should Be 'english,german'
        (Get-CanonicalCountry 'Germany') | Should Be 'DE'
        (Get-CanonicalCountry 'USA') | Should Be 'US'
        (Get-CanonicalCategory '') | Should Be ''
        (Get-CanonicalLanguages '') | Should Be ''
        (Get-CanonicalCountry '') | Should Be ''
        (Get-CanonicalCategory 'Future provider class') | Should Be 'Future provider class'
        # STREAM-BANK 2.3 (amendment O): a language cell with nothing recognized reads english, and a country
        # that is not an assigned code is blank - neither passes through as text any more.
        (Get-CanonicalLanguages 'future language') | Should Be 'english'
        (Get-CanonicalCountry 'Future country') | Should Be ''
    }

    It 'holds every golden vector shared with the phone and the watch' {
        $golden = Join-Path $PSScriptRoot '..\..\app_v2\src\test\resources\streams\facet-golden.tsv'
        $failures = @()
        $count = 0
        foreach ($line in @(Read-FmsFileDoLines ($golden) ([System.Text.Encoding]::UTF8))) {
            if ($line.StartsWith('#') -or -not $line.Trim()) { continue }
            $parts = $line.Split("`t")
            $kind = $parts[0]; $in = $parts[1]; $want = $parts[2]
            $got = if ($kind -eq 'language') { Get-CanonicalLanguages $in } else { Get-CanonicalCountry $in }
            $count++
            if ($got -cne $want) { $failures += "$kind '$in' => '$got' (want '$want')" }
        }
        $count | Should BeGreaterThan 50
        ($failures -join '; ') | Should Be ''
    }

    It 'produces only vocabulary languages and assigned country codes for the golden inputs' {
        $tables = Get-FacetLanguageTables
        $countries = Get-FacetCountryTables
        foreach ($name in (Get-CanonicalLanguages 'english french german russian slovak spain') -split ',') {
            $tables.Canonical.Contains($name) | Should Be $true
        }
        $countries.Assigned.Contains((Get-CanonicalCountry 'Wales')) | Should Be $true
        $countries.Assigned.Contains('AQ') | Should Be $true
    }

    It 'folds a three-letter language code to the language it names, and a collective code to nothing' {
        # STREAM-BANK 2.5 item P.3: bibliographic and terminological forms alike, the canonical entry is the name.
        (Get-CanonicalLanguages 'rus') | Should Be 'russian'
        (Get-CanonicalLanguages 'ger, deu') | Should Be 'german'
        (Get-CanonicalLanguages 'haw') | Should Be 'hawaiian'
        (Get-CanonicalLanguages 'mul') | Should Be 'english'
        (Get-CanonicalLanguages 'mul, deu') | Should Be 'german'
        $tables = Get-FacetLanguageTables
        $tables.Codes3.Count | Should BeGreaterThan 200
        foreach ($code in $tables.Codes3.Keys) {
            $code -cmatch '^[a-z]{3}$' | Should Be $true
            $tables.Canonical.Contains($tables.Codes3[$code]) | Should Be $true
        }
    }

    It 'assigns the Webcam category from the rubric, not from the collecting source' {
        # The published CSV carries no source column, so the rubric is the only signal that reaches the
        # rows already shipped - these are the exact shapes the webcam collectors and TfL emit (S1476).
        (Get-CanonicalCategory -Category 'Live TV' -Topic 'Webcam') | Should Be 'Webcam'
        (Get-CanonicalCategory -Category 'Live TV' -Topic 'Traffic cams') | Should Be 'Webcam'
        # The rubric is canonicalized first, so a raw source topic lands in the camera set too.
        (Get-CanonicalCategory -Category 'Live TV' -Topic 'outdoor') | Should Be 'Webcam'
        # A non-camera rubric leaves the category alone.
        (Get-CanonicalCategory -Category 'Live TV' -Topic 'News') | Should Be 'Live TV'
        (Get-CanonicalCategory -Category 'Radio' -Topic 'Jazz & Blues') | Should Be 'Radio'
        # Omitting the topic keeps the pre-S1476 behaviour for every caller that has none.
        (Get-CanonicalCategory 'Radio (SomaFM)') | Should Be 'Radio'
        (Get-CanonicalCategory -Category 'Live TV' -Topic '') | Should Be 'Live TV'
        # A source that already names the category converges on the same spelling.
        (Get-CanonicalCategory 'webcams') | Should Be 'Webcam'
    }

    It 'normalizes comma-separated prune statuses' {
        $statuses = @(Normalize-PruneStatuses @('dead, unknown', 'geo', ''))
        $statuses.Count | Should Be 3
        $statuses[0] | Should Be 'dead'
        $statuses[1] | Should Be 'unknown'
        $statuses[2] | Should Be 'geo'
    }

    It 'normalizes and validates comma-separated stream axes' {
        (@(Normalize-StreamAxes @('genres,geo')) -join ',') | Should Be 'genres,geo'
        (@(Normalize-StreamAxes @('genres, geo', 'livetv', 'GEO', '')) -join ',') | Should Be 'genres,geo,livetv'

        $badThrew = $false
        try { Normalize-StreamAxes @('genres,unknown-axis') | Out-Null } catch { $badThrew = $true }
        $badThrew | Should Be $true

        $emptyThrew = $false
        try { Normalize-StreamAxes @(' , ') | Out-Null } catch { $emptyThrew = $true }
        $emptyThrew | Should Be $true
    }

    It 'decodes HTML entities in a catalog name, including the double-encoded form' {
        (Repair-CatalogName 'Rust &amp; Roses Country') | Should Be 'Rust & Roses Country'
        (Repair-CatalogName '102 FM L&amp;#039;Originale') | Should Be "102 FM L'Originale"
        (Repair-CatalogName '&Rho;&Alpha;&Delta;&Iota;&Omicron; &Alpha;&Rho;&Gamma;&Omega;') |
            Should Be ([char]0x03A1 + [char]0x0391 + [char]0x0394 + [char]0x0399 + [char]0x039F + ' ' +
                       [char]0x0391 + [char]0x03A1 + [char]0x0393 + [char]0x03A9)
    }

    It 'strips the serialised encoder-slot prefix but keeps a real leading dash' {
        (Repair-CatalogName '- 0 N - Blues on Radio') | Should Be 'Blues on Radio'
        (Repair-CatalogName '- 0 N - Deutsch Rap on Radio') | Should Be 'Deutsch Rap on Radio'
        (Repair-CatalogName '- NEUERSCHEINUNGEN - Radio Charts') | Should Be '- NEUERSCHEINUNGEN - Radio Charts'
    }

    It 'leaves leading punctuation that belongs to the station name' {
        (Repair-CatalogName '.977 Country') | Should Be '.977 Country'
        (Repair-CatalogName '#joint radio Blues Rock') | Should Be '#joint radio Blues Rock'
        (Repair-CatalogName '_Funky Corner Radio (USA)') | Should Be '_Funky Corner Radio (USA)'
    }

    It 'collapses whitespace and trims trailing separators' {
        (Repair-CatalogName "  Jazz   Lounge  Radio  -  ") | Should Be 'Jazz Lounge Radio'
        (Repair-CatalogName 'Radio F.M.') | Should Be 'Radio F.M.'
        (Repair-CatalogName '') | Should Be ''
    }

    It 'recognises a name that tells the user nothing' {
        (Test-CatalogNameUninformative '(null)') | Should Be $true
        (Test-CatalogNameUninformative '-') | Should Be $true
        (Test-CatalogNameUninformative '   ') | Should Be $true
        (Test-CatalogNameUninformative 'Online Radio') | Should Be $true
        (Test-CatalogNameUninformative 'ONLINE  RADIO') | Should Be $true
        (Test-CatalogNameUninformative 'no name') | Should Be $true
        (Test-CatalogNameUninformative 'Orban Opticodec-PC Encoder') | Should Be $true
    }

    It 'keeps a real station name informative' {
        (Test-CatalogNameUninformative 'Blues on Radio') | Should Be $false
        (Test-CatalogNameUninformative '.977 Country') | Should Be $false
        (Test-CatalogNameUninformative 'Radio Paradise') | Should Be $false
    }

    It 'discards a name that only names the software or the server' {
        (Test-CatalogNameDiscardable 'Orban Opticodec-PC Encoder') | Should Be $true
        (Test-CatalogNameDiscardable 'MB STUDIO') | Should Be $true
        (Test-CatalogNameDiscardable 'RadioBOSS Stream') | Should Be $true
        (Test-CatalogNameDiscardable 'This is my server name') | Should Be $true
        (Test-CatalogNameDiscardable 'Unspecified name') | Should Be $true
        (Test-CatalogNameDiscardable '(null)') | Should Be $true
    }

    It 'keeps a name that describes the medium, because the bank mixes radio, TV and webcams' {
        (Test-CatalogNameDiscardable 'Online Radio') | Should Be $false
        (Test-CatalogNameDiscardable 'Radio') | Should Be $false
        (Test-CatalogNameDiscardable 'stream') | Should Be $false
        (Test-CatalogNameDiscardable 'Blues on Radio') | Should Be $false
    }

    It 'shapes the final name by what the old one was about' {
        (Resolve-CatalogName -Name 'Online Radio' -Url 'http://a.test:8000/s').Name |
            Should BeExactly 'Online Radio (a.test:8000)'
        (Resolve-CatalogName -Name 'Orban Opticodec-PC Encoder' -Url 'http://a.test:8000/s').Name |
            Should BeExactly 'a.test:8000'
        (Resolve-CatalogName -Name '(null)' -Url 'http://a.test:8000/s').Name |
            Should BeExactly 'a.test:8000'
        (Resolve-CatalogName -Name 'Radio Paradise' -Url 'http://a.test:8000/s').Name |
            Should BeExactly 'Radio Paradise'
        (Resolve-CatalogName -Name 'Rust &amp; Roses' -Url 'http://a.test:8000/s').Rule |
            Should BeExactly 'repair'
    }

    It 'drops a parenthetical that only repeats the name' {
        (Repair-CatalogName '24 Kanal (24 Kanal)') | Should BeExactly '24 Kanal'
        (Repair-CatalogName 'Dnipro TV (DniproTV)') | Should BeExactly 'Dnipro TV'
        (Repair-CatalogName '1+1 International (1+1 International HD)') | Should BeExactly '1+1 International HD'
        (Repair-CatalogName 'Canal HD (Canal)') | Should BeExactly 'Canal HD'
        (Repair-CatalogName 'Euronews (FR)') | Should BeExactly 'Euronews (FR)'
        (Repair-CatalogName 'Canal (Canal+)') | Should BeExactly 'Canal (Canal+)'
        (Repair-CatalogName '(((EBM Radio))) strange music') | Should BeExactly '(((EBM Radio))) strange music'
    }

    It 'reads a bracketed encoder default as the default' {
        (Resolve-CatalogName -Name '(MBStudioCloud)' -Url 'http://a.test:8000/s').Name |
            Should BeExactly 'a.test:8000'
        (Resolve-CatalogName -Name '( RVV Team )' -Url 'http://a.test:8000/s').Name |
            Should BeExactly '( RVV Team )'
    }

    It 'restores an accented letter the upstream directory destroyed' {
        $fffd = [char]0xFFFD
        (Repair-CatalogName "Roxy R${fffd}di${fffd}") | Should BeExactly 'Roxy Rádió'
        (Repair-CatalogName "Radio L${fffd}beck") | Should BeExactly 'Radio Lübeck'
        (Repair-CatalogName "RCF Li${fffd}ge") | Should BeExactly 'RCF Liège'
        (Repair-CatalogName "R${fffd}dio Paulista FM - 99.5 FM - Avar${fffd} / SP") |
            Should BeExactly 'Rádio Paulista FM - 99.5 FM - Avaré / SP'
    }

    It 'keeps the case the station wrote, and only the lost letter' {
        $fffd = [char]0xFFFD
        (Repair-CatalogName "${fffd}XITOS 89.7 FM") | Should BeExactly 'ÉXITOS 89.7 FM'
        (Repair-CatalogName "ECOS DE RUMI${fffd}AHUI 88 9 FM") | Should BeExactly 'ECOS DE RUMIÑAHUI 88 9 FM'
        # The second accent was already missing upstream; restoring it too would rename the station.
        (Repair-CatalogName "FM P${fffd}O DE A${fffd}UCAR") | Should BeExactly 'FM PÃO DE AÇUCAR'
    }

    It 'leaves a broken word the table does not know, so the publish gate refuses the bank' {
        $fffd = [char]0xFFFD
        (Repair-CatalogName "Radio Zzz${fffd}qqq") | Should BeExactly "Radio Zzz${fffd}qqq"
        (Repair-CatalogName 'Radio Paradise') | Should BeExactly 'Radio Paradise'
    }

    It 'reports a restored accent under its own rule' {
        $fffd = [char]0xFFFD
        (Resolve-CatalogName -Name "RCF Ni${fffd}vre" -Url 'http://a.test:8000/s').Rule |
            Should BeExactly 'repair-accent'
        (Resolve-CatalogName -Name "RCF Ni${fffd}vre" -Url 'http://a.test:8000/s').Name |
            Should BeExactly 'RCF Nièvre'
        (Resolve-CatalogName -Name "Radio Zzz${fffd}qqq" -Url 'http://a.test:8000/s').Rule |
            Should BeExactly ''
    }

    It 'leaves a nameless row alone when its url yields no token, so the publish gate can name it' {
        $r = Resolve-CatalogName -Name '(null)' -Url 'not a url'
        $r.Name | Should BeExactly '(null)'
        $r.Rule | Should BeExactly ''
    }

    It 'derives the distinguishing host token from a catalog url' {
        # The port stays: on a shared streaming host it is the only thing that tells two tenants apart.
        (Get-CatalogNameFromUrl 'http://quincy.torontocast.com:2150/stream') | Should BeExactly 'quincy.torontocast.com:2150'
        # BeExactly: Pester 3's Be is case-insensitive and would pass on a token that was never lowered.
        (Get-CatalogNameFromUrl 'https://Example.Test/live.m3u8') | Should BeExactly 'example.test'
        (Get-CatalogNameFromUrl 'not a url') | Should BeExactly ''
    }

    It 'drops a default port from the token but keeps every other one' {
        (Get-CatalogNameFromUrl 'http://example.test:80/live') | Should BeExactly 'example.test'
        (Get-CatalogNameFromUrl 'https://example.test:443/live') | Should BeExactly 'example.test'
        (Get-CatalogNameFromUrl 'rtsp://example.test:554/live') | Should BeExactly 'example.test'
        (Get-CatalogNameFromUrl 'http://example.test:8000/live') | Should BeExactly 'example.test:8000'
    }

    It 'tells two tenants of one shared streaming host apart' {
        $a = Get-CatalogNameFromUrl 'http://hoth.alonhosting.com:3410/stream'
        $b = Get-CatalogNameFromUrl 'http://hoth.alonhosting.com:3910/stream'
        $a | Should BeExactly 'hoth.alonhosting.com:3410'
        $a | Should Not BeExactly $b
    }
}
