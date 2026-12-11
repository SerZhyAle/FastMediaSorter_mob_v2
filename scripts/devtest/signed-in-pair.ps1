#requires -Version 7.0
<#
.SYNOPSIS
    Own the dedicated signed-in phone + Wear emulator pair and its `signed-in-pair` snapshot (S5392).

.DESCRIPTION
    Two AVDs are reserved for work that needs a Google or Microsoft sign-in. The owner signs in once;
    every later run boots the saved snapshot. Account names are never printed.

      -Verb Ensure  creates the AVDs that are missing and applies their config settings. Nothing is wiped.
      -Verb Start   claims both device leases and boots both. With the snapshot saved it boots from it
                    and never writes it back; without it, a normal boot that keeps what is signed in.
      -Verb Link    re-creates the adb tunnel the Data Layer needs after any emulator or adb restart.
      -Verb Status  reports AVDs, snapshot, boot, Google account and link.
      -Verb Save    saves the snapshot on both; refused unless the phone is signed in and linked.
      -Verb Stop    shuts both emulators down and releases the leases.

.PARAMETER BootTimeoutSec
    How long Start waits for each emulator to finish booting.

.NOTES
    Exit codes:
      0 - the verb succeeded; for Status, both are booted, signed in and linked.
      1 - Status or Save: the pair is not ready (the printed lines say what is missing).
      2 - could not verify: SDK tool or system image absent, AVD missing, boot timed out,
          or an adb command failed.
      3 - Start: another session holds one of the device leases.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidateSet('Ensure', 'Start', 'Link', 'Status', 'Save', 'Stop')][string]$Verb,
    [int]$BootTimeoutSec = 240
)

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
. (Join-Path $PSScriptRoot 'lib/find-adb.ps1')

$snapshot = 'signed-in-pair'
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
    Where-Object { $_ -and (Test-Path $_) } | Select-Object -First 1
$avdHome = $env:ANDROID_AVD_HOME ? $env:ANDROID_AVD_HOME : (Join-Path $env:USERPROFILE '.android\avd')

function Stop-Unverified([string]$Message) {
    [Console]::Error.WriteLine("signed-in-pair: $Message")
    exit 2
}

function Get-Serial($Avd) { "emulator-$($Avd.Port)" }

function Test-AvdExists($Avd) { Test-Path (Join-Path $avdHome "$($Avd.Name).avd\config.ini") }

function Test-SnapshotSaved($Avd) { Test-Path (Join-Path $avdHome "$($Avd.Name).avd\snapshots\$snapshot") }

# The port alone proves nothing: another session may run a different AVD on it.
function Test-Booted($Avd) {
    $serial = Get-Serial $Avd
    $name = @(& $adb -s $serial emu avd name 2>$null) | Select-Object -First 1
    if ("$name".Trim() -ne $Avd.Name) { return $false }
    "$(& $adb -s $serial shell getprop sys.boot_completed 2>$null)".Trim() -eq '1'
}

function Set-AvdSettings($Avd) {
    $config = Join-Path $avdHome "$($Avd.Name).avd\config.ini"
    $lines = @(Get-Content $config)
    foreach ($key in $Avd.Settings.Keys) {
        $lines = @($lines | Where-Object { $_ -notmatch "^$([regex]::Escape($key))\s*=" }) + "$key=$($Avd.Settings[$key])"
    }
    Set-Content -Path $config -Value $lines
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
        $serial = Get-Serial $phone
        $accounts = & $adb -s $serial shell dumpsys account
        $state.signedIn = [bool]($accounts -match 'Account \{name=.*type=com\.google\}')
        $wearable = & $adb -s $serial shell dumpsys activity service WearableService
        $state.linked = [bool]($wearable -match '\b[1-9]\d* connected out of \d+')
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
            if (-not (Test-Path $avdManager)) { Stop-Unverified 'avdmanager not found' }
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
        $emulator = Join-Path $sdk 'emulator\emulator.exe'
        if (-not (Test-Path $emulator)) { Stop-Unverified 'emulator.exe not found' }
        foreach ($avd in $pair) {
            if (Test-Booted $avd) { Write-Host "running $($avd.Name)"; continue }
            $arguments = @('-avd', $avd.Name, '-port', $avd.Port)
            if (Test-SnapshotSaved $avd) { $arguments += @('-snapshot', $snapshot, '-no-snapshot-save') }
            Start-Process -FilePath $emulator -ArgumentList $arguments
        }
        foreach ($avd in $pair) {
            $deadline = (Get-Date).AddSeconds($BootTimeoutSec)
            while (-not (Test-Booted $avd)) {
                if ((Get-Date) -gt $deadline) { Stop-Unverified "$($avd.Name) did not boot in $BootTimeoutSec s" }
                Start-Sleep -Seconds 3
            }
            Write-Host "booted $($avd.Name) as $(Get-Serial $avd)"
        }
        Add-Tunnel
    }
    'Link' {
        if (-not (Test-Booted $phone)) { Stop-Unverified "$($phone.Name) is not running" }
        Add-Tunnel
        Write-Host 'tunnel tcp:5601 set'
    }
    'Status' {
        $state = Get-PairState
        Write-PairState $state
        if (-not ($state.booted -and $state.signedIn -and $state.linked)) { exit 1 }
    }
    'Save' {
        $state = Get-PairState
        if (-not ($state.booted -and $state.signedIn -and $state.linked)) {
            Write-PairState $state
            [Console]::Error.WriteLine('signed-in-pair: not saved - the pair must be booted, signed in and linked.')
            exit 1
        }
        foreach ($avd in $pair) {
            $reply = & $adb -s (Get-Serial $avd) emu avd snapshot save $snapshot
            if ($LASTEXITCODE -ne 0 -or $reply -match '^KO') { Stop-Unverified "snapshot save failed on $($avd.Name): $reply" }
            Write-Host "saved $snapshot on $($avd.Name)"
        }
    }
    'Stop' {
        foreach ($avd in $pair) {
            if (Test-Booted $avd) { & $adb -s (Get-Serial $avd) emu kill | Out-Null; Write-Host "stopped $($avd.Name)" }
        }
        & pwsh -NoProfile -File (Join-Path $PSScriptRoot 'device-lease.ps1') -Verb Release -Id $leaseIds
    }
}
exit 0
