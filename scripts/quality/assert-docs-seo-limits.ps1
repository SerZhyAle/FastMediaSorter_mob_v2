#requires -Version 7.0
<#
.SYNOPSIS
    S4895 - every published documentation page keeps its title and description under the DOC-EXTERNAL-QUALITY rule 5 limits.

.DESCRIPTION
    DOC-EXTERNAL-QUALITY rule 5 asks for a title under 60 and a meta description under 160 characters; item C
    calls the first "the 60-character limit". The gate holds both below the number - at most 59 and 159 - which
    satisfies either reading. Each page's <title>, <meta name="description">, og:title, og:description,
    twitter:title and twitter:description are entity-decoded and counted in Unicode code points.
    A page with no <title> is not a published page and is skipped.

.PARAMETER Files
    Comma-separated repository-relative .html files to judge. Files outside documentation/ are ignored.
    Default: every .html under documentation/.

.PARAMETER RepoRoot
    Repository root. Overridable so a synthetic tree can be judged.

.PARAMETER Quiet
    Print the verdict line only.

.PARAMETER Gate
    Accepted and ignored; assert-release-scope-gates.ps1 passes it to every gate it runs.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-docs-seo-limits.ps1 -Files "documentation/audio/playlists-and-audio-queues.html"

.NOTES
    Exit codes:
      0 - every judged title and description is within its limit.
      1 - a title over 59 or a description over 159 code points.
      2 - could not verify: RepoRoot or documentation/ does not exist.
#>
[CmdletBinding()]
param(
    [string] $Files = '',
    [string] $RepoRoot = '',
    [switch] $Quiet,
    [switch] $Gate
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } } }

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

. (Join-Path $PSScriptRoot 'lib/check-subject.ps1')
Write-CheckSubject -Axes ([ordered]@{ module = 'docs'; scope = 'docs-seo-limits'; files = $(if ($Files) { $Files } else { 'documentation/**/*.html' }) })
if (-not $RepoRoot) { $RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path }
$docsRoot = Join-Path $RepoRoot 'documentation'
if (-not (Test-FmsFileDoPath -LiteralPath $docsRoot -PathType Container)) {
    Write-Host "assert-docs-seo-limits: COULD NOT VERIFY - no such directory: $docsRoot" -ForegroundColor Yellow
    exit 2
}
$RepoRoot = (Resolve-Path -LiteralPath $RepoRoot).Path.TrimEnd('\', '/')

$titleMax = 59
$descriptionMax = 159

$judged = [System.Collections.Generic.List[string]]::new()
if ($Files) {
    foreach ($name in @($Files -split ',' | ForEach-Object { $_.Trim().Replace('\', '/') } | Where-Object { $_ -like 'documentation/*.html' })) {
        if (Test-FmsFileDoPath -LiteralPath (Join-Path $RepoRoot $name) -PathType Leaf) { $judged.Add($name) }
    }
    # CHECK-VERDICT rule 2.12: a declared set with no documentation page is the empty set, never a fall back to the tree.
    if ($judged.Count -eq 0) {
        . (Join-Path $PSScriptRoot 'lib/changed-files.ps1')
        Write-EmptySetPass -GateName 'assert-docs-seo-limits'
        exit 0
    }
} else {
    foreach ($file in @(Get-FmsFileDoChildItem -LiteralPath $docsRoot -Recurse -File -Filter *.html)) {
        $judged.Add($file.FullName.Substring($RepoRoot.Length).TrimStart('\', '/').Replace('\', '/'))
    }
}

function Get-Length([string] $Encoded) {
    return @([System.Net.WebUtility]::HtmlDecode($Encoded).Trim().EnumerateRunes()).Count
}

$fields = @(
    @{ Name = 'meta description'; Pattern = '<meta\s+name="description"\s+content="([^"]*)"'; Max = $descriptionMax },
    @{ Name = 'og:title'; Pattern = '<meta\s+property="og:title"\s+content="([^"]*)"'; Max = $titleMax },
    @{ Name = 'og:description'; Pattern = '<meta\s+property="og:description"\s+content="([^"]*)"'; Max = $descriptionMax },
    @{ Name = 'twitter:title'; Pattern = '<meta\s+name="twitter:title"\s+content="([^"]*)"'; Max = $titleMax },
    @{ Name = 'twitter:description'; Pattern = '<meta\s+name="twitter:description"\s+content="([^"]*)"'; Max = $descriptionMax }
)

$findings = [System.Collections.Generic.List[string]]::new()
$pages = 0
foreach ($relative in $judged) {
    $html = (Read-FmsFileDoText ((Join-Path $RepoRoot $relative)))
    $title = [regex]::Match($html, '<title>([^<]*)</title>')
    if (-not $title.Success) { continue }
    $pages++
    $length = Get-Length $title.Groups[1].Value
    if ($length -gt $titleMax) { $findings.Add("$relative <title> is $length code points (max $titleMax)") }
    foreach ($field in $fields) {
        $match = [regex]::Match($html, $field.Pattern)
        if (-not $match.Success) { continue }
        $length = Get-Length $match.Groups[1].Value
        if ($length -gt $field.Max) { $findings.Add("$relative $($field.Name) is $length code points (max $($field.Max))") }
    }
}

if ($findings.Count -gt 0) {
    Write-Host "assert-docs-seo-limits: FAIL ($($findings.Count) finding(s)) - shorten the recipe's title/description or regenerate with scripts/docs/generate-docs-pages.ps1" -ForegroundColor Red
    $findings | ForEach-Object { Write-Host "  $_" -ForegroundColor Red }
    exit 1
}
if (-not $Quiet) { Write-Host "  pages judged: $pages" -ForegroundColor Gray }
Write-Host "assert-docs-seo-limits: PASS (every title within $titleMax and description within $descriptionMax code points)" -ForegroundColor Green
exit 0
