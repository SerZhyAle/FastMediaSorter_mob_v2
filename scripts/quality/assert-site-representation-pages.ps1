#requires -Version 7.0
<#
.SYNOPSIS
    Enforces SITE-REPRESENTATION 0.2 rules 7 and 10 on published documentation function pages (S5524).

.DESCRIPTION
    Contract SITE-REPRESENTATION 0.2, rules 7 (a figure per step, with third-party vendor-UI exemption
    per DOC-EXTERNAL-QUALITY section 8 item E) and 10 (setting defaults stated once in the generated
    settings reference, never repeated on function pages).

    Two dimensions:
      figures   every step on every published (non-noindex) recipe in docs/content/recipes*,
                recipes-ru and recipes-uk carries one of:
                  - an image block with a non-empty src
                  - an image_bookmark block with a non-empty alt and a shot_id registered in
                    docs/docs-screenshots-manifest.jsonl
                  - figure_exempt: vendor-ui with a non-empty figure_exempt_reason
      defaults  visible prose and captions of published (non-noindex) recipes in en, ru and uk do
                not repeat setting default values, letting SETTINGS_REFERENCE*.html stay the single
                source of truth. Literal UI labels from app strings (for example "Ask every time
                (default)", "25% (Default)", "Default sort mode") are allowed per rule 8.

    PER-TICKET by Rule 33, wired beside assert-site-facts.ps1 in
    scripts/quality/lib/post-change-docs-corpus-gates.ps1.

.PARAMETER Dimension
    figures | defaults | all (default).

.PARAMETER Lang
    en | ru | uk | all (default).

.PARAMETER Root
    Repository root; overridable so the contract tests can judge a synthetic tree.

.PARAMETER Quiet
    Suppress the PASS summary line.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-site-representation-pages.ps1

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-site-representation-pages.ps1 -Dimension defaults -Lang en

.NOTES
    Exit codes:
      0 - every requested dimension passed across the requested locales
      1 - one or more rule 7 or rule 10 findings
      2 - could not verify: root, recipe directory or screenshot manifest is missing or unreadable
#>
[CmdletBinding()]
param(
    [ValidateSet('figures', 'defaults', 'all')]
    [string]$Dimension = 'all',
    [ValidateSet('en', 'ru', 'uk', 'all')]
    [string]$Lang = 'all',
    [string]$Root = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path,
    [switch]$Quiet
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

. (Join-Path $PSScriptRoot 'lib/check-subject.ps1')
Write-CheckSubject -Axes ([ordered]@{ module = 'site'; scope = "$Dimension/$Lang"; files = 'docs/content/recipes*' })

function Exit-CouldNotVerify([string]$Why) {
    Write-Error "assert-site-representation-pages: COULD NOT VERIFY - $Why" -ErrorAction Continue
    exit 2
}

if (-not (Test-FmsFileDoPath -LiteralPath $Root -PathType Container)) {
    Exit-CouldNotVerify "root not found: $Root"
}
$Root = (Resolve-Path -LiteralPath $Root).Path.TrimEnd('\', '/')

$manifestPath = Join-Path $Root 'docs/docs-screenshots-manifest.jsonl'
$registeredShots = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::Ordinal)
if ($Dimension -in 'figures', 'all') {
    if (-not (Test-FmsFileDoPath -LiteralPath $manifestPath -PathType Leaf)) {
        Exit-CouldNotVerify "screenshot manifest missing: $manifestPath"
    }
    try {
        foreach ($line in (Get-FmsFileDoContent -LiteralPath $manifestPath -Encoding utf8)) {
            if ([string]::IsNullOrWhiteSpace($line)) { continue }
            $rec = $line | ConvertFrom-Json
            if ($rec.shot_id) { $null = $registeredShots.Add([string]$rec.shot_id) }
        }
    } catch {
        Exit-CouldNotVerify "failed to parse screenshot manifest: $($_.Exception.Message)"
    }
}

$langDirs = [ordered]@{
    en = 'docs/content/recipes'
    ru = 'docs/content/recipes-ru'
    uk = 'docs/content/recipes-uk'
}
$targetLangs = if ($Lang -eq 'all') { @('en', 'ru', 'uk') } else { @($Lang) }

function ConvertFrom-Scalar([string]$Value) {
    $v = $Value.Trim()
    if ($v.Length -ge 2 -and (($v.StartsWith('"') -and $v.EndsWith('"')) -or ($v.StartsWith("'") -and $v.EndsWith("'")))) {
        return $v.Substring(1, $v.Length - 2)
    }
    return $v
}

function Read-RecipeModel([string]$FilePath) {
    $raw = Get-FmsFileDoContent -LiteralPath $FilePath -Raw -Encoding utf8
    if ($raw -notmatch '^---\r?\n([\s\S]*?)\r?\n---\r?\n([\s\S]*)$') {
        return $null
    }
    $yamlText = $Matches[1]
    $bodyText = $Matches[2]
    $lines = $yamlText -split "\r?\n"

    $noindex = $false
    $steps = [System.Collections.Generic.List[object]]::new()
    $proseLines = [System.Collections.Generic.List[object]]::new()

    $inSteps = $false
    $inProseList = $false
    $currentStep = $null
    $inStepSubBlock = ''

    for ($i = 0; $i -lt $lines.Length; $i++) {
        $line = $lines[$i]
        $lineNo = $i + 2
        if ([string]::IsNullOrWhiteSpace($line) -or $line.TrimStart().StartsWith('#')) { continue }

        if ($line -match '^([a-z0-9_]+):\s*(.*)$' -and -not $line.StartsWith(' ') -and -not $line.StartsWith('-')) {
            $key = $Matches[1]
            $val = $Matches[2].Trim()
            $inSteps = ($key -eq 'steps')
            $inProseList = ($key -in 'ingredients', 'tips')
            $currentStep = $null
            $inStepSubBlock = ''

            if ($key -eq 'noindex' -and $val -eq 'true') {
                $noindex = $true
            }
            if ($key -in 'why', 'outcome') {
                if ($val -eq '|') {
                    while ($i + 1 -lt $lines.Length -and ($lines[$i + 1].StartsWith('  ') -or [string]::IsNullOrWhiteSpace($lines[$i + 1]))) {
                        $i++
                        if (-not [string]::IsNullOrWhiteSpace($lines[$i])) {
                            $proseLines.Add([PSCustomObject]@{ Line = $i + 2; Text = $lines[$i].Trim() })
                        }
                    }
                } elseif (-not [string]::IsNullOrWhiteSpace($val)) {
                    $proseLines.Add([PSCustomObject]@{ Line = $lineNo; Text = (ConvertFrom-Scalar $val) })
                }
            }
            continue
        }

        if ($inProseList -and $line -match '^\s*-\s+(.*)$') {
            $proseLines.Add([PSCustomObject]@{ Line = $lineNo; Text = (ConvertFrom-Scalar $Matches[1]) })
            continue
        }

        if ($inSteps) {
            if ($line -match '^\s*-\s+number:\s*(\d+)') {
                $currentStep = [ordered]@{
                    number               = [int]$Matches[1]
                    id                   = ''
                    line                 = $lineNo
                    image_src            = ''
                    bookmark_shot_id     = ''
                    bookmark_alt         = ''
                    figure_exempt        = ''
                    figure_exempt_reason = ''
                }
                $steps.Add($currentStep)
                $inStepSubBlock = ''
                continue
            }
            if ($null -eq $currentStep) { continue }

            if ($line -match '^    ([a-z0-9_]+):\s*(.*)$') {
                $skey = $Matches[1]
                $sval = $Matches[2].Trim()
                $inStepSubBlock = ''
                if ($skey -eq 'id') {
                    $currentStep['id'] = ConvertFrom-Scalar $sval
                } elseif ($skey -eq 'figure_exempt') {
                    $currentStep['figure_exempt'] = ConvertFrom-Scalar $sval
                } elseif ($skey -eq 'figure_exempt_reason') {
                    $currentStep['figure_exempt_reason'] = ConvertFrom-Scalar $sval
                } elseif ($skey -eq 'text') {
                    if ($sval -eq '|') {
                        while ($i + 1 -lt $lines.Length -and ($lines[$i + 1].StartsWith('      ') -or [string]::IsNullOrWhiteSpace($lines[$i + 1]))) {
                            $i++
                            if (-not [string]::IsNullOrWhiteSpace($lines[$i])) {
                                $proseLines.Add([PSCustomObject]@{ Line = $i + 2; Text = $lines[$i].Trim() })
                            }
                        }
                    } elseif (-not [string]::IsNullOrWhiteSpace($sval)) {
                        $proseLines.Add([PSCustomObject]@{ Line = $lineNo; Text = (ConvertFrom-Scalar $sval) })
                    }
                } elseif ($skey -in 'image', 'image_bookmark', 'callout') {
                    $inStepSubBlock = $skey
                }
                continue
            }

            if ($inStepSubBlock -and $line -match '^\s{6,8}([a-z0-9_]+):\s*(.*)$') {
                $subK = $Matches[1]
                $subV = ConvertFrom-Scalar $Matches[2]
                if ($inStepSubBlock -eq 'image') {
                    if ($subK -eq 'src') { $currentStep['image_src'] = $subV }
                    if ($subK -eq 'caption' -and -not [string]::IsNullOrWhiteSpace($subV)) {
                        $proseLines.Add([PSCustomObject]@{ Line = $lineNo; Text = $subV })
                    }
                } elseif ($inStepSubBlock -eq 'image_bookmark') {
                    if ($subK -eq 'shot_id') { $currentStep['bookmark_shot_id'] = $subV }
                    if ($subK -eq 'alt') { $currentStep['bookmark_alt'] = $subV }
                    if ($subK -eq 'caption' -and -not [string]::IsNullOrWhiteSpace($subV)) {
                        $proseLines.Add([PSCustomObject]@{ Line = $lineNo; Text = $subV })
                    }
                } elseif ($inStepSubBlock -eq 'callout') {
                    if ($subK -eq 'text' -and -not [string]::IsNullOrWhiteSpace($subV)) {
                        $proseLines.Add([PSCustomObject]@{ Line = $lineNo; Text = $subV })
                    }
                }
            }
        }
    }

    # Include visible markdown body lines after closing frontmatter fence.
    $bodyStartLine = $lines.Length + 3
    $bodyLines = $bodyText -split "\r?\n"
    for ($b = 0; $b -lt $bodyLines.Length; $b++) {
        $bl = $bodyLines[$b].Trim()
        if ([string]::IsNullOrWhiteSpace($bl) -or $bl -match '^<sub class="doc-stamp">') { continue }
        $proseLines.Add([PSCustomObject]@{ Line = $bodyStartLine + $b; Text = $bl })
    }

    return [PSCustomObject]@{
        NoIndex    = $noindex
        Steps      = $steps
        ProseLines = $proseLines
    }
}

function Strip-AllowedUiDefaultLabels([string]$Text, [string]$Locale) {
    $s = $Text
    if ($Locale -eq 'en') {
        $s = [regex]::Replace($s, '(?i)\*\*Ask every time \(default\)\*\*', '')
        $s = [regex]::Replace($s, '(?i)\*\*25% \(Default\)\*\*', '')
        $s = [regex]::Replace($s, '(?i)\*\*Show by default\*\*', '')
        $s = [regex]::Replace($s, '(?i)\*\*Default (?:sort mode|order|Player|slideshow \(sec\.\))\*\*', '')
        $s = [regex]::Replace($s, '(?i)\*\*Set as default(?: document viewer)?\*\*', '')
        $s = [regex]::Replace($s, '(?i)\b(?:as (?:the |your )?|device''s |your |make it your |Set [^*]+ as your )default (?:media )?(?:player|app|home app|document viewer|browser|gallery)\b', '')
        $s = [regex]::Replace($s, '(?i)\bdefault (?:sort mode|order|media kind|keyboard shortcuts|light theme|dark theme|home app|app|player)\b', '')
    } elseif ($Locale -eq 'ru') {
        $s = [regex]::Replace($s, '(?i)\*\*Спрашивать каждый раз \(по умолчанию\)\*\*', '')
        $s = [regex]::Replace($s, '(?i)\*\*25% \(По умолчанию\)\*\*', '')
        $s = [regex]::Replace($s, '(?i)\*\*Показывать по умолчанию\*\*', '')
        $s = [regex]::Replace($s, '(?i)\*\*(?:Сортировка|Порядок|Назначить|Установить|Слайд-шоу)[^*]*по умолчанию[^*]*\*\*', '')
        $s = [regex]::Replace($s, '(?i)\b(?:приложени[еяю]|проигрывател[ьяюе]|плеер[ауео]?м?|лаунчер[ауео]?м?|экран[ауео]?м?|браузер[ауео]?м?|просмотрщик[ауео]?м?|сортировк[аиуе]|поряд[оа]к|клавиш[и]?)\s+по\s+умолчанию\b', '')
    } elseif ($Locale -eq 'uk') {
        $s = [regex]::Replace($s, '(?i)\*\*(?:Запитувати щоразу|Запитати кожен раз) \(за замовчуванням\)\*\*', '')
        $s = [regex]::Replace($s, '(?i)\*\*25% \(За замовчуванням\)\*\*', '')
        $s = [regex]::Replace($s, '(?i)\*\*Показувати за замовчуванням\*\*', '')
        $s = [regex]::Replace($s, '(?i)\*\*(?:Сортування|Порядок|Встановити|Призначити|Слайд-шоу)[^*]*за замовчуванням[^*]*\*\*', '')
        $s = [regex]::Replace($s, '(?i)\b(?:застосунк[уао]?м?|програвач[аеуо]?м?|плеєр[аеуо]?м?|лаунчер[аеуо]?м?|екран[ауео]?м?|браузер[ауео]?м?|переглядач[аеуо]?м?|сортування|поряд[оа]к|клавіш[і]?)\s+за\s+замовчуванням\b', '')
    }
    return $s
}

$defaultPatterns = @{
    en = @(
        '(?i)\b(?:on|off|enabled|disabled|checked|unchecked|selected|unselected|skipped|left out|hidden|shown|active|inactive)\s+by\s+default\b',
        '(?i)\bby\s+default\b',
        '(?i)\b(?:the\s+default\s+is|defaults?\s+to|defaulting\s+to|at\s+the\s+default\s+\d+|at\s+its\s+default\b|is\s+the\s+default\s+on\s+every|enables?\s+by\s+default|ships?\s+(?:on|off)\s+by\s+default)\b',
        '(?i)\(\s*(?:the\s+)?default\s*[:\)]',
        '(?i)\b(?:is|are)\s+(?:off|on|enabled|disabled)\s+until\s+you\s+(?:turn|switch)\b',
        '(?i)\b(?:is\s+the\s+starting\s+(?:value|choice)|starts?\s+on\s+fit\b|starts?\s+at\s+(?:icon\s+density|the\s+default|\d+\s*(?:seconds|min|px|%))|starts?\s+with\s+\*\*[^*]+\*\*\s+(?:on|off|already\s+set))\b'
    )
    ru = @(
        '(?i)\b(?:включ[её]н[аоы]?|выключ[её]н[аоы]?|отключ[её]н[аоы]?|активн[аоы]?|скрыт[аоы]?|пропускает(?:ся)?)\s+по\s+умолчанию\b',
        '(?i)\bпо\s+умолчанию\s+(?:включ|выключ|отключ|задан|стоит|используется|выбран|показыва|загружа|сохраня|открыва|пропуска|установлен|находится|снизу|сверху|равн|10|24|30|16:9|445|JPG|PNG|каждые|—|-|это|он|она|оно|они)',
        '(?i)\(\s*по\s+умолчанию\s*[:\)\-,]',
        '(?i)\b(?:выключ[её]н[аоы]?|отключ[её]н[аоы]?)\s*,?\s*пока\s+вы\b',
        '(?i)\b(?:значение\s+по\s+умолчанию\s*(?:[:—-]|`\d|`[A-Z]|\d)|стартов(?:ое|ый)\s+(?:значение|выбор)|по\s+умолчанию\s+[—-]?\s*\d+)\b'
    )
    uk = @(
        '(?i)\b(?:увімкнен[аоі]?|ввімкнен[аоі]?|вимкнен[аоі]?|відключен[аоі]?|активн[аоі]?|прихован[аоі]?|пропускає(?:ться)?)\s+за\s+замовчуванням\b',
        '(?i)\bза\s+замовчуванням\s+(?:увімкн|ввімкн|вимкн|відключ|задан|стоїть|використову|вибран|показу|завантажу|зберіга|відкрива|пропуска|встановлен|знаходиться|знизу|згори|дорівнює|10|24|30|16:9|445|JPG|PNG|кожні|—|-|це|він|вона|воно|вони)',
        '(?i)\(\s*за\s+замовчуванням\s*[:\)\-,]',
        '(?i)\bвимкнен[аоі]?\s*,?\s*(?:доки|поки)\s+ви\b',
        '(?i)\b(?:значення\s+за\s+замовчуванням\s*(?:[:—-]|`\d|`[A-Z]|\d)|початков(?:е|ий)\s+(?:значення|вибір)|за\s+замовчуванням\s+[—-]?\s*\d+)\b'
    )
}

$findings = [System.Collections.Generic.List[string]]::new()
$scannedPages = 0
$scannedSteps = 0
$visibleCount = 0
$bookmarkCount = 0
$exemptCount = 0

foreach ($loc in $targetLangs) {
    $dir = Join-Path $Root $langDirs[$loc]
    if (-not (Test-FmsFileDoPath -LiteralPath $dir -PathType Container)) {
        Exit-CouldNotVerify "recipe directory missing: $dir"
    }
    $files = Get-FmsFileDoChildItem -LiteralPath $dir -Filter '*.md' -File | Sort-Object Name
    foreach ($f in $files) {
        $rel = ($f.FullName.Substring($Root.Length).TrimStart('\', '/') -replace '\\', '/')
        $model = Read-RecipeModel $f.FullName
        if ($null -eq $model) {
            $findings.Add("[$loc] $rel`: MALFORMED-FRONTMATTER")
            continue
        }
        if ($model.NoIndex) { continue }
        $scannedPages++

        if ($Dimension -in 'figures', 'all') {
            foreach ($st in $model.Steps) {
                $scannedSteps++
                $sid = if ($st['id']) { $st['id'] } else { "step-$($st['number'])" }
                $hasImg = -not [string]::IsNullOrWhiteSpace([string]$st['image_src'])
                $hasBm = -not [string]::IsNullOrWhiteSpace([string]$st['bookmark_shot_id'])
                $hasExempt = -not [string]::IsNullOrWhiteSpace([string]$st['figure_exempt'])

                if ($hasImg) {
                    $visibleCount++
                    continue
                }
                if ($hasBm) {
                    $bookmarkCount++
                    $shotId = [string]$st['bookmark_shot_id']
                    if (-not $registeredShots.Contains($shotId)) {
                        $findings.Add("[$loc] $rel`:$($st['line']) #$sid UNREGISTERED-SHOT shot_id='$shotId' not in docs/docs-screenshots-manifest.jsonl")
                    }
                    if ([string]::IsNullOrWhiteSpace([string]$st['bookmark_alt'])) {
                        $findings.Add("[$loc] $rel`:$($st['line']) #$sid MISSING-ALT image_bookmark '$shotId' has empty alt")
                    }
                    continue
                }
                if ($hasExempt) {
                    if ([string]$st['figure_exempt'] -ne 'vendor-ui') {
                        $findings.Add("[$loc] $rel`:$($st['line']) #$sid INVALID-EXEMPTION figure_exempt='$($st['figure_exempt'])' (only 'vendor-ui' allowed)")
                    } elseif ([string]::IsNullOrWhiteSpace([string]$st['figure_exempt_reason'])) {
                        $findings.Add("[$loc] $rel`:$($st['line']) #$sid MISSING-EXEMPTION-REASON figure_exempt='vendor-ui' requires non-empty figure_exempt_reason")
                    } else {
                        $exemptCount++
                    }
                    continue
                }
                $findings.Add("[$loc] $rel`:$($st['line']) #$sid MISSING-FIGURE step has neither image, image_bookmark, nor figure_exempt: vendor-ui")
            }
        }

        if ($Dimension -in 'defaults', 'all') {
            $patterns = $defaultPatterns[$loc]
            foreach ($pl in $model.ProseLines) {
                $cleaned = Strip-AllowedUiDefaultLabels $pl.Text $loc
                foreach ($pat in $patterns) {
                    if ($cleaned -match $pat) {
                        $excerpt = if ($pl.Text.Length -gt 120) { $pl.Text.Substring(0, 120) + '..' } else { $pl.Text }
                        $findings.Add("[$loc] $rel`:$($pl.Line) REPEATED-DEFAULT matched '$($Matches[0])' in: $excerpt")
                        break
                    }
                }
            }
        }
    }
}

if ($findings.Count -gt 0) {
    foreach ($msg in $findings) {
        Write-Host "  $msg" -ForegroundColor Red
    }
    Write-Error "assert-site-representation-pages: FAIL ($($findings.Count) finding(s); pages=$scannedPages steps=$scannedSteps dimension=$Dimension lang=$Lang)" -ErrorAction Continue
    exit 1
}

if (-not $Quiet) {
    Write-Host "assert-site-representation-pages: PASS (pages=$scannedPages steps=$scannedSteps image=$visibleCount bookmark=$bookmarkCount vendor-ui=$exemptCount dimension=$Dimension lang=$Lang)" -ForegroundColor Green
}
exit 0
