<#
.SYNOPSIS
    Contract tests for help-captures.ps1 (S5176, CONTEXT-HELP rule 8 item 7).

.DESCRIPTION
    Every case builds a throwaway image folder under the system temp directory, so no case reads or writes the
    live help images or their record.

.NOTES
    Exit codes (CLAUDE.md Rule 7):
      0 - every case passed
      1 - at least one case failed
#>

[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
# The page generator dot-sources the library under strict mode, so the cases run under it too.
Set-StrictMode -Version Latest

. (Resolve-Path (Join-Path $PSScriptRoot '..\help-captures.ps1')).Path
$passed = 0
$failed = 0
$fixtures = [System.Collections.Generic.List[string]]::new()

function Assert-Case([string]$Name, [bool]$Condition) {
    if ($Condition) { $script:passed++; Write-Host "PASS $Name" }
    else { $script:failed++; Write-Host "FAIL $Name" }
}

function Test-Throws([scriptblock]$Action) {
    try { $null = & $Action; return $false } catch { return $true }
}

function New-ImageRoot([string[]]$Images) {
    $root = Join-Path ([System.IO.Path]::GetTempPath()) ('s5176-' + [guid]::NewGuid().ToString('N'))
    $fixtures.Add($root)
    $null = New-Item -ItemType Directory -Path $root -Force
    foreach ($image in $Images) { [System.IO.File]::WriteAllText((Join-Path $root $image), "bytes of $image") }
    return $root
}

try {
    Assert-Case 'plain version is kept' ((ConvertTo-HelpCaptureVersion '2.62.1203.0512') -ceq '2.62.1203.0512')
    Assert-Case 'flavor and build-type suffixes are removed' ((ConvertTo-HelpCaptureVersion '2.62.1203.0512-NoLegal-DEBUG') -ceq '2.62.1203.0512')
    Assert-Case 'a non-version is refused' ($null -eq (ConvertTo-HelpCaptureVersion 'null') -and $null -eq (ConvertTo-HelpCaptureVersion ''))

    $root = New-ImageRoot @()
    $gradle = Join-Path $root 'build.gradle.kts'
    [System.IO.File]::WriteAllText($gradle, "val defaultAppVersionCode = 1`nval defaultAppVersionName = `"2.60.9012.140`"`n")
    Assert-Case 'the sentinel is read from the Gradle file' ((Get-HelpSentinelVersion $gradle) -ceq '2.60.9012.140')

    $light = 'main-en-light.webp'
    $dark = 'main-en-dark.webp'
    $root = New-ImageRoot @($light, $dark)
    Assert-Case 'an absent record file reads as empty' ((Read-HelpCaptureRecords -ImageRoot $root).Count -eq 0)

    Set-HelpCaptureRecord -ImageRoot $root -ImageName $light -Version '2.62.1203.0512' -Date '2026-12-03'
    $records = Read-HelpCaptureRecords -ImageRoot $root
    Assert-Case 'an entry round-trips with an ISO date' ($records[$light].version -ceq '2.62.1203.0512' -and $records[$light].date -ceq '2026-12-03')
    Assert-Case 'a page with an unrecorded image has no stamp' ($null -eq (Get-HelpPageCapture -Records $records -ImageRoot $root -ImageNames $light, $dark))

    Set-HelpCaptureRecord -ImageRoot $root -ImageName $dark -Version '2.62.1101.0900' -Date '2026-11-01'
    $records = Read-HelpCaptureRecords -ImageRoot $root
    $stamp = Get-HelpPageCapture -Records $records -ImageRoot $root -ImageNames $light, $dark
    Assert-Case 'the oldest capture names the page' ($stamp.version -ceq '2.62.1101.0900' -and $stamp.date -ceq '2026-11-01')
    Assert-Case 'no image means no stamp' ($null -eq (Get-HelpPageCapture -Records $records -ImageRoot $root -ImageNames @()))

    $text = [System.IO.File]::ReadAllText((Join-Path $root 'captures.json'))
    Assert-Case 'the file is LF, BOM-free and sorted' (-not $text.Contains("`r") -and $text[0] -eq '{' -and $text.IndexOf($dark) -lt $text.IndexOf($light))

    [System.IO.File]::WriteAllText((Join-Path $root $light), 'replaced by hand')
    Assert-Case 'an image changed after its record drops the stamp' ($null -eq (Get-HelpPageCapture -Records $records -ImageRoot $root -ImageNames $light, $dark))

    Assert-Case 'a suffixed version is not recordable' (Test-Throws { Set-HelpCaptureRecord -ImageRoot $root -ImageName $dark -Version '2.62.1101.0900-DEBUG' -Date '2026-11-01' })
    Assert-Case 'a missing image is not recordable' (Test-Throws { Set-HelpCaptureRecord -ImageRoot $root -ImageName 'none.webp' -Version '2.62.1101.0900' -Date '2026-11-01' })

    [System.IO.File]::WriteAllText((Join-Path $root 'captures.json'), '{ "schemaVersion": 2, "captures": {} }')
    Assert-Case 'an unknown schema throws' (Test-Throws { Read-HelpCaptureRecords -ImageRoot $root })
}
finally {
    foreach ($fixture in $fixtures) { Remove-Item -LiteralPath $fixture -Recurse -Force -ErrorAction SilentlyContinue }
}

Write-Host "help-captures tests: $(if ($failed -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($passed + $failed) skipped=0)"
if ($failed -gt 0) { exit 1 }
exit 0
