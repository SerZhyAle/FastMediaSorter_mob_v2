#requires -Version 7.0
<#
.SYNOPSIS
    S4900 - contract suite for the handle isolation of the two Gradle spawn helpers.

.DESCRIPTION
    Subject: scripts/utils/spawn-handle-isolation.ps1, scripts/utils/process-timeout.ps1, scripts/builders/gradle-run-verdict.ps1

    HERMETIC. No Gradle: a fake wrapper leaves behind a survivor that inherited whatever handles
    reached the wrapper, which is all a daemon does to cause the defect.

    Each case reproduces the closure shape with two levels of captured output: this suite reads a
    caller's stdout pipe, the caller captures a gate's output through a second pipe, and the gate
    starts the fake client. So one case sees both halves - the gate's own pipe (the caller exits) and
    the spare copy of the outer pipe the gate inherited (the suite reaches end of stream).

    The control case starts the client without the isolation and must hold its caller. Without it a
    green suite would not say whether the shape can show the defect at all.

    The cases run concurrently, and the survivors are killed before the suite exits.

.EXAMPLE
    pwsh -NoProfile -File scripts/utils/spawn-handle-isolation.tests/Run-Tests.ps1

.NOTES
    Exit codes:
      0 - every case passed.
      1 - at least one case failed.
      2 - could not verify - not Windows, or a subject script is missing.
#>
[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\filedo-cli.ps1')

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..' '..' '..')).Path
$subjects = @(
    'scripts/utils/spawn-handle-isolation.ps1',
    'scripts/utils/process-timeout.ps1',
    'scripts/builders/gradle-run-verdict.ps1'
)
foreach ($subject in $subjects) {
    if (-not (Test-FmsFileDoPath -LiteralPath (Join-Path $repoRoot $subject))) {
        Write-Host "spawn-handle-isolation: COULD NOT VERIFY - missing $subject"
        exit 2
    }
}
if (-not $IsWindows) {
    Write-Host 'spawn-handle-isolation: COULD NOT VERIFY - handle inheritance is a Windows behaviour'
    exit 2
}

$survivorSeconds = 40
$returnCeilingMs = 20000
$controlGraceMs = 1500
$pwshExe = (Get-Process -Id $PID).Path
$scratch = Join-Path $repoRoot "temp/scratch/spawn-handle-isolation-$PID"

$script:pass = 0
$script:fail = 0
function Assert-That([string]$Name, [bool]$Condition, [string]$Detail = '') {
    if ($Condition) {
        Write-Host "  PASS  $Name" -ForegroundColor Green
        $script:pass++
    }
    else {
        Write-Host "  FAIL  $Name $Detail" -ForegroundColor Red
        $script:fail++
    }
}

# Started WITH a redirected stream, because that is what turns handle inheritance on for the survivor.
$survivorScript = @"
`$info = [System.Diagnostics.ProcessStartInfo]::new((Get-Process -Id `$PID).Path)
`$info.UseShellExecute = `$false
`$info.CreateNoWindow = `$true
`$info.RedirectStandardInput = `$true
foreach (`$token in '-NoProfile', '-Command', 'Start-Sleep -Seconds $survivorSeconds') { `$info.ArgumentList.Add(`$token) }
`$survivor = [System.Diagnostics.Process]::Start(`$info)
[System.IO.File]::WriteAllText((Join-Path `$PSScriptRoot 'survivor.pid'), [string]`$survivor.Id)
"@

$gateScript = @'
param($Repo, $Shape)
Add-Type -Namespace FmsTest -Name Handles -MemberDefinition @"
[System.Runtime.InteropServices.DllImport("kernel32.dll")] public static extern System.IntPtr GetStdHandle(int n);
[System.Runtime.InteropServices.DllImport("kernel32.dll")] public static extern bool GetHandleInformation(System.IntPtr h, out uint flags);
"@
function Get-InheritFlags {
    $flags = foreach ($id in -11, -12) {
        [uint32]$value = 0
        $null = [FmsTest.Handles]::GetHandleInformation([FmsTest.Handles]::GetStdHandle($id), [ref]$value)
        $value -band 1
    }
    return $flags -join ','
}
$before = Get-InheritFlags
$wrapper = Join-Path $PSScriptRoot 'fake gradlew.bat'
$log = Join-Path $PSScriptRoot 'client.log'
switch ($Shape) {
    'process' {
        . (Join-Path $Repo 'scripts/utils/process-timeout.ps1')
        $run = Invoke-ProcessWithTimeout -FilePath $wrapper -TimeoutSeconds 30
        Write-Host "client exit=$($run.ExitCode)"
        Write-Host $run.Output
    }
    'gradle' {
        . (Join-Path $Repo 'scripts/builders/gradle-run-verdict.ps1')
        $run = Invoke-GradleClientWithFileOutput -GradleWrapper $wrapper -LogPath $log
        Write-Host "client exit=$($run.ExitCode)"
    }
    'control' {
        $client = Start-Process -FilePath $wrapper -NoNewWindow -PassThru `
            -RedirectStandardOutput $log -RedirectStandardError "$log.err"
        $client.WaitForExit()
    }
}
Write-Host "inherit before=$before after=$(Get-InheritFlags)"
[System.IO.File]::WriteAllText((Join-Path $PSScriptRoot 'gate.done'), 'done')
'@

$callerScript = @'
param($Repo, $Shape)
$pwshExe = (Get-Process -Id $PID).Path
$out = & $pwshExe -NoProfile -File (Join-Path $PSScriptRoot 'gate.ps1') $Repo $Shape 2>&1 | Out-String
Write-Host $out
'@

$cases = @{}
try {
    foreach ($shape in 'process', 'gradle', 'control') {
        $dir = Join-Path $scratch $shape
        $null = New-FmsFileDoItem -ItemType Directory -Path $dir -Force
        Set-FmsFileDoContent -LiteralPath (Join-Path $dir 'survivor.ps1') -Value $survivorScript -Encoding utf8
        Set-FmsFileDoContent -LiteralPath (Join-Path $dir 'gate.ps1') -Value $gateScript -Encoding utf8
        Set-FmsFileDoContent -LiteralPath (Join-Path $dir 'caller.ps1') -Value $callerScript -Encoding utf8
        Set-FmsFileDoContent -LiteralPath (Join-Path $dir 'fake gradlew.bat') -Encoding ascii -Value @"
@echo off
"$pwshExe" -NoProfile -File "%~dp0survivor.ps1"
echo BUILD SUCCESSFUL
exit /b 7
"@
        $info = [System.Diagnostics.ProcessStartInfo]::new($pwshExe)
        $info.UseShellExecute = $false
        $info.CreateNoWindow = $true
        $info.RedirectStandardOutput = $true
        foreach ($token in '-NoProfile', '-File', (Join-Path $dir 'caller.ps1'), $repoRoot, $shape) {
            $info.ArgumentList.Add($token)
        }
        $caller = [System.Diagnostics.Process]::Start($info)
        $cases[$shape] = @{ Dir = $dir; Caller = $caller; Output = $caller.StandardOutput.ReadToEndAsync() }
    }

    Write-Host 'spawn-handle-isolation contract suite' -ForegroundColor Cyan
    foreach ($shape in 'process', 'gradle') {
        $case = $cases[$shape]
        $exited = $case.Caller.WaitForExit($returnCeilingMs)
        Assert-That "$shape - the capturing caller returns while the survivor lives" $exited 'the gate pipe was held'
        $closed = $exited -and $case.Output.Wait(2000)
        Assert-That "$shape - the outer pipe reaches end of stream" $closed 'a spare copy of the outer pipe was held'
        $text = if ($closed) { [string]$case.Output.Result } else { '' }

        $pidFile = Join-Path $case.Dir 'survivor.pid'
        $alive = (Test-FmsFileDoPath -LiteralPath $pidFile) -and
            ($null -ne (Get-Process -Id ([int](Get-FmsFileDoContent -LiteralPath $pidFile -Raw)) -ErrorAction SilentlyContinue))
        Assert-That "$shape - the survivor is still alive at that moment" $alive 'the case proves nothing without it'
        Assert-That "$shape - the client exit code survives" ($text -match 'client exit=7') "got '$text'"
        Assert-That "$shape - the client output is delivered" ($text -match 'BUILD SUCCESSFUL') "got '$text'"
        Assert-That "$shape - the inherit flags are restored" ($text -match 'inherit before=(\S+) after=\1\s') "got '$text'"
    }

    $control = $cases['control']
    $gateDone = Join-Path $control.Dir 'gate.done'
    $watch = [System.Diagnostics.Stopwatch]::StartNew()
    while (-not (Test-FmsFileDoPath -LiteralPath $gateDone) -and $watch.ElapsedMilliseconds -lt $returnCeilingMs) {
        Start-Sleep -Milliseconds 100
    }
    Assert-That 'control - the unisolated gate finished its own work' (Test-FmsFileDoPath -LiteralPath $gateDone) 'gate never finished'
    Assert-That 'control - the unisolated spawn holds the caller' `
        (-not $control.Caller.WaitForExit($controlGraceMs)) 'the shape does not reproduce the defect'
}
finally {
    foreach ($case in $cases.Values) {
        $pidFile = Join-Path $case.Dir 'survivor.pid'
        if (Test-FmsFileDoPath -LiteralPath $pidFile) {
            Stop-Process -Id ([int](Get-FmsFileDoContent -LiteralPath $pidFile -Raw)) -Force -ErrorAction SilentlyContinue
        }
        if (-not $case.Caller.WaitForExit(3000)) { $case.Caller.Kill($true) }
        $case.Caller.Dispose()
    }
    Remove-FmsFileDoItem -Path $scratch -Permanent -IgnoreErrors
}

Write-Host "spawn-handle-isolation: $(if ($script:fail -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($script:pass + $script:fail) skipped=0)"
if ($script:fail -gt 0) { exit 1 }
exit 0
