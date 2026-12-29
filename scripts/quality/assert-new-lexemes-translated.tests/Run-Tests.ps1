#requires -Version 7.0
<#
.SYNOPSIS
    Regression tests for module-isolated new-lexeme remedy artifacts (S2362).

.NOTES
    Exit codes:
      0 - every case passed
      1 - at least one case failed
#>
[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; Set-Alias -Name Get-FmsFileDoItemFact -Value Get-Item; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..')).Path
$sandbox = Join-Path $repoRoot 'temp/S2362/assert-new-lexemes-translated-tests'
if (Test-FmsFileDoPath -LiteralPath $sandbox) {
    Remove-FmsFileDoItem -Path $sandbox -Permanent
}

$qualityDir = Join-Path $sandbox 'scripts/quality'
$libDir = Join-Path $qualityDir 'lib'
$utilsDir = Join-Path $sandbox 'scripts/utils'
New-FmsFileDoItem -ItemType Directory -Path $libDir, $utilsDir -Force | Out-Null

Copy-FmsFileDoItem -Source (Join-Path $repoRoot 'scripts/quality/assert-new-lexemes-translated.ps1') -Destination $qualityDir -Replace -Permanent
Copy-FmsFileDoItem -Source (Join-Path $repoRoot 'scripts/utils/filedo-cli.ps1') -Destination $utilsDir -Replace -Permanent
Copy-FmsFileDoItem -Source (Join-Path $repoRoot 'scripts/quality/lib/locale-fingerprints.ps1') -Destination $libDir -Replace -Permanent

$fakeProducer = @'
[CmdletBinding()]
param(
    [string]$Module,
    [string[]]$SourceSet,
    [string]$BaselinePath,
    [string]$FingerprintsPath,
    [string]$OutDir,
    [switch]$Quiet
)

New-Item -ItemType Directory -Path $OutDir -Force | Out-Null
$utf8 = [System.Text.UTF8Encoding]::new($false)
$textPath = Join-Path $OutDir 'new_lexemes_en.txt'
$indexPath = Join-Path $OutDir 'new_lexemes_index.jsonl'
if ($Module -eq 'app_v2') {
    [System.IO.File]::WriteAllText($textPath, "Phone source text`n", $utf8)
    $record = '{"line":1,"set":"main","file":"strings.xml","kind":"string","key":"phone_only","slot":"","formats":"","en":"Phone source text"}'
    [System.IO.File]::WriteAllText($indexPath, "$record`n", $utf8)
    exit 3
}

[System.IO.File]::WriteAllText($textPath, '', $utf8)
[System.IO.File]::WriteAllText($indexPath, '', $utf8)
exit 0
'@
(Write-FmsFileDoText ((Join-Path $utilsDir 'list-new-lexemes.ps1')) ($fakeProducer) ([System.Text.UTF8Encoding]::new($false)))

$baseline = Join-Path $qualityDir 'locale-untranslated-baseline.txt'
$fingerprints = Join-Path $qualityDir 'locale-source-fingerprints.json'
(Write-FmsFileDoText ($baseline) ('') ([System.Text.UTF8Encoding]::new($false)))
(Write-FmsFileDoText ($fingerprints) ('') ([System.Text.UTF8Encoding]::new($false)))

$gate = Join-Path $qualityDir 'assert-new-lexemes-translated.ps1'
& pwsh -NoProfile -File $gate -Module app_v2 -BaselinePath $baseline -FingerprintsPath $fingerprints -Quiet
$phoneExit = $LASTEXITCODE
& pwsh -NoProfile -File $gate -Module wear -BaselinePath $baseline -FingerprintsPath $fingerprints -Quiet
$wearExit = $LASTEXITCODE
$explicitOut = Join-Path $sandbox 'explicit-output'
& pwsh -NoProfile -File $gate -Module app_v2 -BaselinePath $baseline -FingerprintsPath $fingerprints `
    -OutDir $explicitOut -Quiet
$explicitExit = $LASTEXITCODE

$phoneText = Join-Path $sandbox 'temp/S1627/app_v2/new_lexemes_en.txt'
$phoneIndex = Join-Path $sandbox 'temp/S1627/app_v2/new_lexemes_index.jsonl'
$wearText = Join-Path $sandbox 'temp/S1627/wear/new_lexemes_en.txt'
$wearIndex = Join-Path $sandbox 'temp/S1627/wear/new_lexemes_index.jsonl'

$failures = [System.Collections.Generic.List[string]]::new()
if ($phoneExit -ne 1) { $failures.Add("phone gate exit: expected 1, actual $phoneExit") }
if ($wearExit -ne 0) { $failures.Add("wear gate exit: expected 0, actual $wearExit") }
if ($explicitExit -ne 1) { $failures.Add("explicit output gate exit: expected 1, actual $explicitExit") }
if (-not (Test-FmsFileDoPath -LiteralPath $phoneText)) { $failures.Add("missing phone text artifact: $phoneText") }
if (-not (Test-FmsFileDoPath -LiteralPath $phoneIndex)) { $failures.Add("missing phone index artifact: $phoneIndex") }
if (-not (Test-FmsFileDoPath -LiteralPath $wearText)) { $failures.Add("missing wear text artifact: $wearText") }
if (-not (Test-FmsFileDoPath -LiteralPath $wearIndex)) { $failures.Add("missing wear index artifact: $wearIndex") }
if ((Test-FmsFileDoPath -LiteralPath $phoneText) -and (Get-FmsFileDoItemFact -LiteralPath $phoneText).Length -eq 0) {
    $failures.Add('the clean wear pass truncated the phone text artifact')
}
if ((Test-FmsFileDoPath -LiteralPath $phoneIndex) -and (Get-FmsFileDoItemFact -LiteralPath $phoneIndex).Length -eq 0) {
    $failures.Add('the clean wear pass truncated the phone index artifact')
}
if ((Test-FmsFileDoPath -LiteralPath $wearText) -and (Get-FmsFileDoItemFact -LiteralPath $wearText).Length -ne 0) {
    $failures.Add('the wear text artifact is not isolated and empty')
}
if (-not (Test-FmsFileDoPath -LiteralPath (Join-Path $explicitOut 'new_lexemes_en.txt'))) {
    $failures.Add('an explicit -OutDir was not preserved as the artifact directory')
}
if (Test-FmsFileDoPath -LiteralPath (Join-Path $explicitOut 'app_v2/new_lexemes_en.txt')) {
    $failures.Add('the module was incorrectly appended to an explicit -OutDir')
}

$producerSource = Get-FmsFileDoContent -LiteralPath (Join-Path $repoRoot 'scripts/utils/list-new-lexemes.ps1') -Raw
if ($producerSource -notmatch 'temp/S1627/\$Module') {
    $failures.Add('list-new-lexemes.ps1 does not module-qualify its default output directory')
}

if ($failures.Count -gt 0) {
    foreach ($failure in $failures) { Write-Host "FAIL: $failure" -ForegroundColor Red }
    exit 1
}

Write-Host 'assert-new-lexemes-translated tests: PASS - phone and wear remedy artifacts remain isolated.' -ForegroundColor Green
exit 0
