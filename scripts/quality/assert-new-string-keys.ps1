#requires -Version 7.0
<#
.SYNOPSIS
    FMSAND-5704 per-ticket gate: a string name the change ADDS to a module's strings file must be referenced.

.DESCRIPTION
    assert-unreferenced-strings.ps1 audits the whole module and stays release-scope (S1939): a key that is
    unreferenced this minute is often referenced by the next ticket, so the whole-module verdict cannot be
    attributed to the changed file. This gate judges the one thing that CAN be attributed: the names the
    changed <module>/src/main/res/values/<File> declares and HEAD does not. A ticket that adds a string
    before its UI adds the reference in the same ticket, or a baseline row with a reason.

    A name present in HEAD, or listed in assert-unreferenced-strings-baseline.txt, is never judged, so
    existing debt neither fails nor is re-charged. One `git grep` over the module replaces the PowerShell
    walk the whole-module audit needs; the reference forms (R.string. / R.plurals. / R.array. and the
    @-prefixed XML forms, with a trailing guard against longer names) match
    scripts/quality/lib/android-string-liveness.ps1.

    The changed set is the caller's: when it does not contain the strings file, nothing is read.

.PARAMETER ChangedFiles
    The ticket's changed files, comma-joined or repeated. Required for a verdict other than not-applicable.

.PARAMETER Gate
    Fail (exit 1) when an added name is unreferenced. Without it, report only.

.PARAMETER Module
    Module directory name relative to the repository root. Default app_v2.

.PARAMETER File
    Strings file basename inside <module>/src/main/res/values. Default strings.xml.

.PARAMETER Quiet
    Print only the verdict line.

.NOTES
    Exit codes:
      0 - no added name is unreferenced, or the strings file is not among the changed files.
      1 - under -Gate: at least one added name is unreferenced and not in the baseline.
      2 - cannot verify: no resolvable HEAD, or git grep failed. Never conflated with 0.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-new-string-keys.ps1 -Gate -ChangedFiles app_v2/src/main/res/values/strings.xml
#>
[CmdletBinding()]
param(
    [string[]]$ChangedFiles,
    [switch]$Gate,
    [string]$Module = 'app_v2',
    [string]$File = 'strings.xml',
    [switch]$Quiet
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; function Read-FmsFileDoLines { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllLines($Path,$Encoding) } else { [IO.File]::ReadAllLines($Path) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot 'lib/changed-files-delta.ps1')
. (Join-Path $PSScriptRoot 'lib/check-subject.ps1')

$repoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$baselineFile = Join-Path $PSScriptRoot 'assert-unreferenced-strings-baseline.txt'
$gateName = 'assert-new-string-keys'

$target = "$Module/src/main/res/values/$File"
Write-CheckSubject -Axes ([ordered]@{ module = $Module; scope = 'new-string-keys'; files = $target })
$rootNorm = ($repoRoot -replace '\\', '/').TrimEnd('/') + '/'
$touched = @(Expand-ChangedFiles -ChangedFiles $ChangedFiles | ForEach-Object {
        $p = $_ -replace '\\', '/'
        if ($p.StartsWith($rootNorm, [System.StringComparison]::OrdinalIgnoreCase)) { $p.Substring($rootNorm.Length) } else { $p }
    })
if ($touched -notcontains $target) {
    Write-Host "assert-new-string-keys: PASS (0 file(s) inspected - $target is not among the changed files)"
    exit 0
}
Assert-GitHeadResolvable -GateName $gateName -RepoRoot $repoRoot

# Same shape as assert-unreferenced-strings.ps1: the name is the first token, '#' starts the reason.
$baseline = [System.Collections.Generic.HashSet[string]]::new()
if (Test-FmsFileDoPath -LiteralPath $baselineFile) {
    foreach ($line in @(Read-FmsFileDoLines ($baselineFile))) {
        $trimmed = $line.Trim()
        if (-not $trimmed -or $trimmed.StartsWith('#')) { continue }
        $name = (($trimmed -split '#', 2)[0].Trim() -split '\s+')[0]
        if ($name) { [void]$baseline.Add($name) }
    }
}

$declPattern = [regex]'<(?<kind>string-array|plurals|string)\b[^>]*\bname\s*=\s*"(?<name>[^"]+)"'
$headNames = [System.Collections.Generic.HashSet[string]]::new()
foreach ($m in $declPattern.Matches((Get-GitHeadText -RepoRoot $repoRoot -RelPath $target))) { [void]$headNames.Add($m.Groups['name'].Value) }
$added = [ordered]@{}
foreach ($m in $declPattern.Matches((Get-WorkingFileText -AbsPath (Join-Path $repoRoot $target)))) {
    $name = $m.Groups['name'].Value
    if (-not $headNames.Contains($name) -and -not $baseline.Contains($name)) { $added[$name] = $m.Groups['kind'].Value }
}
if ($added.Count -eq 0) {
    Write-Host "${gateName}: PASS (no newly added name outside the baseline)"
    exit 0
}

$kinds = 'string|plurals|array'
$pathspecs = @("$Module/src") + @(@('shortcuts') | ForEach-Object { "$Module/$_" } | Where-Object { Test-FmsFileDoPath -LiteralPath (Join-Path $repoRoot $_) })
$hits = [System.Collections.Generic.List[string]]::new()
# Chunked: a bulk string addition must not push the pattern past the Windows command-line limit.
$addedNames = @($added.Keys)
for ($start = 0; $start -lt $addedNames.Count; $start += 100) {
    $chunk = $addedNames[$start..([Math]::Min($start + 99, $addedNames.Count - 1))]
    $alternation = ($chunk | ForEach-Object { [regex]::Escape($_) }) -join '|'
    $found = @(& git -C $repoRoot grep --untracked -I -o -h -E "(R\.($kinds)\.|@($kinds)/)($alternation)([^A-Za-z0-9_]|$)" -- @pathspecs 2>$null)
    if ($LASTEXITCODE -gt 1) {
        Write-Host 'assert-new-string-keys: COULD NOT VERIFY (git grep failed)'
        exit 2
    }
    foreach ($f in $found) { $hits.Add($f) }
}
$referenced = [System.Collections.Generic.HashSet[string]]::new()
$refRx = [regex]"(?:R\.(?:$kinds)\.|@(?:$kinds)/)(?<n>[A-Za-z0-9_]+)"
foreach ($hit in $hits) { [void]$referenced.Add($refRx.Match($hit).Groups['n'].Value) }
$unreferenced = @($added.Keys | Where-Object { -not $referenced.Contains($_) })

if (-not $Quiet) {
    foreach ($name in $unreferenced) {
        Write-Host ("  NEW  {0,-42} <{1}> nothing under {2}/src references it" -f $name, $added[$name], $Module) -ForegroundColor Yellow
    }
}
if ($unreferenced.Count -gt 0 -and $Gate) {
    Write-Error "${gateName}: FAIL - $($unreferenced.Count) newly added name(s) in $target are unreferenced. Reference them in this ticket, or add them to $baselineFile with a reason." -ErrorAction Continue
    Write-Host "assert-new-string-keys: FAIL ($($unreferenced.Count) unreferenced new name(s))"
    exit 1
}
Write-Host "${gateName}: expected: 0 | actual: $($unreferenced.Count) unreferenced new name(s) of $($added.Count) added"
if ($unreferenced.Count -eq 0) { Write-Host "${gateName}: PASS - every newly added name is referenced." -ForegroundColor Green }
exit 0
