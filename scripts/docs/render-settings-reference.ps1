<#
.SYNOPSIS
    S0440 Phase 03 - render the "Settings: what is what" reference pages.

.DESCRIPTION
    Merges docs/settings/settings-manifest.json (structure + titles) with
    docs/settings/settings-annotations.json (descriptions) and the per-flavor
    SupportedMediaSection contributions parsed from the
    *SettingsSearchAvailabilityModule.kt source sets, then emits one Markdown
    reference per locale:
      - published: docs/SETTINGS_REFERENCE.md / -ru.md / -uk.md (standard family)
      - noLegal:   docs/SETTINGS_REFERENCE_noLegal.md (all-inclusive, gitignored)
    Output is deterministic (fixed section order, manifest order within a
    section, LF newlines, UTF-8 no BOM) so the Phase 04 gate can re-render and
    byte-diff to detect drift. Generated artifact - never hand-edited.

    Exit codes:
      0 - the four reference pages were written.
      4 - Code.Scripts is held by another session: nothing was written, the place
          in the queue is held, wait for the turn and rerun. Reachable only when
          rendering into docs/ - see the -OutDir note below.
#>
param(
    [string] $RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path,
    [string] $OutDir
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '../utils/code-lock-scope.ps1')
if (-not $OutDir) { $OutDir = Join-Path $RepoRoot 'docs' }

# S2615: -OutDir decides whether this run rewrites the shared render target or only produces a
# throwaway copy of it. Into docs/ it takes that tree's code domain. Into anywhere else - which is
# what assert-settings-doc-sync.ps1 stage 4 does, rendering to temp/ to byte-diff - it must take
# NOTHING: that call runs inside the deliberately concurrent .\a.ps1 fg battery, and the scratch
# path is unknown to the domain table, so handing it over would fail closed to EVERY code domain
# and serialise phone and wear edits behind a documentation check.
$writesRenderTarget = ([System.IO.Path]::GetFullPath($OutDir).TrimEnd('\', '/') -ieq
    [System.IO.Path]::GetFullPath((Join-Path $RepoRoot 'docs')).TrimEnd('\', '/'))

$manifestPath = Join-Path $RepoRoot 'docs/settings/settings-manifest.json'
$annotPath    = Join-Path $RepoRoot 'docs/settings/settings-annotations.json'
$flavorDir    = Join-Path $RepoRoot 'app_v2/src'

$entries = (Get-FmsFileDoContent $manifestPath -Raw | ConvertFrom-Json).entries
$annot   = Get-FmsFileDoContent $annotPath -Raw | ConvertFrom-Json

# S0889: per-section leading icon (owner decision - every section carries one; the 3
# groupings without a settings-header icon get a nearest app drawable). Assets generated
# by export-doc-icon-pngs.ps1 under docs/icons/doc/.
$docIconMap = Get-FmsFileDoContent (Join-Path $RepoRoot 'docs/icons/doc-icon-map.json') -Raw | ConvertFrom-Json
$sectionIcon = @{}
foreach ($p in $docIconMap.settingsSections.PSObject.Properties) { $sectionIcon[$p.Name] = $p.Value }

# --- Parse per-flavor SupportedMediaSection contributions from source ----------
function Get-FlavorSections([string] $flavor) {
    $file = Join-Path $flavorDir "$flavor/java/com/sza/fastmediasorter/di/${flavor}SettingsSearchAvailabilityModule.kt"
    # source-set folder is camelCase (noLegal), class prefix is PascalCase
    if (-not (Test-FmsFileDoPath $file)) {
        $cap = $flavor.Substring(0,1).ToUpper() + $flavor.Substring(1)
        $file = Join-Path $flavorDir "$flavor/java/com/sza/fastmediasorter/di/${cap}SettingsSearchAvailabilityModule.kt"
    }
    if (-not (Test-FmsFileDoPath $file)) { return @() }
    $txt = Get-FmsFileDoContent $file -Raw
    [regex]::Matches($txt, '@SupportedMediaSection\s+fun\s+\w+\(\)\s*:\s*String\s*=\s*"([^"]+)"') |
        ForEach-Object { $_.Groups[1].Value }
}

$flavorMedia = [ordered]@{}
foreach ($f in @('standard','lite','photos','legacy','vr','foss','noLegal')) {
    $flavorMedia[$f] = @(Get-FlavorSections $f)
}
$mediaSections = @('images','video','audio','documents')
# S1392: `vr` is a published Store build, so it belongs in the family the public reference
# enumerates - leaving it out made every "Available in:" line silently four-flavor.
# S3499: `foss` is a published build for the same reason, and without it here every line
# omitted the one flavor that ships documents, EPUB and audio to F-Droid users.
$publishedFlavors = @('standard','lite','photos','legacy','vr','foss')

# --- Localized labels ----------------------------------------------------------
$locales = @('en','ru','uk')
# S1313: the documentation-only sections (SettingsDocScopeCatalog) are appended after the
# nine settings-screen sections, so the published page still opens with the main tabs.
$sectionOrder = @('general','images','video','audio','documents','streams','other','playback','destinations','launcher','gestures','defaultApps','camera','translation','networkMonitor','feedback','wear')
$sectionLabel = @{
    general      = @{ en='General';      ru='Общие';            uk='Загальні' }
    images       = @{ en='Images';       ru='Изображения';      uk='Зображення' }
    video        = @{ en='Video';        ru='Видео';            uk='Відео' }
    audio        = @{ en='Audio';        ru='Аудио';            uk='Аудіо' }
    documents    = @{ en='Documents';    ru='Документы';        uk='Документи' }
    streams      = @{ en='Streams';      ru='Трансляции';       uk='Трансляції' }
    other        = @{ en='Other';        ru='Прочее';           uk='Інше' }
    playback     = @{ en='Playback';     ru='Воспроизведение';  uk='Відтворення' }
    destinations = @{ en='Destinations'; ru='Назначения';       uk='Призначення' }
    launcher     = @{ en='Launcher';     ru='Лаунчер';          uk='Лаунчер' }
    gestures     = @{ en='Edge gestures';ru='Жесты по краю';    uk='Жести біля краю' }
    defaultApps  = @{ en='Default apps'; ru='Приложения по умолчанию'; uk='Застосунки за замовчуванням' }
    camera       = @{ en='Camera capture'; ru='Съёмка камерой'; uk='Зйомка камерою' }
    translation  = @{ en='On-screen translation'; ru='Перевод на экране'; uk='Переклад на екрані' }
    networkMonitor = @{ en='Network Monitor'; ru='Монитор сети'; uk='Монітор мережі' }
    feedback     = @{ en='Send feedback'; ru='Отправить отзыв'; uk='Надіслати відгук' }
    wear         = @{ en='Wear OS';      ru='Wear OS';          uk='Wear OS' }
}
$pageTitle = @{ en='Settings reference - what is what'; ru='Справочник настроек - что к чему'; uk='Довідник налаштувань - що до чого' }
$pageDescription = @{
    en = 'Every setting of Fast Media Sorter & Organizer, grouped as in the app, with one line on what each switch or option does. Generated from the app.'
    ru = 'Все настройки Fast Media Sorter & Organizer по разделам, как в приложении, и по строке о том, что делает каждый переключатель или параметр.'
    uk = 'Усі налаштування Fast Media Sorter & Organizer за розділами, як у застосунку, і по рядку про те, що робить кожен перемикач або параметр.'
}
$genNote   = @{ en='_Generated from the app. Do not edit by hand._'; ru='_Сгенерировано из приложения. Не редактируйте вручную._'; uk='_Згенеровано з застосунку. Не редагуйте вручну._' }
$colSetting= @{ en='Setting'; ru='Настройка'; uk='Налаштування' }
$colDoes   = @{ en='What it does'; ru='Что делает'; uk='Що робить' }
$availLead = @{ en='Available in:'; ru='Доступно в:'; uk='Доступно у:' }
$flavorName= @{ standard='Standard'; lite='Lite'; photos='Photos'; legacy='Legacy'; vr='VR'; foss='FOSS'; noLegal='noLegal' }

# S1313: "where to find it" line for each documentation-only section - a settings-screen path
# for a surface with a real entry point (SettingsDocScopeCatalog.hostKey non-empty), or a plain
# statement of which non-Settings UI hosts it when hostKey is empty. Keyed by sectionId, not
# derived from hostKey at render time, so the text stays human-authored and reviewable.
$docScopeSections = @('launcher','gestures','defaultApps','camera','translation','networkMonitor','feedback','wear')
$docScopePath = @{
    launcher    = @{ en='Settings -> General -> System launcher settings'; ru='Настройки -> Общие -> Настройки системного лаунчера'; uk='Налаштування -> Загальні -> Налаштування системного лаунчера' }
    gestures    = @{ en='Settings -> Destinations -> Configure gestures'; ru='Настройки -> Назначения -> Настроить жесты'; uk='Налаштування -> Призначення -> Налаштувати жести' }
    defaultApps = @{ en='Settings -> Destinations -> Set as default'; ru='Настройки -> Назначения -> Задать по умолчанию'; uk='Налаштування -> Призначення -> Задати за замовчуванням' }
    camera      = @{ en='Reached from the camera capture screen, not from Settings.'; ru='Доступно с экрана съёмки камерой, не из Настроек.'; uk='Доступно з екрана зйомки камерою, не з Налаштувань.' }
    translation = @{ en='Reached from the on-screen translation overlay, not from Settings.'; ru='Доступно из панели перевода на экране, не из Настроек.'; uk='Доступно з панелі перекладу на екрані, не з Налаштувань.' }
    networkMonitor = @{ en='Reached from Network Monitor -> Satellites, not from Settings.'; ru='Доступно из Монитора сети -> Спутники, не из Настроек.'; uk='Доступно з Монітора мережі -> Супутники, не з Налаштувань.' }
    feedback    = @{ en='Reached from the Send feedback program, not from Settings.'; ru='Доступно из программы «Отправить отзыв», не из Настроек.'; uk='Доступно з програми «Надіслати відгук», не з Налаштувань.' }
    wear        = @{ en='Reached from Wear OS watch app -> Settings.'; ru='Доступно из приложения для часов Wear OS -> Настройки.'; uk='Доступно з застосунку для годинника Wear OS -> Налаштування.' }
}

function Escape-Cell([string] $s) { if ($null -eq $s) { return '' } $s -replace '\|', '\|' }

function Render-Doc([string] $locale, [string[]] $flavorScope, [bool] $isNoLegal, [string] $permalinkName) {
    $title = $pageTitle[$locale]
    if ($isNoLegal) { $title += ' (noLegal)' }
    $sb = [System.Text.StringBuilder]::new()
    # Jekyll front matter must be the very first bytes so GitHub Pages renders the
    # page as HTML at the permalink instead of serving raw markdown.
    [void]$sb.Append("---`n")
    [void]$sb.Append("layout: doc`n")
    [void]$sb.Append("title: `"$title`"`n")
    [void]$sb.Append("description: `"$($pageDescription[$locale])`"`n")
    [void]$sb.Append("permalink: /docs/$permalinkName.html`n")
    [void]$sb.Append("---`n")
    [void]$sb.Append("<!-- GENERATED by scripts/docs/render-settings-reference.ps1 from settings-manifest.json + settings-annotations.json. Do not edit by hand. -->`n")
    [void]$sb.Append("# $title")
    [void]$sb.Append("`n`n$($genNote[$locale])`n")

    foreach ($sec in $sectionOrder) {
        $rows = @($entries | Where-Object { $_.sectionId -eq $sec })
        if (-not $rows.Count) { continue }
        # In published scope, drop a media section unavailable across the whole family.
        if (-not $isNoLegal -and $sec -in $mediaSections) {
            $inFamily = @($flavorScope | Where-Object { $sec -in $flavorMedia[$_] })
            if (-not $inFamily.Count) { continue }
        }
        $secIconMd = ''
        if ($sectionIcon.ContainsKey($sec)) {
            $secIconMd = '<img src="icons/doc/' + $sectionIcon[$sec] + '.png" alt="" width="22" height="22" style="vertical-align:text-bottom"> '
        }
        [void]$sb.Append("`n## $secIconMd$($sectionLabel[$sec][$locale])`n")
        if ($sec -in $docScopeSections) {
            [void]$sb.Append("`n_$($docScopePath[$sec][$locale])_`n")
        }
        if ($sec -in $mediaSections) {
            if ($isNoLegal) {
                $names = @($flavorName['noLegal'])
            } else {
                $names = @($flavorScope | Where-Object { $sec -in $flavorMedia[$_] } | ForEach-Object { $flavorName[$_] })
            }
            [void]$sb.Append("`n_$($availLead[$locale]) $([string]::Join(', ', $names))_`n")
        }
        [void]$sb.Append("`n| $($colSetting[$locale]) | $($colDoes[$locale]) |`n")
        [void]$sb.Append("|---|---|`n")
        foreach ($e in $rows) {
            $prop = $annot.PSObject.Properties[$e.key]
            if (-not $prop -or $null -eq $prop.Value) { continue }
            $title = switch ($locale) { 'en' { $e.titleEn } 'ru' { $e.titleRu } 'uk' { $e.titleUk } }
            $desc = $prop.Value.$locale
            [void]$sb.Append("| $(Escape-Cell $title) | $(Escape-Cell $desc) |`n")
        }
    }
    return $sb.ToString()
}

$utf8 = [System.Text.UTF8Encoding]::new($false)
function Write-Doc([string] $path, [string] $content) {
    (Write-FmsFileDoText ($path) ($content) ($utf8))
    Write-Host "rendered -> $path"
}

$referencePages = @('SETTINGS_REFERENCE.md', 'SETTINGS_REFERENCE-ru.md', 'SETTINGS_REFERENCE-uk.md',
    'SETTINGS_REFERENCE_noLegal.md')
$codeScope = $null
try {
    if ($writesRenderTarget) {
        # The FILES, never the directory holding them: the domain table matches an anchored prefix
        # ('^docs/'), so the bare directory 'docs' matches no rule at all and takes the fail-closed
        # branch that returns EVERY code domain. Measured 2026-09-06 - passing $OutDir here made a
        # reference render queue behind a sibling's Code.Phone and exit 4 with the docs tree free.
        $codeScope = Enter-CodeLockOrExit -Reason 'render-settings-reference.ps1 (docs/SETTINGS_REFERENCE*.md)' `
            -Path @($referencePages | ForEach-Object { Join-Path $OutDir $_ })
    }
    # Published (standard family) EN/RU/UK
    Write-Doc (Join-Path $OutDir 'SETTINGS_REFERENCE.md')    (Render-Doc 'en' $publishedFlavors $false 'SETTINGS_REFERENCE')
    Write-Doc (Join-Path $OutDir 'SETTINGS_REFERENCE-ru.md') (Render-Doc 'ru' $publishedFlavors $false 'SETTINGS_REFERENCE-ru')
    Write-Doc (Join-Path $OutDir 'SETTINGS_REFERENCE-uk.md') (Render-Doc 'uk' $publishedFlavors $false 'SETTINGS_REFERENCE-uk')
    # noLegal all-inclusive (gitignored)
    Write-Doc (Join-Path $OutDir 'SETTINGS_REFERENCE_noLegal.md') (Render-Doc 'en' @('noLegal') $true 'SETTINGS_REFERENCE_noLegal')
}
finally { Exit-CodeLockScope -Scope $codeScope }

exit 0
