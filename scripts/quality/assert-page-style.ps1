#requires -Version 7.0
<#
.SYNOPSIS
    S3453 conformance gate for contracts PAGE-STYLE 1.2 and PAGE-CONTENT 1.3: language switcher, pre-paint resolver, locale row, kit stylesheet, uncapped page width.

.DESCRIPTION
    The product site's six pages were moved onto the family kit by reading (S3425, S3426), and
    nothing noticed the sideload pages carried a "UK" button, no theme and no kit header for as long
    as they existed. This gate holds the points a pattern can judge; everything else in PAGE-STYLE
    (layout, contrast, spacing) needs a rendered browser and is not judged here. S4059 raised it
    from 1.0 to 1.2 after it had PASSed for a day while the 1.2 resolver and locale row were absent.

    Judged pages: the six hand-maintained ones, plus every other `index-*.html` at the root - the
    landing in a further locale, written by scripts/site/generate-landing-pages.ps1 - plus
    `_layouts/doc.html` when it exists, the Jekyll template every docs/ reference page renders
    through (S4117); its RU / EN / UA links and its further-locale row are judged as template text.
    Published portal pages using the documentation shell are also judged, including the order
    and labels of their available RU / EN / UA links.

    Five finding kinds, per page (WIDTH also per stylesheet):
      LANG   - the switcher has no `data-lang="ua"` link labelled UA (on the docs/ layout, which is
               not a landing, a picker entry keyed ua whose `lang-code` reads UA counts, PAGE-STYLE
               4.2), a language link is labelled UK,
               the pre-kit `lang-switcher` markup is back, the pre-paint does not read `sza-lang` or
               does not map a stored `uk` to `ua`, no script writes `sza-lang`, or a link carries a
               `data-lang` other than ru / en / ua (sections 4.2 and 7: the key is origin-shared).
      THEME  - no <script> reading `sza-theme` precedes the first stylesheet link, so the page paints
               in the default theme and then flips, or that script does not validate the stored
               value to dark / light (PAGE-STYLE section 7).
      LOCALE - a link to another locale (`<a hreflang>`) stands after the first H1, so further
               locales are not the row under the header, or a further-locale link carries
               `data-lang` and would be written to `sza-lang` (section 4.2).
      KIT   - a page links `sza-kit.css` and the linked file is not byte-identical to the catalog's
              reference; or no page links it and the catalog registry's section 3 holds no open,
              unexpired `PAGE-STYLE` exception for the FastMediaSorter website naming `sza-kit.css`.
      WIDTH - a page wrapper (html, body, main, section, .container, .hero-inner, the header,
              footer and locale row, .get-panel, the documentation grid and content, the docs/ theme rule
              .main-content) carries a max-width other than none / 100% in styles.css, docs.css or
              assets/css/style.scss, or a page or 404.html caps <main> / <body> / <section> inline
              (PAGE-CONTENT 1.3 "Layout contract", S4106). A var() value is resolved in the same sheet.

.PARAMETER Root
    Tree to judge. Defaults to the repository root; the contract suite passes a fixture tree.

.PARAMETER CatalogRoot
    The shared contracts catalog. Falls back to FMS_CONTRACTS_ROOT in the process, then at user
    scope. CLAUDE.md is the one file that names its location.

.PARAMETER Today
    The date an exception's `until` is judged against, as yyyy-MM-dd. Defaults to today.

.PARAMETER Gate
    Accepted for the release-scope runner's uniform call shape; the gate is fail-closed either way.

.PARAMETER Quiet
    Print only the subject and the verdict line.

.PARAMETER Help
    Show help documentation and usage.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-page-style.ps1

.NOTES
    Scope class (CLAUDE.md Rule 33): RELEASE. A finding reaches a user only when the site is
    published, and the KIT half judges an external catalog whose exception can expire on a date no
    changed file names. Runs from assert-release-scope-gates.ps1; placement row in gate-placement.jsonl.

    Exit codes (CLAUDE.md Rule 7):
      0 - every page passed every check.
      1 - at least one LANG, THEME, LOCALE, KIT or WIDTH finding.
      2 - cannot verify: the root, a page, the catalog, its registry or its reference kit is missing.
#>
[CmdletBinding()]
param(
    [string]$Root,
    [string]$CatalogRoot = $env:FMS_CONTRACTS_ROOT,
    [string]$Today,
    [switch]$Gate,
    [switch]$Quiet,
    [switch]$Help
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

if ($Help) {
    Get-Help $PSCommandPath
    exit 0
}

$handPages = @('index.html', 'index-ru.html', 'index-uk.html', 'nolegal.html', 'nolegal-ru.html', 'nolegal-uk.html')
$product = 'fms-a (website)'
$productNames = @('fms-a (website)', 'FastMediaSorter website')

function Stop-CannotVerify([string]$reason) {
    Write-Host "assert-page-style: COULD NOT VERIFY - $reason" -ForegroundColor Yellow
    exit 2
}

if (-not $Root) { $Root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot) }
if (-not (Test-FmsFileDoPath -LiteralPath $Root -PathType Container)) { Stop-CannotVerify "root not found: $Root" }
$Root = (Resolve-Path -LiteralPath $Root).Path

# A session started before the user variable was set still finds it.
if ([string]::IsNullOrWhiteSpace($CatalogRoot)) { $CatalogRoot = [Environment]::GetEnvironmentVariable('FMS_CONTRACTS_ROOT', 'User') }
if ([string]::IsNullOrWhiteSpace($CatalogRoot)) { Stop-CannotVerify 'no catalog root: pass -CatalogRoot or set FMS_CONTRACTS_ROOT' }
$registryPath = Join-Path $CatalogRoot '_meta/REGISTRY.md'
$referencePath = Join-Path $CatalogRoot 'product-web-pages/reference/sza-kit.css'
$requiredFiles = @($registryPath, $referencePath)
$requiredExists = @(Test-FmsFileDoPath -LiteralPath $requiredFiles -PathType Leaf)
for ($i = 0; $i -lt $requiredFiles.Count; $i++) {
    if (-not $requiredExists[$i]) { Stop-CannotVerify "catalog file not found: $($requiredFiles[$i])" }
}

$todayDate = if ($Today) { [datetime]::ParseExact($Today, 'yyyy-MM-dd', $null) } else { (Get-Date).Date }

$generatedPages = @(Get-FmsFileDoChildItem -LiteralPath $Root -File -Filter 'index-*.html' |
        Where-Object { $handPages -notcontains $_.Name } | Sort-Object Name | ForEach-Object Name)
$pages = @($handPages) + $generatedPages
# Every docs/ reference page renders through this one template (S4117), so its text is judged in
# their place. A tree without it - a fixture, or a site with no docs/ group - is not refused for that.
$docLayout = '_layouts/doc.html'
if (Test-FmsFileDoPath -LiteralPath (Join-Path $Root $docLayout) -PathType Leaf) { $pages += $docLayout }

$portalRoot = Join-Path $Root 'documentation'
$portalPages = @{}
if (Test-FmsFileDoPath -LiteralPath $portalRoot -PathType Container) {
    foreach ($file in (Get-FmsFileDoChildItem -LiteralPath $portalRoot -Filter '*.html' -File -Recurse)) {
        $html = Get-FmsFileDoContent -LiteralPath $file.FullName -Raw -Encoding utf8
        if ($html -match 'id="langMenu"|<link\b[^>]*href="[^"]*\bassets/docs\.css"') {
            $relative = [IO.Path]::GetRelativePath($Root, $file.FullName).Replace('\', '/')
            $portalPages[$relative] = $html
        }
    }
    $pages += @($portalPages.Keys | Sort-Object)
}

Write-Host "subject: root=$Root catalog=$CatalogRoot pages=$($pages.Count)"

$failures = [System.Collections.Generic.List[string]]::new()
function Add-Finding([string]$kind, [string]$message) {
    $script:failures.Add(('{0,-6} {1}' -f $kind, $message))
    if (-not $Quiet) { Write-Host "  FAIL [$kind] $message" -ForegroundColor Red }
}

$referenceHash = Get-FmsFileDoSha256 -Path $referencePath -Upper
$kitHashCache = @{}
$kitLinked = $false

$pagePaths = @($pages | ForEach-Object { Join-Path $Root $_ })
$pageExists = if ($pagePaths.Count -gt 0) { @(Test-FmsFileDoPath -LiteralPath $pagePaths -PathType Leaf) } else { @() }
$pageHtmlCache = @{}
$kitCheckSet = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
for ($pi = 0; $pi -lt $pages.Count; $pi++) {
    $page = $pages[$pi]
    $full = $pagePaths[$pi]
    if (-not $pageExists[$pi]) { Stop-CannotVerify "page not found: $page" }
    $isPortal = $portalPages.ContainsKey($page)
    $html = if ($isPortal) { $portalPages[$page] } else { Get-FmsFileDoContent -LiteralPath $full -Raw -Encoding utf8 }
    $pageHtmlCache[$page] = $html
    foreach ($m in [regex]::Matches($html, '<link\b[^>]*href="(?:\{\{\s*'')?([^"'']*sza-kit\.css)(?:''\s*\|\s*relative_url\s*\}\})?"')) {
        $href = $m.Groups[1].Value
        $isRootRelative = $href.StartsWith('/')
        $kitRoot = if ($isPortal -and -not $isRootRelative) { Split-Path -Parent $full } else { $Root }
        [void]$kitCheckSet.Add((Join-Path $kitRoot ($href.TrimStart('/'))))
    }
}
$kitExistsMap = @{}
if ($kitCheckSet.Count -gt 0) {
    $kitArr = @($kitCheckSet)
    $kitVerdicts = @(Test-FmsFileDoPath -LiteralPath $kitArr -PathType Leaf)
    for ($i = 0; $i -lt $kitArr.Count; $i++) { $kitExistsMap[$kitArr[$i]] = $kitVerdicts[$i] }
}

foreach ($page in $pages) {
    $full = Join-Path $Root $page
    $isPortal = $portalPages.ContainsKey($page)
    $html = $pageHtmlCache[$page]

    # PAGE-STYLE 4.2 (1.6) and SITE-EXPERIENCE rule 10: a page that is not the landing may carry a picker,
    # whose entry is the endonym plus the code, so there the family label is the entry's code.
    $uaLabelled = $html -match 'data-lang="ua"[^>]*>\s*UA\s*<'
    if (-not $uaLabelled -and $page -eq $docLayout) {
        $uaLabelled = $html -match '<a\b[^>]*\bdata-lang="ua"[^>]*>(?:(?!</a>)[\s\S])*?<span class="lang-code">\s*UA\s*</span>'
    }
    if ($isPortal) {
        $menu = [regex]::Match($html, '(?s)<div\b[^>]*\bid="langMenu"[^>]*>(.*?)</div>')
        $links = [regex]::Matches($menu.Groups[1].Value, '(?s)<a\b[^>]*\bdata-lang="([^"]*)"[^>]*>(.*?)</a>')
        $keys = @($links | ForEach-Object { $_.Groups[1].Value })
        $stem = $page -replace '-(ru|uk)\.html$', '.html'
        $expected = @(
            if ($portalPages.ContainsKey(($stem -replace '\.html$', '-ru.html'))) { 'ru' }
            if ($portalPages.ContainsKey($stem)) { 'en' }
            if ($portalPages.ContainsKey(($stem -replace '\.html$', '-uk.html'))) { 'ua' }
        )
        if (($keys -join ',') -cne ($expected -join ',')) {
            Add-Finding 'LANG' "${page}: picker keys [$($keys -join ', ')] must match available locales in RU / EN / UA order [$($expected -join ', ')]"
        }
        foreach ($link in $links) {
            $label = $link.Groups[1].Value.ToUpperInvariant()
            $labelPattern = '<span class="lang-code">\s*' + [regex]::Escape($label) + '\s*</span>'
            if ($link.Groups[2].Value -cnotmatch $labelPattern) {
                Add-Finding 'LANG' "${page}: picker key '$($link.Groups[1].Value)' must display $label"
            }
        }
        $currentLabel = if ($page -match '-uk\.html$') { 'UA' } elseif ($page -match '-ru\.html$') { 'RU' } else { 'EN' }
        if ($html -cnotmatch ('<button\b[^>]*\bid="langBtn"[^>]*>\s*' + $currentLabel + '\s*</button>')) {
            Add-Finding 'LANG' "${page}: picker button must display $currentLabel"
        }
    }
    elseif (-not $uaLabelled) {
        Add-Finding 'LANG' "${page}: no data-lang=`"ua`" link labelled UA"
    }
    if ($html -match 'data-lang="[^"]*"[^>]*>\s*UK\s*<') {
        Add-Finding 'LANG' "${page}: a language link is labelled UK; the family label is UA"
    }
    if ($html -match 'lang-switcher') {
        Add-Finding 'LANG' "${page}: pre-kit lang-switcher markup; use the kit's .seg switcher"
    }

    $stylesheet = [regex]::Match($html, '<link\b[^>]*rel="stylesheet"[^>]*>')
    $prePaint = [regex]::Match($html, '(?s)<script\b[^>]*>(?:(?!</script>).)*sza-theme(?:(?!</script>).)*</script>')
    if (-not $prePaint.Success) {
        Add-Finding 'THEME' "${page}: no <script> reads sza-theme"
    }
    else {
        $resolver = $prePaint.Value
        if ($stylesheet.Success -and $prePaint.Index -gt $stylesheet.Index) {
            Add-Finding 'THEME' "${page}: the sza-theme pre-paint script stands after the first stylesheet link"
        }
        if ($resolver -notmatch "!==?\s*'dark'" -or $resolver -notmatch "!==?\s*'light'") {
            Add-Finding 'THEME' "${page}: the pre-paint accepts any stored sza-theme; validate it to dark / light (section 7)"
        }
        if ($resolver -notmatch 'sza-lang') {
            Add-Finding 'LANG' "${page}: the pre-paint does not read sza-lang (section 7)"
        }
        elseif ($resolver -notmatch "===?\s*'uk'") {
            Add-Finding 'LANG' "${page}: the pre-paint does not map a stored uk to ua (section 7)"
        }
    }
    if ($html -notmatch "setItem\(\s*'sza-lang'") {
        Add-Finding 'LANG' "${page}: no script writes sza-lang when RU / EN / UA is chosen (section 4.2)"
    }
    foreach ($m in [regex]::Matches($html, '<a\b[^>]*\bdata-lang="([^"]*)"')) {
        if (@('ru', 'en', 'ua') -cnotcontains $m.Groups[1].Value) {
            Add-Finding 'LANG' "${page}: a link carries data-lang=`"$($m.Groups[1].Value)`"; sza-lang holds only ru / en / ua"
        }
    }

    $h1 = [regex]::Match($html, '<h1\b')
    foreach ($m in [regex]::Matches($html, '<a\b[^>]*\bhreflang="([^"]*)"[^>]*>')) {
        $code = $m.Groups[1].Value
        if ($h1.Success -and $m.Index -gt $h1.Index) {
            Add-Finding 'LOCALE' "${page}: the hreflang=`"$code`" link stands after the H1; further locales are a row under the header"
        }
        if (@('ru', 'en', 'uk') -notcontains $code -and $m.Value -match '\bdata-lang=') {
            Add-Finding 'LOCALE' "${page}: the further-locale link hreflang=`"$code`" carries data-lang and would be written to sza-lang"
        }
    }

    foreach ($m in [regex]::Matches($html, '<link\b[^>]*href="(?:\{\{\s*'')?([^"'']*sza-kit\.css)(?:''\s*\|\s*relative_url\s*\}\})?"')) {
        $kitLinked = $true
        $href = $m.Groups[1].Value
        $isRootRelative = $href.StartsWith('/')
        $kitRoot = if ($isPortal -and -not $isRootRelative) { Split-Path -Parent $full } else { $Root }
        $kitPath = Join-Path $kitRoot ($href.TrimStart('/'))
        if (-not $kitExistsMap[$kitPath]) {
            Add-Finding 'KIT' "${page}: links $href, which does not exist"
        }
        else {
            $kitKey = [IO.Path]::GetFullPath($kitPath)
            if (-not $kitHashCache.ContainsKey($kitKey)) {
                $kitHashCache[$kitKey] = Get-FmsFileDoSha256 -Path $kitPath -Upper
            }
            if ($kitHashCache[$kitKey] -ne $referenceHash) {
                Add-Finding 'KIT' "${page}: $href differs from the catalog reference kit; replace it with the reference file"
            }
        }
    }
}

if (-not $kitLinked) {
    $registry = Get-FmsFileDoContent -LiteralPath $registryPath -Raw -Encoding utf8
    $section = [regex]::Match($registry, '(?ms)^##[ \t]+3\.[^\r\n]*\r?$(.*?)(?=^##[ \t]|\z)')
    $open = $null
    if ($section.Success) {
        foreach ($line in ($section.Groups[1].Value -split '\r?\n')) {
            if ($line -notmatch '^\|') { continue }
            $cells = @($line.Trim().Trim('|') -split '\|' | ForEach-Object { $_.Trim() })
            if ($cells.Count -lt 5) { continue }
            if ($cells[0] -notmatch '`PAGE-STYLE`' -or ($productNames -notcontains $cells[1])) { continue }
            if ($cells[2] -notmatch 'sza-kit\.css' -or $cells[2].StartsWith('~~') -or $line -match '\*\*CLOSED') { continue }
            $open = $cells[-1]
            break
        }
    }
    if ($null -eq $open) {
        Add-Finding 'KIT' "no page links sza-kit.css and the registry's section 3 has no open PAGE-STYLE exception for $product naming it"
    }
    elseif ($open -notmatch '^\d{4}-\d{2}-\d{2}$') {
        Add-Finding 'KIT' "the PAGE-STYLE exception for $product has no yyyy-MM-dd until date (found '$open')"
    }
    elseif ([datetime]::ParseExact($open, 'yyyy-MM-dd', $null) -lt $todayDate) {
        Add-Finding 'KIT' "the PAGE-STYLE exception for $product expired on $open; vendor the reference kit or renew the exception"
    }
    elseif (-not $Quiet) {
        Write-Host "  kit: not vendored, registry exception open until $open"
    }
}

# WIDTH (PAGE-CONTENT 1.3 "Layout contract"): a page wrapper never carries a length cap. Judged on
# the site's own stylesheets and on inline styles, because that is where the 1100px kit default and
# the theme's 64rem column hid; a card or a control may still be narrower than the page.
$wrapperSelectors = @('html', 'body', 'main', 'section', '.container', '.hero-inner', '.site-header', '.site-footer',
    '.lang-row', '.get-panel', '.doc-layout', '.doc-grid', '.doc-container', '.doc-content', '.main-content')
$uncappedValues = @('none', '100%', '100vw', 'initial', 'unset', 'inherit')
function Resolve-CssValue([string]$value, [string]$css) {
    $var = [regex]::Match($value, '^var\(\s*(--[\w-]+)\s*(?:,[^)]*)?\)$')
    if (-not $var.Success) { return $value }
    $decl = [regex]::Match($css, [regex]::Escape($var.Groups[1].Value) + '\s*:\s*([^;}]+)')
    if ($decl.Success) { return $decl.Groups[1].Value.Trim() }
    return $value
}
$widthSheets = @('styles.css', 'documentation/assets/docs.css', 'assets/css/style.scss')
$widthSheetPaths = @($widthSheets | ForEach-Object { Join-Path $Root $_ })
$notFoundPath = Join-Path $Root '404.html'
$auxExists = @(Test-FmsFileDoPath -LiteralPath ($widthSheetPaths + @($notFoundPath)) -PathType Leaf)
for ($si = 0; $si -lt $widthSheets.Count; $si++) {
    $sheet = $widthSheets[$si]
    $sheetPath = $widthSheetPaths[$si]
    if (-not $auxExists[$si]) { continue }
    $css = [regex]::Replace((Get-FmsFileDoContent -LiteralPath $sheetPath -Raw -Encoding utf8), '(?s)/\*.*?\*/', '')
    foreach ($rule in [regex]::Matches($css, '([^{};]+)\{([^{}]*)\}')) {
        $selectors = @($rule.Groups[1].Value -split ',' | ForEach-Object { $_.Trim() })
        $hit = @($selectors | Where-Object { $wrapperSelectors -contains $_ })
        if ($hit.Count -eq 0) { continue }
        foreach ($decl in [regex]::Matches($rule.Groups[2].Value, '(?<![\w-])max-width\s*:\s*([^;]+)')) {
            $value = Resolve-CssValue ($decl.Groups[1].Value -replace '!important', '').Trim() $css
            if ($uncappedValues -notcontains $value) {
                Add-Finding 'WIDTH' "${sheet}: $($hit[0]) has max-width $value; a page wrapper spans the viewport less the gutter"
            }
        }
    }
}
$inlinePages = @($pages) + @(if ($auxExists[$widthSheets.Count]) { '404.html' })
foreach ($page in $inlinePages) {
    $html = Get-FmsFileDoContent -LiteralPath (Join-Path $Root $page) -Raw -Encoding utf8
    foreach ($m in [regex]::Matches($html, '<(html|body|main|section)\b[^>]*\bstyle="[^"]*max-width\s*:\s*([^;"]+)')) {
        if ($uncappedValues -notcontains $m.Groups[2].Value.Trim()) {
            Add-Finding 'WIDTH' "${page}: an inline max-width $($m.Groups[2].Value.Trim()) on <$($m.Groups[1].Value)>; a page wrapper is never capped"
        }
    }
}

if ($failures.Count -gt 0) {
    Write-Host "assert-page-style: FAIL ($($failures.Count) finding(s))" -ForegroundColor Red
    if ($Quiet) { $failures | ForEach-Object { Write-Host "  $_" } }
    exit 1
}
Write-Host "assert-page-style: PASS ($($pages.Count) pages)" -ForegroundColor Green
exit 0
