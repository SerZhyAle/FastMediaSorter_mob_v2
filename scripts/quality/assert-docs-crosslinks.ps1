# Quality Gate: Assert Documentation Cross-Links and Bookmarks
# Part of S2945 (Documentation Corpus Foundation); site-address resolution by S3540.
#
# Every href/src of every page under -Path is resolved the way GitHub Pages serves it: against the
# page's own site address, and looked up in the set of addresses the Jekyll source publishes.
# A page with a front-matter `permalink:` is served at that permalink and NOT at its physical path,
# so a check against the disk alone passed links that 404 on the live site (S3540: 227 of them).
#
# Known broken targets live in -BaselinePath, one address per line. The baseline only shrinks:
#   - a broken target missing from it fails the gate;
#   - a row whose target is no longer broken fails the gate until the row is deleted.
# Targets registered in docs/docs-pages-manifest.jsonl as unwritten pages are bookmarks, non-fatal.
# The root-level landing pages matching -LandingPages join the scan set: their scenario cards link
# into the corpus from outside -Path, and 13 targets x 3 locales were dead there unchecked (S3705).
#
# Exit codes:
#   0 - every link resolves, or is a bookmark, or its target is baselined.
#   1 - a new broken target, a stale baseline row, or the page manifest is missing.
#   2 - -Strict and unwritten bookmarks remain.

[CmdletBinding()]
param (
    [switch]$Strict,
    [switch]$CheckFragments,
    [string]$Path = "documentation",
    [string]$LandingPages = "index*.html",
    [string]$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path,
    [string]$BaselinePath = (Join-Path $PSScriptRoot 'docs-crosslinks-baseline.txt')
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } } }

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

$repoRoot = (Resolve-Path $RepoRoot).Path.TrimEnd('\', '/')
$docRoot = Join-Path $repoRoot $Path
. (Join-Path $PSScriptRoot '../docs/lib/site-base.ps1')
$siteBaseUrl = Get-SiteBaseUrl -RepoRoot $repoRoot
$siteBasePath = ([uri]$siteBaseUrl).AbsolutePath.TrimEnd('/')
$absoluteSitePrefix = '^(?:' + [regex]::Escape($siteBaseUrl) + '|' +
    [regex]::Escape($script:LegacySiteBaseUrl) + ')(?=/|[?#]|$)/?'
$siteBasePathPrefix = '^' + [regex]::Escape($siteBasePath) + '(?=/|$)'

$pageManifestPath = Join-Path $repoRoot 'docs/docs-pages-manifest.jsonl'
if (-not (Test-FmsFileDoPath $pageManifestPath)) {
    Write-Host "assert-docs-crosslinks: FAIL - page manifest missing at $pageManifestPath" -ForegroundColor Red
    exit 1
}
if (-not (Test-FmsFileDoPath $docRoot)) {
    Write-Host "assert-docs-crosslinks: Directory '$Path' not found. Skipping check." -ForegroundColor Yellow
    exit 0
}

$manifestPages = @{}
$manifestPaths = @{}
foreach ($line in Get-FmsFileDoContent $pageManifestPath) {
    if ([string]::IsNullOrWhiteSpace($line)) { continue }
    $p = ConvertFrom-Json $line
    if ($p.page_id) { $manifestPages[$p.page_id] = $p }
    if ($p.canonical_path) { $manifestPaths[$p.canonical_path.Replace('\', '/').TrimStart('/')] = $p }
}

# 1. The published address set. Jekyll's source is the repository root; _config.yml `exclude`
#    and every `_`/`.`-prefixed path are not published.
$exclude = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
foreach ($n in 'node_modules', 'vendor', 'Gemfile', 'Gemfile.lock') { [void]$exclude.Add($n) }
$configPath = Join-Path $repoRoot '_config.yml'
if (Test-FmsFileDoPath $configPath) {
    $inExclude = $false
    foreach ($line in Get-FmsFileDoContent $configPath) {
        if ($line -match '^exclude:\s*$') { $inExclude = $true; continue }
        if ($inExclude) {
            if ($line -match '^\s+-\s+["'']?([^"''\s#]+)') { [void]$exclude.Add($Matches[1].TrimEnd('/')) }
            elseif ($line -match '^\S') { $inExclude = $false }
        }
    }
}

function Get-Permalink([string]$fullName) {
    $reader = [System.IO.StreamReader]::new($fullName)
    try {
        if ($reader.ReadLine() -notmatch '^---\s*$') { return $null }
        for ($i = 0; $i -lt 80; $i++) {
            $l = $reader.ReadLine()
            if ($null -eq $l -or $l -match '^---\s*$') { return $null }
            if ($l -match '^permalink:\s*["'']?([^"''\s]+)') { return $Matches[1] }
        }
        return $null
    }
    finally { $reader.Dispose() }
}

# A nested exclude ('docs/media-exchange-portal/README.md') is honoured as Jekyll does.
$nestedExclude = @($exclude | Where-Object { $_.Contains('/') })
$addresses = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
$pageAddress = @{}
$addressFiles = @{}
$topEntries = Get-FmsFileDoChildItem -LiteralPath $repoRoot -Force | Where-Object { $_.Name -notmatch '^[._]' -and -not $exclude.Contains($_.Name) }
foreach ($top in $topEntries) {
    $files = if ($top.PSIsContainer) {
        Get-FmsFileDoChildItem -LiteralPath $top.FullName -Recurse -File -Force |
            Where-Object { $_.FullName.Substring($repoRoot.Length) -notmatch '[\\/][._]' }
    } else { @($top) }
    foreach ($f in $files) {
        $rel = $f.FullName.Substring($repoRoot.Length + 1).Replace('\', '/')
        if (@($nestedExclude | Where-Object { $rel -ieq $_ -or $rel.StartsWith("$_/", [StringComparison]::OrdinalIgnoreCase) }).Count -gt 0) { continue }
        $isPage = $f.Extension -in '.md', '.markdown', '.html'
        $permalink = if ($isPage) { Get-Permalink $f.FullName } else { $null }
        $address = if ($permalink) { $permalink.TrimStart('/') }
        elseif ($f.Extension -in '.md', '.markdown') { $rel -replace '\.(md|markdown)$', '.html' }
        else { $rel }
        if (-not $permalink -and $address -match '(^|/)README\.html$') { [void]$addresses.Add(($address -replace 'README\.html$', 'index.html')) }
        if ($address -eq '' -or $address.EndsWith('/')) { $address += 'index.html' }
        [void]$addresses.Add($address)
        $pageAddress[$rel] = $address
        $addressFiles[$address] = $f.FullName
    }
}

function Test-Address([string]$target) {
    return $addresses.Contains($target) -or $addresses.Contains("$target/index.html") -or $addresses.Contains("$target.html")
}

# Fragment validation uses published HTML IDs, cached per target. Markdown headings require
# Jekyll rendering and are intentionally left to the rendered-site checker.
$fragmentCache = @{}
$fragmentFailures = [System.Collections.Generic.List[string]]::new()
function Test-HtmlFragment([string]$ownAddress, [string]$href) {
    if (-not $CheckFragments -or -not $href.Contains('#')) { return }
    $normalized = [Net.WebUtility]::HtmlDecode($href)
    if ($normalized -match $absoluteSitePrefix) { $normalized = $normalized -replace $absoluteSitePrefix, '/' }
    elseif ($normalized -match '^(?:[a-z]+:|//|\{)') { return }
    elseif ($siteBasePath -and $normalized -match $siteBasePathPrefix) {
        $normalized = $normalized.Substring($siteBasePath.Length)
    }
    $uri = [Uri]::new([Uri]::new("https://docs.invalid/$ownAddress"), $normalized)
    $target = [Uri]::UnescapeDataString($uri.AbsolutePath.TrimStart('/'))
    if ($target -eq '' -or $target.EndsWith('/')) { $target += 'index.html' }
    if (-not $addressFiles.ContainsKey($target)) { return }
    $file = $addressFiles[$target]
    if ([IO.Path]::GetExtension($file) -ne '.html') { return }
    $fragment = [Uri]::UnescapeDataString($uri.Fragment.TrimStart('#')) -replace ':~:text=.*$', ''
    if (-not $fragment) { return }
    if (-not $fragmentCache.ContainsKey($file)) {
        $ids = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
        $raw = (Read-FmsFileDoText ($file))
        foreach ($match in [regex]::Matches($raw, '(?:id|name)\s*=\s*["'']([^"'']+)["'']', 'IgnoreCase')) {
            [void]$ids.Add([Net.WebUtility]::HtmlDecode($match.Groups[1].Value))
        }
        $fragmentCache[$file] = $ids
    }
    if (-not $fragmentCache[$file].Contains($fragment)) {
        $fragmentFailures.Add("$ownAddress -> $href (missing fragment '$fragment')")
    }
}

# 2. Resolve every link of every page under -Path against the page's own address.
$docFiles = Get-FmsFileDoChildItem -Path $docRoot -Recurse -File -Include *.html, *.md |
    Where-Object { $_.FullName.Substring($docRoot.Length) -notmatch '[\\/]temp[\\/]' }
if ($LandingPages) { $docFiles = @($docFiles) + @(Get-FmsFileDoChildItem -Path $repoRoot -File -Filter $LandingPages) }
$validLinks = 0
$bookmarks = [System.Collections.Generic.List[object]]::new()
$broken = [ordered]@{}
$resolved = @{}
# obtainium: is the app-install deep link of the landing "Add to Obtainium" button - an address the
# Obtainium app answers, never a page of this site, so it is not looked up in the address set.
$externalPattern = '^(https?:|//|mailto:|javascript:|tel:|data:|obtainium:|#|\{\{|\{%)'

foreach ($file in $docFiles) {
    $fileRelPath = $file.FullName.Substring($repoRoot.Length + 1).Replace('\', '/')
    $own = $pageAddress[$fileRelPath]
    if (-not $own) { $own = $fileRelPath }
    $base = if ($own.Contains('/')) { $own.Substring(0, $own.LastIndexOf('/') + 1) } else { '' }
    $content = (Read-FmsFileDoText ($file.FullName))

    foreach ($m in [regex]::Matches($content, '(?:href|src)=["'']([^"'']+)["'']')) {
        $rawHref = $m.Groups[1].Value
        Test-HtmlFragment $own $rawHref
        $key = "$base|$rawHref"
        if (-not $resolved.ContainsKey($key)) {
            $h = $rawHref
            if ($h -match $absoluteSitePrefix) { $h = $h -replace $absoluteSitePrefix, '/' }
            elseif ($h -match $externalPattern) { $resolved[$key] = ''; $validLinks++; continue }
            $h = $h -replace '[?#].*$', ''
            if (-not $h) { $resolved[$key] = ''; $validLinks++; continue }
            $joined = if ($h.StartsWith('/')) {
                ($h -replace $siteBasePathPrefix, '').TrimStart('/')
            } else {
                $base + $h
            }
            $parts = [System.Collections.Generic.List[string]]::new()
            foreach ($seg in $joined.Split('/')) {
                if ($seg -eq '..') { if ($parts.Count -gt 0) { $parts.RemoveAt($parts.Count - 1) } }
                elseif ($seg -ne '.') { $parts.Add($seg) }
            }
            $target = [Uri]::UnescapeDataString([string]::Join('/', $parts))
            if ($target -eq '' -or $target.EndsWith('/')) { $target += 'index.html' }
            $resolved[$key] = if (Test-Address $target) { '' } else { $target }
        }
        $target = $resolved[$key]
        if (-not $target) { $validLinks++; continue }

        if ($manifestPaths.ContainsKey($target)) {
            $rec = $manifestPaths[$target]
            $bookmarks.Add([PSCustomObject]@{ SourceFile = $fileRelPath; Link = $rawHref; PageId = $rec.page_id; OwnerTicket = $rec.ticket; TargetTitle = $rec.title })
            continue
        }
        if (-not $broken.Contains($target)) { $broken[$target] = [System.Collections.Generic.List[string]]::new() }
        $broken[$target].Add("$fileRelPath -> $rawHref")
    }

    foreach ($bm in [regex]::Matches($content, 'class=["''][^"'']*doc-bookmark[^"'']*["''][^>]*data-page-id=["'']([^"'']+)["'']')) {
        $pageIdTarget = $bm.Groups[1].Value
        $rec = if ($manifestPages.ContainsKey($pageIdTarget)) { $manifestPages[$pageIdTarget] } else { $null }
        $bookmarks.Add([PSCustomObject]@{
                SourceFile = $fileRelPath; Link = "page_id:$pageIdTarget"; PageId = $pageIdTarget
                OwnerTicket = if ($rec) { $rec.ticket } else { 'Unknown' }
                TargetTitle = if ($rec) { $rec.title } else { 'Unregistered' }
            })
    }
}

# 3. Judge broken targets against the shrink-only baseline.
$baseline = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
if (Test-FmsFileDoPath $BaselinePath) {
    foreach ($line in Get-FmsFileDoContent $BaselinePath) {
        $entry = ($line -replace '#.*$', '').Trim()
        if ($entry) { [void]$baseline.Add($entry.TrimStart('/')) }
    }
}
$newBroken = @($broken.Keys | Where-Object { -not $baseline.Contains($_) })
$knownBroken = @($broken.Keys | Where-Object { $baseline.Contains($_) })
$stale = @($baseline | Where-Object { -not $broken.Contains($_) })
$brokenRefs = 0
foreach ($k in $broken.Keys) { $brokenRefs += $broken[$k].Count }

Write-Host "=== Documentation Cross-Links & Bookmarks Report ===" -ForegroundColor Cyan
Write-Host "Scanned files:       $($docFiles.Count)"
Write-Host "Site addresses:      $($addresses.Count)"
Write-Host "Valid active links:  $validLinks"
Write-Host "Valid bookmarks:     $($bookmarks.Count)"
Write-Host "Broken targets:      $($broken.Count) ($brokenRefs reference(s)); baselined $($knownBroken.Count), new $($newBroken.Count)"

if ($bookmarks.Count -gt 0) {
    Write-Host "`n--- Bookmarks (Unwritten pages with target owner ticket) ---" -ForegroundColor Yellow
    foreach ($b in $bookmarks) {
        Write-Host "  Bookmark: $($b.PageId) -> [$($b.OwnerTicket)] '$($b.TargetTitle)' (in $($b.SourceFile))" -ForegroundColor Gray
    }
}
if ($knownBroken.Count -gt 0) {
    Write-Host "`n--- Known broken targets (baselined in $([IO.Path]::GetFileName($BaselinePath))) ---" -ForegroundColor Yellow
    foreach ($t in $knownBroken) { Write-Host "  $t ($($broken[$t].Count) reference(s))" -ForegroundColor Gray }
}

$failed = $false
if ($fragmentFailures.Count -gt 0) {
    $failed = $true
    Write-Host "assert-docs-crosslinks: FAILED ($($fragmentFailures.Count) missing HTML fragment(s)):" -ForegroundColor Red
    foreach ($failure in ($fragmentFailures | Select-Object -First 20)) { Write-Host "  $failure" }
}

if ($newBroken.Count -gt 0) {
    $failed = $true
    Write-Host "`nassert-docs-crosslinks: FAILED ($($newBroken.Count) broken target(s) not in the baseline):" -ForegroundColor Red
    foreach ($t in $newBroken) {
        Write-Host "  - '$t' is not a site address; referenced by:" -ForegroundColor Red
        foreach ($ref in ($broken[$t] | Select-Object -First 5)) { Write-Host "      $ref" -ForegroundColor Red }
        if ($broken[$t].Count -gt 5) { Write-Host "      .. and $($broken[$t].Count - 5) more" -ForegroundColor Red }
    }
    Write-Host "  Fix the link or the target's permalink. A page is served at its front-matter permalink, not at its file path." -ForegroundColor Red
}
if ($stale.Count -gt 0) {
    $failed = $true
    Write-Host "`nassert-docs-crosslinks: FAILED ($($stale.Count) baseline row(s) no longer broken - delete them from $BaselinePath):" -ForegroundColor Red
    foreach ($t in $stale) { Write-Host "  - $t" -ForegroundColor Red }
}
if ($failed) { exit 1 }

if ($Strict -and $bookmarks.Count -gt 0) {
    Write-Host "`nassert-docs-crosslinks: FAILED in -Strict mode ($($bookmarks.Count) unwritten bookmarks remain):" -ForegroundColor Red
    exit 2
}

Write-Host "`nassert-docs-crosslinks: PASS (0 new broken targets; $($knownBroken.Count) baselined)" -ForegroundColor Green
exit 0
