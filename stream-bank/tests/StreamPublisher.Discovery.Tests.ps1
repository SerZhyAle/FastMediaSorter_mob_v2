. (Join-Path $PSScriptRoot 'TestSettings.ps1')
<#
.SYNOPSIS
    Pester suite for StreamPublisher.Discovery: the whole-index pass, run offline against planted index rows.

.NOTES
    Exit codes:
      none of its own - Invoke-Pester reports the result to the caller.
#>
$ua = 'FastMediaSorter-test/1.0'
$PerQuery = 20
. (Join-Path $PSScriptRoot '..\modules\StreamPublisher.Common.ps1')
. (Join-Path $PSScriptRoot '..\modules\StreamPublisher.Facets.ps1')
. (Join-Path $PSScriptRoot '..\modules\StreamPublisher.Discovery.ps1')

# No network: the index the module would download is planted here.
function Get-IptvLanguageMap { return @{ 'TestOne.fr' = 'fra' } }

function New-IndexStream([string]$channel, [string]$url, [string]$quality = '720p', [string]$referrer = '') {
    [pscustomobject]@{ channel = $channel; url = $url; quality = $quality; title = $channel; referrer = $referrer; user_agent = $null }
}

function New-IndexChannel([string]$id, [string]$closed = '', [bool]$adult = $false) {
    [pscustomobject]@{ is_nsfw = $adult; id = $id; name = "Name of $id"; country = 'FR'; categories = @('news'); closed = $closed; website = 'https://example.test/' }
}

function New-ProbedRow([string]$key, [string]$url, [int]$score, [string]$status = 'alive') {
    [pscustomobject]@{
        channel_key = $key; url = $url; score = $score; liveness_status = $status; dup = ''
        https = ([string]$url.StartsWith('https')).ToLowerInvariant()
    }
}

Describe 'StreamPublisher.Discovery whole index' {
    $script:IptvChannels = @{
        'TestOne.fr' = (New-IndexChannel 'TestOne.fr')
        'Alpha.fr'   = (New-IndexChannel 'Alpha.fr')
        'Gone.fr'    = (New-IndexChannel 'Gone.fr' '2020-01-01')
    }
    $script:IptvStreams = @(
        (New-IndexStream 'Alpha.fr' 'https://a.example.test/live.m3u8'),
        (New-IndexStream 'Gone.fr' 'https://g.example.test/live.m3u8'),
        (New-IndexStream 'TestOne.fr' 'http://one.example.test/live.m3u8' '1080p'),
        (New-IndexStream 'TestOne.fr' 'https://two.example.test/live.m3u8'),
        (New-IndexStream 'TestOne.fr' 'https://three.example.test/live.m3u8' '720p' 'https://needs.example.test/'),
        (New-IndexStream 'Unlisted.fr' 'https://u.example.test/live.m3u8')
    )

    It 'emits every address of a channel and drops the ones the app cannot open' {
        $rows = @(Get-IptvIndexCandidates -axis 'iptvindex')
        (@($rows.url) -join ' ') | Should Be 'https://a.example.test/live.m3u8 http://one.example.test/live.m3u8 https://two.example.test/live.m3u8'
        $rows[1].channel_key | Should Be 'testone.fr'
        $rows[1].score | Should Be 1080
        $rows[1].language | Should Be 'french'
    }

    It 'narrows the run by channel id' {
        @(Get-IptvIndexCandidates -axis 'iptvindex' -idPattern '^[t-z]').Count | Should Be 2
    }

    It 'labels an adult channel by the index flag, not by its category' {
        $saved = $script:IptvChannels['Alpha.fr']
        $script:IptvChannels['Alpha.fr'] = New-IndexChannel 'Alpha.fr' '' $true
        $rows = @(Get-IptvIndexCandidates -axis 'iptvindex')
        $script:IptvChannels['Alpha.fr'] = $saved
        $rows[0].topic | Should Be 'Adult'
        $rows[1].topic | Should Be 'News'
    }

    It 'has no row cap, so the end of the alphabet is never cut off' {
        $saved = $script:IptvStreams
        $many = 1..($PerQuery * 50 + 1) | ForEach-Object { New-IndexStream 'Alpha.fr' "https://a.example.test/$_.m3u8" }
        $script:IptvStreams = @($many) + (New-IndexStream 'TestOne.fr' 'https://last.example.test/live.m3u8')
        $rows = @(Get-IptvIndexCandidates -axis 'iptvindex')
        $script:IptvStreams = $saved
        $rows.Count | Should Be ($PerQuery * 50 + 2)
        $rows[-1].channel_key | Should Be 'testone.fr'
    }

    It 'finds a channel the catalog already carries through another address' {
        $known = [System.Collections.Generic.HashSet[string]]::new()
        [void]$known.Add('https://two.example.test/live.m3u8')
        $covered = Get-CoveredIndexChannels -Candidates (Get-IptvIndexCandidates -axis 'iptvindex') -KnownUrls $known
        $covered.Count | Should Be 1
        $covered.Contains('testone.fr') | Should Be $true
    }

    It 'finds a channel whose listed address has since left the index' {
        $row = [pscustomobject]@{ notes = 'iptv-org webcam; channel=TestOne.fr; categories=outdoor' }
        $covered = Get-CoveredIndexChannels -Candidates @() -KnownRows @($row) `
            -KnownUrls ([System.Collections.Generic.HashSet[string]]::new())
        $covered.Contains('testone.fr') | Should Be $true
    }

    It 'returns an empty set rather than null when nothing is covered' {
        $covered = Get-CoveredIndexChannels -Candidates @() -KnownUrls ([System.Collections.Generic.HashSet[string]]::new())
        $covered.Contains('anything') | Should Be $false
    }

    It 'keeps one playing address per channel and leaves other axes alone' {
        $rows = @(
            (New-ProbedRow 'one' 'https://dead.example.test/' 2160 'dead'),
            (New-ProbedRow 'one' 'http://hd.example.test/' 1080),
            (New-ProbedRow 'one' 'https://hd.example.test/' 1080),
            (New-ProbedRow 'one' 'https://sd.example.test/' 480),
            (New-ProbedRow '' 'https://radio.example.test/1' 0),
            (New-ProbedRow '' 'https://radio.example.test/2' 0)
        )
        Select-BestIndexFeeds -Rows $rows
        $kept = @($rows | Where-Object { $_.liveness_status -eq 'alive' -and $_.dup -eq '' } | Select-Object -ExpandProperty url)
        ($kept -join ' ') | Should Be 'https://hd.example.test/ https://radio.example.test/1 https://radio.example.test/2'
    }
}
