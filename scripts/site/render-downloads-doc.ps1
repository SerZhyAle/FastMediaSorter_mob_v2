<#
.SYNOPSIS
    Render the versioned edition download tables in docs/DOWNLOADS.md, DOWNLOADS-ru.md and DOWNLOADS-uk.md from _data/downloads.json.

.DESCRIPTION
    Reads _data/downloads.json (editions: standard, vr, lite, photos, legacy, noLegal, and companion wear)
    and replaces the region between `<!-- downloads-table:begin -->` and `<!-- downloads-table:end -->`
    in docs/DOWNLOADS.md, docs/DOWNLOADS-ru.md and docs/DOWNLOADS-uk.md with a deterministic Markdown table
    containing Edition, Version, Date, APK download link and SHA-256 checksum link.

.PARAMETER Root
    Repository root, defaulting to two levels above this script.

.PARAMETER Check
    Write nothing; exit 1 if any of the three download docs differs from what this script would render.

.EXAMPLE
    pwsh -NoProfile -File scripts/site/render-downloads-doc.ps1

.EXAMPLE
    pwsh -NoProfile -File scripts/site/render-downloads-doc.ps1 -Check

.NOTES
    Exit codes:
      0 - all download pages rendered (or current under -Check).
      1 - under -Check, at least one download page is stale or missing markers.
      2 - cannot verify: _data/downloads.json or a target doc is missing or unreadable.
#>
[CmdletBinding()]
param(
    [string]$Root = (Split-Path -Parent (Split-Path -Parent $PSScriptRoot)),
    [switch]$Check
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } }; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

function Exit-WithError([int]$Code, [string]$Message) {
    Write-Error $Message -ErrorAction Continue
    exit $Code
}

if (-not (Test-FmsFileDoPath -LiteralPath $Root -PathType Container)) {
    Exit-WithError 2 "render-downloads-doc: root not found: $Root"
}
$Root = (Resolve-Path -LiteralPath $Root).Path
$utf8 = [System.Text.UTF8Encoding]::new($false)

$downloadsPath = Join-Path $Root '_data/downloads.json'
if (-not (Test-FmsFileDoPath -LiteralPath $downloadsPath -PathType Leaf)) {
    Exit-WithError 2 "render-downloads-doc: missing _data/downloads.json at $downloadsPath"
}

try {
    $manifest = (Read-FmsFileDoText ($downloadsPath) ($utf8)) | ConvertFrom-Json -AsHashtable
} catch {
    Exit-WithError 2 "render-downloads-doc: invalid JSON in _data/downloads.json: $($_.Exception.Message)"
}

if (-not $manifest -or -not $manifest.ContainsKey('editions')) {
    Exit-WithError 2 "render-downloads-doc: _data/downloads.json lacks 'editions' key"
}
$editions = $manifest.editions

$rowsSpec = @(
    @{ Key = 'standard'; En = 'Standard (mobile / TV / car)'; Ru = 'Standard (телефон / TV / авто)'; Uk = 'Standard (телефон / TV / авто)' }
    @{ Key = 'vr';       En = 'VR (Meta Quest / XR)';       Ru = 'VR (Meta Quest / XR)';         Uk = 'VR (Meta Quest / XR)' }
    @{ Key = 'lite';     En = 'Lite (local media only)';    Ru = 'Lite (только локальное)';       Uk = 'Lite (лише локальне)' }
    @{ Key = 'photos';   En = 'Photos (images only)';       Ru = 'Photos (только фото)';          Uk = 'Photos (лише фото)' }
    @{ Key = 'legacy';   En = 'Legacy (Android 6.0+)';      Ru = 'Legacy (Android 6.0+)';         Uk = 'Legacy (Android 6.0+)' }
    @{ Key = 'noLegal';  En = 'noLegal (sideload full)';    Ru = 'noLegal (sideload полная)';     Uk = 'noLegal (sideload повна)' }
    @{ Key = 'wear';     En = 'Wear OS (watch companion)';  Ru = 'Wear OS (компаньон для часов)'; Uk = 'Wear OS (супутник для годинника)' }
)

$headers = @{
    en = @{ Edition = 'Edition'; Version = 'Version'; Date = 'Date'; Apk = 'APK'; Sha = 'SHA-256'; None = 'Not published' }
    ru = @{ Edition = 'Редакция'; Version = 'Версия'; Date = 'Дата'; Apk = 'APK'; Sha = 'SHA-256'; None = 'Не опубликована' }
    uk = @{ Edition = 'Редакція'; Version = 'Версія'; Date = 'Дата'; Apk = 'APK'; Sha = 'SHA-256'; None = 'Не опубліковано' }
}

$targets = @(
    @{ Path = 'docs/DOWNLOADS.md';    Lang = 'en'; LabelKey = 'En' }
    @{ Path = 'docs/DOWNLOADS-ru.md'; Lang = 'ru'; LabelKey = 'Ru' }
    @{ Path = 'docs/DOWNLOADS-uk.md'; Lang = 'uk'; LabelKey = 'Uk' }
)

function Build-Table([string]$Lang, [string]$LabelKey) {
    $h = $headers[$Lang]
    $lines = [System.Collections.Generic.List[string]]::new()
    $lines.Add('<!-- downloads-table:begin -->')
    $lines.Add("| $($h.Edition) | $($h.Version) | $($h.Date) | $($h.Apk) | $($h.Sha) |")
    $lines.Add('| --- | --- | --- | --- | --- |')
    foreach ($spec in $rowsSpec) {
        $key = $spec.Key
        $label = $spec[$LabelKey]
        $entry = if ($editions.ContainsKey($key)) { $editions[$key] } else { $null }
        if ($null -eq $entry -or [string]::IsNullOrWhiteSpace([string]$entry.url)) {
            $lines.Add("| **$label** | - | - | $($h.None) | - |")
            continue
        }
        $ver = [string]$entry.version
        $date = if ($entry.ContainsKey('date') -and $entry.date) { [string]$entry.date } else { '-' }
        $url = [string]$entry.url
        $apkName = ($url -split '/')[-1]
        $apkLink = "[$apkName]($url)"
        $checksumUrl = if ($entry.ContainsKey('checksumUrl') -and $entry.checksumUrl) { [string]$entry.checksumUrl } else { '' }
        $sha = if ($entry.ContainsKey('sha256') -and $entry.sha256) { [string]$entry.sha256 } else { '' }
        $shaShort = if ($sha.Length -ge 12) { $sha.Substring(0, 12) } elseif ($sha) { $sha } else { 'SHA-256' }
        $shaCell = if ($checksumUrl) { "[``$shaShort``]($checksumUrl)" } elseif ($sha) { "``$shaShort``" } else { '-' }
        $lines.Add("| **$label** | $ver | $date | $apkLink | $shaCell |")
    }
    $lines.Add('<!-- downloads-table:end -->')
    return ($lines -join "`n")
}

$pattern = '(?s)<!-- downloads-table:begin -->.*?<!-- downloads-table:end -->'
$stale = [System.Collections.Generic.List[string]]::new()
$updated = 0

foreach ($target in $targets) {
    $fullPath = Join-Path $Root $target.Path
    if (-not (Test-FmsFileDoPath -LiteralPath $fullPath -PathType Leaf)) {
        Exit-WithError 2 "render-downloads-doc: missing target $($target.Path)"
    }
    $raw = (Read-FmsFileDoText ($fullPath) ($utf8))
    $newline = if ($raw.Contains("`r`n")) { "`r`n" } else { "`n" }
    $match = [regex]::Match($raw, $pattern)
    if (-not $match.Success) {
        if ($Check) {
            $stale.Add("$($target.Path) (missing downloads-table markers)")
            continue
        }
        Exit-WithError 2 "render-downloads-doc: missing downloads-table markers in $($target.Path)"
    }
    $rendered = (Build-Table -Lang $target.Lang -LabelKey $target.LabelKey) -replace "`n", $newline
    $next = $raw.Substring(0, $match.Index) + $rendered + $raw.Substring($match.Index + $match.Length)
    if ($next -cne $raw) {
        if ($Check) {
            $stale.Add($target.Path)
        } else {
            (Write-FmsFileDoText ($fullPath) ($next) ($utf8))
            $updated++
        }
    }
}

if ($Check) {
    if ($stale.Count -gt 0) {
        Exit-WithError 1 "render-downloads-doc: stale ($($stale -join ', '))"
    }
    Write-Host "render-downloads-doc: PASS (3 pages current)"
    exit 0
}

Write-Host "render-downloads-doc: PASS ($updated updated)"
exit 0
