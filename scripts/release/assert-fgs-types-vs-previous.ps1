#requires -Version 7.0
<#
.SYNOPSIS
    Refuse a foreground-service type in the standard release that the previous release did not
    ship and the registry does not allow for standard (S4413).

.DESCRIPTION
    Release 46 was refused at the Play commit (HTTP 403) because the standard bundle carried the
    camera foreground-service type without a Play Console declaration, and the discovery came
    after the sweep and the build - a second AAB was the price. This check runs at the release
    campaign's assessment step instead, before the device half.

    The subject is the MERGED standard-release manifest: every android:foregroundServiceType token
    of a service the merge kept (a tools:node="remove" service does not count). The baseline is
    the previous release's type set, read from the newest fgs-types.json that
    retain-deobfuscation.ps1 writes beside each retained release and
    confirm-fgs-snapshot.ps1 confirms once Play production carries it (S4499); with no snapshot
    yet, the baseline is the registry's foregroundServiceType rows whose flavors include standard.
    A fgs-types.pending.json - a bundle built but not (yet) accepted by Play - is never a baseline;
    the verdict lists the versionCodes it ignored.

    A type is a finding when it is not in the baseline. Against a snapshot a registry row does not
    excuse it: the standard store build never gains a foreground-service type, and a capability that
    needs one stays in noLegal (release 47 was refused with HTTP 403 over a registered dataSync).

    -Artifact legacy judges the Android 7 bundle of the same listing. Play Console declares foreground
    services per application, not per bundle, so until a legacy release is confirmed its baseline is the
    newest confirmed standard release at or below its own: a type standard never shipped has no
    declaration behind it. Only with neither snapshot do the registry rows naming both flavors answer.

    Without -Build the script never runs gradle and judges whatever merged manifest is on disk.

.PARAMETER Artifact
    Which phone bundle is judged: phone (default, the standard flavor) or legacy.

.PARAMETER Manifest
    The merged manifest to judge. Default: the newest AndroidManifest.xml under
    app_v2/build/intermediates/merged_manifests/<flavor>Release/ of this tree.

.PARAMETER Snapshot
    A previous release's fgs-types.json. Default: the newest confirmed one under -ArchiveRoot.

.PARAMETER ArchiveRoot
    The deobfuscation archive root that holds <versionCode>/fgs-types.json. Default: the resolved
    Deobfuscation artifact sink - the root retain-deobfuscation.ps1 writes to.

.PARAMETER RegistryPath
    The manifest risk registry. Default: docs/manifest-risk-registry.jsonl.

.PARAMETER Build
    Run :app_v2:process<Flavor>ReleaseManifest first, under the Build.Phone domain lock, so the
    judged manifest is the current tree's.

.PARAMETER Help
    Print this help and exit 0.

.EXAMPLE
    pwsh -NoProfile -File scripts/release/assert-fgs-types-vs-previous.ps1 -Build

.EXAMPLE
    pwsh -NoProfile -File scripts/release/assert-fgs-types-vs-previous.ps1 -Manifest temp/S4413/AndroidManifest.xml -ArchiveRoot temp/S4413/archive

.NOTES
    Exit codes (CLAUDE.md Rule 7):
      0 - pass: every foreground-service type is in the baseline; the type set is printed.
      1 - fail: a type is new in the standard store build - strip it from standard before the
          campaign continues.
      2 - could not verify: the merged manifest is absent or not well-formed XML, the snapshot or
          the registry cannot be read, or the -Build gradle task failed.
      4 - -Build only: the Build.Phone domain is queued (Enter-BuildLockOrExit exits on its own).
#>
[CmdletBinding()]
param(
    [ValidateSet('phone', 'legacy')] [string] $Artifact = 'phone',
    [string] $Manifest,
    [string] $Snapshot,
    [string] $ArchiveRoot,
    [string] $RegistryPath,
    [switch] $Build,
    [switch] $Help
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } }; function Read-FmsFileDoLines { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllLines($Path,$Encoding) } else { [IO.File]::ReadAllLines($Path) } } }

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

if ($Help) {
    Get-Help -Full $MyInvocation.MyCommand.Path
    exit 0
}

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$projectRoot = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$flavor = if ($Artifact -eq 'legacy') { 'legacy' } else { 'standard' }
$snapshotStem = if ($Artifact -eq 'legacy') { 'fgs-types.legacy' } else { 'fgs-types' }
$manifestTask = "process$($flavor.Substring(0, 1).ToUpperInvariant() + $flavor.Substring(1))ReleaseManifest"
$mergedRoot = Join-Path $projectRoot "app_v2/build/intermediates/merged_manifests/${flavor}Release"

if ($Build) {
    $wrapperName = if ($IsWindows) { 'gradlew.bat' } else { 'gradlew' }
    $gradlew = Join-Path $projectRoot $wrapperName
    if (-not (Test-FmsFileDoPath -LiteralPath $gradlew -PathType Leaf)) {
        Write-Host "assert-fgs-types-vs-previous: COULD NOT VERIFY ($wrapperName not found at $gradlew)" -ForegroundColor Red
        exit 2
    }
    . (Join-Path $PSScriptRoot '../utils/agent-lock.ps1')
    Enter-BuildLockOrExit -Reason 'assert-fgs-types-vs-previous.ps1' -Domain Build.Phone
    $gradleExit = 0
    Push-Location $projectRoot
    try {
        Write-Host "Running: gradlew :app_v2:$manifestTask" -ForegroundColor Yellow
        & $gradlew ":app_v2:$manifestTask" '-Pchaquopy.enabled=false' --configuration-cache
        $gradleExit = $LASTEXITCODE
    }
    finally {
        Pop-Location
        Exit-AgentLock -Name 'Build' -Domains @('Build.Phone')
    }
    if ($gradleExit -ne 0) {
        Write-Host "assert-fgs-types-vs-previous: COULD NOT VERIFY ($manifestTask failed, exit $gradleExit)" -ForegroundColor Red
        exit 2
    }
}

# --- The merged manifest ---------------------------------------------------------------------
if (-not $Manifest -and (Test-FmsFileDoPath -LiteralPath $mergedRoot)) {
    $found = Get-FmsFileDoChildItem -LiteralPath $mergedRoot -Recurse -File -Filter 'AndroidManifest.xml' -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if ($found) { $Manifest = $found.FullName }
}
if (-not $Manifest -or -not (Test-FmsFileDoPath -LiteralPath $Manifest -PathType Leaf)) {
    $shown = if ($Manifest) { $Manifest } else { $mergedRoot }
    Write-Host "assert-fgs-types-vs-previous: COULD NOT VERIFY (merged $flavor-release manifest not found: $shown; pass -Build)" -ForegroundColor Red
    exit 2
}

$androidNs = 'http://schemas.android.com/apk/res/android'
$toolsNs = 'http://schemas.android.com/tools'
$doc = [System.Xml.XmlDocument]::new()
$parsed = $true
try { $doc.Load((Resolve-Path -LiteralPath $Manifest).Path) } catch { $parsed = $false }
if (-not $parsed) {
    Write-Host "assert-fgs-types-vs-previous: COULD NOT VERIFY ($Manifest is not well-formed XML)" -ForegroundColor Red
    exit 2
}
$types = [System.Collections.Generic.SortedSet[string]]::new([StringComparer]::Ordinal)
foreach ($service in $doc.SelectNodes('//service')) {
    if ($service.GetAttribute('node', $toolsNs) -eq 'remove') { continue }
    foreach ($raw in ($service.GetAttribute('foregroundServiceType', $androidNs) -split '\|')) {
        $type = $raw.Trim()
        if ($type) { [void]$types.Add($type) }
    }
}

# --- The registry: types allowed for the judged bundle ---------------------------------------
$registryFile = if ($RegistryPath) { $RegistryPath } else { Join-Path $projectRoot 'docs/manifest-risk-registry.jsonl' }
if (-not (Test-FmsFileDoPath -LiteralPath $registryFile -PathType Leaf)) {
    Write-Host "assert-fgs-types-vs-previous: COULD NOT VERIFY (registry not found: $registryFile)" -ForegroundColor Red
    exit 2
}
$registered = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
$badLine = 0
$lineNo = 0
foreach ($rawLine in @(Read-FmsFileDoLines ($registryFile))) {
    $lineNo++
    if (-not $rawLine.Trim()) { continue }
    $row = $null
    try { $row = $rawLine | ConvertFrom-Json } catch { $badLine = $lineNo; break }
    if ($row.PSObject.Properties.Name -notcontains 'kind' -or [string]$row.kind -ne 'foregroundServiceType') { continue }
    $rowFlavors = @(if ($row.PSObject.Properties.Name -contains 'flavors') { $row.flavors } else { @() })
    if ($rowFlavors -contains 'standard' -and $rowFlavors -contains $flavor) { [void]$registered.Add([string]$row.key) }
}
if ($badLine -gt 0) {
    Write-Host "assert-fgs-types-vs-previous: COULD NOT VERIFY (line $badLine of $registryFile is not JSON)" -ForegroundColor Red
    exit 2
}

# --- The baseline: the previous release's snapshot, else the registry -------------------------
if (-not $Snapshot) {
    if (-not $ArchiveRoot) {
        . (Join-Path $PSScriptRoot '../utils/project-paths.ps1')
        $ArchiveRoot = Get-ArtifactSink -Kind Deobfuscation -Quiet
    }
    # retain-deobfuscation.ps1 writes the judged build's own snapshot before the Play commit, so a
    # snapshot at or above the manifest's versionCode is this build (or a later one), never "the previous
    # release": taking it as the baseline turned release 47's refused dataSync into its own excuse.
    $judgedCode = [long]::MaxValue
    $codeAttr = $doc.DocumentElement.GetAttribute('versionCode', 'http://schemas.android.com/apk/res/android')
    if ($codeAttr -match '^\d+$') { $judgedCode = [long]$codeAttr }
    if ($ArchiveRoot -and (Test-FmsFileDoPath -LiteralPath $ArchiveRoot -PathType Container)) {
        $newestBelow = {
            param([string] $FileName, [long] $Ceiling)
            Get-FmsFileDoChildItem -LiteralPath $ArchiveRoot -Directory -ErrorAction SilentlyContinue |
                Where-Object { $_.Name -match '^\d+$' -and [long]$_.Name -lt $Ceiling -and (Test-FmsFileDoPath -LiteralPath (Join-Path $_.FullName $FileName) -PathType Leaf) } |
                Sort-Object { [long]$_.Name } -Descending | Select-Object -First 1 |
                ForEach-Object { Join-Path $_.FullName $FileName }
        }
        $Snapshot = & $newestBelow "$snapshotStem.json" $judgedCode
        if (-not $Snapshot -and $Artifact -eq 'legacy') {
            # The standard bundle of the same release carries the legacy code with one more digit, so ten
            # times the code admits every phone release up to and including that one.
            $phoneCeiling = if ($judgedCode -lt [long]::MaxValue) { ($judgedCode + 1) * 10 } else { $judgedCode }
            $Snapshot = & $newestBelow 'fgs-types.json' $phoneCeiling
        }
    }
}
$pendingCodes = @()
if (-not $PSBoundParameters.ContainsKey('Snapshot') -and $ArchiveRoot -and (Test-FmsFileDoPath -LiteralPath $ArchiveRoot -PathType Container)) {
    # A pending snapshot is a bundle built but not (yet) carried by Play production: never a baseline
    # (S4499), named here so a refused release's types are not silently forgotten.
    $pendingCodes = @(Get-FmsFileDoChildItem -LiteralPath $ArchiveRoot -Directory -ErrorAction SilentlyContinue |
        Where-Object {
            $_.Name -match '^\d+$' -and
            (Test-FmsFileDoPath -LiteralPath (Join-Path $_.FullName "$snapshotStem.pending.json") -PathType Leaf) -and
            -not (Test-FmsFileDoPath -LiteralPath (Join-Path $_.FullName "$snapshotStem.json") -PathType Leaf)
        } | Sort-Object { [long]$_.Name } | ForEach-Object { $_.Name })
}
$baseline = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
$baselineName = ''
if ($Snapshot) {
    $snap = $null
    if (Test-FmsFileDoPath -LiteralPath $Snapshot -PathType Leaf) {
        try { $snap = (Read-FmsFileDoText ($Snapshot)) | ConvertFrom-Json } catch { $snap = $null }
    }
    if (-not $snap -or $snap.PSObject.Properties.Name -notcontains 'types') {
        Write-Host "assert-fgs-types-vs-previous: COULD NOT VERIFY (snapshot unreadable or has no types: $Snapshot)" -ForegroundColor Red
        exit 2
    }
    foreach ($t in @($snap.types)) { if ($t) { [void]$baseline.Add([string]$t) } }
    $snapCode = if ($snap.PSObject.Properties.Name -contains 'versionCode') { $snap.versionCode } else { '?' }
    $baselineName = "snapshot of versionCode $snapCode ($Snapshot)"
}
else {
    foreach ($t in $registered) { [void]$baseline.Add($t) }
    $baselineName = "registry rows for $(@($flavor, 'standard') | Select-Object -Unique | Join-String -Separator ' and ') (no $snapshotStem.json snapshot yet)"
}

# --- Verdict --------------------------------------------------------------------------------
# A registry row is no excuse against a snapshot: release 47 carried dataSync, registered for standard
# with a Console declaration on record, and Play still refused the commit with HTTP 403.
$newTypes = [System.Collections.Generic.List[string]]::new()
foreach ($type in $types) {
    if (-not $baseline.Contains($type)) { $newTypes.Add($type) }
}

$typeList = if ($types.Count -gt 0) { @($types) -join ', ' } else { '(none)' }
Write-Host "fgs-types: manifest $Manifest"
Write-Host "fgs-types: baseline $baselineName"
if ($pendingCodes.Count -gt 0) {
    Write-Host "fgs-types: ignored unconfirmed snapshot(s) of versionCode $($pendingCodes -join ', ') - Play production does not carry them yet (confirm-fgs-snapshot.ps1)"
}
Write-Host "fgs-types: $flavor release types: $typeList"
if ($newTypes.Count -gt 0) {
    foreach ($type in $newTypes) {
        Write-Host "  foregroundServiceType '$type' is new in the $flavor store build: strip it from $flavor (its capability stays in noLegal) before the campaign continues" -ForegroundColor Red
    }
    Write-Host "assert-fgs-types-vs-previous: FAIL ($($newTypes.Count) new type(s): $($newTypes -join ', '))" -ForegroundColor Red
    exit 1
}
Write-Host "assert-fgs-types-vs-previous: PASS ($($types.Count) type(s): $typeList)" -ForegroundColor Green
exit 0
