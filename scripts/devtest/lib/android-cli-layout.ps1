<#
.SYNOPSIS
  Android CLI tree source for adb.ps1's tree verbs (S4901), dot-sourced by adb.ps1.

.DESCRIPTION
  Read-UiTreeViaAndroidCli answers a uiautomator idle refusal with `android layout --no-idle --full`.
  Calls Invoke-Adb and ConvertFrom-AndroidCliLayout from the caller's scope (adb.ps1, lib/ui-tree.ps1).

  Sourced, never executed directly, so it declares no exit codes of its own.
#>

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name Find-FmsFileDoProgram -Value Get-Command }

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

# S4901: the one tree source that reads a never-idle window. `android layout --no-idle --full`
# (Android CLI, `winget install --id Google.AndroidCLI`) returned the player's tree in 1.8 s while audio
# played and `uiautomator dump` refused, and matched a back-to-back uiautomator dump of a quiet screen
# on all 84 labelled nodes, bounds included (emulator sp_audit_api35, 2026-11-26). Used only after an
# idle refusal; without the CLI the refusal stands exactly as before. FMS_ANDROID_CLI names the
# executable, or 'off' disables the fallback (the hermetic suite sets it).
# Two traps measured on the same run. The CLI exits 0 and writes no file when its own idle wait fails
# (without --no-idle), so success is the file, never the exit code. And it leaves an instrumentation
# server resident that holds the device's UiAutomation connection: every later `uiautomator dump`
# answers 'Killed' until that package is force-stopped, so it is stopped after every call.
$script:AndroidCliHelperPackage = 'com.android.cli.interact.instrumentation'

function Get-AndroidCliPath {
    $override = $env:FMS_ANDROID_CLI
    if ($override -eq 'off') { return $null }
    if ($override) { return $(if (Test-FmsFileDoPath -LiteralPath $override -PathType Leaf) { $override } else { $null }) }
    $cmd = Find-FmsFileDoProgram 'android' -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    return $(if ($cmd) { $cmd.Source } else { $null })
}

function Read-UiTreeViaAndroidCli {
    param([string]$Id, [int]$TimeoutMs = 15000)
    $cli = Get-AndroidCliPath
    if (-not $cli) { return $null }
    $out = [System.IO.Path]::Combine([System.IO.Path]::GetTempPath(), "fms_layout_$([guid]::NewGuid().ToString('N')).json")
    try {
        $psi = [System.Diagnostics.ProcessStartInfo]::new($cli)
        foreach ($arg in @('--no-metrics', 'layout', "--device=$Id", '--no-idle', '--full', "--output=$out")) {
            $psi.ArgumentList.Add($arg)
        }
        $psi.RedirectStandardOutput = $true
        $psi.RedirectStandardError = $true
        $psi.UseShellExecute = $false
        $psi.CreateNoWindow = $true
        $proc = [System.Diagnostics.Process]::Start($psi)
        $null = $proc.StandardOutput.ReadToEndAsync()
        $null = $proc.StandardError.ReadToEndAsync()
        if (-not $proc.WaitForExit($TimeoutMs)) {
            try { $proc.Kill($true) } catch [System.InvalidOperationException] { <# exited between timeout and kill #> }
            $win = ''
            if (Get-Command Invoke-AdbBounded -ErrorAction SilentlyContinue) {
                $win = (Invoke-AdbBounded -Id $Id -TimeoutMs 3000 -AdbArgs @('shell', 'dumpsys', 'window')) -join "`n"
            }
            if ($win -match 'com\.android\.vending|PackageInstaller|VerifyApps') {
                Write-Host "NOTE android layout timed out on $Id under Play Protect / installer dialog - dismiss with DPAD_DOWN then DPAD_CENTER (BACK does not dismiss)" -ForegroundColor Yellow
            } else {
                Write-Host "NOTE android layout timed out after ${TimeoutMs}ms on $Id" -ForegroundColor Yellow
            }
            return @{ ok = $false; xml = $null; idleRefusal = $true; cliBlocked = $true; raw = 'android layout timed out (Play Protect?)' }
        }
        if (-not (Test-FmsFileDoPath -LiteralPath $out -PathType Leaf)) { return $null }
        $xml = ConvertFrom-AndroidCliLayout -Json (Get-FmsFileDoContent -LiteralPath $out -Raw -Encoding UTF8)
        return @{ ok = $true; xml = $xml; idleRefusal = $false; raw = 'android layout --no-idle'; source = 'android-cli' }
    } catch {
        Write-Host "NOTE android layout fallback failed on ${Id}: $($_.Exception.Message)" -ForegroundColor Yellow
        return $null
    } finally {
        Remove-FmsFileDoItem -Path $out -Permanent -IgnoreErrors
        Invoke-Adb $Id @('shell', 'am', 'force-stop', $script:AndroidCliHelperPackage) -AllowFail | Out-Null
    }
}

# ---------- uiautomator node tree ----------

# Dump the node tree and bring it back as parsed XML. The remote path never crosses bash, which is
# the same reason pull/push live in adb.ps1 at all (S1578) - MSYS rewrites /sdcard/x into a path
# inside the Git installation, and adb then reports a missing remote object.
# S3238/S3289: idle refusals cap at one retry before falling back to Android CLI (S4901).
$script:UiTreeIdleRefusal = 'could not get idle state'
$script:UiTreeIdleAttempts = 2

function Get-UiTreeIdleRefusalText {
    param([int]$Attempts, [string]$LastOut)
    return ("uiautomator refused with 'could not get idle state' in $Attempts attempt(s); last answer was: " +
        "$($LastOut.Trim()). The dump waits for 500 ms with no accessibility event anywhere on the device " +
        "(budget 10 s) and has no flag to shorten or skip that wait. A window carrying a live readout - the " +
        "player while audio plays, the broadcast screen while broadcasting - emits a content-change event about " +
        "every 100 ms and never leaves that gap, so this screen will not dump however long you wait (S3289, " +
        "measured on RFCR110NBQJ). What works instead: install the Android CLI (winget install --id " +
        "Google.AndroidCLI) - this wrapper then reads the screen through `android layout --no-idle` (S4901); " +
        "`shot` for a screenshot; this same screen once the readout stops. The app-side cure is S3293, and " +
        "dumpsys was measured unusable as a second tree source (dev/REFUTED_APPROACHES.md)")
}

function Read-UiTreeOnce {
    param([string]$Id, [string]$RemotePath)
    $str = Invoke-AdbBounded -Id $Id -TimeoutMs 15000 -IncludeStderr -AdbArgs @('exec-out', 'uiautomator', 'dump', '/dev/tty')
    if ($null -eq $str) {
        $viaCli = Read-UiTreeViaAndroidCli -Id $Id
        if ($viaCli) { return $viaCli }
        return @{ ok = $false; xml = $null; idleRefusal = $false; cliBlocked = $true; raw = 'uiautomator dump timed out' }
    }
    if ($str -match '(?s)(<\?xml.*?</hierarchy>)') {
        return @{ ok = $true; xml = $Matches[1]; idleRefusal = $false; raw = $str }
    }
    if ($str -match $script:UiTreeIdleRefusal) {
        $viaCli = Read-UiTreeViaAndroidCli -Id $Id
        if ($viaCli) { return $viaCli }
        return @{ ok = $false; xml = $null; idleRefusal = $true; raw = $str }
    }
    Invoke-Adb $Id @('shell', 'rm', '-f', $RemotePath) -AllowFail | Out-Null
    $dumpOut = Invoke-AdbBounded -Id $Id -TimeoutMs 15000 -IncludeStderr -AdbArgs @('shell', 'uiautomator', 'dump', $RemotePath)
    if ($null -eq $dumpOut) {
        $viaCli = Read-UiTreeViaAndroidCli -Id $Id
        if ($viaCli) { return $viaCli }
        return @{ ok = $false; xml = $null; idleRefusal = $false; cliBlocked = $true; raw = 'uiautomator file dump timed out' }
    }
    if ($dumpOut -match $script:UiTreeIdleRefusal) {
        $viaCli = Read-UiTreeViaAndroidCli -Id $Id
        if ($viaCli) { return $viaCli }
        return @{ ok = $false; xml = $null; idleRefusal = $true; raw = $dumpOut }
    }
    if ($dumpOut -match 'dumped to') {
        $tempLocal = [System.IO.Path]::GetTempFileName()
        try {
            Invoke-Adb $Id @('pull', $RemotePath, $tempLocal) -AllowFail | Out-Null
            Invoke-Adb $Id @('shell', 'rm', '-f', $RemotePath) -AllowFail | Out-Null
            if (Test-FmsFileDoPath -LiteralPath $tempLocal -PathType Leaf) {
                $fileXml = Get-FmsFileDoContent -LiteralPath $tempLocal -Raw -Encoding UTF8
                return @{ ok = $true; xml = $fileXml; idleRefusal = $false; raw = $dumpOut }
            }
        } finally {
            Remove-FmsFileDoItem -Path $tempLocal -Permanent -IgnoreErrors
        }
    }
    return @{ ok = $false; xml = $null; idleRefusal = $false; raw = $dumpOut }
}

. (Join-Path $PSScriptRoot 'rotation-lock.ps1')

# S5355: both tree sources hold a UiAutomation connection, which rewrites the rotation lock on release.
function Get-UiTree {
    param([string]$Id, [string]$Destination, [int]$Attempts = 3, [switch]$Stable, [switch]$NoIdle)
    $treeArgs = $PSBoundParameters
    $runAdb = { param([string[]]$a) Invoke-AdbBounded -Id $Id -TimeoutMs 3000 -AdbArgs $a }
    Invoke-WithRotationLockKept -Adb $runAdb -Body { Read-UiTreeSettled @treeArgs }
}

function Read-UiTreeSettled {
    param([string]$Id, [string]$Destination, [int]$Attempts = 3, [switch]$Stable, [switch]$NoIdle)
    $remote = '/sdcard/_fms_tree.xml'
    $retryDelayMs = 800
    $stableDelayMs = 400
    $sawIdleRefusal = $false
    $budget = $Attempts
    $firstRead = $null

    if ($NoIdle) {
        $cliFirst = Read-UiTreeViaAndroidCli -Id $Id
        if ($cliFirst) {
            $firstRead = $cliFirst
            if ($cliFirst.idleRefusal) { $sawIdleRefusal = $true }
        }
    }

    if ($null -eq $firstRead) {
        for ($attempt = 1; $attempt -le $budget; $attempt++) {
            $firstRead = Read-UiTreeOnce -Id $Id -RemotePath $remote
            if ($firstRead.ok -or $firstRead.cliBlocked) { break }
            if ($firstRead.idleRefusal) {
                $sawIdleRefusal = $true
                if ($budget -gt $script:UiTreeIdleAttempts) { $budget = $script:UiTreeIdleAttempts }
            }
            if ($attempt -lt $budget) { Wait-FmsFileDoDuration -Milliseconds ($retryDelayMs * $attempt) }
        }
    }

    if ($null -eq $firstRead -or -not $firstRead.ok) {
        $lastOut = if ($firstRead) { $firstRead.raw } else { '' }
        if ($sawIdleRefusal) { Fail 7 ((Get-UiTreeIdleRefusalText -Attempts $budget -LastOut $lastOut) + "`n" + (Get-AnimationsOffHint -Id $Id)) }
        Fail 7 ("uiautomator produced no tree in $budget attempt(s); last answer was: $($lastOut.Trim()). It " +
            "refuses while the window is still animating - let the screen settle and re-run")
    }

    $previous = $firstRead.xml
    Set-FmsFileDoContent -LiteralPath $Destination -Value $previous -NoNewline -Encoding UTF8

    if (-not $Stable -or $firstRead.source -eq 'android-cli') {
        if ($firstRead.source -eq 'android-cli') {
            Write-Host "NOTE uiautomator could not idle on $Id - tree read through android layout --no-idle (S4901)" -ForegroundColor Yellow
        }
        try { return [xml]$previous } catch { Fail 7 "the node tree at $Destination is not valid XML: $($_.Exception.Message)" }
    }

    $settled = $false
    $wentNonIdle = $false
    for ($read = 2; $read -le $Attempts; $read++) {
        Wait-FmsFileDoDuration -Milliseconds $stableDelayMs
        $nextRead = Read-UiTreeOnce -Id $Id -RemotePath $remote
        if ($nextRead.idleRefusal) { $wentNonIdle = $true; break }
        if (-not $nextRead.ok) { continue }
        $current = $nextRead.xml
        if ($current -eq $previous) { $settled = $true; break }
        $previous = $current
    }
    Set-FmsFileDoContent -LiteralPath $Destination -Value $previous -NoNewline -Encoding UTF8
    if ($wentNonIdle) {
        Write-Host ("NOTE the screen stopped idling before the read could be confirmed on $Id - the listing is " +
            "the first tree and may lag the screen (S3289: a live readout blocks every further dump)") -ForegroundColor Yellow
    } elseif (-not $settled) {
        Write-Host "NOTE the tree did not settle after $Attempts reads on $Id - the listing may lag the screen" -ForegroundColor Yellow
    }
    try { return [xml]$previous } catch { Fail 7 "the node tree at $Destination is not valid XML: $($_.Exception.Message)" }
}
