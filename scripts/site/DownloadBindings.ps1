<#
.SYNOPSIS
    Bind verified APK URLs, versions, release dates and checksum links after translation while keeping translation keys version-independent.
.DESCRIPTION
    Dot-sourced landing generator helper; it returns HTML and does not exit.
#>
function Set-EditionDownloads {
    param([string]$Html, [hashtable]$Editions, [switch]$Normalize)
    $flavorLabels = @{
        standard = 'Standard'
        vr       = 'VR'
        lite     = 'Lite'
        photos   = 'Photos'
        legacy   = 'Legacy'
        wear     = 'Wear OS'
        noLegal  = 'noLegal'
    }
    $Html = [regex]::Replace($Html, '(?s)<article\b[^>]*data-download-edition="(?<edition>[^"]+)"[^>]*>.*?</article>', {
        param($card)
        $body = $card.Value
        $editionKey = $card.Groups['edition'].Value
        $entry = if ($Normalize -or -not $Editions -or -not $Editions.ContainsKey($editionKey)) { $null } else { $Editions[$editionKey] }
        $body = [regex]::Replace($body, '<a\b(?=[^>]*\bdata-edition-apk\b)[^>]*>', {
            param($link)
            $tag = $link.Value -replace '\s+href="[^"]*"', '' -replace '\s+hidden(?=\s|>)', ''
            if ($entry) {
                if ($entry.url -notmatch '^https://github\.com/SerZhyAle/FastMediaSorter_mob_v2/releases/download/') { throw 'Invalid edition APK URL' }
                return $tag.Substring(0, $tag.Length - 1) + ' href="' + [Net.WebUtility]::HtmlEncode($entry.url) + '">'
            }
            return $tag.Substring(0, $tag.Length - 1) + ' hidden>'
        })
        $body = [regex]::Replace($body, '(?s)(<p\b[^>]*class="edition-build"[^>]*>).*?</p>', {
            param($status)
            $open = $status.Groups[1].Value
            $kind = if ($entry) { 'ready' } else { 'missing' }
            $label = [regex]::Match($open, "data-$kind-label=`"([^`"]*)`"").Groups[1].Value
            $text = $label
            if ($entry) {
                $text += ' ' + [Net.WebUtility]::HtmlEncode($entry.version)
                if ($entry['date']) {
                    $encDate = [Net.WebUtility]::HtmlEncode($entry.date)
                    $text += ' · <time data-edition-date datetime="' + $encDate + '">' + $encDate + '</time>'
                }
                if ($entry.prerelease) { $text += ' (' + [regex]::Match($open, 'data-preview-label="([^"]*)"').Groups[1].Value + ')' }
                if ($entry['checksumUrl']) {
                    if ($entry.checksumUrl -notmatch '^https://github\.com/SerZhyAle/FastMediaSorter_mob_v2/releases/(download|tag)/') { throw 'Invalid edition checksum URL' }
                    $titleAttr = if ($entry['sha256']) { ' title="SHA-256: ' + [Net.WebUtility]::HtmlEncode($entry.sha256) + '"' } else { '' }
                    $text += ' · <a class="edition-checksum" data-edition-checksum href="' + [Net.WebUtility]::HtmlEncode($entry.checksumUrl) + '"' + $titleAttr + ' target="_blank" rel="noopener">SHA-256</a>'
                }
            }
            return $open + $text + '</p>'
        })
        return $body
    })
    $Html = [regex]::Replace($Html, '(?s)(?<open><div\b[^>]*\bid="apkDownloads"[^>]*\bdata-flavors="(?<flavors>[^"]+)"[^>]*>)(?<inner>.*?)(?<fallback>[ \t]*<a\b[^>]*\bclass="apk-fallback"[^>]*>.*?</a>\s*</div>)', {
        param($box)
        $open = $box.Groups['open'].Value
        $fallback = $box.Groups['fallback'].Value
        if ($Normalize -or -not $Editions) {
            return $open + "`n" + $fallback
        }
        $indentMatch = [regex]::Match($fallback, '^[ \t]*')
        $indent = if ($indentMatch.Success) { $indentMatch.Value } else { '            ' }
        $buttons = [System.Collections.Generic.List[string]]::new()
        foreach ($flavor in ($box.Groups['flavors'].Value -split ',' | Where-Object { $_ })) {
            if (-not $Editions.ContainsKey($flavor) -or $null -eq $Editions[$flavor]) { continue }
            $entry = $Editions[$flavor]
            if ($entry.prerelease) { continue }
            if ($entry.url -notmatch '^https://github\.com/SerZhyAle/FastMediaSorter_mob_v2/releases/download/') { throw 'Invalid edition APK URL' }
            $cls = if ($flavor -eq 'noLegal') { 'apk-btn apk-btn-nolegal' } else { 'apk-btn' }
            $label = if ($flavorLabels.ContainsKey($flavor)) { $flavorLabels[$flavor] } else { $flavor }
            $dateAttr = if ($entry['date']) { ' data-release-date="' + [Net.WebUtility]::HtmlEncode($entry.date) + '"' } else { '' }
            $checksumAttr = if ($entry['checksumUrl']) { ' data-checksum-url="' + [Net.WebUtility]::HtmlEncode($entry.checksumUrl) + '"' } else { '' }
            $titleParts = @()
            if ($entry['date']) { $titleParts += $entry.date }
            if ($entry['sha256']) { $titleParts += "SHA-256: $($entry.sha256)" }
            $titleAttr = if ($titleParts.Count) { ' title="' + [Net.WebUtility]::HtmlEncode(($titleParts -join ' · ')) + '"' } else { '' }
            $buttons.Add("$indent<a class=`"$cls`" href=`"$([Net.WebUtility]::HtmlEncode($entry.url))`"$dateAttr$checksumAttr$titleAttr rel=`"noopener`"><span class=`"apk-flavor`">$([Net.WebUtility]::HtmlEncode($label))</span> <span class=`"apk-ver`">$([Net.WebUtility]::HtmlEncode($entry.version))</span></a>")
        }
        if ($buttons.Count -eq 0) {
            return $open + "`n" + $fallback
        }
        return $open + "`n" + ($buttons -join "`n") + "`n" + $fallback
    })
    return $Html
}
