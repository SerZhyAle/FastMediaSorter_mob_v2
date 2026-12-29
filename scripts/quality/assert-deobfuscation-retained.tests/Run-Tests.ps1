#requires -Version 7.0
<#
.SYNOPSIS
    S4956 contract suite for the watch path of the deobfuscation retention gate.

# Subject: scripts/quality/assert-deobfuscation-retained.ps1

.DESCRIPTION
    Hermetic: every case works in a per-run temp directory, passes -ArchiveRoot explicitly and
    names the judged release through -WearVersionCode or -TracksFile, so no case reaches Google
    Play or the real archive. The stored payload is written by the real
    scripts/release/retain-deobfuscation.ps1 from a three-line mapping.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/run-script-suites.ps1 -ChangedFiles "scripts/quality/assert-deobfuscation-retained.ps1"

.NOTES
    Exit codes:
      0 - every case passed.
      1 - at least one case failed.
#>
$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)

$repoRoot = Split-Path -Parent (Split-Path -Parent (Split-Path -Parent $PSScriptRoot))
$gate = Join-Path $repoRoot 'scripts/quality/assert-deobfuscation-retained.ps1'
$retain = Join-Path $repoRoot 'scripts/release/retain-deobfuscation.ps1'
foreach ($required in @($gate, $retain)) {
    if (-not (Test-FmsFileDoPath -LiteralPath $required)) {
        Write-Host "FAIL | not found: $required" -ForegroundColor Red
        exit 1
    }
}

$script:passed = 0
$script:failed = 0

function Assert-Gate {
    param([string]$Label, [int]$Expected, [string[]]$Arguments, [string]$Match)
    $output = & pwsh -NoProfile -File $gate @Arguments 2>&1 | Out-String
    $actual = $LASTEXITCODE
    if ($actual -eq $Expected -and (-not $Match -or $output -match $Match)) {
        Write-Host "PASS | $Label"
        $script:passed++
        return
    }
    Write-Host "FAIL | $Label" -ForegroundColor Red
    Write-Host "     | expected: exit $Expected $Match | actual: exit $actual" -ForegroundColor Red
    Write-Host $output
    $script:failed++
}

$scratch = Join-Path ([System.IO.Path]::GetTempPath()) ('s4956-retention-' + [guid]::NewGuid().ToString('N'))
$archive = Join-Path $scratch 'archive'
New-FmsFileDoItem -ItemType Directory -Path $archive -Force | Out-Null

try {
    $mapping = Join-Path $scratch 'mapping.txt'
    Set-FmsFileDoContent -LiteralPath $mapping -Value "com.example.Watch -> a:`n    void run() -> a"
    $null = & pwsh -NoProfile -File $retain -Variant wear -VersionCode 261030807 -VersionName '2.61.0308.071' `
        -Mapping $mapping -ArchiveRoot $archive 2>&1
    if ($LASTEXITCODE -ne 0) {
        Write-Host "FAIL | fixture: retain-deobfuscation.ps1 exited $LASTEXITCODE" -ForegroundColor Red
        exit 1
    }

    $tracks = Join-Path $scratch 'tracks.json'
    Set-FmsFileDoContent -LiteralPath $tracks -Value '{"wear_production":{"version_code":261030807,"version_name":"2.61.0308.071"}}'
    $unretained = Join-Path $scratch 'tracks-unretained.json'
    Set-FmsFileDoContent -LiteralPath $unretained -Value '{"wear_production":{"version_code":261030909,"version_name":"2.61.0309.095"}}'
    $none = Join-Path $scratch 'tracks-none.json'
    Set-FmsFileDoContent -LiteralPath $none -Value '{"wear_production":null}'
    $garbled = Join-Path $scratch 'tracks-garbled.json'
    Set-FmsFileDoContent -LiteralPath $garbled -Value 'not json'

    Assert-Gate -Label 'the published release is retained: exit 0' -Expected 0 -Match 'PASS - watch release 2\.61\.0308\.071' `
        -Arguments @('-Watch', '-TracksFile', $tracks, '-ArchiveRoot', $archive)
    Assert-Gate -Label 'the published release is not retained: exit 1 with the repair command' -Expected 1 `
        -Match 'retain-deobfuscation\.ps1 -Variant wear -VersionCode 261030909' `
        -Arguments @('-Watch', '-TracksFile', $unretained, '-ArchiveRoot', $archive)
    Assert-Gate -Label 'no completed watch release: exit 2' -Expected 2 -Match 'COULD NOT VERIFY' `
        -Arguments @('-Watch', '-TracksFile', $none, '-ArchiveRoot', $archive)
    Assert-Gate -Label 'unreadable track state: exit 2' -Expected 2 -Match 'COULD NOT VERIFY' `
        -Arguments @('-Watch', '-TracksFile', $garbled, '-ArchiveRoot', $archive)
    Assert-Gate -Label 'unreachable archive: exit 2' -Expected 2 -Match 'COULD NOT VERIFY' `
        -Arguments @('-Watch', '-TracksFile', $tracks, '-ArchiveRoot', (Join-Path $scratch 'no-such-archive'))
    Assert-Gate -Label '-VersionName with -Watch is refused: exit 2' -Expected 2 -Match 'takes no -VersionName' `
        -Arguments @('-Watch', '-VersionName', '2.61.0308.071', '-ArchiveRoot', $archive)
    Assert-Gate -Label 'a code older than the baseline passes' -Expected 0 -Match 'predates the retention baseline' `
        -Arguments @('-Watch', '-WearVersionCode', '26082501', '-ArchiveRoot', $archive)

    # 2027-01-02 03:15 - a release of the paired era: standard 270102031, legacy 27010203.
    $paired = '2.70.1020.315'
    $retainPhone = {
        param([string]$Variant, [string]$Code)
        $null = & pwsh -NoProfile -File $retain -Variant $Variant -VersionCode $Code -VersionName $paired `
            -Mapping $mapping -ArchiveRoot $archive 2>&1
        if ($LASTEXITCODE -ne 0) { Write-Host "FAIL | fixture: retaining $Variant exited $LASTEXITCODE" -ForegroundColor Red; exit 1 }
    }
    & $retainPhone 'standard' '270102031'
    Assert-Gate -Label 'a paired release without its legacy payload: exit 1 with the bundle repair command' -Expected 1 `
        -Match 'retain-deobfuscation\.ps1 -Variant legacy -VersionCode 27010203 .*-Bundle' `
        -Arguments @('-VersionName', $paired, '-ArchiveRoot', $archive)
    & $retainPhone 'legacy' '27010203'
    Assert-Gate -Label 'a paired release with both payloads: exit 0' -Expected 0 -Match 'verified for: standard, legacy' `
        -Arguments @('-VersionName', $paired, '-ArchiveRoot', $archive)
    $null = & pwsh -NoProfile -File $retain -Variant wear -VersionCode 270103047 -VersionName '2.70.1030.415' `
        -Mapping $mapping -ArchiveRoot $archive 2>&1
    Assert-Gate -Label 'a watch-only release of the paired era needs no phone payload: exit 0' -Expected 0 -Match 'verified for: wear' `
        -Arguments @('-VersionName', '2.70.1030.415', '-ArchiveRoot', $archive)

    # Last: it damages the stored payload the cases above read.
    Set-FmsFileDoContent -LiteralPath (Join-Path $archive '261030807/wear-deobfuscation.zip') -Value 'damaged'
    Assert-Gate -Label 'a damaged payload: exit 1' -Expected 1 -Match 'payload-unreadable' `
        -Arguments @('-Watch', '-WearVersionCode', '261030807', '-ArchiveRoot', $archive)
}
finally {
    Remove-FmsFileDoItem -Path $scratch -Permanent -IgnoreErrors
}

Write-Host ""
Write-Host "assert-deobfuscation-retained.tests: $(if ($script:failed -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($script:passed + $script:failed) skipped=0)"
if ($script:failed -gt 0) { exit 1 }
exit 0
