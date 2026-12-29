#requires -Version 7.0
<#
.SYNOPSIS
    Release-scope gate for PRODUCT-IDENTITY rule 8, rule 28, conformance rung 6 and CONTEXT-HELP 0.6 item Q on the help pages.

.DESCRIPTION
    Reads every generated help page under app_v2/src/main/assets/help/ and documentation/help/ and reports a page
    that lacks one of:
      HEAD       - the help.head rendition (an <img class="product-mark"> of product-mark.png) beside the title;
      TITLE-LINE - that rendition on the title's line: inside <div class="title-line"> right before the <h1>
                   (CONTEXT-HELP 0.6 item Q);
      DARK-HEAD  - its dark source (product-mark-dark.png under prefers-color-scheme: dark, rule 28);
      FAVICON    - the product's web.favicon-svg link, favicon.svg (documentation/help pages only; the in-app WebView
                   shows no tab).
    The pages are written by scripts/docs/help/generate-help-pages.ps1, so a finding is fixed there and the pages
    regenerated, never by a hand edit of a page.

    Gate class: release-scope (CLAUDE.md Rule 33) - the subject is the whole generated page set, and a page reaches
    a user only when a release or a site publish ships it.

.PARAMETER Quiet
    Print only the verdict line.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-help-identity.ps1

.NOTES
    Exit codes:
      0  PASS - every page carries the head on the title line, its dark source and, where applicable, the favicon.
      1  FAIL - at least one page lacks one of them; each is listed.
      2  COULD NOT VERIFY - no help page found.
#>
[CmdletBinding()]
param(
    [switch]$Quiet
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } } }
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
. (Join-Path $PSScriptRoot 'lib/check-subject.ps1')
Write-CheckSubject -Axes ([ordered]@{ module = 'app_v2'; scope = 'help-identity'; files = 'app_v2/src/main/assets/help,documentation/help' })
$roots = @(
    @{ Path = 'app_v2/src/main/assets/help'; Favicon = $false },
    @{ Path = 'documentation/help'; Favicon = $true }
)
$findings = [System.Collections.Generic.List[string]]::new()
$pages = 0
foreach ($root in $roots) {
    $dir = Join-Path $repoRoot $root.Path
    if (-not (Test-FmsFileDoPath $dir)) { continue }
    foreach ($file in Get-FmsFileDoChildItem -Path $dir -Filter '*.html' -Recurse -File) {
        $pages++
        $html = (Read-FmsFileDoText ($file.FullName))
        $rel = [System.IO.Path]::GetRelativePath($repoRoot, $file.FullName).Replace('\', '/')
        if ($html -notmatch '<img class="product-mark" src="[^"]*product-mark\.png"') { $findings.Add("HEAD       $rel") }
        if ($html -notmatch '<source media="\(prefers-color-scheme: dark\)" srcset="[^"]*product-mark-dark\.png"') {
            $findings.Add("DARK-HEAD  $rel")
        }
        if ($html -notmatch '<div class="title-line">\s*<picture>(?:(?!</picture>).)*<img class="product-mark"(?:(?!</picture>).)*</picture>\s*<h1>') {
            $findings.Add("TITLE-LINE $rel")
        }
        if ($root.Favicon -and $html -notmatch '<link rel="icon" type="image/svg\+xml" href="[^"]*favicon\.svg"') { $findings.Add("FAVICON    $rel") }
    }
}
if ($pages -eq 0) {
    Write-Output 'assert-help-identity: COULD NOT VERIFY (no help page found)'
    exit 2
}
if ($findings.Count -gt 0) {
    if (-not $Quiet) { $findings | ForEach-Object { Write-Output "  $_" } }
    Write-Output "assert-help-identity: FAIL ($($findings.Count) finding(s) in $pages page(s)) - fix scripts/docs/help/generate-help-pages.ps1 and regenerate"
    exit 1
}
Write-Output "assert-help-identity: PASS ($pages page(s) carry the head on the title line, its dark source and the favicon)"
exit 0
