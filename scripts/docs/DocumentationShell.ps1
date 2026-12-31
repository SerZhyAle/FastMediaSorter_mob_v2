<#
.SYNOPSIS
    Build locale navigation and shared shell metadata for documentation pages.
.DESCRIPTION
    Dot-sourced library used by the owning documentation generators; it returns HTML and never exits.
    The picker uses PAGE-STYLE 4.2 keys in RU / EN / UA order and keeps ISO locale codes in URLs and metadata.
#>
$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path }

. (Join-Path $PSScriptRoot 'lib/portal-glyphs.ps1')
# Shared generated shell: locale links must match the published page, not a query parameter.
function ConvertTo-DocumentationShell {
    param([string]$Html, [string]$RelativePath, [string]$DocumentationRoot)
    $locale = if ($RelativePath -match '-ru\.html$') { 'ru' } elseif ($RelativePath -match '-uk\.html$') { 'uk' } else { 'en' }
    $stem = $RelativePath -replace '-(ru|uk)\.html$', '.html'
    $pageFile = Join-Path $DocumentationRoot $RelativePath
    $baseUri = [Uri]::new([IO.Path]::GetFullPath($pageFile))
    $labels = @{ en = 'English'; ru = 'Русский'; uk = 'Українська' }
    $alternates = [ordered]@{}
    $menu = [Text.StringBuilder]::new()
    foreach ($code in 'ru', 'en', 'uk') {
        $target = if ($code -eq 'en') { $stem } else { $stem -replace '\.html$', "-$code.html" }
        if ($target -eq $RelativePath -or (Test-FmsFileDoPath -LiteralPath (Join-Path $DocumentationRoot $target))) {
            $alternates[$code] = $target
            $targetUri = [Uri]::new([IO.Path]::GetFullPath((Join-Path $DocumentationRoot $target)))
            $href = $baseUri.MakeRelativeUri($targetUri).ToString()
            $active = if ($code -eq $locale) { ' active' } else { '' }
            $current = if ($code -eq $locale) { ' aria-current="page"' } else { '' }
            $key = if ($code -eq 'uk') { 'ua' } else { $code }
            $label = $key.ToUpperInvariant()
            $null = $menu.AppendLine("                        <a href=`"$href`" class=`"doc-lang-item$active`" data-lang=`"$key`"$current><span>$($labels[$code])</span><span class=`"lang-code`">$label</span></a>")
        }
    }
    $menuHtml = $menu.ToString().TrimEnd()
    $Html = [regex]::Replace($Html, '(?s)(<div class="doc-lang-menu" id="langMenu")[^>]*>.*?</div>', {
        param($match)
        return $match.Groups[1].Value + '>' + "`n$menuHtml`n                    </div>"
    })
    $Html = [regex]::Replace($Html, '(?s)(<button class="doc-lang-btn" id="langBtn"[^>]*>).*?</button>', {
        param($match)
        $label = if ($locale -eq 'uk') { 'UA' } else { $locale.ToUpperInvariant() }
        return $match.Groups[1].Value + $label + '</button>'
    })
    # PAGE-STYLE 4.3 (3.14): icon-only theme toggle with localized aria-label and title, no visible label.
    $themeAction = @{
        en = 'Switch to light theme'
        ru = 'Переключить на светлую тему'
        uk = 'Перемкнути на світлу тему'
    }
    $themeGlyph = Get-PortalGlyph -Meaning 'app.theme'
    $Html = [regex]::Replace($Html, '(?s)<button\b[^>]*\bclass="doc-theme-btn"[^>]*\bid="themeBtn"[^>]*>.*?</button>', {
        param($match)
        $label = $themeAction[$locale]
        return "<button type=`"button`" class=`"doc-theme-btn`" id=`"themeBtn`" aria-label=`"$label`" title=`"$label`">$themeGlyph</button>"
    })
    # Footer scope (PAGE-CONTENT 1.5, SITE-FAMILY-MAP 1.5, SITE-STRUCTURE 0.3, S4366): a portal page
    # footer carries the Support page, the one contact and the hub. Rewritten on every pass, so a
    # generator keeps no copy of its own and a re-run never doubles the links.
    $Html = [regex]::Replace($Html, '\r?\n[ \t]*<a [^>]*data-footer-contact[^>]*>[^<]*</a>', '')
    $eol = if ($Html.Contains("`r`n")) { "`r`n" } else { "`n" }
    $supportLabels = @{ en = 'Support'; ru = 'Поддержка'; uk = 'Підтримка' }
    $supportFile = if ($locale -eq 'en') { 'SUPPORT.html' } else { "SUPPORT-$locale.html" }
    $depth = ([regex]::Matches($RelativePath.Replace('\', '/'), '/')).Count
    $supportHref = ('../' * ($depth + 1)) + 'docs/' + $supportFile
    $issueLabels = @{ en = 'Issues'; ru = 'Сообщить о проблеме'; uk = 'Повідомити про проблему' }
    $Html = [regex]::Replace($Html, '(?s)(<div class="doc-footer-links">.*?)(\r?\n)([ \t]*)</div>', {
        param($match)
        $indent = $match.Groups[3].Value + '    '
        $links = @(
            "<a href=`"$supportHref`" data-footer-contact>$($supportLabels[$locale])</a>",
            "<a href=`"https://github.com/SerZhyAle/FastMediaSorter_mob_v2/issues`" data-footer-contact>$($issueLabels[$locale])</a>",
            '<a href="mailto:sza@ukr.net" data-footer-contact>sza@ukr.net</a>',
            '<a href="https://sza.od.ua" data-footer-contact>sza.od.ua</a>'
        )
        $block = ($links | ForEach-Object { $eol + $indent + $_ }) -join ''
        return $match.Groups[1].Value + $block + $match.Groups[2].Value + $match.Groups[3].Value + '</div>'
    }, 1)
    # Localized navigation stays on its matching translated page, including sidebar and footer links.
    $Html = [regex]::Replace($Html, '<a\b[^>]*href="([^"?#]+\.html)([?#][^"]*)?"[^>]*>', {
        param($match)
        if ($match.Value -match '\bdata-lang=') { return $match.Value }
        $href = $match.Groups[1].Value
        if ($href -match '^(?:[a-z]+:|/|\{)' -or $locale -eq 'en') { return $match.Value }
        $plain = $href -replace '-(ru|uk)\.html$', '.html'
        $translated = $plain -replace '\.html$', "-$locale.html"
        $resolved = [Uri]::new($baseUri, $translated)
        if ($resolved.IsFile -and (Test-FmsFileDoPath -LiteralPath $resolved.LocalPath)) {
            $oldAttribute = 'href="' + $href + $match.Groups[2].Value + '"'
            $newAttribute = 'href="' + $translated + $match.Groups[2].Value + '"'
            return $match.Value.Replace($oldAttribute, $newAttribute)
        }
        return $match.Value
    })
    # SITE-EXPERIENCE rule 15: every page opens with one skip link past the chrome, in the page's
    # language. It follows the date stamp when one is there, so generated and hand-kept pages agree.
    $skipLabels = @{ en = 'Skip to content'; ru = 'Перейти к содержимому'; uk = 'Перейти до вмісту' }
    $skipLink = '<a class="doc-skip-link" href="#main-content">' + $skipLabels[$locale] + '</a>'
    $Html = [regex]::Replace($Html, '\r?\n[ \t]*<a class="doc-skip-link"[^>]*>[^<]*</a>', '')
    $bodyOpen = [regex]::new('(?i)<body(?:\s[^>]*)?>(?:\r?\n[ \t]*<div class="doc-stamp"[^>]*>[^<]*</div>)?')
    $Html = $bodyOpen.Replace($Html, { param($match) $match.Value + "`n    " + $skipLink }, 1)
    # Emit reciprocal language metadata from real counterparts, even for manually maintained hubs.
    $canonical = [regex]::Match($Html, '<link rel="canonical" href="([^"]+)"')
    if ($canonical.Success) {
        $site = $canonical.Groups[1].Value -replace '/documentation/.*$', ''
        $Html = [regex]::Replace($Html, '\s*<link rel="alternate" hreflang="[^"]+" href="[^"]+">', '')
        # A folder index is published at its folder address, which is also its canonical; naming the file
        # left the canonical out of its own language cluster (S1268, finding F14).
        $address = { param($rel) $rel -replace '(^|/)index\.html$', '$1' }
        $head = [Text.StringBuilder]::new()
        foreach ($code in 'en', 'ru', 'uk') {
            if (-not $alternates.Contains($code)) { continue }
            $null = $head.AppendLine("    <link rel=`"alternate`" hreflang=`"$code`" href=`"$site/documentation/$(& $address $alternates[$code])`">")
        }
        $default = if ($alternates.Contains('en')) { $alternates['en'] } else { $RelativePath }
        $null = $head.Append("    <link rel=`"alternate`" hreflang=`"x-default`" href=`"$site/documentation/$(& $address $default)`">")
        $alternateHtml = $head.ToString()
        $Html = [regex]::Replace($Html, '<link rel="canonical" href="[^"]+">', {
            param($match)
            return $match.Value + "`n" + $alternateHtml
        })
    }
    return $Html
}
