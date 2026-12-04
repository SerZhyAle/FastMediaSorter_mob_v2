<#
.SYNOPSIS
  Android CLI tree source for adb.ps1's tree verbs (S4901), dot-sourced by adb.ps1.

.DESCRIPTION
  Read-UiTreeViaAndroidCli answers a uiautomator idle refusal with `android layout --no-idle --full`.
  Calls Invoke-Adb and ConvertFrom-AndroidCliLayout from the caller's scope (adb.ps1, lib/ui-tree.ps1).

  Sourced, never executed directly, so it declares no exit codes of its own.
#>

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
    if ($override) { return $(if (Test-Path -LiteralPath $override -PathType Leaf) { $override } else { $null }) }
    $cmd = Get-Command 'android' -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    return $(if ($cmd) { $cmd.Source } else { $null })
}

function Read-UiTreeViaAndroidCli {
    param([string]$Id)
    $cli = Get-AndroidCliPath
    if (-not $cli) { return $null }
    $out = [System.IO.Path]::Combine([System.IO.Path]::GetTempPath(), "fms_layout_$([guid]::NewGuid().ToString('N')).json")
    try {
        & $cli --no-metrics layout "--device=$Id" --no-idle --full "--output=$out" 2>&1 | Out-Null
        if (-not (Test-Path -LiteralPath $out -PathType Leaf)) { return $null }
        $xml = ConvertFrom-AndroidCliLayout -Json (Get-Content -LiteralPath $out -Raw -Encoding UTF8)
        return @{ ok = $true; xml = $xml; idleRefusal = $false; raw = 'android layout --no-idle'; source = 'android-cli' }
    } catch {
        Write-Host "NOTE android layout fallback failed on ${Id}: $($_.Exception.Message)" -ForegroundColor Yellow
        return $null
    } finally {
        Remove-Item -LiteralPath $out -Force -ErrorAction SilentlyContinue
        Invoke-Adb $Id @('shell', 'am', 'force-stop', $script:AndroidCliHelperPackage) -AllowFail | Out-Null
    }
}
