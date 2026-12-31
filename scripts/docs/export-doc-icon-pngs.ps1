<#
.SYNOPSIS
    S0889 - export the docs/site icon assets (SVG + PNG) for every drawable named in
    docs/icons/doc-icon-map.json.

.DESCRIPTION
    The doc-icon map (owner decision 2026-07-03: nearest app drawable for every emoji
    slot) names the drawables the docs and landing pages need - a superset of the 58
    public inventory icons (adds ic_profile_*, ic_play, ic_folder, ..). For each DISTINCT
    drawable this emits, under docs/icons/doc/:
      - <drawable>.svg : colour-neutral (fill="currentColor"), for the landing pages that
        inline the SVG so it themes with light/dark (owner pick).
      - <drawable>.png : a baked-colour raster (default #24292e) at 2x, for the markdown
        surfaces that embed via <img> (owner: "turn it into png to show on site").
    Conversion reuses the shared VectorDrawable->SVG lib (same path as the S0815 exporter);
    rasterization is one resvg-py batch (scripts/docs/lib/rasterize_svgs.py, .venv;
    provisioning: scripts/docs/lib/requirements.txt).

    Generated tree - never hand-edited. Deterministic: a re-run is byte-identical when the
    map and sources are unchanged. Stale assets (a drawable dropped from the map) are pruned.

    Exit codes: 0 = complete asset set on disk; 1 = map or venv python absent, a mapped drawable
    has no source XML or cannot be converted, the rasterizer failed, or the set on disk is
    partial after the run;
    4 = Code.Scripts is held by another session, so nothing was written or pruned - the place in
    the queue is held, wait for the turn and rerun.
#>
param(
    [string] $RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path,
    [string] $Color = '#24292e',
    [int]    $PngWidth = 96
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot 'lib/vectordrawable-svg.ps1')
. (Join-Path $PSScriptRoot '../utils/code-lock-scope.ps1')
. (Join-Path $PSScriptRoot '../utils/filedo-cli.ps1')

$mapPath     = Join-Path $RepoRoot 'docs/icons/doc-icon-map.json'
$drawableDir = Join-Path $RepoRoot 'app_v2/src/main/res/drawable'
$outDir      = Join-Path $RepoRoot 'docs/icons/doc'
$python      = Join-Path $RepoRoot '.venv/Scripts/python.exe'
$rasterizer  = Join-Path $PSScriptRoot 'lib/rasterize_svgs.py'

if (-not (Test-FmsFileDoPath -LiteralPath $mapPath)) { Write-Host "ERROR: map not found: $mapPath"; exit 1 }
if (-not (Test-FmsFileDoPath -LiteralPath $python))  { Write-Host "ERROR: venv python not found: $python"; exit 1 }

$map = Get-FmsFileDoContent -LiteralPath $mapPath -Raw | ConvertFrom-Json

# Collect every distinct drawable named anywhere in the map.
$names = New-Object System.Collections.Generic.HashSet[string]
# Every section, not a named list (S3442): a section added to the map gets its assets without an edit here.
foreach ($sec in $map.PSObject.Properties) {
    if ($sec.Name -like '_*') { continue }
    if ($sec.Value -is [System.Array]) { foreach ($c in $sec.Value) { [void]$names.Add($c.drawable) } }
    else { foreach ($p in $sec.Value.PSObject.Properties) { [void]$names.Add($p.Value) } }
}
$distinct = @($names) | Sort-Object

$utf8 = [System.Text.UTF8Encoding]::new($false)

$expected = New-Object System.Collections.Generic.HashSet[string]
$missing  = New-Object System.Collections.Generic.List[string]
$skipped  = New-Object System.Collections.Generic.List[string]
$jobs     = New-Object System.Collections.Generic.List[object]
$emitted  = 0
$pruned   = 0

# S2615: the SVG write, the rasterizer batch that completes each pair, and the prune are ONE window.
# Splitting them is what the S1956 partial-set check already guards against inside one run - a
# sibling writing the same tree between them produces the same half-exported state from outside.
$codeScope = $null
try {
    $codeScope = Enter-CodeLockOrExit -Path @($outDir) -Reason 'export-doc-icon-pngs.ps1 (docs/icons/doc)'
    $null = New-FmsFileDoItem -ItemType Directory -Force -Path $outDir

    foreach ($name in $distinct) {
        $src = Join-Path $drawableDir ($name + '.xml')
        if (-not (Test-FmsFileDoPath -LiteralPath $src)) {
            $missing.Add($name)
            continue
        }
        $result = Convert-VectorToSvg $src
        if ($result.Skip) {
            Write-Warning ('skip ' + $name + '.xml - ' + $result.Skip)
            $skipped.Add($name + ' - ' + $result.Skip)
            continue
        }
        $svgPath = Join-Path $outDir ($name + '.svg')
        $pngPath = Join-Path $outDir ($name + '.png')
        (Write-FmsFileDoText ($svgPath) ($result.Svg) ($utf8))
        [void]$expected.Add($name + '.svg')
        [void]$expected.Add($name + '.png')
        $jobs.Add([ordered]@{ svg = $svgPath; png = $pngPath; width = $PngWidth; color = $Color })
        $emitted++
    }

    if ($missing.Count -gt 0) {
        Write-Host ''
        Write-Host ('ERROR: ' + $missing.Count + ' mapped drawable(s) missing under ' + $drawableDir + ':')
        foreach ($m in $missing) { Write-Host ('    - ' + $m) }
        exit 1
    }
    # A mapped drawable the converter cannot translate would be pruned below and its pages left
    # pointing at nothing (S3442: three glyphs S3433 wrapped in a <group> vanished this way).
    if ($skipped.Count -gt 0) {
        Write-Host ''
        Write-Host ('ERROR: ' + $skipped.Count + ' mapped drawable(s) could not be converted; nothing was pruned:')
        foreach ($s in $skipped) { Write-Host ('    - ' + $s) }
        exit 1
    }

    # One resvg-py batch for every PNG.
    $jobsFile = Join-Path $RepoRoot 'temp/_doc_icon_raster_jobs.json'
    $null = New-FmsFileDoItem -ItemType Directory -Force -Path (Split-Path $jobsFile)
    (Write-FmsFileDoText ($jobsFile) (($jobs | ConvertTo-Json -Depth 4)) ($utf8))
    & $python $rasterizer $jobsFile
    if ($LASTEXITCODE -ne 0) {
        Write-Host "ERROR: rasterizer exited $LASTEXITCODE"
        Write-Host "HINT: provision its dependency into the venv it just used:"
        Write-Host "      $python -m pip install -r scripts/docs/lib/requirements.txt"
        exit 1
    }
    Remove-FmsFileDoItem -Path $jobsFile -Permanent -IgnoreErrors

    # A partial asset set is fatal (S1956): the SVG half is written before rasterization, so a
    # rasterizer that failed - or silently skipped a job - would leave the tree half-exported and
    # apply-doc-icons.ps1 would then publish a reference to a PNG that is not there.
    $absent = @($expected | Where-Object { -not (Test-FmsFileDoPath -LiteralPath (Join-Path $outDir $_)) } | Sort-Object)
    if ($absent.Count -gt 0) {
        Write-Host ''
        Write-Host ('ERROR: ' + $absent.Count + ' expected asset(s) missing after export under ' + $outDir + ':')
        foreach ($a in $absent) { Write-Host ('    - ' + $a) }
        Write-Host '  The asset set is partial - do not run apply-doc-icons.ps1 until this is resolved.'
        exit 1
    }

    # Prune assets no longer backed by the map.
    Get-FmsFileDoChildItem -LiteralPath $outDir -File | Where-Object { -not $expected.Contains($_.Name) } | ForEach-Object {
        Remove-FmsFileDoItem -Path $_.FullName -Permanent
        $pruned++
    }
}
finally { Exit-CodeLockScope -Scope $codeScope }

Write-Host ''
Write-Host 'Doc icon asset export complete.'
Write-Host ('  distinct drawables: ' + $distinct.Count)
Write-Host ('  svg+png emitted:    ' + $emitted)
Write-Host ('  stale pruned:       ' + $pruned)
Write-Host ('  skipped:            ' + $skipped.Count)
foreach ($s in $skipped) { Write-Host ('    - ' + $s) }
Write-Host ('  output: ' + $outDir)
exit 0
