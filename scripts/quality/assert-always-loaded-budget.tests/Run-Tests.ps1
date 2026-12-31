#requires -Version 7.0
<#
.SYNOPSIS
    Contract suite for assert-always-loaded-budget.ps1 (S2517 ratchet, S2521 rules checks).

.DESCRIPTION
    Builds a throwaway tree under temp/scratch and points the gate at it with -RepoRoot, so the
    failure paths run without touching the live rules files every concurrent session reads.

    Cases:
      C1 a tree within budget passes
      C2 a file over its ceiling fails under -Gate and names the destination
      C3 HTML comments are not counted - a file whose bytes exceed the ceiling only inside a
         comment passes
      C4 a .claude/rules file WITHOUT paths: that the baseline does not list fails
      C5 a .claude/rules file whose paths prefix does not exist fails
      C6 a .claude/rules file with a valid paths: list is accepted
      C7 -UpdateBaseline refuses to raise a ceiling
      C8 -UpdateBaseline lowers a ceiling the tree beats, to size + slack (S2708)
      C9 -UpdateBaseline leaves the ceiling alone when size + slack does not beat it
      C10 a file sitting inside its granted slack is still under the ceiling for -Gate

    Exit codes (CLAUDE.md Rule 7):
      0  every case passed
      1  at least one case failed
      2  could not run - gate script missing
#>
[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } }; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

$gate = Join-Path (Split-Path -Parent $PSScriptRoot) 'assert-always-loaded-budget.ps1'
if (-not (Test-FmsFileDoPath -LiteralPath $gate)) {
    Write-Error "gate not found: $gate" -ErrorAction Continue
    exit 2
}
$repoRoot = Split-Path -Parent (Split-Path -Parent (Split-Path -Parent $PSScriptRoot))
$sandbox = Join-Path $repoRoot ('temp/scratch/always-loaded-budget-tests-' + [guid]::NewGuid().ToString('N').Substring(0, 8))
$pwshExe = (Get-Process -Id $PID).Path
$script:pass = 0
$script:fail = 0

function Reset-Sandbox {
    if (Test-FmsFileDoPath -LiteralPath $sandbox) { Remove-FmsFileDoItem -Path $sandbox -Permanent }
    New-FmsFileDoItem -ItemType Directory -Path (Join-Path $sandbox '.claude/rules') -Force | Out-Null
    New-FmsFileDoItem -ItemType Directory -Path (Join-Path $sandbox 'PLAN') -Force | Out-Null
    Set-FmsFileDoContent -LiteralPath (Join-Path $sandbox 'PLAN/x.md') -Value 'x'
}

function Write-Page([string]$rel, [int]$bytes, [string]$comment = '') {
    $body = ('a' * $bytes) + $comment
    (Write-FmsFileDoText ((Join-Path $sandbox $rel)) ($body) ([System.Text.UTF8Encoding]::new($false)))
}

function Write-Baseline([string]$lines) {
    $p = Join-Path $sandbox 'baseline.txt'
    (Write-FmsFileDoText ($p) ($lines) ([System.Text.UTF8Encoding]::new($false)))
    return $p
}

function Invoke-Gate([string[]]$extra) {
    $out = & $pwshExe -NoProfile -File $gate -RepoRoot $sandbox -BaselineFile (Join-Path $sandbox 'baseline.txt') @extra 2>&1
    return [pscustomobject]@{ Code = $LASTEXITCODE; Out = (($out | ForEach-Object { [string]$_ }) -join "`n") }
}

function Assert([string]$name, [bool]$ok, [string]$detail) {
    if ($ok) { Write-Host "  PASS  $name" -ForegroundColor Green; $script:pass++ }
    else { Write-Host "  FAIL  $name - $detail" -ForegroundColor Red; $script:fail++ }
}

Write-Host "assert-always-loaded-budget contract (sandbox: $sandbox)"

# C1
Reset-Sandbox
Write-Page 'CLAUDE.md' 100
[void](Write-Baseline "CLAUDE.md|200|200|somewhere`n")
$r = Invoke-Gate @('-Gate')
Assert 'C1 within budget passes' ($r.Code -eq 0) "exit $($r.Code): $($r.Out)"

# C2
Reset-Sandbox
Write-Page 'CLAUDE.md' 300
[void](Write-Baseline "CLAUDE.md|200|200|the refusal text of the gate`n")
$r = Invoke-Gate @('-Gate')
Assert 'C2 over ceiling fails and names the destination' ($r.Code -eq 1 -and $r.Out -match 'the refusal text of the gate' -and $r.Out -match 'paths:') "exit $($r.Code): $($r.Out)"

# C3
Reset-Sandbox
Write-Page 'CLAUDE.md' 150 ("<!-- " + ('c' * 500) + " -->")
[void](Write-Baseline "CLAUDE.md|200|200|somewhere`n")
$r = Invoke-Gate @('-Gate')
Assert 'C3 HTML comment bytes are not counted' ($r.Code -eq 0) "exit $($r.Code): $($r.Out)"

# C4
Reset-Sandbox
Write-Page 'CLAUDE.md' 100
[void](Write-Baseline "CLAUDE.md|200|200|somewhere`n")
Set-FmsFileDoContent -LiteralPath (Join-Path $sandbox '.claude/rules/unscoped.md') -Value "# always loaded`nbody"
$r = Invoke-Gate @('-Gate')
Assert 'C4 rules file without paths: not in baseline fails' ($r.Code -eq 1 -and $r.Out -match 'unscoped\.md' -and $r.Out -match "no 'paths:'") "exit $($r.Code): $($r.Out)"

# C5
Reset-Sandbox
Write-Page 'CLAUDE.md' 100
[void](Write-Baseline "CLAUDE.md|200|200|somewhere`n")
Set-FmsFileDoContent -LiteralPath (Join-Path $sandbox '.claude/rules/dead.md') -Value "---`npaths:`n  - `"PLAM/**`"`n---`nbody"
$r = Invoke-Gate @('-Gate')
Assert 'C5 rules file with a dead paths prefix fails' ($r.Code -eq 1 -and $r.Out -match 'PLAM' -and $r.Out -match 'never load') "exit $($r.Code): $($r.Out)"

# C6
Reset-Sandbox
Write-Page 'CLAUDE.md' 100
[void](Write-Baseline "CLAUDE.md|200|200|somewhere`n")
Set-FmsFileDoContent -LiteralPath (Join-Path $sandbox '.claude/rules/good.md') -Value "---`npaths:`n  - `"PLAN/**`"`n  - `"CLAUDE.md`"`n---`nbody"
$r = Invoke-Gate @('-Gate')
Assert 'C6 rules file with valid paths: is accepted' ($r.Code -eq 0) "exit $($r.Code): $($r.Out)"

# C7
Reset-Sandbox
Write-Page 'CLAUDE.md' 300
[void](Write-Baseline "CLAUDE.md|200|200|somewhere`n")
$r = Invoke-Gate @('-UpdateBaseline')
Assert 'C7 -UpdateBaseline refuses to raise' ($r.Code -eq 1 -and $r.Out -match 'refusing to RAISE') "exit $($r.Code): $($r.Out)"

# C8 - the written number is size + slack, never the bare size (S2708). Slack is passed
# explicitly so the assertion does not move when the default constant is retuned.
Reset-Sandbox
Write-Page 'CLAUDE.md' 100
$bl = Write-Baseline "CLAUDE.md|2000|2000|somewhere`n"
$r = Invoke-Gate @('-UpdateBaseline', '-SlackBytes', '50')
$after = (Read-FmsFileDoText ($bl))
Assert 'C8 -UpdateBaseline lowers a beaten ceiling to size + slack' ($r.Code -eq 0 -and $after -match 'CLAUDE\.md\|150\|') "exit $($r.Code): $after"

# C9 - the slack is granted once per real compaction, not once per run: a file that has already
# grown into its granted slack must leave the ceiling exactly where it is.
Reset-Sandbox
Write-Page 'CLAUDE.md' 140
$bl = Write-Baseline "CLAUDE.md|150|150|somewhere`n"
$r = Invoke-Gate @('-UpdateBaseline', '-SlackBytes', '50')
$after = (Read-FmsFileDoText ($bl))
Assert 'C9 -UpdateBaseline leaves the ceiling alone inside the granted slack' ($r.Code -eq 0 -and $after -match 'CLAUDE\.md\|150\|' -and $r.Out -match 'unchanged') "exit $($r.Code): $after"

# C10 - the slack is real headroom for -Gate, which is the whole point of S2708.
Reset-Sandbox
Write-Page 'CLAUDE.md' 140
[void](Write-Baseline "CLAUDE.md|150|150|somewhere`n")
$r = Invoke-Gate @('-Gate')
Assert 'C10 a file inside its granted slack passes -Gate' ($r.Code -eq 0) "exit $($r.Code): $($r.Out)"

if (Test-FmsFileDoPath -LiteralPath $sandbox) { Remove-FmsFileDoItem -Path $sandbox -Permanent }
Write-Host "assert-always-loaded-budget tests: $(if ($script:fail -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($script:pass + $script:fail) skipped=0)"
if ($script:fail -gt 0) { exit 1 }
exit 0
