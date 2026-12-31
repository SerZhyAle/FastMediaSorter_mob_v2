<#
.SYNOPSIS
  S5223 - keeps the release-scope gates and the pre-release device walk off the host at the same time.

.DESCRIPTION
  A walk taken beside the gates judges the host, not the app: on 2026-12-03 it recorded seven cold-start
  ANRs and a failed verdict, and the same flow passed alone afterwards.

  Each side keeps one marker file per process, <role>.<pid>.json, in temp/S0484/host-load/
  (FMS_HOST_LOAD_DIR overrides the directory, which is how a contract suite stays off the real one).
  A marker counts only while that process is alive and started when the marker says it did, so a killed
  run or a reused process id blocks nothing and no leftover needs a hand.

  Roles: 'release-gates' (scripts/quality/assert-release-scope-gates.ps1) and 'device-walk'
  (scripts/devtest/prerelease-device-half.ps1).

  A side that must refuse writes its own marker first and looks second, so two simultaneous starts can
  both refuse but can never both run.

  Exit codes: none - a library defines functions and returns to its caller.
#>

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

function Get-HostLoadDir {
    if ($env:FMS_HOST_LOAD_DIR) { return $env:FMS_HOST_LOAD_DIR }
    $repoRoot = Split-Path -Parent (Split-Path -Parent (Split-Path -Parent $PSScriptRoot))
    return (Join-Path $repoRoot 'temp/S0484/host-load')
}

function Set-HostLoadMarker {
    param(
        [Parameter(Mandatory)][ValidateSet('release-gates', 'device-walk')][string]$Role,
        [int]$ProcessId = $PID
    )
    $dir = Get-HostLoadDir
    New-FmsFileDoItem -ItemType Directory -Path $dir -Force | Out-Null
    $path = Join-Path $dir ('{0}.{1}.json' -f $Role, $ProcessId)
    $record = [ordered]@{
        role       = $Role
        pid        = $ProcessId
        startTicks = (Get-Process -Id $ProcessId).StartTime.ToUniversalTime().Ticks
    }
    Set-FmsFileDoContent -LiteralPath $path -Value (ConvertTo-Json -InputObject $record -Compress) -Encoding utf8NoBOM
    return $path
}

function Clear-HostLoadMarker {
    param(
        [Parameter(Mandatory)][ValidateSet('release-gates', 'device-walk')][string]$Role,
        [int]$ProcessId = $PID
    )
    $path = Join-Path (Get-HostLoadDir) ('{0}.{1}.json' -f $Role, $ProcessId)
    Remove-FmsFileDoItem -Path $path -Permanent -IgnoreErrors
}

# The first marker of $Role whose writing process is still running, or $null.
function Get-LiveHostLoadMarker {
    param([Parameter(Mandatory)][ValidateSet('release-gates', 'device-walk')][string]$Role)
    $dir = Get-HostLoadDir
    if (-not (Test-FmsFileDoPath -LiteralPath $dir -PathType Container)) { return $null }
    foreach ($file in @(Get-FmsFileDoChildItem -LiteralPath $dir -Filter "$Role.*.json" -File)) {
        try {
            $marker = Get-FmsFileDoContent -LiteralPath $file.FullName -Raw | ConvertFrom-Json
            $process = @(Get-FmsFileDoProcesses -ProcessId ([int]$marker.pid) -Details)[0]
            # Within a second: an older FileDO answers whole seconds, and a reused id starts later than that.
            if ($process -and [Math]::Abs($process.CreationDate.ToUniversalTime().Ticks - [long]$marker.startTicks) -lt [TimeSpan]::TicksPerSecond) { return $marker }
        }
        catch {
            # A dead process, an unreadable start time or a half-written file: none of them proves
            # that this role is running, and proof is what a refusal needs.
            Write-Verbose "host-load marker $($file.Name) ignored: $($_.Exception.Message)"
        }
    }
    return $null
}
