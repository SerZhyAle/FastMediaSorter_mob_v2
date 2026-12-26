<#
.SYNOPSIS
    S4925 - which drawables the in-app help pages draw as element glyphs.

.DESCRIPTION
    Dot-source this file. One rule shared by the help page generator, the SVG exporter and the icon
    drift gate, so a page never asks for a glyph the exporter does not know about.

    Read-ViewGlyphIndex: per-layout map of viewId -> drawables (including '' for iconless views) and
    <include> links, plus a strict global table for fallback when a viewId is not in the screen's own layouts.

    Resolve-HelpElementGlyph: resolves an element's drawable from explicit `glyph`, else from the documented
    screen's own layouts (activity_/fragment_ matching `help` or `surface`, plus transitive <include>s),
    else from the strict global table.

    Read-ViewGlyphTable: strict global viewId -> the one drawable every view with that id shows across
    all phone layouts (maps to nothing when any view with that id has a different drawable or no icon).

    Get-HelpGlyphDrawables: the drawables named by the elements of docs/content/help/*.json (via
    Resolve-HelpElementGlyph) that are exportable - an `ic_*` <vector> of
    app_v2/src/main/res/drawable that is neither private artwork of docs/icons/icon-contract-map.json
    nor the noLegal-only VR glyph. They are exported on top of the icon inventory, which is scanned
    from the app registries and so never lists a plain layout button. What each glyph means is
    ICON-SET's decision, held for every referenced icon by scripts/quality/assert-icon-contract.ps1.
#>

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } } }

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

function Read-ViewGlyphIndex {
    # Builds a per-layout index of viewId -> drawables (recording '' when a view has no icon attribute)
    # and <include> targets, plus a strict global fallback table where every occurrence of a viewId
    # across all layouts must agree on the same non-empty drawable.
    param([Parameter(Mandatory)][string]$RepoRoot)
    $androidNs = 'http://schemas.android.com/apk/res/android'
    $iconAttrs = @('icon', 'src', 'srcCompat', 'drawableStart', 'drawableLeft', 'drawableTop', 'navigationIcon')
    # The settings row widgets take their glyph through custom attributes (app:str_icon, app:csh_icon, ..), all named *_icon.
    $customIconPattern = '_icon$'
    $byLayout = @{}
    $globalSeen = @{}
    $resRoot = Join-Path $RepoRoot 'app_v2/src/main/res'
    $layoutDirs = @(Get-FmsFileDoChildItem -LiteralPath $resRoot -Directory -Filter 'layout*' | ForEach-Object FullName)
    if ($layoutDirs.Count) {
        foreach ($file in Get-FmsFileDoChildItem -LiteralPath $layoutDirs -File -Filter '*.xml') {
            try { $doc = [xml][System.IO.File]::ReadAllText($file.FullName) }
            catch { [Console]::Error.WriteLine("ERROR: layout $($file.Name) is not XML: $($_.Exception.Message)"); continue }
            $layoutName = [System.IO.Path]::GetFileNameWithoutExtension($file.Name)
            if (-not $byLayout.ContainsKey($layoutName)) {
                $byLayout[$layoutName] = @{
                    Views    = @{}
                    Includes = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::Ordinal)
                }
            }
            $entry = $byLayout[$layoutName]
            foreach ($inc in $doc.SelectNodes('//include')) {
                $layoutAttr = $inc.Attributes.GetNamedItem('layout')
                if ($null -ne $layoutAttr -and $layoutAttr.Value -match '^@layout/(.+)$') {
                    $null = $entry.Includes.Add($Matches[1])
                }
            }
            foreach ($node in $doc.SelectNodes('//*')) {
                $idAttr = $node.Attributes.GetNamedItem('id', $androidNs)
                if ($null -eq $idAttr -or $idAttr.Value -notmatch '^@\+?id/(.+)$') { continue }
                $viewId = $Matches[1]
                if (-not $entry.Views.ContainsKey($viewId)) {
                    $entry.Views[$viewId] = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::Ordinal)
                }
                if (-not $globalSeen.ContainsKey($viewId)) {
                    $globalSeen[$viewId] = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::Ordinal)
                }
                $foundIcon = $false
                foreach ($attr in $node.Attributes) {
                    $isIconAttr = $attr.LocalName -in $iconAttrs -or $attr.LocalName -match $customIconPattern
                    if (-not $isIconAttr -or $attr.Value -notmatch '^@drawable/(.+)$') { continue }
                    $null = $entry.Views[$viewId].Add($Matches[1])
                    $null = $globalSeen[$viewId].Add($Matches[1])
                    $foundIcon = $true
                }
                if (-not $foundIcon) {
                    $null = $entry.Views[$viewId].Add('')
                    $null = $globalSeen[$viewId].Add('')
                }
            }
        }
    }
    $strictGlobal = @{}
    foreach ($viewId in $globalSeen.Keys) {
        if ($globalSeen[$viewId].Count -eq 1) {
            $only = @($globalSeen[$viewId])[0]
            if ($only) { $strictGlobal[$viewId] = $only }
        }
    }
    return @{
        ByLayout     = $byLayout
        StrictGlobal = $strictGlobal
    }
}

function Get-HelpSourceLayouts {
    # Resolves the layout names belonging to a help source from its `help` slug and `surface` name,
    # following <include layout="@layout/..." /> transitively.
    param(
        [Parameter(Mandatory)][hashtable]$Index,
        $Source
    )
    $visited = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::Ordinal)
    if ($null -eq $Source) { return @() }
    $byLayout = $Index.ByLayout
    $candidates = [System.Collections.Generic.List[string]]::new()
    if ($Source.PSObject.Properties['help'] -and $Source.help) {
        $helpSlug = ([string]$Source.help) -replace '-', '_'
        $candidates.Add("activity_$helpSlug")
        $candidates.Add("fragment_$helpSlug")
    }
    if ($Source.PSObject.Properties['surface'] -and $Source.surface) {
        $stem = ([string]$Source.surface) -replace '(Activity|Fragment)$', ''
        $surfSnake = ([regex]::Replace($stem, '([a-z0-9])([A-Z])', '$1_$2')).ToLowerInvariant()
        $candidates.Add("activity_$surfSnake")
        $candidates.Add("fragment_$surfSnake")
    }
    $queue = [System.Collections.Generic.Queue[string]]::new()
    foreach ($cand in $candidates) {
        if ($cand -and $byLayout.ContainsKey($cand) -and $visited.Add($cand)) { $queue.Enqueue($cand) }
    }
    while ($queue.Count -gt 0) {
        $cur = $queue.Dequeue()
        foreach ($inc in $byLayout[$cur].Includes) {
            if ($byLayout.ContainsKey($inc) -and $visited.Add($inc)) { $queue.Enqueue($inc) }
        }
    }
    return @($visited)
}

function Resolve-HelpElementGlyph {
    param(
        [Parameter(Mandatory)][hashtable]$Index,
        $Source,
        $Element
    )
    if ($null -eq $Element) { return '' }
    $explicit = if ($Element.PSObject.Properties['glyph']) { [string]$Element.glyph } else { '' }
    if ($explicit -eq 'none') { return '' }
    if ($explicit) { return $explicit }
    if (-not $Element.PSObject.Properties['viewId'] -or -not $Element.viewId) { return '' }
    $viewId = [string]$Element.viewId

    $layouts = @(Get-HelpSourceLayouts -Index $Index -Source $Source)
    if ($layouts.Count -gt 0) {
        $localSet = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::Ordinal)
        foreach ($layoutName in $layouts) {
            $views = $Index.ByLayout[$layoutName].Views
            if ($views.ContainsKey($viewId)) {
                foreach ($g in $views[$viewId]) { $null = $localSet.Add($g) }
            }
        }
        if ($localSet.Count -gt 0) {
            if ($localSet.Count -eq 1) { return @($localSet)[0] }
            return ''
        }
    }
    if ($Index.StrictGlobal.ContainsKey($viewId)) { return [string]$Index.StrictGlobal[$viewId] }
    return ''
}

function Read-ViewGlyphTable {
    # A viewId whose views show different drawables (or none on some layouts) maps to nothing:
    # a guessed glyph would teach the wrong meaning.
    param([Parameter(Mandatory)][string]$RepoRoot)
    return (Read-ViewGlyphIndex -RepoRoot $RepoRoot).StrictGlobal
}

function Test-HelpGlyphExportable {
    param(
        [Parameter(Mandatory)][string]$Name,
        [Parameter(Mandatory)][string]$DrawableDir,
        [string[]]$PrivatePatterns = @()
    )
    if ($Name -notlike 'ic_*' -or $Name -eq 'ic_vr_headset') { return $false }
    foreach ($pattern in $PrivatePatterns) { if ($Name -like $pattern) { return $false } }
    $path = Join-Path $DrawableDir "$Name.xml"
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) { return $false }
    # A selector or layer-list has no single drawing; the help source names its glyph explicitly.
    return ([xml][System.IO.File]::ReadAllText($path)).DocumentElement.LocalName -eq 'vector'
}

function Get-HelpGlyphDrawables {
    param([Parameter(Mandatory)][string]$RepoRoot)
    $sourceRoot = Join-Path $RepoRoot 'docs/content/help'
    if (-not (Test-FmsFileDoPath -LiteralPath $sourceRoot -PathType Container)) { return @() }

    $privatePatterns = @()
    $mapPath = Join-Path $RepoRoot 'docs/icons/icon-contract-map.json'
    if (Test-FmsFileDoPath -LiteralPath $mapPath -PathType Leaf) {
        $map = (Read-FmsFileDoText ($mapPath)) | ConvertFrom-Json
        if ($map.PSObject.Properties['private']) { $privatePatterns = @($map.private | ForEach-Object { [string]$_.pattern }) }
    }

    $viewGlyphIndex = Read-ViewGlyphIndex -RepoRoot $RepoRoot
    $names = [System.Collections.Generic.SortedSet[string]]::new([System.StringComparer]::Ordinal)
    foreach ($file in Get-FmsFileDoChildItem -LiteralPath $sourceRoot -File -Filter '*.json') {
        $source = [System.IO.File]::ReadAllText($file.FullName) | ConvertFrom-Json
        if (-not $source.PSObject.Properties['elements']) { continue }
        foreach ($element in @($source.elements)) {
            $drawable = Resolve-HelpElementGlyph -Index $viewGlyphIndex -Source $source -Element $element
            if ($drawable) { $null = $names.Add($drawable) }
        }
    }

    $drawableDir = Join-Path $RepoRoot 'app_v2/src/main/res/drawable'
    return @($names | Where-Object { Test-HelpGlyphExportable -Name $_ -DrawableDir $drawableDir -PrivatePatterns $privatePatterns })
}
