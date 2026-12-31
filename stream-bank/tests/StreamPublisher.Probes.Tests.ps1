. (Join-Path $PSScriptRoot 'TestSettings.ps1')
$modulePath = Join-Path $PSScriptRoot '..\modules\StreamPublisher.Probes.ps1'
$ua = 'FastMediaSorter-test/1.0'
$Throttle = 4
$LivenessTimeoutSec = 1
$SignalTimeoutSec = 1
$SignalBytes = 4096
$SignalMinBytes = 512
$SkipCaptureFirst = $true
$PreviewFrameDir = $TestDrive
$PreviewCaptureTimeoutSec = 1


. $modulePath

Describe 'HLS deep signal verdicts' {
    $root = 'https://example.test/live/index.m3u8'
    $playlist = "#EXTM3U`n#EXTINF:5,`npart.ts"
    $master = "#EXTM3U`n#EXT-X-STREAM-INF:BANDWIDTH=128000`nlow/media.m3u8"
    $fetch = {
        param($address, $cap, $asText)
        $requests.Add($address)
        if (-not $responses.ContainsKey($address)) { throw "Unexpected request: $address" }
        $responses[$address]
    }

    It 'classifies segment HTTP <code> with <size> bytes as <expected>' -TestCases @(
        @{ code = 500; size = 0; expected = 'unknown' }
        @{ code = 502; size = 0; expected = 'unknown' }
        @{ code = 503; size = 0; expected = 'unknown' }
        @{ code = 429; size = 0; expected = 'unknown' }
        @{ code = 408; size = 0; expected = 'unknown' }
        @{ code = 0;   size = 0; expected = 'unknown' }
        @{ code = 200; size = 0; expected = 'unknown' }
        @{ code = 404; size = 0; expected = 'dead' }
        @{ code = 410; size = 0; expected = 'dead' }
        @{ code = 403; size = 0; expected = 'geo' }
        @{ code = 451; size = 0; expected = 'geo' }
        @{ code = 200; size = 1; expected = 'alive' }
        @{ code = 206; size = 512; expected = 'alive' }
    ) {
        param($code, $size, $expected)
        $requests = [System.Collections.Generic.List[string]]::new()
        $responses = @{
            $root = @{ Code = 200; Text = $playlist }
            'https://example.test/live/part.ts' = @{ Code = $code; Bytes = $size }
        }
        $result = Invoke-HlsSignalProbe $root $fetch 4096 512
        $result.Status | Should Be $expected
        $result.Bytes | Should Be $size
    }

    It 'stops after a failed or empty variant (HTTP <code>)' -TestCases @(
        @{ code = 503 }, @{ code = 429 }, @{ code = 404 }, @{ code = 200 }
    ) {
        param($code)
        $requests = [System.Collections.Generic.List[string]]::new()
        $responses = @{
            $root = @{ Code = 200; Text = $master }
            'https://example.test/live/low/media.m3u8' = @{ Code = $code; Text = '' }
        }
        $result = Invoke-HlsSignalProbe $root $fetch 4096 512
        $result.Status | Should Be 'unknown'
        $result.Note | Should Match "variant.*$code"
        $requests.Count | Should Be 2
    }

    It 'resolves a segment relative to its variant' {
        $requests = [System.Collections.Generic.List[string]]::new()
        $responses = @{
            $root = @{ Code = 200; Text = $master }
            'https://example.test/live/low/media.m3u8' = @{ Code = 200; Text = $playlist }
            'https://example.test/live/low/part.ts' = @{ Code = 200; Bytes = 1024 }
        }
        (Invoke-HlsSignalProbe $root $fetch 4096 512).Status | Should Be 'alive'
        $requests.Count | Should Be 3
    }

    It 'keeps incomplete playlists unknown' {
        foreach ($body in @('', '#EXTM3U', "#EXTM3U`n#EXT-X-STREAM-INF:BANDWIDTH=128000")) {
            $requests = [System.Collections.Generic.List[string]]::new()
            $responses = @{ $root = @{ Code = 200; Text = $body } }
            (Invoke-HlsSignalProbe $root $fetch 4096 512).Status | Should Be 'unknown'
            $requests.Count | Should Be 1
        }
    }
}

Describe 'StreamPublisher.Probes' {
    It 'refuses unknown statuses for pruning' {
        $threw = $false
        try { Assert-PrunableStatuses -Statuses @('dead', 'unknown') } catch { $threw = $true }
        $threw | Should Be $true
        { Assert-PrunableStatuses -Statuses @('dead', 'geo') } | Should Not Throw
    }

    It 'uses registrable domain keys and host fallback' {
        (Get-ProviderKey -Url 'https://a.example.test/live') | Should Be 'example.test'
        (Get-ProviderKey -Url 'https://127.0.0.1/live') | Should Be '127.0.0.1'
        (Get-ProviderKey -Url 'not a url') | Should Be '<unparsable>'
    }

    It 'interleaves rows by provider without changing row identity' {
        $rows = @(
            [pscustomobject]@{ url = 'https://a.example.test/1'; name = 'one' },
            [pscustomobject]@{ url = 'https://a.example.test/2'; name = 'two' },
            [pscustomobject]@{ url = 'https://b.other.test/1'; name = 'three' },
            [pscustomobject]@{ url = 'https://c.third.test/1'; name = 'four' }
        )
        $ordered = @(Get-ProviderInterleavedRows -Rows $rows)
        $ordered.Count | Should Be 4
        @($ordered.name | Sort-Object) -join ',' | Should Be 'four,one,three,two'
    }

    It 'reports provider loss only above count and share thresholds' {
        $all = @(
            'https://a.example.test/1', 'https://a.example.test/2', 'https://a.example.test/3',
            'https://b.other.test/1', 'https://b.other.test/2'
        )
        $pruned = @('https://a.example.test/1', 'https://a.example.test/2')
        @(Get-ProviderLossOffenders -AllUrls $all -PrunedUrls $pruned -MinShare 0.5 -MinCount 2).Count | Should Be 1
        @(Get-ProviderLossOffenders -AllUrls $all -PrunedUrls $pruned -MinShare 0.9 -MinCount 2).Count | Should Be 0
    }

    It 'computes slower retry settings for unknown probes' {
        $cfg = Get-UnknownRetrySettings -BaseThrottle 48 -BaseTimeoutSec 8 -BaseCaptureTimeoutSec 20 -RetryThrottle 8 -RetryTimeoutSec 18
        $cfg.Throttle | Should Be 8
        $cfg.TimeoutSec | Should Be 18
        $cfg.CaptureTimeoutSec | Should Be 26

        $low = Get-UnknownRetrySettings -BaseThrottle 4 -BaseTimeoutSec 16 -BaseCaptureTimeoutSec 20 -RetryThrottle 8 -RetryTimeoutSec 18
        $low.Throttle | Should Be 4
        $low.TimeoutSec | Should Be 20
        $low.CaptureTimeoutSec | Should Be 26
    }

    It 'merges unknown retry results selectively without changing row order or non-unknown verdicts' {
        $initial = @(
            [pscustomobject]@{ url = 'https://a.test/alive'; liveness_status = 'alive'; liveness_note = 'ok' },
            [pscustomobject]@{ url = 'https://a.test/unk1'; liveness_status = 'unknown'; liveness_note = 'timeout' },
            [pscustomobject]@{ url = 'https://a.test/dead'; liveness_status = 'dead'; liveness_note = 'http 404' },
            [pscustomobject]@{ url = 'https://a.test/unk2'; liveness_status = 'unknown'; liveness_note = 'http 503' },
            [pscustomobject]@{ url = 'https://a.test/geo'; liveness_status = 'geo'; liveness_note = 'http 403' }
        )
        $retried = @(
            [pscustomobject]@{ url = 'https://a.test/unk1'; liveness_status = 'alive'; liveness_note = 'media video [h264]' },
            [pscustomobject]@{ url = 'https://a.test/unk2'; liveness_status = 'unknown'; liveness_note = 'timeout' },
            [pscustomobject]@{ url = 'https://a.test/dead'; liveness_status = 'alive'; liveness_note = 'should-not-override' }
        )
        $merged = @(Merge-SignalProbeRetryResults -InitialRows $initial -RetryRows $retried)
        $merged.Count | Should Be 5
        (@($merged | ForEach-Object { $_.url }) -join ',') | Should Be 'https://a.test/alive,https://a.test/unk1,https://a.test/dead,https://a.test/unk2,https://a.test/geo'
        $merged[0].liveness_status | Should Be 'alive'
        $merged[1].liveness_status | Should Be 'alive'
        $merged[2].liveness_status | Should Be 'dead'
        $merged[3].liveness_status | Should Be 'unknown'
        $merged[4].liveness_status | Should Be 'geo'
    }
}
