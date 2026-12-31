#requires -Version 7.0
<#
.SYNOPSIS
    Contract tests for assert-site-representation-pages.ps1 (S5524).

.DESCRIPTION
    Exercises Rule 7 (visible image, registered image_bookmark, vendor-ui exemption, missing figure,
    unregistered shot_id, invalid exemption, noindex template skip) and Rule 10 (en/ru/uk repeated
    setting defaults vs allowed literal UI strings) against synthetic temporary repositories.

.NOTES
    Exit codes:
      0 - all contract tests passed
      1 - one or more tests failed
#>
[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

$Gate = (Resolve-Path (Join-Path $PSScriptRoot '..\assert-site-representation-pages.ps1')).Path
$tempBase = Join-Path ([System.IO.Path]::GetTempPath()) ("s5524-site-rep-tests-" + [Guid]::NewGuid().ToString('N').Substring(0, 8))
New-FmsFileDoItem -ItemType Directory -Force -Path $tempBase | Out-Null

$passed = 0
$failed = 0

function New-SyntheticRoot([string]$Name, [hashtable]$Files) {
    $r = Join-Path $tempBase $Name
    New-FmsFileDoItem -ItemType Directory -Force -Path (Join-Path $r 'docs/content/recipes') | Out-Null
    New-FmsFileDoItem -ItemType Directory -Force -Path (Join-Path $r 'docs/content/recipes-ru') | Out-Null
    New-FmsFileDoItem -ItemType Directory -Force -Path (Join-Path $r 'docs/content/recipes-uk') | Out-Null
    foreach ($kv in $Files.GetEnumerator()) {
        $full = Join-Path $r $kv.Key
        $parent = Split-Path -Parent $full
        if (-not (Test-FmsFileDoPath -LiteralPath $parent)) { New-FmsFileDoItem -ItemType Directory -Force -Path $parent | Out-Null }
        Set-FmsFileDoContent -LiteralPath $full -Value $kv.Value -Encoding utf8
    }
    return $r
}

function Assert-Case([string]$Name, [string[]]$GateArgs, [int]$ExpectedExit, [string]$ExpectedPattern = '') {
    $out = & pwsh -NoProfile -File $Gate @GateArgs 2>&1
    $ec = $LASTEXITCODE
    $joined = ($out | Out-String)
    $ok = ($ec -eq $ExpectedExit) -and ([string]::IsNullOrEmpty($ExpectedPattern) -or ($joined -match $ExpectedPattern))
    if ($ok) {
        $script:passed++
        Write-Host "  [PASS] $Name" -ForegroundColor Green
    } else {
        $script:failed++
        Write-Host "  [FAIL] $Name (expected exit=$ExpectedExit pattern='$ExpectedPattern', actual exit=$ec)" -ForegroundColor Red
        Write-Host $joined
    }
}

try {
    $manifest = '{"shot_id":"demo.step2","ticket":"S5524","device_profile":"phone","expected_path":"documentation/assets/images/demo/step2.png","alt_text":"Demo step 2","scenario_handler":"demo"}'

    $cleanEn = @"
---
page_id: demo.clean
title: Clean Demo
description: Clean demo page
category: Demo
ticket: S5524
steps:
  - number: 1
    id: s1
    title: Visible figure
    text: |
      Open **Settings** and pick **Ask every time (default)** or **Default sort mode**. See the [settings reference](../../docs/SETTINGS_REFERENCE.html).
    image:
      src: assets/images/demo/step1.png
      alt: Step 1
      caption: "Step 1 caption."
  - number: 2
    id: s2
    title: Registered bookmark
    text: |
      Tap **Apply** to confirm.
    image_bookmark:
      shot_id: demo.step2
      device_profile: phone
      screen_state: demo-state
      alt: Demo step 2
      caption: "Step 2 caption."
      title: "Screenshot: Step 2"
      desc: Default state shown on screen.
  - number: 3
    id: s3
    title: Vendor step
    text: |
      Open Windows File Explorer and share the folder.
    figure_exempt: vendor-ui
    figure_exempt_reason: "Windows File Explorer Sharing tab (third-party OS UI)"
outcome: |
  Done cleanly.
---

Body text referencing **25% (Default)** and your default player.
"@

    $noindexSample = @"
---
page_id: demo.sample
title: Sample
description: Sample template
category: Demo
ticket: S5524
noindex: true
steps:
  - number: 1
    id: s1
    title: Missing figure allowed on noindex sample
    text: |
      This switch is off by default on noindex sample templates.
---

Sample body.
"@

    $cleanRoot = New-SyntheticRoot 'clean' @{
        'docs/docs-screenshots-manifest.jsonl' = $manifest
        'docs/content/recipes/demo-clean.md'   = $cleanEn
        'docs/content/recipes/sample-demo.md'  = $noindexSample
    }
    Assert-Case 'clean en recipe + noindex sample pass' @('-Root', $cleanRoot, '-Lang', 'en') 0 'PASS'

    $missingFigRoot = New-SyntheticRoot 'missing-fig' @{
        'docs/docs-screenshots-manifest.jsonl' = $manifest
        'docs/content/recipes/demo-miss.md'    = @"
---
page_id: demo.miss
title: Missing Fig
description: Missing fig
category: Demo
ticket: S5524
steps:
  - number: 1
    id: bare
    title: Bare step
    text: |
      Tap something.
---
Body.
"@
    }
    Assert-Case 'missing figure fails Rule 7' @('-Root', $missingFigRoot, '-Dimension', 'figures', '-Lang', 'en') 1 'MISSING-FIGURE'

    $unregShotRoot = New-SyntheticRoot 'unreg-shot' @{
        'docs/docs-screenshots-manifest.jsonl' = $manifest
        'docs/content/recipes/demo-unreg.md'   = @"
---
page_id: demo.unreg
title: Unregistered Shot
description: Unregistered shot
category: Demo
ticket: S5524
steps:
  - number: 1
    id: unreg
    title: Unregistered
    text: |
      Tap something.
    image_bookmark:
      shot_id: demo.unknown
      device_profile: phone
      screen_state: demo-state
      alt: Unknown
---
Body.
"@
    }
    Assert-Case 'unregistered shot_id fails Rule 7' @('-Root', $unregShotRoot, '-Dimension', 'figures', '-Lang', 'en') 1 'UNREGISTERED-SHOT'

    $badExemptRoot = New-SyntheticRoot 'bad-exempt' @{
        'docs/docs-screenshots-manifest.jsonl' = $manifest
        'docs/content/recipes/demo-exempt.md'  = @"
---
page_id: demo.exempt
title: Bad Exempt
description: Bad exempt
category: Demo
ticket: S5524
steps:
  - number: 1
    id: ex1
    title: Bad kind
    text: |
      Do a thing.
    figure_exempt: conceptual
    figure_exempt_reason: "Not allowed"
---
Body.
"@
    }
    Assert-Case 'non-vendor exemption fails Rule 7' @('-Root', $badExemptRoot, '-Dimension', 'figures', '-Lang', 'en') 1 'INVALID-EXEMPTION'

    $dupDefaultRoot = New-SyntheticRoot 'dup-default' @{
        'docs/docs-screenshots-manifest.jsonl' = $manifest
        'docs/content/recipes/demo-def.md'     = @"
---
page_id: demo.def
title: Repeated Default
description: Repeated default
category: Demo
ticket: S5524
steps:
  - number: 1
    id: s1
    title: Setting
    text: |
      Turn on **Scan subdirectories** (on by default).
    image:
      src: assets/images/demo/step1.png
      alt: Step 1
---
Body.
"@
        'docs/content/recipes-ru/demo-def.md'  = @"
---
page_id: demo.def
title: Повтор
description: Повтор
category: Demo
ticket: S5524
steps:
  - number: 1
    id: s1
    title: Настройка
    text: |
      Переключатель выключен по умолчанию.
    image:
      src: assets/images/demo/step1.png
      alt: Шаг 1
---
Текст.
"@
        'docs/content/recipes-uk/demo-def.md'  = @"
---
page_id: demo.def
title: Повтор
description: Повтор
category: Demo
ticket: S5524
steps:
  - number: 1
    id: s1
    title: Налаштування
    text: |
      Перемикач вимкнено за замовчуванням.
    image:
      src: assets/images/demo/step1.png
      alt: Крок 1
---
Текст.
"@
    }
    Assert-Case 'EN repeated default fails Rule 10' @('-Root', $dupDefaultRoot, '-Dimension', 'defaults', '-Lang', 'en') 1 'REPEATED-DEFAULT'
    Assert-Case 'RU repeated default fails Rule 10' @('-Root', $dupDefaultRoot, '-Dimension', 'defaults', '-Lang', 'ru') 1 'REPEATED-DEFAULT'
    Assert-Case 'UK repeated default fails Rule 10' @('-Root', $dupDefaultRoot, '-Dimension', 'defaults', '-Lang', 'uk') 1 'REPEATED-DEFAULT'

    Assert-Case 'missing root exits 2' @('-Root', (Join-Path $tempBase 'does-not-exist')) 2 'COULD NOT VERIFY'
} finally {
    Remove-FmsFileDoItem -Path $tempBase -Permanent -IgnoreErrors
}

Write-Host "assert-site-representation-pages tests: $(if ($failed -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($passed + $failed) skipped=0)"
if ($failed -gt 0) { exit 1 }
exit 0
