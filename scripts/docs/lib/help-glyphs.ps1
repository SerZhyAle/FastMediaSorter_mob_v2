<#
.SYNOPSIS
    S4925 - which drawables the in-app help pages draw as element glyphs.

.DESCRIPTION
    Dot-source this file. One rule shared by the help page generator, the SVG exporter and the icon
    drift gate, so a page never asks for a glyph the exporter does not know about.

    Read-ViewGlyphTable: viewId -> the one drawable its views show, read from every phone layout.

    Get-HelpGlyphDrawables: the drawables named by the elements of docs/content/help/*.json (the
    explicit `glyph`, else the viewId's glyph) that are exportable - an `ic_*` <vector> of
    app_v2/src/main/res/drawable that is neither private artwork of docs/icons/icon-contract-map.json
    nor the noLegal-only VR glyph. They are exported on top of the icon inventory, which is scanned
    from the app registries and so never lists a plain layout button. What each glyph means is
    ICON-SET's decision, held for every referenced icon by scripts/quality/assert-icon-contract.ps1.
#>

function Read-ViewGlyphTable {
    # A viewId whose views show different drawables maps to nothing: a guessed glyph would teach the
    # wrong meaning.
    param([Parameter(Mandatory)][string]$RepoRoot)
    $androidNs = 'http://schemas.android.com/apk/res/android'
    $iconAttrs = @('icon', 'src', 'srcCompat', 'drawableStart', 'drawableLeft', 'drawableTop', 'navigationIcon')
    # The settings row widgets take their glyph through custom attributes (app:str_icon, app:csh_icon, ..), all named *_icon.
    $customIconPattern = '_icon$'
    $seen = @{}
    $resRoot = Join-Path $RepoRoot 'app_v2/src/main/res'
    foreach ($dir in Get-ChildItem -LiteralPath $resRoot -Directory -Filter 'layout*') {
        foreach ($file in Get-ChildItem -LiteralPath $dir.FullName -File -Filter '*.xml') {
            try { $doc = [xml][System.IO.File]::ReadAllText($file.FullName) }
            catch { [Console]::Error.WriteLine("ERROR: layout $($file.Name) is not XML: $($_.Exception.Message)"); continue }
            foreach ($node in $doc.SelectNodes('//*')) {
                $idAttr = $node.Attributes.GetNamedItem('id', $androidNs)
                if ($null -eq $idAttr -or $idAttr.Value -notmatch '^@\+?id/(.+)$') { continue }
                $viewId = $Matches[1]
                foreach ($attr in $node.Attributes) {
                    $isIconAttr = $attr.LocalName -in $iconAttrs -or $attr.LocalName -match $customIconPattern
                    if (-not $isIconAttr -or $attr.Value -notmatch '^@drawable/(.+)$') { continue }
                    if (-not $seen.ContainsKey($viewId)) { $seen[$viewId] = [System.Collections.Generic.HashSet[string]]::new() }
                    $null = $seen[$viewId].Add($Matches[1])
                }
            }
        }
    }
    $table = @{}
    foreach ($viewId in $seen.Keys) {
        if ($seen[$viewId].Count -eq 1) { $table[$viewId] = @($seen[$viewId])[0] }
    }
    return $table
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
    if (-not (Test-Path -LiteralPath $sourceRoot -PathType Container)) { return @() }

    $privatePatterns = @()
    $mapPath = Join-Path $RepoRoot 'docs/icons/icon-contract-map.json'
    if (Test-Path -LiteralPath $mapPath -PathType Leaf) {
        $map = [System.IO.File]::ReadAllText($mapPath) | ConvertFrom-Json
        if ($map.PSObject.Properties['private']) { $privatePatterns = @($map.private | ForEach-Object { [string]$_.pattern }) }
    }

    $viewGlyphs = Read-ViewGlyphTable -RepoRoot $RepoRoot
    $names = [System.Collections.Generic.SortedSet[string]]::new([System.StringComparer]::Ordinal)
    foreach ($file in Get-ChildItem -LiteralPath $sourceRoot -File -Filter '*.json') {
        $source = [System.IO.File]::ReadAllText($file.FullName) | ConvertFrom-Json
        if (-not $source.PSObject.Properties['elements']) { continue }
        foreach ($element in @($source.elements)) {
            if ($null -eq $element) { continue }
            $drawable = if ($element.PSObject.Properties['glyph']) { [string]$element.glyph } else { '' }
            if ($drawable -eq 'none') { continue }
            if (-not $drawable -and $element.PSObject.Properties['viewId']) {
                $drawable = [string]$viewGlyphs[[string]$element.viewId]
            }
            if ($drawable) { $null = $names.Add($drawable) }
        }
    }

    $drawableDir = Join-Path $RepoRoot 'app_v2/src/main/res/drawable'
    return @($names | Where-Object { Test-HelpGlyphExportable -Name $_ -DrawableDir $drawableDir -PrivatePatterns $privatePatterns })
}
