#requires -Version 7.0
<#
.SYNOPSIS
    Refuse a release bundle that shrinks reach against the previous release: a newly required device
    feature, a higher minSdk or a dropped native ABI (S4668, S4957, contract GOOGLE-PLAY rule 9 and
    section 4 rung 2).

.DESCRIPTION
    Play filters devices by the required features of the bundle, implied ones included: in S0918 an
    activity locked to screenOrientation="portrait" implied a required android.hardware.screen.portrait
    and removed every landscape-only device (20 468 -> 17 510 supported devices between two bundles).
    The manifest source does not show this class, and `bundletool dump manifest` lists explicit
    features only, so the required set is read from `aapt2 dump badging` of the bundle.

    How a bundle is read (S4937):
      - a bundle holding the base module only: its manifest, resource table, res/ and lib/ are
        repacked into a proto-format APK, converted with `aapt2 convert --output-format binary` and
        dumped. No bundletool is needed. lib/ is what makes badging print the native-code line; a
        snapshot written before S4957 left it out and so names no ABI.
      - a bundle with further modules, or any bundle when -Bundletool is passed: a universal APK
        built with `bundletool build-apks --mode=universal`, then dumped.

    Direction: a feature that becomes REQUIRED narrows reach and fails this check, naming the
    uses-implied-feature trigger when badging gives one. A feature that is no longer required widens
    reach and is printed as information. The contract states the same direction since its
    2026-11-15 correction (rule 9, section 4 rung 2).

    The same verdict judges the two other bundle-side regressions of rule 9 (S4957):
      - minSdk: a higher value than the previous release removes every device below it and fails; a
        lower one widens reach and is information. Either dump without a min SDK line is exit 2.
      - native ABIs: an ABI the previous release shipped and this one drops fails. An added ABI, and
        a bundle that drops native code altogether (it then installs on every ABI), widen reach and
        are information. A previous dump with no native-code line against a bundle that ships native
        code is exit 2: it is either a pre-S4957 snapshot dumped without lib/, or a release that had
        no native code, which the new code narrows - re-seed the baseline with -SnapshotTo from the
        shipped bundle to tell the two apart.

    Badging lines read:
      uses-feature: name='x'               required (also the older uses-feature:'x' form), unless
                                           the line carries required='false'
      uses-feature-not-required: name='x'  not required
      uses-implied-feature: name='x' reason='r'  (or uses-implied-feature:'x','r') - the trigger
      minSdkVersion:'n'                    the min SDK (also the older sdkVersion:'n' form)
      native-code: 'a' 'b'                 the ABIs, together with alt-native-code: 'c'
    A dump with no `package:` line is not badging output and is refused (exit 2).

    Three artifacts are judged, each against its own previous release (-Artifact, S4952). Their
    snapshot files inside a <versionCode>/ folder of the deobfuscation archive root - the root
    retain-deobfuscation.ps1 writes to - are:
      phone      required-features.txt            pending: required-features.pending.txt
      wear       required-features.wear.txt       pending: required-features.wear.pending.txt
      watchface  required-features.watchface.txt  pending: required-features.watchface.pending.txt
    The watch app and the watch face share one versionCode, so the artifact is part of the name. A
    judged bundle that is not the declared watch artifact (no required android.hardware.type.watch,
    or the wrong side of the .watchface package suffix), and a previous release of another package,
    are refused with exit 2.

    The previous release is the newest folder below the judged versionCode that carries a Play
    production mark of that artifact, written by confirm-fgs-snapshot.ps1: for the phone
    required-features.txt or fgs-types.json, for every other artifact its confirmed snapshot. A folder
    without a mark (a refused or unshipped build, another artifact's release) is passed over. When
    the phone's marked folder holds no required-features.txt the script exits 2 and never falls back
    to an older release. An unconfirmed pending snapshot newer than the baseline is named in the
    output and not used.

    The pending file is written by retain-deobfuscation.ps1 at build time for the phone (through
    -SnapshotTo), and by this script's -RecordPending for the watch artifacts, whose builds retain
    no bundle.

    The script never runs gradle and takes no lock. bundletool and aapt2 run only for an input given
    as a bundle; their scratch output goes under -WorkDir, never the repository root.

.PARAMETER Artifact
    Which published artifact is judged: phone (default, the Android 8+ bundle), legacy (the Android
    7 bundle of the same listing), wear or watchface. The two phone bundles share a package, so each
    is told apart by its own family - an eight-digit versionCode and a minSdk below 26 for legacy -
    and is compared only with its own previous release.

.PARAMETER Bundle
    The release bundle to judge. Default: the newest .aab of the artifact's release build in this
    tree - app_v2/build/outputs/bundle/standardRelease/, app_v2/build/outputs/bundle/legacyRelease/,
    wear/build/outputs/bundle/standardRelease/ or watchface/build/outputs/bundle/release/. Ignored
    with -BadgingFile.

.PARAMETER Previous
    The previous release's bundle, in place of the archived snapshot. Ignored with
    -PreviousBadgingFile.

.PARAMETER ArchiveRoot
    The deobfuscation archive root holding <versionCode>/ folders. Default: the resolved
    Deobfuscation artifact sink, as retain-deobfuscation.ps1 resolves it.

.PARAMETER Bundletool
    bundletool: a .jar (run with java -jar) or an executable wrapper. Passing it reads every bundle
    through a universal APK. Without it, bundletool is looked up only for a multi-module bundle:
    `bundletool` on PATH, else a bundletool*.jar in a PATH directory.

.PARAMETER Aapt2
    aapt2. Default: the newest build-tools/<version>/aapt2(.exe) under the Android SDK found from
    ANDROID_HOME, ANDROID_SDK_ROOT or %LOCALAPPDATA%\Android\Sdk.

.PARAMETER BadgingFile
    Already-dumped `aapt2 dump badging` text of the judged bundle, in place of -Bundle. Lets the
    suite run with neither tool.

.PARAMETER PreviousBadgingFile
    Already-dumped badging text of the previous release, in place of -Previous.

.PARAMETER SnapshotTo
    Write the judged bundle's badging text to this file and stop: no previous release is resolved
    and nothing is compared. Used to record a release's baseline.

.PARAMETER RecordPending
    After a PASS, and only then, write the judged badging as the artifact's pending snapshot under
    <ArchiveRoot>/<versionCode>/, unless a confirmed one is already there. A snapshot that cannot be
    written is exit 2. Ignored with -SnapshotTo, which compares nothing.

.PARAMETER WorkDir
    Scratch directory for the temporary APKs and the dumps. Default: temp/S4668/required-features,
    with a /<artifact> subfolder for wear and watchface.

.PARAMETER Help
    Print this help and exit 0.

.EXAMPLE
    pwsh -NoProfile -File scripts/release/assert-required-features-vs-previous.ps1 -Bundle DOWNLOADS/FastMediaSorter_standard_release.aab

.EXAMPLE
    pwsh -NoProfile -File scripts/release/assert-required-features-vs-previous.ps1 -Bundle D:\shipped\app.aab -SnapshotTo D:\archive\261000200\required-features.txt

.EXAMPLE
    pwsh -NoProfile -File scripts/release/assert-required-features-vs-previous.ps1 -BadgingFile temp/S4668/new.txt -PreviousBadgingFile temp/S4668/old.txt

.EXAMPLE
    pwsh -NoProfile -File scripts/release/assert-required-features-vs-previous.ps1 -Artifact wear -Bundle DOWNLOADS/FastMediaSorter_wear_release.aab -RecordPending

.NOTES
    Exit codes (CLAUDE.md Rule 7):
      0 - pass: the new bundle requires no feature the previous release did not, raises no minSdk
          and drops no ABI; the sets, both minSdk values and both ABI sets are printed.
          With -SnapshotTo: the snapshot is written. With -RecordPending: the pending snapshot is
          written or a confirmed one already exists.
      1 - fail: the new bundle removes devices - a newly required feature (declare it
          android:required="false" or remove its trigger), a higher minSdk, or a dropped ABI. Fix it
          before the upload.
      2 - could not verify: a tool, the bundle, the previous release or a dump is missing, a tool
          failed, its output is not badging text, a dump names no min SDK, the previous dump names no
          native code while the new bundle ships some, the bundle is not the declared artifact, the
          previous release is another package, or -RecordPending could not write.
    There is no exit 4 here: the script runs no gradle and so never waits for a build lock.
#>
[CmdletBinding()]
param(
    [ValidateSet('phone', 'legacy', 'wear', 'watchface')] [string] $Artifact = 'phone',
    [string] $Bundle,
    [string] $Previous,
    [string] $ArchiveRoot,
    [string] $Bundletool,
    [string] $Aapt2,
    [string] $BadgingFile,
    [string] $PreviousBadgingFile,
    [string] $SnapshotTo,
    [switch] $RecordPending,
    [string] $WorkDir,
    [switch] $Help
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name New-FmsFileDoItem -Value New-Item; Set-Alias -Name Find-FmsFileDoProgram -Value Get-Command; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } }; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

if ($Help) {
    Get-Help -Full $MyInvocation.MyCommand.Path
    exit 0
}

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

$projectRoot = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
if (-not $WorkDir) {
    $WorkDir = Join-Path $projectRoot 'temp/S4668/required-features'
    if ($Artifact -ne 'phone') { $WorkDir = Join-Path $WorkDir $Artifact }
}
$snapshotStem = if ($Artifact -eq 'phone') { 'required-features' } else { "required-features.$($Artifact.ToLowerInvariant())" }
$confirmedName = "$snapshotStem.txt"
$pendingName = "$snapshotStem.pending.txt"

function Resolve-ArchiveRoot {
    <# Returns Problem, Path: -ArchiveRoot, else the resolved Deobfuscation artifact sink. #>
    $root = $ArchiveRoot
    if (-not $root) {
        . (Join-Path $PSScriptRoot '../utils/project-paths.ps1')
        $root = Get-ArtifactSink -Kind Deobfuscation -Quiet
    }
    if (-not $root -or -not (Test-FmsFileDoPath -LiteralPath $root -PathType Container)) {
        $problem = "deobfuscation archive root not reachable: '$root'; set FMS_SINK_DEOBFUSCATION, or pass -ArchiveRoot, -Previous or -PreviousBadgingFile"
        return [pscustomobject]@{ Problem = $problem; Path = '' }
    }
    return [pscustomobject]@{ Problem = ''; Path = $root }
}

# --- Badging -----------------------------------------------------------------------------------
function Read-Badging {
    <# Returns Problem (non-empty = unparsable), VersionCode, Package, Required (sorted), NotRequired, Implied (name -> reason), MinSdk, Abis (sorted). #>
    param([string] $Text, [string] $Origin)
    $result = [pscustomobject]@{
        Problem     = ''
        VersionCode = $null
        Package     = ''
        Required    = [System.Collections.Generic.SortedSet[string]]::new([StringComparer]::Ordinal)
        NotRequired = [System.Collections.Generic.SortedSet[string]]::new([StringComparer]::Ordinal)
        Implied     = @{}
        MinSdk      = $null
        Abis        = [System.Collections.Generic.SortedSet[string]]::new([StringComparer]::Ordinal)
    }
    $sawPackage = $false
    foreach ($raw in ($Text -split "`r?`n")) {
        $line = $raw.Trim()
        $m = [regex]::Match($line, "^package:\s*name='([^']*)'(.*)$")
        if ($m.Success) {
            $sawPackage = $true
            $result.Package = $m.Groups[1].Value
            $code = [regex]::Match($m.Groups[2].Value, "versionCode='(\d+)'")
            if ($code.Success) { $result.VersionCode = [long]$code.Groups[1].Value }
            continue
        }
        $m = [regex]::Match($line, "^(?:minSdkVersion|sdkVersion):\s*'(\d+)'")
        if ($m.Success) { $result.MinSdk = [int]$m.Groups[1].Value; continue }
        $m = [regex]::Match($line, "^(?:alt-)?native-code:(.*)$")
        if ($m.Success) {
            foreach ($abi in [regex]::Matches($m.Groups[1].Value, "'([^']+)'")) { [void]$result.Abis.Add($abi.Groups[1].Value) }
            continue
        }
        $m = [regex]::Match($line, "^uses-feature-not-required:\s*(?:name=)?'([^']+)'")
        if ($m.Success) { [void]$result.NotRequired.Add($m.Groups[1].Value); continue }
        $m = [regex]::Match($line, "^uses-implied-feature:\s*(?:name=)?'([^']+)'\s*,?\s*(?:reason=)?'([^']*)'")
        if ($m.Success) { $result.Implied[$m.Groups[1].Value] = $m.Groups[2].Value; continue }
        $m = [regex]::Match($line, "^uses-feature:\s*(?:name=)?'([^']+)'(.*)$")
        if ($m.Success) {
            if ($m.Groups[2].Value -match "required='false'") { [void]$result.NotRequired.Add($m.Groups[1].Value) }
            else { [void]$result.Required.Add($m.Groups[1].Value) }
        }
    }
    if (-not $sawPackage) { $result.Problem = "no package: line, so this is not aapt2 dump badging output: $Origin" }
    elseif ($null -eq $result.MinSdk) { $result.Problem = "no minSdkVersion: or sdkVersion: line, so the min SDK cannot be judged: $Origin" }
    return $result
}

# --- Tools, resolved only when a bundle has to be dumped ----------------------------------------
function Resolve-Aapt2 {
    <# Returns Problem, Path. #>
    $aapt = $Aapt2
    if (-not $aapt) {
        $exe = if ($IsWindows) { 'aapt2.exe' } else { 'aapt2' }
        $sdkRoots = @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, $(if ($env:LOCALAPPDATA) { Join-Path $env:LOCALAPPDATA 'Android/Sdk' })) | Where-Object { $_ }
        foreach ($sdk in $sdkRoots) {
            $toolsDir = Join-Path $sdk 'build-tools'
            if (-not (Test-FmsFileDoPath -LiteralPath $toolsDir -PathType Container)) { continue }
            $newest = Get-FmsFileDoChildItem -LiteralPath $toolsDir -Directory -ErrorAction SilentlyContinue |
                Where-Object { $_.Name -match '^\d+(\.\d+)*' -and (Test-FmsFileDoPath -LiteralPath (Join-Path $_.FullName $exe) -PathType Leaf) } |
                Sort-Object { [version](([regex]::Match($_.Name, '^\d+(\.\d+){0,3}').Value) + $(if ($_.Name -notmatch '\.') { '.0' } else { '' })) } -Descending |
                Select-Object -First 1
            if ($newest) { $aapt = Join-Path $newest.FullName $exe; break }
        }
    }
    if (-not $aapt -or -not (Test-FmsFileDoPath -LiteralPath $aapt -PathType Leaf)) {
        $problem = if ($aapt) { "aapt2 not found: $aapt" } else { 'aapt2 not found under build-tools of ANDROID_HOME, ANDROID_SDK_ROOT or %LOCALAPPDATA%\Android\Sdk; pass -Aapt2' }
        return [pscustomobject]@{ Problem = $problem; Path = '' }
    }
    return [pscustomobject]@{ Problem = ''; Path = $aapt }
}

function Resolve-Bundletool {
    <# Returns Problem, Command (the argument prefix that runs bundletool). #>
    $bt = $Bundletool
    if (-not $bt) {
        $onPath = Find-FmsFileDoProgram bundletool -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($onPath) { $bt = $onPath.Source }
        else {
            foreach ($dir in (($env:PATH -split [System.IO.Path]::PathSeparator) | Where-Object { $_ -and (Test-FmsFileDoPath -LiteralPath $_ -PathType Container) })) {
                $jar = Get-FmsFileDoChildItem -LiteralPath $dir -File -Filter 'bundletool*.jar' -ErrorAction SilentlyContinue | Sort-Object Name -Descending | Select-Object -First 1
                if ($jar) { $bt = $jar.FullName; break }
            }
        }
    }
    if (-not $bt -or -not (Test-FmsFileDoPath -LiteralPath $bt -PathType Leaf)) {
        $problem = if ($bt) { "bundletool not found: $bt" } else { 'bundletool not found: pass -Bundletool <bundletool-all.jar> (none is on PATH)' }
        return [pscustomobject]@{ Problem = $problem; Command = @() }
    }
    if ($bt -notlike '*.jar') { return [pscustomobject]@{ Problem = ''; Command = @($bt) } }
    $java = Find-FmsFileDoProgram java -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    $javaPath = if ($java) { $java.Source } elseif ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME ($(if ($IsWindows) { 'bin/java.exe' } else { 'bin/java' })) } else { '' }
    if (-not $javaPath -or -not (Test-FmsFileDoPath -LiteralPath $javaPath -PathType Leaf)) {
        return [pscustomobject]@{ Problem = "java not found (on PATH or under JAVA_HOME) to run $bt"; Command = @() }
    }
    return [pscustomobject]@{ Problem = ''; Command = @($javaPath, '-jar', $bt) }
}

# --- Reading one bundle ---------------------------------------------------------------------------
function Get-BundleModules {
    <# Returns Problem and Modules: the top folders of the bundle that hold a manifest. #>
    param([string] $BundlePath)
    try { $entries = @(Get-FmsFileDoZipEntries -Archive $BundlePath) }
    catch { return [pscustomobject]@{ Problem = "not a readable bundle: $BundlePath ($($_.Exception.Message))"; Modules = @() } }
    $modules = @(foreach ($entry in $entries) {
            if ($entry.FullName -match '^([^/]+)/manifest/AndroidManifest\.xml$') { $Matches[1] }
        })
    $problem = if ($modules.Count -eq 0) { "no <module>/manifest/AndroidManifest.xml inside $BundlePath" } else { '' }
    return [pscustomobject]@{ Problem = $problem; Modules = @($modules | Sort-Object) }
}

function New-BaseModuleApk {
    <# Repacks the base module into a proto-format APK, the input `aapt2 convert` accepts. #>
    param([string] $BundlePath, [string] $Destination)
    $source = [System.IO.Compression.ZipFile]::OpenRead($BundlePath)
    try {
        $target = [System.IO.Compression.ZipFile]::Open($Destination, [System.IO.Compression.ZipArchiveMode]::Create)
        try {
            foreach ($entry in $source.Entries) {
                $name = if ($entry.FullName -ceq 'base/manifest/AndroidManifest.xml') { 'AndroidManifest.xml' }
                elseif ($entry.FullName -ceq 'base/resources.pb' -or $entry.FullName -cmatch '^base/(res|lib)/.') { $entry.FullName.Substring('base/'.Length) }
                else { '' }
                if (-not $name) { continue }
                $reader = $entry.Open()
                $writer = $target.CreateEntry($name, [System.IO.Compression.CompressionLevel]::NoCompression).Open()
                try { $reader.CopyTo($writer) }
                finally { $writer.Dispose(); $reader.Dispose() }
            }
        }
        finally { $target.Dispose() }
    }
    finally { $source.Dispose() }
}

function Get-BundleBadging {
    <# Dumps the badging of one bundle (base module, or its universal APK). Returns Text and Problem. #>
    param([string] $BundlePath, [string] $Label)
    $out = [pscustomobject]@{ Text = ''; Problem = '' }
    if (-not (Test-FmsFileDoPath -LiteralPath $BundlePath -PathType Leaf)) { $out.Problem = "$Label bundle not found: $BundlePath"; return $out }
    # .NET resolves a relative path against the process directory, not the PowerShell location.
    $BundlePath = (Resolve-Path -LiteralPath $BundlePath).ProviderPath
    $aapt = Resolve-Aapt2
    if ($aapt.Problem) { $out.Problem = $aapt.Problem; return $out }
    Add-Type -AssemblyName System.IO.Compression.FileSystem

    $baseOnly = $false
    $bundleModules = @()
    if (-not $Bundletool) {
        $read = Get-BundleModules -BundlePath $BundlePath
        if ($read.Problem) { $out.Problem = "$Label bundle: $($read.Problem)"; return $out }
        $bundleModules = $read.Modules
        $baseOnly = ($bundleModules.Count -eq 1 -and $bundleModules[0] -ceq 'base')
    }
    $bt = $null
    if (-not $baseOnly) {
        $bt = Resolve-Bundletool
        if ($bt.Problem) {
            $why = if ($bundleModules.Count -gt 0) { "$Label bundle holds modules $($bundleModules -join ', '), which needs bundletool; " } else { '' }
            $out.Problem = "$why$($bt.Problem)"
            return $out
        }
    }

    $dir = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath((Join-Path $WorkDir $Label))
    Remove-FmsFileDoItem -Path $dir -Permanent -IgnoreErrors
    New-FmsFileDoItem -ItemType Directory -Path $dir -Force | Out-Null
    $scratch = [System.Collections.Generic.List[string]]::new()

    if ($baseOnly) {
        $proto = Join-Path $dir 'base-proto.apk'
        $apk = Join-Path $dir 'base-binary.apk'
        $scratch.Add($proto); $scratch.Add($apk)
        try { New-BaseModuleApk -BundlePath $BundlePath -Destination $proto }
        catch { $out.Problem = "cannot repack the base module of the $Label bundle: $($_.Exception.Message)"; return $out }
        $log = & $aapt.Path 'convert' '--output-format' 'binary' '-o' $apk $proto 2>&1 | Out-String
        if ($LASTEXITCODE -ne 0 -or -not (Test-FmsFileDoPath -LiteralPath $apk -PathType Leaf)) {
            $out.Problem = "aapt2 convert failed for $Label bundle (exit $LASTEXITCODE): $($log.Trim())"
            return $out
        }
    }
    else {
        $apks = Join-Path $dir 'universal.apks'
        $apk = Join-Path $dir 'universal.apk'
        $scratch.Add($apks); $scratch.Add($apk)
        $exe = $bt.Command[0]
        $prefix = @($bt.Command | Select-Object -Skip 1)
        $btLog = & $exe @prefix 'build-apks' "--bundle=$BundlePath" "--output=$apks" '--mode=universal' 2>&1 | Out-String
        if ($LASTEXITCODE -ne 0 -or -not (Test-FmsFileDoPath -LiteralPath $apks -PathType Leaf)) {
            $out.Problem = "bundletool build-apks failed for $Label bundle (exit $LASTEXITCODE): $($btLog.Trim())"
            return $out
        }
        $apksEntries = @(Get-FmsFileDoZipEntries -Archive $apks)
        $hasUniversal = @($apksEntries | Where-Object { $_.FullName -eq 'universal.apk' }).Count -gt 0
        if (-not $hasUniversal) { $out.Problem = "no universal.apk inside $apks"; return $out }
        Expand-FmsFileDoZipEntry -Archive $apks -Entry 'universal.apk' -Destination $apk -Replace
    }

    $text = & $aapt.Path 'dump' 'badging' $apk 2>&1 | Out-String
    if ($LASTEXITCODE -ne 0) { $out.Problem = "aapt2 dump badging failed for $Label (exit $LASTEXITCODE): $($text.Trim())"; return $out }
    # The dump is the evidence the release keeps; the APKs it came from are rebuilt on demand.
    (Write-FmsFileDoText ((Join-Path $dir 'badging.txt')) ($text))
    foreach ($scratchFile in $scratch.ToArray()) { Remove-FmsFileDoItem -Path $scratchFile -Permanent -IgnoreErrors }
    $out.Text = $text
    return $out
}

function Get-BadgingInput {
    param([string] $DumpFile, [string] $BundlePath, [string] $Label)
    if ($DumpFile) {
        if (-not (Test-FmsFileDoPath -LiteralPath $DumpFile -PathType Leaf)) { return [pscustomobject]@{ Text = ''; Problem = "$Label badging file not found: $DumpFile"; Origin = $DumpFile } }
        return [pscustomobject]@{ Text = (Read-FmsFileDoText ($DumpFile)); Problem = ''; Origin = $DumpFile }
    }
    $dumped = Get-BundleBadging -BundlePath $BundlePath -Label $Label
    return [pscustomobject]@{ Text = $dumped.Text; Problem = $dumped.Problem; Origin = $BundlePath }
}

# --- The judged bundle ---------------------------------------------------------------------------
if (-not $BadgingFile -and -not $Bundle) {
    $buildOutput = @{
        phone     = 'app_v2/build/outputs/bundle/standardRelease'
        legacy    = 'app_v2/build/outputs/bundle/legacyRelease'
        wear      = 'wear/build/outputs/bundle/standardRelease'
        watchface = 'watchface/build/outputs/bundle/release'
    }
    $bundleRoot = Join-Path $projectRoot $buildOutput[$Artifact]
    if (Test-FmsFileDoPath -LiteralPath $bundleRoot -PathType Container) {
        $found = Get-FmsFileDoChildItem -LiteralPath $bundleRoot -File -Filter '*.aab' -ErrorAction SilentlyContinue | Sort-Object LastWriteTime -Descending | Select-Object -First 1
        if ($found) { $Bundle = $found.FullName }
    }
    if (-not $Bundle) {
        Write-Host "assert-required-features-vs-previous: COULD NOT VERIFY (no release bundle under $bundleRoot; pass -Bundle or -BadgingFile)" -ForegroundColor Red
        exit 2
    }
}
$newInput = Get-BadgingInput -DumpFile $BadgingFile -BundlePath $Bundle -Label 'new'
if ($newInput.Problem) {
    Write-Host "assert-required-features-vs-previous: COULD NOT VERIFY ($($newInput.Problem))" -ForegroundColor Red
    exit 2
}
$new = Read-Badging -Text $newInput.Text -Origin $newInput.Origin
if ($new.Problem) {
    Write-Host "assert-required-features-vs-previous: COULD NOT VERIFY ($($new.Problem))" -ForegroundColor Red
    exit 2
}
# The phone bundle judged as a watch one would pass against the watch baseline's wider required set,
# so a watch artifact has to prove what it is. The reverse mistake already fails on type.watch.
if ($Artifact -in 'wear', 'watchface') {
    $isWatch = $new.Required.Contains('android.hardware.type.watch')
    $isFace = $new.Package.EndsWith('.watchface', [StringComparison]::Ordinal)
    if (-not $isWatch -or ($isFace -ne ($Artifact -eq 'watchface'))) {
        $seen = "package $($new.Package), android.hardware.type.watch $(if ($isWatch) { 'required' } else { 'not required' })"
        Write-Host "assert-required-features-vs-previous: COULD NOT VERIFY (not the $Artifact bundle: $seen - $($newInput.Origin))" -ForegroundColor Red
        exit 2
    }
}

# The two phone bundles carry one package name, so the package check below cannot tell them apart: a
# standard bundle judged against the legacy baseline would report a raised minSdk that never happened,
# and the reverse would report nothing at all.
function Get-PhoneFamilyProblem {
    param($Badging, [string] $Origin)
    if ($Artifact -notin 'phone', 'legacy') { return '' }
    $eightDigits = $null -ne $Badging.VersionCode -and $Badging.VersionCode -ge 10000000 -and $Badging.VersionCode -le 99999999
    $isLegacy = $eightDigits -and $Badging.MinSdk -lt 26
    if ($isLegacy -eq ($Artifact -eq 'legacy')) { return '' }
    return "not the $Artifact bundle: versionCode $($Badging.VersionCode), minSdk $($Badging.MinSdk) - $Origin"
}
$familyProblem = Get-PhoneFamilyProblem -Badging $new -Origin $newInput.Origin
if ($familyProblem) {
    Write-Host "assert-required-features-vs-previous: COULD NOT VERIFY ($familyProblem)" -ForegroundColor Red
    exit 2
}

# --- Snapshot only ---------------------------------------------------------------------------
if ($SnapshotTo) {
    $snapshotPath = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($SnapshotTo)
    try {
        New-FmsFileDoItem -ItemType Directory -Path (Split-Path -Parent $snapshotPath) -Force | Out-Null
        (Write-FmsFileDoText ($snapshotPath) ($newInput.Text))
    }
    catch {
        Write-Host "assert-required-features-vs-previous: COULD NOT VERIFY (snapshot not written: $snapshotPath ($($_.Exception.Message)))" -ForegroundColor Red
        exit 2
    }
    Write-Host "assert-required-features-vs-previous: SNAPSHOT (versionCode $($new.VersionCode), $($new.Required.Count) required feature(s) -> $snapshotPath)" -ForegroundColor Green
    exit 0
}

# --- The previous release --------------------------------------------------------------------
if (-not $PreviousBadgingFile -and -not $Previous) {
    $archive = Resolve-ArchiveRoot
    if ($archive.Problem) {
        Write-Host "assert-required-features-vs-previous: COULD NOT VERIFY ($($archive.Problem))" -ForegroundColor Red
        exit 2
    }
    # A folder at or above the judged versionCode is this build (retained before the Play commit) or
    # a later one, never the previous release - the same rule assert-fgs-types-vs-previous.ps1 keeps.
    $judgedCode = if ($null -ne $new.VersionCode) { $new.VersionCode } else { [long]::MaxValue }
    $below = @(Get-FmsFileDoChildItem -LiteralPath $archive.Path -Directory -ErrorAction SilentlyContinue |
            Where-Object { $_.Name -match '^\d+$' -and [long]$_.Name -lt $judgedCode } |
            Sort-Object { [long]$_.Name } -Descending)
    $has = { param($folder, $file) Test-FmsFileDoPath -LiteralPath (Join-Path $folder.FullName $file) -PathType Leaf }
    # fgs-types.json marks a phone production release that may lack the snapshot; no such second
    # mark exists for the other artifacts.
    $newest = $below | Where-Object { (& $has $_ $confirmedName) -or ($Artifact -eq 'phone' -and (& $has $_ 'fgs-types.json')) } | Select-Object -First 1
    $baselineCode = if ($newest) { [long]$newest.Name } else { 0 }
    $unconfirmed = @($below | Where-Object {
            [long]$_.Name -gt $baselineCode -and (& $has $_ $pendingName) -and -not (& $has $_ $confirmedName)
        } | ForEach-Object { $_.Name })
    if ($unconfirmed.Count -gt 0) {
        Write-Host "required-features: info unconfirmed snapshot(s) of versionCode $($unconfirmed -join ', ') ignored - if Play production carries one, run confirm-fgs-snapshot.ps1 -VersionCode <code> -Artifact $Artifact and re-run" -ForegroundColor Yellow
    }
    if (-not $newest) {
        Write-Host "assert-required-features-vs-previous: COULD NOT VERIFY (no production-confirmed release folder below versionCode $judgedCode under $($archive.Path) for the $Artifact artifact; seed $confirmedName with -SnapshotTo from the shipped bundle, or pass -Previous or -PreviousBadgingFile)" -ForegroundColor Red
        exit 2
    }
    if (-not (& $has $newest $confirmedName)) {
        Write-Host "assert-required-features-vs-previous: COULD NOT VERIFY (previous release folder $($newest.FullName) holds no $confirmedName; write it from that release's bundle with -Bundle <aab> -SnapshotTo <folder>\$confirmedName, or pass -Previous or -PreviousBadgingFile)" -ForegroundColor Red
        exit 2
    }
    $PreviousBadgingFile = Join-Path $newest.FullName $confirmedName
}
$prevInput = Get-BadgingInput -DumpFile $PreviousBadgingFile -BundlePath $Previous -Label 'previous'
if ($prevInput.Problem) {
    Write-Host "assert-required-features-vs-previous: COULD NOT VERIFY ($($prevInput.Problem))" -ForegroundColor Red
    exit 2
}
$prev = Read-Badging -Text $prevInput.Text -Origin $prevInput.Origin
if ($prev.Problem) {
    Write-Host "assert-required-features-vs-previous: COULD NOT VERIFY ($($prev.Problem))" -ForegroundColor Red
    exit 2
}
if ($prev.Package -cne $new.Package) {
    Write-Host "assert-required-features-vs-previous: COULD NOT VERIFY (the previous release is another package: $($prev.Package), judged $($new.Package) - $($prevInput.Origin))" -ForegroundColor Red
    exit 2
}
$familyProblem = Get-PhoneFamilyProblem -Badging $prev -Origin $prevInput.Origin
if ($familyProblem) {
    Write-Host "assert-required-features-vs-previous: COULD NOT VERIFY (the previous release is of another family - $familyProblem)" -ForegroundColor Red
    exit 2
}

# --- Verdict ------------------------------------------------------------------------------------
$added = @($new.Required | Where-Object { -not $prev.Required.Contains($_) })
$dropped = @($prev.Required | Where-Object { -not $new.Required.Contains($_) })
$codeText = { param($b) if ($null -ne $b.VersionCode) { "versionCode $($b.VersionCode)" } else { 'versionCode unknown' } }
$listText = { param($set) if ($set.Count -gt 0) { @($set) -join ', ' } else { '(none)' } }

Write-Host "required-features: artifact $Artifact"
Write-Host "required-features: new      $($new.Package) $(& $codeText $new) ($($newInput.Origin))"
Write-Host "required-features: previous $($prev.Package) $(& $codeText $prev) ($($prevInput.Origin))"
Write-Host "required-features: new required set: $(& $listText $new.Required)"
Write-Host "required-features: previous required set: $(& $listText $prev.Required)"
Write-Host "required-features: minSdk new $($new.MinSdk), previous $($prev.MinSdk)"
Write-Host "required-features: new ABIs: $(& $listText $new.Abis)"
Write-Host "required-features: previous ABIs: $(& $listText $prev.Abis)"
foreach ($f in $dropped) {
    Write-Host "required-features: info '$f' is no longer required - reach widens"
}
if ($new.MinSdk -lt $prev.MinSdk) {
    Write-Host "required-features: info minSdk lowered from $($prev.MinSdk) to $($new.MinSdk) - reach widens"
}
# A bundle without native code installs on every ABI, so only a non-empty new set can drop one.
$droppedAbis = @(if ($new.Abis.Count -gt 0) { $prev.Abis | Where-Object { -not $new.Abis.Contains($_) } })
if ($prev.Abis.Count -gt 0) {
    if ($new.Abis.Count -eq 0) { Write-Host 'required-features: info the bundle ships no native code - it installs on every ABI, reach widens' }
    foreach ($abi in @($new.Abis | Where-Object { -not $prev.Abis.Contains($_) })) {
        Write-Host "required-features: info ABI '$abi' is new - reach widens"
    }
}
$abisUnjudged = ($prev.Abis.Count -eq 0 -and $new.Abis.Count -gt 0)
$reasons = [System.Collections.Generic.List[string]]::new()
foreach ($f in $added) {
    $trigger = if ($new.Implied.ContainsKey($f)) { "implied: $($new.Implied[$f])" } else { 'declared in the manifest (no uses-implied-feature line)' }
    Write-Host "  uses-feature '$f' is newly required ($trigger) - it removes every device without it; declare it android:required=`"false`" or remove the trigger before the upload" -ForegroundColor Red
}
if ($added.Count -gt 0) { $reasons.Add("$($added.Count) newly required feature(s): $($added -join ', ')") }
if ($new.MinSdk -gt $prev.MinSdk) {
    Write-Host "  minSdk raised from $($prev.MinSdk) to $($new.MinSdk) - it removes every device below API $($new.MinSdk); restore minSdk before the upload" -ForegroundColor Red
    $reasons.Add("minSdk raised $($prev.MinSdk) -> $($new.MinSdk)")
}
foreach ($abi in $droppedAbis) {
    Write-Host "  ABI '$abi' shipped by the previous release is missing - it removes every device of that ABI; restore its native libraries before the upload" -ForegroundColor Red
}
if ($droppedAbis.Count -gt 0) { $reasons.Add("$($droppedAbis.Count) dropped ABI(s): $($droppedAbis -join ', ')") }
if ($reasons.Count -gt 0) {
    Write-Host "assert-required-features-vs-previous: FAIL ($($reasons -join '; '))" -ForegroundColor Red
    exit 1
}
if ($abisUnjudged) {
    Write-Host "assert-required-features-vs-previous: COULD NOT VERIFY (the previous dump names no native code while this bundle ships $(@($new.Abis) -join ', '): either it was dumped without lib/ before S4957, or that release had no native code and this one narrows reach - re-seed it with -Bundle <shipped aab> -SnapshotTo $($prevInput.Origin) and re-run)" -ForegroundColor Red
    exit 2
}
# --- The pending snapshot, only of a bundle that passed -------------------------------------------
if ($RecordPending) {
    $archive = Resolve-ArchiveRoot
    $recordProblem = $archive.Problem
    if (-not $recordProblem -and $null -eq $new.VersionCode) { $recordProblem = 'the judged badging names no versionCode' }
    if (-not $recordProblem) {
        $releaseDir = Join-Path $archive.Path "$($new.VersionCode)"
        $confirmedPath = Join-Path $releaseDir $confirmedName
        if (Test-FmsFileDoPath -LiteralPath $confirmedPath -PathType Leaf) {
            Write-Host "required-features: $confirmedName already confirmed for versionCode $($new.VersionCode), nothing recorded"
        }
        else {
            $pendingPath = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath((Join-Path $releaseDir $pendingName))
            try {
                New-FmsFileDoItem -ItemType Directory -Path $releaseDir -Force | Out-Null
                (Write-FmsFileDoText ($pendingPath) ($newInput.Text))
                Write-Host "required-features: pending snapshot -> $pendingPath"
            }
            catch { $recordProblem = "$pendingPath ($($_.Exception.Message))" }
        }
    }
    if ($recordProblem) {
        Write-Host "assert-required-features-vs-previous: COULD NOT VERIFY (pending snapshot not recorded: $recordProblem)" -ForegroundColor Red
        exit 2
    }
}
Write-Host "assert-required-features-vs-previous: PASS ($($new.Required.Count) required feature(s), none new; $($dropped.Count) no longer required; minSdk $($new.MinSdk); $($new.Abis.Count) ABI(s), none dropped)" -ForegroundColor Green
exit 0
