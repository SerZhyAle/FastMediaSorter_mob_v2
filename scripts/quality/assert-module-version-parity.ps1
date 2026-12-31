#requires -Version 7.0
<#
.SYNOPSIS
    The `wear` module's checked-in version must follow the same system as `app_v2`: one identical
    versionName, and a versionCode derived from the app's by the documented rule.

.DESCRIPTION
    Both modules publish under the same applicationId (`com.sza.fastmediasorter`, S1681 - Play
    Services routes the Data Layer by package + signing certificate, so the ids may never diverge).
    That makes the version fields a cross-module contract with two halves, and each half fails in a
    different, silent way:

      - versionName MUST be identical. It is the string the user reads, the string a support log
        carries and the string the release notes are written against. A watch reporting a different
        version than the phone it is paired with is indistinguishable from a stale install.

      - versionCode MUST NOT be identical. Play refuses a release whose artifacts repeat a
        versionCode under one applicationId, and the refusal arrives at submission time - after the
        build, after the signing, after the release notes. The project's rule, implemented once in
        Get-BuildVersionStamp (scripts/utils/build-version-stamp.ps1), derives both from the build
        instant: app_v2 is yyMMddHH * 10 + floor(minute / 10) and wear is
        yyMMddHH * 10 + 6 + floor(minute / 15), so the phone owns last digits 0..5 and the watch
        owns 6..9 (S2721).

    Because the shared versionName encodes the full minute, this gate does not approximate the rule
    - it decodes the name back into its instant and re-derives BOTH codes from the one function the
    builds use. A structural fallback (same yyMMddHH prefix, disjoint last-digit ranges) covers a
    versionName that does not decode, because passing an undecodable name silently would make the
    gate answer "clean" about a pair it never checked.

    Both halves held only as long as whoever edited one build file remembered the other one existed.
    They did not: the tree carried `wear` = 260815161, byte-identical to app_v2's 9-digit code, so
    the first Wear submission would have been rejected and no local build could tell.

    The watch face (`watchface/`, its own applicationId `com.sza.fastmediasorter.watchface`) holds no
    checked-in pair: it takes the watch app's stamped code and the shared name from the in-build stamp,
    the PACKAGE-VERSIONING row of the face (watch app map, band 6..9 in its own namespace). The gate
    checks that wiring and the non-releasable `1` / `1.0.0` sentinel behind it, because a face that
    quietly fell back to the sentinel, or took the phone code, would ship a code no row registers.

    The older-device phone build (flavor `legacy` of app_v2, PACKAGE-VERSIONING section 14) is the
    fourth family: the phone code without its last digit, on the same applicationId. Google Play serves
    the highest versionCode a device can run, so a code that is not strictly below the phone's hands the
    reduced build to Android 8+. The gate checks the wiring of that map, that the flavor adds no
    applicationIdSuffix (which would move the bundle off the listing), and that no flavor sets a
    versionCode through a map this file does not know.

.PARAMETER AppGradle
    Path of the app_v2 build file to check. Defaults to `app_v2/build.gradle.kts`; a test points it at a
    modified copy.

.PARAMETER WatchFaceGradle
    Path of the watch face build file to check. Defaults to `watchface/build.gradle.kts`; a test
    points it at a modified copy.

.NOTES
    Run from anywhere; paths are resolved relative to the repo root.

    This gate reads the checked-in defaults only. A `-Pfms.versionCode` / `-Pfms.versionName`
    override is a per-invocation release concern and belongs to the release script, not here.

    Exit codes:
      0 - clean, both modules state one version under the documented derivation
      1 - versionName differs, the versionCode derivation is broken, or the watch face or the
          older-device build left the stamp
      2 - cannot verify: a build file is missing or states no version constants
#>
[CmdletBinding()]
param(
    [string]$AppGradle = '',
    [string]$WatchFaceGradle = '',
    [switch]$Gate,
    [switch]$Quiet
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$root = (Resolve-Path "$PSScriptRoot/../..").Path

# The one home of the derivation. Re-implementing it here would recreate exactly the two-formulas
# problem this gate exists to catch.
. (Join-Path $root 'scripts/utils/build-version-stamp.ps1')

# app_v2 is the source of the version; wear is derived from it, never the other way round.
$appGradlePath = if ($AppGradle) { $AppGradle } else { Join-Path $root 'app_v2/build.gradle.kts' }
$wearGradle = Join-Path $root 'wear/build.gradle.kts'

function Get-ModuleVersion {
    param([string]$Path, [string]$Module)

    if (-not (Test-FmsFileDoPath -LiteralPath $Path)) {
        Write-Error "assert-module-version-parity: build file not found - '$Path'." -ErrorAction Continue
        Write-Host "assert-module-version-parity: COULD NOT VERIFY (build file not found - '$Path')"
        exit 2
    }

    $text = Get-FmsFileDoContent -LiteralPath $Path -Raw

    # Anchored on the declaration, not on a bare `versionCode`: both files also assign
    # `versionCode = overrideAppVersionCode ?: defaultAppVersionCode` inside defaultConfig, and a
    # loose match would read that line and find no number at all.
    $codeMatch = [regex]::Match($text, '(?m)^\s*val\s+defaultAppVersionCode\s*=\s*(?<value>\d+)\s*$')
    $nameMatch = [regex]::Match($text, '(?m)^\s*val\s+defaultAppVersionName\s*=\s*"(?<value>[^"]+)"\s*$')

    if (-not $codeMatch.Success -or -not $nameMatch.Success) {
        Write-Error "assert-module-version-parity: '$Module' states no defaultAppVersionCode/defaultAppVersionName pair in '$Path'." -ErrorAction Continue
        Write-Host "assert-module-version-parity: COULD NOT VERIFY ('$Module' states no version pair in '$Path')"
        exit 2
    }

    return [pscustomobject]@{
        Module = $Module
        Code   = [long]$codeMatch.Groups['value'].Value
        Name   = $nameMatch.Groups['value'].Value
    }
}

$app  = Get-ModuleVersion -Path $appGradlePath -Module 'app_v2'
$wear = Get-ModuleVersion -Path $wearGradle -Module 'wear'

$violations = [System.Collections.Generic.List[string]]::new()

if ($app.Name -ne $wear.Name) {
    $violations.Add("versionName differs: app_v2 '$($app.Name)' vs wear '$($wear.Name)'. The two modules ship one product under one applicationId - the user-visible version string must match exactly.")
}

if ($wear.Code -eq $app.Code) {
    $violations.Add("versionCode is identical in both modules ($($app.Code)). Play refuses a release that repeats a versionCode under one applicationId - the submission fails, the build does not.")
} else {
    # The name is shared, so decoding either one answers for both. app_v2 is read because it is the
    # module the version is authored against; a name mismatch is already reported above.
    $instant = ConvertFrom-BuildVersionName $app.Name
    if ($instant) {
        $expected = Get-BuildVersionStamp -Now $instant
        if ($app.Code -ne $expected.AppVersionCode) {
            $violations.Add("app_v2 versionCode $($app.Code) does not match its own versionName '$($app.Name)' - expected $($expected.AppVersionCode). The code and the name encode one instant (S1873); a pair that disagrees means one of the two was hand-edited alone.")
        }
        if ($wear.Code -ne $expected.WearVersionCode) {
            $violations.Add("wear versionCode $($wear.Code) does not match the shared versionName '$($app.Name)' - expected $($expected.WearVersionCode) (yyMMddHH * 10 + 6 + floor(minute / 15), S2721). A stale wear versionCode prevents installing debug wear builds (INSTALL_FAILED_VERSION_DOWNGRADE) on any device or emulator running a newer build.")
        }
    } else {
        # Not "clean" - a weaker check, reported as such. The structural invariant is what makes the
        # two codes shippable together even when the instant behind them is unreadable.
        Write-Host "assert-module-version-parity: versionName '$($app.Name)' does not decode to an instant - falling back to the structural invariant."
        if ([long][math]::Floor($app.Code / 10) -ne [long][math]::Floor($wear.Code / 10)) {
            $violations.Add("versionCode prefixes differ: app_v2 $($app.Code) and wear $($wear.Code) do not share one yyMMddHH hour. Both modules ship from one build instant.")
        }
        if (($app.Code % 10) -gt 5) {
            $violations.Add("app_v2 versionCode $($app.Code) ends in $($app.Code % 10); the phone owns last digits 0..5 and the watch owns 6..9 (S2721).")
        }
        if (($wear.Code % 10) -lt 6) {
            $violations.Add("wear versionCode $($wear.Code) ends in $($wear.Code % 10); the watch owns last digits 6..9 and the phone owns 0..5 (S2721).")
        }
    }
}

$faceGradle = if ($WatchFaceGradle) { $WatchFaceGradle } else { Join-Path $root 'watchface/build.gradle.kts' }
if (-not (Test-FmsFileDoPath -LiteralPath $faceGradle)) {
    Write-Error "assert-module-version-parity: build file not found - '$faceGradle'." -ErrorAction Continue
    Write-Host "assert-module-version-parity: COULD NOT VERIFY (build file not found - '$faceGradle')"
    exit 2
}
$faceText = Get-FmsFileDoContent -LiteralPath $faceGradle -Raw
$faceChecks = [ordered]@{
    'applies android-conventions plugin'  = '(?m)^\s*alias\(libs\.plugins\.sza\.android\.conventions\)\s*$'
    'registers FIFTEEN_MIN family'        = '(?m)^\s*val\s+watchfaceVersionFamily\s*=\s*PackageFamilyRule\(name\s*=\s*"watchface",\s*rule\s*=\s*CodeRule\.FIFTEEN_MIN\)\s*$'
    'versionCode sentinel 1'              = '(?m)^\s*val\s+faceVersionCode\s*=\s*if\s*\(resolvedFaceVersion\.source\s*==\s*VersionSource\.SENTINEL\)\s*1\s*else\s*resolvedFaceVersion\.code\s*$'
    'versionName sentinel "1.0.0"'        = '(?m)^\s*val\s+faceVersionName\s*=\s*if\s*\(resolvedFaceVersion\.source\s*==\s*VersionSource\.SENTINEL\)\s*"1\.0\.0"\s*else\s*resolvedFaceVersion\.name\s*$'
    'assigns faceVersionCode'             = '(?m)^\s*versionCode\s*=\s*faceVersionCode\s*$'
    'assigns faceVersionName'             = '(?m)^\s*versionName\s*=\s*faceVersionName\s*$'
}
foreach ($check in $faceChecks.GetEnumerator()) {
    if (-not [regex]::IsMatch($faceText, $check.Value)) {
        $violations.Add("watchface: no longer $($check.Key) in '$faceGradle'. PACKAGE-VERSIONING registers the face on the watch app map (6 + floor(minute / 15), band 6..9, own namespace) with a non-releasable 1 / 1.0.0 sentinel; change the contract row first if the face is to take another code.")
    }
}

$wearText = Get-FmsFileDoContent -LiteralPath $wearGradle -Raw
$wearChecks = [ordered]@{
    'applies android-conventions plugin' = '(?m)^\s*alias\(libs\.plugins\.sza\.android\.conventions\)\s*$'
    'registers FIFTEEN_MIN family'       = '(?m)^\s*val\s+wearVersionFamily\s*=\s*PackageFamilyRule\(name\s*=\s*"wear",\s*rule\s*=\s*CodeRule\.FIFTEEN_MIN\)\s*$'
}
foreach ($check in $wearChecks.GetEnumerator()) {
    if (-not [regex]::IsMatch($wearText, $check.Value)) {
        $violations.Add("wear: no longer $($check.Key) in '$wearGradle'. PACKAGE-VERSIONING registers the watch app on FIFTEEN_MIN via com.sza.build:android-conventions.")
    }
}

# The older-device family. Every expected line is a literal of the app build file, so a rewrite that keeps
# the meaning but not the shape fails here and is re-read by a person - the gate cannot evaluate Kotlin.
$appText = Get-FmsFileDoContent -LiteralPath $appGradlePath -Raw
$legacyBlock = [regex]::Match($appText, '(?ms)^        create\("legacy"\) \{.*?^        \}').Value
$legacyChecks = [ordered]@{
    'app_v2 applies android-conventions plugin'                    = [regex]::IsMatch($appText, '(?m)^\s*alias\(libs\.plugins\.sza\.android\.conventions\)\s*$')
    'app_v2 registers TEN_MIN family'                              = [regex]::IsMatch($appText, '(?m)^\s*val\s+appVersionFamily\s*=\s*PackageFamilyRule\(name\s*=\s*"app_v2",\s*rule\s*=\s*CodeRule\.TEN_MIN\)\s*$')
    'app_v2 registers OLDER_DEVICE family'                         = [regex]::IsMatch($appText, '(?m)^\s*val\s+legacyVersionFamily\s*=\s*PackageFamilyRule\(name\s*=\s*"legacy",\s*rule\s*=\s*CodeRule\.OLDER_DEVICE\)\s*$')
    'app_v2 registers OFFSET_TEN_MIN xr family'                    = [regex]::IsMatch($appText, '(?m)^\s*val\s+xrVersionFamily\s*=\s*PackageFamilyRule\(name\s*=\s*"xr",\s*rule\s*=\s*CodeRule\.OFFSET_TEN_MIN,\s*codeOffset\s*=\s*xrVersionCodeOffset\)\s*$')
    'app_v2 derives legacyVersionCode from resolved instant'       = [regex]::IsMatch($appText, '(?m)^\s*val\s+legacyVersionCode\s*=\s*VersionStamp\.versionCode\(legacyVersionFamily,\s*resolvedAppInstant\)\s*$')
    'app_v2 derives xrVersionCode from resolved instant'           = [regex]::IsMatch($appText, '(?m)^\s*val\s+xrVersionCode\s*=\s*VersionStamp\.versionCode\(xrVersionFamily,\s*resolvedAppInstant\)\s*$')
    'the legacy flavor stamps versionCode = legacyVersionCode'     = [regex]::IsMatch($legacyBlock, '(?m)^\s*versionCode\s*=\s*legacyVersionCode\s*$')
    'the legacy flavor adds no applicationIdSuffix'                = $legacyBlock -and -not [regex]::IsMatch($legacyBlock, '(?m)^\s*applicationIdSuffix\s*=')
    'legacy debug and staging builds keep their own id'            = [regex]::IsMatch($appText, 'variant\.applicationId\.set\("com\.sza\.fastmediasorter\.legacy\.\$buildType"\)')
}
foreach ($check in $legacyChecks.GetEnumerator()) {
    if (-not $check.Value) {
        $violations.Add("older-device build: no longer true that $($check.Key). PACKAGE-VERSIONING section 14 registers it as the phone code without its last digit on the phone's own applicationId; any other shape is served to the wrong devices or refused by Play.")
    }
}

$registeredCodeMaps = @(
    'baseAppVersionCode'
    'xrVersionCode'
    'legacyVersionCode'
)
foreach ($assignment in [regex]::Matches($appText, '(?m)^\s+versionCode\s*=\s*(?<map>[^\r\n/]+?)\s*(?://.*)?$')) {
    $map = $assignment.Groups['map'].Value
    if ($map -notin $registeredCodeMaps) {
        $violations.Add("app_v2 sets versionCode through '$map', a map no PACKAGE-VERSIONING row registers. Register the family in the contract first, then add it here.")
    }
}
if (-not [regex]::IsMatch($appText, '(?m)^val\s+xrVersionCodeOffset\s*=\s*1_000_000_000\s*$')) {
    $violations.Add('app_v2 xrVersionCodeOffset is not the registered 1_000_000_000 (PACKAGE-VERSIONING section 9).')
}

# 26082501 is the highest 8-digit code the package ever served (watch builds before the 9-digit partition).
$lastOldWatchCode = 26082501
$legacyCode = [long][math]::Floor($app.Code / 10)
if ($legacyCode -le $lastOldWatchCode) {
    $violations.Add("older-device versionCode $legacyCode is not above $lastOldWatchCode, the last 8-digit code this package served; Play refuses a code it has already seen.")
}
if ($legacyCode -lt 10000000 -or $legacyCode -gt 99999999) {
    $violations.Add("older-device versionCode $legacyCode is not eight digits, so it no longer ranks below every 9-digit phone and watch code.")
}

if ($violations.Count -gt 0) {
    Write-Error "assert-module-version-parity: $($violations.Count) violation(s) - app_v2, wear, the watch face and the older-device build state versions that cannot all ship." -ErrorAction Continue
    foreach ($violation in $violations) {
        Write-Host "  $violation"
    }
    # S1873 ADR-4: no script writes these constants any longer, so this is a hand edit by
    # construction. The hint used to name build-release-spectrum.ps1 -SkipBuild, which after that
    # ticket resolves a version and writes nothing - it would have sent the reader to a no-op.
    Write-Host '  Fix: edit both build files by hand - keep versionName byte-identical, then take both codes from `. scripts/utils/build-version-stamp.ps1; Get-BuildVersionStamp -Now <the instant that versionName encodes>`. No build writes these constants (S1873).'
    Write-Host 'assert-module-version-parity: FAIL (the modules disagree on the version)'
    exit 1
}

Write-Host "assert-module-version-parity: PASS (app_v2 $($app.Name) ($($app.Code)) / wear $($wear.Name) ($($wear.Code)) / watchface on the wear stamp / legacy $legacyCode)"
exit 0
