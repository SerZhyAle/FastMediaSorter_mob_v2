<#
.SYNOPSIS
    Helpers that read the addresses of the site held outside it - app sources, listings and READMEs (S4101).

.DESCRIPTION
    Dot-sourced by scripts/quality/assert-site-addresses.ps1 (dimension held-addresses) and its tests. The
    list of held addresses is docs/site-held-addresses.jsonl; this file finds what the holders actually carry
    so the gate can compare the two. Returns values and never exits.

    Absolute URLs on the canonical and former site both resolve to site-relative addresses.
    Queries and fragments are removed, and the root is written '/'. URLs of sibling GitHub Pages
    sites retain their full address.
#>
$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } } }

Set-StrictMode -Version Latest
. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

$script:HeldGitHubOrigin = 'https://serzhyale.github.io'
$script:HeldSiteBases = @($script:SiteBaseUrl, $script:LegacySiteBaseUrl)
$script:HeldUrlPattern = '(?:' + [regex]::Escape($script:HeldGitHubOrigin) + '/|' +
    [regex]::Escape($script:SiteBaseUrl) + '(?=/|[?#]|[^A-Za-z0-9.-]|$))[A-Za-z0-9_.~%/#?=&:+-]*'

function ConvertTo-GlobRegex {
    param([Parameter(Mandatory)][string]$Glob)
    $escaped = [regex]::Escape($Glob.Replace('\', '/'))
    $escaped = $escaped.Replace('\*\*/', '(?:.*/)?').Replace('\*\*', '.*').Replace('\*', '[^/]*').Replace('\?', '[^/]')
    return '^' + $escaped + '$'
}

# Repo-relative paths of every file a holder glob matches. The search starts at the longest directory
# prefix of the glob that holds no wildcard, so a narrow glob never walks the whole repository.
function Resolve-HolderFiles {
    param([Parameter(Mandatory)][string]$RepoRoot, [Parameter(Mandatory)][string[]]$Globs)
    $root = [IO.Path]::GetFullPath($RepoRoot).TrimEnd('\', '/')
    $found = [System.Collections.Generic.SortedSet[string]]::new([StringComparer]::Ordinal)
    foreach ($glob in $Globs) {
        $normalized = $glob.Replace('\', '/')
        $segments = $normalized -split '/'
        $prefix = [System.Collections.Generic.List[string]]::new()
        for ($i = 0; $i -lt $segments.Count - 1; $i++) {
            if ($segments[$i] -match '[*?]') { break }
            if ($segments[$i]) { $prefix.Add($segments[$i]) }
        }
        $startDir = if ($prefix.Count -gt 0) { Join-Path $root ($prefix -join '/') } else { $root }
        if (-not (Test-FmsFileDoPath -LiteralPath $startDir -PathType Container)) { continue }
        $regex = [regex]::new((ConvertTo-GlobRegex -Glob $normalized))
        $deep = $normalized.Contains('**') -or ($segments.Count - 1 - $prefix.Count) -gt 0
        foreach ($path in (Get-FmsFileDoFilePath -Path $startDir -TopOnly:(-not $deep))) {
            $rel = $path.Substring($root.Length + 1).Replace('\', '/')
            if ($regex.IsMatch($rel)) { [void]$found.Add($rel) }
        }
    }
    return , @($found)
}

function ConvertTo-HeldAddress {
    param([Parameter(Mandatory)][string]$Url)
    $clean = ($Url -split '[#?]')[0].TrimEnd('.', ',', ';', ')', ']', '>')
    foreach ($base in $script:HeldSiteBases) {
        if ($clean -eq $base -or $clean -eq "$base/") { return @{ Kind = 'site'; Address = '/' } }
        if ($clean.StartsWith("$base/", [StringComparison]::Ordinal)) {
            return @{ Kind = 'site'; Address = $clean.Substring($base.Length + 1) }
        }
    }
    return @{ Kind = 'sibling'; Address = $clean }
}

# Literals the holder files carry, as @{ Site = address -> files; Sibling = url -> files }. A Kotlin
# A URL constant referenced by interpolation in the same file is treated as a
# prefix, not an address: its uses are expanded and its own definition line is not counted.
function Get-HeldAddressLiterals {
    param([Parameter(Mandatory)][string]$RepoRoot, [Parameter(Mandatory)][AllowEmptyCollection()][string[]]$Files)
    $root = [IO.Path]::GetFullPath($RepoRoot).TrimEnd('\', '/')
    $site = @{}
    $sibling = @{}
    foreach ($rel in $Files) {
        $text = (Read-FmsFileDoText ((Join-Path $root $rel)))
        if (-not ($text.Contains($script:HeldGitHubOrigin) -or $text.Contains($script:SiteBaseUrl))) { continue }
        $consts = @{}
        foreach ($m in [regex]::Matches($text, ('(?m)\bval\s+(\w+)\s*=\s*"(' + $script:HeldUrlPattern + ')"'))) {
            $consts[$m.Groups[1].Value] = $m.Groups[2].Value
        }
        $prefixes = @{}
        foreach ($name in $consts.Keys) {
            if ($text -match ('\$\{?' + [regex]::Escape($name) + '\b')) { $prefixes[$name] = $true }
        }
        foreach ($line in ($text -split "`n")) {
            $isPrefixDefinition = $false
            foreach ($name in $prefixes.Keys) {
                if ($line -match ('\bval\s+' + [regex]::Escape($name) + '\s*=')) { $isPrefixDefinition = $true }
            }
            if ($isPrefixDefinition) { continue }
            $expanded = [regex]::Replace($line, '\$\{?(\w+)\}?', {
                    param($m)
                    if ($consts.ContainsKey($m.Groups[1].Value)) { $consts[$m.Groups[1].Value] } else { $m.Value }
                })
            foreach ($m in [regex]::Matches($expanded, $script:HeldUrlPattern)) {
                $held = ConvertTo-HeldAddress -Url $m.Value
                $target = if ($held.Kind -eq 'site') { $site } else { $sibling }
                if (-not $target.ContainsKey($held.Address)) {
                    $target[$held.Address] = [System.Collections.Generic.SortedSet[string]]::new([StringComparer]::Ordinal)
                }
                [void]$target[$held.Address].Add($rel)
            }
        }
    }
    return @{ Site = $site; Sibling = $sibling }
}

# What the help-link resolver declares: the (page_id, slug) pairs it builds and its translated languages.
function Get-ResolverFacts {
    param([Parameter(Mandatory)][string]$RepoRoot, [Parameter(Mandatory)][string]$HolderPath)
    $text = (Read-FmsFileDoText ((Join-Path $RepoRoot $HolderPath)))
    $pages = [System.Collections.Generic.List[object]]::new()
    foreach ($m in [regex]::Matches($text, 'page\(\s*"([^"]+)"\s*,\s*"([^"]+)"\s*\)')) {
        $pages.Add([pscustomobject]@{ PageId = $m.Groups[1].Value; Slug = $m.Groups[2].Value })
    }
    $languages = $null
    $declared = [regex]::Match($text, 'val\s+TRANSLATED_LANGUAGES[^=]*=\s*setOf\(([^)]*)\)')
    if ($declared.Success) {
        $languages = @([regex]::Matches($declared.Groups[1].Value, '"([^"]+)"') | ForEach-Object { $_.Groups[1].Value })
    }
    return @{ Pages = $pages; Languages = $languages }
}
