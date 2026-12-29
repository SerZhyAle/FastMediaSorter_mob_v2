#requires -Version 7.0
<#
.SYNOPSIS
    S1190 ratchet gate: absolute Left/Right layout attributes must never come back.

.DESCRIPTION
    An absolute directional attribute does not mirror in a right-to-left locale, so a layout
    carrying one looks correct in English and wrong in Arabic or Urdu - a defect that no
    English-language test can see. Phase 04 of S1190 removed the last of them; this gate is what
    keeps the count from rising again.

    Counted, across app_v2/src/*/res/layout*/**.xml:
      layout_marginLeft/Right, layout_alignParentLeft/Right, layout_toLeftOf/RightOf,
      paddingLeft/Right, and gravity="left"/"right".

    Their start/end counterparts are the fix; where a physical direction is genuinely meant - a
    rotation, a drawable edge tied to a fixed diagram - keep the attribute and record the reason
    in the layout, then raise the baseline deliberately with -UpdateBaseline.

    Baseline lives in scripts/quality/rtl-layout-attrs-baseline.txt and holds a single number.

    Modes:
      (default)        Report current count vs baseline.
      -Gate            Exit 1 when the count is above the baseline.
      -ChangedFiles    Judge only the named files - any occurrence in one of them fails under
                       -Gate, because the project-wide baseline is what says how many may exist
                       at all and a changed file may not be the one to raise it.
      -UpdateBaseline  Write the current count (ratchets DOWN only, and seeds a missing file).
      -List            Print every occurrence as file:line - the cleanup worklist.

.NOTES
    Exit codes:
      0 - pass (count at or below baseline, or a non-gate mode).
      1 - fail: the count rose above the baseline, or a changed file carries an occurrence.
      2 - cannot verify: the scan root is missing, or a named changed file does not exist.
      4 - Code.Scripts is held by another session, so no baseline was written. The queue place is
          held - wait for the turn in the background and rerun (S2635).
#>

[CmdletBinding()]
param(
    [switch]$Gate,
    [switch]$UpdateBaseline,
    [switch]$List,
    [string[]]$ChangedFiles
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content }

$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
. (Join-Path $PSScriptRoot '../utils/code-lock-scope.ps1')

$baselinePath = Join-Path $PSScriptRoot 'rtl-layout-attrs-baseline.txt'
$pattern = 'android:(layout_marginLeft|layout_marginRight|layout_alignParentLeft|' +
    'layout_alignParentRight|layout_toLeftOf|layout_toRightOf|paddingLeft|paddingRight)=|' +
    'android:gravity="(left|right)"'

# pwsh -File does not re-split a quoted CSV into array elements, so split each bound element too.
$scoped = @($ChangedFiles | ForEach-Object { $_ -split ',' } | ForEach-Object { $_.Trim() } |
    Where-Object { $_ } | Where-Object { $_ -match '\.xml$' -and $_ -match '[\\/]res[\\/]layout' })

. (Join-Path $PSScriptRoot 'lib/changed-files.ps1')
# A declared set with no layout in it is the empty determined set (CHECK-VERDICT rule 2.12), not the
# unscoped run: falling through charged the whole layout baseline to a change that touched no layout.
if ((Test-ChangeSetDeclared -ChangedFiles $ChangedFiles) -and $scoped.Count -eq 0) {
    Write-EmptySetPass -GateName 'assert-rtl-layout-attrs'
    exit 0
}

if ($scoped.Count -gt 0) {
    $targets = @()
    foreach ($rel in $scoped) {
        $full = if ([System.IO.Path]::IsPathRooted($rel)) { $rel } else { Join-Path $root $rel }
        if (-not (Test-FmsFileDoPath -LiteralPath $full)) {
            Write-Error "assert-rtl-layout-attrs: changed file not found - $rel" -ErrorAction Continue
            Write-Host 'assert-rtl-layout-attrs: COULD NOT VERIFY (see the error above)'
            exit 2
        }
        $targets += Get-Item -LiteralPath $full
    }
}
else {
    $scanRoot = Join-Path $root 'app_v2/src'
    if (-not (Test-FmsFileDoPath -LiteralPath $scanRoot)) {
        Write-Error "assert-rtl-layout-attrs: scan root not found - $scanRoot" -ErrorAction Continue
        Write-Host 'assert-rtl-layout-attrs: COULD NOT VERIFY (see the error above)'
        exit 2
    }
    $targets = @(Get-FmsFileDoChildItem -Path $scanRoot -Recurse -Filter '*.xml' -File |
        Where-Object { $_.DirectoryName -match '[\\/]res[\\/]layout' })
}

$hits = @(Select-String -Path $targets.FullName -Pattern $pattern -AllMatches -ErrorAction SilentlyContinue)
$count = @($hits | ForEach-Object { $_.Matches }).Count

if ($List) {
    foreach ($hit in $hits) {
        Write-Output ("  {0}:{1}" -f ($hit.Path.Replace($root, '').TrimStart('\', '/')), $hit.LineNumber)
    }
}

if ($scoped.Count -gt 0) {
    Write-Output "rtl-layout-attrs [scoped to $($scoped.Count) changed layout(s)]: occurrences $count"
    if ($Gate -and $count -gt 0) {
        Write-Error ("assert-rtl-layout-attrs: FAIL - a changed layout carries an absolute " +
            "directional attribute. Use the start/end counterpart.") -ErrorAction Continue
        exit 1
    }
    Write-Output 'assert-rtl-layout-attrs: PASS (no absolute directional attribute in the changed layouts).'
    exit 0
}

$baseline = if (Test-FmsFileDoPath -LiteralPath $baselinePath) { [int](Get-FmsFileDoContent -LiteralPath $baselinePath -Raw).Trim() } else { $count }

if ($UpdateBaseline) {
    if ($count -lt $baseline -or -not (Test-FmsFileDoPath -LiteralPath $baselinePath)) {
        $scope = $null
        try {
            $scope = Enter-CodeLockOrExit -Path $baselinePath -Reason 'assert-rtl-layout-attrs.ps1 -UpdateBaseline'
            Set-FmsFileDoContent -LiteralPath $baselinePath -Value $count -Encoding utf8NoBOM
        }
        finally { Exit-CodeLockScope -Scope $scope }
        Write-Output "assert-rtl-layout-attrs: baseline set to $count (was $baseline)."
    }
    else {
        Write-Output "assert-rtl-layout-attrs: baseline stays $baseline - it ratchets down only (current $count)."
    }
    exit 0
}

Write-Output "rtl-layout-attrs: baseline $baseline | actual $count"
if ($Gate -and $count -gt $baseline) {
    Write-Error ("assert-rtl-layout-attrs: FAIL - $count occurrence(s) against a baseline of " +
        "$baseline. Replace the absolute attribute with its start/end counterpart.") -ErrorAction Continue
    exit 1
}
Write-Output 'assert-rtl-layout-attrs: PASS (at or below baseline).'
exit 0
