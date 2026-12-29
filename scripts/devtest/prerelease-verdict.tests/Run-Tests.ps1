#requires -Version 7.0
<#
.SYNOPSIS
    S4249 contract suite for the verdict's Maestro policy: advisory flows and flaky retries.

# Subject: scripts/devtest/prerelease-verdict.ps1

.DESCRIPTION
    Hermetic: runs scripts/devtest/prerelease-verdict.ps1 on fixture Maestro JSON and a fixture log
    written to a scratch folder under the system temp directory. No adb call, no device.

    The four cases pin the owner decision of 2026-10-14 (strategic S4249 section 3.2): a flow marked
    advisory that fails without an application crash in the log does not fail the verdict and is
    listed; the same failure with a crash of the application in the log fails it through the log
    dimension; a flow that passed only on its retry passes and is listed as flaky; a failure of an
    unmarked flow fails the verdict as before.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/run-script-suites.ps1 -ChangedFiles "scripts/devtest/prerelease-verdict.ps1"

.NOTES
    Exit codes:
      0 - every case passed.
      1 - at least one case failed.
#>
$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)

$repoRoot = Split-Path -Parent (Split-Path -Parent (Split-Path -Parent $PSScriptRoot))
$verdictScript = Join-Path $repoRoot 'scripts/devtest/prerelease-verdict.ps1'
if (-not (Test-FmsFileDoPath -LiteralPath $verdictScript)) {
    Write-Host "FAIL | verdict script not found: $verdictScript" -ForegroundColor Red
    exit 1
}

$script:passed = 0
$script:failed = 0

function Assert-Equal {
    param($Expected, $Actual, [string]$Label)
    if ("$Expected" -eq "$Actual") {
        Write-Host "PASS | $Label"
        $script:passed++
        return
    }
    Write-Host "FAIL | $Label" -ForegroundColor Red
    Write-Host "     | expected: $Expected | actual: $Actual" -ForegroundColor Red
    $script:failed++
}

$scratch = Join-Path ([System.IO.Path]::GetTempPath()) ('s4249-verdict-' + [guid]::NewGuid().ToString('N'))
New-FmsFileDoItem -ItemType Directory -Path $scratch -Force | Out-Null

$cleanLog = @('10-14 12:00:00.000  1000  1000 I ActivityManager: no findings in this capture')
$crashLog = @(
    '10-14 12:00:00.000  4321  4321 E AndroidRuntime: FATAL EXCEPTION: main',
    '10-14 12:00:00.001  4321  4321 E AndroidRuntime: Process: com.sza.fastmediasorter.debug, PID: 4321',
    '10-14 12:00:00.002  4321  4321 E AndroidRuntime: java.lang.IllegalStateException: fixture'
)

function New-Flow {
    param([string]$Name, [string]$Status = 'pass', [bool]$Flaky = $false, [string]$Advisory)
    return [ordered]@{ flow = $Name; pass = ($Status -eq 'pass'); status = $Status; skipReason = $null; log = $null
                       attempts = $(if ($Flaky -or $Status -ne 'pass') { 2 } else { 1 })
                       firstAttemptStatus = $(if ($Flaky) { 'fail' } else { $Status }); firstAttemptLog = $null
                       flaky = $Flaky; advisory = $(if ($Advisory) { $Advisory } else { $null }) }
}

function Invoke-Verdict {
    param([object[]]$Flows, [string[]]$LogLines, [string]$Tag)
    $suitePath = Join-Path $scratch "$Tag.json"
    $logPath = Join-Path $scratch "$Tag.log"
    [ordered]@{ pass = $true; total = $Flows.Count; failed = 0; skipped = 0; reason = $null; launcherMode = 'off'; flows = $Flows } |
        ConvertTo-Json -Depth 6 | Set-FmsFileDoContent -LiteralPath $suitePath -Encoding utf8NoBOM
    Set-FmsFileDoContent -LiteralPath $logPath -Value $LogLines -Encoding utf8NoBOM
    $out = & pwsh -NoProfile -File $verdictScript -LogFile $logPath -MaestroResults $suitePath -Json 2>&1
    $code = $LASTEXITCODE
    $json = $null
    try { $json = ($out | Where-Object { $_ -match '^\s*\{' } | Select-Object -First 1) | ConvertFrom-Json } catch { $json = $null }
    $text = & pwsh -NoProfile -File $verdictScript -LogFile $logPath -MaestroResults $suitePath 2>&1 | Out-String
    return [pscustomobject]@{ Code = $code; Json = $json; Text = $text }
}

try {
    $advisoryFail = New-Flow -Name 'stream_playback.yaml' -Status 'fail' -Advisory 'network'

    # Case 1: advisory failure without a crash.
    $noCrash = Invoke-Verdict -Flows @((New-Flow -Name 'app_launch.yaml'), $advisoryFail) -LogLines $cleanLog -Tag 'advisory-no-crash'
    Assert-Equal -Label 'advisory failure without a crash exits 0' -Expected 0 -Actual $noCrash.Code
    Assert-Equal -Label 'advisory failure without a crash is listed under advisoryFailures' `
        -Expected 'stream_playback.yaml (network)' -Actual (@($noCrash.Json.breakdown.maestro.advisoryFailures) -join ',')
    Assert-Equal -Label 'advisory failure has its own console line' `
        -Expected $true -Actual ($noCrash.Text -match 'maestro advisory failure .*stream_playback\.yaml')

    # Case 2: the same advisory failure with an application crash in the log.
    $withCrash = Invoke-Verdict -Flows @((New-Flow -Name 'app_launch.yaml'), $advisoryFail) -LogLines $crashLog -Tag 'advisory-crash'
    Assert-Equal -Label 'advisory failure with an app crash in the log exits 1' -Expected 1 -Actual $withCrash.Code
    Assert-Equal -Label 'advisory failure with a crash fails through the log dimension' `
        -Expected 'False/True' -Actual ("{0}/{1}" -f $withCrash.Json.breakdown.log.pass, $withCrash.Json.breakdown.maestro.pass)

    # Case 3: a flaky pass.
    $flaky = Invoke-Verdict -Flows @((New-Flow -Name 'launcher_home_smoke.yaml' -Flaky $true)) -LogLines $cleanLog -Tag 'flaky'
    Assert-Equal -Label 'flaky pass exits 0' -Expected 0 -Actual $flaky.Code
    Assert-Equal -Label 'flaky pass lists the flow under flaky' `
        -Expected 'launcher_home_smoke.yaml' -Actual (@($flaky.Json.breakdown.maestro.flaky) -join ',')
    Assert-Equal -Label 'flaky pass has its own console line' `
        -Expected $true -Actual ($flaky.Text -match 'maestro flaky .*launcher_home_smoke\.yaml')

    # Case 4: a non-advisory failure.
    $hard = Invoke-Verdict -Flows @((New-Flow -Name 'settings.yaml' -Status 'fail')) -LogLines $cleanLog -Tag 'non-advisory'
    Assert-Equal -Label 'non-advisory failure exits 1' -Expected 1 -Actual $hard.Code
    Assert-Equal -Label 'non-advisory failure is a maestro failure, not advisory' `
        -Expected 'settings.yaml/' -Actual ("{0}/{1}" -f (@($hard.Json.breakdown.maestro.failures) -join ','), (@($hard.Json.breakdown.maestro.advisoryFailures) -join ','))

    # Case 5 - S4465: the emulator's swap-behavior and WebView cache-creation lines. Benign only with the
    # EGL_emulation marker in the same capture; the same lines without it keep the log dimension failing.
    $appStart = '10-27 14:17:29.811  1600  1600 I ActivityManager: Start proc 23731:com.sza.fastmediasorter.debug/u0a176 for next-top-activity {com.sza.fastmediasorter.debug/com.sza.fastmediasorter.ui.main.MainActivity}'
    $softwareMarker = '10-27 14:17:31.102 23731 24011 D EGL_emulation: app_time_stats: avg=16.12ms min=5.02ms max=23.55ms count=61'
    $swapAndCache = @(
        '10-27 14:17:31.318 23731 24015 E OpenGLRenderer: Unable to match the desired swap behavior.',
        '10-27 14:17:31.689 23731 24056 E chromium: [ERROR:simple_backend_impl.cc(749)] Simple Cache Backend: cache directory inaccessible right after creation; path: /data/user/0/com.sza.fastmediasorter.debug/cache/WebView/Default/HTTP Cache/Code Cache/js',
        '10-27 14:17:31.694 23731 24070 E chromium: [ERROR:disk_cache.cc(205)] Unable to create cache'
    )

    $swapEmulator = Invoke-Verdict -Flows @((New-Flow -Name 'app_launch.yaml')) -LogLines (@($appStart, $softwareMarker) + $swapAndCache) -Tag 's4465-emulator'
    Assert-Equal -Label 'S4465: swap and cache lines on a software-rendered capture exit 0' -Expected 0 -Actual $swapEmulator.Code
    Assert-Equal -Label 'S4465: log dimension passes on a software-rendered capture' -Expected 'True' -Actual $swapEmulator.Json.breakdown.log.pass
    Assert-Equal -Label 'S4465: the capture is recorded as software-rendered' -Expected 'True' -Actual $swapEmulator.Json.breakdown.log.softwareRenderedCapture

    $swapDevice = Invoke-Verdict -Flows @((New-Flow -Name 'app_launch.yaml')) -LogLines (@($appStart) + $swapAndCache) -Tag 's4465-device'
    Assert-Equal -Label 'S4465: the same lines without the marker exit 1' -Expected 1 -Actual $swapDevice.Code
    Assert-Equal -Label 'S4465: log dimension fails without the marker' -Expected 'False' -Actual $swapDevice.Json.breakdown.log.pass

    # Case 6 - FMSAND-5703: carried flows and walkSelection metadata.
    $carriedSuitePath = Join-Path $scratch 'carried-walk.json'
    $carriedLogPath = Join-Path $scratch 'carried-walk.log'
    Set-FmsFileDoContent -LiteralPath $carriedLogPath -Value $cleanLog -Encoding utf8NoBOM
    [ordered]@{
        pass          = $true
        total         = 2
        failed        = 0
        skipped       = 0
        carried       = 1
        reason        = $null
        launcherMode  = 'off'
        flows         = @(
            (New-Flow -Name 'app_launch.yaml'),
            [ordered]@{ flow = 'settings.yaml'; pass = $true; status = 'pass'; skipReason = $null; log = 'prior.log'; attempts = 0; firstAttemptStatus = $null; firstAttemptLog = $null; flaky = $false; advisory = $null; carried = $true; carriedFromStamp = 'prev_01' }
        )
        walkSelection = [ordered]@{
            mode             = 'changed-only'
            ranCount         = 1
            carriedCount     = 1
            selectedSections = @([ordered]@{ id = 'core-launch'; reason = '1 file(s) changed' })
            carriedSections  = @([ordered]@{ id = 'settings'; reason = 'unchanged since prev_01' })
        }
    } | ConvertTo-Json -Depth 6 | Set-FmsFileDoContent -LiteralPath $carriedSuitePath -Encoding utf8NoBOM
    $carriedJsonOut = & pwsh -NoProfile -File $verdictScript -LogFile $carriedLogPath -MaestroResults $carriedSuitePath -Json 2>&1
    $carriedCode = $LASTEXITCODE
    $carriedJson = ($carriedJsonOut | Where-Object { $_ -match '^\s*\{' } | Select-Object -First 1) | ConvertFrom-Json
    $carriedText = & pwsh -NoProfile -File $verdictScript -LogFile $carriedLogPath -MaestroResults $carriedSuitePath 2>&1 | Out-String
    Assert-Equal -Label 'FMSAND-5703: verdict with carried flows exits 0' -Expected 0 -Actual $carriedCode
    Assert-Equal -Label 'FMSAND-5703: verdict breakdown counts fresh and carried flows' -Expected '2/1/1/True' `
        -Actual ("{0}/{1}/{2}/{3}" -f $carriedJson.breakdown.maestro.total, $carriedJson.breakdown.maestro.fresh, $carriedJson.breakdown.maestro.carried, $carriedJson.breakdown.maestro.pass)
    Assert-Equal -Label 'FMSAND-5703: verdict console prints maestro walk scope line' -Expected $true `
        -Actual ($carriedText -match 'maestro walk scope: 1 fresh flow\(s\), 1 carried from last valid pass \(fresh: core-launch; carried: settings\)')
}
finally {
    Remove-FmsFileDoItem -Path $scratch -Permanent -IgnoreErrors
}

Write-Host ""
Write-Host "prerelease-verdict.tests: $(if ($script:failed -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($script:passed + $script:failed) skipped=0)"
if ($script:failed -gt 0) { exit 1 }
exit 0
