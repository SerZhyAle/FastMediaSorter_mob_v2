<#
.SYNOPSIS
    Generator for the documentation A-Z subject index (S2969).

.DESCRIPTION
    Manual tool: generator for documentation subject index and topic catalog.
    Compiles docs/termbase.jsonl, docs/docs-pages-manifest.jsonl, and docs/content/recipes/*.md
    into a comprehensive, searchable A-Z Subject Index under documentation/subject-index.html.

.PARAMETER Check
    When specified, verifies that documentation/subject-index.html matches source inputs and exits 0 on match, 1 on mismatch.

.PARAMETER TermbasePath
    Path to termbase.jsonl.

.PARAMETER ManifestPath
    Path to docs-pages-manifest.jsonl.

.PARAMETER RecipesDir
    Directory holding recipe Markdown files.

.PARAMETER OutputPath
    Output path for subject-index.html.

.NOTES
    Exit codes:
      0 - subject index generated successfully or -Check verified
      1 - input file missing, output outdated on -Check, or Liquid template error
#>

[CmdletBinding()]
param (
    [switch]$Check,
    [string]$Lang = "en",
    [string]$TermbasePath = "docs/termbase.jsonl",
    [string]$ManifestPath = "docs/docs-pages-manifest.jsonl",
    [string]$RecipesDir = "docs/content/recipes",
    [string]$OutputPath
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } }; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

if (-not $OutputPath) {
    if ($Lang -eq 'ru') {
        $OutputPath = "documentation/subject-index-ru.html"
    } elseif ($Lang -eq 'uk') {
        $OutputPath = "documentation/subject-index-uk.html"
    } else {
        $OutputPath = "documentation/subject-index.html"
    }
}

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'DocumentationShell.ps1')
. (Join-Path $PSScriptRoot 'lib/portal-glyphs.ps1')
. (Join-Path $PSScriptRoot 'lib/site-base.ps1')
$siteBase = Get-SiteBaseUrl
$repoRoot = Resolve-Path "$PSScriptRoot/../.."
$termbaseFile = Join-Path $repoRoot $TermbasePath
$manifestFile = Join-Path $repoRoot $ManifestPath
$recipesFolder = Join-Path $repoRoot $RecipesDir
$outFile = Join-Path $repoRoot $OutputPath

if (-not (Test-FmsFileDoPath $termbaseFile)) {
    Write-Error "generate-subject-index: Termbase file missing at $termbaseFile"
    exit 1
}

if (-not (Test-FmsFileDoPath $manifestFile)) {
    Write-Error "generate-subject-index: Manifest file missing at $manifestFile"
    exit 1
}

# 1. Load manifest pages
$manifestPages = @{}
Get-FmsFileDoContent $manifestFile -Encoding utf8 | ForEach-Object {
    if (-not [string]::IsNullOrWhiteSpace($_)) {
        $p = ConvertFrom-Json $_
        # A page withdrawn with its capability (retire-docs-page.ps1) leaves the index in the same build.
        if ($p.page_id -and $p.is_published -ne $false) {
            $manifestPages[$p.page_id] = $p
        }
    }
}

# Load Russian frontmatters and definitions if active language is RU
$ruDefs = $null
if ($Lang -eq 'ru') {
    $ruDefsPath = Join-Path $repoRoot "scripts/docs/lib/termbase-definitions-ru.json"
    if (Test-FmsFileDoPath $ruDefsPath) {
        $ruDefs = Get-FmsFileDoContent $ruDefsPath -Raw -Encoding utf8 | ConvertFrom-Json
    }

    $ruPagesInfo = @{}
    $ruRecipesFolder = Join-Path $repoRoot "docs/content/recipes-ru"
    if (Test-FmsFileDoPath $ruRecipesFolder) {
        $ruMdFiles = Get-FmsFileDoChildItem -Path $ruRecipesFolder -Filter "*.md" -File
        foreach ($file in $ruMdFiles) {
            $content = Get-FmsFileDoContent $file.FullName -Raw -Encoding utf8
            if ($content -match '(?s)^---\r?\n(.*?)\r?\n---') {
                $fm = $Matches[1]
                $pageId = if ($fm -match '(?m)^page_id:\s*(.+)$') { $Matches[1].Trim().Trim('"').Trim("'") } else { $null }
                $title = if ($fm -match '(?m)^title:\s*(.+)$') { $Matches[1].Trim().Trim('"').Trim("'") } else { $null }
                $desc = if ($fm -match '(?m)^description:\s*(.+)$') { $Matches[1].Trim().Trim('"').Trim("'") } else { $null }
                $cat = if ($fm -match '(?m)^category:\s*(.+)$') { $Matches[1].Trim().Trim('"').Trim("'") } else { $null }
                $canonUrl = if ($fm -match '(?m)^canonical_url:\s*(.+)$') { $Matches[1].Trim().Trim('"').Trim("'") } else { $null }

                if ($pageId) {
                    $ruPagesInfo[$pageId] = @{
                        Title = $title
                        Description = $desc
                        Category = $cat
                        CanonicalPath = $canonUrl
                    }
                }
            }
        }
    }
}

# 2. Load termbase entries
$terms = [System.Collections.Generic.List[object]]::new()
Get-FmsFileDoContent $termbaseFile -Encoding utf8 | ForEach-Object {
    if (-not [string]::IsNullOrWhiteSpace($_)) {
        $t = ConvertFrom-Json $_
        $terms.Add($t)
    }
}

# 3. Aggregate Index Entries
# An index entry maps: Title, Letter, Category, Platforms, Description, References (List of { Title, Url })
$indexEntries = [System.Collections.Generic.List[object]]::new()
$seenTopics = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::OrdinalIgnoreCase)

function Escape-Html([string]$text) {
    if ([string]::IsNullOrEmpty($text)) { return "" }
    return [System.Web.HttpUtility]::HtmlEncode($text)
}

function Format-CategoryBadge([string]$cat) {
    if ($Lang -eq 'ru') {
        switch ($cat) {
            'entity'             { return '<span class="doc-badge doc-badge-sm doc-badge-music">Сущность</span>' }
            'navigation_surface' { return '<span class="doc-badge doc-badge-sm doc-badge-video">Навигация</span>' }
            'feature_action'     { return '<span class="doc-badge doc-badge-sm doc-badge-image">Функция / Действие</span>' }
            'concept'            { return '<span class="doc-badge doc-badge-sm doc-badge-docs">Понятие</span>' }
            'hardware'           { return '<span class="doc-badge doc-badge-sm doc-badge-other">Устройство</span>' }
            'flavor'             { return '<span class="doc-badge doc-badge-sm doc-badge-standard">Редакция</span>' }
            'protocol'           { return '<span class="doc-badge doc-badge-sm doc-badge-docs">Протокол</span>' }
            'format'             { return '<span class="doc-badge doc-badge-sm doc-badge-video">Формат</span>' }
            'setting'            { return '<span class="doc-badge doc-badge-sm doc-badge-standard">Настройка</span>' }
            default              { return "<span class=`"doc-badge doc-badge-sm`">$(Escape-Html $cat)</span>" }
        }
    } else {
        switch ($cat) {
            'entity'             { return '<span class="doc-badge doc-badge-sm doc-badge-music">Entity</span>' }
            'navigation_surface' { return '<span class="doc-badge doc-badge-sm doc-badge-video">Navigation</span>' }
            'feature_action'     { return '<span class="doc-badge doc-badge-sm doc-badge-image">Feature / Action</span>' }
            'concept'            { return '<span class="doc-badge doc-badge-sm doc-badge-docs">Concept</span>' }
            'hardware'           { return '<span class="doc-badge doc-badge-sm doc-badge-other">Hardware</span>' }
            'flavor'             { return '<span class="doc-badge doc-badge-sm doc-badge-standard">Edition / Flavor</span>' }
            'protocol'           { return '<span class="doc-badge doc-badge-sm doc-badge-docs">Protocol</span>' }
            'format'             { return '<span class="doc-badge doc-badge-sm doc-badge-video">Format</span>' }
            'setting'            { return '<span class="doc-badge doc-badge-sm doc-badge-standard">Setting</span>' }
            default              { return "<span class=`"doc-badge doc-badge-sm`">$(Escape-Html $cat)</span>" }
        }
    }
}

function Format-PlatformsBadges($platforms) {
    if (-not $platforms -or $platforms.Count -eq 0) { return "" }
    $badges = [System.Collections.Generic.List[string]]::new()
    foreach ($plat in $platforms) {
        switch ($plat) {
            'phone' {
                $label = if ($Lang -eq 'en') { 'Phone' } else { 'Телефон' }
                $badges.Add('<span class="doc-device-badge">' + (Get-PortalGlyph 'device.phone') + $label + '</span>')
            }
            'wear'  { $badges.Add('<span class="doc-device-badge doc-device-badge--wear">' + (Get-PortalGlyph 'source.watch') + 'Wear OS</span>') }
            'vr'    { $badges.Add('<span class="doc-device-badge doc-device-badge--vr">' + (Get-PortalGlyph 'device.vr-headset') + 'VR</span>') }
            'tv'    {
                $label = if ($Lang -eq 'en') { 'TV / D-Pad' } else { 'ТВ / D-Pad' }
                $badges.Add('<span class="doc-device-badge doc-device-badge--tv">' + (Get-PortalGlyph 'device.tv') + $label + '</span>')
            }
            default { $badges.Add("<span class=`"doc-badge doc-badge-sm`">$(Escape-Html $plat)</span>") }
        }
    }
    return [string]::Join(' ', $badges)
}

$sortedManifestPages = @($manifestPages.Values | Sort-Object -Property page_id)

# Helper to find matching recipe pages for a term
function Find-TermPages($term) {
    $matched = [System.Collections.Generic.List[object]]::new()
    $termId = $term.id
    $termName = if ($Lang -eq 'ru' -and $term.locales -and $term.locales.ru) {
        [string]$term.locales.ru
    } elseif ($Lang -eq 'uk' -and $term.locales -and $term.locales.uk) {
        [string]$term.locales.uk
    } else {
        [string]$term.canonical_en
    }
    $termCanonEn = [string]$term.canonical_en

    # Try finding by explicit category or keyword
    foreach ($p in $sortedManifestPages) {
        $pTitle = if ($ruPagesInfo -and $ruPagesInfo.ContainsKey($p.page_id) -and $ruPagesInfo[$p.page_id].Title) { $ruPagesInfo[$p.page_id].Title } else { $p.title }
        $pCanon = if ($ruPagesInfo -and $ruPagesInfo.ContainsKey($p.page_id) -and $ruPagesInfo[$p.page_id].CanonicalPath) { $ruPagesInfo[$p.page_id].CanonicalPath } else { $p.canonical_path }

        $found = $false
        if ($pCanon) {
            $base = [System.IO.Path]::GetFileNameWithoutExtension($pCanon)
            if ($base -like "*$termId*" -or $pTitle -like "*$termName*" -or $pTitle -like "*$termCanonEn*" -or $p.title -like "*$termCanonEn*") {
                $found = $true
            }
        }
        if ($found) {
            $relUrl = $pCanon.TrimStart('/')
            if ($relUrl.StartsWith('documentation/')) {
                $relUrl = $relUrl.Substring('documentation/'.Length)
            }
            $matched.Add([pscustomobject]@{
                Title = $pTitle
                Url = $relUrl
            })
        }
    }
    return @($matched | Sort-Object -Property Title)
}

# Add Termbase Entries
foreach ($t in ($terms | Sort-Object -Property {
    if ($Lang -eq 'uk' -and $_.locales -and $_.locales.uk) { $_.locales.uk.ToLowerInvariant() }
    elseif ($Lang -eq 'ru' -and $_.locales -and $_.locales.ru) { $_.locales.ru.ToLowerInvariant() }
    else { $_.canonical_en.ToLowerInvariant() }
})) {
    $termName = if ($Lang -eq 'uk' -and $t.locales -and $t.locales.uk) {
        [string]$t.locales.uk
    } elseif ($Lang -eq 'ru' -and $t.locales -and $t.locales.ru) {
        [string]$t.locales.ru
    } else {
        [string]$t.canonical_en
    }
    if ([string]::IsNullOrWhiteSpace($termName)) { continue }

    $desc = if ($Lang -eq 'ru' -and $ruDefs -and $ruDefs.($t.id) -and $ruDefs.($t.id).def) {
        $ruDefs.($t.id).def
    } else {
        $t.definition_en
    }

    $pages = Find-TermPages $t
    $topicRecord = [ordered]@{
        Title = $termName
        Category = $t.category
        Platforms = $t.platforms
        Description = $desc
        References = $pages
        Kind = "term"
        Id = $t.id
    }
    $indexEntries.Add($topicRecord)
    [void]$seenTopics.Add($termName)
}

# Add Recipe Pages directly as indexed topics
foreach ($p in $sortedManifestPages) {
    $pTitle = if ($ruPagesInfo -and $ruPagesInfo.ContainsKey($p.page_id) -and $ruPagesInfo[$p.page_id].Title) { $ruPagesInfo[$p.page_id].Title } else { $p.title }
    $pDesc = if ($ruPagesInfo -and $ruPagesInfo.ContainsKey($p.page_id) -and $ruPagesInfo[$p.page_id].Description) { $ruPagesInfo[$p.page_id].Description } else { $p.description }
    $pCat = if ($ruPagesInfo -and $ruPagesInfo.ContainsKey($p.page_id) -and $ruPagesInfo[$p.page_id].Category) { $ruPagesInfo[$p.page_id].Category } else { $p.category }
    $pCanon = if ($ruPagesInfo -and $ruPagesInfo.ContainsKey($p.page_id) -and $ruPagesInfo[$p.page_id].CanonicalPath) { $ruPagesInfo[$p.page_id].CanonicalPath } else { $p.canonical_path }

    if ([string]::IsNullOrWhiteSpace($pTitle) -or $seenTopics.Contains($pTitle)) { continue }

    $relUrl = if ($pCanon) {
        $r = $pCanon.TrimStart('/')
        if ($r.StartsWith('documentation/')) { $r.Substring('documentation/'.Length) } else { $r }
    } else { if ($Lang -eq 'ru') { "index-ru.html" } elseif ($Lang -eq 'uk') { "index-uk.html" } else { "index.html" } }

    $cat = switch -wildcard ($pCat) {
        "*Wear*"     { "hardware" }
        "*VR*"       { "hardware" }
        "*Streams*"  { "feature_action" }
        "*Settings*" { "setting" }
        "*Editions*" { "flavor" }
        "*Network*"  { "protocol" }
        "*Трансляции*" { "feature_action" }
        "*Настройки*"  { "setting" }
        "*Редакции*"   { "flavor" }
        "*Сеть*"       { "protocol" }
        "*Часы*"       { "hardware" }
        default      { "concept" }
    }

    $plats = [System.Collections.Generic.List[string]]::new()
    if ($pCat -like "*Wear*" -or $pCat -like "*Часы*") { $plats.Add("wear") }
    elseif ($pCat -like "*VR*") { $plats.Add("vr") }
    else { $plats.Add("phone") }

    $pageRefs = [System.Collections.Generic.List[object]]::new()
    $pageRefs.Add([pscustomobject]@{
        Title = $pTitle
        Url = $relUrl
    })

    $finalDesc = if ($pDesc) {
        $pDesc
    } elseif ($Lang -eq 'ru') {
        "Руководство и рецепт для «$pTitle»."
    } elseif ($Lang -eq 'uk') {
        "Посібник та рецепт для «$pTitle»."
    } else {
        "Documentation recipe and user guide for $pTitle."
    }

    $topicRecord = [ordered]@{
        Title = $pTitle
        Category = $cat
        Platforms = $plats
        Description = $finalDesc
        References = $pageRefs
        Kind = "page"
        Id = $p.page_id
    }
    $indexEntries.Add($topicRecord)
    [void]$seenTopics.Add($pTitle)
}

# Sort topics alphabetically
$sortedEntries = @($indexEntries | Sort-Object -Property @{ Expression = { $_.Title.ToLowerInvariant() } })

# Group by first letter
$grouped = [ordered]@{}
if ($Lang -eq 'ru' -or $Lang -eq 'uk') {
    $alphabet = if ($Lang -eq 'uk') {
        @('А','Б','В','Г','Ґ','Д','Е','Є','Ж','З','И','І','Ї','Й','К','Л','М','Н','О','П','Р','С','Т','У','Ф','Х','Ц','Ч','Ш','Щ','Ю','Я')
    } else {
        @('А','Б','В','Г','Д','Е','Ж','З','И','К','Л','М','Н','О','П','Р','С','Т','У','Ф','Х','Ц','Ч','Ш','Щ','Э','Ю','Я')
    }
    foreach ($c in $alphabet) {
        $grouped[$c] = [System.Collections.Generic.List[object]]::new()
    }
} else {
    for ($i = [int][char]'A'; $i -le [int][char]'Z'; $i++) {
        $char = [string][char]$i
        $grouped[$char] = [System.Collections.Generic.List[object]]::new()
    }
}
$grouped['#'] = [System.Collections.Generic.List[object]]::new()

foreach ($entry in $sortedEntries) {
    $first = $entry.Title.Trim().Substring(0, 1).ToUpperInvariant()
    if ($grouped.Contains($first)) {
        $grouped[$first].Add($entry)
    } else {
        $grouped['#'].Add($entry)
    }
}

# Build HTML
$sb = [System.Text.StringBuilder]::new()

$pagePermalink = if ($Lang -eq 'ru') { "/documentation/subject-index-ru.html" } elseif ($Lang -eq 'uk') { "/documentation/subject-index-uk.html" } else { "/documentation/subject-index.html" }
$pageHtmlLang = if ($Lang -eq 'ru') { "ru" } elseif ($Lang -eq 'uk') { "uk" } else { "en" }
$pageTitle = if ($Lang -eq 'ru') { "Предметный указатель (А-Я) - Fast Media Sorter & Organizer" } elseif ($Lang -eq 'uk') { "Предметний покажчик (А-Я) - Fast Media Sorter & Organizer" } else { "Subject Index (A-Z) - Fast Media Sorter & Organizer" }
$pageDesc = if ($Lang -eq 'ru') { "Алфавитный предметный указатель, каталог тем и ключевых слов для документации Fast Media Sorter & Organizer по всем 105 руководствам и рецептам." } elseif ($Lang -eq 'uk') { "Алфавітний предметний покажчик, каталог тем і ключових слів для документації Fast Media Sorter & Organizer за всіма 105 посібниками та рецептами." } else { "Alphabetical subject index, topic directory, and keyword catalog for Fast Media Sorter & Organizer documentation across all 105 guides and recipes." }
$pageLocale = if ($Lang -eq 'ru') { "ru_RU" } elseif ($Lang -eq 'uk') { "uk_UA" } else { "en_US" }

$null = $sb.AppendLine(@"
---
permalink: $pagePermalink
layout: null
---
<!DOCTYPE html>
<html lang="$pageHtmlLang">

<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <title>$pageTitle</title>
    <meta name="description" content="$pageDesc">
    <link rel="canonical" href="$siteBase$pagePermalink">
    <link rel="alternate" hreflang="en" href="$siteBase/documentation/subject-index.html">
    <link rel="alternate" hreflang="ru" href="$siteBase/documentation/subject-index-ru.html">
    <link rel="alternate" hreflang="uk" href="$siteBase/documentation/subject-index-uk.html">
    <link rel="alternate" hreflang="x-default" href="$siteBase/documentation/subject-index.html">
    <meta property="og:type" content="article">
    <meta property="og:url" content="$siteBase$pagePermalink">
    <meta property="og:title" content="$pageTitle">
    <meta property="og:description" content="$pageDesc">
    <meta property="og:image" content="$siteBase/assets/og/og-image.png">
    <meta property="og:image:width" content="1200">
    <meta property="og:image:height" content="630">
    <meta property="og:image:alt" content="Fast Media Sorter &amp; Organizer">
    <meta property="og:locale" content="$pageLocale">
    <meta property="og:site_name" content="Fast Media Sorter &amp; Organizer">
    <meta name="twitter:card" content="summary_large_image">
    <meta name="twitter:title" content="$pageTitle">
    <meta name="twitter:description" content="$pageDesc">
    <meta name="twitter:image" content="$siteBase/assets/og/og-image.png">
    <script type="application/ld+json">
{
  "@context": "https://schema.org",
  "@graph": [
    {
      "@type": "BreadcrumbList",
      "itemListElement": [
        {
          "@type": "ListItem",
          "position": 1,
          "name": "Home",
          "item": "$siteBase/"
        },
        {
          "@type": "ListItem",
          "position": 2,
          "name": "Documentation",
          "item": "$siteBase/documentation/"
        },
        {
          "@type": "ListItem",
          "position": 3,
          "name": "Subject Index",
          "item": "$siteBase/documentation/subject-index.html"
        }
      ]
    },
    {
      "@type": "CollectionPage",
      "isPartOf": { "@type": "WebSite", "@id": "$siteBase/", "url": "$siteBase/", "name": "Fast Media Sorter & Organizer" },
      "name": "Fast Media Sorter & Organizer Subject Index",
      "description": "Alphabetical subject index, topic directory, and keyword catalog for Fast Media Sorter & Organizer documentation across all 105 guides and recipes.",
      "inLanguage": "en",
      "url": "$siteBase/documentation/subject-index.html"
    }
  ]
}
    </script>

    <link rel="icon" type="image/x-icon" href="../favicon.ico">
    <link rel="icon" type="image/svg+xml" href="../favicon.svg">
    <link rel="icon" type="image/png" sizes="32x32" href="../favicon-32x32.png">
    <link rel="icon" type="image/png" sizes="16x16" href="../favicon-16x16.png">

    <!-- Pre-paint theme resolver -->
    <script>
        (function () {
            try {
                var t = localStorage.getItem('sza-theme');
                if (t !== 'dark' && t !== 'light') t = matchMedia('(prefers-color-scheme: light)').matches ? 'light' : 'dark';
                document.documentElement.setAttribute('data-theme', t);
                var l = localStorage.getItem('sza-lang');
                if (l === 'uk') l = 'ua';
                if (l !== 'ru' && l !== 'en' && l !== 'ua') {
                    var n = (navigator.language || 'en').toLowerCase();
                    l = n.indexOf('ru') === 0 ? 'ru' : n.indexOf('uk') === 0 ? 'ua' : 'en';
                }
                document.documentElement.setAttribute('data-lang', l);
            } catch (e) { }
        }());
    </script>

    <!-- Typography -->
    <link rel="preconnect" href="https://fonts.googleapis.com">
    <link rel="preconnect" href="https://fonts.gstatic.com" crossorigin>
    <link href="https://fonts.googleapis.com/css2?family=Manrope:wght@400;500;600;700;800&family=Golos+Text:wght@400;500;600;700&display=swap" rel="stylesheet">

    <!-- Styles -->
    <link rel="stylesheet" href="../assets/sza-kit.css">
    <link rel="stylesheet" href="../styles.css">
    <link rel="stylesheet" href="assets/docs.css">
</head>

<body class="doc-body">

    <!-- Header Chrome -->
    <header class="doc-header">
        <div class="doc-header-inner">
            <div class="doc-header-start">
                <a class="doc-header-brand" href="../index.html">Fast Media Sorter &amp; Organizer<span class="doc-header-brand-dot">.</span></a>
                <a href="index$(if ($Lang -eq 'ru') { '-ru' } elseif ($Lang -eq 'uk') { '-uk' }).html" class="doc-badge doc-badge-sm doc-header-docs-link">Docs</a>
            </div>

            <!-- Header Quick Search Button -->
            <button class="doc-search-trigger" data-search-trigger aria-label="$(if ($Lang -eq 'ru') { 'Поиск по документации' } elseif ($Lang -eq 'uk') { 'Пошук по документації' } else { 'Search Documentation' })">
                $(Get-PortalGlyph 'action.search')
                <span>$(if ($Lang -eq 'ru') { 'Поиск...' } elseif ($Lang -eq 'uk') { 'Пошук...' } else { 'Search...' })</span>
                <kbd>/</kbd>
            </button>

            <nav class="doc-header-nav" aria-label="Main Navigation">
                <a href="overview$(if ($Lang -eq 'ru') { '-ru' } elseif ($Lang -eq 'uk') { '-uk' }).html" class="doc-header-link">$(if ($Lang -eq 'ru') { 'Обзор' } elseif ($Lang -eq 'uk') { 'Огляд' } else { 'Overview' })</a>
                <a href="general/glossary$(if ($Lang -eq 'ru') { '-ru' } elseif ($Lang -eq 'uk') { '-uk' }).html" class="doc-header-link">$(if ($Lang -eq 'ru') { 'Словарь' } elseif ($Lang -eq 'uk') { 'Словник' } else { 'Glossary' })</a>
                <a href="subject-index$(if ($Lang -eq 'ru') { '-ru' } elseif ($Lang -eq 'uk') { '-uk' }).html" class="doc-header-link active">$(if ($Lang -eq 'ru') { 'Указатель' } elseif ($Lang -eq 'uk') { 'Покажчик' } else { 'Index' })</a>
                <a href="design-system/index.html" class="doc-header-link">Design System</a>
                <a href="https://github.com/SerZhyAle/FastMediaSorter_mob_v2" target="_blank" rel="noopener" class="doc-header-link doc-link-external">GitHub</a>

                <!-- 13-Language Selector -->
                <div class="doc-lang-picker">
                    <button class="doc-lang-btn" id="langBtn" aria-label="Select Language" title="Select Language">$(if ($Lang -eq 'ru') { 'Язык' } elseif ($Lang -eq 'uk') { 'Мова' } else { 'Language' })</button>
                    <div class="doc-lang-menu" id="langMenu" role="menu">
                        <a href="?lang=en" class="doc-lang-item active" data-lang="en"><span>English</span><span class="lang-code">en</span></a>
                        <a href="?lang=es" class="doc-lang-item" data-lang="es"><span>Español</span><span class="lang-code">es</span></a>
                        <a href="?lang=de" class="doc-lang-item" data-lang="de"><span>Deutsch</span><span class="lang-code">de</span></a>
                        <a href="?lang=fr" class="doc-lang-item" data-lang="fr"><span>Français</span><span class="lang-code">fr</span></a>
                        <a href="?lang=it" class="doc-lang-item" data-lang="it"><span>Italiano</span><span class="lang-code">it</span></a>
                        <a href="?lang=pt" class="doc-lang-item" data-lang="pt"><span>Português</span><span class="lang-code">pt</span></a>
                        <a href="?lang=ru" class="doc-lang-item" data-lang="ru"><span>Русский</span><span class="lang-code">ru</span></a>
                        <a href="?lang=uk" class="doc-lang-item" data-lang="uk"><span>Українська</span><span class="lang-code">uk</span></a>
                        <a href="?lang=zh-Hans" class="doc-lang-item" data-lang="zh-Hans"><span>简体中文</span><span class="lang-code">zh</span></a>
                        <a href="?lang=hi" class="doc-lang-item" data-lang="hi"><span>हिन्दी</span><span class="lang-code">hi</span></a>
                        <a href="?lang=bn" class="doc-lang-item" data-lang="bn"><span>বাংলা</span><span class="lang-code">bn</span></a>
                        <a href="?lang=ar" class="doc-lang-item" data-lang="ar"><span>العربية</span><span class="lang-code">ar</span></a>
                        <a href="?lang=ur" class="doc-lang-item" data-lang="ur"><span>اردو</span><span class="lang-code">ur</span></a>
                    </div>
                </div>

                <a href="../index.html" title="Fast Media Sorter &amp; Organizer Home" class="doc-header-home"><img src="../apple-touch-icon.png" alt="Fast Media Sorter &amp; Organizer icon" class="doc-app-icon"></a>
                <button type="button" class="doc-theme-btn" id="themeBtn" aria-label="Switch to light theme" title="Switch to light theme"></button>
            </nav>
        </div>
    </header>

    <div class="doc-container">
        <!-- Breadcrumbs -->
        <nav class="doc-breadcrumbs" aria-label="Breadcrumb">
            <a href="../index.html">$(if ($Lang -eq 'ru') { 'Главная' } elseif ($Lang -eq 'uk') { 'Головна' } else { 'Home' })</a>
            <span class="doc-breadcrumb-separator">/</span>
            <a href="index$(if ($Lang -eq 'ru') { '-ru' } elseif ($Lang -eq 'uk') { '-uk' }).html">$(if ($Lang -eq 'ru') { 'Документация' } elseif ($Lang -eq 'uk') { 'Документація' } else { 'Documentation' })</a>
            <span class="doc-breadcrumb-separator">/</span>
            <span class="doc-breadcrumb-current">$(if ($Lang -eq 'ru') { 'Предметный указатель' } elseif ($Lang -eq 'uk') { 'Предметний покажчик' } else { 'Subject Index' })</span>
        </nav>

        <div class="doc-grid">
            <!-- Sidebar -->
            <aside class="doc-sidebar" aria-label="Documentation Navigation">
                <div class="doc-sidebar-section">
                    <div class="doc-sidebar-title">$(if ($Lang -eq 'ru') { 'Навигация' } elseif ($Lang -eq 'uk') { 'Навігація' } else { 'Navigation Hub' })</div>
                    <ul class="doc-sidebar-list">
                        <li><a href="index$(if ($Lang -eq 'ru') { '-ru' } elseif ($Lang -eq 'uk') { '-uk' }).html" class="doc-sidebar-link">$(if ($Lang -eq 'ru') { 'Главная документации' } elseif ($Lang -eq 'uk') { 'Головна документації' } else { 'Documentation Home' })</a></li>
                        <li><a href="overview$(if ($Lang -eq 'ru') { '-ru' } elseif ($Lang -eq 'uk') { '-uk' }).html" class="doc-sidebar-link">$(if ($Lang -eq 'ru') { 'Обзор возможностей' } elseif ($Lang -eq 'uk') { 'Огляд можливостей' } else { 'Product Overview' })</a></li>
                        <li><a href="subject-index$(if ($Lang -eq 'ru') { '-ru' } elseif ($Lang -eq 'uk') { '-uk' }).html" class="doc-sidebar-link active">$(if ($Lang -eq 'ru') { 'Алфавитный указатель (А-Я)' } elseif ($Lang -eq 'uk') { 'Алфавітний покажчик (А-Я)' } else { 'A-Z Subject Index' })</a></li>
                        <li><a href="general/glossary$(if ($Lang -eq 'ru') { '-ru' } elseif ($Lang -eq 'uk') { '-uk' }).html" class="doc-sidebar-link">$(if ($Lang -eq 'ru') { 'Словарь терминов' } elseif ($Lang -eq 'uk') { 'Словник термінів' } else { 'Glossary of Terms' })</a></li>
                        <li><a href="design-system/index.html" class="doc-sidebar-link">$(if ($Lang -eq 'ru') { 'Дизайн-система' } elseif ($Lang -eq 'uk') { 'Дизайн-система' } else { 'Design System' })</a></li>
                    </ul>
                </div>
                <div class="doc-sidebar-section">
                    <div class="doc-sidebar-title">$(if ($Lang -eq 'ru') { 'Статистика указателя' } elseif ($Lang -eq 'uk') { 'Статистика покажчика' } else { 'Index Stats' })</div>
                    <p class="doc-sidebar-note">
                        $(if ($Lang -eq 'ru') { "Содержит <strong>$($indexEntries.Count)</strong> тем, терминов, форматов и руководств по всем 22 разделам документации." } elseif ($Lang -eq 'uk') { "Містить <strong>$($indexEntries.Count)</strong> тем, термінів, форматів і посібників за всіма 22 розділами документації." } else { "Aggregates <strong>$($indexEntries.Count)</strong> indexed topics, terms, formats, and guides across all 22 documentation areas." })
                    </p>
                </div>
            </aside>

            <!-- Main Index Content -->
            <main class="doc-content" id="main-content">
                <header class="doc-page-header">
                    <h1>$(if ($Lang -eq 'ru') { 'Алфавитный предметный указатель (А-Я)' } elseif ($Lang -eq 'uk') { 'Алфавітний предметний покажчик (А-Я)' } else { 'A-Z Subject & Topic Index' })</h1>
                    <p class="doc-lead">
                        $(if ($Lang -eq 'ru') { 'Быстрый поиск страниц документации, функций, настроек, сетевых протоколов, медиаформатов и терминов в алфавитном порядке.' } elseif ($Lang -eq 'uk') { 'Швидкий пошук сторінок документації, функцій, налаштувань, мережевих протоколів, медіаформатів і термінів в алфавітному порядку.' } else { 'Quickly locate documentation pages, features, settings, network protocols, media formats, and terminology arranged alphabetically.' })
                    </p>
                    <input type="search" id="indexFilter" class="doc-index-filter" placeholder="$(if ($Lang -eq 'ru') { 'Фильтр тем или ключевых слов в указателе (например, SMB, FLAC, Wear, ПИН)...' } elseif ($Lang -eq 'uk') { 'Фільтр тем або ключових слів у покажчику (наприклад, SMB, FLAC, Wear, ПІН)...' } else { 'Filter topics or keywords in index (e.g. SMB, FLAC, Wear, PIN)...' })" aria-label="Filter subject index">
                </header>

                <!-- Alphabetical Jump Navigation Bar -->
                <nav class="doc-alpha-nav" aria-label="Alphabetical Jump Navigation">
"@)

# Render Letter Buttons
foreach ($letter in $grouped.Keys) {
    $count = $grouped[$letter].Count
    if ($count -gt 0) {
        $null = $sb.AppendLine("                    <a href=`"#letter-$letter`" class=`"doc-alpha-btn`">$letter</a>")
    } else {
        $null = $sb.AppendLine("                    <span class=`"doc-alpha-btn disabled`">$letter</span>")
    }
}

$null = $sb.AppendLine(@"
                </nav>

                <!-- Alphabetical Index Sections -->
                <div id="indexSectionsContainer">
"@)

foreach ($letter in $grouped.Keys) {
    $entriesInLetter = $grouped[$letter]
    if ($entriesInLetter.Count -eq 0) { continue }

    $letterItemCountText = if ($Lang -eq 'ru') { "$($entriesInLetter.Count) элементов" } elseif ($Lang -eq 'uk') { "$($entriesInLetter.Count) елементів" } else { "$($entriesInLetter.Count) items" }

    $null = $sb.AppendLine(@"
                    <section class="doc-letter-section" id="letter-$letter">
                        <h2 class="doc-letter-title">
                            <span>$letter</span>
                            <span class="doc-letter-count">$letterItemCountText</span>
                        </h2>
                        <div class="doc-letter-items">
"@)

    foreach ($entry in $entriesInLetter) {
        $escapedTitle = Escape-Html $entry.Title
        $badge = Format-CategoryBadge $entry.Category
        $platBadges = Format-PlatformsBadges $entry.Platforms
        $desc = Escape-Html $entry.Description

        $null = $sb.AppendLine(@"
                            <article class="doc-index-item" data-topic="$($entry.Title.ToLowerInvariant())">
                                <div class="doc-index-item-head">
                                    <h3 class="doc-index-item-title">$escapedTitle</h3>
                                    $badge
                                    $platBadges
                                </div>
                                <p class="doc-index-item-desc">$desc</p>
                                <div class="doc-index-item-links">
"@)

        if ($entry.References -and $entry.References.Count -gt 0) {
            foreach ($ref in $entry.References) {
                $refTitle = Escape-Html $ref.Title
                $refUrl = $ref.Url
                $null = $sb.AppendLine("                                    <a href=`"$refUrl`" class=`"doc-index-pill`">$refTitle</a>")
            }
        } elseif ($entry.Kind -eq "term") {
            $glossaryLink = if ($Lang -eq 'ru') { "general/glossary-ru.html" } elseif ($Lang -eq 'uk') { "general/glossary-uk.html" } else { "general/glossary.html" }
            $glossaryAnchor = if ($entry.Id) { "term-$($entry.Id)" } else { "term-$($entry.Title.ToLowerInvariant() -replace '[^a-z0-9]+', '-')" }
            $glossaryDefText = if ($Lang -eq 'ru') { "Определение в словаре" } elseif ($Lang -eq 'uk') { "Визначення у словнику" } else { "Glossary Definition" }
            $null = $sb.AppendLine("                                    <a href=`"$glossaryLink#$glossaryAnchor`" class=`"doc-index-pill`">$glossaryDefText</a>")
        }

        $null = $sb.AppendLine(@"
                                </div>
                            </article>
"@)
    }

    $null = $sb.AppendLine(@"
                        </div>
                    </section>
"@)
}

$null = $sb.AppendLine(@"
                </div>
            </main>
        </div>
    </div>

    <footer class="doc-footer">
        <div class="doc-footer-inner">
            <div>$(if ($Lang -eq 'ru') { 'Fast Media Sorter &amp; Organizer &copy; 2026 SerZhyAle. Бесплатный органайзер с открытым исходным кодом.' } elseif ($Lang -eq 'uk') { 'Fast Media Sorter &amp; Organizer &copy; 2026 SerZhyAle. Безкоштовний органайзер із відкритим вихідним кодом.' } else { 'Fast Media Sorter &amp; Organizer &copy; 2026 SerZhyAle. Free and open-source Android organizer.' })</div>
            <div class="doc-footer-links">
                <a href="../docs/$(if ($Lang -eq 'ru') { 'PRIVACY_POLICY-ru.html' } elseif ($Lang -eq 'uk') { 'PRIVACY_POLICY-uk.html' } else { 'PRIVACY_POLICY.html' })">$(if ($Lang -eq 'ru') { 'Политика конфиденциальности' } elseif ($Lang -eq 'uk') { 'Політика конфіденційності' } else { 'Privacy Policy' })</a>
                <a href="../docs/$(if ($Lang -eq 'ru') { 'TERMS_OF_SERVICE-ru.html' } elseif ($Lang -eq 'uk') { 'TERMS_OF_SERVICE-uk.html' } else { 'TERMS_OF_SERVICE.html' })">$(if ($Lang -eq 'ru') { 'Условия использования' } elseif ($Lang -eq 'uk') { 'Умови використання' } else { 'Terms of Service' })</a>
                <a href="overview$(if ($Lang -eq 'ru') { '-ru' } elseif ($Lang -eq 'uk') { '-uk' }).html">$(if ($Lang -eq 'ru') { 'Обзор' } elseif ($Lang -eq 'uk') { 'Огляд' } else { 'Overview' })</a>
                <a href="subject-index$(if ($Lang -eq 'ru') { '-ru' } elseif ($Lang -eq 'uk') { '-uk' }).html">$(if ($Lang -eq 'ru') { 'Указатель' } elseif ($Lang -eq 'uk') { 'Покажчик' } else { 'Subject Index' })</a>
                <a href="general/glossary$(if ($Lang -eq 'ru') { '-ru' } elseif ($Lang -eq 'uk') { '-uk' }).html">$(if ($Lang -eq 'ru') { 'Словарь' } elseif ($Lang -eq 'uk') { 'Словник' } else { 'Glossary' })</a>
                <a href="design-system/index.html">Design System</a>
                <a href="https://github.com/SerZhyAle/FastMediaSorter_mob_v2" target="_blank" rel="noopener">GitHub</a>
            </div>
        </div>
    </footer>

    <!-- Interactive Client Scripts -->
    <script src="assets/search.js"></script>
    <script>
        (function () {
            // Theme toggle
            var btn = document.getElementById('themeBtn');
            if (btn) {
                var syncBtn = function (theme) {
                    var label = theme === 'light' ? '$(if ($Lang -eq 'ru') { 'Переключить на тёмную тему' } elseif ($Lang -eq 'uk') { 'Перемкнути на темну тему' } else { 'Switch to dark theme' })' : '$(if ($Lang -eq 'ru') { 'Переключить на светлую тему' } elseif ($Lang -eq 'uk') { 'Перемкнути на світлу тему' } else { 'Switch to light theme' })';
                    btn.setAttribute('aria-label', label);
                    btn.setAttribute('title', label);
                };
                syncBtn(document.documentElement.getAttribute('data-theme') || 'dark');
                btn.addEventListener('click', function () {
                    var current = document.documentElement.getAttribute('data-theme') || 'dark';
                    var next = current === 'dark' ? 'light' : 'dark';
                    document.documentElement.setAttribute('data-theme', next);
                    syncBtn(next);
                    try { localStorage.setItem('sza-theme', next); } catch (e) { }
                });
            }

            // Language picker
            var langBtn = document.getElementById('langBtn');
            var langMenu = document.getElementById('langMenu');
            if (langBtn && langMenu) {
                langBtn.addEventListener('click', function (e) {
                    e.stopPropagation();
                    langMenu.classList.toggle('show');
                });
                document.addEventListener('click', function () {
                    langMenu.classList.remove('show');
                });
            }

            // Real-time Index Filter
            var filterInput = document.getElementById('indexFilter');
            if (filterInput) {
                filterInput.addEventListener('input', function () {
                    var q = filterInput.value.trim().toLowerCase();
                    var items = document.querySelectorAll('.doc-index-item');
                    var sections = document.querySelectorAll('.doc-letter-section');

                    items.forEach(function (item) {
                        var topic = item.getAttribute('data-topic') || '';
                        var text = item.textContent.toLowerCase();
                        if (!q || topic.indexOf(q) !== -1 || text.indexOf(q) !== -1) {
                            item.style.display = '';
                        } else {
                            item.style.display = 'none';
                        }
                    });

                    sections.forEach(function (sec) {
                        var visible = sec.querySelectorAll('.doc-index-item:not([style*="display: none"])');
                        if (visible.length === 0) {
                            sec.style.display = 'none';
                        } else {
                            sec.style.display = '';
                        }
                    });
                });
            }
        }());
    </script>
    <!-- SZA Web Kit: an RU / EN / UA choice is remembered for every family page (PAGE-STYLE 4.2); a further locale is never stored -->
    <script>
        (function () {
            var links = document.querySelectorAll('a[data-lang]');
            for (var i = 0; i < links.length; i++) {
                links[i].addEventListener('click', function () {
                    var l = this.getAttribute('data-lang');
                    if (l === 'uk') l = 'ua';
                    if (l !== 'ru' && l !== 'en' && l !== 'ua') return;
                    try { localStorage.setItem('sza-lang', l); } catch (e) { }
                });
            }
        }());
    </script>

</body>
</html>
"@)

$htmlContent = $sb.ToString()
$relativePage = [IO.Path]::GetRelativePath((Join-Path $repoRoot 'documentation'), $outFile).Replace('\', '/')
$htmlContent = ConvertTo-DocumentationShell -Html $htmlContent -RelativePath $relativePage -DocumentationRoot (Join-Path $repoRoot 'documentation')

# Liquid markers check
if ($htmlContent -match '\{\{|\{%') {
    Write-Error "generate-subject-index: Output contains Liquid template markers ({{ or {%)."
    exit 1
}

$outDir = Split-Path $outFile -Parent
if (-not $Check -and -not (Test-FmsFileDoPath $outDir)) {
    $null = New-FmsFileDoItem -ItemType Directory -Force $outDir
}

if ($Check) {
    if (-not (Test-FmsFileDoPath $outFile)) {
        Write-Error "generate-subject-index: Output file $outFile does not exist."
        exit 1
    }
    $existing = (Read-FmsFileDoText ($outFile) ([System.Text.UTF8Encoding]::new($false)))
    $normExisting = $existing -replace "\r\n", "`n"
    $normNew = $htmlContent -replace "\r\n", "`n"
    if ($normExisting.Trim() -ne $normNew.Trim()) {
        Write-Error "generate-subject-index: Output file $outFile is out of date with termbase and manifest."
        exit 1
    }
    Write-Host "generate-subject-index: Output $outFile is up to date ($($indexEntries.Count) items)." -ForegroundColor Green
    exit 0
}

(Write-FmsFileDoText ($outFile) ($htmlContent) ([System.Text.UTF8Encoding]::new($false)))
Write-Host "generate-subject-index: Generated A-Z subject index ($($indexEntries.Count) items) -> $outFile" -ForegroundColor Green
exit 0
