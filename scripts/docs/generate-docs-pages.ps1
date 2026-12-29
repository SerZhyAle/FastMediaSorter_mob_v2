# Generator: Documentation HTML Pages Compiler
# Part of S3410 (docs-external-content-decoupling)
# Compiles external Markdown recipe files and snippets from docs/content/ into standalone HTML pages under documentation/

[CmdletBinding()]
param (
    [switch]$Check,
    [switch]$StampOnly,
    [string]$Lang = "en",
    [string]$ContentDir,
    [string]$OutputDir = "documentation"
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

if (-not $ContentDir) {
    if ($Lang -eq 'ru') {
        $ContentDir = "docs/content/recipes-ru"
    } elseif ($Lang -eq 'uk') {
        $ContentDir = "docs/content/recipes-uk"
    } else {
        $ContentDir = "docs/content/recipes"
    }
}

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'DocumentationShell.ps1')
. (Join-Path $PSScriptRoot 'lib/doc-stamp.ps1')
. (Join-Path $PSScriptRoot 'lib/portal-glyphs.ps1')
. (Join-Path $PSScriptRoot 'lib/page-availability.ps1')
$repoRoot = Resolve-Path "$PSScriptRoot/../.."
# SITE-REPRESENTATION rule 9 (S4107): the badge is derived from the build through the English
# recipe's availability terms, so the three languages render one decision.
$script:AvailabilityContext = Get-PageAvailabilityContext -RepoRoot $repoRoot.Path
$script:AvailabilityByPage = Get-RecipeAvailabilityMap -RepoRoot $repoRoot.Path
$contentRoot = Join-Path $repoRoot $ContentDir
$outputRoot = Join-Path $repoRoot $OutputDir

if (-not (Test-FmsFileDoPath $contentRoot)) {
    Write-Error "generate-docs-pages: Content directory not found at $contentRoot"
    exit 1
}

$recipeFiles = Get-FmsFileDoChildItem -Path $contentRoot -Filter *.md -File | Sort-Object Name

# A double-quoted YAML scalar escapes its inner quote and backslash; stripping the outer quotes
# alone left a literal \" in the published HTML (S3503). Plain and single-quoted values pass through.
function ConvertFrom-YamlQuotedScalar([string]$value) {
    if ($value.Length -ge 2 -and $value.StartsWith('"') -and $value.EndsWith('"')) {
        return [regex]::Replace($value.Substring(1, $value.Length - 2), '\\(["\\])', '$1')
    }
    return $value
}

function Parse-Frontmatter([string]$rawText) {
    if ($rawText -notmatch '^---\r?\n([\s\S]*?)\r?\n---\r?\n([\s\S]*)$') {
        throw "Missing or malformed frontmatter delimiters (---)"
    }
    $yamlBlock = $Matches[1]
    $bodyBlock = $Matches[2].Trim()

    # Simple robust YAML parser for documentation recipe schema
    $meta = [ordered]@{}
    $currentKey = $null
    $currentList = $null
    $currentDict = $null
    $currentStep = $null
    $inSteps = $false
    $inIngredients = $false
    $inNext = $false
    $inSnippets = $false
    $inTips = $false

    $lines = $yamlBlock -split "\r?\n"
    for ($i = 0; $i -lt $lines.Length; $i++) {
        $line = $lines[$i]
        $trimmed = $line.Trim()
        if ([string]::IsNullOrWhiteSpace($trimmed) -or $trimmed.StartsWith('#')) { continue }

        # Top level scalar key: value
        if ($line -match '^([a-z0-9_]+):\s*(.*)$' -and -not $line.StartsWith(' ') -and -not $line.StartsWith('-')) {
            $key = $Matches[1]
            $val = $Matches[2].Trim()
            $currentKey = $key
            $inSteps = ($key -eq 'steps')
            $inIngredients = ($key -eq 'ingredients')
            $inNext = ($key -eq 'next_recipes')
            $inSnippets = ($key -eq 'snippets')
            $inTips = ($key -eq 'tips')

            if ($inSteps) {
                $meta['steps'] = [System.Collections.Generic.List[object]]::new()
            } elseif ($inIngredients) {
                $meta['ingredients'] = [System.Collections.Generic.List[string]]::new()
            } elseif ($inNext) {
                $meta['next_recipes'] = [System.Collections.Generic.List[object]]::new()
            } elseif ($inSnippets) {
                $meta['snippets'] = [System.Collections.Generic.List[object]]::new()
            } elseif ($inTips) {
                $meta['tips'] = [System.Collections.Generic.List[string]]::new()
            } elseif ($val -eq '|') {
                $multiTop = [System.Text.StringBuilder]::new()
                while ($i + 1 -lt $lines.Length -and ($lines[$i + 1].StartsWith('  ') -or [string]::IsNullOrWhiteSpace($lines[$i + 1]))) {
                    $i++
                    $multiTop.AppendLine($lines[$i].TrimStart()) | Out-Null
                }
                $meta[$key] = $multiTop.ToString().Trim()
            } else {
                $meta[$key] = ConvertFrom-YamlQuotedScalar $val
            }
            continue
        }

        # List item under ingredients
        if ($inIngredients -and $line -match '^\s*-\s+(.*)$') {
            $meta['ingredients'].Add((ConvertFrom-YamlQuotedScalar $Matches[1].Trim()))
            continue
        }

        if ($inTips -and $line -match '^\s*-\s+(.*)$') {
            $meta['tips'].Add((ConvertFrom-YamlQuotedScalar $Matches[1].Trim()))
            continue
        }

        # Step item
        if ($inSteps) {
            if ($line -match '^\s*-\s+number:\s*(\d+)') {
                $currentStep = [ordered]@{ number = [int]$Matches[1]; text = "" }
                $meta['steps'].Add($currentStep)
                continue
            }
            if ($currentStep) {
                if ($line -match '^\s+([a-z0-9_]+):\s*(.*)$') {
                    $skey = $Matches[1]
                    $sval = $Matches[2].Trim()
                    if ($sval -eq '|') {
                        # Multi-line text block
                        $multiText = [System.Text.StringBuilder]::new()
                        while ($i + 1 -lt $lines.Length -and ($lines[$i + 1].StartsWith('      ') -or [string]::IsNullOrWhiteSpace($lines[$i + 1]))) {
                            $i++
                            $multiText.AppendLine($lines[$i].TrimStart()) | Out-Null
                        }
                        $currentStep[$skey] = $multiText.ToString().Trim()
                    } elseif ($skey -eq 'image' -or $skey -eq 'image_bookmark' -or $skey -eq 'callout') {
                        $subObj = [ordered]@{}
                        $currentStep[$skey] = $subObj
                        while ($i + 1 -lt $lines.Length -and $lines[$i + 1] -match '^\s{6,8}([a-z0-9_]+):\s*(.*)$') {
                            $i++
                            $subK = $Matches[1]
                            $subObj[$subK] = ConvertFrom-YamlQuotedScalar $Matches[2].Trim()
                        }
                    } else {
                        $currentStep[$skey] = ConvertFrom-YamlQuotedScalar $sval
                    }
                }
            }
            continue
        }

        # Snippets item
        if ($inSnippets) {
            if ($line -match '^\s*-\s+title:\s*(.*)$') {
                $snipObj = [ordered]@{ title = $Matches[1].Trim() }
                $meta['snippets'].Add($snipObj)
                while ($i + 1 -lt $lines.Length -and $lines[$i + 1] -match '^\s{4,6}([a-z0-9_]+):\s*(.*)$') {
                    $i++
                    $snipObj[$Matches[1]] = $Matches[2].Trim()
                }
                continue
            }
        }

        # Next recipes item
        if ($inNext) {
            if ($line -match '^\s*-\s+title:\s*(.*)$') {
                $nextObj = [ordered]@{ title = $Matches[1].Trim() }
                $meta['next_recipes'].Add($nextObj)
                while ($i + 1 -lt $lines.Length -and $lines[$i + 1] -match '^\s{4,6}([a-z0-9_]+):\s*(.*)$') {
                    $i++
                    $nextObj[$Matches[1]] = $Matches[2].Trim()
                }
                continue
            }
        }
    }

    return @{
        Meta = $meta
        Body = $bodyBlock
    }
}

function Format-MarkdownInline([string]$text) {
    if ([string]::IsNullOrWhiteSpace($text)) { return "" }
    # bold **text**
    $text = [regex]::Replace($text, '\*\*([^*]+)\*\*', '<strong>$1</strong>')
    # code `code`
    $text = [regex]::Replace($text, '`([^`]+)`', '<code>$1</code>')
    # links [text](page:<page_id>) | [text](term:<term_id>) | [text](glyph:<meaning>) | [text](https://..)
    $text = [regex]::Replace($text, '\[([^\]]+)\]\(([^)\s]+)\)', {
            param($lm)
            Resolve-MarkdownLink $lm.Groups[1].Value $lm.Groups[2].Value
        })
    return ConvertTo-MenuPath $text
}

# SITE-EXPERIENCE rule 3: a menu path has one form on every page. The sources write it as an arrow
# chain - one bold run (**Settings → General**) or separately marked entries (**A** → **B**,
# «A» → tab «B», a term link → **B**) - and both render as the menu-path component. Prose paths
# without marks are left as written. Only an entry after an arrow may carry a lowercase descriptor
# ("tab «General»"); before the first arrow such a word belongs to the sentence.
$script:MenuPathEntry = '(?:<strong>[^<→]+</strong>|«[^»<]+»|<span class="doc-link-term"[^>]*>[^<]+</span>)'
$script:MenuPathLaterEntry = '(?:' + $script:MenuPathEntry + '|\p{Ll}+\s+«[^»<]+»)'

function Format-MenuPath([string[]]$items) {
    $parts = foreach ($item in $items) {
        $label = $item.Trim() -replace '^<strong>(.*)</strong>$', '$1' -replace '^«([^»]+)»$', '$1'
        '<span class="doc-menu-path-item">' + $label + '</span>'
    }
    return '<span class="doc-menu-path">' + ($parts -join '<span class="doc-menu-path-sep">→</span>') + '</span>'
}

function ConvertTo-MenuPath([string]$html) {
    $html = [regex]::Replace($html, '<strong>([^<]*?→[^<]*)</strong>', {
            param($m)
            Format-MenuPath ($m.Groups[1].Value -split '\s*→\s*')
        })
    $chain = $script:MenuPathEntry + '(?:\s*→\s*' + $script:MenuPathLaterEntry + ')+'
    return [regex]::Replace($html, $chain, {
            param($m)
            Format-MenuPath ([regex]::Split($m.Value, '\s*→\s*'))
        })
}

# Links name a page by its permanent page_id, never by file path, so a page can move without
# breaking its readers; a page that is not written yet renders as a bookmark (S2945 linking rules).
function Resolve-MarkdownLink([string]$label, [string]$target) {
    if ($target.StartsWith('page:')) {
        $pageId = $target.Substring(5)
        if (-not $script:ManifestPages.ContainsKey($pageId)) {
            throw "Link to unknown page_id '$pageId' in $($script:CurrentOutRel)"
        }
        if ($script:PageTargets.ContainsKey($pageId)) {
            $href = Get-RelativeHref $script:CurrentOutRel $script:PageTargets[$pageId]
            return "<a href=`"$href`" class=`"doc-link`">$label</a>"
        }
        $owner = $script:ManifestPages[$pageId].ticket
        return "<span class=`"doc-bookmark`" data-page-id=`"$pageId`" title=`"Covered in $owner`">$label</span>"
    }
    if ($target.StartsWith('term:')) {
        $termId = $target.Substring(5)
        if (-not $script:TermIds.Contains($termId)) {
            throw "Link to unknown termbase id '$termId' in $($script:CurrentOutRel)"
        }
        return "<span class=`"doc-link-term`" data-term=`"$termId`">$label</span>"
    }
    if ($target.StartsWith('glyph:')) {
        # SITE-EXPERIENCE rule 6: a control is named with its ICON-SET glyph, never an emoji.
        return '<span class="doc-glyph-label">' + (Get-PortalGlyph -Meaning $target.Substring(6)) + $label + '</span>'
    }
    if ($target -match '^https?://') {
        return "<a href=`"$target`" target=`"_blank`" rel=`"noopener`" class=`"doc-link-external`">$label</a>"
    }
    return "<a href=`"$(Resolve-DocsAddress $script:CurrentOutRel $target)`" class=`"doc-link`">$label</a>"
}

function Get-RelativeHref([string]$fromRel, [string]$toRel) {
    $fromDir = Split-Path $fromRel -Parent
    if ([string]::IsNullOrEmpty($fromDir)) { return $toRel }
    return [System.IO.Path]::GetRelativePath($fromDir, $toRel).Replace('\', '/')
}

# S3539: a docs page's published address lives only in its `permalink:` front matter and can differ
# from the source file name (docs/howto/index.md serves as /docs/howto/), so a docs/ target is
# resolved through $script:DocsAddressMap; anything else passes through
# unchanged. $target is relative to the current page; the result keeps its #fragment / ?query.
function Resolve-DocsAddress([string]$fromRel, [string]$target) {
    $pathPart = ($target -split '[#?]')[0]
    if ([string]::IsNullOrWhiteSpace($pathPart)) { return $target }
    $suffix = $target.Substring($pathPart.Length)
    # Pages live under documentation/, so walking `..` starts there - otherwise a surplus `..`
    # would be silently absorbed and a wrong target would still hit the map.
    $segments = [System.Collections.Generic.List[string]]::new()
    $segments.Add('documentation')
    $fromDir = Split-Path $fromRel -Parent
    if ($fromDir) { foreach ($seg in ($fromDir -split '[\\/]')) { $segments.Add($seg) } }
    foreach ($seg in ($pathPart -split '/')) {
        if ($seg -eq '..') {
            if ($segments.Count -gt 0) { $segments.RemoveAt($segments.Count - 1) }
        } elseif ($seg -ne '.' -and $seg -ne '') {
            $segments.Add($seg)
        }
    }
    $sitePath = ($segments -join '/')
    if (-not $sitePath.StartsWith('docs/')) { return $target }
    $published = $script:DocsAddressMap[$sitePath]
    if (-not $published) { return $target }
    $up = '../' * ($fromRel.Split('/').Count - 1)
    return "$up../$published$suffix"
}

function Get-CorpusNavHtml([string]$outRel, [string]$p) {
    if ($script:CorpusPages.Count -eq 0) { return "" }
    $nav = [System.Text.StringBuilder]::new()
    $groups = $script:CorpusPages | Sort-Object Category, Order, Title | Group-Object Category
    foreach ($group in $groups) {
        $nav.Append("`n                <div class=`"doc-sidebar-section`">`n                    <div class=`"doc-sidebar-title`">$($group.Name)</div>`n                    <ul class=`"doc-sidebar-list`">") | Out-Null
        foreach ($page in $group.Group) {
            $active = if ($page.OutRel -eq $outRel) { ' active' } else { '' }
            $nav.Append("`n                        <li><a href=`"$p$($page.OutRel)`" class=`"doc-sidebar-link$active`">$($page.Title)</a></li>") | Out-Null
        }
        $nav.Append("`n                    </ul>`n                </div>") | Out-Null
    }
    return $nav.ToString()
}

function Format-MarkdownBlock([string]$text) {
    if ([string]::IsNullOrWhiteSpace($text)) { return "" }
    $blocks = [regex]::Split($text.Trim(), '\r?\n\s*\r?\n')
    $out = [System.Collections.Generic.List[string]]::new()
    foreach ($block in $blocks) {
        $blockLines = @($block -split '\r?\n' | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
        $bullets = @($blockLines | Where-Object { $_ -match '^\s*[-*]\s+' })
        $numbered = @($blockLines | Where-Object { $_ -match '^\s*\d+\.\s+' })
        if ($bullets.Count -eq $blockLines.Count) {
            $items = $blockLines | ForEach-Object { "<li>" + (Format-MarkdownInline ($_ -replace '^\s*[-*]\s+', '')) + "</li>" }
            $out.Add("<ul>" + ($items -join '') + "</ul>")
        } elseif ($numbered.Count -eq $blockLines.Count) {
            $items = $blockLines | ForEach-Object { "<li>" + (Format-MarkdownInline ($_ -replace '^\s*\d+\.\s+', '')) + "</li>" }
            $out.Add("<ol>" + ($items -join '') + "</ol>")
        } else {
            $out.Add("<p>" + (Format-MarkdownInline ($blockLines -join ' ')) + "</p>")
        }
    }
    return ($out -join "`n                        ")
}

function ConvertTo-HtmlAttribute([string]$text) {
    return [System.Net.WebUtility]::HtmlEncode(([string]$text))
}

# DOC-EXTERNAL-QUALITY rule 5 reads "under 60" / "under 160" and item C "the 60-character limit";
# staying strictly below satisfies both readings. Search engines count characters, not UTF-16 units,
# so the budget is in code points of the entity-decoded text.
$script:SeoTitleMax = 59
$script:SeoDescriptionMax = 159
$script:SeoTitleSuffix = ' - Fast Media Sorter & Organizer'

function Get-CodePointCount([string]$text) {
    return @($text.EnumerateRunes()).Count
}

function Limit-CodePoints([string]$text, [int]$max) {
    $plain = ([System.Net.WebUtility]::HtmlDecode(([string]$text)) -replace '\s+', ' ').Trim()
    if ((Get-CodePointCount $plain) -le $max) { return $plain }
    $runes = @($plain.EnumerateRunes())
    $cut = [string]::Concat(@($runes[0..($max - 3)] | ForEach-Object { $_.ToString() }))
    $space = $cut.LastIndexOf(' ')
    if ($space -gt $cut.Length / 2) { $cut = $cut.Substring(0, $space) }
    # A cut that ends on a joining word ("Sleep Timer and..") reads as a broken sentence.
    $cut = [regex]::Replace($cut.TrimEnd(), '(?i)[\s,;:]+(and|or|the|a|an|of|to|with|for|in|on|и|или|в|на|с|для|по|та|і|й|або|з|у)$', '')
    return ($cut.TrimEnd(' ', ',', ';', ':', '.', '-') + '..')
}

function Get-SeoTitle([string]$title) {
    $budget = $script:SeoTitleMax - (Get-CodePointCount $script:SeoTitleSuffix)
    return (Limit-CodePoints $title $budget) + $script:SeoTitleSuffix
}

# S2972: the canon sitemap generator reads a page's address only from a `permalink:` line in its
# first 12 lines, and a static HTML file has nowhere else to declare one. `layout: null` keeps
# Jekyll from wrapping the page in a theme layout once it sees front matter.
function Get-PageFrontMatter([string]$outRel) {
    if (-not $outRel.Contains('/')) { return '' }
    return "---`npermalink: /documentation/$outRel`nlayout: null`n---`n"
}

function Get-SeoHeadHtml([hashtable]$m, [string]$outRel) {
    $pageUrl = "$script:SiteBase/documentation/$outRel"
    $langCode = if ($Lang -eq 'ru') { 'ru' } elseif ($Lang -eq 'uk') { 'uk' } else { 'en' }
    $ogLocale = if ($langCode -eq 'ru') { 'ru_RU' } elseif ($langCode -eq 'uk') { 'uk_UA' } else { 'en_US' }
    $title = [string]$m['title']
    $desc = [string]$m['description']
    $ogImage = $script:DefaultOgImage
    $articleImage = $ogImage
    foreach ($st in @($m['steps'])) {
        if ($st -and $st['image'] -and $st['image']['src']) {
            $articleImage = "$script:SiteBase/documentation/$($st['image']['src'])"
            break
        }
    }

    $homeName = if ($Lang -eq 'ru') { 'Главная' } elseif ($Lang -eq 'uk') { 'Головна' } else { 'Home' }
    $docName = if ($Lang -eq 'ru') { 'Документация' } elseif ($Lang -eq 'uk') { 'Документація' } else { 'Documentation' }
    $crumbs = [System.Collections.Generic.List[object]]::new()
    $crumbs.Add([ordered]@{ '@type' = 'ListItem'; position = 1; name = $homeName; item = "$script:SiteBase/" })
    $crumbs.Add([ordered]@{ '@type' = 'ListItem'; position = 2; name = $docName; item = "$script:SiteBase/documentation/" })
    $crumbs.Add([ordered]@{ '@type' = 'ListItem'; position = 3; name = $title; item = $pageUrl })
    $graph = [System.Collections.Generic.List[object]]::new()
    $graph.Add([ordered]@{ '@type' = 'BreadcrumbList'; itemListElement = $crumbs.ToArray() })

    # S1268 step B7 (finding F59): HowTo rich results are retired, so a guide is a WebPage that belongs to
    # the site and carries its article; the steps stay in the page body, not in the markup.
    $graph.Add([ordered]@{
            '@type'     = 'WebPage'
            '@id'       = $pageUrl
            url         = $pageUrl
            name        = $title
            description = $desc
            inLanguage  = $langCode
            isPartOf    = [ordered]@{ '@type' = 'WebSite'; '@id' = "$script:SiteBase/"; url = "$script:SiteBase/"; name = 'Fast Media Sorter & Organizer' }
            mainEntity  = [ordered]@{
                '@type'     = 'TechArticle'
                headline    = $title
                description = $desc
                inLanguage  = $langCode
                image       = $articleImage
            }
        })
    $ld = [ordered]@{ '@context' = 'https://schema.org'; '@graph' = $graph.ToArray() }
    $ldJson = ConvertTo-Json $ld -Depth 10 -EscapeHandling EscapeHtml

    # S3539 / S3545: language alternates come from the page_id map; a page without a counterpart
    # keeps x-default on itself instead of an address that does not exist.
    $pair = $script:LangAlternates[[string]$m['page_id']]
    $enRel = if ($pair -and $pair['en']) { $pair['en'] } elseif ($langCode -eq 'en') { $outRel } else { $null }
    $ruRel = if ($pair -and $pair['ru']) { $pair['ru'] } elseif ($langCode -eq 'ru') { $outRel } else { $null }
    $ukRel = if ($pair -and $pair['uk']) { $pair['uk'] } elseif ($langCode -eq 'uk') { $outRel } else { $null }
    $xDefaultRel = if ($enRel) { $enRel } else { $outRel }
    $altHtml = [System.Text.StringBuilder]::new()
    if ($enRel) { $null = $altHtml.AppendLine("    <link rel=`"alternate`" hreflang=`"en`" href=`"$script:SiteBase/documentation/$enRel`">") }
    if ($ruRel) { $null = $altHtml.AppendLine("    <link rel=`"alternate`" hreflang=`"ru`" href=`"$script:SiteBase/documentation/$ruRel`">") }
    if ($ukRel) { $null = $altHtml.AppendLine("    <link rel=`"alternate`" hreflang=`"uk`" href=`"$script:SiteBase/documentation/$ukRel`">") }
    $null = $altHtml.Append("    <link rel=`"alternate`" hreflang=`"x-default`" href=`"$script:SiteBase/documentation/$xDefaultRel`">")

    $t = ConvertTo-HtmlAttribute (Get-SeoTitle $title)
    $d = ConvertTo-HtmlAttribute (Limit-CodePoints $desc $script:SeoDescriptionMax)
    # A sample recipe shows the page format, not the product: `noindex: true` keeps it out of search (S1268, Q8).
    $robots = if ([string]$m['noindex'] -eq 'true') { "    <meta name=`"robots`" content=`"noindex`">`n" } else { '' }
    return @"
$robots    <link rel="canonical" href="$pageUrl">
$($altHtml.ToString())
    <meta property="og:type" content="article">
    <meta property="og:url" content="$pageUrl">
    <meta property="og:title" content="$t">
    <meta property="og:description" content="$d">
    <meta property="og:image" content="$ogImage">
    <meta property="og:image:width" content="1200">
    <meta property="og:image:height" content="630">
    <meta property="og:image:alt" content="Fast Media Sorter &amp; Organizer">
    <meta property="og:locale" content="$ogLocale">
    <meta property="og:site_name" content="Fast Media Sorter &amp; Organizer">
    <meta name="twitter:card" content="summary_large_image">
    <meta name="twitter:title" content="$t">
    <meta name="twitter:description" content="$d">
    <meta name="twitter:image" content="$ogImage">
    <script type="application/ld+json">
$ldJson
    </script>
"@
}

function Get-RecipeAvailabilityHtml([hashtable]$m) {
    # Badge row entries and the optional note line; a page whose English recipe declares no resolvable
    # availability stops the run, because a guessed badge is the defect rule 9 forbids.
    $pageId = [string]$m['page_id']
    $entry = $script:AvailabilityByPage[$pageId]
    if (-not $entry) { throw "generate-docs-pages: no English recipe with page_id '$pageId' declares availability:" }
    $resolved = Resolve-PageAvailability -Context $script:AvailabilityContext -Terms $entry.Availability
    if ($resolved.Errors.Count -gt 0) { throw "generate-docs-pages: $pageId availability: $($resolved.Errors -join '; ')" }
    $lang = if ($Lang -in 'ru', 'uk') { $Lang } else { 'en' }
    $marker = Format-PageAvailabilityMarker -Context $script:AvailabilityContext -Resolved $resolved -Lang $lang
    $badges = [System.Collections.Generic.List[string]]::new()
    $badges.Add("                    <span class=`"doc-edition-badge`">$marker</span>")
    foreach ($device in (Split-PageAvailabilityDevices $entry.Devices)) {
        $d = Get-PageAvailabilityDevice -Device $device -Lang $lang
        if (-not $d) { throw "generate-docs-pages: $pageId devices: '$device' is not one of $((Get-PageAvailabilityDeviceVocabulary) -join ', ')" }
        $class = ('doc-device-badge ' + $d.Modifier).Trim()
        $badges.Add("                    <span class=`"$class`">$(Get-PortalGlyph $d.Glyph)$($d.Label)</span>")
    }
    $note = ''
    if ($m['availability_note']) {
        $note = "`n                <p class=`"doc-availability-note`">$(Format-MarkdownInline ([string]$m['availability_note']))</p>"
    }
    return [pscustomobject]@{ Badges = [string]::Join("`n", $badges); Note = $note }
}

function Render-RecipeHtml([hashtable]$doc, [string]$outRel) {
    $m = $doc.Meta
    $script:CurrentOutRel = $outRel
    $body = Format-MarkdownInline $doc.Body
    $p = '../' * ($outRel.Split('/').Count - 1)
    $corpusNav = Get-CorpusNavHtml $outRel $p
    $seoHead = Get-SeoHeadHtml $m $outRel
    $frontMatter = Get-PageFrontMatter $outRel

    $title = $m['title']
    $desc = $m['description']
    $category = if ($m['category']) { $m['category'] } else { "Documentation" }
    $catSlug = if ($m['category_slug']) { $m['category_slug'] } else { "general" }
    $availabilityHtml = Get-RecipeAvailabilityHtml $m
    $recNum = if ($m['recipe_number']) { "Recipe #" + $m['recipe_number'] } else { "Recipe" }

    $badgeClass = switch ($catSlug) {
        "audio" { "doc-badge-music" }
        "settings" { "doc-badge-standard" }
        "programs" { "doc-badge-standard" }
        default { "doc-badge-standard" }
    }

    $sb = [System.Text.StringBuilder]::new()

    # Pre-HTML Chrome
    $sb.AppendLine(@"
$frontMatter<!DOCTYPE html>
<html lang="$(if ($Lang -eq "ru") { "ru" } elseif ($Lang -eq "uk") { "uk" } else { "en" })">

<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <title>$(ConvertTo-HtmlAttribute (Get-SeoTitle $title))</title>
    <meta name="description" content="$(ConvertTo-HtmlAttribute (Limit-CodePoints $desc $script:SeoDescriptionMax))">
$seoHead

    <link rel="icon" type="image/x-icon" href="${p}../favicon.ico">
    <link rel="icon" type="image/svg+xml" href="${p}../favicon.svg">
    <link rel="icon" type="image/png" sizes="32x32" href="${p}../favicon-32x32.png">
    <link rel="icon" type="image/png" sizes="16x16" href="${p}../favicon-16x16.png">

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
    <link rel="stylesheet" href="${p}../assets/sza-kit.css">
    <link rel="stylesheet" href="${p}../styles.css">
    <link rel="stylesheet" href="${p}assets/docs.css">
</head>

<body class="doc-body">

    <!-- Header Chrome -->
    <header class="doc-header">
        <div class="doc-header-inner">
            <div class="doc-header-start">
                <button class="doc-mobile-menu-btn" id="mobileMenuBtn" aria-label="Open Navigation Menu" title="Menu">$(Get-PortalGlyph 'nav.contents')</button>
                <a class="doc-header-brand" href="${p}../$(if ($Lang -eq 'ru') { 'index-ru.html' } elseif ($Lang -eq 'uk') { 'index-uk.html' } else { 'index.html' })">Fast Media Sorter &amp; Organizer<span class="doc-header-brand-dot">.</span></a>
                <a href="${p}$(if ($Lang -eq 'ru') { 'index-ru.html' } elseif ($Lang -eq 'uk') { 'index-uk.html' } else { 'index.html' })" class="doc-badge doc-badge-sm doc-header-docs-link">Docs</a>
            </div>

            <!-- Header Quick Search Button -->
            <button class="doc-search-trigger" data-search-trigger aria-label="Search Documentation">
                $(Get-PortalGlyph 'action.search')
                <span>$(if ($Lang -eq 'ru') { 'Поиск...' } elseif ($Lang -eq 'uk') { 'Пошук...' } else { 'Search...' })</span>
                <kbd>/</kbd>
            </button>

            <nav class="doc-header-nav" aria-label="Main Navigation">
                <a href="${p}overview$(if ($Lang -eq 'ru') { '-ru' } elseif ($Lang -eq 'uk') { '-uk' }).html" class="doc-header-link">$(if ($Lang -eq 'ru') { 'Обзор' } elseif ($Lang -eq 'uk') { 'Огляд' } else { 'Overview' })</a>
                <a href="${p}general/glossary$(if ($Lang -eq 'ru') { '-ru' } elseif ($Lang -eq 'uk') { '-uk' }).html" class="doc-header-link">$(if ($Lang -eq 'ru') { 'Словарь' } elseif ($Lang -eq 'uk') { 'Словник' } else { 'Glossary' })</a>
                <a href="${p}subject-index$(if ($Lang -eq 'ru') { '-ru' } elseif ($Lang -eq 'uk') { '-uk' }).html" class="doc-header-link">$(if ($Lang -eq 'ru') { 'Указатель' } elseif ($Lang -eq 'uk') { 'Покажчик' } else { 'Index' })</a>
                <a href="${p}design-system/index.html" class="doc-header-link">Design System</a>
                <a href="https://github.com/SerZhyAle/FastMediaSorter_mob_v2" target="_blank" rel="noopener" class="doc-header-link doc-link-external">GitHub</a>
                
                <!-- 13-Language Selector -->
                <div class="doc-lang-picker">
                    <button class="doc-lang-btn" id="langBtn" aria-label="Select Language" title="Select Language">Language</button>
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

                <a href="${p}../index.html" title="Fast Media Sorter &amp; Organizer Home" class="doc-header-home"><img src="${p}../apple-touch-icon.png" alt="Fast Media Sorter &amp; Organizer icon" class="doc-app-icon"></a>
                <button type="button" class="doc-theme-btn" id="themeBtn" aria-label="Switch to light theme" title="Switch to light theme"></button>
            </nav>
        </div>
    </header>

    <div class="doc-container">

        <!-- Breadcrumbs -->
        <nav class="doc-breadcrumbs" aria-label="Breadcrumb">
            <a href="${p}../$(if ($Lang -eq "ru") { "index-ru.html" } elseif ($Lang -eq "uk") { "index-uk.html" } else { "index.html" })">$(if ($Lang -eq "ru") { "Главная" } elseif ($Lang -eq "uk") { "Головна" } else { "Home" })</a>
            <span class="doc-breadcrumb-separator">/</span>
            <a href="${p}$(if ($Lang -eq "ru") { "index-ru.html" } elseif ($Lang -eq "uk") { "index-uk.html" } else { "index.html" })">$(if ($Lang -eq "ru") { "Документация" } elseif ($Lang -eq "uk") { "Документація" } else { "Documentation" })</a>
            <span class="doc-breadcrumb-separator">/</span>
            <span>$category</span>
            <span class="doc-breadcrumb-separator">/</span>
            <span class="doc-breadcrumb-current">$title</span>
        </nav>

        <div class="doc-grid">

            <!-- Sidebar -->
            <aside class="doc-sidebar" aria-label="Documentation Navigation">
                <div class="doc-sidebar-section">
                    <div class="doc-sidebar-title">Getting Started</div>
                    <ul class="doc-sidebar-list">
                        <li><a href="${p}index.html" class="doc-sidebar-link">Docs Home</a></li>
                        <li><a href="${p}getting-started/quick-tour.html" class="doc-sidebar-link">$(if ($Lang -eq 'ru') { 'Установка и краткий обзор' } elseif ($Lang -eq 'uk') { 'Установлення та короткий огляд' } else { 'Install and quick tour' })</a></li>
                        <li><a href="${p}getting-started/welcome-and-setup.html" class="doc-sidebar-link">$(if ($Lang -eq 'ru') { 'Первый запуск' } elseif ($Lang -eq 'uk') { 'Перший запуск' } else { 'First launch' })</a></li>
                        <li><a href="${p}getting-started/permissions-guide.html" class="doc-sidebar-link">$(if ($Lang -eq 'ru') { 'Разрешения' } elseif ($Lang -eq 'uk') { 'Дозволи' } else { 'Permissions' })</a></li>
                    </ul>
                </div>
                <div class="doc-sidebar-section">
                    <div class="doc-sidebar-title">Media Categories</div>
                    <ul class="doc-sidebar-list">
                        <li><a href="${p}audio/playing-and-organizing-music.html" class="doc-sidebar-link"><span class="doc-badge doc-badge-music doc-badge-sm">Music</span> Audio Player</a></li>
                        <li><a href="${p}player/video-playback-controls.html" class="doc-sidebar-link"><span class="doc-badge doc-badge-video doc-badge-sm">Video</span> Video Player</a></li>
                        <li><a href="${p}images/viewer-and-gestures.html" class="doc-sidebar-link"><span class="doc-badge doc-badge-image doc-badge-sm">Photos</span> Photo Sorter</a></li>
                    </ul>
                </div>$corpusNav
            </aside>

            <!-- Main Recipe Content -->
            <main class="doc-content" id="main-content">

                <div class="doc-meta-row">
                    <span class="doc-badge $badgeClass">$category</span>
$($availabilityHtml.Badges)
                    <span class="doc-badge doc-badge-sm">$recNum</span>
                </div>$($availabilityHtml.Note)

                <h1>$title</h1>

                <p class="doc-lead">
                    $body
                </p>
"@) | Out-Null

    if ($m['why']) {
        $whyHtml = Format-MarkdownBlock $m['why']
        $sb.AppendLine(@"

                <h2 id="why">$(if ($Lang -eq 'ru') { 'Почему вам это понравится' } elseif ($Lang -eq 'uk') { 'Чому вам це сподобається' } else { "Why You'll Love This" })</h2>
                        $whyHtml
"@) | Out-Null
    }

    # Prerequisites Card
    if ($m['ingredients'] -and $m['ingredients'].Count -gt 0) {
        $sb.AppendLine(@"

                <!-- Prerequisite Card -->
                <div class="doc-card-prereq">
                    <div class="doc-card-prereq-title">
                        <span class="doc-card-prereq-icon">$(Get-PortalGlyph 'status.ok')</span>
                        <span>$(if ($Lang -eq 'ru') { 'Перед началом: Что вам понадобится' } elseif ($Lang -eq 'uk') { 'Перед початком: Що вам знадобиться' } else { 'Before You Begin: Ingredients &amp; Prerequisites' })</span>
                    </div>
                    <ul class="doc-prereq-list">
"@) | Out-Null
        foreach ($ing in $m['ingredients']) {
            $formatted = Format-MarkdownInline $ing
            $sb.AppendLine("                        <li><span class=`"doc-prereq-bullet`">$(Get-PortalGlyph 'status.ok')</span> $formatted</li>") | Out-Null
        }
        $sb.AppendLine("                    </ul>`n                </div>") | Out-Null
    }

    # Step by step
    if ($m['steps']) {
        foreach ($st in $m['steps']) {
            $snum = $st['number']
            $sid = if ($st['id']) { $st['id'] } else { "step-$snum" }
            $stitle = $st['title']
            $stextHtml = Format-MarkdownBlock $st['text']
            $isWarning = $st['callout'] -and $st['callout']['type'] -eq 'warning'

            # SITE-EXPERIENCE rule 5: a warning stands before the step it concerns, so the reader
            # meets it before the instruction that cannot be undone.
            if ($isWarning) {
                $wco = $st['callout']
                $sb.AppendLine(@"

                <div class="doc-callout doc-callout-warning">
                    <div class="doc-callout-title">
                        $(Get-PortalGlyph 'status.warning')$($wco['title'])
                    </div>
                    <p>$(Format-MarkdownInline $wco['text'])</p>
                </div>
"@) | Out-Null
            }

            $exemptAttr = ''
            if ($st['figure_exempt']) {
                $exemptVal = [System.Web.HttpUtility]::HtmlAttributeEncode([string]$st['figure_exempt'])
                $exemptAttr = " data-figure-exempt=`"$exemptVal`""
            }

            $sb.AppendLine(@"

                <!-- Step $snum -->
                <div class="doc-step" id="$sid"$exemptAttr>
                    <div class="doc-step-header">
                        <span class="doc-step-badge">$snum</span>
                        <h2 class="doc-step-title">$stitle</h2>
                    </div>
                    <div class="doc-step-body">
                        $stextHtml
"@) | Out-Null

            if ($st['image']) {
                $img = $st['image']
                $sb.AppendLine(@"
                        <figure class="doc-figure">
                            <img src="${p}$($img['src'])" alt="$($img['alt'])" class="doc-screenshot" loading="lazy" />
                            <figcaption>$($img['caption'])</figcaption>
                        </figure>
"@) | Out-Null
            }

            $bmShot = if ($st['image_bookmark']) { $script:CapturedShots[[string]$st['image_bookmark']['shot_id']] } else { $null }
            if ($bmShot) {
                # S3541: a bookmark whose frame is on disk publishes as a figure; the placeholder stays
                # only for a shot not captured yet, so a capture needs no recipe edit.
                $bm = $st['image_bookmark']
                $sb.AppendLine(@"
                        <figure class="doc-figure" data-shot-id="$($bm['shot_id'])">
                            <img src="${p}$bmShot" alt="$($bm['alt'])" class="doc-screenshot" loading="lazy" />
                            <figcaption>$($bm['caption'])</figcaption>
                        </figure>
"@) | Out-Null
            } elseif ($st['image_bookmark']) {
                $bm = $st['image_bookmark']
                # An uncaptured screenshot stays a hidden, empty marker: readers never see a
                # placeholder, while assert-docs-screenshots.ps1 still reads its data-* attributes.
                $sb.AppendLine(@"
                        <div class="doc-img-bookmark" hidden
                             data-shot-id="$($bm['shot_id'])"
                             data-device-profile="$($bm['device_profile'])"
                             data-screen-state="$($bm['screen_state'])"
                             data-alt="$($bm['alt'])"
                             data-caption="$($bm['caption'])"
                             data-title="$($bm['title'])"
                             data-desc="$($bm['desc'])"></div>
"@) | Out-Null
            }

            if ($st['callout'] -and -not $isWarning) {
                $co = $st['callout']
                $sb.AppendLine(@"
                        <div class="doc-callout doc-callout-tip">
                            <div class="doc-callout-title">
                                $($co['title'])
                            </div>
                            <p>$(Format-MarkdownInline $co['text'])</p>
                        </div>
"@) | Out-Null
            }

            $sb.AppendLine("                    </div>`n                </div>") | Out-Null
        }
    }

    if ($m['outcome']) {
        $outcomeHtml = Format-MarkdownBlock $m['outcome']
        $sb.AppendLine(@"

                <h2 id="outcome">$(if ($Lang -eq 'ru') { 'Что вы получите' } elseif ($Lang -eq 'uk') { 'Що ви отримаєте' } else { 'What You Get' })</h2>
                <div class="doc-callout doc-callout-note">
                        $outcomeHtml
                </div>
"@) | Out-Null
    }

    if ($m['tips'] -and $m['tips'].Count -gt 0) {
        $tipItems = ($m['tips'] | ForEach-Object { "<li>" + (Format-MarkdownInline $_) + "</li>" }) -join "`n                        "
        $sb.AppendLine(@"

                <h2 id="tips">$(if ($Lang -eq 'ru') { 'Советы и решение проблем' } elseif ($Lang -eq 'uk') { 'Поради та усунення несправностей' } else { 'Tips and Troubleshooting' })</h2>
                <div class="doc-callout doc-callout-tip">
                    <ul>
                        $tipItems
                    </ul>
                </div>
"@) | Out-Null
    }

    # External Snippets
    if ($m['snippets'] -and $m['snippets'].Count -gt 0) {
        $sb.AppendLine(@"

                <!-- External Configuration & Listing Snippets -->
                <div class="doc-snippet-section">
                    <h3>External Configuration &amp; Code Snippets</h3>
"@) | Out-Null
        foreach ($snp in $m['snippets']) {
            $snipPath = Join-Path $repoRoot $snp['path']
            $snipContent = if (Test-FmsFileDoPath $snipPath) { [System.Web.HttpUtility]::HtmlEncode((Get-FmsFileDoContent $snipPath -Raw)) } else { "<!-- Snippet missing at $($snp['path']) -->" }
            $sb.AppendLine(@"
                    <div class="doc-snippet-card">
                        <div class="doc-snippet-header">$(Get-PortalGlyph 'content.document') $($snp['title']) (<code>$($snp['path'])</code>):</div>
                        <pre><code class="language-$($snp['language'])">$snipContent</code></pre>
                    </div>
"@) | Out-Null
        }
        $sb.AppendLine("                </div>") | Out-Null
    }

    # Next Recipes
    if ($m['next_recipes'] -and $m['next_recipes'].Count -gt 0) {
        $sb.AppendLine(@"

                <!-- What to Try Next Section -->
                <div class="doc-next-section">
                    <div class="doc-next-title">$(if ($Lang -eq 'ru') { 'Что попробовать дальше: Связанные рецепты' } elseif ($Lang -eq 'uk') { 'Що спробувати далі: Пов''язані рецепти' } else { 'What to Try Next: Related Recipes' })</div>
                    <div class="doc-next-grid">
"@) | Out-Null
        foreach ($nr in $m['next_recipes']) {
            $nurl = if ($nr['url']) { $nr['url'] } else { "#" }
            $ntarget = if ($nr['target']) { "data-target=`"$($nr['target'])`"" } else { "" }
            $nclass = if ($nr['target']) { "doc-next-card doc-link-bookmark" } else { "doc-next-card" }
            $nbadge = if ($nr['badge']) { $nr['badge'] } else { "Docs" }
            $nbadgeType = if ($nr['badge_type']) { "doc-badge-" + $nr['badge_type'] } else { "doc-badge-docs" }
            if ($nurl.StartsWith('page:')) {
                $nextPageId = $nurl.Substring(5)
                if (-not $script:ManifestPages.ContainsKey($nextPageId)) {
                    throw "Next recipe links to unknown page_id '$nextPageId' in $outRel"
                }
                if ($script:PageTargets.ContainsKey($nextPageId)) {
                    $nurl = Get-RelativeHref $outRel $script:PageTargets[$nextPageId]
                } else {
                    $nr['bookmark_id'] = $nextPageId
                }
            }

            if ($nr['bookmark_id']) {
                # A next page without a target yet stays a hidden marker that
                # assert-docs-crosslinks.ps1 still resolves; no card is shown for it.
                $sb.AppendLine(@"
                        <div class="doc-bookmark" hidden data-page-id="$($nr['bookmark_id'])" data-title="$($nr['title'])"></div>
"@) | Out-Null
            } else {
                $sb.AppendLine(@"
                        <a href="$nurl" class="$nclass" $ntarget>
                            <span class="doc-badge doc-badge-sm $nbadgeType">$nbadge</span>
                            <h3>$($nr['title'])</h3>
                            <p>$($nr['description'])</p>
                        </a>
"@) | Out-Null
            }
        }
        $sb.AppendLine("                    </div>`n                </div>") | Out-Null
    }

    # Table of Contents
    $sb.AppendLine(@"

            </main>

            <!-- Table of Contents -->
            <aside class="doc-toc-wrapper" aria-label="Page Table of Contents">
                <nav class="doc-toc">
                    <div class="doc-toc-title">$(if ($Lang -eq 'ru') { 'На этой странице' } elseif ($Lang -eq 'uk') { 'На цій сторінці' } else { 'On this page' })</div>
                    <ul class="doc-toc-list">
"@) | Out-Null
    if ($m['why']) {
        $sb.AppendLine("                        <li><a href=`"#why`" class=`"doc-toc-link`">$(if ($Lang -eq 'ru') { 'Почему вам это понравится' } elseif ($Lang -eq 'uk') { 'Чому вам це сподобається' } else { "Why You'll Love This" })</a></li>") | Out-Null
    }
    if ($m['steps']) {
        foreach ($st in $m['steps']) {
            $snum = $st['number']
            $sid = if ($st['id']) { $st['id'] } else { "step-$snum" }
            $stitle = $st['title']
            $sb.AppendLine("                        <li><a href=`"#$sid`" class=`"doc-toc-link`">$snum. $stitle</a></li>") | Out-Null
        }
    }
    if ($m['outcome']) {
        $sb.AppendLine("                        <li><a href=`"#outcome`" class=`"doc-toc-link`">$(if ($Lang -eq 'ru') { 'Что вы получите' } elseif ($Lang -eq 'uk') { 'Що ви отримаєте' } else { 'What You Get' })</a></li>") | Out-Null
    }
    if ($m['tips'] -and $m['tips'].Count -gt 0) {
        $sb.AppendLine("                        <li><a href=`"#tips`" class=`"doc-toc-link`">$(if ($Lang -eq 'ru') { 'Советы и решение проблем' } elseif ($Lang -eq 'uk') { 'Поради та усунення несправностей' } else { 'Tips and Troubleshooting' })</a></li>") | Out-Null
    }
    $sb.AppendLine(@"
                    </ul>
                </nav>
            </aside>

        </div><!-- /.doc-grid -->

    </div><!-- /.doc-container -->

    <footer class="doc-footer">
        <div class="doc-footer-inner">
            <div>$(if ($Lang -eq 'ru') { 'Fast Media Sorter &amp; Organizer &copy; 2026 SerZhyAle. Бесплатный органайзер с открытым исходным кодом.' } elseif ($Lang -eq 'uk') { 'Fast Media Sorter &amp; Organizer &copy; 2026 SerZhyAle. Безкоштовний органайзер із відкритим вихідним кодом.' } else { 'Fast Media Sorter &amp; Organizer &copy; 2026 SerZhyAle. Free and open-source Android organizer.' })</div>
            <div class="doc-footer-links">
                <a href="$(Resolve-DocsAddress $outRel ($p + '../docs/' + $(if ($Lang -eq 'ru') { 'PRIVACY_POLICY-ru' } elseif ($Lang -eq 'uk') { 'PRIVACY_POLICY-uk' } else { 'PRIVACY_POLICY' }) + '.html'))">$(if ($Lang -eq 'ru') { 'Политика конфиденциальности' } elseif ($Lang -eq 'uk') { 'Політика конфіденційності' } else { 'Privacy Policy' })</a>
                <a href="$(Resolve-DocsAddress $outRel ($p + '../docs/' + $(if ($Lang -eq 'ru') { 'TERMS_OF_SERVICE-ru' } elseif ($Lang -eq 'uk') { 'TERMS_OF_SERVICE-uk' } else { 'TERMS_OF_SERVICE' }) + '.html'))">$(if ($Lang -eq 'ru') { 'Условия использования' } elseif ($Lang -eq 'uk') { 'Умови використання' } else { 'Terms of Service' })</a>
                <a href="${p}design-system/index.html">Component System</a>
                <a href="https://github.com/SerZhyAle/FastMediaSorter_mob_v2" target="_blank" rel="noopener">GitHub</a>
            </div>
        </div>
    </footer>

    <!-- Interactive scripts: Theme switcher & 13-Language selector -->
    <script>
        (function () {
            var btn = document.getElementById('themeBtn');
            if (btn) {
                var syncBtn = function (theme) {
                    var label = theme === 'light' ? '$(if ($Lang -eq "ru") { "Переключить на тёмную тему" } elseif ($Lang -eq "uk") { "Перемкнути на темну тему" } else { "Switch to dark theme" })' : '$(if ($Lang -eq "ru") { "Переключить на светлую тему" } elseif ($Lang -eq "uk") { "Перемкнути на світлу тему" } else { "Switch to light theme" })';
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

            var urlParams = new URLSearchParams(window.location.search);
            var activeLang = urlParams.get('lang') || localStorage.getItem('sza-docs-lang') || 'en';
            
            var items = document.querySelectorAll('.doc-lang-item');
            items.forEach(function (item) {
                var lang = item.getAttribute('data-lang');
                if (lang === activeLang) {
                    item.classList.add('active');
                    if (langBtn) {
                        var name = item.querySelector('span').textContent;
                        langBtn.textContent = 'Language: ' + name;
                    }
                } else {
                    item.classList.remove('active');
                }
                item.addEventListener('click', function (e) {
                    try { localStorage.setItem('sza-docs-lang', lang); } catch (err) { }
                });
            });

            var menuBtn = document.getElementById('mobileMenuBtn');
            var sidebar = document.querySelector('.doc-sidebar');
            var backdrop = document.getElementById('docSidebarBackdrop');
            if (menuBtn && sidebar) {
                menuBtn.addEventListener('click', function (e) {
                    e.stopPropagation();
                    sidebar.classList.toggle('active');
                    if (backdrop) backdrop.classList.toggle('active');
                });
                if (backdrop) {
                    backdrop.addEventListener('click', function () {
                        sidebar.classList.remove('active');
                        backdrop.classList.remove('active');
                    });
                }
            }
        }());
    </script>

    <div class="doc-sidebar-backdrop" id="docSidebarBackdrop"></div>

    <!-- WAVE-PARTICLES backdrop: the contract's reference implementation, served byte-identical -->
    <canvas id="docCanvas" data-wave-particles data-palette="GREEN" data-wave-theme="html" data-wave-wash="--doc-bg" data-intensity="0.35"></canvas>
    <script src="${p}assets/wave-particles.js"></script>

    <!-- In-browser Search Modal Engine -->
    <script src="${p}assets/search.js"></script>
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
"@) | Out-Null

    return $sb.ToString()
}

Write-Host "=== Documentation HTML Pages Generator ===" -ForegroundColor Cyan
Write-Host "Found $($recipeFiles.Count) external Markdown recipes in $ContentDir"

$compiledCount = 0
$mismatches = 0

. (Join-Path $PSScriptRoot 'lib/site-base.ps1')
$script:SiteBase = Get-SiteBaseUrl
# The landings' 1200x630 social card (S1268, finding F21): the 180x180 touch icon it replaces is no
# share card, and a step screenshot is a portrait phone frame a card crops to nothing.
$script:DefaultOgImage = "$script:SiteBase/assets/og/og-image.png"

$script:ManifestPages = @{}
$pageManifestPath = Join-Path $repoRoot 'docs/docs-pages-manifest.jsonl'
if (Test-FmsFileDoPath $pageManifestPath) {
    Get-FmsFileDoContent $pageManifestPath -Encoding utf8 | Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | ForEach-Object {
        $pageRecord = ConvertFrom-Json $_
        $script:ManifestPages[$pageRecord.page_id] = $pageRecord
    }
}
$script:TermIds = [System.Collections.Generic.HashSet[string]]::new()
$termbasePath = Join-Path $repoRoot 'docs/termbase.jsonl'
if (Test-FmsFileDoPath $termbasePath) {
    Get-FmsFileDoContent $termbasePath -Encoding utf8 | Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | ForEach-Object {
        $null = $script:TermIds.Add((ConvertFrom-Json $_).id)
    }
}

# shot_id -> image path relative to documentation/, only for frames that exist on disk.
$script:CapturedShots = @{}
$shotManifestPath = Join-Path $repoRoot 'docs/docs-screenshots-manifest.jsonl'
if (Test-FmsFileDoPath $shotManifestPath) {
    Get-FmsFileDoContent $shotManifestPath -Encoding utf8 | Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | ForEach-Object {
        $shotRecord = ConvertFrom-Json $_
        if ($shotRecord.expected_path -like 'documentation/*' -and (Test-FmsFileDoPath (Join-Path $repoRoot $shotRecord.expected_path))) {
            $script:CapturedShots[$shotRecord.shot_id] = $shotRecord.expected_path.Substring('documentation/'.Length)
        }
    }
}

# S3539: a docs page's published address lives only in its `permalink:` front matter and can differ
# from the source file name (docs/howto/index.md serves as /docs/howto/).
# Map both the published address and the source-name alias to the published one - the same
# first-12-lines read the canon sitemap generator uses (S2972).
$script:DocsAddressMap = @{}
foreach ($doc in (Get-FmsFileDoChildItem (Join-Path $repoRoot 'docs') -Filter *.md -File)) {
    $head = (Get-FmsFileDoContent $doc.FullName -TotalCount 12) -join "`n"
    if ($head -notmatch '(?m)^permalink:\s*(\S+)') { continue }
    $published = $Matches[1].Trim().TrimStart('/').TrimEnd('/')
    $script:DocsAddressMap[$published] = $published
    $sourceAlias = 'docs/' + [System.IO.Path]::ChangeExtension($doc.Name, '.html')
    if (-not $script:DocsAddressMap.ContainsKey($sourceAlias)) {
        $script:DocsAddressMap[$sourceAlias] = $published
    }
}

# First pass: every recipe's output path must be known before any page renders, because a page
# links its siblings by page_id and draws the corpus sidebar from all of them.
$parsedRecipes = [System.Collections.Generic.List[object]]::new()
$script:PageTargets = @{}
$script:CorpusPages = [System.Collections.Generic.List[object]]::new()
foreach ($rf in $recipeFiles) {
    $raw = Get-FmsFileDoContent $rf.FullName -Raw -Encoding utf8
    # The source's last-edited stamp is the page's stamp: it leaves the body so it is not rendered as
    # content, and is re-emitted below as the page's own small header line. Deriving it from the source
    # keeps -Check deterministic - a regeneration never invents a newer date than the last real edit.
    $sourceStamp = Get-DocStampValue -Text $raw
    $raw = Remove-DocStamp -Text $raw
    $parsed = Parse-Frontmatter $raw
    $canonical = [string]$parsed.Meta['canonical_url']
    $outRel = if ($canonical -match '^documentation/(.+\.html)$') {
        $Matches[1]
    } else {
        [System.IO.Path]::ChangeExtension($rf.Name, '.html')
    }
    $parsedRecipes.Add([PSCustomObject]@{ Parsed = $parsed; OutRel = $outRel; StampDate = $sourceStamp })
    $pageId = [string]$parsed.Meta['page_id']
    if ($pageId) { $script:PageTargets[$pageId] = $outRel }
    if ($outRel.Contains('/')) {
        $script:CorpusPages.Add([PSCustomObject]@{
                OutRel   = $outRel
                Title    = $parsed.Meta['nav_title'] ?? $parsed.Meta['title']
                Category = $parsed.Meta['category']
                Order    = $parsed.Meta['recipe_number']
            })
    }
}

# S3539 / S3545: EN, RU, and UK recipes share page_id, so language counterparts come from parsing
# all known content dirs.
$script:LangAlternates = @{}
$knownContentDirs = @{
    'en' = 'docs/content/recipes'
    'ru' = 'docs/content/recipes-ru'
    'uk' = 'docs/content/recipes-uk'
}
foreach ($lCode in $knownContentDirs.Keys) {
    $dirRel = $knownContentDirs[$lCode]
    if ($ContentDir -eq $dirRel) {
        foreach ($pr in $parsedRecipes) {
            $pageId = [string]$pr.Parsed.Meta['page_id']
            if (-not $pageId) { continue }
            if (-not $script:LangAlternates.ContainsKey($pageId)) { $script:LangAlternates[$pageId] = @{} }
            $script:LangAlternates[$pageId][$lCode] = $pr.OutRel
        }
    } else {
        $otherRoot = Join-Path $repoRoot $dirRel
        if (Test-FmsFileDoPath $otherRoot) {
            foreach ($md in (Get-FmsFileDoChildItem $otherRoot -Filter *.md -File)) {
                $parsed = Parse-Frontmatter (Get-FmsFileDoContent $md.FullName -Raw -Encoding utf8)
                $pageId = [string]$parsed.Meta['page_id']
                $canonical = [string]$parsed.Meta['canonical_url']
                if (-not $pageId -or $canonical -notmatch '^documentation/(.+\.html)$') { continue }
                if (-not $script:LangAlternates.ContainsKey($pageId)) { $script:LangAlternates[$pageId] = @{} }
                $script:LangAlternates[$pageId][$lCode] = $Matches[1]
            }
        }
    }
}

# -StampOnly: refresh each existing page's last-edited line from its source and touch nothing else,
# so a source edit can reach the published page without a full render picking up unrelated drift.
if ($StampOnly) {
    $stampedPages = 0
    foreach ($pr in $parsedRecipes) {
        $target = Join-Path $outputRoot $pr.OutRel
        if (-not $pr.StampDate -or -not (Test-FmsFileDoPath $target)) { continue }
        $onDisk = Get-FmsFileDoContent $target -Raw -Encoding utf8
        $withStamp = Add-DocStamp -Text $onDisk -Kind html -Date $pr.StampDate
        if ($null -eq $withStamp -or $withStamp -ceq $onDisk) { continue }
        (Write-FmsFileDoText ($target) ($withStamp) ([System.Text.UTF8Encoding]::new($false)))
        $stampedPages++
    }
    Write-Host "generate-docs-pages -StampOnly: $stampedPages page(s) restamped ($ContentDir)" -ForegroundColor Green
    exit 0
}

foreach ($pr in $parsedRecipes) {
    $html = Render-RecipeHtml $pr.Parsed $pr.OutRel
    $html = ConvertTo-DocumentationShell -Html $html -RelativePath $pr.OutRel -DocumentationRoot $outputRoot
    if ($pr.StampDate) {
        $stampedHtml = Add-DocStamp -Text $html -Kind html -Date $pr.StampDate
        if ($null -ne $stampedHtml) { $html = $stampedHtml }
    }
    # S2972: a page with front matter goes through Liquid on the Pages build, where a stray
    # template marker either aborts the whole site build or silently eats page text.
    if ($pr.OutRel.Contains('/') -and $html -match '\{\{|\{%') {
        Write-Error "generate-docs-pages: $($pr.OutRel) contains a Liquid marker ({{ or {%) - Jekyll would evaluate it; reword the recipe source."
        exit 1
    }

    $outFileName = $pr.OutRel
    $outFilePath = Join-Path $outputRoot $outFileName
    $outFileDir = Split-Path $outFilePath -Parent
    if (-not $Check -and -not (Test-FmsFileDoPath $outFileDir)) {
        $null = New-FmsFileDoItem -ItemType Directory -Force $outFileDir
    }

    if ($Check) {
        if (-not (Test-FmsFileDoPath $outFilePath)) {
            Write-Host "  [MISSING] $outFileName does not exist on disk" -ForegroundColor Red
            $mismatches++
        } else {
            $existing = Get-FmsFileDoContent $outFilePath -Raw -Encoding utf8
            # S4105: documentation/*.html has no .gitattributes eol rule, so core.autocrlf decides
            # the on-disk line endings; judge content only, or every checkout flavour reads OUTDATED.
            if (($existing -replace "`r`n", "`n") -cne ($html -replace "`r`n", "`n")) {
                Write-Host "  [OUTDATED] $outFileName differs from compiled Markdown source" -ForegroundColor Yellow
                $mismatches++
            } else {
                Write-Host "  [CURRENT]  $outFileName matches Markdown source" -ForegroundColor Green
            }
        }
    } else {
        # No BOM: Jekyll detects front matter only when the file starts with `---`.
        (Write-FmsFileDoText ($outFilePath) ($html) ([System.Text.UTF8Encoding]::new($false)))
        Write-Host "  [COMPILED] -> $outFileName" -ForegroundColor Green
        $compiledCount++
    }
}

if ($Check) {
    if ($mismatches -gt 0) {
        Write-Error "generate-docs-pages: $mismatches file(s) are outdated or missing. Re-run without -Check."
        exit 1
    }
    Write-Host "`nAll documentation HTML pages are up to date with external Markdown sources." -ForegroundColor Green
} else {
    Write-Host "`nSuccessfully compiled $compiledCount documentation pages from external Markdown." -ForegroundColor Green
}
exit 0
