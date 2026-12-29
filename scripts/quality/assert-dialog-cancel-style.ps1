#requires -Version 7.0
<#
.SYNOPSIS
    Ratchet gate: a dialog/bottom-sheet cancel button must use the unified DialogCancel style (target: 0 one-offs).

.DESCRIPTION
    Part of S0684 (builds on S0538). Every confirm/cancel pair in a custom dialog layout, action-pair
    bottom sheet, or other inflated dialog surface must apply the named styles - confirm =
    Widget.FastMediaSorter.Button.DialogConfirm (green, wide), cancel =
    Widget.FastMediaSorter.Button.DialogCancel (soft-pink tonal, shorter + narrower), destructive confirm =
    Widget.FastMediaSorter.Button.DialogDestructive (red). New dialogs keep hand-rolling a one-off cancel
    button (plain style or none), which is exactly the drift S0684 fixes.

    This detector scans res/layout + res/layout-land for dialog_*.xml / bottom_sheet_*.xml / sheet_*.xml /
    *_sheet.xml (S3244 widened the filter past the two original prefixes: a sheet named either of the two
    later ways was an ungated file) and flags every
    <MaterialButton> that looks like a cancel/negative action (id or text says cancel/skip/dismiss) but does
    NOT carry style="@style/Widget.FastMediaSorter.Button.DialogCancel". Confirm/destructive buttons are
    excluded (a cancel signal is required, and the confirm/destructive styles short-circuit). Builder dialogs
    (MaterialAlertDialogBuilder) have no XML buttons - they inherit DialogCancel via materialAlertDialogTheme -
    so they are out of scope by construction.

    S4051 adds a second finding class on the same scan: a layout carrying a DialogDestructive button must
    declare android:focusedByDefault="true" on a safe view (the cancel, or the list of a list dialog), and
    never on the destructive button itself - the owner rule that Enter / D-pad centre on a freshly opened
    destructive dialog does not delete. Builder dialogs get the same focus at run time from the
    ?attr/dialogDestructive marker of the destructive theme overlay (util/DestructiveDialogFocus.kt).

    Baseline lives in scripts/quality/dialog-cancel-style-baseline.txt (single int).

    Modes:
      (default)        Report current count vs baseline.
      -Gate            Exit 1 if current > baseline (fail-closed on growth).
      -UpdateBaseline  Ratchet DOWN only (also seeds the file when missing).
      -List            Print every offending file:line.

.NOTES
    Exit codes (CLAUDE.md Rule 7):
      0 - pass: at or below baseline, a report/list run, or a completed baseline write.
      1 - fail: the count rose above the baseline, or -UpdateBaseline was asked to RAISE it.
      4 - Code.Scripts is held by another session, so no baseline was written. The queue place is
          held - wait for the turn in the background and rerun (S2635).
#>
[CmdletBinding(DefaultParameterSetName = 'Report')]
param(
    [Parameter(ParameterSetName = 'Gate')][switch]$Gate,
    [Parameter(ParameterSetName = 'Update')][switch]$UpdateBaseline,
    [Parameter(ParameterSetName = 'Report')][switch]$List
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

$repoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
. (Join-Path $PSScriptRoot '../utils/code-lock-scope.ps1')

$scanRoots = @(
    (Join-Path $repoRoot 'app_v2/src/main/res/layout'),
    (Join-Path $repoRoot 'app_v2/src/main/res/layout-land'),
    # S1932: the alternate layout roots were outside every layout rule but one. Safe to add here by
    # measurement rather than by hope - none of the five files in them is a dialog_* or
    # bottom_sheet_*, so the finding count cannot change today, and a dialog added there later is
    # now seen instead of silently exempt.
    (Join-Path $repoRoot 'app_v2/src/main/res/layout-sw480dp'),
    (Join-Path $repoRoot 'app_v2/src/main/res/layout-sw720dp'),
    (Join-Path $repoRoot 'app_v2/src/main/res/layout-w600dp')
)
$baselineFile = Join-Path $PSScriptRoot 'dialog-cancel-style-baseline.txt'

$cancelStyle = '@style/Widget.FastMediaSorter.Button.DialogCancel'
$destructiveStyle = '@style/Widget.FastMediaSorter.Button.DialogDestructive'
$rxDefaultFocus = [regex]'android:focusedByDefault\s*=\s*"true"'

# Surfaces deliberately exempt from the dialog action pair (S0538 "Known-exempt" + S0567 selection pickers):
# icon-only resource filter dialog, the generic Clear/Cancel selection picker, and the network-discovery scan control.
# These are not OK/Cancel pairs, so the pink tonal cancel slot does not apply.
$exemptFiles = @(
    'dialog_filter_resource.xml',
    'dialog_list_selection.xml',
    'dialog_network_discovery.xml'
)

# Element opener (attribute order varies; FQCN or bare class are both accepted).
$rxButton = [regex]'<(?:com\.google\.android\.material\.button\.)?MaterialButton\b'
$rxId     = [regex]'android:id\s*=\s*"([^"]*)"'
$rxText   = [regex]'android:text\s*=\s*"([^"]*)"'
$rxStyle  = [regex]'\bstyle\s*=\s*"([^"]*)"'
# Cancel signal (id or text). "negative" is intentionally NOT a signal - it collides with image-effect
# buttons (e.g. dialog_image_edit btnNegative = colour-negative filter, not a cancel). Confirm-ish words
# are guarded separately below.
$rxCancelSignal  = [regex]'(?i)cancel|skip|dismiss|not_?now|no_thanks'
# Affirmative / destructive guard - if the id says this, it is never a cancel violation.
$rxConfirmGuard  = [regex]'(?i)ok|apply|confirm|save|grant|yes|continue|done|delete|remove|clear|select|download|positive'

$current = 0
$hits = [System.Collections.Generic.List[string]]::new()

foreach ($root in $scanRoots) {
    if (-not (Test-FmsFileDoPath $root)) { continue }
    $files = Get-FmsFileDoChildItem -LiteralPath $root -File -Filter '*.xml' -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -match '^(dialog_|bottom_sheet_|sheet_).*\.xml$|_sheet\.xml$' -and $_.Name -notin $exemptFiles }
    foreach ($file in $files) {
        $text = Get-FmsFileDoContent -LiteralPath $file.FullName -Raw
        if ([string]::IsNullOrEmpty($text)) { continue }
        foreach ($bm in $rxButton.Matches($text)) {
            # Slice the open tag: from the element start to the first '>' (attribute values never contain '>').
            $end = $text.IndexOf('>', $bm.Index)
            if ($end -lt 0) { continue }
            $element = $text.Substring($bm.Index, $end - $bm.Index + 1)

            $idMatch = $rxId.Match($element)
            $id = if ($idMatch.Success) { $idMatch.Groups[1].Value } else { '' }
            $textMatch = $rxText.Match($element)
            $btnText = if ($textMatch.Success) { $textMatch.Groups[1].Value } else { '' }
            $styleMatch = $rxStyle.Match($element)
            $style = if ($styleMatch.Success) { $styleMatch.Groups[1].Value } else { '' }

            # 1) Must look like a cancel/negative button (id or text), else not our concern.
            $isCancelSignal = $rxCancelSignal.IsMatch($id) -or $rxCancelSignal.IsMatch($btnText)
            if (-not $isCancelSignal) { continue }

            # 2) Affirmative/destructive guard: never flag a confirm/destructive slot.
            if ($style -eq '@style/Widget.FastMediaSorter.Button.DialogConfirm' -or
                $style -eq '@style/Widget.FastMediaSorter.Button.DialogDestructive') { continue }
            if ($rxConfirmGuard.IsMatch($id)) { continue }

            # 3) Compliant cancel already uses the unified style -> pass.
            if ($style -eq $cancelStyle) { continue }

            # Violation: a one-off cancel button.
            $current++
            if ($List) {
                $rel = $file.FullName.Substring($repoRoot.Length).TrimStart('\', '/') -replace '\\', '/'
                $lineNo = ($text.Substring(0, $bm.Index) -split "`n").Count
                $label = if ($id) { $id } else { '(no id)' }
                $hits.Add(("{0}:{1} [{2}]" -f $rel, $lineNo, $label))
            }
        }

        # S4051 default-focus class: a layout carrying the red destructive button must hand its default
        # focus to a safe view, so Enter or D-pad centre on a freshly opened dialog never deletes.
        $destructiveIndex = $text.IndexOf($destructiveStyle)
        if ($destructiveIndex -ge 0) {
            $destructiveStart = $text.LastIndexOf('<', $destructiveIndex)
            $destructiveEnd = $text.IndexOf('>', $destructiveIndex)
            $destructiveElement = $text.Substring($destructiveStart, $destructiveEnd - $destructiveStart + 1)
            $reason = $null
            if (-not $rxDefaultFocus.IsMatch($text)) { $reason = 'default-focus: none declared' }
            elseif ($rxDefaultFocus.IsMatch($destructiveElement)) { $reason = 'default-focus: on the destructive button' }
            if ($reason) {
                $current++
                if ($List) {
                    $rel = $file.FullName.Substring($repoRoot.Length).TrimStart('\', '/') -replace '\\', '/'
                    $lineNo = ($text.Substring(0, $destructiveStart) -split "`n").Count
                    $hits.Add(("{0}:{1} [{2}]" -f $rel, $lineNo, $reason))
                }
            }
        }
    }
}

if ($List) {
    foreach ($h in $hits) { Write-Host $h }
    Write-Host ''
}

if ($PSCmdlet.ParameterSetName -eq 'Update') {
    # One scope over both branches: they are mutually exclusive writes to the same file, and the
    # seed branch's `exit 0` still runs the finally before the process terminates.
    $scope = $null
    try {
        $scope = Enter-CodeLockOrExit -Path $baselineFile -Reason 'assert-dialog-cancel-style.ps1 -UpdateBaseline'
        if (-not (Test-FmsFileDoPath $baselineFile)) {
            Set-FmsFileDoContent -LiteralPath $baselineFile -Value "$current"
            Write-Host "dialog-cancel-style baseline SEEDED: $current"
            Write-Host "assert-dialog-cancel-style: PASS (baseline seeded at $current)"
            exit 0
        }
        $baseline = [int]((Get-FmsFileDoContent -LiteralPath $baselineFile -Raw).Trim())
        if ($current -lt $baseline) {
            Set-FmsFileDoContent -LiteralPath $baselineFile -Value "$current"
            Write-Host "dialog-cancel-style baseline ratcheted DOWN: $baseline -> $current"
        }
        elseif ($current -eq $baseline) {
            Write-Host "dialog-cancel-style baseline unchanged ($baseline)"
        }
        else {
            Write-Error "Refusing to RAISE baseline ($baseline -> $current). Apply style=`"$cancelStyle`" to the cancel button - see docs/ARCHITECTURE.md `"Button Taxonomy`"."
            Write-Host "assert-dialog-cancel-style: FAIL (refusing to raise the baseline $baseline -> $current)"
            exit 1
        }
    }
    finally { Exit-CodeLockScope -Scope $scope }
    Write-Host "assert-dialog-cancel-style: PASS (baseline update ran; actual $current)"
    exit 0
}

if (-not (Test-FmsFileDoPath $baselineFile)) {
    Write-Host "dialog-cancel-style: NO BASELINE yet | actual $current - run -UpdateBaseline to seed."
    Write-Host "assert-dialog-cancel-style: PASS (no baseline yet; actual $current)"
    exit 0
}
$baseline = [int]((Get-FmsFileDoContent -LiteralPath $baselineFile -Raw).Trim())
$delta = $current - $baseline
Write-Host ("dialog-cancel-style in dialog/bottom-sheet layouts: baseline {0} | actual {1} | delta {2:+#;-#;0}" -f $baseline, $current, $delta)
if ($Gate -and $current -gt $baseline) {
    Write-Host "FAIL: a dialog/bottom-sheet cancel button is not using @style/Widget.FastMediaSorter.Button.DialogCancel, or a layout with a DialogDestructive button gives no safe view android:focusedByDefault=`"true`". Apply the S0538/S0684 cancel slot style (soft-pink tonal, shorter + narrower), and put the default focus on the cancel (S4051), never on the destructive button - run with -List for the file and class, see docs/ARCHITECTURE.md `"Button Taxonomy`"."
    Write-Host "assert-dialog-cancel-style: FAIL (findings grew from the baseline $baseline to $current)"
    exit 1
}
if ($current -lt $baseline) {
    Write-Host "Note: count is below baseline - run -UpdateBaseline to ratchet the cap down."
}
Write-Host "assert-dialog-cancel-style: PASS (baseline $baseline, actual $current)"
exit 0
