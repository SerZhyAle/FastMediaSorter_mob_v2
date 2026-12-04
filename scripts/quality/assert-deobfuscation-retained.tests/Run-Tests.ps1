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
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)

$repoRoot = Split-Path -Parent (Split-Path -Parent (Split-Path -Parent $PSScriptRoot))
$gate = Join-Path $repoRoot 'scripts/quality/assert-deobfuscation-retained.ps1'
$retain = Join-Path $repoRoot 'scripts/release/retain-deobfuscation.ps1'
foreach ($required in @($gate, $retain)) {
    if (-not (Test-Path -LiteralPath $required)) {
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
New-Item -ItemType Directory -Path $archive -Force | Out-Null

try {
    $mapping = Join-Path $scratch 'mapping.txt'
    Set-Content -LiteralPath $mapping -Value "com.example.Watch -> a:`n    void run() -> a"
    $null = & pwsh -NoProfile -File $retain -Variant wear -VersionCode 261030807 -VersionName '2.61.0308.071' `
        -Mapping $mapping -ArchiveRoot $archive 2>&1
    if ($LASTEXITCODE -ne 0) {
        Write-Host "FAIL | fixture: retain-deobfuscation.ps1 exited $LASTEXITCODE" -ForegroundColor Red
        exit 1
    }

    $tracks = Join-Path $scratch 'tracks.json'
    Set-Content -LiteralPath $tracks -Value '{"wear_production":{"version_code":261030807,"version_name":"2.61.0308.071"}}'
    $unretained = Join-Path $scratch 'tracks-unretained.json'
    Set-Content -LiteralPath $unretained -Value '{"wear_production":{"version_code":261030909,"version_name":"2.61.0309.095"}}'
    $none = Join-Path $scratch 'tracks-none.json'
    Set-Content -LiteralPath $none -Value '{"wear_production":null}'
    $garbled = Join-Path $scratch 'tracks-garbled.json'
    Set-Content -LiteralPath $garbled -Value 'not json'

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

    # Last: it damages the stored payload the cases above read.
    Set-Content -LiteralPath (Join-Path $archive '261030807/wear-deobfuscation.zip') -Value 'damaged'
    Assert-Gate -Label 'a damaged payload: exit 1' -Expected 1 -Match 'payload-unreadable' `
        -Arguments @('-Watch', '-WearVersionCode', '261030807', '-ArchiveRoot', $archive)
}
finally {
    Remove-Item -LiteralPath $scratch -Recurse -Force -ErrorAction SilentlyContinue
}

Write-Host ""
Write-Host "assert-deobfuscation-retained.tests: $(if ($script:failed -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($script:passed + $script:failed) skipped=0)"
if ($script:failed -gt 0) { exit 1 }
exit 0
