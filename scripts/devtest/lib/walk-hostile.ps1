<#
.SYNOPSIS
    The opt-in hostile fixture set and bulk folder of a device walk. Dot-sourced by walk.ps1.

.DESCRIPTION
    New-WalkHostileCorpus runs scripts/devtest/walk_hostile_fixtures.py on the host. Install-WalkHostileSet
    pushes the result to <root>/hostile and creates the hostile file names on the device, because the
    Windows host cannot hold several of them. Install-WalkBulkFolder fills <root>/bulk with copies of one
    image on the device, which is far faster than pushing them.

    The functions call Stop-Walk, Invoke-Adb and Invoke-DeviceShell of the script that dot-sources them.

.NOTES
    Exit codes (through Stop-Walk):
      2 - Python is missing or the generator failed.
      7 - a device command failed.
#>

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Find-FmsFileDoProgram -Value Get-Command }

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

function New-WalkHostileCorpus {
    param([string]$OutDir, [string]$Generator, [AllowNull()][string]$Ffmpeg)
    $python = Find-FmsFileDoProgram python -ErrorAction SilentlyContinue
    if (-not $python) { Stop-Walk 2 'python not found - begin -Hostile needs Python with Pillow' }
    if (Test-FmsFileDoPath -LiteralPath $OutDir) { Remove-FmsFileDoItem -Path $OutDir -Permanent }
    $genArgs = @($Generator, '--out', $OutDir)
    if ($Ffmpeg) { $genArgs += @('--ffmpeg', $Ffmpeg) }
    $out = & $python.Source @genArgs 2>&1
    if ($LASTEXITCODE -ne 0) { Stop-Walk 2 "hostile fixture generator failed: $($out -join ' ')" }
}

function Read-WalkHostileManifest {
    param([string]$CorpusDir)
    return Get-FmsFileDoContent -LiteralPath (Join-Path $CorpusDir 'hostile.json') -Raw -Encoding UTF8 | ConvertFrom-Json
}

function Install-WalkHostileSet {
    # Returns the lines the device printed for names it refused or merged into an earlier one.
    param([string]$CorpusDir, [string]$Root)
    $pushOut = Invoke-Adb @('push', '-Local', (Join-Path $CorpusDir 'hostile'), '-Remote', $Root)
    if ($script:AdbExit -ne 0) { Stop-Walk 7 "push of the hostile set failed: $($pushOut -join ' ')" }
    $stage = '/data/local/tmp/walk_hostile'
    $null = Invoke-DeviceShell "rm -rf $stage"
    $pushOut = Invoke-Adb @('push', '-Local', (Join-Path $CorpusDir 'device'), '-Remote', $stage)
    if ($script:AdbExit -ne 0) { Stop-Walk 7 "push of the name seeds failed: $($pushOut -join ' ')" }
    $made = @(Invoke-DeviceShell "sh $stage/names.sh '$Root/hostile/names' $stage/seed")
    if ($script:AdbExit -ne 0 -or -not ($made -match '^MADE ')) { Stop-Walk 7 "could not create the hostile names: $($made -join ' ')" }
    $null = Invoke-DeviceShell "rm -rf $stage"
    $null = Invoke-DeviceShell 'content call --uri content://media --method scan_volume --arg external_primary'
    return @($made | Where-Object { $_ -match '^(REFUSED|COLLIDES) ' })
}

function Install-WalkBulkFolder {
    param([string]$Root, [int]$Count)
    # Single quotes keep the shell's own variables away from PowerShell; __N__ and __ROOT__ are filled here.
    $loop = 'mkdir -p ''__ROOT__/bulk'' && i=1; while [ $i -le __N__ ]; do n=$((1000000+i)); cp ''__ROOT__/src/walk_a01.jpg'' ''__ROOT__/bulk/bulk_''${n#1}.jpg || break; i=$((i+1)); done; echo BULK $((i-1))'
    $out = @(Invoke-DeviceShell ($loop.Replace('__ROOT__', $Root).Replace('__N__', "$Count")))
    if (-not ($out -match "^BULK $Count\b")) { Stop-Walk 7 "bulk folder is incomplete: $($out -join ' ')" }
    $null = Invoke-DeviceShell 'content call --uri content://media --method scan_volume --arg external_primary'
}
