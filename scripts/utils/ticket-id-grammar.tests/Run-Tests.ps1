#requires -Version 7.0
# Subject: scripts/utils/ticket-id-grammar.ps1, scripts/utils/ticket_id_grammar.py
<#
.SYNOPSIS
    Regression suite for the profile-driven ticket-id grammar helpers and consumers (S4689).

.DESCRIPTION
    Verifies both PowerShell (scripts/utils/ticket-id-grammar.ps1) and Python
    (scripts/utils/ticket_id_grammar.py) grammar readers against the live profile and a migrated
    sandbox (.sza-profile.json with ^FMSAND-\d{4}$ and legacy ^S\d{4}$), plus end-to-end checks on
    assert-no-ticket-logs.ps1, assert-no-release-probes.ps1, post-change-closure-ledger.ps1,
    check-child-context.ps1, start-detached.ps1, resolve-ticket-module.ps1, ticket-cost.ps1,
    ticket_cost.py, and play_publishing.py.

.NOTES
    Exit codes:
      0 - all cases passed.
      1 - one or more assertions failed.
      2 - cannot verify (required scripts or Python interpreter missing).
#>
[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\filedo-cli.ps1')

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..')).Path
$grammarPs1 = Join-Path $repoRoot 'scripts/utils/ticket-id-grammar.ps1'
$grammarPy = Join-Path $repoRoot 'scripts/utils/ticket_id_grammar.py'
if (-not (Test-FmsFileDoPath -LiteralPath $grammarPs1) -or -not (Test-FmsFileDoPath -LiteralPath $grammarPy)) {
    Write-Error 'ticket-id-grammar.tests: missing grammar helper script(s).' -ErrorAction Continue
    exit 2
}

$pwshExe = if (Test-FmsFileDoPath "$env:ProgramFiles\PowerShell\7\pwsh.exe") {
    "$env:ProgramFiles\PowerShell\7\pwsh.exe"
} else { 'pwsh' }

. (Join-Path $repoRoot 'scripts/utils/lib/python-interpreter.ps1')
$pythonExe = Get-WorkingPythonPath
if (-not $pythonExe) {
    Write-Error 'ticket-id-grammar.tests: python not found on PATH.' -ErrorAction Continue
    exit 2
}

. $grammarPs1

$script:run = 0
$script:fail = 0
function Assert-That([string]$Name, [bool]$Condition, [string]$Detail = '') {
    $script:run++
    if ($Condition) {
        Write-Host "  PASS  $Name" -ForegroundColor Green
    } else {
        $script:fail++
        Write-Host "  FAIL  $Name`n        $Detail" -ForegroundColor Red
    }
}

$sandbox = Join-Path $repoRoot ("temp/scratch/ticket-id-grammar-tests-{0}" -f [guid]::NewGuid().ToString('N'))
$priorSzaRoot = $env:SZA_PROJECT_ROOT
try {
    New-FmsFileDoItem -ItemType Directory -Force -Path $sandbox | Out-Null

    # 1. Live repository profile (^S\d{4}$).
    $livePatterns = @(Get-TicketIdPatterns -RepoRoot $repoRoot)
    Assert-That '1. live profile resolves at least one pattern' ($livePatterns.Count -ge 1) ($livePatterns -join ',')
    Assert-That '1b. live profile accepts S4689' (Test-TicketId -Id 'S4689' -RepoRoot $repoRoot) 'S4689 rejected'

    # 2. Migrated sandbox profile (^FMSAND-\d{4}$ + legacy ^S\d{4}$).
    $migratedProfile = @{
        version = '1'
        projectName = 'FastMediaSorter_mob_v2'
        envPrefix = 'FMS'
        grammar = @{
            ticketIdPattern = '^FMSAND-\d{4}$'
            legacyTicketIdPatterns = @('^S\d{4}$')
        }
        probes = @{
            enabled = $true
            scanRoots = @('app_v2', 'wear')
            sourceRoots = @('app_v2/src', 'wear/src')
            sourceExtensions = @('.kt')
            openerRegex = 'Timber\.(?<level>[iwed])\('
            formRegex = '^Timber\.d\(\s*"(?<id>(?:FMSAND-|S)(?<num>\d{4})):'
            formRegexForId = '^Timber\.d\(\s*"{Id}:'
            tagRegex = 'Timber\.d\("(?:FMSAND-|S)\d{4}:'
            templateRegex = '^Timber\.d\(\s*"(?<ticket>(?:FMSAND-|S)\d{4}):\s*(?<message>(?:\\.|[^"\\])*)"'
            ownLineRegex = '^(timber\.log\.)?Timber\.d\(.*\)$'
        }
    } | ConvertTo-Json -Depth 6
    (Write-FmsFileDoText ((Join-Path $sandbox '.sza-profile.json')) ($migratedProfile) ([Text.UTF8Encoding]::new($false)))

    Assert-That '2a. migrated sandbox accepts FMSAND-9001' (Test-TicketId -Id 'FMSAND-9001' -RepoRoot $sandbox) 'FMSAND-9001 rejected'
    Assert-That '2b. migrated sandbox accepts legacy S9001' (Test-TicketId -Id 'S9001' -RepoRoot $sandbox) 'S9001 rejected'
    Assert-That '2c. migrated sandbox rejects OTHER-9001' (-not (Test-TicketId -Id 'OTHER-9001' -RepoRoot $sandbox)) 'OTHER-9001 accepted'
    Assert-That '2d. migrated sandbox rejects FMSAND-90010' (-not (Test-TicketId -Id 'FMSAND-90010' -RepoRoot $sandbox)) 'FMSAND-90010 accepted'

    $tokRx = Get-TicketIdTokenRegex -RepoRoot $sandbox
    $tokHits = @($tokRx.Matches('MigrateS0059UseCase XFMSAND-0001 FMSAND-9001 S0059') | ForEach-Object { $_.Groups['id'].Value })
    Assert-That '2e. token regex skips embedded ids and captures FMSAND-9001 + S0059' (($tokHits -join ',') -eq 'FMSAND-9001,S0059') ($tokHits -join ',')
    Assert-That '2f. display helper formats FMSAND-#### / S####' ((Get-TicketIdDisplay -RepoRoot $sandbox) -eq 'FMSAND-#### / S####') (Get-TicketIdDisplay -RepoRoot $sandbox)

    # 3. assert-no-ticket-logs.ps1 in migrated sandbox.
    foreach ($dir in @('PLAN', 'scripts/quality/lib', 'scripts/utils', 'app_v2/src/main/java/p', 'wear/src/main/java/p', 'temp/metrics')) {
        New-FmsFileDoItem -ItemType Directory -Force -Path (Join-Path $sandbox $dir) | Out-Null
    }
    Copy-FmsFileDoItem -Source (Join-Path $repoRoot 'scripts/quality/assert-no-ticket-logs.ps1') -Destination (Join-Path $sandbox 'scripts/quality') -Replace -Permanent
    Copy-FmsFileDoItem -Source (Join-Path $repoRoot 'scripts/quality/assert-no-release-probes.ps1') -Destination (Join-Path $sandbox 'scripts/quality') -Replace -Permanent
    Copy-FmsFileDoItem -Source (Join-Path $repoRoot 'scripts/quality/lib/absent-input.ps1') -Destination (Join-Path $sandbox 'scripts/quality/lib') -Replace -Permanent
    Copy-FmsFileDoItem -Source (Join-Path $repoRoot 'scripts/quality/lib/changed-files.ps1') -Destination (Join-Path $sandbox 'scripts/quality/lib') -Replace -Permanent
    Copy-FmsFileDoItem -Source (Join-Path $repoRoot 'scripts/quality/lib/blockneedusertest-probes.ps1') -Destination (Join-Path $sandbox 'scripts/quality/lib') -Replace -Permanent
    Copy-FmsFileDoItem -Source $grammarPs1 -Destination (Join-Path $sandbox 'scripts/utils') -Replace -Permanent
    Copy-FmsFileDoItem -Source (Join-Path $repoRoot 'scripts/utils/filedo-cli.ps1') -Destination (Join-Path $sandbox 'scripts/utils') -Replace -Permanent
    Copy-FmsFileDoItem -Source (Join-Path $repoRoot 'scripts/utils/filedo-cli-steps.ps1') -Destination (Join-Path $sandbox 'scripts/utils') -Replace -Permanent
    (Write-FmsFileDoText ((Join-Path $sandbox 'scripts/quality/blockneedusertest-probe-baseline.txt')) ('') ([Text.UTF8Encoding]::new($false)))
    $catRows = @(
        '{"id":"FMSAND-9001","name":"allowed","status":"BlockNeedUserTest","priority":50,"tier":2,"file":"PLAN/FMSAND-9001_allowed.md"}'
        '{"id":"FMSAND-9002","name":"info-log","status":"In Progress","priority":50,"tier":2,"file":"PLAN/FMSAND-9002_info-log.md"}'
        '{"id":"FMSAND-9003","name":"stale","status":"Implemented","priority":50,"tier":2,"file":"PLAN/FMSAND-9003_stale.md"}'
        '{"id":"S9004","name":"legacy-allowed","status":"BlockNeedUserTest","priority":50,"tier":2,"file":"PLAN/S9004_legacy-allowed.md"}'
    ) -join "`n"
    (Write-FmsFileDoText ((Join-Path $sandbox 'PLAN/spec-catalog.jsonl')) ($catRows + "`n") ([Text.UTF8Encoding]::new($false)))
    $ktPhone = @(
        'package p'
        'import timber.log.Timber'
        'fun f() {'
        '    Timber.d("FMSAND-9001: allowed probe")'
        '    Timber.i("FMSAND-9002: forbidden info")'
        '    Timber.d("FMSAND-9003: stale probe")'
        '    Timber.d("S9004: legacy allowed probe")'
        '}'
    ) -join "`n"
    (Write-FmsFileDoText ((Join-Path $sandbox 'app_v2/src/main/java/p/Sample.kt')) ($ktPhone + "`n") ([Text.UTF8Encoding]::new($false)))

    $logGateOut = & $pwshExe -NoProfile -File (Join-Path $sandbox 'scripts/quality/assert-no-ticket-logs.ps1') -Gate 2>&1 | Out-String
    $logGateCode = $LASTEXITCODE
    Assert-That '3. assert-no-ticket-logs flags FMSAND-9002 + FMSAND-9003 and allows FMSAND-9001 + S9004' (
        $logGateCode -eq 1 -and
        $logGateOut -match 'FMSAND-9002' -and
        $logGateOut -match 'FMSAND-9003' -and
        $logGateOut -notmatch '\[FMSAND-9001\]' -and
        $logGateOut -notmatch '\[S9004\]'
    ) "exit=$logGateCode`n$logGateOut"

    # 4. assert-no-release-probes.ps1 in migrated sandbox (wear).
    $ktWear = "package p`nimport timber.log.Timber`nfun w() {`n    Timber.d(`"FMSAND-9001: wear probe`")`n}`n"
    (Write-FmsFileDoText ((Join-Path $sandbox 'wear/src/main/java/p/WearProbe.kt')) ($ktWear) ([Text.UTF8Encoding]::new($false)))
    $relProbeOut = & $pwshExe -NoProfile -File (Join-Path $sandbox 'scripts/quality/assert-no-release-probes.ps1') -Module wear 2>&1 | Out-String
    $relProbeCode = $LASTEXITCODE
    Assert-That '4. assert-no-release-probes detects FMSAND-9001 in wear' ($relProbeCode -eq 1 -and $relProbeOut -match '\[FMSAND-9001\]') "exit=$relProbeCode`n$relProbeOut"

    # 5. post-change-closure-ledger.ps1 accepts FMSAND-9001.
    Copy-FmsFileDoItem -Source (Join-Path $repoRoot 'scripts/quality/lib/post-change-closure-ledger.ps1') -Destination (Join-Path $sandbox 'scripts/quality/lib') -Replace -Permanent
    $sandboxLedger = (Join-Path $sandbox 'scripts/quality/lib/post-change-closure-ledger.ps1')
    $ledgerCheck = & $pwshExe -NoProfile -Command @"
        `$env:SZA_PROJECT_ROOT = '$($sandbox.Replace("'", "''"))'
        `$env:FMS_POSTCHANGE_NO_REUSE = '0'
        . '$($sandboxLedger.Replace("'", "''"))'
        `$fp = [pscustomobject]@{ changeType='Script'; module='app_v2'; scoped=`$true; tier='Fast'; head=''; files=@(); deleted=@() }
        Add-ClosureLedgerRecord -Target 'FMSAND-9001' -Fingerprint `$fp -RunId 'run1' -ElapsedMs 10 -Protocol 'p.log'
        `$hit = Find-ReusableClosure -Target 'FMSAND-9001' -Fingerprint `$fp
        if (`$null -ne `$hit -and `$hit.RunId -eq 'run1') { 'LEDGER_OK' } else { 'LEDGER_MISS' }
"@ 2>&1 | Out-String
    Assert-That '5. closure ledger accepts FMSAND-9001 target' ($LASTEXITCODE -eq 0 -and $ledgerCheck -match 'LEDGER_OK') $ledgerCheck

    # 6. check-child-context.ps1 accepts FMSAND-9001 under migrated SZA_PROJECT_ROOT.
    $ctxCheck = & $pwshExe -NoProfile -Command "`$env:SZA_PROJECT_ROOT = '$($sandbox.Replace("'", "''"))'; & '$(Join-Path $repoRoot 'scripts/utils/check-child-context.ps1')' -Id FMSAND-9001 -Kind stage" 2>&1 | Out-String
    Assert-That '6. check-child-context accepts FMSAND-9001 id format' ($ctxCheck -notmatch '-Id must match') $ctxCheck

    # 7. start-detached.ps1 accepts -Ticket FMSAND-9001 under migrated SZA_PROJECT_ROOT.
    $detOut = & $pwshExe -NoProfile -Command "`$env:SZA_PROJECT_ROOT = '$($sandbox.Replace("'", "''"))'; & '$(Join-Path $repoRoot 'scripts/utils/start-detached.ps1')' -Command pwsh -Arguments '-NoProfile -Command `"exit 0`"' -Ticket FMSAND-9001 -OutDir '$((Join-Path $sandbox 'temp/FMSAND-9001').Replace("'", "''"))' -Label grammar" 2>&1 | Out-String
    $detCode = $LASTEXITCODE
    if ($detCode -eq 0 -and $detOut -match 'log=(\S+)') {
        $detLog = Join-Path $repoRoot $Matches[1]
        $detDone = [System.IO.Path]::ChangeExtension($detLog, '.done')
        $detDeadline = (Get-Date).AddSeconds(10)
        while ((Get-Date) -lt $detDeadline -and -not (Test-FmsFileDoPath -LiteralPath $detDone)) { Start-Sleep -Milliseconds 150 }
    }
    Assert-That '7. start-detached accepts -Ticket FMSAND-9001' ($detCode -eq 0 -and $detOut -match 'log=') "exit=$detCode`n$detOut"

    # 8. resolve-ticket-module.ps1 accepts -Id FMSAND-9001 against migrated sandbox.
    $modOut = & $pwshExe -NoProfile -File (Join-Path $repoRoot 'scripts/devtest/resolve-ticket-module.ps1') -Id FMSAND-9001 -RepoRoot $sandbox -Json 2>&1 | Out-String
    $modCode = $LASTEXITCODE
    Assert-That '8. resolve-ticket-module resolves FMSAND-9001 across both modules (exit 3)' ($modCode -eq 3 -and $modOut -match 'carries probes in more than one module') "exit=$modCode`n$modOut"

    # 9. ticket-cost.ps1 Map accepts FMSAND-9001 under migrated SZA_PROJECT_ROOT.
    $costOut = & $pwshExe -NoProfile -Command "`$env:SZA_PROJECT_ROOT = '$($sandbox.Replace("'", "''"))'; & '$(Join-Path $repoRoot 'scripts/metrics/ticket-cost.ps1')' -Verb Map -Id FMSAND-9001" 2>&1 | Out-String
    $costCode = $LASTEXITCODE
    Assert-That '9. ticket-cost Map accepts FMSAND-9001' ($costCode -eq 0 -and $costOut -match 'no context map yet') "exit=$costCode`n$costOut"

    # 10. Python helper + ticket_cost.py + play_publishing.py against migrated sandbox.
    $planSpec = Join-Path $sandbox 'PLAN/FMSAND-9001_release.md'
    (Write-FmsFileDoText ($planSpec) ("# Spec`n") ([Text.UTF8Encoding]::new($false)))
    $pyUtils = (Join-Path $repoRoot 'scripts/utils') -replace '\\', '/'
    $pyMetrics = (Join-Path $repoRoot 'scripts/metrics') -replace '\\', '/'
    $pyRelease = (Join-Path $repoRoot 'scripts/release') -replace '\\', '/'
    $pySandbox = $sandbox -replace '\\', '/'
    $pyCode = @"
import sys
from pathlib import Path
sys.path.insert(0, '$pyUtils')
sys.path.insert(0, '$pyMetrics')
sys.path.insert(0, '$pyRelease')
import ticket_id_grammar as g
import ticket_cost as tc
import play_publishing as pp

sb = Path('$pySandbox')
tok = g.get_ticket_id_token_regex(sb)
hits = tok.findall('MigrateS0059UseCase FMSAND-9001 S9004 OTHER-9001')
assert hits == ['FMSAND-9001', 'S9004'], f'bad token hits: {hits}'
ex = g.get_ticket_id_exact_regex(sb)
assert ex.fullmatch('FMSAND-9001') and ex.fullmatch('S9004') and not ex.fullmatch('OTHER-9001')
tc_rx = tc.get_ticket_id_exact_regex(sb)
assert tc_rx.fullmatch('FMSAND-9001') and tc_rx.fullmatch('S9004')
pp.REPO_ROOT = sb
files = pp.go_files('FMSAND-9001')
assert len(files) == 1 and files[0].name == 'FMSAND-9001_release.md', f'bad go_files: {files}'
print('PY_OK')
"@
    # A file, not -c: where python is a .cmd shim, cmd.exe cuts a multi-line argument at its first line break.
    $pyFile = Join-Path $sandbox 'temp/grammar-check.py'
    (Write-FmsFileDoText ($pyFile) ($pyCode) ([Text.UTF8Encoding]::new($false)))
    $pyOut = & $pythonExe $pyFile 2>&1 | Out-String
    $pyExit = $LASTEXITCODE
    Assert-That '10. Python grammar, ticket_cost, and play_publishing work with FMSAND-9001' ($pyExit -eq 0 -and $pyOut -match 'PY_OK') "exit=$pyExit`n$pyOut"
}
finally {
    if ($null -eq $priorSzaRoot) { Remove-Item Env:SZA_PROJECT_ROOT -ErrorAction SilentlyContinue }
    else { $env:SZA_PROJECT_ROOT = $priorSzaRoot }
    Remove-FmsFileDoItem -Path $sandbox -Permanent -IgnoreErrors
}

Write-Host ("ticket-id-grammar.tests: run={0} skipped=0 failed={1}" -f $script:run, $script:fail)
if ($script:fail -gt 0) {
    Write-Error ("ticket-id-grammar.tests: FAIL ({0} of {1} failed)" -f $script:fail, $script:run) -ErrorAction Continue
    exit 1
}
Write-Host 'ticket-id-grammar.tests: PASS'
exit 0
