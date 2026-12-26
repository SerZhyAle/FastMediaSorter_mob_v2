<#
.SYNOPSIS
    Refresh verified public APK fallbacks for the product's edition cards and download bar.
.DESCRIPTION
    Reads the GitHub Releases list (live or from -ReleasesFile) and writes _data/downloads.json with
    the newest published APK per edition (standard, vr, lite, photos, legacy, noLegal, wear, watchface),
    carrying version, versioned asset URL, ISO release date, checksum link and SHA-256 digest. Also
    writes _data/release-manifest.json with top-level version and tag so SZA-VER04 verifies the rendered
    versioned links on the landing pages.
.PARAMETER ReleasesFile
    Optional saved GitHub releases response for offline validation.
.PARAMETER Root
    Repository root, defaulting to this script's parent tree.
.EXAMPLE
    pwsh -NoProfile -File scripts/site/update-download-manifest.ps1
.NOTES
    Run automatically by scripts/release/publish-github-release.ps1 after a GitHub release publishes
    new APK assets, or by hand to refresh _data/downloads.json.
    Only published APK assets qualify; local builds and Play AABs are never advertised as APKs.
    Exit codes:
      0 - verified manifest written.
      1 - release retrieval or validation failed; the previous manifest is untouched.
#>
[CmdletBinding()]
param([string]$ReleasesFile, [string]$Root = (Split-Path -Parent (Split-Path -Parent $PSScriptRoot)))

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }
$ErrorActionPreference = 'Stop'
try {
    $repo = 'SerZhyAle/FastMediaSorter_mob_v2'
    $truncated = $false
    if ($ReleasesFile) {
        $parsed = Get-FmsFileDoContent -LiteralPath $ReleasesFile -Raw | ConvertFrom-Json
        $releases = @($parsed | ForEach-Object { $_ })
    }
    else {
        $releases = [System.Collections.Generic.List[object]]::new()
        for ($page = 1; $page -le 3; $page++) {
            $resp = Invoke-RestMethod "https://api.github.com/repos/$repo/releases?per_page=100&page=$page" -TimeoutSec 30
            $part = @($resp | ForEach-Object { $_ })
            foreach ($r in $part) { $releases.Add($r) }
            if ($part.Count -lt 100) { break }
            if ($page -eq 3) { $truncated = $true }
        }
    }
    $editions = [ordered]@{}
    foreach ($edition in 'standard', 'vr', 'lite', 'photos', 'legacy', 'noLegal', 'wear', 'watchface') {
        $entry = $null
        foreach ($release in @($releases | Where-Object { -not $_.draft } | Sort-Object published_at -Descending)) {
            $asset = @($release.assets | Where-Object {
                $_.name -imatch "^FastMediaSorter-$edition-.+\.apk$" -and
                $_.browser_download_url.StartsWith("https://github.com/$repo/releases/download/", [StringComparison]::Ordinal)
            } | Select-Object -First 1)
            if (-not $asset.Count) { continue }
            $rawDate = if ($release.PSObject.Properties['published_at'] -and $release.published_at) { $release.published_at }
                       elseif ($release.PSObject.Properties['created_at'] -and $release.created_at) { $release.created_at }
                       else { $null }
            $date = if ($rawDate -is [datetime] -or $rawDate -is [datetimeoffset]) {
                $rawDate.ToUniversalTime().ToString('yyyy-MM-dd')
            } elseif ("$rawDate" -match '^(\d{4}-\d{2}-\d{2})') {
                $Matches[1]
            } else {
                throw "Release $($release.tag_name) has no valid published_at/created_at date."
            }
            $sidecar = @($release.assets | Where-Object {
                $_.name -eq "$($asset[0].name).sha256" -and
                $_.browser_download_url.StartsWith("https://github.com/$repo/releases/download/", [StringComparison]::Ordinal)
            } | Select-Object -First 1)
            $checksumUrl = if ($sidecar.Count) { $sidecar[0].browser_download_url } else { "https://github.com/$repo/releases/tag/$($release.tag_name)" }
            $sha256 = $null
            if ($asset[0].PSObject.Properties['digest'] -and "$($asset[0].digest)" -match '^sha256:([0-9a-fA-F]{64})$') {
                $sha256 = $Matches[1].ToLowerInvariant()
            }
            $entry = [ordered]@{
                url         = $asset[0].browser_download_url
                version     = $release.tag_name
                date        = $date
                checksumUrl = $checksumUrl
                sha256      = $sha256
                prerelease  = [bool]$release.prerelease
            }
            break
        }
        $editions[$edition] = $entry
    }
    if ($truncated -and @($editions.Values | Where-Object { $null -eq $_ }).Count) { throw 'History limit reached with unresolved editions; keep the previous manifest.' }
    $manifest = [ordered]@{ '_comment' = 'GENERATED by scripts/site/update-download-manifest.ps1; latest published APK per edition, including marked test builds.'; editions = $editions }
    $json = ($manifest | ConvertTo-Json -Depth 6) -replace "`r`n", "`n"
    $dataDir = Join-Path $Root '_data'
    if (-not (Test-FmsFileDoPath -LiteralPath $dataDir -PathType Container)) { New-FmsFileDoItem -ItemType Directory -Path $dataDir -Force | Out-Null }
    (Write-FmsFileDoText ((Join-Path $dataDir 'downloads.json')) ($json + "`n") ([Text.UTF8Encoding]::new($false)))
    $primary = $null
    foreach ($edition in 'standard', 'noLegal', 'vr', 'lite', 'photos', 'legacy', 'wear', 'watchface') {
        $cand = $editions[$edition]
        if ($null -ne $cand -and -not $cand.prerelease) { $primary = $cand; break }
    }
    if ($null -eq $primary) {
        foreach ($edition in 'standard', 'noLegal', 'vr', 'lite', 'photos', 'legacy', 'wear', 'watchface') {
            if ($null -ne $editions[$edition]) { $primary = $editions[$edition]; break }
        }
    }
    if ($null -ne $primary) {
        $tag = [string]$primary.version
        $releaseManifest = [ordered]@{
            '_comment' = 'GENERATED by scripts/site/update-download-manifest.ps1; release-manifest projection of the latest published APK tag for SZA-VER04.'
            version    = ($tag -replace '^v', '')
            tag        = $tag
            date       = $primary.date
            editions   = $editions
        }
        $rmJson = ($releaseManifest | ConvertTo-Json -Depth 6) -replace "`r`n", "`n"
        (Write-FmsFileDoText ((Join-Path $dataDir 'release-manifest.json')) ($rmJson + "`n") ([Text.UTF8Encoding]::new($false)))
    }
    $renderDownloadsDoc = Join-Path $PSScriptRoot 'render-downloads-doc.ps1'
    if ((Test-FmsFileDoPath -LiteralPath $renderDownloadsDoc -PathType Leaf) -and (Test-FmsFileDoPath -LiteralPath (Join-Path $Root 'docs/DOWNLOADS.md') -PathType Leaf)) {
        & $renderDownloadsDoc -Root $Root
        if ($LASTEXITCODE -ne 0) { throw "render-downloads-doc.ps1 failed with exit code $LASTEXITCODE" }
    }
    Write-Host 'update-download-manifest: PASS'
    exit 0
} catch { Write-Host "update-download-manifest: FAIL - $_"; exit 1 }
