#requires -Version 7.0
<#
.SYNOPSIS
    Holds the page head of every published product page to DOCUMENTATION_CONCEPT section 3 (S1268 step B8,
    acceptance criterion 2).

.DESCRIPTION
    Three page sets, each judged from what the repository holds, without a Jekyll build:

      landing  the 13 language landings `index*.html` at the root (the sideload `nolegal*.html` pages are
               noindex and not judged)
      portal   every `documentation/**/*.html` the portal generator writes
      docs     the `docs/*.md` pages Jekyll renders through `_layouts/doc.html`: the layout once for the
               head it writes, then each page's front matter for the two values the layout cannot invent

    Checks on a rendered page (landing, portal):

      title        one non-empty <title> without emoji
      description  a non-empty meta description
      canonical    one absolute self canonical: the page's own URL, or its folder URL for an index.html
      hreflang     where alternates exist: x-default present, the canonical URL itself in the set, every
                   other target on disk names this page's canonical back (reciprocal)
      og           og:title, og:description, og:url, og:image, og:image:width, og:image:height, and the
                   declared size equal to the image file's real size when the image is on this origin
      keywords     no <meta name="keywords">
      jsonld       exactly one application/ld+json block; a landing describes a SoftwareApplication, every
                   other page a WebPage (or a WebPage subtype) with isPartOf, and no page a HowTo

    A page carrying `noindex` is judged on its title only; a forwarder (meta refresh) is skipped.
    On a docs page: front matter with a non-empty `title:` without emoji and a non-empty `description:`;
    a page whose front matter names a layout other than `doc`, or sets `published: false`, is skipped.

    RELEASE-SCOPE by Rule 33 until criterion 2 holds: on 2026-12-01 the docs set fails on the missing
    per-page descriptions (finding F17) and the layout's missing WebPage block, the portal set on its HowTo
    markup and its 180x180 share image (step B7, findings F21 and F59). S1268 wires it per ticket, beside
    assert-site-facts.ps1, the day it is green.

.PARAMETER Scope
    One or more of landing, portal, docs, as an array or one comma-separated string. Default: all three.

.PARAMETER Root
    Repository root; overridable so the tests can judge a synthetic site.

.PARAMETER BaseUrl
    The site's published base URL, with its trailing slash.

.PARAMETER MaxLines
    Violation lines printed; the per-check counts always cover every violation. Default 80.

.EXAMPLE
    pwsh -NoProfile -File scripts/site/assert-site-head.ps1 -Scope landing

.OUTPUTS
    One `FAIL [<check>] <file>: <detail>` line per violation (capped by -MaxLines), one count line per check,
    then `expected: 0 | actual: <n>`.

Exit codes:
    0  every judged page passes
    1  at least one violation
    2  could not judge: an unknown -Scope, or the root or a page set is missing
#>
[CmdletBinding()]
param(
    # No ValidateSet: `pwsh -File` hands "landing,portal" over as one string, split below.
    [string[]]$Scope = @('landing', 'portal', 'docs'),
    [string]$Root = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path,
    [string]$BaseUrl,
    [int]$MaxLines = 80
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } } }
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

$Scope = @($Scope -split ',' | ForEach-Object { $_.Trim().ToLowerInvariant() } | Where-Object { $_ })
$unknown = @($Scope | Where-Object { $_ -notin 'landing', 'portal', 'docs' })
if ($unknown.Count -gt 0 -or $Scope.Count -eq 0) {
    Write-Output "assert-site-head: COULD NOT VERIFY - unknown -Scope '$($unknown -join ',')'; expected landing, portal, docs"
    exit 2
}
if (-not (Test-FmsFileDoPath -LiteralPath $Root -PathType Container)) {
    Write-Output "assert-site-head: COULD NOT VERIFY - root not found: $Root"
    exit 2
}
$Root = (Resolve-Path -LiteralPath $Root).Path
. (Join-Path $PSScriptRoot '../docs/lib/site-base.ps1')
if (-not $BaseUrl) { $BaseUrl = Get-SiteBaseUrl -RepoRoot $Root }
$BaseUrl = $BaseUrl.TrimEnd('/') + '/'

$script:violations = [System.Collections.Generic.List[object]]::new()
$script:pageCache = @{}
$emoji = '[☀-➿⭐⭕⌚⌛⏩-⏺]|[\uD83C-\uD83E][\uDC00-\uDFFF]'
$webPageTypes = @('WebPage', 'CollectionPage', 'AboutPage', 'ContactPage', 'FAQPage', 'ItemPage',
    'ProfilePage', 'QAPage', 'SearchResultsPage', 'MedicalWebPage')

function Add-Violation([string]$check, [string]$file, [string]$detail) {
    $script:violations.Add([pscustomobject]@{ Check = $check; File = $file; Detail = $detail })
}

function Get-Attributes([string]$tag) {
    $map = @{}
    foreach ($m in [regex]::Matches($tag, '([A-Za-z_:][-A-Za-z0-9_:.]*)\s*=\s*(?:"([^"]*)"|''([^'']*)'')')) {
        $value = if ($m.Groups[2].Success) { $m.Groups[2].Value } else { $m.Groups[3].Value }
        $map[$m.Groups[1].Value.ToLowerInvariant()] = [System.Net.WebUtility]::HtmlDecode($value)
    }
    $map
}

function ConvertTo-RelativeUrl([string]$url) {
    if (-not $url.StartsWith($BaseUrl, [StringComparison]::Ordinal)) { return $null }
    $rel = $url.Substring($BaseUrl.Length).Split('#')[0].Split('?')[0]
    if ($rel -eq '' -or $rel.EndsWith('/')) { $rel += 'index.html' }
    $rel
}

# Parsed once per file: a reciprocity check reads the same target from many pages.
function Read-Page([string]$rel) {
    if ($script:pageCache.ContainsKey($rel)) { return $script:pageCache[$rel] }
    $path = Join-Path $Root $rel
    if (-not (Test-FmsFileDoPath -LiteralPath $path -PathType Leaf)) { $script:pageCache[$rel] = $null; return $null }
    $html = (Read-FmsFileDoText ($path))
    $head = [regex]::Match($html, '(?is)<head[^>]*>(.*?)</head>').Groups[1].Value
    $metas = @([regex]::Matches($head, '(?is)<meta\b[^>]*>') | ForEach-Object { Get-Attributes $_.Value })
    $links = @([regex]::Matches($head, '(?is)<link\b[^>]*>') | ForEach-Object { Get-Attributes $_.Value })
    $page = [pscustomobject]@{
        Rel       = $rel
        Titles    = @([regex]::Matches($head, '(?is)<title[^>]*>(.*?)</title>') | ForEach-Object { [System.Net.WebUtility]::HtmlDecode($_.Groups[1].Value).Trim() })
        Metas     = $metas
        Canonical = @($links | Where-Object { $_['rel'] -eq 'canonical' } | ForEach-Object { $_['href'] })
        Alternates = @($links | Where-Object { $_['rel'] -eq 'alternate' -and $_.ContainsKey('hreflang') })
        JsonLd    = @([regex]::Matches($html, '(?is)<script\b[^>]*type\s*=\s*["'']application/ld\+json["''][^>]*>(.*?)</script>') | ForEach-Object { $_.Groups[1].Value })
        Refresh   = [bool]($metas | Where-Object { $_['http-equiv'] -eq 'refresh' })
        NoIndex   = [bool]($metas | Where-Object { $_['name'] -eq 'robots' -and $_['content'] -match 'noindex' })
    }
    $script:pageCache[$rel] = $page
    $page
}

function Get-Meta($page, [string]$key) {
    $hit = $page.Metas | Where-Object { $_['name'] -eq $key -or $_['property'] -eq $key } | Select-Object -First 1
    if ($hit) { [string]$hit['content'] } else { $null }
}

function Get-ImageSize([string]$path) {
    # Widened to int before shifting: a [byte] operand keeps the shift in 8 bits, which read 1200 as 176.
    $bytes = [int[]](Get-FmsFileDoBytes $path)
    if ($bytes.Length -gt 24 -and $bytes[0] -eq 0x89 -and $bytes[1] -eq 0x50) {
        $w = ($bytes[16] -shl 24) -bor ($bytes[17] -shl 16) -bor ($bytes[18] -shl 8) -bor $bytes[19]
        $h = ($bytes[20] -shl 24) -bor ($bytes[21] -shl 16) -bor ($bytes[22] -shl 8) -bor $bytes[23]
        return @($w, $h)
    }
    if ($bytes.Length -gt 4 -and $bytes[0] -eq 0xFF -and $bytes[1] -eq 0xD8) {
        $i = 2
        while ($i + 9 -lt $bytes.Length) {
            if ($bytes[$i] -ne 0xFF) { $i++; continue }
            $marker = $bytes[$i + 1]
            $len = ($bytes[$i + 2] -shl 8) -bor $bytes[$i + 3]
            if ($marker -ge 0xC0 -and $marker -le 0xCF -and $marker -notin 0xC4, 0xC8, 0xCC) {
                return @((($bytes[$i + 7] -shl 8) -bor $bytes[$i + 8]), (($bytes[$i + 5] -shl 8) -bor $bytes[$i + 6]))
            }
            $i += 2 + $len
        }
    }
    $null
}

function Get-JsonLdTypes([string]$json) {
    $node = $json | ConvertFrom-Json -Depth 64
    $nodes = if ($node.PSObject.Properties['@graph']) { @($node.'@graph') } else { @($node) }
    foreach ($n in $nodes) {
        foreach ($t in @($n.'@type')) {
            [pscustomobject]@{ Type = [string]$t; HasIsPartOf = [bool]$n.PSObject.Properties['isPartOf'] }
        }
    }
}

function Test-RenderedPage([string]$rel, [string]$kind) {
    $page = Read-Page $rel
    if ($null -eq $page -or $page.Refresh) { return }
    $ownUrl = $BaseUrl + $rel
    $folderUrl = if ($rel -match '(^|/)index\.html$') { $BaseUrl + ($rel -replace 'index\.html$', '') } else { $null }

    if ($page.Titles.Count -ne 1 -or -not $page.Titles[0]) {
        Add-Violation 'title' $rel "expected one non-empty <title>, found $($page.Titles.Count)"
    } elseif ($page.Titles[0] -match $emoji) {
        Add-Violation 'title' $rel "emoji in title: $($page.Titles[0])"
    }
    # A noindex page is no search result: the portal's help copies carry no canonical by contract
    # (CONTEXT-HELP rule 10), so only the title a tab or a bookmark shows is judged.
    if ($page.NoIndex) { return }
    if ($page.Canonical.Count -ne 1) {
        Add-Violation 'canonical' $rel "expected one canonical, found $($page.Canonical.Count)"
    } elseif ($page.Canonical[0] -ne $ownUrl -and $page.Canonical[0] -ne $folderUrl) {
        Add-Violation 'canonical' $rel "not self: $($page.Canonical[0])"
    }

    if (-not (Get-Meta $page 'description')) { Add-Violation 'description' $rel 'no meta description' }
    if ($page.Metas | Where-Object { $_['name'] -eq 'keywords' }) { Add-Violation 'keywords' $rel 'meta keywords present' }

    $canonical = if ($page.Canonical.Count -eq 1) { $page.Canonical[0] } else { $ownUrl }
    if ($page.Alternates.Count -gt 0) {
        $hrefs = @($page.Alternates | ForEach-Object { $_['href'] })
        if (-not ($page.Alternates | Where-Object { $_['hreflang'] -eq 'x-default' })) {
            Add-Violation 'hreflang' $rel 'no x-default'
        }
        if ($canonical -notin $hrefs) { Add-Violation 'hreflang' $rel "the canonical $canonical is not in its own language set" }
        foreach ($href in ($hrefs | Where-Object { $_ -ne $canonical } | Select-Object -Unique)) {
            $targetRel = ConvertTo-RelativeUrl $href
            if (-not $targetRel) { Add-Violation 'hreflang' $rel "alternate off the site: $href"; continue }
            if ($targetRel -eq $rel) { continue }
            $target = Read-Page $targetRel
            if ($null -eq $target) {
                $md = $targetRel -replace '\.html$', '.md'
                if (-not (Test-FmsFileDoPath -LiteralPath (Join-Path $Root $md))) { Add-Violation 'hreflang' $rel "alternate target missing: $targetRel" }
                continue
            }
            $back = @($target.Alternates | ForEach-Object { $_['href'] })
            if ($canonical -notin $back -and $ownUrl -notin $back) { Add-Violation 'hreflang' $rel "not reciprocal: $targetRel does not name it" }
        }
    }

    foreach ($key in 'og:title', 'og:description', 'og:url', 'og:image', 'og:image:width', 'og:image:height') {
        if (-not (Get-Meta $page $key)) { Add-Violation 'og' $rel "no $key" }
    }
    $image = Get-Meta $page 'og:image'
    $imageRel = if ($image) { ConvertTo-RelativeUrl $image } else { $null }
    if ($imageRel -and (Test-FmsFileDoPath -LiteralPath (Join-Path $Root $imageRel) -PathType Leaf)) {
        $size = Get-ImageSize (Join-Path $Root $imageRel)
        $declared = '{0}x{1}' -f (Get-Meta $page 'og:image:width'), (Get-Meta $page 'og:image:height')
        if ($size -and ('{0}x{1}' -f $size[0], $size[1]) -ne $declared) {
            Add-Violation 'og' $rel ("og:image {0} is {1}x{2}, declared {3}" -f $imageRel, $size[0], $size[1], $declared)
        }
    } elseif ($imageRel) {
        Add-Violation 'og' $rel "og:image file missing: $imageRel"
    }

    if ($page.JsonLd.Count -ne 1) {
        Add-Violation 'jsonld' $rel "expected one ld+json block, found $($page.JsonLd.Count)"
        return
    }
    try { $types = @(Get-JsonLdTypes $page.JsonLd[0]) } catch { Add-Violation 'jsonld' $rel 'ld+json does not parse'; return }
    if ($types.Type -contains 'HowTo') { Add-Violation 'jsonld' $rel 'retired HowTo markup' }
    if ($kind -eq 'landing') {
        if ($types.Type -notcontains 'SoftwareApplication' -and $types.Type -notcontains 'MobileApplication') {
            Add-Violation 'jsonld' $rel "no SoftwareApplication (types: $($types.Type -join ', '))"
        }
    } elseif (-not ($types | Where-Object { $_.Type -in $webPageTypes -and $_.HasIsPartOf })) {
        Add-Violation 'jsonld' $rel "no WebPage with isPartOf (types: $($types.Type -join ', '))"
    }
}

function Get-FrontMatter([string]$path) {
    $text = (Read-FmsFileDoText ($path))
    $m = [regex]::Match($text, '\A(?:﻿)?---\r?\n(.*?)\r?\n---', 'Singleline')
    if (-not $m.Success) { return $null }
    $map = @{}
    foreach ($line in $m.Groups[1].Value -split '\r?\n') {
        $kv = [regex]::Match($line, '^([A-Za-z_][\w-]*):\s*(.*)$')
        if ($kv.Success) { $map[$kv.Groups[1].Value] = $kv.Groups[2].Value.Trim().Trim('"', "'") }
    }
    $map
}

function Test-DocsSet {
    $layoutRel = '_layouts/doc.html'
    $layoutPath = Join-Path $Root $layoutRel
    if (-not (Test-FmsFileDoPath -LiteralPath $layoutPath)) { Write-Output "assert-site-head: COULD NOT VERIFY - $layoutRel not found"; exit 2 }
    $layout = (Read-FmsFileDoText ($layoutPath))
    $required = [ordered]@{
        'title'       = '<title>'
        'description' = 'name="description"'
        'canonical'   = 'rel="canonical"'
        'hreflang'    = 'hreflang="x-default"'
        'og'          = 'property="og:image:height"'
    }
    foreach ($check in $required.Keys) {
        if (-not $layout.Contains($required[$check])) { Add-Violation $check $layoutRel "layout writes no $($required[$check])" }
    }
    foreach ($key in 'og:title', 'og:description', 'og:url', 'og:image', 'og:image:width') {
        if (-not $layout.Contains("property=`"$key`"")) { Add-Violation 'og' $layoutRel "layout writes no $key" }
    }
    if ($layout -match 'name="keywords"') { Add-Violation 'keywords' $layoutRel 'layout writes meta keywords' }
    $ld = [regex]::Matches($layout, '(?is)<script\b[^>]*application/ld\+json[^>]*>(.*?)</script>')
    if ($ld.Count -ne 1 -or $ld[0].Groups[1].Value -notmatch 'WebPage' -or $ld[0].Groups[1].Value -notmatch 'isPartOf') {
        Add-Violation 'jsonld' $layoutRel "layout writes $($ld.Count) ld+json block(s); expected one WebPage with isPartOf"
    }

    # The registry decides which docs are product pages; developer documents Jekyll also serves are
    # finding F10's business (exclude them from the build), not this head's.
    $registryPath = Join-Path $Root 'dev/DOCUMENT_REGISTRY.jsonl'
    if (-not (Test-FmsFileDoPath -LiteralPath $registryPath)) {
        $registryPath = Join-Path $Root 'docs/DOCUMENT_REGISTRY.jsonl'
    }
    if (-not (Test-FmsFileDoPath -LiteralPath $registryPath)) { Write-Output 'assert-site-head: COULD NOT VERIFY - dev/DOCUMENT_REGISTRY.jsonl not found'; exit 2 }
    $patterns = @(Get-FmsFileDoContent -LiteralPath $registryPath | Where-Object { $_.Trim() } | ForEach-Object { $_ | ConvertFrom-Json } |
        Where-Object { $_.published -eq $true -and $_.indexable -eq $true } | ForEach-Object { @($_.paths) } |
        Where-Object { $_ -like 'docs/*.md' -and $_ -notlike 'docs/*/*' })
    foreach ($file in Get-FmsFileDoChildItem -LiteralPath (Join-Path $Root 'docs') -Filter '*.md' -File) {
        $rel = "docs/$($file.Name)"
        if (-not ($patterns | Where-Object { $rel -like $_ })) { continue }
        $fm = Get-FrontMatter $file.FullName
        if ($null -eq $fm) { Add-Violation 'description' $rel 'no front matter'; continue }
        if ($fm['published'] -eq 'false') { continue }
        if ($fm.ContainsKey('layout') -and $fm['layout'] -ne 'doc') { continue }
        if (-not $fm['title']) { Add-Violation 'title' $rel 'no title: in front matter' }
        elseif ($fm['title'] -match $emoji) { Add-Violation 'title' $rel "emoji in title: $($fm['title'])" }
        if (-not $fm['description']) { Add-Violation 'description' $rel 'no description: in front matter' }
    }
}

$judged = 0
if ('landing' -in $Scope) {
    $landings = @(Get-FmsFileDoChildItem -LiteralPath $Root -Filter 'index*.html' -File)
    if ($landings.Count -eq 0) { Write-Output 'assert-site-head: COULD NOT VERIFY - no landing page found'; exit 2 }
    foreach ($f in $landings) { Test-RenderedPage $f.Name 'landing'; $judged++ }
}
if ('portal' -in $Scope) {
    $portalRoot = Join-Path $Root 'documentation'
    if (-not (Test-FmsFileDoPath -LiteralPath $portalRoot)) { Write-Output 'assert-site-head: COULD NOT VERIFY - documentation/ not found'; exit 2 }
    foreach ($f in Get-FmsFileDoChildItem -LiteralPath $portalRoot -Filter '*.html' -File -Recurse) {
        $rel = [IO.Path]::GetRelativePath($Root, $f.FullName).Replace('\', '/')
        Test-RenderedPage $rel 'portal'
        $judged++
    }
}
if ('docs' -in $Scope) { Test-DocsSet; $judged++ }

$printed = 0
foreach ($v in $script:violations) {
    if ($printed -ge $MaxLines) { break }
    Write-Output ("  FAIL [{0}] {1}: {2}" -f $v.Check, $v.File, $v.Detail)
    $printed++
}
if ($script:violations.Count -gt $printed) { Write-Output "  .. $($script:violations.Count - $printed) more (raise -MaxLines)" }
foreach ($g in ($script:violations | Group-Object Check | Sort-Object Name)) {
    Write-Output ("  {0,-12} {1} violation(s) on {2} file(s)" -f $g.Name, $g.Count, @($g.Group.File | Select-Object -Unique).Count)
}
Write-Output ("assert-site-head: expected: 0 | actual: {0} violation(s) over {1} judged item(s), scope {2}" -f $script:violations.Count, $judged, ($Scope -join ','))
if ($script:violations.Count -gt 0) {
    Write-Output 'assert-site-head: FAIL - fix the page source or its generator, then re-run; never hand-edit generated output.'
    exit 1
}
Write-Output 'assert-site-head: PASS'
exit 0
