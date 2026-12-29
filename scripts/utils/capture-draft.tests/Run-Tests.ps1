#requires -Version 7.0
<#
.SYNOPSIS
    S3151: contract suite for capture-draft.ps1 against a throwaway project root.

.DESCRIPTION
    The fixture holds the repository's profile, both templates and the catalog forwarders, so the
    real harness allocates ids and writes the journal - inside the fixture, never PLAN/ here.

    Exit codes:
      0  every case passed.
      1  at least one case failed.
      2  cannot verify - the subject script or a fixture source is missing.
#>
[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name Add-FmsFileDoContent -Value Add-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Write-FmsFileDoBytes { param([string]$Path,[byte[]]$Bytes) [IO.File]::WriteAllBytes($Path,$Bytes) }; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } }; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\filedo-cli.ps1')

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..')).Path
$subject = Join-Path $repoRoot 'scripts/utils/capture-draft.ps1'
$sources = @(
    '.sza-profile.json',
    '.claude/templates/draft-spec.md',
    '.claude/templates/compact-bugfix-spec.md',
    'scripts/spec_catalog/insert.ps1',
    'scripts/spec_catalog/search.ps1',
    'scripts/spec_catalog/update.ps1',
    'scripts/add_to_dev_log.ps1'
)
foreach ($rel in @('scripts/utils/capture-draft.ps1') + $sources) {
    if (-not (Test-FmsFileDoPath -LiteralPath (Join-Path $repoRoot $rel))) { Write-Host "cannot verify: $rel is missing."; exit 2 }
}
$pwshExe = if (Test-FmsFileDoPath "$env:ProgramFiles\PowerShell\7\pwsh.exe") { "$env:ProgramFiles\PowerShell\7\pwsh.exe" } else { 'pwsh' }

$fixture = Join-Path $repoRoot "temp/scratch/capture-draft-tests-$PID"
if (Test-FmsFileDoPath -LiteralPath $fixture) { Remove-FmsFileDoItem -Path $fixture -Permanent }
foreach ($rel in $sources) {
    $dest = Join-Path $fixture $rel
    New-FmsFileDoItem -ItemType Directory -Force -Path (Split-Path -Parent $dest) | Out-Null
    Copy-FmsFileDoItem -Source (Join-Path $repoRoot $rel) -Destination $dest -Replace -Permanent
}
New-FmsFileDoItem -ItemType Directory -Force -Path (Join-Path $fixture 'PLAN'), (Join-Path $fixture 'dev'), (Join-Path $fixture 'temp') | Out-Null
Set-FmsFileDoContent -LiteralPath (Join-Path $fixture 'PLAN/spec-catalog.jsonl') -Value '' -NoNewline
$catalog = Join-Path $fixture 'PLAN/spec-catalog.jsonl'
. (Join-Path $repoRoot 'scripts/utils/ticket-id-grammar.ps1')
$idFrag = Get-TicketIdFragment -RepoRoot $fixture

$failures = 0
function Assert-That([string]$Name, [bool]$Ok, [string]$Detail) {
    if ($Ok) { Write-Host "  PASS  $Name" }
    else { Write-Host "  FAIL  $Name - $Detail"; $script:failures++ }
}
function Invoke-Subject([string[]]$Arguments) {
    $out = & $pwshExe -NoProfile -File $subject -RepoRoot $fixture @Arguments 2>&1 | Out-String
    return [pscustomobject]@{ Code = [int]$LASTEXITCODE; Out = $out.Trim() }
}
function Get-SpecText([string]$Out) {
    $id = [regex]::Match($Out, "^($idFrag) ", 'Multiline').Groups[1].Value
    $file = @(Get-FmsFileDoChildItem -LiteralPath (Join-Path $fixture 'PLAN') -Filter "${id}_*.md" -File)
    if (-not $id -or $file.Count -ne 1) { return $null }
    return (Read-FmsFileDoText ($file[0].FullName) ([System.Text.Encoding]::UTF8))
}

try {
    $r = Invoke-Subject @('-Slug', 'thumbnail-preload-idea', '-Text', 'plain idea')
    $spec = Get-SpecText $r.Out
    Assert-That 'feature slug creates a Draft from draft-spec.md' ($r.Code -eq 0 -and $spec -and $spec -match "# Черновик: (?:$idFrag) - thumbnail-preload-idea" -and $spec -match '\*\*Priority:\*\* 50' -and $spec -notmatch '\{\{') "exit $($r.Code): $($r.Out)"
    Assert-That 'feature output is the one fixed line' ($r.Out -match "^(?:$idFrag) thumbnail-preload-idea - Draft\. Captured: 10 chars \+ 0 attachment\(s\)\.$") $r.Out

    $r = Invoke-Subject @('-Slug', 'bugfix-grid-crash', '-Text', 'crash on rotate')
    $spec = Get-SpecText $r.Out
    Assert-That 'bugfix slug uses the compact template at priority 90' ($r.Code -eq 0 -and $spec -and $spec -match "compact bugfix\): (?:$idFrag) - bugfix-grid-crash" -and $spec -match '\*\*Priority:\*\* 90' -and $spec -notmatch '<Sxxxx>|Вложения') "exit $($r.Code): $($r.Out)"

    $verbatim = "Строка с ёлкой и «кавычками» и `"двойными`" и 'одинарными'`n`$env:X {{ID}} a.b* [x]`n"
    $textFile = Join-Path $fixture 'text.txt'
    (Write-FmsFileDoText ($textFile) ($verbatim) ([System.Text.UTF8Encoding]::new($false)))
    $attachment = Join-Path $fixture 'shot.png'
    (Write-FmsFileDoBytes ($attachment) ([byte[]](1, 2, 3)))
    $r = Invoke-Subject @('-Slug', 'verbatim-capture-check', '-TextFile', $textFile, '-Attach', $attachment)
    $spec = Get-SpecText $r.Out
    Assert-That 'text lands byte-for-byte' ($r.Code -eq 0 -and $spec -and $spec.Contains($verbatim)) "exit $($r.Code): $($r.Out)"
    $attachId = [regex]::Match($r.Out, "^($idFrag) ", 'Multiline').Groups[1].Value
    $copied = Join-Path $fixture "PLAN/${attachId}_verbatim-capture-check/attachments/01__shot.png"
    Assert-That 'attachment is copied and linked' ((Test-FmsFileDoPath -LiteralPath $copied) -and $spec -match 'attachments/01__shot\.png' -and $r.Out -match '1 attachment') $r.Out

    $before = @(Get-FmsFileDoContent -LiteralPath $catalog | Where-Object { $_ }).Count
    $r = Invoke-Subject @('-Slug', 'Bad_Slug', '-Text', 'x')
    Assert-That 'bad slug exits 2 and inserts nothing' ($r.Code -eq 2 -and @(Get-FmsFileDoContent -LiteralPath $catalog | Where-Object { $_ }).Count -eq $before) "exit $($r.Code): $($r.Out)"

    $r = Invoke-Subject @('-Slug', 'dedup-probe-only', '-Text', 'x', '-DedupQuery', 'thumbnail-preload', '-WhatIf')
    Assert-That 'dedup with -WhatIf reports hits and creates nothing' ($r.Code -eq 0 -and $r.Out -match "dedup: (?:$idFrag) Draft thumbnail-preload-idea" -and @(Get-FmsFileDoContent -LiteralPath $catalog | Where-Object { $_ }).Count -eq $before) "exit $($r.Code): $($r.Out)"

    # S3308. The closed-status refusal. The fixture's journal gets one row in a closed status
    # written straight in: the transition scripts are not part of this fixture, and what the
    # refusal reads is the journal row, not the path the row arrived by.
    $closedRow = '{"id":"S9900","name":"grid-rotation-crash-closed","status":"Verified","priority":90,"tier":1,"file":"PLAN/S9900_grid-rotation-crash-closed.md","created":"2026-01-01","updated":"2026-01-02","closed_at":"2026-01-02"}'
    Add-FmsFileDoContent -LiteralPath $catalog -Value $closedRow
    $before = @(Get-FmsFileDoContent -LiteralPath $catalog | Where-Object { $_ }).Count

    $r = Invoke-Subject @('-Slug', 'bugfix-grid-rotation-again', '-Text', 'x', '-DedupQuery', 'grid-rotation-crash-closed')
    $after = @(Get-FmsFileDoContent -LiteralPath $catalog | Where-Object { $_ }).Count
    Assert-That 'a closed-status hit refuses with exit 3 and writes nothing' ($r.Code -eq 3 -and $after -eq $before -and $r.Out -match 'S9900' -and $r.Out -match 'Verified') "exit $($r.Code): $($r.Out)"
    Assert-That 'the refusal names its override switch' ($r.Out -match 'AllowClosedDuplicate') $r.Out

    $r = Invoke-Subject @('-Slug', 'bugfix-grid-rotation-regression', '-Text', 'x', '-DedupQuery', 'grid-rotation-crash-closed', '-AllowClosedDuplicate')
    $after = @(Get-FmsFileDoContent -LiteralPath $catalog | Where-Object { $_ }).Count
    Assert-That 'the override captures the regression anyway' ($r.Code -eq 0 -and $after -eq ($before + 1)) "exit $($r.Code): $($r.Out)"

    $before = $after
    $r = Invoke-Subject @('-Slug', 'open-hit-still-captures', '-Text', 'x', '-DedupQuery', 'thumbnail-preload')
    $after = @(Get-FmsFileDoContent -LiteralPath $catalog | Where-Object { $_ }).Count
    Assert-That 'a hit on an open ticket only prints and still captures' ($r.Code -eq 0 -and $after -eq ($before + 1) -and $r.Out -match "dedup: (?:$idFrag) Draft") "exit $($r.Code): $($r.Out)"

    # S3782. The verification level lands as one header line under Tier.
    $r = Invoke-Subject @('-Slug', 'bugfix-verify-line', '-Text', 'x', '-Verify', 'build - static findings')
    $spec = Get-SpecText $r.Out
    Assert-That '-Verify writes the header line right under Tier' ($r.Code -eq 0 -and $spec -and $spec -match '(?m)^\*\*Tier:\*\* [^\r\n]+\r?\n\*\*Verify:\*\* build - static findings\r?$') "exit $($r.Code): $($r.Out)"
    $r = Invoke-Subject @('-Slug', 'bugfix-verify-bad', '-Text', 'x', '-Verify', 'sometimes')
    Assert-That 'a malformed -Verify exits 2' ($r.Code -eq 2) "exit $($r.Code): $($r.Out)"

    # S4193. Every capture carries a complexity level: the runner reads it at each launch, and a
    # ticket without one would never reach the post-research checkpoint that revises it.
    $r = Invoke-Subject @('-Slug', 'complexity-default-line', '-Text', 'x')
    $spec = Get-SpecText $r.Out
    Assert-That 'a capture with no -Complexity writes the default medium line under Tier' ($r.Code -eq 0 -and $spec -and $spec -match '(?m)^\*\*Tier:\*\* [^\r\n]+\r?\n\*\*Complexity:\*\* medium - not assessed at capture\r?$') "exit $($r.Code): $($r.Out)"
    $r = Invoke-Subject @('-Slug', 'bugfix-complexity-with-verify', '-Text', 'x', '-Verify', 'build - known fix', '-Complexity', 'light - one known line')
    $spec = Get-SpecText $r.Out
    Assert-That '-Complexity lands directly after the Verify line' ($r.Code -eq 0 -and $spec -and $spec -match '(?m)^\*\*Verify:\*\* build - known fix\r?\n\*\*Complexity:\*\* light - one known line\r?$') "exit $($r.Code): $($r.Out)"
    $r = Invoke-Subject @('-Slug', 'bugfix-complexity-bad', '-Text', 'x', '-Complexity', 'trivial - nope')
    Assert-That 'a malformed -Complexity exits 2' ($r.Code -eq 2) "exit $($r.Code): $($r.Out)"
    # TASK-FLOW rule 51: a split child is captured with its grade, and a grade the queue would read as another number is refused.
    $r = Invoke-Subject @('-Slug', 'complexity-grade-line', '-Text', 'x', '-Complexity', '42 - one bounded slice')
    $spec = Get-SpecText $r.Out
    Assert-That 'a numeric grade is written as given' ($r.Code -eq 0 -and $spec -and $spec -match '(?m)^\*\*Complexity:\*\* 42 - one bounded slice\r?$') "exit $($r.Code): $($r.Out)"
    foreach ($badGrade in @('101 - too high', '4 - one digit')) {
        $r = Invoke-Subject @('-Slug', 'complexity-grade-bad', '-Text', 'x', '-Complexity', $badGrade)
        Assert-That "the grade '$badGrade' exits 2" ($r.Code -eq 2) "exit $($r.Code): $($r.Out)"
    }

    # S3782. One open batch per name: the second capture appends, a closed one is never touched.
    $before = @(Get-FmsFileDoContent -LiteralPath $catalog | Where-Object { $_ }).Count
    $r1 = Invoke-Subject @('-Slug', 'bugfix-audit-device-player', '-Text', 'first slice findings', '-AppendToOpen')
    $r2 = Invoke-Subject @('-Slug', 'bugfix-audit-device-player', '-Text', 'second slice findings', '-AppendToOpen')
    $after = @(Get-FmsFileDoContent -LiteralPath $catalog | Where-Object { $_ }).Count
    $spec = Get-SpecText $r1.Out
    $firstId = [regex]::Match($r1.Out, "^($idFrag) ", 'Multiline').Groups[1].Value
    Assert-That '-AppendToOpen creates once, then appends into the open ticket' ($r1.Code -eq 0 -and $r2.Code -eq 0 -and $after -eq ($before + 1) -and $r2.Out -match "^$firstId .* - appended \(Draft\)" -and $spec -match '(?s)first slice findings.*\*\*Дописано:\*\* \d{4}-\d{2}-\d{2}\s+second slice findings\s+---\s+## 1\.') "r1 $($r1.Code): $($r1.Out) | r2 $($r2.Code): $($r2.Out)"

    # CRLF lines in a captured text must not leave the spec with mixed endings, and an append must still find the rule.
    $r1 = Invoke-Subject @('-Slug', 'bugfix-audit-mixed-endings', '-Text', "line one`r`nline two", '-AppendToOpen')
    $r2 = Invoke-Subject @('-Slug', 'bugfix-audit-mixed-endings', '-Text', "late one`r`nlate two", '-AppendToOpen')
    $spec = Get-SpecText $r1.Out
    $cr = ([regex]::Matches([string]$spec, "`r")).Count
    $lf = ([regex]::Matches([string]$spec, "`n")).Count
    Assert-That 'a CRLF text keeps one line ending per spec and still appends' ($r1.Code -eq 0 -and $r2.Code -eq 0 -and $r2.Out -match ' - appended \(Draft\)' -and ($cr -eq 0 -or $cr -eq $lf) -and $spec -match '(?s)line two.*late two\s+---') "r1 $($r1.Code): $($r1.Out) | r2 $($r2.Code): $($r2.Out) | cr=$cr lf=$lf"

    # An agent-parked finding is an ordinary Draft the runner may take; BlockQuestions is reserved for a real owner question.
    $r = Invoke-Subject @('-Slug', 'parked-finding-idea', '-Text', 'out-of-scope symptom')
    $draftId = [regex]::Match($r.Out, "^($idFrag) ", 'Multiline').Groups[1].Value
    $draftRow = @(Get-FmsFileDoContent -LiteralPath $catalog | Where-Object { $_ -match "`"id`":`"$draftId`"" } | Select-Object -Last 1)
    Assert-That 'a capture stays Draft with no block note' ($r.Code -eq 0 -and $r.Out -match "^(?:$idFrag) parked-finding-idea - Draft\." -and $draftRow.Count -eq 1 -and $draftRow[0] -match '"status":"Draft"' -and $draftRow[0] -notmatch 'statusNote') "exit $($r.Code): $($r.Out) | row: $draftRow"
    $r = Invoke-Subject @('-Slug', 'parked-flag-retired', '-Text', 'x', '-Parked')
    Assert-That 'the retired -Parked switch is refused' ($r.Code -ne 0) "exit $($r.Code): $($r.Out)"

    $closedBatch = '{"id":"S9901","name":"bugfix-audit-device-browse","status":"BlockNeedUserTest","priority":90,"tier":3,"file":"PLAN/S9901_bugfix-audit-device-browse.md","created":"2026-01-01","updated":"2026-01-02"}'
    Add-FmsFileDoContent -LiteralPath $catalog -Value $closedBatch
    $r = Invoke-Subject @('-Slug', 'bugfix-audit-device-browse', '-Text', 'late findings', '-AppendToOpen')
    Assert-That '-AppendToOpen never appends past Approved and takes the next free name' ($r.Code -eq 0 -and $r.Out -match "^(?:$idFrag) bugfix-audit-device-browse-2 - Draft\.") "exit $($r.Code): $($r.Out)"
}
finally {
    Remove-FmsFileDoItem -Path $fixture -Permanent -IgnoreErrors
}

if ($failures) { Write-Host "capture-draft suite: $failures failure(s)"; exit 1 }
Write-Host 'capture-draft suite: PASS'
exit 0
