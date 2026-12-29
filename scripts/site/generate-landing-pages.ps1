<#
.SYNOPSIS
    Generates the landing page in every site language from index.html plus _data/landing/<slug>.json.

.DESCRIPTION
    index.html is the English source and stays hand-edited - the contract gates (PAGE-STYLE,
    PAGE-CONTENT, SITE-FAMILY-MAP) and the family-footer renderer read it as finished HTML.
    index-ru.html and index-uk.html are hand-maintained translations with their own structure.
    Every other language in _data/languages.yml that owns a _data/landing/<slug>.json is written
    as index-<slug>.html: the English page with each translatable segment swapped for its
    translation. A segment absent from the data file stays English, so a partial translation
    still publishes.

    Segments, keyed by their English text with whitespace collapsed:
      text   a run of text and inline tags (a, b, strong, em, span, code, br, ..) between two
             block-level tags; the key keeps the inline tags, so a translation must keep them too;
             also alt / title / aria-label / placeholder values, the meta description family,
             and the "description" string of the JSON-LD block.
      js     a single-quoted literal inside an inline script.

    Two marked regions are rendered into all pages, hand-maintained ones included:
      lang-alternates  the hreflang links in <head>, one per existing landing page;
      lang-row         the secondary row of further locales under the site header, as two-letter
                       codes with the endonym as the title (contract PAGE-STYLE 4.2, 1.2). The
                       header switcher stays RU / EN / UA; a further-locale page repeats RU, EN, UA
                       first in its row, carrying data-lang so the choice is stored in sza-lang.
                       A further locale never carries data-lang: it is never written to sza-lang.
                       The pre-1.2 footer lang-list region is removed wherever it is found.
    The og:locale block of every page, hand-maintained ones included, is rewritten as well: the
    page's own og:locale, then one og:locale:alternate per other landing page (the data file's
    og_locale, else the language code).

    Adding a language: its locale in locales_config.xml, generate-site-languages.ps1, then a
    _data/landing/<slug>.json and one run of this script. No template or workflow is edited.

.PARAMETER Root
    Repository root. Defaults to two levels above this script.

.PARAMETER Extract
    Write _data/landing/en.json - the current source catalog a translator works from - and stop.

.PARAMETER Check
    Write nothing; exit 1 when any page differs from what this script would write, or when a
    data file holds a key the English page no longer has.

.PARAMETER Quiet
    Print only the verdict line.

.EXAMPLE
    pwsh -NoProfile -File scripts/site/generate-landing-pages.ps1 -Check

.OUTPUTS
    Exit codes:
      0 - pages written, or (-Check) every page current.
      1 - (-Check) a page is stale or a data file carries a stale key.
      2 - cannot run: the root, index.html, _data/languages.yml or a data file is missing or invalid.
#>
[CmdletBinding()]
param(
    [string]$Root,
    [switch]$Extract,
    [switch]$Check,
    [switch]$Quiet,
    [switch]$Help
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } }; function Read-FmsFileDoLines { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllLines($Path,$Encoding) } else { [IO.File]::ReadAllLines($Path) } }; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

if ($Help) {
    Get-Help $PSCommandPath -Detailed
    exit 0
}

function Stop-CannotRun([string]$reason) {
    Write-Host "generate-landing-pages: CANNOT RUN - $reason" -ForegroundColor Yellow
    exit 2
}

if (-not $Root) { $Root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot) }
if (-not (Test-FmsFileDoPath -LiteralPath $Root -PathType Container)) { Stop-CannotRun "root not found: $Root" }
$Root = (Resolve-Path -LiteralPath $Root).Path

. (Join-Path $PSScriptRoot '../docs/lib/site-base.ps1')
$siteUrl = (Get-SiteBaseUrl -RepoRoot $Root) + '/'
# Hand-maintained pages and the lang-row label each carries in its own language.
$handPages = [ordered]@{ en = 'Languages'; ru = 'Языки'; uk = 'Мови' }
$utf8 = [System.Text.UTF8Encoding]::new($false)
$sourcePath = Join-Path $Root 'index.html'
. (Join-Path $PSScriptRoot 'DownloadBindings.ps1')
$downloadEditions = (Get-FmsFileDoContent -LiteralPath (Join-Path $Root '_data/downloads.json') -Raw | ConvertFrom-Json -AsHashtable).editions
$languagesPath = Join-Path $Root '_data/languages.yml'
$dataDir = Join-Path $Root '_data/landing'

if (-not (Test-FmsFileDoPath -LiteralPath $sourcePath -PathType Leaf)) { Stop-CannotRun 'index.html not found' }
if (-not (Test-FmsFileDoPath -LiteralPath $languagesPath -PathType Leaf)) { Stop-CannotRun '_data/languages.yml not found' }

# ---- languages -------------------------------------------------------------------------------

$languages = [System.Collections.Generic.List[object]]::new()
$current = $null
foreach ($line in @(Read-FmsFileDoLines ($languagesPath) ($utf8))) {
    if ($line -match '^- code:\s*(\S+)\s*$') {
        $current = [ordered]@{ code = $Matches[1]; slug = ''; endonym = ''; dir = 'ltr' }
        $languages.Add($current)
    } elseif ($null -ne $current -and $line -match '^\s+(slug|endonym|dir):\s*(.+?)\s*$') {
        $current[$Matches[1]] = $Matches[2]
    }
}
if ($languages.Count -eq 0) { Stop-CannotRun '_data/languages.yml lists no language' }

$translations = @{}
foreach ($lang in $languages) {
    if ($handPages.Contains($lang.slug)) { continue }
    $dataPath = Join-Path $dataDir "$($lang.slug).json"
    if (-not (Test-FmsFileDoPath -LiteralPath $dataPath -PathType Leaf)) { continue }
    try {
        $translations[$lang.slug] = (Read-FmsFileDoText ($dataPath) ($utf8)) | ConvertFrom-Json -AsHashtable
    } catch {
        Stop-CannotRun "_data/landing/$($lang.slug).json is not valid JSON: $($_.Exception.Message)"
    }
}

# A language has a landing page when it is hand-maintained or owns a data file.
$present = @($languages | Where-Object { $handPages.Contains($_.slug) -or $translations.ContainsKey($_.slug) })

function Get-PageFile($lang) {
    if ($lang.slug -eq 'en') { return 'index.html' }
    return "index-$($lang.slug).html"
}

function Get-PageUrl($lang) {
    if ($lang.slug -eq 'en') { return $siteUrl }
    return $siteUrl + (Get-PageFile $lang)
}

# ---- regions ---------------------------------------------------------------------------------

function Get-AlternatesRegion([string]$indent) {
    $lines = [System.Collections.Generic.List[string]]::new()
    $lines.Add("$indent<!-- lang-alternates:begin - rendered by scripts/site/generate-landing-pages.ps1 from _data/languages.yml -->")
    foreach ($lang in $present) {
        $lines.Add("$indent<link rel=`"alternate`" hreflang=`"$($lang.code)`" href=`"$(Get-PageUrl $lang)`">")
    }
    $lines.Add("$indent<link rel=`"alternate`" hreflang=`"x-default`" href=`"$siteUrl`">")
    $lines.Add("$indent<!-- lang-alternates:end -->")
    return $lines -join "`n"
}

$familyLangs = [ordered]@{ ru = 'ru'; en = 'en'; uk = 'ua' }

function Get-LangCode($lang) { return ($lang.code -split '-')[0].ToUpperInvariant() }

function Get-LangRowRegion([string]$indent, $pageLang, [string]$label) {
    $items = [System.Collections.Generic.List[string]]::new()
    if (-not $familyLangs.Contains($pageLang.slug)) {
        # PAGE-STYLE 4.2 fixes the order RU, EN, UA; _data/languages.yml lists English first.
        foreach ($slug in $familyLangs.Keys) {
            $lang = $present | Where-Object { $_.slug -eq $slug } | Select-Object -First 1
            if ($null -eq $lang) { continue }
            $key = $familyLangs[$slug]
            $items.Add("<a href=`"$(Get-PageFile $lang)`" hreflang=`"$($lang.code)`" data-lang=`"$key`" title=`"$($lang.endonym)`">$($key.ToUpperInvariant())</a>")
        }
    }
    foreach ($lang in $present) {
        if ($familyLangs.Contains($lang.slug)) { continue }
        if ($lang.slug -eq $pageLang.slug) {
            $items.Add("<span aria-current=`"page`" title=`"$($lang.endonym)`">$(Get-LangCode $lang)</span>")
        } else {
            $items.Add("<a href=`"$(Get-PageFile $lang)`" hreflang=`"$($lang.code)`" title=`"$($lang.endonym)`">$(Get-LangCode $lang)</a>")
        }
    }
    $lines = @(
        "$indent<!-- lang-row:begin - rendered by scripts/site/generate-landing-pages.ps1 from _data/languages.yml -->"
        "$indent<nav class=`"lang-row`" aria-label=`"$label`">"
        ($items | ForEach-Object { "$indent    $_" })
        "$indent</nav>"
        "$indent<!-- lang-row:end -->"
    )
    return $lines -join "`n"
}

$handOgLocales = @{ en = 'en_US'; ru = 'ru_RU'; uk = 'uk_UA' }
$footerSourcePath = Join-Path $PSScriptRoot 'family-footer.json'
$footerTools = if (Test-FmsFileDoPath -LiteralPath $footerSourcePath -PathType Leaf) {
    @(((Read-FmsFileDoText ($footerSourcePath) ($utf8)) | ConvertFrom-Json).tools)
} else { @() }
$footerBeginMarker = '<!-- family-footer:begin - rendered from scripts/site/family-footer.json by scripts/site/render-family-footer.ps1; edit the source, not this block -->'
$footerEndMarker = '<!-- family-footer:end -->'

function Get-FamilyFooterRegion([string]$indent, [string]$locale) {
    $lines = [System.Collections.Generic.List[string]]::new()
    $lines.Add($indent + $footerBeginMarker)
    foreach ($tool in $footerTools) {
        $displayName = [System.Net.WebUtility]::HtmlEncode($tool.name)
        $caption = if ($tool.caption.PSObject.Properties[$locale]) { $tool.caption.$locale } else { $tool.caption.en }
        $lines.Add(('{0}<a href="{1}"><b>{2}</b><span>{3}</span></a>' -f $indent, $tool.url, $displayName, $caption))
    }
    $lines.Add($indent + $footerEndMarker)
    return ($lines -join "`n")
}

function Get-OgLocale($lang) {
    if ($handOgLocales.ContainsKey($lang.slug)) { return $handOgLocales[$lang.slug] }
    $data = $translations[$lang.slug]
    if ($data -and $data.ContainsKey('og_locale') -and $data.og_locale) { return $data.og_locale }
    return $lang.code -replace '-', '_'
}

function Set-OgLocales([string]$html, $pageLang) {
    $own = Get-OgLocale $pageLang
    $others = @($present | Where-Object { $_.slug -ne $pageLang.slug } | ForEach-Object { Get-OgLocale $_ })
    return [regex]::Replace($html, '(?m)^([ \t]*)<meta property="og:locale" content="[^"]*">(\r?\n[ \t]*<meta property="og:locale:alternate" content="[^"]*">)*', {
            param($m)
            $i = $m.Groups[1].Value
            $lines = @("$i<meta property=`"og:locale`" content=`"$own`">") + @($others | ForEach-Object { "$i<meta property=`"og:locale:alternate`" content=`"$_`">" })
            $lines -join "`n"
        })
}

function Set-Regions([string]$html, $pageLang, [string]$label) {
    $html = Set-OgLocales $html $pageLang
    $alt = [regex]::Match($html, '(?s)(?<indent>[ \t]*)<!-- lang-alternates:begin\b.*?<!-- lang-alternates:end -->')
    if (-not $alt.Success) {
        $alt = [regex]::Match($html, '(?m)(?<indent>^[ \t]*)<link rel="alternate" hreflang="[^"]*" href="[^"]*">(\r?\n[ \t]*<link rel="alternate" hreflang="[^"]*" href="[^"]*">)*')
    }
    if (-not $alt.Success) { throw "no hreflang block and no lang-alternates region" }
    $html = $html.Remove($alt.Index, $alt.Length).Insert($alt.Index, (Get-AlternatesRegion $alt.Groups['indent'].Value))

    $html = [regex]::Replace($html, '(?s)\n[ \t]*<!-- lang-list:begin\b.*?<!-- lang-list:end -->', '')

    $row = [regex]::Match($html, '(?s)(?<indent>[ \t]*)<!-- lang-row:begin\b.*?<!-- lang-row:end -->')
    if ($row.Success) {
        $html = $html.Remove($row.Index, $row.Length).Insert($row.Index, (Get-LangRowRegion $row.Groups['indent'].Value $pageLang $label))
    } else {
        $anchor = [regex]::Match($html, '(?s)(?<indent>[ \t]*)<header class="site-header">.*?</header>\n')
        if (-not $anchor.Success) { throw 'no site header to place the lang-row region after' }
        $at = $anchor.Index + $anchor.Length
        $html = $html.Insert($at, "`n" + (Get-LangRowRegion $anchor.Groups['indent'].Value $pageLang $label) + "`n")
    }
    if ($footerTools.Count -gt 0) {
        $ff = [regex]::Match($html, '(?s)(?<indent>[ \t]*)<!-- family-footer:begin\b.*?' + [regex]::Escape($footerEndMarker))
        if ($ff.Success) {
            $html = $html.Remove($ff.Index, $ff.Length).Insert($ff.Index, (Get-FamilyFooterRegion $ff.Groups['indent'].Value $pageLang.slug))
        }
    }
    return $html
}

# ---- segmentation ----------------------------------------------------------------------------

$inlineTags = @('a', 'abbr', 'b', 'bdi', 'br', 'cite', 'code', 'em', 'i', 'kbd', 'mark', 'q', 's', 'small', 'span', 'strong', 'sub', 'sup', 'time', 'u', 'wbr')
$textAttributes = 'alt|title|aria-label|placeholder|data-download-label|data-ready-label|data-missing-label|data-preview-label|data-error-label'
$metaNames = @('description', 'keywords', 'twitter:title', 'twitter:description', 'og:title', 'og:description', 'og:image:alt')
$tokenPattern = '(?s)<!-- lang-row:begin\b.*?<!-- lang-row:end -->|<!-- family-footer:begin\b.*?<!-- family-footer:end -->|<!--.*?-->|<script\b[^>]*>.*?</script>|<style\b[^>]*>.*?</style>|<svg\b.*?</svg>|<[^>]+>|[^<]+'
$literalPattern = "'((?:[^'\\\r\n]|\\.)*)'"

function Get-Key([string]$text) { return ([regex]::Replace($text, '\s+', ' ')).Trim() }

function Test-HasLetter([string]$fragment) { return ([regex]::Replace($fragment, '<[^>]+>|&[#a-zA-Z0-9]+;', '')) -match '\p{L}' }

function Test-JsCandidate([string]$before, [string]$value) {
    if (-not (Test-HasLetter $value)) { return $false }
    if ($before -cmatch '(label|title)\s*:\s*$' -or $before -cmatch '(innerText|textContent|innerHTML)\s*\+?=\s*$') { return $true }
    # Lower-case literals are the feature-explorer keyword filters, matched against the English
    # FEATURES page every generated language links to - translating one breaks its filter.
    return ($value -cmatch '^[A-Z][a-z]+ ' -and $value -notmatch '[=(]')
}

# Walks the page once. $onText / $onAttr / $onJs return a replacement or $null (keep).
function Convert-Page([string]$html, [scriptblock]$onText, [scriptblock]$onAttr, [scriptblock]$onJs) {
    $out = [System.Text.StringBuilder]::new()
    $run = [System.Text.StringBuilder]::new()
    $flush = {
        if ($run.Length -eq 0) { return }
        $raw = $run.ToString()
        [void]$run.Clear()
        $m = [regex]::Match($raw, '(?s)^(\s*)(.*?)(\s*)$')
        $body = $m.Groups[2].Value
        $replacement = $null
        if ($body.Length -gt 0 -and (Test-HasLetter $body)) { $replacement = & $onText (Get-Key $body) }
        if ($null -ne $replacement) {
            [void]$out.Append($m.Groups[1].Value).Append($replacement).Append($m.Groups[3].Value)
        } else {
            [void]$out.Append($raw)
        }
    }
    foreach ($tok in [regex]::Matches($html, $tokenPattern)) {
        $t = $tok.Value
        if ($t.StartsWith('<!--') -or $t.StartsWith('<style') -or $t.StartsWith('<svg')) {
            & $flush; [void]$out.Append($t); continue
        }
        if ($t.StartsWith('<script')) {
            & $flush
            $open = [regex]::Match($t, '^<script\b[^>]*>').Value
            if ($open -match '\bsrc=') { [void]$out.Append($t); continue }
            if ($open -match 'application/ld\+json') {
                $t = [regex]::Replace($t, '("description":\s*")((?:[^"\\]|\\.)*)(")', {
                        param($d)
                        $r = & $onAttr (Get-Key $d.Groups[2].Value)
                        if ($null -eq $r) { return $d.Value }
                        return $d.Groups[1].Value + ($r -replace '\\', '\\' -replace '"', '\"') + $d.Groups[3].Value
                    })
                [void]$out.Append($t); continue
            }
            $t = [regex]::Replace($t, $literalPattern, {
                    param($l)
                    $before = $t.Substring([Math]::Max(0, $l.Index - 40), [Math]::Min(40, $l.Index))
                    $r = & $onJs $l.Groups[1].Value $before
                    if ($null -eq $r) { return $l.Value }
                    return "'" + ($r -replace "\\", "\\" -replace "'", "\'") + "'"
                })
            [void]$out.Append($t); continue
        }
        if ($t.StartsWith('<')) {
            $name = [regex]::Match($t, '^</?([a-zA-Z0-9]+)').Groups[1].Value.ToLowerInvariant()
            $tag = [regex]::Replace($t, "\b($textAttributes)=`"([^`"]*)`"", {
                    param($a)
                    $r = & $onAttr (Get-Key $a.Groups[2].Value)
                    if ($null -eq $r) { return $a.Value }
                    return $a.Groups[1].Value + '="' + ($r -replace '"', '&quot;') + '"'
                })
            if ($name -eq 'meta') {
                $metaName = [regex]::Match($tag, '\b(?:name|property)="([^"]+)"').Groups[1].Value
                if ($metaNames -contains $metaName) {
                    $tag = [regex]::Replace($tag, '(\bcontent=")([^"]*)(")', {
                            param($c)
                            $r = & $onAttr (Get-Key $c.Groups[2].Value)
                            if ($null -eq $r) { return $c.Value }
                            return $c.Groups[1].Value + ($r -replace '"', '&quot;') + $c.Groups[3].Value
                        })
                }
            }
            if ($inlineTags -contains $name) { [void]$run.Append($tag) } else { & $flush; [void]$out.Append($tag) }
            continue
        }
        [void]$run.Append($t)
    }
    & $flush
    return $out.ToString()
}

$source = (Read-FmsFileDoText ($sourcePath) ($utf8))
$eol = if ($source.Contains("`r`n")) { "`r`n" } else { "`n" }
$source = $source -replace "`r`n", "`n"
$source = Set-EditionDownloads -Html $source -Editions $downloadEditions -Normalize
$enLang = $languages | Where-Object { $_.slug -eq 'en' } | Select-Object -First 1
if ($null -eq $enLang) { Stop-CannotRun '_data/languages.yml has no en entry' }

# ---- extract ---------------------------------------------------------------------------------

$catalogText = [System.Collections.Generic.List[string]]::new()
$catalogJs = [System.Collections.Generic.List[string]]::new()
$seenText = [System.Collections.Generic.Dictionary[string, int]]::new([System.StringComparer]::Ordinal)
$seenJs = [System.Collections.Generic.Dictionary[string, int]]::new([System.StringComparer]::Ordinal)
$sourceRendered = Set-Regions $source $enLang 'Languages'
$explorerSource = (Read-FmsFileDoText ((Join-Path $Root 'assets/feature-explorer-en.js')) ($utf8)) -replace "`r`n", "`n"
$explorerWrapped = "<script>`n$explorerSource`n</script>"
$null = Convert-Page $sourceRendered `
    { param($k) if (-not $seenText.ContainsKey($k)) { $seenText[$k] = 1; $catalogText.Add($k) }; $null } `
    { param($k) if ($k -match '\p{L}' -and -not $seenText.ContainsKey($k)) { $seenText[$k] = 1; $catalogText.Add($k) }; $null } `
    { param($v, $before) if ((Test-JsCandidate $before $v) -and -not $seenJs.ContainsKey($v)) { $seenJs[$v] = 1; $catalogJs.Add($v) }; $null }
$null = Convert-Page $explorerWrapped `
    { param($k) $null } `
    { param($k) $null } `
    { param($v, $before) if ((Test-JsCandidate $before $v) -and -not $seenJs.ContainsKey($v)) { $seenJs[$v] = 1; $catalogJs.Add($v) }; $null }

if ($Extract) {
    if (-not (Test-FmsFileDoPath -LiteralPath $dataDir)) { New-FmsFileDoItem -ItemType Directory -Path $dataDir | Out-Null }
    $catalog = [ordered]@{
        '_comment' = 'GENERATED by scripts/site/generate-landing-pages.ps1 -Extract from index.html - the source catalog; a translation is _data/landing/<slug>.json with the same keys'
        text       = $catalogText
        js         = $catalogJs
    }
    (Write-FmsFileDoText ((Join-Path $dataDir 'en.json')) ((($catalog | ConvertTo-Json -Depth 5) -replace "`r`n", "`n") + "`n") ($utf8))
    Write-Host "generate-landing-pages: extracted $($catalogText.Count) text and $($catalogJs.Count) js segment(s) to _data/landing/en.json" -ForegroundColor Green
    exit 0
}

# ---- generate --------------------------------------------------------------------------------

function Get-DocLinkMap([string]$slug) {
    $map = @{}
    $suffix = "-$slug.md"
    foreach ($file in Get-FmsFileDoChildItem -LiteralPath (Join-Path $Root 'docs') -Recurse -File -Filter "*$suffix") {
        $enFile = Join-Path $file.DirectoryName ($file.Name.Substring(0, $file.Name.Length - $suffix.Length) + '.md')
        if (-not (Test-FmsFileDoPath -LiteralPath $enFile -PathType Leaf)) { continue }
        $enLink = [regex]::Match((Read-FmsFileDoText ($enFile) ($utf8)), '(?m)^permalink:\s*/(\S+)').Groups[1].Value
        $trLink = [regex]::Match((Read-FmsFileDoText ($file.FullName) ($utf8)), '(?m)^permalink:\s*/(\S+)').Groups[1].Value
        if (-not $enLink -or -not $trLink) { continue }
        $map[$enLink] = $trLink
        if ($enLink.EndsWith('/')) { $map[$enLink + 'index.html'] = $trLink }
    }
    return $map
}

$expected = [ordered]@{}
$staleKeys = [System.Collections.Generic.List[string]]::new()

foreach ($lang in $present) {
    $file = Get-PageFile $lang
    if ($handPages.Contains($lang.slug)) {
        $path = Join-Path $Root $file
        if (-not (Test-FmsFileDoPath -LiteralPath $path -PathType Leaf)) { Stop-CannotRun "$file not found" }
        $html = (Read-FmsFileDoText ($path) ($utf8)) -replace "`r`n", "`n"
        $expected[$file] = Set-EditionDownloads -Html (Set-Regions $html $lang $handPages[$lang.slug]) -Editions $downloadEditions
        continue
    }

    $data = $translations[$lang.slug]
    $text = if ($data.ContainsKey('text') -and $data.text) { $data.text } else { @{} }
    $js = if ($data.ContainsKey('js') -and $data.js) { $data.js } else { @{} }
    $label = if ($data.ContainsKey('languages_label') -and $data.languages_label) { $data.languages_label } else { 'Languages' }
    foreach ($k in $text.Keys) { if (-not $seenText.ContainsKey($k)) { $staleKeys.Add("_data/landing/$($lang.slug).json text: $k") } }
    foreach ($k in $js.Keys) { if (-not $seenJs.ContainsKey($k)) { $staleKeys.Add("_data/landing/$($lang.slug).json js: $k") } }

    $html = Convert-Page $sourceRendered `
        { param($k) if ($text.ContainsKey($k)) { $text[$k] } else { $null } } `
        { param($k) if ($text.ContainsKey($k)) { $text[$k] } else { $null } } `
        { param($v, $before) if ($js.ContainsKey($v)) { $js[$v] } else { $null } }

    $localizedExplorer = Convert-Page $explorerWrapped `
        { param($k) $null } `
        { param($k) $null } `
        { param($v, $before) if ($js.ContainsKey($v)) { $js[$v] } else { $null } }
    $localizedExplorer = $localizedExplorer.Substring(9, $localizedExplorer.Length - 19)
    $explorerFile = "assets/feature-explorer-$($lang.slug).js"
    $expected[$explorerFile] = $localizedExplorer
    $html = $html.Replace('assets/feature-explorer-en.js', $explorerFile)

    $url = Get-PageUrl $lang
    $html = $html.Replace('<html lang="en">', "<html lang=`"$($lang.code)`" dir=`"$($lang.dir)`">")
    $html = [regex]::Replace($html, '<link rel="canonical" href="[^"]*">', "<link rel=`"canonical`" href=`"$url`">")
    $html = [regex]::Replace($html, '<meta property="og:url" content="[^"]*">', "<meta property=`"og:url`" content=`"$url`">")
    $html = [regex]::Replace($html, '"url": "https://serzhyale\.github\.io/FastMediaSorter_mob_v2/"', "`"url`": `"$url`"")
    $html = $html.Replace('"inLanguage": "en"', "`"inLanguage`": `"$($lang.code)`"")
    $html = $html.Replace('<a class="brand" href="index.html">', "<a class=`"brand`" href=`"$file`">")
    $html = [regex]::Replace($html, '<a href="index.html" class="on"(?: aria-current="page")? data-lang="en">', '<a href="index.html" data-lang="en">')
    $links = Get-DocLinkMap $lang.slug
    $html = [regex]::Replace($html, 'href="(docs/[^"#]+)', {
            param($h)
            if ($links.ContainsKey($h.Groups[1].Value)) { return 'href="' + $links[$h.Groups[1].Value] }
            return $h.Value
        })
    $html = Set-Regions $html $lang $label
    $expected[$file] = Set-EditionDownloads -Html $html -Editions $downloadEditions
}

foreach ($nolegalFile in 'nolegal.html', 'nolegal-ru.html', 'nolegal-uk.html') {
    $nolegalPath = Join-Path $Root $nolegalFile
    if (Test-FmsFileDoPath -LiteralPath $nolegalPath -PathType Leaf) {
        $nolegalHtml = (Read-FmsFileDoText ($nolegalPath) ($utf8)) -replace "`r`n", "`n"
        $expected[$nolegalFile] = Set-EditionDownloads -Html $nolegalHtml -Editions $downloadEditions
    }
}

$stale = [System.Collections.Generic.List[string]]::new()
$written = 0
foreach ($file in $expected.Keys) {
    $path = Join-Path $Root $file
    $want = $expected[$file]
    $fileEol = $eol
    $have = $null
    if (Test-FmsFileDoPath -LiteralPath $path -PathType Leaf) {
        $have = (Read-FmsFileDoText ($path) ($utf8))
        $fileEol = if ($have.Contains("`r`n")) { "`r`n" } else { "`n" }
    }
    $want = $want -replace "`n", $fileEol
    if ($have -ceq $want) { continue }
    if ($Check) { $stale.Add($file); continue }
    (Write-FmsFileDoText ($path) ($want) ($utf8))
    $written++
    if (-not $Quiet) { Write-Host "  wrote $file" }
}

if ($Check) {
    foreach ($s in $stale) { Write-Host "  STALE $s - run scripts/site/generate-landing-pages.ps1" -ForegroundColor Red }
    foreach ($k in $staleKeys) { Write-Host "  STALE-KEY $k" -ForegroundColor Red }
    if ($stale.Count -gt 0 -or $staleKeys.Count -gt 0) {
        Write-Host "generate-landing-pages: FAIL ($($stale.Count) stale page(s), $($staleKeys.Count) stale key(s))" -ForegroundColor Red
        exit 1
    }
    Write-Host "generate-landing-pages: PASS ($($expected.Count) pages current)" -ForegroundColor Green
    exit 0
}

foreach ($k in $staleKeys) { Write-Host "  stale key (the English page no longer has it): $k" -ForegroundColor Yellow }
Write-Host "generate-landing-pages: OK ($($expected.Count) pages, $written written)" -ForegroundColor Green
exit 0
