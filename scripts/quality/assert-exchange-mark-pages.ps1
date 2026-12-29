#requires -Version 7.0
<#
.SYNOPSIS
    S4896 release-scope gate for contract EXCHANGE-MARK conformance rung 4: the help pages of rules 10 and 11 show the mark.

.DESCRIPTION
    The pages are the ones docs/EXCHANGE_MARK_PLACES.md names under rules 10 and 11. For every locale folder
    of app_v2/src/main/assets/help/ it reports:
      NO-HEAD    - a rule 10 page without the full form as its head (`exchange-head`, 128 px or more);
      NO-INLINE  - a rule 11 page without the inline mark beside its title (`exchange-inline`, 24 to 32 px);
      DOUBLE     - a rule 10 page that also carries the inline mark (rule 11: the head image is its mark);
      MISSING    - a named page absent in a locale.
    Gate class: release-scope (CLAUDE.md Rule 33) - the subject is the generated page set, which reaches a user only
    when a release ships it.

.PARAMETER Quiet
    Print only the verdict line.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-exchange-mark-pages.ps1

.NOTES
    Exit codes:
      0  PASS - every named page shows the mark in its form.
      1  FAIL - a finding above; each is listed.
      2  COULD NOT VERIFY - the help folder or its locale folders are absent.
#>
[CmdletBinding()]
param(
    [switch]$Quiet
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } } }
$ErrorActionPreference = 'Stop'

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
. (Join-Path $PSScriptRoot 'lib/check-subject.ps1')
. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')
Write-CheckSubject -Axes ([ordered]@{ module = 'app_v2'; scope = 'exchange-mark-pages'; files = 'app_v2/src/main/assets/help' })
$helpRoot = Join-Path $repoRoot 'app_v2/src/main/assets/help'
# Keep in step with docs/EXCHANGE_MARK_PLACES.md.
$headPages = @('my-devices')
$inlinePages = @('settings-general')

$locales = @(Get-FmsFileDoChildItem -Path $helpRoot -Directory -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -match '^[a-z]{2}(-[A-Za-z]+)?$' } | ForEach-Object Name)
if ($locales.Count -eq 0) {
    Write-Output 'assert-exchange-mark-pages: COULD NOT VERIFY (no locale folder under app_v2/src/main/assets/help)'
    exit 2
}
$findings = [System.Collections.Generic.List[string]]::new()
foreach ($locale in $locales) {
    foreach ($page in $headPages + $inlinePages) {
        $path = Join-Path $helpRoot "$locale/$page.html"
        if (-not (Test-FmsFileDoPath $path)) { $findings.Add("MISSING    $locale/$page.html"); continue }
        $html = (Read-FmsFileDoText ($path))
        $head = [regex]::Match($html, '<img class="exchange-head"[^>]*width="(\d+)"')
        $inline = [regex]::Match($html, '<img class="exchange-inline"[^>]*width="(\d+)"')
        if ($page -in $headPages) {
            if (-not $head.Success -or [int]$head.Groups[1].Value -lt 128) { $findings.Add("NO-HEAD    $locale/$page.html") }
            if ($inline.Success) { $findings.Add("DOUBLE     $locale/$page.html") }
        } elseif (-not $inline.Success -or [int]$inline.Groups[1].Value -notin 24..32) {
            $findings.Add("NO-INLINE  $locale/$page.html")
        }
    }
}
$pages = $locales.Count * ($headPages.Count + $inlinePages.Count)
if ($findings.Count -gt 0) {
    if (-not $Quiet) { $findings | ForEach-Object { Write-Output "  $_" } }
    Write-Output "assert-exchange-mark-pages: FAIL ($($findings.Count) finding(s) in $pages page(s))"
    exit 1
}
Write-Output "assert-exchange-mark-pages: PASS ($pages page(s) in $($locales.Count) locale(s) show the mark)"
exit 0
