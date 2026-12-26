#requires -Version 7.0
<#
.SYNOPSIS
    Register, remove or inspect the nightly Windows scheduled task that runs the readiness pass (FMSAND-5698).

.DESCRIPTION
    The readiness pass (scripts/release/run-readiness-pass.ps1) is the owner's choice of 2026-12-17: a
    nightly unattended run that brings the tree to the release green, named as an exception to
    CLAUDE.md Rule 37. The task runs it as the current user, only while that user is logged on, from the
    repository root; the pass leaves temp/readiness/<stamp>/report.json and temp/readiness/last.json.

    This script takes no lock and posts nothing to the agent chat: it configures the scheduler, it is
    not an agent. It removes only the task it is named.

.PARAMETER Action
    Register, Unregister or Status (the default).

.PARAMETER TaskName
    Name of the scheduled task. Defaults to FastMediaSorter-ReadinessPass.

.PARAMETER At
    Local time of the nightly run, HH:mm. Defaults to 03:00.

.PARAMETER WhatIf
    With Register: print the exact definition that would be registered and change nothing.

.EXAMPLE
    pwsh -NoProfile -File scripts/release/register-readiness-task.ps1 -Action Register -WhatIf

.EXAMPLE
    pwsh -NoProfile -File scripts/release/register-readiness-task.ps1 -Action Register

.EXAMPLE
    pwsh -NoProfile -File scripts/release/register-readiness-task.ps1

.NOTES
    Exit codes:
      0 - done: registered, removed, or the Status of a registered task printed
      1 - Status or Unregister found no task of that name
      2 - could not act: the ScheduledTasks module is unavailable, -At is not a time, or the scheduler refused
#>
[CmdletBinding()]
param(
    [ValidateSet('Register', 'Unregister', 'Status')]
    [string] $Action = 'Status',
    [string] $TaskName = 'FastMediaSorter-ReadinessPass',
    [string] $At = '03:00',
    [switch] $WhatIf
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

$ErrorActionPreference = 'Stop'

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$pwshExe = [Diagnostics.Process]::GetCurrentProcess().MainModule.FileName
$passScript = Join-Path $repoRoot 'scripts\release\run-readiness-pass.ps1'
$reportDir = Join-Path $repoRoot 'temp\readiness'
$taskArgument = "-NoProfile -WindowStyle Hidden -File `"$passScript`""

if (-not (Get-Command -Name Register-ScheduledTask -ErrorAction SilentlyContinue)) {
    Write-Error 'register-readiness-task: the ScheduledTasks module is unavailable on this machine.' -ErrorAction Continue
    exit 2
}

$parsedAt = [datetime]::MinValue
if (-not [datetime]::TryParseExact($At, 'HH:mm', [System.Globalization.CultureInfo]::InvariantCulture,
        [System.Globalization.DateTimeStyles]::None, [ref] $parsedAt)) {
    Write-Error "register-readiness-task: -At '$At' is not a time in HH:mm form." -ErrorAction Continue
    exit 2
}

$existing = Get-ScheduledTask -TaskName $TaskName -ErrorAction SilentlyContinue

switch ($Action) {
    'Register' {
        Write-Host "register-readiness-task: task      $TaskName"
        Write-Host "register-readiness-task: runs      daily at $At, as $([Environment]::UserName), only while logged on"
        Write-Host "register-readiness-task: execute   $pwshExe"
        Write-Host "register-readiness-task: arguments $taskArgument"
        Write-Host "register-readiness-task: directory $repoRoot"
        if ($WhatIf) {
            Write-Host 'register-readiness-task: -WhatIf - nothing registered.'
            exit 0
        }
        try {
            $taskAction = New-ScheduledTaskAction -Execute $pwshExe -Argument $taskArgument -WorkingDirectory $repoRoot
            $trigger = New-ScheduledTaskTrigger -Daily -At $parsedAt
            $principal = New-ScheduledTaskPrincipal -UserId ([Security.Principal.WindowsIdentity]::GetCurrent().Name) -LogonType Interactive
            # Hours, not minutes: a cold unit-test compile, the release-scope gates and the suites of a
            # whole release diff run back to back.
            $settings = New-ScheduledTaskSettingsSet -StartWhenAvailable -ExecutionTimeLimit (New-TimeSpan -Hours 5) -MultipleInstances IgnoreNew
            $null = Register-ScheduledTask -TaskName $TaskName -Action $taskAction -Trigger $trigger -Principal $principal `
                -Settings $settings -Description 'FastMediaSorter: nightly readiness pass (scripts/release/run-readiness-pass.ps1).' -Force
        }
        catch {
            Write-Error "register-readiness-task: the scheduler refused - $($_.Exception.Message)" -ErrorAction Continue
            exit 2
        }
        $replaced = if ($existing) { ' (replaced the previous definition)' } else { '' }
        Write-Host "register-readiness-task: registered $TaskName$replaced. Reports go to $reportDir."
        exit 0
    }
    'Unregister' {
        if (-not $existing) {
            Write-Host "register-readiness-task: no task named $TaskName - nothing to remove."
            exit 1
        }
        try {
            Unregister-ScheduledTask -TaskName $TaskName -Confirm:$false
        }
        catch {
            Write-Error "register-readiness-task: the scheduler refused to remove $TaskName - $($_.Exception.Message)" -ErrorAction Continue
            exit 2
        }
        Write-Host "register-readiness-task: removed $TaskName."
        exit 0
    }
    default {
        if (-not $existing) {
            Write-Host "register-readiness-task: no task named $TaskName is registered."
            exit 1
        }
        $info = Get-ScheduledTaskInfo -TaskName $TaskName
        Write-Host "register-readiness-task: $TaskName is $($existing.State)"
        $fmt = { param($t) if ($t -and $t.Year -gt 2000) { $t.ToString('yyyy-MM-dd HH:mm', [System.Globalization.CultureInfo]::InvariantCulture) } else { 'never' } }
        Write-Host "  next run: $(& $fmt $info.NextRunTime)   last run: $(& $fmt $info.LastRunTime)   last result: $($info.LastTaskResult)"
        $last = Join-Path $reportDir 'last.json'
        if (Test-FmsFileDoPath -LiteralPath $last) {
            $report = Get-FmsFileDoContent -LiteralPath $last -Raw | ConvertFrom-Json
            Write-Host "  last pass: $($report.status) (exit $($report.exitCode)) finished $($report.finishedAtUtc)"
        }
        else {
            Write-Host '  last pass: none yet'
        }
        exit 0
    }
}
