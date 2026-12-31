#!/usr/bin/env pwsh
<#
.SYNOPSIS
    Publish the full FastMediaSorter release spectrum to GitHub Releases so
    that GitHub Store (OpenHub-Store/GitHub-Store) and IzzyOnDroid can index it.

.DESCRIPTION
    Spec: S0214 - github-store-publication; extended to the full spectrum by S0394.

    Operator flow (invoke from the release worktree, FastMediaSorter_release,
    checked out to main):
      1. .\scripts\release\build-release-spectrum.ps1   # build all release flavors + wear at one version
      2. .\scripts\release\publish-github-release.ps1   # publish all assets under one tag

    The script:
      - Reads versionName from the built artifacts' AGP output-metadata.json (S1873)
      - Resolves each spectrum release APK (standard, vr, lite, photos,
        noLegal, wear) through scripts/utils/find-build-artifact.ps1, which refuses
        to guess rather than picking the newest file (S1972)
      - Stages each in a temp dir as FastMediaSorter-<flavor>-<version>.apk
        (versioned names - IzzyOnDroid globs the pattern)
      - Verifies signing fingerprint matches the single pinned value (shared key)
      - Verifies every staged APK against Google Play developer registration
        via the canon tools/check-android-registration.ps1 checker (GOOGLE-PLAY
        rule 33, section 4 rung 2) and retains evidence in the staging directory
      - Extracts release notes for the version from docs/WHATS_NEW.md
      - Creates a GitHub Release tag v{version} from main with the notes
      - Uploads every staged APK as a release asset and verifies all are present

    Author hooks: -DryRun for safe parsing / discovery, -Force to allow
    republishing the same version (skips "tag already exists" guard).

.PARAMETER DryRun
    Resolve everything, verify guards, print the publish plan, but skip
    every credential / git / API mutation.

.PARAMETER Force
    Allow publishing when a release with the same tag already exists.
    Default: false.

.PARAMETER Owner
    GitHub repo owner. Default: SerZhyAle.

.PARAMETER Repo
    GitHub repo name. Default: FastMediaSorter_mob_v2.

.PARAMETER Flavors
    Subset of the spectrum to publish. Accepts any of:
      standard, lite, photos, vr, wear, noLegal
    (legacy ships only through Google Play and is refused by name)
    plus the alias 'all' (== 'full' == 'spectrum'). Case-insensitive,
    order-independent, de-duplicated. Omitted / empty => the full spectrum
    (backward-compatible default). Must match the flavors actually built by
    build-release-spectrum.ps1; missing APKs abort the publish. The
    /skill-release flow passes 'standard' by default.

.EXAMPLE
    pwsh -File scripts/release/publish-github-release.ps1 -DryRun

.EXAMPLE
    pwsh -File scripts/release/publish-github-release.ps1 -Flavors standard
#>

[CmdletBinding()]
param(
    [switch]   $DryRun,
    [switch]   $Force,
    [string]   $Owner = "SerZhyAle",
    [string]   $Repo  = "FastMediaSorter_mob_v2",
    [string[]] $Flavors
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; Set-Alias -Name Find-FmsFileDoProgram -Value Get-Command }

$ErrorActionPreference = "Stop"
. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')
. (Join-Path $PSScriptRoot '..\utils\project-paths.ps1')

# Ensure the GitHub CLI is resolvable even when PATH (e.g. under -NoProfile)
# omits the standard install directory. Without this, gh detection below
# falls through to the unwired REST branch and publication aborts.
if (-not (Find-FmsFileDoProgram gh -ErrorAction SilentlyContinue)) {
    foreach ($ghDir in @(
        (Join-Path ${env:ProgramFiles} "GitHub CLI"),
        (Join-Path ${env:ProgramW6432} "GitHub CLI"),
        (Join-Path ${env:LOCALAPPDATA} "Microsoft\WinGet\Links")
    )) {
        if ($ghDir -and (Test-FmsFileDoPath -LiteralPath (Join-Path $ghDir "gh.exe"))) {
            $env:PATH = "$ghDir;$env:PATH"
            break
        }
    }
}

$repoRoot      = Resolve-Path (Join-Path $PSScriptRoot "..\..")
$whatsNewPath  = Join-Path $repoRoot "docs/WHATS_NEW.md"

# Full release spectrum (S0394): flavor -> release APK output dir (relative to repoRoot).
# All app_v2 flavors share the one release key; wear lives in its own module tree and
# is signed with the same key (S0394 Phase 01). The website now lists noLegal alongside
# other editions, with a link to its dedicated capabilities and installation page.
$spectrum = [ordered]@{
    standard = "app_v2/build/outputs/apk/standard/release"
    vr       = "app_v2/build/outputs/apk/vr/release"
    lite     = "app_v2/build/outputs/apk/lite/release"
    photos   = "app_v2/build/outputs/apk/photos/release"
    noLegal  = "app_v2/build/outputs/apk/noLegal/release"
    # S2090: the watch has its own flavor dimension now. The published asset is the store variant, the
    # same one the Play track gets - the sideload watch variant is built on request and is not part of
    # the spectrum a release publishes (ADR-6).
    wear     = "wear/build/outputs/apk/standard/release"
}

# ----------------------------------------------------------------------
# Narrow the spectrum to the requested flavors (default: publish all).
# Must mirror the set built by build-release-spectrum.ps1 - a requested
# flavor without a built APK aborts in the staging loop below.
# ----------------------------------------------------------------------
if ($Flavors -and $Flavors.Count -gt 0) {
    $picked = @()
    foreach ($f in $Flavors) {
        $t = "$f".Trim()
        if ($t -eq '') { continue }
        if ($t -in @('all', 'full', 'spectrum')) { $picked = @($spectrum.Keys); break }
        $key = @($spectrum.Keys) | Where-Object { $_ -ieq $t }
        if (-not $key) {
            if ($t -ieq 'legacy') {
                throw "legacy has no APK to publish: it ships as the second phone bundle of the Google Play listing, built by 'a.ps1 r' beside standard."
            }
            throw "Unknown flavor '$t'. Valid: $(@($spectrum.Keys) -join ', '), or 'all'."
        }
        $picked += $key
    }
    $filtered = [ordered]@{}
    foreach ($k in $spectrum.Keys) {
        if ($k -in $picked) { $filtered[$k] = $spectrum[$k] }
    }
    if ($filtered.Count -eq 0) { throw "No valid flavors selected." }
    $spectrum = $filtered
}
Write-Host "Publishing flavors: $(@($spectrum.Keys) -join ', ')" -ForegroundColor Green

# ----------------------------------------------------------------------
# Branch guard (publishing is allowed only from main)
# ----------------------------------------------------------------------
Push-Location $repoRoot
try {
    $currentBranch = (& git branch --show-current).Trim()
} finally {
    Pop-Location
}
Write-Host "Current branch: $currentBranch" -ForegroundColor DarkGray
if (-not $DryRun -and $currentBranch -ne "main") {
    throw "Refusing to publish from '$currentBranch'. Release publication is allowed only from 'main' (see CLAUDE.md Git Branching Model)."
}
if ($DryRun -and $currentBranch -ne "main") {
    Write-Host "Branch is not 'main' - would abort outside of -DryRun." -ForegroundColor Yellow
}

# ----------------------------------------------------------------------
# The published version is the one the artifacts actually carry.
#
# S1873: this used to be parsed out of app_v2/build.gradle.kts, on the assumption that the release
# build had just written it there. ADR-4 removed that writer - the version now travels to gradle as
# a property and the checked-in constants are a deliberate non-releasable sentinel - so reading the
# build file here would tag the release with a version no asset carries.
# ----------------------------------------------------------------------
. "$PSScriptRoot/../utils/build-version-stamp.ps1"

$firstFlavor = @($spectrum.Keys)[0]
$firstDir = Join-Path $repoRoot $spectrum[$firstFlavor]
$reference = Get-ArtifactVersion -Dir $firstDir
if (-not $reference) {
    throw "Cannot read the built version: no readable output-metadata.json under $firstDir. Build the spectrum first (scripts/release/build-release-spectrum.ps1)."
}
$version = $reference.VersionName
Write-Host "Version: $version (from $($reference.MetadataPath))" -ForegroundColor Green

# ----------------------------------------------------------------------
# APK discovery - delegated to the shared resolver (S1972). The two throws
# below stay here rather than moving into it, because the resolver answers
# "nothing was built" with $null for callers that have their own guard, and
# this one's guard is a message naming the builder to run.
# ----------------------------------------------------------------------
. "$PSScriptRoot/../utils/find-build-artifact.ps1"

# ----------------------------------------------------------------------
# Discover every spectrum APK, apply the staleness guard, and stage each
# with a deterministic versioned name:
#   FastMediaSorter-<flavor>-<version>.apk
# Versioned names are required - IzzyOnDroid (S0215) globs the pattern.
# ----------------------------------------------------------------------
$stagingDir = Join-Path $repoRoot "temp/release/$version"
if (Test-FmsFileDoPath -LiteralPath $stagingDir) {
    Remove-FmsFileDoItem -Path $stagingDir -Permanent
}
$null = New-FmsFileDoItem -ItemType Directory -Path $stagingDir -Force

$stagedAssets = @()
foreach ($flavor in $spectrum.Keys) {
    $dir = Join-Path $repoRoot $spectrum[$flavor]
    if (-not (Test-FmsFileDoPath -LiteralPath $dir)) {
        throw "$flavor APK directory missing: $dir. Run the appropriate builder first (a.ps1 r / a.ps1 vr)."
    }
    # No -Abi: policy settled by S2067 - one unsliced APK per flavor. Asking for nothing is what
    # makes a split release directory throw here rather than silently publish one slice under the
    # architecture-free asset name IzzyOnDroid globs (S0215).
    $apk = Find-BuildArtifact -Dir $dir
    if (-not $apk) {
        throw "$flavor APK not found in $dir. Run the appropriate builder first."
    }

    # Staleness guard. S1873 replaced a 24h write-time window around build.gradle.kts with the
    # property itself: an asset belongs to this release exactly when it carries this release's
    # versionName. The old form measured a proxy - and its reference file stopped moving at ADR-4,
    # which would have made a leftover APK from any earlier release look current.
    $flavorVersion = Get-ArtifactVersion -Dir $dir
    if (-not $flavorVersion) {
        throw "${flavor}: no readable output-metadata.json in $dir - cannot tell which release $($apk.Name) belongs to. Rebuild the spectrum (scripts/release/build-release-spectrum.ps1)."
    }
    # A flavor stamps its productFlavors versionNameSuffix (-VR, -Lite, -NoLegal..) after the shared
    # release name, so the release part is what must match; a different release name stays refused.
    $flavorReleaseName = $flavorVersion.VersionName -replace '-[A-Za-z]+$', ''
    if ($flavorReleaseName -ne $version) {
        throw "$($apk.Name) ($flavor) carries versionName $($flavorVersion.VersionName), but this release is $version. Rebuild the spectrum (scripts/release/build-release-spectrum.ps1) before publishing."
    }

    $staged = Join-Path $stagingDir ("FastMediaSorter-$flavor-$version.apk")
    Copy-FmsFileDoItem -Source $apk.FullName -Destination $staged -Replace -Permanent
    $stagedAssets += $staged
    Write-Host ("  {0,-9} {1} -> {2}" -f $flavor, $apk.Name, [System.IO.Path]::GetFileName($staged)) -ForegroundColor DarkGray
}

Write-Host "Discovery + staging complete: $($stagedAssets.Count) assets staged for v$version." -ForegroundColor Cyan

# ----------------------------------------------------------------------
# Phase 04 - Assert signing fingerprint matches the pinned value.
# Runs after staging and before release-create, dry-run or not.
# ----------------------------------------------------------------------
function Resolve-Apksigner {
    $cmd = Find-FmsFileDoProgram apksigner -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    # Fall back: scan local Android SDK build-tools for apksigner.bat (Windows).
    $sdkRoot = $env:ANDROID_HOME
    if (-not $sdkRoot) { $sdkRoot = Join-Path $env:LOCALAPPDATA "Android\Sdk" }
    if (-not (Test-FmsFileDoPath -LiteralPath $sdkRoot)) { return $null }
    $btDir = Join-Path $sdkRoot "build-tools"
    if (-not (Test-FmsFileDoPath -LiteralPath $btDir)) { return $null }
    $latest = Get-FmsFileDoChildItem -LiteralPath $btDir -Directory |
        Sort-Object Name -Descending |
        Select-Object -First 1
    if (-not $latest) { return $null }
    $exe = Join-Path $latest.FullName "apksigner.bat"
    if (Test-FmsFileDoPath -LiteralPath $exe) { return $exe }
    return $null
}

function Assert-ExpectedFingerprint {
    param(
        [Parameter(Mandatory)] [string[]] $ApkPaths,
        [Parameter(Mandatory)] [string]   $PinFile
    )
    if (-not (Test-FmsFileDoPath -LiteralPath $PinFile)) {
        throw "Pin file missing: $PinFile (run Phase 04 Step 04.1 to populate)"
    }

    $expected = (Get-FmsFileDoContent -LiteralPath $PinFile |
        Where-Object { $_ -and ($_ -notmatch '^\s*#') } |
        Select-Object -First 1).Trim().ToUpperInvariant()
    if (-not $expected) { throw "Pin file is empty: $PinFile" }

    $apksigner = Resolve-Apksigner
    if (-not $apksigner) {
        throw "apksigner not found on PATH and no Android SDK build-tools detected. Install Android SDK or set `$env:ANDROID_HOME."
    }

    foreach ($apk in $ApkPaths) {
        $output = & $apksigner verify --print-certs $apk 2>&1
        if ($LASTEXITCODE -ne 0) {
            throw "apksigner verify failed for $apk : $output"
        }
        $sha256Line = $output | Where-Object { $_ -match 'SHA-256 digest:\s+([0-9A-Fa-f]+)' } | Select-Object -First 1
        if (-not $sha256Line) {
            throw "Could not parse SHA-256 from apksigner output for $apk"
        }
        $null = ($sha256Line -match 'SHA-256 digest:\s+([0-9A-Fa-f]+)')
        $hexNoColons = $Matches[1].ToUpperInvariant()
        # Insert colons every two chars to match pin format.
        $actual = (($hexNoColons.ToCharArray() | ForEach-Object -Begin {$i=0; $buf=@()} -Process {
            $buf += $_
            if ($buf.Count -eq 2) {
                ,(($buf -join ''))
                $buf = @()
            }
        } -End {}) -join ':').ToUpperInvariant()

        if ($actual -ne $expected) {
            throw @"
Fingerprint mismatch for $apk :
  expected: $expected
  actual  : $actual
See docs/DEV_OPS.md "Release Signing Fingerprint (GitHub Store)" for the rotation procedure.
"@
        }
        Write-Host "Fingerprint OK: $([System.IO.Path]::GetFileName($apk))" -ForegroundColor Green
    }
}

$pinFile = Join-Path $PSScriptRoot "expected-signing-fingerprint.txt"
# All spectrum flavors + wear share the one release key (S0394 Phase 01), so a single
# pinned fingerprint covers every staged asset.
Assert-ExpectedFingerprint -ApkPaths $stagedAssets -PinFile $pinFile

# ----------------------------------------------------------------------
# Verify external APK developer registration (GOOGLE-PLAY 0.11 rule 33,
# section 4 rung 2). Runs after staging and before release-create,
# dry-run or not, and retains command, exit code, and output beside the
# staged APKs.
# ----------------------------------------------------------------------
function Assert-AndroidRegistration {
    param(
        [Parameter(Mandatory)] [string] $StagingDir,
        [Parameter(Mandatory)] [string] $RecordPath
    )
    $checker = Join-Path (Get-CanonRoot) 'tools/check-android-registration.ps1'
    if (-not (Test-FmsFileDoPath -LiteralPath $checker -PathType Leaf)) {
        throw "Android registration checker missing: $checker (set SZA_CANON_ROOT)"
    }
    if (-not (Test-FmsFileDoPath -LiteralPath $RecordPath -PathType Leaf)) {
        throw "Play publishing record missing: $RecordPath"
    }

    $evidenceFile = Join-Path $StagingDir 'android-registration-check.txt'
    $cmdLine = "pwsh -NoProfile -File `"$checker`" -Apk `"$StagingDir`" -Record `"$RecordPath`""
    $output = & pwsh -NoProfile -File $checker -Apk $StagingDir -Record $RecordPath 2>&1
    $exitCode = $LASTEXITCODE
    $evidenceLines = @(
        "command: $cmdLine"
        "exit_code: $exitCode"
        ""
    ) + @($output | ForEach-Object { "$_" })
    Set-FmsFileDoContent -LiteralPath $evidenceFile -Value $evidenceLines -Encoding UTF8

    if ($exitCode -ne 0) {
        throw "Android registration check failed (exit $exitCode; evidence: $evidenceFile): $($output -join ' | ')"
    }
    Write-Host "Android registration OK (evidence: $evidenceFile)" -ForegroundColor Green
}

$playRecordPath = Join-Path $repoRoot 'docs/PLAY_PUBLISHING_STATE.md'
Assert-AndroidRegistration -StagingDir $stagingDir -RecordPath $playRecordPath

# ----------------------------------------------------------------------
# Extract release notes for $version via the Phase 03 helper.
# ----------------------------------------------------------------------
$extractScript = Join-Path $PSScriptRoot "extract-release-notes.ps1"
if (-not (Test-FmsFileDoPath -LiteralPath $extractScript)) {
    throw "Missing helper: $extractScript"
}

$notesOutput = & $extractScript -Version $version 2>&1
$notesExit   = $LASTEXITCODE
$notesAvailable = ($notesExit -eq 0)
if (-not $notesAvailable -and -not $DryRun) {
    throw "WHATS_NEW.md is missing a section for $version (extract-release-notes exit $notesExit). Add the section and rerun."
}
if (-not $notesAvailable -and $DryRun) {
    Write-Host "Dry-run: WHATS_NEW.md has no section for $version yet - would abort outside of -DryRun. Plan output continues with a placeholder body." -ForegroundColor Yellow
    $releaseNotes = "<release notes for $version go here>"
} else {
    $releaseNotes = $notesOutput -join "`n"
}

$tag      = "v$version"
$title    = "FastMediaSorter $version"
$ghOnPath = Find-FmsFileDoProgram gh -ErrorAction SilentlyContinue

# ----------------------------------------------------------------------
# Compose the create-release command (gh-first, REST fallback).
# ----------------------------------------------------------------------
if ($ghOnPath) {
    # Stage notes into a temp file so multi-line content survives the CLI boundary.
    $notesFile = Join-Path $stagingDir "release-notes.md"
    Set-FmsFileDoContent -LiteralPath $notesFile -Value $releaseNotes -NoNewline

    $createCmd = @(
        "gh", "release", "create", $tag,
        "--repo", "$Owner/$Repo",
        "--target", "main",
        "--title", $title,
        "--notes-file", $notesFile
        # No --prerelease (publishing stable only per DECISIONS.md Pre-release).
    )
    Write-Host "Plan: $($createCmd -join ' ')" -ForegroundColor Cyan
} else {
    # REST fallback (POST /repos/{owner}/{repo}/releases).
    Write-Host "Plan: POST /repos/$Owner/$Repo/releases with tag $tag (REST fallback, gh not on PATH)" -ForegroundColor Cyan
}

if ($DryRun) {
    Write-Host "Dry-run requested - no release create, no asset upload." -ForegroundColor Yellow
    exit 0
}

# ----------------------------------------------------------------------
# Real release create.
# ----------------------------------------------------------------------
if ($ghOnPath) {
    & gh release create $tag `
        --repo "$Owner/$Repo" `
        --target "main" `
        --title $title `
        --notes-file $notesFile
    if ($LASTEXITCODE -ne 0) {
        throw "gh release create failed with exit $LASTEXITCODE"
    }
} else {
    # REST: requires credential resolver; ported from apply-github-store-metadata
    throw "REST release-create fallback intentionally left for Step 03.5 (asset upload step wires the credential resolver shared with Phase 02). Install gh CLI to publish without REST glue."
}

Write-Host "Release $tag created." -ForegroundColor Green

# ----------------------------------------------------------------------
# Step 03.5 - Asset upload + post-publish verification
# ----------------------------------------------------------------------
$expectedAssetNames = @($stagedAssets | ForEach-Object { [System.IO.Path]::GetFileName($_) })

if ($ghOnPath) {
    foreach ($asset in $stagedAssets) {
        Write-Host "Uploading $asset .." -ForegroundColor Cyan
        & gh release upload $tag $asset --repo "$Owner/$Repo" --clobber
        if ($LASTEXITCODE -ne 0) {
            throw "gh release upload failed for $asset (exit $LASTEXITCODE)"
        }
    }
} else {
    # REST fallback: POST /repos/{owner}/{repo}/releases/{release_id}/assets
    # with header Content-Type: application/vnd.android.package-archive.
    throw "REST asset-upload fallback intentionally not wired in this iteration. Install gh CLI to publish without REST glue."
}

# Verify the release lists both deterministic asset names.
$verify = & gh api "repos/$Owner/$Repo/releases/tags/$tag" --jq '.assets[].name'
if ($LASTEXITCODE -ne 0) {
    throw "Failed to read back release $tag for verification"
}
$actualAssetNames = $verify -split "`n" | Where-Object { $_ -and $_.Trim() -ne '' }

$missing = @()
foreach ($expected in $expectedAssetNames) {
    if (-not ($actualAssetNames -contains $expected)) {
        $missing += $expected
    }
}

if ($missing.Count -gt 0) {
    throw "Release $tag is missing expected assets: $($missing -join ', '). Found: $($actualAssetNames -join ', ')"
}

Write-Host "OK - release $tag has both expected assets: $($actualAssetNames -join ', ')" -ForegroundColor Green

# S4679: record the channel step in the release ledger - a published GitHub release is visible
# immediately, so its state is live; the wrapper reports and never fails the release.
$ledgerVersion = $tag -replace '^v', ''
& (Join-Path $PSScriptRoot '..\utils\log-release-ledger-publish.ps1') -Key 'github' -Version $ledgerVersion -State 'live' -Ref $tag -Url "https://github.com/$Owner/$Repo/releases/tag/$tag"

# S4932: refresh the build-time release manifest (_data/downloads.json) and render static release
# facts into the product landing pages after publishing the GitHub release.
$manifestScript = Join-Path $repoRoot 'scripts/site/update-download-manifest.ps1'
$landingScript  = Join-Path $repoRoot 'scripts/site/generate-landing-pages.ps1'
if (Test-FmsFileDoPath -LiteralPath $manifestScript -PathType Leaf) {
    & pwsh -NoProfile -File $manifestScript -Root $repoRoot
    if ($LASTEXITCODE -eq 0 -and (Test-FmsFileDoPath -LiteralPath $landingScript -PathType Leaf)) {
        & pwsh -NoProfile -File $landingScript -Root $repoRoot
    }
}
