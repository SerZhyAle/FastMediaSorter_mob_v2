#requires -Version 7.0
<#
.SYNOPSIS
    Contract suite for the overwrite rule in scripts/release/gen_fastlane_changelog.ps1 (S3027).

.DESCRIPTION
    A changelog file is the localized "What's new" Play and IzzyOnDroid show for a version that may
    already be published, so whichever copy is written last is what users read. A wear release once
    replaced the phone's notes and nothing noticed until an unrelated merge collided on the file.
    The rule this suite guards: identical content and a first write go through as before, a
    DIFFERING rewrite is refused with exit 3, and -Overwrite is the deliberate way past it.

    Every case runs against sandbox -WhatsNewRoot and -FastlaneRoot trees. The real fastlane
    metadata is never read or written.

.NOTES
    Exit codes:
      0 - every case passed.
      1 - at least one case failed.
      2 - the fixture could not be prepared.
#>
# Subject: scripts/release/gen_fastlane_changelog.ps1
[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } }; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..')).Path
$pwshExe = if (Test-FmsFileDoPath "$env:ProgramFiles\PowerShell\7\pwsh.exe") { "$env:ProgramFiles\PowerShell\7\pwsh.exe" } else { 'pwsh' }
$subject = Join-Path $repoRoot 'scripts/release/gen_fastlane_changelog.ps1'

$script:pass = 0
$script:fail = 0

function Assert-That {
    param([string] $Name, [bool] $Condition, [string] $Detail)
    if ($Condition) {
        $script:pass++
        Write-Host "  PASS  $Name" -ForegroundColor Green
    } else {
        $script:fail++
        Write-Host "  FAIL  $Name" -ForegroundColor Red
        if ($Detail) { Write-Host "        $Detail" -ForegroundColor DarkGray }
    }
}

$run = Get-Date -Format 'yyyyMMdd-HHmmss'
$sandbox = Join-Path $repoRoot "temp/scratch/gen-changelog-tests/$run"
$whatsNew = Join-Path $sandbox 'docs'
$fastlane = Join-Path $sandbox 'fastlane'
try {
    New-FmsFileDoItem -ItemType Directory -Path $whatsNew -Force | Out-Null
    New-FmsFileDoItem -ItemType Directory -Path $fastlane -Force | Out-Null
} catch {
    Write-Host "gen-fastlane-changelog tests: fixture could not be prepared - $_" -ForegroundColor Red
    exit 2
}

# The three locale sources the generator reads, each with its own "current release" marker.
function Write-Sources {
    param([Parameter(Mandatory)][string] $Bullet)
    $sources = @(
        @{ File = 'WHATS_NEW.md';    Marker = 'Current release:' },
        @{ File = 'WHATS_NEW-ru.md'; Marker = 'Текущий релиз:' },
        @{ File = 'WHATS_NEW-uk.md'; Marker = 'Поточний реліз:' }
    )
    foreach ($s in $sources) {
        $text = @(
            "# What's New",
            '',
            "**$($s.Marker) 9.99.9999.999** (test)",
            '',
            "- $Bullet",
            '',
            '---',
            '',
            '## Previous Release: 9.99.9999.998'
        ) -join "`n"
        (Write-FmsFileDoText ((Join-Path $whatsNew $s.File)) ($text) ((New-Object System.Text.UTF8Encoding $false)))
    }
}

function Invoke-Generator {
    param([string[]] $Extra = @())
    $arguments = @('-VersionCode', '999999999', '-VersionName', '9.99.9999.999',
                   '-WhatsNewRoot', $whatsNew, '-FastlaneRoot', $fastlane) + $Extra
    $out = & $pwshExe -NoProfile -File $subject @arguments 2>&1 | ForEach-Object { [string]$_ }
    return [pscustomobject]@{ Code = $LASTEXITCODE; Text = ($out -join "`n") }
}

$enPath = Join-Path $fastlane 'en-US/changelogs/999999999.txt'

try {
    Write-Host 'First write'
    Write-Sources -Bullet 'The phone notes nobody may overwrite.'
    $r1 = Invoke-Generator
    Assert-That 'a first write exits 0' ($r1.Code -eq 0) "exit=$($r1.Code) $($r1.Text)"
    Assert-That 'the en-US changelog exists' (Test-FmsFileDoPath -LiteralPath $enPath) $enPath
    $first = if (Test-FmsFileDoPath -LiteralPath $enPath) { (Read-FmsFileDoText ($enPath)) } else { '' }
    Assert-That 'it carries the source bullet' ($first -match 'phone notes nobody may overwrite') $first

    Write-Host 'Identical rewrite stays idempotent'
    $r2 = Invoke-Generator
    Assert-That 'an identical rewrite exits 0' ($r2.Code -eq 0) "exit=$($r2.Code) $($r2.Text)"
    Assert-That 'the file is unchanged' ((Read-FmsFileDoText ($enPath)) -eq $first) 'content moved'

    Write-Host 'Differing rewrite is refused'
    Write-Sources -Bullet 'Wear OS release notes that belong under the watch code.'
    $r3 = Invoke-Generator
    Assert-That 'a differing rewrite exits 3' ($r3.Code -eq 3) "exit=$($r3.Code) $($r3.Text)"
    Assert-That 'the refusal names the flag that allows it' ($r3.Text -match '-Overwrite') $r3.Text
    Assert-That 'the existing notes are untouched' ((Read-FmsFileDoText ($enPath)) -eq $first) 'the refusal still wrote'

    Write-Host 'Overwrite is the deliberate way past'
    $r4 = Invoke-Generator -Extra @('-Overwrite')
    Assert-That '-Overwrite exits 0' ($r4.Code -eq 0) "exit=$($r4.Code) $($r4.Text)"
    Assert-That 'the new notes replaced the old' ((Read-FmsFileDoText ($enPath)) -match 'belong under the watch code') 'content did not change'

    Write-Host 'An inventory anchor never reaches the store text'
    Write-Sources -Bullet '**Anchored** - a bullet with its inventory anchor. <!-- af: area.some-id -->'
    $r5 = Invoke-Generator -Extra @('-Overwrite')
    $anchored = if (Test-FmsFileDoPath -LiteralPath $enPath) { (Read-FmsFileDoText ($enPath)) } else { '' }
    Assert-That 'an anchored source exits 0' ($r5.Code -eq 0) "exit=$($r5.Code) $($r5.Text)"
    Assert-That 'the anchor is stripped' ((-not $anchored.Contains('<!--')) -and $anchored -match 'with its inventory anchor\.') $anchored

    Write-Host 'The truncation marker stays inside the 500-character limit'
    Write-Sources -Bullet "$(('x' * 496))`n- tail"
    $r6 = Invoke-Generator -Extra @('-Overwrite')
    $bounded = if (Test-FmsFileDoPath -LiteralPath $enPath) { (Read-FmsFileDoText ($enPath)).TrimEnd("`r", "`n") } else { '' }
    Assert-That 'the boundary input exits 0' ($r6.Code -eq 0) "exit=$($r6.Code) $($r6.Text)"
    Assert-That 'the truncation marker is present' $bounded.EndsWith('..') $bounded
    Assert-That 'the generated text is at most 500 characters' ($bounded.Length -le 500) "length=$($bounded.Length)"

    Write-Host 'The real tree is untouched'
    $realChangelog = Join-Path $repoRoot 'fastlane/metadata/android/en-US/changelogs/999999999.txt'
    Assert-That 'no changelog was written under the real fastlane root' (-not (Test-FmsFileDoPath -LiteralPath $realChangelog)) $realChangelog
}
finally {
    Remove-FmsFileDoItem -Path $sandbox -Permanent -IgnoreErrors
}

Write-Host ''
Write-Host "gen-fastlane-changelog tests: $(if ($script:fail -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($script:pass + $script:fail) skipped=0)"
if ($script:fail -gt 0) { exit 1 }
exit 0
