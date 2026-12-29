<#
.SYNOPSIS
    S0815 Phase 04 - icon inventory / asset / legend drift gate.

.DESCRIPTION
    One gate that proves the generated icon documentation tree is internally
    consistent and up to date with docs/icons/icon-inventory.json. Checks:

      1. Settings-source freshness (pure PS) - scan source
         app_v2/src/main/res/layout/fragment_settings_*.xml for the same
         settings icon/title pairs that IconInventoryExportTest exports
         (csh_icon/csh_title, str_icon/str_title, ssr_icon/ssr_title), then
         compare that source-derived subset against the committed
         settings-header/settings-row subset in docs/icons/icon-inventory.json.
         This catches silent settings drift without the JVM export test.
      2. Asset coverage (pure PS) - for every inventory entry:
           assetFormat=vector && public   -> docs/icons/svg/<drawable>.svg MUST exist
           assetFormat=raster && public   -> docs/icons/svg/<drawable>.png MUST exist
           assetFormat=framework          -> NO svg may exist (android.R.drawable.*
                                             has no local asset)
         and every glyph the in-app help pages draw (scripts/docs/lib/help-glyphs.ps1)
         MUST have its svg.
      3. Orphan assets (pure PS) - every docs/icons/svg/*.svg MUST map back to a
         vector && public inventory drawable or a help page glyph, so a stale svg
         left after an icon was removed or made private is caught.
      4. Legend freshness (pure PS) - re-render the trilingual legend to a temp dir
         via render-icon-legend.ps1 -OutDir <temp> and byte-diff each committed
         docs/ICON_LEGEND*.md. Any drift fails with a "re-run the renderer" hint.
      5. Cross-locale parity (pure PS) - the three legend files must carry the same
         number of table data rows and the same ordered sequence of icon cells
         (svg src basename, or a framework "system icon" marker). Modelled on the
         positional-signature compare in assert-howto-settings-paths.ps1, so a row
         added / removed / reordered / repointed in one language only is caught.
      6. Inventory freshness (opt-in, heavy) - only with -IncludeExportTest: run the
         Robolectric IconInventoryExportTest in assert mode to prove the committed
         inventory still matches the live app registries. Without the flag it prints
         a one-line advisory and does NOT fail - the unit-test source set may not
         compile on a dirty dev tree (unrelated WIP), so the JVM check is CI/opt-in.

    Checks 1-5 are pure text/file analysis (no JVM/gradle) so a doc edit stays
    fast. Run with -Gate from post-change.ps1; the switch is cosmetic so the call
    site reads intentionally.

    -RegenerateInventory (S1402) runs the same export test in generate mode and
    rewrites docs/icons/icon-inventory.json, then exits without running checks
    1-5: it is the fix the freshness failure names, and before it existed the only
    route was a bare gradlew call, which takes no lock at all (Rule 23).

    That branch holds TWO domains, and for two different resources (S2615). The
    gradle run takes Build.Phone, as it always did. The rewrite lands in docs/,
    which the domain table assigns to Code.Scripts - a domain this script did not
    take until S2615, so a sibling correctly queued for docs/ by enter-code-lock.ps1
    was overwritten by this regeneration walking past the queue. The code domain is
    taken AFTER the build one because acquisition follows the domains' declared rank
    (Build.Phone 1, Code.Scripts 5) and the reverse direction is refused outright.
    Checks 1-5 take neither: they write nothing, and .\a.ps1 fg runs its gate
    children concurrently.

    Exit codes:
      0 - every enforced check passed, or the inventory was regenerated.
      1 - a check failed.
      2 - regeneration could not run (gradle returned non-zero); or (S4934, CHECK-VERDICT rule 13)
          a -RegenerateInventory or -IncludeExportTest run ended green while
          IconInventoryExportTest wrote no fresh report, executed nothing or was skipped. Both
          branches put `run=N skipped=M` on the verdict line.
      4 - Code.Scripts is held by another session: nothing was written, the place in
          the queue is held, wait for the turn in the background and rerun.
#>
param(
    [switch] $Gate,
    [switch] $IncludeExportTest,
    [switch] $RegenerateInventory,
    [string] $RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path,
    [int] $TimeoutSeconds = 600
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } }; function Read-FmsFileDoLines { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllLines($Path,$Encoding) } else { [IO.File]::ReadAllLines($Path) } } }

$ErrorActionPreference = 'Stop'
. (Join-Path $RepoRoot "scripts/utils/agent-lock.ps1")
. (Join-Path $RepoRoot "scripts/utils/code-lock-scope.ps1")
. (Join-Path $RepoRoot "scripts/utils/filedo-cli.ps1")
. (Join-Path $RepoRoot "scripts/utils/process-timeout.ps1")
. (Join-Path $RepoRoot "scripts/builders/gradle-run-verdict.ps1")
. (Join-Path $PSScriptRoot "../docs/lib/help-glyphs.ps1")

$invPath = Join-Path $RepoRoot 'docs/icons/icon-inventory.json'
$svgDir  = Join-Path $RepoRoot 'docs/icons/svg'
$renderer = Join-Path $RepoRoot 'scripts/docs/render-icon-legend.ps1'
$legendFiles = [ordered]@{ en = 'ICON_LEGEND.md'; ru = 'ICON_LEGEND-ru.md'; uk = 'ICON_LEGEND-uk.md' }
$resBase = Join-Path $RepoRoot 'app_v2/src/main/res'
$layoutDir = Join-Path $resBase 'layout'
$drawableDirs = @(Get-FmsFileDoChildItem -Path $resBase -Directory | Where-Object { $_.Name -like 'drawable*' })
$androidNs = 'http://schemas.android.com/apk/res/android'
$appNs = 'http://schemas.android.com/apk/res-auto'
$settingsSurfaces = @('settings-header', 'settings-row')
$vrDrawable = 'ic_vr_headset'

if (-not (Test-FmsFileDoPath $invPath))  { Write-Host "icon-inventory-sync: inventory not found: $invPath" -ForegroundColor Red; Write-Host 'assert-icon-inventory-sync: FAIL (see the findings above)'; exit 1 }
if (-not (Test-FmsFileDoPath $renderer)) { Write-Host "icon-inventory-sync: renderer not found: $renderer" -ForegroundColor Red; Write-Host 'assert-icon-inventory-sync: FAIL (see the findings above)'; exit 1 }

$failures = New-Object System.Collections.Generic.List[string]
function Add-Fail([string] $stage, [string] $msg) { [void]$failures.Add("[$stage] $msg") }

$inventory = Get-FmsFileDoContent $invPath -Raw | ConvertFrom-Json

function Get-RefName([string] $rawValue) {
    if ([string]::IsNullOrWhiteSpace($rawValue)) { return $null }
    if ($rawValue -match '^@\+?id/(?<name>[^/]+)$') { return $matches['name'] }
    if ($rawValue -match '^@id/(?<name>[^/]+)$') { return $matches['name'] }
    if ($rawValue -match '^@string/(?<name>[^/]+)$') { return $matches['name'] }
    if ($rawValue -match '^@drawable/(?<name>[^/]+)$') { return $matches['name'] }
    if ($rawValue -match '^@android:drawable/(?<name>[^/]+)$') { return $matches['name'] }
    return $null
}

function Get-AssetFormat([string] $rawIconRef, [string] $drawableName, [hashtable] $drawableExistsMap) {
    if ($rawIconRef -like '@android:drawable/*') { return 'framework' }
    foreach ($dir in $drawableDirs) {
        if ($drawableExistsMap[(Join-Path $dir.FullName "$drawableName.xml")]) { return 'vector' }
    }
    foreach ($ext in @('png', 'webp', 'jpg', 'jpeg')) {
        foreach ($dir in $drawableDirs) {
            if ($drawableExistsMap[(Join-Path $dir.FullName "$drawableName.$ext")]) { return 'raster' }
        }
    }
    return 'vector'
}

function New-SettingsInventoryEntry(
    [System.Xml.XmlNode] $Node,
    [string] $IconAttr,
    [string] $TitleAttr,
    [string] $Surface,
    [hashtable] $DrawableExistsMap
) {
    $rawIcon = $Node.GetAttribute($IconAttr, $appNs)
    $drawable = Get-RefName $rawIcon
    if ([string]::IsNullOrWhiteSpace($drawable)) { return $null }

    $viewId = Get-RefName ($Node.GetAttribute('id', $androidNs))
    $titleName = Get-RefName ($Node.GetAttribute($TitleAttr, $appNs))
    $feature = if ($titleName) { $titleName } elseif ($viewId) { $viewId } else { $IconAttr }
    $key = if ($viewId) { $viewId } else { $feature }

    [pscustomobject][ordered]@{
        surface = $Surface
        key = $key
        feature = $feature
        drawable = $drawable
        assetFormat = Get-AssetFormat -rawIconRef $rawIcon -drawableName $drawable -drawableExistsMap $DrawableExistsMap
        public = ($drawable -ne $vrDrawable)
    }
}

function Get-SettingsSourceEntries() {
    $entries = New-Object System.Collections.Generic.List[object]
    if (-not (Test-FmsFileDoPath $layoutDir)) { return @() }

    $layoutFiles = @(Get-FmsFileDoChildItem -Path $layoutDir -Filter 'fragment_settings_*.xml' -File | Sort-Object Name)
    $rawItems = New-Object System.Collections.Generic.List[object]
    $candidatePaths = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
    $surfaceSpecs = @(
        @{ icon = 'csh_icon'; title = 'csh_title'; surface = 'settings-header' }
        @{ icon = 'str_icon'; title = 'str_title'; surface = 'settings-row' }
        @{ icon = 'ssr_icon'; title = 'ssr_title'; surface = 'settings-row' }
    )
    foreach ($layoutFile in $layoutFiles) {
        $doc = New-Object System.Xml.XmlDocument
        $doc.Load($layoutFile.FullName)
        foreach ($node in $doc.SelectNodes('descendant-or-self::*')) {
            if ($node.NodeType -ne [System.Xml.XmlNodeType]::Element) { continue }
            foreach ($spec in $surfaceSpecs) {
                $rawIcon = $node.GetAttribute($spec.icon, $appNs)
                $drawable = Get-RefName $rawIcon
                if ([string]::IsNullOrWhiteSpace($drawable)) { continue }
                [void]$rawItems.Add([pscustomobject]@{ Node = $node; Spec = $spec })
                if ($rawIcon -notlike '@android:drawable/*') {
                    foreach ($dir in $drawableDirs) {
                        foreach ($ext in 'xml', 'png', 'webp', 'jpg', 'jpeg') {
                            [void]$candidatePaths.Add((Join-Path $dir.FullName "$drawable.$ext"))
                        }
                    }
                }
            }
        }
    }
    $drawableExistsMap = @{}
    if ($candidatePaths.Count -gt 0) {
        $candArr = @($candidatePaths)
        $candVerdicts = @(Test-FmsFileDoPath -LiteralPath $candArr)
        for ($i = 0; $i -lt $candArr.Count; $i++) { $drawableExistsMap[$candArr[$i]] = $candVerdicts[$i] }
    }
    foreach ($item in $rawItems) {
        $entry = New-SettingsInventoryEntry -Node $item.Node -IconAttr $item.Spec.icon -TitleAttr $item.Spec.title -Surface $item.Spec.surface -DrawableExistsMap $drawableExistsMap
        if ($null -ne $entry) {
            [void]$entries.Add($entry)
        }
    }

    return @($entries.ToArray())
}

function Get-EntrySignature($entry) {
    $isPublic = if ($entry.public) { 'true' } else { 'false' }
    return "$($entry.surface)|$($entry.key)|$($entry.feature)|$($entry.drawable)|$($entry.assetFormat)|$isPublic"
}

$inventorySettings = @(
    $inventory |
        Where-Object { $_.surface -in $settingsSurfaces } |
        ForEach-Object { Get-EntrySignature $_ } |
        Sort-Object -Unique
)
$sourceSettings = @(
    Get-SettingsSourceEntries |
        ForEach-Object { Get-EntrySignature $_ } |
        Sort-Object -Unique
)

$missingSettings = @($sourceSettings | Where-Object { $_ -notin $inventorySettings })
$staleSettings = @($inventorySettings | Where-Object { $_ -notin $sourceSettings })
if ($missingSettings.Count -gt 0 -or $staleSettings.Count -gt 0) {
    # The remedy is named as a runnable command, not as a mechanism: "regenerate via the export test
    # in generate mode" reads as an invitation to call gradlew bare, which takes no BUILD.LOCK and so
    # violates Rule 23. -RegenerateInventory below does the same run under the lock (S1194).
    if ($missingSettings.Count -gt 0) {
        Add-Fail 'settings-source-fresh' "inventory missing source entry '$($missingSettings[0])' - run: pwsh -NoProfile -File scripts/quality/assert-icon-inventory-sync.ps1 -RegenerateInventory"
    }
    if ($staleSettings.Count -gt 0) {
        Add-Fail 'settings-source-fresh' "inventory still carries stale settings entry '$($staleSettings[0])' - run: pwsh -NoProfile -File scripts/quality/assert-icon-inventory-sync.ps1 -RegenerateInventory"
    }
}

# Distinct drawable buckets. A drawable is reused across many entries (e.g. one
# feature per surface), so dedup to distinct names before comparing against assets.
$helpGlyphs = @(Get-HelpGlyphDrawables -RepoRoot $RepoRoot)
$expectedSvg = @(@(@($inventory | Where-Object { $_.assetFormat -eq 'vector' -and $_.public }) | ForEach-Object { $_.drawable }) + $helpGlyphs | Sort-Object -Unique)
$expectedPng = @(@($inventory | Where-Object { $_.assetFormat -eq 'raster' -and $_.public }) | ForEach-Object { $_.drawable } | Sort-Object -Unique)
$frameworkSet = @(@($inventory | Where-Object { $_.assetFormat -eq 'framework' }) | ForEach-Object { $_.drawable } | Sort-Object -Unique)

# --- Check 2: asset coverage (one batched FileDO existence check) ------------
$assetCheckPaths = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
foreach ($d in $expectedSvg) { [void]$assetCheckPaths.Add((Join-Path $svgDir "$d.svg")) }
foreach ($d in $expectedPng) { [void]$assetCheckPaths.Add((Join-Path $svgDir "$d.png")) }
foreach ($d in $frameworkSet) { [void]$assetCheckPaths.Add((Join-Path $svgDir "$d.svg")) }
$assetExistsMap = @{}
if ($assetCheckPaths.Count -gt 0) {
    $assetArr = @($assetCheckPaths)
    $assetVerdicts = @(Test-FmsFileDoPath -LiteralPath $assetArr)
    for ($i = 0; $i -lt $assetArr.Count; $i++) { $assetExistsMap[$assetArr[$i]] = $assetVerdicts[$i] }
}
foreach ($d in $expectedSvg) {
    if (-not $assetExistsMap[(Join-Path $svgDir "$d.svg")]) {
        Add-Fail 'asset-coverage' "public inventory icon or help glyph '$d' has no docs/icons/svg/$d.svg - run: pwsh -NoProfile -File scripts/docs/export-icon-svgs.ps1, then scripts/docs/help/generate-help-pages.ps1"
    }
}
foreach ($d in $expectedPng) {
    if (-not $assetExistsMap[(Join-Path $svgDir "$d.png")]) {
        Add-Fail 'asset-coverage' "raster&&public icon '$d' has no docs/icons/svg/$d.png - run: pwsh -NoProfile -File scripts/docs/export-icon-svgs.ps1"
    }
}
foreach ($d in $frameworkSet) {
    if ($assetExistsMap[(Join-Path $svgDir "$d.svg")]) {
        Add-Fail 'asset-coverage' "framework icon '$d' must NOT have an svg but docs/icons/svg/$d.svg exists (framework icons are android.R.drawable.*, no local asset)"
    }
}

# --- Check 3: orphan svg assets ----------------------------------------------
$onDiskSvg = @(Get-FmsFileDoChildItem -LiteralPath $svgDir -Filter '*.svg' -File -ErrorAction SilentlyContinue | ForEach-Object { $_.BaseName })
foreach ($s in $onDiskSvg) {
    if ($s -notin $expectedSvg) {
        Add-Fail 'orphan-asset' "docs/icons/svg/$s.svg has no vector&&public inventory drawable and no help page draws it (stale) - re-run: pwsh -NoProfile -File scripts/docs/export-icon-svgs.ps1"
    }
}

# --- Check 4: legend freshness (re-render to temp + byte-diff) -----------------
$tmp = Join-Path $RepoRoot 'temp/_icon_legend_gate'
if (Test-FmsFileDoPath $tmp) { Remove-FmsFileDoItem -Path $tmp -Permanent }
New-FmsFileDoItem -ItemType Directory -Force -Path $tmp | Out-Null
try {
    $renderExit = 1
    try {
        # Suppress the renderer's own Write-Host/Warning chatter (streams 3-6); keep
        # errors (2) visible. A terminating render error propagates to the catch.
        & $renderer -RepoRoot $RepoRoot -OutDir $tmp 3>$null 4>$null 5>$null 6>$null | Out-Null
        $renderExit = if ($LASTEXITCODE) { [int]$LASTEXITCODE } else { 0 }
    }
    catch {
        Add-Fail 'legend-fresh' "renderer threw: $($_.Exception.Message)"
    }
    if ($renderExit -ne 0) {
        Add-Fail 'legend-fresh' 'render-icon-legend.ps1 returned non-zero'
    }
    else {
        $legendCheckPaths = @(foreach ($f in $legendFiles.Values) {
                Join-Path $RepoRoot "docs/$f"
                Join-Path $tmp $f
            })
        $legendExists = @(Test-FmsFileDoPath -LiteralPath $legendCheckPaths)
        $li = 0
        foreach ($f in $legendFiles.Values) {
            $committed = $legendCheckPaths[$li]
            $fresh     = $legendCheckPaths[$li + 1]
            $cOk       = $legendExists[$li]
            $fOk       = $legendExists[$li + 1]
            $li += 2
            if (-not $cOk) {
                Add-Fail 'legend-fresh' "committed docs/$f is missing - run: pwsh -NoProfile -File scripts/docs/render-icon-legend.ps1"
            }
            elseif (-not $fOk) {
                Add-Fail 'legend-fresh' "renderer did not produce $f"
            }
            elseif ((Read-FmsFileDoText ($committed)) -ne (Read-FmsFileDoText ($fresh))) {
                Add-Fail 'legend-fresh' "docs/$f is stale - run: pwsh -NoProfile -File scripts/docs/render-icon-legend.ps1"
            }
        }
    }
}
finally {
    if (Test-FmsFileDoPath $tmp) { Remove-FmsFileDoItem -Path $tmp -Permanent }
}

# --- Check 5: cross-locale parity (positional signature compare) --------------
# Row signature is locale-independent: 'svg:<drawable>' for an icon row, 'sys' for
# a framework/system-icon row. Header + separator table lines are excluded so only
# the cell TEXT differs by locale, never the structure.
function Get-LegendRowSignatures([string] $path) {
    $lines  = @(Read-FmsFileDoLines ($path) ([System.Text.Encoding]::UTF8))
    $sepIdx = New-Object 'System.Collections.Generic.HashSet[int]'
    for ($i = 0; $i -lt $lines.Count; $i++) {
        # A separator is a pipe row made only of dashes/colons/spaces (e.g. |---|---|).
        if ($lines[$i] -match '^\|[\s:\-\|]+$' -and $lines[$i].Contains('-')) { [void]$sepIdx.Add($i) }
    }
    $headerIdx = New-Object 'System.Collections.Generic.HashSet[int]'
    foreach ($s in $sepIdx) { if ($s -ge 1) { [void]$headerIdx.Add($s - 1) } }  # header is the row above its separator

    $sigs = New-Object System.Collections.Generic.List[string]
    for ($i = 0; $i -lt $lines.Count; $i++) {
        if ($lines[$i] -notmatch '^\|') { continue }
        if ($sepIdx.Contains($i) -or $headerIdx.Contains($i)) { continue }
        $m = [regex]::Match($lines[$i], 'src="icons/svg/([^"]+)\.svg"')
        if ($m.Success) { $sigs.Add('svg:' + $m.Groups[1].Value) } else { $sigs.Add('sys') }
    }
    return , $sigs
}

$sigs = @{}
$parityReadable = $true
$parityKeys = @($legendFiles.Keys)
$parityPaths = @($parityKeys | ForEach-Object { Join-Path $RepoRoot "docs/$($legendFiles[$_])" })
$parityExists = @(Test-FmsFileDoPath -LiteralPath $parityPaths)
for ($i = 0; $i -lt $parityKeys.Count; $i++) {
    $loc = $parityKeys[$i]
    $p = $parityPaths[$i]
    if (-not $parityExists[$i]) { Add-Fail 'locale-parity' "missing legend file: docs/$($legendFiles[$loc])"; $parityReadable = $false; continue }
    $sigs[$loc] = Get-LegendRowSignatures $p
}
if ($parityReadable) {
    $cEn = $sigs['en'].Count; $cRu = $sigs['ru'].Count; $cUk = $sigs['uk'].Count
    if (-not ($cEn -eq $cRu -and $cEn -eq $cUk)) {
        Add-Fail 'locale-parity' "data-row counts differ - en=$cEn ru=$cRu uk=$cUk (re-run render-icon-legend.ps1)"
    }
    else {
        for ($i = 0; $i -lt $cEn; $i++) {
            if (-not ($sigs['en'][$i] -ceq $sigs['ru'][$i] -and $sigs['en'][$i] -ceq $sigs['uk'][$i])) {
                # First mismatch is enough: a reorder shifts every following row, so
                # listing them all would be noise. Point at the diverging row only.
                Add-Fail 'locale-parity' "row #$($i + 1) icon mismatch - en='$($sigs['en'][$i])' ru='$($sigs['ru'][$i])' uk='$($sigs['uk'][$i])' (re-run render-icon-legend.ps1)"
                break
            }
        }
    }
}

# CHECK-VERDICT rule 13: counts of the export test, read only from a report the run that started at
# $Since wrote. The filtered run's report directory is not fixed (S1946), so both are looked at.
function Get-ExportTestCount([datetime] $Since) {
    $reports = @(foreach ($dir in 'testStandardDebugUnitTest-filtered', 'testStandardDebugUnitTest') {
            Get-FmsFileDoChildItem -Path (Join-Path $RepoRoot "app_v2/build/test-results/$dir") -Filter '*IconInventoryExportTest.xml' -File -ErrorAction SilentlyContinue |
                Where-Object { $_.LastWriteTime -ge $Since }
        })
    return Get-JUnitRunCount -ReportPath @($reports | ForEach-Object { $_.FullName })
}
$exportCounts = ''

# --- Check 6: inventory-vs-source freshness (opt-in, JVM) ----------------------
$gradleScript = if ($IsWindows -ne $false) { 'gradlew.bat' } else { 'gradlew' }
$gradlew = Join-Path $RepoRoot $gradleScript
if ($RegenerateInventory) {
    # S1402: the freshness check names the fix (-Dicon.inventory.generate=true) but nothing here could
    # run it, so the only route was a bare gradlew call - which Rule 23 forbids because it takes no
    # BUILD.LOCK. The regeneration belongs to the gate that detects the staleness.
    Enter-BuildLockOrExit -Reason "assert-icon-inventory-sync.ps1 (IconInventoryExportTest, generate mode)" -Domain Build.Phone
    $codeScope = $null
    Push-Location $RepoRoot
    try {
        # S2615: the test writes $invPath, so the write needs that path's code domain as well as the
        # build one. Inside this try because `exit 4` still runs a finally - a refusal here must not
        # walk out of the script holding Build.Phone.
        $codeScope = Enter-CodeLockOrExit -Path @($invPath) `
            -Reason "assert-icon-inventory-sync.ps1 -RegenerateInventory (rewrites docs/icons/icon-inventory.json)"
        $runStart = Get-Date
        # --rerun: an up-to-date task would run no test and leave the inventory unwritten (S4934).
        $run = Invoke-ProcessWithTimeout -FilePath $gradlew -WorkingDirectory $RepoRoot `
            -ArgumentList @(':app_v2:testStandardDebugUnitTest', '--tests', '*IconInventoryExportTest', '--rerun', '-Dicon.inventory.generate=true') `
            -TimeoutSeconds $TimeoutSeconds
        $genExit = if ($run.TimedOut) { 2 } else { $run.ExitCode }
        $timedOut = $run.TimedOut
    }
    finally {
        Pop-Location
        Exit-CodeLockScope -Scope $codeScope
        Exit-AgentLock -Name 'Build' -Domains @('Build.Phone')
    }
    if ($timedOut) {
        Write-Error "assert-icon-inventory-sync: regeneration run timed out after ${TimeoutSeconds}s (exit 2)" -ErrorAction Continue
        Write-Host 'assert-icon-inventory-sync: COULD NOT VERIFY (see the error above)'
        exit 2
    }
    if ($genExit -ne 0) {
        Write-Error "assert-icon-inventory-sync: regeneration run failed (gradle exit $genExit)" -ErrorAction Continue
        Write-Host 'assert-icon-inventory-sync: COULD NOT VERIFY (see the error above)'
        exit 2
    }
    $counts = Get-ExportTestCount -Since $runStart
    $countText = "run=$($counts.Run) skipped=$($counts.Skipped)"
    if ($counts.Run -lt 1 -or $counts.Skipped -gt 0) {
        Write-Host "assert-icon-inventory-sync: COULD NOT VERIFY ($countText - IconInventoryExportTest did not run, so nothing was regenerated)" -ForegroundColor Yellow
        exit 2
    }
    Write-Host 'icon-inventory-sync: docs/icons/icon-inventory.json regenerated - review and commit it.' -ForegroundColor Green
    Write-Host "assert-icon-inventory-sync: PASS (inventory regenerated, $countText)" -ForegroundColor Green
    exit 0
}

if ($IncludeExportTest) {
    Enter-BuildLockOrExit -Reason "assert-icon-inventory-sync.ps1 (IconInventoryExportTest)" -Domain Build.Phone
    Push-Location $RepoRoot
    try {
        $runStart = Get-Date
        $run = Invoke-ProcessWithTimeout -FilePath $gradlew -WorkingDirectory $RepoRoot `
            -ArgumentList @(':app_v2:testStandardDebugUnitTest', '--tests', '*IconInventoryExportTest', '--rerun') `
            -TimeoutSeconds $TimeoutSeconds
        $testExit = if ($run.TimedOut) { 2 } else { $run.ExitCode }
        $timedOut = $run.TimedOut
    }
    finally { Pop-Location; Exit-AgentLock -Name 'Build' -Domains @('Build.Phone') }
    if ($timedOut) {
        Add-Fail 'inventory-fresh' "IconInventoryExportTest timed out after ${TimeoutSeconds}s"
    }
    elseif ($testExit -ne 0) {
        Add-Fail 'inventory-fresh' 'committed docs/icons/icon-inventory.json differs from the live app registries - run: pwsh -NoProfile -File scripts/quality/assert-icon-inventory-sync.ps1 -RegenerateInventory'
    }
    if (-not $timedOut) {
        $counts = Get-ExportTestCount -Since $runStart
        $exportCounts = " Export test run=$($counts.Run) skipped=$($counts.Skipped)."
        # A green task over a test that did not run proves nothing; a red one is already a finding.
        if ($testExit -eq 0 -and ($counts.Run -lt 1 -or $counts.Skipped -gt 0) -and $failures.Count -eq 0) {
            Write-Host "assert-icon-inventory-sync: COULD NOT VERIFY (run=$($counts.Run) skipped=$($counts.Skipped) - IconInventoryExportTest did not run)" -ForegroundColor Yellow
            exit 2
        }
    }
}
else {
    Write-Host 'icon-inventory-sync: inventory-vs-source freshness skipped (pass -IncludeExportTest / enforced in CI)' -ForegroundColor DarkGray
}

# --- Verdict ------------------------------------------------------------------
if ($failures.Count -gt 0) {
    Write-Host "assert-icon-inventory-sync: FAIL ($($failures.Count) issue(s))" -ForegroundColor Red
    $failures | ForEach-Object { Write-Host "  $_" }
    exit 1
}

Write-Host "assert-icon-inventory-sync: PASS - $($expectedSvg.Count) vector svg(s) present, no orphans, legend fresh, locales in parity.$exportCounts" -ForegroundColor Green
exit 0
