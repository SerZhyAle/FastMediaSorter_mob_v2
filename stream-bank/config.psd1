# Every address, limit, path and default of the stream bank publisher. No other file of this folder holds one.
#
# Paths are relative to this folder. A path the caller types on the command line stays relative to the caller's
# working directory.
@{
    # FROZEN. Shipped clients of five products have these compiled in: never change one, wherever this folder runs.
    Addresses     = @{
        BrowserRouteRepo       = 'SerZhyAle/FastMediaSorter_mob_v2'
        BrowserRouteBranch     = 'delivery-web-v1'
        BrowserRouteAsset      = 'stream-catalog.zip'
        BrowserRouteOrigin     = 'https://serzhyale.github.io'
        BrowserRouteReleaseTag = 'delivery-so-v1'
        BrowserRouteRawHost    = 'https://raw.githubusercontent.com'
    }

    Agents        = @{
        UserAgent      = 'FastMediaSorter-catalog/1.0 (+stream-candidate-collector)'
        # Start-Process joins its arguments without quoting, so the agent ffmpeg gets must hold no space.
        MediaUserAgent = 'FastMediaSorter-catalog/1.0'
    }

    # Ceilings without a command-line switch. The ones a switch can change are in Defaults.
    Limits        = @{
        # 128 MiB, the archive ceiling every catalog consumer declares.
        MaxZipBytes         = 134217728
        # Throttle of a deep-signal pass when the caller did not name one.
        DeepSignalThrottle  = 48
    }

    # Column order of streams.csv. New columns go to the END and existing ones are never reordered: the app's
    # parser resolves a cell by its header name, so a trailing column is compatible in both directions.
    # favicon_index: tile ordinal in the favicon atlas. access: '' = open, 'geo' = region-locked (403/451 from
    # this network, may still play for a user in the region); the deep-signal probe is its only producer.
    Schema        = @(
        'category', 'topic', 'name', 'url', 'media_kind', 'protocol', 'format', 'bitrate',
        'is_live', 'https', 'language', 'country', 'homepage', 'source_kind',
        'license_note', 'notes', 'confidence', 'favicon_index', 'access'
    )

    Paths         = @{
        # The published sources.
        DataDir               = 'data'
        ExistingCsv           = 'data/streams.csv'
        AtlasPath             = 'data/favicon-atlas.png'
        CollectionsPath       = 'data/collections.json'
        LogoAtlasPath         = 'data/stream-logo-atlas.webp'
        LogoCoordsPath        = 'data/stream-logo-coords.json'
        # Run state: reports, backups, caches, staging. Ignored by git.
        StateDir              = 'state'
        OutDir                = 'state'
        CatalogLivenessReport = 'state/stream-catalog-liveness.csv'
        LogoCacheDir          = 'state/stream-logo-src'
        PreviewFrameDir       = 'state/channel-preview-frames'
        PreviewAtlasPath      = 'state/channel-preview-atlas.webp'
        PreviewCoordsPath     = 'state/channel-preview-coords.json'
        PreviewTilePackPath   = 'state/channel-preview-tiles.zip'
        LogoTilePackPath      = 'state/stream-logo-tiles.zip'
    }

    # The same files where the repository this folder sits in keeps its own copy, relative to that repository's
    # root. Used by one test only, and only when the file exists.
    HostCopies    = @{
        'tests/vectors/facet-golden.tsv'  = 'app_v2/src/test/resources/streams/facet-golden.tsv'
        'tests/vectors/topic-fold-v1.tsv' = 'app_v2/src/test/resources/stream-bank/topic-fold-v1.tsv'
    }

    # What one maintenance tool (tools/export-bank-contract-vectors.ps1) reads outside this folder: the version pins of
    # the repository around it, relative to that repository's root, and the folder of the reference library.
    HostFiles     = @{
        VersionCatalog = 'gradle/libs.versions.toml'
        ReferenceMaven = 'P:/ANDROID/sza-android-core/maven-repo'
    }

    # Producer names stamped into published and vendored files. They are published bytes, so they keep the address
    # the files were first generated from.
    PublishedNames = @{
        CollectScript        = 'scripts/streams/collect-stream-candidates.ps1'
        FacetTablesScript    = 'scripts/streams/export-facet-tables.ps1'
        ArtworkVectorsScript = 'scripts/streams/export-artwork-vectors.ps1'
        BankVectorsScript    = 'scripts/streams/export-bank-contract-vectors.ps1'
    }

    # Defaults of the entry's switches that take a value; the entry's parameter comments say what each one does.
    Defaults      = @{
        Axis                     = @('official', 'livetv', 'genres', 'geo', 'webcam')
        RefreshAxis              = @('official', 'livetv', 'genres', 'geo', 'webcam', 'iptvindex')
        LautFmImageBudget        = 0
        PerQuery                 = 20
        IptvIdPattern            = ''
        LivenessTimeoutSec       = 12
        Throttle                 = 12
        PublishTag               = 'delivery-so-v1'
        FaviconS2Fallback        = $true
        FaviconTimeoutSec        = 8
        FaviconThrottle          = 16
        PreviewCaptureTimeoutSec = 20
        PreviewThrottle          = 12
        PreviewLimit             = 0
        LogoLimit                = 0
        TilePackRev              = 'v4'
        SheetRev                 = 'v3'
        CoordsRev                = 'v3'
        ArtworkPayload           = 'both'
        TilePackQuality          = 80
        MaxPreviewTilePackBytes  = 50331648
        FfmpegPath               = ''
        MaxAtlasBytes            = 31457280
        MaxPreviewAtlasBytes     = 50331648
        MaxLogoAtlasBytes        = 50331648
        Limit                    = 0
        SignalBytes              = 16384
        SignalMinBytes           = 2048
        SignalTimeoutSec         = 8
        UnknownRetryThrottle     = 8
        UnknownRetryTimeoutSec   = 18
        PruneFromReport          = ''
        ProviderLossShare        = 0.35
        ProviderLossMin          = 50
        PruneStatuses            = @('dead')
        # What a deep-signal, replayed-report or refresh run prunes when the caller named nothing.
        MeasuredPruneStatuses    = @('dead', 'geo')
        GenreTags                = @(
            'sports', 'hip-hop', 'rap', 'country', 'metal', 'folk', 'children', 'kids',
            'talk', 'comedy', 'blues', 'latin', 'gospel', 'punk', 'soul', 'funk'
        )
        GeoCountries             = @(
            'JP', 'KR', 'BR', 'MX', 'IN', 'AR', 'TR', 'ZA', 'NG', 'PL', 'SE', 'ID', 'TH', 'EG', 'SA'
        )
        GeoLanguages             = @(
            'hindi', 'bengali', 'urdu', 'tamil', 'telugu', 'vietnamese', 'thai', 'indonesian',
            'swahili', 'amharic', 'persian', 'greek', 'hebrew', 'czech', 'hungarian', 'romanian'
        )
        LiveTvCategories         = @(
            'news', 'documentary', 'movies', 'sports', 'kids', 'music', 'science', 'general'
        )
    }

    # Switches that are off unless named.
    Switches      = @(
        'SkipLiveness', 'SkipDeepSignal', 'PreviewOnly', 'CatalogOnly', 'PruneDead', 'RefreshCatalog', 'DryRun',
        'NoPublish', 'NoPrune', 'SkipIptvIndex', 'SkipArtwork', 'Publish', 'SyncBrowserRoute',
        'AllowFaviconlessPublish', 'WithFavicons', 'FaviconS2Only', 'BuildCollections', 'RefreshLogoCache',
        'DomainFallback', 'WarmArtworkCache', 'ArtworkCacheOnly', 'NormalizeTopics', 'NormalizeFacets',
        'NormalizeNames', 'WithChannelPreviews', 'PublishPreviewAtlas', 'RefreshPreviewFrames',
        'PreviewFromCacheOnly', 'SkipCaptureFirst', 'WithStreamLogos', 'PublishStreamLogoAtlas', 'WithTilePacks',
        'PublishTilePacks', 'DeepSignal', 'SkipUnknownRetry', 'AllowProviderLoss'
    )
}
