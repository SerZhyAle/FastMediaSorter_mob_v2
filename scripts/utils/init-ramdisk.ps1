# init-ramdisk.ps1
# Run at Windows startup (via Task Scheduler or shell:startup shortcut)
# Initializes project-local temp directories.
# No external RAM disk is required.

$fmsGuard = "$PSScriptRoot/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

$projectRoot = Resolve-Path (Join-Path $PSScriptRoot "..\..")

$dirs = @(
    (Join-Path $projectRoot "temp"),
    (Join-Path $projectRoot "temp\gradle-tmp"),
    (Join-Path $projectRoot "temp\gradle-daemon"),
    (Join-Path $projectRoot "temp\gradle-build-cache"),
    (Join-Path $projectRoot "temp\gradle-journal"),
    (Join-Path $projectRoot "temp\gradle-notifications"),
    (Join-Path $projectRoot "temp\FastMediaSorter_build")
)

foreach ($dir in $dirs) {
    if (-not (Test-FmsFileDoPath $dir)) {
        New-FmsFileDoItem -ItemType Directory -Path $dir -Force | Out-Null
        Write-Host "[init-temp] Created: $dir"
    }
}

    Write-Host "[init-temp] Project temp directories initialized."
