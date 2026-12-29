<#
.SYNOPSIS
    K.5: install and smoke-test FastMediaSorter across several Android API levels sequentially.

.DESCRIPTION
    Launches one AVD per requested API level, installs the standard debug APK and harvests a log
    into temp/emulator_logs. Requires `emulator` and `adb` on PATH.

.EXAMPLE
    pwsh -NoProfile -File scripts/test-compatibility.ps1 -ApiLevel 33
#>

param(
    [Parameter(Mandatory = $false)]
    [ValidateSet("28", "29", "30", "33", "35", "all")]
    [string]$ApiLevel = "all"
)

$fmsGuard = "$PSScriptRoot/utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name New-FmsFileDoItem -Value New-Item }
$fmsCli = "$PSScriptRoot/utils/filedo-cli.ps1"
if ((Test-FmsFileDoPath -LiteralPath ($fmsCli) -PathType Leaf)) { . $fmsCli } else { Set-Alias -Name Wait-FmsFileDoDuration -Value Start-Sleep }

$ErrorActionPreference = "Stop"

# Color output functions
function Write-Success { Write-Host $args[0] -ForegroundColor Green }
function Write-Info { Write-Host $args[0] -ForegroundColor Cyan }
function Write-Warn { Write-Host $args[0] -ForegroundColor Yellow }
function Write-Fail { Write-Host $args[0] -ForegroundColor Red }

# Configuration
. "$PSScriptRoot\utils\project-paths.ps1"
. "$PSScriptRoot/devtest/lib/device-lease-client.ps1"
$ProjectRoot = Get-ProjectRoot
$ApkPath = "$ProjectRoot\DOWNLOADS\FastMediaSorter_standard_debug.apk"
$LogOutputDir = "$ProjectRoot\temp\emulator_logs"

# Emulator configurations
$Emulators = @{
    "28" = "Pixel_4_API_28"
    "29" = "Pixel_4_API_29"
    "30" = "Pixel_4_API_30"
    "33" = "Pixel_4_API_33"
    "35" = "Pixel_4_API_35"
}

# Ensure log directory exists
New-FmsFileDoItem -ItemType Directory -Path $LogOutputDir -Force | Out-Null

function Test-AdbAvailable {
    try {
        $null = adb version
        return $true
    }
    catch {
        Write-Fail "ADB not found in PATH. Add Android SDK platform-tools to your PATH."
        return $false
    }
}

function Test-ApkExists {
    if (-not (Test-FmsFileDoPath $ApkPath)) {
        Write-Fail "APK not found at: $ApkPath"
        Write-Info "Build the app first: .\scripts\builders\build-debug.PS1"
        return $false
    }
    return $true
}

function Get-ConnectedDevices {
    $devices = adb devices | Select-String -Pattern "device$" | ForEach-Object { ($_ -split "\s+")[0] }
    return $devices
}

function Find-RunningAvd {
    param([string]$EmulatorName)
    foreach ($serial in (Get-ConnectedDevices)) {
        if ($serial -match '^emulator-\d+$' -and
            (Get-FmsAvdName -Adb 'adb' -Serial $serial) -eq $EmulatorName) {
            return $serial
        }
    }
}

function Start-EmulatorIfNeeded {
    param([string]$EmulatorName)

    $serial = Find-RunningAvd -EmulatorName $EmulatorName
    if ($serial) { return $serial }

    Write-Info "Starting emulator: $EmulatorName"
    Start-Process -FilePath 'emulator' -ArgumentList "@$EmulatorName" -WindowStyle Hidden
    $deadline = (Get-Date).AddSeconds(120)
    while ((Get-Date) -lt $deadline) {
        Wait-FmsFileDoDuration -Seconds 5
        $serial = Find-RunningAvd -EmulatorName $EmulatorName
        if (-not $serial) { continue }
        $bootCompleted = adb -s $serial shell getprop sys.boot_completed 2>$null
        if ($bootCompleted -eq '1') { return $serial }
    }
    Write-Fail "Emulator $EmulatorName boot timeout."
}

function Install-Apk {
    param([string]$DeviceSerial)
    
    Write-Info "Installing APK..."
    
    if ($DeviceSerial) {
        $output = adb -s $DeviceSerial install -r $ApkPath 2>&1
    }
    else {
        $output = adb install -r $ApkPath 2>&1
    }
    
    if ($LASTEXITCODE -eq 0 -or $output -match "Success") {
        Write-Success "APK installed successfully!"
        return $true
    }
    else {
        Write-Fail "APK installation failed: $output"
        return $false
    }
}

function Start-AppAndCaptureLogs {
    param(
        [string]$ApiLevel,
        [string]$DeviceSerial,
        [int]$Duration = 30
    )
    
    Write-Info "Launching app..."
    
    # Clear logcat buffer
    if ($DeviceSerial) {
        adb -s $DeviceSerial logcat -c
        adb -s $DeviceSerial shell am start -n com.sza.fastmediasorter/.ui.splash.SplashActivity
    }
    else {
        adb logcat -c
        adb shell am start -n com.sza.fastmediasorter/.ui.splash.SplashActivity
    }
    
    Wait-FmsFileDoDuration -Seconds 2
    
    Write-Info "Capturing logs for $Duration seconds..."
    Write-Warn "MANUAL TESTING REQUIRED:"
    Write-Warn "  - Navigate through Browse/Player activities"
    Write-Warn "  - Test permission prompts"
    Write-Warn "  - Verify memory tier detection in logs"
    Write-Warn "  - Check UI layout (grid columns, scrolling)"
    
    $logFile = "$LogOutputDir\api${ApiLevel}_test_$(Get-Date -Format 'yyyyMMdd_HHmmss').log"
    
    # Capture logs with filtering
    $filters = "MemoryTier|PermissionHelper|BrowseRecyclerView|AddResourceActivity|ImageLoadingManager"
    
    if ($DeviceSerial) {
        adb -s $DeviceSerial logcat -d | Select-String -Pattern $filters | Out-File -FilePath $logFile -Encoding UTF8
    }
    else {
        adb logcat -d | Select-String -Pattern $filters | Out-File -FilePath $logFile -Encoding UTF8
    }
    
    Write-Success "Logs saved to: $logFile"
}

function Get-DeviceInfo {
    param([string]$DeviceSerial)
    
    Write-Info "`nDevice Information:"
    
    if ($DeviceSerial) {
        $apiLevel = adb -s $DeviceSerial shell getprop ro.build.version.sdk
        $ram = adb -s $DeviceSerial shell cat /proc/meminfo | Select-String -Pattern "MemTotal"
        $density = adb -s $DeviceSerial shell getprop ro.sf.lcd_density
    }
    else {
        $apiLevel = adb shell getprop ro.build.version.sdk
        $ram = adb shell cat /proc/meminfo | Select-String -Pattern "MemTotal"
        $density = adb shell getprop ro.sf.lcd_density
    }
    
    Write-Info "  API Level: $apiLevel"
    Write-Info "  RAM: $ram"
    Write-Info "  Density: $density DPI"
}

function Test-SingleApi {
    param([string]$Api)
    
    Write-Info "`n=========================================="
    Write-Info "Testing API Level $Api"
    Write-Info "==========================================`n"
    
    $emulatorName = $Emulators[$Api]
    
    if (-not $emulatorName) {
        Write-Fail "No emulator configured for API $Api"
        return $false
    }
    
    $lease = Request-FmsDeviceLease -Keys "avd:$emulatorName" -Reason 'Android compatibility test'
    if (-not $lease.Acquired) {
        Write-Fail "Emulator $emulatorName is leased by another session."
        return $false
    }
    try {
        $deviceSerial = Start-EmulatorIfNeeded -EmulatorName $emulatorName
        if (-not $deviceSerial) { return $false }
        Get-DeviceInfo -DeviceSerial $deviceSerial
        if (-not (Install-Apk -DeviceSerial $deviceSerial)) { return $false }
        Start-AppAndCaptureLogs -ApiLevel $Api -DeviceSerial $deviceSerial -Duration 30
        Write-Success "API $Api test setup complete."
        Write-Info 'Review checklist: temp\K5_COMPATIBILITY_TEST_CHECKLIST.md'
        return $true
    }
    finally { Release-FmsDeviceLease -Keys $lease.NewKeys }
}

# Main execution
Write-Info "FastMediaSorter K.5 Compatibility Testing"
Write-Info "=========================================`n"

# Prechecks
if (-not (Test-AdbAvailable)) { exit 1 }
if (-not (Test-ApkExists)) { exit 1 }

# Run tests
if ($ApiLevel -eq "all") {
    Write-Info "Testing all API levels: 28, 29, 30, 33, 35`n"
    Write-Warn "This will launch emulators sequentially."
    Write-Warn "Press Ctrl+C to cancel.`n"
    Wait-FmsFileDoDuration -Seconds 3
    
    foreach ($api in @("28", "29", "30", "33", "35")) {
        Test-SingleApi -Api $api
        
        Write-Info "`nPress ENTER to continue to next API level (or Ctrl+C to stop)..."
        Read-Host
    }
}
else {
    Test-SingleApi -Api $ApiLevel
}

Write-Success "`n=========================================="
Write-Success "All tests complete!"
Write-Success "==========================================`n"
Write-Info "Check logs in: $LogOutputDir"
Write-Info "Review checklist: temp\K5_COMPATIBILITY_TEST_CHECKLIST.md"
