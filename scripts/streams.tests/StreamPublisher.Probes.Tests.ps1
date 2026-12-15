$modulePath = Join-Path $PSScriptRoot '..\streams\modules\StreamPublisher.Probes.ps1'
$ua = 'FastMediaSorter-test/1.0'
$Throttle = 4
$LivenessTimeoutSec = 1
$SignalTimeoutSec = 1
$SignalBytes = 4096
$SignalMinBytes = 512
$SkipCaptureFirst = $true
$PreviewFrameDir = $TestDrive
$PreviewCaptureTimeoutSec = 1

function Get-RegistrableDomain {
    param([string]$hostName)
    if ($hostName -match '^\d{1,3}(\.\d{1,3}){3}$') { return $null }
    $labels = $hostName.Split('.')
    if ($labels.Count -lt 2) { return $null }
    return ($labels[-2..-1] -join '.')
}

. $modulePath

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
