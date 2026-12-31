#!/usr/bin/env pwsh
<#
.SYNOPSIS
    Retrieve a retained release's deobfuscation payload by version, or verify that
    one is really stored and really readable.

.DESCRIPTION
    Spec S1695 - release-deobfuscation-artifact-retention. Counterpart of
    scripts/release/retain-deobfuscation.ps1, which fills the archive this reads.

    The archive is keyed by versionCode, but the operator arriving from a crash
    report usually holds a versionName - both are accepted, as is -Latest.

    Exit codes:
      0 - request answered: payload extracted, verification passed, -List printed
          the archive (an empty archive is an answer, not a failure), or -Symbol
          judged every symbol ("NOT IN MAPPING" is an answer too).
      1 - the requested release or variant is not retained, -Verify found the
          stored payload missing, unreadable, or not matching its recorded hash,
          or -Symbol was given a payload that was not read out of the bundle.
      2 - archive root unreachable or unreadable, or an invalid invocation.

.PARAMETER VersionCode
    Exact archive key to fetch.

.PARAMETER VersionName
    Version string as recorded in the manifests, for the common case where the
    crash report names a version rather than a code.

.PARAMETER Latest
    Fetch the highest retained versionCode.

.PARAMETER Variant
    Which published variant to fetch. Defaults to standard.

.PARAMETER Destination
    Where to extract. Defaults to temp/deobfuscation, per the repository rule that
    scratch artifacts live under temp/.

.PARAMETER List
    Print every retained release and exit. Needs no version argument.

.PARAMETER Verify
    Read the stored payload back and check it against its recorded hash. Extracts
    nothing. This is the mode the pre-release gate consumes.

.PARAMETER Symbol
    Comma-separated symbols Google Play names on a release page, obfuscated or not
    ("os0.p", "com.sza.fastmediasorter.Foo.bar" or a class alone). Prints what each
    one is in the mapping of the shipped bundle and extracts nothing. A member whose
    original name carries another class was merged or inlined there by R8
    (GOOGLE-PLAY section 12 item A).

.PARAMETER Bundle
    With -Symbol: read the mapping out of this shipped .aab instead of the archive.
    Needed where the archive holds the mapping of the build output, as for wear.

.PARAMETER Json
    Emit machine-readable output for -List and -Verify.

.PARAMETER ArchiveRoot
    Root of the archive. Must match the root retain-deobfuscation.ps1 wrote to.

.EXAMPLE
    pwsh -File scripts/release/fetch-deobfuscation.ps1 -VersionCode 260812204

.EXAMPLE
    pwsh -File scripts/release/fetch-deobfuscation.ps1 -VersionCode 261125022 -Symbol "os0.p"

.EXAMPLE
    pwsh -File scripts/release/fetch-deobfuscation.ps1 -List
#>

[CmdletBinding()]
param(
    [int]    $VersionCode,
    [string] $VersionName,
    [switch] $Latest,
    [ValidateSet('standard', 'lite', 'photos', 'legacy', 'vr', 'noLegal', 'wear')]
    [string] $Variant = 'standard',
    [string] $Destination = 'temp/deobfuscation',
    [switch] $List,
    [switch] $Verify,
    [string[]] $Symbol,
    [string] $Bundle,
    [switch] $Json,
    [string] $ArchiveRoot,
    [switch] $Help
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } } }

if ($Help) {
    & (Join-Path $PSScriptRoot '..\utils\help.ps1') -Name 'scripts/release/fetch-deobfuscation.ps1'
    exit $LASTEXITCODE
}

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

$ErrorActionPreference = 'Stop'

# Rule 7: under 'Stop' a bare Write-Error throws and swallows the exit code that
# follows, so every non-zero exit routes through here with -ErrorAction Continue.
function Exit-Fetch {
    param([Parameter(Mandatory)] [string] $Message, [Parameter(Mandatory)] [int] $Code)
    Write-Error "fetch-deobfuscation: $Message" -ErrorAction Continue
    exit $Code
}

Add-Type -AssemblyName System.IO.Compression.FileSystem

. "$PSScriptRoot\..\utils\project-paths.ps1"

# ----------------------------------------------------------------------
# Symbol resolution. R8 names differ only by case, so every comparison here is
# ordinal; PowerShell's own -eq would resolve a symbol to its neighbour.
# ----------------------------------------------------------------------
function Resolve-MappingSymbols {
    param(
        [Parameter(Mandatory)] [string]   $ZipPath,
        [Parameter(Mandatory)] [string]   $EntryName,
        [Parameter(Mandatory)] [string[]] $Names
    )

    # A dotted symbol is either a class or a class plus a member, and only the mapping can tell.
    $wanted = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::Ordinal)
    foreach ($name in $Names) {
        [void]$wanted.Add($name)
        $dot = $name.LastIndexOf('.')
        if ($dot -gt 0) { [void]$wanted.Add($name.Substring(0, $dot)) }
    }

    $blocks = [System.Collections.Generic.List[object]]::new()
    $classCount = 0
    $archive = [System.IO.Compression.ZipFile]::OpenRead($ZipPath)
    try {
        $entry = $archive.GetEntry($EntryName)
        if (-not $entry) { throw "no $EntryName inside" }
        $reader = [System.IO.StreamReader]::new($entry.Open())
        try {
            $current = $null
            while ($null -ne ($line = $reader.ReadLine())) {
                if ($line.Length -eq 0 -or $line[0] -eq '#') { continue }
                if ($line[0] -eq ' ') {
                    if ($current) { $current.Lines.Add($line) }
                    continue
                }
                $current = $null
                $arrow = $line.IndexOf(' -> ')
                if ($arrow -lt 0) { continue }
                $classCount++
                $original = $line.Substring(0, $arrow)
                $shipped = $line.Substring($arrow + 4).TrimEnd(':')
                if ($wanted.Contains($shipped) -or $wanted.Contains($original)) {
                    $current = [pscustomobject]@{
                        Original = $original
                        Shipped  = $shipped
                        Lines    = [System.Collections.Generic.List[string]]::new()
                    }
                    $blocks.Add($current)
                }
            }
        }
        finally { $reader.Dispose() }
    }
    finally { $archive.Dispose() }

    # An unparsed mapping would otherwise answer "not in mapping" for everything.
    if ($classCount -eq 0) { throw "$EntryName holds no class line" }

    Write-Host "Mapping:      $classCount classes, $ZipPath" -ForegroundColor Cyan
    foreach ($name in $Names) {
        $asClass = @($blocks | Where-Object { $_.Shipped -ceq $name -or $_.Original -ceq $name })
        if ($asClass.Count -gt 0) {
            foreach ($block in $asClass) { Write-Host "$name = class $($block.Original)" }
            continue
        }

        $dot = $name.LastIndexOf('.')
        $owner = if ($dot -gt 0) { $name.Substring(0, $dot) } else { $name }
        $member = if ($dot -gt 0) { $name.Substring($dot + 1) } else { '' }
        $owners = @($blocks | Where-Object { $_.Shipped -ceq $owner -or $_.Original -ceq $owner })
        if ($owners.Count -eq 0) {
            Write-Host "$name = NOT IN MAPPING (no such class)" -ForegroundColor Yellow
            continue
        }
        foreach ($block in $owners) {
            $found = [System.Collections.Generic.List[string]]::new()
            foreach ($raw in $block.Lines) {
                $arrow = $raw.LastIndexOf(' -> ')
                if ($arrow -lt 0) { continue }
                $signature = $raw.Substring(0, $arrow).Trim() -replace '^\d+:\d+:', '' -replace '(:\d+){1,2}$', ''
                $plainName = (($signature -replace '\(.*$', '') -split '[ .]')[-1]
                $isMember = $raw.Substring($arrow + 4) -ceq $member -or
                    ($block.Original -ceq $owner -and $plainName -ceq $member)
                if ($isMember -and -not $found.Contains($signature)) { $found.Add($signature) }
            }
            if ($found.Count -eq 0) {
                Write-Host "$name = NOT IN MAPPING (class $($block.Original) has no such member)" -ForegroundColor Yellow
                continue
            }
            Write-Host "$name = class $($block.Original), member:"
            foreach ($signature in $found) { Write-Host "    $signature" }
        }
    }
}

# `pwsh -File` hands a comma-separated list over as one string.
$symbolNames = @($Symbol | ForEach-Object { "$_" -split ',' } | ForEach-Object { $_.Trim() } | Where-Object { $_ })

if ($Bundle) {
    if ($symbolNames.Count -eq 0) { Exit-Fetch -Message '-Bundle is read only with -Symbol.' -Code 2 }
    if (-not (Test-FmsFileDoPath -LiteralPath $Bundle)) { Exit-Fetch -Message "bundle not found: $Bundle" -Code 2 }
    try {
        Resolve-MappingSymbols -ZipPath (Resolve-Path -LiteralPath $Bundle).Path -Names $symbolNames `
            -EntryName 'BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map'
    }
    catch {
        Exit-Fetch -Message "mapping could not be read from ${Bundle}: $_" -Code 2
    }
    exit 0
}

if (-not $ArchiveRoot) {
    $ArchiveRoot = Get-ArtifactSink -Kind Deobfuscation -Quiet
}

if (-not $ArchiveRoot -or -not (Test-FmsFileDoPath -LiteralPath $ArchiveRoot)) {
    # Not exit 1: an absent archive root says nothing about whether any given
    # release was retained, only that the archive could not be consulted.
    $named = if ($ArchiveRoot) { $ArchiveRoot } else { 'the Deobfuscation sink (set FMS_SINK_DEOBFUSCATION)' }
    Exit-Fetch -Message "archive root not found: $named" -Code 2
}

# ----------------------------------------------------------------------
# Read every release manifest once. The archive is a flat set of versionCode
# folders, so this is the whole index.
# ----------------------------------------------------------------------
function Get-Releases {
    $releases = @()
    foreach ($dir in (Get-FmsFileDoChildItem -LiteralPath $ArchiveRoot -Directory -ErrorAction SilentlyContinue)) {
        $manifestPath = Join-Path $dir.FullName 'manifest.json'
        if (-not (Test-FmsFileDoPath -LiteralPath $manifestPath)) { continue }
        try {
            $manifest = (Read-FmsFileDoText ($manifestPath)) | ConvertFrom-Json
        }
        catch {
            Write-Warning "fetch-deobfuscation: unreadable manifest, skipped: $manifestPath"
            continue
        }
        $releases += [pscustomobject]@{
            VersionCode = [int]$manifest.versionCode
            VersionName = $manifest.versionName
            Variants    = @($manifest.variants)
            Dir         = $dir.FullName
        }
    }
    return @($releases | Sort-Object VersionCode)
}

$releases = Get-Releases

if ($List) {
    if ($Json) {
        $releases | ForEach-Object {
            [pscustomobject]@{
                versionCode = $_.VersionCode
                versionName = $_.VersionName
                variants    = @($_.Variants | ForEach-Object { $_.variant })
                bytes       = (@($_.Variants | ForEach-Object { [long]$_.payloadBytes }) | Measure-Object -Sum).Sum
            }
        } | ConvertTo-Json -Depth 5 -AsArray
        exit 0
    }

    if ($releases.Count -eq 0) {
        Write-Host "Archive is empty: $ArchiveRoot" -ForegroundColor Yellow
        exit 0
    }

    Write-Host "Retained releases in $ArchiveRoot" -ForegroundColor Cyan
    foreach ($release in $releases) {
        $bytes = (@($release.Variants | ForEach-Object { [long]$_.payloadBytes }) | Measure-Object -Sum).Sum
        $names = (@($release.Variants | ForEach-Object { $_.variant }) -join ', ')
        Write-Host ("  {0,-11} {1,-16} {2,7:N1} MB  [{3}]" -f $release.VersionCode, $release.VersionName, ($bytes / 1MB), $names)
    }
    exit 0
}

# ----------------------------------------------------------------------
# Resolve which release was asked for. Exactly one selector, because two of them
# can disagree and guessing which one the operator meant is worse than refusing.
# ----------------------------------------------------------------------
$selectors = @()
if ($VersionCode -gt 0) { $selectors += '-VersionCode' }
if ($VersionName)       { $selectors += '-VersionName' }
if ($Latest)            { $selectors += '-Latest' }

if ($selectors.Count -eq 0) {
    Exit-Fetch -Message 'no release selected: pass -VersionCode, -VersionName or -Latest, or use -List to see what is retained.' -Code 2
}
if ($selectors.Count -gt 1) {
    Exit-Fetch -Message "pass exactly one of -VersionCode / -VersionName / -Latest (got $($selectors -join ', '))." -Code 2
}

$target = $null
if ($Latest) {
    $target = $releases | Select-Object -Last 1
    if (-not $target) {
        Exit-Fetch -Message "archive holds no retained release: $ArchiveRoot" -Code 1
    }
}
elseif ($VersionCode -gt 0) {
    $target = $releases | Where-Object { $_.VersionCode -eq $VersionCode } | Select-Object -First 1
    if (-not $target) {
        Exit-Fetch -Message "versionCode $VersionCode is not retained. Run -List to see what is." -Code 1
    }
}
else {
    $matched = @($releases | Where-Object { $_.VersionName -eq $VersionName })
    if ($matched.Count -eq 0) {
        Exit-Fetch -Message "versionName $VersionName is not retained. Run -List to see what is." -Code 1
    }

    # S2722: one release occupies several archive directories - the phone and the
    # watch stamp the same versionName but each artifact is filed under its own
    # versionCode. So the variant, not the name, is what picks between them; before
    # this the operator holding a wear crash report and nothing but a versionName
    # got "matches several retained releases" and no way forward.
    $holding = @($matched | Where-Object { @($_.Variants | ForEach-Object { $_.variant }) -contains $Variant })
    if ($holding.Count -eq 0) {
        $held = (@($matched | ForEach-Object { $_.Variants } | ForEach-Object { $_.variant }) | Sort-Object -Unique) -join ', '
        Exit-Fetch -Message "versionName $VersionName is retained but holds no '$Variant' payload. It holds: $held." -Code 1
    }
    # Version names are derived from a timestamp and are unique per artifact, but a
    # duplicate must not be resolved by silently picking one.
    if ($holding.Count -gt 1) {
        Exit-Fetch -Message ("versionName $VersionName matches several retained releases holding '$Variant' " +
            "($(($holding | ForEach-Object { $_.VersionCode }) -join ', ')). Re-run with -VersionCode.") -Code 2
    }
    $target = $holding[0]
}

$record = $target.Variants | Where-Object { $_.variant -eq $Variant } | Select-Object -First 1
if (-not $record) {
    $held = (@($target.Variants | ForEach-Object { $_.variant }) -join ', ')
    Exit-Fetch -Message "release $($target.VersionCode) is retained but holds no '$Variant' payload. It holds: $held." -Code 1
}

$payloadPath = Join-Path $target.Dir "$Variant-deobfuscation.zip"
if (-not (Test-FmsFileDoPath -LiteralPath $payloadPath)) {
    Exit-Fetch -Message "manifest records '$Variant' for $($target.VersionCode) but the payload file is missing: $payloadPath" -Code 1
}

# ----------------------------------------------------------------------
# Verification mode. Reads the stored mapping back through the archive and
# recomputes its hash, rather than trusting the file's presence or its size: a
# cloud folder mid-sync typically presents a correctly sized placeholder, which
# is exactly the "retention succeeded into the void" failure this guards.
# ----------------------------------------------------------------------
if ($Verify) {
    $failure = $null
    $actualHash = $null

    try {
        $archive = [System.IO.Compression.ZipFile]::OpenRead($payloadPath)
        try {
            $entry = $archive.GetEntry('mapping.txt')
            if (-not $entry) {
                $failure = 'payload-has-no-mapping'
            }
            else {
                $stream = $entry.Open()
                try {
                    $actualHash = (Get-FileHash -InputStream $stream -Algorithm SHA256).Hash.ToLower()
                }
                finally {
                    $stream.Dispose()
                }
            }
        }
        finally {
            $archive.Dispose()
        }
    }
    catch {
        $failure = 'payload-unreadable'
    }

    if (-not $failure -and $actualHash -ne "$($record.mappingSha256)".ToLower()) {
        $failure = 'hash-mismatch'
    }

    $result = [ordered]@{
        versionCode = $target.VersionCode
        versionName = $target.VersionName
        variant     = $Variant
        payload     = $payloadPath
        expected    = $record.mappingSha256
        actual      = $actualHash
        verdict     = if ($failure) { $failure } else { 'ok' }
    }

    if ($Json) { $result | ConvertTo-Json -Depth 4 }

    if ($failure) {
        Exit-Fetch -Message "verification FAILED for $Variant at $($target.VersionCode): $failure (expected $($record.mappingSha256), got $actualHash)" -Code 1
    }

    if (-not $Json) {
        Write-Host "Verified:     $Variant at $($target.VersionCode) reads back intact ($actualHash)" -ForegroundColor Green
    }
    exit 0
}

if ($symbolNames.Count -gt 0) {
    if ($record.source -ne 'bundle') {
        Exit-Fetch -Message ("the '$Variant' payload of $($target.VersionCode) was stored from '$($record.source)', " +
            'not from the shipped bundle. Re-run with -Bundle <aab> -Symbol.') -Code 1
    }
    try {
        Resolve-MappingSymbols -ZipPath $payloadPath -EntryName 'mapping.txt' -Names $symbolNames
    }
    catch {
        Exit-Fetch -Message "mapping could not be read from ${payloadPath}: $_" -Code 2
    }
    exit 0
}

$outDir = Join-Path (Join-Path $Destination "$($target.VersionCode)") $Variant
if (-not (Test-FmsFileDoPath -LiteralPath $outDir)) {
    New-FmsFileDoItem -ItemType Directory -Path $outDir -Force | Out-Null
}

Write-Host "Release:      $($target.VersionCode) ($($target.VersionName)), variant $Variant, source $($record.source)" -ForegroundColor Cyan
Write-Host "Extracting:   $payloadPath" -ForegroundColor Cyan

try {
    Expand-FmsFileDoZip -Archive $payloadPath -Destination $outDir -Force
}
catch {
    Exit-Fetch -Message "payload could not be extracted: $payloadPath ($_)" -Code 1
}

$mappingOut = Join-Path $outDir 'mapping.txt'
if (-not (Test-FmsFileDoPath -LiteralPath $mappingOut)) {
    Exit-Fetch -Message "payload extracted but carries no mapping.txt: $payloadPath" -Code 1
}

Write-Host "Symbols:      $($record.symbolCount) file(s) under $(Join-Path $outDir 'symbols')" -ForegroundColor Green
# Last line, deliberately bare: it is fed straight to a retrace tool or to
# assert-enum-persistence-contract.ps1 -Mapping.
Write-Host (Resolve-Path -LiteralPath $mappingOut).Path
exit 0
