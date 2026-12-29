<#
.SYNOPSIS
    Shared helpers of the site-address tooling: the redirect manifest, the forwarder page it produces and
    the sets of pages the site publishes (S4097).

.DESCRIPTION
    Dot-sourced by scripts/docs/generate-site-redirects.ps1, scripts/docs/retire-docs-page.ps1 and
    scripts/quality/assert-site-addresses.ps1, so the page the generator writes and the page the gate
    compares against come from one function. Returns values and never exits.
#>
$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } }; function Read-FmsFileDoLines { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllLines($Path,$Encoding) } else { [IO.File]::ReadAllLines($Path) } } }

Set-StrictMode -Version Latest

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

$script:SiteAddressesRepoRoot = Split-Path -Parent (Split-Path -Parent (Split-Path -Parent $PSScriptRoot))
. (Join-Path $script:SiteAddressesRepoRoot 'scripts/utils/ticket-id-grammar.ps1')

. (Join-Path $PSScriptRoot 'site-base.ps1')
$script:SiteBaseUrl = Get-SiteBaseUrl
$script:ForwarderMarkerRegex = '<meta\s+name="fms-forwarder"\s+content="(moved|retired)"'
# Hubs and indexes written by their own generators or by hand, not by generate-docs-pages.ps1.
# documentation/help/ is written by scripts/docs/help/generate-help-pages.ps1 (CONTEXT-HELP, S4288).
$script:DeclaredHubRegex = '^documentation/((index|overview|subject-index)(-ru|-uk)?\.html|design-system/index\.html|general/glossary(-ru|-uk)?\.html|help/[a-z0-9-]+(-ru|-uk)?\.html)$'

function Read-JsonlRecords {
    param([Parameter(Mandatory)][string]$Path)
    $records = [System.Collections.Generic.List[object]]::new()
    if (-not (Test-FmsFileDoPath -LiteralPath $Path)) { return , $records }
    foreach ($line in @(Read-FmsFileDoLines ($Path) ([Text.Encoding]::UTF8))) {
        if ([string]::IsNullOrWhiteSpace($line)) { continue }
        $records.Add(($line | ConvertFrom-Json))
    }
    return , $records
}

function Get-ForwarderAddressError {
    param([string]$Address, [string]$Field)
    if ([string]::IsNullOrWhiteSpace($Address)) { return "$Field is empty" }
    if ($Address -match '^(/|[a-zA-Z]+:)' -or $Address.Contains('\') -or $Address -match '(^|/)\.\.(/|$)') {
        return "$Field '$Address' must be a site-relative path without '..' or a leading slash"
    }
    if ($Address -notmatch '\.html$') { return "$Field '$Address' must end in .html" }
    return $null
}

function Test-RedirectRecord {
    param([Parameter(Mandatory)]$Record)
    $errors = [System.Collections.Generic.List[string]]::new()
    $props = $Record.PSObject.Properties.Name
    foreach ($name in 'from_path', 'to_path', 'reason', 'ticket', 'date') {
        if ($props -notcontains $name) { $errors.Add("missing field '$name'") }
    }
    if ($errors.Count -gt 0) { return , $errors }
    $fromError = Get-ForwarderAddressError -Address $Record.from_path -Field 'from_path'
    if ($fromError) { $errors.Add($fromError) }
    if ($null -ne $Record.to_path) {
        $toError = Get-ForwarderAddressError -Address $Record.to_path -Field 'to_path'
        if ($toError) { $errors.Add($toError) }
        if ($Record.to_path -eq $Record.from_path) { $errors.Add('to_path equals from_path') }
    }
    if ([string]::IsNullOrWhiteSpace($Record.reason)) { $errors.Add('reason is empty') }
    $grammarRoot = if ($env:SZA_PROJECT_ROOT) { $env:SZA_PROJECT_ROOT } else { $script:SiteAddressesRepoRoot }
    if (-not (Test-TicketId -Id ([string]$Record.ticket) -RepoRoot $grammarRoot)) {
        $errors.Add("ticket '$($Record.ticket)' is not a $(Get-TicketIdDisplay -RepoRoot $grammarRoot) id")
    }
    if ($Record.date -notmatch '^\d{4}-\d{2}-\d{2}$') { $errors.Add("date '$($Record.date)' is not yyyy-MM-dd") }
    return , $errors
}

function Get-RelativeAddress {
    param([Parameter(Mandatory)][string]$From, [Parameter(Mandatory)][string]$To)
    $base = [Uri]::new("http://site.invalid/$From")
    $target = [Uri]::new("http://site.invalid/$To")
    $relative = $base.MakeRelativeUri($target).ToString()
    if ([string]::IsNullOrEmpty($relative)) { return [IO.Path]::GetFileName($To) }
    return $relative
}

# Byte-exact page for a record. No front matter, so Jekyll copies it verbatim and the file's own path is
# its address; the page therefore never declares a permalink and never reaches the sitemap.
function Get-ForwarderHtml {
    param([Parameter(Mandatory)]$Record)
    $from = [string]$Record.from_path
    $moved = $null -ne $Record.to_path
    $homeRel = Get-RelativeAddress -From $from -To 'documentation/index.html'
    $landingRel = Get-RelativeAddress -From $from -To 'index.html'
    $lines = [System.Collections.Generic.List[string]]::new()
    $lines.Add('<!DOCTYPE html>')
    $lines.Add('<html lang="en">')
    $lines.Add('<head>')
    $lines.Add('    <meta charset="UTF-8">')
    $lines.Add('    <meta name="viewport" content="width=device-width, initial-scale=1.0">')
    $lines.Add('    <meta name="color-scheme" content="light dark">')
    $lines.Add('    <meta name="robots" content="noindex">')
    if ($moved) {
        $toRel = Get-RelativeAddress -From $from -To ([string]$Record.to_path)
        $lines.Add('    <meta name="fms-forwarder" content="moved">')
        $lines.Add('    <title>Page moved - Fast Media Sorter</title>')
        $lines.Add("    <link rel=`"canonical`" href=`"$script:SiteBaseUrl/$($Record.to_path)`">")
        $lines.Add("    <meta http-equiv=`"refresh`" content=`"0; url=$toRel`">")
        $lines.Add('</head>')
        $lines.Add('<body style="font-family: system-ui, sans-serif; max-width: 40rem; margin: 3rem auto; padding: 0 1rem;">')
        $lines.Add("    <p lang=`"en`">This page has moved. <a href=`"$toRel`">Open the new address</a>.</p>")
        $lines.Add("    <p lang=`"ru`">Эта страница переехала. <a href=`"$toRel`">Открыть новый адрес</a>.</p>")
        $lines.Add("    <p lang=`"uk`">Ця сторінка переїхала. <a href=`"$toRel`">Відкрити нову адресу</a>.</p>")
    } else {
        $lines.Add('    <meta name="fms-forwarder" content="retired">')
        $lines.Add('    <title>Page removed - Fast Media Sorter</title>')
        $lines.Add('</head>')
        $lines.Add('<body style="font-family: system-ui, sans-serif; max-width: 40rem; margin: 3rem auto; padding: 0 1rem;">')
        $lines.Add("    <p lang=`"en`">This page was removed together with the feature it described. Go to the <a href=`"$homeRel`">documentation home</a> or the <a href=`"$landingRel`">landing page</a>.</p>")
        $lines.Add("    <p lang=`"ru`">Эта страница убрана вместе с функцией, которую она описывала. Перейдите на <a href=`"$homeRel`">главную документации</a> или на <a href=`"$landingRel`">главную страницу сайта</a>.</p>")
        $lines.Add("    <p lang=`"uk`">Цю сторінку прибрано разом з функцією, яку вона описувала. Перейдіть на <a href=`"$homeRel`">головну документації</a> або на <a href=`"$landingRel`">головну сторінку сайту</a>.</p>")
    }
    $lines.Add('</body>')
    $lines.Add('</html>')
    return (($lines -join "`n") + "`n")
}

# Every documentation/ page generate-docs-pages.ps1 produces, keyed by its repo-relative path.
function Get-RecipeOutputs {
    param([Parameter(Mandatory)][string]$RepoRoot)
    $outputs = @{}
    foreach ($dir in 'recipes', 'recipes-ru', 'recipes-uk') {
        $contentDir = Join-Path $RepoRoot "docs/content/$dir"
        if (-not (Test-FmsFileDoPath -LiteralPath $contentDir)) { continue }
        foreach ($file in Get-FmsFileDoChildItem -LiteralPath $contentDir -Filter *.md -File) {
            $text = (Read-FmsFileDoText ($file.FullName))
            $pageId = if ($text -match '(?m)^page_id:\s*["'']?([^"''\r\n]+?)["'']?\s*$') { $Matches[1] } else { $null }
            $path = if ($text -match '(?m)^canonical_url:\s*["'']?(documentation/[^"''\s]+\.html)') {
                $Matches[1]
            } else {
                'documentation/' + [IO.Path]::ChangeExtension($file.Name, '.html')
            }
            $outputs[$path] = [pscustomobject]@{ PageId = $pageId; Source = "docs/content/$dir/$($file.Name)" }
        }
    }
    return $outputs
}

$script:PublishedAddressCache = @{}

# The permalink of a page, read from the first lines of its front matter; $null for a file without one.
function Read-FrontMatterPermalink {
    param([Parameter(Mandatory)][string]$FullName)
    $reader = [IO.StreamReader]::new($FullName)
    try {
        if ($reader.ReadLine() -notmatch '^---\s*$') { return $null }
        for ($i = 0; $i -lt 80; $i++) {
            $line = $reader.ReadLine()
            if ($null -eq $line -or $line -match '^---\s*$') { return $null }
            if ($line -match '^permalink:\s*["'']?([^"''\s]+)') { return $Matches[1] }
        }
        return $null
    } finally { $reader.Dispose() }
}

# Every address the site answers, as a hashtable from the site-relative address ('docs/howto/index-uk.html')
# to the repo-relative file that serves it. Jekyll's source is the repository root: _config.yml `exclude`
# entries and `_`/`.`-prefixed paths are not published, a page with a `permalink:` is served there and any
# other file at its own path. Same rules as the published set of scripts/quality/assert-docs-crosslinks.ps1.
function Get-PublishedAddresses {
    param([Parameter(Mandatory)][string]$RepoRoot)
    $root = [IO.Path]::GetFullPath($RepoRoot).TrimEnd('\', '/')
    if ($script:PublishedAddressCache.ContainsKey($root)) { return $script:PublishedAddressCache[$root] }
    $exclude = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
    foreach ($n in 'node_modules', 'vendor', 'Gemfile', 'Gemfile.lock') { [void]$exclude.Add($n) }
    $configPath = Join-Path $root '_config.yml'
    if (Test-FmsFileDoPath -LiteralPath $configPath) {
        $inExclude = $false
        foreach ($line in @(Read-FmsFileDoLines ($configPath))) {
            if ($line -match '^exclude:\s*$') { $inExclude = $true; continue }
            if ($inExclude) {
                if ($line -match '^\s+-\s+["'']?([^"''\s#]+)') { [void]$exclude.Add($Matches[1].TrimEnd('/')) }
                elseif ($line -match '^\S') { $inExclude = $false }
            }
        }
    }
    # Jekyll also takes a nested path ('docs/media-exchange-portal/README.md'); a top-level name test
    # alone would count such a file as published.
    $nestedExclude = @($exclude | Where-Object { $_.Contains('/') })
    $addresses = @{}
    $top = Get-FmsFileDoChildItem -LiteralPath $root -Force | Where-Object { $_.Name -notmatch '^[._]' -and -not $exclude.Contains($_.Name) }
    foreach ($entry in $top) {
        $files = if ($entry.PSIsContainer) {
            Get-FmsFileDoChildItem -LiteralPath $entry.FullName -Recurse -File -Force |
                Where-Object { $_.FullName.Substring($root.Length) -notmatch '[\\/][._]' }
        } else { @($entry) }
        foreach ($file in $files) {
            $rel = $file.FullName.Substring($root.Length + 1).Replace('\', '/')
            if (@($nestedExclude | Where-Object { $rel -ieq $_ -or $rel.StartsWith("$_/", [StringComparison]::OrdinalIgnoreCase) }).Count -gt 0) { continue }
            $isPage = $file.Extension -in '.md', '.markdown', '.html'
            $permalink = if ($isPage) { Read-FrontMatterPermalink -FullName $file.FullName } else { $null }
            $address = if ($permalink) { $permalink.TrimStart('/') }
            elseif ($file.Extension -in '.md', '.markdown') { $rel -replace '\.(md|markdown)$', '.html' }
            else { $rel }
            if ($address -eq '' -or $address.EndsWith('/')) { $address += 'index.html' }
            $addresses[$address] = $rel
        }
    }
    $script:PublishedAddressCache[$root] = $addresses
    return $addresses
}

# True when the repository serves something at the address (a trailing slash means its index page).
function Test-SiteAddressExists {
    param([Parameter(Mandatory)][string]$RepoRoot, [Parameter(Mandatory)][string]$Address)
    $normalized = $Address.TrimStart('/')
    if ($normalized -eq '' -or $normalized.EndsWith('/')) { $normalized += 'index.html' }
    return (Get-PublishedAddresses -RepoRoot $RepoRoot).ContainsKey($normalized)
}

# Html files that can carry a forwarder: the documentation tree, docs/ and the site root.
function Get-SiteHtmlFiles {
    param([Parameter(Mandatory)][string]$RepoRoot)
    $files = [System.Collections.Generic.List[object]]::new()
    $docsTree = Join-Path $RepoRoot 'documentation'
    if (Test-FmsFileDoPath -LiteralPath $docsTree) {
        foreach ($f in Get-FmsFileDoChildItem -LiteralPath $docsTree -Recurse -Filter *.html -File) { $files.Add($f) }
    }
    $docsDir = Join-Path $RepoRoot 'docs'
    if (Test-FmsFileDoPath -LiteralPath $docsDir) {
        foreach ($f in Get-FmsFileDoChildItem -LiteralPath $docsDir -Filter *.html -File) { $files.Add($f) }
    }
    foreach ($f in Get-FmsFileDoChildItem -LiteralPath $RepoRoot -Filter *.html -File) { $files.Add($f) }
    return , $files
}

function Get-RepoRelativePath {
    param([Parameter(Mandatory)][string]$RepoRoot, [Parameter(Mandatory)][string]$FullName)
    $rootFull = [IO.Path]::GetFullPath($RepoRoot).TrimEnd('\', '/')
    return $FullName.Substring($rootFull.Length + 1).Replace('\', '/')
}

# The registry refuses a file under an indexable record that neither declares a permalink nor is named in
# sitemap_exclude. Two groups under the docs-corpus-pages glob have no permalink by design, and their rows are
# derived, never hand-written, so a new member needs no registry edit of its own:
# - a forwarder, derived from the redirect manifest;
# - an in-app help page, derived from the files under documentation/help/ (CONTEXT-HELP rule 10: a help page is
#   a copy for the application, not a site page, so the sitemap must not announce it).
$script:ForwarderExcludeReason = 'Forwarder left at a moved or retired address; it announces nothing and only answers old links'
$script:HelpPageExcludeReason = 'In-app help page copied to the portal for the application to link to; read inside the app, so not a site page and not announced'
$script:ForwarderExcludeRecordId = 'docs-corpus-pages'
$script:ForwarderExcludePathRegex = '^documentation/[^/]+/[^/]+\.html$'

# Repo-relative paths of the generated help pages, in a stable order. The glob matches the one the registry
# record uses for the whole corpus, so the rows can never name a file the validator would not look at.
function Get-HelpPagePaths {
    param([Parameter(Mandatory)][string]$SiteRoot)
    $dir = Join-Path $SiteRoot 'documentation/help'
    if (-not (Test-FmsFileDoPath -LiteralPath $dir)) { return , @() }
    $paths = [string[]]@(Get-FmsFileDoChildItem -LiteralPath $dir -File -Filter '*.html' |
            ForEach-Object { 'documentation/help/' + $_.Name })
    # Ordinal, because the rows are compared byte for byte and a culture-aware order differs between machines.
    [Array]::Sort($paths, [StringComparer]::Ordinal)
    return , $paths
}

function Find-JsonArrayEnd {
    param([Parameter(Mandatory)][string]$Text, [Parameter(Mandatory)][int]$OpenIndex)
    $depth = 0
    $inString = $false
    for ($i = $OpenIndex; $i -lt $Text.Length; $i++) {
        $c = $Text[$i]
        if ($inString) {
            if ($c -eq '\') { $i++ } elseif ($c -eq '"') { $inString = $false }
            continue
        }
        if ($c -eq '"') { $inString = $true }
        elseif ($c -eq '[') { $depth++ }
        elseif ($c -eq ']') { $depth--; if ($depth -eq 0) { return $i } }
    }
    return -1
}

# Returns the registry text with the derived rows merged into the record's sitemap_exclude: a forwarder row for
# every manifest record under the corpus glob, then a help-page row for every path in -HelpPagePaths. A row
# carrying either derived reason is dropped and re-derived; every other row and every other byte of the file is
# kept. A path already named by a kept row is not named twice, so a hand-written reason always wins.
function Get-RegistryWithDerivedExclusions {
    param(
        [Parameter(Mandatory)][string]$RegistryText,
        [Parameter(Mandatory)]$Records,
        [string[]]$HelpPagePaths = @()
    )
    $lineMatch = [regex]::Match($RegistryText, '(?m)^\{"id":"' + [regex]::Escape($script:ForwarderExcludeRecordId) + '".*$')
    if (-not $lineMatch.Success) { throw "registry record '$script:ForwarderExcludeRecordId' not found" }
    $line = $lineMatch.Value
    $suffix = if ($line.EndsWith("`r")) { "`r" } else { '' }
    $body = $line.Substring(0, $line.Length - $suffix.Length)
    $record = $body | ConvertFrom-Json
    $existing = @()
    if ($record.PSObject.Properties.Name -contains 'sitemap_exclude') { $existing = @($record.sitemap_exclude) }
    $rows = [System.Collections.Generic.List[string]]::new()
    $named = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    foreach ($row in $existing) {
        if ($row.reason -ceq $script:ForwarderExcludeReason -or $row.reason -ceq $script:HelpPageExcludeReason) { continue }
        if ($row.PSObject.Properties.Name -contains 'path') { [void]$named.Add([string]$row.path) }
        $rows.Add(($row | ConvertTo-Json -Compress))
    }
    $forwarders = @($Records | Where-Object { $_.from_path -match $script:ForwarderExcludePathRegex } |
            ForEach-Object { $_.from_path } | Sort-Object -Unique)
    foreach ($path in $forwarders) {
        if (-not $named.Add([string]$path)) { continue }
        $rows.Add(([ordered]@{ path = $path; reason = $script:ForwarderExcludeReason } | ConvertTo-Json -Compress))
    }
    foreach ($path in $HelpPagePaths) {
        if (-not $named.Add([string]$path)) { continue }
        $rows.Add(([ordered]@{ path = $path; reason = $script:HelpPageExcludeReason } | ConvertTo-Json -Compress))
    }
    $newArray = '[' + ($rows -join ',') + ']'
    $key = '"sitemap_exclude":['
    $keyAt = $body.IndexOf($key, [StringComparison]::Ordinal)
    if ($keyAt -ge 0) {
        $open = $keyAt + $key.Length - 1
        $close = Find-JsonArrayEnd -Text $body -OpenIndex $open
        if ($close -lt 0) { throw "registry record '$script:ForwarderExcludeRecordId' has an unterminated sitemap_exclude" }
        $newBody = $body.Substring(0, $open) + $newArray + $body.Substring($close + 1)
    } elseif ($rows.Count -gt 0) {
        $newBody = $body.Substring(0, $body.Length - 1) + ',"sitemap_exclude":' + $newArray + '}'
    } else {
        $newBody = $body
    }
    return $RegistryText.Substring(0, $lineMatch.Index) + $newBody + $suffix + $RegistryText.Substring($lineMatch.Index + $lineMatch.Length)
}
