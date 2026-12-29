#requires -Version 7.0
<#
.SYNOPSIS
    Own the dedicated signed-in phone + Wear emulator pair and its `signed-in-pair` snapshot (S5392).

.DESCRIPTION
    Two AVDs are reserved for work that needs a Google or Microsoft sign-in. The owner signs in once;
    every later run boots the saved snapshot. Account names are never printed.

      -Verb Ensure  creates the AVDs that are missing and applies their config settings. Nothing is wiped.
      -Verb Start   claims both device leases and boots both. With the snapshot saved it boots from it
                    and never writes it back; without it, a cold boot from the disk, which keeps what is
                    signed in.
      -Verb Link    re-creates the adb tunnel the Data Layer needs after any emulator or adb restart.
      -Verb Status  reports AVDs, snapshot, boot, Google account and link.
      -Verb Save    saves the snapshot on both, then restarts the pair from it and checks the sign-in and
                    the link; a snapshot that does not come back is saved again, up to three times, and
                    removed if none does. Refused unless the phone is signed in and linked.
      -Verb Stop    shuts both emulators down and releases the leases. A guest that ignores the console
                    kill for 60 s, as one with a dead system server does, has its processes stopped.

.PARAMETER BootTimeoutSec
    How long Start waits for each emulator to finish booting.

.NOTES
    Exit codes:
      0 - the verb succeeded; for Status, both are booted, signed in and linked.
      1 - Status or Save: the pair is not ready (the printed lines say what is missing).
      2 - could not verify: SDK tool or system image absent, AVD missing, boot timed out,
          an adb command failed, no saved snapshot could be restored, or an emulator outlived
          a forced stop.
      3 - Start: another session holds one of the device leases.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidateSet('Ensure', 'Start', 'Link', 'Status', 'Save', 'Stop')][string]$Verb,
    [int]$BootTimeoutSec = 240
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content }

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')
. (Join-Path $PSScriptRoot 'lib/find-adb.ps1')

$snapshot = 'signed-in-pair'
$saveAttempts = 3
# A good snapshot boots in under 10 s, a bad one never does.
$restoreTimeoutSec = 90
$pair = @(
    [pscustomobject]@{
        Name = 'SignedIn_Phone'; Port = 5570; Device = 'pixel_9'
        Image = 'system-images;android-35;google_apis_playstore;x86_64'
        # avdmanager leaves Play Store and the GPU off; without a hardware keyboard the owner
        # cannot type a password from the workstation.
        Settings = [ordered]@{ 'hw.keyboard' = 'yes'; 'hw.gpu.enabled' = 'yes'; 'PlayStore.enabled' = 'true' }
    }
    [pscustomobject]@{
        Name = 'SignedIn_Wear'; Port = 5572; Device = 'wearos_large_round'
        Image = 'system-images;android-37.0;android-wear-signed;x86_64'
        Settings = [ordered]@{ 'hw.keyboard' = 'yes' }
    }
)
$phone, $watch = $pair
$leaseIds = ($pair.Name | ForEach-Object { "avd:$_" }) -join ','
$sdk = @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, "$env:LOCALAPPDATA\Android\Sdk") |
    Where-Object { $_ -and (Test-FmsFileDoPath $_) } | Select-Object -First 1
$avdHome = $env:ANDROID_AVD_HOME ? $env:ANDROID_AVD_HOME : (Join-Path $env:USERPROFILE '.android\avd')

function Stop-Unverified([string]$Message) {
    [Console]::Error.WriteLine("signed-in-pair: $Message")
    exit 2
}

function Get-Serial($Avd) { "emulator-$($Avd.Port)" }

# adb has no timeout of its own, and a guest that hangs after a restore never answers.
function Invoke-GuestShell($Avd, [string[]]$Command, [int]$TimeoutSec = 10) {
    $start = [Diagnostics.ProcessStartInfo]::new($adb)
    foreach ($argument in @('-s', (Get-Serial $Avd), 'shell') + $Command) { $start.ArgumentList.Add($argument) }
    $start.RedirectStandardOutput = $true
    $start.RedirectStandardError = $true
    $process = [Diagnostics.Process]::Start($start)
    $output = $process.StandardOutput.ReadToEndAsync()
    $null = $process.StandardError.ReadToEndAsync()
    if (-not $process.WaitForExit($TimeoutSec * 1000)) { $process.Kill(); return '' }
    $output.Result
}

function Test-AvdExists($Avd) { Test-FmsFileDoPath (Join-Path $avdHome "$($Avd.Name).avd\config.ini") }

function Test-SnapshotSaved($Avd) { Test-FmsFileDoPath (Join-Path $avdHome "$($Avd.Name).avd\snapshots\$snapshot\snapshot.pb") }

# The port alone proves nothing: another session may run a different AVD on it.
# The emulator console answers for a hung guest too, which adb shell does not.
function Test-Running($Avd) {
    $name = @(& $adb -s (Get-Serial $Avd) emu avd name 2>$null) | Select-Object -First 1
    "$name".Trim() -eq $Avd.Name
}

function Test-Booted($Avd) {
    if (-not (Test-Running $Avd)) { return $false }
    # sys.boot_completed stays 1 after the system server dies, so a guest that can no longer run an app
    # passed as booted; only a registered activity service proves it is usable.
    $state = Invoke-GuestShell $Avd 'getprop sys.boot_completed; service check activity'
    ($state -match '(?m)^1\s*$') -and ($state -match 'activity: found')
}

# One AVD's processes whose image name matches $NameLike: the qemu guest or the emulator.exe above it.
function Get-AvdProcess($Avd, [string]$NameLike) {
    Get-FmsFileDoProcesses -Details | Where-Object { $_.Name -like $NameLike -and $_.CommandLine -match "-avd $($Avd.Name)\b" }
}

function Stop-Pair {
    foreach ($avd in $pair) {
        if (-not (Test-Running $avd)) { continue }
        # Without an exit snapshot the disk is the only copy of a fresh sign-in.
        if (Test-Booted $avd) { $null = Invoke-GuestShell $avd 'sync' }
        & $adb -s (Get-Serial $avd) emu kill | Out-Null
        $deadline = (Get-Date).AddSeconds(60)
        $forced = $false
        # The process outlives its console; a start before it exits hits the AVD lock.
        while ($true) {
            $guest = @(Get-AvdProcess $avd 'qemu-system*')
            if ($guest.Count -eq 0) { break }
            if ((Get-Date) -gt $deadline) {
                if ($forced) { Stop-Unverified "$($avd.Name) did not exit in 60 s, nor after a forced stop" }
                # A guest whose system server died acknowledges the console kill and never exits
                # (FMSAND-5675, both AVDs). The pair's lease holder owns these processes.
                $launcher = @(Get-AvdProcess $avd 'emulator*')
                foreach ($process in $launcher + $guest) {
                    # Already gone between the listing and the stop is the outcome wanted.
                    Stop-FmsFileDoProcess -ProcessId $process.ProcessId -Name $process.Name -Quiet
                }
                Write-Host "forced stop of $($avd.Name) after 60 s"
                $forced = $true
                $deadline = (Get-Date).AddSeconds(15)
            }
            Wait-FmsFileDoDuration -Seconds 1
        }
        Write-Host "stopped $($avd.Name)"
    }
}

# Returns the name of the AVD that did not boot in time, or nothing when both did.
function Start-Pair([switch]$FromSnapshot, [int]$TimeoutSec) {
    $emulator = Join-Path $sdk 'emulator\emulator.exe'
    if (-not (Test-FmsFileDoPath $emulator)) { Stop-Unverified 'emulator.exe not found' }
    foreach ($avd in $pair) {
        if (Test-Booted $avd) { Write-Host "running $($avd.Name)"; continue }
        $arguments = @('-avd', $avd.Name, '-port', $avd.Port)
        $arguments += $FromSnapshot ? @('-snapshot', $snapshot, '-no-snapshot-save') : @('-no-snapshot')
        Start-Process -FilePath $emulator -ArgumentList $arguments
    }
    foreach ($avd in $pair) {
        $deadline = (Get-Date).AddSeconds($TimeoutSec)
        while (-not (Test-Booted $avd)) {
            if ((Get-Date) -gt $deadline) { return $avd.Name }
            Wait-FmsFileDoDuration -Seconds 3
        }
        Write-Host "booted $($avd.Name) as $(Get-Serial $avd)"
    }
    Add-Tunnel
}

function Test-PairReady($State) { $State.booted -and $State.signedIn -and $State.linked }

# The Data Layer reconnects on its own some time after the tunnel is back.
function Wait-PairReady([int]$TimeoutSec = 120) {
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while (-not (Test-PairReady (Get-PairState))) {
        if ((Get-Date) -gt $deadline) { return $false }
        Wait-FmsFileDoDuration -Seconds 5
    }
    $true
}

function Set-AvdSettings($Avd) {
    $config = Join-Path $avdHome "$($Avd.Name).avd\config.ini"
    $lines = @(Get-FmsFileDoContent $config)
    foreach ($key in $Avd.Settings.Keys) {
        $lines = @($lines | Where-Object { $_ -notmatch "^$([regex]::Escape($key))\s*=" }) + "$key=$($Avd.Settings[$key])"
    }
    Set-FmsFileDoContent -Path $config -Value $lines
}

function Get-PairState {
    $state = [ordered]@{
        avds     = -not ($pair | Where-Object { -not (Test-AvdExists $_) })
        snapshot = -not ($pair | Where-Object { -not (Test-SnapshotSaved $_) })
        booted   = -not ($pair | Where-Object { -not (Test-Booted $_) })
        signedIn = $false
        linked   = $false
    }
    if ($state.booted) {
        $accounts = Invoke-GuestShell $phone 'dumpsys', 'account'
        $state.signedIn = $accounts -match 'Account \{name=.*type=com\.google\}'
        $wearable = Invoke-GuestShell $phone 'dumpsys', 'activity', 'service', 'WearableService'
        $state.linked = $wearable -match '\b[1-9]\d* connected out of \d+'
    }
    [pscustomobject]$state
}

function Write-PairState($State) {
    foreach ($property in $State.PSObject.Properties) {
        Write-Host ('{0,-9} {1}' -f $property.Name, ($property.Value ? 'yes' : 'no'))
    }
}

function Add-Tunnel {
    & $adb -s (Get-Serial $phone) forward tcp:5601 tcp:5601 | Out-Null
    if ($LASTEXITCODE -ne 0) { Stop-Unverified 'adb forward failed' }
}

$adb = Find-Adb
if (-not $adb) { Stop-Unverified 'adb not found' }

switch ($Verb) {
    'Ensure' {
        $avdManager = Join-Path $sdk 'cmdline-tools\latest\bin\avdmanager.bat'
        foreach ($avd in $pair) {
            if (Test-AvdExists $avd) {
                # A running emulator owns its config; only a stopped one gets a missing setting.
                if (-not (Test-Booted $avd)) { Set-AvdSettings $avd }
                Write-Host "present $($avd.Name)"
                continue
            }
            if (-not (Test-FmsFileDoPath $avdManager)) { Stop-Unverified 'avdmanager not found' }
            # `echo no` answers the custom-hardware-profile prompt, which would otherwise hang.
            $output = & cmd /c "echo no | `"$avdManager`" create avd -n $($avd.Name) -k `"$($avd.Image)`" -d $($avd.Device)" 2>&1
            if (-not (Test-AvdExists $avd)) { Stop-Unverified "could not create $($avd.Name): $($output -join ' ')" }
            Set-AvdSettings $avd
            Write-Host "created $($avd.Name)"
        }
    }
    'Start' {
        foreach ($avd in $pair) {
            if (-not (Test-AvdExists $avd)) { Stop-Unverified "$($avd.Name) does not exist - run -Verb Ensure" }
        }
        & pwsh -NoProfile -File (Join-Path $PSScriptRoot 'device-lease.ps1') -Verb Claim -Id $leaseIds -Reason 'signed-in-pair'
        if ($LASTEXITCODE -eq 3) { Write-Host 'signed-in-pair: another session holds one of the device leases'; exit 3 }
        if ($LASTEXITCODE -ne 0) { Stop-Unverified 'device lease claim failed' }
        $saved = -not ($pair | Where-Object { -not (Test-SnapshotSaved $_) })
        $stuck = Start-Pair -FromSnapshot:$saved -TimeoutSec $BootTimeoutSec
        if ($stuck) { Stop-Unverified "$stuck did not boot in $BootTimeoutSec s" }
    }
    'Link' {
        if (-not (Test-Booted $phone)) { Stop-Unverified "$($phone.Name) is not running" }
        Add-Tunnel
        Write-Host 'tunnel tcp:5601 set'
    }
    'Status' {
        $state = Get-PairState
        Write-PairState $state
        if (-not (Test-PairReady $state)) { exit 1 }
    }
    'Save' {
        $state = Get-PairState
        if (-not (Test-PairReady $state)) {
            Write-PairState $state
            [Console]::Error.WriteLine('signed-in-pair: not saved - the pair must be booted, signed in and linked.')
            exit 1
        }
        # The emulator answers OK even for a snapshot whose guest hangs on every restore, so only a
        # restore proves it. Trial saves that hung: 3 of 5 with the watch tunnel open, 1 of 25 without.
        foreach ($attempt in 1..$saveAttempts) {
            & $adb -s (Get-Serial $phone) forward --remove tcp:5601 2>$null
            Wait-FmsFileDoDuration -Seconds 5
            foreach ($avd in $pair) {
                $reply = & $adb -s (Get-Serial $avd) emu avd snapshot save $snapshot
                if ($LASTEXITCODE -ne 0 -or $reply -match '^KO') { Stop-Unverified "snapshot save failed on $($avd.Name): $reply" }
            }
            Stop-Pair
            $stuck = Start-Pair -FromSnapshot -TimeoutSec $restoreTimeoutSec
            if (-not $stuck -and (Wait-PairReady)) {
                Write-Host "saved $snapshot and restored it signed in and linked (attempt $attempt)"
                exit 0
            }
            Write-Host "attempt ${attempt}: the saved pair did not come back ($($stuck ? "$stuck hung" : 'not signed in or not linked'))"
            Stop-Pair
            $stuck = Start-Pair -TimeoutSec $BootTimeoutSec
            if ($stuck) { Stop-Unverified "$stuck did not boot in $BootTimeoutSec s" }
            if (-not (Wait-PairReady)) { break }
        }
        foreach ($avd in $pair) { & $adb -s (Get-Serial $avd) emu avd snapshot del $snapshot | Out-Null }
        Stop-Unverified "no saved snapshot could be restored - $snapshot removed, the sign-in stays on the disk"
    }
    'Stop' {
        Stop-Pair
        & pwsh -NoProfile -File (Join-Path $PSScriptRoot 'device-lease.ps1') -Verb Release -Id $leaseIds
    }
}
exit 0
