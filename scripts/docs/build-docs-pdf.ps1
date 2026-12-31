<#
.SYNOPSIS
    Builds the downloadable documentation PDF from the published documentation corpus (S2971).

.DESCRIPTION
    Reads the published pages of docs/docs-pages-manifest.jsonl in manifest order, takes the
    <main class="doc-content"> block of each generated page under documentation/, and joins them
    into one HTML book under temp/docs-pdf/: a cover, a table of contents grouped by corpus
    category, then one section per page starting on a new sheet.

    The book is assembled from the generated HTML, not from docs/content/, so the PDF shows exactly
    what the site shows and inherits the @media print rules of documentation/assets/docs.css (S2976).

    Inside the book:
      - every id is prefixed per page, so the anchors of 80+ pages cannot collide;
      - a link to another corpus page becomes an in-book anchor, which the PDF keeps clickable
        offline;
      - any other relative link becomes an absolute URL of the published site, because the PDF
        has no site next to it;
      - image sources become file:/// URIs so the browser embeds them.

    A headless Chromium browser (Chrome, else Edge; -BrowserPath or FMS_PDF_BROWSER override)
    prints the book with --generate-pdf-document-outline, so the PDF carries bookmarks built from
    the heading hierarchy. The PDF is written next to the site assets and replaced only after the
    browser produced a valid file.

    Runs from /skill-release before the docs commit, and by hand after a corpus change.

.PARAMETER OutputPath
    Repo-relative or absolute PDF path. Default documentation/assets/FastMediaSorter-Documentation.pdf.

.PARAMETER BrowserPath
    Explicit Chromium-family executable. Default: FMS_PDF_BROWSER, then Chrome, then Edge.

.PARAMETER WorkDir
    Scratch directory for the book HTML and the throwaway browser profile. Default temp/docs-pdf.

.PARAMETER TimeoutSeconds
    How long the browser may print before it is killed. Default 300.

.OUTPUTS
    Exit codes:
      0 - the PDF was written.
      1 - the build failed: no page could be read, the browser failed or timed out, or it
          produced no valid PDF.
      2 - could not run: the page manifest is missing or no Chromium-family browser was found.
#>

[CmdletBinding()]
param(
    [string]$Lang = 'en',
    [string]$OutputPath,
    [string]$BrowserPath,
    [string]$WorkDir = 'temp/docs-pdf',
    [int]$TimeoutSeconds = 300
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; Set-Alias -Name Get-FmsFileDoItemFact -Value Get-Item; Set-Alias -Name Find-FmsFileDoProgram -Value Get-Command; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

if (-not $OutputPath) {
    if ($Lang -eq 'ru') {
        $OutputPath = 'documentation/assets/FastMediaSorter-Documentation-ru.pdf'
    } elseif ($Lang -eq 'uk') {
        $OutputPath = 'documentation/assets/FastMediaSorter-Documentation-uk.pdf'
    } else {
        $OutputPath = 'documentation/assets/FastMediaSorter-Documentation.pdf'
    }
}

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$docRoot = Join-Path $repoRoot 'documentation'
$manifestPath = Join-Path $repoRoot 'docs/docs-pages-manifest.jsonl'
. (Join-Path $PSScriptRoot 'lib/site-base.ps1')
$siteBaseUrl = (Get-SiteBaseUrl) + '/'

function Resolve-RepoPath([string]$path) {
    if ([IO.Path]::IsPathRooted($path)) { return [IO.Path]::GetFullPath($path) }
    return [IO.Path]::GetFullPath((Join-Path $repoRoot $path))
}

function Get-PathKey([string]$fullPath) {
    return ([IO.Path]::GetFullPath($fullPath)).Replace('\', '/').ToLowerInvariant()
}

function Find-Browser {
    $candidates = [System.Collections.Generic.List[string]]::new()
    if ($BrowserPath) { $candidates.Add($BrowserPath) }
    if ($env:FMS_PDF_BROWSER) { $candidates.Add($env:FMS_PDF_BROWSER) }
    foreach ($base in @($env:ProgramFiles, ${env:ProgramFiles(x86)}, $env:LOCALAPPDATA)) {
        if (-not $base) { continue }
        $candidates.Add((Join-Path $base 'Google/Chrome/Application/chrome.exe'))
        $candidates.Add((Join-Path $base 'Microsoft/Edge/Application/msedge.exe'))
    }
    foreach ($name in @('google-chrome', 'google-chrome-stable', 'chromium', 'chromium-browser', 'microsoft-edge')) {
        $cmd = Find-FmsFileDoProgram $name -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($cmd) { $candidates.Add($cmd.Source) }
    }
    foreach ($c in $candidates) {
        if ($c -and (Test-FmsFileDoPath -LiteralPath $c -PathType Leaf)) { return (Resolve-Path -LiteralPath $c).Path }
    }
    return $null
}

$categoryTitles = @{
    'getting-started'                 = 'Getting Started'
    'flavors-and-capabilities'        = 'Editions and Capabilities'
    'browsing-and-sorting'            = 'Browsing and Sorting'
    'sources-destinations-operations' = 'Sources, Destinations and File Operations'
    'network-and-cloud'               = 'Network Folders and Clouds'
    'video-and-player'                = 'Video and the Player'
    'images-audio-slideshow'          = 'Images, Audio and Slideshows'
    'documents-and-editor'            = 'Documents and the Text Editor'
    'streams-catalog'                 = 'Internet Streams: Channel Catalog'
    'streams-playback'                = 'Internet Streams: Playback'
    'camera-and-recording'            = 'Camera and Screen Recording'
    'ocr-drawing-sharing'             = 'Text Recognition, Drawing and Sharing'
    'launcher-desktop'                = 'Launcher: Desktop'
    'launcher-widgets'                = 'Launcher: Gadgets and Widgets'
    'launcher-taskbar'                = 'Launcher: Taskbar, Menus and Gestures'
    'programs-and-diagnostics'        = 'Programs, Statistics and Diagnostics'
    'settings'                        = 'Settings'
    'general-and-tv'                  = 'Language, Backup, Keyboard and TV'
    'wear-setup-sync'                 = 'Watch: Setup, Companion and Sync'
    'wear-media-streams'              = 'Watch: Media, Streams and Files'
    'wear-apps-health'                = 'Watch: Mini Apps and Health'
    'vr-openxr'                       = 'VR and OpenXR'
}

$categoryTitlesRu = @{
    'getting-started'                 = 'Быстрый старт'
    'flavors-and-capabilities'        = 'Редакции и возможности'
    'browsing-and-sorting'            = 'Просмотр и сортировка'
    'sources-destinations-operations' = 'Источники, назначения и операции с файлами'
    'network-and-cloud'               = 'Сетевые папки и облака'
    'video-and-player'                = 'Видео и медиаплеер'
    'images-audio-slideshow'          = 'Изображения, аудио и слайдшоу'
    'documents-and-editor'            = 'Документы и текстовый редактор'
    'streams-catalog'                 = 'Интернет-потоки: каталог каналов'
    'streams-playback'                = 'Интернет-потоки: воспроизведение'
    'camera-and-recording'            = 'Камера и запись экрана'
    'ocr-drawing-sharing'             = 'Распознавание текста, рисование и обмен'
    'launcher-desktop'                = 'Лаунчер: рабочий стол'
    'launcher-widgets'                = 'Лаунчер: виджеты и гаджеты'
    'launcher-taskbar'                = 'Лаунчер: панель задач и жесты'
    'programs-and-diagnostics'        = 'Программы, статистика и диагностика'
    'settings'                        = 'Настройки'
    'general-and-tv'                  = 'Язык, резервные копии, клавиатура и ТВ'
    'wear-setup-sync'                 = 'Часы: настройка, компаньон и синхронизация'
    'wear-media-streams'              = 'Часы: медиа, потоки и файлы'
    'wear-apps-health'                = 'Часы: мини-приложения и здоровье'
    'vr-openxr'                       = 'VR и OpenXR'
}

$categoryTitlesUk = @{
    'getting-started'                 = 'Швидкий старт'
    'flavors-and-capabilities'        = 'Редакції та можливості'
    'browsing-and-sorting'            = 'Перегляд та сортування'
    'sources-destinations-operations' = 'Джерела, призначення та операції з файлами'
    'network-and-cloud'               = 'Мережеві папки та хмари'
    'video-and-player'                = 'Відео та медіаплеєр'
    'images-audio-slideshow'          = 'Зображення, аудіо та слайдшоу'
    'documents-and-editor'            = 'Документи та текстовий редактор'
    'streams-catalog'                 = 'Інтернет-потоки: каталог каналів'
    'streams-playback'                = 'Інтернет-потоки: відтворення'
    'camera-and-recording'            = 'Камера та запис екрана'
    'ocr-drawing-sharing'             = 'Розпізнавання тексту, малювання та поширення'
    'launcher-desktop'                = 'Лаунчер: робочий стіл'
    'launcher-widgets'                = 'Лаунчер: віджети та гаджети'
    'launcher-taskbar'                = 'Лаунчер: панель завдань і жести'
    'programs-and-diagnostics'        = 'Програми, статистика та діагностика'
    'settings'                        = 'Налаштування'
    'general-and-tv'                  = 'Мова, резервні копії, клавіатура та ТБ'
    'wear-setup-sync'                 = 'Годинник: налаштування, компаньйон та синхронізація'
    'wear-media-streams'              = 'Годинник: медіа, потоки та файли'
    'wear-apps-health'                = 'Годинник: міні-додатки та здоров''я'
    'vr-openxr'                       = 'VR та OpenXR'
}

function Get-CategoryTitle([string]$slug) {
    if ($Lang -eq 'uk' -and $categoryTitlesUk.ContainsKey($slug)) { return $categoryTitlesUk[$slug] }
    if ($Lang -eq 'ru' -and $categoryTitlesRu.ContainsKey($slug)) { return $categoryTitlesRu[$slug] }
    if ($categoryTitles.ContainsKey($slug)) { return $categoryTitles[$slug] }
    return (Get-Culture).TextInfo.ToTitleCase(($slug -replace '-', ' '))
}

function ConvertTo-HtmlText([string]$text) {
    return [System.Net.WebUtility]::HtmlEncode($text)
}

if (-not (Test-FmsFileDoPath -LiteralPath $manifestPath)) {
    Write-Host "build-docs-pdf: COULD NOT VERIFY - page manifest missing at $manifestPath" -ForegroundColor Red
    exit 2
}

$browser = Find-Browser
if (-not $browser) {
    Write-Host 'build-docs-pdf: COULD NOT VERIFY - no Chromium-family browser found (Chrome or Edge); pass -BrowserPath or set FMS_PDF_BROWSER' -ForegroundColor Red
    exit 2
}

# 1. Published pages in manifest order; the anchor map must be complete before any link is rewritten.
$pages = [System.Collections.Generic.List[object]]::new()
$anchorByPath = @{}
foreach ($line in Get-FmsFileDoContent -LiteralPath $manifestPath -Encoding utf8) {
    if ([string]::IsNullOrWhiteSpace($line)) { continue }
    $record = $line | ConvertFrom-Json
    if (-not $record.is_published) { continue }
    $canon = $record.canonical_path
    if ($Lang -eq 'ru') {
        $canon = $canon -replace '\.html$', '-ru.html'
    } elseif ($Lang -eq 'uk') {
        $canon = $canon -replace '\.html$', '-uk.html'
    }
    $fullPath = Resolve-RepoPath $canon
    if (-not (Test-FmsFileDoPath -LiteralPath $fullPath -PathType Leaf)) {
        Write-Host "build-docs-pdf: skipped $($record.page_id) - $($record.canonical_path) does not exist" -ForegroundColor Yellow
        continue
    }
    $anchor = 'p-' + ($record.page_id -replace '[^A-Za-z0-9_-]', '-')
    $anchorByPath[(Get-PathKey $fullPath)] = $anchor

    $pageTitle = $record.title
    if ($Lang -ne 'en') {
        $rawHtml = Get-FmsFileDoContent -LiteralPath $fullPath -Raw -Encoding utf8
        if ($rawHtml -match '(?is)<title>(.*?)</title>') {
            $extracted = [System.Net.WebUtility]::HtmlDecode($Matches[1].Trim())
            $extracted = $extracted -replace '\s*[-—–]\s*Fast\s*Media\s*Sorter.*$', ''
            $extracted = $extracted -replace '^Fast\s*Media\s*Sorter\s*[-—–]\s*', ''
            if (-not [string]::IsNullOrWhiteSpace($extracted)) {
                $pageTitle = $extracted.Trim()
            }
        }
    }

    $pages.Add([pscustomobject]@{
            Id       = $record.page_id
            Title    = $pageTitle
            Category = $record.category
            Path     = $fullPath
            Anchor   = $anchor
        })
}

if ($pages.Count -eq 0) {
    Write-Host 'build-docs-pdf: FAIL - the manifest lists no published page that exists on disk' -ForegroundColor Red
    exit 1
}

$mainRegex = [regex]::new('(?s)<main\b[^>]*\bclass="[^"]*\bdoc-content\b[^"]*"[^>]*>(.*?)</main>')
$scriptRegex = [regex]::new('(?is)<script\b.*?</script>')
# The lookbehind keeps data-shot-id / data-src style attributes out of the rewrite.
$idRegex = [regex]::new('(?<![-\w])(id|for)="([^"]+)"')
$ariaRefRegex = [regex]::new('(?<![-\w])(aria-labelledby|aria-describedby|aria-controls)="([^"]+)"')
$hrefRegex = [regex]::new('(?<![-\w])href="([^"]*)"')
$srcRegex = [regex]::new('(?<![-\w])src="([^"]*)"')
$headingRegex = [regex]::new('(?i)<(/?)h([1-6])\b')
$schemeRegex = [regex]::new('^(?:[a-z][a-z0-9+.-]*:|//)', 'IgnoreCase')

function Convert-PageBody([string]$body, [object]$page) {
    $prefix = $page.Anchor
    $pageDir = Split-Path -Parent $page.Path

    $body = $scriptRegex.Replace($body, '')
    $body = $idRegex.Replace($body, { param($m) "$($m.Groups[1].Value)=`"$prefix--$($m.Groups[2].Value)`"" })
    $body = $ariaRefRegex.Replace($body, {
            param($m)
            $refs = ($m.Groups[2].Value -split '\s+' | Where-Object { $_ } | ForEach-Object { "$prefix--$_" }) -join ' '
            "$($m.Groups[1].Value)=`"$refs`""
        })

    $body = $hrefRegex.Replace($body, {
            param($m)
            $target = [System.Net.WebUtility]::HtmlDecode($m.Groups[1].Value)
            if ($target.StartsWith('#')) {
                $fragment = $target.Substring(1)
                if ($fragment) { return "href=`"#$prefix--$fragment`"" }
                return "href=`"#$prefix`""
            }
            if ($schemeRegex.IsMatch($target) -or [string]::IsNullOrEmpty($target)) { return $m.Value }

            $fragment = ''
            $hashAt = $target.IndexOf('#')
            if ($hashAt -ge 0) { $fragment = $target.Substring($hashAt + 1); $target = $target.Substring(0, $hashAt) }
            $query = ''
            $queryAt = $target.IndexOf('?')
            if ($queryAt -ge 0) { $query = $target.Substring($queryAt); $target = $target.Substring(0, $queryAt) }
            $resolved = if ($target) { [IO.Path]::GetFullPath((Join-Path $pageDir $target)) } else { $page.Path }

            $key = Get-PathKey $resolved
            if ($anchorByPath.ContainsKey($key)) {
                $targetAnchor = $anchorByPath[$key]
                if ($fragment) { return "href=`"#$targetAnchor--$fragment`"" }
                return "href=`"#$targetAnchor`""
            }
            $rootKey = (Get-PathKey $repoRoot).TrimEnd('/') + '/'
            if ($key.StartsWith($rootKey)) {
                $relative = [IO.Path]::GetRelativePath($repoRoot, $resolved).Replace('\', '/')
                $url = $siteBaseUrl + $relative + $query
                if ($fragment) { $url += "#$fragment" }
                return "href=`"$([System.Net.WebUtility]::HtmlEncode($url))`""
            }
            return $m.Value
        })

    $body = $srcRegex.Replace($body, {
            param($m)
            $source = [System.Net.WebUtility]::HtmlDecode($m.Groups[1].Value)
            if ($schemeRegex.IsMatch($source) -or [string]::IsNullOrEmpty($source)) { return $m.Value }
            $resolved = [IO.Path]::GetFullPath((Join-Path $pageDir $source))
            return "src=`"$(([Uri]$resolved).AbsoluteUri)`""
        })

    # Category headings take level 1 in the book, so each page moves one level down; the PDF
    # outline is built from this hierarchy.
    $body = $headingRegex.Replace($body, {
            param($m)
            $level = [Math]::Min(6, [int]$m.Groups[2].Value + 1)
            "<$($m.Groups[1].Value)h$level"
        })
    return $body
}

# 2. Assemble the book.
$sections = [System.Text.StringBuilder]::new()
$toc = [System.Text.StringBuilder]::new()
$categoryOrder = [System.Collections.Generic.List[string]]::new()
foreach ($p in $pages) { if (-not $categoryOrder.Contains($p.Category)) { $categoryOrder.Add($p.Category) } }

$built = 0
foreach ($category in $categoryOrder) {
    $categoryAnchor = 'c-' + ($category -replace '[^A-Za-z0-9_-]', '-')
    $categoryTitle = ConvertTo-HtmlText (Get-CategoryTitle $category)
    $categoryPages = @($pages | Where-Object { $_.Category -eq $category })

    [void]$toc.AppendLine("<li class=`"pdf-toc-category`"><a href=`"#$categoryAnchor`">$categoryTitle</a><ol>")
    [void]$sections.AppendLine("<section class=`"pdf-category`" id=`"$categoryAnchor`"><h1 class=`"pdf-category-title`">$categoryTitle</h1>")

    foreach ($page in $categoryPages) {
        $raw = Get-FmsFileDoContent -LiteralPath $page.Path -Raw -Encoding utf8
        $match = $mainRegex.Match($raw)
        if (-not $match.Success) {
            Write-Host "build-docs-pdf: skipped $($page.Id) - no <main class=`"doc-content`"> block" -ForegroundColor Yellow
            continue
        }
        $title = ConvertTo-HtmlText $page.Title
        [void]$toc.AppendLine("<li><a href=`"#$($page.Anchor)`">$title</a></li>")
        [void]$sections.AppendLine("<article class=`"pdf-page doc-content`" id=`"$($page.Anchor)`">")
        [void]$sections.AppendLine((Convert-PageBody $match.Groups[1].Value $page))
        [void]$sections.AppendLine('</article>')
        $built++
    }
    [void]$toc.AppendLine('</ol></li>')
    [void]$sections.AppendLine('</section>')
}

if ($built -eq 0) {
    Write-Host 'build-docs-pdf: FAIL - no page carried a doc-content block' -ForegroundColor Red
    exit 1
}

$kitCss = ([Uri](Join-Path $repoRoot 'assets/sza-kit.css')).AbsoluteUri
$siteCss = ([Uri](Join-Path $repoRoot 'styles.css')).AbsoluteUri
$docsCss = ([Uri](Join-Path $docRoot 'assets/docs.css')).AbsoluteUri
$builtOn = (Get-Date).ToString('yyyy-MM-dd')

$coverTitle = if ($Lang -eq 'ru') { 'Руководство пользователя Fast Media Sorter' } elseif ($Lang -eq 'uk') { 'Посібник користувача Fast Media Sorter' } else { 'Fast Media Sorter Documentation' }
$coverSub = if ($Lang -eq 'ru') { 'Пошаговые инструкции для всех функций' } elseif ($Lang -eq 'uk') { 'Покрокові інструкції для всіх функцій' } else { 'Step-by-step guides for every feature' }
$coverBuilt = if ($Lang -eq 'ru') { "Собрано: $builtOn" } elseif ($Lang -eq 'uk') { "Зібрано: $builtOn" } else { "Built $builtOn" }
$tocHeading = if ($Lang -eq 'ru') { 'Содержание' } elseif ($Lang -eq 'uk') { 'Зміст' } else { 'Contents' }
$docHtmlLang = if ($Lang -eq 'ru') { 'ru' } elseif ($Lang -eq 'uk') { 'uk' } else { 'en' }

$book = @"
<!DOCTYPE html>
<html lang="$docHtmlLang">
<head>
<meta charset="UTF-8">
<title>$coverTitle</title>
<link rel="stylesheet" href="https://fonts.googleapis.com/css2?family=Manrope:wght@400;500;600;700;800&family=Golos+Text:wght@400;500;600;700&display=swap">
<link rel="stylesheet" href="$kitCss">
<link rel="stylesheet" href="$siteCss">
<link rel="stylesheet" href="$docsCss">
<style>
@page { size: A4; margin: 16mm 14mm; }
html, body { background: #fff !important; color: #000 !important; }
body { margin: 0; }
.pdf-cover { break-after: page; padding-top: 35vh; text-align: center; }
.pdf-cover-title { font-size: 2.4rem; font-weight: 800; margin: 0 0 0.75rem; }
.pdf-cover-sub { font-size: 1.1rem; margin: 0.25rem 0; }
.pdf-toc { break-after: page; }
.pdf-toc ol { list-style: none; padding-left: 0; }
.pdf-toc ol ol { padding-left: 1.25rem; margin: 0.25rem 0 0.75rem; }
.pdf-toc a { color: #000; text-decoration: none; }
.pdf-toc-category > a { font-weight: 700; }
.pdf-category-title { break-before: page; }
.pdf-page { break-before: page; max-width: 100% !important; padding: 0 !important; }
.pdf-category-title + .pdf-page { break-before: avoid; }
.pdf-page a { color: #0b5d3b; }
.doc-img-bookmark { border: 1px dashed #999; padding: 0.5rem 0.75rem; margin: 0.75rem 0; break-inside: avoid; }
.doc-img-bookmark-meta { display: none; }
img { max-width: 100%; height: auto; break-inside: avoid; }
</style>
</head>
<body class="doc-body">
<div class="pdf-cover">
<p class="pdf-cover-title">$coverTitle</p>
<p class="pdf-cover-sub">$coverSub</p>
<p class="pdf-cover-sub">$($siteBaseUrl)documentation/</p>
<p class="pdf-cover-sub">$coverBuilt</p>
</div>
<nav class="pdf-toc" aria-label="Contents">
<h1 id="contents">$tocHeading</h1>
<ol>
$($toc.ToString())
</ol>
</nav>
$($sections.ToString())
</body>
</html>
"@

$workFull = Resolve-RepoPath $WorkDir
New-FmsFileDoItem -ItemType Directory -Force -Path $workFull | Out-Null
$bookPath = Join-Path $workFull 'book.html'
(Write-FmsFileDoText ($bookPath) ($book) ([Text.UTF8Encoding]::new($false)))

# 3. Print. The throwaway profile keeps the headless run away from the owner's open browser.
$outputFull = Resolve-RepoPath $OutputPath
$stagingPdf = Join-Path $workFull 'book.pdf'
if (Test-FmsFileDoPath -LiteralPath $stagingPdf) { Remove-FmsFileDoItem -Path $stagingPdf -Permanent }
$profileDir = Join-Path $workFull 'profile'

$browserArgs = @(
    '--headless=new', '--disable-gpu', '--no-first-run', '--no-default-browser-check',
    '--disable-extensions', "--user-data-dir=`"$profileDir`"",
    '--no-pdf-header-footer', '--generate-pdf-document-outline',
    "--print-to-pdf=`"$stagingPdf`"", "`"$(([Uri]$bookPath).AbsoluteUri)`""
)
Write-Host "build-docs-pdf: $built pages -> printing with $browser"
$process = Start-Process -FilePath $browser -ArgumentList $browserArgs -PassThru -WindowStyle Hidden
if (-not $process.WaitForExit($TimeoutSeconds * 1000)) {
    Stop-FmsFileDoProcess -ProcessId $process.Id -Name ([string]$process.ProcessName) -Quiet
    Write-Host "build-docs-pdf: FAIL - the browser did not finish within $TimeoutSeconds s" -ForegroundColor Red
    exit 1
}

if (-not (Test-FmsFileDoPath -LiteralPath $stagingPdf) -or (Get-FmsFileDoItemFact -LiteralPath $stagingPdf).Length -lt 1024) {
    Write-Host "build-docs-pdf: FAIL - the browser produced no PDF (exit $($process.ExitCode)); book kept at $bookPath" -ForegroundColor Red
    exit 1
}
$head = [byte[]]::new(5)
$stream = [IO.File]::OpenRead($stagingPdf)
try { [void]$stream.Read($head, 0, 5) } finally { $stream.Dispose() }
if ([Text.Encoding]::ASCII.GetString($head) -ne '%PDF-') {
    Write-Host "build-docs-pdf: FAIL - $stagingPdf is not a PDF" -ForegroundColor Red
    exit 1
}

New-FmsFileDoItem -ItemType Directory -Force -Path (Split-Path -Parent $outputFull) | Out-Null
Move-FmsFileDoItem -Source $stagingPdf -Destination $outputFull -Replace -Permanent
$sizeMb = [Math]::Round((Get-FmsFileDoItemFact -LiteralPath $outputFull).Length / 1MB, 2)
Write-Host "build-docs-pdf: PASS - $built pages, $sizeMb MB -> $([IO.Path]::GetRelativePath($repoRoot, $outputFull))" -ForegroundColor Green
exit 0
