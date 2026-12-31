<#
.SYNOPSIS
    Contract tests for scripts/site/assert-site-head.ps1 (S1268 step B8).
.DESCRIPTION
Every case builds a throwaway site tree under the system temp directory, so no case depends on what the
live pages carry this minute. Each case changes one thing in a passing tree and names the check that must
fire, so a check that stops firing fails its own case.

Exit codes (CLAUDE.md Rule 7):
  0  every case passed
  1  at least one case failed
#>

[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Write-FmsFileDoBytes { param([string]$Path,[byte[]]$Bytes) [IO.File]::WriteAllBytes($Path,$Bytes) } }

$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

$Gate = (Resolve-Path (Join-Path $PSScriptRoot '..\assert-site-head.ps1')).Path
$Base = 'https://example.test/site/'
$passed = 0
$failed = 0
$fixtures = [System.Collections.Generic.List[string]]::new()

function New-Png([int]$w, [int]$h) {
    $b = [byte[]]::new(33)
    [byte[]](0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13, 0x49, 0x48, 0x44, 0x52) | ForEach-Object -Begin { $i = 0 } -Process { $b[$i++] = $_ }
    $b[16] = ($w -shr 24) -band 0xFF; $b[17] = ($w -shr 16) -band 0xFF; $b[18] = ($w -shr 8) -band 0xFF; $b[19] = $w -band 0xFF
    $b[20] = ($h -shr 24) -band 0xFF; $b[21] = ($h -shr 16) -band 0xFF; $b[22] = ($h -shr 8) -band 0xFF; $b[23] = $h -band 0xFF
    $b
}

function New-Head([string]$self, [string]$alt, [string]$ld, [string]$extra = '') {
    @"
<!DOCTYPE html><html><head>
<title>Page</title>
<meta name="description" content="A page.">
<link rel="canonical" href="$Base$self">
<link rel="alternate" hreflang="en" href="$Base$self">
<link rel="alternate" hreflang="ru" href="$Base$alt">
<link rel="alternate" hreflang="x-default" href="$Base$self">
<meta property="og:title" content="Page"><meta property="og:description" content="A page.">
<meta property="og:url" content="$Base$self"><meta property="og:image" content="${Base}card.png">
<meta property="og:image:width" content="1200"><meta property="og:image:height" content="630">
$extra
<script type="application/ld+json">$ld</script>
</head><body></body></html>
"@
}

$appLd = '{"@context":"https://schema.org","@type":"SoftwareApplication","name":"X"}'
$pageLd = '{"@context":"https://schema.org","@graph":[{"@type":"WebPage","isPartOf":{"@id":"https://example.test/site/"}}]}'

function New-Site {
    $dir = Join-Path ([IO.Path]::GetTempPath()) ("site-head-" + [guid]::NewGuid().ToString('N'))
    $fixtures.Add($dir)
    New-FmsFileDoItem -ItemType Directory -Force (Join-Path $dir 'documentation'), (Join-Path $dir 'docs'), (Join-Path $dir '_layouts') | Out-Null
    (Write-FmsFileDoBytes ((Join-Path $dir 'card.png')) ((New-Png 1200 630)))
    Set-FmsFileDoContent -LiteralPath (Join-Path $dir 'index.html') -Value (New-Head 'index.html' 'index-ru.html' $appLd)
    Set-FmsFileDoContent -LiteralPath (Join-Path $dir 'index-ru.html') -Value (New-Head 'index-ru.html' 'index.html' $appLd)
    Set-FmsFileDoContent -LiteralPath (Join-Path $dir 'documentation/guide.html') -Value (New-Head 'documentation/guide.html' 'documentation/guide-ru.html' $pageLd)
    Set-FmsFileDoContent -LiteralPath (Join-Path $dir 'documentation/guide-ru.html') -Value (New-Head 'documentation/guide-ru.html' 'documentation/guide.html' $pageLd)
    Set-FmsFileDoContent -LiteralPath (Join-Path $dir '_layouts/doc.html') -Value @'
<title>{{ page.title }}</title><meta name="description" content="{{ page.description }}">
<link rel="canonical" href="{{ page.url }}"><link rel="alternate" hreflang="x-default" href="{{ page.url }}">
<meta property="og:title" content="t"><meta property="og:description" content="d"><meta property="og:url" content="u">
<meta property="og:image" content="i"><meta property="og:image:width" content="1200"><meta property="og:image:height" content="630">
<script type="application/ld+json">{"@type":"WebPage","isPartOf":{"@id":"{{ site.url }}"}}</script>
'@
    Set-FmsFileDoContent -LiteralPath (Join-Path $dir 'docs/FAQ.md') -Value "---`nlayout: doc`ntitle: FAQ`ndescription: Answers.`n---`n# FAQ"
    Set-FmsFileDoContent -LiteralPath (Join-Path $dir 'docs/DEV_NOTES.md') -Value '# Developer notes, no front matter'
    Set-FmsFileDoContent -LiteralPath (Join-Path $dir 'docs/DOCUMENT_REGISTRY.jsonl') -Value '{"id":"faq","paths":["docs/FAQ*.md"],"published":true,"indexable":true}'
    $dir
}

function Invoke-Case([string]$name, [scriptblock]$mutate, [int]$expectedExit, [string]$expectedCheck) {
    $dir = New-Site
    & $mutate $dir
    # In-process: a pwsh child per case would put the suite over the 5 s budget of an ordinary edit.
    $out = & $Gate -Root $dir -BaseUrl $Base -MaxLines 50 *>&1 | Out-String
    $exit = $LASTEXITCODE
    $ok = ($exit -eq $expectedExit) -and (-not $expectedCheck -or $out -match [regex]::Escape("FAIL [$expectedCheck]"))
    if ($ok) { $script:passed++; Write-Output "PASS $name" }
    else { $script:failed++; Write-Output "FAIL $name - expected exit $expectedExit / [$expectedCheck], got exit $exit`n$out" }
}

try {
    Invoke-Case 'a complete tree passes' { param($d) } 0 ''
    Invoke-Case 'meta keywords fails' { param($d)
        (Get-FmsFileDoContent (Join-Path $d 'index.html') -Raw).Replace('<title>', '<meta name="keywords" content="a,b"><title>') | Set-FmsFileDoContent (Join-Path $d 'index.html') } 1 'keywords'
    Invoke-Case 'emoji in a title fails' { param($d)
        (Get-FmsFileDoContent (Join-Path $d 'index.html') -Raw).Replace('<title>Page', "<title>$([char]0x2753) Page") | Set-FmsFileDoContent (Join-Path $d 'index.html') } 1 'title'
    Invoke-Case 'a canonical naming another page fails' { param($d)
        (Get-FmsFileDoContent (Join-Path $d 'index-ru.html') -Raw).Replace("canonical`" href=`"${Base}index-ru.html", "canonical`" href=`"${Base}index.html") | Set-FmsFileDoContent (Join-Path $d 'index-ru.html') } 1 'canonical'
    Invoke-Case 'a one-way hreflang fails' { param($d)
        (Get-FmsFileDoContent (Join-Path $d 'index-ru.html') -Raw).Replace("hreflang=`"ru`" href=`"${Base}index.html`"", "hreflang=`"ru`" href=`"${Base}index-ru.html`"") | Set-FmsFileDoContent (Join-Path $d 'index-ru.html') } 1 'hreflang'
    Invoke-Case 'a declared image size that is not the real one fails' { param($d)
        (Write-FmsFileDoBytes ((Join-Path $d 'card.png')) ((New-Png 1080 2400))) } 1 'og'
    Invoke-Case 'a landing without SoftwareApplication fails' { param($d)
        (Get-FmsFileDoContent (Join-Path $d 'index.html') -Raw).Replace($appLd, $pageLd) | Set-FmsFileDoContent (Join-Path $d 'index.html') } 1 'jsonld'
    Invoke-Case 'HowTo markup on a portal page fails' { param($d)
        (Get-FmsFileDoContent (Join-Path $d 'documentation/guide.html') -Raw).Replace('"@type":"WebPage"', '"@type":"HowTo"') | Set-FmsFileDoContent (Join-Path $d 'documentation/guide.html') } 1 'jsonld'
    Invoke-Case 'two ld+json blocks fail' { param($d)
        (Get-FmsFileDoContent (Join-Path $d 'documentation/guide.html') -Raw).Replace('</head>', "<script type=`"application/ld+json`">$pageLd</script></head>") | Set-FmsFileDoContent (Join-Path $d 'documentation/guide.html') } 1 'jsonld'
    Invoke-Case 'a noindex page is judged on its title only' { param($d)
        $p = Join-Path $d 'documentation/guide.html'
        (Get-FmsFileDoContent $p -Raw).Replace('<meta name="description" content="A page.">', '<meta name="robots" content="noindex">') -replace '<link rel="canonical"[^>]*>', '' | Set-FmsFileDoContent $p } 0 ''
    Invoke-Case 'a noindex page without a title fails' { param($d)
        $p = Join-Path $d 'documentation/guide.html'
        (Get-FmsFileDoContent $p -Raw).Replace('<meta name="description" content="A page.">', '<meta name="robots" content="noindex">').Replace('<title>Page</title>', '') | Set-FmsFileDoContent $p } 1 'title'
    Invoke-Case 'a forwarder page is skipped' { param($d)
        Set-FmsFileDoContent -LiteralPath (Join-Path $d 'documentation/old.html') -Value '<html><head><meta http-equiv="refresh" content="0; url=guide.html"></head></html>' } 0 ''
    Invoke-Case 'a registry page without description fails' { param($d)
        Set-FmsFileDoContent -LiteralPath (Join-Path $d 'docs/FAQ-ru.md') -Value "---`nlayout: doc`ntitle: FAQ`n---`n# FAQ" } 1 'description'
    Invoke-Case 'a layout without the WebPage block fails' { param($d)
        $l = Join-Path $d '_layouts/doc.html'; (Get-FmsFileDoContent $l -Raw) -replace '(?s)<script.*</script>', '' | Set-FmsFileDoContent $l } 1 'jsonld'
    Invoke-Case 'a missing root exits 2' { param($d) Remove-FmsFileDoItem -Path (Join-Path $d 'documentation') -Permanent } 2 ''
}
finally {
    Remove-FmsFileDoItem -Path $fixtures -Permanent -IgnoreErrors
}

Write-Output "assert-site-head.tests: $(if ($failed -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($passed + $failed) skipped=0)"
exit ([int]($failed -gt 0))
