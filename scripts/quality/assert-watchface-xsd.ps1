#requires -Version 7.0
<#
.SYNOPSIS
    S4953 gate: the watch face markup is valid against the Watch Face Format XSD its manifest declares.

.DESCRIPTION
    AGP packs res/raw/watchface.xml as an opaque resource, so a wrong element, attribute or value
    builds green and fails only on the watch. This gate runs Google's WFF validator over the file and
    judges what the validator prints.

    The validator is not a repository file (*.jar is ignored). It is fetched once into a per-user
    cache outside the work tree and outside temp/, and is executed only while its SHA-256 equals the
    pin in watchface-validator-pin.json. A cached file with other bytes is replaced, never run.

    Upstream publishes the jar under a release tag it rewrites on every build. A machine with a cached
    copy is unaffected; a machine without one gets COULD NOT VERIFY naming both digests. Review the
    new build, then update url, sha256, validatorVersion, sourceCommit and readOn in the pin file.

    The validator exits 0 on an invalid file, so its exit code is not the verdict. PASS needs the
    PASSED line for the declared format version and no SEVERE or FAILED line.

.PARAMETER XmlPath
    The markup to judge. Defaults to watchface/src/main/res/raw/watchface.xml.

.PARAMETER ManifestPath
    The manifest declaring com.google.wear.watchface.format.version. Defaults to the module manifest.

.PARAMETER PinFile
    JSON with the validator url (an https address or a local file path) and sha256.

.PARAMETER CacheDir
    Root of the validator cache; the jar sits in a folder named after its digest.

.PARAMETER TimeoutSec
    Download timeout.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-watchface-xsd.ps1

.NOTES
    Scope class (CLAUDE.md Rule 33): BUILD. scripts/builders/build-watchface-release.ps1 runs it before
    gradle, so no signed face bundle exists without a PASS.

    Exit codes:
      0  the validator printed PASSED for the declared format version
      1  the validator rejected the markup (FAILED or SEVERE)
      2  could not verify: no JDK, no readable pin, manifest or markup, the validator cannot be
         fetched or differs from the pin, or it printed no verdict for this format version
#>
[CmdletBinding()]
param(
    [string] $XmlPath = '',
    [string] $ManifestPath = '',
    [string] $PinFile = '',
    [string] $CacheDir = '',
    [int] $TimeoutSec = 90
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; Set-Alias -Name Find-FmsFileDoProgram -Value Get-Command; Set-Alias -Name Save-FmsFileDoUrl -Value Invoke-WebRequest }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'lib/check-subject.ps1')
. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
if (-not $XmlPath) { $XmlPath = Join-Path $repoRoot 'watchface/src/main/res/raw/watchface.xml' }
if (-not $ManifestPath) { $ManifestPath = Join-Path $repoRoot 'watchface/src/main/AndroidManifest.xml' }
if (-not $PinFile) { $PinFile = Join-Path $PSScriptRoot 'watchface-validator-pin.json' }
if (-not $CacheDir) {
    $userCache = if ($env:LOCALAPPDATA) { $env:LOCALAPPDATA } else { Join-Path $HOME '.cache' }
    $CacheDir = Join-Path $userCache 'FastMediaSorter/tools/wff-validator'
}

Write-CheckSubject -Axes ([ordered]@{ module = 'watchface'; scope = 'wff-xsd'; files = (Split-Path -Leaf $XmlPath) })

function Stop-Unverified {
    param([Parameter(Mandatory)][string] $Reason)
    Write-Host "assert-watchface-xsd: COULD NOT VERIFY ($Reason)" -ForegroundColor Red
    exit 2
}

function Test-Digest {
    param([Parameter(Mandatory)][string] $Path, [Parameter(Mandatory)][string] $Sha256)
    if (-not (Test-FmsFileDoPath -LiteralPath $Path -PathType Leaf)) { return $false }
    return (Get-FmsFileDoSha256 -Path $Path) -eq $Sha256
}

# JAVA_HOME can point at a JDK that is no longer installed, so each candidate is tested for the
# executable itself.
function Resolve-Java {
    $candidates = @()
    if ($env:JAVA_HOME) { $candidates += Join-Path $env:JAVA_HOME 'bin/java.exe' }
    $onPath = Find-FmsFileDoProgram java -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($onPath) { $candidates += $onPath.Source }
    if ($env:ProgramFiles) {
        $candidates += Get-FmsFileDoChildItem -Path (Join-Path $env:ProgramFiles 'Java') -Directory -ErrorAction SilentlyContinue |
            Sort-Object Name -Descending |
            ForEach-Object { Join-Path $_.FullName 'bin/java.exe' }
    }
    return $candidates | Where-Object { $_ -and (Test-FmsFileDoPath -LiteralPath $_) } | Select-Object -First 1
}

try {
    foreach ($required in @($XmlPath, $ManifestPath, $PinFile)) {
        if (-not (Test-FmsFileDoPath -LiteralPath $required -PathType Leaf)) { Stop-Unverified "file not found: $required" }
    }
    $xmlFull = (Resolve-Path -LiteralPath $XmlPath).Path

    $pin = Get-FmsFileDoContent -LiteralPath $PinFile -Raw | ConvertFrom-Json -AsHashtable
    $url = [string]$pin['url']
    $sha = ([string]$pin['sha256']).ToLowerInvariant()
    if (-not $url -or $sha -notmatch '^[0-9a-f]{64}$') { Stop-Unverified "pin file needs url and a 64-digit sha256: $PinFile" }

    [xml]$manifest = Get-FmsFileDoContent -LiteralPath $ManifestPath -Raw
    $versionNode = $manifest.SelectSingleNode(
        "//property[@*[local-name()='name']='com.google.wear.watchface.format.version']/@*[local-name()='value']")
    if (-not $versionNode -or $versionNode.Value -notmatch '^\d+$') {
        Stop-Unverified "no numeric com.google.wear.watchface.format.version property in $ManifestPath"
    }
    $formatVersion = $versionNode.Value

    $java = Resolve-Java
    if (-not $java) { Stop-Unverified 'no java executable in JAVA_HOME, PATH or Program Files\Java' }

    $jarDir = Join-Path $CacheDir $sha
    $jar = Join-Path $jarDir 'wff-validator.jar'
    if (-not (Test-Digest -Path $jar -Sha256 $sha)) {
        New-FmsFileDoItem -ItemType Directory -Path $jarDir -Force | Out-Null
        # Per-process name: a sibling session may be fetching into the same folder.
        $part = Join-Path $jarDir "wff-validator.$PID.part"
        try {
            Write-Host "Fetching the WFF validator from $url .."
            try {
                if (Test-FmsFileDoPath -LiteralPath $url -PathType Leaf) {
                    Copy-FmsFileDoItem -Source $url -Destination $part -Replace -Permanent
                }
                else {
                    Save-FmsFileDoUrl -Uri $url -OutFile $part -TimeoutSec $TimeoutSec -MaximumRedirection 8
                }
            }
            catch {
                Stop-Unverified "the validator cannot be fetched from ${url}: $($_.Exception.Message)"
            }
            if (-not (Test-Digest -Path $part -Sha256 $sha)) {
                $actual = Get-FmsFileDoSha256 -Path $part
                Stop-Unverified "the fetched validator differs from the pin - pinned $sha, got $actual from $url; review the upstream build and update $PinFile"
            }
            Move-FmsFileDoItem -Source $part -Destination $jar -Replace -Permanent
        }
        finally {
            if (Test-FmsFileDoPath -LiteralPath $part) { Remove-FmsFileDoItem -Path $part -Permanent -IgnoreErrors }
        }
    }

    $output = @(& $java '-jar' $jar $formatVersion $xmlFull 2>&1 | ForEach-Object { "$_" })
    $javaExit = $LASTEXITCODE

    $unsupported = @($output | Where-Object { $_ -match 'Not supported version|Maximum supported version is' })
    if ($unsupported.Count -gt 0) {
        Stop-Unverified "the pinned validator does not judge format version ${formatVersion}: $($unsupported -join ' | ')"
    }

    $findings = @($output | Where-Object { $_ -cmatch '^\s*SEVERE:|FAILED\s*:' })
    if ($findings.Count -gt 0) {
        $findings | ForEach-Object { Write-Host "  $_" -ForegroundColor Red }
        Write-Host "assert-watchface-xsd: FAIL ($xmlFull is not valid against watch face format version $formatVersion)" -ForegroundColor Red
        exit 1
    }

    $passed = @($output | Where-Object { $_ -cmatch "PASSED\s*:.*format version #$formatVersion\b" })
    if ($javaExit -ne 0 -or $passed.Count -ne 1) {
        $output | ForEach-Object { Write-Host "  $_" }
        Stop-Unverified "the validator printed no verdict (java exit $javaExit)"
    }

    Write-Host "assert-watchface-xsd: PASS (format version $formatVersion, validator $sha)" -ForegroundColor Green
    exit 0
}
catch {
    Stop-Unverified "unexpected error at line $($_.InvocationInfo.ScriptLineNumber): $($_.Exception.Message)"
}
