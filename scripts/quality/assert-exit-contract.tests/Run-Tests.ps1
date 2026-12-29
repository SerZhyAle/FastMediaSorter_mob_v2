# Run-Tests.ps1 (S1070) - regression suite for scripts/quality/assert-exit-contract.ps1.
# Subject: scripts/quality/lib/test-count-contract.ps1, scripts/quality/lib/runner-wrapper-contract.ps1
#
# The gate finds sites where a bare Write-Error under $ErrorActionPreference = 'Stop' raises a
# terminating error, so the `exit N` written after it never runs and the process reports 1 instead.
# Origin: the class regrew three times - S0082-era mutators, close-and-log.ps1 (S1063), and 18 sites
# across 9 scripts (S1070).
#
# Two things get asserted, because a gate that only ever goes green proves nothing:
#   * it FLAGS the defect (fixture 'bad'),
#   * it SPARES every legitimate shape it must not touch (cured / no-Stop / exit-1 / comment).
# Plus a live regression: the real scripts/ tree must stay clean.
#
# Hermetic: fixtures are written to a temp dir and removed in a finally block. The repo-scan case is
# read-only. Nothing under scripts/ is mutated.
#
# Usage:  pwsh -NoProfile -File scripts/quality/assert-exit-contract.tests/Run-Tests.ps1
#
# Exit codes:
#   0   all cases pass.
#   1   at least one case failed.

[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..' '..' '..')).Path
$pwshExe = if (Test-FmsFileDoPath "$env:ProgramFiles\PowerShell\7\pwsh.exe") {
    "$env:ProgramFiles\PowerShell\7\pwsh.exe"
} else { 'pwsh' }

$gate = Join-Path $repoRoot 'scripts/quality/assert-exit-contract.ps1'
$sandbox = Join-Path $env:TEMP "assert-exit-contract.tests.$PID"

$script:pass = 0
$script:fail = 0

function Assert-That([string]$name, [bool]$ok, [string]$detail) {
    if ($ok) {
        Write-Host "  PASS  $name" -ForegroundColor Green
        $script:pass++
    } else {
        Write-Host "  FAIL  $name -> $detail" -ForegroundColor Red
        $script:fail++
    }
}

function New-Fixture([string]$name, [string]$body) {
    $p = Join-Path $sandbox $name
    (Write-FmsFileDoText ($p) ($body))
    return $p
}

function Invoke-Gate([string]$path) {
    & $pwshExe -NoProfile -File $gate -Gate -Path $path *> $null
    return $LASTEXITCODE
}

New-FmsFileDoItem -ItemType Directory -Path $sandbox -Force | Out-Null
try {
    # --- A: the defect itself must be flagged. ---
    Write-Host 'A: a bare Write-Error before exit 2 under Stop is flagged' -ForegroundColor Yellow
    $bad = New-Fixture 'bad.ps1' @'
$ErrorActionPreference = 'Stop'
Write-Error "bad argument"
exit 2
'@
    Assert-That 'A1 gate exits 1 on the defect' ((Invoke-Gate $bad) -eq 1) 'expected 1'

    # --- B: the cured shape must be spared - otherwise the fix cannot pass its own gate. ---
    Write-Host 'B: -ErrorAction Continue is the cure and must not be flagged' -ForegroundColor Yellow
    $good = New-Fixture 'good.ps1' @'
$ErrorActionPreference = 'Stop'
Write-Error "bad argument" -ErrorAction Continue
exit 2
'@
    Assert-That 'B1 gate exits 0 on the cured shape' ((Invoke-Gate $good) -eq 0) 'expected 0'

    # --- C: without EAP=Stop, Write-Error never terminates, so the exit line is already reached. ---
    Write-Host 'C: a file not running under Stop is spared' -ForegroundColor Yellow
    $noStop = New-Fixture 'nostop.ps1' @'
Write-Error "bad argument"
exit 2
'@
    Assert-That 'C1 gate exits 0 without EAP=Stop' ((Invoke-Gate $noStop) -eq 0) 'expected 0'

    # --- D: exit 1 is excluded on purpose - the collapse also yields 1, so the site already
    # delivers its intended code and rewriting it would be pure noise. ---
    Write-Host 'D: an exit 1 site is not flagged (collapse delivers 1 anyway)' -ForegroundColor Yellow
    $exit1 = New-Fixture 'exit1.ps1' @'
$ErrorActionPreference = 'Stop'
Write-Error "substantive failure"
exit 1
'@
    Assert-That 'D1 gate exits 0 for an exit-1 site' ((Invoke-Gate $exit1) -eq 0) 'expected 0'

    # --- E: a header explaining this rule must not trip the gate that enforces it. ---
    Write-Host 'E: a comment describing the pattern is not a finding' -ForegroundColor Yellow
    $comment = New-Fixture 'comment.ps1' @'
$ErrorActionPreference = 'Stop'
# Never write: Write-Error "msg"
# followed by: exit 2
exit 0
'@
    Assert-That 'E1 gate exits 0 for a comment-only mention' ((Invoke-Gate $comment) -eq 0) 'expected 0'

    # --- F: distance - an exit far below an unrelated Write-Error is not the same statement. ---
    Write-Host 'F: an exit well past the lookahead is not attributed to the Write-Error' -ForegroundColor Yellow
    $far = New-Fixture 'far.ps1' @'
$ErrorActionPreference = 'Stop'
Write-Error "unrelated warning"
$a = 1
$b = 2
$c = 3
$d = 4
exit 2
'@
    Assert-That 'F1 gate exits 0 when the exit is out of reach' ((Invoke-Gate $far) -eq 0) 'expected 0'

    # --- G: the gate must not commit the sin it audits - its own refusal reaches exit 2. ---
    Write-Host 'G: the gate own contract - a missing scan root is exit 2, not 1' -ForegroundColor Yellow
    $missingExit = Invoke-Gate (Join-Path $sandbox 'no-such-file.ps1')
    Assert-That 'G1 gate exits 2 on a missing scan root' ($missingExit -eq 2) "expected 2, got $missingExit"

    # --- I: Rule C (S1338 phase 09) - a non-zero exit with nothing printed forces the caller to
    # re-run blind just to learn what went wrong. -ReasonBaseline 0 turns the fixture into an
    # assertion; without it a -Path probe is report-only. ---
    Write-Host 'I: a non-zero exit with no reason printed is flagged, a reasoned one is spared' -ForegroundColor Yellow
    $noReason = New-Fixture 'noreason.ps1' @'
$ErrorActionPreference = 'Stop'
if ($true) {
    exit 3
}
exit 0
'@
    $withReason = New-Fixture 'withreason.ps1' @'
$ErrorActionPreference = 'Stop'
if ($true) {
    Write-Error 'nothing to do here' -ErrorAction Continue
    exit 3
}
exit 0
'@
    & $pwshExe -NoProfile -File $gate -Gate -Path $noReason -ReasonBaseline 0 *> $null
    $noReasonExit = $LASTEXITCODE
    Assert-That 'I1 gate exits 1 on a reasonless exit' ($noReasonExit -eq 1) "expected 1, got $noReasonExit"
    & $pwshExe -NoProfile -File $gate -Gate -Path $withReason -ReasonBaseline 0 *> $null
    $withReasonExit = $LASTEXITCODE
    Assert-That 'I2 gate exits 0 when a reason is printed' ($withReasonExit -eq 0) "expected 0, got $withReasonExit"

    # --- J (S1368): a machine-readable verb prints its reason as a rendered pipeline, not a
    # Write-*. The heuristic used to see only the latter and turned a normal control-flow signal
    # into a red gate, whose obvious "fix" would have been a Write-Error announcing an expected
    # outcome and corrupting the JSON its caller parses. A diverted tail is still no reason. ---
    Write-Host 'J: a rendered pipeline counts as the reason, a diverted one does not' -ForegroundColor Yellow
    $jsonReason = New-Fixture 'jsonreason.ps1' @'
$ErrorActionPreference = 'Stop'
$result = @{ crossed = $true }
if ($true) {
    [PSCustomObject]@{
        crossed = $result.crossed
    } | ConvertTo-Json -Compress
    exit 3
}
exit 0
'@
    $swallowed = New-Fixture 'swallowed.ps1' @'
$ErrorActionPreference = 'Stop'
$result = @{ crossed = $true }
if ($true) {
    $result | Out-Null
    exit 3
}
exit 0
'@
    & $pwshExe -NoProfile -File $gate -Gate -Path $jsonReason -ReasonBaseline 0 *> $null
    $jsonReasonExit = $LASTEXITCODE
    Assert-That 'J1 gate exits 0 when the reason is a ConvertTo-Json pipeline' ($jsonReasonExit -eq 0) "expected 0, got $jsonReasonExit"
    & $pwshExe -NoProfile -File $gate -Gate -Path $swallowed -ReasonBaseline 0 *> $null
    $swallowedExit = $LASTEXITCODE
    Assert-That 'J2 gate exits 1 when the pipeline tail is Out-Null' ($swallowedExit -eq 1) "expected 1, got $swallowedExit"

    # --- J3 (S3461): Test-BaselineWrite / Test-BaselineFloorWrite print their own refusal, so an
    # exit guarded by one of them carries its reason. ---
    $guardedWrite = New-Fixture 'guardedwrite.ps1' @'
$previous = @()
$current = @('a')
if (-not (Test-BaselineWrite -Gate 'x' -Previous $previous -Current $current -Reason '')) { exit 2 }
$floorOk = Test-BaselineFloorWrite -Gate 'x' -Previous 1 -Current 2 -Reason ''
if (-not $floorOk) { exit 2 }
exit 0
'@
    & $pwshExe -NoProfile -File $gate -Gate -Path $guardedWrite -ReasonBaseline 0 *> $null
    $guardedWriteExit = $LASTEXITCODE
    Assert-That 'J3 gate exits 0 when the exit is guarded by a baseline-write helper' ($guardedWriteExit -eq 0) "expected 0, got $guardedWriteExit"

    # --- K (S1547): the terminating mode can arrive through a dot-source. Condition 1 used to read
    # the scanned file's own lines only, so the 21 scripts sourcing scripts/spec_catalog/_lib.ps1 -
    # the whole spec-catalog toolchain, the path every status transition takes - were skipped by
    # rule A while the summary printed PASS. Found live: check-owner-inputs.ps1 documented exit 2
    # and delivered 1. Each fixture is scanned alone so one cannot mask another. ---
    Write-Host 'K: Stop inherited from a dot-sourced library is honoured, a computed path is not' -ForegroundColor Yellow
    $inheritDir = Join-Path $sandbox 'inherit'
    New-FmsFileDoItem -ItemType Directory -Path $inheritDir -Force | Out-Null
    (Write-FmsFileDoText ((Join-Path $inheritDir '_lib.ps1')) (@'
$ErrorActionPreference = 'Stop'
function Get-Nothing { $null }
'@))
    $inheritBad = Join-Path $inheritDir 'bad.ps1'
    (Write-FmsFileDoText ($inheritBad) (@'
. (Join-Path $PSScriptRoot '_lib.ps1')
Write-Error "bad argument"
exit 2
'@))
    $inheritCured = Join-Path $inheritDir 'cured.ps1'
    (Write-FmsFileDoText ($inheritCured) (@'
. (Join-Path $PSScriptRoot '_lib.ps1')
Write-Error "bad argument" -ErrorAction Continue
exit 2
'@))
    $inheritQuoted = Join-Path $inheritDir 'quoted.ps1'
    (Write-FmsFileDoText ($inheritQuoted) (@'
. "$PSScriptRoot\_lib.ps1"
Write-Error "bad argument"
exit 2
'@))
    # A path assembled at run time has no statically known value. Resolving it anyway would carry
    # the mode into files that may never run under it - an over-block the gate refuses to risk.
    $inheritVar = Join-Path $inheritDir 'viavar.ps1'
    (Write-FmsFileDoText ($inheritVar) (@'
$lib = Join-Path $PSScriptRoot '_lib.ps1'
. $lib
Write-Error "bad argument"
exit 2
'@))
    Assert-That 'K1 gate exits 1 when Stop comes from a Join-Path dot-source' ((Invoke-Gate $inheritBad) -eq 1) 'expected 1'
    Assert-That 'K2 gate exits 0 for the cured shape under inherited Stop' ((Invoke-Gate $inheritCured) -eq 0) 'expected 0'
    Assert-That 'K3 gate exits 1 when Stop comes from a quoted $PSScriptRoot dot-source' ((Invoke-Gate $inheritQuoted) -eq 1) 'expected 1'
    Assert-That 'K4 gate exits 0 when the dot-source path is computed at run time' ((Invoke-Gate $inheritVar) -eq 0) 'expected 0'

    # --- L (S2609): the scan used to read one physical line of a statement that occupies several.
    # A `Write-Error (...)` wrapped by string concatenation put its -ErrorAction on a continuation
    # line, where the flag was invisible: the cured shape was reported as a defect (measured live on
    # assert-wear-mirrored-strings.ps1:174), and the UNcured wrapped shape was missed the same way -
    # the class the gate exists for, unchecked wherever a statement breaks. Rule A now reads the
    # parser, so each case below fails on the pre-S2609 gate and passes on this one. ---
    Write-Host 'L: a wrapped Write-Error is judged by the whole statement, not by its first line' -ForegroundColor Yellow

    # L1 - the false positive from the ticket: the cure is present, one line further down.
    $wrappedCured = New-Fixture 'wrapped-cured.ps1' @'
$ErrorActionPreference = 'Stop'
Write-Error ('could not verify - the scope selected no locale. ' +
    'Expected one of: a, b, c. A run that compares nothing must not report PASS.') -ErrorAction Continue
exit 2
'@
    Assert-That 'L1 gate exits 0 when -ErrorAction sits on a continuation line' ((Invoke-Gate $wrappedCured) -eq 0) 'expected 0'

    # L2 - the dangerous half. The statement is longer than the lookahead, so the old scan started
    # counting at the first line and ran out before reaching the exit it was meant to protect.
    $wrappedBare = New-Fixture 'wrapped-bare.ps1' @'
$ErrorActionPreference = 'Stop'
Write-Error ('could not verify - ' +
    'this message ' +
    'is spread over ' +
    'four physical lines')
exit 2
'@
    Assert-That 'L2 gate exits 1 on a wrapped Write-Error with no -ErrorAction' ((Invoke-Gate $wrappedBare) -eq 1) 'expected 1'

    # L3 - the parser refuses some files (two live ones, owned by S2619). Falling back to the line
    # scan keeps them checked; skipping them would print a verdict about a smaller set than the
    # summary line names. Unlike its four neighbours this case does NOT fail on the pre-S2609
    # detector - the old scan flagged it too, because the old scan was line-based to begin with.
    # What it guards is the fallback introduced here: it fails the moment an unparseable file is
    # skipped rather than handed to Get-RuleAFindingsByLine. Case A stays the parseable form.
    $unparseable = New-Fixture 'unparseable.ps1' @'
$ErrorActionPreference = 'Stop'
Write-Error "bad argument"
exit 2
foreach $broken = $null
'@
    Assert-That 'L3 gate still exits 1 on a defect inside a file that does not parse' ((Invoke-Gate $unparseable) -eq 1) 'expected 1'

    # L4 - `[2-9]` was shorthand for "N != 1" and stopped at one digit, so a two-digit exit code was
    # never checked. The AST compares an integer.
    $exitTwoDigit = New-Fixture 'exit11.ps1' @'
$ErrorActionPreference = 'Stop'
Write-Error "catalog did not reach the expected size"
exit 11
'@
    Assert-That 'L4 gate exits 1 for an exit code above 9' ((Invoke-Gate $exitTwoDigit) -eq 1) 'expected 1'

    # L5 - a here-string body is data, not code. The line scan could not tell the two apart, which is
    # why scripts/<subject>.tests/ is excluded from the repo scan in the first place. This fixture is
    # assembled line by line rather than written as a here-string: a nested here-string terminator at
    # column 0 would close the outer one and take the rest of this suite with it.
    $hereStringBody = @(
        "`$ErrorActionPreference = 'Stop'",
        "`$doc = @'",
        'Write-Error "documented example"',
        'exit 2',
        "'@",
        'Write-Host $doc',
        'exit 0'
    ) -join "`n"
    $hereString = New-Fixture 'herestring.ps1' $hereStringBody
    Assert-That 'L5 gate exits 0 for a Write-Error inside a here-string body' ((Invoke-Gate $hereString) -eq 0) 'expected 0'

    # --- D: rule D (S3423) - an assert-*.ps1 names itself on a closed-set verdict line. ---
    Write-Host 'D: an assert-*.ps1 must print <name>: PASS and <name>: FAIL' -ForegroundColor Yellow
    $noVerdict = New-Fixture 'assert-probe-noverdict.ps1' @'
Write-Host 'count: baseline 3 | actual 3'
exit 0
'@
    Assert-That 'D1 gate exits 1 on a check with no verdict line' ((Invoke-Gate $noVerdict) -eq 1) 'expected 1'

    $withVerdict = New-Fixture 'assert-probe-verdict.ps1' @'
if ($args.Count -gt 0) { Write-Host 'assert-probe-verdict: FAIL'; exit 1 }
Write-Host 'assert-probe-verdict: PASS'
exit 0
'@
    Assert-That 'D2 gate exits 0 on a check naming both verdicts' ((Invoke-Gate $withVerdict) -eq 0) 'expected 0'

    # The words only in a comment are documentation, not a verdict the run prints.
    $commentOnly = New-Fixture 'assert-probe-comment.ps1' @'
<#
    Prints "assert-probe-comment: PASS" or "assert-probe-comment: FAIL".
#>
# assert-probe-comment: PASS
Write-Host 'done'
exit 0
'@
    Assert-That 'D3 gate exits 1 when the verdict words sit only in comments' ((Invoke-Gate $commentOnly) -eq 1) 'expected 1'

    # Another script's name on the line is not this script's verdict - the wrapper case.
    $wrapper = New-Fixture 'assert-probe-wrapper.ps1' @'
Write-Host 'assert-source-gates: PASS'
Write-Host 'assert-source-gates: FAIL'
exit 0
'@
    Assert-That 'D4 gate exits 1 when the verdict line names a different script' ((Invoke-Gate $wrapper) -eq 1) 'expected 1'

    $notACheck = New-Fixture 'helper-noverdict.ps1' @'
Write-Host 'done'
exit 0
'@
    Assert-That 'D5 gate exits 0 for a script whose name is not assert-*' ((Invoke-Gate $notACheck) -eq 0) 'expected 0'

    # --- E: rule E (S4056) - exit 2 is spelled COULD NOT VERIFY and nothing else. ---
    # The old words are assembled at run time: this suite is itself under rule E's scan.
    Write-Host 'E: an exit-2 line in any spelling but COULD NOT VERIFY is refused' -ForegroundColor Yellow
    $oldUpper = 'CANNOT' + ' VERIFY'
    $oldLower = 'cannot' + ' verify'
    $upper = New-Fixture 'helper-old-upper.ps1' ("Write-Host 'helper-old-upper: $oldUpper - no input'`nexit 2`n")
    Assert-That 'E1 gate exits 1 on the old upper-case word' ((Invoke-Gate $upper) -eq 1) 'expected 1'
    $lower = New-Fixture 'helper-old-lower.ps1' ("Write-Host 'helper-old-lower: $oldLower - no input'`nexit 2`n")
    Assert-That 'E2 gate exits 1 on a lowercase subject-colon spelling' ((Invoke-Gate $lower) -eq 1) 'expected 1'
    $comment = New-Fixture 'helper-old-comment.ps1' ("# exit 2 used to print $oldUpper`nWrite-Host 'helper-old-comment: COULD NOT VERIFY - no input'`nexit 2`n")
    Assert-That 'E3 gate exits 0 when the old word sits only in a comment' ((Invoke-Gate $comment) -eq 0) 'expected 0'

    # --- M: rule F (S4130; the F group above is older) - NOT APPLICABLE is upper-case, the word the aggregators read. ---
    # The lowercase form is assembled at run time: this suite is itself under rule F's scan.
    Write-Host 'M: a lowercase not-applicable verdict spelling is refused' -ForegroundColor Yellow
    $naLower = 'not' + ' applicable'
    $naBad = New-Fixture 'helper-na-lower.ps1' ("Write-Host 'helper-na-lower: $naLower - switched off'`nexit 0`n")
    Assert-That 'M1 gate exits 1 on a lowercase subject-colon not-applicable' ((Invoke-Gate $naBad) -eq 1) 'expected 1'
    $naGood = New-Fixture 'helper-na-upper.ps1' ("Write-Host 'helper-na-upper: NOT APPLICABLE (-Switch)'`nexit 0`n")
    Assert-That 'M2 gate exits 0 on the upper-case word' ((Invoke-Gate $naGood) -eq 0) 'expected 0'
    $naComment = New-Fixture 'helper-na-comment.ps1' ("# used to print 'x: $naLower'`nWrite-Host 'helper-na-comment: NOT APPLICABLE'`nexit 0`n")
    Assert-That 'M3 gate exits 0 when the lowercase form sits only in a comment' ((Invoke-Gate $naComment) -eq 0) 'expected 0'
    $naProse = New-Fixture 'helper-na-prose.ps1' ("Write-Host 'skipped (2, $naLower to this change)'`nWrite-Host 'helper-na-prose: PASS'`nexit 0`n")
    Assert-That 'M4 gate exits 0 for prose with no subject colon' ((Invoke-Gate $naProse) -eq 0) 'expected 0'

    # --- R: rule H (S4367) - a failing or undecided path of a check names its verdict. ---
    Write-Host 'R: an exit 1|2|3 of an assert-*.ps1 needs its own verdict line within eight code lines above' -ForegroundColor Yellow
    $fill = ('$filler = 1' + "`n") * 12
    $ruleHBad = New-Fixture 'assert-probe-r1.ps1' ("Write-Host 'assert-probe-r1: PASS'`nWrite-Host 'assert-probe-r1: FAIL'`n" + $fill + "exit 1`n")
    Assert-That 'R1 a bare exit 1 far below the verdict words is refused' ((Invoke-Gate $ruleHBad) -eq 1) 'expected 1'
    $ruleHGood = New-Fixture 'assert-probe-r2.ps1' ("Write-Host 'assert-probe-r2: PASS'`n" + $fill + "Write-Host 'assert-probe-r2: FAIL (x)'`nexit 1`n")
    Assert-That 'R2 an exit 1 right under its own FAIL line is accepted' ((Invoke-Gate $ruleHGood) -eq 0) 'expected 0'
    $ruleHOther = New-Fixture 'assert-probe-r3.ps1' ("Write-Host 'assert-probe-r3: PASS'`nWrite-Host 'assert-probe-r3: FAIL'`n" + $fill + "Write-Host 'assert-other: FAIL (x)'`nexit 1`n")
    Assert-That 'R3 another script name on the line above is refused' ((Invoke-Gate $ruleHOther) -eq 1) 'expected 1'
    $ruleHZero = New-Fixture 'assert-probe-r4.ps1' ("Write-Host 'assert-probe-r4: PASS'`nWrite-Host 'assert-probe-r4: FAIL (x)'`n" + $fill + "exit 0`n")
    Assert-That 'R4 an exit 0 is outside the rule' ((Invoke-Gate $ruleHZero) -eq 0) 'expected 0'
    $ruleHVar = New-Fixture 'assert-probe-r5.ps1' ("Write-Host 'assert-probe-r5: PASS'`nWrite-Host 'assert-probe-r5: FAIL (x)'`n" + $fill + "`$code = 1`nexit `$code`n")
    Assert-That 'R5 an exit with a computed code is not judged' ((Invoke-Gate $ruleHVar) -eq 0) 'expected 0'
    $ruleHString = New-Fixture 'assert-probe-r6.ps1' ("Write-Host 'assert-probe-r6: PASS'`nWrite-Host 'assert-probe-r6: FAIL (x)'`n" + $fill + "Write-Host 'a line that says exit 2 in prose'`n")
    Assert-That 'R6 the word exit inside a string is not a site' ((Invoke-Gate $ruleHString) -eq 0) 'expected 0'
    $ruleHComment = New-Fixture 'assert-probe-r7.ps1' ("Write-Host 'assert-probe-r7: PASS'`nWrite-Host 'assert-probe-r7: FAIL (x)'`n" + $fill + "# assert-probe-r7: FAIL (only in a comment)`nexit 1`n")
    Assert-That 'R7 a verdict that sits only in a comment is refused' ((Invoke-Gate $ruleHComment) -eq 1) 'expected 1'
    $ruleHJson = New-Fixture 'assert-probe-r8.ps1' ("Write-Host 'assert-probe-r8: PASS'`nWrite-Host 'assert-probe-r8: FAIL (x)'`n" + $fill + "`$report | ConvertTo-Json -Compress`nexit 1`n")
    Assert-That 'R8 an exit right after a rendered JSON document is exempt' ((Invoke-Gate $ruleHJson) -eq 0) 'expected 0'
    $ruleHThree = New-Fixture 'assert-probe-r9.ps1' ("Write-Host 'assert-probe-r9: PASS'`nWrite-Host 'assert-probe-r9: FAIL (x)'`n" + $fill + "exit 3`n")
    Assert-That 'R9 an exit 3 and an exit 2 are judged like an exit 1' (((Invoke-Gate $ruleHThree) -eq 1) -and ((Invoke-Gate (New-Fixture 'assert-probe-r10.ps1' ("Write-Host 'assert-probe-r10: PASS'`nWrite-Host 'assert-probe-r10: FAIL (x)'`n" + $fill + "exit 2`n")))) -eq 1) 'expected 1 for both'
    $ruleHNotCheck = New-Fixture 'helper-r11.ps1' ($fill + "exit 1`n")
    Assert-That 'R10 a script whose name is not assert-* is outside the rule' ((Invoke-Gate $ruleHNotCheck) -eq 0) 'expected 0'

    # --- H: live regression - the real tree stays clean (all 18 S1070 sites cured). ---
    $commentExit = New-Fixture 'comment-exit.ps1' '$coverage = $false # exit 2 means missing coverage'
    & $pwshExe -NoProfile -File $gate -Gate -Path $commentExit -ReasonBaseline 0 *> $null
    Assert-That 'C trailing comment is not an executable exit' ($LASTEXITCODE -eq 0) 'expected 0'
    . (Join-Path $repoRoot 'scripts/quality/lib/test-count-contract.ps1')
    $legacySummary = 'Write-Host ("sample.tests: {0} passed, {1} failed" -f $pass, $fail)'
    $legacyCounter = New-Fixture 'sample.tests.ps1' $legacySummary
    $legacyWriters = @(Get-LegacyTestCountWriter -Files @($legacyCounter) -RepoRoot $sandbox)
    Assert-That 'G1 format-string test counters are detected' ($legacyWriters.Count -eq 1) 'expected one writer'
    Assert-That 'G2 new legacy writer is refused' ((Invoke-Gate $legacyCounter) -eq 1) 'expected 1'
    $canonical = New-Fixture 'canonical.tests.ps1' 'Write-Host "sample: PASS (run=$($pass + $fail) skipped=$skip)"'
    Assert-That 'G3 canonical counts are accepted' ((Invoke-Gate $canonical) -eq 0) 'expected 0'
    $interpolated = New-Fixture 'interpolated.tests.ps1' 'Write-Host "sample: $pass passed, $fail failed"'
    Assert-That 'G4 interpolated legacy counts are refused' ((Invoke-Gate $interpolated) -eq 1) 'expected 1'
    $fixtureOnly = New-Fixture 'fixture.tests.ps1' ('$body = @' + "'`n" + $legacySummary + "`n'@`n")
    Assert-That 'G5 fixture body is not a writer' ((Invoke-Gate $fixtureOnly) -eq 0) 'expected 0'
    $commentOnly = New-Fixture 'comment.tests.ps1' ('# ' + $legacySummary)
    Assert-That 'G6 comments are not writers' ((Invoke-Gate $commentOnly) -eq 0) 'expected 0'
    $readerOnly = New-Fixture 'reader.tests.ps1' ('$result -match ''sample.tests: {0} passed, {1} failed''')
    Assert-That 'G7 reader assertion is not a writer' ((Invoke-Gate $readerOnly) -eq 0) 'expected 0'
    $aggregator = New-Fixture 'aggregate.ps1' 'Write-Host "aggregate: PASS ($pass passed, $skip skipped)"'
    Assert-That 'G8 check aggregator keeps check counts' ((Invoke-Gate $aggregator) -eq 0) 'expected 0'
    $resultPair = New-Fixture 'resultpair.tests.ps1' 'Write-Host ("RESULT | pass: {0} | fail: {1}" -f $pass, $fail)'
    Assert-That 'G12 the RESULT | pass: N | fail: M pair is refused' ((Invoke-Gate $resultPair) -eq 1) 'expected 1'
    $upperPair = New-Fixture 'upperpair.tests.ps1' 'Write-Host "PASS: $script:pass | FAIL: $script:fail"'
    Assert-That 'G13 the PASS: N | FAIL: M pair is refused' ((Invoke-Gate $upperPair) -eq 1) 'expected 1'
    $caseFailLine = New-Fixture 'casefail.tests.ps1' 'Write-Host "FAIL: $Name $Detail"'
    Assert-That 'G14 a per-case FAIL line is not a count' ((Invoke-Gate $caseFailLine) -eq 0) 'expected 0'
    $probeDiagnostic = New-Fixture 'probe.tests.ps1' 'Write-Host "sample.tests: probe failed:`n$probeOut"'
    Assert-That 'G8 diagnostic child output is not a count' ((Invoke-Gate $probeDiagnostic) -eq 0) 'expected 0'
    $assignedSummary = New-Fixture 'assigned.tests.ps1' ('$summary = "sample: $pass passed, $fail failed"' + "`n" + 'Write-Host $summary')
    Assert-That 'G8 assigned legacy summary is refused' ((Invoke-Gate $assignedSummary) -eq 1) 'expected 1'
    $assignedInvalid = New-Fixture 'assigned-invalid.tests.ps1' ('$summary = "sample: PASS (run=abc skipped=abc)"' + "`n" + 'Write-Host $summary')
    Assert-That 'G8 assigned malformed counters are refused' ((Invoke-Gate $assignedInvalid) -eq 1) 'expected 1'
    $extendedSummary = New-Fixture 'extended.tests.ps1' ('$summary = "sample: {0} passed, {1} failed" -f $pass, $fail' + "`n" + 'if ($skip -gt 0) { $summary += ", {0} case(s) skipped" -f $skip }' + "`n" + 'Write-Host $summary')
    Assert-That 'G15 a legacy summary extended with += is still refused' ((Invoke-Gate $extendedSummary) -eq 1) 'expected 1'
    $dashCases = New-Fixture 'dashcases.tests.ps1' 'Write-Host "sample.tests: PASS - $pass case(s)."'
    Assert-That 'G16 the PASS - N case(s) spelling is refused' ((Invoke-Gate $dashCases) -eq 1) 'expected 1'
    $dashFailOf = New-Fixture 'dashfailof.tests.ps1' 'Write-Host ("sample.tests: FAIL - {0} of {1} case(s) failed." -f $fail, $pass)'
    Assert-That 'G17 the FAIL - N of M case(s) spelling is refused' ((Invoke-Gate $dashFailOf) -eq 1) 'expected 1'
    $dashAssertions = New-Fixture 'dashassertions.tests.ps1' 'Write-Host ("sample: PASS - {0} assertions." -f $pass)'
    Assert-That 'G18 the PASS - N assertions spelling is refused' ((Invoke-Gate $dashAssertions) -eq 1) 'expected 1'
    $assertionProse = New-Fixture 'assertionprose.tests.ps1' 'Write-Host "sample: 3 assertion(s) failed across 2 case(s)"'
    Assert-That 'G19 assertion prose without a dash verdict is not a writer' ((Invoke-Gate $assertionProse) -eq 0) 'expected 0'
    $otherScope = New-Fixture 'scope.tests.ps1' ('$summary = "safe"; function Other { $summary = "other: 3 passed" }; Write-Host $summary')
    Assert-That 'G8 another function assignment does not change the writer' ((Invoke-Gate $otherScope) -eq 0) 'expected 0'
    $tableRow = New-Fixture 'wrapper.ps1' 'Write-Host ("pass {0} tests {1} failed {2} skipped {3}" -f 1, 2, 0, 0)'
    Assert-That 'G8 an intermediate table row is not a verdict' ((Invoke-Gate $tableRow) -eq 0) 'expected 0'
    $dispatcher = New-Fixture 'dispatcher.tests.ps1' 'Write-Host "dispatcher: 3 file(s) | failed: 0"'
    Assert-That 'G8 child-file counts are aggregator counts' ((Invoke-Gate $dispatcher) -eq 0) 'expected 0'
    foreach ($badCounts in @('run=abc skipped=abc', 'run=-1 skipped=0', 'run=1 skipped=0.5', 'skipped=0 run=1',
            'run={0:N0} skipped=0', 'run={0,4} skipped=0', 'run=$counts.Total skipped=0')) {
        $invalid = New-Fixture 'invalid.tests.ps1' ('Write-Host "sample: PASS (' + $badCounts + ')"')
        Assert-That "G8 malformed counters $badCounts are refused" ((Invoke-Gate $invalid) -eq 1) 'expected 1'
    }
    $decimalFormat = New-Fixture 'decimal.tests.ps1' 'Write-Host ("sample: PASS (run={0:D4} skipped={1})" -f 3, 0)'
    Assert-That 'G8 decimal-only numeric formatting is accepted' ((Invoke-Gate $decimalFormat) -eq 0) 'expected 0'
    $residue = Get-TestCountResidue -Writers $legacyWriters -Baseline @($legacyWriters[0].Key)
    Assert-That 'G9 exact residue is accepted' ($residue.New.Count -eq 0 -and $residue.Stale.Count -eq 0) 'expected clean residue'
    $stale = Get-TestCountResidue -Writers @() -Baseline @($legacyWriters[0].Key)
    Assert-That 'G10 cured writer makes residue stale' ($stale.Stale.Count -eq 1) 'expected stale entry'
    $replacement = @(Get-LegacyTestCountWriter -Files @($interpolated) -RepoRoot $sandbox)
    $swapped = Get-TestCountResidue -Writers $replacement -Baseline @($legacyWriters[0].Key)
    Assert-That 'G11 fixing one writer cannot pay for another' ($swapped.New.Count -eq 1 -and $swapped.Stale.Count -eq 1) 'expected new and stale'

    # --- I: Rule I empty-set form (S4378) ---
    $iNoForm = New-Fixture 'assert-sample-no-form.ps1' @'
param([string[]]$ChangedFiles)
exit 0
'@
    Assert-That 'I1 check with ChangedFiles and no form is refused' ((Invoke-Gate $iNoForm) -eq 1) 'expected 1'

    $iWithHelper = New-Fixture 'assert-sample-helper.ps1' @'
param([string[]]$ChangedFiles)
Write-Host "assert-sample-helper: PASS"
Write-Host "assert-sample-helper: FAIL"
Write-EmptySetPass -GateName 'assert-sample-helper'
exit 0
'@
    Assert-That 'I2 check with Write-EmptySetPass passes' ((Invoke-Gate $iWithHelper) -eq 0) 'expected 0'

    $iWithLiteral = New-Fixture 'assert-sample-literal.ps1' @'
param([string[]]$ChangedFiles)
Write-Host "assert-sample-literal: PASS"
Write-Host "assert-sample-literal: FAIL"
Write-Host "assert-sample-literal: PASS (0 file(s) inspected)"
exit 0
'@
    Assert-That 'I3 check with literal 0 file(s) inspected passes' ((Invoke-Gate $iWithLiteral) -eq 0) 'expected 0'

    $iCommentOnly = New-Fixture 'assert-sample-comment.ps1' @'
param([string[]]$ChangedFiles)
# Write-EmptySetPass -GateName 'assert-sample-comment'
# 0 file(s) inspected
exit 0
'@
    Assert-That 'I4 form only in comments is refused' ((Invoke-Gate $iCommentOnly) -eq 1) 'expected 1'

    $iNoParam = New-Fixture 'assert-sample-noparam.ps1' @'
param([switch]$Gate)
Write-Host "assert-sample-noparam: PASS"
Write-Host "assert-sample-noparam: FAIL"
exit 0
'@
    Assert-That 'I5 check without change-set parameter passes' ((Invoke-Gate $iNoParam) -eq 0) 'expected 0'

    # --- N: rules J and K (S4923, CHECK-VERDICT 2.13 and 2.15) - a wrapper maps the tool's outcomes
    # and a test-runner wrapper reports its skips. A -Path probe gates with empty baselines. ---
    Write-Host 'N: a native tool code handed on unmapped, and a test runner whose skips nobody reads, are refused' -ForegroundColor Yellow
    $kDirect = New-Fixture 'wrap-k-direct.ps1' @'
& "$PSScriptRoot/gradlew.bat" ':app_v2:assembleDebug'
exit $LASTEXITCODE
'@
    Assert-That 'N1 rule K refuses a forwarded gradle code' ((Invoke-Gate $kDirect) -eq 1) 'expected 1'
    $kHeld = New-Fixture 'wrap-k-held.ps1' @'
& adb devices
$code = $LASTEXITCODE
Write-Host 'done'
exit $code
'@
    Assert-That 'N2 rule K refuses a code held in a variable' ((Invoke-Gate $kHeld) -eq 1) 'expected 1'
    $kBranch = New-Fixture 'wrap-k-branch.ps1' @'
& python build.py
exit $(if ($LASTEXITCODE -ne 0) { $LASTEXITCODE } else { 0 })
'@
    Assert-That 'N3 rule K refuses a branch that hands the code on' ((Invoke-Gate $kBranch) -eq 1) 'expected 1'
    $kProperty = New-Fixture 'wrap-k-property.ps1' @'
$result = Invoke-ProcessWithTimeout -FilePath $gradlew -TimeoutSeconds 60
exit $result.ExitCode
'@
    Assert-That 'N4 rule K refuses a process result .ExitCode' ((Invoke-Gate $kProperty) -eq 1) 'expected 1'
    $kMapped = New-Fixture 'wrap-k-mapped.ps1' @'
& "$PSScriptRoot/gradlew.bat" ':app_v2:assembleDebug'
if ($LASTEXITCODE -ne 0) {
    Write-Host 'wrap-k-mapped: FAIL'
    exit 1
}
exit 0
'@
    Assert-That 'N5 rule K spares a mapping to constants' ((Invoke-Gate $kMapped) -eq 0) 'expected 0'
    $kScript = New-Fixture 'wrap-k-script.ps1' @'
& adb devices
& (Join-Path $PSScriptRoot 'child.ps1')
exit $LASTEXITCODE
'@
    Assert-That 'N6 rule K spares the code of a .ps1 child' ((Invoke-Gate $kScript) -eq 0) 'expected 0'
    $kComment = New-Fixture 'wrap-k-comment.ps1' @'
& adb devices
# never: exit $LASTEXITCODE
exit 0
'@
    Assert-That 'N7 rule K spares a comment' ((Invoke-Gate $kComment) -eq 0) 'expected 0'

    $jBlind = New-Fixture 'wrap-j-blind.ps1' @'
& "$PSScriptRoot/gradlew.bat" ':app_v2:testStandardDebugUnitTest'
if ($LASTEXITCODE -ne 0) { Write-Host 'wrap-j-blind: FAIL'; exit 1 }
Write-Host 'wrap-j-blind: PASS'
exit 0
'@
    Assert-That 'N8 rule J refuses a Gradle test wrapper that reads no skip counter' ((Invoke-Gate $jBlind) -eq 1) 'expected 1'
    $jCounted = New-Fixture 'wrap-j-counted.ps1' @'
& "$PSScriptRoot/gradlew.bat" ':app_v2:testStandardDebugUnitTest'
$outcome = Get-JUnitSuiteOutcome -ResultsDir $PSScriptRoot
Write-Host "wrap-j-counted: PASS (run=$($outcome.Run) skipped=$($outcome.Skipped))"
exit 0
'@
    Assert-That 'N9 rule J accepts a wrapper that reads and prints the count' ((Invoke-Gate $jCounted) -eq 0) 'expected 0'
    $jMute = New-Fixture 'wrap-j-mute.ps1' @'
Invoke-Pester -Path $PSScriptRoot -PassThru | ForEach-Object { $_.SkippedCount }
# prints skipped=0
exit 0
'@
    Assert-That 'N10 rule J refuses a count that only a comment prints' ((Invoke-Gate $jMute) -eq 1) 'expected 1'
    $jBuild = New-Fixture 'wrap-j-build.ps1' @'
& "$PSScriptRoot/gradlew.bat" ':app_v2:assembleDebug'
exit 0
'@
    Assert-That 'N11 rule J spares a Gradle call that runs no test task' ((Invoke-Gate $jBuild) -eq 0) 'expected 0'

    . (Join-Path $repoRoot 'scripts/quality/lib/runner-wrapper-contract.ps1')
    $kFound = @(Get-UnmappedExitForward -Files @($kDirect) -RepoRoot $sandbox)
    $kExact = Get-TestCountResidue -Writers $kFound -Baseline @('# header', $kFound[0].Key)
    Assert-That 'N12 a listed finding is accepted residue' ($kExact.New.Count -eq 0 -and $kExact.Stale.Count -eq 0) 'expected clean residue'
    $kCured = Get-TestCountResidue -Writers @(Get-UnmappedExitForward -Files @($kMapped) -RepoRoot $sandbox) -Baseline @($kFound[0].Key)
    Assert-That 'N13 a cured wrapper makes its baseline line stale' ($kCured.Stale.Count -eq 1) 'expected stale entry'
    $jFound = @(Get-SkipBlindRunnerWrapper -Files @($jBlind) -RepoRoot $sandbox)
    $jCured = Get-TestCountResidue -Writers @(Get-SkipBlindRunnerWrapper -Files @($jCounted) -RepoRoot $sandbox) -Baseline @($jFound[0].Key)
    Assert-That 'N14 a cured runner wrapper makes its baseline line stale' ($jCured.Stale.Count -eq 1) 'expected stale entry'
    $kTwice = New-Fixture 'wrap-k-twice.ps1' @'
& adb devices
if ($args) { exit $LASTEXITCODE }
exit $LASTEXITCODE
'@
    $twiceKeys = @(Get-UnmappedExitForward -Files @($kTwice) -RepoRoot $sandbox | ForEach-Object Key)
    Assert-That 'N15 a second identical site cannot hide behind one baseline line' ($twiceKeys.Count -eq 2 -and $twiceKeys[0] -ne $twiceKeys[1]) "got $($twiceKeys -join ' ; ')"

    Write-Host 'H: the repository scripts/ tree has no unreachable exit site' -ForegroundColor Yellow
    $liveVerdict = & $pwshExe -NoProfile -File $gate -Gate -Quiet 2>&1
    Assert-That 'H1 repo scan exits 0' ($LASTEXITCODE -eq 0) "expected 0, got $LASTEXITCODE; $($liveVerdict -join ' | ')"
}
finally {
    Remove-FmsFileDoItem -Path $sandbox -Permanent -IgnoreErrors
    Write-Host 'sandbox removed' -ForegroundColor DarkGray
}

Write-Host ''
if ($script:fail -eq 0) {
    Write-Host "assert-exit-contract tests: PASS (run=$($script:pass + $script:fail) skipped=0)" -ForegroundColor Green
    exit 0
}
Write-Host "assert-exit-contract tests: FAIL (run=$($script:pass + $script:fail) skipped=0)" -ForegroundColor Red
exit 1
