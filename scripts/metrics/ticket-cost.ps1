#requires -Version 7.0
<#
.SYNOPSIS
    Per-ticket agent token-cost journal: record a ticket's transcript window, show its context
    map, summarise a time window (S3147).

.DESCRIPTION
    Scripts an agent calls never see its reads, edits or token usage - only the runtime's own
    transcript does (PLAN/S3147_agent-context-token-cost/research/02). This entry point resolves
    the runtime and hands the work to ticket_cost.py beside it.

    -Verb Record   Appends one row to temp/agent-cost/ticket-cost.jsonl and rewrites
                   temp/<Id>/context-map.md. Silent on success: post-change.ps1 calls it at every
                   ticket closure, and printing would add to the very context it measures.
    -Verb Map      Prints temp/<Id>/context-map.md; a file line whose content changed since the
                   record ends in "(changed)". No map recorded yet prints "no context map yet"
                   and exits 0 (S4919) - a first entry into a ticket is the normal empty state;
                   add -Strict to make a missing map exit 3.
    -Verb Summary  Ranks tickets by chars read but never edited, reads before the first edit and
                   the longest failure streak of one command; totals per runtime; average input
                   tokens of a first versus a repeat entry into a ticket.

    Runtime resolution reads CLAUDE_CODE_SESSION_ID before FMS_AGENT_RUNTIME. The order is
    measured: a Claude Code session carried FMS_AGENT_RUNTIME=Codex on 2026-09-15.

    S4927: the extractor runs under a wall-clock cap (-TimeoutSeconds, default 120) and is killed
    with its tree when the cap fires; a Map call with no recorded map answers before any python is
    looked up, so the first entry into a ticket never waits on the interpreter.

    Exit codes:
      0 - Record wrote a row, Map printed the map or its no-context-map-yet notice, Summary printed.
      1 - the extractor failed.
      2 - bad invocation, python not found, the extractor hit the -TimeoutSeconds cap, or it ended
          with an undocumented code.
      3 - Map with -Strict: no context map recorded for the ticket.

.EXAMPLE
    pwsh -NoProfile -File scripts/metrics/ticket-cost.ps1 -Verb Map -Id S3147
    pwsh -NoProfile -File scripts/metrics/ticket-cost.ps1 -Verb Summary -Since 2026-09-15
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidateSet('Record', 'Map', 'Summary')][string]$Verb,
    [string]$Id,
    [switch]$Strict,
    [string]$Transcript,
    [string]$Since,
    [string]$Until,
    [int]$Top = 10,
    [switch]$Json,
    [int]$TimeoutSeconds = 120
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path }

$ErrorActionPreference = 'Stop'
$repoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
. (Join-Path $repoRoot 'scripts/utils/ticket-id-grammar.ps1')
$extractor = Join-Path $PSScriptRoot 'ticket_cost.py'
$ledger = Join-Path $repoRoot 'temp/agent-cost/ticket-cost.jsonl'

if ($Verb -ne 'Summary' -and -not (Test-TicketId -Id $Id)) {
    Write-Error ("ticket-cost: -Verb {0} needs -Id {1}, got '{2}'." -f $Verb, (Get-TicketIdDisplay), $Id) -ErrorAction Continue
    exit 2
}
if ($TimeoutSeconds -lt 1) {
    Write-Host "ticket-cost: -TimeoutSeconds must be 1 or more, got $TimeoutSeconds." -ForegroundColor Red
    exit 2
}

$mapPath = Join-Path $repoRoot "temp/$Id/context-map.md"
if ($Verb -eq 'Map' -and -not (Test-FmsFileDoPath -LiteralPath $mapPath)) {
    # Same text and codes as cmd_map in ticket_cost.py (S4919).
    Write-Output 'ticket-cost: no context map yet'
    if ($Strict) { exit 3 }
    exit 0
}

# S3342: `python3` is gone from the candidates and the helper drops WindowsApps aliases - both
# resolve to a zero-length Store stub here, and RUNNING one opens a modal "Select an app" picker.
. (Join-Path $PSScriptRoot '../utils/lib/python-interpreter.ps1')
$pythonPath = Get-WorkingPythonPath
if (-not $pythonPath) {
    Write-Host 'ticket-cost: python not found on PATH.' -ForegroundColor Red
    exit 2
}

switch ($Verb) {
    'Record' {
        $runtime = 'unknown'
        if ($env:CLAUDE_CODE_SESSION_ID) { $runtime = 'claude' }
        elseif ($env:FMS_AGENT_RUNTIME -match '(?i)codex') { $runtime = 'codex' }
        elseif ($env:FMS_AGENT_RUNTIME -match '(?i)gemini|antigravity') { $runtime = 'gemini' }
        elseif ($env:FMS_AGENT_RUNTIME -match '(?i)zcode') { $runtime = 'zcode' }
        $session = if ($runtime -eq 'claude') { $env:CLAUDE_CODE_SESSION_ID } else { [string]$env:FMS_AGENT_ID }
        $pyArgs = @($extractor, 'record', '--ticket', $Id, '--runtime', $runtime, '--repo-root', $repoRoot,
            '--ledger', $ledger, '--map-dir', (Join-Path $repoRoot "temp/$Id"), '--home', $HOME)
        if ($session) { $pyArgs += @('--session', $session) }
        if ($Transcript) { $pyArgs += @('--transcript', $Transcript) }
    }
    'Map' {
        $pyArgs = @($extractor, 'map', '--map', $mapPath, '--repo-root', $repoRoot)
        if ($Strict) { $pyArgs += '--strict' }
    }
    'Summary' {
        $pyArgs = @($extractor, 'summary', '--ledger', $ledger, '--top', "$Top")
        if ($Since) { $pyArgs += @('--since', $Since) }
        if ($Until) { $pyArgs += @('--until', $Until) }
        if ($Json) { $pyArgs += '--json' }
    }
}

. (Join-Path $PSScriptRoot '../utils/process-timeout.ps1')
# Start-Process joins ArgumentList with spaces and does not quote, so a spaced path is quoted here.
$quotedArgs = @($pyArgs | ForEach-Object { if ("$_" -match '\s') { '"' + $_ + '"' } else { "$_" } })
$run = Invoke-ProcessWithTimeout -FilePath $pythonPath -ArgumentList $quotedArgs -TimeoutSeconds $TimeoutSeconds
if ($run.Output) { Write-Output $run.Output.TrimEnd() }
if ($run.TimedOut) {
    Write-Host "ticket-cost: ticket_cost.py killed at the $TimeoutSeconds s cap." -ForegroundColor Red
    exit 2
}
$pyExit = $run.ExitCode
if ($pyExit -eq 0) { exit 0 }
Write-Host "ticket-cost: ticket_cost.py exited $pyExit." -ForegroundColor Red
# CHECK-VERDICT 2.15: the extractor's documented codes, each on purpose; anything else is no verdict.
if ($pyExit -eq 1) { exit 1 }
if ($pyExit -eq 3) { exit 3 }
exit 2
