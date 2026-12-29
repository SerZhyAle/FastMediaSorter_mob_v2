<#
.SYNOPSIS
    S0889 - replace decorative emoji in the docs/site with the app's own icons.

.DESCRIPTION
    Consumes docs/icons/doc-icon-map.json + the generated assets in docs/icons/doc/
    (run export-doc-icon-pngs.ps1 first) and rewrites, per owner decision 2026-07-03:
      - index.html / index-ru.html / index-uk.html : each `card-icon` span, paired by order
        with the map's `landing` array (identical order across locales), gets its emoji replaced by an INLINE
        <svg ...currentColor...> so it themes with the landing's light/dark mode.
      - docs/howto/index{,-ru,-uk}.md and docs/DOCS_MAP.md : each mapped emoji is
        replaced by an <img> pointing at the baked-colour PNG (owner: "png to show").
    Idempotent: the landing rewrite replaces whatever sits inside a card-icon span (emoji
    OR a prior inline svg); the markdown rewrite is a no-op once the emoji are gone.

    This is a generator - the docs/site emoji->icon mapping lives in doc-icon-map.json,
    never hand-embedded. Re-run after changing the map or the assets.

    Exit codes: 0 = every surface rewritten. A missing generated asset (svg or png) throws
    before the first write, which surfaces as the PowerShell host's own exit 1 - no surface
    is left half-rewritten. 4 = Code.Scripts is held by another session, so no surface was
    touched at all - the place in the queue is held, wait for the turn and rerun.
#>
param(
    [string] $RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '../utils/code-lock-scope.ps1')
$utf8 = [System.Text.UTF8Encoding]::new($false)

$map    = Get-FmsFileDoContent -LiteralPath (Join-Path $RepoRoot 'docs/icons/doc-icon-map.json') -Raw | ConvertFrom-Json
$docDir = Join-Path $RepoRoot 'docs/icons/doc'

# Build the inline-SVG form of a generated asset: strip the fixed width/height, size to 1em
# so it matches the emoji it replaces, inherit text colour, mark decorative.
function Get-InlineSvg([string] $drawable) {
    $svgPath = Join-Path $docDir ($drawable + '.svg')
    if (-not (Test-FmsFileDoPath -LiteralPath $svgPath)) { throw "missing generated svg: $svgPath (run export-doc-icon-pngs.ps1)" }
    $svg = (Get-FmsFileDoContent -LiteralPath $svgPath -Raw).TrimEnd("`r", "`n")
    $svg = $svg -replace 'width="[^"]*"\s+height="[^"]*"', 'width="1em" height="1em" aria-hidden="true" focusable="false" style="vertical-align:-0.125em"'
    # collapse to one line so it sits cleanly inside the span
    return ($svg -replace "`r?`n\s*", '')
}

# Build the <img> form of a generated asset. Mirrors Get-InlineSvg: a missing asset is refused
# here rather than published as a dangling reference (S1956).
function Get-PngImgTag([string] $drawable, [string] $pngRel) {
    $pngPath = Join-Path $docDir ($drawable + '.png')
    if (-not (Test-FmsFileDoPath -LiteralPath $pngPath)) { throw "missing generated png: $pngPath (run export-doc-icon-pngs.ps1)" }
    return '<img src="' + $pngRel + $drawable + '.png" alt="" width="20" height="20" style="vertical-align:text-bottom">'
}

# Resolve every asset both halves need BEFORE the first write, so a missing one aborts the run
# whole instead of leaving some surfaces rewritten and others not (S1956).
$landingIcons = @($map.landing | ForEach-Object { Get-InlineSvg $_.drawable })

$markdownSurfaces = @()
foreach ($f in 'docs/howto/index.md', 'docs/howto/index-ru.md', 'docs/howto/index-uk.md') {
    $markdownSurfaces += [ordered]@{ file = $f; pairs = @($map.howto | ForEach-Object { [ordered]@{ emoji = $_.emoji; tag = Get-PngImgTag $_.drawable '../icons/doc/' } }) }
}
$markdownSurfaces += [ordered]@{ file = 'docs/DOCS_MAP.md'; pairs = @($map.docsMap | ForEach-Object { [ordered]@{ emoji = $_.emoji; tag = Get-PngImgTag $_.drawable 'icons/doc/' } }) }

# --- Markdown surfaces: emoji -> <img> PNG (tags already resolved above) ---
function Convert-MarkdownEmoji([string] $relFile, [object[]] $pairs) {
    $path = Join-Path $RepoRoot $relFile
    if (-not (Test-FmsFileDoPath -LiteralPath $path)) { Write-Host "skip (absent): $relFile"; return }
    $text = Get-FmsFileDoContent -LiteralPath $path -Raw
    $replaced = 0
    foreach ($p in $pairs) {
        $before = $text
        $text = $text.Replace($p.emoji, $p.tag)
        if ($text -ne $before) { $replaced++ }
    }
    (Write-FmsFileDoText ($path) ($text) ($utf8))
    Write-Host ("markdown: {0} - {1}/{2} emoji kinds replaced" -f $relFile, $replaced, $pairs.Count)
}

# S2615: the landing pages and the markdown surfaces are ONE window. This script's whole design is
# "resolve everything, then rewrite all surfaces or none" (S1956) - a lock held for only half of the
# rewrite would give a sibling exactly the mixed state that design exists to prevent.
$codeTargets = @('index.html', 'index-ru.html', 'index-uk.html') + @($markdownSurfaces.file) |
    ForEach-Object { Join-Path $RepoRoot $_ }
$codeScope = $null
try {
    $codeScope = Enter-CodeLockOrExit -Path $codeTargets -Reason 'apply-doc-icons.ps1 (landing pages + docs surfaces)'

    # --- Landing pages: inline SVG per card, by order ---
    $rxCard = [regex]'(<span class="card-icon">)(.*?)(</span>)'
    foreach ($file in 'index.html', 'index-ru.html', 'index-uk.html') {
        $path = Join-Path $RepoRoot $file
        $text = Get-FmsFileDoContent -LiteralPath $path -Raw
        $matches = $rxCard.Matches($text)
        if ($matches.Count -ne $landingIcons.Count) {
            throw "$file - card count $($matches.Count) != map landing count $($landingIcons.Count)"
        }
        # Rebuild by walking matches in reverse so earlier indices stay valid (writes into the
        # regex MatchEvaluator scope do not propagate in PowerShell, so splice by hand).
        $sb = [System.Text.StringBuilder]::new($text)
        for ($k = $matches.Count - 1; $k -ge 0; $k--) {
            $m = $matches[$k]
            $repl = $m.Groups[1].Value + $landingIcons[$k] + $m.Groups[3].Value
            [void]$sb.Remove($m.Index, $m.Length)
            [void]$sb.Insert($m.Index, $repl)
        }
        (Write-FmsFileDoText ($path) ($sb.ToString()) ($utf8))
        Write-Host ("landing: {0} - {1} cards inlined" -f $file, $matches.Count)
    }

    foreach ($surface in $markdownSurfaces) {
        Convert-MarkdownEmoji $surface.file $surface.pairs
    }
}
finally { Exit-CodeLockScope -Scope $codeScope }

Write-Host ''
Write-Host 'Doc icon application complete.'
exit 0
