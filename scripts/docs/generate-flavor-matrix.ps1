<#
.SYNOPSIS
    S1392 - flavor capability matrix generator (single source of truth renderer).

.DESCRIPTION
    Derives the per-flavor capability grid from app_v2/build.gradle.kts and emits
    two artifacts:

      docs/flavors/flavor-matrix.json  machine-readable snapshot (gate input)
      docs/FLAVOR_MATRIX.md            the one human-readable table

    S5251: besides the BuildConfig flag grid, the generator derives source-set capability
    rows from the sourceSets block - sets mounted by a flavor block with no flag of their
    own (src/screenCapture, src/launcherEnabled, ..). Each becomes an `SRC_<NAME>` row,
    a second table in the markdown and a `sourceSets` key in the snapshot, so
    all_features/add.ps1 -Gate can name a capability that ships through a source set
    rather than a BuildConfig flag. No-op twins (sets named *Disabled / *Stub / *NoSdk)
    carry no row: a flavor that does not mount a set mounts its twin. A conditional mount
    (if (val) inside a flavor block) is resolved through the build property's declared
    default and rendered `[+]?`.

    The build file stays the only source of truth (S1392 ADR-1). Every other
    document defers to the rendered table instead of restating the grid, and
    scripts/quality/assert-flavor-matrix-docs.ps1 enforces that deferral.

    Cell states are three-valued (S1392 ADR-3), because collapsing "not declared"
    into "false" is what made the VR rows in docs/DEV_OPS.md read as enabled:

      declared in the flavor block          -> true / false, origin "flavor"
      inherited from defaultConfig          -> true / false, origin "defaultConfig"
      declared nowhere for that flavor      -> null (the field is absent from that
                                               flavor's BuildConfig entirely)

    Parsing is pure text with brace-depth tracking - no gradle invocation, so the
    script is safe inside the fast-gate batch. It refuses to emit a partial grid:
    a missing productFlavors block, fewer flavors than expected, a flavor with no
    boolean field, or an unparsable buildConfigField line all abort with exit 2.

.PARAMETER Check
    Render into memory and compare against the files on disk. Exit 1 on drift,
    print the differing artifact. Does not write.

.EXAMPLE
    pwsh -NoProfile -File scripts/docs/generate-flavor-matrix.ps1
    pwsh -NoProfile -File scripts/docs/generate-flavor-matrix.ps1 -Check

.NOTES
    Exit codes:
      0  artifacts written, or -Check found them current
      1  -Check found drift (regenerate without -Check)
      2  could not verify: build file missing, productFlavors block not found,
         unparsable declaration, or fewer than -MinFlavorCount flavors parsed
      4  Code.Scripts is held by another session: nothing was written, the place
         in the queue is held, wait for the turn and rerun. Write path only
         (S2615) - -Check must stay lock-free, because assert-flavor-matrix-docs.ps1
         calls it in check mode from inside the concurrent fast-gate batch.
#>
[CmdletBinding()]
param(
    [string] $RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path,
    [string] $GradleFile,
    [string] $Json,
    [string] $Markdown,
    [int]    $MinFlavorCount = 6,
    [switch] $Check,
    [switch] $Quiet
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '../utils/code-lock-scope.ps1')

if (-not $GradleFile) { $GradleFile = Join-Path $RepoRoot 'app_v2/build.gradle.kts' }
if (-not $Json)       { $Json       = Join-Path $RepoRoot 'docs/flavors/flavor-matrix.json' }
if (-not $Markdown)   { $Markdown   = Join-Path $RepoRoot 'docs/FLAVOR_MATRIX.md' }

function Write-Info([string] $Message) {
    if (-not $Quiet) { Write-Host $Message }
}

function Fail-Unverifiable([string] $Message) {
    Write-Error "generate-flavor-matrix: $Message" -ErrorAction Continue
    exit 2
}

# Strip a line comment without touching a "//" that sits inside a quoted string
# (abiFilters and applicationIdSuffix values are quoted; comments carry URLs).
function Remove-LineComment([string] $Line) {
    $inString = $false
    for ($i = 0; $i -lt $Line.Length; $i++) {
        $ch = $Line[$i]
        if ($ch -eq '"' -and ($i -eq 0 -or $Line[$i - 1] -ne '\')) {
            $inString = -not $inString
            continue
        }
        if (-not $inString -and $ch -eq '/' -and $i + 1 -lt $Line.Length -and $Line[$i + 1] -eq '/') {
            return $Line.Substring(0, $i)
        }
    }
    return $Line
}

function Get-BraceDelta([string] $CodeOnly) {
    $open  = ([regex]::Matches($CodeOnly, '\{')).Count
    $close = ([regex]::Matches($CodeOnly, '\}')).Count
    return $open - $close
}

# Returns the 0-based line range [Start, End] of the body of a block whose header
# line matches $HeaderPattern, searched from $From. End is the line carrying the
# closing brace. Returns $null when the header is not found.
function Get-BlockRange([string[]] $Lines, [string] $HeaderPattern, [int] $From = 0) {
    for ($i = $From; $i -lt $Lines.Count; $i++) {
        $code = Remove-LineComment $Lines[$i]
        if ($code -notmatch $HeaderPattern) { continue }
        if ($code -notmatch '\{') { continue }

        $depth = Get-BraceDelta $code
        for ($j = $i + 1; $j -lt $Lines.Count; $j++) {
            $depth += Get-BraceDelta (Remove-LineComment $Lines[$j])
            if ($depth -le 0) {
                return [pscustomobject]@{ Header = $i; Start = $i + 1; End = $j }
            }
        }
        Fail-Unverifiable "unbalanced braces after line $($i + 1) while reading '$HeaderPattern'."
    }
    return $null
}

function Get-BooleanFields([string[]] $Lines, [int] $Start, [int] $End, [string] $Context) {
    $fields = [ordered]@{}
    for ($i = $Start; $i -le $End; $i++) {
        $code = Remove-LineComment $Lines[$i]
        if ($code -notmatch 'buildConfigField\s*\(') { continue }
        if ($code -notmatch 'buildConfigField\s*\(\s*"(?<type>[A-Za-z\[\]]+)"\s*,\s*"(?<name>[A-Za-z0-9_]+)"\s*,\s*(?<value>.+?)\s*\)\s*$') {
            Fail-Unverifiable "unparsable buildConfigField at $Context line $($i + 1): $($code.Trim())"
        }
        if ($Matches['type'] -ne 'boolean') { continue }
        $raw = $Matches['value'].Trim().Trim('"')
        if ($raw -ne 'true' -and $raw -ne 'false') {
            Fail-Unverifiable "non-literal boolean for $($Matches['name']) at $Context line $($i + 1): $raw"
        }
        $fields[$Matches['name']] = ($raw -eq 'true')
    }
    return $fields
}

function Get-MinSdk([string[]] $Lines, [int] $Start, [int] $End) {
    for ($i = $Start; $i -le $End; $i++) {
        $code = Remove-LineComment $Lines[$i]
        if ($code -match '^\s*minSdk\s*=\s*(?<v>\d+)\s*$') { return [int]$Matches['v'] }
    }
    return $null
}

# S5251: build-property default vals - `val <name> = (providers.gradleProperty("<prop>").orNull
# ?: "<default>").lowercase() != "off"`. The default decides whether a conditional source-set mount
# inside a flavor block is taken by this static rendering. Declarations span lines, so the match
# runs over one comment-stripped text, not line by line.
function Get-PropertyDefaultVals([string[]] $Lines) {
    $vals = @{}
    $text = (@($Lines | ForEach-Object { Remove-LineComment $_ }) -join ' ')
    $pattern = 'val\s+(?<name>[A-Za-z0-9_]+)\s*=\s*\(\s*providers\.gradleProperty\("[^"]+"\)\s*\.\s*orNull\s*\?\:\s*"(?<def>[^"]*)"\s*\)\s*\.\s*lowercase\(\)\s*!=\s*"off"'
    foreach ($m in [regex]::Matches($text, $pattern)) {
        $vals[$m.Groups['name'].Value] = ($m.Groups['def'].Value -ne 'off')
    }
    return $vals
}

# S5251: a condition is identifiers joined by '&&', each a known build-property default val.
# Anything else (negation, comparison, an unknown val) aborts: the grid refuses to guess.
function Resolve-Condition([string] $Expr, [hashtable] $Vals, [string] $Context, [int] $LineNo) {
    $result = $true
    foreach ($term in ($Expr -split '&&')) {
        $name = $term.Trim().Trim('()')
        if ([string]::IsNullOrWhiteSpace($name) -or -not $Vals.ContainsKey($name)) {
            Fail-Unverifiable "unresolvable condition '$($term.Trim())' at $Context line $($LineNo + 1) - only build-property default vals are supported."
        }
        $result = $result -and $Vals[$name]
    }
    return $result
}

# S5251: gate row name of a source set - camelCase to UPPER_SNAKE with the SRC_ prefix, the
# shape every matrix reader (all_features/add.ps1, scripts/quality/lib/flavor-matrix.ps1) accepts.
function ConvertTo-GateName([string] $SetName) {
    $snake = ($SetName -creplace '([a-z0-9])([A-Z])', '$1_$2')
    return 'SRC_' + $snake.ToUpperInvariant()
}

# S5251: per flavor, the source sets its sourceSets block mounts: `kotlin.directories.add("src/<set>/java")`
# and `res.directories.add("src/<set>/res")`, with `if (val) { } else { }` resolved through the
# property defaults. State per (flavor, set): 'mounted' or 'conditional' (taken only while a
# property keeps its default). Only quoted getByName("<flavor>") blocks are read; the shared
# test-set loops call getByName through a variable and are none of this grid's business.
function Get-FlavorSourceSetMounts([string[]] $Lines, [object] $Block, [hashtable] $FlavorNames, [hashtable] $Vals) {
    $mounts = [ordered]@{}
    foreach ($f in $FlavorNames.Keys) { $mounts[$f] = [ordered]@{} }

    $i = $Block.Start
    while ($i -le $Block.End) {
        $code = Remove-LineComment $Lines[$i]
        if ($code -notmatch 'getByName\("(?<name>[A-Za-z0-9_]+)"\)\s*\{' -or -not $FlavorNames.Contains($Matches['name'])) {
            $i++
            continue
        }
        $fName = $Matches['name']
        $context = "flavor '$fName' sourceSets"
        $depth = Get-BraceDelta $code
        $condStack = [System.Collections.Generic.List[bool]]::new()
        $i++
        while ($i -le $Block.End -and $depth -gt 0) {
            $body = Remove-LineComment $Lines[$i]
            $delta = Get-BraceDelta $body

            if ($body -match '^\s*if\s*\((?<expr>.+)\)\s*\{\s*$' -and $delta -eq 1) {
                $condStack.Add((Resolve-Condition $Matches['expr'] $Vals $context $i))
            }
            elseif ($body -match '^\s*\}\s*else\s*\{\s*$' -and $delta -eq 0 -and $condStack.Count -gt 0) {
                $condStack[$condStack.Count - 1] = -not $condStack[$condStack.Count - 1]
            }
            elseif ($delta -lt 0) {
                # A closing brace ends an if-level; nothing else opens a level inside a flavor block.
                for ($d = 0; $d -lt -$delta; $d++) {
                    if ($condStack.Count -gt 0) { $condStack.RemoveAt($condStack.Count - 1) }
                }
            }
            elseif ($delta -gt 0) {
                Fail-Unverifiable "unexpected nested block at $context line $($i + 1): $($body.Trim())"
            }
            elseif ($body -match 'directories\.add\("src/(?<set>[A-Za-z0-9_]+)/(?:java|res)"\)') {
                $active = $true
                $conditional = $false
                foreach ($c in $condStack) {
                    if (-not $c) { $active = $false } else { $conditional = $true }
                }
                if ($active) {
                    $setName = $Matches['set']
                    $state = if ($conditional) { 'conditional' } else { 'mounted' }
                    if (-not $mounts[$fName].Contains($setName) -or $state -eq 'mounted') {
                        $mounts[$fName][$setName] = $state
                    }
                }
            }

            $depth += $delta
            $i++
        }
    }
    return $mounts
}

# ---------------------------------------------------------------- parse

if (-not (Test-FmsFileDoPath -LiteralPath $GradleFile)) {
    Fail-Unverifiable "build file not found: $GradleFile"
}
$lines = Get-FmsFileDoContent -LiteralPath $GradleFile

$defaultBlock = Get-BlockRange -Lines $lines -HeaderPattern '^\s*defaultConfig\s*\{'
if (-not $defaultBlock) { Fail-Unverifiable 'defaultConfig block not found.' }
$defaultFields = Get-BooleanFields -Lines $lines -Start $defaultBlock.Start -End $defaultBlock.End -Context 'defaultConfig'
$defaultMinSdk = Get-MinSdk -Lines $lines -Start $defaultBlock.Start -End $defaultBlock.End
if ($null -eq $defaultMinSdk) { Fail-Unverifiable 'defaultConfig declares no minSdk.' }

$flavorsBlock = Get-BlockRange -Lines $lines -HeaderPattern '^\s*productFlavors\s*\{'
if (-not $flavorsBlock) { Fail-Unverifiable 'productFlavors block not found.' }

$flavors     = [ordered]@{}
$flavorMin   = [ordered]@{}
$i = $flavorsBlock.Start
while ($i -le $flavorsBlock.End) {
    $code = Remove-LineComment $lines[$i]
    if ($code -notmatch 'create\s*\(\s*"(?<name>[A-Za-z0-9_]+)"\s*\)\s*\{') { $i++; continue }
    $name = $Matches['name']

    $depth = Get-BraceDelta $code
    $end = -1
    for ($j = $i + 1; $j -le $flavorsBlock.End; $j++) {
        $depth += Get-BraceDelta (Remove-LineComment $lines[$j])
        if ($depth -le 0) { $end = $j; break }
    }
    if ($end -lt 0) { Fail-Unverifiable "flavor '$name' block never closes (opened line $($i + 1))." }

    $fields = Get-BooleanFields -Lines $lines -Start ($i + 1) -End $end -Context "flavor '$name'"
    if ($fields.Count -eq 0) {
        Fail-Unverifiable "flavor '$name' declares no boolean buildConfigField - refusing a partial grid."
    }
    $flavors[$name] = $fields
    $min = Get-MinSdk -Lines $lines -Start ($i + 1) -End $end
    $flavorMin[$name] = if ($null -ne $min) { $min } else { $defaultMinSdk }

    $i = $end + 1
}

if ($flavors.Count -lt $MinFlavorCount) {
    Fail-Unverifiable "parsed only $($flavors.Count) flavor(s), expected at least $MinFlavorCount - refusing a partial grid."
}

# ------------------------------------------------------------- source sets (S5251)

$propVals = Get-PropertyDefaultVals $lines
$sourceSetsBlock = Get-BlockRange -Lines $lines -HeaderPattern '^\s*sourceSets\s*\{'
if (-not $sourceSetsBlock) { Fail-Unverifiable 'sourceSets block not found.' }
$setMounts = Get-FlavorSourceSetMounts -Lines $lines -Block $sourceSetsBlock -FlavorNames $flavors -Vals $propVals

# Flag order: defaultConfig booleans first, then first-seen order across flavors.
$flagOrder = [System.Collections.Generic.List[string]]::new()
foreach ($k in $defaultFields.Keys) { if (-not $flagOrder.Contains($k)) { $flagOrder.Add($k) } }
foreach ($f in $flavors.Keys) {
    foreach ($k in $flavors[$f].Keys) { if (-not $flagOrder.Contains($k)) { $flagOrder.Add($k) } }
}

$matrix = [ordered]@{}
$origin = [ordered]@{}
foreach ($f in $flavors.Keys) {
    $row = [ordered]@{}
    $orow = [ordered]@{}
    foreach ($flag in $flagOrder) {
        if ($flavors[$f].Contains($flag)) {
            $row[$flag]  = [bool]$flavors[$f][$flag]
            $orow[$flag] = 'flavor'
        }
        elseif ($defaultFields.Contains($flag)) {
            $row[$flag]  = [bool]$defaultFields[$flag]
            $orow[$flag] = 'defaultConfig'
        }
        else {
            $row[$flag]  = $null
            $orow[$flag] = 'absent'
        }
    }
    $matrix[$f] = $row
    $origin[$f] = $orow
}

# --------------------------------------------- source-set rows (S5251)

# A source-set row exists to make a reach nameable that no BuildConfig flag names. A reach
# that EXACTLY ONE flag already carries is therefore skipped: that flag is the gate
# all_features/add.ps1 accepts, and a second row would only duplicate it. Duplicating a
# row that SEVERAL flags share is fine - a precise name there adds disambiguation instead
# (S5242: {standard,noLegal} matches three flag rows and the real capability had none of
# them). This also keeps assert-allfeatures-sync's ledgers stable: a unique flag row that
# gains a twin re-buckets every ungated historical record on it from the single-flag debt
# into the shared-row debt (130 records, measured 2026-12-04).
$flagReachCounts = @{}
foreach ($flag in $flagOrder) {
    $sig = (@($flavors.Keys | Where-Object { $matrix[$_][$flag] -eq $true }) | Sort-Object) -join ','
    if (-not $flagReachCounts.ContainsKey($sig)) { $flagReachCounts[$sig] = 0 }
    $flagReachCounts[$sig]++
}

$setOrder = [System.Collections.Generic.List[string]]::new()
$setRows = [ordered]@{}
$setReach = [ordered]@{}
foreach ($f in $flavors.Keys) {
    foreach ($setName in $setMounts[$f].Keys) {
        if ($setName -cmatch '(Disabled|Stub|NoSdk)$') { continue }
        if (-not $setReach.Contains($setName)) {
            $on = @()
            foreach ($g in $flavors.Keys) {
                if ($setMounts[$g].Contains($setName) -and $setMounts[$g][$setName] -ne $null) { $on += $g }
            }
            $sig = ($on | Sort-Object) -join ','
            if ($flagReachCounts[$sig] -eq 1) { continue }
            $setReach[$setName] = $sig
            $setRows[$setName] = [ordered]@{
                gate        = ConvertTo-GateName $setName
                mounted     = [System.Collections.Generic.List[string]]::new()
                conditional = [System.Collections.Generic.List[string]]::new()
            }
            $setOrder.Add($setName)
        }
        $entry = $setRows[$setName]
        # S5251: indexers, not dot access - dot access on dictionaries returns $null inside
        # functions and if-expression blocks on PowerShell 7.6, silently.
        $bucket = $entry['mounted']
        if ($setMounts[$f][$setName] -eq 'conditional') { $bucket = $entry['conditional'] }
        if (-not $bucket.Contains($f)) { $bucket.Add($f) }
    }
}

$sourceSetSnapshot = [ordered]@{}
foreach ($setName in $setOrder) {
    $entry = $setRows[$setName]
    $sourceSetSnapshot[$setName] = [ordered]@{
        gate        = $entry['gate']
        mounted     = @($entry['mounted'])
        conditional = @($entry['conditional'])
    }
}

# ---------------------------------------------------------------- render

$snapshot = [ordered]@{
    generatedBy = 'scripts/docs/generate-flavor-matrix.ps1'
    spec        = 'S1392'
    source      = 'app_v2/build.gradle.kts'
    doNotEdit   = 'Generated artifact. Change app_v2/build.gradle.kts, then regenerate.'
    flavors     = @($flavors.Keys)
    flags       = @($flagOrder)
    minSdk      = $flavorMin
    defaults    = $defaultFields
    matrix      = $matrix
    origin      = $origin
    sourceSets  = $sourceSetSnapshot
}
$jsonText = ($snapshot | ConvertTo-Json -Depth 8)

$glyph = {
    param($Value, $Origin)
    switch ($Origin) {
        'absent' { 'n/a' }
        'defaultConfig' { if ($Value) { '[+]*' } else { '[-]*' } }
        default { if ($Value) { '[+]' } else { '[-]' } }
    }
}

$md = [System.Text.StringBuilder]::new()
[void]$md.AppendLine('<!-- GENERATED by scripts/docs/generate-flavor-matrix.ps1 from app_v2/build.gradle.kts. Do not edit by hand. -->')
[void]$md.AppendLine('# Flavor capability matrix')
[void]$md.AppendLine()
[void]$md.AppendLine('This table is the canonical answer to "which capability is available in which flavor". It is')
[void]$md.AppendLine('generated from the `productFlavors` and `sourceSets` blocks of `app_v2/build.gradle.kts`, which is the only source')
[void]$md.AppendLine('of truth - a capability exists exactly insofar as it is compiled in. Every other document in this')
[void]$md.AppendLine('repository defers to this table instead of restating the grid, and')
[void]$md.AppendLine('`scripts/quality/assert-flavor-matrix-docs.ps1` fails the build when one of them drifts.')
[void]$md.AppendLine()
[void]$md.AppendLine('Regenerate with `pwsh -NoProfile -File scripts/docs/generate-flavor-matrix.ps1`.')
[void]$md.AppendLine()
[void]$md.AppendLine('## Legend')
[void]$md.AppendLine()
[void]$md.AppendLine('- `[+]` - declared `true` in the flavor block.')
[void]$md.AppendLine('- `[-]` - declared `false` in the flavor block.')
[void]$md.AppendLine('- `[+]*` / `[-]*` - not declared by the flavor, inherited from `defaultConfig`.')
[void]$md.AppendLine('- `n/a` - not declared for this flavor at all; the field is absent from its `BuildConfig`, so only')
[void]$md.AppendLine('  a flavor-specific source set can reference it.')
[void]$md.AppendLine()
[void]$md.AppendLine('## Matrix')
[void]$md.AppendLine()
[void]$md.AppendLine('| Flag | ' + (@($flavors.Keys) -join ' | ') + ' |')
[void]$md.AppendLine('|:-----|' + ((@($flavors.Keys) | ForEach-Object { ':----:' }) -join '|') + '|')
foreach ($flag in $flagOrder) {
    $cells = foreach ($f in $flavors.Keys) { & $glyph $matrix[$f][$flag] $origin[$f][$flag] }
    [void]$md.AppendLine('| `' + $flag + '` | ' + ($cells -join ' | ') + ' |')
}
[void]$md.AppendLine('| `minSdk` | ' + ((@($flavors.Keys) | ForEach-Object { $flavorMin[$_] }) -join ' | ') + ' |')
[void]$md.AppendLine()
[void]$md.AppendLine('## Source-set capabilities')
[void]$md.AppendLine()
[void]$md.AppendLine('A capability can also ship through a Gradle source set mounted by a flavor block, with no')
[void]$md.AppendLine('BuildConfig flag of its own - `src/screenCapture` is the live case. These rows are derived from')
[void]$md.AppendLine('the `sourceSets` block of `app_v2/build.gradle.kts`, the same source of truth as the flag rows,')
[void]$md.AppendLine('and the `SRC_` name is what `scripts/all_features/add.ps1 -Gate` accepts for such a capability.')
[void]$md.AppendLine()
[void]$md.AppendLine('- `[+]` - the flavor block mounts the source set.')
[void]$md.AppendLine('- `[-]` - the flavor mounts the no-op twin (`*Disabled`, `*Stub`, `*NoSdk`) instead.')
[void]$md.AppendLine('- `[+]?` - mounted while the named build property keeps its declared default; the property can')
[void]$md.AppendLine('  remove the set from that build.')
[void]$md.AppendLine()
[void]$md.AppendLine('| Source set | ' + (@($flavors.Keys) -join ' | ') + ' |')
[void]$md.AppendLine('|:-----|' + ((@($flavors.Keys) | ForEach-Object { ':----:' }) -join '|') + '|')
foreach ($setName in $setOrder) {
    $entry = $setRows[$setName]
    $cells = foreach ($f in $flavors.Keys) {
        if ($entry['mounted'].Contains($f)) { '[+]' }
        elseif ($entry['conditional'].Contains($f)) { '[+]?' }
        else { '[-]' }
    }
    [void]$md.AppendLine('| `' + $entry['gate'] + '` | ' + ($cells -join ' | ') + ' |')
}
[void]$md.AppendLine()
[void]$md.AppendLine('## How the app reads this')
[void]$md.AppendLine()
[void]$md.AppendLine('Shared code never reads these fields directly (CLAUDE.md Rule 14). They are folded into the typed')
[void]$md.AppendLine('capability record bound per flavor, and section availability is resolved through the single')
[void]$md.AppendLine('capability-availability entry point. A `[-]` therefore means the surface has no entry point in that')
[void]$md.AppendLine('flavor, not that it is merely restricted.')
[void]$md.AppendLine()
$mdText = $md.ToString()

# ---------------------------------------------------------------- write / check

function Read-IfExists([string] $Path) {
    if (Test-FmsFileDoPath -LiteralPath $Path) { return (Get-FmsFileDoContent -LiteralPath $Path -Raw) }
    return $null
}

function Normalize([string] $Text) {
    if ($null -eq $Text) { return $null }
    return ($Text -replace "`r`n", "`n").TrimEnd("`n")
}

# S3075: the JSON half is compared as DATA, not as the text ConvertTo-Json happened to produce.
# Serializer output is a property of the runtime - indentation, escaping and number formatting have
# all moved between PowerShell releases - so a text comparison answers "stale" whenever the artifact
# was written by a different pwsh than the one checking it, which is every CI run. Measured on run
# 34694019558: assert-flavor-matrix-docs refused to gate any document over a snapshot built from
# the identical app_v2/build.gradle.kts. The Markdown half keeps its text comparison: it carries no
# serializer, so its text IS its data.
function Compare-JsonData {
    # Emits one string per difference to the pipeline - never a collection object. A recursive
    # function returning a List has it unrolled by the caller's pipeline anyway, so collecting into
    # one is a way to lose an empty result to $null rather than a way to keep the shape.
    param($Expected, $Actual, [string]$Path = '')

    $here = if ($Path) { $Path } else { '(root)' }

    if ($null -eq $Expected -or $null -eq $Actual) {
        if ($Expected -ne $Actual) { "$here : expected '$Expected' | actual '$Actual'" }
        return
    }

    if ($Expected -is [System.Management.Automation.PSCustomObject] -or $Expected -is [hashtable]) {
        $expectedKeys = @(if ($Expected -is [hashtable]) { $Expected.Keys } else { $Expected.PSObject.Properties.Name })
        $actualKeys = @(
            if ($Actual -is [hashtable]) { $Actual.Keys }
            elseif ($Actual -is [System.Management.Automation.PSCustomObject]) { $Actual.PSObject.Properties.Name })
        foreach ($key in (@($expectedKeys) + @($actualKeys) | Sort-Object -Unique)) {
            $childPath = if ($Path) { "$Path.$key" } else { $key }
            if ($key -notin $actualKeys) { "$childPath : missing from the built object"; continue }
            if ($key -notin $expectedKeys) { "$childPath : present only in the built object"; continue }
            Compare-JsonData -Expected $Expected.$key -Actual $Actual.$key -Path $childPath
        }
        return
    }

    if ($Expected -is [System.Collections.IEnumerable] -and $Expected -isnot [string]) {
        $e = @($Expected); $a = @($Actual)
        if ($e.Count -ne $a.Count) {
            "$here : expected $($e.Count) item(s) | actual $($a.Count)"
            return
        }
        for ($i = 0; $i -lt $e.Count; $i++) {
            Compare-JsonData -Expected $e[$i] -Actual $a[$i] -Path "$here[$i]"
        }
        return
    }

    if ("$Expected" -ne "$Actual") { "$here : expected '$Expected' | actual '$Actual'" }
}

if ($Check) {
    $drift = @()
    $jsonDifferences = @()
    $onDisk = Read-IfExists $Json
    if ($null -eq $onDisk) {
        $drift += $Json
        $jsonDifferences = @('(file) : the snapshot is not on disk')
    }
    else {
        try {
            $jsonDifferences = @(Compare-JsonData -Expected ($onDisk | ConvertFrom-Json) -Actual ($jsonText | ConvertFrom-Json))
        }
        catch {
            # Unparsable is stale by definition, and naming the parse error beats reporting a diff.
            $jsonDifferences = @("(file) : the snapshot does not parse - $($_.Exception.Message)")
        }
        if ($jsonDifferences.Count -gt 0) { $drift += $Json }
    }
    if ((Normalize (Read-IfExists $Markdown)) -ne (Normalize $mdText))   { $drift += $Markdown }
    if ($drift.Count -gt 0) {
        # Naming the differing keys is what makes a CI failure diagnosable: the previous message
        # said only "stale", which on a runner is indistinguishable from a serializer difference.
        foreach ($difference in ($jsonDifferences | Select-Object -First 10)) {
            Write-Host "  $difference" -ForegroundColor Yellow
        }
        if ($jsonDifferences.Count -gt 10) {
            Write-Host "  .. and $($jsonDifferences.Count - 10) more difference(s)." -ForegroundColor Yellow
        }
        Write-Error "generate-flavor-matrix: stale artifact(s): $($drift -join ', '). Regenerate without -Check." -ErrorAction Continue
        exit 1
    }
    Write-Info 'generate-flavor-matrix: artifacts current.'
    exit 0
}

$codeScope = $null
try {
    # S2615: reached only past the -Check return above, so the lock is on the write path alone.
    $codeScope = Enter-CodeLockOrExit -Path @($Json, $Markdown) -Reason 'generate-flavor-matrix.ps1 (FLAVOR_MATRIX.md + snapshot)'

    $jsonDir = Split-Path -Parent $Json
    if (-not (Test-FmsFileDoPath -LiteralPath $jsonDir)) { New-FmsFileDoItem -ItemType Directory -Force -Path $jsonDir | Out-Null }

    Set-FmsFileDoContent -LiteralPath $Json     -Value $jsonText -Encoding utf8NoBOM
    Set-FmsFileDoContent -LiteralPath $Markdown -Value $mdText   -Encoding utf8NoBOM
}
finally { Exit-CodeLockScope -Scope $codeScope }

Write-Info "generate-flavor-matrix: $($flavors.Count) flavor(s), $($flagOrder.Count) flag(s), $($setOrder.Count) source-set row(s) -> $Json, $Markdown"
exit 0
