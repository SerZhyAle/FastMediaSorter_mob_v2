#requires -Version 7.0
<#
.SYNOPSIS
    Gate: the hosted libVLC carries only the disclosed GPL parts, its sources sit next to it, and no
    build but noLegal can reach it (FMSAND-6026).

.DESCRIPTION
    The libvlc.so that noLegal downloads is VideoLAN's own build with '--license g', so GPL libraries
    are linked into it. Hosting it is distribution: the notice has to name the effective licence and
    the exact corresponding source has to be offered next to the binary. Both facts used to be wrong
    and nothing compared them - the notice said LGPL-2.1-or-later and named only the upstream project.

    scripts/builders/libvlc-delivery.json is the one record of what is hosted. The gate checks it
    against five subjects:

      isolation  app_v2/build.gradle.kts declares libvlc for noLegal only, and no source set outside
                 app_v2/src/noLegal imports org.videolan.
      pins       the version catalogue and DeliverableDescriptorCatalog.kt name the current revision,
                 its hashes and its sizes.
      notice     scripts/docs/oss-licenses.psd1 states the manifest's licence, and its text names the
                 hosted source archive of every revision.
      modules    libvlc.so of the current revision, read from the resolved AAR (or -SoPath), matches
                 its pinned hash, contains every disclosed GPL part and none of the GPL libraries the
                 manifest lists as undisclosed.
      release    every binary, source archive and build configuration of every revision is on the
                 delivery release with the pinned digest.

    RELEASE SCOPE, per CLAUDE.md Rule 33: a wrong notice or a missing source archive reaches a user
    only when a build ships; the subjects are a published release and a third-party binary, which no
    changed file names; every finding names its own asset or file; and the fix is one edit or one
    upload whenever it is done.

.PARAMETER AllowOffline
    The caller declares an unresolved AAR and an unreadable release acceptable for this run. The
    static subjects are still judged; the skipped ones are named in the verdict line.

.PARAMETER SoPath
    Judge this libvlc.so instead of the one in the resolved AAR.

.PARAMETER ManifestPath
    The manifest to judge against. The contract suite passes altered copies.

.PARAMETER GhPath
    The gh executable. A path that does not exist is "no gh", with no further search.

.PARAMETER RepoRoot
    The checkout to judge.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-libvlc-delivery.ps1

.NOTES
    Exit codes:
      0 - every subject agrees with the manifest, or -AllowOffline was passed and the subjects that
          could be read agree.
      1 - at least one subject disagrees. Each finding names what and where.
      2 - could not verify: a file the gate reads is missing, or the AAR or the release could not be
          read and -AllowOffline was not passed.
#>

[CmdletBinding()]
param(
    [switch]$AllowOffline,
    [string]$SoPath,
    [string]$ManifestPath,
    [string]$GhPath,
    [string]$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Find-FmsFileDoProgram -Value Get-Command }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'lib/check-subject.ps1')
Write-CheckSubject -Axes ([ordered]@{ module = 'app_v2'; flavor = 'noLegal'; scope = 'libvlc-delivery' })

$findings = [System.Collections.Generic.List[string]]::new()
$unread = [System.Collections.Generic.List[string]]::new()

if (-not $ManifestPath) { $ManifestPath = Join-Path $RepoRoot 'scripts/builders/libvlc-delivery.json' }
$gradlePath = Join-Path $RepoRoot 'app_v2/build.gradle.kts'
$versionsPath = Join-Path $RepoRoot 'gradle/libs.versions.toml'
$catalogPath = Join-Path $RepoRoot 'app_v2/src/main/java/com/sza/fastmediasorter/data/delivery/DeliverableDescriptorCatalog.kt'
$licencesPath = Join-Path $RepoRoot 'scripts/docs/oss-licenses.psd1'
foreach ($required in @($ManifestPath, $gradlePath, $versionsPath, $catalogPath, $licencesPath)) {
    if (-not (Test-FmsFileDoPath -LiteralPath $required)) {
        Write-Host "assert-libvlc-delivery: COULD NOT VERIFY (missing $required)" -ForegroundColor Yellow
        exit 2
    }
}

$manifest = Get-FmsFileDoContent -LiteralPath $ManifestPath -Raw | ConvertFrom-Json
$current = $manifest.revisions | Where-Object { $_.rev -eq $manifest.currentRev } | Select-Object -First 1
if (-not $current) {
    Write-Host "assert-libvlc-delivery: COULD NOT VERIFY (currentRev $($manifest.currentRev) is not among the revisions of $ManifestPath)" -ForegroundColor Yellow
    exit 2
}

# --- isolation -----------------------------------------------------------------------------------
$declarations = @(((Get-FmsFileDoContent -LiteralPath $gradlePath -Raw) -split "`r?`n") |
        Where-Object { $_ -notmatch '^\s*//' -and $_ -match 'libs\.libvlc|org\.videolan\.android' })
if ($declarations.Count -eq 0) { $findings.Add('isolation: app_v2/build.gradle.kts no longer declares libvlc at all') }
foreach ($line in $declarations) {
    if ($line -notmatch '^\s*"noLegalImplementation"\(') {
        $findings.Add("isolation: app_v2/build.gradle.kts declares libvlc outside noLegal: $($line.Trim())")
    }
}
$importers = & git -C $RepoRoot grep --untracked -l -F -e 'org.videolan' -- 'app_v2/src/*.kt' 'app_v2/src/*.java' 'wear/src/*.kt' 'wear/*.gradle.kts' ':(exclude)app_v2/src/noLegal' 2>&1
# git grep: 0 = matches, 1 = none, anything else = git itself failed.
if ($LASTEXITCODE -gt 1) {
    Write-Host "assert-libvlc-delivery: COULD NOT VERIFY (git grep failed: $(($importers | Out-String).Trim()))" -ForegroundColor Yellow
    exit 2
}
if ($LASTEXITCODE -eq 0) { foreach ($file in $importers) { $findings.Add("isolation: $file references org.videolan outside app_v2/src/noLegal") } }

# --- pins ----------------------------------------------------------------------------------------
$versions = Get-FmsFileDoContent -LiteralPath $versionsPath -Raw
if ($versions -notmatch "(?m)^libvlc-libvlc-all\s*=\s*`"$([regex]::Escape($current.version))`"") {
    $findings.Add("pins: gradle/libs.versions.toml does not pin libvlc-libvlc-all to $($current.version), the current hosted revision")
}
$catalog = Get-FmsFileDoContent -LiteralPath $catalogPath -Raw
$vlcBlock = [regex]::Match($catalog, '(?s)val VLC:.*?\n    \)').Value
$catalogDigits = $catalog -replace '(?<=\d)_(?=\d)', ''
foreach ($file in $current.files) {
    $entry = "(?s)`"$([regex]::Escape($file.name))`",\s*`"$($file.sha256)`".*?rev\s*=\s*`"$($current.rev)`""
    if ($vlcBlock -notmatch $entry) {
        $findings.Add("pins: DeliverableDescriptorCatalog.kt does not pin $($file.name) $($current.rev) to $($file.sha256)")
    }
    if ($catalogDigits -notmatch "VLC\w*_SO_SIZE\s*=\s*$($file.size)L") {
        $findings.Add("pins: DeliverableDescriptorCatalog.kt does not carry the size $($file.size) of $($file.name)")
    }
}

# --- notice --------------------------------------------------------------------------------------
$licence = (Import-PowerShellDataFile -LiteralPath $licencesPath)[$manifest.artifact]
if (-not $licence) {
    $findings.Add("notice: scripts/docs/oss-licenses.psd1 has no entry for $($manifest.artifact)")
} else {
    if ($licence.Spdx -ne $manifest.spdx) {
        $findings.Add("notice: scripts/docs/oss-licenses.psd1 states $($licence.Spdx) for $($manifest.artifact), the binary is $($manifest.spdx)")
    }
    $noticeText = "$($licence.SourceUrl) $($licence['Note'])"
    foreach ($revision in $manifest.revisions) {
        if (-not $noticeText.Contains($revision.sources.asset)) {
            $findings.Add("notice: scripts/docs/oss-licenses.psd1 does not name the source archive $($revision.sources.asset)")
        }
    }
}

# --- modules -------------------------------------------------------------------------------------
$binary = $current.files | Where-Object { $_.name -eq 'libvlc.so' } | Select-Object -First 1
$bytes = $null
if ($SoPath) {
    if (Test-FmsFileDoPath -LiteralPath $SoPath) { $bytes = [IO.File]::ReadAllBytes((Resolve-Path -LiteralPath $SoPath).Path) }
    else { $unread.Add("no file $SoPath") }
} else {
    $gradleHome = if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { Join-Path ([Environment]::GetFolderPath('UserProfile')) '.gradle' }
    $cacheDir = Join-Path $gradleHome "caches/modules-2/files-2.1/org.videolan.android/libvlc-all/$($current.version)"
    $aar = if ([IO.Directory]::Exists($cacheDir)) {
        [IO.Directory]::EnumerateFiles($cacheDir, "libvlc-all-$($current.version).aar", 'AllDirectories') | Select-Object -First 1
    }
    if ($aar) {
        $zip = [IO.Compression.ZipFile]::OpenRead($aar)
        try {
            $zipEntry = $zip.GetEntry("jni/$($manifest.abi)/libvlc.so")
            if ($zipEntry) {
                $buffer = [IO.MemoryStream]::new([int]$zipEntry.Length)
                $stream = $zipEntry.Open()
                try { $stream.CopyTo($buffer) } finally { $stream.Dispose() }
                $bytes = $buffer.ToArray()
            }
        } finally { $zip.Dispose() }
        if (-not $bytes) { $findings.Add("modules: $aar has no jni/$($manifest.abi)/libvlc.so") }
    } else { $unread.Add("libvlc-all $($current.version) is not in the Gradle cache, module list not read") }
}
if ($bytes) {
    $hash = [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($bytes)).ToLowerInvariant()
    if ($hash -ne $binary.sha256) {
        $findings.Add("modules: libvlc.so $hash is not the pinned $($current.rev) binary $($binary.sha256); a new binary needs its own manifest revision")
    }
    # Latin-1 maps every byte to one char, so an ordinal search over the text is a search over the file.
    $text = [Text.Encoding]::Latin1.GetString($bytes)
    foreach ($module in $current.gplModules) {
        if (-not $text.Contains($module, [StringComparison]::Ordinal)) { $findings.Add("modules: disclosed GPL module $module is not in libvlc.so") }
    }
    foreach ($library in $manifest.gplLibraries) {
        if (-not $text.Contains($library.marker, [StringComparison]::Ordinal)) { $findings.Add("modules: disclosed GPL library $($library.name) is not in libvlc.so") }
    }
    foreach ($library in $manifest.undisclosedGplMarkers) {
        if ($text.Contains($library.marker, [StringComparison]::Ordinal)) { $findings.Add("modules: libvlc.so contains $($library.name) ($($library.marker)), a GPL library the notice does not disclose") }
    }
}

# --- release -------------------------------------------------------------------------------------
if ($PSBoundParameters.ContainsKey('GhPath')) {
    $ghExe = if ($GhPath -and (Test-FmsFileDoPath -LiteralPath $GhPath)) { $GhPath } else { $null }
} else {
    # gh is routinely absent from PATH here while installed under Program Files.
    $ghCommand = Find-FmsFileDoProgram gh -ErrorAction SilentlyContinue
    $ghExe = if ($ghCommand) { $ghCommand.Source } else { $null }
    if (-not $ghExe -and $env:ProgramFiles) {
        $candidate = Join-Path $env:ProgramFiles 'GitHub CLI/gh.exe'
        if (Test-FmsFileDoPath -LiteralPath $candidate) { $ghExe = $candidate }
    }
}
$published = $null
if ($ghExe) {
    $raw = & $ghExe api "repos/SerZhyAle/FastMediaSorter_mob_v2/releases/tags/$($manifest.tag)" 2>$null
    if ($LASTEXITCODE -eq 0 -and $raw) {
        $published = @{}
        foreach ($asset in ($raw | ConvertFrom-Json).assets) { $published[$asset.name] = $asset }
    }
}
if ($null -eq $published) {
    $unread.Add("release $($manifest.tag) could not be read, hosted assets not compared")
} else {
    foreach ($revision in $manifest.revisions) {
        foreach ($pin in @($revision.files) + @($revision.sources, $revision.buildConfig)) {
            if (-not $published.ContainsKey($pin.asset)) {
                $findings.Add("release: $($manifest.tag) does not carry $($pin.asset)")
            } elseif ($published[$pin.asset].digest -ne "sha256:$($pin.sha256)") {
                $findings.Add("release: $($pin.asset) is $($published[$pin.asset].digest), the manifest pins sha256:$($pin.sha256)")
            }
        }
    }
}

# --- verdict -------------------------------------------------------------------------------------
foreach ($finding in $findings) { Write-Host "  $finding" -ForegroundColor Red }
if ($findings.Count -gt 0) {
    Write-Host "assert-libvlc-delivery: FAIL ($($findings.Count) finding(s) against $(Split-Path -Leaf $ManifestPath))" -ForegroundColor Red
    exit 1
}
if ($unread.Count -gt 0 -and -not $AllowOffline) {
    Write-Host "assert-libvlc-delivery: COULD NOT VERIFY ($($unread -join '; '))" -ForegroundColor Yellow
    exit 2
}
$skipped = if ($unread.Count -gt 0) { "; not read under -AllowOffline: $($unread -join '; ')" } else { '' }
Write-Host "assert-libvlc-delivery: PASS ($($manifest.revisions.Count) hosted revisions, current $($current.version) with $($current.gplModules.Count) disclosed GPL modules$skipped)" -ForegroundColor Green
exit 0
