<#
.SYNOPSIS
    Reads the public site URL and path from the GitHub Pages configuration.
#>

# GitHub Pages continues to forward addresses held by installed apps and external listings.
$script:LegacySiteBaseUrl = 'https://serzhyale.github.io/FastMediaSorter_mob_v2'

function Get-SiteBaseUrl {
    param([string]$RepoRoot = (Join-Path $PSScriptRoot '../../..'))

    $config = Get-Content -LiteralPath (Join-Path $RepoRoot '_config.yml') -Raw
    $origin = [regex]::Match($config, '(?m)^url:[ \t]*["'']?(https://[^/"''\s]+)').Groups[1].Value
    if (-not $origin) { throw 'The Pages configuration must define an HTTPS url.' }
    $basePath = [regex]::Match($config, '(?m)^baseurl:[ \t]*["'']?(/[^"''\s]*)').Groups[1].Value
    return ($origin + $basePath).TrimEnd('/')
}
