#requires -Version 7.0
<#
.SYNOPSIS
    S0889 drift gate: the docs/site icon system (map, assets, embeds) stays consistent.

.DESCRIPTION
    Locks the emoji->app-icon work against drift:
      1. Every drawable named in docs/icons/doc-icon-map.json has a generated
         docs/icons/doc/<drawable>.svg + .png (run export-doc-icon-pngs.ps1).
      2. No orphan assets in docs/icons/doc/ beyond the map.
      3. Each landing page (index{,-ru,-uk}.html) has exactly map.landing many
         `card-icon` spans, and NONE still contains an emoji (each holds an <svg>). Span N shows the
         drawable of map.landing[N]: apply-doc-icons.ps1 pairs them by order (FMSAND-6090).
      4. Every icons/doc/<x>.png referenced on any docs page exists and <x> is declared by the map;
         each `pageIcons` entry names a page that shows its declared icon (S3442).
      6. No docs page puts an emoji in parentheses where a control's glyph belongs (S3442).

    Scope note: sections 1-4 cover the S0889 icon SLOTS (landing cards, howto, DOCS_MAP,
    SETTINGS_REFERENCE). Section 5 (S0907) additionally asserts the landing pages carry no
    non-whitelist emoji anywhere - the JS scenario-filter labels, variant/tab buttons and
    decorative headings are text-only, keeping only the functional controls.

    -Gate exits 1 on any drift; default prints a report and exits 0.
#>
[CmdletBinding()]
param([switch]$Gate)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

$repoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$mapPath  = Join-Path $repoRoot 'docs/icons/doc-icon-map.json'
$docDir   = Join-Path $repoRoot 'docs/icons/doc'
$fail = 0
function Bad([string]$m) { Write-Host "  FAIL: $m" -ForegroundColor Red; $script:fail++ }

if (-not (Test-FmsFileDoPath $mapPath)) { Write-Host "doc-icons-sync: map missing"; Write-Host 'assert-doc-icons-sync: COULD NOT VERIFY (see the error above)'; exit 2 }
$map = Get-FmsFileDoContent -LiteralPath $mapPath -Raw | ConvertFrom-Json

# 1 + 2: map <-> asset coverage.
$names = [System.Collections.Generic.HashSet[string]]::new()
# Every section, as export-doc-icon-pngs.ps1 reads it (S3442).
foreach ($sec in $map.PSObject.Properties) {
    if ($sec.Name -like '_*') { continue }
    if ($sec.Value -is [System.Array]) { foreach ($c in $sec.Value) { [void]$names.Add($c.drawable) } }
    else { foreach ($p in $sec.Value.PSObject.Properties) { [void]$names.Add($p.Value) } }
}
if ($map.PSObject.Properties['pageIcons']) {
    $pageIconPaths = @($map.pageIcons | ForEach-Object { Join-Path $repoRoot $_.page })
    $pageIconExists = if ($pageIconPaths.Count -gt 0) { @(Test-FmsFileDoPath -LiteralPath $pageIconPaths) } else { @() }
    for ($i = 0; $i -lt $map.pageIcons.Count; $i++) {
        $c = $map.pageIcons[$i]
        $pagePath = $pageIconPaths[$i]
        if (-not $pageIconExists[$i]) { Bad "pageIcons names a missing page $($c.page)" }
        elseif ((Get-FmsFileDoContent -LiteralPath $pagePath -Raw) -notmatch ('icons/doc/' + [regex]::Escape($c.drawable) + '\.png')) {
            Bad "$($c.page) does not show its declared page icon $($c.drawable)"
        }
    }
}
$assetEntries = @(foreach ($n in $names) {
        foreach ($ext in '.svg', '.png') {
            [pscustomobject]@{ Name = $n; Ext = $ext; Path = (Join-Path $docDir ($n + $ext)) }
        }
    })
$assetExists = if ($assetEntries.Count -gt 0) { @(Test-FmsFileDoPath -LiteralPath @($assetEntries.Path)) } else { @() }
for ($i = 0; $i -lt $assetEntries.Count; $i++) {
    if (-not $assetExists[$i]) { Bad "missing asset $($assetEntries[$i].Name)$($assetEntries[$i].Ext) (run export-doc-icon-pngs.ps1)" }
}
$expected = [System.Collections.Generic.HashSet[string]]::new()
foreach ($n in $names) { [void]$expected.Add($n + '.svg'); [void]$expected.Add($n + '.png') }
Get-FmsFileDoChildItem -LiteralPath $docDir -File | Where-Object { -not $expected.Contains($_.Name) } | ForEach-Object {
    Bad "orphan asset $($_.Name) (not in doc-icon-map)"
}

# 3: landing card spans - right count, emoji-free.
# Astral-plane emoji (high surrogates) + common BMP symbol/dingbat ranges + VS16.
$emojiRx = [regex]'[\uD800-\uDBFF]|[←-⇿⌀-➿⬀-⯿️]'
$landingCount = @($map.landing).Count
# The drawing alone: the generator rewrites the root <svg> attributes and joins the lines.
function Get-SvgBody([string]$svg) { ($svg -replace '<svg[^>]*>', '' -replace '\r?\n\s*', '').Trim() }
$landingBodies = @(foreach ($c in $map.landing) {
        $assetSvg = Join-Path $docDir ($c.drawable + '.svg')
        # An empty body marks a missing asset, which section 1 already reports.
        if (Test-FmsFileDoPath -LiteralPath $assetSvg) { Get-SvgBody (Get-FmsFileDoContent -LiteralPath $assetSvg -Raw) } else { '' }
    })
$landingFiles = @('index.html', 'index-ru.html', 'index-uk.html')
$landingPaths = @($landingFiles | ForEach-Object { Join-Path $repoRoot $_ })
$landingExists = @(Test-FmsFileDoPath -LiteralPath $landingPaths)
for ($i = 0; $i -lt $landingFiles.Count; $i++) {
    $f = $landingFiles[$i]
    $p = $landingPaths[$i]
    if (-not $landingExists[$i]) { Bad "landing page missing: $f"; continue }
    $t = Get-FmsFileDoContent -LiteralPath $p -Raw
    $spans = [regex]::Matches($t, '<span class="card-icon">(.*?)</span>')
    if ($spans.Count -ne $landingCount) { Bad "$f card-icon spans $($spans.Count) != map $landingCount" }
    for ($k = 0; $k -lt [Math]::Min($spans.Count, $landingCount); $k++) {
        if ($landingBodies[$k] -and (Get-SvgBody $spans[$k].Groups[1].Value) -cne $landingBodies[$k]) {
            Bad "$f card $($k + 1) does not show $($map.landing[$k].drawable), the icon of map.landing[$k] '$($map.landing[$k].title)' (cards and map are in a different order)"
        }
    }
    foreach ($s in $spans) {
        $inner = $s.Groups[1].Value
        if ($inner -notmatch '<svg') { Bad "$f card-icon without <svg>: '$inner'" }
        elseif ($emojiRx.IsMatch(($inner -replace '<svg.*?</svg>', ''))) { Bad "$f card-icon still has emoji outside svg" }
    }
}

# 4: every docs page, not a named list (S3442): a referenced PNG exists and its drawable is declared by the
# map, so an icon hand-embedded on a page nobody listed cannot pick a picture outside ICON-SET rule 8.
$pageFiles = Get-FmsFileDoChildItem -LiteralPath (Join-Path $repoRoot 'docs') -Recurse -File -Include '*.md', '*.html' |
    Where-Object { $_.FullName -notmatch '[\\/]docs[\\/](archive|icons)[\\/]' }
$pageIconRefs = [System.Collections.Generic.List[object]]::new()
$uniqueRefPngs = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
foreach ($pf in $pageFiles) {
    $f = [IO.Path]::GetRelativePath($repoRoot, $pf.FullName) -replace '\\', '/'
    foreach ($m in [regex]::Matches((Get-FmsFileDoContent -LiteralPath $pf.FullName -Raw), 'icons/doc/([a-z0-9_]+)\.png')) {
        $d = $m.Groups[1].Value
        $pngPath = Join-Path $docDir ($d + '.png')
        $pageIconRefs.Add([pscustomobject]@{ File = $f; Drawable = $d; Path = $pngPath })
        [void]$uniqueRefPngs.Add($pngPath)
    }
}
$refPngMap = @{}
if ($uniqueRefPngs.Count -gt 0) {
    $refArr = @($uniqueRefPngs)
    $refExists = @(Test-FmsFileDoPath -LiteralPath $refArr)
    for ($i = 0; $i -lt $refArr.Count; $i++) { $refPngMap[$refArr[$i]] = $refExists[$i] }
}
foreach ($ref in $pageIconRefs) {
    if (-not $refPngMap[$ref.Path]) { Bad "$($ref.File) references missing PNG $($ref.Drawable).png" }
    elseif (-not $names.Contains($ref.Drawable)) { Bad "$($ref.File) shows $($ref.Drawable), which doc-icon-map.json does not declare" }
}

# 6 (S3442): an emoji in parentheses beside a control's name stands in for its glyph - ICON-SET rule 8
# asks for the glyph itself (declare it in controlGlyphs and embed it). U+2261 is exempt: it is the
# printed marking of a VR controller's hardware button, not an app glyph.
$emojiParenRx = [regex]'\((?:[\uD800-\uDBFF][\uDC00-\uDFFF]|[←-≠≢-➿⬀-⯿])️?\)'
foreach ($pf in $pageFiles) {
    if ($pf.Extension -ne '.md') { continue }
    $f = [IO.Path]::GetRelativePath($repoRoot, $pf.FullName) -replace '\\', '/'
    $n = 0
    foreach ($line in Get-FmsFileDoContent -LiteralPath $pf.FullName -Encoding utf8) {
        $n++
        if ($line.Contains('![')) { continue }
        $m = $emojiParenRx.Match($line)
        if ($m.Success) { Bad "$f`:$n shows emoji $($m.Value) in place of a control glyph (ICON-SET rule 8)" }
    }
}

# 5 (S0907): landing pages carry no emoji except the functional controls (text-only filter).
# Whitelist: bullet U+2022, link arrow U+2192, dropdown U+25BC, theme toggle U+25D0,
# clear-filter U+2716, search U+1F50D. Built from hex code points so this stays ASCII-safe.
$keepRx = [regex]('[' + [char]0x2022 + [char]0x2192 + [char]0x25BC + [char]0x25D0 + [char]0x2716 + ']|' + [char]::ConvertFromUtf32(0x1F50D))
for ($i = 0; $i -lt $landingFiles.Count; $i++) {
    $f = $landingFiles[$i]
    $p = $landingPaths[$i]
    if (-not $landingExists[$i]) { continue }   # section 3 already reports a missing landing page
    $stripped = $keepRx.Replace((Get-FmsFileDoContent -LiteralPath $p -Raw), '')
    $hits = $emojiRx.Matches($stripped)
    if ($hits.Count -gt 0) {
        $cps = ($hits | Select-Object -First 6 | ForEach-Object { 'U+{0:X4}' -f [int][char]$_.Value } | Select-Object -Unique) -join ' '
        Bad "$f has $($hits.Count) non-whitelist emoji char(s) [$cps] - run scripts/docs/strip-landing-filter-emoji.ps1"
    }
}

if ($fail -gt 0) {
    Write-Host "assert-doc-icons-sync: FAIL ($fail issue(s))." -ForegroundColor Red
    if ($Gate) { exit 1 }
    exit 0
}
Write-Host "assert-doc-icons-sync: PASS - map/assets/landing/markdown in sync ($($names.Count) drawables)." -ForegroundColor Green
exit 0
