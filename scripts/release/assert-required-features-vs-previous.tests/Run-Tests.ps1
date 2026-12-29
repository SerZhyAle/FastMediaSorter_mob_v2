#requires -Version 7.0
<#
.SYNOPSIS
    Contract tests for scripts/release/assert-required-features-vs-previous.ps1 (S4668).

.DESCRIPTION
    Every case feeds fixture badging dumps, fixture archive folders and fixture tool paths from a
    per-PID temp directory and passes -ArchiveRoot and -WorkDir explicitly, so no case reads the real
    archive or writes under the repository. No case runs bundletool or the real aapt2: the tool cases
    stop at resolution or run a fixture .ps1 stub in aapt2's place.

    Cases run the script in this process (`&`), whose `exit N` ends the script and sets
    $LASTEXITCODE; two cases run it in a child pwsh to prove the process exit code too. A child per
    case would cost more than the 5 s a suite may take.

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

$script = Join-Path (Split-Path -Parent $PSScriptRoot) 'assert-required-features-vs-previous.ps1'
if (-not (Test-FmsFileDoPath -LiteralPath $script)) {
    Write-Host "assert-required-features-vs-previous.tests: FAIL (run=0 skipped=0) - not found: $script" -ForegroundColor Red
    exit 1
}

$pwshExe = if (Test-FmsFileDoPath "$env:ProgramFiles\PowerShell\7\pwsh.exe") { "$env:ProgramFiles\PowerShell\7\pwsh.exe" } else { 'pwsh' }

$root = Join-Path ([System.IO.Path]::GetTempPath()) "required-features-tests-$PID"
Remove-FmsFileDoItem -Path $root -Permanent -IgnoreErrors
New-FmsFileDoItem -ItemType Directory -Path $root -Force | Out-Null
$work = Join-Path $root 'work'

function New-Fixture {
    param([string] $Name, [string] $Text)
    $path = Join-Path $root $Name
    New-FmsFileDoItem -ItemType Directory -Path (Split-Path -Parent $path) -Force | Out-Null
    (Write-FmsFileDoText ($path) ($Text))
    return $path
}

function New-BadgingText {
    param([string] $VersionCode = '261100300', [string[]] $Lines, [string] $Package = 'com.sza.fastmediasorter', [string] $SdkLine = "sdkVersion:'26'")
    return (@(
            "package: name='$Package' versionCode='$VersionCode' versionName='2.61.1103.00' platformBuildVersionName='17'"
            $SdkLine
            "targetSdkVersion:'37'"
            "uses-permission: name='android.permission.INTERNET'"
        ) + $Lines + @(
            "application-label:'FastMediaSorter'"
            'supports-screens: ''small'' ''normal'' ''large'' ''xlarge'''
        )) -join "`n"
}

$baseLines = @(
    "uses-feature: name='android.hardware.touchscreen'"
    "uses-feature-not-required: name='android.hardware.camera'"
    "feature-group: label=''"
    "  uses-feature: name='android.hardware.faketouch'"
    "  uses-implied-feature: name='android.hardware.faketouch' reason='default feature for all apps'"
)
$previous = New-Fixture 'previous.txt' (New-BadgingText -VersionCode '261000200' -Lines $baseLines)

function Invoke-Check {
    param([string[]] $CheckArgs, [switch] $Record)
    # An array splatted in-process binds positionally, so the '-Name value' pairs become a hashtable.
    $named = @{ WorkDir = $work }
    for ($i = 0; $i -lt $CheckArgs.Count; $i += 2) { $named[$CheckArgs[$i].TrimStart('-')] = $CheckArgs[$i + 1] }
    if ($Record) { $named['RecordPending'] = $true }
    $global:LASTEXITCODE = 0
    $out = & $script @named *>&1 | Out-String
    return [pscustomobject]@{ Code = $LASTEXITCODE; Out = $out }
}

function Invoke-ChildCheck {
    param([string[]] $CheckArgs)
    $out = & $pwshExe -NoProfile -File $script @CheckArgs -WorkDir $work 2>&1 | Out-String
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

try {
    Assert-Case 'C1 -Help exits 0 (child process)' {
        & $pwshExe -NoProfile -File $script -Help 2>&1 | Out-Null
        if ($LASTEXITCODE -ne 0) { return "expected 0, got $LASTEXITCODE" }
    }

    Assert-Case 'C2 the same required set exits 0 and prints both sets' {
        $n = New-Fixture 'c2/new.txt' (New-BadgingText -Lines $baseLines)
        $r = Invoke-Check @('-BadgingFile', $n, '-PreviousBadgingFile', $previous)
        if ($r.Code -ne 0) { return "expected 0, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch 'new required set: android\.hardware\.faketouch, android\.hardware\.touchscreen') { return "the new set is not printed: $($r.Out)" }
        if ($r.Out -notmatch 'previous .*versionCode 261000200') { return "the previous versionCode is not printed: $($r.Out)" }
    }

    Assert-Case 'C3 a newly required implied feature exits 1 and names its trigger (child process)' {
        $lines = $baseLines + @(
            "uses-feature: name='android.hardware.screen.portrait'"
            "uses-implied-feature: name='android.hardware.screen.portrait' reason='one or more activities have specified a portrait orientation'"
        )
        $n = New-Fixture 'c3/new.txt' (New-BadgingText -Lines $lines)
        $r = Invoke-ChildCheck @('-BadgingFile', $n, '-PreviousBadgingFile', $previous)
        if ($r.Code -ne 1) { return "expected 1, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch "'android\.hardware\.screen\.portrait' is newly required \(implied: one or more activities have specified a portrait orientation\)") { return "the trigger is not named: $($r.Out)" }
        if ($r.Out -notmatch 'assert-required-features-vs-previous: FAIL \(1 newly required') { return "no FAIL verdict: $($r.Out)" }
    }

    Assert-Case 'C4 a newly required explicit feature in the older bare form exits 1' {
        $n = New-Fixture 'c4/new.txt' (New-BadgingText -Lines ($baseLines + @("uses-feature:'android.hardware.nfc'")))
        $r = Invoke-Check @('-BadgingFile', $n, '-PreviousBadgingFile', $previous)
        if ($r.Code -ne 1) { return "expected 1, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch "'android\.hardware\.nfc' is newly required \(declared in the manifest") { return "the explicit feature is not named: $($r.Out)" }
    }

    Assert-Case 'C5 a feature moved from not-required to required exits 1' {
        $lines = @($baseLines | Where-Object { $_ -notmatch 'camera' }) + @("uses-feature: name='android.hardware.camera'")
        $n = New-Fixture 'c5/new.txt' (New-BadgingText -Lines $lines)
        $r = Invoke-Check @('-BadgingFile', $n, '-PreviousBadgingFile', $previous)
        if ($r.Code -ne 1) { return "expected 1, got $($r.Code): $($r.Out)" }
    }

    Assert-Case 'C6 a feature no longer required exits 0 and is reported as information' {
        $lines = @($baseLines | Where-Object { $_ -notmatch 'touchscreen' }) + @("uses-feature: name='android.hardware.touchscreen' required='false'")
        $n = New-Fixture 'c6/new.txt' (New-BadgingText -Lines $lines)
        $r = Invoke-Check @('-BadgingFile', $n, '-PreviousBadgingFile', $previous)
        if ($r.Code -ne 0) { return "expected 0, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch "info 'android\.hardware\.touchscreen' is no longer required") { return "the removal is not reported: $($r.Out)" }
    }

    Assert-Case 'C7 a dump that is not badging output exits 2' {
        $n = New-Fixture 'c7/new.txt' "ERROR: dump failed`nuses-feature: name='android.hardware.wifi'"
        $r = Invoke-Check @('-BadgingFile', $n, '-PreviousBadgingFile', $previous)
        if ($r.Code -ne 2) { return "expected 2, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch 'COULD NOT VERIFY \(no package: line') { return "the reason is not named: $($r.Out)" }
    }

    Assert-Case 'C8 a missing badging file exits 2' {
        $r = Invoke-Check @('-BadgingFile', (Join-Path $root 'absent.txt'), '-PreviousBadgingFile', $previous)
        if ($r.Code -ne 2) { return "expected 2, got $($r.Code): $($r.Out)" }
    }

    Assert-Case 'C9 the previous release folder holds no snapshot: exit 2 naming it, no older fallback' {
        $archive = Join-Path $root 'c9/archive'
        New-Fixture 'c9/archive/260900100/required-features.txt' (New-BadgingText -VersionCode '260900100' -Lines $baseLines) | Out-Null
        New-Fixture 'c9/archive/261000200/fgs-types.json' '{}' | Out-Null
        # The judged build's own folder, retained before the Play commit, is never its baseline.
        New-Fixture 'c9/archive/261100300/required-features.txt' (New-BadgingText -Lines $baseLines) | Out-Null
        $n = New-Fixture 'c9/new.txt' (New-BadgingText -Lines $baseLines)
        $r = Invoke-Check @('-BadgingFile', $n, '-ArchiveRoot', $archive)
        if ($r.Code -ne 2) { return "expected 2, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch '261000200 holds no required-features\.txt') { return "the previous release folder and its missing snapshot are not named: $($r.Out)" }
    }

    Assert-Case 'C10 no production-confirmed folder below the judged code exits 2' {
        $archive = Join-Path $root 'c10/archive'
        New-Fixture 'c10/archive/261000100/standard-deobfuscation.zip' 'payload' | Out-Null
        New-Fixture 'c10/archive/261100300/required-features.txt' (New-BadgingText -Lines $baseLines) | Out-Null
        $n = New-Fixture 'c10/new.txt' (New-BadgingText -Lines $baseLines)
        $r = Invoke-Check @('-BadgingFile', $n, '-ArchiveRoot', $archive)
        if ($r.Code -ne 2) { return "expected 2, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch 'no production-confirmed release folder below versionCode 261100300') { return "the reason is not named: $($r.Out)" }
    }

    Assert-Case 'C11 a previous bundle that does not exist exits 2' {
        $n = New-Fixture 'c11/new.txt' (New-BadgingText -Lines $baseLines)
        $r = Invoke-Check @('-BadgingFile', $n, '-Previous', (Join-Path $root 'absent.aab'))
        if ($r.Code -ne 2) { return "expected 2, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch 'previous bundle not found') { return "the reason is not named: $($r.Out)" }
    }

    Assert-Case 'C12 a bundle with an absent aapt2 exits 2 naming aapt2 before any tool runs' {
        $aab = New-Fixture 'c12/new.aab' 'not a bundle'
        $jar = New-Fixture 'c12/bundletool.jar' 'not a jar'
        $r = Invoke-Check @('-Bundle', $aab, '-PreviousBadgingFile', $previous, '-Bundletool', $jar, '-Aapt2', (Join-Path $root 'absent/aapt2.exe'))
        if ($r.Code -ne 2) { return "expected 2, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch 'COULD NOT VERIFY \(aapt2 not found') { return "aapt2 is not named: $($r.Out)" }
    }

    Assert-Case 'C13 a bundle with an absent bundletool exits 2 naming bundletool' {
        $aab = New-Fixture 'c13/new.aab' 'not a bundle'
        $aapt = New-Fixture 'c13/aapt2.exe' 'not an exe'
        $r = Invoke-Check @('-Bundle', $aab, '-PreviousBadgingFile', $previous, '-Aapt2', $aapt, '-Bundletool', (Join-Path $root 'absent/bundletool.jar'))
        if ($r.Code -ne 2) { return "expected 2, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch 'COULD NOT VERIFY \(bundletool not found') { return "bundletool is not named: $($r.Out)" }
    }

    Assert-Case 'C14 the newest confirmed snapshot is the baseline; unmarked and pending folders are passed over' {
        $archive = Join-Path $root 'c14/archive'
        New-Fixture 'c14/archive/261000200/required-features.txt' (New-BadgingText -VersionCode '261000200' -Lines $baseLines) | Out-Null
        New-Fixture 'c14/archive/261000500/wear-deobfuscation.zip' 'watch only' | Out-Null
        New-Fixture 'c14/archive/261000900/required-features.pending.txt' (New-BadgingText -VersionCode '261000900' -Lines $baseLines) | Out-Null
        $n = New-Fixture 'c14/new.txt' (New-BadgingText -Lines $baseLines)
        $r = Invoke-Check @('-BadgingFile', $n, '-ArchiveRoot', $archive)
        if ($r.Code -ne 0) { return "expected 0, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch 'previous .*versionCode 261000200') { return "the wrong baseline was taken: $($r.Out)" }
        if ($r.Out -notmatch 'unconfirmed snapshot\(s\) of versionCode 261000900 ignored') { return "the pending snapshot is not named: $($r.Out)" }
    }

    # A zip fixture with the given entry names, and an aapt2 stub that records what convert received.
    function New-BundleFixture {
        param([string] $Name, [string[]] $Entries)
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $path = New-Fixture $Name ''
        Remove-FmsFileDoItem -Path $path -Permanent
        $zip = [System.IO.Compression.ZipFile]::Open($path, [System.IO.Compression.ZipArchiveMode]::Create)
        try {
            foreach ($entryName in $Entries) {
                $writer = [System.IO.StreamWriter]::new($zip.CreateEntry($entryName).Open())
                try { $writer.Write("content of $entryName") } finally { $writer.Dispose() }
            }
        }
        finally { $zip.Dispose() }
        return $path
    }
    $stubDump = New-Fixture 'stub/dump.txt' (New-BadgingText -Lines $baseLines)
    $seenProto = Join-Path $root 'stub/seen-proto.zip'
    $stubAapt = New-Fixture 'stub/aapt2.ps1' @"
if (`$args[0] -eq 'convert') {
    Copy-Item -LiteralPath `$args[5] -Destination '$seenProto' -Force
    Copy-Item -LiteralPath `$args[5] -Destination `$args[4] -Force
    exit 0
}
Get-Content -LiteralPath '$stubDump'
exit 0
"@

    Assert-Case 'C15 a base-only bundle is read through aapt2 alone from its manifest, table, res/ and lib/' {
        $aab = New-BundleFixture 'c15/new.aab' @('base/manifest/AndroidManifest.xml', 'base/resources.pb', 'base/res/layout/a.xml', 'base/lib/arm64-v8a/liba.so', 'base/dex/classes.dex', 'BundleConfig.pb')
        $r = Invoke-Check @('-Bundle', $aab, '-PreviousBadgingFile', $previous, '-Aapt2', $stubAapt)
        if ($r.Code -ne 0) { return "expected 0, got $($r.Code): $($r.Out)" }
        $zip = [System.IO.Compression.ZipFile]::OpenRead($seenProto)
        try { $names = @($zip.Entries | ForEach-Object { $_.FullName } | Sort-Object) -join ',' } finally { $zip.Dispose() }
        if ($names -cne 'AndroidManifest.xml,lib/arm64-v8a/liba.so,res/layout/a.xml,resources.pb') { return "wrong proto APK entries: $names" }
    }

    Assert-Case 'C16 a multi-module bundle with no bundletool exits 2 naming its modules' {
        $aab = New-BundleFixture 'c16/new.aab' @('base/manifest/AndroidManifest.xml', 'extra/manifest/AndroidManifest.xml')
        $savedPath = $env:PATH
        $env:PATH = Join-Path $root 'stub'
        try { $r = Invoke-Check @('-Bundle', $aab, '-PreviousBadgingFile', $previous, '-Aapt2', $stubAapt) }
        finally { $env:PATH = $savedPath }
        if ($r.Code -ne 2) { return "expected 2, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch 'holds modules base, extra, which needs bundletool') { return "the modules are not named: $($r.Out)" }
    }

    Assert-Case 'C17 a file that is not a bundle exits 2' {
        $aab = New-Fixture 'c17/new.aab' 'not a bundle'
        $r = Invoke-Check @('-Bundle', $aab, '-PreviousBadgingFile', $previous, '-Aapt2', $stubAapt)
        if ($r.Code -ne 2) { return "expected 2, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch 'not a readable bundle') { return "the reason is not named: $($r.Out)" }
    }

    Assert-Case 'C18 -SnapshotTo writes the badging and compares nothing; unreadable input writes nothing' {
        $n = New-Fixture 'c18/new.txt' (New-BadgingText -Lines $baseLines)
        $target = Join-Path $root 'c18/out/required-features.txt'
        $r = Invoke-Check @('-BadgingFile', $n, '-SnapshotTo', $target, '-ArchiveRoot', (Join-Path $root 'absent-archive'))
        if ($r.Code -ne 0) { return "expected 0, got $($r.Code): $($r.Out)" }
        if ((Read-FmsFileDoText ($target)) -cne (Read-FmsFileDoText ($n))) { return 'the snapshot differs from the badging text' }
        $bad = New-Fixture 'c18/bad.txt' 'ERROR: dump failed'
        $refused = Join-Path $root 'c18/refused.txt'
        $r = Invoke-Check @('-BadgingFile', $bad, '-SnapshotTo', $refused)
        if ($r.Code -ne 2) { return "expected 2, got $($r.Code): $($r.Out)" }
        if (Test-FmsFileDoPath -LiteralPath $refused) { return 'a snapshot was written from unreadable input' }
    }

    # The watch app shares the phone's package; both watch artifacts require type.watch.
    $watchLines = @("uses-feature: name='android.hardware.type.watch'")
    $facePackage = 'com.sza.fastmediasorter.watchface'
    $wearText = New-BadgingText -Lines $watchLines
    $faceText = New-BadgingText -Lines $watchLines -Package $facePackage

    Assert-Case 'C19 each watch artifact is compared with its own confirmed snapshot only' {
        $archive = Join-Path $root 'c19/archive'
        New-Fixture 'c19/archive/261000107/required-features.wear.txt' (New-BadgingText -VersionCode '261000107' -Lines $watchLines) | Out-Null
        New-Fixture 'c19/archive/261000107/required-features.watchface.txt' (New-BadgingText -VersionCode '261000107' -Lines $watchLines -Package $facePackage) | Out-Null
        # A later phone release and a later face-only snapshot are not the watch app's baseline.
        New-Fixture 'c19/archive/261000300/required-features.txt' (New-BadgingText -VersionCode '261000300' -Lines $baseLines) | Out-Null
        New-Fixture 'c19/archive/261000400/fgs-types.json' '{}' | Out-Null
        New-Fixture 'c19/archive/261000507/required-features.watchface.txt' (New-BadgingText -VersionCode '261000507' -Lines $watchLines -Package $facePackage) | Out-Null
        $r = Invoke-Check @('-Artifact', 'wear', '-BadgingFile', (New-Fixture 'c19/wear.txt' $wearText), '-ArchiveRoot', $archive)
        if ($r.Code -ne 0) { return "wear: expected 0, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch 'previous com\.sza\.fastmediasorter versionCode 261000107') { return "wear: wrong baseline: $($r.Out)" }
        $r = Invoke-Check @('-Artifact', 'watchface', '-BadgingFile', (New-Fixture 'c19/face.txt' $faceText), '-ArchiveRoot', $archive)
        if ($r.Code -ne 0) { return "face: expected 0, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch 'versionCode 261000507') { return "face: wrong baseline: $($r.Out)" }
    }

    Assert-Case 'C20 a feature newly required by the face exits 1 and records nothing' {
        $archive = Join-Path $root 'c20/archive'
        New-Fixture 'c20/archive/261000107/required-features.watchface.txt' (New-BadgingText -VersionCode '261000107' -Lines $watchLines -Package $facePackage) | Out-Null
        $n = New-Fixture 'c20/new.txt' (New-BadgingText -Lines ($watchLines + @("uses-feature: name='android.hardware.wifi'")) -Package $facePackage)
        $r = Invoke-Check @('-Artifact', 'watchface', '-BadgingFile', $n, '-ArchiveRoot', $archive) -Record
        if ($r.Code -ne 1) { return "expected 1, got $($r.Code): $($r.Out)" }
        if (Test-FmsFileDoPath -LiteralPath (Join-Path $archive '261100300')) { return 'a refused bundle left a snapshot' }
    }

    Assert-Case 'C21 a bundle that is not the declared watch artifact exits 2' {
        $phone = New-Fixture 'c21/phone.txt' (New-BadgingText -Lines $baseLines)
        $wear = New-Fixture 'c21/wear.txt' $wearText
        $face = New-Fixture 'c21/face.txt' $faceText
        foreach ($pair in @(@('wear', $phone), @('wear', $face), @('watchface', $wear))) {
            $r = Invoke-Check @('-Artifact', $pair[0], '-BadgingFile', $pair[1], '-PreviousBadgingFile', $previous)
            if ($r.Code -ne 2 -or $r.Out -notmatch "not the $($pair[0]) bundle") { return "$($pair[0]) with $($pair[1]): got $($r.Code): $($r.Out)" }
        }
    }

    Assert-Case 'C22 a watch artifact with no confirmed snapshot exits 2 and names the pending one' {
        $archive = Join-Path $root 'c22/archive'
        New-Fixture 'c22/archive/261000300/required-features.txt' (New-BadgingText -VersionCode '261000300' -Lines $baseLines) | Out-Null
        New-Fixture 'c22/archive/261000507/required-features.wear.pending.txt' (New-BadgingText -VersionCode '261000507' -Lines $watchLines) | Out-Null
        $r = Invoke-Check @('-Artifact', 'wear', '-BadgingFile', (New-Fixture 'c22/new.txt' $wearText), '-ArchiveRoot', $archive)
        if ($r.Code -ne 2) { return "expected 2, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch '261000507 ignored .*-Artifact wear') { return "the pending snapshot is not named: $($r.Out)" }
        if ($r.Out -notmatch 'seed required-features\.wear\.txt') { return "the way out is not named: $($r.Out)" }
    }

    Assert-Case 'C23 a previous release of another package exits 2' {
        $n = New-Fixture 'c23/new.txt' (New-BadgingText -Lines $baseLines -Package 'com.sza.other')
        $r = Invoke-Check @('-BadgingFile', $n, '-PreviousBadgingFile', $previous)
        if ($r.Code -ne 2) { return "expected 2, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch 'another package') { return "the reason is not named: $($r.Out)" }
    }

    Assert-Case 'C24 -RecordPending writes the passed badging once; a confirmed snapshot is left alone' {
        $archive = Join-Path $root 'c24/archive'
        New-Fixture 'c24/archive/261000107/required-features.wear.txt' (New-BadgingText -VersionCode '261000107' -Lines $watchLines) | Out-Null
        $n = New-Fixture 'c24/new.txt' $wearText
        $checkArgs = @('-Artifact', 'wear', '-BadgingFile', $n, '-ArchiveRoot', $archive)
        $r = Invoke-Check $checkArgs -Record
        if ($r.Code -ne 0) { return "expected 0, got $($r.Code): $($r.Out)" }
        $pending = Join-Path $archive '261100300/required-features.wear.pending.txt'
        if ((Read-FmsFileDoText ($pending)) -cne $wearText) { return 'the pending snapshot is not the judged badging' }
        Move-FmsFileDoItem -Source $pending -Destination (Join-Path $archive '261100300/required-features.wear.txt') -Permanent -NoUndo
        $r = Invoke-Check $checkArgs -Record
        if ($r.Code -ne 0) { return "re-run expected 0, got $($r.Code): $($r.Out)" }
        if (Test-FmsFileDoPath -LiteralPath $pending) { return 'a pending file was written beside the confirmed one' }
    }

    $abiLines = $baseLines + @("native-code: 'arm64-v8a' 'armeabi-v7a'", "alt-native-code: 'x86_64'")
    $abiPrevious = New-Fixture 'abi-previous.txt' (New-BadgingText -VersionCode '261000200' -Lines $abiLines)

    Assert-Case 'C25 a raised minSdk exits 1 naming both values; a lowered one is information (child process for the fail)' {
        $n = New-Fixture 'c25/raised.txt' (New-BadgingText -Lines $baseLines -SdkLine "minSdkVersion:'28'")
        $r = Invoke-ChildCheck @('-BadgingFile', $n, '-PreviousBadgingFile', $previous)
        if ($r.Code -ne 1) { return "raised: expected 1, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch 'minSdk raised from 26 to 28' -or $r.Out -notmatch 'FAIL \(minSdk raised 26 -> 28\)') { return "raised: not named: $($r.Out)" }
        $n = New-Fixture 'c25/lowered.txt' (New-BadgingText -Lines $baseLines -SdkLine "minSdkVersion:'24'")
        $r = Invoke-Check @('-BadgingFile', $n, '-PreviousBadgingFile', $previous)
        if ($r.Code -ne 0) { return "lowered: expected 0, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch 'info minSdk lowered from 26 to 24') { return "lowered: not reported: $($r.Out)" }
    }

    Assert-Case 'C26 a dropped ABI exits 1; an added ABI and dropping native code altogether are information' {
        $n = New-Fixture 'c26/dropped.txt' (New-BadgingText -Lines ($baseLines + @("native-code: 'arm64-v8a' 'armeabi-v7a'")))
        $r = Invoke-Check @('-BadgingFile', $n, '-PreviousBadgingFile', $abiPrevious)
        if ($r.Code -ne 1) { return "dropped: expected 1, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch "ABI 'x86_64' shipped by the previous release is missing" -or $r.Out -notmatch 'FAIL \(1 dropped ABI\(s\): x86_64\)') { return "dropped: not named: $($r.Out)" }
        $n = New-Fixture 'c26/added.txt' (New-BadgingText -Lines ($abiLines + @("alt-native-code: 'x86'")))
        $r = Invoke-Check @('-BadgingFile', $n, '-PreviousBadgingFile', $abiPrevious)
        if ($r.Code -ne 0) { return "added: expected 0, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch "info ABI 'x86' is new" -or $r.Out -notmatch 'previous ABIs: arm64-v8a, armeabi-v7a, x86_64') { return "added: not reported: $($r.Out)" }
        $n = New-Fixture 'c26/none.txt' (New-BadgingText -Lines $baseLines)
        $r = Invoke-Check @('-BadgingFile', $n, '-PreviousBadgingFile', $abiPrevious)
        if ($r.Code -ne 0) { return "none: expected 0, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch 'ships no native code - it installs on every ABI') { return "none: not reported: $($r.Out)" }
    }

    Assert-Case 'C27 a previous dump with no native code against a bundle with some exits 2 naming the re-seed; a FAIL still wins' {
        $n = New-Fixture 'c27/new.txt' (New-BadgingText -Lines $abiLines)
        $r = Invoke-Check @('-BadgingFile', $n, '-PreviousBadgingFile', $previous)
        if ($r.Code -ne 2) { return "expected 2, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch 'previous dump names no native code .*-SnapshotTo') { return "the re-seed is not named: $($r.Out)" }
        $n = New-Fixture 'c27/raised.txt' (New-BadgingText -Lines $abiLines -SdkLine "sdkVersion:'30'")
        $r = Invoke-Check @('-BadgingFile', $n, '-PreviousBadgingFile', $previous)
        if ($r.Code -ne 1) { return "with a raised minSdk: expected 1, got $($r.Code): $($r.Out)" }
    }

    Assert-Case 'C28 a dump with no min SDK line exits 2' {
        $n = New-Fixture 'c28/new.txt' (New-BadgingText -Lines $baseLines -SdkLine "targetSdkVersion:'37'")
        $r = Invoke-Check @('-BadgingFile', $n, '-PreviousBadgingFile', $previous)
        if ($r.Code -ne 2) { return "expected 2, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch 'no minSdkVersion: or sdkVersion: line') { return "the reason is not named: $($r.Out)" }
    }

    $legacyText = New-BadgingText -VersionCode '26110030' -Lines $baseLines -SdkLine "sdkVersion:'24'"
    Assert-Case 'C29 the legacy bundle is compared with the previous legacy release, never the phone one' {
        $archive = Join-Path $root 'c29/archive'
        New-Fixture 'c29/archive/26100020/required-features.legacy.txt' (New-BadgingText -VersionCode '26100020' -Lines $baseLines -SdkLine "sdkVersion:'24'") | Out-Null
        New-Fixture 'c29/archive/261000200/required-features.txt' (New-BadgingText -VersionCode '261000200' -Lines $baseLines) | Out-Null
        $r = Invoke-Check @('-Artifact', 'legacy', '-BadgingFile', (New-Fixture 'c29/new.txt' $legacyText), '-ArchiveRoot', $archive)
        if ($r.Code -ne 0) { return "expected 0, got $($r.Code): $($r.Out)" }
        if ($r.Out -notmatch 'previous com\.sza\.fastmediasorter versionCode 26100020') { return "another baseline was read: $($r.Out)" }
        $r = Invoke-Check @('-BadgingFile', (New-Fixture 'c29/phone.txt' (New-BadgingText -Lines $baseLines)), '-ArchiveRoot', $archive)
        if ($r.Code -ne 0 -or $r.Out -notmatch 'versionCode 261000200') { return "the phone read a legacy baseline: $($r.Out)" }
    }

    Assert-Case 'C30 a bundle or a baseline of the other phone family exits 2' {
        $legacy = New-Fixture 'c30/legacy.txt' $legacyText
        $phone = New-Fixture 'c30/phone.txt' (New-BadgingText -Lines $baseLines)
        foreach ($case in @(
                @('phone', $legacy, $previous, 'not the phone bundle'),
                @('legacy', $phone, $legacy, 'not the legacy bundle'),
                @('legacy', $legacy, $previous, 'another family'),
                @('phone', $phone, $legacy, 'another family'))) {
            $r = Invoke-Check @('-Artifact', $case[0], '-BadgingFile', $case[1], '-PreviousBadgingFile', $case[2])
            if ($r.Code -ne 2 -or $r.Out -notmatch $case[3]) { return "$($case[0]) / $($case[3]): got $($r.Code): $($r.Out)" }
        }
    }

    Assert-Case 'C31 the first legacy release names its missing baseline; -SnapshotTo seeds it; a missing bundle exits 2' {
        $archive = Join-Path $root 'c31/archive'
        New-Fixture 'c31/archive/261000200/required-features.txt' (New-BadgingText -VersionCode '261000200' -Lines $baseLines) | Out-Null
        $n = New-Fixture 'c31/new.txt' $legacyText
        $r = Invoke-Check @('-Artifact', 'legacy', '-BadgingFile', $n, '-ArchiveRoot', $archive)
        if ($r.Code -ne 2 -or $r.Out -notmatch 'seed required-features\.legacy\.txt') { return "expected 2 with the seed hint, got $($r.Code): $($r.Out)" }
        $probe = New-Fixture 'c31/probe.txt' (New-BadgingText -VersionCode '26100020' -Lines $baseLines -SdkLine "sdkVersion:'24'")
        $r = Invoke-Check @('-Artifact', 'legacy', '-BadgingFile', $probe, '-SnapshotTo', (Join-Path $archive '26100020/required-features.legacy.txt'))
        if ($r.Code -ne 0) { return "the seed was refused: $($r.Out)" }
        $r = Invoke-Check @('-Artifact', 'legacy', '-BadgingFile', $n, '-ArchiveRoot', $archive)
        if ($r.Code -ne 0) { return "after the seed expected 0, got $($r.Code): $($r.Out)" }
        $r = Invoke-Check @('-Artifact', 'legacy', '-Bundle', (Join-Path $root 'c31/absent.aab'), '-ArchiveRoot', $archive)
        if ($r.Code -ne 2) { return "a missing legacy bundle: expected 2, got $($r.Code): $($r.Out)" }
    }
}
finally {
    Remove-FmsFileDoItem -Path $root -Permanent -IgnoreErrors
}

if ($script:failures -gt 0) {
    Write-Host "assert-required-features-vs-previous.tests: FAIL (run=$script:caseCount skipped=0)" -ForegroundColor Red
    exit 1
}
Write-Host "assert-required-features-vs-previous.tests: PASS (run=$script:caseCount skipped=0)" -ForegroundColor Green
exit 0
