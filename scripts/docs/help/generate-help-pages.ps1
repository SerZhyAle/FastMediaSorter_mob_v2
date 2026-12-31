#requires -Version 7.0
<#
.SYNOPSIS
    Generates the offline in-app help pages (CONTEXT-HELP 0.1) and their portal copies from one source per surface.

.DESCRIPTION
    Input, all read-only:
    - the help map (app_v2/src/main/assets/help/help-map.json): every row with form `page` or `both` names a help
      id, and a Settings-style row adds one help id per entry of its `pages[]`; an inherited row can name an
      index-only page with `indexHelp`. Ids are de-duplicated in map order;
    - one source per help id, <SourceRoot>/<help-id>.json, plus <SourceRoot>/index.json for the help index page;
    - the UI strings (app_v2/src/main/res/values[-<locale>]/strings*.xml): an element's name is the value of
      @string/<labelKey>, so a renamed button is renamed in its help by the same edit (rule 13);
    - docs/docs-pages-manifest.jsonl for `pageId` links into the site;
    - docs/termbase.jsonl and scripts/docs/lib/termbase-definitions-<locale>.json for the Terms section of the help index:
      every record whose `platforms` carries `phone`, named by `canonical_en` / `locales.<l>` and defined by
      `definition_en` / the `def` of the locale's definition file;
    - app_v2/src/main/assets/help/img/<help-id>-<locale>-light.webp (optional -dark.webp): a screenshot section is
      written only for a page whose light image exists, and the image is copied to the portal;
    - app_v2/src/main/assets/help/img/captures.json (lib/help-captures.ps1): the version and date each screenshot
      was captured, written by capture-help-screenshots.ps1.

    Footer (CONTEXT-HELP rule 8 item 7): a page whose published images all have a matching capture record reads
    "Captured against <product> <version>, <date>", from the oldest of them. Any other page, the index included,
    names the product alone: nothing recorded a capture, so no version or date is claimed.

    Source schema (one file per help id; the index file carries only `help`, `locales.<l>.title`, `locales.<l>.purpose`):
        { "help": "main", "surface": "MainActivity",
          "elements": [ { "id": "filter", "viewId": "btnFilter", "labelKey": "filter" } ],
          "related":  [ { "help": "settings-general" } | { "pageId": "<page_id>" }
                        | { "url": "https://..", "label": { "en": "..", "ru": "..", "uk": ".." } } ],
          "locales":  { "en": { "title", "purpose", "steps": [ "text, may name a marker as (3)" ],
                                "orderNote": "used when there are no steps",
                                "groups": [ { "title", "elements": [ "<element id>" ] } ],
                                "elements": { "<element id>": { "summary", "details", "undo", "shortcut" } } },
                        "ru": { .. }, "uk": { .. } } }
    - Marker numbers are the 1-based position in the root `elements` array, in every locale.
    - An element's glyph is the SVG export of the drawable its `viewId` shows in the layouts; an optional
      `glyph` names a drawable instead (or `none`). The shared rule and what gets exported: lib/help-glyphs.ps1.
    - `steps` holds at most seven items; a "(N)" in a step becomes a link to marker N.
    - With `groups`, every element belongs to exactly one group and the entries are listed per group under an <h3>.
    - `shortcut` is a key combination written with `+` ("Ctrl+Shift+F"); alternatives are separated by " / ".
    - An element without `labelKey` may carry `name` in the locale entry instead; a labelKey is the normal case.
    - `details` and `purpose` are plain text; a blank line starts a new paragraph. All text is HTML-escaped.
    - Optional root `mark` places the Media Exchange Server mark (EXCHANGE-MARK rules 10-11): `head` = the page is
      about the server, the full-form mark (img/mark-full-256.png, 128 px) opens the hero; `inline` = the page shows
      the server among other things, the 24 px mark (img/mark-24.png) follows the title inside the <h1>. Any other
      value is a source problem; a page that merely mentions the server carries no `mark`.

    Output, written only when every input is valid (all problems are listed first, nothing is half-written):
    - <OutAssets>/<locale>/<help-id>.html and <OutAssets>/<locale>/index.html (page links are <help-id>.html,
      css is ../help.css, images are ../img/..);
    - <OutAssets>/help.css, copied from the help.css beside this script;
    - <OutPortal>/<help-id>.html (en), <help-id>-<locale>.html (other locales) and the index the same way
      (page links carry the locale suffix, css is help.css, images are img/..), plus help.css and img/; every portal copy carries
      <meta name="robots" content="noindex"> (DOC-EXTERNAL-QUALITY item O), the in-app copies do not;
    - docs/DOCUMENT_REGISTRY.jsonl: one sitemap_exclude row per <OutPortal>/*.html under the docs-corpus-pages
      record, because a portal copy is not a site page (CONTEXT-HELP rule 10) and carries no permalink. Skipped
      when the registry is absent or -OutPortal is not the default folder.
    Files are UTF-8 without BOM, LF line endings, and are rewritten only when their content changes. A rerun with
    unchanged inputs is byte-identical. Pages carry no script, no remote font and no URL outside an <a href>; the
    generator checks that on every page it renders.

    The help index also carries the subject index (DOC-EXTERNAL-QUALITY rule 1): every page title and element name of
    the locale, sorted by its alphabet, each linking the pages that carry it. It is rendered from the sources, so no
    list is kept by hand. After it comes the Terms section, the glossary of the same rule: one entry per phone term of the
    term base, sorted the same way. A locale with no definition file falls back to English with a note; a locale with one
    must name and define every term.

    With -Check nothing is written: every page, css file and portal image copy is compared with the file on disk, and
    a differing file, a missing file or a page no source renders is a finding. Only the doc-stamp div that
    stamp-doc-dates.ps1 adds after generation is left out of the comparison.

.PARAMETER RepoRoot
    Repository root. Default: three levels above this script's folder.

.PARAMETER Locales
    Locales to generate. Default: en, ru, uk. Every source needs a block for each; a string missing from a
    non-English values folder falls back to English. Comma-separated values are accepted.

.PARAMETER SourceRoot
    Folder holding <help-id>.json for every mapped help id and index.json. Default: <RepoRoot>/docs/content/help.

.PARAMETER HelpIds
    Optional comma-separated page ids to write. All source pages are still validated. Name index explicitly
    when its contents changed; common CSS remains synchronized.

.PARAMETER MapPath
    The help map. Default: <RepoRoot>/app_v2/src/main/assets/help/help-map.json.

.PARAMETER ImageRoot
    Folder searched for the screenshots and captures.json. Default: <RepoRoot>/app_v2/src/main/assets/help/img.

.PARAMETER OutAssets
    Folder receiving the in-app pages and help.css. Default: <RepoRoot>/app_v2/src/main/assets/help.

.PARAMETER OutPortal
    Folder receiving the portal copies, help.css and img/. Default: <RepoRoot>/documentation/help.

.PARAMETER Check
    Write nothing; compare what would be written with the disk. -HelpIds is ignored: the whole set is compared.

.EXAMPLE
    pwsh -NoProfile -File scripts/docs/help/generate-help-pages.ps1

.EXAMPLE
    pwsh -NoProfile -File scripts/docs/help/generate-help-pages.ps1 -HelpIds main,index -Locales en,ru,uk

.EXAMPLE
    pwsh -NoProfile -File scripts/docs/help/generate-help-pages.ps1 -Check

.NOTES
    Exit codes:
      0 - pages written (or already up to date); with -Check, the disk equals the sources
      1 - source error: a mapped help id has no source file, a source is invalid or lacks a locale, a labelKey is
          missing from the English strings, a related target does not resolve, a phone term has no name or definition
          in a locale that has a definition file, the capture record is malformed, or a rendered page breaks the
          offline rules; with -Check also a file that differs, is missing or has no source
      2 - input not found: the help map, the page manifest, the term base, the English string folder or help.css
    The last line on stdout is `generate-help-pages: PASS (..)`, and with -Check `generate-help-pages: FAIL (..)`
    when the disk is out of step.
#>
[CmdletBinding()]
param(
    [string]$RepoRoot = (Join-Path $PSScriptRoot '../../..'),
    [string[]]$Locales = @('en', 'ru', 'uk'),
    [string[]]$HelpIds = @(),
    [string]$SourceRoot = '',
    [string]$MapPath = '',
    [string]$ImageRoot = '',
    [string]$OutAssets = '',
    [string]$OutPortal = '',
    [switch]$Check
)

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Write-FmsFileDoBytes { param([string]$Path,[byte[]]$Bytes) [IO.File]::WriteAllBytes($Path,$Bytes) }; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } }; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

. (Join-Path $PSScriptRoot '../lib/site-addresses.ps1')
. (Join-Path $PSScriptRoot '../lib/doc-stamp.ps1')
. (Join-Path $PSScriptRoot '../lib/help-glyphs.ps1')
. (Join-Path $PSScriptRoot '../lib/help-captures.ps1')

$script:SourceLocale = 'en'
$script:SiteBase = $script:SiteBaseUrl + '/'
$script:SupportUrl = 'https://github.com/SerZhyAle/FastMediaSorter_mob_v2/issues'
$script:RtlLocales = @('ar', 'ur')
$script:MaxSteps = 7

# Section headings and small labels. A locale without a row falls back to English (rule 13).
$script:Ui = @{
    en = @{
        Help = 'Help'; Purpose = 'What this is for'; Order = 'In this order'; Elements = 'The elements'
        Related = 'Related'; Index = 'Help index'; Undo = 'Undo'; Shortcut = 'Shortcut'
        Support = 'Ask a question or report a problem'; Subjects = 'Subject index'; Terms = 'Terms'
        KindScreen = 'Screen'; KindGuide = 'Guide'; KindLink = 'Link'; Captured = 'Captured against'
    }
    ru = @{
        Help = 'Справка'; Purpose = 'Для чего этот экран'; Order = 'Порядок действий'; Elements = 'Элементы'
        Related = 'Связанное'; Index = 'Оглавление справки'; Undo = 'Отмена'; Shortcut = 'Сочетание клавиш'
        Support = 'Задать вопрос или сообщить о проблеме'; Subjects = 'Предметный указатель'; Terms = 'Термины'
        KindScreen = 'Экран'; KindGuide = 'Руководство'; KindLink = 'Ссылка'; Captured = 'Снимок экрана:'
    }
    uk = @{
        Help = 'Довідка'; Purpose = 'Для чого цей екран'; Order = 'Порядок дій'; Elements = 'Елементи'
        Related = 'Пов''язане'; Index = 'Зміст довідки'; Undo = 'Скасування'; Shortcut = 'Сполучення клавіш'
        Support = 'Поставити запитання або повідомити про проблему'; Subjects = 'Предметний покажчик'; Terms = 'Терміни'
        KindScreen = 'Екран'; KindGuide = 'Посібник'; KindLink = 'Посилання'; Captured = 'Знімок екрана:'
    }
}

$script:Problems = [System.Collections.Generic.List[string]]::new()
$script:ProblemSeen = [System.Collections.Generic.HashSet[string]]::new()
$script:Notes = [System.Collections.Generic.SortedSet[string]]::new()
$script:StringCache = @{}
$script:Titles = @{}
$script:PageIds = @()
$script:Manifest = @{}
$script:ImageCopies = [ordered]@{}
$script:ImageOwners = @{}
$script:ViewGlyphs = $null
$script:GlyphCache = $null
$script:Terms = @()
$script:Captures = @{}
$script:Unrecorded = [System.Collections.Generic.SortedSet[string]]::new()
$script:Cfg = $null

# ---------- small helpers ----------

function Add-Problem {
    param([Parameter(Mandatory)][string]$Message)
    if ($script:ProblemSeen.Add($Message)) { $script:Problems.Add($Message) }
}

function Write-Problem {
    param([Parameter(Mandatory)][string]$Message)
    [Console]::Error.WriteLine("ERROR: $Message")
}

function Get-Prop {
    # Returns nothing (not $null) for an absent member, so @(Get-Prop ..) is an empty array.
    param($Object, [string]$Name)
    if ($null -eq $Object) { return }
    $member = $Object.PSObject.Properties[$Name]
    if ($null -eq $member) { return }
    return $member.Value
}

function ConvertTo-HtmlText {
    param([string]$Text)
    return $Text.Replace('&', '&amp;').Replace('<', '&lt;').Replace('>', '&gt;').Replace('"', '&quot;')
}

function ConvertTo-OneLine {
    param([string]$Text)
    return ([regex]::Replace($Text, '\s+', ' ')).Trim()
}

function ConvertTo-ParagraphsHtml {
    param([string]$Text, [string]$Class = '')
    $open = if ($Class) { "<p class=`"$Class`">" } else { '<p>' }
    $parts = [regex]::Split($Text.Trim(), '\r?\n[ \t]*\r?\n')
    foreach ($part in $parts) {
        $line = ConvertTo-OneLine $part
        if ($line) { $open + (ConvertTo-HtmlText $line) + '</p>' }
    }
}

function ConvertTo-StepHtml {
    param([string]$Text, [string[]]$MarkerIds)
    $html = ConvertTo-HtmlText (ConvertTo-OneLine $Text)
    # The badge is an inline-grid box, an atomic inline, so a line may break between it and a ';' or ',' that follows
    # it and strand the punctuation at the start of the next line; the punctuation joins the badge in a nowrap span.
    return [regex]::Replace($html, '\((\d{1,2})\)([;,.:!?»]?)', {
            param($match)
            $n = [int]$match.Groups[1].Value
            if ($n -ge 1 -and $n -le $MarkerIds.Count) {
                $badge = "<a class=`"ref`" href=`"#$($MarkerIds[$n - 1])`">$n</a>"
                $tail = $match.Groups[2].Value
                if ($tail) { return "<span class=`"nb`">$badge$tail</span>" }
                return $badge
            }
            return $match.Value
        })
}

function ConvertTo-ShortcutHtml {
    param([string]$Text)
    $alternatives = foreach ($alt in [regex]::Split($Text.Trim(), '\s+/\s+')) {
        $keys = foreach ($key in [regex]::Split($alt, '\s*\+\s*')) {
            if ($key) { '<kbd>' + (ConvertTo-HtmlText $key) + '</kbd>' }
        }
        $keys -join ' + '
    }
    return $alternatives -join ' / '
}

function Read-JsonFile {
    param([Parameter(Mandatory)][string]$Path)
    try {
        $value = Get-FmsFileDoContent -LiteralPath $Path -Raw -Encoding UTF8 | ConvertFrom-Json
    } catch {
        Add-Problem "cannot read ${Path}: $($_.Exception.Message)"
        return
    }
    if ($null -eq $value) { Add-Problem "empty JSON: $Path"; return }
    return $value
}

function Write-TextFile {
    param([Parameter(Mandatory)][string]$Path, [Parameter(Mandatory)][string]$Text)
    $utf8 = [System.Text.UTF8Encoding]::new($false)
    $bytes = $utf8.GetBytes($Text)
    if (Test-FmsFileDoPath -LiteralPath $Path -PathType Leaf) {
        $existing = (Get-FmsFileDoBytes $Path)
        if ([Convert]::ToBase64String($existing) -ceq [Convert]::ToBase64String($bytes)) { return $false }
    }
    $dir = Split-Path -Parent $Path
    if (-not (Test-FmsFileDoPath -LiteralPath $dir)) { $null = New-FmsFileDoItem -ItemType Directory -Path $dir -Force }
    (Write-FmsFileDoBytes ($Path) ($bytes))
    return $true
}

function Copy-FileIfChanged {
    param([Parameter(Mandatory)][string]$Source, [Parameter(Mandatory)][string]$Destination)
    if (Test-FmsFileDoPath -LiteralPath $Destination -PathType Leaf) {
        if ((Get-FmsFileDoSha256 -Path $Source -Upper) -eq (Get-FmsFileDoSha256 -Path $Destination -Upper)) { return $false }
    }
    $dir = Split-Path -Parent $Destination
    if (-not (Test-FmsFileDoPath -LiteralPath $dir)) { $null = New-FmsFileDoItem -ItemType Directory -Path $dir -Force }
    Copy-FmsFileDoItem -Source $Source -Destination $Destination -Replace -Permanent
    return $true
}

# ---------- configuration and inputs ----------

function Initialize-Config {
    $root = [System.IO.Path]::GetFullPath($RepoRoot)
    $pick = { param($given, $default) if ($given) { [System.IO.Path]::GetFullPath($given) } else { [System.IO.Path]::GetFullPath($default) } }
    $tags = foreach ($entry in $Locales) { foreach ($tag in ($entry -split ',')) { $tag.Trim() } }
    $tags = @($tags | Where-Object { $_ } | Select-Object -Unique)
    foreach ($tag in $tags) {
        if ($tag -notmatch '^[a-z]{2,3}(-[A-Za-z0-9]+)*$') { throw "invalid locale tag '$tag'" }
    }
    $script:Cfg = @{
        Root         = $root
        Locales      = $tags
        SourceRoot   = & $pick $SourceRoot (Join-Path $root 'docs/content/help')
        MapPath      = & $pick $MapPath (Join-Path $root 'app_v2/src/main/assets/help/help-map.json')
        ImageRoot    = & $pick $ImageRoot (Join-Path $root 'app_v2/src/main/assets/help/img')
        OutAssets    = & $pick $OutAssets (Join-Path $root 'app_v2/src/main/assets/help')
        OutPortal    = & $pick $OutPortal (Join-Path $root 'documentation/help')
        ResRoot      = Join-Path $root 'app_v2/src/main/res'
        PageManifest = Join-Path $root 'docs/docs-pages-manifest.jsonl'
        Termbase     = Join-Path $root 'docs/termbase.jsonl'
        TermDefs     = Join-Path $root 'scripts/docs/lib'
        CssSource    = Join-Path $PSScriptRoot 'help.css'
    }
}

function Get-ValuesFolderName {
    param([string]$Locale)
    if ($Locale -eq $script:SourceLocale) { return 'values' }
    if ($Locale.Contains('-')) { return 'values-b+' + $Locale.Replace('-', '+') }
    return "values-$Locale"
}

function ConvertFrom-AndroidString {
    # What aapt does to a <string> body: a quoted value keeps its spaces, an unquoted one collapses them,
    # and a backslash escapes the next character (\' \" \n \t \uXXXX \@ \?).
    param([string]$Raw)
    $value = $Raw.Trim()
    if ($value.Length -ge 2 -and $value.StartsWith('"') -and $value.EndsWith('"')) {
        $value = $value.Substring(1, $value.Length - 2)
    } else {
        $value = ConvertTo-OneLine $value
    }
    return [regex]::Replace($value, '\\(u[0-9a-fA-F]{4}|.)', {
            param($match)
            $token = $match.Groups[1].Value
            if ($token.Length -eq 5) { return [string][char][Convert]::ToInt32($token.Substring(1), 16) }
            if ($token -ceq 'n') { return "`n" }
            if ($token -ceq 't') { return "`t" }
            return $token
        })
}

function Get-StringTable {
    param([Parameter(Mandatory)][string]$Locale)
    if ($script:StringCache.ContainsKey($Locale)) { return $script:StringCache[$Locale] }
    $table = @{}
    $folder = Join-Path $script:Cfg.ResRoot (Get-ValuesFolderName $Locale)
    if (Test-FmsFileDoPath -LiteralPath $folder -PathType Container) {
        foreach ($file in Get-FmsFileDoChildItem -LiteralPath $folder -Filter 'strings*.xml' -File | Sort-Object Name) {
            $doc = [System.Xml.XmlDocument]::new()
            try { $doc.Load($file.FullName) } catch {
                Add-Problem "cannot parse $($file.FullName): $($_.Exception.Message)"
                continue
            }
            foreach ($node in $doc.SelectNodes('/resources/string')) {
                $table[$node.GetAttribute('name')] = ConvertFrom-AndroidString $node.InnerText
            }
        }
    } else {
        $null = $script:Notes.Add("no string folder for '$Locale' ($folder): every name falls back to $($script:SourceLocale)")
    }
    $script:StringCache[$Locale] = $table
    return $table
}

function Get-HelpMapPages {
    param($Map)
    $ids = [System.Collections.Generic.List[string]]::new()
    $take = {
        param($row, $where)
        $id = Get-Prop $row 'help'
        if (-not $id) { Add-Problem "help map: $where has form page but no help id"; return }
        if ($id -notmatch '^[a-z0-9][a-z0-9-]*$') { Add-Problem "help map: $where has an invalid help id '$id'"; return }
        if ($id -eq 'index') { Add-Problem "help map: $where uses the reserved help id 'index'"; return }
        if (-not $ids.Contains($id)) { $ids.Add($id) }
    }
    foreach ($surface in @(Get-Prop $Map 'surfaces')) {
        $form = Get-Prop $surface 'form'
        $indexHelp = Get-Prop $surface 'indexHelp'
        if ($form -eq 'inherit' -and $indexHelp) {
            & $take ([pscustomobject]@{ help = $indexHelp }) "index-only surface '$(Get-Prop $surface 'id')'"
        }
        if ($form -notin 'page', 'both') { continue }
        $sid = Get-Prop $surface 'id'
        & $take $surface "surface '$sid'"
        foreach ($page in @(Get-Prop $surface 'pages')) {
            $pageForm = Get-Prop $page 'form'
            if ($pageForm -and $pageForm -notin 'page', 'both') { continue }
            & $take $page "page '$(Get-Prop $page 'id')' of '$sid'"
        }
    }
    return , $ids.ToArray()
}

function Import-PageManifest {
    foreach ($line in Get-FmsFileDoContent -LiteralPath $script:Cfg.PageManifest -Encoding UTF8) {
        if (-not $line.Trim()) { continue }
        $row = $line | ConvertFrom-Json
        $script:Manifest[[string](Get-Prop $row 'page_id')] = $row
    }
}

function Import-Termbase {
    # The help is the phone app's help, so a term that exists only on the watch or in the headset is not listed.
    $terms = [System.Collections.Generic.List[object]]::new()
    foreach ($line in Get-FmsFileDoContent -LiteralPath $script:Cfg.Termbase -Encoding UTF8) {
        if (-not $line.Trim()) { continue }
        try { $row = $line | ConvertFrom-Json } catch { Add-Problem "term base: a line is not JSON: $($_.Exception.Message)"; continue }
        if (@(Get-Prop $row 'platforms') -notcontains 'phone') { continue }
        $terms.Add($row)
    }
    $definitions = @{}
    foreach ($locale in $script:Cfg.Locales) {
        if ($locale -eq $script:SourceLocale) { continue }
        $path = Join-Path $script:Cfg.TermDefs "termbase-definitions-$locale.json"
        if (-not (Test-FmsFileDoPath -LiteralPath $path -PathType Leaf)) {
            $null = $script:Notes.Add("no term definitions for '$locale' ($path): the Terms section falls back to $($script:SourceLocale)")
            continue
        }
        $definitions[$locale] = Read-JsonFile $path
    }
    $script:Terms = foreach ($row in $terms) {
        $id = [string](Get-Prop $row 'id')
        $names = @{}; $defs = @{}
        foreach ($locale in $script:Cfg.Locales) {
            if ($locale -eq $script:SourceLocale -or -not $definitions.ContainsKey($locale)) {
                $names[$locale] = [string](Get-Prop $row 'canonical_en')
                $defs[$locale] = [string](Get-Prop $row 'definition_en')
            } else {
                $names[$locale] = [string](Get-Prop (Get-Prop $row 'locales') $locale)
                $defs[$locale] = [string](Get-Prop (Get-Prop $definitions[$locale] $id) 'def')
            }
            if (-not $names[$locale]) { Add-Problem "term base: '$id' has no name in $locale" }
            if (-not $defs[$locale]) { Add-Problem "term base: '$id' has no definition in $locale" }
        }
        [pscustomobject]@{ Id = $id; Names = $names; Definitions = $defs }
    }
}

# ---------- source validation ----------

function Test-SourceLocale {
    param([string]$Path, $Json, [string]$Locale, [string[]]$ElementIds, [bool]$IsIndex)
    $where = "$Path [$Locale]"
    $block = Get-Prop (Get-Prop $Json 'locales') $Locale
    if ($null -eq $block) { Add-Problem "${where}: locale block is missing"; return }
    foreach ($field in 'title', 'purpose') {
        if (-not (Get-Prop $block $field)) { Add-Problem "${where}: '$field' is missing or empty" }
    }
    if ($IsIndex) { return }

    $steps = @(Get-Prop $block 'steps')
    if ($steps.Count -eq 0 -and -not (Get-Prop $block 'orderNote')) {
        Add-Problem "${where}: needs 'steps' or 'orderNote' (anatomy item 4)"
    }
    if ($steps.Count -gt $script:MaxSteps) {
        Add-Problem "${where}: $($steps.Count) steps, at most $($script:MaxSteps) allowed (rule 8)"
    }

    $entries = Get-Prop $block 'elements'
    foreach ($id in $ElementIds) {
        $entry = Get-Prop $entries $id
        if ($null -eq $entry) { Add-Problem "${where}: no entry for element '$id'"; continue }
        foreach ($field in 'summary', 'details') {
            if (-not (Get-Prop $entry $field)) { Add-Problem "${where}: element '$id' has no '$field'" }
        }
    }

    $groups = @(Get-Prop $block 'groups')
    if ($groups.Count -gt 0) {
        $placed = [System.Collections.Generic.List[string]]::new()
        foreach ($group in $groups) {
            if (-not (Get-Prop $group 'title')) { Add-Problem "${where}: a group has no title" }
            foreach ($member in @(Get-Prop $group 'elements')) {
                if ($member -notin $ElementIds) { Add-Problem "${where}: group member '$member' is not in the root elements"; continue }
                if ($placed.Contains($member)) { Add-Problem "${where}: element '$member' is in two groups"; continue }
                $placed.Add($member)
            }
        }
        foreach ($id in $ElementIds) {
            if (-not $placed.Contains($id)) { Add-Problem "${where}: element '$id' is in no group" }
        }
    }
}

function Read-HelpSource {
    param([Parameter(Mandatory)][string]$Id, [switch]$IsIndex)
    $path = Join-Path $script:Cfg.SourceRoot "$Id.json"
    if (-not (Test-FmsFileDoPath -LiteralPath $path -PathType Leaf)) {
        Add-Problem "missing source for help id '$Id': $path"
        return
    }
    $json = Read-JsonFile $path
    if ($null -eq $json) { return }
    if ((Get-Prop $json 'help') -ne $Id) {
        Add-Problem "${path}: 'help' is '$(Get-Prop $json 'help')', expected '$Id'"
    }
    $mark = Get-Prop $json 'mark'
    if ($null -ne $mark -and ($IsIndex -or [string]$mark -cnotin 'head', 'inline')) {
        Add-Problem "${path}: 'mark' is '$mark', expected 'head' or 'inline' (and none on the index)"
    }
    $ids = [System.Collections.Generic.List[string]]::new()
    if (-not $IsIndex) {
        foreach ($element in @(Get-Prop $json 'elements')) {
            $eid = [string](Get-Prop $element 'id')
            if ($eid -notmatch '^[A-Za-z][A-Za-z0-9_.-]*$') { Add-Problem "${path}: invalid element id '$eid'"; continue }
            if ($ids.Contains($eid)) { Add-Problem "${path}: duplicate element id '$eid'"; continue }
            $ids.Add($eid)
        }
    }
    $script:Titles[$Id] = @{}
    foreach ($locale in $script:Cfg.Locales) {
        Test-SourceLocale -Path $path -Json $json -Locale $locale -ElementIds $ids.ToArray() -IsIndex $IsIndex.IsPresent
        $title = Get-Prop (Get-Prop (Get-Prop $json 'locales') $locale) 'title'
        if ($title) { $script:Titles[$Id][$locale] = ConvertTo-OneLine $title }
    }
    return $json
}

# ---------- hrefs and ui text ----------

function Get-PageTitle {
    param([string]$Id, [string]$Locale)
    if ($script:Titles.ContainsKey($Id) -and $script:Titles[$Id].ContainsKey($Locale)) { return $script:Titles[$Id][$Locale] }
}

function Get-Ui {
    param([string]$Locale)
    if ($script:Ui.ContainsKey($Locale)) { return $script:Ui[$Locale] }
    $null = $script:Notes.Add("no heading table for '$Locale': headings fall back to $($script:SourceLocale)")
    return $script:Ui[$script:SourceLocale]
}

function Get-PageHref {
    param([string]$Id, [string]$Locale, [string]$Target)
    if ($Target -eq 'portal' -and $Locale -ne $script:SourceLocale) { return "$Id-$($Locale.ToLowerInvariant()).html" }
    return "$Id.html"
}

function Get-CssHref {
    param([string]$Target)
    if ($Target -eq 'assets') { return '../help.css' }
    return 'help.css'
}

function Get-ImageHref {
    param([string]$Target, [string]$File)
    if ($Target -eq 'assets') { return "../img/$File" }
    return "img/$File"
}

function Get-SitePageHref {
    param([string]$CanonicalPath, [string]$Locale, [string]$Target)
    $path = $CanonicalPath.TrimStart('/')
    if ($Locale -ne $script:SourceLocale) {
        $path = [regex]::Replace($path, '\.html$', "-$($Locale.ToLowerInvariant()).html")
    }
    if ($Target -eq 'assets') { return "$script:LegacySiteBaseUrl/$path" }
    return $script:SiteBase + $path
}

function Get-OutputPath {
    param([string]$Id, [string]$Locale, [string]$Target)
    if ($Target -eq 'assets') { return Join-Path (Join-Path $script:Cfg.OutAssets $Locale) "$Id.html" }
    return Join-Path $script:Cfg.OutPortal (Get-PageHref $Id $Locale 'portal')
}

# ---------- rendering ----------

function Resolve-ElementName {
    param($Element, [string]$HelpId, [string]$Locale, $Entry)
    $key = [string](Get-Prop $Element 'labelKey')
    if (-not $key) {
        $name = Get-Prop $Entry 'name'
        if ($name) { return ConvertTo-OneLine $name }
        Add-Problem "help '$HelpId': element '$(Get-Prop $Element 'id')' has neither labelKey nor a localized name"
        return ''
    }
    $english = (Get-StringTable $script:SourceLocale)[$key]
    if ($null -eq $english) {
        Add-Problem "help '$HelpId': element '$(Get-Prop $Element 'id')': labelKey '$key' is not in values/strings*.xml"
        return ''
    }
    if ($Locale -eq $script:SourceLocale) { return $english }
    $local = (Get-StringTable $Locale)[$key]
    if ($null -eq $local) {
        $null = $script:Notes.Add("labelKey '$key' is missing in ${Locale}: the English name is used")
        return $english
    }
    return $local
}

function New-ElementHtml {
    param([string]$Id, [int]$Number, [string]$Name, $Entry, $Ui, [string]$Glyph = '')
    $lines = [System.Collections.Generic.List[string]]::new()
    $summary = ConvertTo-HtmlText (ConvertTo-OneLine ([string](Get-Prop $Entry 'summary')))
    $lines.Add("<details class=`"el`" id=`"$Id`">")
    $lines.Add("<summary><span class=`"mk`">$Number</span><span><span class=`"name`">$Glyph$(ConvertTo-HtmlText $Name)</span><span class=`"one`">$summary</span></span></summary>")
    $lines.Add('<div class="full">')
    foreach ($paragraph in @(ConvertTo-ParagraphsHtml ([string](Get-Prop $Entry 'details')))) { $lines.Add($paragraph) }
    $undo = [string](Get-Prop $Entry 'undo')
    $shortcut = [string](Get-Prop $Entry 'shortcut')
    if ($undo -or $shortcut) {
        $lines.Add('<dl class="facts">')
        if ($undo) { $lines.Add("<dt>$($Ui.Undo)</dt><dd>$(ConvertTo-HtmlText (ConvertTo-OneLine $undo))</dd>") }
        if ($shortcut) { $lines.Add("<dt>$($Ui.Shortcut)</dt><dd>$(ConvertTo-ShortcutHtml $shortcut)</dd>") }
        $lines.Add('</dl>')
    }
    $lines.Add('</div>')
    $lines.Add('</details>')
    return $lines.ToArray()
}

function New-RelatedHtml {
    param($Source, [string]$HelpId, [string]$Locale, [string]$Target, $Ui)
    $items = [System.Collections.Generic.List[string]]::new()
    foreach ($rel in @(Get-Prop $Source 'related')) {
        $helpRef = Get-Prop $rel 'help'
        $pageRef = Get-Prop $rel 'pageId'
        $urlRef = Get-Prop $rel 'url'
        if ($helpRef) {
            $title = if ($helpRef -eq 'index') { $Ui.Index } else { Get-PageTitle $helpRef $Locale }
            if ($helpRef -ne 'index' -and $helpRef -notin $script:PageIds) {
                Add-Problem "help '$HelpId': related help '$helpRef' is not a page of the help map"; continue
            }
            if (-not $title) { Add-Problem "help '$HelpId': related help '$helpRef' has no title in $Locale"; continue }
            $href = Get-PageHref $helpRef $Locale $Target
            $items.Add("<li><a href=`"$href`"><b>$(ConvertTo-HtmlText $title)</b><span class=`"pill`">$($Ui.KindScreen)</span></a></li>")
        } elseif ($pageRef) {
            $row = $script:Manifest[[string]$pageRef]
            if ($null -eq $row) { Add-Problem "help '$HelpId': related pageId '$pageRef' is not in docs-pages-manifest.jsonl"; continue }
            if ((Get-Prop $row 'is_published') -eq $false) { Add-Problem "help '$HelpId': related pageId '$pageRef' is not published"; continue }
            $href = Get-SitePageHref ([string](Get-Prop $row 'canonical_path')) $Locale $Target
            $items.Add("<li><a href=`"$href`"><b>$(ConvertTo-HtmlText ([string](Get-Prop $row 'title')))</b><span class=`"pill gold`">$($Ui.KindGuide)</span></a></li>")
        } elseif ($urlRef) {
            if ($urlRef -notmatch '^https://') { Add-Problem "help '$HelpId': related url '$urlRef' is not https"; continue }
            $labels = Get-Prop $rel 'label'
            $label = Get-Prop $labels $Locale
            if (-not $label) { $label = Get-Prop $labels $script:SourceLocale }
            if (-not $label) { Add-Problem "help '$HelpId': related url '$urlRef' has no label"; continue }
            $items.Add("<li><a href=`"$(ConvertTo-HtmlText $urlRef)`"><b>$(ConvertTo-HtmlText ([string]$label))</b><span class=`"pill gold`">$($Ui.KindLink)</span></a></li>")
        } else {
            Add-Problem "help '$HelpId': a related entry has none of help, pageId, url"
        }
    }
    $items.Add("<li><a href=`"$(Get-PageHref 'index' $Locale $Target)`"><b>$(ConvertTo-HtmlText $Ui.Index)</b></a></li>")
    return @('<ul class="related">') + $items.ToArray() + @('</ul>')
}

function New-FooterHtml {
    param([string]$Locale, [string]$Target, $Ui, [string]$ProductName, $Capture)
    $stamp = $ProductName
    if ($Capture) { $stamp = "$($Ui.Captured) $ProductName $($Capture.version), $($Capture.date)" }
    return @(
        '<footer class="help-foot">',
        "<span>$(ConvertTo-HtmlText $stamp)</span>",
        "<a href=`"$(Get-PageHref 'index' $Locale $Target)`">$(ConvertTo-HtmlText $Ui.Index)</a>",
        "<a href=`"$($script:SupportUrl)`">$(ConvertTo-HtmlText $Ui.Support)</a>",
        '</footer>'
    )
}

function Get-ScreenshotNames {
    # The images a page publishes: none without the light one, the dark one beside it when it exists.
    param([string]$HelpId, [string]$Locale)
    $light = "$HelpId-$Locale-light.webp"
    if (-not (Test-FmsFileDoPath -LiteralPath (Join-Path $script:Cfg.ImageRoot $light) -PathType Leaf)) { return }
    $light
    $dark = "$HelpId-$Locale-dark.webp"
    if (Test-FmsFileDoPath -LiteralPath (Join-Path $script:Cfg.ImageRoot $dark) -PathType Leaf) { $dark }
}

function New-ScreenshotHtml {
    param([string]$HelpId, [string]$Locale, [string]$Target, [string]$Title)
    $names = @(Get-ScreenshotNames $HelpId $Locale)
    if ($names.Count -eq 0) { return @() }
    $light = $names[0]
    $hasDark = $names.Count -gt 1
    $dark = if ($hasDark) { $names[1] }
    $lightPath = Join-Path $script:Cfg.ImageRoot $light
    $alt = ConvertTo-HtmlText $Title
    if ($Target -eq 'portal') {
        $script:ImageCopies[(Join-Path (Join-Path $script:Cfg.OutPortal 'img') $light)] = $lightPath
        if ($hasDark) {
            $script:ImageCopies[(Join-Path (Join-Path $script:Cfg.OutPortal 'img') $dark)] = Join-Path $script:Cfg.ImageRoot $dark
        }
    }
    $lines = @('<figure class="shot">')
    if ($hasDark) {
        $lines += "<img class=`"on-light`" src=`"$(Get-ImageHref $Target $light)`" alt=`"$alt`">"
        $lines += "<img class=`"on-dark`" src=`"$(Get-ImageHref $Target $dark)`" alt=`"$alt`">"
    } else {
        $lines += "<img src=`"$(Get-ImageHref $Target $light)`" alt=`"$alt`">"
    }
    return $lines + @('</figure>')
}

function New-MarkImageHref {
    # The mark is one shared asset, not a per-locale screenshot, so its portal copy is owned by the page that shows it.
    param([string]$HelpId, [string]$Target, [string]$File)
    if ($Target -eq 'portal') {
        $destination = Join-Path (Join-Path $script:Cfg.OutPortal 'img') $File
        $script:ImageCopies[$destination] = Join-Path $script:Cfg.ImageRoot $File
        $script:ImageOwners[$destination] = $HelpId
    }
    return Get-ImageHref $Target $File
}

$script:ProductMarkFile = 'product-mark.png'
$script:ProductMarkDarkFile = 'product-mark-dark.png'

function New-ProductMarkHtml {
    # PRODUCT-IDENTITY rule 8: the help.head rendition (written by scripts/identity/build-identity.ps1) beside the title.
    # The title names the screen, not the product, so the picture stands alone and its alt is the product name (rule 11).
    # Rule 28: the transparent head takes the dark tones under the dark theme help.css follows.
    param([string]$HelpId, [string]$Target, [string]$ProductName)
    $href = New-MarkImageHref $HelpId $Target $script:ProductMarkFile
    $darkHref = New-MarkImageHref $HelpId $Target $script:ProductMarkDarkFile
    return "<picture><source media=`"(prefers-color-scheme: dark)`" srcset=`"$darkHref`">" +
        "<img class=`"product-mark`" src=`"$href`" width=`"48`" height=`"48`" alt=`"$(ConvertTo-HtmlText $ProductName)`"></picture>"
}

function Get-ViewGlyphIndex {
    # Read once per run; the rule itself is shared with the SVG exporter (lib/help-glyphs.ps1).
    if ($null -eq $script:ViewGlyphs) { $script:ViewGlyphs = Read-ViewGlyphIndex -RepoRoot $script:Cfg.Root }
    return $script:ViewGlyphs
}

function Get-GlyphSvg {
    # CONTEXT-HELP 0.6 item R: the glyph is the SVG export of the drawable the product ships (docs/icons/svg/),
    # inlined so it takes the page's text colour in both themes. A drawable with no export, or one the icon
    # declaration marks private identity artwork, has no glyph.
    param($Element, $Source = $null)
    $explicit = [string](Get-Prop $Element 'glyph')
    if ($explicit -eq 'none') { return '' }
    $drawable = Resolve-HelpElementGlyph -Index (Get-ViewGlyphIndex) -Source $Source -Element $Element
    if (-not $drawable) { return '' }
    if ($null -eq $script:GlyphCache) { $script:GlyphCache = @{} }
    if ($script:GlyphCache.ContainsKey($drawable)) { return $script:GlyphCache[$drawable] }
    $svgPath = Join-Path $script:Cfg.Root "docs/icons/svg/$drawable.svg"
    $html = ''
    if (Test-FmsFileDoPath -LiteralPath $svgPath -PathType Leaf) {
        $text = (Read-FmsFileDoText ($svgPath))
        if ($text -match '(?s)<svg[^>]*viewBox="([^"]+)"[^>]*>(.*)</svg>') {
            $inner = ($Matches[2] -replace '\s*\n\s*', '').Trim()
            $html = "<svg class=`"glyph`" viewBox=`"$($Matches[1])`" aria-hidden=`"true`" focusable=`"false`">$inner</svg>"
        }
    } elseif ($explicit) {
        Add-Problem "element '$(Get-Prop $Element 'id')': glyph '$explicit' has no export at docs/icons/svg/$explicit.svg"
    }
    $script:GlyphCache[$drawable] = $html
    return $html
}

function New-HeroHtml {
    param([string]$HelpId, [string]$Target, [string]$Title, [string]$Mark, [string]$ProductName)
    # CONTEXT-HELP 0.6 item Q: the mark precedes the title on the same line.
    $lines = @('<header class="hero">')
    $text = ConvertTo-HtmlText $Title
    if ($Mark -eq 'head') {
        $lines += "<img class=`"exchange-head`" src=`"$(New-MarkImageHref $HelpId $Target 'mark-full-256.png')`" width=`"128`" height=`"128`" alt=`"Media Exchange Server`">"
    }
    if ($Mark -eq 'inline') {
        $text += " <img class=`"exchange-inline`" src=`"$(New-MarkImageHref $HelpId $Target 'mark-24.png')`" width=`"24`" height=`"24`" alt=`"Media Exchange Server`">"
    }
    return $lines + @('<div class="title-line">', (New-ProductMarkHtml $HelpId $Target $ProductName), "<h1>$text</h1>", '</div>', '</header>')
}

function New-HelpPageBody {
    param($Source, [string]$HelpId, [string]$Locale, [string]$Target, [string]$ProductName)
    $ui = Get-Ui $Locale
    $block = Get-Prop (Get-Prop $Source 'locales') $Locale
    $title = ConvertTo-OneLine ([string](Get-Prop $block 'title'))
    $roots = @(Get-Prop $Source 'elements')
    $markerIds = @($roots | ForEach-Object { [string](Get-Prop $_ 'id') })
    $entries = Get-Prop $block 'elements'

    $body = [System.Collections.Generic.List[string]]::new()
    $indexHref = Get-PageHref 'index' $Locale $Target
    $body.Add("<nav class=`"help-crumbs`" aria-label=`"$(ConvertTo-HtmlText $ui.Index)`">")
    $body.Add("<a href=`"$indexHref`">$(ConvertTo-HtmlText $ui.Index)</a><span class=`"sep`" aria-hidden=`"true`">/</span><span>$(ConvertTo-HtmlText $title)</span>")
    $body.Add('</nav>')
    foreach ($line in @(New-HeroHtml $HelpId $Target $title ([string](Get-Prop $Source 'mark')) $ProductName)) { $body.Add($line) }

    $body.Add("<h2>$($ui.Purpose)</h2>")
    foreach ($paragraph in @(ConvertTo-ParagraphsHtml ([string](Get-Prop $block 'purpose')) 'lead')) { $body.Add($paragraph) }

    foreach ($line in @(New-ScreenshotHtml $HelpId $Locale $Target $title)) { $body.Add($line) }

    $body.Add("<h2>$($ui.Order)</h2>")
    $steps = @(Get-Prop $block 'steps')
    if ($steps.Count -gt 0) {
        $body.Add('<ol class="order">')
        foreach ($step in $steps) { $body.Add('<li>' + (ConvertTo-StepHtml ([string]$step) $markerIds) + '</li>') }
        $body.Add('</ol>')
    } else {
        $body.Add('<p class="order-note">' + (ConvertTo-HtmlText (ConvertTo-OneLine ([string](Get-Prop $block 'orderNote')))) + '</p>')
    }

    if ($roots.Count -gt 0) {
        $body.Add("<h2>$($ui.Elements)</h2>")
        $body.Add('<div class="elements">')
        $rendered = @{}
        foreach ($root in $roots) {
            $id = [string](Get-Prop $root 'id')
            $entry = Get-Prop $entries $id
            if ($null -eq $entry) { continue }
            $number = [array]::IndexOf($markerIds, $id) + 1
            $name = Resolve-ElementName -Element $root -HelpId $HelpId -Locale $Locale -Entry $entry
            $rendered[$id] = New-ElementHtml -Id $id -Number $number -Name $name -Entry $entry -Ui $ui -Glyph (Get-GlyphSvg -Element $root -Source $Source)
        }
        $groups = @(Get-Prop $block 'groups')
        if ($groups.Count -gt 0) {
            $shown = [System.Collections.Generic.List[string]]::new()
            foreach ($group in $groups) {
                $body.Add("<h3>$(ConvertTo-HtmlText (ConvertTo-OneLine ([string](Get-Prop $group 'title'))))</h3>")
                foreach ($member in @(Get-Prop $group 'elements')) {
                    if ($rendered.ContainsKey($member)) { foreach ($line in $rendered[$member]) { $body.Add($line) } }
                    $shown.Add([string]$member)
                }
            }
            if (($shown -join ',') -cne ($markerIds -join ',')) {
                $null = $script:Notes.Add("help '$HelpId' [$Locale]: group order differs from marker order, so the marker numbers on the page do not run 1..n")
            }
        } else {
            foreach ($id in $markerIds) {
                if ($rendered.ContainsKey($id)) { foreach ($line in $rendered[$id]) { $body.Add($line) } }
            }
        }
        $body.Add('</div>')
    }

    $body.Add("<h2>$($ui.Related)</h2>")
    foreach ($line in (New-RelatedHtml -Source $Source -HelpId $HelpId -Locale $Locale -Target $Target -Ui $ui)) { $body.Add($line) }
    $images = @(Get-ScreenshotNames $HelpId $Locale)
    $capture = Get-HelpPageCapture -Records $script:Captures -ImageRoot $script:Cfg.ImageRoot -ImageNames $images
    if ($images.Count -gt 0 -and $null -eq $capture) { $null = $script:Unrecorded.Add($HelpId) }
    foreach ($line in (New-FooterHtml -Locale $Locale -Target $Target -Ui $ui -ProductName $ProductName -Capture $capture)) { $body.Add($line) }
    return $body.ToArray()
}

function Get-SortKey {
    # Sorts Latin before Cyrillic and Cyrillic by the alphabets of ru and uk (ordinal order puts the letters they do not
    # share after the last letter). No culture is read, so a Windows and a Linux run write the same page.
    param([string]$Text)
    $alphabet = 'абвгґдеёєжзиіїйклмнопрстуфхцчшщъыьэюя'
    $key = [System.Text.StringBuilder]::new()
    foreach ($char in $Text.ToLowerInvariant().ToCharArray()) {
        $at = $alphabet.IndexOf($char)
        if ($at -ge 0) { $null = $key.Append([char](0x3000 + $at)) } else { $null = $key.Append($char) }
    }
    return $key.ToString()
}

function New-SubjectIndexHtml {
    # Every page title and element name of the locale, once, linking each page that carries it once.
    param($Sources, [string]$Locale, [string]$Target, $Ui)
    $subjects = @{}
    $note = {
        param([string]$Name, [string]$PageId, [string]$Href, [string]$PageTitle)
        $key = Get-SortKey $Name
        if (-not $subjects.ContainsKey($key)) { $subjects[$key] = [pscustomobject]@{ Name = $Name; Links = [ordered]@{} } }
        if (-not $subjects[$key].Links.Contains($PageId)) { $subjects[$key].Links[$PageId] = [pscustomobject]@{ Href = $Href; Title = $PageTitle } }
    }
    foreach ($id in $script:PageIds) {
        $source = $Sources[$id]
        $pageTitle = Get-PageTitle $id $Locale
        if (-not $pageTitle) { continue }
        $pageHref = Get-PageHref $id $Locale $Target
        & $note $pageTitle $id $pageHref $pageTitle
        $entries = Get-Prop (Get-Prop (Get-Prop $source 'locales') $Locale) 'elements'
        foreach ($element in @(Get-Prop $source 'elements')) {
            $elementId = [string](Get-Prop $element 'id')
            $entry = Get-Prop $entries $elementId
            if ($null -eq $entry) { continue }
            $name = Resolve-ElementName -Element $element -HelpId $id -Locale $Locale -Entry $entry
            if ($name) { & $note $name $id "$pageHref#$elementId" $pageTitle }
        }
    }
    $lines = [System.Collections.Generic.List[string]]::new()
    $lines.Add("<h2 id=`"subjects`">$(ConvertTo-HtmlText $Ui.Subjects)</h2>")
    $lines.Add('<ul class="subjects">')
    [string[]]$keys = @($subjects.Keys)
    [Array]::Sort($keys, [StringComparer]::Ordinal)
    foreach ($key in $keys) {
        $subject = $subjects[$key]
        $links = foreach ($link in $subject.Links.Values) { "<a href=`"$($link.Href)`">$(ConvertTo-HtmlText $link.Title)</a>" }
        $lines.Add("<li><b>$(ConvertTo-HtmlText $subject.Name)</b> $($links -join ', ')</li>")
    }
    $lines.Add('</ul>')
    return $lines.ToArray()
}

function New-TermsHtml {
    # The glossary of DOC-EXTERNAL-QUALITY rule 1. A name starts with a capital only where the term base writes one.
    param([string]$Locale, $Ui)
    $rows = @{}
    foreach ($term in $script:Terms) {
        $name = ConvertTo-OneLine $term.Names[$Locale]
        # The id breaks a tie, so two terms that share a name in one locale keep a stable order.
        $key = (Get-SortKey $name) + [char]0 + $term.Id
        $rows[$key] = [pscustomobject]@{ Id = $term.Id; Name = $name; Definition = ConvertTo-OneLine $term.Definitions[$Locale] }
    }
    [string[]]$keys = @($rows.Keys)
    [Array]::Sort($keys, [StringComparer]::Ordinal)
    $lines = [System.Collections.Generic.List[string]]::new()
    $lines.Add("<h2 id=`"terms`">$(ConvertTo-HtmlText $Ui.Terms)</h2>")
    $lines.Add('<dl class="terms">')
    foreach ($row in @($keys | ForEach-Object { $rows[$_] })) {
        $lines.Add("<dt id=`"term-$($row.Id)`">$(ConvertTo-HtmlText $row.Name)</dt><dd>$(ConvertTo-HtmlText $row.Definition)</dd>")
    }
    $lines.Add('</dl>')
    return $lines.ToArray()
}

function New-IndexPageBody {
    param($Source, $Sources, [string]$Locale, [string]$Target, [string]$ProductName)
    $ui = Get-Ui $Locale
    $block = Get-Prop (Get-Prop $Source 'locales') $Locale
    $title = ConvertTo-OneLine ([string](Get-Prop $block 'title'))
    $body = [System.Collections.Generic.List[string]]::new()
    $body.Add('<header class="hero">')
    $body.Add('<div class="title-line">')
    $body.Add((New-ProductMarkHtml 'index' $Target $ProductName))
    $body.Add("<h1>$(ConvertTo-HtmlText $title)</h1>")
    $body.Add('</div>')
    $body.Add('</header>')
    foreach ($paragraph in @(ConvertTo-ParagraphsHtml ([string](Get-Prop $block 'purpose')) 'lead')) { $body.Add($paragraph) }
    $body.Add('<ul class="related">')
    foreach ($id in $script:PageIds) {
        $pageTitle = Get-PageTitle $id $Locale
        if (-not $pageTitle) { Add-Problem "help index: page '$id' has no title in $Locale"; continue }
        $body.Add("<li><a href=`"$(Get-PageHref $id $Locale $Target)`"><b>$(ConvertTo-HtmlText $pageTitle)</b></a></li>")
    }
    $body.Add('</ul>')
    foreach ($line in (New-SubjectIndexHtml -Sources $Sources -Locale $Locale -Target $Target -Ui $ui)) { $body.Add($line) }
    foreach ($line in (New-TermsHtml -Locale $Locale -Ui $ui)) { $body.Add($line) }
    foreach ($line in (New-FooterHtml -Locale $Locale -Target $Target -Ui $ui -ProductName $ProductName)) { $body.Add($line) }
    return $body.ToArray()
}

function New-PageHtml {
    param([string]$Locale, [string]$Target, [string]$DocTitle, [string[]]$Main)
    $dir = if ($script:RtlLocales -contains $Locale) { 'rtl' } else { 'ltr' }
    # DOC-EXTERNAL-QUALITY item O: a portal copy is built for the application, without the identity and get-it blocks
    # a visitor from a search needs, so it stays crawlable (no robots.txt block) but out of the index. The in-app copy is
    # an offline asset, not a page of any site.
    $robots = if ($Target -eq 'portal') { @('<meta name="robots" content="noindex">') } else { @() }
    # CONTEXT-HELP 0.6 item Q: the favicon is the site's web.favicon-* rendition, two levels above documentation/help/.
    # The in-app WebView shows no tab, so the asset copy links none.
    $favicon = if ($Target -eq 'portal') {
        @('<link rel="icon" type="image/svg+xml" href="../../favicon.svg">', '<link rel="icon" type="image/x-icon" href="../../favicon.ico">')
    } else { @() }
    $head = @(
        '<!doctype html>',
        "<html lang=`"$Locale`" dir=`"$dir`">",
        '<head>',
        '<meta charset="utf-8">',
        '<meta name="viewport" content="width=device-width, initial-scale=1">',
        '<meta name="referrer" content="no-referrer">',
        '<meta name="color-scheme" content="light dark">'
    ) + $robots + @(
        "<title>$(ConvertTo-HtmlText $DocTitle)</title>",
        "<link rel=`"stylesheet`" href=`"$(Get-CssHref $Target)`">"
    ) + $favicon + @(
        '</head>',
        '<body class="help">',
        '<main class="container">'
    )
    return (($head + $Main + @('</main>', '</body>', '</html>')) -join "`n") + "`n"
}

function Test-PageRules {
    # CONTEXT-HELP rule 12, checked on what is about to be written: no script, no URL outside an <a href>.
    param([string]$Path, [string]$Html)
    if ($Html -match '(?i)<script') { Add-Problem "${Path}: contains a <script>" }
    $stripped = [regex]::Replace($Html, 'href="[^"]*"', 'href=""')
    if ($stripped -match 'https?://') { Add-Problem "${Path}: a URL outside an <a href> (put links in 'related')" }
}

# ---------- registry ----------

function Sync-RegistryHelpExclusions {
    # The portal copies sit under the registry's documentation/*/*.html glob but are not site pages
    # (CONTEXT-HELP rule 10), so each needs a sitemap_exclude row. The producer writes them, because a regeneration
    # that adds a page would otherwise leave the registry gate red until another script is remembered.
    # Returns the number of rows now derived, or -1 when there is nothing to sync.
    $defaultPortal = [System.IO.Path]::GetFullPath((Join-Path $script:Cfg.Root 'documentation/help'))
    if (-not $script:Cfg.OutPortal.TrimEnd('\', '/').Equals($defaultPortal.TrimEnd('\', '/'), [StringComparison]::OrdinalIgnoreCase)) { return -1 }
    $registryPath = Join-Path $script:Cfg.Root 'dev/DOCUMENT_REGISTRY.jsonl'
    if (-not (Test-FmsFileDoPath -LiteralPath $registryPath -PathType Leaf)) {
        $registryPath = Join-Path $script:Cfg.Root 'docs/DOCUMENT_REGISTRY.jsonl'
    }
    if (-not (Test-FmsFileDoPath -LiteralPath $registryPath -PathType Leaf)) { return -1 }
    $records = Read-JsonlRecords -Path (Join-Path $script:Cfg.Root 'docs/site-redirects.jsonl')
    $helpPaths = Get-HelpPagePaths -SiteRoot $script:Cfg.Root
    $text = (Read-FmsFileDoText ($registryPath))
    $synced = Get-RegistryWithDerivedExclusions -RegistryText $text -Records $records -HelpPagePaths $helpPaths
    if ($synced -cne $text) { (Write-FmsFileDoText ($registryPath) ($synced) ([System.Text.UTF8Encoding]::new($false))) }
    return $helpPaths.Count
}

# ---------- check ----------

function ConvertTo-Comparable {
    # The doc-stamp div is added after generation by stamp-doc-dates.ps1, so it decides no -Check verdict.
    param([string]$Text)
    return (Remove-DocStamp $Text).Replace("`r`n", "`n")
}

function Invoke-DiskCheck {
    # -Check: nothing is written. A file that differs from its render, a render with no file, and a page file no
    # source renders are the findings.
    param([Parameter(Mandatory)]$Outputs)
    $findings = [System.Collections.Generic.List[string]]::new()
    $utf8 = [System.Text.UTF8Encoding]::new($false)
    $relativeTo = { param($path) [System.IO.Path]::GetRelativePath($script:Cfg.Root, $path).Replace('\', '/') }
    foreach ($output in $Outputs) {
        if (-not (Test-FmsFileDoPath -LiteralPath $output.Path -PathType Leaf)) { $findings.Add("MISSING-FILE $(& $relativeTo $output.Path) is not on disk"); continue }
        $onDisk = (Read-FmsFileDoText ($output.Path) ($utf8))
        if ((ConvertTo-Comparable $onDisk) -cne (ConvertTo-Comparable $output.Text)) {
            $findings.Add("STALE-FILE $(& $relativeTo $output.Path) differs from what its sources render to")
        }
    }
    foreach ($destination in $script:ImageCopies.Keys) {
        if (-not (Test-FmsFileDoPath -LiteralPath $destination -PathType Leaf)) { $findings.Add("MISSING-FILE $(& $relativeTo $destination) is not on disk"); continue }
        if ((Get-FmsFileDoSha256 -Path $script:ImageCopies[$destination] -Upper) -ne (Get-FmsFileDoSha256 -Path $destination -Upper)) {
            $findings.Add("STALE-FILE $(& $relativeTo $destination) differs from its screenshot")
        }
    }
    $expected = [System.Collections.Generic.HashSet[string]]::new(
        [string[]]@($Outputs | ForEach-Object { [System.IO.Path]::GetFullPath($_.Path) }), [StringComparer]::OrdinalIgnoreCase)
    $folders = @($script:Cfg.Locales | ForEach-Object { Join-Path $script:Cfg.OutAssets $_ }) + @($script:Cfg.OutPortal)
    foreach ($folder in $folders) {
        if (-not (Test-FmsFileDoPath -LiteralPath $folder -PathType Container)) { continue }
        foreach ($file in Get-FmsFileDoChildItem -LiteralPath $folder -File -Filter '*.html') {
            if (-not $expected.Contains($file.FullName)) { $findings.Add("ORPHAN-FILE $(& $relativeTo $file.FullName) has no source") }
        }
    }
    foreach ($note in $script:Notes) { Write-Host "note: $note" }
    foreach ($finding in $findings) { Write-Host $finding }
    if ($findings.Count -gt 0) {
        Write-Host "generate-help-pages: FAIL ($($findings.Count) file(s) out of step; run scripts/docs/help/generate-help-pages.ps1)"
        return 1
    }
    Write-Host "generate-help-pages: PASS (checked=$(@($Outputs).Count + $script:ImageCopies.Count) pages=$($script:PageIds.Count) locales=$($script:Cfg.Locales -join ','))"
    return 0
}

# ---------- main ----------

function Invoke-Main {
    Initialize-Config
    $missing = @($script:Cfg.MapPath, $script:Cfg.PageManifest, $script:Cfg.CssSource, $script:Cfg.Termbase,
        (Join-Path $script:Cfg.ResRoot 'values')) | Where-Object { -not (Test-FmsFileDoPath -LiteralPath $_) }
    if ($missing) {
        foreach ($path in $missing) { Write-Problem "input not found: $path" }
        return 2
    }

    $map = Read-JsonFile $script:Cfg.MapPath
    if ($null -eq $map) { $script:Problems | ForEach-Object { Write-Problem $_ }; return 1 }
    $script:PageIds = Get-HelpMapPages $map
    $selectedIds = @($HelpIds | ForEach-Object { $_ -split ',' } | ForEach-Object { $_.Trim() } |
        Where-Object { $_ } | Select-Object -Unique)
    $writeAll = $selectedIds.Count -eq 0 -or $Check.IsPresent
    $unknownIds = @($selectedIds | Where-Object { $_ -ne 'index' -and $_ -notin $script:PageIds })
    if ($unknownIds.Count -gt 0) {
        Write-Problem "unknown help ids: $($unknownIds -join ', ')"
        return 1
    }
    Import-PageManifest

    $sources = [ordered]@{}
    foreach ($id in $script:PageIds) { $sources[$id] = Read-HelpSource -Id $id }
    $indexSource = Read-HelpSource -Id 'index' -IsIndex
    Import-Termbase
    try { $script:Captures = Read-HelpCaptureRecords -ImageRoot $script:Cfg.ImageRoot }
    catch { Add-Problem "capture record: $($_.Exception.Message)" }
    if ($script:Problems.Count -gt 0) {
        foreach ($problem in $script:Problems) { Write-Problem $problem }
        return 1
    }

    $productName = [string](Get-Prop $map 'product')
    if (-not $productName) { $productName = 'Fast Media Sorter & Organizer' }
    $outputs =[System.Collections.Generic.List[object]]::new()
    foreach ($locale in $script:Cfg.Locales) {
        $ui = Get-Ui $locale
        foreach ($target in 'assets', 'portal') {
            foreach ($id in $script:PageIds) {
                $body = New-HelpPageBody -Source $sources[$id] -HelpId $id -Locale $locale -Target $target -ProductName $productName
                $docTitle = "$($ui.Help) - $(Get-PageTitle $id $locale)"
                $path = Get-OutputPath $id $locale $target
                $html = New-PageHtml -Locale $locale -Target $target -DocTitle $docTitle -Main $body
                Test-PageRules -Path $path -Html $html
                if ($writeAll -or $id -in $selectedIds) {
                    $outputs.Add([pscustomobject]@{ Path = $path; Text = $html })
                }
            }
            $body = New-IndexPageBody -Source $indexSource -Sources $sources -Locale $locale -Target $target -ProductName $productName
            $path = Get-OutputPath 'index' $locale $target
            $html = New-PageHtml -Locale $locale -Target $target -DocTitle (Get-PageTitle 'index' $locale) -Main $body
            Test-PageRules -Path $path -Html $html
            if ($writeAll -or 'index' -in $selectedIds) {
                $outputs.Add([pscustomobject]@{ Path = $path; Text = $html })
            }
        }
    }
    if ($script:Problems.Count -gt 0) {
        foreach ($problem in $script:Problems) { Write-Problem $problem }
        return 1
    }
    if ($script:Unrecorded.Count -gt 0) {
        $null = $script:Notes.Add("screenshots without a matching capture record, so their footer names no version or date (recapture with capture-help-screenshots.ps1): $(@($script:Unrecorded) -join ', ')")
    }

    $css =(Get-FmsFileDoContent -LiteralPath $script:Cfg.CssSource -Raw -Encoding UTF8).Replace("`r`n", "`n").TrimEnd() + "`n"
    $outputs.Add([pscustomobject]@{ Path = Join-Path $script:Cfg.OutAssets 'help.css'; Text = $css })
    $outputs.Add([pscustomobject]@{ Path = Join-Path $script:Cfg.OutPortal 'help.css'; Text = $css })

    if ($Check) { return Invoke-DiskCheck -Outputs $outputs }

    $written = 0
    foreach ($output in $outputs) { if (Write-TextFile -Path $output.Path -Text $output.Text) { $written++ } }
    $selectedImageCount = 0
    $imageLocales = ($script:Cfg.Locales | ForEach-Object { [regex]::Escape($_) }) -join '|'
    foreach ($destination in $script:ImageCopies.Keys) {
        $imageName = [System.IO.Path]::GetFileName($destination)
        $selectedImage = if ($script:ImageOwners.ContainsKey($destination)) {
            $script:ImageOwners[$destination] -in $selectedIds
        } else {
            @($selectedIds | Where-Object {
                $imageName -match ('^' + [regex]::Escape($_) + '-(?:' + $imageLocales + ')-')
            }).Count -gt 0
        }
        if (-not $writeAll -and -not $selectedImage) { continue }
        $selectedImageCount++
        if (Copy-FileIfChanged -Source $script:ImageCopies[$destination] -Destination $destination) { $written++ }
    }
    $excluded = Sync-RegistryHelpExclusions
    foreach ($note in $script:Notes) { Write-Host "note: $note" }
    $total = $outputs.Count + $selectedImageCount
    $registryNote = if ($excluded -ge 0) { " registry-exclusions=$excluded" } else { '' }
    Write-Host "generate-help-pages: PASS (files=$total written=$written pages=$($script:PageIds.Count) locales=$($script:Cfg.Locales -join ',')$registryNote)"
    return 0
}

try {
    $code = Invoke-Main
} catch {
    Write-Problem $_.Exception.Message
    $code = 1
}
exit $code
