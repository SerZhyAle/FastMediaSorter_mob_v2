. (Join-Path $PSScriptRoot 'TestSettings.ps1')
$modulePath = Join-Path $PSScriptRoot '..\modules\StreamPublisher.Delivery.ps1'
$AllowFaviconlessPublish = $false
$ExistingCsv = ''
$PublishTag = 'test-tag'
$MaxAtlasBytes = 1024
$SkipLiveness = $false
$DeepSignal = $false
$Limit = 0
$PruneDead = $false
$WithFavicons = $false
$PruneStatuses = @('dead')
$PruneFromReport = ''
$CatalogLivenessReport = ''
$ProviderLossShare = 0.35
$ProviderLossMin = 50
$AllowProviderLoss = $false
$RefreshCatalog = $false
$DryRun = $false
$PreviewOnly = $false
$NoPublish = $false
$NoPrune = $false
$SkipIptvIndex = $false
$SkipArtwork = $false
$Axis = @('official', 'livetv', 'genres', 'geo', 'webcam')
$Throttle = 12
$script:AxisExplicit = $false
$script:PruneStatusesExplicit = $false
$script:ThrottleExplicit = $false
$Schema = @(
    'category', 'topic', 'name', 'url', 'media_kind', 'protocol', 'format', 'bitrate',
    'is_live', 'https', 'language', 'country', 'homepage', 'source_kind',
    'license_note', 'notes', 'confidence', 'favicon_index', 'access'
)
. (Join-Path $PSScriptRoot '..\modules\StreamPublisher.Common.ps1')
. (Join-Path $PSScriptRoot '..\modules\StreamPublisher.Facets.ps1')
. (Join-Path $PSScriptRoot '..\modules\StreamPublisher.Probes.ps1')
. $modulePath

Describe 'StreamPublisher.Delivery' {
    It 'rejects indexed rows without an atlas' {
        $rows = @([pscustomobject]@{ favicon_index = '0' })
        $threw = $false
        try { Assert-FaviconIndexPairing -Rows $rows -BundledAtlas $false } catch { $threw = $true }
        $threw | Should Be $true
        { Assert-FaviconIndexPairing -Rows $rows -BundledAtlas $false -AllowFaviconlessPublish } | Should Not Throw
    }

    It 'accepts a CSV-first ZIP with the exact atlas name' {
        $csv = Join-Path $TestDrive 'streams.csv'
        $atlas = Join-Path $TestDrive 'favicon-atlas.png'
        $zip = Join-Path $TestDrive 'catalog.zip'
        Set-Content -LiteralPath $csv -Value 'name,url' -Encoding utf8NoBOM
        Set-Content -LiteralPath $atlas -Value 'atlas' -Encoding utf8NoBOM
        Add-BankZipEntry -Archive $zip -Source $csv
        Add-BankZipEntry -Archive $zip -Source $atlas
        $entries = @(Assert-CatalogZipEntries -ZipPath $zip -BundledAtlas $true)
        $entries[0] | Should Be 'streams.csv'
        ($entries -contains 'favicon-atlas.png') | Should Be $true
    }

    It 'rejects a ZIP whose first entry is not streams.csv' {
        $csv = Join-Path $TestDrive 'wrong.csv'
        $zip = Join-Path $TestDrive 'wrong-order.zip'
        Set-Content -LiteralPath $csv -Value 'name,url' -Encoding utf8NoBOM
        Add-BankZipEntry -Archive $zip -Source $csv
        $threw = $false
        try { Assert-CatalogZipEntries -ZipPath $zip -BundledAtlas $false } catch { $threw = $true }
        $threw | Should Be $true
    }

    It 'normalizes all four facets without changing row identity' {
        $rows = @([pscustomobject]@{
                category = 'Radio (SomaFM)'; topic = 'Adult Contemporary'; language = 'American English, Gernan'
                country = 'Germany'; url = 'https://example.test/live'; name = 'Station'
            })
        $result = Normalize-CatalogFacetRows -Rows $rows
        $result.Rows.Count | Should Be 1
        $result.Rows[0].url | Should Be 'https://example.test/live'
        $result.Rows[0].name | Should Be 'Station'
        $result.Rows[0].category | Should Be 'Radio'
        $result.Rows[0].topic | Should Be 'Pop'
        $result.Rows[0].language | Should Be 'english,german'
        $result.Rows[0].country | Should Be 'DE'
        ($result.Moves | Where-Object { $_.facet -eq 'country' }).Count | Should Be 1
    }

    It 'recategorizes an already-shipped camera row from its rubric' {
        # The regression this guards: the webcam collectors emit category 'Live TV', so without the
        # rubric rule the shipped rows keep it and no Webcam filter can ever find them (S1476).
        $rows = @(
            [pscustomobject]@{
                category = 'Live TV'; topic = 'Webcam'; language = 'english'
                country = 'US'; url = 'https://example.test/cam'; name = 'Beach Cam'
            },
            [pscustomobject]@{
                category = 'Live TV'; topic = 'Traffic cams'; language = 'english'
                country = 'GB'; url = 'https://example.test/jam'; name = 'JamCam'
            },
            [pscustomobject]@{
                category = 'Live TV'; topic = 'News'; language = 'english'
                country = 'FR'; url = 'https://example.test/news'; name = 'News channel'
            }
        )
        $result = Normalize-CatalogFacetRows -Rows $rows
        $result.Rows[0].category | Should Be 'Webcam'
        $result.Rows[1].category | Should Be 'Webcam'
        # A non-camera rubric is untouched, so the rule cannot swallow the rest of the catalog.
        $result.Rows[2].category | Should Be 'Live TV'
        $result.Rows[1].topic | Should Be 'Traffic cams'
    }

    # BeExactly throughout: Pester 3's Be is case-insensitive, and half of what this key promises is which
    # parts keep their case. Be would pass on a function that folded the path too.
    It 'derives the same channel identity the app derives' {
        (Get-CatalogIdentityKey 'http://Example.Test:80/live/') | Should BeExactly 'web://example.test/live'
        (Get-CatalogIdentityKey 'https://example.test/live') | Should BeExactly 'web://example.test/live'
        (Get-CatalogIdentityKey 'rtsp://example.test:554/live') | Should BeExactly 'rtsp://example.test/live'
        (Get-CatalogIdentityKey 'https://example.test/live?a=1') | Should BeExactly 'web://example.test/live?a=1'
        (Get-CatalogIdentityKey 'not a url') | Should BeExactly 'not a url'
    }

    It 'keeps the path case, which is what tells two rungs of one channel apart' {
        (Get-CatalogIdentityKey 'https://example.test/Live') | Should BeExactly 'web://example.test/Live'
        (Get-CatalogIdentityKey 'https://example.test/Live') | Should Not BeExactly (Get-CatalogIdentityKey 'https://example.test/live')
    }

    It 'repairs the name column and reports every move by rule' {
        $rows = @(
            [pscustomobject]@{ name = 'Rust &amp; Roses Country'; url = 'https://a.test/live' },
            [pscustomobject]@{ name = '- 0 N - Blues on Radio'; url = 'https://b.test/live' },
            [pscustomobject]@{ name = 'Online Radio'; url = 'http://quincy.torontocast.com:2150/stream' },
            [pscustomobject]@{ name = '(null)'; url = 'http://hoth.alonhosting.com:3410/stream' },
            [pscustomobject]@{ name = 'Radio Paradise'; url = 'https://e.test/live' }
        )
        $result = Normalize-CatalogNameRows -Rows $rows
        $result.Rows[0].name | Should Be 'Rust & Roses Country'
        $result.Rows[1].name | Should Be 'Blues on Radio'
        $result.Rows[2].name | Should Be 'Online Radio (quincy.torontocast.com:2150)'
        $result.Rows[3].name | Should Be 'hoth.alonhosting.com:3410'
        $result.Rows[4].name | Should Be 'Radio Paradise'
        ($result.Moves | Where-Object { $_.rule -eq 'repair' }).Count | Should Be 2
        ($result.Moves | Where-Object { $_.rule -eq 'derive-suffix' }).Count | Should Be 1
        ($result.Moves | Where-Object { $_.rule -eq 'derive-replace' }).Count | Should Be 1
    }

    It 'never drops a row while repairing names' {
        $rows = @(
            [pscustomobject]@{ name = '(null)'; url = 'https://a.test/live' },
            [pscustomobject]@{ name = '-'; url = 'https://b.test/live' }
        )
        $result = Normalize-CatalogNameRows -Rows $rows
        $result.Rows.Count | Should Be 2
        $result.Rows[0].name | Should Be 'a.test'
        $result.Rows[1].name | Should Be 'b.test'
    }

    It 'collapses rows that fold to one identity and keeps the https copy' {
        $rows = @(
            [pscustomobject]@{ name = 'Alpha'; url = 'http://example.test/live'; homepage = '' },
            [pscustomobject]@{ name = 'Alpha'; url = 'https://example.test/live'; homepage = 'https://example.test' },
            [pscustomobject]@{ name = 'Beta'; url = 'https://other.test/live'; homepage = '' }
        )
        $result = Merge-CatalogIdentityDuplicates -Rows $rows
        $result.Rows.Count | Should Be 2
        $result.Dropped.Count | Should Be 1
        $result.Dropped[0].dropped_url | Should Be 'http://example.test/live'
        $result.Dropped[0].kept_url | Should Be 'https://example.test/live'
        @($result.Rows | Where-Object { $_.url -eq 'https://example.test/live' }).Count | Should Be 1
        @($result.Rows | Where-Object { $_.url -eq 'https://other.test/live' }).Count | Should Be 1
    }

    It 'keeps two genuinely different channels apart' {
        $rows = @(
            [pscustomobject]@{ name = 'Alpha'; url = 'https://example.test/one'; homepage = '' },
            [pscustomobject]@{ name = 'Alpha'; url = 'https://example.test/two'; homepage = '' }
        )
        $result = Merge-CatalogIdentityDuplicates -Rows $rows
        $result.Rows.Count | Should Be 2
        $result.Dropped.Count | Should Be 0
    }

    It 'refuses to publish a bank whose names were never repaired' {
        $threw = $false
        try { Assert-CatalogNamesClean -Rows @([pscustomobject]@{ name = '(null)' }) } catch { $threw = $true }
        $threw | Should Be $true

        $threw = $false
        try { Assert-CatalogNamesClean -Rows @([pscustomobject]@{ name = '-' }) } catch { $threw = $true }
        $threw | Should Be $true

        $threw = $false
        try { Assert-CatalogNamesClean -Rows @([pscustomobject]@{ name = 'Rust &amp; Roses' }) } catch { $threw = $true }
        $threw | Should Be $true

        $threw = $false
        try { Assert-CatalogNamesClean -Rows @([pscustomobject]@{ name = '- 0 N - Blues on Radio' }) } catch { $threw = $true }
        $threw | Should Be $true
    }

    It 'refuses to publish a name still carrying the replacement character' {
        $threw = $false
        $broken = "Roxy R$([char]0xFFFD)di$([char]0xFFFD)"
        try { Assert-CatalogNamesClean -Rows @([pscustomobject]@{ name = $broken }) } catch { $threw = $true }
        $threw | Should Be $true
        { Assert-CatalogNamesClean -Rows @([pscustomobject]@{ name = 'Roxy Rádió' }) } | Should Not Throw
    }

    It 'separates the rows whose name cannot be repaired, keeping the rest' {
        $broken = "Radio Zzz$([char]0xFFFD)qqq"
        $rows = @(
            [pscustomobject]@{ name = 'Roxy Rádió'; url = 'http://a.test:8000/s'; license_note = 'xiph' },
            [pscustomobject]@{ name = $broken; url = 'http://b.test:8000/s'; license_note = 'xiph' }
        )
        $split = Split-CatalogUnrepairableNames -Rows $rows
        $split.Rows.Count | Should Be 1
        $split.Rows[0].name | Should BeExactly 'Roxy Rádió'
        $split.Dropped.Count | Should Be 1
        $split.Dropped[0].url | Should BeExactly 'http://b.test:8000/s'
        $split.Dropped[0].license_note | Should BeExactly 'xiph'
    }

    It 'names the repair mode in its refusal and passes a repaired bank' {
        $message = ''
        try { Assert-CatalogNamesClean -Rows @([pscustomobject]@{ name = '(null)' }) } catch { $message = $_.Exception.Message }
        ($message -match '-NormalizeNames') | Should Be $true
        { Assert-CatalogNamesClean -Rows @(
                [pscustomobject]@{ name = 'Blues on Radio' },
                [pscustomobject]@{ name = '.977 Country' },
                [pscustomobject]@{ name = 'Online Radio (quincy.torontocast.com:2150)' }
            ) } | Should Not Throw
    }

    It 'preserves an existing liveness report when -SkipLiveness is set' {
        $dir = Join-Path $TestDrive 'skip-liveness'
        New-Item -ItemType Directory -Path $dir -Force | Out-Null
        $csv = Join-Path $dir 'streams.csv'
        $report = Join-Path $dir 'liveness.csv'
        '"category","topic","name","url","media_kind","protocol","format","bitrate","is_live","https","language","country","homepage","source_kind","license_note","notes","confidence","favicon_index","access"' | Set-Content -LiteralPath $csv -Encoding utf8
        '"Radio","News","Alive FM","https://alive.example.test/live","AUDIO","ICECAST","mp3","128","true","true","english","US","","COMMUNITY","","","","",""' | Add-Content -LiteralPath $csv -Encoding utf8
        $expectedReport = '"status","http","bytes","note","media_kind","media_found","media_codecs","provider","category","topic","name","url","country","homepage"' + "`r`n" +
            '"alive","200","16384","media audio [mp3]","AUDIO","audio","mp3","example.test","Radio","News","Alive FM","https://alive.example.test/live","US",""'
        Set-Content -LiteralPath $report -Value $expectedReport -Encoding utf8

        $oldExisting = $ExistingCsv
        $oldReport = $CatalogLivenessReport
        $oldSkip = $SkipLiveness
        $oldPrune = $PruneDead
        $oldFrom = $PruneFromReport
        try {
            $ExistingCsv = $csv
            $CatalogLivenessReport = $report
            $SkipLiveness = $true
            $PruneDead = $false
            $PruneFromReport = ''
            Invoke-CatalogMaintenance -Run (New-TestRun)
            (Get-Content -LiteralPath $report -Raw).Trim() | Should Be ($expectedReport.Trim())
            @(Get-ChildItem -LiteralPath $dir -Filter 'liveness.*.csv' -File).Count | Should Be 0
        }
        finally {
            $ExistingCsv = $oldExisting
            $CatalogLivenessReport = $oldReport
            $SkipLiveness = $oldSkip
            $PruneDead = $oldPrune
            $PruneFromReport = $oldFrom
        }
    }

    It 'refuses -SkipLiveness combined with -PruneDead' {
        $dir = Join-Path $TestDrive 'skip-prune-refuse'
        New-Item -ItemType Directory -Path $dir -Force | Out-Null
        $csv = Join-Path $dir 'streams.csv'
        '"category","topic","name","url","media_kind","protocol","format","bitrate","is_live","https","language","country","homepage","source_kind","license_note","notes","confidence","favicon_index","access"' | Set-Content -LiteralPath $csv -Encoding utf8
        '"Radio","News","Alive FM","https://alive.example.test/live","AUDIO","ICECAST","mp3","128","true","true","english","US","","COMMUNITY","","","","",""' | Add-Content -LiteralPath $csv -Encoding utf8

        $oldExisting = $ExistingCsv
        $oldSkip = $SkipLiveness
        $oldPrune = $PruneDead
        $oldFrom = $PruneFromReport
        try {
            $ExistingCsv = $csv
            $SkipLiveness = $true
            $PruneDead = $true
            $PruneFromReport = ''
            $threw = $false
            try { Invoke-CatalogMaintenance -Run (New-TestRun) } catch { $threw = $true }
            $threw | Should Be $true
        }
        finally {
            $ExistingCsv = $oldExisting
            $SkipLiveness = $oldSkip
            $PruneDead = $oldPrune
            $PruneFromReport = $oldFrom
        }
    }

    It 'refuses -PruneFromReport when the report contains blank statuses' {
        $dir = Join-Path $TestDrive 'blank-report-refuse'
        New-Item -ItemType Directory -Path $dir -Force | Out-Null
        $csv = Join-Path $dir 'streams.csv'
        $report = Join-Path $dir 'blank.csv'
        '"category","topic","name","url","media_kind","protocol","format","bitrate","is_live","https","language","country","homepage","source_kind","license_note","notes","confidence","favicon_index","access"' | Set-Content -LiteralPath $csv -Encoding utf8
        '"Radio","News","Alive FM","https://alive.example.test/live","AUDIO","ICECAST","mp3","128","true","true","english","US","","COMMUNITY","","","","",""' | Add-Content -LiteralPath $csv -Encoding utf8
        @(
            '"status","http","bytes","note","media_kind","media_found","media_codecs","provider","category","topic","name","url","country","homepage"'
            ',,,,"AUDIO",,,"example.test","Radio","News","Alive FM","https://alive.example.test/live","US",""'
        ) | Set-Content -LiteralPath $report -Encoding utf8

        $oldExisting = $ExistingCsv
        $oldSkip = $SkipLiveness
        $oldPrune = $PruneDead
        $oldFrom = $PruneFromReport
        try {
            $ExistingCsv = $csv
            $SkipLiveness = $false
            $PruneDead = $true
            $PruneFromReport = $report
            $threw = $false
            try { Invoke-CatalogMaintenance -Run (New-TestRun) } catch { $threw = $true }
            $threw | Should Be $true
        }
        finally {
            $ExistingCsv = $oldExisting
            $SkipLiveness = $oldSkip
            $PruneDead = $oldPrune
            $PruneFromReport = $oldFrom
        }
    }

    It 'prunes dead and geo rows from -PruneFromReport while keeping alive and unknown rows' {
        $dir = Join-Path $TestDrive 'prune-from-report'
        New-Item -ItemType Directory -Path $dir -Force | Out-Null
        $csv = Join-Path $dir 's5277-test-streams.csv'
        $report = Join-Path $dir 'replay.csv'
        $liveReport = Join-Path $dir 'current-liveness.csv'
        Set-Content -LiteralPath $liveReport -Value 'keep-me-untouched' -Encoding utf8
        @(
            '"category","topic","name","url","media_kind","protocol","format","bitrate","is_live","https","language","country","homepage","source_kind","license_note","notes","confidence","favicon_index","access"'
            '"Radio","News","Alive FM","https://alive.example.test/live","AUDIO","ICECAST","mp3","128","true","true","english","US","","COMMUNITY","","","","",""'
            '"Radio","News","Unknown FM","https://unknown.example.test/live","AUDIO","ICECAST","mp3","128","true","true","english","US","","COMMUNITY","","","","",""'
            '"Radio","News","Dead FM","https://dead.example.test/live","AUDIO","ICECAST","mp3","128","true","true","english","US","","COMMUNITY","","","","",""'
            '"Live TV","News","Geo TV","https://geo.example.test/live.m3u8","VIDEO","HLS","m3u8","","true","true","english","US","","COMMUNITY","","","","",""'
            '"Live TV","News","Unmeasured TV","https://unmeasured.example.test/live.m3u8","VIDEO","HLS","m3u8","","true","true","english","US","","COMMUNITY","","","","","geo"'
        ) | Set-Content -LiteralPath $csv -Encoding utf8
        @(
            '"status","http","bytes","note","media_kind","media_found","media_codecs","provider","category","topic","name","url","country","homepage"'
            '"alive","200","16384","media audio [mp3]","AUDIO","audio","mp3","example.test","Radio","News","Alive FM","https://alive.example.test/live","US",""'
            '"unknown","503","0","http 503","AUDIO","","","example.test","Radio","News","Unknown FM","https://unknown.example.test/live","US",""'
            '"dead","404","0","http 404","AUDIO","","","example.test","Radio","News","Dead FM","https://dead.example.test/live","US",""'
            '"geo","403","0","playlist http 403 region-locked","VIDEO","","","example.test","Live TV","News","Geo TV","https://geo.example.test/live.m3u8","US",""'
        ) | Set-Content -LiteralPath $report -Encoding utf8

        $oldExisting = $ExistingCsv
        $oldReport = $CatalogLivenessReport
        $oldSkip = $SkipLiveness
        $oldPrune = $PruneDead
        $oldFrom = $PruneFromReport
        $oldDeep = $DeepSignal
        try {
            $ExistingCsv = $csv
            $CatalogLivenessReport = $liveReport
            $SkipLiveness = $false
            $DeepSignal = $false
            $PruneDead = $true
            $PruneFromReport = $report
            Invoke-CatalogMaintenance -Run (New-TestRun)
            $kept = @(Import-Csv -LiteralPath $csv)
            $kept.Count | Should Be 3
            (@($kept | ForEach-Object { $_.name }) -join ',') | Should Be 'Alive FM,Unknown FM,Unmeasured TV'
            (@($kept | ForEach-Object { $_.access }) -join ',') | Should Be ',,geo'
            (Get-Content -LiteralPath $liveReport -Raw).Trim() | Should Be 'keep-me-untouched'
            @(Get-ChildItem -Path (New-TestRun).StateDir -Filter 's5277-test-streams.csv.*.bak' -ErrorAction SilentlyContinue -File).Count | Should Be 1
        }
        finally {
            Remove-BankItem -Path @(Get-ChildItem -Path (New-TestRun).StateDir -Filter 's5277-test-streams.csv.*.bak' -ErrorAction SilentlyContinue -File | ForEach-Object FullName) -IgnoreErrors
            $ExistingCsv = $oldExisting
            $CatalogLivenessReport = $oldReport
            $SkipLiveness = $oldSkip
            $PruneDead = $oldPrune
            $PruneFromReport = $oldFrom
            $DeepSignal = $oldDeep
        }
    }

    It 'resolves RefreshCatalog defaults and opt-out switches while enforcing S1830 guards' {
        $oldAxisExplicit = $script:AxisExplicit
        $oldPruneExplicit = $script:PruneStatusesExplicit
        $oldThrottleExplicit = $script:ThrottleExplicit
        $oldDryRun = $DryRun
        $oldPreviewOnly = $PreviewOnly
        $oldNoPublish = $NoPublish
        $oldNoPrune = $NoPrune
        $oldSkipIptv = $SkipIptvIndex
        $oldSkipArt = $SkipArtwork
        $oldLimit = $Limit
        $oldPruneStatuses = $PruneStatuses
        $oldAxis = $Axis
        $oldThrottle = $Throttle
        try {
            $script:AxisExplicit = $false
            $script:PruneStatusesExplicit = $false
            $script:ThrottleExplicit = $false
            $DryRun = $false; $PreviewOnly = $false; $NoPublish = $false; $NoPrune = $false
            $SkipIptvIndex = $false; $SkipArtwork = $false; $Limit = 0
            $PruneStatuses = @('dead'); $Axis = @('official'); $Throttle = 12

            $plan = Resolve-RefreshCatalogPlan -Run (New-TestRun)
            ($plan.Axes -contains 'iptvindex') | Should Be $true
            $plan.IsDryRun | Should Be $false
            $plan.ShouldAppend | Should Be $true
            $plan.ShouldPrune | Should Be $true
            (@($plan.PruneStatuses) -join ',') | Should Be 'dead,geo'
            $plan.ShouldArtwork | Should Be $true
            $plan.ShouldPublish | Should Be $true
            $plan.Throttle | Should Be 48

            $SkipIptvIndex = $true; $SkipArtwork = $true; $NoPrune = $true; $NoPublish = $true
            $optOut = Resolve-RefreshCatalogPlan -Run (New-TestRun)
            ($optOut.Axes -contains 'iptvindex') | Should Be $false
            $optOut.ShouldPrune | Should Be $false
            $optOut.ShouldArtwork | Should Be $false
            $optOut.ShouldPublish | Should Be $false

            $DryRun = $true; $NoPrune = $false; $NoPublish = $false; $SkipArtwork = $false
            $dry = Resolve-RefreshCatalogPlan -Run (New-TestRun)
            $dry.IsDryRun | Should Be $true
            $dry.ShouldAppend | Should Be $false
            $dry.ShouldPrune | Should Be $false
            $dry.ShouldArtwork | Should Be $false
            $dry.ShouldPublish | Should Be $false

            $DryRun = $false
            $script:PruneStatusesExplicit = $true
            $PruneStatuses = @('dead', 'unknown')
            $threwUnknown = $false
            try { Resolve-RefreshCatalogPlan -Run (New-TestRun) | Out-Null } catch { $threwUnknown = $true }
            $threwUnknown | Should Be $true

            $script:PruneStatusesExplicit = $false
            $PruneStatuses = @('dead')
            $Limit = 10
            $threwLimit = $false
            try { Resolve-RefreshCatalogPlan -Run (New-TestRun) | Out-Null } catch { $threwLimit = $true }
            $threwLimit | Should Be $true
        }
        finally {
            $script:AxisExplicit = $oldAxisExplicit
            $script:PruneStatusesExplicit = $oldPruneExplicit
            $script:ThrottleExplicit = $oldThrottleExplicit
            $DryRun = $oldDryRun; $PreviewOnly = $oldPreviewOnly; $NoPublish = $oldNoPublish
            $NoPrune = $oldNoPrune; $SkipIptvIndex = $oldSkipIptv; $SkipArtwork = $oldSkipArt
            $Limit = $oldLimit; $PruneStatuses = $oldPruneStatuses; $Axis = $oldAxis; $Throttle = $oldThrottle
        }
    }

    It 'skips newly appended URLs during maintenance probing while preserving all surviving rows' {
        $dir = Join-Path $TestDrive 'skip-urls-maint'
        New-Item -ItemType Directory -Path $dir -Force | Out-Null
        $csv = Join-Path $dir 's5620-skip-urls.csv'
        $liveReport = Join-Path $dir 'liveness.csv'
        @(
            '"category","topic","name","url","media_kind","protocol","format","bitrate","is_live","https","language","country","homepage","source_kind","license_note","notes","confidence","favicon_index","access"'
            '"Radio","News","Alive FM","https://alive.example.test/live","AUDIO","ICECAST","mp3","128","true","true","english","US","","COMMUNITY","","","","",""'
            '"Radio","News","Dead FM","https://dead.example.test/live","AUDIO","ICECAST","mp3","128","true","true","english","US","","COMMUNITY","","","","",""'
            '"Live TV","News","New TV","https://new.example.test/live.m3u8","VIDEO","HLS","m3u8","","true","true","english","US","","COMMUNITY","","","","",""'
        ) | Set-Content -LiteralPath $csv -Encoding utf8

        $script:probedInTest = @()
        $origSignalProbe = ${function:Invoke-SignalProbe}
        $oldExisting = $ExistingCsv
        $oldReport = $CatalogLivenessReport
        $oldSkip = $SkipLiveness
        $oldDeep = $DeepSignal
        $oldPrune = $PruneDead
        $oldFrom = $PruneFromReport
        $oldPruneExplicit = $script:PruneStatusesExplicit
        try {
            function Invoke-SignalProbe {
                param([object[]]$Rows, [string]$Activity = 'Signal probe')
                $script:probedInTest = @($Rows | ForEach-Object { [string]$_.url })
                $out = @()
                foreach ($r in $Rows) {
                    $st = if ($r.url -like '*dead*') { 'dead' } else { 'alive' }
                    Add-Member -InputObject $r -NotePropertyName 'liveness_status' -NotePropertyValue $st -Force
                    Add-Member -InputObject $r -NotePropertyName 'http_code' -NotePropertyValue '200' -Force
                    Add-Member -InputObject $r -NotePropertyName 'liveness_note' -NotePropertyValue $st -Force
                    Add-Member -InputObject $r -NotePropertyName 'signal_bytes' -NotePropertyValue 4096 -Force
                    Add-Member -InputObject $r -NotePropertyName 'media_kinds' -NotePropertyValue 'audio' -Force
                    Add-Member -InputObject $r -NotePropertyName 'media_codecs' -NotePropertyValue 'mp3' -Force
                    $out += $r
                }
                return $out
            }

            $ExistingCsv = $csv
            $CatalogLivenessReport = $liveReport
            $SkipLiveness = $false
            $DeepSignal = $true
            $PruneDead = $true
            $PruneFromReport = ''
            $script:PruneStatusesExplicit = $false

            Invoke-CatalogMaintenance -Run (New-TestRun) -SkipUrls @('https://new.example.test/live.m3u8')
            ($script:probedInTest -contains 'https://new.example.test/live.m3u8') | Should Be $false
            ($script:probedInTest -contains 'https://alive.example.test/live') | Should Be $true
            $kept = @(Import-Csv -LiteralPath $csv)
            (@($kept | ForEach-Object { $_.url }) -join ',') | Should Be 'https://alive.example.test/live,https://new.example.test/live.m3u8'
        }
        finally {
            Remove-BankItem -Path @(Get-ChildItem -Path (New-TestRun).StateDir -Filter 's5620-skip-urls.csv.*.bak' -ErrorAction SilentlyContinue -File | ForEach-Object FullName) -IgnoreErrors
            ${function:Invoke-SignalProbe} = $origSignalProbe
            $ExistingCsv = $oldExisting
            $CatalogLivenessReport = $oldReport
            $SkipLiveness = $oldSkip
            $DeepSignal = $oldDeep
            $PruneDead = $oldPrune
            $PruneFromReport = $oldFrom
            $script:PruneStatusesExplicit = $oldPruneExplicit
        }
    }

    It 'accepts comma-separated -Axis arguments when invoked via pwsh -File' {
        $dir = Join-Path $TestDrive 'cli-axis'
        New-Item -ItemType Directory -Path $dir -Force | Out-Null
        $csv = Join-Path $dir 'streams.csv'
        '"category","topic","name","url","media_kind","protocol","format","bitrate","is_live","https","language","country","homepage","source_kind","license_note","notes","confidence","favicon_index","access"' | Set-Content -LiteralPath $csv -Encoding utf8
        '"Radio","News","Alive FM","https://alive.example.test/live","AUDIO","ICECAST","mp3","128","true","true","english","US","","COMMUNITY","","","","",""' | Add-Content -LiteralPath $csv -Encoding utf8

        $scriptPath = Join-Path $PSScriptRoot '..\stream-bank.ps1'
        $null = & pwsh -NoProfile -File $scriptPath -Axis 'genres,geo' -CatalogOnly -SkipLiveness -ExistingCsv $csv
        $LASTEXITCODE | Should Be 0
    }

    It 'refuses a probe skip on bank-writing runs with exit 2 and an unchanged bank' {
        $dir = Join-Path $TestDrive 'unprobed-refuse'
        New-Item -ItemType Directory -Path $dir -Force | Out-Null
        $csv = Join-Path $dir 'streams.csv'
        '"category","topic","name","url"' | Set-Content -LiteralPath $csv -Encoding utf8
        $before = (Get-FileHash -LiteralPath $csv).Hash
        $scriptPath = Join-Path $PSScriptRoot '..\stream-bank.ps1'

        foreach ($switches in @(
                @('-RefreshCatalog', '-SkipLiveness'),
                @('-RefreshCatalog', '-SkipLiveness', '-NoPrune'),
                @('-RefreshCatalog', '-SkipDeepSignal'),
                @('-SkipLiveness'),
                @('-SkipDeepSignal', '-Publish'),
                @('-SkipLiveness', '-DryRun'))) {
            $null = & pwsh -NoProfile -File $scriptPath @switches -ExistingCsv $csv -OutDir $dir 2>&1
            $LASTEXITCODE | Should Be 2
            (Get-FileHash -LiteralPath $csv).Hash | Should Be $before
        }
    }

    It 'allows a probe skip in preview and catalog-only runs' {
        $RefreshCatalog = $false; $CatalogOnly = $false; $DryRun = $false; $PreviewOnly = $true
        $SkipLiveness = $true; $SkipDeepSignal = $false
        Get-UnprobedBankRefusal -Run (New-TestRun) | Should Be $null
        $RefreshCatalog = $true; $PreviewOnly = $false; $DryRun = $true
        Get-UnprobedBankRefusal -Run (New-TestRun) | Should Be $null
        $RefreshCatalog = $false; $DryRun = $false; $CatalogOnly = $true
        Get-UnprobedBankRefusal -Run (New-TestRun) | Should Be $null
    }
}
