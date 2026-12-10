<#
.SYNOPSIS
  uiautomator node-tree parsing and display-shape geometry, shared by adb.ps1 and its test suite.

.DESCRIPTION
  Pure functions: no adb call, no device, no writes, no dependency on adb.ps1's own Fail/Invoke-Adb.
  That is the point - the clip-check classification is the non-obvious part of S1847, and it is
  calibrated against recorded dumps by scripts/devtest/adb-clip-check.tests/Run-Tests.ps1, which can
  only dot-source these if they live outside a script that runs verbs on load. Same reason
  lib/find-adb.ps1 exists (S1341) and lib/adb-log-filter.ps1 exists (S1332).

  The resource-id match rule used by `tap-id` is pinned the same way, by
  scripts/devtest/adb-tap-id.tests/Run-Tests.ps1 (S1879).

  Sourced, never executed directly, so it declares no exit codes of its own.
#>
function Remove-InvisibleChars {
    param([AllowNull()][string]$Value)
    if ($null -eq $Value) { return '' }
    return ($Value -replace '[\u200B\u200C\u200D\uFEFF\u00AD]', '')
}

function Add-UiNodes {
    param($Parent, [bool]$AncestorScrollable, $Acc)
    foreach ($child in $Parent.ChildNodes) {
        if ($child.NodeType -ne [System.Xml.XmlNodeType]::Element) { continue }
        $bounds = $child.GetAttribute('bounds')
        $m = [regex]::Match($bounds, '^\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]$')
        if ($m.Success) {
            $nodeText = $child.GetAttribute('text')
            $nodeDesc = $child.GetAttribute('content-desc')
            # A node named ONLY by its resource-id is collected too (S1879). It is invisible to
            # tap-label by construction, and it is exactly what a switch or an icon looks like.
            $nodeId   = $child.GetAttribute('resource-id')
            $isFocused = ($child.GetAttribute('focused') -eq 'true')
            if ($nodeText -or $nodeDesc -or $nodeId -or $isFocused) {
                $x1 = [int]$m.Groups[1].Value; $y1 = [int]$m.Groups[2].Value
                $x2 = [int]$m.Groups[3].Value; $y2 = [int]$m.Groups[4].Value
                $idSep = $nodeId.IndexOf(':id/')
                $Acc.Add([ordered]@{
                    label     = if ($nodeText) { $nodeText } elseif ($nodeDesc) { $nodeDesc } else { '' }
                    source    = if ($nodeText) { 'text' } elseif ($nodeDesc) { 'desc' } elseif ($nodeId) { 'id' } else { 'focused' }
                    # Whether the node carries a HUMAN-READABLE name. clip-check judges only these,
                    # so widening the collection above cannot move its calibrated verdicts.
                    labelled  = [bool]($nodeText -or $nodeDesc)
                    text      = $nodeText
                    desc      = $nodeDesc
                    resId     = $nodeId
                    # The part a layout actually writes. The full value carries the package, and the
                    # debug build's package ends in .debug - a call pinned to it breaks on release.
                    resIdShort = if ($idSep -ge 0) { $nodeId.Substring($idSep + 4) } else { '' }
                    class     = $child.GetAttribute('class')
                    # A node with element children is a container: its box is the group's extent,
                    # not the extent of anything the user can see. clip-check judges leaves only.
                    leaf      = ($child.SelectNodes('node').Count -eq 0)
                    clickable = ($child.GetAttribute('clickable') -eq 'true')
                    enabled   = ($child.GetAttribute('enabled') -ne 'false')
                    checkable = ($child.GetAttribute('checkable') -eq 'true')
                    checked   = ($child.GetAttribute('checked') -eq 'true')
                    selected  = ($child.GetAttribute('selected') -eq 'true')
                    focused   = $isFocused
                    x1 = $x1; y1 = $y1; x2 = $x2; y2 = $y2
                    tapX = [int](($x1 + $x2) / 2); tapY = [int](($y1 + $y2) / 2)
                    scrollAncestor = $AncestorScrollable
                }) | Out-Null
            }
        }
        Add-UiNodes $child ($AncestorScrollable -or ($child.GetAttribute('scrollable') -eq 'true')) $Acc
    }
}

# Turn the JSON of `android layout --full` (Android CLI, S4901) into the uiautomator XML shape the
# parsers above read, so a tree taken by the CLI feeds every tree verb unchanged. The CLI omits a
# whitespace-only text that uiautomator keeps as ' ', which is the one difference measured against a
# back-to-back uiautomator dump of the same screen (84 of 84 labelled nodes, identical bounds).
function Add-AndroidCliLayoutNode {
    param([System.Xml.XmlDocument]$Doc, [System.Xml.XmlElement]$Parent, $Node)
    $el = $Doc.CreateElement('node')
    $interactions = @($Node.interactions | ForEach-Object { "$_".ToUpperInvariant() })
    $states = @()
    if ($Node.PSObject.Properties['states'] -and $null -ne $Node.states) {
        $states = @($Node.states | ForEach-Object { "$_".ToUpperInvariant() })
    }
    $flags = @($interactions + $states)
    $hasProp = { param([string]$Name) ($Node.PSObject.Properties[$Name] -and [bool]$Node.$Name) }
    $isDisabled = ($flags -contains 'DISABLED') -or ($Node.PSObject.Properties['enabled'] -and $Node.enabled -eq $false)
    $attrs = [ordered]@{
        'text'           = "$($Node.text)"
        'resource-id'    = "$($Node.'resource-id')"
        'class'          = "$($Node.class)"
        'content-desc'   = "$($Node.'content-desc')"
        'clickable'      = ($flags -contains 'CLICKABLE' -or (& $hasProp 'clickable')).ToString().ToLowerInvariant()
        'long-clickable' = ($flags -contains 'LONG_CLICKABLE' -or (& $hasProp 'long-clickable')).ToString().ToLowerInvariant()
        'focusable'      = ($flags -contains 'FOCUSABLE' -or (& $hasProp 'focusable')).ToString().ToLowerInvariant()
        'focused'        = ($flags -contains 'FOCUSED' -or (& $hasProp 'focused')).ToString().ToLowerInvariant()
        'checkable'      = ($flags -contains 'CHECKABLE' -or (& $hasProp 'checkable')).ToString().ToLowerInvariant()
        'checked'        = ($flags -contains 'CHECKED' -or (& $hasProp 'checked')).ToString().ToLowerInvariant()
        'selected'       = ($flags -contains 'SELECTED' -or (& $hasProp 'selected')).ToString().ToLowerInvariant()
        'enabled'        = (-not $isDisabled).ToString().ToLowerInvariant()
        'scrollable'     = ($flags -contains 'SCROLLABLE' -or (& $hasProp 'scrollable')).ToString().ToLowerInvariant()
        'bounds'         = "$($Node.bounds)"
    }
    foreach ($k in $attrs.Keys) { $el.SetAttribute($k, $attrs[$k]) }
    $Parent.AppendChild($el) | Out-Null
    foreach ($child in @($Node.children)) {
        if ($null -ne $child) { Add-AndroidCliLayoutNode $Doc $el $child }
    }
}

function ConvertFrom-AndroidCliLayout {
    param([Parameter(Mandatory)][string]$Json)
    $roots = @($Json | ConvertFrom-Json)
    $doc = New-Object System.Xml.XmlDocument
    $doc.AppendChild($doc.CreateXmlDeclaration('1.0', 'UTF-8', 'yes')) | Out-Null
    $hierarchy = $doc.CreateElement('hierarchy')
    $hierarchy.SetAttribute('rotation', '0')
    $doc.AppendChild($hierarchy) | Out-Null
    foreach ($root in $roots) {
        if ($null -ne $root) { Add-AndroidCliLayoutNode $doc $hierarchy $root }
    }
    return $doc.OuterXml
}

function Get-UiNodes {
    param($Tree)
    $acc = New-Object System.Collections.Generic.List[object]
    Add-UiNodes $Tree.DocumentElement $false $acc
    return $acc
}

# Nodes whose resource-id matches, in document order (S1879).
#
# Two forms are accepted because neither alone is usable. The full value is package-qualified, and
# the debug package ends in .debug, so a call written against one build misses on the other; the
# short form is what the layout writes and travels between builds. Default matching is a
# case-insensitive substring - `rowExport` therefore also reaches `rowExportAll`, and -Exact is how
# the caller says the two must not be confused. That confusion IS the failure tap-label exists to
# prevent, so it is the caller's decision to make, not a default to guess at.
#
# Like Get-UiNodes above, the caller wraps the result in @() before reading .Count: a single match
# returned bare is one hashtable, whose .Count is its field count, not 1.
function Select-UiNodesById {
    param($Nodes, [string]$Wanted, [switch]$Exact)
    $hits = New-Object System.Collections.Generic.List[object]
    foreach ($n in $Nodes) {
        if (-not $n.resId) { continue }
        $match = if ($Exact) {
            $n.resId -eq $Wanted -or $n.resIdShort -eq $Wanted
        } else {
            $n.resId.IndexOf($Wanted, [System.StringComparison]::OrdinalIgnoreCase) -ge 0
        }
        if ($match) { $hits.Add($n) | Out-Null }
    }
    return $hits
}

function Select-UiNodeNearLabel {
    param($Nodes, $Hits, [string]$Near, [switch]$Exact)
    $normNear = Remove-InvisibleChars $Near
    if (-not $normNear -or -not $Hits -or $Hits.Count -eq 0) { return $null }
    $labelMatches = @($Nodes | Where-Object {
        if (-not $_.labelled) { return $false }
        $t = Remove-InvisibleChars $_.text
        $d = Remove-InvisibleChars $_.desc
        if ($Exact) { return ($t -ceq $normNear -or $d -ceq $normNear) }
        return ($t -like "*$normNear*" -or $d -like "*$normNear*")
    })
    if ($labelMatches.Count -eq 0) { return $null }

    $bestHit = $null
    $bestTier = [int]::MaxValue
    $bestScore = [double]::MaxValue
    foreach ($hit in $Hits) {
        foreach ($lbl in $labelMatches) {
            $insideHit = ($lbl.x1 -ge $hit.x1 -and $lbl.x2 -le $hit.x2 -and $lbl.y1 -ge $hit.y1 -and $lbl.y2 -le $hit.y2)
            $hitInsideLbl = ($hit.x1 -ge $lbl.x1 -and $hit.x2 -le $lbl.x2 -and $hit.y1 -ge $lbl.y1 -and $hit.y2 -le $lbl.y2)
            $tier = if ($insideHit -or $hitInsideLbl) { 0 } else { 1 }
            $score = [Math]::Abs($hit.tapX - $lbl.tapX) + 4.0 * [Math]::Abs($hit.tapY - $lbl.tapY)
            if ($tier -lt $bestTier -or ($tier -eq $bestTier -and $score -lt $bestScore)) {
                $bestTier = $tier
                $bestScore = $score
                $bestHit = $hit
            }
        }
    }
    return $bestHit
}

# Whether a node shows enough of itself to take a tap at its centre. A list scrolled until a row is
# nearly gone leaves a sliver whose centre rounds onto the first pixel PAST the display edge: measured
# on the 384x384 small-round Wear emulator 2026-10-21, `My notes` sat at [126,383][244,384], the tap
# went to y=384 and landed on nothing, and the walk scored a working screen `failed`. A tap verb treats
# such a node as not visible (exit 8), which is what sends a hunting caller to scroll it into view.
function Test-UiNodeTappable {
    param($Node, [int]$MinExtentPx = 8)
    return (($Node.x2 - $Node.x1) -ge $MinExtentPx) -and (($Node.y2 - $Node.y1) -ge $MinExtentPx)
}

# Decide which corner radius the geometry below may be measured against (S3357). Pure: the caller
# owns every adb call and hands the readings in.
#
# A corner radius wider than half the shorter side describes no shape at all - the four corner arcs
# would have to overlap, and the quadrant boundaries in Get-CornerOverflow cross over, so EVERY
# point on the display lands in all four quadrants and is measured against an arc centre that is
# nowhere near it. Measured 2026-09-20 on the Wear_OS_Small_Round AVD, which reports radius=240 on a
# 384x384 round display (240 is half of 480, the size a different watch has): the whole
# /spec-prerelease-wear walk came back with five OFF-GLASS screens, and every one of them sits
# inside the real glass - the mini-game board is the exact inscribed square. That is the mirror
# image of the S2273 failure: manufacturing release blockers is as bad as missing them.
#
# An impossible reading carries no information, so a square watch display falls back to the same
# assumption the no-data branch already makes - the inscribed circle is the only round shape a
# square glass can have. Anywhere else the reading is refused as untrusted, because there is no
# second source to correct it from and a guessed outline would judge the app against an invented
# screen.
function Resolve-DisplayRadius {
    param([int]$Width, [int]$Height, [int[]]$Radii, [bool]$IsRoundWatch)

    $shorter = [math]::Min($Width, $Height)
    $inscribed = [int][math]::Floor($shorter / 2)

    $reported = 0
    # Equal on every real device seen so far; the maximum is the conservative reading when they
    # differ, because it is the one that shrinks the safe area rather than growing it.
    if ($null -ne $Radii -and $Radii.Count -ge 4) { $reported = ($Radii | Measure-Object -Maximum).Maximum }

    if ($reported -gt 0 -and $reported * 2 -le $shorter) {
        return [ordered]@{
            radius = $reported; trusted = $true; reason = ''
            source = 'dumpsys window displays (mRoundedCorners)'
        }
    }

    if ($reported * 2 -gt $shorter) {
        $note = "the device reports corner radius $reported on a ${Width}x${Height} display, where the widest arc that can exist is $inscribed"
        if ($IsRoundWatch) {
            return [ordered]@{
                radius = $inscribed; trusted = $true; reason = $note
                source = "impossible radius $reported rejected - square watch display, inscribed circle assumed"
            }
        }
        return [ordered]@{ radius = 0; trusted = $false; reason = $note; source = 'unusable rounded-corner data' }
    }

    if ($IsRoundWatch) {
        return [ordered]@{
            radius = $inscribed; trusted = $true; reason = ''
            source = 'watch characteristic + square display - assumed round'
        }
    }
    return [ordered]@{
        radius = 0; trusted = $true; reason = ''
        source = 'no rounded-corner data - treated as a plain rectangle'
    }
}

# How far outside its nearest corner circle a point sits. 0 means the point is not in any corner
# quadrant at all, i.e. it is in the straight-edged middle of the screen and cannot be off-glass.
function Get-CornerOverflow {
    param([double]$Px, [double]$Py, $Shape)
    $r = [double]$Shape.radius
    if ($r -le 0) { return 0.0 }
    $w = [double]$Shape.width
    $h = [double]$Shape.height
    $quadrants = @(
        @{ cx = $r;      cy = $r;      left = $true;  top = $true  },
        @{ cx = $w - $r; cy = $r;      left = $false; top = $true  },
        @{ cx = $w - $r; cy = $h - $r; left = $false; top = $false },
        @{ cx = $r;      cy = $h - $r; left = $true;  top = $false }
    )
    $worst = 0.0
    foreach ($q in $quadrants) {
        $inX = if ($q.left) { $Px -lt $q.cx } else { $Px -gt $q.cx }
        $inY = if ($q.top)  { $Py -lt $q.cy } else { $Py -gt $q.cy }
        if (-not ($inX -and $inY)) { continue }
        $d = [math]::Sqrt([math]::Pow($Px - $q.cx, 2) + [math]::Pow($Py - $q.cy, 2))
        if ($d -gt $worst) { $worst = $d }
    }
    return $worst
}

function Get-BoxOverflow {
    param([double]$X1, [double]$Y1, [double]$X2, [double]$Y2, $Shape)
    $worst = 0.0
    foreach ($p in @(@($X1, $Y1), @($X2, $Y1), @($X1, $Y2), @($X2, $Y2))) {
        $d = Get-CornerOverflow $p[0] $p[1] $Shape
        if ($d -gt $worst) { $worst = $d }
    }
    return $worst
}

# EDGE / CLIPPED / OFF-GLASS - the three classes explained in the header. Returns $null when the
# node sits entirely on the glass, so the caller reports only what actually left it.
function Get-ClipVerdict {
    param($Node, $Shape)
    $r = [double]$Shape.radius
    if ($r -le 0) { return $null }
    $worst = Get-BoxOverflow $Node.x1 $Node.y1 $Node.x2 $Node.y2 $Shape
    if ($worst -le $r) { return $null }
    if ($Node.x1 -le 0 -or $Node.y1 -le 0 -or $Node.x2 -ge $Shape.width -or $Node.y2 -ge $Shape.height) {
        return @{ kind = 'EDGE'; overflow = $worst }
    }
    # Slide the box vertically to the middle of the screen, where the glass is at its widest, and
    # ask whether it fits THERE. If it does, scrolling can reveal it and this frame proves nothing.
    $boxHeight = [double]($Node.y2 - $Node.y1)
    $midTop    = ($Shape.height / 2.0) - ($boxHeight / 2.0)
    $scrolled  = Get-BoxOverflow $Node.x1 $midTop $Node.x2 ($midTop + $boxHeight) $Shape
    if ($Node.scrollAncestor -and $scrolled -le $r) { return @{ kind = 'CLIPPED'; overflow = $worst } }
    return @{ kind = 'OFF-GLASS'; overflow = $worst }
}

# The soft keyboard's own window, read from a `dumpsys window windows` dump (S4290). It takes every
# touch inside its touchable region, so a tap aimed at a node under that region reaches the keys instead.
#
# isVisible is the signal, not mInputShown from `dumpsys input_method`: the window block is already in
# the dump, so one call answers both. A hidden keyboard keeps its block with isVisible=false and prints
# no touchable region at all, which reads back as no rectangles. The plain `dumpsys window` form has the
# isVisible line but not the touchable region, so it cannot place the keyboard - this is why the caller
# asks for `windows`.
#
# The region is parsed from every rectangle on its line, not only the first: a region that Skia splits
# into several pieces must not lose the ones after the first. The block split matches the one
# Test-SecureFocusedWindow uses, so a neighbouring window's region is never read as the keyboard's.
function Get-ImeTouchRegion {
    param([string]$DumpsysWindow)
    $focusMatch = [regex]::Match($DumpsysWindow, 'mCurrentFocus=Window\{(\w+)\s+u\d+\s+([^}\s]+)\}')
    $focusHash = if ($focusMatch.Success) { $focusMatch.Groups[1].Value } else { '' }
    $focusName = if ($focusMatch.Success) { $focusMatch.Groups[2].Value } else { '' }

    $windows = New-Object System.Collections.Generic.List[object]
    $focusIdx = [int]::MaxValue
    $imeWindow = $null
    $blocks = [regex]::Matches($DumpsysWindow, '(?ms)^\s*Window #(\d+)\s+(Window\{(\w+)\s+u\d+\s+([^}\s]+)\}:?.*?)(?=^\s*Window #\d+\s+Window\{|\z)')
    foreach ($m in $blocks) {
        $winIdx = [int]$m.Groups[1].Value
        $body = $m.Groups[2].Value
        $hash = $m.Groups[3].Value
        $name = $m.Groups[4].Value
        if ($focusHash -and ($hash -eq $focusHash -or $name -eq $focusName)) {
            if ($winIdx -lt $focusIdx) { $focusIdx = $winIdx }
        }
        if ($name -eq 'InputMethod' -and $null -eq $imeWindow) {
            $imeWindow = [pscustomobject]@{ Index = $winIdx; Body = $body }
        }
    }
    if ($null -eq $imeWindow) { return [ordered]@{ visible = $false; package = ''; rects = @() } }
    $block = $imeWindow.Body
    $visible = [bool]($block -match '(?m)^\s*isVisible=true\s*$')
    $offScreen = [bool]($block -match '(?m)^\s*isOnScreen=false\s*$')
    $noSurface = [bool]($block -match '(?m)^\s*mHasSurface=false\s*$')
    if (-not $visible -or $offScreen -or $noSurface) {
        return [ordered]@{ visible = $false; package = ''; rects = @() }
    }
    if ($focusIdx -lt $imeWindow.Index) {
        return [ordered]@{ visible = $false; package = ''; rects = @() }
    }
    $pkg = [regex]::Match($block, '(?m)\bpackage=(\S+)').Groups[1].Value
    # A plain array: a List handed into the ordered literal below fails with "Argument types do not match".
    $rects = @()
    $region = [regex]::Match($block, '(?m)^\s*touchable region=(.*?)\s*$')
    if ($region.Success) {
        foreach ($r in [regex]::Matches($region.Groups[1].Value, '\((-?\d+),(-?\d+),(-?\d+),(-?\d+)\)')) {
            $rects += ,([ordered]@{
                x1 = [int]$r.Groups[1].Value; y1 = [int]$r.Groups[2].Value
                x2 = [int]$r.Groups[3].Value; y2 = [int]$r.Groups[4].Value
            })
        }
    }
    return [ordered]@{ visible = $true; package = $pkg; rects = $rects }
}

# Right and bottom edges are exclusive, as Skia's region and Android's Rect both define them: a point
# on x2 or y2 lies outside the keyboard, and a tap there reaches the node it names.
function Test-PointUnderImeRegion {
    param([int]$X, [int]$Y, $Region)
    if (-not $Region.visible) { return $false }
    foreach ($r in $Region.rects) {
        if ($X -ge $r.x1 -and $X -lt $r.x2 -and $Y -ge $r.y1 -and $Y -lt $r.y2) { return $true }
    }
    return $false
}
