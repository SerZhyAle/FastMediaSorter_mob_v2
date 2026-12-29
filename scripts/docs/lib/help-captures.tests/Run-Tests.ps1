<#
.SYNOPSIS
    Contract tests for help-captures.ps1 (S5176/S5519, CONTEXT-HELP rule 8 item 7, rung 2 inputsHash and 0.8 carry-forward).

.DESCRIPTION
    Every case builds a throwaway fixture folder under the system temp directory, so no case reads or writes
    the live help images or their record.

.NOTES
    Exit codes (CLAUDE.md Rule 7):
      0 - every case passed
      1 - at least one case failed
#>

[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } }; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

$ErrorActionPreference = 'Stop'
# The page generator dot-sources the library under strict mode, so the cases run under it too.
Set-StrictMode -Version Latest

. (Join-Path $PSScriptRoot '..\..\..\utils\filedo-cli.ps1')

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

function New-TempDir {
    $root = Join-Path ([System.IO.Path]::GetTempPath()) ('s5519-hc-' + [guid]::NewGuid().ToString('N'))
    $fixtures.Add($root)
    $null = New-FmsFileDoItem -ItemType Directory -Path $root -Force
    return $root
}

function New-ImageRoot([string[]]$Images) {
    $root = New-TempDir
    foreach ($image in $Images) { (Write-FmsFileDoText ((Join-Path $root $image)) ("bytes of $image")) }
    return $root
}

function New-HelpInputFixture {
    $repo = New-TempDir
    $srcDir = Join-Path $repo 'docs/content/help'
    $valEn = Join-Path $repo 'app_v2/src/main/res/values'
    $valRu = Join-Path $repo 'app_v2/src/main/res/values-ru'
    $layout = Join-Path $repo 'app_v2/src/main/res/layout'
    $glyphs = Join-Path $repo 'app_v2/src/main/assets/help/img/glyphs'
    $imgRoot = Join-Path $repo 'app_v2/src/main/assets/help/img'
    $null = New-FmsFileDoItem -ItemType Directory -Path $srcDir, $valEn, $valRu, $layout, $glyphs, $imgRoot -Force

    (Write-FmsFileDoText ((Join-Path $srcDir 'main.json')) ('{ "help": "main", "elements": [ { "id": "filter", "viewId": "btnFilter", "labelKey": "filter", "glyph": "ic_filter" } ] }'))
    (Write-FmsFileDoText ((Join-Path $valEn 'strings.xml')) ('<resources><string name="filter">Filter</string><string name="unused">Unused</string></resources>'))
    (Write-FmsFileDoText ((Join-Path $valRu 'strings.xml')) ('<resources><string name="filter">Фильтр</string></resources>'))
    (Write-FmsFileDoText ((Join-Path $layout 'activity_main.xml')) ('<LinearLayout><Button android:id="@+id/btnFilter" /></LinearLayout>'))
    (Write-FmsFileDoText ((Join-Path $layout 'activity_other.xml')) ('<LinearLayout><Button android:id="@+id/btnOther" /></LinearLayout>'))
    (Write-FmsFileDoText ((Join-Path $glyphs 'ic_filter.svg')) ('<svg><path d="M0 0"/></svg>'))
    (Write-FmsFileDoText ((Join-Path $imgRoot 'main-en-light.webp')) ('light-bytes'))
    (Write-FmsFileDoText ((Join-Path $imgRoot 'main-en-dark.webp')) ('dark-bytes'))
    return [pscustomobject]@{ Repo = $repo; ImgRoot = $imgRoot; ValEn = $valEn; Layout = $layout; Glyphs = $glyphs }
}

try {
    Assert-Case 'plain version is kept' ((ConvertTo-HelpCaptureVersion '2.62.1203.0512') -ceq '2.62.1203.0512')
    Assert-Case 'flavor and build-type suffixes are removed' ((ConvertTo-HelpCaptureVersion '2.62.1203.0512-NoLegal-DEBUG') -ceq '2.62.1203.0512')
    Assert-Case 'a non-version is refused' ($null -eq (ConvertTo-HelpCaptureVersion 'null') -and $null -eq (ConvertTo-HelpCaptureVersion ''))

    $root = New-ImageRoot @()
    $gradle = Join-Path $root 'build.gradle.kts'
    (Write-FmsFileDoText ($gradle) ("val defaultAppVersionCode = 1`nval defaultAppVersionName = `"2.60.9012.140`"`n"))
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

    $text = (Read-FmsFileDoText ((Join-Path $root 'captures.json')))
    Assert-Case 'the file is LF, BOM-free and sorted' (-not $text.Contains("`r") -and $text[0] -eq '{' -and $text.IndexOf($dark) -lt $text.IndexOf($light))

    (Write-FmsFileDoText ((Join-Path $root $light)) ('replaced by hand'))
    Assert-Case 'an image changed after its record drops the stamp' ($null -eq (Get-HelpPageCapture -Records $records -ImageRoot $root -ImageNames $light, $dark))

    Assert-Case 'a suffixed version is not recordable' (Test-Throws { Set-HelpCaptureRecord -ImageRoot $root -ImageName $dark -Version '2.62.1101.0900-DEBUG' -Date '2026-11-01' })
    Assert-Case 'a missing image is not recordable' (Test-Throws { Set-HelpCaptureRecord -ImageRoot $root -ImageName 'none.webp' -Version '2.62.1101.0900' -Date '2026-11-01' })

    (Write-FmsFileDoText ((Join-Path $root 'captures.json')) ('{ "schemaVersion": 2, "captures": {} }'))
    Assert-Case 'an unknown schema throws' (Test-Throws { Read-HelpCaptureRecords -ImageRoot $root })

    # S5519: inputsHash and CONTEXT-HELP 0.8 carry-forward tests
    $fx = New-HelpInputFixture
    $hEn1 = Get-HelpCaptureInputsHash -RepoRoot $fx.Repo -HelpId 'main' -Locale 'en'
    $hRu1 = Get-HelpCaptureInputsHash -RepoRoot $fx.Repo -HelpId 'main' -Locale 'ru'
    Assert-Case 'inputsHash is a 64-hex SHA-256 and varies by locale string' (($hEn1 -match '^[0-9a-f]{64}$') -and ($hEn1 -cne $hRu1))

    # Editing an unreferenced string or unrelated layout must not perturb the narrowed hash.
    (Write-FmsFileDoText ((Join-Path $fx.ValEn 'strings.xml')) ('<resources><string name="filter">Filter</string><string name="unused">Changed</string></resources>'))
    (Write-FmsFileDoText ((Join-Path $fx.Layout 'activity_other.xml')) ('<LinearLayout><Button android:id="@+id/btnOther" android:text="x"/></LinearLayout>'))
    $hEn2 = Get-HelpCaptureInputsHash -RepoRoot $fx.Repo -HelpId 'main' -Locale 'en'
    Assert-Case 'narrowed inputsHash ignores unrelated strings and layouts' ($hEn1 -ceq $hEn2)

    Set-HelpCaptureRecord -ImageRoot $fx.ImgRoot -ImageName 'main-en-light.webp' -Version '2.62.1203.0512' -Date '2026-12-03' -InputsHash $hEn1
    Set-HelpCaptureRecord -ImageRoot $fx.ImgRoot -ImageName 'main-en-dark.webp' -Version '2.62.1203.0512' -Date '2026-12-03' -InputsHash $hEn1
    $fresh = Test-HelpCaptureFreshness -RepoRoot $fx.Repo -ImageRoot $fx.ImgRoot -TargetVersion '2.62.1203.0512' -SentinelVersion '2.60.9012.140' -RequireInputsHash
    Assert-Case 'fresh captures pass Test-HelpCaptureFreshness' ($fresh.Passed -and $fresh.Checked -eq 2 -and $fresh.CarriedForward -eq 0)

    # Editing a referenced layout invalidates the hash.
    (Write-FmsFileDoText ((Join-Path $fx.Layout 'activity_main.xml')) ('<LinearLayout><Button android:id="@+id/btnFilter" android:padding="4dp"/></LinearLayout>'))
    $hEnChanged = Get-HelpCaptureInputsHash -RepoRoot $fx.Repo -HelpId 'main' -Locale 'en'
    Assert-Case 'editing a referenced layout changes inputsHash' ($hEnChanged -cne $hEn1)
    $stale = Test-HelpCaptureFreshness -RepoRoot $fx.Repo -ImageRoot $fx.ImgRoot -TargetVersion '2.62.1203.0512' -RequireInputsHash
    Assert-Case 'stale layout fails freshness check' (-not $stale.Passed -and (@($stale.Findings | Where-Object { $_ -like 'STALE-INPUTS*' }).Count -eq 2))

    # Hash-bound carry-forward attestation passes for exact attested targetVersion + inputsHash.
    $cfPath = Join-Path $fx.ImgRoot 'captures.json'
    $doc = (Read-FmsFileDoText ($cfPath)) | ConvertFrom-Json -AsHashtable
    $doc['carryForward'] = @(
        [ordered]@{
            priorVersion    = '2.62.1203.0512'
            priorInputsHash = $hEn1
            targetVersion   = '2.62.1210.0900'
            inputsHash      = $hEnChanged
            changedPaths    = @('app_v2/src/main/res/layout/activity_main.xml')
            reason          = 'non-visual attribute refactor'
            date            = '2026-12-10'
            helpId          = 'main'
            locale          = 'en'
        }
    )
    (Write-FmsFileDoText ($cfPath) ((($doc | ConvertTo-Json -Depth 6).Replace("`r`n", "`n") + "`n")) ([System.Text.UTF8Encoding]::new($false)))
    $carried = Test-HelpCaptureFreshness -RepoRoot $fx.Repo -ImageRoot $fx.ImgRoot -TargetVersion '2.62.1210.0900' -SentinelVersion '2.60.9012.140' -RequireInputsHash
    Assert-Case 'hash-bound carry-forward passes for exact attested version and hash' ($carried.Passed -and $carried.CarriedForward -eq 2)

    # Any further edit invalidates carry-forward automatically.
    (Write-FmsFileDoText ((Join-Path $fx.Glyphs 'ic_filter.svg')) ('<svg><path d="M1 1"/></svg>'))
    $afterFurtherEdit = Test-HelpCaptureFreshness -RepoRoot $fx.Repo -ImageRoot $fx.ImgRoot -TargetVersion '2.62.1210.0900' -RequireInputsHash
    Assert-Case 'further edit invalidates carry-forward automatically' (-not $afterFurtherEdit.Passed)

    # Hard limit: altered image bytes cannot be waived by carry-forward.
    (Write-FmsFileDoText ((Join-Path $fx.Glyphs 'ic_filter.svg')) ('<svg><path d="M0 0"/></svg>'))
    (Write-FmsFileDoText ((Join-Path $fx.ImgRoot 'main-en-light.webp')) ('tampered-bytes'))
    $tampered = Test-HelpCaptureFreshness -RepoRoot $fx.Repo -ImageRoot $fx.ImgRoot -TargetVersion '2.62.1210.0900' -RequireInputsHash
    Assert-Case 'altered image bytes fail even with carry-forward' (-not $tampered.Passed -and (@($tampered.Findings | Where-Object { $_ -like 'IMAGE-HASH-MISMATCH*' }).Count -eq 1))
}
finally {
    Remove-FmsFileDoItem -Path $fixtures -Permanent -IgnoreErrors
}

Write-Host "help-captures tests: $(if ($failed -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($passed + $failed) skipped=0)"
if ($failed -gt 0) { exit 1 }
exit 0
