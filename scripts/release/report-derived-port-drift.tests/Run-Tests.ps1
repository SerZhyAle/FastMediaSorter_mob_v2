#requires -Version 7.0
<#
.SYNOPSIS
    Contract tests for scripts/release/report-derived-port-drift.ps1 (S5135).

.DESCRIPTION
    Every case writes a throw-away source tree, a derived product and a portfolio registry into a
    per-PID temp directory and passes -SourceRoot and -RegistryPath explicitly, so no case depends on a
    sibling checkout. The cases follow PORT-LEDGER 0.1 rules 3, 4, 5, 7 and 13.

.EXIT CODES
    0 - every case passed.
    1 - at least one case failed.
#>
[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

$script = Join-Path (Split-Path -Parent $PSScriptRoot) 'report-derived-port-drift.ps1'
$root = Join-Path ([System.IO.Path]::GetTempPath()) "derived-port-drift-tests-$PID"
Remove-FmsFileDoItem -Path $root -Permanent -IgnoreErrors
$run = 0
$failed = 0

function Set-Text([string] $Path, [string] $Text) {
    New-FmsFileDoItem -ItemType Directory -Path (Split-Path -Parent $Path) -Force | Out-Null
    (Write-FmsFileDoText ($Path) ($Text))
}

function Get-Sha([string] $Path) { (Get-FmsFileDoHash -Path $Path) }

function New-Row([string] $Name, [string] $Sha, [hashtable] $Extra = @{}) {
    $row = @{ source = "src/$Name"; sourceSha256 = $Sha; destination = "out/$Name"; portedOn = '2026-01-01' } + $Extra
    return ($row | ConvertTo-Json -Compress -Depth 4)
}

function New-Fixture([string] $Name, [string[]] $Rows) {
    $base = Join-Path $root $Name
    Set-Text (Join-Path $base 'source/src/a.kt') 'a'
    Set-Text (Join-Path $base 'product/out/a.kt') 'a'
    Set-Text (Join-Path $base 'product/docs/port-ledger.jsonl') (($Rows -join "`n") + "`n")
    $registry = @{ repos = @(@{ key = 'prod'; path = (Join-Path $base 'product') }) }
    Set-Text (Join-Path $base 'repos.json') ($registry | ConvertTo-Json -Depth 4)
    return $base
}

function Invoke-Report([string] $Base, [string] $Key = 'prod') {
    $out = & $script -SourceRoot (Join-Path $Base 'source') -RegistryPath (Join-Path $Base 'repos.json') -Product $Key -Json 6>$null
    $code = $LASTEXITCODE
    $doc = if ($out) { ($out -join "`n") | ConvertFrom-Json } else { $null }
    return [pscustomobject]@{ Code = $code; Doc = $doc }
}

function Test-Case([string] $Name, $Expected, $Actual) {
    $script:run++
    if ("$Expected" -eq "$Actual") { Write-Host "PASS $Name" ; return }
    $script:failed++
    Write-Host "FAIL $Name - expected: $Expected | actual: $Actual" -ForegroundColor Red
}

try {
    $shaA = [Convert]::ToHexString([System.Security.Cryptography.SHA256]::HashData([byte[]][char[]]'a')).ToLowerInvariant()
    $other = '0' * 64

    $clean = New-Fixture 'clean' @(New-Row 'a.kt' $shaA)
    $r = Invoke-Report $clean
    Test-Case 'unchanged source exits 0' 0 $r.Code

    $empty = New-Fixture 'empty' @()
    Test-Case 'an empty ledger is in step' 0 (Invoke-Report $empty).Code

    $mixed = New-Fixture 'mixed' @(
        (New-Row 'a.kt' $other @{ kind = 'partial'; region = 'one function' }),
        (New-Row 'b.kt' $other @{ decision = @{ sourceSha256 = $shaA; note = 'n'; decidedOn = '2026-01-02' } }),
        (New-Row 'c.kt' $other @{ decision = @{ sourceSha256 = $other; note = 'stale'; decidedOn = '2026-01-02' } }),
        (New-Row 'gone.kt' $shaA),
        (New-Row 'nodest.kt' $shaA)
    )
    foreach ($name in 'b.kt', 'c.kt') { Set-Text (Join-Path $mixed "source/src/$name") 'a' }
    foreach ($name in 'b.kt', 'c.kt', 'gone.kt') { Set-Text (Join-Path $mixed "product/out/$name") 'a' }
    Set-Text (Join-Path $mixed 'source/src/new/d.kt') 'd'
    Set-Text (Join-Path $mixed 'source/src/skip/e.kt') 'e'
    Set-Text (Join-Path $mixed 'source/src/pinned.kt') 'p'
    Set-Text (Join-Path $mixed 'source/other/f.kt') 'f'
    $scope = @{
        include = @('src/**/*.kt')
        exclude = @(
            @{ glob = 'src/skip/**'; reason = 'r' },
            @{ glob = 'src/pinned.kt'; reason = 'r'; sourceSha256 = (Get-Sha (Join-Path $mixed 'source/src/pinned.kt')) }
        )
    }
    Set-Text (Join-Path $mixed 'product/docs/port-scope.json') ($scope | ConvertTo-Json -Depth 4)
    $r = Invoke-Report $mixed
    $counts = $r.Doc.products[0].counts
    Test-Case 'findings exit 1' 1 $r.Code
    Test-Case 'a changed source is drift, a stale decision too' 2 $counts.DRIFT
    Test-Case 'a decision for the current version covers it' 1 $counts.DECIDED
    Test-Case 'a removed source is SOURCE GONE' 1 $counts.'SOURCE GONE'
    Test-Case 'a missing destination is NO DEST' 1 $counts.'NO DEST'
    Test-Case 'only the unlisted in-scope file is NEW SOURCE' 'src/new/d.kt' (@($r.Doc.products[0].uncarried | Where-Object state -EQ 'NEW SOURCE').source -join ',')
    Test-Case 'a partial row names its part' 'one function' (@($r.Doc.products[0].uncarried | Where-Object partial).partial)

    $decisions = Join-Path $mixed 'product/docs/port-decisions.jsonl'
    Set-Text $decisions (@{ kind = 'file'; item = 'src/new/d.kt'; sourceSha256 = (Get-Sha (Join-Path $mixed 'source/src/new/d.kt')) } | ConvertTo-Json -Compress)
    Test-Case 'a never-ported file decided at its version is not new' 0 (Invoke-Report $mixed).Doc.products[0].counts.'NEW SOURCE'
    Remove-FmsFileDoItem -Path $decisions -Permanent

    Set-Text (Join-Path $mixed 'source/src/pinned.kt') 'changed'
    Test-Case 'a changed pinned exclusion resurfaces' 2 (Invoke-Report $mixed).Doc.products[0].counts.'NEW SOURCE'

    $notices = New-Fixture 'notices' @(New-Row 'a.kt' $shaA)
    Set-Text (Join-Path $notices 'product/docs/reverse-port-notices.jsonl') "{`"id`":`"RP-0001`",`"state`":`"open`",`"title`":`"t`"}`n{`"id`":`"RP-0002`",`"state`":`"handed-over`"}`n"
    $r = Invoke-Report $notices
    Test-Case 'an open notice without intake exits 1' 1 $r.Code
    Test-Case 'only the open notice is untriaged' 'RP-0001' (@($r.Doc.products[0].untriaged).id -join ',')
    $intake = Join-Path $notices 'source/docs/reverse-port-intake.jsonl'
    Set-Text $intake "{`"product`":`"prod`",`"notice`":`"RP-0001`",`"decision`":`"ticket`",`"ticket`":`"S0001`",`"decidedOn`":`"2026-01-03`"}`n"
    Test-Case 'an intake row clears the notice' 0 (Invoke-Report $notices).Code
    Set-Text $intake "{`"product`":`"prod`",`"notice`":`"RP-0001`",`"decision`":`"declined`",`"decidedOn`":`"2026-01-03`"}`n"
    Test-Case 'a decline without a reason cannot be verified' 2 (Invoke-Report $notices).Code

    Test-Case 'a product outside the registry cannot be verified' 2 (Invoke-Report $clean 'absent').Code
    Remove-FmsFileDoItem -Path (Join-Path $clean 'product') -Permanent
    Test-Case 'a missing product root cannot be verified' 2 (Invoke-Report $clean).Code
}
finally {
    Remove-FmsFileDoItem -Path $root -Permanent -IgnoreErrors
}

if ($failed) {
    Write-Host "report-derived-port-drift.tests: FAIL (run=$run skipped=0) - $failed failed" -ForegroundColor Red
    exit 1
}
Write-Host "report-derived-port-drift.tests: PASS (run=$run skipped=0)" -ForegroundColor Green
exit 0
