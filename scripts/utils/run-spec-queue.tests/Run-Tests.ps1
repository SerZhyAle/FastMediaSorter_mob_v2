#requires -Version 7.0
<#
.SYNOPSIS
    Regression tests for the queue runner: the idle-run series (S2695) and the per-instance child
    invocation - command, argument template and their fallbacks (S2698).

.DESCRIPTION
    The idle-run series decides two visible things: whether automatic ranking passes a ticket over,
    and whether `[idle N, <outcome>]` appears on its row in the release queue. Both are wrong in the
    expensive direction if the walk is wrong - a series that never ends holds a healthy ticket out
    of the queue, and one that ends too early re-runs a ticket that has nothing left to do, which
    is the 18% of runner time this ticket exists to remove.

    The per-instance invocation decides what each instance LAUNCHES. Its cases are guarded against
    one failure above all others: a default that drifts from the call the runner made before the
    template existed changes every queue run at once, on every instance, silently. So the expected
    vectors here are written out element by element rather than derived from the profile.

    Everything runs against SYNTHETIC journals and a SANDBOX profile under a throwaway project root.
    The code under test is invoked at its HARNESS path, never through
    scripts/utils/run-spec-queue.ps1: that forwarder overwrites SZA_PROJECT_ROOT with the repository
    root, so a sandbox set up around it would be silently discarded and the suite would read - and
    could write - the live temp/spec-queue (S2520, S2426).

    Each sandbox is exercised in its own nested pwsh process. Get-SzaProfile and the idle map are
    both cached per process, so a case that changes the threshold cannot share a process with one
    that does not. The S2698 functions are lifted out of the runner by parsing it and evaluating the
    two function definitions: the runner is a top-to-bottom script that ranks and launches tickets,
    so dot-sourcing it to reach a function would run the queue.

.NOTES
    Exit codes:
      0 - at least one case executed and every executed case passed.
      1 - a case failed.
      2 - no test executed.
#>
[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\filedo-cli.ps1')

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..' '..' '..')).Path
$failures = 0
$skipped = 0
$caseCount = 0

function Assert-Case {
    param([string] $Name, [bool] $Ok, [string] $Detail = '')
    $script:caseCount++
    if ($Ok) {
        Write-Host ("  PASS  {0}" -f $Name) -ForegroundColor DarkGray
    } else {
        Write-Host ("  FAIL  {0}" -f $Name) -ForegroundColor Red
        if ($Detail) { Write-Host ("        {0}" -f $Detail) -ForegroundColor DarkYellow }
        $script:failures++
    }
}

# The probe body. It lives here rather than as a sibling script because it is not independently
# runnable - it means nothing without the sandbox and harness path handed to it.
$probeBody = @'
param([Parameter(Mandatory)][string]$HarnessLib, [Parameter(Mandatory)][string]$Sandbox)
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
# Set BEFORE the dot-source: Get-SzaProjectRoot caches the value for the life of the process.
$env:SZA_PROJECT_ROOT = $Sandbox
. $HarnessLib
$out = [ordered]@{ threshold = (Get-IdleRunPolicy).Threshold }
foreach ($id in @('S9001', 'S9002', 'S9003', 'S9004', 'S9005', 'S9006', 'S9007', 'S9008', 'S9009')) {
    $s = Get-IdleRunSeries -Id $id
    $out[$id] = [ordered]@{ count = $s.Count; last = [string]$s.LastOutcome; held = [bool](Test-IdleRunHeld -Id $id) }
}
$out | ConvertTo-Json -Depth 5 -Compress
'@

function New-Sandbox {
    param([int] $Threshold)
    $sandbox = Join-Path $repoRoot ("temp/S2695/sandbox-{0}" -f $Threshold)
    if (Test-FmsFileDoPath -LiteralPath $sandbox) { Remove-FmsFileDoItem -Path $sandbox -Permanent }
    New-FmsFileDoItem -ItemType Directory -Path (Join-Path $sandbox 'temp/spec-queue') -Force | Out-Null

    $sandboxProfile = Get-FmsFileDoContent -LiteralPath (Join-Path $repoRoot '.sza-profile.json') -Raw | ConvertFrom-Json
    $sandboxProfile.runner.idleRunThreshold = $Threshold
    # Pinned, never inherited: the live list is a tunable policy (S2871 narrowed it, S3340 widened it
    # back to the canon library default), and a copied value turned a profile retune into a red
    # prerelease suite with no code change (S3468). The cases below assert against THIS list.
    $sandboxProfile.runner | Add-Member -NotePropertyName idleOutcomes -Force -NotePropertyValue @(
        'ok', 'timeout', 'claim-lost', 'claim-lost-before-launch', 'no-progress-or-claim-lost', 'launch-failed'
    )
    $sandboxProfile | ConvertTo-Json -Depth 20 | Set-FmsFileDoContent -LiteralPath (Join-Path $sandbox '.sza-profile.json') -Encoding UTF8

    # runs-a: S9001 spans instances with runs-b; S9002's series is broken by a moving run;
    # S9003 ends on an outcome the profile does not call idle; S9004 has one idle run only;
    # S9006 is a genuine idle run followed by a runner-side failure (S2871, S3340).
    $runsA = @(
        '{"id":"S9001","moved":false,"outcome":"timeout","finishedAt":"2026-09-01T10:00:00"}'
        '{"id":"S9002","moved":false,"outcome":"ok","finishedAt":"2026-09-01T10:00:00"}'
        '{"id":"S9002","moved":true,"outcome":"ok","finishedAt":"2026-09-01T12:00:00"}'
        '{"id":"S9003","moved":false,"outcome":"ok","finishedAt":"2026-09-01T10:00:00"}'
        '{"id":"S9003","moved":false,"outcome":"blocked-by-owner","finishedAt":"2026-09-01T12:00:00"}'
        '{"id":"S9004","moved":false,"outcome":"ok","finishedAt":"2026-09-01T10:00:00"}'
        '{"id":"S9006","moved":false,"outcome":"ok","finishedAt":"2026-09-01T10:00:00"}'
        'this line is not json at all'
        # S4265: S9007 is ok, a limit hit, then ok - the limit steps over; S9008 is a limit hit alone;
        # S9009 is ok followed by three consecutive limit hits, which leave its series as it was.
        '{"id":"S9007","moved":false,"outcome":"ok","finishedAt":"2026-09-01T10:00:00"}'
        '{"id":"S9007","moved":false,"outcome":"limit-hit","finishedAt":"2026-09-01T11:00:00"}'
        '{"id":"S9008","moved":false,"outcome":"limit-hit","finishedAt":"2026-09-01T10:00:00"}'
        '{"id":"S9009","moved":false,"outcome":"ok","finishedAt":"2026-09-01T10:00:00"}'
    )
    $runsB = @(
        '{"id":"S9001","moved":false,"outcome":"ok","finishedAt":"2026-09-01T11:00:00"}'
        '{"id":"S9002","moved":false,"outcome":"ok","finishedAt":"2026-09-01T13:00:00"}'
        '{"id":"S9002","moved":false,"outcome":"timeout","finishedAt":"2026-09-01T14:00:00"}'
        '{"id":"S9003","moved":false,"outcome":"ok","finishedAt":"2026-09-01T13:00:00"}'
        '{"id":"S9006","moved":false,"outcome":"no-progress-or-claim-lost","finishedAt":"2026-09-01T11:00:00"}'
        '{"id":"S9007","moved":false,"outcome":"ok","finishedAt":"2026-09-01T12:00:00"}'
        '{"id":"S9009","moved":false,"outcome":"limit-hit","finishedAt":"2026-09-01T11:00:00"}'
        '{"id":"S9009","moved":false,"outcome":"limit-hit","finishedAt":"2026-09-01T12:00:00"}'
        '{"id":"S9009","moved":false,"outcome":"limit-hit","finishedAt":"2026-09-01T13:00:00"}'
    )
    Set-FmsFileDoContent -LiteralPath (Join-Path $sandbox 'temp/spec-queue/runs-a.jsonl') -Value $runsA -Encoding UTF8
    Set-FmsFileDoContent -LiteralPath (Join-Path $sandbox 'temp/spec-queue/runs-b.jsonl') -Value $runsB -Encoding UTF8
    return $sandbox
}

function Invoke-Probe {
    param([string] $HarnessLib, [string] $Sandbox)
    $probePath = Join-Path $Sandbox 'probe.ps1'
    Set-FmsFileDoContent -LiteralPath $probePath -Value $probeBody -Encoding UTF8
    $raw = & pwsh -NoProfile -File $probePath -HarnessLib $HarnessLib -Sandbox $Sandbox 2>&1 | Out-String
    try { return ($raw | ConvertFrom-Json) } catch { throw "probe returned no JSON:`n$raw" }
}

Write-Host ''
Write-Host 'run-spec-queue tests - idle-run series (S2695)' -ForegroundColor Cyan

# Resolve the library the way every caller does, and answer honestly when the deployed harness
# predates this ticket. Gated with if/else and never an early return: a return inside this file
# would leave the trailing exit unreached, turning an already-failed run into a silent exit 0.
$harnessLib = $null
try {
    . (Join-Path $repoRoot 'scripts/utils/agent-lock-domains.ps1')
    $harnessLib = Get-SzaHarnessScript 'batch/_idle-runs.ps1'
} catch {
    $harnessLib = $null
}
if (-not $harnessLib -or -not (Test-FmsFileDoPath -LiteralPath $harnessLib)) {
    Write-Host '  SKIP S2695 idle-run series and S4265 limit series (11 cases) - the resolved harness predates the fix.' -ForegroundColor DarkGray
    Write-Host "        Run with SZA_HARNESS_ROOT pointed at the canon checkout to execute them." -ForegroundColor DarkGray
    $skipped = 11
} else {
    $sandboxes = @()
    try {
        $sandbox2 = New-Sandbox -Threshold 2
        $sandboxes += $sandbox2
        $r = Invoke-Probe -HarnessLib $harnessLib -Sandbox $sandbox2

        Assert-Case -Name 'the threshold comes from the profile, not from the script' `
            -Ok ($r.threshold -eq 2) -Detail "expected: 2 | actual: $($r.threshold)"

        Assert-Case -Name 'a series spans instances - two journals, one count' `
            -Ok ($r.S9001.count -eq 2 -and $r.S9001.last -eq 'ok') `
            -Detail "expected: 2 / ok | actual: $($r.S9001.count) / $($r.S9001.last)"

        # S3340 reversed S2871: 52 of 54 status-less runs journalled no-progress-or-claim-lost, so
        # with it outside the list the series never grew and one ticket was handed out five times
        # running. A listed runner-side outcome therefore EXTENDS the series and can hold the ticket.
        Assert-Case -Name 'a listed runner-side outcome extends the series and holds the ticket' `
            -Ok ($r.S9006.count -eq 2 -and $r.S9006.last -eq 'no-progress-or-claim-lost' -and $r.S9006.held) `
            -Detail "expected: 2 / no-progress-or-claim-lost / held | actual: $($r.S9006.count) / $($r.S9006.last) / held=$($r.S9006.held)"

        Assert-Case -Name 'a moving run breaks the series - only the runs after it count' `
            -Ok ($r.S9002.count -eq 2 -and $r.S9002.last -eq 'timeout') `
            -Detail "expected: 2 / timeout (the two rows after the 12:00 move) | actual: $($r.S9002.count) / $($r.S9002.last)"

        Assert-Case -Name 'an outcome outside idleOutcomes ends the series rather than being stepped over' `
            -Ok ($r.S9003.count -eq 1 -and $r.S9003.last -eq 'ok') `
            -Detail "expected: 1 / ok (the 13:00 row; the 12:00 blocked-by-owner row stops the walk) | actual: $($r.S9003.count) / $($r.S9003.last)"

        Assert-Case -Name 'a ticket the journals never mention reports zero, not an error' `
            -Ok ($r.S9005.count -eq 0 -and -not $r.S9005.held) `
            -Detail "expected: 0 / not held | actual: $($r.S9005.count) / held=$($r.S9005.held)"

        Assert-Case -Name 'an unparsable journal line is skipped without losing the file' `
            -Ok ($r.S9004.count -eq 1) `
            -Detail "expected: 1 - S9004 sits after the malformed line in runs-a | actual: $($r.S9004.count)"

        # S4265: a limit hit is neither a run that counts nor one that ends the series.
        Assert-Case -Name 'a usage-limit run is stepped over - it neither counts nor ends the series' `
            -Ok ($r.S9007.count -eq 2 -and $r.S9007.last -eq 'ok') `
            -Detail "expected: 2 / ok (the limit row between two idle runs is skipped) | actual: $($r.S9007.count) / $($r.S9007.last)"

        Assert-Case -Name 'a ticket hit by the limit alone has no series' `
            -Ok ($r.S9008.count -eq 0 -and -not $r.S9008.held) `
            -Detail "expected: 0 / not held | actual: $($r.S9008.count) / held=$($r.S9008.held)"

        Assert-Case -Name 'three limit-hit rows in a row leave the series as the idle run before them made it' `
            -Ok ($r.S9009.count -eq 1 -and $r.S9009.last -eq 'ok') `
            -Detail "expected: 1 / ok | actual: $($r.S9009.count) / $($r.S9009.last)"

        # A second process, because the profile and the map are both cached per process.
        $sandbox3 = New-Sandbox -Threshold 3
        $sandboxes += $sandbox3
        $r3 = Invoke-Probe -HarnessLib $harnessLib -Sandbox $sandbox3

        Assert-Case -Name 'raising the threshold in the profile releases a ticket the lower one held' `
            -Ok ($r3.threshold -eq 3 -and $r3.S9001.count -eq 2 -and -not $r3.S9001.held) `
            -Detail "expected: threshold 3, S9001 count 2, not held | actual: $($r3.threshold) / $($r3.S9001.count) / held=$($r3.S9001.held)"
    } finally {
        Remove-FmsFileDoItem -Path $sandboxes -Permanent -IgnoreErrors
    }
}

Write-Host ''
Write-Host 'run-spec-queue tests - per-instance child invocation (S2698)' -ForegroundColor Cyan

# The two functions are lifted out of the runner rather than reached by dot-sourcing it: the runner
# ranks and launches tickets from its top level, so dot-sourcing would run the live queue.
$instanceProbeBody = @'
param(
    [Parameter(Mandatory)][string]$Runner,
    [Parameter(Mandatory)][string]$Sandbox,
    [Parameter(Mandatory)][string]$ProfileLib
)
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
# Set BEFORE the dot-source: Get-SzaProjectRoot caches the value for the life of the process.
$env:SZA_PROJECT_ROOT = $Sandbox
. $ProfileLib
$runnerDir = Split-Path -Parent $Runner
$instanceSettingsLib = Join-Path $runnerDir '_instance-settings.ps1'
if (Test-Path -LiteralPath $instanceSettingsLib) { . $instanceSettingsLib }
$script:AgentRecord = $null
$ast = [System.Management.Automation.Language.Parser]::ParseFile($Runner, [ref]$null, [ref]$null)
foreach ($name in @('Get-InstanceSetting', 'Expand-ChildArgs')) {
    $fn = $ast.FindAll({
            param($n)
            $n -is [System.Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -eq $name
        }, $true)
    if ($fn.Count -eq 0) { throw "function $name not found in $Runner" }
    $fnText = $fn[0].Extent.Text
    if ($name -eq 'Expand-ChildArgs') {
        $fnText = $fnText.Replace('$PSScriptRoot', ("'{0}'" -f $runnerDir.Replace("'", "''")))
    }
    . ([scriptblock]::Create($fnText))
}
$out = [ordered]@{}
foreach ($i in @('a', 'b', 'zz')) {
    $Instance = $i
    $template = @(Get-InstanceSetting -Field 'argsTemplate')
    $out[$i] = [ordered]@{
        command       = [string](Get-InstanceSetting -Field 'command')
        headlessMatch = [string](Get-InstanceSetting -Field 'headlessMatch')
        withModel     = @(Expand-ChildArgs -Template $template -Prompt '/spec-all S9001' -Mode 'bypassPermissions' -Model 'opus')
        noModel       = @(Expand-ChildArgs -Template $template -Prompt '/spec-all S9001' -Mode 'bypassPermissions' -Model '')
    }
}
$out | ConvertTo-Json -Depth 6 -Compress
'@

function New-InstanceSandbox {
    $sandbox = Join-Path $repoRoot 'temp/S2698/sandbox'
    if (Test-FmsFileDoPath -LiteralPath $sandbox) { Remove-FmsFileDoItem -Path $sandbox -Permanent }
    New-FmsFileDoItem -ItemType Directory -Path (Join-Path $sandbox 'temp') -Force | Out-Null

    $sandboxProfile = Get-FmsFileDoContent -LiteralPath (Join-Path $repoRoot '.sza-profile.json') -Raw | ConvertFrom-Json
    # Instance a overrides all three fields, b overrides nothing, and zz is absent from the map -
    # the three answers the resolution chain has to give.
    $sandboxProfile.runner.instances = [ordered]@{
        a = [ordered]@{
            command       = 'pwsh'
            argsTemplate  = @('run', '--task', '{prompt}', '--perm', '{permissionMode}', '--agent', '{model}')
            headlessMatch = '\s--task\s'
        }
        b = [ordered]@{}
    }
    $sandboxProfile | ConvertTo-Json -Depth 20 | Set-FmsFileDoContent -LiteralPath (Join-Path $sandbox '.sza-profile.json') -Encoding UTF8
    return $sandbox
}

$runnerScript = $null
try {
    $runnerScript = Get-SzaHarnessScript 'batch/run-spec-queue.ps1'
} catch {
    $runnerScript = $null
}
$hasInstanceMechanism = $runnerScript -and (Test-FmsFileDoPath -LiteralPath $runnerScript) -and
    (Select-String -LiteralPath $runnerScript -Pattern 'function Get-InstanceSetting' -Quiet)
if (-not $hasInstanceMechanism) {
    Write-Host '  SKIP S2698 per-instance invocation (7 cases) - the resolved harness predates the fix.' -ForegroundColor DarkGray
    Write-Host '        Run with SZA_HARNESS_ROOT pointed at the canon checkout to execute them.' -ForegroundColor DarkGray
    $skipped += 7
} else {
    $instanceSandbox = $null
    try {
        $instanceSandbox = New-InstanceSandbox
        $probePath = Join-Path $instanceSandbox 'instance-probe.ps1'
        Set-FmsFileDoContent -LiteralPath $probePath -Value $instanceProbeBody -Encoding UTF8
        $profileLib = Get-SzaHarnessScript '_profile.ps1'
        $rawI = & pwsh -NoProfile -File $probePath -Runner $runnerScript -Sandbox $instanceSandbox -ProfileLib $profileLib 2>&1 | Out-String
        try { $ri = $rawI | ConvertFrom-Json } catch { throw "instance probe returned no JSON:`n$rawI" }

        # Written out rather than derived: a default that drifts from this vector changes every queue
        # run on every instance at once, which is the failure the whole template exists not to cause.
        $today = @('-p', '/spec-all S9001', '--permission-mode', 'bypassPermissions', '--model', 'opus')
        $todayNoModel = @('-p', '/spec-all S9001', '--permission-mode', 'bypassPermissions')

        Assert-Case -Name 'an instance with an empty record builds today vector, model chosen' `
            -Ok ((@($ri.b.withModel) -join '|') -eq ($today -join '|')) `
            -Detail "expected: $($today -join ' ') | actual: $(@($ri.b.withModel) -join ' ')"

        Assert-Case -Name 'an empty model drops its flag rather than passing an empty argument' `
            -Ok ((@($ri.b.noModel) -join '|') -eq ($todayNoModel -join '|')) `
            -Detail "expected: $($todayNoModel -join ' ') | actual: $(@($ri.b.noModel) -join ' ')"

        Assert-Case -Name 'an instance absent from the map takes the shared values whole' `
            -Ok ($ri.zz.command -eq 'claude' -and (@($ri.zz.withModel) -join '|') -eq ($today -join '|')) `
            -Detail "expected: claude / $($today -join ' ') | actual: $($ri.zz.command) / $(@($ri.zz.withModel) -join ' ')"

        Assert-Case -Name 'a record command changes that instance only' `
            -Ok ($ri.a.command -eq 'pwsh' -and $ri.b.command -eq 'claude') `
            -Detail "expected: a=pwsh, b=claude | actual: a=$($ri.a.command), b=$($ri.b.command)"

        $custom = @('run', '--task', '/spec-all S9001', '--perm', 'bypassPermissions', '--agent', 'opus')
        Assert-Case -Name 'a record argsTemplate fills all three substitutions' `
            -Ok ((@($ri.a.withModel) -join '|') -eq ($custom -join '|')) `
            -Detail "expected: $($custom -join ' ') | actual: $(@($ri.a.withModel) -join ' ')"

        Assert-Case -Name 'a record headlessMatch changes that instance only' `
            -Ok ($ri.a.headlessMatch -eq '\s--task\s' -and $ri.b.headlessMatch -eq '\s-p\s') `
            -Detail "expected: a=\s--task\s, b=\s-p\s | actual: a=$($ri.a.headlessMatch), b=$($ri.b.headlessMatch)"

        # A command this machine does not have. The watchdog restarts a fallen instance on a timer,
        # so a silent failure here costs that instance's whole share of the queue's throughput with
        # nothing on screen naming which of the three stopped working.
        $missingCommand = 's2698-no-such-command'
        $badProfilePath = Join-Path $instanceSandbox '.sza-profile.json'
        $badProfile = Get-FmsFileDoContent -LiteralPath $badProfilePath -Raw | ConvertFrom-Json
        $badProfile.runner.instances | Add-Member -NotePropertyName 'x' `
            -NotePropertyValue ([pscustomobject]@{ command = $missingCommand }) -Force
        $badProfile | ConvertTo-Json -Depth 20 | Set-FmsFileDoContent -LiteralPath $badProfilePath -Encoding UTF8

        $refusal = & pwsh -NoProfile -Command `
            "`$env:SZA_PROJECT_ROOT = '$instanceSandbox'; & '$runnerScript' -RepoRoot '$instanceSandbox' -Instance x -DryRun 2>&1 | Out-String; exit `$LASTEXITCODE"
        $refusalCode = $LASTEXITCODE
        $refusalText = ($refusal | Out-String)

        Assert-Case -Name 'an instance whose command is missing refuses with exit 2, naming both' `
            -Ok ($refusalCode -eq 2 -and $refusalText -match "instance 'x'" -and $refusalText -match [regex]::Escape($missingCommand)) `
            -Detail "expected: exit 2, text naming instance x and $missingCommand | actual: exit $refusalCode | $($refusalText.Trim())"
    } finally {
        if ($instanceSandbox) { Remove-FmsFileDoItem -Path $instanceSandbox -Permanent -IgnoreErrors }
    }
}

Write-Host ''
Write-Host 'run-spec-queue tests - what a finished child was (S2873)' -ForegroundColor Cyan

# Resolve-RunOutcome is pure - it reads no profile, no journal and no catalog - so unlike the two
# blocks above it needs neither a sandbox nor a nested process, and the function is lifted straight
# into this one. The runner itself still must not be dot-sourced: it ranks and launches tickets from
# its top level.
$outcomeRunner = $null
try {
    . (Join-Path $repoRoot 'scripts/utils/agent-lock-domains.ps1')
    $outcomeRunner = Get-SzaHarnessScript 'batch/run-spec-queue.ps1'
} catch {
    $outcomeRunner = $null
}
$hasOutcomeResolver = $outcomeRunner -and (Test-FmsFileDoPath -LiteralPath $outcomeRunner) -and
    (Select-String -LiteralPath $outcomeRunner -Pattern 'function Resolve-RunOutcome' -Quiet)
if (-not $hasOutcomeResolver) {
    Write-Host '  SKIP S2873 outcome classification (8 cases) - the resolved harness predates the fix.' -ForegroundColor DarkGray
    Write-Host '        Run with SZA_HARNESS_ROOT pointed at the canon checkout to execute them.' -ForegroundColor DarkGray
    $skipped += 8
} else {
    $outcomeAst = [System.Management.Automation.Language.Parser]::ParseFile($outcomeRunner, [ref]$null, [ref]$null)
    $outcomeFn = $outcomeAst.FindAll({
            param($n)
            $n -is [System.Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -eq 'Resolve-RunOutcome'
        }, $true)
    if ($outcomeFn.Count -eq 0) { throw "function Resolve-RunOutcome not found in $outcomeRunner" }
    . ([scriptblock]::Create($outcomeFn[0].Extent.Text))

    # The row this ticket was written for: a child that started and exited 1 in zero minutes. Before
    # S2873 it was journalled as an idle ticket, which is a claim about the TICKET made from evidence
    # about the RUNNER.
    $failedFast = Resolve-RunOutcome -Outcome 'ok' -ExitCode 1 -StatusBefore 'Partial' -StatusAfter 'Partial' -ElapsedSeconds 3
    Assert-Case -Name 'a child that exited non-zero is named a failure, not an idle run' `
        -Ok ($failedFast.Outcome -eq 'child-failed' -and -not $failedFast.Moved) `
        -Detail "expected: child-failed / moved false | actual: $($failedFast.Outcome) / moved=$($failedFast.Moved)"

    # The same shape with exit 0 keeps the pre-existing guess. Its wording is deliberate - the two
    # lease checks in the runner cover what they can observe, and this covers what is left.
    $quietOk = Resolve-RunOutcome -Outcome 'ok' -ExitCode 0 -StatusBefore 'Partial' -StatusAfter 'Partial' -ElapsedSeconds 3
    Assert-Case -Name 'a clean quick exit that changed nothing keeps the elapsed-time guess' `
        -Ok ($quietOk.Outcome -eq 'no-progress') `
        -Detail "expected: no-progress | actual: $($quietOk.Outcome)"

    # 'ok' is an idle outcome in this repository's profile, so a long failing run used to extend the
    # series exactly as a successful one did - which is how S1565 came to be held as [idle 2, ok] on
    # 2026-09-10 with its last run having exited 1.
    $failedSlow = Resolve-RunOutcome -Outcome 'ok' -ExitCode 1 -StatusBefore 'In Progress' -StatusAfter 'In Progress' -ElapsedSeconds 240
    Assert-Case -Name 'a long run that failed is a failure too, not a run that reached the ticket' `
        -Ok ($failedSlow.Outcome -eq 'child-failed') `
        -Detail "expected: child-failed | actual: $($failedSlow.Outcome)"

    # Work done before the failure is still work done: the status moved, so the series must reset.
    $failedAfterMove = Resolve-RunOutcome -Outcome 'ok' -ExitCode 1 -StatusBefore 'Draft' -StatusAfter 'Approved' -ElapsedSeconds 700
    Assert-Case -Name 'a failure after a real status move still reports the move' `
        -Ok ($failedAfterMove.Outcome -eq 'child-failed' -and $failedAfterMove.Moved) `
        -Detail "expected: child-failed / moved true | actual: $($failedAfterMove.Outcome) / moved=$($failedAfterMove.Moved)"

    # 1073807364 is 0x40010004 - the process was killed. Two such rows in the live journal recorded
    # 'Draft -> "", moved: true': Get-TicketStatus could not read the catalog under a dying child,
    # and '' differs from every real status. moved outranks the outcome in every consumer, so this
    # case is what stops the rename being cosmetic on exactly those rows.
    $killed = Resolve-RunOutcome -Outcome 'ok' -ExitCode 1073807364 -StatusBefore 'Draft' -StatusAfter '' -ElapsedSeconds 1200
    Assert-Case -Name 'an unreadable status after the run is a missing reading, never a move' `
        -Ok ($killed.Outcome -eq 'child-failed' -and -not $killed.Moved) `
        -Detail "expected: child-failed / moved false | actual: $($killed.Outcome) / moved=$($killed.Moved)"

    # The three verdicts that observed the child itself outrank the exit code. A killed process's
    # exit code is a consequence of the kill, so reading it as a diagnosis would relabel every
    # timeout and every lost claim as a failed child.
    $timedOut = Resolve-RunOutcome -Outcome 'timeout' -ExitCode $null -StatusBefore 'Tactical' -StatusAfter 'Tactical' -ElapsedSeconds 3600
    Assert-Case -Name 'a timeout keeps its name' `
        -Ok ($timedOut.Outcome -eq 'timeout') -Detail "expected: timeout | actual: $($timedOut.Outcome)"

    $claimLost = Resolve-RunOutcome -Outcome 'claim-lost' -ExitCode $null -StatusBefore 'Draft' -StatusAfter 'Approved' -ElapsedSeconds 40
    Assert-Case -Name 'a lost claim keeps its name and never reports the sibling move as its own' `
        -Ok ($claimLost.Outcome -eq 'claim-lost' -and -not $claimLost.Moved) `
        -Detail "expected: claim-lost / moved false | actual: $($claimLost.Outcome) / moved=$($claimLost.Moved)"

    $launchFailed = Resolve-RunOutcome -Outcome 'launch-failed' -ExitCode $null -StatusBefore 'Draft' -StatusAfter 'Draft' -ElapsedSeconds 1
    Assert-Case -Name 'a child that never launched keeps its name' `
        -Ok ($launchFailed.Outcome -eq 'launch-failed') `
        -Detail "expected: launch-failed | actual: $($launchFailed.Outcome)"
}

Write-Host ''
Write-Host 'run-spec-queue tests - the usage limit is not the ticket (S4265)' -ForegroundColor Cyan

# The limit signal and the shared hold live in batch/_limit-hold.ps1, which reads the profile and
# keeps process-local state, so they are exercised in a nested process over a sandbox - the same
# reason the idle series is (see the S2695 block). The hold cases run in the probe's own order: the
# past-hold check comes before any write, because a write also remembers the hold in this process
# and a remembered future hold would answer for a file that has expired.
$limitProbeBody = @'
param([Parameter(Mandatory)][string]$HarnessLib, [Parameter(Mandatory)][string]$Sandbox)
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$env:SZA_PROJECT_ROOT = $Sandbox
. $HarnessLib
$dir = Join-Path $Sandbox 'transcripts'
New-Item -ItemType Directory -Path $dir -Force | Out-Null
$limit = '{"type":"assistant","message":{"model":"<synthetic>"},"isApiErrorMessage":true,"apiError":"usage_limit_reached","error":"rate_limit","apiErrorStatus":429,"quotaLimits":{"resetsAt":1791892800,"rateLimitType":"seven_day"}}'
$work = '{"type":"assistant","message":{"model":"claude-opus-5-5","content":[{"type":"text","text":"resumed"}]}}'
$tail = '{"type":"last-prompt","lastPrompt":"x"}'
$limitLast = Join-Path $dir 'limit-last.jsonl'
Set-Content -LiteralPath $limitLast -Value @($limit, $tail) -Encoding UTF8
$limitThenWork = Join-Path $dir 'limit-then-work.jsonl'
Set-Content -LiteralPath $limitThenWork -Value @($limit, $work, $tail) -Encoding UTF8
$out = [ordered]@{}
$s = Get-LimitSignal -TranscriptPath $limitLast -LogBody '' -ExitCode 1
$out.transcriptLimit = if ($null -eq $s) { $null } else { [ordered]@{ source = $s.Source; resetsAt = $s.ResetsAt; type = $s.RateLimitType } }
$s = Get-LimitSignal -TranscriptPath $limitThenWork -LogBody '' -ExitCode 1
$out.transcriptThenWork = ($null -ne $s)
$s = Get-LimitSignal -TranscriptPath '' -LogBody "You've hit your weekly limit · resets 2pm" -ExitCode 1
$out.logLimit = ($null -ne $s)
$s = Get-LimitSignal -TranscriptPath '' -LogBody "You've hit your weekly limit" -ExitCode 0
$out.logExitZero = ($null -ne $s)
$s = Get-LimitSignal -TranscriptPath '' -LogBody 'plain failure' -ExitCode 1
$out.noSignal = ($null -ne $s)

$hold = Join-Path $dir 'limit-hold.json'
$now = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
$past = @{ resetsAt = ($now - 3600); rateLimitType = 'seven_day' } | ConvertTo-Json
Set-Content -LiteralPath $hold -Value $past -Encoding UTF8
$out.pastHoldActive = [bool](Get-LimitHoldState -Path $hold).Active

Write-LimitHold -Path $hold -ResetsAt ($now + 7200) -RateLimitType 'seven_day' -Instance 'a' -Ticket 'S9010' | Out-Null
$out.futureHoldActive = [bool](Get-LimitHoldState -Path $hold).Active
$first = (Read-LimitHold -Path $hold).ResetsAt
Write-LimitHold -Path $hold -ResetsAt ($now + 3600) -RateLimitType 'seven_day' -Instance 'b' -Ticket 'S9011' | Out-Null
$out.smallerNotLowered = ((Read-LimitHold -Path $hold).ResetsAt -eq $first)
$out | ConvertTo-Json -Depth 5 -Compress
'@

$limitLib = $null
$limitRunner = $null
try {
    . (Join-Path $repoRoot 'scripts/utils/agent-lock-domains.ps1')
    $limitLib = Get-SzaHarnessScript 'batch/_limit-hold.ps1'
    $limitRunner = Get-SzaHarnessScript 'batch/run-spec-queue.ps1'
} catch {
    $limitLib = $null
    $limitRunner = $null
}
$hasLimitSupport = $limitLib -and (Test-FmsFileDoPath -LiteralPath $limitLib) -and
    (Select-String -LiteralPath $limitLib -Pattern 'function Get-LimitSignal' -Quiet) -and
    $limitRunner -and (Test-FmsFileDoPath -LiteralPath $limitRunner) -and
    (Select-String -LiteralPath $limitRunner -Pattern '\[switch\] \$LimitHit' -Quiet)
if (-not $hasLimitSupport) {
    Write-Host '  SKIP S4265 usage-limit classification and hold (10 cases) - the resolved harness predates the fix.' -ForegroundColor DarkGray
    Write-Host '        Run with SZA_HARNESS_ROOT pointed at the canon checkout to execute them.' -ForegroundColor DarkGray
    $skipped += 10
} else {
    # Resolve-RunOutcome gained -LimitHit in the same change; lift it again rather than trust the
    # earlier block, which runs only when the outcome resolver was present.
    $limitAst = [System.Management.Automation.Language.Parser]::ParseFile($limitRunner, [ref]$null, [ref]$null)
    $limitFn = $limitAst.FindAll({
            param($n)
            $n -is [System.Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -eq 'Resolve-RunOutcome'
        }, $true)
    if ($limitFn.Count -eq 0) { throw "function Resolve-RunOutcome not found in $limitRunner" }
    . ([scriptblock]::Create($limitFn[0].Extent.Text))

    # A usage limit on a child that exited 1 is the limit, not a failure of the ticket, and the run
    # is still journalled as moved when the ticket advanced before the limit arrived.
    $limitHit = Resolve-RunOutcome -Outcome 'ok' -ExitCode 1 -StatusBefore 'Draft' -StatusAfter 'Draft' -ElapsedSeconds 1 -LimitHit
    Assert-Case -Name 'a child that ended on the usage limit is limit-hit, not child-failed' `
        -Ok ($limitHit.Outcome -eq 'limit-hit' -and -not $limitHit.Moved) `
        -Detail "expected: limit-hit / moved false | actual: $($limitHit.Outcome) / moved=$($limitHit.Moved)"

    $limitMoved = Resolve-RunOutcome -Outcome 'ok' -ExitCode 1 -StatusBefore 'Tactical' -StatusAfter 'In Progress' -ElapsedSeconds 1140 -LimitHit
    Assert-Case -Name 'a limit hit after a real status move still reports the move' `
        -Ok ($limitMoved.Outcome -eq 'limit-hit' -and $limitMoved.Moved) `
        -Detail "expected: limit-hit / moved true | actual: $($limitMoved.Outcome) / moved=$($limitMoved.Moved)"

    $limitProbe = $null
    $limitSandbox = New-Sandbox -Threshold 2
    try {
        $limitProbePath = Join-Path $limitSandbox 'limit-probe.ps1'
        Set-FmsFileDoContent -LiteralPath $limitProbePath -Value $limitProbeBody -Encoding UTF8
        $limitRaw = & pwsh -NoProfile -File $limitProbePath -HarnessLib $limitLib -Sandbox $limitSandbox 2>&1 | Out-String
        try { $limitProbe = $limitRaw | ConvertFrom-Json } catch { throw "limit probe returned no JSON:`n$limitRaw" }
    } finally {
        Remove-FmsFileDoItem -Path $limitSandbox -Permanent -IgnoreErrors
    }

    Assert-Case -Name 'a transcript whose last assistant record is the limit reads as a limit, with its reset time' `
        -Ok ($null -ne $limitProbe.transcriptLimit -and $limitProbe.transcriptLimit.source -eq 'transcript' -and
            $limitProbe.transcriptLimit.resetsAt -eq 1791892800 -and $limitProbe.transcriptLimit.type -eq 'seven_day') `
        -Detail "expected: transcript / 1791892800 / seven_day | actual: $($limitProbe.transcriptLimit | ConvertTo-Json -Compress)"

    Assert-Case -Name 'the same limit record followed by ordinary assistant work is a past event, not this exit' `
        -Ok (-not $limitProbe.transcriptThenWork) -Detail "expected: no limit | actual: limit=$($limitProbe.transcriptThenWork)"

    Assert-Case -Name 'a limit named only in a failed run log is recognised when no transcript exists' `
        -Ok ([bool]$limitProbe.logLimit) -Detail "expected: limit | actual: $($limitProbe.logLimit)"

    Assert-Case -Name 'limit prose in the log of a run that exited 0 is not a limit' `
        -Ok (-not $limitProbe.logExitZero) -Detail "expected: no limit | actual: limit=$($limitProbe.logExitZero)"

    Assert-Case -Name 'a failure with no limit anywhere stays a plain failure' `
        -Ok (-not $limitProbe.noSignal) -Detail "expected: no limit | actual: limit=$($limitProbe.noSignal)"

    Assert-Case -Name 'a hold whose reset time has passed does not hold the runner' `
        -Ok (-not $limitProbe.pastHoldActive) -Detail "expected: inactive | actual: active=$($limitProbe.pastHoldActive)"

    Assert-Case -Name 'a hold with a future reset time holds the runner' `
        -Ok ([bool]$limitProbe.futureHoldActive) -Detail "expected: active | actual: active=$($limitProbe.futureHoldActive)"

    Assert-Case -Name 'a later hold with an earlier reset time does not lower the one on disk' `
        -Ok ([bool]$limitProbe.smallerNotLowered) -Detail "expected: reset time unchanged | actual: lowered"
}

Write-Host ''
Write-Host 'run-spec-queue tests - the spec declares its own complexity (S4193)' -ForegroundColor Cyan

# Select-ModelFor and its reader are lifted out of the runner the way the S2698 functions are: the
# runner ranks and launches from its top level. The specs are throwaway files under a sandbox root,
# so what is asserted is the answer the runner would give for a header it found on disk.
$complexityProbeBody = @'
param(
    [Parameter(Mandatory)][string]$Runner,
    [Parameter(Mandatory)][string]$Sandbox,
    [Parameter(Mandatory)][string]$ProfileLib
)
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
# Set BEFORE the dot-source: Get-SzaProjectRoot caches the value for the life of the process.
$env:SZA_PROJECT_ROOT = $Sandbox
. $ProfileLib
$instanceSettingsLib = Join-Path (Split-Path -Parent $Runner) '_instance-settings.ps1'
if (Test-Path -LiteralPath $instanceSettingsLib) { . $instanceSettingsLib }
$complexityGradeLib = Join-Path (Split-Path -Parent (Split-Path -Parent $Runner)) 'spec_catalog/lib/complexity-grade.ps1'
if (Test-Path -LiteralPath $complexityGradeLib) { . $complexityGradeLib }
$script:AgentRecord = $null
$ast = [System.Management.Automation.Language.Parser]::ParseFile($Runner, [ref]$null, [ref]$null)
foreach ($name in @('Get-TicketComplexity', 'Select-ModelFor')) {
    $fn = $ast.FindAll({
            param($n)
            $n -is [System.Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -eq $name
        }, $true)
    if ($fn.Count -eq 0) { throw "function $name not found in $Runner" }
    . ([scriptblock]::Create($fn[0].Extent.Text))
}
$RepoRoot = $Sandbox
$Instance = ''
$StrongModel = 'opus'
$CheapModel = 'sonnet'
$DefaultModel = 'sonnet'
$ModelPolicy = 'shape'

function New-Ticket([string]$Status, [string]$File, $Tier) {
    [pscustomobject]@{ id = 'S9100'; status = $Status; tier = $Tier; file = $File }
}

$out = [ordered]@{}
$out.light            = Select-ModelFor -Ticket (New-Ticket 'Draft' 'PLAN/S9101_light.md' 3)
$out.medium           = Select-ModelFor -Ticket (New-Ticket 'Draft' 'PLAN/S9102_medium.md' 3)
$out.hardOverTier1    = Select-ModelFor -Ticket (New-Ticket 'Draft' 'PLAN/S9103_hard.md' 1)
$out.hardImplemented  = Select-ModelFor -Ticket (New-Ticket 'Implemented' 'PLAN/S9103_hard.md' 4)
$out.lightImplemented = Select-ModelFor -Ticket (New-Ticket 'BlockNeedUserTest' 'PLAN/S9101_light.md' 4)
$out.lightQuestions   = Select-ModelFor -Ticket (New-Ticket 'BlockQuestions' 'PLAN/S9101_light.md' 1)
$out.noLineTier1      = Select-ModelFor -Ticket (New-Ticket 'Draft' 'PLAN/S9104_noline.md' 1)
$out.noLineTier3      = Select-ModelFor -Ticket (New-Ticket 'Draft' 'PLAN/S9104_noline.md' 3)
$out.garbageTier1     = Select-ModelFor -Ticket (New-Ticket 'Draft' 'PLAN/S9105_garbage.md' 1)
$out.russianHard      = Select-ModelFor -Ticket (New-Ticket 'Draft' 'PLAN/S9106_russian.md' 1)
$out.missingFile      = Select-ModelFor -Ticket (New-Ticket 'Draft' 'PLAN/S9199_absent.md' 1)
$out.levelRead        = Get-TicketComplexity -Ticket (New-Ticket 'Draft' 'PLAN/S9102_medium.md' 3)

# The revision path: the same ticket, the same process, the header rewritten between two launches.
$revised = Join-Path $Sandbox 'PLAN/S9107_revised.md'
$out.beforeRevision = Select-ModelFor -Ticket (New-Ticket 'Approved' 'PLAN/S9107_revised.md' 3)
$text = [System.IO.File]::ReadAllText($revised).Replace('**Complexity:** light - ', '**Complexity:** hard - revised from light: ')
[System.IO.File]::WriteAllText($revised, $text)
$out.afterRevision = Select-ModelFor -Ticket (New-Ticket 'Approved' 'PLAN/S9107_revised.md' 3)

# The policy that ignores the line.
$ModelPolicy = 'tiered'
$out.tieredIgnoresLine = Select-ModelFor -Ticket (New-Ticket 'Draft' 'PLAN/S9101_light.md' 1)
$out | ConvertTo-Json -Depth 4 -Compress
'@

function New-ComplexitySandbox {
    $sandbox = Join-Path $repoRoot 'temp/S4193/sandbox'
    if (Test-FmsFileDoPath -LiteralPath $sandbox) { Remove-FmsFileDoItem -Path $sandbox -Permanent }
    New-FmsFileDoItem -ItemType Directory -Path (Join-Path $sandbox 'PLAN') -Force | Out-Null
    New-FmsFileDoItem -ItemType Directory -Path (Join-Path $sandbox 'temp') -Force | Out-Null

    # Pinned, never inherited: the live profile is a tunable, and these cases assert the mechanism.
    $sandboxProfile = Get-FmsFileDoContent -LiteralPath (Join-Path $repoRoot '.sza-profile.json') -Raw | ConvertFrom-Json
    $sandboxProfile.runner | Add-Member -NotePropertyName complexityModels -Force `
        -NotePropertyValue ([pscustomobject]@{ light = 'haiku'; medium = 'sonnet'; hard = 'opus' })
    $sandboxProfile | ConvertTo-Json -Depth 20 | Set-FmsFileDoContent -LiteralPath (Join-Path $sandbox '.sza-profile.json') -Encoding UTF8

    $header = { param($line) "# spec`n`n**Ticket:** S9100`n**Status:** Draft`n**Tier:** 3 - Moderate`n**Verify:** build - x`n$line`n`n---`n" }
    Set-FmsFileDoContent -LiteralPath (Join-Path $sandbox 'PLAN/S9101_light.md') -Value (& $header '**Complexity:** light - one known line') -Encoding UTF8
    Set-FmsFileDoContent -LiteralPath (Join-Path $sandbox 'PLAN/S9102_medium.md') -Value (& $header '**Complexity:** medium - one feature') -Encoding UTF8
    Set-FmsFileDoContent -LiteralPath (Join-Path $sandbox 'PLAN/S9103_hard.md') -Value (& $header '**Complexity:** hard - a decision is part of it') -Encoding UTF8
    Set-FmsFileDoContent -LiteralPath (Join-Path $sandbox 'PLAN/S9104_noline.md') -Value (& $header '') -Encoding UTF8
    Set-FmsFileDoContent -LiteralPath (Join-Path $sandbox 'PLAN/S9105_garbage.md') -Value (& $header '**Complexity:** hrad - typo') -Encoding UTF8
    Set-FmsFileDoContent -LiteralPath (Join-Path $sandbox 'PLAN/S9106_russian.md') -Value (& $header '**Complexity:** сложный - решение внутри работы') -Encoding UTF8
    Set-FmsFileDoContent -LiteralPath (Join-Path $sandbox 'PLAN/S9107_revised.md') -Value (& $header '**Complexity:** light - first guess') -Encoding UTF8
    return $sandbox
}

$complexityRunner = $null
try {
    . (Join-Path $repoRoot 'scripts/utils/agent-lock-domains.ps1')
    $complexityRunner = Get-SzaHarnessScript 'batch/run-spec-queue.ps1'
} catch {
    $complexityRunner = $null
}
$hasComplexityRule = $complexityRunner -and (Test-FmsFileDoPath -LiteralPath $complexityRunner) -and
    (Select-String -LiteralPath $complexityRunner -Pattern 'function Get-TicketComplexity' -Quiet)
if (-not $hasComplexityRule) {
    Write-Host '  SKIP S4193 complexity routing (14 cases) - the resolved harness predates the fix.' -ForegroundColor DarkGray
    Write-Host '        Run with SZA_HARNESS_ROOT pointed at the canon checkout to execute them.' -ForegroundColor DarkGray
    $skipped += 14
} else {
    $complexitySandbox = $null
    try {
        $complexitySandbox = New-ComplexitySandbox
        $probePathC = Join-Path $complexitySandbox 'complexity-probe.ps1'
        Set-FmsFileDoContent -LiteralPath $probePathC -Value $complexityProbeBody -Encoding UTF8
        $profileLibC = Get-SzaHarnessScript '_profile.ps1'
        $rawC = & pwsh -NoProfile -File $probePathC -Runner $complexityRunner -Sandbox $complexitySandbox -ProfileLib $profileLibC 2>&1 | Out-String
        try { $rc = $rawC | ConvertFrom-Json } catch { throw "complexity probe returned no JSON:`n$rawC" }

        Assert-Case -Name 'the reader returns the normalised level of the header line' `
            -Ok ($rc.levelRead -eq 'medium') -Detail "expected: medium | actual: $($rc.levelRead)"
        Assert-Case -Name 'light launches haiku' -Ok ($rc.light -eq 'haiku') -Detail "expected: haiku | actual: $($rc.light)"
        Assert-Case -Name 'medium launches sonnet' -Ok ($rc.medium -eq 'sonnet') -Detail "expected: sonnet | actual: $($rc.medium)"
        Assert-Case -Name 'hard launches opus even at tier 1, which the tier rule would send to sonnet' `
            -Ok ($rc.hardOverTier1 -eq 'opus') -Detail "expected: opus | actual: $($rc.hardOverTier1)"
        Assert-Case -Name 'hard in a code-complete status is capped at the cheap model' `
            -Ok ($rc.hardImplemented -eq 'sonnet') -Detail "expected: sonnet | actual: $($rc.hardImplemented)"
        Assert-Case -Name 'light in a code-complete status still lowers to haiku' `
            -Ok ($rc.lightImplemented -eq 'haiku') -Detail "expected: haiku | actual: $($rc.lightImplemented)"
        Assert-Case -Name 'BlockQuestions stays strong whatever the level' `
            -Ok ($rc.lightQuestions -eq 'opus') -Detail "expected: opus | actual: $($rc.lightQuestions)"
        Assert-Case -Name 'no line at tier 1 keeps the shape rule answer' `
            -Ok ($rc.noLineTier1 -eq 'sonnet') -Detail "expected: sonnet | actual: $($rc.noLineTier1)"
        # S0041: ungraded tickets under shape take $DefaultModel instead of falling through to tier.
        Assert-Case -Name 'no line at tier 3 takes the default model under S0041' `
            -Ok ($rc.noLineTier3 -eq 'sonnet') -Detail "expected: sonnet | actual: $($rc.noLineTier3)"
        Assert-Case -Name 'an unrecognised value is no declaration, so a typo never becomes a model' `
            -Ok ($rc.garbageTier1 -eq 'sonnet') -Detail "expected: sonnet (the tier-1 answer) | actual: $($rc.garbageTier1)"
        Assert-Case -Name 'the Russian word is accepted for a hand-edited line' `
            -Ok ($rc.russianHard -eq 'opus') -Detail "expected: opus | actual: $($rc.russianHard)"
        Assert-Case -Name 'a spec file that is not on disk falls through rather than failing' `
            -Ok ($rc.missingFile -eq 'sonnet') -Detail "expected: sonnet | actual: $($rc.missingFile)"
        Assert-Case -Name 'a header rewritten between two launches is obeyed by the second' `
            -Ok ($rc.beforeRevision -eq 'haiku' -and $rc.afterRevision -eq 'opus') `
            -Detail "expected: haiku then opus | actual: $($rc.beforeRevision) then $($rc.afterRevision)"
        Assert-Case -Name '-ModelPolicy tiered does not read the line' `
            -Ok ($rc.tieredIgnoresLine -eq 'opus') -Detail "expected: opus | actual: $($rc.tieredIgnoresLine)"
    } finally {
        if ($complexitySandbox) { Remove-FmsFileDoItem -Path $complexitySandbox -Permanent -IgnoreErrors }
    }
}

Write-Host ''
Write-Host "run-spec-queue tests - the child's session id is chosen before the pick" -ForegroundColor Cyan

# The reservation is made in the child's name, so the id has to exist before the ranking runs. The
# function is lifted the same way as Resolve-RunOutcome, with the CLI's --help probe stubbed: the
# real one starts the agent CLI.
$plannedRunner = $null
try {
    . (Join-Path $repoRoot 'scripts/utils/agent-lock-domains.ps1')
    $plannedRunner = Get-SzaHarnessScript 'batch/run-spec-queue.ps1'
} catch {
    $plannedRunner = $null
}
$hasPlannedId = $plannedRunner -and (Test-FmsFileDoPath -LiteralPath $plannedRunner) -and
    (Select-String -LiteralPath $plannedRunner -Pattern 'function Get-PlannedChildSessionId' -Quiet)
if (-not $hasPlannedId) {
    Write-Host '  SKIP planned child session id (5 cases) - the resolved harness predates pick-and-claim.' -ForegroundColor DarkGray
    Write-Host '        Run with SZA_HARNESS_ROOT pointed at the canon checkout to execute them.' -ForegroundColor DarkGray
    $skipped += 5
} else {
    $plannedAst = [System.Management.Automation.Language.Parser]::ParseFile($plannedRunner, [ref]$null, [ref]$null)
    $plannedFn = $plannedAst.FindAll({
            param($n)
            $n -is [System.Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -eq 'Get-PlannedChildSessionId'
        }, $true)
    if ($plannedFn.Count -eq 0) { throw "function Get-PlannedChildSessionId not found in $plannedRunner" }
    . ([scriptblock]::Create($plannedFn[0].Extent.Text))
    $script:cliTakesSessionId = $true
    function Test-ChildTakesSessionId { return $script:cliTakesSessionId }

    $plainTemplate = @('-p', '{prompt}', '--permission-mode', '{permissionMode}', '--model', '{model}')
    $guidOut = [guid]::Empty
    $fresh1 = Get-PlannedChildSessionId -Template $plainTemplate
    $fresh2 = Get-PlannedChildSessionId -Template $plainTemplate
    Assert-Case -Name 'a plain template gets a fresh guid per launch' `
        -Ok ([guid]::TryParse([string]$fresh1, [ref]$guidOut) -and $fresh1 -ne $fresh2) `
        -Detail "expected: two different guids | actual: '$fresh1' / '$fresh2'"

    $pinned = '0f0e0d0c-0b0a-0908-0706-050403020100'
    $pinnedOut = Get-PlannedChildSessionId -Template ($plainTemplate + @('--session-id', $pinned))
    Assert-Case -Name 'a template naming its own guid is obeyed' -Ok ($pinnedOut -eq $pinned) `
        -Detail "expected: $pinned | actual: '$pinnedOut'"

    $badPinned = Get-PlannedChildSessionId -Template ($plainTemplate + @('--session-id', 'not-a-guid'))
    Assert-Case -Name 'a template naming a non-guid session gets none' -Ok ($null -eq $badPinned) `
        -Detail "expected: null | actual: '$badPinned'"

    $resumed = Get-PlannedChildSessionId -Template ($plainTemplate + @('--resume')) -IsClaudeCli $true
    Assert-Case -Name 'a resuming Claude template gets none - the CLI refuses --session-id beside it' -Ok ($null -eq $resumed) `
        -Detail "expected: null | actual: '$resumed'"

    # S0014: rule 29 requires a fresh agent id even when the CLI does not list --session-id.
    $script:cliTakesSessionId = $false
    $noFlag = Get-PlannedChildSessionId -Template $plainTemplate
    Assert-Case -Name 'a CLI that does not list --session-id still gets a fresh guid under S0014' `
        -Ok ([guid]::TryParse([string]$noFlag, [ref]$guidOut)) `
        -Detail "expected: a guid | actual: '$noFlag'"
}

Write-Host ''
if ($failures -gt 0) {
    Write-Host "run-spec-queue tests: FAIL (run=$caseCount skipped=$skipped)" -ForegroundColor Red
    exit 1
}
Write-Host "run-spec-queue tests: $(if ($caseCount -eq 0) { 'COULD NOT VERIFY' } else { 'PASS' }) (run=$caseCount skipped=$skipped)" -ForegroundColor Green
exit $(if ($caseCount -eq 0) { 2 } else { 0 })
