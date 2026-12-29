<#
.SYNOPSIS
    Shared reader for the repository's ticket-id grammar in .sza-profile.json (S4689).

.DESCRIPTION
    Dot-source this library in repo-local PowerShell scripts that validate, extract, or match
    ticket ids instead of hardcoding `^S\d{4}$`. Reads `grammar.ticketIdPattern` and
    `grammar.legacyTicketIdPatterns` from `<RepoRoot>/.sza-profile.json`, falling back to
    `^S\d{4}$` when the profile or field is absent.

    Caches parsed pattern arrays per profile path, write timestamp, and length so repeated calls
    stay fast while sandbox tests that rewrite `.sza-profile.json` see updates immediately.

.EXAMPLE
    . "$PSScriptRoot\ticket-id-grammar.ps1"
    if (-not (Test-TicketId -Id $Id -RepoRoot $repoRoot)) { throw "Invalid ticket id '$Id'." }

.NOTES
    Exit codes: 0 dot-sourced successfully; 2 invoked as a script instead of being dot-sourced.
#>

$fmsGuard = "$PSScriptRoot/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

if ($MyInvocation.InvocationName -ne '.') {
    $grammarGuardMessage = @(
        "ticket-id-grammar.ps1 is a dot-source library and has no command-line interface.",
        "Load its functions from another script instead:",
        "    . `"`$PSScriptRoot\ticket-id-grammar.ps1`"",
        "    Test-TicketId -Id 'S0001'"
    ) -join [Environment]::NewLine
    Write-Error $grammarGuardMessage -ErrorAction Continue
    exit 2
}

$script:TicketIdGrammarCache = @{}

function Resolve-TicketIdGrammarRoot {
    [CmdletBinding()]
    param([AllowEmptyString()][string]$RepoRoot = '')

    if (-not [string]::IsNullOrWhiteSpace($RepoRoot)) {
        return $RepoRoot
    }
    if (-not [string]::IsNullOrWhiteSpace($env:SZA_PROJECT_ROOT)) {
        return $env:SZA_PROJECT_ROOT
    }
    return (Split-Path -Parent (Split-Path -Parent $PSScriptRoot))
}

function Get-TicketIdPatterns {
    [CmdletBinding()]
    param([AllowEmptyString()][string]$RepoRoot = '')

    $root = Resolve-TicketIdGrammarRoot -RepoRoot $RepoRoot
    $profilePath = Join-Path $root '.sza-profile.json'
    if (-not (Test-FmsFileDoPath -LiteralPath $profilePath -PathType Leaf)) {
        return ,@('^S\d{4}$')
    }

    $item = Get-Item -LiteralPath $profilePath -ErrorAction SilentlyContinue
    $cacheKey = if ($null -ne $item) {
        "$($item.FullName)|$($item.LastWriteTimeUtc.Ticks)|$($item.Length)"
    } else {
        $profilePath
    }
    if ($script:TicketIdGrammarCache.ContainsKey($cacheKey)) {
        return ,$script:TicketIdGrammarCache[$cacheKey]
    }

    $patterns = [System.Collections.Generic.List[string]]::new()
    try {
        $json = Get-FmsFileDoContent -LiteralPath $profilePath -Raw -Encoding utf8 | ConvertFrom-Json
        $grammar = if ($null -ne $json -and $json.PSObject.Properties['grammar']) { $json.grammar } else { $null }
        if ($null -ne $grammar) {
            if ($grammar.PSObject.Properties['ticketIdPattern'] -and -not [string]::IsNullOrWhiteSpace([string]$grammar.ticketIdPattern)) {
                [void]$patterns.Add([string]$grammar.ticketIdPattern)
            }
            if ($grammar.PSObject.Properties['legacyTicketIdPatterns'] -and $null -ne $grammar.legacyTicketIdPatterns) {
                foreach ($legacy in @($grammar.legacyTicketIdPatterns)) {
                    $s = [string]$legacy
                    if (-not [string]::IsNullOrWhiteSpace($s) -and -not $patterns.Contains($s)) {
                        [void]$patterns.Add($s)
                    }
                }
            }
        }
    }
    catch {
        # Fall back to the default S#### pattern when a test fixture writes partial JSON.
    }

    if ($patterns.Count -eq 0) {
        [void]$patterns.Add('^S\d{4}$')
    }

    $arr = [string[]]$patterns.ToArray()
    $script:TicketIdGrammarCache[$cacheKey] = $arr
    return ,$arr
}

function Get-TicketIdFragment {
    [CmdletBinding()]
    param([AllowEmptyString()][string]$RepoRoot = '')

    $cores = [System.Collections.Generic.List[string]]::new()
    foreach ($p in (Get-TicketIdPatterns -RepoRoot $RepoRoot)) {
        $core = (([string]$p).Trim() -replace '^\^', '') -replace '\$$', ''
        if (-not [string]::IsNullOrWhiteSpace($core) -and -not $cores.Contains($core)) {
            [void]$cores.Add($core)
        }
    }
    if ($cores.Count -eq 0) { return 'S\d{4}' }
    if ($cores.Count -eq 1) { return $cores[0] }
    return '(?:' + ($cores.ToArray() -join '|') + ')'
}

function Test-TicketId {
    [CmdletBinding()]
    param(
        [AllowNull()][AllowEmptyString()][string]$Id,
        [AllowEmptyString()][string]$RepoRoot = '',
        [switch]$CaseSensitive
    )

    if ([string]::IsNullOrWhiteSpace($Id)) { return $false }
    $opts = if ($CaseSensitive) {
        [System.Text.RegularExpressions.RegexOptions]::None
    } else {
        [System.Text.RegularExpressions.RegexOptions]::IgnoreCase
    }
    foreach ($p in (Get-TicketIdPatterns -RepoRoot $RepoRoot)) {
        if ([regex]::IsMatch($Id, $p, $opts)) { return $true }
    }
    return $false
}

function Get-TicketIdExactRegex {
    [CmdletBinding()]
    param(
        [AllowEmptyString()][string]$RepoRoot = '',
        [switch]$IgnoreCase
    )

    $opts = if ($IgnoreCase) {
        [System.Text.RegularExpressions.RegexOptions]::IgnoreCase
    } else {
        [System.Text.RegularExpressions.RegexOptions]::None
    }
    $frag = Get-TicketIdFragment -RepoRoot $RepoRoot
    return [regex]::new('^(?:' + $frag + ')$', $opts)
}

function Get-TicketIdTokenRegex {
    [CmdletBinding()]
    param(
        [AllowEmptyString()][string]$RepoRoot = '',
        [switch]$IgnoreCase
    )

    $opts = if ($IgnoreCase) {
        [System.Text.RegularExpressions.RegexOptions]::IgnoreCase
    } else {
        [System.Text.RegularExpressions.RegexOptions]::None
    }
    $frag = Get-TicketIdFragment -RepoRoot $RepoRoot
    return [regex]::new('(?<![A-Za-z0-9])(?<id>' + $frag + ')(?![0-9A-Za-z])', $opts)
}

function Get-TicketIdPrefixRegex {
    [CmdletBinding()]
    param(
        [AllowEmptyString()][string]$RepoRoot = '',
        [switch]$IgnoreCase
    )

    $opts = if ($IgnoreCase) {
        [System.Text.RegularExpressions.RegexOptions]::IgnoreCase
    } else {
        [System.Text.RegularExpressions.RegexOptions]::None
    }
    $frag = Get-TicketIdFragment -RepoRoot $RepoRoot
    return [regex]::new('^(?<id>' + $frag + ')', $opts)
}

function Get-TicketIdProbeStartRegex {
    [CmdletBinding()]
    param([AllowEmptyString()][string]$RepoRoot = '')

    $frag = Get-TicketIdFragment -RepoRoot $RepoRoot
    return [regex]::new('(?:timber\.log\.)?Timber\.d\(\s*"(?<id>' + $frag + '):')
}

function Get-TicketIdProbeFormRegex {
    [CmdletBinding()]
    param([AllowEmptyString()][string]$RepoRoot = '')

    $frag = Get-TicketIdFragment -RepoRoot $RepoRoot
    return [regex]::new('^Timber\.d\(\s*"(?<id>' + $frag + '):')
}

function Get-TicketIdDisplay {
    [CmdletBinding()]
    param([AllowEmptyString()][string]$RepoRoot = '')

    $displays = [System.Collections.Generic.List[string]]::new()
    foreach ($p in (Get-TicketIdPatterns -RepoRoot $RepoRoot)) {
        $m = [regex]::Match($p, '^\^(?<prefix>[A-Za-z][A-Za-z0-9-]*)\\d\{(?<width>[1-9][0-9]*)\}\$$')
        if ($m.Success) {
            [void]$displays.Add($m.Groups['prefix'].Value + ('#' * [int]$m.Groups['width'].Value))
        } else {
            [void]$displays.Add($p)
        }
    }
    return ($displays.ToArray() -join ' / ')
}
