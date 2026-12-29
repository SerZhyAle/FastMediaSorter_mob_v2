<#
.SYNOPSIS
    Contract tests for scripts/utils/filedo-run.ps1 (Invoke-FmsFileDoRunLogged).

.DESCRIPTION
    Verifies supervised `filedo run --echo --log --json` invocation, exact child exit-code
    extraction from `data.exitCode`, `--keep-descendants` and `--cwd` forwarding, `-Append`
    log preservation, capability-probe fallback on older filedo binaries, and native fallback
    when `FILEDO_CLI_DISABLE=1`. Also checks PowerShell syntax of all migrated scripts.

    Exit codes:
      0  All tests passed
      1  One or more tests failed

.EXAMPLE
    pwsh -NoProfile -File scripts/utils/filedo-run.tests/Run-Tests.ps1
#>

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..')).Path
. (Join-Path $repoRoot 'scripts\utils\filedo-run.ps1')

$passed = 0
$failed = 0

function Assert-Eq {
    param([string]$Name, $Expected, $Actual)
    if ($Expected -eq $Actual) {
        $script:passed++
    } else {
        Write-Error "FAIL [$Name]: expected '$Expected' | actual '$Actual'" -ErrorAction Continue
        $script:failed++
    }
}

function Assert-True {
    param([string]$Name, [bool]$Condition, [string]$Detail = '')
    if ($Condition) {
        $script:passed++
    } else {
        Write-Error "FAIL [$Name]: condition false ($Detail)" -ErrorAction Continue
        $script:failed++
    }
}

$scratch = Join-Path $repoRoot ("temp\FMSAND-6088\tests-" + [guid]::NewGuid().ToString('N').Substring(0, 8))
[void][IO.Directory]::CreateDirectory($scratch)

$savedDisable = $env:FILEDO_CLI_DISABLE
$savedExe = $env:FILEDO_CLI_EXE

try {
    # 1. Native fallback (FILEDO_CLI_DISABLE=1): exit 0, exit 7, -Append, -WorkingDirectory
    $env:FILEDO_CLI_DISABLE = '1'
    $env:FILEDO_CLI_EXE = ''
    Reset-FmsFileDoRunEchoCache
    Assert-Eq 'native-probe-false' $false (Test-FmsFileDoRunEchoSupport)

    $log1 = Join-Path $scratch 'native-pass.log'
    $code1 = Invoke-FmsFileDoRunLogged -FilePath 'cmd.exe' -ArgumentList @('/d', '/c', 'echo native-line-1') -LogPath $log1
    Assert-Eq 'native-pass-exit' 0 $code1
    Assert-True 'native-pass-log' (([IO.File]::ReadAllText($log1)) -match 'native-line-1') 'missing native-line-1'

    $code2 = Invoke-FmsFileDoRunLogged -FilePath 'cmd.exe' -ArgumentList @('/d', '/c', 'echo native-line-2& exit /b 7') -LogPath $log1 -Append
    Assert-Eq 'native-fail-exit' 7 $code2
    $text1 = [IO.File]::ReadAllText($log1)
    Assert-True 'native-append-keeps-first' ($text1 -match 'native-line-1') 'lost first line'
    Assert-True 'native-append-adds-second' ($text1 -match 'native-line-2') 'missing second line'

    $subDir = Join-Path $scratch 'cwd-sub'
    [void][IO.Directory]::CreateDirectory($subDir)
    $cwdLog = Join-Path $scratch 'native-cwd.log'
    $codeCwd = Invoke-FmsFileDoRunLogged -FilePath 'cmd.exe' -ArgumentList @('/d', '/c', 'cd') -LogPath $cwdLog -WorkingDirectory $subDir
    Assert-Eq 'native-cwd-exit' 0 $codeCwd
    Assert-True 'native-cwd-log' (([IO.File]::ReadAllText($cwdLog)) -match 'cwd-sub') 'wrong working directory'

    # 2. Fake old filedo (no --echo): probe returns false and falls back to native
    $oldShim = Join-Path $scratch 'filedo-old.cmd'
    @'
@echo off
if "%1"=="can" (
  echo {"exitCode":1,"data":{"supported":false}}
  exit /b 1
)
exit /b 10
'@ | Set-Content -LiteralPath $oldShim -Encoding ASCII

    $env:FILEDO_CLI_DISABLE = ''
    $env:FILEDO_CLI_EXE = $oldShim
    Reset-FmsFileDoRunEchoCache
    Assert-Eq 'old-filedo-probe-false' $false (Test-FmsFileDoRunEchoSupport)

    $logOld = Join-Path $scratch 'old-fallback.log'
    $codeOld = Invoke-FmsFileDoRunLogged -FilePath 'cmd.exe' -ArgumentList @('/d', '/c', 'echo old-fallback-ok& exit /b 5') -LogPath $logOld
    Assert-Eq 'old-fallback-exit' 5 $codeOld
    Assert-True 'old-fallback-log' (([IO.File]::ReadAllText($logOld)) -match 'old-fallback-ok') 'missing fallback output'

    # 3. Fake supervised filedo with --echo: tests exact data.exitCode, --keep-descendants, --cwd, -Append
    $echoShim = Join-Path $scratch 'filedo-echo.cmd'
    $shimHelper = Join-Path $scratch 'filedo-echo-handler.ps1'
    @'
$AllArgs = @($args)
if ($AllArgs.Count -ge 1 -and $AllArgs[0] -eq 'can') {
    Write-Output '{"exitCode":0,"data":{"supported":true}}'
    exit 0
}
$logPath = ''
$keep = $false
$cwdArg = ''
$childIdx = -1
for ($i = 0; $i -lt $AllArgs.Count; $i++) {
    if ($AllArgs[$i] -eq '--log' -and $i + 1 -lt $AllArgs.Count) { $logPath = $AllArgs[$i + 1] }
    if ($AllArgs[$i] -eq '--keep-descendants') { $keep = $true }
    if ($AllArgs[$i] -eq '--cwd' -and $i + 1 -lt $AllArgs.Count) { $cwdArg = $AllArgs[$i + 1] }
    if ($AllArgs[$i] -eq '--') { $childIdx = $i + 1; break }
}
$joined = ($AllArgs -join ' ')
$childExit = if ($joined -match 'FAIL_CODE_9') { 9 } else { 0 }
$wrapperExit = if ($childExit -ne 0) { 1 } else { 0 }
[IO.File]::WriteAllText($logPath, "supervised keep=$keep cwd=$cwdArg exit=$childExit`r`n", [Text.UTF8Encoding]::new($false))
[Console]::Error.WriteLine("live-echo exit=$childExit")
Write-Output ('{"exitCode":' + $wrapperExit + ',"data":{"exitCode":' + $childExit + '}}')
exit $wrapperExit
'@ | Set-Content -LiteralPath $shimHelper -Encoding UTF8

    @"
@echo off
pwsh -NoProfile -File "$shimHelper" %*
exit /b %ERRORLEVEL%
"@ | Set-Content -LiteralPath $echoShim -Encoding ASCII

    $env:FILEDO_CLI_DISABLE = ''
    $env:FILEDO_CLI_EXE = $echoShim
    Reset-FmsFileDoRunEchoCache
    Assert-Eq 'echo-filedo-probe-true' $true (Test-FmsFileDoRunEchoSupport)

    $supLog = Join-Path $scratch 'supervised.log'
    $supPass = Invoke-FmsFileDoRunLogged -FilePath 'dummy.exe' -ArgumentList @('PASS_RUN') -LogPath $supLog -KeepDescendants -WorkingDirectory $subDir
    Assert-Eq 'supervised-pass-exit' 0 $supPass
    $supText = [IO.File]::ReadAllText($supLog)
    Assert-True 'supervised-keep-descendants' ($supText -match 'keep=True') $supText
    Assert-True 'supervised-cwd-forwarded' ($supText -match 'cwd-sub') $supText

    $supFail = Invoke-FmsFileDoRunLogged -FilePath 'dummy.exe' -ArgumentList @('FAIL_CODE_9') -LogPath $supLog -Append
    Assert-Eq 'supervised-fail-exact-exit' 9 $supFail
    $supText2 = [IO.File]::ReadAllText($supLog)
    Assert-True 'supervised-append-keeps-first' ($supText2 -match 'exit=0') $supText2
    Assert-True 'supervised-append-adds-second' ($supText2 -match 'exit=9') $supText2
    $leftoverParts = @([IO.Directory]::GetFiles($scratch, 'supervised.log.part.*'))
    Assert-Eq 'supervised-part-cleaned' 0 $leftoverParts.Count

    # 4. Syntax parse of all migrated scripts
    $scriptsToParse = @(
        'scripts\utils\filedo-run.ps1',
        'scripts\utils\filedo-cli.ps1',
        'scripts\builders\build-and-push-all.ps1',
        'scripts\builders\compile-vp9-classes.ps1',
        'scripts\builders\compile-ffmpeg-classes.ps1',
        'scripts\builders\compile-av1-classes.ps1',
        'scripts\utils\run-maestro-stress.ps1',
        'scripts\ocrbench\measure-robolectric-upgrade.ps1',
        'scripts\devtest\monkey-sweep.ps1'
    )
    foreach ($rel in $scriptsToParse) {
        $full = Join-Path $repoRoot $rel
        $tokens = $null
        $errors = $null
        [void][System.Management.Automation.Language.Parser]::ParseFile($full, [ref]$tokens, [ref]$errors)
        Assert-Eq ("parse-$rel") 0 $errors.Count
    }
} finally {
    $env:FILEDO_CLI_DISABLE = $savedDisable
    $env:FILEDO_CLI_EXE = $savedExe
    Reset-FmsFileDoRunEchoCache
    if ([IO.Directory]::Exists($scratch)) {
        try { [IO.Directory]::Delete($scratch, $true) } catch { $null = $_ }
    }
}

if ($failed -gt 0) {
    Write-Error "filedo-run.tests: FAIL ($passed passed, $failed failed)" -ErrorAction Continue
    exit 1
}
Write-Host "filedo-run.tests: PASS ($passed assertions)"
exit 0
