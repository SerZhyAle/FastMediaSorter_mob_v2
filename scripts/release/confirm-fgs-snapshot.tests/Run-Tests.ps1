#requires -Version 7.0
<#
.SYNOPSIS
    Contract tests for scripts/release/confirm-fgs-snapshot.ps1 and the pending snapshot that
    scripts/release/retain-deobfuscation.ps1 writes (S4499).

.DESCRIPTION
    Every case works in a per-PID temp archive and passes -ArchiveRoot explicitly, so no case
    reads or writes the real deobfuscation archive. The round-trip case runs the real retention
    script against a fixture mapping and a fixture merged manifest.

.EXIT CODES
    0 - every case passed.
    1 - at least one case failed.
#>

[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } }; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

$script = Join-Path (Split-Path -Parent $PSScriptRoot) 'confirm-fgs-snapshot.ps1'
$retain = Join-Path (Split-Path -Parent $PSScriptRoot) 'retain-deobfuscation.ps1'
foreach ($required in @($script, $retain)) {
    if (-not (Test-FmsFileDoPath -LiteralPath $required)) {
        Write-Host "confirm-fgs-snapshot.tests: FAIL (run=0 skipped=0) - not found: $required" -ForegroundColor Red
        exit 1
    }
}

$pwshExe = if (Test-FmsFileDoPath "$env:ProgramFiles\PowerShell\7\pwsh.exe") { "$env:ProgramFiles\PowerShell\7\pwsh.exe" } else { 'pwsh' }

$root = Join-Path ([System.IO.Path]::GetTempPath()) "confirm-fgs-tests-$PID"
Remove-FmsFileDoItem -Path $root -Permanent -IgnoreErrors
New-FmsFileDoItem -ItemType Directory -Path $root -Force | Out-Null

function New-Fixture {
    param([string] $Name, [string] $Text)
    $path = Join-Path $root $Name
    New-FmsFileDoItem -ItemType Directory -Path (Split-Path -Parent $path) -Force | Out-Null
    (Write-FmsFileDoText ($path) ($Text))
    return $path
}

function Invoke-Script {
    param([string] $File, [string[]] $ScriptArgs)
    $out = & $pwshExe -NoProfile -File $File @ScriptArgs 2>&1 | Out-String
    return [pscustomobject]@{ Code = $LASTEXITCODE; Out = $out }
}

$script:failures = 0
$script:caseCount = 0
function Assert-Case {
    param([string] $Name, [scriptblock] $Body)
    $script:caseCount++
    try {
        $message = & $Body
        if ($message) { Write-Host "FAIL  $Name - $message" -ForegroundColor Red; $script:failures++ }
        else { Write-Host "PASS  $Name" -ForegroundColor Green }
    }
    catch {
        Write-Host "FAIL  $Name - threw: $($_.Exception.Message)" -ForegroundColor Red
        $script:failures++
    }
}

function Get-SnapshotJson {
    param([long] $Code, [string[]] $Types)
    return (@{ versionCode = $Code; variant = 'standard'; types = $Types } | ConvertTo-Json -Compress)
}

try {
    $archive = Join-Path $root 'archive'
    New-FmsFileDoItem -ItemType Directory -Path $archive -Force | Out-Null

    Assert-Case 'R1 -Help exits 0' {
        $r = Invoke-Script $script @('-Help')
        if ($r.Code -ne 0) { return "expected 0, got $($r.Code)" }
    }

    Assert-Case 'R2 a pending snapshot is promoted to fgs-types.json' {
        New-Fixture 'archive/261030100/fgs-types.pending.json' (Get-SnapshotJson 261030100 @('mediaPlayback')) | Out-Null
        $r = Invoke-Script $script @('-VersionCode', '261030100', '-ArchiveRoot', $archive)
        if ($r.Code -ne 0) { return "expected 0, got $($r.Code): $($r.Out)" }
        if (-not (Test-FmsFileDoPath (Join-Path $archive '261030100/fgs-types.json'))) { return 'fgs-types.json was not created' }
        if (Test-FmsFileDoPath (Join-Path $archive '261030100/fgs-types.pending.json')) { return 'the pending file is still there' }
        if ($r.Out -notmatch 'mediaPlayback') { return "the type set is not printed: $($r.Out)" }
    }

    Assert-Case 'R3 an already confirmed snapshot wins and the pending file is removed' {
        $confirmed = Get-SnapshotJson 261030200 @('dataSync')
        New-Fixture 'archive/261030200/fgs-types.json' $confirmed | Out-Null
        New-Fixture 'archive/261030200/fgs-types.pending.json' (Get-SnapshotJson 261030200 @('camera')) | Out-Null
        $r = Invoke-Script $script @('-VersionCode', '261030200', '-ArchiveRoot', $archive)
        if ($r.Code -ne 0) { return "expected 0, got $($r.Code): $($r.Out)" }
        if ((Read-FmsFileDoText ((Join-Path $archive '261030200/fgs-types.json'))) -ne $confirmed) { return 'the confirmed snapshot was overwritten' }
        if (Test-FmsFileDoPath (Join-Path $archive '261030200/fgs-types.pending.json')) { return 'the pending file is still there' }
    }

    Assert-Case 'R4 no snapshot of the versionCode exits 1' {
        $r = Invoke-Script $script @('-VersionCode', '261030300', '-ArchiveRoot', $archive)
        if ($r.Code -ne 1) { return "expected 1, got $($r.Code): $($r.Out)" }
    }

    Assert-Case 'R5 a pending snapshot naming another versionCode exits 2 and stays pending' {
        New-Fixture 'archive/261030400/fgs-types.pending.json' (Get-SnapshotJson 261030999 @('dataSync')) | Out-Null
        $r = Invoke-Script $script @('-VersionCode', '261030400', '-ArchiveRoot', $archive)
        if ($r.Code -ne 2) { return "expected 2, got $($r.Code): $($r.Out)" }
        if (-not (Test-FmsFileDoPath (Join-Path $archive '261030400/fgs-types.pending.json'))) { return 'the pending file was consumed' }
        if (Test-FmsFileDoPath (Join-Path $archive '261030400/fgs-types.json')) { return 'a mismatching snapshot became a baseline' }
    }

    Assert-Case 'R6 an unreadable pending snapshot exits 2' {
        New-Fixture 'archive/261030500/fgs-types.pending.json' 'not json' | Out-Null
        $r = Invoke-Script $script @('-VersionCode', '261030500', '-ArchiveRoot', $archive)
        if ($r.Code -ne 2) { return "expected 2, got $($r.Code): $($r.Out)" }
        if (Test-FmsFileDoPath (Join-Path $archive '261030500/fgs-types.json')) { return 'an unreadable snapshot became a baseline' }
    }

    Assert-Case 'R7 an absent archive root exits 2' {
        $r = Invoke-Script $script @('-VersionCode', '261030100', '-ArchiveRoot', (Join-Path $root 'no-such-archive'))
        if ($r.Code -ne 2) { return "expected 2, got $($r.Code): $($r.Out)" }
    }

    Assert-Case 'R9 the required-features snapshot is promoted even with no FGS snapshot; a confirmed one wins' {
        $dir = Join-Path $archive '261030700'
        New-Fixture 'archive/261030700/required-features.pending.txt' 'first' | Out-Null
        $r = Invoke-Script $script @('-VersionCode', '261030700', '-ArchiveRoot', $archive)
        if ($r.Code -ne 1) { return "expected the FGS verdict 1, got $($r.Code): $($r.Out)" }
        if (Test-FmsFileDoPath (Join-Path $dir 'required-features.pending.txt')) { return 'the pending file is still there' }
        New-Fixture 'archive/261030700/required-features.pending.txt' 'second' | Out-Null
        Invoke-Script $script @('-VersionCode', '261030700', '-ArchiveRoot', $archive) | Out-Null
        if ((Read-FmsFileDoText ((Join-Path $dir 'required-features.txt'))) -cne 'first') { return 'the confirmed snapshot was not kept' }
        if (Test-FmsFileDoPath (Join-Path $dir 'required-features.pending.txt')) { return 'the second pending file is still there' }
    }

    Assert-Case 'R10 -Artifact confirms that watch snapshot alone; none exits 1' {
        $dir = Join-Path $archive '261030807'
        New-Fixture 'archive/261030807/required-features.wear.pending.txt' 'wear' | Out-Null
        New-Fixture 'archive/261030807/required-features.watchface.pending.txt' 'face' | Out-Null
        $r = Invoke-Script $script @('-VersionCode', '261030807', '-Artifact', 'wear', '-ArchiveRoot', $archive)
        if ($r.Code -ne 0) { return "expected 0, got $($r.Code): $($r.Out)" }
        if ((Read-FmsFileDoText ((Join-Path $dir 'required-features.wear.txt'))) -cne 'wear') { return 'the wear snapshot was not promoted' }
        if (-not (Test-FmsFileDoPath (Join-Path $dir 'required-features.watchface.pending.txt'))) { return 'the face snapshot was confirmed by the watch commit' }
        $r = Invoke-Script $script @('-VersionCode', '261030907', '-Artifact', 'watchface', '-ArchiveRoot', $archive)
        if ($r.Code -ne 1) { return "expected 1, got $($r.Code): $($r.Out)" }
    }

    Assert-Case 'R11 -Artifact legacy confirms the legacy snapshots under the legacy code; the phone ones stay pending' {
        $dir = Join-Path $archive '26103110'
        New-Fixture 'archive/26103110/required-features.legacy.pending.txt' 'legacy' | Out-Null
        New-Fixture 'archive/26103110/fgs-types.legacy.pending.json' '{"versionCode":26103110,"variant":"legacy","types":["mediaPlayback"]}' | Out-Null
        New-Fixture 'archive/26103110/fgs-types.pending.json' (Get-SnapshotJson 26103110) | Out-Null
        $r = Invoke-Script $script @('-VersionCode', '26103110', '-Artifact', 'legacy', '-ArchiveRoot', $archive)
        if ($r.Code -ne 0) { return "expected 0, got $($r.Code): $($r.Out)" }
        foreach ($name in 'required-features.legacy.txt', 'fgs-types.legacy.json', 'fgs-types.pending.json') {
            if (-not (Test-FmsFileDoPath (Join-Path $dir $name))) { return "$name is missing after the legacy confirmation" }
        }
        $r = Invoke-Script $script @('-VersionCode', '26103210', '-Artifact', 'legacy', '-ArchiveRoot', $archive)
        if ($r.Code -ne 1) { return "no legacy snapshot: expected 1, got $($r.Code): $($r.Out)" }
    }

    Assert-Case 'R8 retention writes only a pending snapshot; confirm promotes it; a re-retain keeps the confirmed one' {
        $roundArchive = Join-Path $root 'round-archive'
        $mapping = New-Fixture 'round/mapping.txt' "com.example.A -> a:`n"
        $manifest = New-Fixture 'round/AndroidManifest.xml' @'
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="x">
  <application>
    <service android:name="svc.a" android:foregroundServiceType="dataSync|mediaPlayback" />
  </application>
</manifest>
'@
        $retainArgs = @('-Variant', 'standard', '-VersionCode', '261030600', '-Mapping', $mapping,
            '-ArchiveRoot', $roundArchive, '-MergedManifest', $manifest)
        $r = Invoke-Script $retain $retainArgs
        if ($r.Code -ne 0) { return "retention expected 0, got $($r.Code): $($r.Out)" }
        $dir = Join-Path $roundArchive '261030600'
        if (-not (Test-FmsFileDoPath (Join-Path $dir 'fgs-types.pending.json'))) { return "no pending snapshot written: $($r.Out)" }
        if (Test-FmsFileDoPath (Join-Path $dir 'fgs-types.json')) { return 'retention wrote a confirmed snapshot at build time' }
        $pending = (Read-FmsFileDoText ((Join-Path $dir 'fgs-types.pending.json'))) | ConvertFrom-Json
        if ((@($pending.types) -join ',') -ne 'dataSync,mediaPlayback') { return "pending types wrong: $(@($pending.types) -join ',')" }

        $r = Invoke-Script $script @('-VersionCode', '261030600', '-ArchiveRoot', $roundArchive)
        if ($r.Code -ne 0) { return "confirm expected 0, got $($r.Code): $($r.Out)" }
        if (-not (Test-FmsFileDoPath (Join-Path $dir 'fgs-types.json'))) { return 'confirm did not create fgs-types.json' }

        $r = Invoke-Script $retain $retainArgs
        if ($r.Code -ne 0) { return "re-retention expected 0, got $($r.Code): $($r.Out)" }
        if (Test-FmsFileDoPath (Join-Path $dir 'fgs-types.pending.json')) { return 'a re-retention wrote a pending file beside the confirmed snapshot' }
    }
}
finally {
    Remove-FmsFileDoItem -Path $root -Permanent -IgnoreErrors
}

if ($script:failures -gt 0) {
    Write-Host "confirm-fgs-snapshot.tests: FAIL (run=$script:caseCount skipped=0)" -ForegroundColor Red
    exit 1
}
Write-Host "confirm-fgs-snapshot.tests: PASS (run=$script:caseCount skipped=0)" -ForegroundColor Green
exit 0
