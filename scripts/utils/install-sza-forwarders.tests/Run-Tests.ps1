#requires -Version 7.0
<#
.SYNOPSIS
    Contract suite for the forwarder template in scripts/utils/install-sza-forwarders.ps1 (S2441).

.DESCRIPTION
    Half of the generated forwarders are DOT-SOURCED as libraries, so everything the template
    assigns at its top level lands in the caller's scope. Two failures follow, and this suite holds
    both shut:

      1. Substitution. PowerShell names are case-insensitive, so the template's own `$target` was
         the caller's `-Target` parameter. post-change.ps1 dot-sources the agent-lock-domains
         forwarder before it journals, and every dev/CHANGELOG.md row written on 2026-09-03 carried
         a harness path where the ticket id belonged.
      2. Type constraint. A caller declaring `[string]$Candidates` constrains the template's own
         accumulator, so `$candidates = @()` collapses to '' and each `+=` concatenates rather than
         appends - one unusable path, and a forwarder that cannot locate the harness at all.

    Each case generates a forwarder from the LIVE template into a temp sandbox, points it at a stub
    harness, dot-sources it from a probe declaring the colliding parameters, and reads back what
    survived. Both cases fail against the pre-fix template, which is the point of writing them.

Exit codes: 0 = every case passed; 1 = a case failed; 2 = the generator or its template could not
            be read, so nothing was verified.
#>
[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\filedo-cli.ps1')

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..')).Path
$generator = Join-Path $repoRoot 'scripts\utils\install-sza-forwarders.ps1'
if (-not (Test-FmsFileDoPath -LiteralPath $generator)) {
    Write-Host "install-sza-forwarders.tests: generator not found at $generator" -ForegroundColor Red
    exit 2
}

# The template is read out of the generator rather than restated here: a local copy would keep
# passing while the shipped template stayed broken, which is the failure this suite exists to catch.
$generatorText = Get-FmsFileDoContent -LiteralPath $generator -Raw
$templateMatch = [regex]::Match($generatorText, "(?s)\`$template\s*=\s*@'\r?\n(.*?)\r?\n'@")
if (-not $templateMatch.Success) {
    Write-Host "install-sza-forwarders.tests: no `$template here-string found in $generator" -ForegroundColor Red
    exit 2
}
$template = $templateMatch.Groups[1].Value

$failures = New-Object System.Collections.Generic.List[string]

function Assert-Equal {
    param([string]$What, [string]$Expected, [string]$Actual)
    if ($Expected -eq $Actual) {
        Write-Host "  PASS  $What" -ForegroundColor Green
    } else {
        Write-Host "  FAIL  $What - expected: $Expected | actual: $Actual" -ForegroundColor Red
        $failures.Add($What)
    }
}

function Invoke-Probe {
    <#
        Generates a forwarder from the live template beside a stub harness, runs $ProbeBody as a
        child script with the given arguments, and returns the object the probe emitted as JSON -
        or $null when the probe never got that far, having printed why.
    #>
    param(
        [Parameter(Mandatory = $true)][string]$ProbeBody,
        [Parameter(Mandatory = $true)][string[]]$ProbeArgs,
        # S2452: exercise candidate 3 instead of candidate 1 - no SZA_HARNESS_ROOT, no reachable
        # plugin cache, and the harness locatable only through Get-CanonRoot in a stub resolver
        # planted where the template looks for the real one.
        [switch]$ViaCanonFallback
    )

    $sandbox = Join-Path $repoRoot ('temp\scratch\sza-fwd-' + [guid]::NewGuid().ToString('N').Substring(0, 8))
    $harnessRoot = Join-Path $sandbox 'harness'
    New-FmsFileDoItem -ItemType Directory -Force -Path $harnessRoot | Out-Null
    try {
        Set-FmsFileDoContent -LiteralPath (Join-Path $harnessRoot 'probe-lib.ps1') -Encoding UTF8 -Value @'
function Get-SzaFwdTestMarker { 'harness-reached' }
'@
        if ($ViaCanonFallback) {
            # The template reads {UP}\scripts\utils\project-paths.ps1, and {UP} is '.' here. The
            # canon root is the PARENT of tools\harness, so the stub points one level above the
            # stub harness and the forwarder has to append tools\harness itself.
            $canonRoot = Join-Path $sandbox 'canon'
            New-FmsFileDoItem -ItemType Directory -Force -Path (Join-Path $canonRoot 'tools\harness') | Out-Null
            Copy-FmsFileDoItem -Source (Join-Path $harnessRoot 'probe-lib.ps1') -Destination (Join-Path $canonRoot 'tools\harness\probe-lib.ps1') -Replace -Permanent
            New-FmsFileDoItem -ItemType Directory -Force -Path (Join-Path $sandbox 'scripts\utils') | Out-Null
            Set-FmsFileDoContent -LiteralPath (Join-Path $sandbox 'scripts\utils\project-paths.ps1') -Encoding UTF8 -Value @"
function Get-CanonRoot { '$canonRoot' }
"@
        }
        $forwarder = $template.
            Replace('{HARNESS}', 'probe-lib.ps1').
            Replace('{LEAF}', 'probe-fwd.ps1').
            Replace('{UP}', '.')
        (Write-FmsFileDoText ((Join-Path $sandbox 'probe-fwd.ps1')) ($forwarder) ([System.Text.UTF8Encoding]::new($false)))
        Set-FmsFileDoContent -LiteralPath (Join-Path $sandbox 'probe.ps1') -Encoding UTF8 -Value $ProbeBody

        $previousHarnessRoot = $env:SZA_HARNESS_ROOT
        $previousProjectRoot = $env:SZA_PROJECT_ROOT
        $previousCanonRoot = $env:SZA_CANON_ROOT
        $previousUserProfile = $env:USERPROFILE
        if ($ViaCanonFallback) {
            # Both earlier candidates have to MISS for candidate 3 to be what the test measures.
            # USERPROFILE moves to the empty sandbox, so the plugin cache path does not exist.
            $env:SZA_HARNESS_ROOT = $null
            $env:SZA_CANON_ROOT = $null
            $env:USERPROFILE = $sandbox
        } else {
            $env:SZA_HARNESS_ROOT = $harnessRoot
        }
        try {
            $raw = & (Get-Process -Id $PID).Path -NoProfile -File (Join-Path $sandbox 'probe.ps1') @ProbeArgs 2>&1
        } finally {
            # The forwarder writes SZA_PROJECT_ROOT into the environment it inherits, and this
            # process runs inside the repository it would then point at the sandbox.
            $env:SZA_HARNESS_ROOT = $previousHarnessRoot
            $env:SZA_PROJECT_ROOT = $previousProjectRoot
            $env:SZA_CANON_ROOT = $previousCanonRoot
            $env:USERPROFILE = $previousUserProfile
        }

        $json = @($raw | ForEach-Object { "$_" } | Where-Object { $_.TrimStart().StartsWith('{') }) | Select-Object -Last 1
        if (-not $json) {
            Write-Host '  the probe emitted no result. Its output was:' -ForegroundColor Yellow
            $raw | ForEach-Object { Write-Host "      $_" -ForegroundColor Gray }
            return $null
        }
        return ($json | ConvertFrom-Json)
    } finally {
        Remove-FmsFileDoItem -Path $sandbox -Permanent -IgnoreErrors
    }
}

# --- Case 1: a dot-sourced forwarder must not overwrite the caller's own variables ---------------
# `-Target` is typed exactly as post-change.ps1 declares it, which is where this was measured.
Write-Host 'case 1: a dot-sourced forwarder leaves the caller''s state alone'
$case1 = Invoke-Probe -ProbeBody @'
param([string]$Target, $Candidates, $Code, $Cache, $Checkout)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'probe-fwd.ps1')
[pscustomobject]@{
    Target     = $Target
    Candidates = $Candidates
    Code       = $Code
    Cache      = $Cache
    Checkout   = $Checkout
    # Cast: $ErrorActionPreference is an ActionPreference enum, and ConvertTo-Json renders an enum
    # as its ordinal - 'Stop' would arrive here as 1 and never match the expected name.
    Eap        = [string]$ErrorActionPreference
    Marker     = (Get-SzaFwdTestMarker)
} | ConvertTo-Json -Compress
'@ -ProbeArgs @(
    '-Target', 'S2441', '-Candidates', 'caller-candidates', '-Code', 'caller-code',
    '-Cache', 'caller-cache', '-Checkout', 'caller-checkout')

if (-not $case1) {
    $failures.Add('case 1 produced no result')
} else {
    Assert-Equal 'the harness was actually reached'            'harness-reached'   $case1.Marker
    Assert-Equal '-Target survives the dot-source'             'S2441'             $case1.Target
    Assert-Equal '-Candidates survives the dot-source'         'caller-candidates' $case1.Candidates
    Assert-Equal '-Code survives the dot-source'               'caller-code'       $case1.Code
    Assert-Equal '-Cache survives the dot-source'              'caller-cache'      $case1.Cache
    Assert-Equal '-Checkout survives the dot-source'           'caller-checkout'   $case1.Checkout
    Assert-Equal "the caller's ErrorActionPreference survives" 'Stop'              $case1.Eap
}

# --- Case 2: a TYPED caller parameter must not break the forwarder's own resolution --------------
# The harder mode: a [string] constraint on a name the template accumulates into turns every += into
# a concatenation, so the forwarder finds nothing and exits 2 before the caller's script begins.
Write-Host 'case 2: a typed caller parameter does not break harness resolution'
$case2 = Invoke-Probe -ProbeBody @'
param([string]$Candidates, [string]$Target)
. (Join-Path $PSScriptRoot 'probe-fwd.ps1')
[pscustomobject]@{
    Candidates = $Candidates
    Marker     = (Get-SzaFwdTestMarker)
} | ConvertTo-Json -Compress
'@ -ProbeArgs @('-Candidates', 'caller-candidates', '-Target', 'S2441')

if (-not $case2) {
    $failures.Add('case 2 produced no result - the forwarder could not resolve the harness')
} else {
    Assert-Equal 'the harness was reached despite a typed caller parameter' 'harness-reached'   $case2.Marker
    Assert-Equal '-Candidates survives a typed declaration'                 'caller-candidates' $case2.Candidates
}

# --- Case 3: the canon-checkout fallback still resolves once the literal is gone ----------------
# S2452 removed 'P:\WEB\sza-unified-rules' from the template and made candidate 3 ask
# project-paths.ps1 for it. Nothing else exercises that branch: cases 1 and 2 both resolve at
# candidate 1 and never reach it, so without this case the fix could silently have left every
# forwarder with two working candidates and a dead third.
Write-Host 'case 3: candidate 3 resolves through Get-CanonRoot with no literal in the template'
$case3 = Invoke-Probe -ViaCanonFallback -ProbeBody @'
param([string]$Target)
. (Join-Path $PSScriptRoot 'probe-fwd.ps1')
[pscustomobject]@{
    Target = $Target
    Marker = (Get-SzaFwdTestMarker)
} | ConvertTo-Json -Compress
'@ -ProbeArgs @('-Target', 'S2452')

if (-not $case3) {
    $failures.Add('case 3 produced no result - the canon-checkout fallback resolved nothing')
} else {
    Assert-Equal 'the harness was reached through the canon fallback' 'harness-reached' $case3.Marker
    Assert-Equal 'the caller survives the fallback dot-source'        'S2452'           $case3.Target
}

# --- Case 4: an incomplete call must FAIL, not hang, when stdin is a pipe nobody closes ----------
# S2610. PowerShell answers a missing mandatory parameter by prompting, and the prompt reads stdin.
# A foreign agent runtime hands its child a stdin pipe and never closes it, so the prompt blocks
# forever: measured 2026-09-05 as 15 pairs of pwsh processes alive 14-17 hours on 0.3-0.7 s of CPU,
# none of which had run a line, while the runtime recorded every call as dispatched. This is the
# only case that exercises the template's CLI branch - the three above all dot-source it, where the
# guard deliberately does not apply.
Write-Host 'case 4: an incomplete call fails fast instead of hanging on an open stdin pipe'
$sandbox4 = Join-Path $repoRoot ('temp\scratch\sza-fwd-' + [guid]::NewGuid().ToString('N').Substring(0, 8))
$harness4 = Join-Path $sandbox4 'harness'
New-FmsFileDoItem -ItemType Directory -Force -Path $harness4 | Out-Null
try {
    Set-FmsFileDoContent -LiteralPath (Join-Path $harness4 'probe-cli.ps1') -Encoding UTF8 -Value @'
param([Parameter(Mandatory = $true)][string]$Required)
"reached with $Required"
'@
    $forwarder4 = $template.
        Replace('{HARNESS}', 'probe-cli.ps1').
        Replace('{LEAF}', 'probe-cli-fwd.ps1').
        Replace('{UP}', '.')
    $forwarder4Path = Join-Path $sandbox4 'probe-cli-fwd.ps1'
    (Write-FmsFileDoText ($forwarder4Path) ($forwarder4) ([System.Text.UTF8Encoding]::new($false)))

    $psi = [System.Diagnostics.ProcessStartInfo]::new()
    $psi.FileName = (Get-Process -Id $PID).Path
    $psi.Arguments = "-NoProfile -File `"$forwarder4Path`""
    $psi.WorkingDirectory = $sandbox4
    $psi.UseShellExecute = $false
    $psi.CreateNoWindow = $true
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    # Opened and never closed - the whole point of the case.
    $psi.RedirectStandardInput = $true
    $psi.EnvironmentVariables['SZA_HARNESS_ROOT'] = $harness4
    $child = [System.Diagnostics.Process]::Start($psi)
    $exited = $child.WaitForExit(20000)
    if (-not $exited) {
        try { $child.Kill($true) } catch { }
        Write-Host '  FAIL  an incomplete call still hangs on an open stdin pipe' -ForegroundColor Red
        $failures.Add('case 4: incomplete call hangs')
    }
    else {
        Assert-Equal 'an incomplete call refuses rather than prompting' 'nonzero' `
            $(if ($child.ExitCode -ne 0) { 'nonzero' } else { "exit $($child.ExitCode)" })
        $said = ($child.StandardError.ReadToEnd() + $child.StandardOutput.ReadToEnd())
        Assert-Equal 'the refusal names the missing parameter' 'named' `
            $(if ($said -match 'Required') { 'named' } else { 'not named' })
    }
}
finally {
    Remove-FmsFileDoItem -Path $sandbox4 -Permanent -IgnoreErrors
}

# --- Case 5: no home variable at all - the shape a Linux CI runner has --------------------------
# S3075: $env:USERPROFILE is a Windows name, so on a GitHub runner the plugin-cache candidate was
# built from $null and Join-Path threw under the template's own ErrorActionPreference = 'Stop'. The
# forwarder therefore died three lines in, and nine gates of the Static Gates job reported a binding
# error instead of the refusal that names the three candidates and the fix. What this case pins is
# the REFUSAL, not the resolution: with no harness anywhere the only correct answer is exit 2 with
# that message, and any crash on the way to it is the defect.
Write-Host 'case 5: a runtime with no home variable refuses instead of crashing'
$sandbox5 = Join-Path $repoRoot ('temp\scratch\sza-fwd-' + [guid]::NewGuid().ToString('N').Substring(0, 8))
New-FmsFileDoItem -ItemType Directory -Force -Path $sandbox5 | Out-Null
try {
    $forwarder5 = $template.
        Replace('{HARNESS}', 'probe-lib.ps1').
        Replace('{LEAF}', 'probe-nohome-fwd.ps1').
        Replace('{UP}', '.')
    $forwarder5Path = Join-Path $sandbox5 'probe-nohome-fwd.ps1'
    (Write-FmsFileDoText ($forwarder5Path) ($forwarder5) ([System.Text.UTF8Encoding]::new($false)))

    $psi5 = [System.Diagnostics.ProcessStartInfo]::new()
    $psi5.FileName = (Get-Process -Id $PID).Path
    $psi5.Arguments = "-NoProfile -File `"$forwarder5Path`""
    $psi5.WorkingDirectory = $sandbox5
    $psi5.UseShellExecute = $false
    $psi5.CreateNoWindow = $true
    $psi5.RedirectStandardOutput = $true
    $psi5.RedirectStandardError = $true
    # Every route to a harness removed, including both spellings of the home directory.
    $psi5.EnvironmentVariables['SZA_HARNESS_ROOT'] = ''
    $psi5.EnvironmentVariables['SZA_CANON_ROOT'] = ''
    $psi5.EnvironmentVariables['USERPROFILE'] = ''
    $psi5.EnvironmentVariables['HOME'] = ''
    $child5 = [System.Diagnostics.Process]::Start($psi5)
    $null = $child5.WaitForExit(20000)
    $said5 = ($child5.StandardError.ReadToEnd() + $child5.StandardOutput.ReadToEnd())
    Assert-Equal 'a homeless runtime exits 2, the documented refusal' '2' "$($child5.ExitCode)"
    Assert-Equal 'the refusal is printed, not a binding error' 'refused' `
        $(if ($said5 -match 'the SZA harness is not installed') { 'refused' } else { 'not refused' })
    Assert-Equal 'no null-path crash on the way out' 'clean' `
        $(if ($said5 -match "parameter 'Path'") { 'crashed' } else { 'clean' })
}
finally {
    Remove-FmsFileDoItem -Path $sandbox5 -Permanent -IgnoreErrors
}

if ($failures.Count -gt 0) {
    Write-Host "install-sza-forwarders.tests: FAIL ($($failures.Count) assertion(s))" -ForegroundColor Red
    exit 1
}
Write-Host 'install-sza-forwarders.tests: PASS' -ForegroundColor Green
exit 0
