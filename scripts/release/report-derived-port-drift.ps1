#requires -Version 7.0
<#
.SYNOPSIS
    S5135 - the source side of PORT-LEDGER rule 11: what a derived product has not carried from this tree,
    and which of its reverse-port notices nobody here has triaged.

.DESCRIPTION
    Informational for this product's release: a finding never blocks it (rule 11). Reads every derived
    product's ledger and writes nothing, here or there (rule 7).

    Products are portfolio-registry keys; their roots come from that registry, never from a path in a
    tracked file (rule 8).

    Each ledger row gets one status (rule 4): OK, DECIDED, DRIFT, SOURCE GONE or NO DEST. LOCAL EDIT is
    the derived product's own business and is not judged. NEW SOURCE (rules 5 and 7) is listed when the
    product declares a rule 5 JSON scope (profile extraction.scope, else docs/port-scope.json); a product
    without one is reported as blind to files added after the port.

    A reverse-port notice is a row of a product's docs/reverse-port-notices.jsonl in state open. It is
    triaged once docs/reverse-port-intake.jsonl here holds a row for it: { product, notice, decision,
    ticket | reason, decidedOn }, decision one of ticket, carried, declined.

.PARAMETER SourceRoot
    The source tree judged; defaults to this repository.

.PARAMETER Product
    Registry keys of the derived products; defaults to the PORT-LEDGER 0.1 consumers.

.PARAMETER RegistryPath
    The portfolio registry; defaults to repos.json under SZA_PORTFOLIO_ROOT or ~/.sza/portfolio.

.PARAMETER IntakePath
    The triage record; defaults to docs/reverse-port-intake.jsonl under the source root.

.PARAMETER Json
    Print one JSON object instead of the text report.

.EXAMPLE
    pwsh -NoProfile -File scripts/release/report-derived-port-drift.ps1

.NOTES
    Exit codes (PORT-LEDGER rule 7, CHECK-VERDICT):
      0 - every product was read; no uncarried row and no untriaged notice
      1 - at least one uncarried row (DRIFT, SOURCE GONE, NO DEST, NEW SOURCE) or untriaged notice
      2 - could not verify: the registry, a product, its ledger, scope or notices, or the intake record
          cannot be read
#>
[CmdletBinding(PositionalBinding = $false)]
param(
    [string] $SourceRoot,
    [string[]] $Product = @('streams-mob', 'tourist-mob', 'deviceinfo-mob', 'filler-mob'),
    [string] $RegistryPath,
    [string] $IntakePath,
    [switch] $Json
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } }; function Read-FmsFileDoLines { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllLines($Path,$Encoding) } else { [IO.File]::ReadAllLines($Path) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

$checkName = 'report-derived-port-drift'
# `-File` hands a comma list over as one string.
$Product = @($Product | ForEach-Object { $_ -split ',' } | ForEach-Object { $_.Trim() } | Where-Object { $_ })

function Stop-Unverified([string] $Reason) {
    Write-Host "${checkName}: COULD NOT VERIFY - $Reason" -ForegroundColor Yellow
    exit 2
}

function Read-JsonLines([string] $Path) {
    $number = 0
    foreach ($line in @(Read-FmsFileDoLines ($Path))) {
        $number++
        if (-not $line.Trim()) { continue }
        try { $row = $line | ConvertFrom-Json -AsHashtable }
        catch { throw "$Path line $number is not JSON" }
        if ($row -isnot [System.Collections.IDictionary]) { throw "$Path line $number is not a JSON object" }
        $row
    }
}

function Assert-Fields($Row, [string[]] $Names, [string] $Where) {
    foreach ($name in $Names) {
        if (-not $Row.Contains($name) -or -not [string]$Row[$name]) { throw "$Where lacks '$name'" }
    }
}

$script:HashCache = @{}
function Get-SourceHash([string] $Relative) {
    if (-not $script:HashCache.ContainsKey($Relative)) {
        $path = Join-Path $SourceRoot $Relative
        $script:HashCache[$Relative] = if ((Test-FmsFileDoPath -LiteralPath ($path) -PathType Leaf)) {
            Get-FmsFileDoHash -Path $path -Algorithm SHA256
        }
        else { 'missing' }
    }
    return $script:HashCache[$Relative]
}

function Import-SourceHash([string[]] $Relative) {
    # One filedo call for all of them: a process per file took most of this report's minute.
    $paths = @{}
    foreach ($one in $Relative) {
        if (-not $one -or $script:HashCache.ContainsKey($one)) { continue }
        $path = [System.IO.Path]::GetFullPath((Join-Path $SourceRoot $one))
        if ((Test-FmsFileDoPath -LiteralPath ($path) -PathType Leaf)) { $paths[$one] = $path }
    }
    if ($paths.Count -lt 2) { return }
    $hashes = Get-FmsFileDoHashMap -Path @($paths.Values)
    foreach ($one in $paths.Keys) { $script:HashCache[$one] = $hashes[$paths[$one]] }
}

function Get-RowState($Row, [string] $ProductRoot) {
    if (-not (Test-FmsFileDoPath -LiteralPath ((Join-Path $ProductRoot $Row['destination'])) -PathType Leaf)) { return 'NO DEST' }
    $current = Get-SourceHash $Row['source']
    if ($current -eq $Row['sourceSha256']) { return 'OK' }
    # Rule 3: a decision covers exactly one source hash.
    if ($Row.Contains('decision') -and $Row['decision'] -and $Row['decision']['sourceSha256'] -eq $current) { return 'DECIDED' }
    if ($current -eq 'missing') { return 'SOURCE GONE' }
    return 'DRIFT'
}

# Glob dialect of the scope files: `*` and `?` stay inside a segment, `**/` is any number of segments,
# a trailing `**` is everything below.
function ConvertTo-GlobPattern([string] $Glob) {
    $escaped = [regex]::Escape($Glob)
    return $escaped.Replace('\*\*/', '(?:.*/)?').Replace('\*\*', '.*').Replace('\*', '[^/]*').Replace('\?', '[^/]')
}

function Get-WalkRoot([string] $Glob) {
    $segments = @($Glob -split '/')
    $literal = @()
    for ($i = 0; $i -lt $segments.Count - 1; $i++) {
        if ($segments[$i] -match '[*?]') { break }
        $literal += $segments[$i]
    }
    return ($literal -join '/')
}

$script:TreeCache = @{}
function Get-TreeFiles([string] $WalkRoot) {
    if (-not $script:TreeCache.ContainsKey($WalkRoot)) {
        $start = Join-Path $SourceRoot $WalkRoot
        $files = [System.Collections.Generic.List[string]]::new()
        $prefix = $SourceRoot.Length + 1
        foreach ($file in (Get-FmsFileDoFilePath -Path $start)) {
            $files.Add($file.Substring($prefix).Replace('\', '/'))
        }
        $script:TreeCache[$WalkRoot] = $files
    }
    return , $script:TreeCache[$WalkRoot]
}

function Get-NewSources($Scope, $Ported) {
    $excludes = @(if ($Scope.Contains('exclude')) { $Scope['exclude'] })
    $pinned = @{}
    $open = @()
    foreach ($entry in $excludes) {
        Assert-Fields $entry @('glob', 'reason') 'a scope exclusion'
        if ($entry.Contains('sourceSha256')) { $pinned[$entry['glob']] = $entry['sourceSha256'] }
        else { $open += ConvertTo-GlobPattern $entry['glob'] }
    }
    $excluded = if ($open.Count) { [regex]::new('^(?:' + ($open -join '|') + ')$') } else { $null }

    $found = [System.Collections.Generic.SortedSet[string]]::new([System.StringComparer]::Ordinal)
    foreach ($group in (@($Scope['include']) | Group-Object { Get-WalkRoot $_ })) {
        if (-not $group.Name) { throw "an include glob has no literal start directory: $($group.Group[0])" }
        $included = [regex]::new('^(?:' + (@($group.Group | ForEach-Object { ConvertTo-GlobPattern $_ }) -join '|') + ')$')
        foreach ($file in (Get-TreeFiles $group.Name)) {
            if (-not $included.IsMatch($file) -or $Ported.Contains($file)) { continue }
            if ($excluded -and $excluded.IsMatch($file)) { continue }
            # A pinned exclusion covers one version of one file.
            if ($pinned.ContainsKey($file) -and $pinned[$file] -eq (Get-SourceHash $file)) { continue }
            [void]$found.Add($file)
        }
    }
    return @($found)
}

function Read-Product([string] $Key, [string] $Root, $Triaged) {
    if (-not (Test-FmsFileDoPath -LiteralPath ($Root) -PathType Container)) { throw "product root not found: $Root" }

    $ledger = 'docs/port-ledger.jsonl'
    $scopeFile = 'docs/port-scope.json'
    $scopeDeclared = $false
    $profilePath = Join-Path $Root '.sza-profile.json'
    if ((Test-FmsFileDoPath -LiteralPath ($profilePath) -PathType Leaf)) {
        $profileDoc = (Read-FmsFileDoText ($profilePath)) | ConvertFrom-Json -AsHashtable
        if ($profileDoc.Contains('extraction') -and $profileDoc['extraction']) {
            $block = $profileDoc['extraction']
            if ($block.Contains('ledger') -and $block['ledger']) { $ledger = $block['ledger'] }
            if ($block.Contains('scope') -and $block['scope']) { $scopeFile = $block['scope']; $scopeDeclared = $true }
        }
    }

    $ledgerPath = Join-Path $Root $ledger
    if (-not (Test-FmsFileDoPath -LiteralPath ($ledgerPath) -PathType Leaf)) { throw "ledger not found: $ledgerPath" }
    $ported = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::Ordinal)
    $counts = [ordered]@{ 'OK' = 0; 'DECIDED' = 0; 'DRIFT' = 0; 'SOURCE GONE' = 0; 'NO DEST' = 0; 'NEW SOURCE' = 0 }
    $uncarried = [System.Collections.Generic.List[object]]::new()
    $rows = 0
    $ledgerRows = @(Read-JsonLines $ledgerPath)
    Import-SourceHash @($ledgerRows | ForEach-Object { [string]$_['source'] })
    foreach ($row in $ledgerRows) {
        $rows++
        Assert-Fields $row @('source', 'sourceSha256', 'destination', 'portedOn') "$ledgerPath row $rows"
        [void]$ported.Add($row['source'])
        $state = Get-RowState $row $Root
        $counts[$state]++
        if ($state -in 'OK', 'DECIDED') { continue }
        $part = if ($row.Contains('kind') -and $row['kind'] -eq 'partial') { [string]$row['region'] } else { $null }
        $uncarried.Add([pscustomobject]@{ state = $state; source = $row['source']; destination = $row['destination']; partial = $part })
    }

    $scopeChecked = $false
    $scopePath = Join-Path $Root $scopeFile
    if ((Test-FmsFileDoPath -LiteralPath ($scopePath) -PathType Leaf)) {
        $scope = (Read-FmsFileDoText ($scopePath)) | ConvertFrom-Json -AsHashtable
        if (-not $scope.Contains('include')) { throw "scope has no include list: $scopePath" }
        $scopeChecked = $true
        # A product may also record a file it never ported as decided, pinned to one version (rule 3).
        $declined = @{}
        $decisionPath = Join-Path $Root 'docs/port-decisions.jsonl'
        if ((Test-FmsFileDoPath -LiteralPath ($decisionPath) -PathType Leaf)) {
            foreach ($decision in (Read-JsonLines $decisionPath)) {
                if ($decision['kind'] -eq 'file') { $declined[[string]$decision['item']] = $decision['sourceSha256'] }
            }
        }
        foreach ($file in (Get-NewSources $scope $ported)) {
            if ($declined.ContainsKey($file) -and $declined[$file] -eq (Get-SourceHash $file)) { $counts['DECIDED']++; continue }
            $counts['NEW SOURCE']++
            $uncarried.Add([pscustomobject]@{ state = 'NEW SOURCE'; source = $file; destination = $null; partial = $null })
        }
    }
    elseif ($scopeDeclared) { throw "declared scope not found: $scopePath" }

    $openNotices = 0
    $untriaged = @()
    $noticePath = Join-Path $Root 'docs/reverse-port-notices.jsonl'
    if ((Test-FmsFileDoPath -LiteralPath ($noticePath) -PathType Leaf)) {
        foreach ($notice in (Read-JsonLines $noticePath)) {
            Assert-Fields $notice @('id', 'state') $noticePath
            if ($notice['state'] -ne 'open') { continue }
            $openNotices++
            if ($Triaged.Contains("$Key/$($notice['id'])")) { continue }
            $untriaged += [pscustomobject]@{ id = $notice['id']; title = [string]$notice['title'] }
        }
    }

    return [pscustomobject]@{
        key = $Key; rows = $rows; counts = $counts; uncarried = @($uncarried); scopeChecked = $scopeChecked
        openNotices = $openNotices; untriaged = @($untriaged); error = $null
    }
}

if (-not $SourceRoot) { $SourceRoot = Join-Path $PSScriptRoot '..' '..' }
$SourceRoot = [System.IO.Path]::GetFullPath($SourceRoot).TrimEnd('\', '/')
if (-not (Test-FmsFileDoPath -LiteralPath ($SourceRoot) -PathType Container)) { Stop-Unverified "source root not found: $SourceRoot" }

if (-not $RegistryPath) {
    $portfolio = if ($env:SZA_PORTFOLIO_ROOT) { $env:SZA_PORTFOLIO_ROOT } else { Join-Path $HOME '.sza' 'portfolio' }
    $RegistryPath = Join-Path $portfolio 'repos.json'
}
if (-not (Test-FmsFileDoPath -LiteralPath $RegistryPath -PathType Leaf)) { Stop-Unverified "portfolio registry not found: $RegistryPath" }
if (-not $IntakePath) { $IntakePath = Join-Path $SourceRoot 'docs' 'reverse-port-intake.jsonl' }

$roots = @{}
$triaged = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::Ordinal)
try {
    $registry = Get-FmsFileDoContent -LiteralPath $RegistryPath -Raw | ConvertFrom-Json -AsHashtable
    foreach ($repo in @($registry['repos'])) { $roots[$repo['key']] = $repo['path'] }
    if (Test-FmsFileDoPath -LiteralPath $IntakePath -PathType Leaf) {
        foreach ($entry in (Read-JsonLines ([System.IO.Path]::GetFullPath($IntakePath)))) {
            Assert-Fields $entry @('product', 'notice', 'decision', 'decidedOn') $IntakePath
            if ($entry['decision'] -cnotin 'ticket', 'carried', 'declined') { throw "$IntakePath : unknown decision '$($entry['decision'])'" }
            $proof = if ($entry['decision'] -eq 'declined') { 'reason' } else { 'ticket' }
            Assert-Fields $entry @($proof) "$IntakePath $($entry['notice'])"
            [void]$triaged.Add("$($entry['product'])/$($entry['notice'])")
        }
    }
}
catch { Stop-Unverified $_.Exception.Message }

$results = @(foreach ($key in $Product) {
        try {
            if (-not $roots.ContainsKey($key)) { throw 'not in the portfolio registry' }
            Read-Product $key $roots[$key] $triaged
        }
        catch {
            [pscustomobject]@{
                key = $key; rows = 0; counts = $null; uncarried = @(); scopeChecked = $false
                openNotices = 0; untriaged = @(); error = $_.Exception.Message
            }
        }
    })

$unverified = @($results | Where-Object { $_.error })
$uncarriedTotal = 0
$untriagedTotal = 0
foreach ($result in $results) {
    $uncarriedTotal += @($result.uncarried).Count
    $untriagedTotal += @($result.untriaged).Count
}
$code = if ($unverified.Count) { 2 } elseif ($uncarriedTotal -or $untriagedTotal) { 1 } else { 0 }
$totals = "$uncarriedTotal uncarried row(s), $untriagedTotal untriaged notice(s)"

if ($Json) {
    [ordered]@{ exitCode = $code; uncarried = $uncarriedTotal; untriaged = $untriagedTotal; products = $results } |
        ConvertTo-Json -Depth 6
}
else {
    Write-Host "subject: check=derived-port-drift source=$SourceRoot products=$($Product -join ',')"
    foreach ($result in $results) {
        if ($result.error) { Write-Host "== $($result.key): COULD NOT VERIFY - $($result.error)"; continue }
        $summary = @($result.counts.Keys | ForEach-Object { "$_ $($result.counts[$_])" }) -join ', '
        $scopeNote = if ($result.scopeChecked) { '' } else { ' (no rule 5 scope: blind to files added after the port)' }
        Write-Host "== $($result.key): $($result.rows) row(s): $summary$scopeNote; notices open $($result.openNotices), untriaged $(@($result.untriaged).Count)"
        foreach ($row in $result.uncarried) {
            $target = if ($row.destination) { " -> $($row.destination)" } else { '' }
            $part = if ($row.partial) { " (partial: $($row.partial))" } else { '' }
            Write-Host ('  {0,-12} {1}{2}{3}' -f $row.state, $row.source, $target, $part)
        }
        foreach ($notice in $result.untriaged) { Write-Host "  UNTRIAGED    $($notice.id) $($notice.title)" }
    }
}

switch ($code) {
    0 { if (-not $Json) { Write-Host "${checkName}: PASS - $totals" -ForegroundColor Green } }
    1 { if (-not $Json) { Write-Host "${checkName}: FAIL - $totals; informational, never blocks this release (PORT-LEDGER rule 11)" -ForegroundColor Yellow } }
    default { if (-not $Json) { Write-Host "${checkName}: COULD NOT VERIFY - $(@($unverified.key) -join ', '); $totals in the products read" -ForegroundColor Yellow } }
}
exit $code
